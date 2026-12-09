package com.weatherwidget.widget

import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.SettledForecastPick
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.util.TemperatureInterpolator
import com.weatherwidget.shared.graph.SeriesSmoothing
import com.weatherwidget.shared.util.Log
import com.weatherwidget.shared.util.TempUtils
import com.weatherwidget.shared.util.WeatherTimeUtils
import java.time.LocalDateTime
import java.time.ZoneId

data class CurrentTemperatureResolution(
    val displayTemp: Float?,
    val estimatedTemp: Float?,
    val observedTemp: Float?,
    val isStaleEstimate: Boolean,
    val appliedDelta: Float?,
    val forecastTempAtObservation: Float? = null,
    val forecastAnchorTimeMs: Long? = null,
)

data class QuickCurrentTemperature(
    val displayTemp: Float?,
    val estimatedTemp: Float?,
    val observedTemp: Float?,
    val isStaleEstimate: Boolean,
)

/**
 * Resolves widget/desktop temperature from two sources:
 * - estimated current temperature from hourly interpolation,
 * - observed/API current temperature fallback.
 */
object CurrentTemperatureResolver {
    private const val TAG = "CurrentTempResolver"
    private const val STALE_HOURLY_FETCH_THRESHOLD_MS = 2 * 60 * 60 * 1000L
    private const val HOUR_MS = 60 * 60 * 1000L
    /** Rows written by one fetch share a fetchedAt to within this. */
    internal const val RUN_TOLERANCE_MS = 10 * 60 * 1000L
    /**
     * Minimum same-sign seam jump (°F) beyond adjacent hourly slopes before a newer run that starts
     * after `observedAt` is treated as contradicting the older run:
     * - [MIN_RUN_SEAM_JUMP_F] (`1.0°F`) when the newer run's delta keeps the same sign as the older
     *   run's error (e.g. 2026-10-30 Open-Meteo `ForecastDeltaIncident`: `+1.4°` seam jump, `+3.9°`
     *   reduced to `+2.5°` so the 11:00 ghost line does not double-count the `+2.3°` revision).
     * - [MIN_SIGN_FLIP_SEAM_JUMP_F] (`4.0°F`) when flat-holding the future slot backwards would
     *   flip the sign of the delta (allows genuine cliffs like 2026-10-03 OWM's `+11.7°` seam jump
     *   while preventing normal diurnal warming/cooling plus a small model update from inverting
     *   `from forecast`).
     */
    internal const val MIN_RUN_SEAM_JUMP_F = 1.0f
    internal const val MIN_SIGN_FLIP_SEAM_JUMP_F = 4.0f

    // Decoupled logging callback for writing to AppLogDao on Android or logging on Desktop
    @Volatile
    var dbLogger: ((tag: String, message: String, level: String) -> Unit)? = null

    const val HEADER_SMOOTH_ITERATIONS = 0

    data class CurrentTempResolutionWindow(
        val start: LocalDateTime,
        val end: LocalDateTime,
    )

    /**
     * Hours of lookback and lookahead defining "current". Public and authoritative because more than
     * one surface has to resolve the SAME current observation: the widget header derives `observedAt`
     * here, and the daily today-column overlay re-derives it to name the dominant station. When the
     * two used different windows they disagreed on which reading was latest — the overlay requires
     * exact equality, so the station rows silently vanished while the delta row kept rendering.
     * See plans/260819-today-overlay-station-drop-and-dead-opportunistic-loop.md.
     */
    const val RESOLUTION_LOOKBACK_HOURS = 12L
    const val RESOLUTION_LOOKAHEAD_HOURS = 3L

    fun buildCurrentTempResolutionWindow(now: LocalDateTime): CurrentTempResolutionWindow {
        val roundedNow = WeatherTimeUtils.alignToNearestHourHalfUp(now)
        return CurrentTempResolutionWindow(
            start = roundedNow.minusHours(RESOLUTION_LOOKBACK_HOURS),
            end = roundedNow.plusHours(RESOLUTION_LOOKAHEAD_HOURS),
        )
    }

