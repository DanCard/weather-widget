package com.weatherwidget.widget.handlers

import android.graphics.Color
import com.weatherwidget.data.local.HourlyForecastEntity
import com.weatherwidget.data.local.toHourlyForecast
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.util.HeaderContent
import com.weatherwidget.util.WeatherIconMapper
import com.weatherwidget.widget.CurrentTemperatureResolution

internal object TemperatureHeaderStateBuilder {
    private const val DELTA_COLOR_HEX = "#FF6B35"

    fun buildHeaderState(
        currentTempResolution: CurrentTemperatureResolution,
        deltaFromYesterday: Float?,
        centerTime: java.time.LocalDateTime,
        now: java.time.LocalDateTime,
        displaySource: WeatherSource,
        dimensions: WidgetDimensions,
        hourlyForecasts: List<HourlyForecastEntity>,
        currentTempHourlyForecasts: List<HourlyForecastEntity>,
        lat: Double,
        lon: Double,
        precipProbability: Int?,
        useCelsius: Boolean,
        /** Rain falling now ([com.weatherwidget.widget.AndroidRainNow]): the icon becomes blue dots. */
        rainNow: com.weatherwidget.shared.observations.RainNow.Now?,
        rainLookaheadHours: Int = com.weatherwidget.shared.settings.DisplaySettings.HEADER_RAIN_LOOKAHEAD.default,
        allApiSourceLabels: List<String> = emptyList(),
        /** For the [HeaderContent.LOG_TAG] line only. */
        appWidgetId: Int? = null,
        /** Active dense-fog lift ([com.weatherwidget.widget.AndroidActiveFogLift]). */
        activeFogLift: com.weatherwidget.shared.fog.ActiveFogLift.Lift? = null,
        /** Live observed dense fog (`<= ¼ SM FG`) for dense-fog header icon override. */
        observedDenseFog: Boolean = false,
        /** Live blended observed cloud cover (0–100 %) for sky-icon cloudiness floor. */
        observedCloudCover: Int? = null,
        /** Localized lift prefix for the active fog lift tag (`R.string.header_fog_word`). */
        fogWord: String? = null,
        /** Localized upcoming-start prefix (`R.string.source_compare_col_fog`). */
        fogStartWord: String? = null,
    ): Pair<TemperatureWidgetState.HeaderState, Int?> {
        // Icon, temp, rain % and delta: the shared header rule (desktop draws the same content).
        val content = HeaderContent.build(
            view = HeaderContent.View.TEMPERATURE,
            hourly = hourlyForecasts.map(HourlyForecastEntity::toHourlyForecast),
            iconHourly = currentTempHourlyForecasts.ifEmpty { hourlyForecasts }.map(HourlyForecastEntity::toHourlyForecast),
            displaySourceId = displaySource.id,
            dailyFallback = null,
            fallbackDailyPrecip = precipProbability,
            currentTemp = currentTempResolution.displayTemp,
            isStaleEstimate = currentTempResolution.isStaleEstimate,
            numColumns = dimensions.cols,
            deltaFromYesterday = deltaFromYesterday,
            now = now,
            centerTime = centerTime,
            lat = lat,
            lon = lon,
            useCelsius = useCelsius,
            widthDp = dimensions.widthDp,
            rainNow = rainNow,
            rainLookaheadHours = rainLookaheadHours,
            // From now, not the panned hour: the daily view's value (HeaderContent.nowRowsWindowMs).
            precipHourly = currentTempHourlyForecasts.map(HourlyForecastEntity::toHourlyForecast),
            activeFogLift = activeFogLift,
            fogWord = fogWord,
            fogStartWord = fogStartWord,
            observedDenseFog = observedDenseFog,
            observedCloudCover = observedCloudCover,
        )
        // Same line as the daily header and desktop's, so every view's header is checkable from logcat.
        android.util.Log.d(
            HeaderContent.LOG_TAG,
            "widget=$appWidgetId " + HeaderContent.logLine(displaySource.id, HeaderContent.View.TEMPERATURE, content),
        )
        val shownPrecip = content.precipProbability

        val headerState = TemperatureWidgetState.HeaderState(
            sourceIndicator = content.sourceLabel,
            iconRes = content.iconName?.let(WeatherIconMapper::fromIconName) ?: 0,
            isRainingNow = content.isRainingNow,
            currentTemp = content.tempText,
            currentTempSizeDp = HeaderConstants.CURRENT_TEMP_TEXT_SIZE_DP,
            deltaText = content.deltaText,
            deltaColor = Color.parseColor(DELTA_COLOR_HEX),
            precipProbability = content.precipText,
            precipTextSizeDp = content.precipFontScale?.let { HeaderConstants.PRECIP_TEXT_BASE_SIZE_DP * it } ?: 0f,
            isPrecipVisible = shownPrecip != null,
            isCurrentTempVisible = content.tempText != null,
            isDeltaVisible = content.deltaText != null,
            isStaleEstimate = currentTempResolution.isStaleEstimate,
            allApiSourceLabels = allApiSourceLabels,
            dateText = content.dateText,
            fogLiftText = content.fogLiftText,
        )
        return headerState to content.computedPrecipProbability
    }
}
