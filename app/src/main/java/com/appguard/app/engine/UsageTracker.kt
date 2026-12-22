package com.appguard.app.engine

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.util.Log

/**
 * 用户可见启动记录：读取 UsageStatsManager 的 ACTIVITY_RESUMED 事件，
 * 记录每个应用最近一次「用户看得见的界面启动」时间。
 *
 * 用途：区分「用户自己打开后忘了关」和「后台自启 / 被推送拉起」。
 * 只有进程启动之后没有出现过用户可见启动的进程，才算自启。
 *
 * 授权：PACKAGE_USAGE_STATS 属于 appops 权限，用 shell 身份执行
 * `appops set <包名> GET_USAGE_STATS allow` 即可授予，无需用户手动进设置页。
 * 拿不到数据时 [available] 为 false，调用方按「不判定」处理（fail-open，不误报）。
 */
object UsageTracker {

    private const val TAG = "AppGuard-Usage"

    /** 首次扫描回溯时长：服务重启后靠它补齐最近的用户启动记录。 */
    private const val INITIAL_LOOKBACK_MS = 24 * 60 * 60_000L

    /** UsageStats 最多保留约 7 天，查询起点不早于这个时间。 */
    private const val MAX_LOOKBACK_MS = 7 * 24 * 60 * 60_000L

    private val lastResume = HashMap<String, Long>()
    private var cursorMs = 0L

    @Volatile
    private var grantTried = false

    /** 最近一次读取是否成功。 */
    @Volatile
    var available: Boolean = false
        private set

    /** 最近一次读取失败原因；成功时为空串。 */
    @Volatile
    var lastError: String = ""
        private set

    /** 某个应用最近一次用户可见启动的时间；没有记录返回 0。 */
    fun lastUserResumeMs(pkg: String): Long = lastResume[pkg] ?: 0L

    /** 增量读取上次游标之后的事件；首次读取回溯 24 小时。返回是否成功。 */
    suspend fun refresh(context: Context): Boolean {
        val appContext = context.applicationContext
        val usm = appContext.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
        if (usm == null) {
            available = false
            lastError = "系统不提供 UsageStatsManager"
            return false
        }

        val now = System.currentTimeMillis()
        if (cursorMs <= 0L) cursorMs = now - INITIAL_LOOKBACK_MS
        val since = cursorMs.coerceAtLeast(now - MAX_LOOKBACK_MS)

        var events = query(usm, since, now)
        if (events == null && !grantTried) {
            // 首次拿不到数据，多半是没授权：用 shell 给自己授一次权再试
            grantTried = true
            grant(appContext)
            events = query(usm, since, now)
        }
        if (events == null) {
            available = false
            lastError = "未获得使用记录权限（GET_USAGE_STATS），后台提醒已暂停"
            return false
        }

        val event = UsageEvents.Event()
        var resumed = 0
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            if (event.eventType == UsageEvents.Event.ACTIVITY_RESUMED) {
                val pkg = event.packageName ?: continue
                val cur = lastResume[pkg] ?: 0L
                if (event.timeStamp > cur) lastResume[pkg] = event.timeStamp
                resumed++
            }
        }
        cursorMs = now
        available = true
        lastError = ""
        prune(now)
        Log.i(TAG, "usage 事件读取成功: since=$since resumed=$resumed 累计包数=${lastResume.size}")
        return true
    }

    private fun query(usm: UsageStatsManager, since: Long, now: Long): UsageEvents? = try {
        usm.queryEvents(since, now)
    } catch (t: Throwable) {
        Log.w(TAG, "queryEvents 失败: ${t.javaClass.simpleName}: ${t.message}")
        null
    }

    private suspend fun grant(context: Context) {
        val result = ExecutorClient.get(context).grantUsageStats(context.packageName)
        Log.i(
            TAG,
            "授予 GET_USAGE_STATS: ${
                result.getOrNull()?.trim()?.ifBlank { "成功" } ?: result.exceptionOrNull()?.message
            }"
        )
    }

    /** 清掉超过保留期的记录，避免长时间运行后 map 无限增长。 */
    private fun prune(now: Long) {
        if (lastResume.size < 500) return
        val cutoff = now - MAX_LOOKBACK_MS
        val it = lastResume.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value < cutoff) it.remove()
        }
    }
}
