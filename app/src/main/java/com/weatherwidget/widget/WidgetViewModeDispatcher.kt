package com.weatherwidget.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import com.weatherwidget.data.local.ForecastEntity
import com.weatherwidget.data.local.HourlyForecastEntity
import com.weatherwidget.data.local.ObservationEntity
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.local.log
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.repository.WeatherRepository
import com.weatherwidget.widget.handlers.CloudCoverViewHandler
import com.weatherwidget.widget.handlers.DailyViewHandler
import com.weatherwidget.widget.handlers.ObservationData
import com.weatherwidget.widget.handlers.PrecipViewHandler
import com.weatherwidget.widget.handlers.TemperatureViewHandler
import com.weatherwidget.widget.handlers.WeatherData
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * Dispatches widget rendering to the appropriate view handler based on [effectiveViewMode].
 * Extracted from [WidgetRenderer].
 */
object WidgetViewModeDispatcher {

    data class DispatchParams(
        val context: Context,
        val appWidgetManager: AppWidgetManager,
        val appWidgetId: Int,
        val effectiveViewMode: ViewMode,
        val stateManager: WidgetStateManager,
        val sourceFilteredHourly: List<HourlyForecastEntity>,
        val nowCenteredHourlyForecasts: List<HourlyForecastEntity>,
        val unifiedHourlyForecasts: List<HourlyForecastEntity>,
        val weatherList: List<ForecastEntity>,
        val forecastSnapshots: Map<LocalDate, List<ForecastEntity>>,
        val currentTemps: List<ObservationEntity>,
        val dailyActualsBySource: DailyActualsBySource,
        val actualsProvisional: Boolean = false,
        val centerTime: LocalDateTime,
        val displaySource: WeatherSource,
        /** Today's daily rain % for the displayed source: the header rain %'s fallback in every view. */
        val todayPrecip: Int?,
        val observation: ObservationResolver.ObservedCurrentTemperature?,
        val repository: WeatherRepository?,
        val startupToken: String?,
        val uiOnly: Boolean,
        val partialPush: Boolean,
        val origin: WidgetPushDispatcher.Origin,
        val sourceMissingFromLoad: Boolean,
        val dataWatermarkMs: Long?,
        val paintOwed: Boolean,
        val dailyPaintedForDate: MutableMap<Int, java.time.LocalDate>,
        /** [WidgetRenderer.rainNowKey] of each widget's last DAILY paint. */
        val dailyPaintedRainNow: MutableMap<Int, String> = mutableMapOf(),
    )

