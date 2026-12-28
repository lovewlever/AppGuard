package com.appguard.app.engine.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Collections

/**
 * 通过系统 NsdManager(mDNS/DNS-SD) 发现本机 adbd 发布的无线调试服务：
 *  - `_adb-tls-pairing._tcp`：开发者选项「使用配对码配对设备」界面打开时出现
 *  - `_adb-tls-connect._tcp`：无线调试开启后的连接端口
 *
 * 为防止误连局域网中其它设备，只接受解析地址属于本机网卡的服务。
 * 连接时统一使用 127.0.0.1:<port>。
 *
 * 注意：发现阶段绝不能对配对端口做任何 TCP 连接探测——adbd 的配对会话在
 * 收到一次不完整连接后即判定失败并注销 mDNS 服务、轮换配对码，会导致系统
 * 反复弹出配对对话框。配对端口只在用户提交 6 位配对码后才由 AdbPairingClient 连接。
 */
internal class AdbMdns(private val context: Context) {

    companion object {
        private const val TAG = "AppGuard-Nsd"
        const val SERVICE_PAIRING = "_adb-tls-pairing._tcp"
        const val SERVICE_CONNECT = "_adb-tls-connect._tcp"
    }

    private val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val callbackHandler = Handler(Looper.getMainLooper())
    private var discoverListener: NsdManager.DiscoveryListener? = null
    private var resolveListener: NsdManager.ResolveListener? = null
    private var active = false

    interface Callback {
        fun onFound(port: Int)
        fun onTimeout()
    }

    /** 搜索指定服务类型；找到第一个合法端口即回调 [Callback.onFound]。 */
    fun discover(serviceType: String, timeoutMs: Long, callback: Callback) {
        stop()
        active = true
        Log.d(TAG, "开始发现: $serviceType")
        var found = false

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                Log.d(TAG, "mDNS 发现已启动: $regType")
            }

            override fun onServiceFound(service: NsdServiceInfo) {
                Log.d(TAG, "发现服务: ${service.serviceName} / ${service.serviceType}")
                // NsdServiceInfo.serviceType 在部分 Android 版本带尾部点（_adb-tls-pairing._tcp.）
                if (service.serviceType.trimEnd('.') != serviceType.trimEnd('.') || !active || found) return
                val rl = object : NsdManager.ResolveListener {
                    override fun onResolveFailed(service: NsdServiceInfo, errorCode: Int) {
                        Log.d(TAG, "解析失败: ${service.serviceName}, error=$errorCode")
                        // 本机 mDNS 解析偶尔失败，等下一轮重新发现
                    }

                    override fun onServiceResolved(info: NsdServiceInfo) {
                        Log.d(TAG, "解析成功: ${info.serviceName} host=${info.host} port=${info.port}")
                        if (!active || found) return
                        val host = info.host
                        val port = info.port
                        if (port <= 0 || port > 65535) return
                        // 只认本机 adbd 发布的服务，不尝试连接探测配对端口
                        if (host != null && !isLocalAddress(host)) return
                        found = true
                        callbackHandler.post {
                            if (!active) return@post
                            callback.onFound(port)
                            // 先执行回调再 stop，避免 removeCallbacksAndMessages 把刚 post 的回调清掉
                            stop()
                        }
                    }
                }
                resolveListener = rl
                runCatching { nsd.resolveService(service, rl) }
            }

            override fun onServiceLost(service: NsdServiceInfo) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "启动发现失败: $serviceType, error=$errorCode")
                stop()
                callbackHandler.post { callback.onTimeout() }
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "停止发现失败: $serviceType, error=$errorCode")
            }
        }
        discoverListener = listener
        runCatching { nsd.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener) }

        callbackHandler.postDelayed({
            if (active && !found) {
                stop()
                callback.onTimeout()
            }
        }, timeoutMs)
    }

    fun stop() {
        active = false
        callbackHandler.removeCallbacksAndMessages(null)
        discoverListener?.let { l ->
            runCatching { nsd.stopServiceDiscovery(l) }
        }
        discoverListener = null
        resolveListener = null
    }

    private fun isLocalAddress(addr: InetAddress): Boolean {
        if (addr.isLoopbackAddress) return true
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
                ?: return false
            val list = Collections.list(interfaces)
            list.any { ni ->
                Collections.list(ni.inetAddresses).any { it == addr }
            }
        } catch (_: Throwable) {
            false
        }
    }
}
