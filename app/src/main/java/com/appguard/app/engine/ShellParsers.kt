package com.appguard.app.engine

/** EventLog 中的进程启动事件（am_proc_start）。 */
data class ProcStartEvent(
    val tsMs: Long,
    val processName: String,
    /** activity / service / broadcast / contentprovider ... */
    val type: String,
    val component: String
)

/** EventLog 中的 Activity 创建事件（am_create_activity），用于获取调用方包名。 */
data class ActivityCreateEvent(
    val tsMs: Long,
    val packageName: String,
    val callingPackage: String
)

data class EventLogBatch(
    val maxTsMs: Long,
    val procStarts: List<ProcStartEvent>,
    val activityCreates: List<ActivityCreateEvent>
)

/** dumpsys / logcat 输出解析。 */
object ShellParsers {

    /** 从 dumpsys activity activities 解析当前前台包名。 */
    fun parseForeground(dumps: String): String {
        val pkgPattern = "([a-zA-Z0-9_]+(?:\\.[a-zA-Z0-9_]+)+)/"
        val lines = dumps.lines()
        // 优先 topResumedActivity（Android 12+ 最准确）
        for (line in lines) {
            if (line.contains("topResumedActivity", ignoreCase = true)) {
                Regex("topResumedActivity[^\n]*?$pkgPattern").find(line)
                    ?.let { return sanitize(it.groupValues[1]) }
            }
        }
        // 其次 ResumedActivity / mResumedActivity
        for (line in lines) {
            if (line.contains("ResumedActivity", ignoreCase = true)) {
                Regex("ResumedActivity[^\n]*?$pkgPattern").find(line)
                    ?.let { return sanitize(it.groupValues[1]) }
            }
        }
        return ""
    }

    /** 从 dumpsys window 的 mCurrentFocus / mFocusedApp 解析包名（兜底）。 */
    fun parseFocusedWindow(dumps: String): String {
        val regex = Regex("([a-zA-Z0-9_]+(?:\\.[a-zA-Z0-9_]+)+)/[a-zA-Z0-9_.$]+")
        for (line in dumps.lines()) {
            if (line.contains("mCurrentFocus", ignoreCase = true) ||
                line.contains("mFocusedApp", ignoreCase = true)
            ) {
                regex.find(line)?.let { return sanitize(it.groupValues[1]) }
            }
        }
        return ""
    }

    /**
     * 从 dumpsys activity recents 解析最近任务的包名集合。
     *
     * 任务头典型形式（不同 ROM 有差异）：
     *   * Recent #0: Task{e45594d #33990 type=standard A=10552:com.appguard.app}
     *   * Recent #0: Task{... A=com.wechat.chat U=0 ...}
     *   * Recent #1: Task{... type=home I=ginlemon.flowerfree/ginlemon.flower.HomeScreen}
     * 关闭动画/无 recents 时可能为空集合，调用方需做保护。
     */
    fun parseRecents(dumps: String): Set<String> {
        val result = LinkedHashSet<String>()
        val aUidRegex = Regex("\\bA=\\d+:([a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z0-9_]+)+)")
        val aRegex = Regex("\\bA=([a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z0-9_]+)+)")
        val compRegex = Regex("\\bI=([a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z0-9_]+)+)/")
        val componentInfoRegex = Regex("ComponentInfo\\{([a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z0-9_]+)+)/")
        for (line in dumps.lines()) {
            val t = line.trimStart()
            if (!t.startsWith("* Recent #") && !t.startsWith("Recent #")) continue
            aUidRegex.find(line)?.let { result.add(sanitize(it.groupValues[1])) }
            aRegex.find(line)?.let { result.add(sanitize(it.groupValues[1])) }
            compRegex.find(line)?.let { result.add(sanitize(it.groupValues[1])) }
            componentInfoRegex.find(line)?.let { result.add(sanitize(it.groupValues[1])) }
        }
        return result
    }

    /**
     * 解析 `logcat -b events -d -v epoch` 输出。
     *
     * 典型行：
     *   1790000000.123  1234  5678 I am_proc_start: [0,1234,10234,com.foo,service,{com.foo/.Svc}]
     *   1790000000.120  1234  5678 I am_create_activity: [0,com.foo,.Main,Intent{...},...,com.launcher,...]
     */
    fun parseEventLog(output: String): EventLogBatch {
        var maxTs = 0L
        val procStarts = ArrayList<ProcStartEvent>()
        val activityCreates = ArrayList<ActivityCreateEvent>()
        for (line in output.lines()) {
            val ts = parseEpochMs(line) ?: continue
            if (ts > maxTs) maxTs = ts
            val isProcStart = line.contains("am_proc_start")
            val isCreateActivity = line.contains("am_create_activity")
            if (!isProcStart && !isCreateActivity) continue
            val body = extractEventBody(line) ?: continue
            val fields = body.split(',')
            if (isProcStart) {
                // [user, pid, uid, processName, type, component]
                if (fields.size < 5) continue
                val processName = fields[3].trim().removeSurrounding("\"")
                val type = fields[4].trim().removeSurrounding("\"")
                val component = fields.getOrNull(5)?.trim()?.removeSurrounding("\"") ?: ""
                if (processName.isNotBlank()) {
                    procStarts.add(ProcStartEvent(ts, processName, type, component))
                }
            } else {
                // [user, package, activity, intent, flags, callingPackage, callingPid, callingUid, ...]
                if (fields.size < 6) continue
                val pkg = fields[1].trim().removeSurrounding("\"")
                val calling = fields[5].trim().removeSurrounding("\"")
                if (pkg.isNotBlank() && calling.isNotBlank() && calling != "null") {
                    activityCreates.add(ActivityCreateEvent(ts, pkg, calling))
                }
            }
        }
        return EventLogBatch(maxTs, procStarts, activityCreates)
    }

    private fun parseEpochMs(line: String): Long? {
        val m = EPOCH_RE.find(line.trimStart()) ?: return null
        val sec = m.groupValues[1].toLongOrNull() ?: return null
        val frac = m.groupValues[2]
        val millis = frac.take(3).padEnd(3, '0').toLongOrNull() ?: 0L
        return sec * 1000L + millis
    }

    private fun extractEventBody(line: String): String? {
        val start = line.indexOf('[')
        val end = line.lastIndexOf(']')
        if (start < 0 || end <= start) return null
        return line.substring(start + 1, end)
    }

    private val EPOCH_RE = Regex("^(\\d{9,})\\.(\\d+)")

    private fun sanitize(pkg: String): String = pkg.trim().removeSuffix(".")
}
