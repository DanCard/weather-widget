package com.weatherwidget.shared.graph

import kotlin.math.abs

/**
 * The discrete hourly-graph zoom stages, shared by Android and desktop.
 *
 * This enum is *identity only*: which stage the user selected. Android persists the selection by
 * name and advances it on tap via [next]; desktop keeps a continuous zoom factor for
 * mouse-wheel/drag but snaps its click to these stages (mapping the factor back to a stage with
 * [nearestByTotalSpan], then taking [next]).
 *
 * The rendering geometry — back/forward hours, nav jump, label cadence, smoothing — lives in
 * [ZoomWindow] and is resolved via [window].
 *
 * IMPORTANT: declaration order is load-bearing — legacy widget state persisted the selected stage by
 * ordinal (WIDE=0, NARROW=1, TWO_DAY=2) and is still decoded that way, so reordering would
 * silently remap saved state.
 */
enum class ZoomStage {
    WIDE,
    NARROW,

    /**
     * The multi-day stage (48 h: 36 h back / 12 h forward), always included in the tap/click cycle.
     *
     * Was `THREE_DAY` (72 h) until 2026-08-16. Android stores the stage by name, so any legacy
     * `"THREE_DAY"` string falls back to [WIDE] on decode.
     */
    TWO_DAY,
    ;

    /** The next stage in the tap/click cycle: WIDE → NARROW → TWO_DAY → WIDE. */
    fun next(): ZoomStage = when (this) {
        WIDE -> NARROW
        NARROW -> TWO_DAY
        TWO_DAY -> WIDE
    }

    /**
     * Resolves this stage's rendering geometry.
     *
     * [backHours]/[forwardHours] are [Long] because every Android query-window call site feeds them
     * straight into `LocalDateTime.minusHours/plusHours`, which take `Long`.
     */
    fun window(): ZoomWindow = when (this) {
        WIDE -> ZoomWindow(
            stage = WIDE,
            // 18h, symmetric: 9h of history and 9h of forecast. The now-line therefore sits
            // at the exact physical center (50%) of the graph.
            backHours = 9,
            forwardHours = 9,
            // A sixth of the span, like TWO_DAY's 8h of 48h — see HourlyZoomRules.navJumpHours,
            // which desktop's continuous zoom reads.
            navJump = 3,
            labelInterval = HourlyZoomRules.labelIntervalForSpan(18), // 4
            smoothIterations = HourlyZoomRules.smoothIterationsForSpan(18), // 3
        )

        NARROW -> ZoomWindow(
            stage = NARROW,
            // 4h, symmetric: 2h of history and 2h of forecast.
            backHours = 2,
            forwardHours = 2,
            navJump = HourlyZoomRules.navJumpHours(HourlyZoomRules.NARROW_SPAN_HOURS), // 1
            labelInterval = HourlyZoomRules.labelIntervalForSpan(HourlyZoomRules.NARROW_SPAN_HOURS), // 1
            smoothIterations = HourlyZoomRules.smoothIterationsForSpan(HourlyZoomRules.NARROW_SPAN_HOURS), // 1
        )

        TWO_DAY -> ZoomWindow(
            stage = TWO_DAY,
            // 48h, split 36 back / 12 forward (48h total).
            backHours = 36,
            forwardHours = 12,
            // A sixth of the span, matching HourlyZoomRules.navJumpHours(48).
            navJump = 8,
            // Only consulted below the date-footer threshold; at 48h the footer is in date mode
            // (HourlyZoomRules.isDateMode) and labels one date per day instead.
            labelInterval = HourlyZoomRules.labelIntervalForSpan(48), // 6
            smoothIterations = HourlyZoomRules.smoothIterationsForSpan(48), // 4
        )
    }

    companion object {
        /** The starting/default stage (also the decode fallback on the Android side). */
        val DEFAULT = WIDE

        /**
         * The stage whose resolved span is closest to [totalSpanHours]. Lets desktop map an
         * arbitrary continuous wheel-zoom position back onto a discrete stage before cycling, so a
         * click always advances exactly one stage relative to where the view currently sits.
         */
        fun nearestByTotalSpan(totalSpanHours: Int): ZoomStage =
            entries.minByOrNull { abs(it.window().totalSpanHours - totalSpanHours) }!!
    }
}
