package com.appguard.app.engine.adb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.math.BigInteger

/**
 * 与独立 Python 参考实现（逐行对应 tethertrace/src/adb/spake2.ts 与
 * BoringSSL spake25519.c）的测试向量交叉验证，确保 ADB 无线配对密码学字节兼容。
 */
class Spake2Test {

    private fun hex(s: String): ByteArray {
        val out = ByteArray(s.length / 2)
        for (i in out.indices) {
            out[i] = ((s[i * 2].digitToInt(16) shl 4) or s[i * 2 + 1].digitToInt(16)).toByte()
        }
        return out
    }

    private fun toHex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }

    @Test
    fun baseAndSpake2PointsMatchRfc8032() {
        assertEquals(
            "5866666666666666666666666666666666666666666666666666666666666666",
            toHex(Spake2.Point.BASE.encode())
        )
        // M/N 解码后重编码应与规范种子一致
        val alice = Spake2(
            password = PASSWORD,
            myName = CLIENT_NAME,
            theirName = SERVER_NAME,
            privateScalarRandom = ByteArray(64) { 2 }
        )
        assertEquals("4498d5b2e01787c14d7989e71d00dc232bbce211d56395ebc42bdbeb0125848b", toHex(alice.message))
        assertEquals(
            "39b443adae53f9527488e2cd56dbc7866ad5ff83659719fe82512ef0bb005d3886" +
                "308dc6c1ae6d3a8e9a8d55fb0d7f6d990abbce7158121df033eda86679cb6f",
            toHex(alice.finish(hex("77c28e96b67224f879248b8626d76a826ab448fec56f813bb4c476080d42e143")))
        )
    }

    @Test
    fun aliceAndBobDeriveSameKey() {
        val alice = Spake2(PASSWORD, CLIENT_NAME, SERVER_NAME, ByteArray(64) { 2 })
        val bob = Spake2(PASSWORD, SERVER_NAME, CLIENT_NAME, ByteArray(64) { 3 }, isClient = false)
        val aliceKey = alice.finish(bob.message)
        val bobKey = bob.finish(alice.message)
        assertArrayEquals(aliceKey, bobKey)
        assertEquals(64, aliceKey.size)
    }

    @Test
    fun wrongPasswordDerivesDifferentKey() {
        val alice = Spake2(PASSWORD, CLIENT_NAME, SERVER_NAME, ByteArray(64) { 2 })
        val bob = Spake2("654321".toByteArray(Charsets.US_ASCII) + PASSWORD.copyOfRange(6, PASSWORD.size),
            SERVER_NAME, CLIENT_NAME, ByteArray(64) { 3 }, isClient = false)
        val ka = alice.finish(bob.message)
        val kb = bob.finish(alice.message)
        assertEquals(ka.size, kb.size)
        var differs = false
        for (i in ka.indices) if (ka[i] != kb[i]) { differs = true; break }
        org.junit.Assert.assertTrue("不同口令不应推导出相同密钥", differs)
    }

    companion object {
        private val CLIENT_NAME = "adb pair client\u0000".toByteArray(Charsets.US_ASCII)
        private val SERVER_NAME = "adb pair server\u0000".toByteArray(Charsets.US_ASCII)
        private val PASSWORD = "123456".toByteArray(Charsets.US_ASCII) + ByteArray(64) { 1 }
    }
}
