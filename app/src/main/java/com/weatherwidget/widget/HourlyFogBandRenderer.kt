package com.weatherwidget.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.local.toReading
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.observations.ActualsProviderResolver
import com.weatherwidget.shared.fog.HourlyFogBand
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * Android Canvas drawing + SQLite observation read for the shared [HourlyFogBand] dense ground-fog
 * band on hourly Temperature and Cloud Cover graphs
 * (plans/261215-dense-fog-lift-and-hourly-fog-band.md).
 */
internal object HourlyFogBandRenderer {
    private const val SECONDS_PER_HOUR = 3600f
    private const val OBS_CONTEXT_PAD_MS = 2 * 3_600_000L

    suspend fun loadObservations(
        context: Context,
        lat: Double,
        lon: Double,
        displaySource: WeatherSource,
        windowStartMs: Long,
        windowEndMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): List<com.weatherwidget.data.model.ObservationReading> {
        if (windowEndMs <= windowStartMs || windowStartMs >= nowMs) return emptyList()
        val providerApi = ActualsProviderResolver.providerIdFor(displaySource)
        return WeatherDatabase.getDatabase(context).observationDao().getObservationsInRange(
            minOf(windowStartMs - OBS_CONTEXT_PAD_MS, nowMs - com.weatherwidget.shared.fog.ActiveFogLift.OBS_LOOKBACK_MS),
            minOf(windowEndMs, nowMs) + OBS_CONTEXT_PAD_MS,
            lat,
            lon,
            apis = com.weatherwidget.shared.fog.ActiveFogLift.STATION_APIS + providerApi,
        ).map { it.toReading() }
    }

    suspend fun loadSpans(
        context: Context,
        lat: Double,
        lon: Double,
        displaySource: WeatherSource,
        hourly: List<HourlyForecast>,
        windowStartMs: Long,
        windowEndMs: Long,
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<HourlyFogBand.Span> {
        if (windowEndMs <= windowStartMs) return emptyList()
        val obs = loadObservations(context, lat, lon, displaySource, windowStartMs, windowEndMs, nowMs)
        return HourlyFogBand.spans(
            hourly = hourly,
            observations = obs,
            displaySourceId = displaySource.id,
            windowStartMs = windowStartMs,
            windowEndMs = windowEndMs,
            nowMs = nowMs,
            zone = zone,
        )
    }

    /** Draws [spans] clipped to `[0, graphTop, widthPx, graphBottom]` using the renderer's `LocalDateTime`-UTC x-axis. */
    fun draw(
        canvas: Canvas,
        spans: List<HourlyFogBand.Span>,
        minTimeEpochUtcSec: Long,
        hourWidthPx: Float,
        widthPx: Float,
        graphTop: Float,
        graphBottom: Float,
        graphHeight: Float,
        zone: ZoneId = ZoneId.systemDefault(),
    ) {
        if (spans.isEmpty() || hourWidthPx <= 0f || graphHeight <= 0f) return
        val xAtEpochMs: (Long) -> Float = { ms ->
            val utcSec = Instant.ofEpochMilli(ms).atZone(zone).toLocalDateTime().toEpochSecond(ZoneOffset.UTC)
            ((utcSec - minTimeEpochUtcSec) / SECONDS_PER_HOUR) * hourWidthPx
        }
        val ovals = HourlyFogBand.plan(spans, xAtEpochMs, graphBottom, graphHeight, hourWidthPx)
        if (ovals.isEmpty()) return

        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        canvas.save()
        canvas.clipRect(0f, graphTop, widthPx, graphBottom)
        for (oval in ovals) {
            paint.color = oval.argb
            canvas.drawOval(oval.left, oval.top, oval.right, oval.bottom, paint)
        }
        canvas.restore()
    }
}
