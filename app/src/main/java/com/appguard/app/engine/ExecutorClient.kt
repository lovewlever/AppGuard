package com.appguard.app.engine

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import rikka.shizuku.Shizuku
import java.lang.reflect.Method
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * 主进程侧封装：通过 Shizuku 服务端的 newProcess 能力执行 shell 命令。
 *
 * 为什么不用 Shizuku 的 UserService：
 * 部分厂商 ROM（MediaTek 机型）在 LoadedApk.makeApplicationInner 里调用了
 * Application.getProcessName().equals(mPackageName)，而 Shizuku 的 UserService
 * 辅助进程里该方法返回 null，导致 shell 进程启动即 NPE 退出（Shizuku 官方 issue #1198/#2648）。
 * newProcess 直接在服务端 Runtime.exec，不需要加载本 APK 的类，可绕开该问题。
 *
 * 连接诊断：所有关键步骤都写入 [recentLogs] 并同步输出到 logcat（tag: AppGuard-Shizuku），
 * 可在 App 设置页「查看连接诊断」直接看到，无需连电脑。
 */
class ExecutorClient private constructor(private val context: Context) {

    @Volatile
    private var ready: Boolean = false

    /** 最近一次失败原因（供 UI 显示具体问题，而不是笼统的"连接失败"）。 */
    @Volatile
    var lastError: String = ""
        private set

    private val listeners = mutableListOf<(Boolean) -> Unit>()

    fun addConnectionListener(l: (Boolean) -> Unit) {
        listeners.add(l)
    }

    fun removeConnectionListener(l: (Boolean) -> Unit) {
        listeners.remove(l)
    }

    /** 是否已取得可用的 shell 执行能力。 */
    fun isReady(): Boolean = ready && pingBinderSafe()

    /**
     * 校验 Shizuku 连接与权限，并试执行一次命令确认执行通道可用。
     * 并发安全：多个调用方同时进入也只会真正探测一次（失败方快速返回）。
     */
    suspend fun bind(): Boolean {
        if (isReady()) {
            log(Log.INFO, "bind: 已连接，跳过")
            return true
        }

        // 权限检查（binder 未就绪时 checkSelfPermission 可能抛异常）
        val permission = try {
            Shizuku.checkSelfPermission()
        } catch (t: Throwable) {
            log(Log.WARN, "checkSelfPermission 异常: ${t.javaClass.simpleName}: ${t.message}")
            PackageManager.PERMISSION_DENIED
        }
        if (permission != PackageManager.PERMISSION_GRANTED) {
            lastError = "Shizuku 权限未授予（checkSelfPermission=$permission）"
            log(Log.WARN, "bind 失败: $lastError")
            notifyListeners(false)
            return false
        }

        if (!pingBinderSafe()) {
            lastError = "Shizuku binder 未就绪（pingBinder=false，服务可能未启动）"
            log(Log.WARN, "bind 失败: $lastError")
            notifyListeners(false)
            return false
        }

        val version = try {
            Shizuku.getVersion()
        } catch (t: Throwable) {
            -1
        }
        log(Log.INFO, "bind: Shizuku 可用, version=$version, uid=${try { Shizuku.getUid() } catch (t: Throwable) { -1 }}")

        // 探测命令:通过 newProcess 执行一条最简单的命令
        try {
            val out = execShell("id", timeoutMs = 5000L)
            log(Log.INFO, "bind: 探测命令成功 -> ${out.trim().replace("\n", " ")}")
        } catch (t: Throwable) {
            val msg = "${t.javaClass.simpleName}: ${t.message}"
            lastError = "命令执行通道不可用: $msg"
            log(Log.ERROR, "bind 失败: $lastError", t)
            notifyListeners(false)
            return false
        }

        ready = true
        lastError = ""
        log(Log.INFO, "bind 成功: shell 执行通道已就绪（newProcess）")
        notifyListeners(true)
        return true
    }

    fun unbind() {
        ready = false
        notifyListeners(false)
    }

    suspend fun disableApp(pkg: String): Result<String> = runCatchingShell {
        // disable-user：保留数据，把组件禁用，桌面图标消失；可随时 pm enable 恢复
        execShell("pm disable-user --user 0 $pkg")
    }

    suspend fun enableApp(pkg: String): Result<String> = runCatchingShell {
        execShell("pm enable --user 0 $pkg")
    }

    suspend fun foregroundPackage(): Result<String> = runCatchingShell {
        val dumps = execShell("dumpsys activity activities")
        val pkg = ShellParsers.parseForeground(dumps)
        if (pkg.isNotEmpty()) return@runCatchingShell pkg
        val window = execShell("dumpsys window")
        ShellParsers.parseFocusedWindow(window)
    }

    suspend fun recentsPackages(): Result<Set<String>> = runCatchingShell {
        val dumps = execShell("dumpsys activity recents")
        ShellParsers.parseRecents(dumps)
    }

    /** 读取所有进程及其状态（curProcState / curAdj），用于区分前台 / 后台 / 缓存。 */
    suspend fun processStates(): Result<List<ProcStateInfo>> = runCatchingShell {
        ShellParsers.parseProcessStates(execShell("dumpsys activity processes", timeoutMs = 12000L))
    }

    /**
     * 读取进程已运行时长。不同 ROM 的 ps 支持的列名不同，
     * 先试 ETIME，失败再试 ELAPSED；都失败时由调用方按「时长未知」处理。
     */
    suspend fun processUptimes(): Result<List<ProcessUptime>> = runCatchingShell {
        val out = try {
            execShell("ps -A -o PID,ETIME,NAME", timeoutMs = 8000L)
        } catch (t: Throwable) {
            log(Log.WARN, "ps ETIME 不可用，尝试 ELAPSED: ${t.message}")
            execShell("ps -A -o PID,ELAPSED,NAME", timeoutMs = 8000L)
        }
        ShellParsers.parsePsElapsed(out)
    }

