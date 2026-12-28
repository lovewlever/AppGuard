package com.appguard.app.engine.adb

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket

/**
 * 直连 adbd 的 ADB 客户端（不需要 PC 上的 adb 二进制或 adb server）。
 *
 * 无线调试连接端口先以明文交换 A_CNXN / A_STLS，再 TLS 1.3 升级；
 * 升级后 adbd 以配对时保存的 RSA 公钥认证客户端证书，随后可打开 shell 流执行命令。
 */
internal class AdbConnection private constructor(
    private val host: String,
    private val port: Int,
    private val key: AdbKey,
    private var socket: Socket,
    private var input: InputStream,
    private var output: OutputStream
) : Closeable {

    private val incoming = LinkedBlockingQueue<AdbProtocol.Message>()
    private var closed = false
    private var nextLocalId = 1
    private var maxPayload = AdbProtocol.MAX_PAYLOAD
    private var features: Set<String> = emptySet()
    private var readerThread: Thread? = null

    class AdbException(message: String, cause: Throwable? = null) : IOException(message, cause)

    companion object {
        fun connect(host: String, port: Int, key: AdbKey, timeoutMs: Int = 10_000): AdbConnection {
            val sock = Socket()
            sock.tcpNoDelay = true
            sock.soTimeout = timeoutMs
            sock.connect(InetSocketAddress(host, port), timeoutMs)
            val conn = AdbConnection(host, port, key, sock, sock.getInputStream(), sock.getOutputStream())
            runCatching { conn.handshake(timeoutMs) }.onFailure {
                conn.close()
                throw it
            }
            return conn
        }
    }

    private fun send(command: Int, arg0: Int, arg1: Int, payload: ByteArray = ByteArray(0)) {
        synchronized(output) {
            output.write(AdbProtocol.encode(AdbProtocol.Message(command, arg0, arg1, payload)))
            output.flush()
        }
    }

    private fun readMessage(): AdbProtocol.Message {
        val header = readExact(input, AdbProtocol.HEADER_SIZE)
        val h = AdbProtocol.decodeHeader(header)
        val payload = if (h.length > 0) readExact(input, h.length) else ByteArray(0)
        return AdbProtocol.Message(h.command, h.arg0, h.arg1, payload)
    }

    private fun readExact(input: InputStream, size: Int): ByteArray {
        val out = ByteArray(size)
        var off = 0
        while (off < size) {
            val n = input.read(out, off, size - off)
            if (n < 0) throw AdbException("ADB 连接已关闭")
            off += n
        }
        return out
    }

    private fun handshake(timeoutMs: Int) {
        send(
            AdbProtocol.A_CNXN,
            AdbProtocol.A_VERSION,
            AdbProtocol.MAX_PAYLOAD,
            ("host::features=" + AdbProtocol.HOST_FEATURES.joinToString(",")).toByteArray(Charsets.UTF_8)
        )
        var signed = false
        var sentPublicKey = false
        while (true) {
            val m = readMessage()
            when (m.command) {
                AdbProtocol.A_CNXN -> {
                    features = AdbProtocol.parseBanner(m.payload)
                    if (m.arg1 in 1..AdbProtocol.MAX_PAYLOAD) maxPayload = m.arg1
                    break
                }
                AdbProtocol.A_STLS -> {
                    send(AdbProtocol.A_STLS, AdbProtocol.A_STLS_VERSION, 0)
                    val ssl = key.sslContext().socketFactory.createSocket(socket, host, port, true) as SSLSocket
                    ssl.enabledProtocols = arrayOf("TLSv1.3")
                    ssl.soTimeout = timeoutMs
                    ssl.startHandshake()
                    socket = ssl
                    input = ssl.inputStream
                    output = ssl.outputStream
                }
                AdbProtocol.A_AUTH -> {
                    if (m.arg0 != AdbProtocol.AUTH_TOKEN) throw AdbException("未知 A_AUTH 类型: ${m.arg0}")
                    if (!signed) {
                        signed = true
                        send(AdbProtocol.A_AUTH, AdbProtocol.AUTH_SIGNATURE, 0, key.signToken(m.payload))
                    } else if (!sentPublicKey) {
                        sentPublicKey = true
                        send(AdbProtocol.A_AUTH, AdbProtocol.AUTH_RSAPUBLICKEY, 0, (key.publicKeyString + "\u0000").toByteArray(Charsets.UTF_8))
                    } else {
                        throw AdbException("设备拒绝了本机 ADB 密钥")
                    }
                }
                else -> throw AdbException("握手期间收到意外消息: ${AdbProtocol.commandName(m.command)}")
            }
        }
        readerThread = Thread({
            try {
                while (!closed) incoming.put(readMessage())
            } catch (_: Throwable) {
                // 关闭时读线程自然退出
            } finally {
                closed = true
            }
        }, "appguard-adb-reader").apply { isDaemon = true; start() }
    }

    private fun nextMessage(timeoutMs: Long): AdbProtocol.Message =
        incoming.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: throw AdbException("等待 ADB 响应超时")

    /**
     * 执行 shell 命令并返回输出。优先 shell_v2,raw 以获取结构化 stdout/stderr/exitCode；
     * 老设备回退到 shell: 流。
     */
    fun exec(command: String, timeoutMs: Long = 30_000): String {
        val useV2 = "shell_v2" in features
        val service = if (useV2) "shell,v2,raw:$command" else "shell:$command"
        val localId = nextLocalId++
        send(AdbProtocol.A_OPEN, localId, 0, (service + "\u0000").toByteArray(Charsets.UTF_8))

        // 等待 OPEN 的 OKAY（arg1 = localId，arg0 = 远端 stream id）
        var remoteId = -1
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val m = nextMessage(deadline - System.currentTimeMillis())
            if (m.command == AdbProtocol.A_OKAY && m.arg1 == localId) {
                remoteId = m.arg0
                break
            }
            if (m.command == AdbProtocol.A_CLSE && m.arg1 == localId) {
                throw AdbException("设备拒绝服务: ${service.substringBefore(':')}")
            }
        }
        if (remoteId < 0) throw AdbException("打开 shell 流超时")

        val out = StringBuilder()
        val err = StringBuilder()
        var exitCode: Int? = null
        var pending = ByteArray(0)

        while (System.currentTimeMillis() < deadline) {
            val m = nextMessage(deadline - System.currentTimeMillis())
            when (m.command) {
                AdbProtocol.A_WRTE -> {
                    send(AdbProtocol.A_OKAY, localId, remoteId)
                    if (useV2) {
                        pending += m.payload
                        while (pending.size >= 5) {
                            val packetId = pending[0].toInt() and 0xff
                            val len = ByteBuffer.wrap(pending, 1, 4).order(ByteOrder.LITTLE_ENDIAN).int
                            if (len < 0 || pending.size < 5 + len) break
                            val data = pending.copyOfRange(5, 5 + len)
                            pending = pending.copyOfRange(5 + len, pending.size)
                            when (packetId) {
                                1 -> out.append(String(data, Charsets.UTF_8))
                                2 -> err.append(String(data, Charsets.UTF_8))
                                3 -> exitCode = (data.getOrNull(0)?.toInt() ?: 0) and 0xff
                            }
                        }
                        if (exitCode != null) break
                    } else {
                        out.append(String(m.payload, Charsets.UTF_8))
                    }
                }
                AdbProtocol.A_CLSE -> {
                    if (m.arg1 == localId) break
                }
            }
        }

        send(AdbProtocol.A_CLSE, localId, remoteId)
        val combined = out.toString() + err.toString()
        if (exitCode != null && exitCode != 0) {
            throw AdbException("shell 命令退出码 $exitCode: ${combined.take(300)}")
        }
        return combined
    }

    override fun close() {
        closed = true
        runCatching { socket.close() }
        readerThread?.interrupt()
    }
}
