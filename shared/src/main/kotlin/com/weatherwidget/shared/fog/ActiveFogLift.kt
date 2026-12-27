package com.weatherwidget.shared.fog

import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.observations.ActualsProviderResolver
import com.weatherwidget.shared.observations.MetarDecoder
import com.weatherwidget.shared.observations.RainNow
import com.weatherwidget.shared.util.DailyRainLabels
import com.weatherwidget.shared.util.HourLabelFormatter
import com.weatherwidget.util.SunPositionUtils
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Locale

/**
 * Active fog / low-stratus lift time and upcoming dense-fog start time for the widget header (both
 * platforms; plans/261215-dense-fog-lift-and-hourly-fog-band.md,
 * plans/261216-upcoming-dense-fog-header-tag.md,
 * plans/261217-low-overcast-fog-corroboration-and-lift.md).
 *
 * 1. **Active dense-fog lift (`Kind.LIFT`, e.g. `"Fog lift 11a"`):** shown while the nearest fresh
 *    fog-capable station for the displayed source's actuals provider currently reports **dense**
 *    fog (`>= FogLevel.DENSE` or visibility `<= ¼ SM`, with hysteresis through uninterrupted
 *    `>= FogLevel.FOG`) and the **displayed source itself** forecasts fog at or immediately ahead
 *    of `now` with a clear hour (`< MorningFog.heightLevel(strongest)`) within [LOOKAHEAD_HOURS] h.
 * 2. **Upcoming dense-fog onset (`Kind.START`, e.g. `"Fog 8a"`):** when observed dense fog is
 *    **not** active, shown while the **displayed source itself** forecasts dense fog
 *    (`>= FogLevel.DENSE`) starting strictly after the current hour within
 *    [UPCOMING_LOOKAHEAD_HOURS] h, stopping as soon as the start hour arrives (and never
 *    re-announcing mid-run if the current hour or an uninterrupted `>= FOG` run leading into it
 *    already reached `DENSE`).
 * 3. **Active low-stratus / corroborated light-fog lift (`Kind.LIFT`, e.g. `"Fog lift 1p"`):** when
 *    neither Priority 1 nor Priority 2 fired and the nearest fresh station reports non-precipitating
 *    fog proper (`>= FOG`), local low ceiling (`<= 1,000 ft`) + local or nearby (`<= 10 km`) `FG`/`BR`,
 *    or confirmed very-low ceiling (`<= 500 ft`) + `< 10 SM` visibility, scans the **displayed
 *    source's** daytime hourly forecast for fog clearing or low/total cloud cover dropping from
 *    `>= 60%` to `< 50%` before sunset within [STRATUS_LOOKAHEAD_HOURS] h.
 *
 * Strict source isolation: if the displayed source forecasts neither fog nor overcast clearing now
 * (e.g. NWS `"Sunny"` at 15 % cloud), returns `null`.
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

    /** Forward hours scanned for daytime low-stratus / light-fog clearing. */
    const val STRATUS_LOOKAHEAD_HOURS: Long = 10L

    /** Minimum current-hour low/total cloud cover (%) for a source to corroborate active stratus. */
    const val STRATUS_ACTIVE_CLOUD_MIN_PCT: Int = 60

    /** Low/total cloud cover (%) below which stratus counts as lifted/cleared. */
    const val STRATUS_CLEAR_CLOUD_MAX_PCT: Int = 50

    /** Hours before sunrise when daytime stratus lift tags may begin showing. */
    const val STRATUS_PRE_SUNRISE_HOURS: Long = 2L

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

    /** Header observation inputs resolved in one pass: optional lift/start tag, dense-fog flag, and live observed cloud cover. */
    data class HeaderFogState(
        val lift: Lift? = null,
        val observedDenseActive: Boolean = false,
        val observedCloudCover: Int? = null,
    )

    /** True when the nearest fresh official station currently reports active dense fog (`<= ¼ SM FG` with hysteresis). */
    fun isObservedDenseActive(
        observations: List<ObservationReading>,
        displaySourceId: String,
        nowMs: Long,
    ): Boolean = activeObservedDenseRun(observations, displaySourceId, nowMs) != null

    fun resolveHeaderState(
        observations: List<ObservationReading>,
        hourly: List<HourlyForecast>,
        displaySourceId: String,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        tafSnapshot: TafSnapshot? = null,
    ): HeaderFogState {
        val activeRun = activeObservedDenseRun(observations, displaySourceId, nowMs)
        val lift = resolveWithActiveDense(
            activeRun = activeRun,
            observations = observations,
            hourly = hourly,
            displaySourceId = displaySourceId,
            nowMs = nowMs,
            zone = zone,
            tafSnapshot = tafSnapshot,
        )
        val observedCloudCover = com.weatherwidget.shared.actuals.MetarCloudBlender.latestObservedCloudCover(
            observations = observations,
            nowMs = nowMs,
        )
        return HeaderFogState(
            lift = lift,
            observedDenseActive = activeRun != null,
            observedCloudCover = observedCloudCover,
        )
    }

    fun resolve(
        observations: List<ObservationReading>,
        hourly: List<HourlyForecast>,
        displaySourceId: String,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        tafSnapshot: TafSnapshot? = null,
    ): Lift? = resolveHeaderState(observations, hourly, displaySourceId, nowMs, zone, tafSnapshot).lift

    private fun resolveWithActiveDense(
        activeRun: ActiveObservedRun?,
        observations: List<ObservationReading>,
        hourly: List<HourlyForecast>,
        displaySourceId: String,
        nowMs: Long,
        zone: ZoneId,
        tafSnapshot: TafSnapshot?,
    ): Lift? {
        if (activeRun != null) {
            val hourlyLift = forecastLiftTimeMs(hourly, displaySourceId, nowMs, zone)
            if (hourlyLift != null) {
                return Lift(
                    timeMs = hourlyLift,
                    visibilityMi = activeRun.visibilityMi,
                    stationId = activeRun.stationId,
                    kind = Kind.LIFT,
                )
            }
            val tafLift = nwsTafLift(
                tafSnapshot = tafSnapshot,
                displaySourceId = displaySourceId,
                lat = activeRun.lat,
                lon = activeRun.lon,
                nowMs = nowMs,
                zone = zone,
                lookaheadHours = LOOKAHEAD_HOURS,
                requireDaylight = false,
            ) ?: return null
            return Lift(
                timeMs = tafLift.timeMs,
                visibilityMi = activeRun.visibilityMi,
                stationId = tafLift.icaoId,
                kind = Kind.LIFT,
            )
        }
        upcomingDenseStart(hourly, displaySourceId, nowMs, zone)?.let { return it }

        val activeStratus = activeObservedLowStratusOrFog(observations, displaySourceId, nowMs) ?: return null
        val hourlyStratusLift = forecastLowStratusLiftTimeMs(
            hourly = hourly,
            displaySourceId = displaySourceId,
            nowMs = nowMs,
            zone = zone,
            lat = activeStratus.lat,
            lon = activeStratus.lon,
        )
        if (hourlyStratusLift != null) {
            return Lift(
                timeMs = hourlyStratusLift,
                visibilityMi = activeStratus.visibilityMi,
                stationId = activeStratus.stationId,
                kind = Kind.LIFT,
            )
        }
        val tafLift = nwsTafLift(
            tafSnapshot = tafSnapshot,
            displaySourceId = displaySourceId,
            lat = activeStratus.lat,
            lon = activeStratus.lon,
            nowMs = nowMs,
            zone = zone,
            lookaheadHours = STRATUS_LOOKAHEAD_HOURS,
            requireDaylight = true,
        ) ?: return null
        return Lift(
            timeMs = tafLift.timeMs,
            visibilityMi = activeStratus.visibilityMi,
            stationId = tafLift.icaoId,
            kind = Kind.LIFT,
        )
    }

    /** True when the nearest fresh station currently reports active dense fog or low stratus/light fog. */
    fun hasActiveFogOrLowStratus(
        observations: List<ObservationReading>,
        nowMs: Long,
    ): Boolean =
        activeObservedDenseRun(observations, WeatherSource.NWS.id, nowMs) != null ||
            activeObservedLowStratusOrFog(observations, WeatherSource.NWS.id, nowMs) != null

    private fun nwsTafLift(
        tafSnapshot: TafSnapshot?,
        displaySourceId: String,
        lat: Double,
        lon: Double,
        nowMs: Long,
        zone: ZoneId,
        lookaheadHours: Long,
        requireDaylight: Boolean,
    ): TafLiftResolver.Result? {
        if (displaySourceId != WeatherSource.NWS.id || tafSnapshot == null) return null
        return TafLiftResolver.resolveLift(
            snapshot = tafSnapshot,
            lat = lat,
            lon = lon,
            nowMs = nowMs,
            zone = zone,
            lookaheadHours = lookaheadHours,
            requireDaylight = requireDaylight,
        )
    }

    /** Station feeds that carry raw METARs for live ground-fog checks (mirrors RainNow). */
    val STATION_APIS: Set<String> = setOf(WeatherSource.NWS.id, WeatherSource.METAR.id)

    internal data class ActiveObservedRun(
        val stationId: String,
        val visibilityMi: Float?,
        /** Earliest `<= ¼ SM` report timestamp in the current uninterrupted `>= FOG` run. */
        val firstDenseMs: Long,
        val lat: Double = Double.NaN,
        val lon: Double = Double.NaN,
    )

    internal data class ActiveLowStratus(
        val stationId: String,
        val visibilityMi: Float?,
        val lat: Double,
        val lon: Double,
    )

    private fun selectStationRows(
        observations: List<ObservationReading>,
        displaySourceId: String,
    ): List<ObservationReading> {
        val providerApi = ActualsProviderResolver.providerIdFor(WeatherSource.fromId(displaySourceId))
        val providerMetars = observations.filter {
            it.api == providerApi && !it.rawMetar.isNullOrBlank() && ObservedMorningFog.canSpeakToFog(it)
        }
        return if (providerMetars.isNotEmpty()) {
            providerMetars
        } else {
            observations.filter { it.api in STATION_APIS && ObservedMorningFog.canSpeakToFog(it) }
                .ifEmpty { observations.filter { it.api == providerApi && ObservedMorningFog.canSpeakToFog(it) } }
        }
    }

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
        val stationRows = selectStationRows(observations, displaySourceId)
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
            lat = latest.locationLat,
            lon = latest.locationLon,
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
     * Resolves an active non-precipitating low-stratus or light/moderate-fog condition at the
     * nearest fresh station, sharing [ObservedMorningFog]'s Path A (low ceiling ≤ 1,000 ft +
     * nearby ≤ 10 km `FG`/`BR` corroboration) and Path B (very-low ceiling ≤ 500 ft + `< 10 SM`)
     * rules. Direct `LIGHT` mist without a low ceiling (e.g. `6SM BR CLR`) does not activate.
     */
    internal fun activeObservedLowStratusOrFog(
        observations: List<ObservationReading>,
        displaySourceId: String,
        nowMs: Long,
    ): ActiveLowStratus? {
        val stationRows = selectStationRows(observations, displaySourceId)
            .filter { it.timestamp <= nowMs + RainNow.FUTURE_SKEW_MS }
        if (stationRows.isEmpty()) return null
        val fresh = stationRows.filter { it.timestamp > nowMs - RainNow.STATION_MAX_AGE_MS }
        if (fresh.isEmpty()) return null
        val nearestStationId = fresh.minBy { it.distanceKm }.stationId
        val latest = fresh.filter { it.stationId == nearestStationId }.maxBy { it.timestamp }
        val latestReport = latest.rawMetar?.takeIf { it.isNotBlank() }?.let(MetarDecoder::decode)
        if (latestReport != null && ObservedMorningFog.isPrecipitating(latestReport)) return null

        val directSpikes = ObservedMorningFog.spikes(stationRows, nowMs).mapTo(HashSet()) { it.stationId to it.timestamp }
        val lowCeilingSpikes = ObservedMorningFog.lowCeilingSpikes(stationRows, nowMs).mapTo(HashSet()) { it.stationId to it.timestamp }
        val effective = ObservedMorningFog.effectiveLocalFog(latest, stationRows, directSpikes, lowCeilingSpikes)
            ?: return null
        if (effective.first < FogLevel.LIGHT) return null
        if (effective.first == FogLevel.LIGHT) {
            val ceilingM = latestReport?.let(ObservedMorningFog::lowCeilingMeters) ?: return null
            if (ceilingM > ObservedMorningFog.CORROBORATION_CEILING_MAX_M) return null
        }
        return ActiveLowStratus(
            stationId = latest.stationId,
            visibilityMi = effective.second,
            lat = latest.locationLat,
            lon = latest.locationLon,
        )
    }

    /**
     * Finds the daytime clearing hour for an active low-stratus / light-fog condition from the
     * **displayed source's** own hourly forecast:
     * 1. Fog-word/visibility clearing ([forecastLiftTimeMs]) when within the daytime lookahead.
     * 2. Otherwise, low/total cloud cover (`cloudCoverLow ?: cloudCover`) starting overcast
     *    (`>= 60%` at `currentHour` or `currentHour + 1h`) and dropping below `50%` before sunset.
     */
    internal fun forecastLowStratusLiftTimeMs(
        hourly: List<HourlyForecast>,
        displaySourceId: String,
        nowMs: Long,
        zone: ZoneId,
        lat: Double,
        lon: Double,
    ): Long? {
        val localNow = Instant.ofEpochMilli(nowMs).atZone(zone)
        val date = localNow.toLocalDate()
        val validCoords = lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0
        val sunriseMs = if (validCoords) SunPositionUtils.sunriseInstant(date, lat, lon)?.toEpochMilli() else null
        val sunsetMs = if (validCoords) SunPositionUtils.sunsetInstant(date, lat, lon)?.toEpochMilli() else null
        val windowStartMs = if (sunriseMs != null && sunsetMs != null) {
            sunriseMs - STRATUS_PRE_SUNRISE_HOURS * HOUR_MS
        } else {
            date.atTime(5, 0).atZone(zone).toInstant().toEpochMilli()
        }
        val windowEndMs = if (sunriseMs != null && sunsetMs != null) {
            sunsetMs
        } else {
            date.atTime(18, 0).atZone(zone).toInstant().toEpochMilli()
        }
        if (nowMs < windowStartMs || nowMs >= windowEndMs) return null

        val currentHourMs = localNow.truncatedTo(ChronoUnit.HOURS).toInstant().toEpochMilli()
        val maxEndMs = minOf(currentHourMs + STRATUS_LOOKAHEAD_HOURS * HOUR_MS, windowEndMs)

        // Step 1: displayed source's own fog clearing hour, when within the daytime window.
        forecastLiftTimeMs(hourly, displaySourceId, nowMs, zone)
            ?.takeIf { it <= maxEndMs && it < windowEndMs }
            ?.let { return it }

        // Step 2: displayed source's low/total cloud cover dropping from >= 60% now to < 50% before sunset.
        val ordered = hourly
            .filter { it.source == null || it.source == displaySourceId }
            .distinctBy { it.dateTime }
            .sortedBy { it.dateTime }
            .filter { it.dateTime in currentHourMs..maxEndMs }
        if (ordered.isEmpty()) return null

        fun effectiveCloud(hour: HourlyForecast): Int? = hour.cloudCoverLow ?: hour.cloudCover
        val firstOvercastIndex = ordered.indexOfFirst { hour ->
            hour.dateTime <= currentHourMs + HOUR_MS &&
                (effectiveCloud(hour) ?: -1) >= STRATUS_ACTIVE_CLOUD_MIN_PCT
        }
        if (firstOvercastIndex < 0) return null

        val firstClear = ordered.drop(firstOvercastIndex + 1).firstOrNull { hour ->
            val cloud = effectiveCloud(hour)
            cloud != null && cloud < STRATUS_CLEAR_CLOUD_MAX_PCT && hour.dateTime < windowEndMs
        }
        return firstClear?.dateTime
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
