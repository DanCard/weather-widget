package com.weatherwidget.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import com.weatherwidget.shared.graph.DewPointSeries
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * Android Canvas drawing for the shared [DewPointSeries] dew-point curve and saturation/frost halo
 * on the Hourly Temperature graph (`plans/261227-dew-point-and-dense-fog-header-icon.md`).
 *
 * Clipped strictly to `[0, graphTop, widthPx, graphBottom]` so low dry-air dew points tuck cleanly
 * below the plot without distorting the temperature Y-axis.
 */
internal object DewPointCurveRenderer {
    private const val SECONDS_PER_HOUR = 3600f
    private const val FORECAST_DASH_ON_DP = 3f
    private const val FORECAST_DASH_OFF_DP = 3f

    fun draw(
        context: Context,
        canvas: Canvas,
        series: DewPointSeries.Series,
        minTimeEpochUtcSec: Long,
        hourWidthPx: Float,
        widthPx: Float,
        graphTop: Float,
        graphBottom: Float,
        minTemp: Float,
        tempRange: Float,
        labelScale: Float,
        zone: ZoneId = ZoneId.systemDefault(),
    ) {
        if (series.isEmpty || hourWidthPx <= 0f || graphBottom <= graphTop || tempRange <= 0f) return
        val graphHeight = graphBottom - graphTop
        val density = context.resources.displayMetrics.density * labelScale

        fun xAtMs(ms: Long): Float {
            val utcSec = Instant.ofEpochMilli(ms).atZone(zone).toLocalDateTime().toEpochSecond(ZoneOffset.UTC)
            return ((utcSec - minTimeEpochUtcSec) / SECONDS_PER_HOUR) * hourWidthPx
        }

        fun yAtTemp(tempF: Float): Float =
            TemperatureGraphStyle.tempToY(tempF, graphTop, graphHeight, minTemp, tempRange)

        canvas.save()
        canvas.clipRect(0f, graphTop, widthPx, graphBottom)

        // 1. Soft saturation / frost halo behind overlapping curves (T - Td <= 1.0 °C / 1.8 °F).
        val haloWidthPx = DewPointSeries.HALO_STROKE_DP * density
        val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = haloWidthPx
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        for (run in series.saturationRuns) {
            val argb = if (run.isFrost) DewPointSeries.FROST_HALO_ARGB else DewPointSeries.SATURATION_HALO_ARGB
            val alpha = ((if (run.isFrost) DewPointSeries.FROST_HALO_ALPHA else DewPointSeries.SATURATION_HALO_ALPHA) * 255f)
                .toInt().coerceIn(0, 255)
            val coords = run.points.map { pt ->
                xAtMs(pt.timeMs) to yAtTemp((pt.tempF + pt.dewPointF) / 2f)
            }
            if (coords.size == 1) {
                dotPaint.color = argb
                dotPaint.alpha = alpha
                canvas.drawCircle(coords[0].first, coords[0].second, haloWidthPx / 2f, dotPaint)
            } else if (coords.size >= 2) {
                haloPaint.color = argb
                haloPaint.alpha = alpha
                canvas.drawPath(buildSmoothPath(coords), haloPaint)
            }
        }

        // 2. Observed dew-point segments (past, solid muted teal).
        val obsPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = DewPointSeries.LINE_ARGB
            alpha = (DewPointSeries.OBSERVED_ALPHA * 255f).toInt().coerceIn(0, 255)
            strokeWidth = DewPointSeries.OBSERVED_STROKE_DP * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        for (seg in series.observedSegments) {
            if (seg.size < 2) continue
            val coords = seg.map { pt -> xAtMs(pt.timeMs) to yAtTemp(pt.dewPointF) }
            canvas.drawPath(buildSmoothPath(coords), obsPaint)
        }

        // 3. Forecast dew-point segments (future, short-dashed muted teal).
        val forecastPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = DewPointSeries.LINE_ARGB
            alpha = (DewPointSeries.FORECAST_ALPHA * 255f).toInt().coerceIn(0, 255)
            strokeWidth = DewPointSeries.FORECAST_STROKE_DP * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            pathEffect = DashPathEffect(
                floatArrayOf(FORECAST_DASH_ON_DP * density, FORECAST_DASH_OFF_DP * density),
                0f,
            )
        }
        for (seg in series.forecastSegments) {
            if (seg.size < 2) continue
            val coords = seg.map { pt -> xAtMs(pt.timeMs) to yAtTemp(pt.dewPointF) }
            canvas.drawPath(buildSmoothPath(coords), forecastPaint)
        }

        canvas.restore()
    }

    /** Monotone cubic spline through [coords], shared via [DewPointSeries.monotoneCubics] (zero overshoot). */
    private fun buildSmoothPath(coords: List<Pair<Float, Float>>): Path {
        val path = Path()
        if (coords.isEmpty()) return path
        path.moveTo(coords[0].first, coords[0].second)
        for (seg in DewPointSeries.monotoneCubics(coords)) {
            path.cubicTo(seg.cp1x, seg.cp1y, seg.cp2x, seg.cp2y, seg.x1, seg.y1)
        }
        return path
    }
}
