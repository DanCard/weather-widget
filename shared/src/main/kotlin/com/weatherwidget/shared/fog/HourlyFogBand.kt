package com.weatherwidget.shared.fog

import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.observations.ActualsProviderResolver
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Dense ground-fog band along the bottom of the hourly Temperature and Cloud Cover graphs
 * (both platforms; plans/261215-dense-fog-lift-and-hourly-fog-band.md).
 *
 * Gated strictly to **dense fog** ([FogLevel.DENSE], `< ¼ SM`):
 * - Past hours (`< currentHourStartMs`): nearest fog-capable station in that hour for the
 *   displayed source's actuals provider (`ObservedMorningFog.nearestPerHour`, spike-filtered).
 * - Current & future hours (`>= currentHourStartMs`): the displayed source's own
 *   [ForecastMorningFog.hourFog] (no cross-source fallback).
 *
 * Each contiguous dense-fog span is planned as [LAYERS] nested translucent half-ellipses centered
 * vertically on `graphBottom` (caller clips to the plot rect `[plotLeft, graphTop, plotRight, graphBottom]`),
 * compounding to [FogOpacity.alpha] at ground center and fading smoothly upward and at onset/lift edges.
 */
object HourlyFogBand {

    /** Height of the ground-fog bank above `graphBottom` as a share of `graphHeight`. */
    const val BAND_HEIGHT_FRACTION = 0.26f

    /** Nested translucent ovals per span (same compositing rule as [FogPatch]). */
    const val LAYERS = 12

    /** Horizontal edge feather on each side of a span, as a share of span width (capped to half an hour). */
    const val MAX_SIDE_FEATHER_FRACTION = 0.18f

    /** Vertical inset of the innermost layer from the top of the band (gathers density near the ground). */
    const val TOP_SHRINK = 0.78f

    /** Power curve weighting inner layers (matches [FogPatch.ALPHA_WEIGHT_POWER]). */
    const val ALPHA_WEIGHT_POWER = FogPatch.ALPHA_WEIGHT_POWER

    private const val HOUR_MS = 3_600_000L

    /** One contiguous dense-fog interval `[startMs, endMs]` and its densest visibility. */
    data class Span(
        val startMs: Long,
        val endMs: Long,
        val minVisibilityMi: Float,
    )

    /** One translucent oval to fill while clipped to `[plotLeft, graphTop, plotRight, graphBottom]`. */
    data class Oval(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
        val argb: Int,
    )

