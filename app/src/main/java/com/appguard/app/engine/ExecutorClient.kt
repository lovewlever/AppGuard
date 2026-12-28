package com.appguard.app.engine

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 主进程侧封装：通过回环 TCP（127.0.0.1:39345）连接原生守护进程 appguardd，
 * 由守护进程以 shell (uid 2000) 身份执行 pm / dumpsys / ps / appops 等命令。
 *
 * 协议与鉴权：
 * - 首次运行生成 256-bit 随机 hex token，持久化到 SharedPreferences 并写入
 *   /data/local/tmp/appguardd.token；启动脚本通过 `--token-file` 传给 appguardd。
 * - 每次请求携带 `AUTH <token> CMD <base64(cmd)>\n`，防止本机其他应用冒充调用。
 *
 * 断连检测：
 * - 区分「传输层失败」（守护进程退出/超时/鉴权失败）与「命令非零退出码」。
 *   传输层失败时自动将 [ready] 置为 false 并通知监听器，使前台服务弹出断连提醒。
 */
class ExecutorClient private constructor(private val context: Context) {

    private val bindMutex = Mutex()
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val listeners = CopyOnWriteArrayList<(Boolean) -> Unit>()

    @Volatile
    private var ready: Boolean = false

    /** 最近一次失败原因（供 UI 显示具体问题）。 */
    @Volatile
    var lastError: String = ""
        private set

    fun addConnectionListener(l: (Boolean) -> Unit) {
        listeners.addIfAbsent(l)
    }

    fun removeConnectionListener(l: (Boolean) -> Unit) {
        listeners.remove(l)
    }

    /** 是否已取得可用的 shell 执行能力。 */
    fun isReady(): Boolean = ready

    /**
     * 获取或生成守护进程鉴权 token（64 位十六进制 = 256 bit）。
     */
    fun getOrCreateToken(): String {
        val existing = prefs.getString(KEY_TOKEN, null)
        if (!existing.isNullOrBlank() && existing.length >= 32) return existing
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        val hex = bytes.joinToString("") { "%02x".format(it) }
        prefs.edit().putString(KEY_TOKEN, hex).apply()
        return hex
    }

    /**
     * 连接守护进程并试执行一次探测命令确认通道与鉴权可用。
     * 并发安全：通过 [bindMutex] 串行化，多个调用方同时进入也只会真正探测一次。
     */
    suspend fun bind(): Boolean = bindMutex.withLock {
        if (ready) {
            log(Log.INFO, "bind: 已连接，跳过")
            return@withLock true
        }

        // 直接探测运行中的守护进程；不在 app 进程里强写 /data/local/tmp（shell 所属文件会 EACCES）
        try {
            val out = execShell("id", timeoutMs = 5000L)
            log(Log.INFO, "bind: 探测成功 -> ${out.trim().replace("\n", " ")}")
        } catch (t: Throwable) {
            val msg = "${t.javaClass.simpleName}: ${t.message}"
            lastError = "守护进程未连接: $msg（请先执行 adb 启动命令）"
            log(Log.ERROR, "bind 失败: $lastError", t)
            markDisconnected(lastError)
            return@withLock false
        }

        ready = true
        lastError = ""
        log(Log.INFO, "bind 成功: appguardd 已就绪")
        notifyListeners(true)
        true
    }

    fun unbind() {
        markDisconnected("")
    }

    suspend fun disableApp(pkg: String): Result<String> = runCatchingShell {
        requireValidPackageName(pkg)
        execShell("pm disable-user --user 0 $pkg")
    }

