package com.weatherwidget.shared.util

import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

@Category(ShortDuration::class)
class FullscreenHeaderSpacingTest {

    @Test
    fun `Fold-4 inner width gets full 52dp button zones and 10dp pill margins`() {
        val hourly = FullscreenHeaderSpacing.resolve(
            headerWidthDp = 690f,
            leftClusterWidthDp = 92f,
            dateWidthDp = 78f,
            sourcePillWidthDp = 64f,
            iconButtonCount = 6,
            headerHorizontalPaddingDp = 14f,
        )
        assertEquals(52f, hourly.buttonZoneWidthDp, 0.01f)
        assertEquals(44f, hourly.buttonHeightDp, 0.01f)
        assertEquals(16f, hourly.iconHorizontalPaddingDp, 0.01f)
        assertEquals(12f, hourly.iconVerticalPaddingDp, 0.01f)
        assertEquals(10f, hourly.pillHorizontalMarginDp, 0.01f)

        // Daily view with delta + rain % still fits full 52dp zones on 690dp.
        val dailyWithRain = FullscreenHeaderSpacing.resolve(
            headerWidthDp = 690f,
            leftClusterWidthDp = 170f,
            dateWidthDp = 48f,
            sourcePillWidthDp = 64f,
            iconButtonCount = 6,
            headerHorizontalPaddingDp = 14f,
        )
        assertEquals(52f, dailyWithRain.buttonZoneWidthDp, 0.01f)
        assertEquals(10f, dailyWithRain.pillHorizontalMarginDp, 0.01f)
    }

    @Test
    fun `medium-wide tight header clamps smoothly between min and preferred without overflowing`() {
        // 460dp hits the >=450dp rung (preferred 52dp) but 6 buttons + pill + left + date exceed 460dp.
        val spec = FullscreenHeaderSpacing.resolve(
            headerWidthDp = 460f,
            leftClusterWidthDp = 110f,
            dateWidthDp = 70f,
            sourcePillWidthDp = 50f,
            iconButtonCount = 6,
            headerHorizontalPaddingDp = 14f,
        )
        assertTrue(
            "Expected clamped zone between 26dp and 52dp, got ${spec.buttonZoneWidthDp}",
            spec.buttonZoneWidthDp in 26f..51.9f,
        )
        assertTrue(
            "Expected clamped pill margin between 2dp and 10dp, got ${spec.pillHorizontalMarginDp}",
            spec.pillHorizontalMarginDp in 2f..9.9f,
        )
        val totalRight = 6 * spec.buttonZoneWidthDp + 50f + 2f * spec.pillHorizontalMarginDp
        val availableRight = 460f - 14f - 110f - (70f + FullscreenHeaderSpacing.MIN_DATE_BREATHING_DP)
        assertEquals(availableRight, totalRight, 0.1f)
    }

    @Test
    fun `narrow Fold-4 cover width clamps down to minZoneDp and MIN_PILL_MARGIN_DP`() {
        val spec = FullscreenHeaderSpacing.resolve(
            headerWidthDp = 344f,
            leftClusterWidthDp = 130f,
            dateWidthDp = 70f,
            sourcePillWidthDp = 50f,
            iconButtonCount = 6,
            headerHorizontalPaddingDp = 14f,
        )
        assertEquals(HeaderButtonZone.minZoneDp(FullscreenHeaderSpacing.ICON_SIZE_DP), spec.buttonZoneWidthDp, 0.01f)
        assertEquals(FullscreenHeaderSpacing.MIN_PILL_MARGIN_DP, spec.pillHorizontalMarginDp, 0.01f)
        assertEquals(3f, spec.iconHorizontalPaddingDp, 0.01f)
    }

    @Test
    fun `standard 412dp phone uses 32dp preferred rung when roomy and clamps when daily row is full`() {
        val roomy = FullscreenHeaderSpacing.resolve(
            headerWidthDp = 412f,
            leftClusterWidthDp = 90f,
            dateWidthDp = 45f,
            sourcePillWidthDp = 46f,
            iconButtonCount = 5,
            headerHorizontalPaddingDp = 14f,
        )
        assertEquals(32f, roomy.buttonZoneWidthDp, 0.01f)
        assertEquals(4f, roomy.pillHorizontalMarginDp, 0.01f)

        val tight = FullscreenHeaderSpacing.resolve(
            headerWidthDp = 412f,
            leftClusterWidthDp = 175f,
            dateWidthDp = 60f,
            sourcePillWidthDp = 54f,
            iconButtonCount = 6,
            headerHorizontalPaddingDp = 14f,
        )
        assertEquals(26f, tight.buttonZoneWidthDp, 0.01f)
        assertEquals(2f, tight.pillHorizontalMarginDp, 0.01f)
    }

    @Test
    fun `padding keeps icon glyph size invariant at every width`() {
        for (width in listOf(320f, 344f, 412f, 430f, 460f, 540f, 690f, 900f)) {
            val spec = FullscreenHeaderSpacing.resolve(
                headerWidthDp = width,
                leftClusterWidthDp = 100f,
                dateWidthDp = 75f,
                sourcePillWidthDp = 52f,
                iconButtonCount = 6,
                headerHorizontalPaddingDp = 14f,
            )
            assertEquals(
                "Icon width mismatch at ${width}dp",
                FullscreenHeaderSpacing.ICON_SIZE_DP,
                spec.buttonZoneWidthDp - 2f * spec.iconHorizontalPaddingDp,
                0.01f,
            )
            assertEquals(
                "Icon height mismatch at ${width}dp",
                FullscreenHeaderSpacing.ICON_SIZE_DP,
                spec.buttonHeightDp - 2f * spec.iconVerticalPaddingDp,
                0.01f,
            )
        }
    }

    @Test
    fun `preferredPillMarginDp follows air rungs smoothly`() {
        assertEquals(10f, FullscreenHeaderSpacing.preferredPillMarginDp(32f), 0.01f)
        assertEquals(6f, FullscreenHeaderSpacing.preferredPillMarginDp(20f), 0.01f)
        assertEquals(4f, FullscreenHeaderSpacing.preferredPillMarginDp(12f), 0.01f)
        assertEquals(3f, FullscreenHeaderSpacing.preferredPillMarginDp(8f), 0.01f)
        assertEquals(2f, FullscreenHeaderSpacing.preferredPillMarginDp(6f), 0.01f)
    }
}
