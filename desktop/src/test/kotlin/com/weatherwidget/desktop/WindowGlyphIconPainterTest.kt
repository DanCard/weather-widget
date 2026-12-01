package com.weatherwidget.desktop

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.ColorPainter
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
 * Rasterises [WindowGlyphIconPainter] the way `Window(icon = …)` does and checks the glyph lands
 * centred on the shared dark tile, tinted grey whatever its own colour (the header drawables mix
 * white and red). A solid red [ColorPainter] stands in for the glyph so its ink is the full square.
 */
@Category(MediumDuration::class)
class WindowGlyphIconPainterTest {
    private fun render(px: Int): BufferedImage =
        WindowGlyphIconPainter(ColorPainter(Color.Red))
            .toAwtImage(Density(1f), LayoutDirection.Ltr, Size(px.toFloat(), px.toFloat()))
            .let { img ->
                BufferedImage(img.getWidth(null), img.getHeight(null), BufferedImage.TYPE_INT_ARGB)
                    .also { it.createGraphics().apply { drawImage(img, 0, 0, null); dispose() } }
            }

    @Test
    fun glyphIsCentredTintedAndOnTheTile() {
        for (px in listOf(96, 32)) {
            val img = render(px)
            var l = px; var t = px; var r = -1; var b = -1
            for (y in 0 until px) for (x in 0 until px) {
                val c = img.getRGB(x, y)
                if (((c shr 8) and 0xFF) > 150) { l = minOf(l, x); t = minOf(t, y); r = maxOf(r, x); b = maxOf(b, y) }
            }
            println("WindowGlyphIconPainterTest: px=$px glyph=[$l,$t]-[$r,$b]")
            val side = r - l + 1
            assertEquals("glyph ≈ 72% of the tile at $px px", px * 0.72, side.toDouble(), 2.0)
            assertEquals("centred horizontally", px / 2.0, (l + r + 1) / 2.0, 1.0)
            assertEquals("centred vertically", px / 2.0, (t + b + 1) / 2.0, 1.0)

            val centre = img.getRGB(px / 2, px / 2)
            val red = (centre shr 16) and 0xFF; val green = (centre shr 8) and 0xFF
            assertTrue("glyph tinted grey, not its own red: ${Integer.toHexString(centre)}", red - green < 30)

            val margin = img.getRGB(px / 2, px / 16)
            assertTrue("opaque dark tile around the glyph: ${Integer.toHexString(margin)}",
                (margin ushr 24) > 200 && ((margin shr 16) and 0xFF) < 60)
        }
    }
}
