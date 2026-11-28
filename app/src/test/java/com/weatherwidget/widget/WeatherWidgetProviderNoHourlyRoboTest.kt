package com.weatherwidget.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import com.weatherwidget.data.local.ForecastEntity
import com.weatherwidget.data.local.HourlyForecastEntity
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.R
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.test.category.LongDuration
import com.weatherwidget.testutil.TestDatabase
import com.weatherwidget.ui.ForecastComparisonActivity
import com.weatherwidget.widget.handlers.NoHourlyDayClickCoordinator
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(LongDuration::class)
class WeatherWidgetProviderNoHourlyRoboTest {

    private lateinit var context: Context
    private lateinit var db: WeatherDatabase
    private lateinit var stateManager: WidgetStateManager
    private lateinit var receiver: WidgetActionReceiver
    private lateinit var mockWorkManager: WorkManager
    private val widgetId by lazy { com.weatherwidget.test.BoundTestWidget.create() }
    private val lat = 37.42
    private val lon = -122.08
    private var source = WeatherSource.NWS

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = TestDatabase.create()
        WeatherDatabase.setDatabaseForTesting(db)

        stateManager = WidgetStateManager(context)
        stateManager.clearWidgetState(widgetId)
        stateManager.clearTransientMessage(widgetId)

        mockWorkManager = mockk(relaxed = true)
        mockkStatic(WorkManager::class)
        every { WorkManager.getInstance(any()) } returns mockWorkManager

