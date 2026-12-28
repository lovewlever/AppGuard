package com.appguard.app.engine

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import com.appguard.app.AppGuardApp
import com.appguard.app.data.ManagedApp
import com.appguard.app.data.Settings
import com.appguard.app.util.AppInfoHelper
import com.appguard.app.util.Notifications

/**
 * 常驻前台服务：轮询执行以下规则。
 *
 * 1) 划走检测：已选 app 上一次在最近任务里、这一轮消失 → 立即停用
 * 2) 后台超时：已选 app 离开前台后停留超过超时（子上限优先，否则全局）→ 停用
 * 3) 后台长时运行提醒：未在名单里的 app 连续后台运行超过建议时长 → 通知提醒加入名单（不自动添加）
 * 4) 守护进程状态：断开则常驻通知提示重新启动，恢复后自动消除
 */
class MonitorService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loopJob: Job? = null
    private lateinit var executor: ExecutorClient
    private lateinit var settings: Settings
    private var daemonLostShown = false

    /** 上次「正在运行」扫描的时间；0 表示尚未扫描过（首轮立即扫描一次）。 */
    private var lastScanMs = 0L

    override fun onCreate() {
        super.onCreate()
        AppGuardApp.init(this)
        executor = ExecutorClient.get(this)
        settings = Settings.get(this)
        Notifications.ensureChannels(this)
        startForeground(Notifications.ID_FOREGROUND, Notifications.foreground(this))
        startLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 被杀后由系统/开机广播重建，重新跑循环
        if (loopJob == null || !loopJob!!.isActive) startLoop()
        return START_STICKY
    }

    private fun startLoop() {
        loopJob?.cancel()
        loopJob = scope.launch {
            while (isActive) {
                try {
                    tick()
                } catch (t: Throwable) {
                    Log.e(TAG, "tick error", t)
                }
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    private suspend fun tick() {
        val dao = AppGuardApp.database.managedAppDao()

        // --- 守护进程状态检查 ---
        val bound = executor.isReady() || executor.bind()
        if (!bound) {
            showDaemonLost()
            return
        }
        hideDaemonLost()

        // --- 后台长时运行扫描（低频，避免额外耗电）---
        val scanNow = System.currentTimeMillis()
        if (scanNow - lastScanMs >= SCAN_INTERVAL_MS) {
            lastScanMs = scanNow
            try {
                RunningAppWatcher.scan(this, notify = true)
            } catch (t: Throwable) {
                Log.w(TAG, "运行中扫描失败: ${t.message}")
            }
        }

        // --- 读取当前状态 ---
        // 不直接按 DB 中的 enabledNow 过滤：历史上命令失败可能把状态写错，
        // 这里以 PackageManager 真实状态为准，同时把不一致的 DB 记录纠正回来。
        val managed = dao.all()
        if (managed.isEmpty()) return

        val fgResult = executor.foregroundPackage()
        val recentsResult = executor.recentsPackages()

        // 命令执行失败时跳过本轮，避免误判把 app 全禁了
        if (fgResult.isFailure || recentsResult.isFailure) {
            if (!executor.isReady()) showDaemonLost()
            return
        }
        val fgText: String = fgResult.getOrNull() ?: ""
        val recents: Set<String> = recentsResult.getOrNull() ?: emptySet()
        if (fgText.startsWith("ERROR")) return

        val foreground = fgText.trim()
        // 安全护栏：拿不到前台应用时跳过本轮，避免把正在前台使用的 app 误判成后台而开始/推进倒计时
        if (foreground.isEmpty()) {
            Log.w(TAG, "前台包名为空，本轮跳过计时判定")
            return
        }
        // 安全护栏：最近任务解析为空通常是 dumpsys 格式没匹配上，
        // 此时若按「不在最近任务」处理会误禁全部 app。跳过划走判定，仅保留后台超时。
        val recentsTrusted = recents.isNotEmpty()
        if (!recentsTrusted) {
            Log.w(TAG, "recents 解析为空，本轮跳过划走判定")
        }

        val now = System.currentTimeMillis()

        for (app in managed) {
            val actualEnabled = AppInfoHelper.entryFor(this, app.packageName)?.enabled
            if (actualEnabled == null) {
                // 应用已被卸载：移出名单，避免继续计时
                dao.delete(app.packageName)
                continue
            }
            if (actualEnabled != app.enabledNow) {
                dao.setEnabled(app.packageName, actualEnabled)
                AppEvents.notifyChanged(app.packageName, actualEnabled)
            }
            if (!actualEnabled) continue

            val isForeground = app.packageName == foreground
            val inRecentsNow = app.packageName in recents

            when {
                // app 正在前台：更新前台时间，清掉后台计时，记录它在最近任务里
                isForeground -> {
                    dao.setForegroundTime(app.packageName, now)
                    if (app.lastBackgroundMs != 0L) dao.setBackgroundTime(app.packageName, 0L)
                    if (!app.inRecents) dao.setInRecents(app.packageName, true)
                }

                // 被划走：上一轮在最近任务里、这一轮不在了 → 立即停用
                app.inRecents && !inRecentsNow && recentsTrusted -> {
                    Log.i(TAG, "划走停用: ${app.packageName}")
                    disable(app, dao)
                }

                // 在后台（不在前台但在最近任务里）：开始/累计后台停留，检查超时
                else -> {
                    if (app.lastBackgroundMs == 0L) {
                        // 刚进入后台，开始计时
                        dao.setBackgroundTime(app.packageName, now)
                    } else {
                        val limitMs = (app.timeoutMinutes ?: settings.globalTimeoutMinutes) * 60_000L
                        val backgroundMs = now - app.lastBackgroundMs
                        if (backgroundMs >= limitMs) {
                            Log.i(TAG, "后台超时停用: ${app.packageName}, ${backgroundMs}ms")
                            disable(app, dao)
                        }
                    }
                    // 同步最近任务状态（解析不可信时不改，避免污染下一轮判定）
                    if (recentsTrusted && app.inRecents != inRecentsNow) {
                        dao.setInRecents(app.packageName, inRecentsNow)
                    }
                }
            }
        }
    }

    private suspend fun disable(app: ManagedApp, dao: com.appguard.app.data.ManagedAppDao) {
        val result = executor.disableApp(app.packageName)
        if (result.isFailure) {
            Log.w(TAG, "停用失败: ${app.packageName} -> ${result.exceptionOrNull()?.message}")
            return
        }
        // 命令退出码成功不代表系统状态已切换，必须读取真实状态确认后再更新名单/UI
        if (!awaitEnabledState(app.packageName, false)) {
            Log.w(TAG, "停用未生效: ${app.packageName}（实际仍为启用状态）")
            return
        }
        dao.setEnabled(app.packageName, false)
        dao.setBackgroundTime(app.packageName, 0L)
        dao.setInRecents(app.packageName, false)
        // 通知前台 UI 只刷新这一行（显示为已禁用 + 灰色图标）
        AppEvents.notifyChanged(app.packageName, actualEnabled = false)
    }

    /** 轮询等待应用真实启用状态变为期望值（PackageManager 状态切换有短暂延迟）。 */
    private suspend fun awaitEnabledState(pkg: String, expected: Boolean): Boolean {
        repeat(8) {
            val actual = AppInfoHelper.entryFor(this, pkg)?.enabled
            if (actual == expected) return true
            delay(120L)
        }
        return AppInfoHelper.entryFor(this, pkg)?.enabled == expected
    }

    private fun showDaemonLost() {
        if (daemonLostShown) return
        daemonLostShown = true
        Notifications.show(this, Notifications.ID_SHIZUKU_LOST, Notifications.daemonLost(this))
        // 自动尝试无线调试引导：已配对会自动拉起守护进程，未配对则弹出配对码输入框通知
        WirelessAdbService.start(this)
    }

    private fun hideDaemonLost() {
        if (!daemonLostShown) return
        daemonLostShown = false
        Notifications.cancel(this, Notifications.ID_SHIZUKU_LOST)
    }

    override fun onDestroy() {
        loopJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "AppGuard-Monitor"
        private const val POLL_INTERVAL_MS = 5_000L

        /** 「正在运行」扫描间隔：5 分钟一次，避免频繁执行 dumpsys 增加耗电。 */
        private const val SCAN_INTERVAL_MS = 5 * 60_000L

        fun start(context: Context) {
            val intent = Intent(context, MonitorService::class.java)
            context.startForegroundService(intent)
        }
    }
}