    /**
     * The resolution window as instants: [nowMs] rounded to the nearest hour (half up), then
     * [RESOLUTION_LOOKBACK_HOURS] back and [RESOLUTION_LOOKAHEAD_HOURS] ahead in real hours. Wall-clock
     * arithmetic ([buildCurrentTempResolutionWindow]) comes out an hour short or long across a clock
     * change. The one window for the resolver, the observation blend and every caller's reads.
     */
    fun resolutionWindowMs(nowMs: Long, zoneId: ZoneId = ZoneId.systemDefault()): LongRange {
        val hourStart = WeatherTimeUtils.hourStartMs(nowMs, zoneId)
        val rounded = if (nowMs - hourStart >= HOUR_MS / 2) hourStart + HOUR_MS else hourStart
        return (rounded - RESOLUTION_LOOKBACK_HOURS * HOUR_MS)..(rounded + RESOLUTION_LOOKAHEAD_HOURS * HOUR_MS)
    }

    fun computeSmoothedForecasts(
        hourlyForecasts: List<HourlyForecast>,
        displaySourceId: String,
        smoothIterations: Int = HEADER_SMOOTH_ITERATIONS,
        now: Long = System.currentTimeMillis(),
    ): Map<Long, Float> {
        // pickBestForecast returns null for buckets with rows from neither the display source nor
        // GENERIC_GAP (per-source strictness); drop those buckets rather than assert them present.
        val bucketCount = hourlyForecasts.groupBy { it.dateTime }.size
        val forecastsByTime = hourlyForecasts.groupBy { it.dateTime }
            .mapNotNull { (time, rows) -> pickBestForecast(rows, displaySourceId, now)?.let { time to it } }
            .toMap()
        if (forecastsByTime.size < bucketCount) {
            verboseLog(
                "computeSmoothedForecasts: dropped ${bucketCount - forecastsByTime.size}/$bucketCount " +
                    "hour buckets with no rows for source=$displaySourceId",
            )
        }
        val sortedTimes = forecastsByTime.keys.sorted()
        val rawTemps = sortedTimes.map { forecastsByTime.getValue(it).temperature }
        val smoothedTemps = SeriesSmoothing.smoothValuesPreservingAllExtrema(
            rawTemps,
            iterations = smoothIterations,
        )
        return sortedTimes.mapIndexed { index, time ->
            time to smoothedTemps[index]
        }.toMap()
    }

    private fun pickBestForecast(
        rows: List<HourlyForecast>,
        sourceId: String,
        nowMs: Long,
    ): HourlyForecast? {
        val candidates = when {
            rows.any { it.source == sourceId } -> rows.filter { it.source == sourceId }
            rows.any { it.source == WeatherSource.GENERIC_GAP.id } -> rows.filter { it.source == WeatherSource.GENERIC_GAP.id }
            else -> emptyList()
        }
        // The graph's rule (SettledForecastPick), so the header and its own graph line agree on both
        // platforms. plans/261113-no-hindcasts-unless-prior-missing.md
        return candidates.firstOrNull()?.let { SettledForecastPick.pick(candidates, it.dateTime, nowMs) }
    }

    // Per-resolution trace breadcrumb. VERBOSE: shown in the ephemeral sink (logcat / desktop console)
    // but dropped at the dbLogger persistence boundary, so these high-frequency lines (the resolver
    // runs every ~2 min) never swamp the queryable DB log. Use appLog for sparse, queryable summaries.
    private fun verboseLog(message: String) {
        Log.v(TAG, message)
        dbLogger?.invoke(TAG, message, "VERBOSE")
    }

    private fun appLog(
        tag: String,
        message: String,
        level: String = "DEBUG",
    ) {
        when (level) {
            "VERBOSE" -> Log.v(tag, message)
            "INFO" -> Log.i(tag, message)
            "WARN" -> Log.w(tag, message)
            "ERROR" -> Log.e(tag, message)
            else -> Log.d(tag, message)
        }
        dbLogger?.invoke(tag, message, level)
    }

    private fun formatTemp(value: Float?): String =
        value?.let { String.format("%.2f", it) } ?: "none"

