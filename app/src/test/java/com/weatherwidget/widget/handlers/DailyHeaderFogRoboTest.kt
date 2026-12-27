package com.weatherwidget.widget.handlers

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.data.local.HourlyForecastEntity
import com.weatherwidget.data.local.toHourlyForecast
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.fog.ActiveFogLift
import com.weatherwidget.test.category.LongDuration
import com.weatherwidget.util.SunPositionUtils
import com.weatherwidget.widget.WidgetStateManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Integration test for the Android daily header pipeline (`ActiveFogLift` -> `DailyHeaderResolver`
 * -> `HeaderContent` + `HeaderFit`) with upcoming dense fog (`Fog 8a`) stopping at 8 AM
 * (plans/261216-upcoming-dense-fog-header-tag.md).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(LongDuration::class)
class DailyHeaderFogRoboTest {
    private lateinit var context: Context
    private lateinit var stateManager: WidgetStateManager
    private val appWidgetId = 4243
    private val lat = 37.417
    private val lon = -122.089

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        stateManager = WidgetStateManager(context)
        stateManager.clearWidgetState(appWidgetId)
    }

    private fun epochMs(t: LocalDateTime) = t.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private fun nwsRow(day: LocalDateTime, h: Int, visMi: Float, cond: String) = HourlyForecastEntity(
        dateTime = epochMs(day.withHour(h).withMinute(0).withSecond(0).withNano(0)),
        locationLat = lat,
        locationLon = lon,
        temperature = 40f,
        condition = cond,
        source = WeatherSource.NWS.id,
        precipProbability = 0,
        visibilityMi = visMi,
        fetchedAt = System.currentTimeMillis(),
    )

    @Test
    fun dailyHeaderShowsFog8aBefore8amAndClearsAt8am() {
        val zone = ZoneId.systemDefault()
        val at616 = LocalDateTime.of(2026, 12, 16, 6, 16)
        val rows = listOf(
            nwsRow(at616, 6, 0.49f, "Partly Sunny"),
            nwsRow(at616, 7, 0.72f, "Patchy Fog"),
            nwsRow(at616, 8, 0.24f, "Partly Sunny"),
            nwsRow(at616, 9, 0.50f, "Partly Sunny"),
            nwsRow(at616, 10, 2.01f, "Partly Sunny"),
        )
        val sharedRows = rows.map(HourlyForecastEntity::toHourlyForecast)

        fun resolveAt(now: LocalDateTime): DailyHeaderResolver.HeaderResolution {
            val fog = ActiveFogLift.resolve(
                observations = emptyList(),
                hourly = sharedRows,
                displaySourceId = WeatherSource.NWS.id,
                nowMs = epochMs(now),
                zone = zone,
            )
            return DailyHeaderResolver.resolveState(
                context = context,
                displaySource = WeatherSource.NWS,
                now = now,
                lat = lat,
                lon = lon,
                weatherByDate = emptyMap(),
                hourlyForecasts = rows,
                currentTempHourlyForecasts = rows,
                lastObservedTemp = 37.3f,
                observedAt = epochMs(now),
                dimensions = WidgetDimensions(cols = 5, rows = 2, widthDp = 400, heightDp = 180, isIconWidth = false),
                stateManager = stateManager,
                appWidgetId = appWidgetId,
                numColumns = 5,
                numRows = 2,
                useGraph = true,
                sunInfo = SunPositionUtils.getSunInfoOrUnknown(now, lat, lon),
                deltaFromYesterday = -10.8f,
                dateOffset = 0,
                skipYesterday = false,
                rainNow = null,
                activeFogLift = fog,
            )
        }

        val expected = "Fog " + ActiveFogLift.formatCompactTime(epochMs(at616.withHour(8).withMinute(0)), zone = zone)
        val before = resolveAt(at616)
        assertEquals(expected, before.state.fogLiftText)
        assertTrue("400dp daily header should fit upcoming fog tag", before.state.fit.showFogLift)

        val at800 = resolveAt(at616.withHour(8).withMinute(0))
        assertNull(at800.state.fogLiftText)
    }

    @Test
    fun dailyHeaderShowsLowStratusFogLift1pForOpenMeteoAndNullForClearNws() {
        val zone = ZoneId.of("America/Los_Angeles")
        val day = LocalDateTime.of(2026, 12, 17, 10, 5)
        fun at(h: Int, m: Int = 0) = day.withHour(h).withMinute(m).atZone(zone).toInstant().toEpochMilli()

        val obs = listOf(
            com.weatherwidget.data.model.ObservationReading(
                stationId = "KNUQ", stationName = "KNUQ", timestamp = at(9, 35), temperature = 50f,
                condition = "Overcast", locationLat = lat, locationLon = lon, distanceKm = 3.8f,
                api = WeatherSource.NWS.id, isMetar = true,
                rawMetar = "KNUQ 171735Z AUTO 00000KT 8SM OVC005 10/08 A3029 RMK AO2",
            ),
            com.weatherwidget.data.model.ObservationReading(
                stationId = "KPAO", stationName = "KPAO", timestamp = at(9, 47), temperature = 48.2f,
                condition = "Mist", locationLat = lat, locationLon = lon, distanceKm = 6.1f,
                api = WeatherSource.NWS.id, isMetar = true,
                rawMetar = "KPAO 171747Z 00000KT 5SM BR BKN008 09/08 A3030",
            ),
            com.weatherwidget.data.model.ObservationReading(
                stationId = "KNUQ", stationName = "KNUQ", timestamp = at(9, 55), temperature = 50f,
                condition = "Overcast", locationLat = lat, locationLon = lon, distanceKm = 3.8f,
                api = WeatherSource.NWS.id, isMetar = true,
                rawMetar = "KNUQ 171755Z AUTO 00000KT 7SM OVC004 10/08 A3029 RMK AO2",
            ),
        )
        fun row(source: WeatherSource, h: Int, cond: String, cloud: Int, cloudLow: Int? = null) = HourlyForecastEntity(
            dateTime = at(h),
            locationLat = lat,
            locationLon = lon,
            temperature = 52f,
            condition = cond,
            source = source.id,
            precipProbability = 0,
            cloudCover = cloud,
            cloudCoverLow = cloudLow,
            visibilityMi = 8f,
            fetchedAt = at(9, 26),
        )

        val omRows = listOf(
            row(WeatherSource.OPEN_METEO, 10, "Partly Cloudy", 60, 60),
            row(WeatherSource.OPEN_METEO, 11, "Partly Cloudy", 77, 77),
            row(WeatherSource.OPEN_METEO, 12, "Partly Cloudy", 60, 60),
            row(WeatherSource.OPEN_METEO, 13, "Clear", 16, 16),
        )
        val omLift = ActiveFogLift.resolve(
            observations = obs,
            hourly = omRows.map(HourlyForecastEntity::toHourlyForecast),
            displaySourceId = WeatherSource.OPEN_METEO.id,
            nowMs = at(10, 5),
            zone = zone,
        )
        val omHeader = DailyHeaderResolver.resolveState(
            context = context,
            displaySource = WeatherSource.OPEN_METEO,
            now = day,
            lat = lat,
            lon = lon,
            weatherByDate = emptyMap(),
            hourlyForecasts = omRows,
            currentTempHourlyForecasts = omRows,
            lastObservedTemp = 49.3f,
            observedAt = at(10, 0),
            dimensions = WidgetDimensions(cols = 5, rows = 2, widthDp = 400, heightDp = 180, isIconWidth = false),
            stateManager = stateManager,
            appWidgetId = appWidgetId,
            numColumns = 5,
            numRows = 2,
            useGraph = true,
            sunInfo = SunPositionUtils.getSunInfoOrUnknown(day, lat, lon),
            deltaFromYesterday = -2.0f,
            dateOffset = 0,
            skipYesterday = false,
            rainNow = null,
            activeFogLift = omLift,
        )
        val expected = "Fog lift " + ActiveFogLift.formatCompactTime(at(13, 0), zone = ZoneId.systemDefault())
        assertEquals(expected, omHeader.state.fogLiftText)
        assertTrue("400dp daily header should fit low-stratus fog lift tag", omHeader.state.fit.showFogLift)

        // NWS says Sunny (15% cloud) at 10 AM -> without TAF returns null, with cached KSJC TAF shows "Fog lift 12p".
        val nwsRows = listOf(
            row(WeatherSource.NWS, 10, "Sunny", 15),
            row(WeatherSource.NWS, 11, "Sunny", 22),
            row(WeatherSource.NWS, 12, "Sunny", 19),
        )
        val nwsLiftNoTaf = ActiveFogLift.resolve(
            observations = obs,
            hourly = nwsRows.map(HourlyForecastEntity::toHourlyForecast),
            displaySourceId = WeatherSource.NWS.id,
            nowMs = at(10, 5),
            zone = zone,
        )
        assertNull(nwsLiftNoTaf)

        val ksjcTaf = com.weatherwidget.shared.fog.TafSnapshot(
            latitude = lat,
            longitude = lon,
            fetchedAtMs = at(10, 0),
            reports = listOf(
                com.weatherwidget.shared.fog.TafReport(
                    icaoId = "KSJC",
                    latitude = 37.35938,
                    longitude = -121.92444,
                    issuedAtMs = at(9, 50),
                    validFromMs = at(10, 0),
                    validToMs = at(10, 0) + 86_400_000L,
                    periods = listOf(
                        com.weatherwidget.shared.fog.TafPeriod(at(10, 0), at(12, 0), null, 10f, null, 600),
                        com.weatherwidget.shared.fog.TafPeriod(at(12, 0), at(22, 0), "FM", 10f, null, null),
                    ),
                ),
            ),
        )
        val nwsTafLift = ActiveFogLift.resolve(
            observations = obs,
            hourly = nwsRows.map(HourlyForecastEntity::toHourlyForecast),
            displaySourceId = WeatherSource.NWS.id,
            nowMs = at(10, 5),
            zone = zone,
            tafSnapshot = ksjcTaf,
        )
        val nwsHeader = DailyHeaderResolver.resolveState(
            context = context,
            displaySource = WeatherSource.NWS,
            now = day,
            lat = lat,
            lon = lon,
            weatherByDate = emptyMap(),
            hourlyForecasts = nwsRows,
            currentTempHourlyForecasts = nwsRows,
            lastObservedTemp = 50.0f,
            observedAt = at(9, 55),
            dimensions = WidgetDimensions(cols = 5, rows = 2, widthDp = 400, heightDp = 180, isIconWidth = false),
            stateManager = stateManager,
            appWidgetId = appWidgetId,
            numColumns = 5,
            numRows = 2,
            useGraph = true,
            sunInfo = SunPositionUtils.getSunInfoOrUnknown(day, lat, lon),
            deltaFromYesterday = 1.6f,
            dateOffset = 0,
            skipYesterday = false,
            rainNow = null,
            activeFogLift = nwsTafLift,
        )
        val expectedNws = "Fog lift " + ActiveFogLift.formatCompactTime(at(12, 0), zone = ZoneId.systemDefault())
        assertEquals(expectedNws, nwsHeader.state.fogLiftText)
        assertTrue("400dp daily header should fit NWS TAF fog lift tag", nwsHeader.state.fit.showFogLift)
    }

    @Test
    fun androidRoomObservedOvercastUpgradesDailyMostlySunnyHeaderIconToCloudy() = kotlinx.coroutines.runBlocking {
        val zone = ZoneId.systemDefault()
        val now = LocalDateTime.of(2026, 12, 27, 10, 40)
        fun at(h: Int, m: Int = 0) = now.withHour(h).withMinute(m).atZone(zone).toInstant().toEpochMilli()

        val db = com.weatherwidget.data.local.WeatherDatabase.getDatabase(context)
        db.observationDao().insertAll(
            listOf(
                com.weatherwidget.data.local.ObservationEntity(
                    stationId = "KNUQ",
                    stationName = "Moffett Field",
                    timestamp = at(10, 15),
                    temperature = 48.2f,
                    condition = "Fog",
                    locationLat = lat,
                    locationLon = lon,
                    distanceKm = 3.8f,
                    stationType = com.weatherwidget.data.model.StationType.OFFICIAL,
                    fetchedAt = at(10, 20),
                    api = WeatherSource.NWS.id,
                    cloudCoverLow = 100,
                    isMetar = true,
                    rawMetar = "METAR KNUQ 271815Z AUTO 02004KT 1/2SM FG OVC003 09/09 A3028 RMK AO2",
                    cloudBaseLowMeters = 91,
                ),
            ),
        )
        val nwsRows = listOf(
            HourlyForecastEntity(
                dateTime = at(11),
                locationLat = lat,
                locationLon = lon,
                temperature = 52f,
                condition = "Patchy Fog",
                source = WeatherSource.NWS.id,
                cloudCover = 40,
                precipProbability = 0,
                fetchedAt = at(9, 10),
            ),
            HourlyForecastEntity(
                dateTime = at(12),
                locationLat = lat,
                locationLon = lon,
                temperature = 57f,
                condition = "Mostly Sunny",
                source = WeatherSource.NWS.id,
                cloudCover = 44,
                precipProbability = 0,
                fetchedAt = at(9, 10),
            ),
        )

        val headerFog = com.weatherwidget.widget.AndroidActiveFogLift.resolveHeaderState(
            context = context,
            lat = lat,
            lon = lon,
            displaySource = WeatherSource.NWS,
            hourly = nwsRows.map(HourlyForecastEntity::toHourlyForecast),
            nowMs = at(10, 40),
            zone = zone,
        )
        assertEquals(100, headerFog.observedCloudCover)

        val resolution = DailyHeaderResolver.resolveState(
            context = context,
            displaySource = WeatherSource.NWS,
            now = now,
            lat = lat,
            lon = lon,
            weatherByDate = emptyMap(),
            hourlyForecasts = nwsRows,
            currentTempHourlyForecasts = nwsRows,
            lastObservedTemp = 48.2f,
            observedAt = at(10, 15),
            dimensions = WidgetDimensions(cols = 5, rows = 2, widthDp = 400, heightDp = 180, isIconWidth = false),
            stateManager = stateManager,
            appWidgetId = appWidgetId,
            numColumns = 5,
            numRows = 2,
            useGraph = true,
            sunInfo = SunPositionUtils.getSunInfoOrUnknown(now, lat, lon),
            deltaFromYesterday = -8.6f,
            dateOffset = 0,
            skipYesterday = false,
            rainNow = null,
            activeFogLift = headerFog.lift,
            observedDenseFog = headerFog.observedDenseActive,
            observedCloudCover = headerFog.observedCloudCover,
        )
        assertEquals(com.weatherwidget.R.drawable.ic_weather_cloudy, resolution.state.iconRes)
    }
}