    /**
     * 用 shell 身份给自己授予「使用记录」权限（appops），无需用户手动进设置页。
     * 用于 UsageStatsManager 读取用户可见启动事件。
     */
    suspend fun grantUsageStats(pkg: String): Result<String> = runCatchingShell {
        execShell("appops set $pkg GET_USAGE_STATS allow", timeoutMs = 5000L)
    }

    private inline fun <T> runCatchingShell(block: () -> T): Result<T> {
        if (!isReady()) {
            log(Log.WARN, "调用失败: ready=$ready, ping=${pingBinderSafe()}, lastError=$lastError")
            return Result.failure(IllegalStateException(lastError.ifBlank { "Shizuku 不可用" }))
        }
        return try {
            Result.success(block())
        } catch (t: Throwable) {
            log(Log.WARN, "调用异常: ${t.javaClass.simpleName}: ${t.message}")
            Result.failure(t)
        }
    }

    /** 通过反射调用 Shizuku 的 private newProcess(cmd, env, dir)。 */
    private fun execShell(command: String, timeoutMs: Long = 8000L): String {
        val method = newProcessMethod
            ?: throw IllegalStateException("当前 Shizuku API 不提供 newProcess")
        val cmd = arrayOf("sh", "-c", "$command 2>&1")
        val process = try {
            method.invoke(null, cmd, null, null) as Process
        } catch (t: java.lang.reflect.InvocationTargetException) {
            val cause = t.cause ?: t
            throw IllegalStateException("newProcess 调用失败: ${cause.javaClass.simpleName}: ${cause.message}", cause)
        }

        // 输出放到独立线程读，避免命令卡住时 readText 永久阻塞
        val output = StringBuilder()
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().use { r ->
                    val buf = CharArray(4096)
                    while (true) {
                        val n = r.read(buf)
                        if (n < 0) break
                        synchronized(output) { output.append(buf, 0, n) }
                    }
                }
            } catch (_: Throwable) {
            }
        }
        reader.isDaemon = true
        reader.start()

        // 自行轮询退出状态：ShizukuRemoteProcess 在进程未退出时抛 IllegalArgumentException
        // （而不是标准 Process 的 IllegalThreadStateException），JDK 默认的带超时 waitFor 不兼容。
        val exitCode = waitForExit(process, timeoutMs)
        if (exitCode == null) {
            try { process.destroy() } catch (_: Throwable) {}
            reader.join(500)
            throw IllegalStateException("命令执行超时（${timeoutMs}ms）: $command")
        }
        reader.join(1000)
        val text = synchronized(output) { output.toString() }
        // 之前忽略退出码会把 pm 执行失败（如 exit=255）当成成功，导致名单状态与实际不一致
        if (exitCode != 0) {
            throw IllegalStateException(
                "命令执行失败(exit=$exitCode): ${text.trim().take(300).ifBlank { command }}"
            )
        }
        return text
    }

    /** 返回进程退出码；超时返回 null。 */
    private fun waitForExit(process: Process, timeoutMs: Long): Int? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            try {
                return process.exitValue()
            } catch (_: IllegalThreadStateException) {
                // 仍在运行，继续等
            } catch (_: IllegalArgumentException) {
                // ShizukuRemoteProcess: process hasn't exited
            } catch (_: Throwable) {
                // 通信异常等：再试一次，由超时兜底
            }
            if (System.currentTimeMillis() >= deadline) return null
            try {
                Thread.sleep(20)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        }
    }

    private fun pingBinderSafe(): Boolean = try {
        Shizuku.pingBinder()
    } catch (t: Throwable) {
        false
    }

    private fun notifyListeners(connected: Boolean) {
        listeners.toList().forEach { runCatching { it(connected) } }
    }

    // ---------- 日志 ----------

    private val logs = ArrayDeque<String>()

    private fun log(level: Int, msg: String, t: Throwable? = null) {
        val line = "${TIME_FMT.format(Date())} $msg"
        synchronized(logs) {
            logs.addLast(line)
            while (logs.size > MAX_LOGS) logs.removeFirst()
        }
        when (level) {
            Log.ERROR -> Log.e(TAG, msg, t)
            Log.WARN -> Log.w(TAG, msg, t)
            else -> Log.i(TAG, msg)
        }
    }

    /** 供 UI 显示的近期连接日志（最新在最后）。 */
    @Synchronized
    fun recentLogs(): List<String> = logs.toList()

    companion object {
        private const val TAG = "AppGuard-Shizuku"
        private const val MAX_LOGS = 60
        private val TIME_FMT = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

        /** Shizuku.newProcess 是 private 方法，这里反射拿到；调用仍需 Shizuku 权限。 */
        private val newProcessMethod: Method? by lazy {
            try {
                Shizuku::class.java.getDeclaredMethod(
                    "newProcess",
                    arrayOf<String>().javaClass,
                    arrayOf<String>().javaClass,
                    String::class.java
                ).apply { isAccessible = true }
            } catch (t: Throwable) {
                Log.e(TAG, "反射获取 Shizuku.newProcess 失败: ${t.message}")
                null
            }
        }

        @Volatile
        private var INSTANCE: ExecutorClient? = null

        fun get(context: Context): ExecutorClient = INSTANCE ?: synchronized(this) {
            INSTANCE ?: ExecutorClient(context.applicationContext).also { INSTANCE = it }
        }
    }
}
