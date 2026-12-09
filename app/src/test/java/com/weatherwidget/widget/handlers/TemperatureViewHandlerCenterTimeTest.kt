package com.weatherwidget.widget.handlers

import android.appwidget.AppWidgetManager
import android.os.Bundle
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.R
import com.weatherwidget.data.local.HourlyForecastEntity
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.widget.WidgetStateManager
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.slot
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale
import com.weatherwidget.test.category.LongDuration
import org.junit.experimental.categories.Category



@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(LongDuration::class)
class TemperatureViewHandlerCenterTimeTest {

    @Test
    fun `updateWidget uses now for header temp while keeping centerTime day label`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val widgetId = 777
        val stateManager = WidgetStateManager(context)
        stateManager.clearWidgetState(widgetId)
        stateManager.setVisibleSourcesOrder(listOf(WeatherSource.NWS, WeatherSource.OPEN_METEO, WeatherSource.WEATHER_API))

        val appWidgetManager = mockk<AppWidgetManager>()
        val options =
            Bundle().apply {
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 400)
                putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 400)
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 90)
                putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 90)
            }
        every { appWidgetManager.getAppWidgetOptions(widgetId) } returns options
        val viewsSlot = slot<android.widget.RemoteViews>()
        every { appWidgetManager.updateAppWidget(widgetId, capture(viewsSlot)) } just runs

        val now = LocalDateTime.now()
        val nowHour = now.truncatedTo(java.time.temporal.ChronoUnit.HOURS)
        val nextHour = nowHour.plusHours(1)
        val centerTime = now.plusDays(2).withHour(8).withMinute(20)
        // Graph-window hourly data: centered on the scrolled day (52°/58°).
        // Must NOT influence the header temp display.
        val graphWindowHourly = listOf(
            hourly(centerTime.truncatedTo(java.time.temporal.ChronoUnit.HOURS), 52f),
            hourly(centerTime.truncatedTo(java.time.temporal.ChronoUnit.HOURS).plusHours(1), 58f),
        )
        // NOW-centered hourly data: what the header temp resolver should use (66°).
        val nowCenteredHourly = listOf(
            hourly(nowHour.minusHours(1), 66f),
            hourly(nowHour, 66f),
            hourly(nextHour, 66f),
            hourly(nextHour.plusHours(1), 66f),
            hourly(nextHour.plusHours(2), 66f),
            hourly(nextHour.plusHours(3), 66f),
            hourly(nextHour.plusHours(4), 66f),
            hourly(nextHour.plusHours(5), 66f),
        )

        TemperatureViewHandler.updateWidget(
            context = context,
            appWidgetManager = appWidgetManager,
            appWidgetId = widgetId,
            hourlyForecasts = graphWindowHourly,
            currentTempHourlyForecasts = nowCenteredHourly,
            centerTime = centerTime,
            displaySource = com.weatherwidget.data.model.WeatherSource.NWS,
            precipProbability = 0,
        )

        val root = FrameLayout(context)
        val applied = viewsSlot.captured.apply(context, root as ViewGroup)
        val currentTempText = applied.findViewById<TextView>(R.id.current_temp).text.toString()
        val sourceText = applied.findViewById<TextView>(R.id.api_source).text.toString()
        val dateView = applied.findViewById<TextView>(R.id.header_date_center)

        assertEquals("66.0°", currentTempText)
        assertEquals("NWS", sourceText)
        assertEquals(android.view.View.VISIBLE, dateView.visibility)
        assertEquals(
            com.weatherwidget.shared.util.HeaderFormatter.formatHeaderDate(centerTime.toLocalDate()),
            dateView.text.toString(),
        )
    }

    private fun hourly(dateTime: LocalDateTime, temp: Float): HourlyForecastEntity {
        return HourlyForecastEntity(
            dateTime = dateTime.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(),
            locationLat = 37.42,
            locationLon = -122.08,
            temperature = temp,
            condition = "Clear",
            source = WeatherSource.NWS.id,
            precipProbability = 0,
            fetchedAt = System.currentTimeMillis(),
        )
    }
}
