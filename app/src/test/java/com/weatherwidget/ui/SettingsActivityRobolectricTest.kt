package com.weatherwidget.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.R
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.util.LocationMode
import com.weatherwidget.widget.WidgetStateManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import com.weatherwidget.test.category.LongDuration
import org.junit.experimental.categories.Category

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(LongDuration::class)
class SettingsActivityRobolectricTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WidgetStateManager.setPrefsNameOverrideForTesting(null)
        clearTestPrefs("weather_widget_prefs")
        clearTestPrefs("widget_state_prefs")
        clearTestPrefs("weather_prefs")
    }

    @After
    fun tearDown() {
        clearTestPrefs("weather_widget_prefs")
        clearTestPrefs("widget_state_prefs")
        clearTestPrefs("weather_prefs")
    }

    private fun clearTestPrefs(name: String) {
        context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
    }

    // Samsung regression: the widget launches this activity with FLAG_ACTIVITY_NEW_TASK. If it shared
    // MainActivity's (default) task affinity, One UI Home would foreground the MainActivity-rooted task
    // and back/finish here would reveal the "Welcome to Weather Widget" screen instead of the home
    // screen. A distinct task affinity keeps it in its own task. Same fix as
    // CurrentObservationsActivityRobolectricTest's analogous test.
    @Test
    fun `settings activity does not share a task with the welcome MainActivity`() {
        val pm = context.packageManager
        val settingsInfo = pm.getActivityInfo(
            ComponentName(context, SettingsActivity::class.java), 0)
        val mainInfo = pm.getActivityInfo(
            ComponentName(context, MainActivity::class.java), 0)
        assertNotEquals(
            "Settings must live in its own task so back/close cannot reveal the Welcome screen",
            mainInfo.taskAffinity,
            settingsInfo.taskAffinity,
        )
    }

    /** plans/261015-refresh-queued-toast-all-surfaces.md: Refresh data queues a sync and a current-temp update. */
    @Test
    fun `refresh data toasts forecast and observations queued and logs it`() {
        androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            androidx.work.Configuration.Builder().setExecutor { _ -> }
                .setTaskExecutor(androidx.work.testing.SynchronousExecutor()).build(),
        )
        com.weatherwidget.data.local.WeatherDatabase.setIsTesting(true)
        val db = com.weatherwidget.testutil.TestDatabase.create()
        com.weatherwidget.data.local.WeatherDatabase.setDatabaseForTesting(db)
        com.weatherwidget.widget.RefreshToast.resetForTesting()
        try {
            ActivityScenario.launch<SettingsActivity>(Intent(context, SettingsActivity::class.java)).use { scenario ->
                scenario.onActivity { it.findViewById<Button>(R.id.refresh_data_button).performClick() }
                val deadline = System.currentTimeMillis() + 5_000
                while (org.robolectric.shadows.ShadowToast.shownToastCount() == 0) {
                    assertTrue("no toast", System.currentTimeMillis() < deadline)
                    shadowOf(android.os.Looper.getMainLooper()).idle()
                    Thread.sleep(10)
                }
                assertEquals(
                    "Forecast and observations refresh queued",
                    org.robolectric.shadows.ShadowToast.getTextOfLatestToast(),
                )
                val rows = kotlinx.coroutines.runBlocking { db.appLogDao().getLogsByTag("REFRESH_TOAST", 10) }
                assertEquals(listOf("origin=settings_refresh queued=BOTH shown"), rows.map { it.message })
            }
        } finally {
            com.weatherwidget.data.local.WeatherDatabase.resetInstanceForTesting()
            com.weatherwidget.data.local.WeatherDatabase.setIsTesting(false)
        }
    }

    @Test
    fun `set location button opens the shared setup screen in global mode`() {
        val intent = Intent(context, SettingsActivity::class.java)
        ActivityScenario.launch<SettingsActivity>(intent).onActivity { activity ->
            activity.findViewById<Button>(R.id.set_location_button).performClick()

            val next = shadowOf(activity).nextStartedActivity
            assertNotNull(next)
            assertEquals(ConfigActivity::class.java.name, next.component?.className)
            assertTrue(next.getBooleanExtra(ConfigActivity.EXTRA_GLOBAL_CONFIG, false))
        }
    }

    @Test
    fun `location label says no location is set, with follow mode, when nothing is set`() {
        val intent = Intent(context, SettingsActivity::class.java)
        ActivityScenario.launch<SettingsActivity>(intent).onActivity { activity ->
            val locationLabel = activity.findViewById<TextView>(R.id.current_location_label)
            val text = locationLabel.text.toString()
            // Used to read "Default Location: 37.4220, -122.0841" — Google HQ presented as the user's
            // own. With no location there is nothing to format, so the label says exactly that.
            assertTrue("expected no-location label in: $text", text.contains("No location set"))
            assertFalse("must not format a coordinate: $text", text.contains("37.42"))
            assertTrue("expected follow-mode suffix in: $text", text.contains("Follows device"))
        }
    }

    // Pixel 7 Pro, 2026-09-18: returning from the location picker dropped Open-Meteo, Tomorrow.io
    // and WeatherAPI in one second with no tap — every row's checkbox shared one view id, and state
    // restore pushed one row's unticked state into all of them. The checkboxes are gone (two groups,
    // plans/261015-settings-sources-drag-reorder-and-two-groups.md); recreate() still drives that
    // save/restore path, and must leave the enabled list and its rows alone.
    @Test
    fun `recreating the activity does not untoggle visible sources`() {
        val seeded = listOf(WeatherSource.OPEN_METEO, WeatherSource.SILURIAN, WeatherSource.TOMORROW_IO)
        WidgetStateManager(context).setVisibleSourcesOrder(seeded)

        val scenario = ActivityScenario.launch<SettingsActivity>(Intent(context, SettingsActivity::class.java))
        scenario.recreate()
        scenario.onActivity { activity ->
            assertEquals(seeded, WidgetStateManager(activity).getVisibleSourcesOrder())
            assertEquals(seeded.map { it.id }, activity.rotationAdapter.ids)
            val available = activity.findViewById<LinearLayout>(R.id.api_sources_available)
            assertEquals(
                com.weatherwidget.shared.util.WeatherSourceOrdering.ALL_CONFIGURABLE.size - seeded.size,
                available.childCount,
            )
        }
        scenario.close()
    }

    @Test
    fun `celsius toggle persists the unit and repaints widgets via direct broadcast`() {
        val intent = Intent(context, SettingsActivity::class.java)
        ActivityScenario.launch<SettingsActivity>(intent).onActivity { activity ->
            val switch = activity.findViewById<androidx.appcompat.widget.SwitchCompat>(R.id.use_celsius_switch)
            switch.performClick()

            assertTrue(WidgetStateManager(activity).useCelsius())

            // Must be the direct ACTION_REFRESH repaint, not a WorkManager job — expedited work
            // degrades to deferred under quota/Doze and the unit change then takes minutes to show.
            val broadcast = shadowOf(activity.application).broadcastIntents.lastOrNull {
                it.action == com.weatherwidget.widget.WidgetActions.ACTION_REFRESH
            }
            assertNotNull("expected ACTION_REFRESH broadcast after toggling units", broadcast)
            assertTrue(broadcast!!.getBooleanExtra(com.weatherwidget.widget.WidgetActions.EXTRA_UI_ONLY, false))
        }
    }

    @Test
    fun `location label shows pinned suffix when location mode is fixed`() {
        LocationMode.set(context, LocationMode.FIXED)

        val intent = Intent(context, SettingsActivity::class.java)
        ActivityScenario.launch<SettingsActivity>(intent).onActivity { activity ->
            val text = activity.findViewById<TextView>(R.id.current_location_label).text.toString()
            assertTrue("expected pinned suffix in: $text", text.contains("Pinned"))
        }
    }

    @Test
    fun `today overlay switches default to unchecked`() {
        val intent = Intent(context, SettingsActivity::class.java)
        ActivityScenario.launch<SettingsActivity>(intent).onActivity { activity ->
            listOf(
                R.id.today_overlay_delta_switch,
                R.id.today_overlay_dominant_temp_switch,
            ).forEach { id ->
                val switch = activity.findViewById<androidx.appcompat.widget.SwitchCompat>(id)
                assertNotNull(switch)
                assertFalse("switch $id must default to off", switch.isChecked)
            }
        }
    }

    @Test
    fun `today overlay switches persist their pref and repaint widgets`() {
        val cases =
            listOf(
                Triple(R.id.today_overlay_delta_switch,
                    { m: WidgetStateManager -> m.showTodayOverlayDelta() }, "delta"),
                Triple(R.id.today_overlay_dominant_temp_switch,
                    { m: WidgetStateManager -> m.showTodayOverlayDominantTemp() }, "dominant temp"),
                Triple(R.id.daily_zoom_out_header_switch,
                    { m: WidgetStateManager -> m.showDailyZoomOutButton() }, "daily zoom out header"),
            )
        val intent = Intent(context, SettingsActivity::class.java)
        ActivityScenario.launch<SettingsActivity>(intent).onActivity { activity ->
            cases.forEach { (id, getter, label) ->
                val app = shadowOf(activity.application)
                val broadcastsBefore =
                    app.broadcastIntents.count {
                        it.action == com.weatherwidget.widget.WidgetActions.ACTION_REFRESH
                    }

                activity.findViewById<androidx.appcompat.widget.SwitchCompat>(id).performClick()

                assertTrue("toggling $label must persist its pref", getter(WidgetStateManager(activity)))
                val broadcastsAfter =
                    app.broadcastIntents.count {
                        it.action == com.weatherwidget.widget.WidgetActions.ACTION_REFRESH
                    }
                assertTrue(
                    "toggling $label must fire the direct ACTION_REFRESH repaint",
                    broadcastsAfter > broadcastsBefore,
                )
            }
        }
    }

    @Test
    fun `dominant temp notification switch defaults to unchecked`() {
        val intent = Intent(context, SettingsActivity::class.java)
        ActivityScenario.launch<SettingsActivity>(intent).onActivity { activity ->
            val switch = activity.findViewById<androidx.appcompat.widget.SwitchCompat>(
                R.id.notify_dominant_temp_change_switch,
            )
            assertNotNull(switch)
            assertFalse("the one-shot notification must default to off", switch.isChecked)
        }
    }

    @Test
    fun `dominant temp notification switch arms and disarms the watch`() {
        val intent = Intent(context, SettingsActivity::class.java)
        ActivityScenario.launch<SettingsActivity>(intent).onActivity { activity ->
            val switch = activity.findViewById<androidx.appcompat.widget.SwitchCompat>(
                R.id.notify_dominant_temp_change_switch,
            )
            switch.performClick()
            assertTrue(
                "enabling the switch must arm the watch",
                WidgetStateManager(activity).notifyOnDominantTempChange(),
            )
            switch.performClick()
            assertFalse(
                "disabling the switch must disarm the watch",
                WidgetStateManager(activity).notifyOnDominantTempChange(),
            )
        }
    }

    /**
     * 2026-12-12 desktop + Fold 4: armed while KNUQ showed 55.4°, the next fetch brought 57.2°, and
     * that fetch's check recorded 57.2° as the baseline, so the watch never fired. The baseline must be
     * the reading on screen when the switch is turned on.
     *
     * Integration: SettingsActivity → DominantTempChangeNotifier → real Room observations → the
     * :shared blend and watch → DominantTempWatchPreferences; then the sync path's check() fires.
     */
    @Test
    fun `arming records the on-screen reading so the next fetched reading fires`() {
        val lat = 37.4166
        val lon = -122.0889
        com.weatherwidget.widget.ActiveLocationResolver.persist(context, lat, lon)
        val manager = WidgetStateManager(context)
        manager.setVisibleSourcesOrder(listOf(WeatherSource.NWS))
        val db = com.weatherwidget.data.local.WeatherDatabase.getDatabase(context)
        val now = System.currentTimeMillis()
        fun knuq(tempF: Float, ageMin: Long) = com.weatherwidget.data.local.ObservationEntity(
            stationId = "KNUQ", stationName = "Moffett Field", timestamp = now - ageMin * 60_000L,
            temperature = tempF, condition = "Clear", locationLat = lat, locationLon = lon,
            distanceKm = 3.8f, stationType = com.weatherwidget.data.model.StationType.OFFICIAL,
            fetchedAt = now, api = WeatherSource.NWS.id,
        )
        kotlinx.coroutines.runBlocking { db.observationDao().insertAll(listOf(knuq(55.4f, ageMin = 30))) }

        ActivityScenario.launch<SettingsActivity>(Intent(context, SettingsActivity::class.java)).onActivity { activity ->
            activity.findViewById<androidx.appcompat.widget.SwitchCompat>(
                R.id.notify_dominant_temp_change_switch,
            ).performClick()
        }

        // The baseline is written on the application IO scope; wait for it.
        val prefs = manager.dominantTempWatchPreferences
        val deadline = System.currentTimeMillis() + 10_000L
        while (prefs.load().baselineTempF == null && System.currentTimeMillis() < deadline) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }
        val primed = prefs.load()
        println("arm-time watch state: $primed")
        assertTrue(primed.armed)
        assertEquals("KNUQ", primed.baselineStationId)
        assertEquals(55.4f, primed.baselineTempF!!, 0.01f)

        // The fetch that used to become the baseline: a newer 57.2° report, then the sync path's check.
        kotlinx.coroutines.runBlocking {
            db.observationDao().insertAll(listOf(knuq(57.2f, ageMin = 5)))
            val repository = dagger.hilt.android.EntryPointAccessors
                .fromApplication(context, com.weatherwidget.di.RepositoryEntryPoint::class.java)
                .weatherRepository()
            com.weatherwidget.notify.DominantTempChangeNotifier.check(
                context = context,
                repository = repository,
                stateManager = manager,
                appLogDao = db.appLogDao(),
                lat = lat,
                lon = lon,
                origin = "test_fetch",
            )
        }
        val after = prefs.load()
        println("after-fetch watch state: $after")
        assertFalse("the 55.4 → 57.2 change must fire and disarm the watch", after.armed)
    }

    @Test
    fun `the switch un-checks itself when the watch fires under an open settings screen`() {
        val intent = Intent(context, SettingsActivity::class.java)
        ActivityScenario.launch<SettingsActivity>(intent).onActivity { activity ->
            val switch = activity.findViewById<androidx.appcompat.widget.SwitchCompat>(
                R.id.notify_dominant_temp_change_switch,
            )
            switch.performClick()
            assertTrue(switch.isChecked)

            // What the sync worker does after posting the notification. Settings is in the
            // foreground here, so a stale checked box would invite the user to "turn it off"
            // and instead re-arm a watch that already fired.
            WidgetStateManager(activity).setNotifyOnDominantTempChange(false)

            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertFalse("the switch must follow the watch clearing itself", switch.isChecked)
        }
    }

    @Test
    fun `rain start notification switch defaults off, arms, and un-checks live when cleared`() {
        val intent = Intent(context, SettingsActivity::class.java)
        ActivityScenario.launch<SettingsActivity>(intent).onActivity { activity ->
            val switch = activity.findViewById<androidx.appcompat.widget.SwitchCompat>(
                R.id.notify_rain_start_switch,
            )
            assertFalse("rain-start watch must default off", switch.isChecked)
            assertFalse(WidgetStateManager(activity).notifyOnRainStart())

            switch.performClick()
            assertTrue(switch.isChecked)
            assertTrue(WidgetStateManager(activity).notifyOnRainStart())
            assertTrue(WidgetStateManager(activity).hasAnyNotificationWatchArmed())

            WidgetStateManager(activity).setNotifyOnRainStart(false)
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertFalse("rain-start switch must follow external disarm", switch.isChecked)
            assertFalse(WidgetStateManager(activity).hasAnyNotificationWatchArmed())
        }
    }

    // "Set Location…" opens ConfigActivity while this screen is paused; the rows are rebuilt on
    // resume, so the unavailable note must follow the new location.
    @Test
    fun `NWS stays in rotation and is marked unavailable after a move outside coverage`() {
        WidgetStateManager(context).setVisibleSourcesOrder(
            listOf(WeatherSource.NWS, WeatherSource.OPEN_METEO, WeatherSource.SILURIAN),
        )
        com.weatherwidget.widget.ActiveLocationResolver.persist(context, 37.4166, -122.0889)
        val intent = Intent(context, SettingsActivity::class.java)
        val scenario = ActivityScenario.launch<SettingsActivity>(intent)
        scenario.onActivity { activity ->
            assertTrue("precondition: NWS in rotation in Mountain View", WeatherSource.NWS.id in activity.rotationAdapter.ids)
            assertFalse(activity.nwsDescription().contains(activity.getString(R.string.source_unavailable_at_location)))
        }

        scenario.moveToState(Lifecycle.State.STARTED) // paused, like under ConfigActivity
        com.weatherwidget.widget.ActiveLocationResolver.persist(context, 49.842, 24.032) // Lviv
        scenario.moveToState(Lifecycle.State.RESUMED)

        scenario.onActivity { activity ->
            // The 2026-09-29 bug came from this row being removed by a location: a later move
            // back had nothing reliable to restore. Coverage now only annotates it.
            assertTrue("NWS must stay in rotation outside coverage", WeatherSource.NWS.id in activity.rotationAdapter.ids)
            assertTrue(activity.nwsDescription().contains(activity.getString(R.string.source_unavailable_at_location)))
        }
    }

    private fun SettingsActivity.nwsDescription(): String {
        val position = rotationAdapter.ids.indexOf(WeatherSource.NWS.id)
        assertTrue("no NWS row rendered", position >= 0)
        val recycler = findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.api_sources_rotation)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        val holder = recycler.findViewHolderForAdapterPosition(position) as SettingsActivity.RotationAdapter.Holder
        return holder.description.text.toString()
    }
}
