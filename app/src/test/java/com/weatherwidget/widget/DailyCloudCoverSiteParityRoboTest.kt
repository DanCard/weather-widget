package com.weatherwidget.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import com.weatherwidget.data.local.ForecastEntity
import com.weatherwidget.data.local.HourlyForecastEntity
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.test.category.LongDuration
import com.weatherwidget.testutil.TestDatabase
import com.weatherwidget.widget.handlers.WidgetIntentRouter
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.slot
import io.mockk.unmockkAll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/**
 * Cross-path parity regression for the daily cloud-split flap
 * (plans/260710-daily-cloud-cover-flap-stale-fragment.md): given the SAME database — a fresh
 * coordinate site plus a stale fragment from an earlier GPS fix whose frozen forecast disagrees —
 * every DAILY render entry point must resolve the same noon cloud cover.
 *
 * Before the fix, the onUpdate path unified rows to the nearest site (ratio 0.65) while
 * refresh_action_cache_first passed raw proximity-box rows to DailyViewLogic, where
 * DailyNoonCloudCover's firstOrNull picked the stale fragment's noon row (ratio 0.25) — the
 * widget flapped between the two on every update cycle. The stale site's rows are inserted
 * FIRST because the DAO orders by dateTime only, so same-hour cross-site ordering follows
 * rowid: that is the exact list shape that made the stale row win.
 *
 * Observation seam is ShadowLog on DailyViewLogic's permanent debug line
 * ("resolveNoonCloudCoverRatio: date=<d> ... ratio=<r>") — asserting the rendered RemoteViews
 * bitmap would be blind here (Robolectric has no font engine, and the ratio feeds a color
 * split). Asserting the exact 0.65 value (not just leg-equality) is what makes the pre-fix
 * refresh leg fail: it resolved 0.25.
 *
 * Harness follows WeatherWidgetProviderDayTapSourceGapRoboTest (singleton DB seam, static
 * AppWidgetManager mock, provider scope + StandardTestDispatcher).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(LongDuration::class)
class DailyCloudCoverSiteParityRoboTest {

    private lateinit var context: Context
    private lateinit var db: WeatherDatabase
    private lateinit var stateManager: WidgetStateManager
    private lateinit var provider: WeatherWidgetProvider
    private lateinit var mockAppWidgetManager: AppWidgetManager
    private lateinit var widgetOptions: Bundle
    private val viewsSlot = slot<android.widget.RemoteViews>()

    // A fresh id per test method. Two of the statics this harness drives are keyed by widget id and
    // outlive a test: WidgetRenderer's fullyPaintedDailyWidgetIds (a repeat id makes the refresh
    // leg return `state=skipped_ui_only` without pushing RemoteViews) and WeatherWidgetProvider's
    // lastUpdateByWidgetId startup debounce (Robolectric restarts elapsedRealtime each test, so a
    // carried-over timestamp reads as "500ms ago" and swallows onUpdate). Distinct ids sidestep
    // both without depending on reset hooks.
    private val widgetId = nextWidgetId()

    // Diagnosed device shape: current site + a stale fragment ~0.03° away, both inside the
    // proximity-box query.
    private val freshLat = 37.417
    private val freshLon = -122.089
    private val staleLat = 37.39
    private val staleLon = -122.081
    private val freshNoonCloud = 65
    private val staleNoonCloud = 25

    // The 2026-08-27 Fold shape: a stale fragment of the SAME physical site. dlat 0.001 and
    // dlon 0.002 against LocationMatch.SAME_SITE_TOLERANCE_DEG = 0.002 (inclusive), so this row
    // is sameSite with the fresh one and survives unifyToNearestSite by design — only fetchedAt
    // separates them. The far fragment above cannot express that case.
    private val sameSiteFragmentLat = 37.416
    private val sameSiteFragmentLon = -122.087
    private val sameSiteFragmentNoonCloud = 26

    private val source = WeatherSource.NWS
    private val zone = ZoneId.systemDefault()
    private val targetDate: LocalDate = LocalDate.now().plusDays(2)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = TestDatabase.create()
        WeatherDatabase.setDatabaseForTesting(db)

        WidgetRenderer.resetPaintTrackingForTest()
        stateManager = WidgetStateManager(context)
        stateManager.clearWidgetState(widgetId)
        stateManager.setVisibleSourcesOrder(listOf(WeatherSource.NWS, WeatherSource.OPEN_METEO))
        stateManager.setViewMode(widgetId, ViewMode.DAILY)
        stateManager.setCurrentDisplaySource(widgetId, source)
        WidgetIntentRouter.setIsRefreshDisabledForTesting(true)

        mockkStatic(WorkManager::class)
        every { WorkManager.getInstance(any()) } returns mockk(relaxed = true)

        mockAppWidgetManager = mockk()
        // Wide enough for ~10 daily columns so targetDate (today+3) is part of the prepared days.
        widgetOptions = Bundle().apply {
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 580)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 580)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 187)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 187)
        }
        every { mockAppWidgetManager.getAppWidgetOptions(any()) } answers { widgetOptions }
        every { mockAppWidgetManager.getAppWidgetIds(any()) } returns intArrayOf(widgetId)
        every { mockAppWidgetManager.updateAppWidget(any<Int>(), capture(viewsSlot)) } just runs
        every { mockAppWidgetManager.partiallyUpdateAppWidget(any<Int>(), any()) } just runs
        mockkStatic(AppWidgetManager::class)
        every { AppWidgetManager.getInstance(any()) } returns mockAppWidgetManager

        provider = WeatherWidgetProvider()
        // Dagger injects this on a real broadcast; no observations are seeded, so a relaxed
        // mock (empty lists/maps) keeps the render on the hourly-forecast path under test.
        provider.repository = mockk(relaxed = true)
        // Robolectric's elapsedRealtime starts near 0, so onUpdate's startup debounce
        // (now - last<STARTUP_DEBOUNCE_MS, map default 0) swallows the very FIRST call —
        // advance past the window like a real device's large uptime does.
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMinutes(5))
        seedTwoSiteDatabase()
    }

    @After
    fun tearDown() {
        stateManager.clearWidgetState(widgetId)
        WidgetIntentRouter.setIsRefreshDisabledForTesting(false)
        db.close()
        // Also clears the process-wide isTesting flag setDatabaseForTesting turned on.
        WeatherDatabase.setIsTesting(false)
        unmockkAll()
    }

    @Test
    fun `refresh path and onUpdate path resolve identical noon cloud from a fragmented cache`() = runTest {
        assertBothLegsResolve(freshNoonCloud / 100f, testScheduler)
    }

    /**
     * The 2026-08-27 recurrence (plans/260827-daily-noon-cloud-freshest-wins.md). Same flap, but
     * the stale fragment is the SAME physical site as the fresh one, so `unifyToNearestSite` — the
     * 2026-07-10 fix — legitimately keeps both rows and cannot help. Only freshest-wins inside
     * DailyNoonCloudCover resolves it, and only if DailyViewLogic's mapping carries `fetchedAt`:
     * dropping it again puts every candidate at 0, ties, and hands noon back to the first row.
     */
    @Test
    fun `both paths resolve the fresh noon cloud when the stale fragment is the same site`() = runTest {
        // Wipe the far-fragment fixture and reseed with the near one. Stale rows go in FIRST so
        // they precede the fresh rows under `ORDER BY dateTime ASC` — the ordering that made
        // firstOrNull pick them.
        db.clearAllTables()
        seedTwoSiteDatabase(
            staleLat = sameSiteFragmentLat,
            staleLon = sameSiteFragmentLon,
            staleNoonCloud = sameSiteFragmentNoonCloud,
            staleAgeDays = 5,
        )

        assertBothLegsResolve(freshNoonCloud / 100f, testScheduler)
    }

    @Test
    fun `ordinary graph and api-toggle text paths ignore stale 21 percent rain fragment`() = runTest {
        db.clearAllTables()
        seedTwoSiteDatabase(
            staleLat = 37.415,
            staleLon = -122.087,
            staleNoonCloud = sameSiteFragmentNoonCloud,
            staleAgeDays = 5,
            stalePrecip = 21,
        )

        // Ordinary DAILY graph render from NWS.
        ShadowLog.clear()
        WidgetIntentRouter.renderAllWidgetsFromCache(context)
        assertResolvedRain("ordinary graph", expectedMode = "GRAPH")

        // Switch away in state, make the widget short enough for the separate text preparation
        // path, then exercise the real interaction transition back to NWS.
        stateManager.setCurrentDisplaySource(widgetId, WeatherSource.OPEN_METEO)
        widgetOptions = Bundle(widgetOptions).apply {
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 60)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 60)
        }
        ShadowLog.clear()
        WidgetIntentRouter.handleToggleApi(context, widgetId)

        assertEquals(WeatherSource.NWS, stateManager.getCurrentDisplaySource(widgetId))
        assertResolvedRain("api-toggle text", expectedMode = "TEXT")
        assertTrue("api-toggle leg must push RemoteViews", viewsSlot.isCaptured)
    }

    private suspend fun assertBothLegsResolve(expected: Float, testScheduler: TestCoroutineScheduler) {
        // Leg A — the previously buggy path: manual-refresh cache-first repaint
        // (WidgetIntentRouter.renderAllWidgetsFromCache → refreshWidget → refreshDailyView).
        ShadowLog.clear()
        WidgetIntentRouter.renderAllWidgetsFromCache(context)
        val refreshRatio = capturedNoonCloudRatio("refresh_action_cache_first leg")

        assertTrue("refresh leg must push RemoteViews", viewsSlot.isCaptured)
        viewsSlot.clear()

        // Leg B — the startup/onUpdate batch path (WeatherWidgetProvider → WidgetRenderer).
        val testDispatcher = StandardTestDispatcher(testScheduler)
        provider.scope = CoroutineScope(SupervisorJob() + testDispatcher)
        ShadowLog.clear()
        provider.onUpdate(context, mockAppWidgetManager, intArrayOf(widgetId))
        awaitStartupPaintCompletion(testScheduler)

        // Breadcrumb asserts first (repo pattern): a startup paint that errors or is cancelled
        // logs HOURLY_PAINT_TRACE and would otherwise fail this test with an opaque
        // "nothing was logged" message.
        val paintTrace = db.appLogDao().getLogsByTag("HOURLY_PAINT_TRACE", 20)
        assertTrue(
            "onUpdate startup paint must not error/cancel; got ${paintTrace.map { it.message }}",
            paintTrace.none { it.message.contains("startup_ERROR") || it.message.contains("startup_CANCELLED") },
        )
        val onUpdateRatio = capturedNoonCloudRatio("onUpdate leg")

        assertTrue("onUpdate leg must push RemoteViews", viewsSlot.isCaptured)

        // The exact-value asserts are the regression teeth: with the pre-fix code the refresh
        // leg resolved the stale fragment's 0.25 while onUpdate resolved 0.65.
        assertEquals("refresh path must use the fresh site's noon cloud", expected, refreshRatio, 0.001f)
        assertEquals("onUpdate path must use the fresh site's noon cloud", expected, onUpdateRatio, 0.001f)
        assertEquals(
            "all DAILY render paths must resolve the same noon cloud for the same DB",
            refreshRatio,
            onUpdateRatio,
            0.0f,
        )
    }

    /**
     * Drives the virtual test scheduler AND waits for the onUpdate startup paint to finish on
     * Room's real executor threads. advanceUntilIdle() alone returns as soon as the virtual queue is
     * empty — which is the moment the render coroutine first suspends on a DAO read, before the real
     * thread completes it — so under full-suite load the paint could still be in flight when the
     * asserts run. Poll the startup_done / startup_ERROR / startup_CANCELLED breadcrumb that
     * WidgetStartupCoordinator writes AFTER WidgetRenderer.updateWidgetWithData returns, bounded by a
     * real-time deadline, so the test never races an in-flight paint.
     */
    private suspend fun awaitStartupPaintCompletion(testScheduler: TestCoroutineScheduler) {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            testScheduler.advanceUntilIdle()
            val trace = db.appLogDao().getLogsByTag("HOURLY_PAINT_TRACE", 20)
            if (trace.any {
                    it.message.startsWith("phase=startup_done") ||
                        it.message.startsWith("phase=startup_ERROR") ||
                        it.message.startsWith("phase=startup_CANCELLED")
                }
            ) {
                return
            }
            Thread.sleep(10)
        }
        testScheduler.advanceUntilIdle()
    }

    /**
     * The parsed value of DailyViewLogic's "resolveNoonCloudCoverRatio: date=<targetDate> ...
     * ratio=<r>" logcat line(s) for this leg. Multiple widgets/renders may log it; they must
     * all agree — disagreement within a leg is the flap itself.
     */
    private fun capturedNoonCloudRatio(leg: String): Float {
        val logicLines = ShadowLog.getLogs().filter { it.tag == "DailyViewLogic" }.map { it.msg }
        val ratios = logicLines.mapNotNull { msg ->
            Regex("resolveNoonCloudCoverRatio: date=$targetDate .*ratio=([0-9.]+)")
                .find(msg)?.groupValues?.get(1)?.toFloat()
        }
        val providerLines = ShadowLog.getLogs()
            .filter { it.tag == "WeatherWidgetProvider" || it.tag == "WidgetRenderer" || it.tag == "DailyViewHandler" }
            .map { "${it.tag}: ${it.msg}" + (it.throwable?.let { t -> " EX=$t" } ?: "") }
        assertTrue(
            "$leg must render $targetDate and log its noon-cloud resolution; " +
                "DailyViewLogic logged: ${logicLines.take(25)}; " +
                "provider chain logged: ${providerLines.take(25)}",
            ratios.isNotEmpty(),
        )
        assertEquals("$leg resolved conflicting ratios for $targetDate: $ratios", 1, ratios.distinct().size)
        return ratios.first()
    }

    private fun assertResolvedRain(leg: String, expectedMode: String) {
        val matches = ShadowLog.getLogs()
            .filter { it.tag == "DailyViewLogic" }
            .map { it.msg }
            .filter { it.contains("resolveDailyLabelPrecip: mode=$expectedMode date=$targetDate source=NWS") }
        assertTrue("$leg must resolve rain for $targetDate; logs=${ShadowLog.getLogs().map { it.msg }.take(40)}", matches.isNotEmpty())
        assertTrue("$leg must use fresh 1% / 11%, got $matches", matches.all { it.contains("day=1 night=11") })
        assertTrue("$leg must not restore stale 21% / 21%, got $matches", matches.none { it.contains("day=21") || it.contains("night=21") })
    }

    /**
     * Stale site inserted FIRST (lower rowids): with `ORDER BY dateTime ASC` its noon row
     * precedes the fresh site's in the raw query result — the ordering that made
     * DailyNoonCloudCover's firstOrNull pick 25 before the fix.
     */
    private fun seedTwoSiteDatabase(
        staleLat: Double = this.staleLat,
        staleLon: Double = this.staleLon,
        staleNoonCloud: Int = this.staleNoonCloud,
        staleAgeDays: Long = 2,
        stalePrecip: Int = 0,
    ) = runBlocking {
        val nowFetched = System.currentTimeMillis()
        val staleFetched = nowFetched - staleAgeDays * 24 * 3600 * 1000L

        db.hourlyForecastDao().insertAll(
            (0..23).map { h -> hourly(targetDate.atTime(h, 0), staleLat, staleLon, staleNoonCloud, staleFetched, stalePrecip) },
        )
        db.hourlyForecastDao().insertAll(
            (0..23).map { h ->
                // 00:00–07:00 belong to targetDate's preceding night (11%); 08:00–19:00 daytime (1%).
                val precip = if (h < 8) 11 else 1
                hourly(targetDate.atTime(h, 0), freshLat, freshLon, freshNoonCloud, nowFetched, precip)
            },
        )
        // Today's fresh-site rows so the today column resolves without touching the stale site.
        val nowHour = LocalDateTime.now().truncatedTo(ChronoUnit.HOURS)
        db.hourlyForecastDao().insertAll(
            (-2L..6L).map { h -> hourly(nowHour.plusHours(h), freshLat, freshLon, 10, nowFetched) },
        )

        db.forecastDao().insertAll(
            listOf(
                forecast(LocalDate.now(), nowFetched),
                forecast(targetDate, nowFetched),
            ),
        )
    }

    private fun hourly(
        time: LocalDateTime,
        lat: Double,
        lon: Double,
        cloud: Int,
        fetchedAt: Long,
        precip: Int = 0,
    ) = HourlyForecastEntity(
        dateTime = time.atZone(zone).toInstant().toEpochMilli(),
        locationLat = lat,
        locationLon = lon,
        temperature = 70f,
        condition = "Partly Cloudy",
        source = source.id,
        precipProbability = precip,
        cloudCover = cloud,
        fetchedAt = fetchedAt,
    )

    private companion object {
        private var nextWidgetIdValue = 9217

        fun nextWidgetId(): Int = nextWidgetIdValue++
    }

    private fun forecast(date: LocalDate, fetchedAt: Long) = ForecastEntity(
        targetDate = date.toEpochDay() * 24 * 60 * 60 * 1000L,
        dateOfPrediction = LocalDate.now().toEpochDay() * 24 * 60 * 60 * 1000L,
        locationLat = freshLat,
        locationLon = freshLon,
        highTemp = 78f,
        lowTemp = 55f,
        condition = "Partly Cloudy",
        source = source.id,
        precipProbability = 0,
        fetchedAt = fetchedAt,
    )
}
