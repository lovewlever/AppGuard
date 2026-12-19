package com.appguard.app.engine

/** 进程运行状态分类：前台 / 后台 / 缓存 / 未知。 */
enum class RunState(val label: String) {
    FOREGROUND("前台"),
    BACKGROUND("后台"),
    CACHED("缓存"),
    UNKNOWN("未知")
}

/** `dumpsys activity processes` 中的一条进程记录。 */
data class ProcStateInfo(
    val pid: Int,
    val processName: String,
    val packageName: String,
    val procState: Int,
    val procStateLabel: String,
    val adj: Int
)

/** `ps` 输出的进程已运行时长。 */
data class ProcessUptime(
    val pid: Int,
    val processName: String,
    val elapsedMs: Long
)

/** dumpsys / ps 输出解析。 */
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
     * 解析 `dumpsys activity processes` 的进程记录。
     *
     * 典型片段（AOSP）：
     *   ProcessRecord{4a2b1c 1234:com.foo/u0a123}
     *     ...
     *     curAdj=200
     *     curProcState=19  CACHED_EMPTY
     *     repProcState=19
     *
     * 解析不到 curProcState 的记录直接跳过（fail-open），避免把未知状态当成后台。
     */
    fun parseProcessStates(dump: String): List<ProcStateInfo> {
        val result = ArrayList<ProcStateInfo>()
        var pid = -1
        var processName = ""
        var procState = Int.MIN_VALUE
        var procStateLabel = ""
        var adj = Int.MIN_VALUE

        fun flush() {
            if (pid > 0 && processName.isNotEmpty() && procState != Int.MIN_VALUE) {
                result.add(
                    ProcStateInfo(
                        pid = pid,
                        processName = processName,
                        packageName = processName.substringBefore(':'),
                        procState = procState,
                        procStateLabel = procStateLabel,
                        adj = adj
                    )
                )
            }
            pid = -1
            processName = ""
            procState = Int.MIN_VALUE
            procStateLabel = ""
            adj = Int.MIN_VALUE
        }

        for (raw in dump.lines()) {
            val line = raw.trim()
            val header = PROC_RECORD_RE.find(line)
            if (header != null) {
                flush()
                pid = header.groupValues[1].toIntOrNull() ?: -1
                processName = header.groupValues[2]
                continue
            }
            if (pid <= 0) continue
            PROC_STATE_RE.find(line)?.let { m ->
                val value = m.groupValues[2].toIntOrNull()
                if (value != null && procState == Int.MIN_VALUE) {
                    procState = value
                    procStateLabel = m.groupValues[3]
                }
            }
            CUR_ADJ_RE.find(line)?.let { m ->
                adj = m.groupValues[1].toIntOrNull() ?: adj
            }
        }
        flush()
        return result
    }

    /**
     * 解析 `ps -A -o PID,ETIME,NAME` 的输出，每行形如：
     *   1234 03:12:45 com.foo
     *   1234 12:34 com.foo:push
     *   1234 1-02:03:04 com.foo
     * 列顺序由命令参数决定；首列不是数字的行（表头等）直接跳过。
     */
    fun parsePsElapsed(output: String): List<ProcessUptime> {
        val result = ArrayList<ProcessUptime>()
        for (raw in output.lines()) {
            val parts = raw.trim().split(WHITESPACE_RE)
            if (parts.size < 3) continue
            val pid = parts[0].toIntOrNull() ?: continue
            val elapsedMs = parseElapsed(parts[1]) ?: continue
            result.add(ProcessUptime(pid, parts.last(), elapsedMs))
        }
        return result
    }

    /** 把 ActivityManager 的 procState 数值归类成 前台 / 后台 / 缓存。 */
    fun classifyProcState(procState: Int): RunState = when {
        procState < 0 -> RunState.UNKNOWN
        // PERSISTENT / PERSISTENT_UI / TOP / BOUND_TOP
        procState <= 3 -> RunState.FOREGROUND
        // FOREGROUND_SERVICE ... LAST_ACTIVITY：不在缓存但也没有可见界面
        procState <= 15 -> RunState.BACKGROUND
        // CACHED_ACTIVITY ... CACHED_EMPTY
        procState <= 19 -> RunState.CACHED
        else -> RunState.UNKNOWN
    }

    /** 解析 ps 的 etime：[[dd-]hh:]mm:ss，返回毫秒；格式不符返回 null。 */
    private fun parseElapsed(text: String): Long? {
        var t = text.trim()
        var days = 0L
        val dash = t.indexOf('-')
        if (dash > 0) {
            days = t.substring(0, dash).toLongOrNull() ?: return null
            t = t.substring(dash + 1)
        }
        val segments = t.split(':')
        if (segments.size !in 2..3) return null
        val nums = ArrayList<Long>(segments.size)
        for (s in segments) {
            val v = s.toLongOrNull() ?: return null
            nums.add(v)
        }
        val seconds = if (nums.size == 2) {
            nums[0] * 60L + nums[1]
        } else {
            nums[0] * 3600L + nums[1] * 60L + nums[2]
        }
        return (days * 86_400L + seconds) * 1000L
    }

    private val PROC_RECORD_RE = Regex("ProcessRecord\\{\\S+\\s+(\\d+):([^\\s/}]+)")
    private val PROC_STATE_RE = Regex("\\b(curProcState|repProcState|procState)=(-?\\d+)\\s*([A-Z_]+)?")
    private val CUR_ADJ_RE = Regex("\\bcurAdj=(-?\\d+)")
    private val WHITESPACE_RE = Regex("\\s+")

    private fun sanitize(pkg: String): String = pkg.trim().removeSuffix(".")
}
