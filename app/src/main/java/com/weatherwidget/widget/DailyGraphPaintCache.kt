package com.weatherwidget.widget

import android.graphics.Paint
import android.graphics.Typeface
import androidx.annotation.VisibleForTesting
import com.weatherwidget.shared.graph.DailyBarWidths
import com.weatherwidget.shared.graph.DailyDateSubLabel
import com.weatherwidget.shared.graph.TodayColumnHighlight
import com.weatherwidget.shared.graph.TodayThermostat
import com.weatherwidget.widget.handlers.HeaderConstants
import java.util.concurrent.ConcurrentHashMap

internal class DailyGraphPaintSet(
    val barPaint: Paint,
    val todayObservedRedPaint: Paint,
    val todayObservedGhostPaint: Paint,
    val todayObservedRedBulbPaint: Paint,
    val todaySnapshotYellowPaint: Paint,
    val todayForecastBluePaint: Paint,
    val historyBarPaint: Paint,
    val forecastBarPaint: Paint,
    /** Template for a past day's triple bar at [DailyBarWidths.PAST_WIDTH_SCALE] of today's width. */
    val pastTripleBarPaint: Paint,
    val climateOverlayBarPaint: Paint,
    val gapFallbackBarPaint: Paint,
    val textPaint: Paint,
    val todayTextPaint: Paint,
    val dateSubLabelPaint: Paint,
    val todayDateSubLabelPaint: Paint,
    val tempTextPaint: Paint,
    val pastTempTextPaint: Paint,
    val todayTempTextPaint: Paint,
    val rainTextPaint: Paint,
    val todayPanelFillPaint: Paint,
) {
    private val barByColor = ConcurrentHashMap<Int, Paint>()
    private val forecastByColor = ConcurrentHashMap<Int, Paint>()
    private val climateOverlayByColor = ConcurrentHashMap<Int, Paint>()
    private val todayForecastByColor = ConcurrentHashMap<Int, Paint>()
    private val pastTripleByColor = ConcurrentHashMap<Int, Paint>()

    fun barForColor(color: Int): Paint =
        barByColor.getOrPut(color) {
            Paint(barPaint).apply { this.color = color }
        }

    fun forecastForColor(color: Int): Paint =
        forecastByColor.getOrPut(color) {
            Paint(forecastBarPaint).apply { this.color = color }
        }

    fun climateOverlayForColor(color: Int): Paint =
        climateOverlayByColor.getOrPut(color) {
            Paint(climateOverlayBarPaint).apply {
                this.color = color
                alpha = DailyBarRenderer.CLIMATE_OVERLAY_ALPHA
            }
        }

    fun todayForecastForColor(color: Int): Paint =
        todayForecastByColor.getOrPut(color) {
            Paint(todayForecastBluePaint).apply { this.color = color }
        }

    /** A past day's "yesterday's forecast" bar, or its centre bar when that is a promoted forecast. */
    fun pastTripleForColor(color: Int): Paint =
        pastTripleByColor.getOrPut(color) {
            Paint(pastTripleBarPaint).apply { this.color = color }
        }
}

/** Thread-safe bounded cache for immutable daily graph paint templates. */
internal object DailyGraphPaintCache {
    private const val CACHE_SIZE = 3
    private const val LABEL_SHADOW_RADIUS_DP = 2.5f
    private const val LABEL_SHADOW_DY_DP = 1f
    private val COLOR_LABEL_GRAY = 0xFFAAAAAA.toInt()
    private val COLOR_TODAY_TEXT = 0xFFFFEACC.toInt()
    private val COLOR_WHITE = 0xFFFFFFFF.toInt()
    private val RAIN_TEXT_SIZE_DP = HeaderConstants.PRECIP_TEXT_BASE_SIZE_DP

    internal data class Key(
        val scaleFactor: Float,
        val dayLabelHeight: Float,
        val tempLabelHeight: Float,
        val density: Float,
        val bitmapScale: Float,
        val barWidths: DailyBarWidths,
    )

    internal data class Entry(
        val key: Key,
        val set: DailyGraphPaintSet,
    )

    private var entries: List<Entry> = emptyList()

