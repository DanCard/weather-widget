package com.weatherwidget.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.res.painterResource

/**
 * Panel/taskbar icons for the app's windows. The main Weather Widget window shows the live
 * temperature ([TemperatureTrayPainter]); every other window shows a glyph for what it is — where
 * one exists, the same glyph as the header button that opens it — on the same dark tile, so they
 * read as one family and stay distinct in the tasklist and the Alt-Tab switcher.
 */

private val WINDOW_ICON_TILE_COLOR = Color(0xFF15181E)
private const val WINDOW_ICON_TILE_CORNER_FRACTION = 0.18f

/** Light grey, not white: the temperature tile stays the one coloured icon. */
private val WINDOW_GLYPH_TINT = Color(0xFFD5D9E0)

/** Glyph side as a fraction of the tile: big enough to read at ~20 px, with a margin to the edge. */
private const val WINDOW_GLYPH_FRACTION = 0.72f

/** The dark rounded tile every window icon sits on; clears the canvas first (icons are reused). */
internal fun DrawScope.drawWindowIconTile() {
    drawRect(color = Color.Transparent, size = size, blendMode = BlendMode.Clear)
    drawRoundRect(
        color = WINDOW_ICON_TILE_COLOR,
        size = size,
        cornerRadius = CornerRadius(size.minDimension * WINDOW_ICON_TILE_CORNER_FRACTION),
    )
}

/** A window glyph ([glyph], tinted [WINDOW_GLYPH_TINT]) centred on the window-icon tile. */
internal class WindowGlyphIconPainter(private val glyph: Painter) : Painter() {
    override val intrinsicSize: Size = Size(24f, 24f)

    override fun DrawScope.onDraw() {
        drawWindowIconTile()
        val side = size.minDimension * WINDOW_GLYPH_FRACTION
        translate(left = (size.width - side) / 2f, top = (size.height - side) / 2f) {
            with(glyph) { draw(Size(side, side), colorFilter = ColorFilter.tint(WINDOW_GLYPH_TINT)) }
        }
    }
}

/** Window icon from a drawable in `resources/drawable` (the header buttons' glyphs). */
@Composable
internal fun rememberWindowGlyphIcon(drawablePath: String): Painter {
    val glyph = painterResource(drawablePath)
    return remember(glyph) { WindowGlyphIconPainter(glyph) }
}

/** Window icon from a Material icon, for windows with no header glyph of their own. */
@Composable
internal fun rememberWindowGlyphIcon(vector: ImageVector): Painter {
    val glyph = rememberVectorPainter(vector)
    return remember(glyph) { WindowGlyphIconPainter(glyph) }
}
