package com.weatherwidget.shared.fog

import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.observations.ActualsProviderResolver
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Ground-fog band along the bottom of the hourly Temperature and Cloud Cover graphs
 * (both platforms; plans/261215-dense-fog-lift-and-hourly-fog-band.md,
 * plans/261216-hourly-fog-intensity-and-live-damping.md).
 *
 * Covers **fog proper and up** (`>= FogLevel.FOG`, `<= 1 SM` / `FG`; light mist `> 1 SM` stays off):
 * - Past hours (`< currentHourStartMs`): nearest fog-capable station in that hour for the
 *   displayed source's actuals provider (`ObservedMorningFog.nearestPerHour`, spike-filtered).
 * - Current hour (`== currentHourStartMs`): uses a fresh observed fog reading in the current hour
 *   when present; suppresses a busted forecast hour under the `now` dot when a fresh station
 *   reports clear (`> 1 SM`); otherwise uses the displayed source's forecast.
 * - Future hours (`> currentHourStartMs`): the displayed source's own [ForecastMorningFog.hourFog]
 *   (no cross-source fallback). When a fresh clear station contradicts the current hour's fog
 *   forecast, the contiguous forecast fog run immediately following `currentHourStartMs` is damped
 *   by [LiveFogContradiction.Result.alphaScale], leaving later independent fog events untouched.
 *
 * Both height ([bandHeightFraction]) and opacity ([FogOpacity.alpha]) scale per hour from `1 SM`
 * (`10%` height / `24%` alpha) through `200 m` (`22%` / `65%`) and `100 m` (`26%` / `78%`) to
 * `<= 30 m` pea-soup (`32%` / `90%`). Each contiguous [Span] is rendered via seamless progressive
 * level-set half-ellipses centered on `graphBottom` so peak hours swell smoothly out of lighter
 * shoulders with zero seams.
 */
object HourlyFogBand {

    /** Height of the ground-fog bank above `graphBottom` as a share of `graphHeight` across visibility tiers. */
    const val FOG_MIN_HEIGHT_FRACTION = 0.10f
    const val FOG_200M_HEIGHT_FRACTION = 0.22f
    const val BAND_HEIGHT_FRACTION = 0.26f // 100 m tier
    const val PEASOUP_HEIGHT_FRACTION = 0.32f

    /** Nested translucent ovals per intensity tier (same compositing rule as [FogPatch]). */
    const val LAYERS = 12

    /** Horizontal edge feather on each side of a span, as a share of span width (capped to half an hour). */
    const val MAX_SIDE_FEATHER_FRACTION = 0.18f

    /** Vertical inset of the innermost layer from the top of the band (gathers density near the ground). */
    const val TOP_SHRINK = 0.78f

    /** Power curve weighting inner layers (matches [FogPatch.ALPHA_WEIGHT_POWER]). */
    const val ALPHA_WEIGHT_POWER = FogPatch.ALPHA_WEIGHT_POWER

    private const val HOUR_MS = 3_600_000L
    private const val TIER_ALPHA_EPSILON = 0.005f

    /** One per-hour (or sub-hour) fog sample inside a contiguous [Span]. */
    data class HourSample(
        val startMs: Long,
        val endMs: Long,
        val visibilityMi: Float,
        val alphaScale: Float = 1f,
    )

    /** One contiguous fog interval `[startMs, endMs]`, its densest visibility, and optional per-hour [samples]. */
    data class Span(
        val startMs: Long,
        val endMs: Long,
        val minVisibilityMi: Float,
        val alphaScale: Float = 1f,
        val samples: List<HourSample> = emptyList(),
    )

    /** One translucent oval to fill while clipped to `[plotLeft, graphTop, plotRight, graphBottom]`. */
    data class Oval(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
        val argb: Int,
    )

