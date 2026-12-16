package com.weatherwidget.desktop

import com.weatherwidget.test.category.LongDuration
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
}
