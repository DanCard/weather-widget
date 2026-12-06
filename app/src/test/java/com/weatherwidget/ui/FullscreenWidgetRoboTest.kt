package com.weatherwidget.ui

import android.app.Application
import android.content.ComponentName
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.StationType
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.graph.FetchDotLabel
import com.weatherwidget.shared.graph.GraphPopupPositioner
import com.weatherwidget.shared.graph.TemperatureOverlayLogic
import com.weatherwidget.shared.util.FetchScheduleSnapshot
import com.weatherwidget.test.category.MediumDuration
import com.weatherwidget.testutil.TestDatabase
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.widget.AndroidFetchScheduleReader
import com.weatherwidget.widget.WidgetStateManager
import com.weatherwidget.widget.WidgetWorkScheduler
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(MediumDuration::class)
class FullscreenWidgetRoboTest {

    private lateinit var app: Application
    private lateinit var db: WeatherDatabase

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        db = TestDatabase.create()
        WeatherDatabase.setDatabaseForTesting(db)
    }

    @After
    fun tearDown() {
        db.close()
        WeatherDatabase.setIsTesting(false)
    }

    @Test
    fun `FullscreenWidgetActivity has distinct taskAffinity from MainActivity`() {
        val pm = app.packageManager
        val mainInfo = pm.getActivityInfo(ComponentName(app, MainActivity::class.java), 0)
        val fsInfo = pm.getActivityInfo(ComponentName(app, FullscreenWidgetActivity::class.java), 0)
        assertNotEquals(
            "FullscreenWidgetActivity must have its own taskAffinity so One UI does not foreground MainActivity",
            mainInfo.taskAffinity,
            fsInfo.taskAffinity,
        )
    }

    @Test
    fun `MainActivity opens FullscreenWidgetActivity directly and finishes`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        val started = shadowOf(activity).nextStartedActivity
        assertNotNull("MainActivity should start FullscreenWidgetActivity directly", started)
        assertEquals(FullscreenWidgetActivity::class.java.name, started.component?.className)
        assertTrue("MainActivity should finish immediately after forwarding", activity.isFinishing)
    }

    @Test
    fun `FullscreenOverlayCardBuilder renders station, observation age, and source schedule cards`() {
        val container = FrameLayout(app).apply {
            measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY),
            )
            layout(0, 0, 1080, 1600)
        }
        val card = LinearLayout(app).apply { orientation = LinearLayout.VERTICAL }
        container.addView(card)

        val nowMs = 1_765_050_000_000L
        val obs = ObservationReading(
            stationId = "KNUQ",
            stationName = "Moffett Federal Airfield",
            temperature = 64.5f,
            condition = "Partly Cloudy",
            timestamp = nowMs - 20 * 60_000L,
            fetchedAt = nowMs - 4 * 60_000L,
            locationLat = 37.42,
            locationLon = -122.08,
            distanceKm = 3.8f,
            stationType = StationType.OFFICIAL,
            api = "NWS",
        )
        val anchor = GraphPopupPositioner.RectPx(200, 300, 220, 320)

        // 1. Station card
        FullscreenOverlayCardBuilder.showStationCard(
            context = app,
            card = card,
            container = container,
            selection = TemperatureOverlayLogic.NowDotStationSelection(true, listOf(obs), 0),
            anchor = anchor,
            useCelsius = false,
            nowMs = nowMs,
        )
        assertEquals(View.VISIBLE, card.visibility)
        assertTrue(collectTexts(card).any { it.contains("Moffett Federal Airfield") })
        assertTrue(collectTexts(card).any { it.contains("64.5") })

        // 2. Observation age card with live countdown
        val schedule = FetchScheduleSnapshot(
            observationNextAtMs = nowMs + 252_000L,
            forecastNextAtMs = nowMs + 3_600_000L,
            forecastNextSourceId = "NWS",
            forecastNextBySourceMs = mapOf("NWS" to nowMs + 3_600_000L),
            updatedAtMs = nowMs,
        )
        val details = FetchDotLabel.ageDetails(
            observedAtMs = nowMs - 20 * 60_000L,
            nowMs = nowMs,
            newestStations = listOf("KNUQ"),
            fetchedAtMs = nowMs - 4 * 60_000L,
        )!!
        FullscreenOverlayCardBuilder.showAgeExplanationCard(
            context = app,
            card = card,
            container = container,
            details = details,
            schedule = schedule,
            anchor = anchor,
            nowMs = nowMs,
        )
        val ageTexts = collectTexts(card)
        assertTrue("expected age title in $ageTexts", ageTexts.any { it.contains("20m") })
        assertTrue("expected countdown with seconds in $ageTexts", ageTexts.any { it.contains("4m 12s") })

        // 3. Header source schedule card
        FullscreenOverlayCardBuilder.showSourceScheduleCard(
            context = app,
            card = card,
            container = container,
            source = WeatherSource.NWS,
            lastObservationFetchedAtMs = nowMs - 4 * 60_000L,
            lastForecastFetchedAtMs = nowMs - 30 * 60_000L,
            schedule = schedule,
            canSwitchSource = true,
            nowMs = nowMs,
        )
        val schedTexts = collectTexts(card)
        assertTrue("expected source title in $schedTexts", schedTexts.any { it.contains("NWS") })
        assertTrue("expected obs countdown in $schedTexts", schedTexts.any { it.contains("4m 12s") })
        assertTrue("expected forecast countdown in $schedTexts", schedTexts.any { it.contains("1h 0m 0s") })
    }

    @Test
    fun `AndroidFetchScheduleReader folds forecast due map and source retry into FetchScheduleSnapshot`() = runBlocking {
        val nowMs = System.currentTimeMillis()
        val stateManager = WidgetStateManager(app)
        val repo = mockk<com.weatherwidget.data.repository.WeatherRepository>()
        coEvery { repo.forecastDueBySource(any(), any(), any()) } returns mapOf(
            "NWS" to nowMs + 7_200_000L,
            "WEATHER_API" to nowMs + 3_600_000L,
        )
        val retryAt = nowMs + 900_000L
        stateManager.armSourceRetry(
            WeatherSource.NWS,
            com.weatherwidget.shared.util.SourceRetry.Pending(atMs = retryAt, delayMs = 900_000L, attempt = 1),
        )

        val snapshot = AndroidFetchScheduleReader.read(
            context = app,
            repository = repo,
            widgetStateManager = stateManager,
            latitude = 37.42,
            longitude = -122.08,
            nowMs = nowMs,
        )
        // Earlier retry overrides NWS's 2h cadence due time
        assertEquals(retryAt, snapshot.forecastNextAtFor("NWS"))
        assertEquals(nowMs + 3_600_000L, snapshot.forecastNextAtFor("WEATHER_API"))
    }

    private fun collectTexts(view: View): List<String> {
        if (view is TextView) return listOf(view.text.toString())
        if (view is android.view.ViewGroup) {
            return (0 until view.childCount).flatMap { collectTexts(view.getChildAt(it)) }
        }
        return emptyList()
    }
}
