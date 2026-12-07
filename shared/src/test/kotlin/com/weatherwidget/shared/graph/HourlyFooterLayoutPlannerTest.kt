package com.weatherwidget.shared.graph

import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

@Category(ShortDuration::class)
class HourlyFooterLayoutPlannerTest {
    @Test
    fun `height gate matches 450dp threshold and accounts for downscaled bitmap scale`() {
        assertFalse(HourlyFooterLayoutPlanner.shouldStack(93f))
        assertFalse(HourlyFooterLayoutPlanner.shouldStack(265f))
        assertFalse(HourlyFooterLayoutPlanner.shouldStack(341f))
        assertFalse(HourlyFooterLayoutPlanner.shouldStack(449.9f))
        assertTrue(HourlyFooterLayoutPlanner.shouldStack(450f))
        assertTrue(HourlyFooterLayoutPlanner.shouldStack(482f))
        assertTrue(HourlyFooterLayoutPlanner.shouldStack(728f))

        // Fold 4 home-screen 3-row widget #345: 662x341dp downscaled to 661x340px (scale=0.38043445 @ 420dpi)
        // stays inline so the widget graph keeps maximum height.
        val fold3RowWidgetDp = HourlyFooterLayoutPlanner.logicalHeightDp(
            heightPx = 340f,
            density = 2.625f,
            scale = 0.38043445f,
        )
        assertEquals(340.5f, fold3RowWidgetDp, 0.5f)
        assertFalse(HourlyFooterLayoutPlanner.shouldStack(fold3RowWidgetDp))

        // Pixel Tablet 6-row widget #11: 672x482dp downscaled to 560x402px (scale=0.4167284 @ 320dpi) -> stacks.
        val tabletWidgetDp = HourlyFooterLayoutPlanner.logicalHeightDp(
            heightPx = 402f,
            density = 2.0f,
            scale = 0.4167284f,
        )
        assertEquals(482.3f, tabletWidgetDp, 0.5f)
        assertTrue(HourlyFooterLayoutPlanner.shouldStack(tabletWidgetDp))

        // Fold 4 fullscreen hourly graph (1912px @ 420dpi, scale=1f) -> ~728dp -> stacks.
        val foldFullscreenDp = HourlyFooterLayoutPlanner.logicalHeightDp(
            heightPx = 1912f,
            density = 2.625f,
            scale = 1f,
        )
        assertEquals(728.4f, foldFullscreenDp, 0.5f)
        assertTrue(HourlyFooterLayoutPlanner.shouldStack(foldFullscreenDp))

        // Desktop default 320dp popup (~265dp graph canvas @ 2x display density, scale=1f).
        val desktopCompactDp = HourlyFooterLayoutPlanner.logicalHeightDp(
            heightPx = 530f,
            density = 2f,
            scale = 1f,
        )
        assertEquals(265f, desktopCompactDp, 0.01f)
        assertFalse(HourlyFooterLayoutPlanner.shouldStack(desktopCompactDp))
    }

    @Test
    fun `date label center clamps inward when there is room`() {
        val center = HourlyFooterLayoutPlanner.placeDateLabelCenter(
            centerX = 5f,
            leftExtent = 30f,
            rightExtent = 30f,
            widthPx = 800,
            previousRightPx = Float.NEGATIVE_INFINITY,
            minGapPx = 6f,
        )
        assertEquals(30f, center!!, 0.001f)
    }

    @Test
    fun `date label center drops overlap and oversized labels`() {
        assertNull(
            HourlyFooterLayoutPlanner.placeDateLabelCenter(
                centerX = 110f,
                leftExtent = 30f,
                rightExtent = 30f,
                widthPx = 800,
                previousRightPx = 100f,
                minGapPx = 6f,
            ),
        )
        assertNull(
            HourlyFooterLayoutPlanner.placeDateLabelCenter(
                centerX = 100f,
                leftExtent = 120f,
                rightExtent = 120f,
                widthPx = 200,
                previousRightPx = Float.NEGATIVE_INFINITY,
                minGapPx = 6f,
            ),
        )
    }

