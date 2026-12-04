package com.weatherwidget.desktop

import com.weatherwidget.data.local.desktop.CurrentTempStatusLog
import com.weatherwidget.data.local.desktop.DesktopWeatherDao
import com.weatherwidget.data.local.desktop.DesktopWeatherDatabase
import com.weatherwidget.data.model.RawFetch
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.observations.ActualsProviderResolver
import com.weatherwidget.test.category.MediumDuration
import com.weatherwidget.widget.ViewMode
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.nio.file.Path

/**
 * End-to-end desktop integration test over real SQLite, [DesktopWeatherRepository],
 * [CurrentConditionsRun], and [DesktopStatusBannerController]
 * (`plans/261204-desktop-failure-banner-and-refresh-fixes.md`).
 *
 * Reproduces the 2026-12-04 incident: Open-Meteo's forecast fetch times out while Open-Meteo
 * borrows NWS for actuals, then the observation loop polls NWS. The NWS poll must record `ok=true`
 * for NWS only — never for Open-Meteo — so Open-Meteo's failure status, streak, and Daily-view
 * timeout banner survive.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Category(MediumDuration::class)
class DesktopBorrowedActualsStatusIntegrationTest {
    private lateinit var tempDbPath: Path
    private lateinit var database: DesktopWeatherDatabase
    private lateinit var dao: DesktopWeatherDao

    // Unique US coordinates inside NWS coverage so DesktopCurrentConditionsMemory.PROCESS never collides.
    private val lat = 37.519
    private val lon = -122.173

    @Before
    fun setUp() {
        tempDbPath = Files.createTempFile("borrowed-actuals-status", ".db")
        database = DesktopWeatherDatabase(tempDbPath).apply { initialize() }
        dao = DesktopWeatherDao(database)
    }

    @After
    fun tearDown() {
        ActualsProviderResolver.resetPreferenceSource()
        database.getConnection().close()
        Files.deleteIfExists(tempDbPath)
    }

    @Test
    fun `borrowed NWS observation refresh does not clear Open-Meteo forecast failure or Daily banner`() = runTest {
        val now = System.currentTimeMillis()
        val meteo = WeatherSource.OPEN_METEO
        val nws = WeatherSource.NWS

        ActualsProviderResolver.installPreferenceSource { source ->
            if (source == meteo) nws else null
        }

        val service = mockk<WeatherApiClient>(relaxed = true)
        coEvery { service.fetchForecast() } throws SocketTimeoutException("Request timeout has expired")
        coEvery { service.fetchFeedObservations(nws, recentOnly = true) } returns RawFetch(
            providerCurrentTemp = 50.0f,
            providerCurrentCondition = "Cloudy",
            providerCurrentObservedAt = now - 60_000L,
        )

        val repo = DesktopWeatherRepository(
            weatherService = service,
            weatherDao = dao,
            latitude = lat,
            longitude = lon,
            weatherSource = meteo.id,
            currentTimeMillis = { now },
        )

        // Two consecutive forecast timeouts for Open-Meteo.
        repeat(2) {
            val thrown = runCatching { repo.refresh(now = now, reason = "source_retry") }.exceptionOrNull()
            assertTrue("expected timeout exception", thrown is SocketTimeoutException)
        }
        assertEquals(2, dao.getCurrentTempFailureStreak(meteo.id))

        // Observation poll runs while Open-Meteo is displayed and borrows NWS.
        repo.refreshObservations(visibleSources = listOf(meteo, nws), reason = "charging_loop")

        val nwsStatus = dao.getLatestCurrentTempStatus(nws.id)
        val meteoStatus = dao.getLatestCurrentTempStatus(meteo.id)
        println("after obs refresh: nws=$nwsStatus meteo=$meteoStatus streak=${dao.getCurrentTempFailureStreak(meteo.id)}")

        assertNotNull("NWS feed itself was fetched and should record ok=true", nwsStatus)
        assertTrue(nwsStatus!!.ok)
        assertNotNull("Open-Meteo status must remain present", meteoStatus)
        assertFalse("Borrowed NWS obs poll must never overwrite Open-Meteo with ok=true", meteoStatus!!.ok)
        assertEquals("Open-Meteo failure streak must stay intact", 2, dao.getCurrentTempFailureStreak(meteo.id))

        // Daily view banner must still show TIMEOUT for Open-Meteo.
        val dailyConfig = DesktopConfig(
            lat = lat,
            lon = lon,
            label = "Mountain View",
            viewMode = ViewMode.DAILY,
            settings = DesktopSettings(
                weatherSource = meteo.id,
                visibleSources = listOf(meteo.id, nws.id),
                actualsProviders = mapOf(meteo.id to nws.id),
            ),
        )
        var latestState = DesktopStatusBannerState()
        val controller = DesktopStatusBannerController(
            scope = this,
            weatherDao = dao,
            config = { dailyConfig },
            onStateChanged = { latestState = it },
            nowMs = { now + 5_000L },
        )
        controller.updateStatus()
        runCurrent()

        assertNotNull("Daily view must show Open-Meteo timeout banner", latestState.error)
        assertEquals("TIMEOUT", latestState.pill?.errorCode)
        assertEquals(CurrentTempStatusLog.TAG, CurrentTempStatusLog.TAG)
        controller.cancel()
    }
}
