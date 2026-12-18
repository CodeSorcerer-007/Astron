package com.astron.app.core.util

/** Pure-Kotlin RFC 4648 Base64 encoder/decoder safe on Android API 24+ and JVM unit tests. */
object Base64Compat {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private val DECODE_TABLE = IntArray(256) { -1 }.apply {
        for (i in ALPHABET.indices) this[ALPHABET[i].code] = i
    }

    fun encodeToString(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val out = StringBuilder(((bytes.size + 2) / 3) * 4)
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i++].toInt() and 0xFF
            val hasB1 = i < bytes.size
            val b1 = if (hasB1) bytes[i++].toInt() and 0xFF else 0
            val hasB2 = i < bytes.size
            val b2 = if (hasB2) bytes[i++].toInt() and 0xFF else 0

            val triple = (b0 shl 16) or (b1 shl 8) or b2
            out.append(ALPHABET[(triple ushr 18) and 0x3F])
            out.append(ALPHABET[(triple ushr 12) and 0x3F])
            out.append(if (hasB1) ALPHABET[(triple ushr 6) and 0x3F] else '=')
            out.append(if (hasB2) ALPHABET[triple and 0x3F] else '=')
        }
        return out.toString()
    }

    fun decode(str: String): ByteArray {
        val clean = str.filterNot { it.isWhitespace() }
        if (clean.isEmpty()) return ByteArray(0)
        require(clean.length % 4 == 0) { "Invalid Base64 length: ${clean.length}" }
        val padding = clean.takeLast(2).count { it == '=' }
        val out = ByteArray((clean.length / 4) * 3 - padding)
        var outIdx = 0
        var i = 0
        while (i < clean.length) {
            val c0 = decodeChar(clean[i++])
            val c1 = decodeChar(clean[i++])
            val c2Char = clean[i++]
            val c3Char = clean[i++]
            val c2 = if (c2Char == '=') 0 else decodeChar(c2Char)
            val c3 = if (c3Char == '=') 0 else decodeChar(c3Char)
            val triple = (c0 shl 18) or (c1 shl 12) or (c2 shl 6) or c3
            out[outIdx++] = (triple ushr 16).toByte()
            if (c2Char != '=' && outIdx < out.size) out[outIdx++] = (triple ushr 8).toByte()
            if (c3Char != '=' && outIdx < out.size) out[outIdx++] = triple.toByte()
        }
        return out
    }

    private fun decodeChar(ch: Char): Int {
        val code = ch.code
        val value = if (code < 256) DECODE_TABLE[code] else -1
        require(value >= 0) { "Invalid Base64 character: $ch" }
        return value
    }
}
