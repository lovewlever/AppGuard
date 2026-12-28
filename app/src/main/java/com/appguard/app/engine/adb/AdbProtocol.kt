package com.appguard.app.engine.adb

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * ADB 线协议常量与编解码（AOSP packages/modules/adb/protocol.txt）。
 * 每条消息 = 24 字节小端头 + 可选 payload：
 *   command(4) arg0(4) arg1(4) length(4) checksum(4) magic(4)
 * magic = command xor 0xffffffff。
 */
internal object AdbProtocol {
    const val A_CNXN = 0x4e584e43 // "CNXN"
    const val A_AUTH = 0x48545541 // "AUTH"
    const val A_OPEN = 0x4e45504f // "OPEN"
    const val A_OKAY = 0x59414b4f // "OKAY"
    const val A_CLSE = 0x45534c43 // "CLSE"
    const val A_WRTE = 0x45545257 // "WRTE"
    const val A_STLS = 0x534c5453 // "STLS"

    const val A_VERSION = 0x01000001
    const val A_STLS_VERSION = 0x01000000
    const val MAX_PAYLOAD = 1024 * 1024
    const val HEADER_SIZE = 24

    const val AUTH_TOKEN = 1
    const val AUTH_SIGNATURE = 2
    const val AUTH_RSAPUBLICKEY = 3

    val HOST_FEATURES = listOf("shell_v2", "cmd", "stat_v2", "ls_v2", "fixed_push_mkdir", "abb_exec")

    data class Message(
        val command: Int,
        val arg0: Int,
        val arg1: Int,
        val payload: ByteArray
    )

    private fun checksum(data: ByteArray): Int {
        var sum = 0
        for (b in data) sum += b.toInt() and 0xff
        return sum
    }

    fun encode(m: Message): ByteArray {
        val out = ByteBuffer.allocate(HEADER_SIZE + m.payload.size).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(m.command)
        out.putInt(m.arg0)
        out.putInt(m.arg1)
        out.putInt(m.payload.size)
        out.putInt(checksum(m.payload))
        out.putInt(m.command xor -1)
        out.put(m.payload)
        return out.array()
    }

    /** 从 24 字节头解析出 message 长度并校验 magic。 */
    fun decodeHeader(header: ByteArray): Header {
        require(header.size == HEADER_SIZE) { "ADB 头长度错误" }
        val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val command = bb.int
        val magic = bb.getInt(20)
        require((command xor -1) == magic) { "ADB 消息头 magic 校验失败" }
        val arg0 = bb.int
        val arg1 = bb.int
        val length = bb.int
        require(length in 0..MAX_PAYLOAD) { "ADB payload 长度非法: $length" }
        return Header(command, arg0, arg1, length)
    }

    data class Header(val command: Int, val arg0: Int, val arg1: Int, val length: Int)

    fun commandName(command: Int): String = buildString(4) {
        append((command and 0xff).toChar())
        append(((command ushr 8) and 0xff).toChar())
        append(((command ushr 16) and 0xff).toChar())
        append(((command ushr 24) and 0xff).toChar())
    }

    /** 解析设备 banner，如 `device::ro.product.model=K15;features=shell_v2,cmd`。 */
    fun parseBanner(payload: ByteArray): Set<String> {
        val text = String(payload, Charsets.UTF_8).trimEnd('\u0000')
        val parts = text.split(":", limit = 3)
        if (parts.size < 3) return emptySet()
        for (item in parts[2].split(";")) {
            val idx = item.indexOf('=')
            if (idx > 0 && item.substring(0, idx) == "features") {
                return item.substring(idx + 1).split(",").filter { it.isNotEmpty() }.toSet()
            }
        }
        return emptySet()
    }
}
