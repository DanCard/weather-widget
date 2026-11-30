package com.weatherwidget.shared.radar

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO

/** RGBA PNGs shaped like the NWS radar `GetMap` answers ([RadarArea.GRID] square), for MockEngine tests. */
object RadarPngTestImages {
    fun argb(r: Int, g: Int, b: Int, a: Int): Int = (a shl 24) or (r shl 16) or (g shl 8) or b

    /** Every pixel the same colour. */
    fun uniform(r: Int, g: Int, b: Int, a: Int, size: Int = RadarArea.GRID): ByteArray =
        pixels(size) { _, _ -> argb(r, g, b, a) }

    /** Dry except the given `(x, y) → argb` pixels; the centre is `(size / 2, size / 2)`. */
    fun withPixels(wet: Map<Pair<Int, Int>, Int>, size: Int = RadarArea.GRID): ByteArray =
        pixels(size) { x, y -> wet[x to y] ?: 0 }

    fun pixels(size: Int = RadarArea.GRID, colour: (Int, Int) -> Int): ByteArray {
        val img = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until size) for (x in 0 until size) img.setRGB(x, y, colour(x, y))
        return ByteArrayOutputStream().also { ImageIO.write(img, "png", it) }.toByteArray()
    }
}
