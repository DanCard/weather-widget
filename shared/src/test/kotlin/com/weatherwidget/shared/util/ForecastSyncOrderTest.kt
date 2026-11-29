package com.weatherwidget.shared.util

import com.weatherwidget.shared.util.ForecastSyncOrder.Order
import com.weatherwidget.shared.util.ForecastSyncOrder.SyncTrigger
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.experimental.categories.Category

/** plans/261128-shared-forecast-sync-order.md */
@Category(ShortDuration::class)
class ForecastSyncOrderTest {

    private fun trigger(
        force: Boolean = false,
        target: String? = null,
        all: Boolean = false,
        location: Boolean = false,
        looking: Boolean = false,
    ) = ForecastSyncOrder.trigger(force, target, all, location, looking)

    @Test
    fun `every trigger has an order - nobody looking is inline, someone looking paints first`() {
        val expected = mapOf(
            SyncTrigger.ROUTINE to Order.INLINE,
            SyncTrigger.USER_ALL_SOURCES to Order.INLINE,
            SyncTrigger.USER_TARGETED to Order.PAINT_FIRST,
            SyncTrigger.USER_LOCATION_CHANGE to Order.PAINT_FIRST,
            SyncTrigger.WATCHED to Order.PAINT_FIRST,
        )
        assertEquals("a new trigger needs an order here", SyncTrigger.entries.toSet(), expected.keys)
        expected.forEach { (trigger, order) ->
            println("$trigger -> ${ForecastSyncOrder.of(trigger)}")
            assertEquals(trigger.name, order, ForecastSyncOrder.of(trigger))
        }
    }

    @Test
    fun `classification - location change wins, then a forced target, then Settings, then whether someone is looking`() {
        // 2026-11-28 Pixel: the forced, untargeted location sync backfilled 52 s before its paint.
        assertEquals(SyncTrigger.USER_LOCATION_CHANGE, trigger(force = true, location = true))
        assertEquals(SyncTrigger.USER_LOCATION_CHANGE, trigger(force = false, location = true, looking = true))
        assertEquals(SyncTrigger.USER_TARGETED, trigger(force = true, target = "NWS"))
        assertEquals(SyncTrigger.USER_TARGETED, trigger(force = true, target = "NWS", looking = true))
        assertEquals(SyncTrigger.USER_ALL_SOURCES, trigger(force = true, all = true))
        assertEquals(SyncTrigger.USER_ALL_SOURCES, trigger(force = true, all = true, looking = true))
        assertEquals(SyncTrigger.WATCHED, trigger(looking = true))
        assertEquals(SyncTrigger.ROUTINE, trigger())
        // An unforced target is the cadence fetching one due source, not a user refresh.
        assertEquals(SyncTrigger.ROUTINE, trigger(target = "NWS"))
        // A forced, untargeted, not-all-sources sync keeps the inline order it always had.
        assertEquals(SyncTrigger.ROUTINE, trigger(force = true))
        // A cadence sync while someone is looking paints first, whatever queued it.
        assertEquals(SyncTrigger.WATCHED, trigger(target = "NWS", looking = true))
    }

    @Test
    fun `log line names trigger, order and reason`() {
        assertEquals(
            "trigger=watched order=paint_first reason=resume",
            ForecastSyncOrder.line(SyncTrigger.WATCHED, "resume"),
        )
    }
}
