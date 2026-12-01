package com.weatherwidget.desktop

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.weatherwidget.test.category.MediumDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.awt.image.BufferedImage

/**
 * Rasterises the window icon the way Compose's `Window(icon = …)` does (painter → AWT image) with the
 * production [createTrayTextMeasurer], and measures the digits' ink. The old painter used fixed
 * ≤22 px fonts, so on the 96×96 image a 4K panel requests "56.9" spanned about a quarter of the
 * icon — these bounds fail on it.
 */
@Category(MediumDuration::class)
class TemperatureTrayPainterTest {
    private val measurer = createTrayTextMeasurer()

    private fun render(temp: Float?, px: Int): BufferedImage =
        TemperatureTrayPainter(temp, measurer, useCelsius = false)
            .toAwtImage(Density(1f), LayoutDirection.Ltr, Size(px.toFloat(), px.toFloat()))
            .let { img ->
                BufferedImage(img.getWidth(null), img.getHeight(null), BufferedImage.TYPE_INT_ARGB)
                    .also { it.createGraphics().apply { drawImage(img, 0, 0, null); dispose() } }
            }

    /** Bounding box of pixels clearly brighter than the dark tile — the digits' ink. */
    private data class Ink(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width get() = right - left + 1
        val height get() = bottom - top + 1
    }

    private fun ink(img: BufferedImage): Ink {
        var l = Int.MAX_VALUE; var t = Int.MAX_VALUE; var r = -1; var b = -1
        for (y in 0 until img.height) for (x in 0 until img.width) {
            val argb = img.getRGB(x, y)
            val alpha = argb ushr 24
            val maxChannel = maxOf((argb shr 16) and 0xFF, (argb shr 8) and 0xFF, argb and 0xFF)
            if (alpha > 200 && maxChannel > 120) {
                l = minOf(l, x); t = minOf(t, y); r = maxOf(r, x); b = maxOf(b, y)
            }
        }
        check(r >= 0) { "no ink found" }
        return Ink(l, t, r, b)
    }

    @Test
    fun twoDigitTemperatureFillsThePanelSizedIcon() {
        for (px in listOf(96, 32)) {
            val img = render(56.9f, px)
            val ink = ink(img)
            println("TemperatureTrayPainterTest: px=$px ink=$ink w=${ink.width} h=${ink.height}")
            assertTrue("digits span ≥ 70% of the width at $px px: $ink", ink.width >= px * 0.70)
            assertTrue("digits span ≥ 45% of the height at $px px: $ink", ink.height >= px * 0.45)
            // Ink centred vertically (within 10%) — the line box's descent must not push it low.
            val inkCentre = (ink.top + ink.bottom) / 2.0
            assertEquals("ink centred at $px px: $ink", px / 2.0, inkCentre, px * 0.10)
            // Opaque dark tile behind the digits so they read on any panel colour.
            val corner = img.getRGB(px / 8, px / 2)
            assertTrue("tile is opaque", (corner ushr 24) > 200)
        }
    }

    @Test
    fun threeCharacterAndPlaceholderTextStayInsideTheIcon() {
        for (temp in listOf(-12f, 104f, null)) {
            val ink = ink(render(temp, 96))
            println("TemperatureTrayPainterTest: temp=$temp ink=$ink")
            assertTrue("inside left/right: $ink", ink.left >= 1 && ink.right <= 94)
            assertTrue("inside top/bottom: $ink", ink.top >= 1 && ink.bottom <= 94)
        }
    }
}
