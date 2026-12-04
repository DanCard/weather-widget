package com.weatherwidget.widget.handlers

import java.time.LocalDate

/**
 * Projection of a daily graph column needed for the `DAILY_RENDER` prior-bar rollup and
 * change-gated `DAILY_PRIOR_BARS` persistence in [DailyRenderLogger]. Mirrors
 * [CloudCoverDiagnosticRow] so `handlers/` does not depend on `DailyForecastGraphRenderer.DayData`.
 */
internal interface PriorBarDiagnosticRow {
    val date: LocalDate
    val daysFromToday: Int
    val isPast: Boolean
    val isToday: Boolean
    val isClimateNormal: Boolean
    val isSourceGapFallback: Boolean
    val snapshotHigh: Float?
    val snapshotLow: Float?
    val snapshotIsStale: Boolean
    val futurePriorBarDrawn: Boolean
    val priorBarDiag: String?
    val priorBarSignature: String?
}