    /** Band height as a share of `graphHeight` for [visibilityMi] and optional contradiction [alphaScale]. */
    fun bandHeightFraction(visibilityMi: Float, alphaScale: Float = 1f): Float {
        val v = visibilityMi.coerceIn(FogOpacity.PEASOUP_30M_MI, FogOpacity.FOG_BOUNDARY_MI)
        val base = when {
            v >= FogOpacity.FOG_200M_MI -> {
                val t = FogOpacity.logFraction(v, FogOpacity.FOG_BOUNDARY_MI, FogOpacity.FOG_200M_MI)
                FOG_MIN_HEIGHT_FRACTION + t * (FOG_200M_HEIGHT_FRACTION - FOG_MIN_HEIGHT_FRACTION)
            }
            v >= FogOpacity.FOG_100M_MI -> {
                val t = FogOpacity.logFraction(v, FogOpacity.FOG_200M_MI, FogOpacity.FOG_100M_MI)
                FOG_200M_HEIGHT_FRACTION + t * (BAND_HEIGHT_FRACTION - FOG_200M_HEIGHT_FRACTION)
            }
            else -> {
                val t = FogOpacity.logFraction(v, FogOpacity.FOG_100M_MI, FogOpacity.PEASOUP_30M_MI)
                BAND_HEIGHT_FRACTION + t * (PEASOUP_HEIGHT_FRACTION - BAND_HEIGHT_FRACTION)
            }
        }
        val clampedScale = alphaScale.coerceIn(0f, 1f)
        val heightScale = if (clampedScale < 1f) 0.55f + 0.45f * clampedScale else 1f
        return base * heightScale
    }

