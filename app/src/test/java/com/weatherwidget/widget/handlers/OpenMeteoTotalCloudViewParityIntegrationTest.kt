package com.weatherwidget.widget.handlers

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.data.local.HourlyForecastEntity
import com.weatherwidget.data.local.toHourlyForecast
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.util.DailyNoonCloudCover
import com.weatherwidget.test.RobolectricTest
import com.weatherwidget.test.category.LongDuration
import com.weatherwidget.widget.CloudCoverGraphRenderer
import com.weatherwidget.widget.ZoomStage
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

/**
 * Parity between the hourly graph and the daily bar: for one sky, one number.
 *
 * Crosses the Android persistence model, Android view handler, shared cloud-series builder and the
 * real Android bitmap renderer, so a divergence fails at the visible graph boundary.
 *
 * Originally written on 2026-08-27 to pin the LOW layer against a future total-first change. That
 * change arrived the same day, deliberately: preferring low painted a clear sky over a covered one
 * on 12.9% of stored Open-Meteo hours, and the `m`/`h` glyph trails — which did not exist when low
 * was chosen — now carry the "which layer" information low-preference was standing in for. The
 * parity claim is what was always load-bearing here and is unchanged; only the value both sides
 * agree on has moved. See [com.weatherwidget.shared.util.VisibleCloudCover].
 */
@Category(LongDuration::class)
class OpenMeteoTotalCloudViewParityIntegrationTest : RobolectricTest() {

    @Test
    fun `hourly graph and daily bar both report the opacity-weighted max with parity`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val center = LocalDateTime.now().plusDays(1).withHour(12).withMinute(0).withSecond(0).withNano(0)
        val rows = (8..16).map { hour ->
            HourlyForecastEntity(
                dateTime = center.withHour(hour).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(),
                locationLat = 37.417,
                locationLon = -122.089,
                temperature = 70f,
                condition = "Cloudy",
                source = WeatherSource.OPEN_METEO.id,
                precipProbability = 0,
                cloudCover = 100,
                cloudCoverLow = 0,
                cloudCoverMid = 100,
                cloudCoverHigh = 100,
                fetchedAt = System.currentTimeMillis(),
            )
        }

        val graphHours = CloudCoverViewHandler.buildCloudHourDataList(
            hourlyForecasts = rows,
            centerTime = center,
            numColumns = 8,
            displaySource = WeatherSource.OPEN_METEO,
            zoom = ZoomStage.WIDE.window(),
        )

        assertTrue("fixture hours must reach the graph boundary", graphHours.isNotEmpty())
        // max(low=0, mid=100, high=100*0.40) = 100
        assertEquals(
            "hourly graph must report the opacity-weighted max consistently",
            List(graphHours.size) { 100 },
            graphHours.map { it.cloudCover },
        )
        assertEquals(
            "daily bar must report the same value at noon — one sky, one number",
            100,
            DailyNoonCloudCover.resolveMeasuredNoonCloudCoverPercent(
                hourly = rows.map { it.toHourlyForecast() },
                date = center.toLocalDate(),
                displaySourceId = WeatherSource.OPEN_METEO.id,
                zone = ZoneId.systemDefault(),
            ),
        )

        val bitmap = CloudCoverGraphRenderer.renderGraph(
            context = context,
            hours = graphHours,
            widthPx = 800,
            heightPx = 500,
            currentTime = center.minusDays(1),
        )

        assertEquals(800, bitmap.width)
        assertEquals(500, bitmap.height)
    }
}
