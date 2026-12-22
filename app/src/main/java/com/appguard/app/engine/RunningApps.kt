package com.appguard.app.engine

import android.content.Context
import android.util.Log
import com.appguard.app.AppGuardApp
import com.appguard.app.data.Settings
import com.appguard.app.util.AppInfoHelper
import com.appguard.app.util.Notifications

/** 「正在运行」列表里的一项。 */
data class RunningApp(
    val packageName: String,
    val label: String,
    val state: RunState,
    /** 系统原始状态名，如 FOREGROUND_SERVICE / CACHED_EMPTY；取不到时为空。 */
    val detail: String,
    /** 进程已运行时长（毫秒）；-1 表示该设备拿不到时长。 */
    val elapsedMs: Long,
    /** 连续处于后台的时长（毫秒）；未在后台计时为 0。 */
    val backgroundMs: Long,
    /** 连续「非法唤醒后台」的时长（毫秒）：进程启动后没有用户可见启动的自启进程才累计；否则为 0。 */
    val illegalBackgroundMs: Long,
    val managed: Boolean,
    /** 该进程启动后是否有过用户可见启动（用户自己打开过）；拿不到使用记录时为 true（保守不提醒）。 */
    val userStarted: Boolean
)

/**
 * 正在运行应用扫描：
 * - 读取进程状态（前台 / 后台 / 缓存）与进程已运行时长，结果发布到 [snapshot] 供设置页展示；
 * - 记录每个应用的「后台运行时长」与「非法唤醒后台运行时长」，后者超过设定时长后
 *   发通知提醒加入管理名单（**不自动添加**）。
 *
 * 「非法唤醒」= 进程启动之后没有出现过用户可见启动（UsageStats 的 ACTIVITY_RESUMED），
 * 也就是自启 / 被推送或服务拉起；用户自己打开后忘了划走的不计入。
 *
 * 所有数据源失败都按「不判定」处理（fail-open）：不会误报，也不会影响划走/超时停用规则。
 */
object RunningAppWatcher {

    private const val TAG = "AppGuard-Running"

    /** 建议时长默认值（分钟）。 */
    const val DEFAULT_ALERT_MINUTES = 5

    /** 进程启动时间与用户可见启动时间比对时的容差（进程起点取自 ps，时钟有细微误差）。 */
    private const val RESUME_TOLERANCE_MS = 3_000L

    private val backgroundSince = HashMap<String, Long>()
    private val illegalSince = HashMap<String, Long>()
    private val alerted = HashSet<String>()
    private val labelCache = HashMap<String, String>()

    @Volatile
    var snapshot: List<RunningApp> = emptyList()
        private set

    @Volatile
    var updatedAtMs: Long = 0L
        private set

    /** 最近一次扫描失败原因；成功时为空串。 */
    @Volatile
    var lastError: String = ""
        private set