    suspend fun enableApp(pkg: String): Result<String> = runCatchingShell {
        requireValidPackageName(pkg)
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
     * 读取进程已运行时长。先试 ETIME，失败再试 ELAPSED。
     */
    suspend fun processUptimes(): Result<List<ProcessUptime>> = runCatchingShell {
        val out = try {
            execShell("ps -A -o PID,ETIME,NAME", timeoutMs = 8000L)
        } catch (t: CommandFailedException) {
            log(Log.WARN, "ps ETIME 不可用，尝试 ELAPSED: ${t.message}")
            execShell("ps -A -o PID,ELAPSED,NAME", timeoutMs = 8000L)
        }
        ShellParsers.parsePsElapsed(out)
    }

    /** 用 shell 身份给自己授予「使用记录」权限（appops）。 */
    suspend fun grantUsageStats(pkg: String): Result<String> = runCatchingShell {
        requireValidPackageName(pkg)
        execShell("appops set $pkg GET_USAGE_STATS allow", timeoutMs = 5000L)
    }

    /**
     * 生成给用户执行的 adb 启动命令。
     * 现代 Android 默认 extractNativeLibs=false（libappguardd.so 留在 base.apk 内不解压），
     * 因此优先尝试从 nativeLibraryDir 复制，不存在时用 unzip -p 从 base.apk 提取。
     * 同时在启动前清理并确认旧进程已退出，避免旧实例仍占用 39345，
     * 使新 token 被旧实例拒绝而表现为“鉴权失败”。
     */
    fun launcherCommand(): String = "adb shell \"${remoteShellCommand()}\""

    /**
     * 直接在 adbd shell 通道执行的守护进程启动命令（不含 `adb shell` 外壳）。
     * 供应用内无线调试配对成功后，通过 ADB shell 流一键拉起 PIE 守护进程。
     */
    fun remoteShellCommand(): String {
        val token = getOrCreateToken()
        val nativeLib = "${context.applicationInfo.nativeLibraryDir}/libappguardd.so"
        val apkPath = context.applicationInfo.sourceDir
        val abi = android.os.Build.SUPPORTED_ABIS.firstOrNull {
            it == "arm64-v8a" || it == "armeabi-v7a"
        } ?: "arm64-v8a"
        val entry = "lib/$abi/libappguardd.so"
        // 不吞掉“旧进程未退出”：无线 ADB 与电脑 adb 都走这一条命令，
        // 若继续启动，新守护进程会因端口仍被旧实例占用而在后台退出，
        // 客户端却会连接到旧 token 的实例。
        val stopPrevious = "if pidof appguardd >/dev/null 2>&1; then " +
            "echo '[0/3] stopping previous appguardd...' && " +
            "pkill -TERM -x appguardd 2>/dev/null || true; " +
            "i=0; while pidof appguardd >/dev/null 2>&1; do " +
            "i=\$((i + 1)); if [ \"\$i\" -ge 50 ]; then " +
            "echo 'previous appguardd did not exit' >&2; exit 1; fi; sleep 0.1; " +
            "done; fi; "
        return stopPrevious +
            "echo '[1/3] extracting...' && " +
            "(cp '$nativeLib' $DAEMON_BIN.new 2>/dev/null || unzip -p '$apkPath' '$entry' > $DAEMON_BIN.new) " +
            "&& chmod 755 $DAEMON_BIN.new " +
            "&& mv -f $DAEMON_BIN.new $DAEMON_BIN " +
            "&& echo '[2/3] writing token...' " +
            "&& printf '%s\\n' '$token' > $DAEMON_TOKEN " +
            "&& chmod 600 $DAEMON_TOKEN " +
            "&& echo '[3/3] starting appguardd...' " +
            "&& $DAEMON_BIN --token-file $DAEMON_TOKEN"
    }

    /** 尝试将二进制、token 文件和启动脚本准备到 /data/local/tmp。 */
    fun ensureDaemonBinary(): Boolean = try {
        val dir = File(DAEMON_DIR)
        if (!dir.exists()) dir.mkdirs()
        val target = File(DAEMON_BIN)

        val libDir = File(context.applicationInfo.nativeLibraryDir)
        val src = File(libDir, "libappguardd.so")
        if (src.exists() && (!target.exists() || src.length() != target.length())) {
            src.copyTo(target, overwrite = true)
            target.setExecutable(true, false)
        }
        if (!target.exists()) {
            Log.w(TAG, "未找到 native 可执行文件 $src（nativeLibraryDir=$libDir）")
            return false
        }

        val token = getOrCreateToken()
        val tokenFile = File(DAEMON_TOKEN)
        tokenFile.writeText("$token\n")
        tokenFile.setReadable(true, false)

        val script = File(DAEMON_DIR, "appguardd.sh")
        val scriptBody = buildString {
            appendLine("#!/system/bin/sh")
            appendLine("# AppGuard 守护进程启动脚本")
            appendLine("B=$DAEMON_BIN")
            appendLine("T=$DAEMON_TOKEN")
            appendLine("if [ ! -x \"\$B\" ]; then")
            appendLine("  echo \"appguardd 二进制不存在，请使用 App 内显示的完整 adb 启动命令\" >&2")
            appendLine("  exit 1")
            appendLine("fi")
            appendLine("if [ ! -r \"\$T\" ]; then")
            appendLine("  echo \"appguardd token 文件不存在，请先打开一次 AppGuard\" >&2")
            appendLine("  exit 1")
            appendLine("fi")
            appendLine("exec \"\$B\" --token-file \"\$T\"")
        }
        script.writeText(scriptBody)
        script.setExecutable(true, false)
        true
    } catch (t: Throwable) {
        Log.e(TAG, "准备守护进程文件失败", t)
        false
    }

    private fun requireValidPackageName(pkg: String) {
        if (!PKG_NAME_REGEX.matches(pkg)) {
            throw IllegalArgumentException("非法包名: $pkg")
        }
    }

    private inline fun <T> runCatchingShell(block: () -> T): Result<T> {
        if (!ready) {
            log(Log.WARN, "调用失败: ready=$ready, lastError=$lastError")
            return Result.failure(IllegalStateException(lastError.ifBlank { "守护进程不可用" }))
        }
        return try {
            Result.success(block())
        } catch (t: TransportException) {
            log(Log.WARN, "守护进程通信中断: ${t.message}")
            markDisconnected("守护进程连接已断开: ${t.message}")
            Result.failure(t)
        } catch (t: Throwable) {
            log(Log.WARN, "调用异常: ${t.javaClass.simpleName}: ${t.message}")
            Result.failure(t)
        }
    }

    private fun markDisconnected(reason: String) {
        val wasReady = ready
        ready = false
        lastError = reason
        if (wasReady) {
            notifyListeners(false)
        }
    }

    private fun notifyListeners(connected: Boolean) {
        for (l in listeners) {
            runCatching { l(connected) }
        }
    }

    /** 通过回环 TCP 把鉴权后的命令发给守护进程并读取结果（强制在 Dispatchers.IO 执行）。 */
    private suspend fun execShell(command: String, timeoutMs: Long = 8000L): String =
        withContext(Dispatchers.IO) {
            val token = getOrCreateToken()
            val cmdB64 = Base64.getEncoder().encodeToString(command.toByteArray(Charsets.UTF_8))
            val request = "AUTH $token CMD $cmdB64\n"
            execShellViaTcp(request, timeoutMs)
        }

    /** 通过 TCP 连接守护进程（监听 127.0.0.1:LISTEN_PORT）。 */
    private suspend fun execShellViaTcp(request: String, timeoutMs: Long): String {
        val sock = Socket()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            try {
                sock.connect(InetSocketAddress("127.0.0.1", LISTEN_PORT), 2000)
                break
            } catch (t: IOException) {
                if (System.currentTimeMillis() >= deadline) {
                    runCatching { sock.close() }
                    throw TransportException("连接守护进程超时（127.0.0.1:$LISTEN_PORT）", t)
                }
                delay(30)
            }
        }
        return sock.use { s ->
            try {
                s.soTimeout = timeoutMs.toInt().coerceAtLeast(1000)
                val out = s.getOutputStream()
                out.write(request.toByteArray(Charsets.UTF_8))
                out.flush()

                val line = readLineUtf8(s.getInputStream())
                if (line.isNullOrEmpty()) {
                    throw TransportException("守护进程无响应")
                }
                val space = line.indexOf(' ')
                if (space < 0) {
                    throw TransportException("守护进程返回格式错误")
                }
                val status = line.substring(0, space)
                val b64 = line.substring(space + 1)
                val decoded = String(Base64.getDecoder().decode(b64), Charsets.UTF_8)
                if (status == "OK") {
                    decoded
                } else {
                    if (decoded == "unauthorized") {
                        throw TransportException("守护进程鉴权失败（token 不匹配，请重新执行 adb 启动命令）")
                    }
                    throw CommandFailedException("命令执行失败: ${decoded.trim().take(300)}")
                }
            } catch (e: IOException) {
                throw TransportException("读写守护进程失败: ${e.message}", e)
            } catch (e: IllegalArgumentException) {
                throw TransportException("守护进程返回 base64 无效", e)
            }
        }
    }

