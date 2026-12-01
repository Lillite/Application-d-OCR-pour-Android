package com.omniocr.ocr

import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream

/**
 * Minimal protobuf reader for ONNX `ModelProto.metadata_props` (field 14).
 *
 * Why: ONNX Runtime's Java binding returns metadata through JNI `NewStringUTF`, which mangles
 * characters outside the BMP (e.g. "𝑢", "𝜓" in the PP-OCRv5 dictionaries). That silently shifts
 * every class index after them (and the trailing space), so we decode the UTF-8 bytes ourselves.
 */
object OnnxMeta {

    fun read(file: File): Map<String, String> =
        BufferedInputStream(file.inputStream(), 1 shl 16).use { parseModel(it, file.length()) }

    private fun parseModel(input: InputStream, total: Long): Map<String, String> {
        val out = HashMap<String, String>()
        var pos = 0L
        while (pos < total) {
            val key = readVarint(input) ?: break
            pos += varintSize(key)
            val field = (key ushr 3).toInt(); val wire = (key and 7).toInt()
            when (wire) {
                0 -> { val v = readVarint(input) ?: break; pos += varintSize(v) }
                1 -> { skip(input, 8); pos += 8 }
                5 -> { skip(input, 4); pos += 4 }
                2 -> {
                    val len = readVarint(input) ?: break
                    pos += varintSize(len) + len
                    if (field == 14) {
                        val bytes = ByteArray(len.toInt()); readFully(input, bytes)
                        parseEntry(bytes)?.let { (k, v) -> out[k] = v }
                    } else skip(input, len)
                }
                else -> break
            }
        }
        return out
    }

    private fun parseEntry(b: ByteArray): Pair<String, String>? {
        var i = 0; var k: String? = null; var v: String? = null
        while (i < b.size) {
            var shift = 0; var key = 0L
            while (true) { val x = b[i++].toInt() and 0xFF; key = key or ((x and 0x7F).toLong() shl shift); if (x < 0x80) break; shift += 7 }
            if ((key and 7L) != 2L) return null
            shift = 0; var len = 0L
            while (true) { val x = b[i++].toInt() and 0xFF; len = len or ((x and 0x7F).toLong() shl shift); if (x < 0x80) break; shift += 7 }
            val s = String(b, i, len.toInt(), Charsets.UTF_8); i += len.toInt()
            when ((key ushr 3).toInt()) { 1 -> k = s; 2 -> v = s }
        }
        return if (k != null && v != null) k to v else null
    }

    private fun readVarint(input: InputStream): Long? {
        var shift = 0; var result = 0L
        while (shift < 64) {
            val b = input.read(); if (b < 0) return null
            result = result or ((b and 0x7F).toLong() shl shift)
            if (b and 0x80 == 0) return result
            shift += 7
        }
        return null
    }

    private fun varintSize(v: Long): Int { var n = 1; var x = v ushr 7; while (x != 0L) { n++; x = x ushr 7 }; return n }

    private fun skip(input: InputStream, n: Long) {
        var left = n
        while (left > 0) {
            val s = input.skip(left)
            if (s <= 0) { if (input.read() < 0) return; left-- } else left -= s
        }
    }

    private fun readFully(input: InputStream, b: ByteArray) {
        var off = 0
        while (off < b.size) { val r = input.read(b, off, b.size - off); if (r < 0) break; off += r }
    }
}
