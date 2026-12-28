package com.appguard.app.engine

import android.Manifest
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.appguard.app.engine.adb.AdbConnection
import com.appguard.app.engine.adb.AdbKey
import com.appguard.app.engine.adb.AdbMdns
import com.appguard.app.engine.adb.AdbPairingClient
import com.appguard.app.util.Notifications
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 应用内无线调试自动引导服务（黑阈式免电脑配对的最后一环）。
 *
 * 状态机：
 * 1. 守护进程未启动 → 显示「守护进程未连接」通知，点击（或自动）开始搜索本机 mDNS 无线调试服务；
 * 2. 未配对且发现 `_adb-tls-pairing._tcp`（用户打开了「使用配对码配对设备」）
 *    → 只弹出带 RemoteInput 输入框的通知，让用户输入 6 位配对码；
 *    发现阶段绝不连接配对端口，避免打断系统配对会话导致配对码轮换/弹窗循环；
 * 3. 用户提交配对码后才连接配对端口完成 SPAKE2 + TLS 1.3 配对，保存本机 ADB 身份，
 *    再发现 `_adb-tls-connect._tcp`，通过 ADB shell 流启动 PIE 守护进程 appguardd；
 * 4. 已配对（含重启后）→ 发现连接端口即自动启动守护进程，无需再次输入配对码。
 */
