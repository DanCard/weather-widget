package com.weatherwidget.shared.fog

import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.observations.ActualsProviderResolver
import com.weatherwidget.shared.observations.RainNow
import com.weatherwidget.shared.util.DailyRainLabels
import com.weatherwidget.shared.util.HourLabelFormatter
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Locale

/**
 * Active dense-fog lift time and upcoming dense-fog start time for the widget header (both
 * platforms; plans/261215-dense-fog-lift-and-hourly-fog-band.md,
 * plans/261216-upcoming-dense-fog-header-tag.md).
 *
 * 1. **Active lift (`Kind.LIFT`, e.g. `"Fog lift 11a"`):** shown while the nearest fresh
 *    fog-capable station for the displayed source's actuals provider currently reports **dense**
 *    fog (`>= FogLevel.DENSE` or visibility `<= ¼ SM`, with hysteresis through uninterrupted
 *    `>= FogLevel.FOG`) and the **displayed source itself** forecasts fog at or immediately ahead
 *    of `now` with a clear hour (`< MorningFog.heightLevel(strongest)`) within [LOOKAHEAD_HOURS] h.
 * 2. **Upcoming onset (`Kind.START`, e.g. `"Fog 8a"`):** when observed dense fog is **not** active,
 *    shown while the **displayed source itself** forecasts dense fog (`>= FogLevel.DENSE`) starting
 *    strictly after the current hour within [UPCOMING_LOOKAHEAD_HOURS] h, stopping as soon as the
 *    start hour arrives (and never re-announcing mid-run if the current hour or an uninterrupted
 *    `>= FOG` run leading into it already reached `DENSE`).
 *
 * Strict source isolation: if the displayed source forecasts no fog at all (e.g. Google Weather /
 * WeatherAPI / Silurian with `"Mostly Cloudy"`), returns `null`.
 */
object ActiveFogLift {

    /** Whether the header tag names an active fog's lift time or an upcoming dense fog's start time. */
    enum class Kind { LIFT, START }

    /** Soft cool fog white for the header tag on both platforms (#D0DAE2). */
    const val HEADER_COLOR_ARGB: Int = 0xFFD0DAE2.toInt()

    /** NWS Dense Fog Advisory visibility ceiling (¼ statute mile). */
    const val DENSE_ADVISORY_MAX_MI: Float = 0.25f

    /** Observation lookback covering the current morning's uninterrupted fog run. */
    const val OBS_LOOKBACK_MS: Long = 6 * 3_600_000L

    /** Forward hours scanned from the current hour for the displayed source's clearing hour. */
    const val LOOKAHEAD_HOURS: Long = 12L

    /** Forward hours scanned from the current hour for an upcoming dense-fog start time. */
    const val UPCOMING_LOOKAHEAD_HOURS: Long = 6L

    /** Hours ahead of `currentHour` within which fog must appear for the run to count as current. */
    const val DENSE_ONSET_GRACE_HOURS: Long = 2L

    private const val HOUR_MS = 3_600_000L

    /** True when an observed station report qualifies as dense fog (DENSE or `<= ¼ SM`). */
    fun isObservedDense(fog: Pair<Int, Float?>): Boolean =
        fog.first >= FogLevel.DENSE || (fog.second != null && fog.second!! <= DENSE_ADVISORY_MAX_MI)

    data class Lift(
        val timeMs: Long,
        val visibilityMi: Float?,
        val stationId: String?,
        val kind: Kind = Kind.LIFT,
    )

