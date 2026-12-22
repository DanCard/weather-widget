package com.weatherwidget.desktop

import com.weatherwidget.data.local.desktop.DesktopWeatherDao
import com.weatherwidget.data.local.desktop.DesktopWeatherDatabase
import com.weatherwidget.data.model.CurrentStatus
import com.weatherwidget.test.category.LongDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.experimental.categories.Category

/**
 * Round-trips the daemon → UI push channel over a real Unix domain socket in a temp dir. Proves the
 * non-lossy notification the popup relies on actually reaches the client: once on connect (so a change
 * that landed while disconnected is picked up) and again on each pushed byte.
 */
@Category(LongDuration::class)
class UiNotifyChannelTest {

    @Test
    fun `client is notified on connect and on push`() {
        val dir = Files.createTempDirectory("ui-notify-test")
        val server = UiNotifyServer(dir)
        val client = UiNotifyClient(dir) { }
        try {
            server.start()

            val reasons = CopyOnWriteArrayList<String>()
            val latch = CountDownLatch(2) // "connect" + at least one "push"
            val listening = UiNotifyClient(dir) { reason ->
                reasons.add(reason)
                latch.countDown()
            }
            listening.start()

            // Keep pushing until both the connect and a push notification have arrived, so the test
            // never races the server's accept() (a push before the client is registered is a no-op).
            var attempts = 0
            while (!latch.await(200, TimeUnit.MILLISECONDS) && attempts < 25) {
                server.pushDataUpdated()
                attempts++
            }
            listening.close()

            assertTrue("expected a connect notification, got $reasons", reasons.contains("connect"))
            assertTrue("expected a push notification, got $reasons", reasons.contains("push"))
        } finally {
            client.close()
            server.close()
        }
    }

    @Test
    fun `push with no clients and after client close does not throw`() {
        val dir = Files.createTempDirectory("ui-notify-test")
        val server = UiNotifyServer(dir)
        try {
            server.start()
            // No client connected yet — must be a safe no-op.
            server.pushDataUpdated()

            val latch = CountDownLatch(1)
            val client = UiNotifyClient(dir) { latch.countDown() }
            client.start()
            var attempts = 0
            while (!latch.await(200, TimeUnit.MILLISECONDS) && attempts < 25) {
                server.pushDataUpdated()
                attempts++
            }
            assertTrue("client never connected", latch.count == 0L)

            client.close()
            Thread.sleep(200)
            // Client gone: the dead channel is dropped without surfacing an error.
            server.pushDataUpdated()
        } finally {
            server.close()
        }
    }

    @Test
    fun `wake push notifies onWake without triggering a full data reload`() {
        val dir = Files.createTempDirectory("ui-notify-wake-test")
        val server = UiNotifyServer(dir)
        val reasons = CopyOnWriteArrayList<String>()
        val connectLatch = CountDownLatch(1)
        val wakeLatch = CountDownLatch(1)
        val client = UiNotifyClient(
            appDataDir = dir,
            onWake = { wakeLatch.countDown() },
            onNotify = { reason ->
                reasons.add(reason)
                if (reason == "connect") connectLatch.countDown()
            },
        )
        try {
            server.start()
            client.start()
            assertTrue("client never connected", connectLatch.await(5, TimeUnit.SECONDS))

            var attempts = 0
            while (!wakeLatch.await(150, TimeUnit.MILLISECONDS) && attempts < 20) {
                server.pushWake()
                attempts++
            }
            assertTrue("expected onWake callback on pushWake()", wakeLatch.count == 0L)
            // Brief settle to verify no spurious "push" data reload arrived for WAKE_BYTE.
            Thread.sleep(150)
            assertTrue("pushWake() must not trigger a full 'push' reload, got $reasons", !reasons.contains("push"))

            // Subsequent data update still triggers "push" as usual.
            val pushLatch = CountDownLatch(1)
            val dataClient = UiNotifyClient(
                appDataDir = dir,
                onWake = {},
                onNotify = { reason -> if (reason == "push") pushLatch.countDown() },
            )
            try {
                dataClient.start()
                var pushAttempts = 0
                while (!pushLatch.await(150, TimeUnit.MILLISECONDS) && pushAttempts < 20) {
                    server.pushDataUpdated()
                    pushAttempts++
                }
                assertTrue("expected 'push' after pushDataUpdated()", pushLatch.count == 0L)
            } finally {
                dataClient.close()
            }
        } finally {
            client.close()
            server.close()
        }
    }