class WirelessAdbService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var mdns: AdbMdns? = null
    private lateinit var executor: ExecutorClient

    /** 防止重复 startForegroundService 把 mDNS 发现反复重启，干扰系统配对界面。 */
    private var searchRunning = false

    override fun onCreate() {
        super.onCreate()
        executor = ExecutorClient.get(this)
        Notifications.ensureChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(Notifications.ID_FOREGROUND, Notifications.wirelessSearch(this))
        when (intent?.action) {
            ACTION_START_SEARCH -> startSearch()
            ACTION_OPEN_DEVELOPER -> {
                Notifications.cancel(this, Notifications.ID_WIRELESS_SEARCH)
                val devIntent = Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { startActivity(devIntent) }
            }
            ACTION_CANCEL_PAIR -> {
                Notifications.cancel(this, Notifications.ID_WIRELESS_PAIR)
                searchRunning = false
                mdns?.stop()
                mdns = null
                startSearch()
            }
            ACTION_PAIR -> {
                val port = intent.getIntExtra(EXTRA_PAIRING_PORT, -1)
                val code = intent.getStringExtra(EXTRA_PAIRING_CODE).orEmpty()
                if (port > 0 && code.length == 6) {
                    pairAndLaunch(port, code)
                } else {
                    showError("请输入 6 位数字配对码，并重新点击「配对并启动」")
                }
            }
            else -> startSearch()
        }
        return START_NOT_STICKY
    }

    /** 开始搜索：守护进程已在线则直接收工；已配对则先尝试连接端口自动拉起，否则搜索配对服务。 */
    private fun startSearch() {
        if (searchRunning) return
        scope.launch {
            if (executor.isReady() || executor.bind()) {
                finishSuccess()
                return@launch
            }
            // Android 17+ 必须先拿到本地网络权限，否则 NsdManager 会被系统的
            // 「Choose a device to connect」设备选择器拦截，一直转圈无法发现配对服务
            if (Build.VERSION.SDK_INT >= 37 &&
                checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED
            ) {
                Notifications.show(
                    this@WirelessAdbService,
                    Notifications.ID_WIRELESS_SEARCH,
                    Notifications.localNetworkPermission(this@WirelessAdbService)
                )
                return@launch
            }
            searchRunning = true
            if (AdbKey.isPaired(this@WirelessAdbService)) {
                // 已配对时先静默搜索连接端口，避免多余弹出「搜索无线调试」通知
                searchConnect(fallbackToPairing = true)
            } else {
                searchPairing()
            }
        }
    }

    /** 搜索 `_adb-tls-connect._tcp`，找到后通过 ADB shell 自动拉起守护进程。 */
    private fun searchConnect(fallbackToPairing: Boolean) {
        mdns?.stop()
        mdns = AdbMdns(this).apply {
            discover(AdbMdns.SERVICE_CONNECT, 20_000L, object : AdbMdns.Callback {
                override fun onFound(port: Int) {
                    scope.launch { launchDaemon(port) }
                }

                override fun onTimeout() {
                    if (fallbackToPairing) {
                        searchPairing()
                    } else {
                        showError("未找到无线调试连接端口，请确认已开启无线调试")
                    }
                }
            })
        }
    }

    /** 搜索 `_adb-tls-pairing._tcp`，发现后弹出配对码输入框通知；期间不触碰配对端口。 */
    private fun searchPairing() {
        Notifications.show(
            this@WirelessAdbService,
            Notifications.ID_WIRELESS_SEARCH,
            Notifications.wirelessSearch(this@WirelessAdbService)
        )
        mdns?.stop()
        mdns = AdbMdns(this).apply {
            // 给用户留出打开开发者选项 → 无线调试 → 使用配对码配对设备的时间
            discover(AdbMdns.SERVICE_PAIRING, 300_000L, object : AdbMdns.Callback {
                override fun onFound(port: Int) {
                    Notifications.cancel(this@WirelessAdbService, Notifications.ID_WIRELESS_SEARCH)
                    Notifications.show(
                        this@WirelessAdbService,
                        Notifications.ID_WIRELESS_PAIR,
                        Notifications.wirelessPairInput(this@WirelessAdbService, port)
                    )
                }

                override fun onTimeout() {
                    showError("未发现配对服务，请打开「开发者选项 → 无线调试 → 使用配对码配对设备」")
                }
            })
        }
    }

    /** 使用用户输入的 6 位配对码完成无线配对，然后自动查找连接端口并启动守护进程。 */
    private fun pairAndLaunch(port: Int, code: String) {
        mdns?.stop()
        mdns = null
        Notifications.cancel(this, Notifications.ID_WIRELESS_PAIR)
        Notifications.show(this, Notifications.ID_WIRELESS_SEARCH, Notifications.wirelessSearch(this))
        scope.launch {
            try {
                val guid = withContext(Dispatchers.IO) {
                    AdbPairingClient.pair("127.0.0.1", port, code, AdbKey.get(this@WirelessAdbService))
                }
                AdbKey.markPaired(this@WirelessAdbService, guid)
                Log.i(TAG, "无线调试配对成功: $guid")
                searchConnect(fallbackToPairing = false)
            } catch (t: Throwable) {
                Log.w(TAG, "配对失败", t)
                // 配对失败后 adbd 已结束本次配对会话并轮换配对码，不能立刻重新搜索，
                // 否则会不断发现新会话又立刻失败，造成系统配对弹窗循环。等用户手动重试。
                showError("${t.message ?: "配对失败"}，请重新打开「使用配对码配对设备」后再试")
            }
        }
    }

    /** 通过已配对的 ADB TLS 连接执行 PIE 守护进程启动命令，并验证回环通道可用。 */
    private suspend fun launchDaemon(port: Int) {
        try {
            val output = withContext(Dispatchers.IO) {
                AdbConnection.connect("127.0.0.1", port, AdbKey.get(this@WirelessAdbService)).use { conn ->
                    conn.exec(executor.remoteShellCommand(), timeoutMs = 25_000L)
                }
            }
            Log.i(TAG, "appguardd 启动命令输出: ${output.trim().take(300)}")
            if (executor.bind()) {
                finishSuccess()
            } else {
                showError("守护进程启动失败：${executor.lastError.ifBlank { "未知原因" }}")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "ADB 连接/启动守护进程失败", t)
            // 只有明确认证被拒（设备端撤销了授权）才清除配对状态；
            // 其它临时失败（命令超时、守护进程启动失败）不应强制用户重新配对。
            val msg = t.message.orEmpty()
            val authRejected = msg.contains("设备拒绝了本机 ADB 密钥") ||
                msg.contains("CERTIFICATE_REQUIRED") ||
                msg.contains("bad_certificate") ||
                msg.contains("unknown_ca")
            if (authRejected && AdbKey.isPaired(this@WirelessAdbService)) {
                AdbKey.reset(this@WirelessAdbService)
                showError("无线调试授权已失效，请重新打开「使用配对码配对设备」进行配对")
            } else {
                showError("ADB 连接失败：${msg.ifBlank { "未知错误" }}")
            }
        }
    }

    private fun showError(message: String) {
        searchRunning = false
        mdns?.stop()
        mdns = null
        Notifications.cancel(this, Notifications.ID_WIRELESS_SEARCH)
        Notifications.cancel(this, Notifications.ID_WIRELESS_PAIR)
        Notifications.show(this, Notifications.ID_WIRELESS_ERROR, Notifications.wirelessError(this, message))
    }

    private fun finishSuccess() {
        searchRunning = false
        mdns?.stop()
        mdns = null
        Notifications.cancel(this, Notifications.ID_SHIZUKU_LOST)
        Notifications.cancel(this, Notifications.ID_WIRELESS_SEARCH)
        Notifications.cancel(this, Notifications.ID_WIRELESS_PAIR)
        Notifications.cancel(this, Notifications.ID_WIRELESS_ERROR)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        mdns?.stop()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "AppGuard-WirelessAdb"
        const val ACTION_START_SEARCH = "com.appguard.app.action.START_WIRELESS_SEARCH"
        const val ACTION_OPEN_DEVELOPER = "com.appguard.app.action.OPEN_DEVELOPER_OPTIONS"
        const val ACTION_CANCEL_PAIR = "com.appguard.app.action.CANCEL_WIRELESS_PAIR"
        const val ACTION_PAIR = "com.appguard.app.action.WIRELESS_PAIR"
        const val EXTRA_PAIRING_PORT = "pairing_port"
        const val EXTRA_PAIRING_CODE = "pairing_code"

        fun startSearchIntent(context: Context): Intent =
            Intent(context, WirelessAdbService::class.java).apply { action = ACTION_START_SEARCH }

        fun openDeveloperIntent(context: Context): Intent =
            Intent(context, WirelessAdbService::class.java).apply { action = ACTION_OPEN_DEVELOPER }

        fun start(context: Context) {
            context.startForegroundService(startSearchIntent(context))
        }

        /** 本地网络权限被拒绝：提示用户去设置里手动授予。 */
        fun showPermissionDenied(context: Context) {
            Notifications.cancel(context, Notifications.ID_WIRELESS_SEARCH)
            Notifications.show(
                context,
                Notifications.ID_WIRELESS_ERROR,
                LocalNetworkPermissionActivity.deniedNotification(context)
            )
        }

        fun cancelPairIntent(context: Context): Intent =
            Intent(context, WirelessAdbService::class.java).apply { action = ACTION_CANCEL_PAIR }

        fun submitPairingCode(context: Context, port: Int, code: String) {
            val intent = Intent(context, WirelessAdbService::class.java).apply {
                action = ACTION_PAIR
                putExtra(EXTRA_PAIRING_PORT, port)
                putExtra(EXTRA_PAIRING_CODE, code)
            }
            context.startForegroundService(intent)
        }
    }
}