    /**
     * Collects contiguous ground-fog spans (`>= FogLevel.FOG`) overlapping `[windowStartMs, windowEndMs]`.
     */
    fun spans(
        hourly: List<HourlyForecast>,
        observations: List<ObservationReading>,
        displaySourceId: String,
        windowStartMs: Long,
        windowEndMs: Long,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<Span> {
        if (windowEndMs <= windowStartMs) return emptyList()
        val currentHourStartMs = Instant.ofEpochMilli(nowMs)
            .atZone(zone)
            .truncatedTo(ChronoUnit.HOURS)
            .toInstant()
            .toEpochMilli()

        val fogByHour = linkedMapOf<Long, Pair<Float, Float>>() // hourMs -> (visMi, alphaScale)
        fun putHour(hourMs: Long, visMi: Float, scale: Float = 1f) {
            val prev = fogByHour[hourMs]
            fogByHour[hourMs] = if (prev == null) {
                visMi to scale
            } else {
                minOf(prev.first, visMi) to maxOf(prev.second, scale)
            }
        }

        // 1. Past hours (< currentHourStartMs): observed >= FOG METARs from the source's actuals provider.
        val providerApi = ActualsProviderResolver.providerIdFor(WeatherSource.fromId(displaySourceId))
        val obsWindow = (windowStartMs - HOUR_MS) until (minOf(windowEndMs, currentHourStartMs) + HOUR_MS)
        val providerObs = LiveFogContradiction.selectStationRows(observations, providerApi)
            .filter { it.timestamp in obsWindow }
        if (providerObs.isNotEmpty()) {
            val spikes = ObservedMorningFog.spikes(providerObs, nowMs)
                .mapTo(HashSet()) { it.stationId to it.timestamp }
            val nearest = ObservedMorningFog.nearestPerHour(providerObs)
            for (reading in nearest) {
                val hourMs = Instant.ofEpochMilli(reading.timestamp)
                    .atZone(zone)
                    .truncatedTo(ChronoUnit.HOURS)
                    .toInstant()
                    .toEpochMilli()
                if (hourMs >= currentHourStartMs || hourMs + HOUR_MS <= windowStartMs || hourMs >= windowEndMs) continue
                if ((reading.stationId to reading.timestamp) in spikes) continue
                val fog = ObservedMorningFog.reportFog(reading) ?: continue
                if (fog.first >= FogLevel.FOG) {
                    val vis = fog.second ?: FogLevel.standInVisibility(fog.first) ?: FogOpacity.FOG_200M_MI
                    putHour(hourMs, vis, 1f)
                }
            }
        }

        // 2. Evaluate live clear-station contradiction for the current hour and contiguous run ahead.
        val sourceHours = hourly
            .filter { it.source == null || it.source == displaySourceId }
            .distinctBy { it.dateTime }
            .sortedBy { it.dateTime }
        val contradiction = LiveFogContradiction.evaluate(
            observations = observations,
            hourly = sourceHours,
            displaySourceId = displaySourceId,
            nowMs = nowMs,
            zone = zone,
        )

        // Identify the contiguous >= FOG forecast run starting from currentHourStartMs so damping
        // applies ONLY to the currently contradicted event (never to tomorrow's independent fog).
        val dampedHours = HashSet<Long>()
        if (contradiction.currentHourContradicted) {
            val fogHourSet = sourceHours
                .filter { hour -> (ForecastMorningFog.hourFog(hour)?.first ?: FogLevel.NONE) >= FogLevel.FOG }
                .mapTo(HashSet()) { it.dateTime }
            var h = currentHourStartMs + HOUR_MS
            while (h in fogHourSet) {
                dampedHours += h
                h += HOUR_MS
            }
        }

        // 3. Current & future hours (>= currentHourStartMs): displayed source's own >= FOG rows.
        val currentObsFog = contradiction.currentHourObservedFog
        if (currentObsFog != null && currentHourStartMs + HOUR_MS > windowStartMs && currentHourStartMs < windowEndMs) {
            val vis = currentObsFog.second ?: FogLevel.standInVisibility(currentObsFog.first) ?: FogOpacity.FOG_200M_MI
            putHour(currentHourStartMs, vis, 1f)
        }
        for (hour in sourceHours) {
            val hourMs = hour.dateTime
            if (hourMs < currentHourStartMs || hourMs + HOUR_MS <= windowStartMs || hourMs >= windowEndMs) continue
            if (hourMs == currentHourStartMs) {
                // Fresh station in the current hour already reported >= FOG (handled above) or
                // fresh station reports clear -> suppress the busted current forecast hour.
                if (currentObsFog != null || contradiction.observedClearNow) continue
            }
            val fog = ForecastMorningFog.hourFog(hour) ?: continue
            if (fog.first >= FogLevel.FOG) {
                val vis = fog.second ?: FogLevel.standInVisibility(fog.first) ?: FogOpacity.FOG_200M_MI
                val scale = if (hourMs in dampedHours) contradiction.alphaScale else 1f
                putHour(hourMs, vis, scale)
            }
        }

        // 4. Active observed dense-fog run right now (with hysteresis while still >= FOG):
        //    keep the fog band continuous from the run's first dense hour across `now` and through
        //    the displayed source's own fog-clearing hour (e.g. NWS "Patchy Fog" -> 11a).
        val activeRun = ActiveFogLift.activeObservedDenseRun(observations, displaySourceId, nowMs)
        var partialNowSample: HourSample? = null
        if (activeRun != null) {
            val activeVis = activeRun.visibilityMi ?: FogOpacity.FOG_200M_MI
            val runStartHourMs = Instant.ofEpochMilli(activeRun.firstDenseMs)
                .atZone(zone)
                .truncatedTo(ChronoUnit.HOURS)
                .toInstant()
                .toEpochMilli()
            var pastHour = runStartHourMs
            while (pastHour < currentHourStartMs && pastHour < windowEndMs) {
                if (pastHour + HOUR_MS > windowStartMs && pastHour !in fogByHour) {
                    putHour(pastHour, activeVis, 1f)
                }
                pastHour += HOUR_MS
            }
            val liftMs = ActiveFogLift.forecastLiftTimeMs(sourceHours, displaySourceId, nowMs, zone)
            if (liftMs != null && liftMs > currentHourStartMs) {
                var h = currentHourStartMs
                while (h < liftMs && h < windowEndMs) {
                    if (h + HOUR_MS > windowStartMs) {
                        putHour(h, activeVis, 1f)
                    }
                    h += HOUR_MS
                }
            } else if (nowMs > currentHourStartMs && currentHourStartMs !in fogByHour &&
                nowMs > windowStartMs && currentHourStartMs < windowEndMs
            ) {
                partialNowSample = HourSample(
                    startMs = maxOf(currentHourStartMs, windowStartMs),
                    endMs = minOf(nowMs, windowEndMs),
                    visibilityMi = activeVis,
                    alphaScale = 1f,
                )
            }
        }

        val samples = mutableListOf<HourSample>()
        for ((h, pair) in fogByHour) {
            samples += HourSample(h, h + HOUR_MS, pair.first, pair.second)
        }
        partialNowSample?.let { samples += it }
        if (samples.isEmpty()) return emptyList()
        samples.sortBy { it.startMs }

        val result = mutableListOf<Span>()
        var group = mutableListOf(samples.first())
        for (i in 1 until samples.size) {
            val next = samples[i]
            if (next.startMs <= group.last().endMs) {
                group += next
            } else {
                result += buildSpan(group)
                group = mutableListOf(next)
            }
        }
        result += buildSpan(group)
        return result
    }

    private fun buildSpan(samples: List<HourSample>): Span {
        val minVis = samples.minOf { it.visibilityMi }
        val maxScale = samples.maxOf { it.alphaScale }
        return Span(
            startMs = samples.first().startMs,
            endMs = samples.maxOf { it.endMs },
            minVisibilityMi = minVis,
            alphaScale = maxScale,
            samples = samples,
        )
    }

    private data class IntensityTier(val alpha: Float, val heightFraction: Float)

    private fun sampleAlpha(visibilityMi: Float, alphaScale: Float): Float =
        FogOpacity.alpha(MorningFog(FogLevel.FOG, topTempF = null, visibilityMi = visibilityMi, alphaScale = alphaScale))

    /**
     * Plans seamless nested translucent half-ellipses centered vertically on [graphBottom] so the
     * top half rises smoothly out of the floor when clipped to `[plotLeft, graphTop, plotRight, graphBottom]`.
     *
     * Within each contiguous [Span], renders progressive level-set tiers from lightest to densest so
     * denser peak hours swell higher and richer out of lighter shoulders without seams.
     */
    fun plan(
        spans: List<Span>,
        xAtEpochMs: (Long) -> Float,
        graphBottom: Float,
        graphHeight: Float,
        hourWidthPx: Float,
    ): List<Oval> {
        if (spans.isEmpty() || graphHeight <= 0f) return emptyList()
        val out = ArrayList<Oval>(spans.size * LAYERS)

        for (span in spans) {
            val spanSamples = span.samples.ifEmpty {
                listOf(HourSample(span.startMs, span.endMs, span.minVisibilityMi, span.alphaScale))
            }
            val spanLeft = xAtEpochMs(span.startMs)
            val spanRight = xAtEpochMs(span.endMs)
            if (spanRight - spanLeft <= 0.5f) continue

            val sampleTiers = spanSamples.map { s ->
                IntensityTier(
                    alpha = sampleAlpha(s.visibilityMi, s.alphaScale),
                    heightFraction = bandHeightFraction(s.visibilityMi, s.alphaScale),
                )
            }
            // Distinct ascending intensity tiers (merging floating-point noise within TIER_ALPHA_EPSILON).
            val sortedTiers = sampleTiers
                .filter { it.alpha > 0f }
                .sortedBy { it.alpha }
            if (sortedTiers.isEmpty()) continue
            val tiers = mutableListOf<IntensityTier>()
            for (t in sortedTiers) {
                val prev = tiers.lastOrNull()
                if (prev == null || abs(t.alpha - prev.alpha) > TIER_ALPHA_EPSILON) {
                    tiers += t
                } else if (t.heightFraction > prev.heightFraction) {
                    tiers[tiers.lastIndex] = prev.copy(heightFraction = t.heightFraction)
                }
            }

            var reachedAlpha = 0.0
            for ((tierIdx, tier) in tiers.withIndex()) {
                val targetAlpha = tier.alpha.toDouble().coerceIn(0.0, 0.999)
                val deltaAlpha = if (reachedAlpha >= 0.999) {
                    0.0
                } else {
                    ((targetAlpha - reachedAlpha) / (1.0 - reachedAlpha)).coerceIn(0.0, 1.0)
                }
                reachedAlpha = maxOf(reachedAlpha, targetAlpha)
                if (deltaAlpha <= 0.002) continue

                val bandHeight = (graphHeight * tier.heightFraction).coerceAtLeast(1f)
                // Collect maximal contiguous runs of samples reaching this tier.
                var idx = 0
                while (idx < spanSamples.size) {
                    if (sampleTiers[idx].alpha < tier.alpha - TIER_ALPHA_EPSILON) {
                        idx++
                        continue
                    }
                    val runStartIdx = idx
                    var runEndMs = spanSamples[idx].endMs
                    while (idx + 1 < spanSamples.size &&
                        sampleTiers[idx + 1].alpha >= tier.alpha - TIER_ALPHA_EPSILON
                    ) {
                        idx++
                        runEndMs = maxOf(runEndMs, spanSamples[idx].endMs)
                    }
                    val runEndIdx = idx
                    idx++

                    val rawLeft = xAtEpochMs(spanSamples[runStartIdx].startMs)
                    val rawRight = xAtEpochMs(runEndMs)
                    // Gently overlap inner peak mounds into adjacent lighter shoulders so transitions are silky.
                    val shoulderBlendPx = if (tierIdx > 0) hourWidthPx * 0.25f else 0f
                    val left = if (runStartIdx > 0) maxOf(spanLeft, rawLeft - shoulderBlendPx) else rawLeft
                    val right = if (runEndIdx < spanSamples.lastIndex) minOf(spanRight, rawRight + shoulderBlendPx) else rawRight
                    val runWidth = right - left
                    if (runWidth <= 0.5f) continue

                    emitLayeredHalfOvals(
                        out = out,
                        left = left,
                        right = right,
                        graphBottom = graphBottom,
                        bandHeight = bandHeight,
                        hourWidthPx = hourWidthPx,
                        totalAlpha = deltaAlpha,
                    )
                }
            }
        }
        return out
    }

    private fun emitLayeredHalfOvals(
        out: MutableList<Oval>,
        left: Float,
        right: Float,
        graphBottom: Float,
        bandHeight: Float,
        hourWidthPx: Float,
        totalAlpha: Double,
    ) {
        val spanWidth = right - left
        val maxSideInset = minOf(spanWidth * MAX_SIDE_FEATHER_FRACTION, hourWidthPx * 0.45f)
        var reached = 0.0
        for (k in 1..LAYERS) {
            val ideal = 1.0 - (1.0 - totalAlpha).pow((k.toDouble() / LAYERS).pow(ALPHA_WEIGHT_POWER))
            val needed = 1.0 - (1.0 - ideal) / (1.0 - reached)
            val byte = (needed * 255.0).roundToInt().coerceIn(0, 255)
            reached = 1.0 - (1.0 - reached) * (1.0 - byte / 255.0)
            if (byte <= 0) continue

            val t = (k - 1).toFloat() / (LAYERS - 1)
            val insetX = maxSideInset * t
            val layerHeight = bandHeight * (1f - TOP_SHRINK * t)
            val l = left + insetX
            val r = right - insetX
            if (r <= l) continue
            out += Oval(
                left = l,
                top = graphBottom - layerHeight,
                right = r,
                bottom = graphBottom + layerHeight,
                argb = (byte shl 24) or FogPatch.FOG_RGB,
            )
        }
    }
}
