package com.weatherwidget.desktop

import androidx.compose.ui.unit.sp
import com.weatherwidget.shared.graph.HourlyFooterLayoutPlanner
import com.weatherwidget.shared.graph.HourlyGraphDefaults
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

@Category(ShortDuration::class)
class DesktopHourlyFooterTest {

    @Test
    fun `compact and medium desktop windows keep inline single-row footer`() {
        // Default 380x320dp window has ~265dp graph canvas (530px @ 2x density).
        val footer = computeHourlyFooter(
            labelFontSize = 12.sp,
            iconPx = 24f,
            labelHeightPx = 32f,
            canvasHeightPx = 530f,
            density = 2f,
            scale = 1f,
        )

        assertFalse("Compact desktop canvas (<450dp) should stay inline", footer.stacked)
        assertEquals(32f, footer.bandHeight, 0.01f)
        val expectedTopGap = HourlyGraphDefaults.FOOTER_STACKED_TOP_GAP_DP * 2f * 1f
        assertEquals(expectedTopGap, footer.topGapPx, 0.01f)
        assertEquals(530f - (32f + expectedTopGap), footer.graphBottom(530f), 0.01f)

        // Medium ~380dp canvas (760px @ 2x density) also stays inline to preserve graph height.
        val mediumFooter = computeHourlyFooter(
            labelFontSize = 18.sp,
            iconPx = 36f,
            labelHeightPx = 48f,
            canvasHeightPx = 760f,
            density = 2f,
            scale = 1.5f,
        )
        assertFalse("Medium desktop canvas (380dp < 450dp) should stay inline", mediumFooter.stacked)
    }

    @Test
    fun `tall desktop window stacks icon above label and reserves taller band`() {
        // Tall 952x987dp window has ~870dp graph canvas (1740px @ 2x density, scale=3f).
        val scale = 3f
        val density = 2f
        val iconPx = 12f * density * scale
        val labelHeightPx = 16f * density * scale
        val blankAboveInkPx = 18f
        val canvasHeightPx = 870f * density

        val footer = computeHourlyFooter(
            labelFontSize = (12f * scale).sp,
            iconPx = iconPx,
            labelHeightPx = labelHeightPx,
            canvasHeightPx = canvasHeightPx,
            density = density,
            scale = scale,
            textBlankAboveInkPx = blankAboveInkPx,
        )

        val expectedGap = HourlyGraphDefaults.FOOTER_STACKED_ICON_GAP_DP * density * scale
        val expectedTopGap = HourlyGraphDefaults.FOOTER_STACKED_TOP_GAP_DP * density * scale
        val expectedBand = iconPx + expectedGap + (labelHeightPx - blankAboveInkPx)
        assertTrue("Tall desktop canvas (>=450dp) should stack", footer.stacked)
        assertEquals(expectedGap, footer.stackedIconGapPx, 0.01f)
        assertEquals(expectedTopGap, footer.topGapPx, 0.01f)
        assertEquals(blankAboveInkPx, footer.textBlankAboveInkPx, 0.01f)
        assertEquals(expectedBand, footer.bandHeight, 0.01f)
        assertEquals(canvasHeightPx - (expectedBand + expectedTopGap), footer.graphBottom(canvasHeightPx), 0.01f)

        // Verify stacked vertical band + right-edge slot keeps the rightmost icon inside canvas
        // and places iconBottom exactly expectedGap above the trimmed text ink top.
        val band = HourlyFooterLayoutPlanner.verticalBand(
            heightPx = canvasHeightPx,
            textAscent = -footer.labelHeightPx,
            textDescent = 0f,
            iconSizePx = footer.iconPx,
            stackedIconGapPx = footer.stackedIconGapPx,
            footerBottomInsetPx = footer.margin,
            stacked = footer.stacked,
            drawsIcons = true,
            textBlankAboveInkPx = footer.textBlankAboveInkPx,
        )
        val slot = HourlyFooterLayoutPlanner.placeSlot(
            centerX = 1900f,
            textWidthPx = 90f,
            textHeightPx = labelHeightPx,
            iconSizePx = iconPx,
            inlineGapPx = 2f * density * scale,
            widthPx = 1900f,
            edgeMarginPx = 4f * scale,
            band = band,
            stacked = true,
            drawIcon = true,
        )
        assertNotNull("Stacked desktop footer keeps rightmost tick icon", slot.iconBounds)
        assertEquals(slot.textTopPx + blankAboveInkPx - expectedGap, slot.iconBounds!!.bottom, 0.01f)
        assertTrue(slot.iconBounds!!.right <= 1900f)
        assertTrue(slot.textLeftPx + 90f <= 1900f)
    }

    @Test
    fun `stacked desktop footer shrinks horizontal slot footprint vs inline`() {
        val inlineWidth = HourlyFooterLayoutPlanner.slotWidthPx(
            textWidthPx = 60f,
            iconSizePx = 36f,
            inlineGapPx = 6f,
            stacked = false,
        )
        val stackedWidth = HourlyFooterLayoutPlanner.slotWidthPx(
            textWidthPx = 60f,
            iconSizePx = 36f,
            inlineGapPx = 6f,
            stacked = true,
        )
        assertEquals(102f, inlineWidth, 0.01f)
        assertEquals(60f, stackedWidth, 0.01f)
        assertTrue(stackedWidth < inlineWidth)
    }
}
