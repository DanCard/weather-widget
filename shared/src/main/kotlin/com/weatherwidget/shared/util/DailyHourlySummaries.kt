package com.weatherwidget.shared.util

import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.shared.settings.DisplaySettings
import java.time.LocalDate
import java.time.ZoneId

/**
 * The three numbers the daily forecast view reads from hourly rows — noon cloud and the 8am–8pm /
 * 8pm–8am rain maxima — kept on the daily `forecasts` row so hourly need only be stored to 72 h
 * (`performance/261010-daily-view-summaries-instead-of-far-hourly.md`). One rule for Android and
 * desktop.
 *
 * Written from a fetch's whole hourly download before the hourly trim. A field is taken only when the
 * rows **cover its whole window**; otherwise the previous row's value is kept ([carryForward]) —
 * a fetch that does not reach a day never blanks what an earlier one saved (user, 2026-10-10).
 */
object DailyHourlySummaries {
    private const val TAG = "DailyHourlySummaries"
    private const val HOUR_MS = 3_600_000L

    /** A day's own morning, for deriving its daily low from hourly: 00:00 until this hour. */
    const val MORNING_LOW_END_HOUR = 9

    data class Summary(
        val noonCloudPercent: Int? = null,
        val dayPrecipMax: Int? = null,
        val nightPrecipMax: Int? = null,
        // Epoch-ms start of the first hour holding [dayPrecipMax]; set and carried with it, never alone.
        val dayPrecipPeakAt: Long? = null,
        // The windows' chance of rain in at least one hour (CombinedRainChance), each set and carried
        // with its window's max, never alone. plans/261117-google-combined-daily-rain-chance.md
        val dayPrecipCombined: Int? = null,
        val nightPrecipCombined: Int? = null,
        // The 00:00–12:00 window's fog (ForecastMorningFog); MorningFog.NONE = covered, no fog.
        val fog: com.weatherwidget.shared.fog.MorningFog? = null,
    ) {
        val isEmpty: Boolean get() = noonCloudPercent == null && dayPrecipMax == null && nightPrecipMax == null && fog == null
    }

    /**
     * True when [rows] span [startMs] until [endMs] at their own step: the first row at or before
     * the window's first slot and the last at or after its last. The step is the series' smallest
     * gap — 1 h, or 3 h for OWM's free `/forecast` — so a 3-hourly 09…18 series covers 08:00–20:00.
     * A payload that starts mid-window (today's elapsed morning) or ends inside it does not.
     */
    fun windowCovered(rows: List<HourlyForecast>, startMs: Long, endMs: Long): Boolean {
        val times = rows.asSequence().map { it.dateTime }.distinct().sorted().toList()
        if (times.isEmpty()) return false
        val step = times.zipWithNext { a, b -> b - a }.filter { it > 0 }.minOrNull() ?: HOUR_MS
        val first = times.firstOrNull { it >= startMs - step + 1 } ?: return false
        val last = times.lastOrNull { it < endMs } ?: return false
        return first <= startMs + step - HOUR_MS && last >= endMs - step && first <= last
    }

    /**
     * [date]'s summary from [rows] — **one source at one site** (a download, or one site's stored
     * rows). Each field is null when its window is not covered.
     */
    fun forDate(
        rows: List<HourlyForecast>,
        date: LocalDate,
        sourceId: String,
        zoneId: ZoneId = ZoneId.systemDefault(),
        // The site, for the fog's sunrise (MorningFog.predawn); null leaves fog full size.
        lat: Double? = null,
        lon: Double? = null,
        cloudCoverHour: Int = DisplaySettings.DEFAULT_CLOUD_COVER_HOUR,
    ): Summary {
        val (dayStart, dayEnd) = DailyRainLabels.dayWindowMs(date, zoneId)
        val (nightStart, nightEnd) = DailyRainLabels.nightWindowMs(date, zoneId)
        val maxima = DailyRainLabels.periodMaxima(rows, date, zoneId)
        val dayCovered = windowCovered(rows, dayStart, dayEnd)
        val nightCovered = windowCovered(rows, nightStart, nightEnd)
        return Summary(
            noonCloudPercent = DailyNoonCloudCover.resolveMeasuredNoonCloudCoverPercent(
                hourly = rows.map { if (it.source == null) it.copy(source = sourceId) else it },
                date = date,
                displaySourceId = sourceId,
                rowSourceId = sourceId,
                zone = zoneId,
                hour = cloudCoverHour,
            ),
            dayPrecipMax = maxima.dayMax.takeIf { dayCovered },
            dayPrecipPeakAt = maxima.dayPeakAt.takeIf { dayCovered },
            nightPrecipMax = maxima.nightMax.takeIf { nightCovered },
            dayPrecipCombined = maxima.dayCombined.takeIf { dayCovered },
            nightPrecipCombined = maxima.nightCombined.takeIf { nightCovered },
            fog = com.weatherwidget.shared.fog.ForecastMorningFog.forDate(rows, date, zoneId, com.weatherwidget.shared.fog.MorningFogWindow.sunriseMs(date, lat, lon)),
        )
    }

