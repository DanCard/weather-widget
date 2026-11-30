package com.weatherwidget.widget

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.data.local.AppLogDao
import com.weatherwidget.data.local.ForecastEntity
import com.weatherwidget.data.local.HourlyForecastEntity
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.repository.WeatherRepository
import com.weatherwidget.test.category.MediumDuration
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A setup-screen change to a site whose cache already has today's row: the forced sync paints that
 * cache BEFORE it fetches, and then fetches only what is stale. 2026-09-29 (Pixel 7 Pro): Warsaw →
 * Mountain View with MV's rows 15 min old kept Warsaw's graph under "Getting weather for Mountain
 * View…" for the 60 s a forced refetch of all six sources took.
 *
 * With no row for today there is no early paint. Since 2026-11-21 no location change forces: the
 * cadence fetches what is due at the new site (plans/261121-location-change-honours-fresh-cache.md).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(MediumDuration::class)
class FullSyncPipelineLocationChangeCacheTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private lateinit var weatherRepository: WeatherRepository
    private lateinit var painter: WidgetPaintCoordinator
    private lateinit var hourlyForecastLoader: HourlyForecastLoader
    private lateinit var dataBundleLoader: WidgetDataBundleLoader
    private val appLogDao: AppLogDao = mockk(relaxed = true)

    private val lat = 37.4166
    private val lon = -122.0889

    @Before
    fun setUp() {
        androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            androidx.work.Configuration.Builder()
                .setExecutor(androidx.work.testing.SynchronousExecutor())
                .build(),
        )
        WidgetTargetedSync.run.resetForTesting()
        ActiveLocationResolver.persist(context, lat, lon)
        weatherRepository = mockk(relaxed = true)
        painter = mockk(relaxed = true)
        hourlyForecastLoader = mockk(relaxed = true)
        dataBundleLoader = mockk(relaxed = true)
        coEvery {
            weatherRepository.getWeatherData(any(), any(), any(), any(), any(), any(), any())
        } returns Result.success(listOf(forecastRow()))
        every { hourlyForecastLoader.currentDisplaySourceIds() } returns listOf(WeatherSource.OPEN_METEO.id)
        every { hourlyForecastLoader.hourlySourceIds() } returns listOf(WeatherSource.OPEN_METEO.id)
        coEvery { hourlyForecastLoader.load(any(), any(), any()) } returns emptyList<HourlyForecastEntity>()
        coEvery { dataBundleLoader.fetchForecastSnapshots(any(), any()) } returns emptyMap()
    }

    @After
    fun tearDown() {
        WeatherDatabase.resetInstanceForTesting()
    }

    private fun pipeline() = FullSyncPipeline(
        context = context,
        weatherRepository = weatherRepository,
        widgetStateManager = mockk(relaxed = true),
        appLogDao = appLogDao,
        gpsResampler = mockk(relaxed = true),
        hourlyForecastLoader = hourlyForecastLoader,
        dataBundleLoader = dataBundleLoader,
        painter = painter,
        metarRefresher = mockk<MetarObservationRefresher>(relaxed = true).also {
            coEvery { it.refreshIfDue(any(), any(), any(), any(), any()) } just Runs
        },
    )

    private data class Fetch(val force: Boolean, val context: ForecastFetchContext?)

    private suspend fun runBannerSync(cacheAdopted: Boolean): Fetch {
        coEvery { painter.adoptCachedNewSite(any(), any(), any(), any(), any()) } returns cacheAdopted
        pipeline().run(bannerInput(), device(), stopReason = { 0 })
        val force = slot<Boolean>()
        val fetchContext = mutableListOf<ForecastFetchContext?>()
        coVerify(exactly = 1) {
            weatherRepository.getWeatherData(any(), any(), capture(force), any(), any(), captureNullable(fetchContext), any())
        }
        return Fetch(force.captured, fetchContext.single())
    }

    @Test
    fun `cached new site is painted before the fetch, which then runs unforced`() = runBlocking {
        val fetch = runBannerSync(cacheAdopted = true)

        coVerifyOrder {
            painter.adoptCachedNewSite("Mountain View", any(), any(), any(), any())
            weatherRepository.getWeatherData(any(), any(), any(), any(), any(), any(), any())
        }
        assertFalse("fresh cache must not trigger a forced refetch of every source", fetch.force)
        assertNotNull("unforced fetch must be scoped by the battery/freshness context", fetch.context)
        // The adoption already cleared the banner; the sync's end must not touch it again.
        coVerify(exactly = 0) { painter.finishLocationChangeBanner(any(), any(), any()) }
    }

    @Test
    fun `a replay whose deferral already adopted the cache skips the probe and runs unforced`() = runBlocking {
        // 2026-09-29 22:24:45: the replay re-probed and repainted Kyiv (4.7 s) after the deferral
        // had already drawn it and dropped the banner.
        pipeline().run(bannerInput().copy(locationCacheAdopted = true), device(), stopReason = { 0 })

        coVerify(exactly = 0) { painter.adoptCachedNewSite(any(), any(), any(), any(), any()) }
        val force = slot<Boolean>()
        coVerify { weatherRepository.getWeatherData(any(), any(), capture(force), any(), any(), any(), any()) }
        assertFalse(force.captured)
        coVerify(exactly = 0) { painter.finishLocationChangeBanner(any(), any(), any()) }
    }

    /**
     * 2026-11-21: no location change forces any more (an untargeted force refetches every visible
     * source); the cadence fetches a site with nothing to draw because it has no recent marker there.
     */
    @Test
    fun `new site without today's row fetches unforced, by the cadence`() = runBlocking {
        val fetch = runBannerSync(cacheAdopted = false)

        assertFalse(fetch.force)
        // Forced syncs carry the cadence context too, so sources other than a forced target are
        // judged by the same cadence as a scheduled sync rather than the old rank thresholds.
        assertNotNull(fetch.context)
        coVerify(exactly = 1) { painter.finishLocationChangeBanner("Mountain View", succeeded = true, reason = "forecast_painted") }
    }

    /**
     * 2026-11-28 (Pixel 7 Pro): the forecast was stored 3 s into the location sync, but the banner
     * stayed 67 s — the sync backfilled a new site's observation history (52 s) and recomputed
     * actuals (9 s) before its only paint. The sync now paints first (clearing the banner) and leaves
     * the backfills and recompute to the shared post-sync tail.
     * plans/261128-location-banner-clears-at-forecast-paint.md
     */
    @Test
    fun `banner clears at the first paint and the observation backfill moves to the post-sync tail`() = runBlocking {
        runBannerSync(cacheAdopted = false)

        coVerifyOrder {
            weatherRepository.getWeatherData(any(), any(), any(), any(), any(), any(), any())
            painter.finishLocationChangeBanner("Mountain View", succeeded = true, reason = "forecast_painted")
            painter.updateAllWidgets(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        // Nothing slow runs inline before (or after) the paint.
        coVerify(exactly = 0) { weatherRepository.backfillNwsObservationsIfNeeded(any(), any(), any(), any()) }
        coVerify(exactly = 0) { dataBundleLoader.fetchDailyActuals(any(), any(), any(), any(), recompute = true, lookbackDays = any()) }
        // The shared runner armed the tail through the Android host's unique work.
        val tail = WidgetWorkScheduler.postSyncActualsState(context)
        println("tail state after location sync: $tail")
        assertEquals(com.weatherwidget.shared.util.TargetedForecastSyncRun.TailState.PENDING, tail)
    }

    @Test
    fun `a failed refresh after adopting the cache paints no failure over it`() = runBlocking {
        coEvery {
            weatherRepository.getWeatherData(any(), any(), any(), any(), any(), any(), any())
        } returns Result.failure(java.io.IOException("offline"))

        runBannerSync(cacheAdopted = true)

        coVerify(exactly = 0) { painter.finishLocationChangeBanner(any(), succeeded = false, any()) }
    }

    @Test
    fun `interstitial changes never probe for a banner adoption`() = runBlocking {
        pipeline().run(bannerInput().copy(locationChangeBanner = false), device(), stopReason = { 0 })

        coVerify(exactly = 0) { painter.adoptCachedNewSite(any(), any(), any(), any(), any()) }
        coVerify(exactly = 1) { painter.paintLocationChangeInterstitial("Mountain View", any(), any(), any()) }
        val force = slot<Boolean>()
        coVerify { weatherRepository.getWeatherData(any(), any(), capture(force), any(), any(), any(), any()) }
        assertEquals(false, force.captured)
    }

    private fun forecastRow() = ForecastEntity(
        targetDate = System.currentTimeMillis(),
        dateOfPrediction = System.currentTimeMillis(),
        highTemp = 70f,
        lowTemp = 50f,
        condition = "Clear",
        source = WeatherSource.OPEN_METEO.id,
        locationLat = lat,
        locationLon = lon,
    )

    private fun device() = DeviceContext(
        isCharging = true,
        batteryLevel = 96,
        isScreenInteractive = true,
        lastFullFetchAgeSeconds = 900L,
    )

    private fun bannerInput() = WorkInput(
        uiOnlyRefresh = false,
        forceRefresh = true,
        candidateLocationRefresh = false,
        currentTempOnly = false,
        nonPrimaryCurrentTempOnly = false,
        opportunisticCurrentTemp = false,
        currentTempReason = "unspecified",
        targetSourceId = null,
        userInteraction = false,
        observationBackfillMode = false,
        backfillLat = Double.NaN,
        backfillLon = Double.NaN,
        backfillHours = 0L,
        backfillReason = "",
        locationChangePlace = "Mountain View",
        locationChangeBanner = true,
    )
}
