package com.weatherwidget.shared.util

import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.SettledForecastPick
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.actuals.HourlyForecastSelector
import com.weatherwidget.shared.settings.DisplaySettings
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Single source of truth (Android + desktop) for a day's representative cloud cover: the hourly
 * low-cloud reading at **noon** (12:00 local) on [date], for the **displayed source only**. The
 * total column is used only when a source or legacy row has no separate low-cloud value.
 *
 * When several rows exist for noon — the normal case, since one site accumulates a row per fetch
 * at sub-precision coordinate fragments — [SettledForecastPick] chooses: the newest fetch at or
 * before noon, the same row the hourly graph draws at 12:00. Callers must pass rows that carry
 * `fetchedAt`; mapping it away silently reinstates first-row-wins.
 *
 * When noon data is missing, assumes **0%** (clear) rather than borrowing a non-noon hour or
 * another API source.
 *
 * The only sanctioned source exception is the climate-normal gap: when the day's stored
 * forecast row is [WeatherSource.GENERIC_GAP] we look at GENERIC_GAP hourly instead.
 */
object DailyNoonCloudCover {

    /**
     * A daily column's representative cloud %, both platforms (the daily bar's sky,
     * `AdaptiveBarStrokes`): measured/stitched hourly at the configured hour ([hourlyNoon]) comes
     * first on past, today, and future days alike so changing Settings' cloud-cover hour updates
     * every day with stored hourly rows immediately. Falls back to the past day's frozen value
     * ([frozenPercent], `daily_history`) or today/future's forecast-row summary ([rowPercent],
     * `DailyHourlySummaries`) when hourly rows are absent. Null = unknown.
     */
    fun forColumn(
        isPast: Boolean,
        frozenPercent: Int?,
        rowPercent: Int?,
        rowIsDisplaySource: Boolean,
        rowIsClimateNormal: Boolean,
        isToday: Boolean = false,
        hourlyNoon: () -> Int?,
    ): Int? {
        hourlyNoon()?.let { return it }
        if (isPast) return frozenPercent
        return rowPercent?.takeIf { rowIsDisplaySource && !rowIsClimateNormal }
    }

    /**
     * Site-aware variant for callers holding raw proximity-box rows. Selects the freshest row per
     * hour **at the display site** before resolving the target hour ([hour], default noon). Its
     * caller (`DailyHistoryRun`) passes the stitched hourly — one settled row per hour per source —
     * so that step changes nothing there; fed the live table alone it froze a post-hour hindcast
     * (plans/261027-daily-freeze-reads-stitched-hourly.md). It also excludes a
     * genuinely-different neighbouring marker — one far enough away to fail
     * [com.weatherwidget.data.local.LocationMatch.sameSite], which
     * [resolveMeasuredNoonCloudCoverPercent] cannot tell apart from the display site since it has
     * no query centre. Prefer this wherever coordinates are available.
     */
    fun resolveMeasuredNoonCloudCoverPercentAtSite(
        hourly: List<HourlyForecast>,
        date: LocalDate,
        displaySourceId: String,
        centerLat: Double,
        centerLon: Double,
        rowSourceId: String? = null,
        zone: ZoneId = ZoneId.systemDefault(),
        hour: Int = DisplaySettings.DEFAULT_CLOUD_COVER_HOUR,
    ): Int? {
        val targetSourceId = if (rowSourceId == WeatherSource.GENERIC_GAP.id) {
            WeatherSource.GENERIC_GAP.id
        } else {
            displaySourceId
        }
        val selected = HourlyForecastSelector.selectForecastsByTime(
            rows = hourly,
            displaySourceId = targetSourceId,
            centerLat = centerLat,
            centerLon = centerLon,
        ).values.toList()
        return resolveMeasuredNoonCloudCoverPercent(
            hourly = selected,
            date = date,
            displaySourceId = targetSourceId,
            rowSourceId = targetSourceId,
            zone = zone,
            hour = hour,
        )
    }

    /**
     * Measured cloud cover (0–100) at [hour]:00 local (default noon) for the target source, or null
     * when that hour's reading is absent. Use this for the daily icon partly-cloudy floor so a
     * missing reading does not downgrade provider wording.
     */
    fun resolveMeasuredNoonCloudCoverPercent(
        hourly: List<HourlyForecast>,
        date: LocalDate,
        displaySourceId: String,
        rowSourceId: String? = null,
        zone: ZoneId = ZoneId.systemDefault(),
        hour: Int = DisplaySettings.DEFAULT_CLOUD_COVER_HOUR,
    ): Int? {
        val targetSourceId = if (rowSourceId == WeatherSource.GENERIC_GAP.id) {
            WeatherSource.GENERIC_GAP.id
        } else {
            displaySourceId
        }
        val clampedHour = DisplaySettings.clampCloudCoverHour(hour)
        val targetTime = date.atTime(clampedHour, 0)
        val targetMs = targetTime.atZone(zone).toInstant().toEpochMilli()
        val matching = hourly.asSequence()
            .filter { it.source == targetSourceId }
            .filter { LocalDateTime.ofInstant(Instant.ofEpochMilli(it.dateTime), zone) == targetTime }
            .filter { with(VisibleCloudCover) { it.visibleCloudCover() } != null }
            .toList()
        // The row the hourly graph draws at targetTime (SettledForecastPick). No "now" here: an hour
        // that has not come yet has only pre-hour fetches, so treating it as started still returns
        // the newest, the same answer the stitcher's not-started branch gives.
        return SettledForecastPick.pick(matching, targetMs, nowMs = Long.MAX_VALUE)
            ?.let { with(VisibleCloudCover) { it.visibleCloudCover() } }
            ?.coerceIn(0, 100)
    }

    /** Cloud cover as 0–100 percent at [hour]:00 local for the target source; 0 when missing. */
    fun resolveNoonCloudCoverPercent(
        hourly: List<HourlyForecast>,
        date: LocalDate,
        displaySourceId: String,
        rowSourceId: String? = null,
        zone: ZoneId = ZoneId.systemDefault(),
        hour: Int = DisplaySettings.DEFAULT_CLOUD_COVER_HOUR,
    ): Int = resolveMeasuredNoonCloudCoverPercent(
        hourly, date, displaySourceId, rowSourceId, zone, hour,
    ) ?: 0

    /** Convenience: the same value as a 0.0–1.0 ratio (what the bar renderer wants). */
    fun resolveNoonCloudCoverRatio(
        hourly: List<HourlyForecast>,
        date: LocalDate,
        displaySourceId: String,
        rowSourceId: String? = null,
        zone: ZoneId = ZoneId.systemDefault(),
        hour: Int = DisplaySettings.DEFAULT_CLOUD_COVER_HOUR,
    ): Float = resolveNoonCloudCoverPercent(hourly, date, displaySourceId, rowSourceId, zone, hour) / 100f
}