        receiver = WidgetActionReceiver().also {
            it.repository = mockk(relaxed = true)
        }
    }

    @After
    fun tearDown() {
        db.close()
        // Also clears the process-wide isTesting flag setDatabaseForTesting turned on.
        WeatherDatabase.setIsTesting(false)
        unmockkAll()
    }

    private fun googleRowsFor(day: LocalDate) = runBlocking {
        db.hourlyForecastDao().insertAll(
            (0..23).map { h -> // every hour, as a fetch stores: coverage counts the hours the tap opens
                HourlyForecastEntity(
                    dateTime = day.atTime(h, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(),
                    locationLat = lat,
                    locationLon = lon,
                    temperature = 70f,
                    condition = "Sunny",
                    source = WeatherSource.GOOGLE_WEATHER.id,
                    fetchedAt = System.currentTimeMillis(),
                )
            },
        )
    }

    @Test
    fun `NWS tap on a day past its fresh data says where it ends, with no fetch`() = runTest {
        receiver.scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val targetDay = LocalDate.now().plusDays(7)
        seedMissingHourlyScenario(targetDay) // NWS, fresh, data ends today+6 17:00

        receiver.onReceive(context, dayClickIntent(targetDay))
        advanceUntilIdle()

        val message = stateManager.getActiveTransientMessage(widgetId)
        assertTrue("$message", message!!.startsWith("No hourly forecast for"))
        assertTrue(message.contains(NoHourlyDayClickCoordinator.formatDayLabel(targetDay.toString())))
        assertTrue(message.contains("data ends"))
        // An hourly graph with nothing to draw is not opened: the banner says so over the daily view.
        assertEquals("stays on the daily view", ViewMode.DAILY, stateManager.getViewMode(widgetId))
        assertTrue(onDemandRequests().isEmpty())
    }

    @Test
    fun `Google tap past its stored hours fetches that source alone, and its hours clear the banner`() = runTest {
        receiver.scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val targetDay = LocalDate.now().plusDays(5)
        seedGoogleRoutine(targetDay)

        receiver.onReceive(context, dayClickIntent(targetDay))
        advanceUntilIdle()

        val message = stateManager.getActiveTransientMessage(widgetId)
        assertTrue("$message", message!!.contains("Fetching hourly forecast for"))
        assertEquals(ViewMode.TEMPERATURE, stateManager.getViewMode(widgetId))
        val (name, request) = onDemandRequests().single()
        assertEquals(HourlyOnDemandWorker.uniqueName(widgetId), name)
        assertEquals(targetDay.toString(), HourlyOnDemandWorker.dateOf(request))
        assertEquals(WeatherSource.GOOGLE_WEATHER.id, HourlyOnDemandWorker.sourceOf(request))
        assertTrue(HourlyOnDemandWorker.hoursOf(request) > 72)
        assertEquals("a tap does not settle", 0L, HourlyOnDemandWorker.settleMsOf(request))

        googleRowsFor(targetDay)
        WidgetDayClickCoordinator.completeOnDemand(context, widgetId, targetDay.toString(), lat, lon)

        assertNull("the graph has its data; the banner goes", stateManager.getActiveTransientMessage(widgetId))
    }

    @Test
    fun `a fetch that brings nothing says where the data ends, then expires`() = runTest {
        receiver.scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val targetDay = LocalDate.now().plusDays(5)
        seedGoogleRoutine(targetDay)
        receiver.onReceive(context, dayClickIntent(targetDay))
        advanceUntilIdle()

        WidgetDayClickCoordinator.completeOnDemand(context, widgetId, targetDay.toString(), lat, lon)

        val message = stateManager.getActiveTransientMessage(widgetId)
        assertTrue("$message", message!!.startsWith("No hourly forecast for"))
        assertTrue(message.contains(NoHourlyDayClickCoordinator.formatDayLabel(targetDay.toString())))
        val afterExpiry =
            System.currentTimeMillis() +
                WidgetTransientMessagePolicy.NO_HOURLY_MESSAGE_DURATION_MS +
                WidgetTransientMessagePolicy.CLEAR_BUFFER_MS +
                1
        assertNull(stateManager.getActiveTransientMessage(widgetId, nowMs = afterExpiry))
    }

    @Test
    fun `the end-of-data result leaves a durable per-widget clear`() = runTest {
        receiver.scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val targetDay = LocalDate.now().plusDays(5)
        seedGoogleRoutine(targetDay)
        receiver.onReceive(context, dayClickIntent(targetDay))
        advanceUntilIdle()
        val delayedClear = mutableListOf<OneTimeWorkRequest>()
        every {
            mockWorkManager.enqueueUniqueWork(
                eq(WidgetWorkScheduler.delayedUiWorkName(widgetId)),
                any<ExistingWorkPolicy>(),
                capture(delayedClear),
            )
        } returns mockk()

        WidgetDayClickCoordinator.completeOnDemand(context, widgetId, targetDay.toString(), lat, lon)

        assertEquals(
            WidgetTransientMessagePolicy.NO_HOURLY_MESSAGE_DURATION_MS +
                WidgetTransientMessagePolicy.CLEAR_BUFFER_MS,
            delayedClear.last().workSpec.initialDelay,
        )
    }

    /** Google as stored by a routine fetch: every hour from now to now + 72 h. */
    private fun seedGoogleRoutine(targetDay: LocalDate) {
        source = WeatherSource.GOOGLE_WEATHER
        stateManager.setVisibleSourcesOrder(listOf(WeatherSource.GOOGLE_WEATHER, WeatherSource.NWS))
        seedMissingHourlyScenario(targetDay, withFarHourlyRow = false)
        assertEquals("precondition", WeatherSource.GOOGLE_WEATHER, stateManager.getCurrentDisplaySource(widgetId))
        val nowMs = System.currentTimeMillis()
        val hourMs = 3_600_000L
        val currentHour = nowMs - nowMs % hourMs
        runBlocking {
            db.hourlyForecastDao().insertAll(
                (0 until 72).map { h ->
                    HourlyForecastEntity(
                        dateTime = currentHour + h * hourMs,
                        locationLat = lat,
                        locationLon = lon,
                        temperature = 60f + h % 12,
                        condition = "Clear",
                        source = source.id,
                        fetchedAt = nowMs,
                    )
                },
            )
        }
    }

    private fun onDemandRequests(): List<Pair<String, OneTimeWorkRequest>> {
        val names = mutableListOf<String>()
        val requests = mutableListOf<OneTimeWorkRequest>()
        verify(atLeast = 0) {
            mockWorkManager.enqueueUniqueWork(capture(names), any<ExistingWorkPolicy>(), capture(requests))
        }
        return names.zip(requests).filter { it.first.startsWith("hourly_on_demand_") }
    }

    @Test
    fun `Google day partly past its stored 72 h opens the hourly view under the fetching banner`() = runTest {
        receiver.scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        // The routine 72 h ends in this day's morning: it has hours, but not through its end.
        val targetDay = LocalDate.now().plusDays(3)
        seedGoogleRoutine(targetDay)

        receiver.onReceive(context, dayClickIntent(targetDay))
        advanceUntilIdle()

        val message = stateManager.getActiveTransientMessage(widgetId)
        assertTrue("$message", message!!.contains("Fetching hourly forecast for"))
        assertEquals(ViewMode.TEMPERATURE, stateManager.getViewMode(widgetId))
        val (_, request) = onDemandRequests().single()
        assertEquals(targetDay.toString(), HourlyOnDemandWorker.dateOf(request))
        assertEquals(WeatherSource.GOOGLE_WEATHER.id, HourlyOnDemandWorker.sourceOf(request))
    }

    @Test
    fun `Google day inside its stored 72 h opens the hourly view with no fetch and no banner`() = runTest {
        receiver.scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val targetDay = LocalDate.now().plusDays(1)
        seedGoogleRoutine(targetDay)

        receiver.onReceive(context, dayClickIntent(targetDay))
        advanceUntilIdle()

        assertNull(stateManager.getActiveTransientMessage(widgetId))
        assertTrue(onDemandRequests().isEmpty())
        assertEquals(ViewMode.TEMPERATURE, stateManager.getViewMode(widgetId))
    }

    /** [withFarHourlyRow]: one row at today+6 17:00, the "data ends" point of the NWS cases. */
    /** The hourly view resting on [day]'s noon, as ‹ › leaves it. */
    private fun restHourlyOn(day: LocalDate) {
        stateManager.setViewMode(widgetId, ViewMode.TEMPERATURE)
        stateManager.setHourlyOffset(
            widgetId,
            java.time.Duration.between(LocalDateTime.now(), day.atTime(12, 0)).toHours().toInt(),
        )
    }

    @Test
    fun `panning onto a Google day past its stored hours fetches it after the settle`() = runTest {
        val targetDay = LocalDate.now().plusDays(5)
        seedGoogleRoutine(targetDay)
        restHourlyOn(targetDay)

        WidgetDayClickCoordinator.afterHourlyNavigate(context, widgetId)

        val message = stateManager.getActiveTransientMessage(widgetId)
        assertTrue("$message", message!!.contains("Fetching hourly forecast for"))
        val (name, request) = onDemandRequests().single()
        assertEquals(HourlyOnDemandWorker.uniqueName(widgetId), name)
        assertEquals(com.weatherwidget.data.remote.HourlyOnDemand.PAN_SETTLE_MS, HourlyOnDemandWorker.settleMsOf(request))
        assertEquals(targetDay.toString(), HourlyOnDemandWorker.dateOf(request))
        assertEquals(WeatherSource.GOOGLE_WEATHER.id, HourlyOnDemandWorker.sourceOf(request))
    }

    @Test
    fun `a window centred on a covered day but reaching into an uncovered one fetches that one`() = runTest {
        // The Pixel case: Wed 3 PM .. Thu 7 AM centred on covered Wednesday left Thursday blank.
        val coveredDay = LocalDate.now().plusDays(2) // the routine 72 h runs past its 23:00
        val nextDay = coveredDay.plusDays(1)
        seedGoogleRoutine(nextDay)
        stateManager.setViewMode(widgetId, ViewMode.TEMPERATURE)
        stateManager.setHourlyOffset(
            widgetId,
            java.time.Duration.between(LocalDateTime.now(), coveredDay.atTime(22, 0)).toHours().toInt(),
        )

        WidgetDayClickCoordinator.afterHourlyNavigate(context, widgetId)

        val message = stateManager.getActiveTransientMessage(widgetId)
        assertTrue("$message", message!!.contains(NoHourlyDayClickCoordinator.formatDayLabel(nextDay.toString())))
        assertEquals(nextDay.toString(), HourlyOnDemandWorker.dateOf(onDemandRequests().single().second))
    }

    @Test
    fun `panning onto a covered day does nothing`() = runTest {
        val targetDay = LocalDate.now().plusDays(1)
        seedGoogleRoutine(targetDay)
        restHourlyOn(targetDay)

        WidgetDayClickCoordinator.afterHourlyNavigate(context, widgetId)

        assertNull(stateManager.getActiveTransientMessage(widgetId))
        assertTrue(onDemandRequests().isEmpty())
    }

    @Test
    fun `panning onto an NWS day past its data says where it ends, without fetching`() = runTest {
        val targetDay = LocalDate.now().plusDays(7)
        seedMissingHourlyScenario(targetDay) // NWS, data ends today+6 17:00
        restHourlyOn(targetDay)

        WidgetDayClickCoordinator.afterHourlyNavigate(context, widgetId)

        val message = stateManager.getActiveTransientMessage(widgetId)
        assertTrue("$message", message!!.startsWith("No hourly forecast for"))
        assertTrue("$message", message.contains("data ends"))
        assertTrue(onDemandRequests().isEmpty())
    }

    @Test
    fun `an older day's fetch result never replaces a newer day's banner`() = runTest {
        receiver.scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val olderDay = LocalDate.now().plusDays(4)
        val newerDay = LocalDate.now().plusDays(5)
        seedGoogleRoutine(newerDay)
        restHourlyOn(newerDay)
        WidgetDayClickCoordinator.afterHourlyNavigate(context, widgetId)
        val banner = stateManager.getActiveTransientMessage(widgetId)

        WidgetDayClickCoordinator.completeOnDemand(context, widgetId, olderDay.toString(), lat, lon)

        assertEquals(banner, stateManager.getActiveTransientMessage(widgetId))
    }

    private fun onDemandPolicies(): List<ExistingWorkPolicy> {
        val names = mutableListOf<String>()
        val policies = mutableListOf<ExistingWorkPolicy>()
        verify(atLeast = 0) {
            mockWorkManager.enqueueUniqueWork(capture(names), capture(policies), any<OneTimeWorkRequest>())
        }
        return names.zip(policies).filter { it.first.startsWith("hourly_on_demand_") }.map { it.second }
    }

    @Test
    fun `a paint's gap-fill fetches the uncovered day's source alone, quietly, not a full sync`() = runTest {
        val targetDay = LocalDate.now().plusDays(5)
        seedGoogleRoutine(targetDay)
        restHourlyOn(targetDay)

        WidgetDayClickCoordinator.fillHourlyGaps(context, widgetId, "temp_gaps")

        assertNull("a paint raises no banner", stateManager.getActiveTransientMessage(widgetId))
        val (name, request) = onDemandRequests().single()
        assertEquals(HourlyOnDemandWorker.uniqueName(widgetId), name)
        assertEquals(targetDay.toString(), HourlyOnDemandWorker.dateOf(request))
        assertEquals(WeatherSource.GOOGLE_WEATHER.id, HourlyOnDemandWorker.sourceOf(request))
        assertEquals(false, HourlyOnDemandWorker.announceOf(request))
        assertEquals("never replaces a tap's or pan's fetch", ExistingWorkPolicy.KEEP, onDemandPolicies().single())
        verify(exactly = 0) { mockWorkManager.enqueueUniqueWork(match { !it.startsWith("hourly_on_demand_") }, any<ExistingWorkPolicy>(), any<OneTimeWorkRequest>()) }
    }

    @Test
    fun `a second paint inside the cooldown does not fetch again`() = runTest {
        val targetDay = LocalDate.now().plusDays(5)
        seedGoogleRoutine(targetDay)
        restHourlyOn(targetDay)

        WidgetDayClickCoordinator.fillHourlyGaps(context, widgetId, "temp_gaps")
        WidgetDayClickCoordinator.fillHourlyGaps(context, widgetId, "precip_gaps")

        assertEquals(1, onDemandRequests().size)
    }

    @Test
    fun `a paint's gap past a source's data neither fetches nor raises a banner`() = runTest {
        val targetDay = LocalDate.now().plusDays(7)
        seedMissingHourlyScenario(targetDay) // NWS, fresh, data ends today+6 17:00
        restHourlyOn(targetDay)

        WidgetDayClickCoordinator.fillHourlyGaps(context, widgetId, "cloud_gaps")

        assertNull(stateManager.getActiveTransientMessage(widgetId))
        assertTrue(onDemandRequests().isEmpty())
    }

    @Test
    fun `a quiet fetch's result shows no banner when its hours did not arrive`() = runTest {
        val targetDay = LocalDate.now().plusDays(5)
        seedGoogleRoutine(targetDay)

        WidgetDayClickCoordinator.completeOnDemand(context, widgetId, targetDay.toString(), lat, lon, announce = false)

        assertNull(stateManager.getActiveTransientMessage(widgetId))
    }

    private fun seedMissingHourlyScenario(targetDay: LocalDate, withFarHourlyRow: Boolean = true) {
        stateManager.setViewMode(widgetId, ViewMode.DAILY)
        stateManager.setCurrentDisplaySource(widgetId, source)

        runBlocking {
            db.forecastDao().insertAll(
                listOf(
                    ForecastEntity(
                        targetDate = targetDay.toEpochDay() * 24 * 60 * 60 * 1000L,
                        dateOfPrediction = LocalDate.now().toEpochDay() * 24 * 60 * 60 * 1000L,
                        locationLat = lat,
                        locationLon = lon,
                        highTemp = 78f,
                        lowTemp = 55f,
                        condition = "Sunny",
                        source = source.id,
                        precipProbability = 0,
                        fetchedAt = System.currentTimeMillis(),
                    ),
                ),
            )

            if (!withFarHourlyRow) return@runBlocking
            val lastHourlyTime = LocalDateTime.now().plusDays(6).withHour(17).withMinute(0)
            val lastHourlyEpochMs = lastHourlyTime.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            db.hourlyForecastDao().insertAll(
                listOf(
                    HourlyForecastEntity(
                        dateTime = lastHourlyEpochMs,
                        locationLat = lat,
                        locationLon = lon,
                        temperature = 65.0f,
                        condition = "Partly Cloudy",
                        source = source.id,
                        fetchedAt = System.currentTimeMillis(),
                    ),
                ),
            )
        }
    }

    private fun dayClickIntent(targetDay: LocalDate): Intent =
        Intent(context, WidgetActionReceiver::class.java).apply {
            action = WidgetActions.ACTION_DAY_CLICK
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
            putExtra("date", targetDay.toString())
            putExtra("isHistory", false)
            putExtra("showHistory", false)
            putExtra("index", 8)
            putExtra(WidgetActions.EXTRA_TARGET_VIEW, ViewMode.TEMPERATURE.name)
            putExtra(WidgetActions.EXTRA_HOURLY_OFFSET, 0)
            putExtra(ForecastComparisonActivity.EXTRA_LAT, lat)
            putExtra(ForecastComparisonActivity.EXTRA_LON, lon)
            putExtra(ForecastComparisonActivity.EXTRA_SOURCE, source.displayName)
        }

    // --- A source's banner shows only under that source (plans/261128-source-banners-follow-displayed-source.md).
    // Emulator 2026-11-28: "Silur refreshed" stayed over NWS after a switch; desktop: WeatherAPI's
    // "No hourly forecast for Tue" stayed over NWS.

    private fun bannerVisibility(): Int {
        val views = mockk<android.widget.RemoteViews>(relaxed = true)
        val visibility = slot<Int>()
        every { views.setViewVisibility(R.id.widget_message_banner, capture(visibility)) } returns Unit
        com.weatherwidget.widget.handlers.DailyViewHandler.bindTransientMessage(views, stateManager, widgetId, callerTag = "TEST")
        return visibility.captured
    }

    @Test
    fun `switching source hides the old source's no-hourly banner, and switching back shows it`() = runTest {
        receiver.scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val targetDay = LocalDate.now().plusDays(7)
        seedMissingHourlyScenario(targetDay) // NWS: "No hourly forecast for …"
        stateManager.setVisibleSourcesOrder(listOf(WeatherSource.NWS, WeatherSource.GOOGLE_WEATHER))
        assertEquals("precondition", WeatherSource.NWS, stateManager.getCurrentDisplaySource(widgetId))
        receiver.onReceive(context, dayClickIntent(targetDay))
        advanceUntilIdle()
        val message = stateManager.getActiveTransientMessage(widgetId)
        assertTrue("$message", message!!.startsWith("No hourly forecast for"))
        assertEquals(WeatherSource.NWS.id, stateManager.getTransientMessageOwner(widgetId))
        assertEquals(android.view.View.VISIBLE, bannerVisibility())

        stateManager.setCurrentDisplaySource(widgetId, WeatherSource.GOOGLE_WEATHER)
        println("after switch to Google: shown=${stateManager.getShownTransientMessage(widgetId)} raw=$message")

        assertNull("NWS's banner must not sit over Google", stateManager.getShownTransientMessage(widgetId))
        assertEquals(android.view.View.GONE, bannerVisibility())

        stateManager.setCurrentDisplaySource(widgetId, WeatherSource.NWS)
        assertEquals("still NWS's news within its lifetime", message, stateManager.getShownTransientMessage(widgetId))
    }

    @Test
    fun `a fetch finishing after a switch drops its result and its Fetching banner`() = runTest {
        receiver.scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val targetDay = LocalDate.now().plusDays(5)
        seedGoogleRoutine(targetDay)
        receiver.onReceive(context, dayClickIntent(targetDay))
        advanceUntilIdle()
        assertTrue(stateManager.getActiveTransientMessage(widgetId)!!.contains("Fetching hourly forecast for"))

        stateManager.setCurrentDisplaySource(widgetId, WeatherSource.NWS)
        // Google's fetch brought nothing: on the old code this raised "No hourly forecast…" over NWS.
        WidgetDayClickCoordinator.completeOnDemand(
            context, widgetId, targetDay.toString(), lat, lon, sourceId = WeatherSource.GOOGLE_WEATHER.id,
        )

        assertNull(stateManager.getActiveTransientMessage(widgetId))
        stateManager.setCurrentDisplaySource(widgetId, WeatherSource.GOOGLE_WEATHER)
        assertNull("switching back shows no stale Fetching…", stateManager.getShownTransientMessage(widgetId))
    }

    @Test
    fun `a source-neutral banner survives a switch`() {
        stateManager.setVisibleSourcesOrder(listOf(WeatherSource.NWS, WeatherSource.GOOGLE_WEATHER))
        stateManager.setCurrentDisplaySource(widgetId, WeatherSource.NWS)
        val text = LocationChangeBanner.message(context, "Mountain View")
        FetchBanner.show(context, text, intArrayOf(widgetId), reason = "test")

        stateManager.setCurrentDisplaySource(widgetId, WeatherSource.GOOGLE_WEATHER)

        assertEquals(text, stateManager.getShownTransientMessage(widgetId))
        assertEquals(android.view.View.VISIBLE, bannerVisibility())
    }

    @Test
    fun `the old source's refresh notice neither shows over the new one nor blocks its notice`() = runTest {
        RefreshToast.resetForTesting()
        stateManager.setVisibleSourcesOrder(listOf(WeatherSource.SILURIAN, WeatherSource.NWS))
        stateManager.setCurrentDisplaySource(widgetId, WeatherSource.SILURIAN)
        val ids = intArrayOf(widgetId)
        RefreshToast.showOutcome(
            context, "stale_on_daily_nav", com.weatherwidget.shared.util.RefreshOutcome.Refreshed, "Silur refreshed", ids,
            ownerSourceId = WeatherSource.SILURIAN.id,
        )
        assertEquals("Silur refreshed", stateManager.getShownTransientMessage(widgetId))

        stateManager.setCurrentDisplaySource(widgetId, WeatherSource.NWS)
        assertNull("Silur's notice must not sit over NWS", stateManager.getShownTransientMessage(widgetId))
        assertEquals(android.view.View.GONE, bannerVisibility())

        // Emulator 2026-11-28: NWS's own ending was "suppressed busy" behind Silur's notice.
        RefreshToast.showOutcome(
            context, "stale_on_toggle_api", com.weatherwidget.shared.util.RefreshOutcome.Refreshed, "NWS refreshed", ids,
            ownerSourceId = WeatherSource.NWS.id,
        )
        assertEquals("NWS refreshed", stateManager.getShownTransientMessage(widgetId))
    }

    @org.junit.After
    fun noSwallowedInteractionFailure() = com.weatherwidget.test.BoundTestWidget.assertNoInteractionFailures()
}