    /**
     * 扫描一次。notify=true 时（后台服务低频调用）对超时的应用发提醒通知；
     * notify=false 时（界面手动刷新）只更新列表，不重复打扰。
     */
    suspend fun scan(context: Context, notify: Boolean): List<RunningApp> {
        val executor = ExecutorClient.get(context)
        if (!executor.isReady()) {
            lastError = "Shizuku 未连接"
            return snapshot
        }

        val statesResult = executor.processStates()
        val states = statesResult.getOrNull()
        if (states.isNullOrEmpty()) {
            lastError = statesResult.exceptionOrNull()?.message
                ?: "未解析到进程状态（dumpsys activity processes 格式可能不同）"
            return snapshot
        }
        lastError = ""

        // 时长拿不到不影响状态展示，elapsedMs 记为 -1
        val uptimeByName = HashMap<String, Long>()
        for (u in executor.processUptimes().getOrNull().orEmpty()) {
            val cur = uptimeByName[u.processName]
            if (cur == null || u.elapsedMs > cur) uptimeByName[u.processName] = u.elapsedMs
        }

        val fgRaw = executor.foregroundPackage().getOrNull()?.trim().orEmpty()
        val foreground = if (fgRaw.startsWith("ERROR")) "" else fgRaw

        // 读取用户可见启动记录：用于排除「用户自己打开后忘了关」的应用
        val usageOk = UsageTracker.refresh(context)
        if (!usageOk && lastError.isEmpty()) {
            lastError = UsageTracker.lastError
        }

        val managedSet = AppGuardApp.database.managedAppDao().all().map { it.packageName }.toSet()
        val launchable = AppInfoHelper.launchablePackages(context)
        val settings = Settings.get(context)
        val thresholdMs = settings.backgroundAlertMinutes * 60_000L
        val now = System.currentTimeMillis()

        // 同一包可能有多个进程，取 procState 最小（最重要）的那个
        val byPkg = LinkedHashMap<String, ProcStateInfo>()
        for (s in states) {
            val cur = byPkg[s.packageName]
            if (cur == null || s.procState < cur.procState) byPkg[s.packageName] = s
        }

        val list = ArrayList<RunningApp>()
        val seenBackground = HashSet<String>()
        val seenIllegal = HashSet<String>()
        for ((pkg, info) in byPkg) {
            if (pkg == context.packageName) continue
            // 只展示有桌面入口的应用和已选名单里的应用，避免系统常驻进程刷屏
            if (pkg !in managedSet && pkg !in launchable) continue

            val state = if (pkg == foreground) {
                RunState.FOREGROUND
            } else {
                ShellParsers.classifyProcState(info.procState)
            }
            val elapsedMs = uptimeByName[info.processName] ?: uptimeByName[pkg] ?: -1L

            // 该进程启动之后是否有过「用户可见启动」：
            // 有 → 用户自己打开的（哪怕忘了划走），不计时也不提醒；
            // 无 → 进程启动后没有任何界面启动记录，视为自启/被拉起。
            val lastResume = UsageTracker.lastUserResumeMs(pkg)
            val userStarted = when {
                !usageOk -> true // 拿不到使用记录：保守不提醒，避免误报
                lastResume <= 0L -> false
                elapsedMs > 0L -> lastResume >= now - elapsedMs - RESUME_TOLERANCE_MS
                else -> true // 拿不到进程起点，无法比较：保守不提醒
            }

            // 后台运行时长：只要处于非缓存后台就累计，不管是不是用户自己打开的
            var backgroundMs = 0L
            if (state == RunState.BACKGROUND) {
                seenBackground.add(pkg)
                backgroundMs = now - backgroundSince.getOrPut(pkg) { now }
            }

            // 非法唤醒后台运行时长：进程启动后没有任何用户可见启动（自启 / 被拉起）才累计，
            // 提醒也只针对这一段；用户自己打开后忘了划走的不计入
            var illegalBackgroundMs = 0L
            if (state == RunState.BACKGROUND && !userStarted) {
                seenIllegal.add(pkg)
                illegalBackgroundMs = now - illegalSince.getOrPut(pkg) { now }
            }

            val label = labelOf(context, pkg)
            val managed = pkg in managedSet
            list.add(
                RunningApp(
                    packageName = pkg,
                    label = label,
                    state = state,
                    detail = info.procStateLabel,
                    elapsedMs = elapsedMs,
                    backgroundMs = backgroundMs,
                    illegalBackgroundMs = illegalBackgroundMs,
                    managed = managed,
                    userStarted = userStarted
                )
            )

            if (notify && !userStarted && state == RunState.BACKGROUND && illegalBackgroundMs >= thresholdMs &&
                !managed && pkg !in alerted && settings.backgroundAlertEnabled &&
                !settings.isAutoAddExcluded(pkg) &&
                !AppInfoHelper.isGoogleApp(pkg) &&
                !AppInfoHelper.isFrameworkApp(context, pkg) &&
                AppInfoHelper.isDisableable(pkg, context)
            ) {
                alerted.add(pkg)
                val minutes = illegalBackgroundMs / 60_000L
                Notifications.show(
                    context,
                    Notifications.ID_BACKGROUND_BASE + pkg.hashCode(),
                    Notifications.backgroundRunningAlert(context, pkg, label, minutes)
                )
                Log.i(TAG, "后台非法唤醒提醒: $pkg 已连续非法唤醒后台 ${illegalBackgroundMs}ms")
            }
        }

        // 不再处于后台的应用清掉计时与已提醒标记，下次重新进入后台可再次提醒
        backgroundSince.keys.retainAll(seenBackground)
        illegalSince.keys.retainAll(seenIllegal)
        alerted.retainAll(seenIllegal)

        val sorted = list.sortedWith(
            compareBy<RunningApp> { it.state.ordinal }.thenByDescending { it.elapsedMs }
        )
        snapshot = sorted
        updatedAtMs = now
        return sorted
    }

    private fun labelOf(context: Context, pkg: String): String =
        labelCache.getOrPut(pkg) { AppInfoHelper.entryFor(context, pkg)?.label ?: pkg }
}