    @Synchronized
    internal fun get(layout: DailyGraphLayoutInfo): DailyGraphPaintSet {
        val key =
            Key(
                scaleFactor = layout.scaleFactor,
                dayLabelHeight = layout.dayLabelHeight,
                tempLabelHeight = layout.tempLabelHeight,
                density = layout.density,
                bitmapScale = layout.bitmapScale,
                barWidths = layout.barWidths,
            )
        entries.firstOrNull { it.key == key }?.let { return it.set }

        val labelScale = layout.bitmapScale.coerceIn(0.5f, 1f)
        val barWidth = layout.barWidths.forecastPx
        val tripleBarWidth = layout.barWidths.todayPx
        val todayCenterBarWidth = layout.barWidths.todayCenterPx
        // Past days draw the same triple bar, thinner, so today's column stays the focal one.
        val pastTripleBarWidth = layout.barWidths.pastPx
        val shadowRadius = (LABEL_SHADOW_RADIUS_DP * labelScale).dp(layout.density)
        val shadowDy = (LABEL_SHADOW_DY_DP * labelScale).dp(layout.density)

        val set =
            DailyGraphPaintSet(
                barPaint = createBarPaint(DailyBarRenderer.COLOR_FORECAST, barWidth),
                todayObservedRedPaint =
                    createBarPaint(DailyBarRenderer.COLOR_MERCURY, todayCenterBarWidth),
                todayObservedGhostPaint =
                    createBarPaint(DailyBarRenderer.COLOR_MERCURY, todayCenterBarWidth).apply {
                        alpha = TodayThermostat.GHOST_ALPHA_255
                    },
                todayObservedRedBulbPaint =
                    Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = DailyBarRenderer.COLOR_MERCURY
                        style = Paint.Style.FILL
                    },
                todaySnapshotYellowPaint =
                    createBarPaint(DailyBarRenderer.COLOR_TODAY_HIGHLIGHT, tripleBarWidth),
                todayForecastBluePaint =
                    createBarPaint(DailyBarRenderer.COLOR_FORECAST, tripleBarWidth),
                historyBarPaint =
                    createBarPaint(DailyBarRenderer.COLOR_MERCURY, pastTripleBarWidth),
                // The settled-forecast overlay only exists on past days (future days never compare).
                forecastBarPaint =
                    createBarPaint(DailyBarRenderer.COLOR_FORECAST, pastTripleBarWidth),
                pastTripleBarPaint =
                    createBarPaint(DailyBarRenderer.COLOR_TODAY_HIGHLIGHT, pastTripleBarWidth),
                climateOverlayBarPaint =
                    createBarPaint(
                        DailyBarRenderer.COLOR_FORECAST,
                        barWidth * DailyBarRenderer.CLIMATE_OVERLAY_WIDTH_SCALE,
                    ).apply {
                        alpha = DailyBarRenderer.CLIMATE_OVERLAY_ALPHA
                    },
                gapFallbackBarPaint =
                    createBarPaint(DailyBarRenderer.COLOR_GAP_FALLBACK, barWidth),
                textPaint =
                    createTextPaint(
                        COLOR_LABEL_GRAY,
                        layout.dayLabelHeight / DailyGraphLayoutResolver.DAY_LABEL_SIZE_MULTIPLIER,
                    ),
                todayTextPaint =
                    createTextPaint(
                        COLOR_TODAY_TEXT,
                        layout.dayLabelHeight / DailyGraphLayoutResolver.DAY_LABEL_SIZE_MULTIPLIER,
                        bold = true,
                    ),
                dateSubLabelPaint =
                    createTextPaint(
                        DailyDateSubLabel.COLOR_REGULAR_ARGB,
                        layout.dateSubLabelTextSizePx,
                    ),
                todayDateSubLabelPaint =
                    createTextPaint(
                        (COLOR_TODAY_TEXT and 0x00FFFFFF) or (DailyDateSubLabel.TODAY_ALPHA_255 shl 24),
                        layout.dateSubLabelTextSizePx,
                    ),
                tempTextPaint = createTextPaint(COLOR_WHITE, layout.tempLabelHeight),
                pastTempTextPaint =
                    createTextPaint(
                        DailyBarRenderer.COLOR_OBSERVED_RED,
                        layout.tempLabelHeight * com.weatherwidget.shared.graph.DailyLayoutConstants.PAST_TEMP_LABEL_SCALE,
                    ),
                todayTempTextPaint = createTextPaint(COLOR_TODAY_TEXT, layout.tempLabelHeight),
                rainTextPaint =
                    createTextPaint(
                        DailyBarRenderer.COLOR_FORECAST,
                        (RAIN_TEXT_SIZE_DP * layout.scaleFactor * labelScale).dp(layout.density),
                        shadowRadius = shadowRadius,
                        shadowDy = shadowDy,
                    ),
                todayPanelFillPaint =
                    Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.FILL
                        color = TodayColumnHighlight.PANEL_FILL_ARGB
                    },
            )

        entries = (listOf(Entry(key, set)) + entries).take(CACHE_SIZE)
        return set
    }

    @VisibleForTesting
    @Synchronized
    internal fun clearForTesting() {
        entries = emptyList()
    }

    @VisibleForTesting
    @Synchronized
    internal fun entriesForTesting(): List<Entry> = entries.toList()

    private fun createBarPaint(
        colorInt: Int,
        width: Float,
    ): Paint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = colorInt
            strokeWidth = width
            strokeCap = Paint.Cap.ROUND
        }

    private fun createTextPaint(
        colorInt: Int,
        size: Float,
        bold: Boolean = false,
        shadowRadius: Float = 0f,
        shadowDy: Float = 0f,
    ): Paint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = colorInt
            textSize = size
            textAlign = Paint.Align.CENTER
            if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            if (shadowRadius > 0f) {
                setShadowLayer(shadowRadius, 0f, shadowDy, 0xFF000000.toInt())
            }
        }

}
