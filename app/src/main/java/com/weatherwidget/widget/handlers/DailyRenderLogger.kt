package com.weatherwidget.widget.handlers

import com.weatherwidget.data.local.AppLogDao
import com.weatherwidget.data.local.HourlyForecastEntity
import com.weatherwidget.data.local.log
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.daily.PriorBarChangeLog
import com.weatherwidget.shared.daily.PriorBarDiag
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Diagnostics logger for daily view rendering.
 * Extracted from [DailyViewHandler].
 */
internal object DailyRenderLogger {

    internal val priorBarChangeLog = PriorBarChangeLog()

    suspend fun logDailyRenderSummary(
        appLogDao: AppLogDao,
        appWidgetId: Int,
        dateOffset: Int,
        displaySource: WeatherSource,
        numColumns: Int,
        numRows: Int,
        useGraph: Boolean,
        skipYesterday: Boolean,
        centerDate: LocalDate,
        visibleDates: List<LocalDate>,
        cloudDays: List<CloudCoverDiagnosticRow>? = null,
        hourlyForecasts: List<HourlyForecastEntity>? = null,
        priorDays: List<PriorBarDiagnosticRow>? = null,
        showFuturePriorBar: Boolean = false,
    ) {
        val mode = if (useGraph) "GRAPH" else "TEXT"
        val datesSummary = visibleDates.joinToString(",").ifEmpty { "<none>" }
        val tag = if (visibleDates.isEmpty()) DailyViewHandler.LOG_TAG_DAILY_RENDER_EMPTY else DailyViewHandler.LOG_TAG_DAILY_RENDER
        val cloudSummary = if (cloudDays != null) {
            " " + buildCloudCoverDiagnostic(cloudDays, hourlyForecasts, displaySource)
        } else ""
        val priorRows = priorDays?.map(::toPriorRow)
        val priorSummary = if (priorRows != null) {
            " " + PriorBarDiag.summary(priorRows, showFuturePriorBar)
        } else ""
        appLogDao.log(
            tag,
            "widget=$appWidgetId mode=$mode offset=$dateOffset cols=$numColumns rows=$numRows skipYesterday=$skipYesterday center=$centerDate source=${displaySource.id} days=${visibleDates.size} dates=$datesSummary$cloudSummary$priorSummary",
            // Every daily render is a trace; only an empty one is an event worth keeping.
            if (visibleDates.isEmpty()) "DEBUG" else "VERBOSE",
        )
        if (priorRows != null && priorRows.isNotEmpty()) {
            val changeKey = "widget-$appWidgetId|${displaySource.id}"
            val sig = PriorBarDiag.signature(priorRows, showFuturePriorBar)
            if (priorBarChangeLog.shouldPersist(changeKey, sig)) {
                appLogDao.log(
                    PriorBarDiag.LOG_TAG,
                    PriorBarDiag.persistMessage("widget=$appWidgetId", displaySource.id, priorRows, showFuturePriorBar),
                    "INFO",
                )
            }
        }
    }

    fun buildPriorBarDiagnostic(
        priorDays: List<PriorBarDiagnosticRow>,
        showFuturePriorBar: Boolean,
    ): String = PriorBarDiag.summary(priorDays.map(::toPriorRow), showFuturePriorBar)

    private fun toPriorRow(day: PriorBarDiagnosticRow): PriorBarDiag.Row = PriorBarDiag.Row(
        date = day.date,
        daysFromToday = day.daysFromToday,
        isPast = day.isPast,
        isToday = day.isToday,
        isClimateOrGap = day.isClimateNormal || day.isSourceGapFallback,
        priorDrawn = if (day.isPast || day.isToday) {
            day.snapshotHigh != null && day.snapshotLow != null
        } else {
            day.futurePriorBarDrawn
        },
        isDashed = day.snapshotIsStale,
        diag = day.priorBarDiag,
        signature = day.priorBarSignature,
    )

    fun buildCloudCoverDiagnostic(
        cloudDays: List<CloudCoverDiagnosticRow>,
        hourlyForecasts: List<HourlyForecastEntity>?,
        displaySource: WeatherSource,
    ): String {
        val resolved = cloudDays.count { it.cloudCoverRatioOverride != null }
        val missing = cloudDays.filter { it.cloudCoverRatioOverride == null }
            .map { "${it.date}(d${it.daysFromToday})" }
        val missingStr = if (missing.isEmpty()) "-" else missing.joinToString(",")

        val zone = ZoneId.systemDefault()
        val sourceRows = hourlyForecasts
            ?.filter { it.source == displaySource.id || it.source == WeatherSource.GENERIC_GAP.id }
            ?: emptyList()
        val withCloud = sourceRows.count { it.cloudCover != null }
        val dates = sourceRows.asSequence()
            .map { Instant.ofEpochMilli(it.dateTime).atZone(zone).toLocalDate() }
            .toList()
        val window = if (dates.isEmpty()) "none" else "${dates.min()}..${dates.max()}"

        return "cloud=$resolved/${cloudDays.size} cloudMissing=$missingStr " +
            "hourlyRows=${sourceRows.size} hourlyWithCloud=$withCloud hourlyWindow=$window"
    }
}
