package com.weatherwidget.shared.radar

import java.io.ByteArrayOutputStream
import java.util.zip.Inflater

/**
 * Reads the small PNGs the NWS radar `GetMap` returns (8-bit RGBA, measured 2026-11-30), in `:shared`
 * because `javax.imageio` is not on Android. Handles 8-bit truecolour with or without alpha and
 * 8-bit palette (with `tRNS`), non-interlaced: all GeoServer's `image/png` / `image/png8` produce.
 * Anything else is an error, never a guess.
 */
object SmallPng {
    /** Pixels row by row, each `0xAARRGGBB`. */
    class Image(val width: Int, val height: Int, private val argb: IntArray) {
        fun pixel(x: Int, y: Int): Int = argb[y * width + x]
    }

    private val SIGNATURE = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)

    fun decode(bytes: ByteArray): Image {
        require(bytes.size > 8 && bytes.copyOfRange(0, 8).contentEquals(SIGNATURE)) { "not a PNG" }
        var width = 0
        var height = 0
        var colorType = -1
        var palette = IntArray(0)
        var paletteAlpha = ByteArray(0)
        val idat = ByteArrayOutputStream()
        var i = 8
        while (i + 8 <= bytes.size) {
            val length = int(bytes, i)
            val type = String(bytes, i + 4, 4, Charsets.US_ASCII)
            val data = i + 8
            require(length >= 0 && data + length <= bytes.size) { "truncated $type chunk" }
            when (type) {
                "IHDR" -> {
                    width = int(bytes, data)
                    height = int(bytes, data + 4)
                    val bitDepth = bytes[data + 8].toInt() and 0xFF
                    colorType = bytes[data + 9].toInt() and 0xFF
                    val interlace = bytes[data + 12].toInt() and 0xFF
                    require(bitDepth == 8 && colorType in setOf(2, 3, 6) && interlace == 0) {
                        "unsupported PNG depth=$bitDepth colorType=$colorType interlace=$interlace"
                    }
                }
                "PLTE" -> palette = IntArray(length / 3) { k ->
                    val r = bytes[data + k * 3].toInt() and 0xFF
                    val g = bytes[data + k * 3 + 1].toInt() and 0xFF
                    val b = bytes[data + k * 3 + 2].toInt() and 0xFF
                    (r shl 16) or (g shl 8) or b
                }
                "tRNS" -> paletteAlpha = bytes.copyOfRange(data, data + length)
                "IDAT" -> idat.write(bytes, data, length)
                "IEND" -> break
            }
            i = data + length + 4
        }
        require(width > 0 && height > 0) { "no IHDR" }
        val channels = when (colorType) { 6 -> 4; 2 -> 3; else -> 1 }
        val stride = width * channels
        val raw = inflate(idat.toByteArray(), height * (stride + 1))
        val argb = IntArray(width * height)
        var prev = ByteArray(stride)
        for (y in 0 until height) {
            val filter = raw[y * (stride + 1)].toInt() and 0xFF
            val line = raw.copyOfRange(y * (stride + 1) + 1, (y + 1) * (stride + 1))
            unfilter(filter, line, prev, channels)
            for (x in 0 until width) {
                argb[y * width + x] = when (colorType) {
                    6 -> argb(line, x * 4, alpha = line[x * 4 + 3].toInt() and 0xFF)
                    2 -> argb(line, x * 3, alpha = 0xFF)
                    else -> {
                        val index = line[x].toInt() and 0xFF
                        val alpha = if (index < paletteAlpha.size) paletteAlpha[index].toInt() and 0xFF else 0xFF
                        (alpha shl 24) or (palette.getOrElse(index) { 0 })
                    }
                }
            }
            prev = line
        }
        return Image(width, height, argb)
    }

    private fun argb(line: ByteArray, at: Int, alpha: Int): Int =
        (alpha shl 24) or ((line[at].toInt() and 0xFF) shl 16) or ((line[at + 1].toInt() and 0xFF) shl 8) or (line[at + 2].toInt() and 0xFF)

    private fun unfilter(filter: Int, line: ByteArray, prev: ByteArray, bpp: Int) {
        for (x in line.indices) {
            val a = if (x >= bpp) line[x - bpp].toInt() and 0xFF else 0
            val b = prev[x].toInt() and 0xFF
            val c = if (x >= bpp) prev[x - bpp].toInt() and 0xFF else 0
            val add = when (filter) {
                0 -> 0
                1 -> a
                2 -> b
                3 -> (a + b) / 2
                4 -> {
                    val p = a + b - c
                    val pa = kotlin.math.abs(p - a)
                    val pb = kotlin.math.abs(p - b)
                    val pc = kotlin.math.abs(p - c)
                    if (pa <= pb && pa <= pc) a else if (pb <= pc) b else c
                }
                else -> error("bad PNG filter $filter")
            }
            line[x] = ((line[x].toInt() and 0xFF) + add).toByte()
        }
    }

    private fun inflate(data: ByteArray, expected: Int): ByteArray {
        val inflater = Inflater()
        try {
            inflater.setInput(data)
            val out = ByteArray(expected)
            var n = 0
            while (n < expected && !inflater.finished()) {
                val read = inflater.inflate(out, n, expected - n)
                if (read == 0 && (inflater.needsInput() || inflater.needsDictionary())) break
                n += read
            }
            require(n == expected) { "PNG data short: $n of $expected bytes" }
            return out
        } finally {
            inflater.end()
        }
    }

    private fun int(b: ByteArray, at: Int): Int =
        ((b[at].toInt() and 0xFF) shl 24) or ((b[at + 1].toInt() and 0xFF) shl 16) or
            ((b[at + 2].toInt() and 0xFF) shl 8) or (b[at + 3].toInt() and 0xFF)
}
