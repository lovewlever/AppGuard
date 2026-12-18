package com.appguard.app.engine

/** dumpsys 输出解析（原先在 UserService 里，现在客户端直接解析命令输出）。 */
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

    private fun sanitize(pkg: String): String = pkg.trim().removeSuffix(".")
}
