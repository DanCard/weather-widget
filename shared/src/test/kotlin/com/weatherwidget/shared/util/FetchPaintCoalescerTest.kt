package com.weatherwidget.shared.util

import com.weatherwidget.test.category.ShortDuration
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

@Category(ShortDuration::class)
class FetchPaintCoalescerTest {

    @Test
    fun `owner completing true unblocks concurrent waiters with true`() = runBlocking {
        val session = FetchPaintCoalescer.PaintSession(
            completedAtMs = 10_000L,
            fetchedSourceIds = setOf("TOMORROW_IO", "WEATHER_API"),
        )
        val w1 = async { session.awaitPainted() }
        val w2 = async { session.awaitPainted() }
        delay(20)
        assertFalse(w1.isCompleted)
        assertFalse(w2.isCompleted)

        assertTrue(session.complete(true))
        assertFalse("subsequent complete(false) in finally does not overwrite true", session.complete(false))
        withTimeout(2_000) {
            assertTrue(w1.await())
            assertTrue(w2.await())
        }
    }

    @Test
    fun `owner completing false unblocks waiters to fall through and paint`() = runBlocking {
        val session = FetchPaintCoalescer.PaintSession(
            completedAtMs = 10_000L,
            fetchedSourceIds = setOf("WEATHER_API"),
        )
        val waiter = async { session.awaitPainted() }
        session.complete(false)

        assertFalse(withTimeout(2_000) { waiter.await() })
    }

    @Test
    fun `shouldSkipPaint respects location banner and uiOnly guards`() {
        val session = FetchPaintCoalescer.PaintSession(1_000L, setOf("WEATHER_API"))
        assertTrue(FetchPaintCoalescer.shouldSkipPaint(session, hasLocationBanner = false, uiOnly = false))
        assertFalse(FetchPaintCoalescer.shouldSkipPaint(null, hasLocationBanner = false, uiOnly = false))
        assertFalse(FetchPaintCoalescer.shouldSkipPaint(session, hasLocationBanner = true, uiOnly = false))
        assertFalse(FetchPaintCoalescer.shouldSkipPaint(session, hasLocationBanner = false, uiOnly = true))
        assertEquals(
            "target=WEATHER_API fetched=WEATHER_API ownerPainted=true",
            FetchPaintCoalescer.logMessage("WEATHER_API", setOf("WEATHER_API"), ownerPainted = true),
        )
    }
}