    /**
     * [primary] (this fetch's download) per field, else [secondary] (the site's stored rows, which
     * hold hours a Google one-page fetch left in place) — each judged on its own coverage.
     */
    fun forDate(
        primary: List<HourlyForecast>,
        secondary: List<HourlyForecast>,
        date: LocalDate,
        sourceId: String,
        zoneId: ZoneId = ZoneId.systemDefault(),
        cloudCoverHour: Int = DisplaySettings.DEFAULT_CLOUD_COVER_HOUR,
    ): Summary = carryForward(
        incoming = forDate(primary, date, sourceId, zoneId, cloudCoverHour = cloudCoverHour),
        prior = if (secondary.isEmpty()) null else forDate(secondary, date, sourceId, zoneId, cloudCoverHour = cloudCoverHour),
    )

    /**
     * Per field: [incoming] when present, else [prior]'s. Never null over a value. A window's max,
     * combined chance and (day) peak hour move as one, so a new max never shows an older fetch's hour
     * or combined chance.
     */
    fun carryForward(incoming: Summary, prior: Summary?): Summary {
        if (prior == null) return incoming
        val day = if (incoming.dayPrecipMax != null) incoming else prior
        val night = if (incoming.nightPrecipMax != null) incoming else prior
        return Summary(
            noonCloudPercent = incoming.noonCloudPercent ?: prior.noonCloudPercent,
            dayPrecipMax = day.dayPrecipMax,
            nightPrecipMax = night.nightPrecipMax,
            dayPrecipPeakAt = day.dayPrecipPeakAt,
            dayPrecipCombined = day.dayPrecipCombined,
            nightPrecipCombined = night.nightPrecipCombined,
            // The level, top and visibility move as one value; NONE (not null) replaces an older fog.
            fog = incoming.fog ?: prior.fog,
        )
    }

    /**
     * The day/night rain % the daily view shows for a live (today/future) day: the forecast row's
     * stored maximum, else the hourly window max as before (rows written before these columns
     * existed), else null — the caller then falls back to the provider's period value.
     *
     * The row comes first because it is never older than the hours: every fetch writes both, from
     * one download, and computes the row from it whole. Hours past the 72 h routine store are not
     * rewritten by routine fetches (an on-demand fetch's, or rows kept from before 2026-10-10), so
     * reading hourly first would let them override a fresher row.
     *
     * **Today** is the exception ([today] == [date]): when the stitched rows cover a window, that
     * window's max comes from them. The display passes `HourlyForecastStitcher` output, the rows the
     * hourly graph draws (newest fetch per hour; until 2026-11-04 a started hour froze at its pre-hour
     * forecast — Tomorrow.io 2026-11-03: 08:57 run 45% at 10am, 10:02 run 0% → graph 45%, label blank). Today's
     * hours are always inside the 72 h store, so the far-hour concern above does not apply.
     * (plans/261103-today-rain-chance-from-stitched-hours.md)
     */
    fun liveDayNight(
        sitedRows: List<HourlyForecast>,
        date: LocalDate,
        storedDayMax: Int?,
        storedNightMax: Int?,
        storedDayPeakAt: Long? = null,
        // The row's combined chances (DailyHourlySummaries.Summary), paired with its maxima.
        storedDayCombined: Int? = null,
        storedNightCombined: Int? = null,
        zoneId: ZoneId = ZoneId.systemDefault(),
        today: LocalDate? = null,
    ): DailyRainLabels.DayNightPrecip {
        val fromRow = liveDayNightFromRow(
            sitedRows, date, storedDayMax, storedNightMax, storedDayPeakAt, storedDayCombined, storedNightCombined, zoneId,
        )
        val isToday = today != null && date == today
        val isTomorrow = today != null && date == today.plusDays(1)
        if (!isToday && !isTomorrow) return fromRow
        val withPrecip = sitedRows.filter { it.precipProbability != null }
        val (dayStart, dayEnd) = DailyRainLabels.dayWindowMs(date, zoneId)
        val (nightStart, nightEnd) = DailyRainLabels.nightWindowMs(date, zoneId)
        val maxima = DailyRainLabels.periodMaxima(withPrecip, date, zoneId)
        // Today stitches both its day (8am–8pm) and its preceding night ((today-1) 8pm → today 8am);
        // tomorrow stitches its night (today 8pm → tomorrow 8am), which starts on today and freezes
        // started evening hours in HourlyForecastStitcher.
        val dayCovered = isToday && windowCovered(withPrecip, dayStart, dayEnd)
        val nightCovered = windowCovered(withPrecip, nightStart, nightEnd)
        val result = DailyRainLabels.DayNightPrecip(
            dayMax = if (dayCovered) maxima.dayMax else fromRow.dayMax,
            nightMax = if (nightCovered) maxima.nightMax else fromRow.nightMax,
            dayPeakAt = if (dayCovered) maxima.dayPeakAt else fromRow.dayPeakAt,
            dayCombined = if (dayCovered) maxima.dayCombined else fromRow.dayCombined,
            nightCombined = if (nightCovered) maxima.nightCombined else fromRow.nightCombined,
        )
        if (result != fromRow) {
            Log.v(TAG) {
                "TODAY_RAIN_STITCHED date=$date row=${fromRow.dayMax}@${fromRow.dayPeakAt}/${fromRow.nightMax} " +
                    "stitched=${result.dayMax}@${result.dayPeakAt}/${result.nightMax} " +
                    "dayCovered=$dayCovered nightCovered=$nightCovered rows=${withPrecip.size}"
            }
        }
        return result
    }

