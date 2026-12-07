package com.weatherwidget.shared.util

import kotlin.math.roundToInt

/**
 * Width-responsive right-side button sizing for the full-screen interactive header
 * (`plans/261207-fullscreen-header-button-spacing.md`).
 *
 * Reuses [HeaderButtonZone]'s width-based air rungs so wide screens (e.g. unfolded Fold-4 at
 * 690 dp, tablets, landscape) give generous touch targets and visual separation without shifting
 * buttons on source toggles, while narrow or medium-tight rows clamp smoothly down toward
 * [HeaderButtonZone.minZoneDp] so the date label is not crushed.
 */
object FullscreenHeaderSpacing {
    const val ICON_SIZE_DP = 20f
    const val BUTTON_HEIGHT_DP = 44f
    const val MIN_PILL_MARGIN_DP = 2f
    const val MIN_DATE_BREATHING_DP = 12f
    private const val PILL_MARGIN_FRACTION_OF_AIR = 0.3125f

    data class Spec(
        val buttonZoneWidthDp: Float,
        val buttonHeightDp: Float,
        val iconHorizontalPaddingDp: Float,
        val iconVerticalPaddingDp: Float,
        val pillHorizontalMarginDp: Float,
    )

    /**
     * Preferred symmetric horizontal margin around the source pill for a given button [airDp].
     * At 32 dp air (16 dp half-air on each neighboring button), 10 dp pill margin yields 26 dp
     * between neighbor icon glyph and pill capsule edge, matching the 32 dp rhythm between line icons.
     */
    fun preferredPillMarginDp(airDp: Float): Float =
        (airDp * PILL_MARGIN_FRACTION_OF_AIR).roundToInt().toFloat().coerceAtLeast(MIN_PILL_MARGIN_DP)

    /**
     * Resolves right-side button widths, icon paddings, and symmetric source-pill margins in dp.
     *
     * Pass [sourcePillWidthDp] measured across the widest enabled source label so cycling sources
     * does not shift buttons horizontally when the row fits comfortably.
     */
    fun resolve(
        headerWidthDp: Float,
        leftClusterWidthDp: Float,
        dateWidthDp: Float,
        sourcePillWidthDp: Float,
        iconButtonCount: Int,
        headerHorizontalPaddingDp: Float = 0f,
        iconDp: Float = ICON_SIZE_DP,
    ): Spec {
        val safeWidth = headerWidthDp.coerceAtLeast(0f)
        val innerWidth = (safeWidth - headerHorizontalPaddingDp.coerceAtLeast(0f)).coerceAtLeast(0f)
        val safeButtons = iconButtonCount.coerceAtLeast(0)
        val preferredAir = HeaderButtonZone.airDp(safeWidth)
        val preferredZone = HeaderButtonZone.zoneDp(iconDp, safeWidth)
        val minZone = HeaderButtonZone.minZoneDp(iconDp)
        val preferredPillMargin = preferredPillMarginDp(preferredAir)

        val dateReserve = if (dateWidthDp > 0f) dateWidthDp + MIN_DATE_BREATHING_DP else 0f
        val availableRight = (innerWidth - leftClusterWidthDp.coerceAtLeast(0f) - dateReserve).coerceAtLeast(0f)
        val safePillWidth = sourcePillWidthDp.coerceAtLeast(0f)
        val preferredRight = safeButtons * preferredZone + safePillWidth + 2f * preferredPillMargin

        val zoneDp: Float
        val pillMarginDp: Float
        if (safeButtons == 0 || preferredRight <= availableRight) {
            zoneDp = preferredZone
            pillMarginDp = preferredPillMargin
        } else {
            val minRight = safeButtons * minZone + safePillWidth + 2f * MIN_PILL_MARGIN_DP
            val excessPreferred = preferredRight - minRight
            val ratio = if (excessPreferred <= 0f) {
                0f
            } else {
                ((availableRight - minRight) / excessPreferred).coerceIn(0f, 1f)
            }
            zoneDp = minZone + (preferredZone - minZone) * ratio
            pillMarginDp = MIN_PILL_MARGIN_DP + (preferredPillMargin - MIN_PILL_MARGIN_DP) * ratio
        }

        val hPad = ((zoneDp - iconDp) / 2f).coerceAtLeast(0f)
        val vPad = ((BUTTON_HEIGHT_DP - iconDp) / 2f).coerceAtLeast(0f)
        return Spec(
            buttonZoneWidthDp = zoneDp,
            buttonHeightDp = BUTTON_HEIGHT_DP,
            iconHorizontalPaddingDp = hPad,
            iconVerticalPaddingDp = vPad,
            pillHorizontalMarginDp = pillMarginDp,
        )
    }
}
