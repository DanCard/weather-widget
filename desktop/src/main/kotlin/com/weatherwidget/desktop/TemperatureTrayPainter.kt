package com.weatherwidget.desktop

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

/**
 * The main window's icon (panel/taskbar): the current temperature as a whole number on the dark
 * window-icon tile ([drawWindowIconTile]), so it reads at the ~20 px a panel button gives it and on
 * any panel or active-button colour. Other windows show a glyph instead ([WindowGlyphIconPainter]).
 *
 * Every size is a fraction of the canvas the window toolkit asks for (Compose rasterises this at
 * 96×96 on a 4K panel), never a fixed sp — fixed sizes left "56.9" filling a quarter of the icon.
 * Measured with [createTrayTextMeasurer]'s density-1 measurer, so sp == px here.
 */
class TemperatureTrayPainter(
    private val temperature: Float?,
    private val textMeasurer: TextMeasurer,
    private val useCelsius: Boolean,
) : Painter() {
    override val intrinsicSize: Size = Size(24f, 24f)

    override fun DrawScope.onDraw() {
        drawWindowIconTile()

        val tempText = temperature?.let { formatTrayTemperature(it, useCelsius) } ?: "--"
        // Lifted toward white: the deep cold blue alone is too dim on a dark tile at icon size.
        val textColor = lerp(trayTempToColor(temperature ?: 70f), Color.White, TEXT_LIGHTEN)
        val style = TextStyle(color = textColor, fontWeight = FontWeight.Bold)

        // Scale from one probe measurement so the digits fill the tile's width, capped by height.
        val probePx = 100f
        val probe = textMeasurer.measure(tempText, style.copy(fontSize = probePx.sp))
        val byWidth = probePx * (size.width * TEXT_WIDTH_FRACTION) / probe.size.width.coerceAtLeast(1)
        val byHeight = probePx * (size.height * TEXT_HEIGHT_FRACTION) / (probePx * DIGIT_CAP_FRACTION)
        val fontPx = minOf(byWidth, byHeight)
        val textLayout = textMeasurer.measure(tempText, style.copy(fontSize = fontPx.sp))

        // Centre the digits' ink (baseline up to cap height), not the line box, which carries
        // ascent/descent padding that would push the numbers low.
        val inkCentreFromTop = textLayout.firstBaseline - fontPx * DIGIT_CAP_FRACTION / 2f
        drawText(
            textLayoutResult = textLayout,
            topLeft = Offset(
                x = center.x - textLayout.size.width / 2f,
                y = center.y - inkCentreFromTop,
            ),
        )
    }

    private companion object {
        const val TEXT_LIGHTEN = 0.3f
        const val TEXT_WIDTH_FRACTION = 0.92f
        const val TEXT_HEIGHT_FRACTION = 0.62f

        /** Bold sans digit height as a fraction of font size (≈ cap height). */
        const val DIGIT_CAP_FRACTION = 0.72f
    }
}

/** Temp→color tuned for text legibility on dark backgrounds (tray icon, observations list). */
internal fun trayTempToColor(temp: Float): Color {
    val colorCold = Color(0xFF007AFF) // Deeper blue for better contrast
    val colorMild = Color(0xFFE8A24E)
    val colorHot = Color(0xFFFF3B30)  // Vivid red

    return when {
        temp <= 50f -> colorCold
        temp >= 90f -> colorHot
        temp <= 70f -> lerp(colorCold, colorMild, (temp - 50f) / 20f)
        else -> lerp(colorMild, colorHot, (temp - 70f) / 20f)
    }
}

/** Whole degrees: a tenth is unreadable at panel-icon size (the genmon panel text keeps it). */
internal fun formatTrayTemperature(temperature: Float, useCelsius: Boolean): String {
    val displayVal = com.weatherwidget.shared.util.TempUtils.display(temperature, useCelsius)
    return displayVal.roundToInt().toString()
}
