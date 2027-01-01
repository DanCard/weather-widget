package com.weatherwidget.widget

import android.content.Context
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Typeface
import com.weatherwidget.shared.graph.HourlyGraphDefaults

object PrecipitationGraphStyle {

    private const val COLOR_CURVE = "#5AC8FA"
    private const val COLOR_RAIN_AMOUNT = "#FFFFFF"
    private const val COLOR_ACTUAL_RAIN_AMOUNT = "#FF9F0A"
    private const val RAIN_AMOUNT_TEXT_SIZE_DP = 18.0f
    private const val SIM_LOOP_TEXT_SIZE_DP = 11.0f

    // Day/night divider line (8a / 8p boundaries). Dimmer + finer than the NOW line so the two
    // never read as the same marker.
    private const val COLOR_DAY_NIGHT_DIVIDER = "#66FFFFFF"
    private const val DAY_NIGHT_DIVIDER_STROKE_DP = 1.0f
    private const val DAY_NIGHT_DIVIDER_DASH_ON_DP = 2.0f
    private const val DAY_NIGHT_DIVIDER_DASH_OFF_DP = 3.0f

    internal data class PaintSet(
        val density: Float,
        val labelScale: Float,
        val heightDp: Float,
        val curvePaint: Paint,
        val pastCurvePaint: Paint,
        val gradientPaint: Paint,
        val currentTimePaint: Paint,
        val dayNightDividerPaint: Paint,
        val hourLabelTextPaint: Paint,
        val percentLabelPaint: Paint,
        val pastPercentLabelPaint: Paint,
        val nowLabelTextPaint: Paint,
        val dayLabelTextPaint: Paint,
        val todayDayLabelPaint: Paint,
        val rainAmountPaint: Paint,
        val actualRainAmountPaint: Paint,
        val simLoopFillPaint: Paint,
        val simLoopStrokePaint: Paint,
        val simLoopTextPaint: Paint,
    )

    @Volatile
    private var cachedPaints: PaintSet? = null
    private val paintsLock = Any()

    internal fun ensurePaints(context: Context, heightDp: Float, labelScale: Float): PaintSet {
        val density = context.resources.displayMetrics.density
        val current = cachedPaints
        if (current != null && current.density == density && current.heightDp == heightDp && current.labelScale == labelScale) {
            return current
        }

        return synchronized(paintsLock) {
            val recheck = cachedPaints
            if (recheck != null && recheck.density == density && recheck.heightDp == heightDp && recheck.labelScale == labelScale) {
                return@synchronized recheck
            }

            val curvePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = com.weatherwidget.shared.graph.RainIntensityScale.COLOR_FUTURE_CHANCE_CURVE_ARGB.toInt()
                strokeWidth = dpToPx(context, com.weatherwidget.shared.graph.RainIntensityScale.FUTURE_CHANCE_STROKE_DP * labelScale)
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }
            val pastCurvePaint = Paint(curvePaint).apply {
                color = com.weatherwidget.shared.graph.RainIntensityScale.COLOR_PAST_CHANCE_CURVE_ARGB.toInt()
                strokeWidth = dpToPx(context, com.weatherwidget.shared.graph.RainIntensityScale.PAST_CHANCE_STROKE_DP * labelScale)
            }

            val dayNightDividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor(COLOR_DAY_NIGHT_DIVIDER)
                strokeWidth = dpToPx(context, DAY_NIGHT_DIVIDER_STROKE_DP * labelScale)
                style = Paint.Style.STROKE
                pathEffect = DashPathEffect(
                    floatArrayOf(
                        dpToPx(context, DAY_NIGHT_DIVIDER_DASH_ON_DP * labelScale),
                        dpToPx(context, DAY_NIGHT_DIVIDER_DASH_OFF_DP * labelScale),
                    ),
                    0f,
                )
            }

            // Shared footer/axis/now furniture (identical to CloudCoverGraphStyle).
            val gradientPaint = HourlyGraphPaints.gradientFill()
            val currentTimePaint = HourlyGraphPaints.currentTime(context, labelScale)
            val hourLabelTextPaint = HourlyGraphPaints.hourLabel(context, labelScale)
            val percentLabelPaint = Paint(HourlyGraphPaints.percentLabel(context, labelScale)).apply {
                color = com.weatherwidget.shared.graph.RainIntensityScale.COLOR_FUTURE_CHANCE_LABEL_ARGB.toInt()
                textSize *= 0.88f
            }
            val pastPercentLabelPaint = Paint(percentLabelPaint).apply {
                color = com.weatherwidget.shared.graph.RainIntensityScale.COLOR_PAST_CHANCE_LABEL_ARGB.toInt()
            }
            val nowLabelTextPaint = HourlyGraphPaints.nowLabel(context, labelScale)
            val dayLabelTextPaint = HourlyGraphPaints.dayLabel(context, labelScale)
            val todayDayLabelPaint = HourlyGraphPaints.todayDayLabel(dayLabelTextPaint)

            val rainAmountPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor(COLOR_RAIN_AMOUNT)
                textSize = dpToPx(context, RAIN_AMOUNT_TEXT_SIZE_DP * labelScale)
                textAlign = Paint.Align.CENTER
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                setShadowLayer(dpToPx(context, HourlyGraphDefaults.SHADOW_RADIUS_STRONG_DP * labelScale), 0f, dpToPx(context, HourlyGraphDefaults.SHADOW_DY_DP * labelScale), HourlyGraphDefaults.COLOR_SHADOW_DARK)
            }
            val actualRainAmountPaint = Paint(rainAmountPaint).apply {
                color = Color.parseColor(COLOR_ACTUAL_RAIN_AMOUNT)
            }

            // "Sim loop" pill: translucent curve-blue fill, brighter rim, white bold label.
            val simLoopFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(70, 90, 200, 250)
                style = Paint.Style.FILL
            }
            val simLoopStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(150, 90, 200, 250)
                style = Paint.Style.STROKE
                strokeWidth = dpToPx(context, 1f * labelScale)
            }
            val simLoopTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = dpToPx(context, SIM_LOOP_TEXT_SIZE_DP * labelScale)
                textAlign = Paint.Align.CENTER
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            }

            val paints = PaintSet(
                density = density,
                labelScale = labelScale,
                heightDp = heightDp,
                curvePaint = curvePaint,
                pastCurvePaint = pastCurvePaint,
                gradientPaint = gradientPaint,
                currentTimePaint = currentTimePaint,
                dayNightDividerPaint = dayNightDividerPaint,
                hourLabelTextPaint = hourLabelTextPaint,
                percentLabelPaint = percentLabelPaint,
                pastPercentLabelPaint = pastPercentLabelPaint,
                nowLabelTextPaint = nowLabelTextPaint,
                dayLabelTextPaint = dayLabelTextPaint,
                todayDayLabelPaint = todayDayLabelPaint,
                rainAmountPaint = rainAmountPaint,
                actualRainAmountPaint = actualRainAmountPaint,
                simLoopFillPaint = simLoopFillPaint,
                simLoopStrokePaint = simLoopStrokePaint,
                simLoopTextPaint = simLoopTextPaint,
            )
            cachedPaints = paints
            paints
        }
    }

    internal fun dpToPx(context: Context, dp: Float): Float = HourlyGraphPaints.dpToPx(context, dp)
}