    @Test
    fun `oversized icon group retries without icon instead of throwing`() {
        val plan = plan(
            items =
                listOf(
                    input(index = 0, x = 20f, hasIcon = true),
                    input(index = 1, x = 60f),
                ),
            widthPx = 80,
            iconSizePx = 70f,
            textWidth = 20f,
        )

        assertFalse(plan.drawsIcons)
        assertFalse(plan.stacked)
        assertEquals(2, plan.placements.size)
        assertTrue(plan.placements.all { it.iconBounds == null })
    }

    @Test
    fun `text wider than canvas is dropped without throwing`() {
        val plan = plan(
            items = listOf(input(index = 0, x = 20f)),
            widthPx = 40,
            textWidth = 60f,
        )

        assertTrue(plan.placements.isEmpty())
    }

    @Test
    fun `all overlapping candidates use sparse fallback and drop collisions`() {
        val items = (0 until 12).map { input(index = it, x = it * 3f) }
        val plan = plan(
            items = items,
            widthPx = 120,
            minSpacingPx = 1f,
            textWidth = 45f,
        )

        assertTrue(plan.usedFallback)
        assertFalse(plan.drawsIcons)
        assertFalse(plan.stacked)
        assertEquals(2.2f, plan.spacingPx, 0.001f)
        plan.placements.zipWithNext().forEach { (left, right) ->
            assertTrue(left.textBounds.right + 3f <= right.textBounds.left)
        }
    }

    @Test
    fun `missing icon callback produces a text-only plan`() {
        val plan = plan(
            items = listOf(input(index = 0, x = 40f, hasIcon = true)),
            iconsAvailable = false,
            stacked = true,
        )

        assertFalse(plan.drawsIcons)
        assertFalse(plan.stacked)
        assertNull(plan.placements.single().iconBounds)
    }

    @Test
    fun `stacked mode centers icon above every label including rightmost tick`() {
        val items = listOf(
            input(index = 0, x = 0f, hasIcon = true),
            input(index = 1, x = 100f, hasIcon = true),
            input(index = 2, x = 200f, hasIcon = true),
        )
        val inlinePlan = plan(items = items, widthPx = 200, iconSizePx = 18f, textWidth = 24f, stacked = false)
        val stackedPlan = plan(
            items = items,
            widthPx = 200,
            heightPx = 400,
            iconSizePx = 18f,
            textWidth = 24f,
            stacked = true,
            stackedIconGapPx = 4f,
        )

        assertFalse(inlinePlan.stacked)
        assertNull("Inline mode omits rightmost clock-hour icon", inlinePlan.placements.last().iconBounds)

        assertTrue(stackedPlan.stacked)
        assertTrue(stackedPlan.drawsIcons)
        assertEquals(3, stackedPlan.placements.size)
        stackedPlan.placements.forEach { placement ->
            val icon = placement.iconBounds
            assertNotNull("Stacked mode keeps icon for index=${placement.itemIndex}", icon)
            val iconCenter = (icon!!.left + icon.right) / 2f
            assertEquals(placement.textCenterX, iconCenter, 0.01f)
            assertEquals(placement.textBounds.top - 4f, icon.bottom, 0.01f)
            assertEquals(18f, icon.height, 0.01f)
            assertTrue("Icon stays within left edge: $icon", icon.left >= -0.01f)
            assertTrue("Icon stays within right edge: $icon", icon.right <= 200.01f)
            assertTrue("Text stays within left edge: ${placement.textBounds}", placement.textBounds.left >= -0.01f)
            assertTrue("Text stays within right edge: ${placement.textBounds}", placement.textBounds.right <= 200.01f)
            val obstacle = placement.obstacleBounds(stacked = true)
            assertNotNull(obstacle)
            assertEquals(icon.top, obstacle!!.top, 0.01f)
            assertEquals(placement.textBounds.bottom, obstacle.bottom, 0.01f)
        }
    }

