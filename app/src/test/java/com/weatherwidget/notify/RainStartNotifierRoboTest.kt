package com.weatherwidget.notify

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.data.local.ObservationEntity
import com.weatherwidget.data.model.StationType
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.repository.AndroidRadarNowStore
import com.weatherwidget.shared.notify.RainStartWatchDecision
import com.weatherwidget.shared.notify.RainStartWatchRunner
import com.weatherwidget.shared.observations.RadarNowSample
import com.weatherwidget.test.category.LongDuration
import com.weatherwidget.testutil.TestDatabase
import com.weatherwidget.widget.WidgetStateManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(LongDuration::class)
class RainStartNotifierRoboTest {

    @Test
    fun `ensureChannel registers rain_start_v1 with custom rain_starting sound`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = context.getSystemService(NotificationManager::class.java)!!

        RainStartNotifier.ensureChannel(context)

        val channel = manager.getNotificationChannel(RainStartNotifier.CHANNEL_ID)
        assertNotNull(channel)
        assertEquals(RainStartNotifier.soundUri(context), channel!!.sound)
    }

    @Test
    fun `Room plus radar store integration fires once and disarms even without notification permission`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = TestDatabase.create()
        val stateManager = WidgetStateManager(context)
        val radarStore = AndroidRadarNowStore(context)
        val lat = 37.4166
        val lon = -122.0889
        val nowMs = 1_797_112_800_000L

        try {
            stateManager.setNotifyOnRainStart(true)
            assertTrue(stateManager.hasAnyNotificationWatchArmed())

            // Dry at arm time -> waitingForDry = false.
            RainStartNotifier.primeOnArm(
                context = context,
                stateManager = stateManager,
                appLogDao = db.appLogDao(),
                lat = lat,
                lon = lon,
                observationDao = db.observationDao(),
                radarStore = radarStore,
                nowMs = { nowMs },
            )
            assertFalse(stateManager.rainStartWatchPreferences.load().waitingForDry)

            // Insert a station rain report into real Room DB.
            db.observationDao().insertAll(
                listOf(
                    ObservationEntity(
                        stationId = "KNUQ",
                        stationName = "Moffett Field",
                        timestamp = nowMs - 3 * 60_000L,
                        temperature = 55f,
                        condition = "Light Rain",
                        rawMetar = "KNUQ 121856Z 31008KT 6SM -RA BKN015 13/12 A3000",
                        locationLat = lat,
                        locationLon = lon,
                        distanceKm = 3.8f,
                        stationType = StationType.OFFICIAL,
                        fetchedAt = nowMs,
                        api = WeatherSource.NWS.id,
                    ),
                ),
            )

            val decision = RainStartNotifier.check(
                context = context,
                stateManager = stateManager,
                appLogDao = db.appLogDao(),
                lat = lat,
                lon = lon,
                origin = "current_temp_only",
                observationDao = db.observationDao(),
                radarStore = radarStore,
                nowMs = { nowMs },
            )
            val fire = decision as RainStartWatchDecision.Fire
            assertEquals("Rain starting", fire.title)
            assertEquals("Light rain at KNUQ", fire.body)
            assertFalse("watch must disarm even if POST_NOTIFICATIONS is not granted", stateManager.notifyOnRainStart())

            val logs = db.appLogDao().getLogsByTag(RainStartWatchRunner.LOG_TAG, 10)
            println("android rain-start logs: ${logs.map { it.message }}")
            assertTrue(logs.any { it.message.startsWith("fired level=LIGHT") })
        } finally {
            db.close()
        }
    }

    @Test
    fun `arming while green radar is already present waits for dry before firing`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = TestDatabase.create()
        val stateManager = WidgetStateManager(context)
        val radarStore = AndroidRadarNowStore(context)
        val lat = 37.4166
        val lon = -122.0889
        val nowMs = 1_797_112_800_000L

        try {
            radarStore.write(RadarNowSample(lat, lon, nowMs - 60_000L, 14, 214, 20, 255, areaEcho = true))
            stateManager.setNotifyOnRainStart(true)
            RainStartNotifier.primeOnArm(
                context = context,
                stateManager = stateManager,
                appLogDao = db.appLogDao(),
                lat = lat,
                lon = lon,
                observationDao = db.observationDao(),
                radarStore = radarStore,
                nowMs = { nowMs },
            )
            assertTrue(stateManager.rainStartWatchPreferences.load().waitingForDry)

            assertEquals(
                RainStartWatchDecision.Hold("already_raining"),
                RainStartNotifier.check(
                    context, stateManager, db.appLogDao(), lat, lon, "radar_watch",
                    observationDao = db.observationDao(), radarStore = radarStore, nowMs = { nowMs },
                ),
            )

            radarStore.write(RadarNowSample(lat, lon, nowMs - 30_000L, 0, 0, 0, 0, areaEcho = false))
            assertTrue(
                RainStartNotifier.check(
                    context, stateManager, db.appLogDao(), lat, lon, "radar_watch",
                    observationDao = db.observationDao(), radarStore = radarStore, nowMs = { nowMs },
                ) is RainStartWatchDecision.DrySeen,
            )

            radarStore.write(RadarNowSample(lat, lon, nowMs - 5_000L, 235, 30, 20, 255, areaEcho = true))
            val fired = RainStartNotifier.check(
                context, stateManager, db.appLogDao(), lat, lon, "radar_watch",
                observationDao = db.observationDao(), radarStore = radarStore, nowMs = { nowMs },
            ) as RainStartWatchDecision.Fire
            assertEquals("Heavy rain on radar", fired.body)
            assertFalse(stateManager.notifyOnRainStart())
        } finally {
            db.close()
        }
    }
}