    /**
     * Collects contiguous dense-fog spans (`>= FogLevel.DENSE`) overlapping `[windowStartMs, windowEndMs]`.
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

        val denseByHour = linkedMapOf<Long, Float>()

        // 1. Past hours (< currentHourStartMs): observed dense METARs from the source's actuals provider (or official METAR stations).
        val providerApi = ActualsProviderResolver.providerIdFor(WeatherSource.fromId(displaySourceId))
        val obsWindow = (windowStartMs - HOUR_MS) until (minOf(windowEndMs, currentHourStartMs) + HOUR_MS)
        val providerMetars = observations.filter {
            it.api == providerApi && !it.rawMetar.isNullOrBlank() && ObservedMorningFog.canSpeakToFog(it) && it.timestamp in obsWindow
        }
        val providerObs = if (providerMetars.isNotEmpty()) {
            providerMetars
        } else {
            observations.filter { it.api in ActiveFogLift.STATION_APIS && ObservedMorningFog.canSpeakToFog(it) && it.timestamp in obsWindow }
                .ifEmpty { observations.filter { it.api == providerApi && ObservedMorningFog.canSpeakToFog(it) && it.timestamp in obsWindow } }
        }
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
                if (ActiveFogLift.isObservedDense(fog)) {
                    val vis = fog.second ?: FogOpacity.FOG_200M_MI
                    denseByHour[hourMs] = denseByHour[hourMs]?.let { minOf(it, vis) } ?: vis
                }
            }
        }

        // 2. Current & future hours (>= currentHourStartMs): displayed source's own dense hourly rows.
        val sourceHours = hourly
            .filter { it.source == null || it.source == displaySourceId }
            .distinctBy { it.dateTime }
            .sortedBy { it.dateTime }
        for (hour in sourceHours) {
            val hourMs = hour.dateTime
            if (hourMs < currentHourStartMs || hourMs + HOUR_MS <= windowStartMs || hourMs >= windowEndMs) continue
            val fog = ForecastMorningFog.hourFog(hour) ?: continue
            if (fog.first >= FogLevel.DENSE) {
                val vis = fog.second ?: FogOpacity.FOG_200M_MI
                denseByHour[hourMs] = denseByHour[hourMs]?.let { minOf(it, vis) } ?: vis
            }
        }

        // 3. Active observed dense-fog run right now (with hysteresis while still >= FOG):
        //    keep the fog band continuous from the run's first dense hour across `now` and through
        //    the displayed source's own fog-clearing hour (e.g. NWS "Patchy Fog" -> 11a).
        val activeRun = ActiveFogLift.activeObservedDenseRun(observations, displaySourceId, nowMs)
        var partialNowSpan: Span? = null
        if (activeRun != null) {
            val activeVis = activeRun.visibilityMi ?: FogOpacity.FOG_200M_MI
            // Bridge any past hours in the active run (e.g. 09:00 at 1/2SM FG after 07:55/08:55 dense)
            // so the band never punches a hole while fog proper is still uninterrupted.
            val runStartHourMs = Instant.ofEpochMilli(activeRun.firstDenseMs)
                .atZone(zone)
                .truncatedTo(ChronoUnit.HOURS)
                .toInstant()
                .toEpochMilli()
            var pastHour = runStartHourMs
            while (pastHour < currentHourStartMs && pastHour < windowEndMs) {
                if (pastHour + HOUR_MS > windowStartMs && pastHour !in denseByHour) {
                    denseByHour[pastHour] = activeVis
                }
                pastHour += HOUR_MS
            }
            val liftMs = ActiveFogLift.forecastLiftTimeMs(sourceHours, displaySourceId, nowMs, zone)
            if (liftMs != null && liftMs > currentHourStartMs) {
                var h = currentHourStartMs
                while (h < liftMs && h < windowEndMs) {
                    if (h + HOUR_MS > windowStartMs) {
                        denseByHour[h] = denseByHour[h]?.let { minOf(it, activeVis) } ?: activeVis
                    }
                    h += HOUR_MS
                }
            } else if (nowMs > currentHourStartMs && currentHourStartMs !in denseByHour &&
                nowMs > windowStartMs && currentHourStartMs < windowEndMs
            ) {
                partialNowSpan = Span(
                    startMs = maxOf(currentHourStartMs, windowStartMs),
                    endMs = minOf(nowMs, windowEndMs),
                    minVisibilityMi = activeVis,
                )
            }
        }

        val segments = mutableListOf<Span>()
        for ((h, vis) in denseByHour) {
            segments += Span(h, h + HOUR_MS, vis)
        }
        partialNowSpan?.let { segments += it }
        if (segments.isEmpty()) return emptyList()
        segments.sortBy { it.startMs }
        val result = mutableListOf<Span>()
        var curr = segments.first()
        for (i in 1 until segments.size) {
            val next = segments[i]
            if (next.startMs <= curr.endMs) {
                curr = Span(curr.startMs, maxOf(curr.endMs, next.endMs), minOf(curr.minVisibilityMi, next.minVisibilityMi))
            } else {
                result += curr
                curr = next
            }
        }
        result += curr
        return result
    }

    /**
     * Plans nested translucent ovals for every dense-fog [Span], centered vertically on [graphBottom]
     * so the top half rises smoothly out of the floor when clipped to the graph plot rect.
     */
    fun plan(
        spans: List<Span>,
        xAtEpochMs: (Long) -> Float,
        graphBottom: Float,
        graphHeight: Float,
        hourWidthPx: Float,
    ): List<Oval> {
        if (spans.isEmpty() || graphHeight <= 0f) return emptyList()
        val bandHeight = (graphHeight * BAND_HEIGHT_FRACTION).coerceAtLeast(1f)
        val out = ArrayList<Oval>(spans.size * LAYERS)
        for (span in spans) {
            val left = xAtEpochMs(span.startMs)
            val right = xAtEpochMs(span.endMs)
            val spanWidth = right - left
            if (spanWidth <= 0.5f) continue

            val totalAlpha = FogOpacity.alpha(MorningFog(FogLevel.DENSE, topTempF = null, visibilityMi = span.minVisibilityMi))
            if (totalAlpha <= 0f) continue

            // Feather onset & lift edges slightly inward on inner layers, capped to half an hour.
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
        return out
    }
}