    suspend fun dispatch(params: DispatchParams) {
        when (params.effectiveViewMode) {
            ViewMode.TEMPERATURE -> {
                TemperatureViewHandler.updateWidget(
                    context = params.context,
                    appWidgetManager = params.appWidgetManager,
                    appWidgetId = params.appWidgetId,
                    hourlyForecasts = params.sourceFilteredHourly,
                    currentTempHourlyForecasts = params.nowCenteredHourlyForecasts,
                    centerTime = params.centerTime,
                    displaySource = params.displaySource,
                    precipProbability = params.todayPrecip,
                    lastObservedTemp = params.observation?.temperature,
                    observedAt = params.observation?.observedAt,
                    deltaFromYesterday = params.observation?.deltaFromYesterday,
                    repository = params.repository,
                    startupToken = params.startupToken,
                    deferCurrentTempResolution = params.startupToken != null,
                    uiOnly = params.uiOnly,
                    partialPush = params.partialPush,
                    origin = params.origin,
                    sourceMissingFromLoad = params.sourceMissingFromLoad,
                    dataWatermarkMs = params.dataWatermarkMs,
                    paintOwed = params.paintOwed,
                )
            }
            ViewMode.PRECIPITATION -> {
                PrecipViewHandler.updateWidget(
                    context = params.context,
                    appWidgetManager = params.appWidgetManager,
                    appWidgetId = params.appWidgetId,
                    hourlyForecasts = params.sourceFilteredHourly,
                    currentTempHourlyForecasts = params.nowCenteredHourlyForecasts,
                    centerTime = params.centerTime,
                    precipProbability = params.todayPrecip,
                    lastObservedTemp = params.observation?.temperature,
                    observedAt = params.observation?.observedAt,
                    repository = params.repository,
                    startupToken = params.startupToken,
                    uiOnly = params.uiOnly,
                    partialPush = params.partialPush,
                    origin = params.origin,
                    sourceMissingFromLoad = params.sourceMissingFromLoad,
                    dataWatermarkMs = params.dataWatermarkMs,
                    paintOwed = params.paintOwed,
                )
            }
            ViewMode.CLOUD_COVER -> {
                CloudCoverViewHandler.updateWidget(
                    context = params.context,
                    appWidgetManager = params.appWidgetManager,
                    appWidgetId = params.appWidgetId,
                    hourlyForecasts = params.sourceFilteredHourly,
                    currentTempHourlyForecasts = params.nowCenteredHourlyForecasts,
                    centerTime = params.centerTime,
                    displaySource = params.displaySource,
                    precipProbability = params.todayPrecip,
                    lastObservedTemp = params.observation?.temperature,
                    observedAt = params.observation?.observedAt,
                    repository = params.repository,
                    startupToken = params.startupToken,
                    uiOnly = params.uiOnly,
                    partialPush = params.partialPush,
                    origin = params.origin,
                    sourceMissingFromLoad = params.sourceMissingFromLoad,
                    dataWatermarkMs = params.dataWatermarkMs,
                    paintOwed = params.paintOwed,
                )
            }
            ViewMode.DAILY -> {
                val transientPending = params.stateManager.hasTransientMessagePending(
                    params.appWidgetId,
                    WidgetTransientMessagePolicy.NO_HOURLY_MESSAGE_DURATION_MS,
                )
                val now = LocalDateTime.now()
                val today = now.toLocalDate()
                val paintedForDate = params.dailyPaintedForDate[params.appWidgetId]
                // The failure banner's 8 s / 24 s stage repaints are UI-only; without this the
                // daily view swallowed them and the banner never shrank.
                val bannerStagePending = com.weatherwidget.widget.handlers.FailureBannerRepaint.stageChangeMayBePending(
                    bannerSinceMs = params.stateManager
                        .viewWatermark(params.displaySource, com.weatherwidget.data.model.ForecastProduct.DAILY)
                        .let { if (it.show) it.bannerSinceMs else null },
                    nowMs = System.currentTimeMillis(),
                )
                // The rain-now dots expire with time (a radar sample ages out), not with new data.
                val rainNowKey = WidgetRenderer.rainNowKey(
                    DailyViewHandler.rainNowLevel(
                        params.context, params.stateManager, params.appWidgetId, params.weatherList,
                        params.stateManager.getCurrentDisplaySource(params.appWidgetId),
                        now.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli(),
                    ),
                )
                val paintedRainNow = params.dailyPaintedRainNow[params.appWidgetId]
                val rainNowChanged = paintedRainNow != null && paintedRainNow != rainNowKey
                if (WidgetRenderer.shouldSkipDailyUiOnlyRepaint(params.uiOnly, paintedForDate, today, rainNowChanged) &&
                    !transientPending && !bannerStagePending
                ) {
                    WeatherDatabase.getDatabase(params.context).appLogDao().log(
                        com.weatherwidget.widget.WidgetPerfLogger.TAG_WIDGET_PAINT,
                        "widget=${params.appWidgetId} caller=DAILY origin=${params.origin.name} state=skipped_ui_only thread=${Thread.currentThread().name}",
                    )
                    return
                }
                if (params.uiOnly && rainNowChanged && paintedForDate == today) {
                    WeatherDatabase.getDatabase(params.context).appLogDao().log(
                        com.weatherwidget.widget.WidgetPerfLogger.TAG_WIDGET_PAINT,
                        "widget=${params.appWidgetId} caller=DAILY origin=${params.origin.name} state=rain_now_changed " +
                            "painted=$paintedRainNow now=$rainNowKey thread=${Thread.currentThread().name}",
                    )
                }
                if (params.uiOnly && paintedForDate != null && paintedForDate != today) {
                    WeatherDatabase.getDatabase(params.context).appLogDao().log(
                        com.weatherwidget.widget.WidgetPerfLogger.TAG_WIDGET_PAINT,
                        "widget=${params.appWidgetId} caller=DAILY origin=${params.origin.name} state=date_rollover " +
                            "paintedFor=$paintedForDate today=$today thread=${Thread.currentThread().name}",
                    )
                }
                DailyViewHandler.updateWidget(
                    context = params.context,
                    appWidgetManager = params.appWidgetManager,
                    appWidgetId = params.appWidgetId,
                    weatherData = WeatherData(
                        weatherList = params.weatherList,
                        forecastSnapshots = params.forecastSnapshots,
                        hourlyForecasts = params.unifiedHourlyForecasts,
                        currentTemps = params.currentTemps,
                        dailyActualsBySource = params.dailyActualsBySource,
                        actualsProvisional = params.actualsProvisional,
                    ),
                    observationData = ObservationData(
                        lastObservedTemp = params.observation?.temperature,
                        observedAt = params.observation?.observedAt,
                        deltaFromYesterday = params.observation?.deltaFromYesterday,
                        currentTempHourlyForecasts = params.nowCenteredHourlyForecasts,
                    ),
                    now = now,
                    startupToken = params.startupToken,
                    stateManagerNullable = params.stateManager,
                    repository = params.repository,
                    partialPush = params.partialPush,
                    origin = params.origin,
                )
                params.dailyPaintedForDate[params.appWidgetId] = today
                params.dailyPaintedRainNow[params.appWidgetId] = rainNowKey
            }
        }
    }
}