    @Test
    fun `stacked mode clamps icon inside edges when icon is wider than text`() {
        val items = listOf(
            input(index = 0, x = 0f, hasIcon = true),
            input(index = 1, x = 200f, hasIcon = true),
        )
        val plan = plan(
            items = items,
            widthPx = 200,
            heightPx = 400,
            iconSizePx = 30f,
            textWidth = 14f,
            stacked = true,
            stackedIconGapPx = 2f,
        )

        val firstIcon = plan.placements.first().iconBounds!!
        val lastIcon = plan.placements.last().iconBounds!!
        assertEquals(0f, firstIcon.left, 0.01f)
        assertEquals(15f, plan.placements.first().textCenterX, 0.01f)
        assertEquals(200f, lastIcon.right, 0.01f)
        assertEquals(185f, plan.placements.last().textCenterX, 0.01f)
    }

    @Test
    fun `stacked mode keeps icons at spacing where inline side-by-side overlaps`() {
        // 5 ticks spaced 30px apart across 120px width: textWidth=22, iconSize=20, gap=2, minGap=3.
        // Inline width = 22 + 2 + 20 = 44px > 30px -> drops icons.
        // Stacked width = max(22, 20) = 22px + 3px = 25px <= 30px -> keeps all 5 icons!
        val items = (0 until 5).map { i -> input(index = i, x = 11f + i * 30f, hasIcon = true) }

        val inlinePlan = plan(
            items = items,
            widthPx = 142,
            minSpacingPx = 20f,
            iconSizePx = 20f,
            textWidth = 22f,
            stacked = false,
        )
        val stackedPlan = plan(
            items = items,
            widthPx = 142,
            heightPx = 400,
            minSpacingPx = 20f,
            iconSizePx = 20f,
            textWidth = 22f,
            stacked = true,
            stackedIconGapPx = 2f,
        )

        assertFalse("Inline should drop icons at 30px spacing", inlinePlan.drawsIcons)
        assertTrue("Stacked should preserve icons at 30px spacing", stackedPlan.drawsIcons)
        assertTrue(stackedPlan.stacked)
        assertEquals(5, stackedPlan.placements.size)
        assertTrue(stackedPlan.placements.all { it.iconBounds != null })
    }