    fun resolve(
        now: LocalDateTime,
        displaySource: WeatherSource,
        hourlyForecasts: List<HourlyForecast>,
        lastObservedTemp: Float?,
        observedAt: Long?,
        smoothedForecasts: Map<Long, Float>? = null,
        // Level for the CURR_TEMP_RESULT summary row. Sparse callers (Android widget updates,
        // desktop fetch-cycle loads) keep the persisted DEBUG default; high-frequency callers
        // (desktop per-panel-poll / per-minute-ticker resolution) pass VERBOSE, which the
        // dbLogger boundary drops, so they can't swamp app_logs with a write per poll.
        resultLogLevel: String = "DEBUG",
        // The exact instant of [now], which a wall clock cannot name in the repeated hour of a
        // fall-back change: callers holding epoch time pass it so 1:30 PST is not read as 1:30 PDT.
        nowMs: Long = WeatherTimeUtils.liveEpochMs(now),
    ): CurrentTemperatureResolution {
        val window = buildCurrentTempResolutionWindow(now)
        val windowMs = resolutionWindowMs(nowMs)

        // Consistency: Even if the caller passed a 7-day list (fallback), we MUST resolve and smooth
        // against a fixed-size window to ensure the delta doesn't jump between view modes.
        val strictHourlyForecasts = hourlyForecasts.filter { it.dateTime in windowMs }

        appLog(
            "CURR_TEMP_RESOLVE",
            "resolve:start now=$now source=${displaySource.id} hourlyCount=${hourlyForecasts.size} " +
                "strictCount=${strictHourlyForecasts.size} window=${window.start.toLocalTime()}..${window.end.toLocalTime()} " +
                "obsTemp=$lastObservedTemp obsAt=$observedAt",
            // Per-resolution start breadcrumb: VERBOSE so it doesn't persist. The CURR_TEMP_RESULT
            // outcome below stays DEBUG (persisted) — that's the one summary worth querying.
            level = "VERBOSE",
        )
        var estimatedTemp =
            resolveStrictForecastTemperature(
                hourlyForecasts = strictHourlyForecasts,
                targetMs = nowMs,
                source = displaySource,
                smoothedForecasts = smoothedForecasts,
                nowMs = nowMs,
            )
        // Set below when both estimates are taken from the newest run instead; see [newestRunIfObservationBracketIsOlder].
        var newestRun: List<HourlyForecast>? = null
        verboseLog("resolve:estimatedTemp=$estimatedTemp nowMs=$nowMs")
        // The delta is measured fresh from this observation, or there is none: no reading in the
        // window means the bare forecast on both platforms. A stored delta from an earlier reading
        // was Android-only and never aged (user, 2026-10-24; plans/261024-shared-current-temp-run.md).
        var appliedDelta: Float? = null

        var estimatedAtObservationTime: Float? = null
        var forecastAnchorTimeMs: Long? = null

        if (lastObservedTemp != null && observedAt != null) {
            verboseLog("resolve:observed available observedAt=$observedAt")
            var estimatedAtObsTime =
                resolveStrictForecastTemperature(
                    hourlyForecasts = strictHourlyForecasts,
                    targetMs = observedAt,
                    source = displaySource,
                    smoothedForecasts = smoothedForecasts,
                    nowMs = nowMs,
                )
            // Both estimates must come from ONE forecast run when the observation sits on an older
            // run that the newest run contradicts; otherwise the correction measures the old run's
            // error and is added to an estimate that already includes the newer run.
            // Never flat-hold a future slot backwards across a smooth fetch boundary (SettledForecastPick
            // routinely splits started hours from future hours on every fetch); require an actual
            // same-sign seam cliff when the newest run starts after observedAt.
            val candidateRun = newestRunIfObservationBracketIsOlder(strictHourlyForecasts, displaySource.id, observedAt, nowMs)
            if (candidateRun != null &&
                prefersNewestRun(lastObservedTemp, estimatedAtObsTime, estimateFromRun(candidateRun, observedAt)) &&
                (
                    candidateRun.first().dateTime <= observedAt ||
                        hasContradictoryRunSeam(
                            hourlyForecasts = strictHourlyForecasts,
                            sourceId = displaySource.id,
                            candidateRun = candidateRun,
                            observed = lastObservedTemp,
                            olderRunEstimate = estimatedAtObsTime,
                            nowMs = nowMs,
                        )
                    )
            ) {
                newestRun = candidateRun
                estimatedAtObsTime = estimateFromRun(candidateRun, observedAt)
                estimatedTemp = estimateFromRun(candidateRun, nowMs)
            }
            estimatedAtObservationTime = estimatedAtObsTime
            forecastAnchorTimeMs = when {
                estimatedAtObsTime == null -> null
                newestRun != null && observedAt < newestRun.first().dateTime -> newestRun.first().dateTime
                newestRun != null && observedAt > newestRun.last().dateTime -> newestRun.last().dateTime
                else -> observedAt
            }

            if (estimatedAtObsTime != null) {
                val rawDelta = lastObservedTemp - estimatedAtObsTime
                appliedDelta = rawDelta
                verboseLog(
                    "resolve:anchorDelta rawDelta=$rawDelta " +
                        "observedTemp=$lastObservedTemp estimatedAtObs=$estimatedAtObsTime nowForecast=$estimatedTemp",
                )
            } else {
                verboseLog("resolve:anchorDelta FAILED - no forecast for observation time=$observedAt")
                appliedDelta = null
            }
        }

        val isStaleEstimate = isStaleHourlyData(nowMs, displaySource, strictHourlyForecasts)
        val displayTemp =
            if (estimatedTemp != null && appliedDelta != null) {
                estimatedTemp + appliedDelta
            } else {
                estimatedTemp ?: lastObservedTemp
            }

        appLog(
            "CURR_TEMP_RESULT",
            "resolve:final display=${formatTemp(displayTemp)} estimate=${formatTemp(estimatedTemp)} " +
                "obs=${formatTemp(lastObservedTemp)} delta=${appliedDelta?.let { String.format("%.2f", it) } ?: "none"} " +
                "estAtObs=${formatTemp(estimatedAtObservationTime)} stale=$isStaleEstimate" +
                (newestRun?.let { " run=newest_only runFetchedAt=${it.maxOf { row -> row.fetchedAt }}" } ?: ""),
            level = resultLogLevel,
        )

        return CurrentTemperatureResolution(
            displayTemp = displayTemp,
            estimatedTemp = estimatedTemp,
            observedTemp = lastObservedTemp,
            isStaleEstimate = isStaleEstimate,
            appliedDelta = appliedDelta,
            forecastTempAtObservation = estimatedAtObservationTime,
            forecastAnchorTimeMs = forecastAnchorTimeMs,
        )
    }

