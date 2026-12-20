package com.kintil555.camtrack.track

import java.io.ByteArrayOutputStream

/** Minimal MessagePack writer: only the value types Prisma 3D project files use. */
class MsgPack {
    private val out = ByteArrayOutputStream()

    fun toByteArray(): ByteArray = out.toByteArray()

    private fun b(v: Int) = out.write(v and 0xFF)
    private fun u16(v: Int) { b(v ushr 8); b(v) }
    private fun u32(v: Int) { b(v ushr 24); b(v ushr 16); b(v ushr 8); b(v) }

    fun nil() = apply { b(0xC0) }

    fun bool(v: Boolean) = apply { b(if (v) 0xC3 else 0xC2) }

    fun int(v: Int) = apply {
        when {
            v in 0..127 -> b(v)
            v in -32..-1 -> b(v)
            v in 128..255 -> { b(0xCC); b(v) }
            v in 256..65535 -> { b(0xCD); u16(v) }
            v > 65535 -> { b(0xCE); u32(v) }
            v in -128..-33 -> { b(0xD0); b(v) }
            v in -32768..-129 -> { b(0xD1); u16(v) }
            else -> { b(0xD2); u32(v) }
        }
    }

    fun float(v: Float) = apply { b(0xCA); u32(java.lang.Float.floatToRawIntBits(v)) }

    fun str(s: String) = apply {
        val d = s.toByteArray(Charsets.UTF_8)
        when {
            d.size < 32 -> b(0xA0 or d.size)
            d.size < 256 -> { b(0xD9); b(d.size) }
            d.size < 65536 -> { b(0xDA); u16(d.size) }
            else -> { b(0xDB); u32(d.size) }
        }
        out.write(d)
    }

    /** Starts an array of [n] elements; the caller writes the elements next. */
    fun array(n: Int) = apply {
        when {
            n < 16 -> b(0x90 or n)
            n < 65536 -> { b(0xDC); u16(n) }
            else -> { b(0xDD); u32(n) }
        }
    }

    /** Starts a map of [n] key/value pairs; the caller writes key, value, key, value... next. */
    fun map(n: Int) = apply {
        when {
            n < 16 -> b(0x80 or n)
            n < 65536 -> { b(0xDE); u16(n) }
            else -> { b(0xDF); u32(n) }
        }
    }
}
