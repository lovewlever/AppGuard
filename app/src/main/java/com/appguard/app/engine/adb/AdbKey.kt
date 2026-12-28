package com.appguard.app.engine.adb

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import org.conscrypt.Conscrypt

/**
 * 设备端 ADB 身份：RSA-2048 密钥 + 自签 X.509 证书。
 *
 * 相当于电脑上的 ~/.android/adbkey，配对成功后 adbd 会把这里的公钥写入
 * /data/misc/adb/adb_keys；之后凭同一证书的 TLS 客户端认证即可连上 adbd 执行 shell。
 * 私钥用 AndroidKeyStore 中的 AES-256-GCM 密钥加密后持久化，不明文落盘。
 */
internal class AdbKey private constructor(
    val keyPair: KeyPair,
    val certificatePem: String,
    val publicKeyString: String
) {
    /** 构造带自签客户端证书的 TLS 1.3 SSLContext（adbd 证书自签，不校验证书链）。 */
    fun sslContext(): SSLContext {
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(certificatePem.byteInputStream()) as java.security.cert.X509Certificate
        // 显式提供客户端证书，避免 Conscrypt 在包装已连接 socket（A_STLS）时漏选自签证书别名
        val km = object : javax.net.ssl.X509ExtendedKeyManager() {
            private val chain = arrayOf<java.security.cert.X509Certificate>(cert)
            override fun chooseClientAlias(
                keyType: Array<out String>?, issuers: Array<out java.security.Principal>?, socket: java.net.Socket?
            ): String = "adb"
            override fun chooseEngineClientAlias(
                keyType: Array<out String>?, issuers: Array<out java.security.Principal>?, engine: javax.net.ssl.SSLEngine?
            ): String = "adb"
            override fun getClientAliases(
                keyType: String?, issuers: Array<out java.security.Principal>?
            ): Array<String> = arrayOf("adb")
            override fun getCertificateChain(alias: String?): Array<java.security.cert.X509Certificate> = chain
            override fun getPrivateKey(alias: String?): java.security.PrivateKey = keyPair.private
            override fun chooseServerAlias(
                keyType: String?, issuers: Array<out java.security.Principal>?, socket: java.net.Socket?
            ): String? = null
            override fun getServerAliases(
                keyType: String?, issuers: Array<out java.security.Principal>?
            ): Array<String>? = null
        }
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) {}
            override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = emptyArray()
        }
        val ctx = SSLContext.getInstance("TLSv1.3", Conscrypt.newProvider())
        ctx.init(arrayOf<javax.net.ssl.KeyManager>(km), arrayOf<TrustManager>(tm), SecureRandom())
        return ctx
    }

    /** 经典 ADB AUTH TOKEN 签名：RSA PKCS#1 v1.5 + SHA-1 DigestInfo。 */
    fun signToken(token: ByteArray): ByteArray {
        val sig = Signature.getInstance("NONEwithRSA")
        sig.initSign(keyPair.private)
        sig.update(SHA1_DIGEST_INFO + token)
        return sig.sign()
    }

    companion object {
        private const val PREFS = "appguard_adb_key"
        private const val KEY_PRIVATE = "private_pkcs8_enc"
        private const val KEY_IV = "iv"
        private const val KEY_PAIRED = "paired"
        private const val KEY_GUID = "paired_guid"
        private const val KEY_ALIAS = "appguard_adb_key_wrap"
        private val SHA1_DIGEST_INFO = hex("3021300906052b0e03021a05000414")

        @Volatile
        private var cached: AdbKey? = null

        /** 读取或首次生成 ADB 密钥（进程内缓存）。 */
        fun get(context: Context): AdbKey = cached ?: synchronized(this) {
            cached ?: loadOrCreate(context).also { cached = it }
        }

        /** 本机 ADB 身份是否已完成无线调试配对。 */
        fun isPaired(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_PAIRED, false)

        fun markPaired(context: Context, deviceGuid: String) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_PAIRED, true)
                .putString(KEY_GUID, deviceGuid)
                .apply()
        }

        /** 清除已配对身份（用于「重新配对」或设备端撤销授权后重置）。 */
        fun reset(context: Context) {
            synchronized(this) {
                cached = null
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
            }
        }

        private fun loadOrCreate(context: Context): AdbKey {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val encB64 = prefs.getString(KEY_PRIVATE, null)
            val ivB64 = prefs.getString(KEY_IV, null)
            if (encB64 != null && ivB64 != null) {
                runCatching {
                    val pkcs8 = aesGcmDecrypt(context, Base64.decode(encB64, Base64.DEFAULT), Base64.decode(ivB64, Base64.DEFAULT))
                    val private = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(pkcs8))
                    val pub = derivePublic(private)
                    val keyPair = KeyPair(pub, private)
                    return fromKeyPair(keyPair)
                }.onFailure { it.printStackTrace() }
            }

            val gen = KeyPairGenerator.getInstance("RSA")
            gen.initialize(2048, SecureRandom())
            val keyPair = gen.generateKeyPair()
            val pkcs8 = keyPair.private.encoded
            val (enc, iv) = aesGcmEncrypt(context, pkcs8)
            prefs.edit()
                .putString(KEY_PRIVATE, Base64.encodeToString(enc, Base64.NO_WRAP))
                .putString(KEY_IV, Base64.encodeToString(iv, Base64.NO_WRAP))
                .apply()
            return fromKeyPair(keyPair)
        }

        private fun fromKeyPair(keyPair: KeyPair): AdbKey {
            val pem = selfSignedCertPem(keyPair)
            return AdbKey(keyPair, pem, androidPublicKey(keyPair.public))
        }

        // Keystore 包装密钥
        private fun wrapKey(context: Context): javax.crypto.SecretKey {
            val ks = KeyStore.getInstance("AndroidKeyStore")
            ks.load(null)
            val existing = ks.getKey(KEY_ALIAS, null) as? javax.crypto.SecretKey
            if (existing != null) return existing
            val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            kg.init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
            return kg.generateKey()
        }

        /** AndroidKeyStore 的 AES-GCM 不允许外部指定 IV，需由 Keystore 生成后一并保存。 */
        private fun aesGcmEncrypt(context: Context, plain: ByteArray): Pair<ByteArray, ByteArray> {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, wrapKey(context))
            return cipher.doFinal(plain) to cipher.iv
        }

        private fun aesGcmDecrypt(context: Context, enc: ByteArray, iv: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, wrapKey(context), GCMParameterSpec(128, iv))
            return cipher.doFinal(enc)
        }

        /** Android mincrypt RSAPublicKey 结构（524 字节）+ Base64 + 名称，用于 ADB PeerInfo。 */
        private fun androidPublicKey(pub: java.security.PublicKey): String {
            val rsa = pub as java.security.interfaces.RSAPublicKey
            val n = rsa.modulus
            val e = rsa.publicExponent
            require(n.bitLength() == 2048) { "ADB 要求 2048 位 RSA 公钥" }
            val r32 = BigInteger.ONE.shiftLeft(32)
            val n0inv = r32.subtract(n.mod(r32).modInverse(r32)).mod(r32)
            val rr = BigInteger.ONE.shiftLeft(4096).mod(n)
            val out = ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN)
            out.putInt(64)
            out.putInt(n0inv.toInt())
            out.put(bigToLe(n, 256))
            out.put(bigToLe(rr, 256))
            out.putInt(e.toInt())
            return Base64.encodeToString(out.array(), Base64.NO_WRAP) + " appguard"
        }

        private fun derivePublic(private: PrivateKey): java.security.PublicKey {
            val spec = private as java.security.interfaces.RSAPrivateCrtKey
            val kf = KeyFactory.getInstance("RSA")
            return kf.generatePublic(java.security.spec.RSAPublicKeySpec(spec.modulus, spec.publicExponent))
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

        // ---- 最小 X.509 自签证书 DER 编码 ----

        private fun selfSignedCertPem(keyPair: KeyPair): String {
            val sha256WithRsa = seq(oid("2a864886f70d01010b"), derNull)
            val name = seq(set(seq(oid("550403"), utf8("appguard"))))
            val now = System.currentTimeMillis()
            val validity = seq(
                utcTime(Date(now - 86_400_000L)),
                utcTime(Date(now + 10L * 365 * 86_400_000L))
            )
            val spki = keyPair.public.encoded
            val basicConstraints = seq(
                oid("551d13"),
                der(0x01, byteArrayOf(0xff.toByte())),
                der(0x04, seq(der(0x01, byteArrayOf(0xff.toByte()))))
            )
            val extensions = der(0xa3, seq(basicConstraints))
            val serial = ByteArray(8).also { SecureRandom().nextBytes(it) }
            serial[0] = ((serial[0].toInt() and 0x7f) or 0x01).toByte()
            val tbs = seq(
                der(0xa0, derInt(byteArrayOf(2))),
                derInt(serial),
                sha256WithRsa,
                name,
                validity,
                name,
                spki,
                extensions
            )
            val sig = Signature.getInstance("SHA256withRSA")
            sig.initSign(keyPair.private)
            sig.update(tbs)
            val cert = seq(tbs, sha256WithRsa, der(0x03, byteArrayOf(0), sig.sign()))
            val b64 = Base64.encodeToString(cert, Base64.NO_WRAP)
            return buildString {
                append("-----BEGIN CERTIFICATE-----\n")
                for (i in b64.indices step 64) {
                    append(b64, i, minOf(i + 64, b64.length)).append('\n')
                }
                append("-----END CERTIFICATE-----\n")
            }
        }

        private fun der(tag: Int, vararg parts: ByteArray): ByteArray {
            val body = concat(*parts)
            val len = body.size
            val lenBytes = when {
                len < 0x80 -> byteArrayOf(len.toByte())
                else -> {
                    var hex = len.toString(16)
                    if (hex.length % 2 != 0) hex = "0$hex"
                    val raw = hex(hex)
                    byteArrayOf((0x80 or raw.size).toByte()) + raw
                }
            }
            return byteArrayOf(tag.toByte()) + lenBytes + body
        }

        private fun seq(vararg parts: ByteArray) = der(0x30, *parts)
        private fun set(vararg parts: ByteArray) = der(0x31, *parts)
        private fun oid(hex: String) = der(0x06, hex(hex))
        private fun utf8(s: String) = der(0x0c, s.toByteArray(Charsets.UTF_8))
        private val derNull = byteArrayOf(0x05, 0x00)

        private fun derInt(src: ByteArray): ByteArray {
            var i = 0
            while (i < src.size - 1 && src[i] == 0.toByte()) i++
            val b = src.copyOfRange(i, src.size)
            val padded = if (b[0].toInt() and 0x80 != 0) byteArrayOf(0) + b else b
            return der(0x02, padded)
        }

        private fun utcTime(d: Date): ByteArray {
            val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC")).apply { time = d }
            val p = { n: Int -> n.toString().padStart(2, '0') }
            val s = "${p(cal.get(java.util.Calendar.YEAR) % 100)}${p(cal.get(java.util.Calendar.MONTH) + 1)}" +
                "${p(cal.get(java.util.Calendar.DAY_OF_MONTH))}${p(cal.get(java.util.Calendar.HOUR_OF_DAY))}" +
                "${p(cal.get(java.util.Calendar.MINUTE))}${p(cal.get(java.util.Calendar.SECOND))}Z"
            return der(0x17, s.toByteArray(Charsets.US_ASCII))
        }

        private fun concat(vararg parts: ByteArray): ByteArray {
            val total = parts.sumOf { it.size }
            val out = ByteArray(total)
            var off = 0
            for (p in parts) {
                System.arraycopy(p, 0, out, off, p.size)
                off += p.size
            }
            return out
        }

        private fun hex(s: String): ByteArray {
            val out = ByteArray(s.length / 2)
            for (i in out.indices) {
                out[i] = ((s[i * 2].digitToInt(16) shl 4) or s[i * 2 + 1].digitToInt(16)).toByte()
            }
            return out
        }
    }
}