    fun resolveQuick(
        now: LocalDateTime,
        displaySource: WeatherSource,
        hourlyForecasts: List<HourlyForecast>,
        lastObservedTemp: Float?,
        smoothedForecasts: Map<Long, Float>? = null,
        nowMs: Long = WeatherTimeUtils.liveEpochMs(now),
    ): QuickCurrentTemperature {
        // Cut to the resolution window as [resolve] does: Android's now-centred rows reach further
        // ahead for the header rain % (HeaderContent.nowRowsWindowMs), which must not move the temp.
        val windowMs = resolutionWindowMs(nowMs)
        val strictHourlyForecasts = hourlyForecasts.filter { it.dateTime in windowMs }
        val estimatedTemp =
            resolveStrictForecastTemperature(
                hourlyForecasts = strictHourlyForecasts,
                targetMs = nowMs,
                source = displaySource,
                smoothedForecasts = smoothedForecasts,
                nowMs = nowMs,
            )
        val isStaleEstimate = isStaleHourlyData(nowMs, displaySource, strictHourlyForecasts)
        val displayTemp = estimatedTemp ?: lastObservedTemp

        return QuickCurrentTemperature(
            displayTemp = displayTemp,
            estimatedTemp = estimatedTemp,
            observedTemp = lastObservedTemp,
            isStaleEstimate = isStaleEstimate,
        )
    }

    private fun applySmoothing(
        forecasts: List<HourlyForecast>,
        smoothed: Map<Long, Float>?
    ): List<HourlyForecast> {
        return forecasts.map { entity ->
            val temp = smoothed?.get(entity.dateTime) ?: entity.temperature
            entity.copy(temperature = temp)
        }
    }

    fun formatDisplayTemperature(
        temp: Float,
        numColumns: Int,
        isStaleEstimate: Boolean,
        useCelsius: Boolean,
    ): String {
        val displayVal = TempUtils.display(temp, useCelsius)
        return when {
            numColumns >= 2 -> String.format("%.1f°", displayVal)
            else -> String.format("%.0f°", displayVal)
        }
    }