    @Test
    fun `status push delivers committed current_status without full reload and tracks connection state`() {
        val dir = Files.createTempDirectory("ui-notify-status-test")
        val db = DesktopWeatherDatabase(dir.resolve("weather.db")).apply { initialize() }
        val dao = DesktopWeatherDao(db)
        val server = UiNotifyServer(dir)
        val reasons = CopyOnWriteArrayList<String>()
        val connectionStates = CopyOnWriteArrayList<Boolean>()
        val connectLatch = CountDownLatch(1)
        val disconnectLatch = CountDownLatch(1)
        val statusLatch = CountDownLatch(1)
        val observedTempF = AtomicReference<Float?>(null)

        val lat = 37.417
        val lon = -122.089
        val source = "NWS"

        // Seed previous 2-minute tick's committed row (39.95°F).
        dao.upsertCurrentStatus(
            CurrentStatus(
                locationLat = lat,
                locationLon = lon,
                source = source,
                displayTempF = 39.95f,
                appliedDeltaF = -0.89f,
                deltaFromYesterdayF = -7.7f,
                observedAtMs = 1_797_956_100_000L,
                condition = "Clear",
                updatedAt = 1_797_957_240_001L,
            )
        )

        val client = UiNotifyClient(
            appDataDir = dir,
            onStatusUpdated = {
                observedTempF.set(dao.getCurrentStatus(lat, lon, source)?.displayTempF)
                statusLatch.countDown()
            },
            onConnectionChanged = { connected ->
                connectionStates.add(connected)
                if (!connected) disconnectLatch.countDown()
            },
            onNotify = { reason ->
                reasons.add(reason)
                if (reason == "connect") connectLatch.countDown()
            },
        )
        try {
            server.start()
            client.start()
            assertTrue("client never connected", connectLatch.await(5, TimeUnit.SECONDS))
            assertTrue("expected onConnectionChanged(true) on connect, got $connectionStates", connectionStates.contains(true))

            // Daemon commits the new tick's current_status (40.11°F), then pushes STATUS_TICK_BYTE.
            dao.upsertCurrentStatus(
                CurrentStatus(
                    locationLat = lat,
                    locationLon = lon,
                    source = source,
                    displayTempF = 40.11f,
                    appliedDeltaF = -0.89f,
                    deltaFromYesterdayF = -7.7f,
                    observedAtMs = 1_797_956_100_000L,
                    condition = "Clear",
                    updatedAt = 1_797_957_360_001L,
                )
            )
            var attempts = 0
            while (!statusLatch.await(150, TimeUnit.MILLISECONDS) && attempts < 20) {
                server.pushStatusUpdated()
                attempts++
            }
            assertTrue("expected onStatusUpdated callback on pushStatusUpdated()", statusLatch.count == 0L)
            assertEquals("UI must observe the newly committed temp after status push", 40.11f, observedTempF.get()!!, 0.001f)

            // Brief settle to verify STATUS_TICK_BYTE did not trigger a full "push" reload.
            Thread.sleep(150)
            assertFalse("pushStatusUpdated() must not trigger a full 'push' reload, got $reasons", reasons.contains("push"))

            // Closing the server drops the connection and flips onConnectionChanged(false) so the
            // UI's disconnected fallback ticker can take over.
            server.close()
            assertTrue("expected onConnectionChanged(false) on server close", disconnectLatch.await(5, TimeUnit.SECONDS))
        } finally {
            client.close()
            server.close()
        }
    }
}