    private fun liveDayNightFromRow(
        sitedRows: List<HourlyForecast>,
        date: LocalDate,
        storedDayMax: Int?,
        storedNightMax: Int?,
        storedDayPeakAt: Long?,
        storedDayCombined: Int?,
        storedNightCombined: Int?,
        zoneId: ZoneId,
    ): DailyRainLabels.DayNightPrecip {
        val storedComplete = storedDayMax != null && storedNightMax != null && storedDayPeakAt != null
        val maxima = if (storedComplete) null else DailyRainLabels.periodMaxima(sitedRows, date, zoneId)
        // A row written before the peak column has a max but no hour: the stored hours' peak stands
        // in only when it is the same max, so the hour shown always belongs to the % shown.
        val dayPeakAt = if (storedDayMax != null) {
            storedDayPeakAt ?: maxima?.dayPeakAt?.takeIf { maxima.dayMax == storedDayMax }
        } else {
            maxima?.dayPeakAt
        }
        // A combined chance pairs with the max it came beside: the row's when the row has a max (null
        // for rows written before the column — the caller then keeps the max), else the hours'.
        return DailyRainLabels.DayNightPrecip(
            dayMax = storedDayMax ?: maxima?.dayMax,
            nightMax = storedNightMax ?: maxima?.nightMax,
            dayPeakAt = dayPeakAt,
            dayCombined = if (storedDayMax != null) storedDayCombined else maxima?.dayCombined,
            nightCombined = if (storedNightMax != null) storedNightCombined else maxima?.nightCombined,
        )
    }

    /** Full local calendar-day (`00:00..24:00`) hourly extremes returned by [calendarDayRange]. */
    data class DayTempRange(val high: Float, val low: Float)

    /**
     * Full local calendar-day (`00:00..24:00`) hourly max and min for [date] when [hourly] covers
     * the entire day ([windowCovered]); null otherwise. Shared by providers whose native daily
     * interval spans two local days (Google `07:00→07:00`, Tomorrow.io `06:00→06:00`), so
     * daytime/evening cold fronts and pre-dawn warm peaks match the calendar-day actuals window.
     */
    fun calendarDayRange(
        date: LocalDate,
        hourly: List<HourlyForecast>,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): DayTempRange? {
        val startMs = date.atStartOfDay(zoneId).toInstant().toEpochMilli()
        val endMs = date.plusDays(1).atStartOfDay(zoneId).toInstant().toEpochMilli()
        if (!windowCovered(hourly, startMs, endMs)) return null
        var min = Float.POSITIVE_INFINITY
        var max = Float.NEGATIVE_INFINITY
        for (h in hourly) {
            if (h.dateTime in startMs until endMs && h.temperature.isFinite()) {
                if (h.temperature < min) min = h.temperature
                if (h.temperature > max) max = h.temperature
            }
        }
        return if (min.isFinite() && max.isFinite()) DayTempRange(high = max, low = min) else null
    }

    /**
     * Minimum hourly temperature in [date] `00:00..09:00` local time when [hourly] covers that entire
     * window ([windowCovered]); null otherwise. Fallback for providers whose daily interval spans
     * two mornings (Google `07:00→07:00`, Tomorrow.io `06:00→06:00`) when a day's morning is inside
     * the hourly horizon but the rest of the day (`09:00..24:00`) is uncovered.
     */
    fun morningLow(
        date: LocalDate,
        hourly: List<HourlyForecast>,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Float? {
        val startMs = date.atStartOfDay(zoneId).toInstant().toEpochMilli()
        val endMs = date.atTime(MORNING_LOW_END_HOUR, 0).atZone(zoneId).toInstant().toEpochMilli()
        if (!windowCovered(hourly, startMs, endMs)) return null
        return hourly.asSequence()
            .filter { it.dateTime in startMs until endMs && it.temperature.isFinite() }
            .minOfOrNull { it.temperature }
    }

    /** Hours to keep in live and snapshot storage from a fetch made at [nowMs]: up to its horizon. */
    fun keepUntilMs(nowMs: Long, hoursAhead: Int): Long =
        (nowMs / HOUR_MS) * HOUR_MS + hoursAhead * HOUR_MS
}