    private fun isStaleHourlyData(
        nowMs: Long,
        displaySource: WeatherSource,
        hourlyForecasts: List<HourlyForecast>,
    ): Boolean {
        if (hourlyForecasts.isEmpty()) return false

        val sourceScopedForecasts =
            hourlyForecasts.filter {
                it.source == displaySource.id || it.source == WeatherSource.GENERIC_GAP.id
            }
        if (sourceScopedForecasts.isEmpty()) return false

        val latestFetchMs = sourceScopedForecasts.map { it.fetchedAt }.maxOrNull() ?: return false
        val stale = (nowMs - latestFetchMs) > STALE_HOURLY_FETCH_THRESHOLD_MS
        verboseLog(
            "isStaleHourlyData: source=${displaySource.id} scopedCount=${sourceScopedForecasts.size} " +
                "latestFetchMs=$latestFetchMs ageMs=${nowMs - latestFetchMs} thresholdMs=$STALE_HOURLY_FETCH_THRESHOLD_MS stale=$stale",
        )
        return stale
    }

    /**
     * The display source's newest forecast run, when the rows bracketing the observation time come
     * from an older one; null when they are already the newest (the usual case) or absent.
     *
     * Rows are picked newest-per-hour, but a provider that only forecasts future slots never
     * refreshes an hour once it has passed. OWM's free `/2.5/forecast` (2026-10-03): 13:00-16:00
     * from a 10:35 run that ran ~10° cool, 17:00+ from a 16:42 run. The correction
     * `observed − estimate(15:47)` (+9.70) then measured the old run's error and was added to an
     * estimate interpolating into the fresh 17:00 row — 100.4°F on desktop, 110°F on the emulator,
     * against stations reading ~90-95. A run is the rows within [RUN_TOLERANCE_MS] of the newest
     * `fetchedAt` (one fetch writes them together).
     * Plan: plans/261003-current-temp-delta-same-forecast-run.md.
     */
    internal fun newestRunIfObservationBracketIsOlder(
        hourlyForecasts: List<HourlyForecast>,
        sourceId: String,
        observedAt: Long?,
        nowMs: Long = observedAt ?: 0L,
    ): List<HourlyForecast>? {
        if (observedAt == null) return null
        val own = hourlyForecasts.filter { it.source == sourceId }
        if (own.isEmpty()) return null
        val runStartMs = own.maxOf { it.fetchedAt } - RUN_TOLERANCE_MS
        val obsHourMs = WeatherTimeUtils.hourStartMs(observedAt)
        val bracket = own.filter { it.dateTime == obsHourMs || it.dateTime == obsHourMs + HOUR_MS }
            .groupBy { it.dateTime }
            .values.map { rows -> rows.maxBy { it.fetchedAt } }
        if (bracket.isEmpty() || bracket.all { it.fetchedAt >= runStartMs }) return null
        val run = own.filter { it.fetchedAt >= runStartMs }
            .groupBy { it.dateTime }
            .values.map { rows -> rows.maxBy { it.fetchedAt } }
            .sortedBy { it.dateTime }
        // Only when the fresh run reaches the interval `estimate(now)` interpolates over. A run that
        // starts later leaves both estimates on the older rows, so switching would hold its first slot
        // flat back to the observation and measure the delta against a value that is not on the drawn
        // line (OWM 2026-11-04: +1.7 shown, ~+5.8 real; plans/261104-owm-delta-flat-hold-and-mid-temp-label.md).
        if (run.isEmpty() || run.first().dateTime > WeatherTimeUtils.hourStartMs(nowMs) + HOUR_MS) return null
        return run
    }

    /**
     * Use the newest run only when it explains the observation better than the per-hour estimate
     * built on the older run. Fetch boundaries are routine (NWS refreshes each hour while it is
     * current, so every past hour comes from a different fetch) and consecutive runs usually agree;
     * replacing them would flatten a real trend. On 2026-10-03 the older OWM run missed the
     * observation by 9.7 (desktop) and 18 (emulator), the newest by 4.3 and 0.7.
     */
    internal fun prefersNewestRun(observed: Float, olderRunEstimate: Float?, newestRunEstimate: Float): Boolean =
        olderRunEstimate == null || kotlin.math.abs(observed - newestRunEstimate) < kotlin.math.abs(observed - olderRunEstimate)

