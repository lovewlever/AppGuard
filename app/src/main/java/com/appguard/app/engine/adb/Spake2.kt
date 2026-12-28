package com.appguard.app.engine.adb

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * SPAKE2 over edwards25519，与 AOSP adb 使用的 BoringSSL `spake25519.c` 字节兼容。
 *
 * BoringSSL 的几个特殊之处必须逐条复现，否则设备端 AES-GCM 解密 PeerInfo 会失败：
 *  - 私钥标量乘 cofactor(8) 后不做 mod l 约减；
 *  - 口令标量通过加 l 的倍数补足到能被 8 整除；
 *  - M/N 不在素数阶子群内，所以所有标量乘都按完整 256 位标量计算（不能 mod l）；
 *  - transcript 用 SHA-512，每项前缀是 8 字节小端长度。
 *
 * 协议参数来自 AOSP `adb/pairing_auth/pairing_auth.cpp` 与 `spake25519.c`。
 */
internal class Spake2(
    password: ByteArray,
    private val myName: ByteArray,
    private val theirName: ByteArray,
    privateScalarRandom: ByteArray? = null,
    private val isClient: Boolean = true
) {
    private val privateScalar: BigInteger
    private val passwordScalar: BigInteger
    private val passwordHash: ByteArray
    val message: ByteArray
    private var finished = false

    init {
        val random = privateScalarRandom ?: ByteArray(64).also { SecureRandom().nextBytes(it) }
        require(random.size == 64) { "SPAKE2 随机源需要 64 字节" }
        privateScalar = (leToBig(random) % L) * BigInteger.valueOf(8)

        passwordHash = sha512(password)
        var s = leToBig(passwordHash) % L
        // 加 l 的适当倍数使 s 能被 8 整除（与 BoringSSL SPAKE2_generate_msg 一致）
        if (s.testBit(0)) s = s.add(L)
        if (s.testBit(1)) s = s.add(L.shiftLeft(1))
        if (s.testBit(2)) s = s.add(L.shiftLeft(2))
        passwordScalar = s

        // client(alice) 的公开消息 = B * privateScalar + M * passwordScalar；server(bob) 用 N
        val p = Point.BASE.mulFull(privateScalar)
        val mask = (if (isClient) POINT_M else POINT_N).mulFull(passwordScalar)
        message = p.add(mask).encode()
    }

    /** 处理服务端 32 字节 SPAKE2 消息，返回 64 字节共享密钥材料。 */
    fun finish(theirMessage: ByteArray): ByteArray {
        check(!finished) { "SPAKE2 上下文不可重复使用" }
        finished = true
        require(theirMessage.size == 32) { "SPAKE2 消息长度必须为 32" }

        val qStar = Point.decode(theirMessage)
        val peerMask = (if (isClient) POINT_N else POINT_M).mulFull(passwordScalar)
        val q = qStar.add(peerMask.negate())
        val dh = q.mulFull(privateScalar).encode()

        val h = MessageDigest.getInstance("SHA-512")
        if (isClient) {
            lengthPrefixed(h, myName)
            lengthPrefixed(h, theirName)
            lengthPrefixed(h, message)
            lengthPrefixed(h, theirMessage)
        } else {
            lengthPrefixed(h, theirName)
            lengthPrefixed(h, myName)
            lengthPrefixed(h, theirMessage)
            lengthPrefixed(h, message)
        }
        lengthPrefixed(h, dh)
        lengthPrefixed(h, passwordHash)
        return h.digest()
    }

    internal data class Point(val x: BigInteger, val y: BigInteger) {
        /** 完整 256 位标量点乘，不做 mod l 约减。 */
        fun mulFull(k: BigInteger): Point {
            var acc = ZERO
            for (i in k.bitLength() - 1 downTo 0) {
                acc = acc.add(acc)
                if (k.testBit(i)) acc = acc.add(this)
            }
            return acc
        }

        fun add(o: Point): Point {
            val dxy = D.multiply(x).multiply(o.x).multiply(y).multiply(o.y).mod(P)
            val den1 = BigInteger.ONE.add(dxy).mod(P)
            val den2 = BigInteger.ONE.subtract(dxy).mod(P)
            val nx = x.multiply(o.y).add(y.multiply(o.x)).mod(P).multiply(den1.modInverse(P)).mod(P)
            val ny = y.multiply(o.y).add(x.multiply(o.x)).mod(P).multiply(den2.modInverse(P)).mod(P)
            return Point(nx, ny)
        }

        fun negate(): Point = Point(P.subtract(x).mod(P), y)

        /** 压缩为 32 字节小端：y | 符号位(x 的最低位)。 */
        fun encode(): ByteArray {
            val out = bigToLe(y, 32)
            if (x.testBit(0)) out[31] = (out[31].toInt() or 0x80).toByte()
            return out
        }

        companion object {
            val ZERO = Point(BigInteger.ZERO, BigInteger.ONE)

            /** RFC 8032 压缩点解码。 */
            fun decode(bytes: ByteArray): Point {
                require(bytes.size == 32) { "压缩点必须为 32 字节" }
                val sign = (bytes[31].toInt() ushr 7) and 1
                val yBytes = bytes.copyOf()
                yBytes[31] = (yBytes[31].toInt() and 0x7f).toByte()
                val y = leToBig(yBytes)
                require(y < P) { "y 超出有限域" }

                val y2 = y.multiply(y).mod(P)
                val u = y2.subtract(BigInteger.ONE).mod(P)
                val v = D.multiply(y2).add(BigInteger.ONE).mod(P)
                // x = (u * v^3) * (u * v^7)^((p-5)/8) mod p
                val v2 = v.multiply(v).mod(P)
                val v3 = v2.multiply(v).mod(P)
                val v7 = v3.multiply(v3).mod(P).multiply(v).mod(P)
                var x = u.multiply(v3).mod(P)
                    .multiply(u.multiply(v7).mod(P).modPow(P_MINUS_5_DIV_8, P)).mod(P)
                if (x.multiply(x).mod(P).multiply(v).mod(P) != u) {
                    x = x.multiply(SQRT_M1).mod(P)
                }
                require(x.multiply(x).mod(P).multiply(v).mod(P) == u) { "点不在 edwards25519 曲线上" }
                if (x == BigInteger.ZERO && sign == 1) throw IllegalArgumentException("非法编码")
                if ((x.testBit(0) as Boolean) != (sign == 1)) x = P.subtract(x).mod(P)
                return Point(x, y)
            }

            /** ed25519 基点：By = 4/5 mod p，Bx 取偶数根。 */
            val BASE: Point = run {
                val by = BigInteger.valueOf(4).multiply(BigInteger.valueOf(5).modInverse(P)).mod(P)
                val by2 = by.multiply(by).mod(P)
                val u = by2.subtract(BigInteger.ONE).mod(P)
                val v = D.multiply(by2).add(BigInteger.ONE).mod(P)
                val v2 = v.multiply(v).mod(P)
                val v3 = v2.multiply(v).mod(P)
                val v7 = v3.multiply(v3).mod(P).multiply(v).mod(P)
                var bx = u.multiply(v3).mod(P)
                    .multiply(u.multiply(v7).mod(P).modPow(P_MINUS_5_DIV_8, P)).mod(P)
                if (bx.multiply(bx).mod(P).multiply(v).mod(P) != u) {
                    bx = bx.multiply(SQRT_M1).mod(P)
                }
                require(bx.multiply(bx).mod(P).multiply(v).mod(P) == u)
                if (bx.testBit(0)) bx = P.subtract(bx).mod(P)
                Point(bx, by)
            }
        }
    }

    companion object {
        private val P = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
        private val D = BigInteger.valueOf(-121665)
            .multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P)
        private val L = BigInteger.ONE.shiftLeft(252)
            .add(BigInteger("27742317777372353535851937790883648493"))
        private val P_MINUS_5_DIV_8 = P.subtract(BigInteger.valueOf(5)).shiftRight(3)
        private val SQRT_M1 = BigInteger.valueOf(2).modPow(P.subtract(BigInteger.ONE).shiftRight(2), P)

        // sha256-iterated points from "edwards25519 point generation seed (M|N)"
        private val POINT_M = Point.decode(hexToBytes("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e"))
        private val POINT_N = Point.decode(hexToBytes("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778"))

        private fun hexToBytes(hex: String): ByteArray {
            val out = ByteArray(hex.length / 2)
            for (i in out.indices) {
                out[i] = ((hex[i * 2].digitToInt(16) shl 4) or hex[i * 2 + 1].digitToInt(16)).toByte()
            }
            return out
        }

        private fun leToBig(b: ByteArray): BigInteger {
            var n = BigInteger.ZERO
            for (i in b.indices.reversed()) {
                n = n.shiftLeft(8).or(BigInteger.valueOf((b[i].toInt() and 0xff).toLong()))
            }
            return n
        }

        private fun bigToLe(n: BigInteger, len: Int): ByteArray {
            val out = ByteArray(len)
            var v = n
            for (i in 0 until len) {
                out[i] = v.and(BigInteger.valueOf(0xff)).toInt().toByte()
                v = v.shiftRight(8)
            }
            return out
        }

        private fun sha512(data: ByteArray): ByteArray =
            MessageDigest.getInstance("SHA-512").digest(data)

        private fun lengthPrefixed(h: MessageDigest, data: ByteArray) {
            val len = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(data.size.toLong()).array()
            h.update(len)
            h.update(data)
        }
    }
}
