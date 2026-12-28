package com.appguard.app.engine.adb

import org.conscrypt.Conscrypt
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLSocket

/**
 * Android 11+ 无线调试配对客户端（对应 AOSP `adb/client/pairing/pairing_client.cpp`）。
 *
 * 流程：
 * 1. TLS 1.3 连接配对端口（双方自签证书，信任由配对码而非 PKI 建立）；
 * 2. 通过 TLS exporter 导出 64 字节密钥材料，与 6 位配对码拼接作为 SPAKE2 口令；
 * 3. SPAKE2 交换 32 字节消息，派生 AES-128-GCM 密钥；
 * 4. 加密交换 PeerInfo：发送本机 RSA 公钥，接收设备 GUID。
 *    配对码错误时 adbd 解密失败并断开连接。
 */
internal object AdbPairingClient {

    private val CLIENT_NAME = "adb pair client\u0000".toByteArray(Charsets.US_ASCII)
    private val SERVER_NAME = "adb pair server\u0000".toByteArray(Charsets.US_ASCII)
    private const val EXPORT_LABEL = "adb-label\u0000"
    private const val EXPORT_LENGTH = 64
    private const val PACKET_VERSION = 1
    private const val PACKET_SPAKE2_MSG = 0
    private const val PACKET_PEER_INFO = 1
    private const val PEER_INFO_SIZE = 8192
    private const val PEER_RSA_PUB_KEY = 0
    private const val PEER_DEVICE_GUID = 1
    private const val HKDF_INFO = "adb pairing_auth aes-128-gcm key"

    class PairingException(message: String, cause: Throwable? = null) : Exception(message, cause)

    /** 使用 6 位配对码与设备配对，返回设备 GUID；失败时抛出 [PairingException]。 */
    fun pair(host: String, port: Int, code: String, key: AdbKey, timeoutMs: Int = 20_000): String {
        val cleanCode = code.trim()
        require(cleanCode.length == 6 && cleanCode.all { it.isDigit() }) { "配对码必须为 6 位数字" }

        val socket = key.sslContext().socketFactory.createSocket() as SSLSocket
        socket.enabledProtocols = arrayOf("TLSv1.3")
        socket.soTimeout = timeoutMs
        try {
            socket.connect(InetSocketAddress(host, port), timeoutMs)
            socket.startHandshake()

            // TLS 1.3 exporter 把配对码绑定到当前 TLS 会话，防止离线爆破/重放
            val ekm = Conscrypt.exportKeyingMaterial(socket, EXPORT_LABEL, null, EXPORT_LENGTH)
            val password = cleanCode.toByteArray(Charsets.US_ASCII) + ekm
            val spake = Spake2(password, CLIENT_NAME, SERVER_NAME)

            writePacket(socket.outputStream, PACKET_SPAKE2_MSG, spake.message)
            val theirs = readPacket(socket.inputStream)
            if (theirs.first != PACKET_SPAKE2_MSG) {
                throw PairingException("配对协议错误：期望 SPAKE2 消息")
            }
            val cipher = PairingCipher(spake.finish(theirs.second))

            writePacket(socket.outputStream, PACKET_PEER_INFO, cipher.encrypt(encodePeerInfo(PEER_RSA_PUB_KEY, key.publicKeyString)))
            val reply = try {
                readPacket(socket.inputStream)
            } catch (t: Throwable) {
                throw PairingException("配对码错误或已过期，请重新获取配对码", t)
            }
            if (reply.first != PACKET_PEER_INFO) throw PairingException("配对协议错误：期望 PeerInfo")
            val peer = try {
                decodePeerInfo(cipher.decrypt(reply.second))
            } catch (t: Throwable) {
                throw PairingException("配对码错误或已过期，请重新获取配对码", t)
            }
            if (peer.first != PEER_DEVICE_GUID) throw PairingException("设备未返回 GUID")
            return peer.second
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun writePacket(out: OutputStream, type: Int, payload: ByteArray) {
        val h = ByteBuffer.allocate(6).order(ByteOrder.BIG_ENDIAN)
        h.put(PACKET_VERSION.toByte())
        h.put(type.toByte())
        h.putInt(payload.size)
        out.write(h.array())
        out.write(payload)
        out.flush()
    }

    private fun readPacket(input: InputStream): Pair<Int, ByteArray> {
        val h = readExact(input, 6)
        val version = h[0].toInt() and 0xff
        val type = h[1].toInt() and 0xff
        val size = ByteBuffer.wrap(h, 2, 4).order(ByteOrder.BIG_ENDIAN).int
        if (version != PACKET_VERSION) throw PairingException("不支持的配对包版本: $version")
        if (size <= 0 || size > PEER_INFO_SIZE * 2) throw PairingException("配对包长度非法: $size")
        return type to readExact(input, size)
    }

    private fun readExact(input: InputStream, size: Int): ByteArray {
        val out = ByteArray(size)
        var off = 0
        while (off < size) {
            val n = input.read(out, off, size - off)
            if (n < 0) throw PairingException("配对连接提前关闭")
            off += n
        }
        return out
    }

    private fun encodePeerInfo(type: Int, data: String): ByteArray {
        val out = ByteArray(PEER_INFO_SIZE)
        out[0] = type.toByte()
        val bytes = data.toByteArray(Charsets.UTF_8)
        require(bytes.size <= PEER_INFO_SIZE - 2) { "PeerInfo 过长" }
        System.arraycopy(bytes, 0, out, 1, bytes.size)
        return out
    }

    private fun decodePeerInfo(buf: ByteArray): Pair<Int, String> {
        require(buf.size == PEER_INFO_SIZE) { "PeerInfo 长度错误" }
        var end = 1
        while (end < buf.size && buf[end] != 0.toByte()) end++
        return (buf[0].toInt() and 0xff) to String(buf, 1, end - 1, Charsets.UTF_8)
    }

    /** ADB 的 Aes128Gcm：独立 64 位小端递增序号，12 字节 nonce 后 4 字节恒 0，tag 附在末尾。 */
    private class PairingCipher(spakeKey: ByteArray) {
        private val key: SecretKeySpec
        private var encSeq = 0L
        private var decSeq = 0L

        init {
            val prk = hmacSha256(ByteArray(32), spakeKey)
            val okm = hmacSha256(prk, HKDF_INFO.toByteArray(Charsets.US_ASCII) + byteArrayOf(1))
            key = SecretKeySpec(okm.copyOfRange(0, 16), "AES")
        }

        fun encrypt(plain: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce(encSeq++)))
            return cipher.doFinal(plain)
        }

        fun decrypt(data: ByteArray): ByteArray {
            require(data.size >= 16) { "加密消息过短" }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, nonce(decSeq++)))
            return cipher.doFinal(data)
        }

        private fun nonce(seq: Long): ByteArray {
            val n = ByteArray(12)
            ByteBuffer.wrap(n).order(ByteOrder.LITTLE_ENDIAN).putLong(seq)
            return n
        }

        private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key, "HmacSHA256"))
            return mac.doFinal(data)
        }
    }
}
