package com.weatherwidget.shared.radar

import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.experimental.categories.Category
import java.awt.image.BufferedImage
import java.awt.image.IndexColorModel
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO

/** [SmallPng] reads the NWS radar GetMap PNG the way ImageIO does (plans/261130-rain-now-misses-real-rain.md). */
@Category(ShortDuration::class)
class SmallPngTest {
    private fun rgba(p: Int) = listOf((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF, (p ushr 24) and 0xFF)

    /**
     * A real NWS answer: 21×21 over ±10 km at 47.5,-122.3, frame 2026-11-30T17:41:51Z. Pixels checked
     * against GetFeatureInfo at their centres the same minute (equal where the grids line up).
     */
    @Test
    fun `decodes a real NWS GetMap answer`() {
        val bytes = javaClass.getResourceAsStream("/radar/nws_getmap_47.5_-122.3_20261130T174151Z.png")!!.readBytes()
        val img = SmallPng.decode(bytes)
        val reference = ImageIO.read(bytes.inputStream())
        assertEquals(21, img.width)
        assertEquals(21, img.height)
        for (y in 0 until 21) for (x in 0 until 21) assertEquals("($x,$y)", reference.getRGB(x, y), img.pixel(x, y))
        println("SmallPngTest nws centre=${rgba(img.pixel(10, 10))} corner=${rgba(img.pixel(0, 0))}")
        assertEquals(listOf(55, 214, 105, 255), rgba(img.pixel(0, 0)))
        assertEquals(listOf(48, 214, 91, 255), rgba(img.pixel(20, 20)))
        assertEquals(listOf(84, 206, 171, 255), rgba(img.pixel(5, 15)))
    }

    @Test
    fun `decodes RGBA, RGB and palette PNGs like ImageIO`() {
        fun encode(img: BufferedImage) = ByteArrayOutputStream().also { ImageIO.write(img, "png", it) }.toByteArray()
        val colours = intArrayOf(0x00000000, 0xFF0ED614.toInt(), 0xFF5695C1.toInt(), 0xFFCEC802.toInt())
        fun colour(x: Int, y: Int) = colours[(x * 7 + y * 3) % colours.size]

        val argb = BufferedImage(13, 9, BufferedImage.TYPE_INT_ARGB)
        val rgb = BufferedImage(13, 9, BufferedImage.TYPE_INT_RGB)
        val cm = IndexColorModel(8, 4, colours.map { (it shr 16).toByte() }.toByteArray(), colours.map { (it shr 8).toByte() }.toByteArray(),
            colours.map { it.toByte() }.toByteArray(), colours.map { (it ushr 24).toByte() }.toByteArray())
        val indexed = BufferedImage(13, 9, BufferedImage.TYPE_BYTE_INDEXED, cm)
        for (y in 0 until 9) for (x in 0 until 13) {
            argb.setRGB(x, y, colour(x, y)); rgb.setRGB(x, y, colour(x, y)); indexed.setRGB(x, y, colour(x, y))
        }
        for ((name, image) in listOf("argb" to argb, "rgb" to rgb, "indexed" to indexed)) {
            val bytes = encode(image)
            val decoded = SmallPng.decode(bytes)
            val reference = ImageIO.read(bytes.inputStream())
            for (y in 0 until 9) for (x in 0 until 13) assertEquals("$name ($x,$y)", reference.getRGB(x, y), decoded.pixel(x, y))
        }
    }

    @Test
    fun `an XML error page is not a PNG`() {
        assertThrows(IllegalArgumentException::class.java) { SmallPng.decode("<ServiceExceptionReport/>".toByteArray()) }
    }
}
