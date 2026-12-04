package com.weatherwidget.shared.rainmap

/**
 * Shared visual constants (ARGB colors and dp geometry) for the rain map viewer on Android Canvas
 * and desktop Compose Canvas so both platforms look identical.
 */
object RainMapStyle {
    data class LineStyle(val argb: Int, val widthDp: Float)

    const val BACKGROUND_ARGB: Int = 0xFF0F172A.toInt()
    const val SURFACE_ARGB: Int = 0xFF1E293B.toInt()
    const val MAP_LAND_ARGB: Int = 0xFF1E293B.toInt()

    const val COAST_ARGB: Int = 0xFFCBD5E1.toInt()
    const val COAST_WIDTH_DP: Float = 1.2f
    const val COUNTRY_ARGB: Int = 0xFF94A3B8.toInt()
    const val COUNTRY_WIDTH_DP: Float = 1.0f
    const val STATE_ARGB: Int = 0x8094A3B8.toInt()
    const val STATE_WIDTH_DP: Float = 0.7f

    const val PIN_OUTER_ARGB: Int = 0xFFFFFFFF.toInt()
    const val PIN_OUTER_RADIUS_DP: Float = 7f
    const val PIN_INNER_ARGB: Int = 0xFFEF4444.toInt()
    const val PIN_INNER_RADIUS_DP: Float = 5f

    const val BUTTON_ACTIVE_ARGB: Int = 0xFF2563EB.toInt()
    const val BUTTON_IDLE_ARGB: Int = 0xFF334155.toInt()

    const val ACCENT_ARGB: Int = 0xFF38BDF8.toInt()
    const val MUTED_TEXT_ARGB: Int = 0xFF94A3B8.toInt()
    const val ERROR_TEXT_ARGB: Int = 0xFFF59E0B.toInt()
    const val LEGEND_TEXT_ARGB: Int = 0xFF0F172A.toInt()

    fun lineStyle(kind: BaseMap.Kind): LineStyle = when (kind) {
        BaseMap.Kind.COAST, BaseMap.Kind.LAKE -> LineStyle(COAST_ARGB, COAST_WIDTH_DP)
        BaseMap.Kind.COUNTRY -> LineStyle(COUNTRY_ARGB, COUNTRY_WIDTH_DP)
        BaseMap.Kind.STATE -> LineStyle(STATE_ARGB, STATE_WIDTH_DP)
    }
}