    @Test
    fun `bandHeightPx, verticalBand, slotWidthPx, and placeSlot agree across inline and stacked`() {
        assertEquals(38f, HourlyFooterLayoutPlanner.slotWidthPx(20f, 16f, 2f, stacked = false), 0.01f)
        assertEquals(20f, HourlyFooterLayoutPlanner.slotWidthPx(20f, 16f, 2f, stacked = true), 0.01f)
        assertEquals(24f, HourlyFooterLayoutPlanner.slotWidthPx(20f, 24f, 2f, stacked = true), 0.01f)

        val inlineBandHeight = HourlyFooterLayoutPlanner.bandHeightPx(
            stacked = false, drawsIcons = true, textHeightPx = 16f, iconSizePx = 12f, stackedIconGapPx = 2f,
        )
        val stackedBandHeight = HourlyFooterLayoutPlanner.bandHeightPx(
            stacked = true, drawsIcons = true, textHeightPx = 16f, iconSizePx = 12f, stackedIconGapPx = 2f,
        )
        assertEquals(16f, inlineBandHeight, 0.01f)
        assertEquals(30f, stackedBandHeight, 0.01f)

        val band = HourlyFooterLayoutPlanner.verticalBand(
            heightPx = 500f,
            textAscent = -16f,
            textDescent = 0f,
            iconSizePx = 12f,
            stackedIconGapPx = 2f,
            footerBottomInsetPx = 0f,
            stacked = true,
            drawsIcons = true,
        )
        assertEquals(stackedBandHeight, band.bandHeightPx, 0.01f)
        assertEquals(470f, band.footerTopPx, 0.01f)
        assertEquals(470f, band.iconTopPx, 0.01f)
        assertEquals(482f, band.iconBottomPx, 0.01f)
        assertEquals(484f, band.textTopPx, 0.01f)
        assertEquals(500f, band.textBottomPx, 0.01f)

        val rightEdgeSlot = HourlyFooterLayoutPlanner.placeSlot(
            centerX = 400f,
            textWidthPx = 22f,
            textHeightPx = 16f,
            iconSizePx = 12f,
            inlineGapPx = 2f,
            widthPx = 400f,
            edgeMarginPx = 4f,
            band = band,
            stacked = true,
            drawIcon = true,
        )
        assertEquals(385f, rightEdgeSlot.textCenterX, 0.01f)
        assertEquals(374f, rightEdgeSlot.textLeftPx, 0.01f)
        assertEquals(484f, rightEdgeSlot.textTopPx, 0.01f)
        val rightIcon = rightEdgeSlot.iconBounds
        assertNotNull(rightIcon)
        assertEquals(385f, (rightIcon!!.left + rightIcon.right) / 2f, 0.01f)
        assertEquals(470f, rightIcon.top, 0.01f)
        assertEquals(482f, rightIcon.bottom, 0.01f)

        // Trimming blank font-leading above the digits lowers iconBottom toward the ink top and
        // shrinks bandHeight by the exact trimmed amount.
        val trimmedBandHeight = HourlyFooterLayoutPlanner.bandHeightPx(
            stacked = true,
            drawsIcons = true,
            textHeightPx = 16f,
            iconSizePx = 12f,
            stackedIconGapPx = 1f,
            textBlankAboveInkPx = 4f,
        )
        val trimmedBand = HourlyFooterLayoutPlanner.verticalBand(
            heightPx = 500f,
            textAscent = -16f,
            textDescent = 0f,
            iconSizePx = 12f,
            stackedIconGapPx = 1f,
            footerBottomInsetPx = 0f,
            stacked = true,
            drawsIcons = true,
            textBlankAboveInkPx = 4f,
        )
        assertEquals(25f, trimmedBandHeight, 0.01f)
        assertEquals(trimmedBandHeight, trimmedBand.bandHeightPx, 0.01f)
        assertEquals(484f + 4f - 1f, trimmedBand.iconBottomPx, 0.01f)
        assertEquals(475f, trimmedBand.footerTopPx, 0.01f)
    }

    private fun input(
        index: Int,
        x: Float,
        hasIcon: Boolean = false,
    ) = HourlyFooterLayoutPlanner.LabelInput(
        itemIndex = index,
        centerX = x,
        text = "${index}p",
        showLabel = true,
        hasIcon = hasIcon,
        isDateLabel = false,
    )

    private fun plan(
        items: List<HourlyFooterLayoutPlanner.LabelInput>,
        widthPx: Int = 200,
        heightPx: Int = 100,
        minSpacingPx: Float = 20f,
        iconSizePx: Float = 15f,
        textWidth: Float = 20f,
        iconsAvailable: Boolean = true,
        stacked: Boolean = false,
        stackedIconGapPx: Float = 2f,
    ): HourlyFooterLayoutPlanner.Plan =
        HourlyFooterLayoutPlanner.plan(
            items = items,
            widthPx = widthPx,
            heightPx = heightPx,
            minSpacingPx = minSpacingPx,
            textAscent = -10f,
            textDescent = 2f,
            measureText = { textWidth },
            iconSizePx = iconSizePx,
            iconTextGapPx = 2f,
            footerBottomInsetPx = 1f,
            minLabelGapPx = 3f,
            dateLabelGapPx = 6f,
            iconsAvailable = iconsAvailable,
            stacked = stacked,
            stackedIconGapPx = stackedIconGapPx,
        )
}
