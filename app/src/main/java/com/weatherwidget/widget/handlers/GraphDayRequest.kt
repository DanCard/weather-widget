package com.weatherwidget.widget.handlers

import com.weatherwidget.data.local.ForecastEntity
import com.weatherwidget.data.local.HourlyForecastEntity
import com.weatherwidget.data.local.ObservationEntity
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.widget.DailyActualMap
import com.weatherwidget.widget.WidgetStateManager
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.MonthDay

/**
 * Request parameter object encapsulating all inputs needed to compute daily graph days
 * across past, today, and future horizons.
 */
data class GraphDayRequest(
    val now: LocalDateTime,
    val centerDate: LocalDate,
    val today: LocalDate,
    val weatherByDate: Map<LocalDate, ForecastEntity>,
    val forecastSnapshots: Map<LocalDate, List<ForecastEntity>>,
    val numColumns: Int,
    val displaySource: WeatherSource,
    val skipYesterday: Boolean,
    val skipHistory: Boolean,
    val hourlyForecasts: List<HourlyForecastEntity>,
    val stateManager: WidgetStateManager? = null,
    val appWidgetId: Int = 0,
    val todayPrecipProbability: Int? = null,
    val dailyActuals: DailyActualMap = emptyMap(),
    val climateNormals: Map<MonthDay, Pair<Float, Float>> = emptyMap(),
    val currentTemps: List<ObservationEntity> = emptyList(),
    val currentTemp: Float? = null,
    val observedAt: Long? = null,
    val allowTodayRainChanceLabel: Boolean = false,
    /** Clock for the peak-hour label ("1pm" / "13:00"); Android callers pass the device setting. */
    val use24HourClock: Boolean = com.weatherwidget.shared.util.DailyRainLabels.localeUses24HourClock(),
    val rainSummaryProvider: (List<HourlyForecastEntity>, LocalDate, String?, LocalDateTime) -> String? = DailyViewLogic::entityRainSummary,
    val todayLabel: String,
    val centerLat: Double? = null,
    val centerLon: Double? = null,
    /** Settings → "Show forecast from 24 h ago on future days" (shared DailyColumnBuilder.showFuturePriorBar). */
    val showFuturePriorBar: Boolean = stateManager?.showFuturePriorForecast() == true,
    /** Settings → Header rain lookahead: today's icon reads the header's rain % over it (DailyColumnBuilder). */
    val rainLookaheadHours: Int = stateManager?.getHeaderRainLookaheadHours()
        ?: com.weatherwidget.shared.settings.DisplaySettings.HEADER_RAIN_LOOKAHEAD.default,
    /** Settings → Daily cloud-cover measurement hour (0..23, default 12 / noon). */
    val cloudCoverHour: Int = stateManager?.getCloudCoverHour()
        ?: com.weatherwidget.shared.settings.DisplaySettings.DEFAULT_CLOUD_COVER_HOUR,
    /** What radar saw per date (shared RadarRain.dayNightByDate), as desktop's daily model. */
    val radarByDate: Map<LocalDate, com.weatherwidget.shared.radar.RadarRain.DayNight> = emptyMap(),
    /** Extra history days prepended on the left when zoomed out in full-screen daily mode. */
    val extraHistoryDays: Int = 0,
    /** Recent site observations (including raw METARs) for live clear-station fog damping on Today. */
    val recentObservations: List<ObservationEntity> = emptyList(),
)
