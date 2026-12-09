package com.weatherwidget.widget.handlers

import android.app.Application
import android.graphics.RectF
import android.widget.RemoteViews
import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.R
import com.weatherwidget.data.local.ForecastEntity
import com.weatherwidget.data.local.HourlyForecastEntity
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.util.HeaderFit
import com.weatherwidget.test.RobolectricTest
import com.weatherwidget.test.category.LongDuration
import com.weatherwidget.util.SunInfo
import com.weatherwidget.util.SunPhase
import com.weatherwidget.widget.DailyForecastGraphRenderer
import com.weatherwidget.widget.DailyForecastHeaderRenderer
import com.weatherwidget.widget.DailyGraphLayoutResolver
import com.weatherwidget.widget.WidgetStateManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Integration test for Android Daily header date stability on Fold-4 dimensions (662 dp):
 * exercises [DailyHeaderResolver.resolveState] -> [HeaderFit.dateLeft] ->
 * [DailyForecastHeaderRenderer.resolveHeaderDateBounds] across home API (NWS, 3 buttons),
 * non-home API (Google, 4 buttons with HOME), and non-home API with rain % (no "from yest"),
 * verifying the painted date does not jump horizontally when clicking API sources.
 */
@Category(LongDuration::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DailyHeaderDateStabilityRoboTest : RobolectricTest() {

    private val context: Application get() = ApplicationProvider.getApplicationContext()
    private val appWidgetId = 392
    private val zoneId = ZoneId.systemDefault()
    private val now = LocalDateTime.of(2026, 12, 8, 23, 41)
    private val today = now.toLocalDate()

    @Before
    fun setUp() {
        val stateManager = WidgetStateManager(context)
        stateManager.clearWidgetState(appWidgetId)
        stateManager.setVisibleSourcesOrder(listOf(WeatherSource.NWS, WeatherSource.GOOGLE_WEATHER, WeatherSource.OPEN_METEO))
    }

    private fun resolvePaintedDateBounds(
        source: WeatherSource,
        precipProbability: Int,
    ): Pair<DailyHeaderResolver.HeaderResolution, RectF> {
        val stateManager = WidgetStateManager(context)
        stateManager.setCurrentDisplaySource(appWidgetId, source)

        val dimensions = WidgetDimensions(
            widthDp = 662,
            heightDp = 465,
            cols = 10,
            rows = 5,
            isIconWidth = false,
            deviceOrientation = 2,
            hostOrientation = 2,
            orientationSource = "test",
            homePackageName = "com.sec.android.app.launcher",
            homeScreenOrientation = 2,
        )
        val hourStart = now.withMinute(0)
        val hourly = (-2..6).map { h ->
            HourlyForecastEntity(
                dateTime = hourStart.plusHours(h.toLong()).atZone(zoneId).toInstant().toEpochMilli(),
                temperature = 46f,
                condition = if (precipProbability > 0) "Rain" else "Clear",
                precipProbability = precipProbability,
                cloudCover = 20,
                source = source.id,
                fetchedAt = System.currentTimeMillis(),
                locationLat = 37.422,
                locationLon = -122.084,
            )
        }
        val todayMs = today.atStartOfDay(zoneId).toInstant().toEpochMilli()
        val todayForecast = ForecastEntity(
            targetDate = todayMs,
            dateOfPrediction = todayMs,
            highTemp = 58f,
            lowTemp = 42f,
            condition = "Clear",
            precipProbability = precipProbability,
            source = source.id,
            fetchedAt = System.currentTimeMillis(),
            locationLat = 37.422,
            locationLon = -122.084,
        )
        val resolution = DailyHeaderResolver.resolveAndBind(
            context = context,
            views = RemoteViews(context.packageName, R.layout.widget_weather),
            displaySource = source,
            now = now,
            lat = 37.422,
            lon = -122.084,
            weatherByDate = mapOf(today to todayForecast),
            hourlyForecasts = hourly,
            currentTempHourlyForecasts = hourly,
            lastObservedTemp = 45.9f,
            observedAt = now.atZone(zoneId).toInstant().toEpochMilli(),
            dimensions = dimensions,
            stateManager = stateManager,
            appWidgetId = appWidgetId,
            numColumns = dimensions.cols,
            numRows = dimensions.rows,
            useGraph = true,
            sunInfo = com.weatherwidget.util.SunPositionUtils.getSunInfoOrUnknown(now, 37.422, -122.084),
            deltaFromYesterday = 4.2f,
            dateOffset = 0,
            skipYesterday = false,
            rainNow = null,
        )
        val state = resolution.state
        val fit = state.fit
        val measured = state.measured
        val buttonsSpan = HeaderFit.buttonsSpan(measured, fit)
        val density = context.resources.displayMetrics.density
        val bitmapWidthPx = (dimensions.widthDp * density).toInt()
        val bitmapHeightPx = (dimensions.heightDp * density).toInt()
        val headerRenderData = DailyForecastGraphRenderer.HeaderRenderData(
            iconRes = state.iconRes,
            currentTempText = state.formattedTemp.takeIf { fit.showTemp },
            deltaText = state.deltaText,
            deltaLabelText = state.deltaLabelText,
            precipText = state.precipText,
            precipTextSizeDp = state.precipTextSizeDp ?: HeaderConstants.PRECIP_TEXT_BASE_SIZE_DP,
            dateText = com.weatherwidget.shared.util.HeaderFormatter.formatHeaderDate(today),
            apiSourceText = state.apiSourceText,
            apiTextSizeDp = state.apiTextSizeDp,
            settingsIconRes = R.drawable.ic_settings_gear,
            showIcon = fit.showIcon,
            showDelta = state.deltaVisible && fit.showDelta,
            showPrecip = state.isPrecipVisible && resolution.precipPlacement.showHeaderPrecip,
            headerScale = state.headerScale,
            centerIconsWidthDp = buttonsSpan?.let { (l, r) -> (r - l) / density } ?: 0f,
            centerIconsLeftFraction = buttonsSpan?.let { it.first / measured.width } ?: 0.5f,
            dateLeftFraction = HeaderFit.dateLeft(measured, fit)?.let { it / measured.width },
        )
        val sampleDays = (0 until dimensions.cols).map { i ->
            DailyForecastGraphRenderer.DayData(
                date = today.plusDays(i.toLong() - 1),
                label = "D$i",
                isToday = i == 1,
                solidLineHigh = 58f,
                solidLineLow = 42f,
            )
        }
        val layoutInfo = DailyGraphLayoutResolver.resolve(
            days = sampleDays,
            widthPx = bitmapWidthPx,
            heightPx = bitmapHeightPx,
            columns = dimensions.cols,
            bitmapScale = 1f,
            density = density,
            useCelsius = false,
        )
        val bounds = DailyForecastHeaderRenderer.resolveHeaderDateBounds(
            header = headerRenderData,
            widthPx = bitmapWidthPx,
            layout = layoutInfo,
        )
        assertNotNull("Expected painted date bounds for source=${source.id} precip=$precipProbability", bounds)
        return resolution to bounds!!
    }

    @Test
    fun `Fold-4 daily header date stays pinned across home API, non-home API, and rain percent`() {
        val (nwsRes, nwsBounds) = resolvePaintedDateBounds(WeatherSource.NWS, precipProbability = 0)
        val (googleRes, googleBounds) = resolvePaintedDateBounds(WeatherSource.GOOGLE_WEATHER, precipProbability = 0)
        val (googleRainRes, googleRainBounds) = resolvePaintedDateBounds(WeatherSource.GOOGLE_WEATHER, precipProbability = 40)

        assertFalse("NWS (home API) has no HOME button", nwsRes.state.fit.homeShown)
        assertTrue("Google (non-home API) shows HOME button", googleRes.state.fit.homeShown)
        assertTrue("Google + 40% shows rain %", googleRainRes.state.fit.showRain)

        println("Fold-4 daily date bounds: nws=$nwsBounds google=$googleBounds googleRain=$googleRainBounds")
        assertEquals("Date left must not jump when HOME button appears", nwsBounds.left, googleBounds.left, 0.5f)
        assertEquals("Date right must not jump when HOME button appears", nwsBounds.right, googleBounds.right, 0.5f)
        assertEquals("Date left must not jump when rain % replaces caption", nwsBounds.left, googleRainBounds.left, 0.5f)
        assertEquals("Date right must not jump when rain % replaces caption", nwsBounds.right, googleRainBounds.right, 0.5f)

        val googleButtonsLeft = HeaderFit.buttonsSpan(googleRes.state.measured, googleRes.state.fit)!!.first
        assertTrue(
            "Date (${googleBounds.right}) clears Google's HOME button ($googleButtonsLeft)",
            googleBounds.right <= googleButtonsLeft,
        )
    }
}