    fun resolve(
        observations: List<ObservationReading>,
        hourly: List<HourlyForecast>,
        displaySourceId: String,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Lift? {
        val active = activeObservedDense(observations, displaySourceId, nowMs)
        if (active != null) {
            val clearedAtMs = forecastLiftTimeMs(hourly, displaySourceId, nowMs, zone) ?: return null
            return Lift(
                timeMs = clearedAtMs,
                visibilityMi = active.second,
                stationId = active.first,
                kind = Kind.LIFT,
            )
        }
        return upcomingDenseStart(hourly, displaySourceId, nowMs, zone)
    }

    /**
     * Returns `(stationId, visibilityMi)` when the nearest fresh station for [displaySourceId]'s
     * actuals provider currently reports dense fog (`>= FogLevel.DENSE`) and is not an expired spike.
     */
    /** Station feeds that carry raw METARs for live ground-fog checks (mirrors RainNow). */
    val STATION_APIS: Set<String> = setOf(WeatherSource.NWS.id, WeatherSource.METAR.id)

    internal data class ActiveObservedRun(
        val stationId: String,
        val visibilityMi: Float?,
        /** Earliest `<= ¼ SM` report timestamp in the current uninterrupted `>= FOG` run. */
        val firstDenseMs: Long,
    )

    internal fun activeObservedDense(
        observations: List<ObservationReading>,
        displaySourceId: String,
        nowMs: Long,
    ): Pair<String, Float?>? =
        activeObservedDenseRun(observations, displaySourceId, nowMs)?.let { it.stationId to it.visibilityMi }

    /**
     * Resolves an active dense-fog run at the nearest fresh station:
     * - Active immediately when the latest non-spike report is `<= ¼ SM` ([isObservedDense]).
     * - Hysteresis: if the latest non-spike report is still fog proper (`>= FogLevel.FOG`, e.g.
     *   `1/2SM FG`) and belongs to an uninterrupted `>= FogLevel.FOG` run (within [OBS_LOOKBACK_MS])
     *   that already reached `<= ¼ SM`, the run stays active until visibility lifts above 1 SM
     *   (`< FogLevel.FOG`). A non-dense `1/2SM`-only morning never activates.
     */
    internal fun activeObservedDenseRun(
        observations: List<ObservationReading>,
        displaySourceId: String,
        nowMs: Long,
    ): ActiveObservedRun? {
        val providerApi = ActualsProviderResolver.providerIdFor(WeatherSource.fromId(displaySourceId))
        val providerMetars = observations.filter {
            it.api == providerApi && !it.rawMetar.isNullOrBlank() && ObservedMorningFog.canSpeakToFog(it)
        }
        val stationRows = if (providerMetars.isNotEmpty()) {
            providerMetars
        } else {
            observations.filter { it.api in STATION_APIS && ObservedMorningFog.canSpeakToFog(it) }
                .ifEmpty { observations.filter { it.api == providerApi && ObservedMorningFog.canSpeakToFog(it) } }
        }
        if (stationRows.isEmpty()) return null
        val fresh = stationRows.filter {
            it.timestamp > nowMs - RainNow.STATION_MAX_AGE_MS &&
                it.timestamp <= nowMs + RainNow.FUTURE_SKEW_MS
        }
        if (fresh.isEmpty()) return null
        val nearestStationId = fresh.minBy { it.distanceKm }.stationId
        val spikes = ObservedMorningFog.spikes(stationRows, nowMs).mapTo(HashSet()) { it.stationId to it.timestamp }
        val stationTimeline = stationRows
            .filter {
                it.stationId == nearestStationId &&
                    it.timestamp >= nowMs - OBS_LOOKBACK_MS &&
                    it.timestamp <= nowMs + RainNow.FUTURE_SKEW_MS
            }
            .groupBy { it.timestamp }
            .toSortedMap()
            .values
            .map { it.first() }
        val latest = stationTimeline.lastOrNull() ?: return null
        if (latest.timestamp <= nowMs - RainNow.STATION_MAX_AGE_MS) return null
        if ((latest.stationId to latest.timestamp) in spikes) return null
        val latestFog = ObservedMorningFog.reportFog(latest) ?: return null
        if (latestFog.first < FogLevel.FOG) return null

        // Walk backward through the uninterrupted >= FOG run; confirm it hit <= 1/4 SM dense fog.
        var firstDenseMs: Long? = null
        var minDenseVis: Float? = null
        for (i in stationTimeline.lastIndex downTo 0) {
            val r = stationTimeline[i]
            if ((r.stationId to r.timestamp) in spikes) continue
            val fog = ObservedMorningFog.reportFog(r)
            if (fog == null || fog.first < FogLevel.FOG) break
            if (isObservedDense(fog)) {
                firstDenseMs = r.timestamp
                fog.second?.let { v -> minDenseVis = minDenseVis?.let { minOf(it, v) } ?: v }
            }
        }
        val denseStart = firstDenseMs ?: return null
        return ActiveObservedRun(
            stationId = latest.stationId,
            visibilityMi = latestFog.second ?: minDenseVis,
            firstDenseMs = denseStart,
        )
    }

    /**
     * Finds the first clear hour (`< MorningFog.heightLevel(strongest)`) after the displayed
     * source's current fog run, or `null` when the displayed source forecasts no fog near `now`
     * or never clears within [LOOKAHEAD_HOURS] h.
     */
    internal fun forecastLiftTimeMs(
        hourly: List<HourlyForecast>,
        displaySourceId: String,
        nowMs: Long,
        zone: ZoneId,
    ): Long? {
        val currentHourMs = Instant.ofEpochMilli(nowMs)
            .atZone(zone)
            .truncatedTo(ChronoUnit.HOURS)
            .toInstant()
            .toEpochMilli()
        val endMs = currentHourMs + LOOKAHEAD_HOURS * HOUR_MS
        val graceEndMs = currentHourMs + DENSE_ONSET_GRACE_HOURS * HOUR_MS
        val ordered = hourly
            .filter { it.source == null || it.source == displaySourceId }
            .distinctBy { it.dateTime }
            .sortedBy { it.dateTime }
            .filter { it.dateTime in currentHourMs..endMs }
        if (ordered.isEmpty()) return null

        val levels = ordered.map { it to (ForecastMorningFog.hourFog(it)?.first ?: FogLevel.NONE) }
        val strongestOnset = levels
            .filter { (hour, level) -> level > FogLevel.HINT && hour.dateTime <= graceEndMs }
            .maxOfOrNull { it.second }
            ?: return null
        val heightLevel = MorningFog.heightLevel(strongestOnset)

        val firstFogIndex = levels.indexOfFirst { (hour, level) ->
            level >= heightLevel && hour.dateTime <= graceEndMs
        }
        if (firstFogIndex < 0) return null
        val beforeFogClear = levels.take(firstFogIndex).any { (_, level) -> level < heightLevel }
        if (beforeFogClear && ordered[firstFogIndex].dateTime > currentHourMs + HOUR_MS) return null

        val firstClear = levels.drop(firstFogIndex + 1).firstOrNull { (_, level) -> level < heightLevel }?.first
        return firstClear?.dateTime
    }

    /**
     * Finds the earliest upcoming dense-fog hour (`>= FogLevel.DENSE`) strictly after `currentHour`
     * within [UPCOMING_LOOKAHEAD_HOURS] h for [displaySourceId], stopping at the start hour (and
     * across an already-started dense run).
     */
    internal fun upcomingDenseStart(
        hourly: List<HourlyForecast>,
        displaySourceId: String,
        nowMs: Long,
        zone: ZoneId,
    ): Lift? {
        val currentHourMs = Instant.ofEpochMilli(nowMs)
            .atZone(zone)
            .truncatedTo(ChronoUnit.HOURS)
            .toInstant()
            .toEpochMilli()
        val lookbackStartMs = currentHourMs - OBS_LOOKBACK_MS
        val lookaheadEndMs = currentHourMs + UPCOMING_LOOKAHEAD_HOURS * HOUR_MS
        val ordered = hourly
            .filter { it.source == null || it.source == displaySourceId }
            .distinctBy { it.dateTime }
            .sortedBy { it.dateTime }
            .filter { it.dateTime in lookbackStartMs..lookaheadEndMs }
        if (ordered.isEmpty()) return null

        val fogByTime = ordered.associate { it.dateTime to ForecastMorningFog.hourFog(it) }
        val currentFog = fogByTime[currentHourMs]
        if (currentFog != null && currentFog.first >= FogLevel.DENSE) return null
        if (currentFog != null && currentFog.first >= FogLevel.FOG) {
            var checkMs = currentHourMs - HOUR_MS
            while (checkMs >= lookbackStartMs) {
                val fog = fogByTime[checkMs]
                if (fog == null || fog.first < FogLevel.FOG) break
                if (fog.first >= FogLevel.DENSE) return null
                checkMs -= HOUR_MS
            }
        }

        val nextDense = ordered.firstOrNull { hour ->
            hour.dateTime > currentHourMs &&
                hour.dateTime <= lookaheadEndMs &&
                (fogByTime[hour.dateTime]?.first ?: FogLevel.NONE) >= FogLevel.DENSE
        } ?: return null
        return Lift(
            timeMs = nextDense.dateTime,
            visibilityMi = fogByTime[nextDense.dateTime]?.second,
            stationId = null,
            kind = Kind.START,
        )
    }

    /**
     * Compact header tag: `"Fog lift 11a"` / `"Fog lift 11:00"` for [Kind.LIFT], or
     * `"Fog 8a"` / `"Fog 08:00"` for [Kind.START].
     */
    fun formatHeaderLabel(
        lift: Lift,
        fogWord: String,
        fogStartWord: String = fogWord,
        zone: ZoneId = ZoneId.systemDefault(),
        use24HourClock: Boolean = DailyRainLabels.localeUses24HourClock(),
        locale: Locale = Locale.getDefault(),
    ): String {
        val prefix = when (lift.kind) {
            Kind.LIFT -> fogWord
            Kind.START -> fogStartWord
        }
        return "$prefix ${formatCompactTime(lift.timeMs, zone, use24HourClock, locale)}"
    }

    /**
     * Compact time for fog lift indicators: `"11a"` on 12h when on the hour, `"10:35a"` with
     * minutes, or locale short 24h (`"11:00"`, `"10:35"`).
     */
    fun formatCompactTime(
        epochMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        use24HourClock: Boolean = DailyRainLabels.localeUses24HourClock(),
        locale: Locale = Locale.getDefault(),
    ): String {
        val time = Instant.ofEpochMilli(epochMs).atZone(zone).toLocalTime()
        if (use24HourClock) {
            return DailyRainLabels.formatClockTime(time, use24HourClock = true, locale = locale)
        }
        return if (time.minute == 0) {
            HourLabelFormatter.hourLabel(time.hour)
        } else {
            val (h, meridiem) = HourLabelFormatter.hourLabelParts(time.hour)
            "%s:%02d%s".format(locale, h, time.minute, meridiem)
        }
    }

    /** Compact visibility in meters for Forecast Comparison cells (`≤30m`, `100m`, `200m`). */
    fun formatVisibilityMeters(visibilityMi: Float?): String {
        if (visibilityMi == null) return "200m"
        val meters = (visibilityMi * METERS_PER_MILE).toInt()
        return when {
            meters <= 35 -> "≤30m"
            meters < 100 -> "${((meters + 5) / 10) * 10}m"
            else -> "${((meters + 25) / 50) * 50}m"
        }
    }

    private const val METERS_PER_MILE = 1609.344f
}
