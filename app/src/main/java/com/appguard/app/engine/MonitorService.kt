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
import com.appguard.app.util.Notifications

/**
 * 常驻前台服务：轮询执行三条规则。
 *
 * 1) 划走检测：已选 app 上一次在最近任务里、这一轮消失 → 立即停用
 * 2) 后台超时：已选 app 离开前台后停留超过超时（子上限优先，否则全局）→ 停用
 * 3) Shizuku 状态：断开则常驻通知提示重新授权，恢复后自动消除
 */
class MonitorService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loopJob: Job? = null
    private lateinit var executor: ExecutorClient
    private lateinit var settings: Settings
    private var shizukuLostShown = false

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

        // --- Shizuku 状态检查 ---
        val bound = executor.isReady() || executor.bind()
        if (!bound) {
            showShizukuLost()
            return
        }
        hideShizukuLost()

        // --- 读取当前状态 ---
        val managed = dao.all().filter { it.enabledNow }
        if (managed.isEmpty()) return

        val fgResult = executor.foregroundPackage()
        val recentsResult = executor.recentsPackages()

        // 命令执行失败时跳过本轮，避免误判把 app 全禁了
        if (fgResult.isFailure || recentsResult.isFailure) return
        val fgText: String = fgResult.getOrNull() ?: ""
        val recents: Set<String> = recentsResult.getOrNull() ?: emptySet()
        if (fgText.startsWith("ERROR")) return

        val foreground = fgText.trim()
        // 安全护栏：最近任务解析为空通常是 dumpsys 格式没匹配上，
        // 此时若按「不在最近任务」处理会误禁全部 app。跳过划走判定，仅保留后台超时。
        val recentsTrusted = recents.isNotEmpty()
        if (!recentsTrusted) {
            Log.w(TAG, "recents 解析为空，本轮跳过划走判定")
        }

        val now = System.currentTimeMillis()

        for (app in managed) {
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
        if (result.isSuccess) {
            dao.setEnabled(app.packageName, false)
            dao.setBackgroundTime(app.packageName, 0L)
            dao.setInRecents(app.packageName, false)
            // 通知前台 UI 只刷新这一行（显示为已禁用 + 灰色图标）
            AppEvents.notifyChanged(app.packageName, actualEnabled = false)
        } else {
            Log.w(TAG, "停用失败: ${app.packageName} -> ${result.exceptionOrNull()?.message}")
        }
    }

    private fun showShizukuLost() {
        if (shizukuLostShown) return
        shizukuLostShown = true
        Notifications.show(this, Notifications.ID_SHIZUKU_LOST, Notifications.shizukuLost(this))
    }

    private fun hideShizukuLost() {
        if (!shizukuLostShown) return
        shizukuLostShown = false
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

        fun start(context: Context) {
            val intent = Intent(context, MonitorService::class.java)
            context.startForegroundService(intent)
        }
    }
}