    /**
     * True when the step from the older run's last hour into [candidateRun]'s first hour juts out
     * beyond adjacent hourly slopes by at least [MIN_RUN_SEAM_JUMP_F] in the same direction as the
     * older run's error (`observed - olderRunEstimate`).
     *
     * Without this guard, normal diurnal warming/cooling across a routine [SettledForecastPick]
     * fetch boundary fools [prefersNewestRun] into flat-holding the next hour backwards onto
     * `observedAt`, flipping the sign of `appliedDelta` (2026-12-09 Tomorrow.io: +1.19° flipped
     * to -1.00°, Open-Meteo: +1.55° flipped to -0.73°; plans/261209-forecast-delta-bug-and-hover-explanation.md).
     */
    internal fun hasContradictoryRunSeam(
        hourlyForecasts: List<HourlyForecast>,
        sourceId: String,
        candidateRun: List<HourlyForecast>,
        observed: Float,
        olderRunEstimate: Float?,
        nowMs: Long,
    ): Boolean {
        if (olderRunEstimate == null) return true
        val runFirst = candidateRun.firstOrNull() ?: return false
        val byHour = hourlyForecasts
            .groupBy { it.dateTime }
            .mapValues { (_, rows) -> pickBestForecast(rows, sourceId, nowMs) }
        val seamPrev = byHour[runFirst.dateTime - HOUR_MS] ?: return false
        val seamStep = runFirst.temperature - seamPrev.temperature
        val prevPrev = byHour[runFirst.dateTime - 2 * HOUR_MS]
        val runSecond = candidateRun.getOrNull(1)?.takeIf { it.dateTime == runFirst.dateTime + HOUR_MS }
        val slopes = buildList {
            if (prevPrev != null) add(seamPrev.temperature - prevPrev.temperature)
            if (runSecond != null) add(runSecond.temperature - runFirst.temperature)
        }
        val minSlope = slopes.minOrNull() ?: 0f
        val maxSlope = slopes.maxOrNull() ?: 0f
        val seamDiscrepancy = when {
            seamStep > maxSlope -> seamStep - maxSlope
            seamStep < minSlope -> seamStep - minSlope
            else -> 0f
        }
        val oldError = observed - olderRunEstimate
        val newError = observed - runFirst.temperature
        val flipsSign = oldError * newError < 0f
        val requiredJump = if (flipsSign) MIN_SIGN_FLIP_SEAM_JUMP_F else MIN_RUN_SEAM_JUMP_F
        return kotlin.math.abs(seamDiscrepancy) >= requiredJump &&
            seamDiscrepancy * oldError > 0f
    }

    /** Estimate from one run: interpolate between its slots; hold its first/last slot flat outside them. */
    internal fun estimateFromRun(run: List<HourlyForecast>, targetMs: Long): Float {
        if (targetMs <= run.first().dateTime) return run.first().temperature
        if (targetMs >= run.last().dateTime) return run.last().temperature
        val i = run.indexOfLast { it.dateTime <= targetMs }
        return TemperatureInterpolator.getInterpolatedTemperature(listOf(run[i], run[i + 1]), targetMs)
            ?: run[i].temperature
    }

    private fun resolveStrictForecastTemperature(
        hourlyForecasts: List<HourlyForecast>,
        targetMs: Long,
        source: WeatherSource,
        smoothedForecasts: Map<Long, Float>?,
        /** Real now, not [targetMs]: whether an hour has started decides which fetch stands for it. */
        nowMs: Long,
    ): Float? {
        if (hourlyForecasts.isEmpty()) return null

        val targetHourMs = WeatherTimeUtils.hourStartMs(targetMs)
        val nextHourMs = targetHourMs + HOUR_MS

        val sourceScopedForecasts =
            hourlyForecasts.groupBy { it.dateTime }
                .mapValues { (_, rows) -> pickBestForecast(rows, source.id, nowMs) }

        val currentHourForecast = sourceScopedForecasts[targetHourMs]
        val nextHourForecast = sourceScopedForecasts[nextHourMs]

        if (currentHourForecast == null) {
            verboseLog(
                "resolve:strictForecast unavailable target=$targetMs reason=missing_current_hour " +
                    "targetHourMs=$targetHourMs nextHourMs=$nextHourMs",
            )
            return null
        }

        if (targetMs == targetHourMs) {
            return smoothedForecasts?.get(currentHourForecast.dateTime) ?: currentHourForecast.temperature
        }

        if (nextHourForecast == null) {
            verboseLog(
                "resolve:strictForecast unavailable target=$targetMs reason=missing_next_hour " +
                    "targetHourMs=$targetHourMs nextHourMs=$nextHourMs",
            )
            return null
        }

        return TemperatureInterpolator.getInterpolatedTemperature(
            hourlyForecasts = applySmoothing(listOf(currentHourForecast, nextHourForecast), smoothedForecasts),
            targetEpochMs = targetMs,
        )
    }
}
