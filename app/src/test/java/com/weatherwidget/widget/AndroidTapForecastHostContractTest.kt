package com.weatherwidget.widget

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.weatherwidget.data.local.HourlyForecastEntity
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.repository.WeatherRepository
import com.weatherwidget.shared.contract.TapForecastRefreshHostContract
import com.weatherwidget.shared.util.UserRefreshRunner
import com.weatherwidget.test.category.MediumDuration
import com.weatherwidget.testutil.TestDatabase
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import org.junit.After
import org.junit.Before
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Android half of [TapForecastRefreshHostContract]: the real [AndroidTapForecastRefresher] host with the
 * worker's [FullSyncPipeline], real WorkManager (the retry) and a Room app log; the repository's network
 * fetch is the fake. Desktop half: `DesktopTapForecastHostContractTest`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(MediumDuration::class)
class AndroidTapForecastHostContractTest : TapForecastRefreshHostContract() {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: WeatherDatabase
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            androidx.work.Configuration.Builder().setExecutor { _ -> }.setTaskExecutor(SynchronousExecutor()).build(),
        )
        WeatherDatabase.setIsTesting(false)
        db = TestDatabase.create()
        ActiveLocationResolver.persist(context, LAT, LON)
        WidgetTargetedSync.run.resetForTesting()
        WidgetBackfillDeferral.policy.resetForTesting()
    }

    @After
    fun tearDown() {
        scope.coroutineContext[Job]!!.cancel()
        WidgetTargetedSync.run.resetForTesting()
        WidgetBackfillDeferral.policy.resetForTesting()
        db.close()
        WeatherDatabase.resetInstanceForTesting()
    }

    override fun open(): Fixture {
        val fetched = CopyOnWriteArrayList<String>()
        var failNext = false
        val repository = mockk<WeatherRepository>(relaxed = true)
        coEvery { repository.getWeatherData(any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            val force = arg<Boolean>(2)
            val target = arg<String?>(4)
            if (force && target != null) fetched += target
            if (failNext) {
                failNext = false
                Result.failure(java.io.IOException("timeout"))
            } else {
                Result.success(
                    listOf(
                        com.weatherwidget.data.local.ForecastEntity(
                            targetDate = System.currentTimeMillis(),
                            dateOfPrediction = System.currentTimeMillis(),
                            highTemp = 70f,
                            lowTemp = 50f,
                            condition = "Clear",
                            source = target ?: SOURCE,
                            locationLat = LAT,
                            locationLon = LON,
                        ),
                    ),
                )
            }
        }
        val stateManager = mockk<WidgetStateManager>(relaxed = true)
        every { stateManager.getVisibleSourcesOrder() } returns listOf(WeatherSource.NWS)
        val hourly = mockk<HourlyForecastLoader>(relaxed = true)
        every { hourly.currentDisplaySourceIds() } returns listOf(SOURCE)
        every { hourly.hourlySourceIds() } returns listOf(SOURCE)
        coEvery { hourly.load(any(), any(), any(), any()) } returns emptyList<HourlyForecastEntity>()
        val bundle = mockk<WidgetDataBundleLoader>(relaxed = true)
        coEvery { bundle.fetchForecastSnapshots(any(), any()) } returns emptyMap()

        val refresher = AndroidTapForecastRefresher(
            context = context,
            weatherRepository = repository,
            widgetStateManager = stateManager,
            appLogDao = db.appLogDao(),
            gpsResampler = mockk(relaxed = true),
            metarObservationSource = mockk(relaxed = true),
            userRefreshRunner = UserRefreshRunner(scope) { tag, message, level -> println("runner $tag $level $message") },
            scope = scope,
        ).apply {
            pipelineForTesting = FullSyncPipeline(
                context, repository, stateManager, db.appLogDao(), mockk(relaxed = true),
                hourly, bundle, mockk(relaxed = true), mockk(relaxed = true),
            )
        }
        return object : Fixture(refresher.host()) {
            override fun fetchedSources(): List<String> = fetched.toList().also { println("fetched=$it") }

            override fun failNextFetch() {
                failNext = true
            }

            override suspend fun logRows() = db.appLogDao().getRecentLogs(200).map { "${it.tag}|${it.message}" }
        }
    }
}
