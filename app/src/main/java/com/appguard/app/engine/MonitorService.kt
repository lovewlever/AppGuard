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
import kotlin.math.abs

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

        // --- 非用户/服务启动检测（未在名单里的 app 自动加入名单并通知）---
        checkNonUserLaunches(dao)

        // --- 读取当前状态 ---
        // 不直接按 DB 中的 enabledNow 过滤：历史上命令失败可能把状态写错，
        // 这里以 PackageManager 真实状态为准，同时把不一致的 DB 记录纠正回来。
        val managed = dao.all()
        if (managed.isEmpty()) return

        val fgResult = executor.foregroundPackage()
        val recentsResult = executor.recentsPackages()

        // 命令执行失败时跳过本轮，避免误判把 app 全禁了
        if (fgResult.isFailure || recentsResult.isFailure) return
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

    // ---------- 非用户/服务启动检测 ----------

    /** 上次处理到的 EventLog 时间戳；-1 表示首次运行（只建立游标，不处理历史事件）。 */
    private var launchCursorMs = -1L
    private val seenAtCursor = HashSet<String>()
    private val recentActivityCreates = ArrayDeque<ActivityCreateEvent>()
    private var userLaunchSourcesCache: Set<String>? = null

    /**
     * 轮询 EventLog（am_proc_start / am_create_activity）：
     * - service / broadcast / contentprovider 等非 activity 类型启动 → 非用户启动
     * - activity 启动但调用方既不是桌面/SystemUI/本应用，也不是目标自身 → 视为被其他应用关联拉起
     * 命中的 app 若不在已选名单中，则自动加入名单并弹通知（不直接停用）。
     */
    private suspend fun checkNonUserLaunches(dao: com.appguard.app.data.ManagedAppDao) {
        val result = executor.launchEvents()
        if (result.isFailure) return
        val batch = result.getOrNull() ?: return
        if (batch.maxTsMs <= 0L) return

        if (launchCursorMs < 0L) {
            // 首次运行：只记录当前最新时间，避免把服务启动前的历史事件当成新启动
            launchCursorMs = batch.maxTsMs
            seenAtCursor.clear()
            return
        }

        val freshProcs = ArrayList<ProcStartEvent>()
        val freshCreates = ArrayList<ActivityCreateEvent>()
        val newSeenAtMax = HashSet<String>()

        for (e in batch.procStarts) {
            val key = "p|${e.tsMs}|${e.processName}|${e.type}|${e.component}"
            if (e.tsMs > launchCursorMs || (e.tsMs == launchCursorMs && key !in seenAtCursor)) {
                freshProcs.add(e)
            }
            if (e.tsMs == batch.maxTsMs) newSeenAtMax.add(key)
        }
        for (e in batch.activityCreates) {
            val key = "a|${e.tsMs}|${e.packageName}|${e.callingPackage}"
            if (e.tsMs > launchCursorMs || (e.tsMs == launchCursorMs && key !in seenAtCursor)) {
                freshCreates.add(e)
            }
            if (e.tsMs == batch.maxTsMs) newSeenAtMax.add(key)
        }

        // 保留最近 5 秒的 am_create_activity，用于匹配稍后出现的 am_proc_start
        recentActivityCreates.addAll(freshCreates)
        val cutoff = batch.maxTsMs - ACTIVITY_MATCH_WINDOW_MS
        while (recentActivityCreates.isNotEmpty() && recentActivityCreates.first().tsMs < cutoff) {
            recentActivityCreates.removeFirst()
        }

        for (e in freshProcs) {
            val pkg = e.processName.substringBefore(':').trim()
            if (pkg.isEmpty()) continue
            // 用户点击桌面/最近任务冷启动时，Android 14 的 am_proc_start 类型是
            // "next-top-activity"（部分 ROM 为 "top-activity"/"activity"），都按 activity 启动处理
            val isActivityStart = e.type.contains("activity", ignoreCase = true)
            val nonUser = if (isActivityStart) {
                val matching = recentActivityCreates.filter {
                    it.packageName == pkg && abs(it.tsMs - e.tsMs) <= ACTIVITY_MATCH_WINDOW_MS
                }
                val calling = matching.maxByOrNull { it.tsMs }?.callingPackage
                // 无调用方信息时保守当作正常用户启动，避免误判
                calling != null && calling != pkg && !isUserLaunchSource(calling)
            } else {
                // service / broadcast / contentprovider / backup 等均为非用户直接启动
                true
            }
            if (nonUser) {
                handleNonUserLaunch(pkg, e.type, dao)
            }
        }

        launchCursorMs = batch.maxTsMs
        seenAtCursor.clear()
        seenAtCursor.addAll(newSeenAtMax)
    }

    private suspend fun handleNonUserLaunch(
        pkg: String,
        type: String,
        dao: com.appguard.app.data.ManagedAppDao
    ) {
        if (pkg == packageName) return
        if (isUserLaunchSource(pkg)) return
        if (settings.isAutoAddExcluded(pkg)) return
        if (AppInfoHelper.isGoogleApp(pkg)) return
        if (AppInfoHelper.isFrameworkApp(this, pkg)) return
        if (!AppInfoHelper.isDisableable(pkg, this)) return
        if (dao.get(pkg) != null) return
        val entry = AppInfoHelper.entryFor(this, pkg) ?: return

        dao.insert(
            ManagedApp(
                packageName = pkg,
                label = entry.label,
                enabledNow = entry.enabled,
                autoAdded = true
            )
        )
        Notifications.show(
            this,
            Notifications.ID_NON_USER_BASE + pkg.hashCode(),
            Notifications.nonUserLaunchAdded(this, pkg, entry.label)
        )
        AppEvents.notifyChanged(pkg, actualEnabled = entry.enabled)
        Log.i(TAG, "非用户启动自动加入已选名单: $pkg (type=$type)")
    }

    /** 桌面、SystemUI、本应用等属于用户主动操作来源。 */
    private fun isUserLaunchSource(pkg: String): Boolean {
        val sources = userLaunchSourcesCache ?: buildUserLaunchSources().also {
            userLaunchSourcesCache = it
        }
        return pkg in sources
    }

    private fun buildUserLaunchSources(): Set<String> {
        val set = mutableSetOf(
            packageName,
            "android",
            "com.android.systemui",
            "com.android.settings",
            "com.android.intentresolver",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller"
        )
        try {
            val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            @Suppress("DEPRECATION")
            packageManager.queryIntentActivities(home, 0).forEach {
                set.add(it.activityInfo.packageName)
            }
            @Suppress("DEPRECATION")
            packageManager.resolveActivity(home, 0)?.activityInfo?.packageName?.let { set.add(it) }
        } catch (_: Throwable) {
        }
        return set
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
        private const val ACTIVITY_MATCH_WINDOW_MS = 3_000L

        fun start(context: Context) {
            val intent = Intent(context, MonitorService::class.java)
            context.startForegroundService(intent)
        }
    }
}