    private fun readLineUtf8(input: java.io.InputStream): String? {
        val baos = ByteArrayOutputStream(1024)
        val buf = ByteArray(1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            var nlIndex = -1
            for (i in 0 until n) {
                if (buf[i] == '\n'.code.toByte()) {
                    nlIndex = i
                    break
                }
            }
            if (nlIndex >= 0) {
                baos.write(buf, 0, nlIndex)
                break
            } else {
                baos.write(buf, 0, n)
                if (baos.size() > MAX_RESPONSE_B64_BYTES) {
                    throw TransportException("守护进程响应超过上限")
                }
            }
        }
        return if (baos.size() == 0) null else baos.toString(Charsets.UTF_8.name())
    }

    private class TransportException(message: String, cause: Throwable? = null) :
        IOException(message, cause)

    private class CommandFailedException(message: String) : RuntimeException(message)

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
    fun recentLogs(): List<String> = synchronized(logs) { logs.toList() }

    companion object {
        private const val TAG = "AppGuard-Daemon"
        private const val PREFS_NAME = "appguard_daemon"
        private const val KEY_TOKEN = "auth_token"
        private const val MAX_LOGS = 60
        private const val MAX_RESPONSE_B64_BYTES = 8 * 1024 * 1024
        private val TIME_FMT = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        private val PKG_NAME_REGEX = Regex("^[a-zA-Z0-9_]+(\\.[a-zA-Z0-9_]+)*$")

        /** 守护进程二进制与脚本所在目录（shell 与 app 均可读写）。 */
        private const val DAEMON_DIR = "/data/local/tmp"
        private const val DAEMON_BIN = "$DAEMON_DIR/appguardd"
        private const val DAEMON_TOKEN = "$DAEMON_DIR/appguardd.token"

        /** 守护进程监听的回环 TCP 端口（与 appguardd.c 中的 DEFAULT_LISTEN_PORT 一致）。 */
        private const val LISTEN_PORT = 39345

        @Volatile
        private var INSTANCE: ExecutorClient? = null

        fun get(context: Context): ExecutorClient = INSTANCE ?: synchronized(this) {
            INSTANCE ?: ExecutorClient(context.applicationContext).also { INSTANCE = it }
        }
    }
}
