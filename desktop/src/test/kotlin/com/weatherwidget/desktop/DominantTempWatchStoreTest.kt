package com.weatherwidget.desktop

import com.weatherwidget.shared.notify.DominantTempWatchState
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText

/**
 * The watch state deliberately lives in its own file rather than in `DesktopConfig` — see
 * [DominantTempWatchStore]'s kdoc for why. These tests pin the two properties that file has to have:
 * it round-trips, and every unreadable state reads as *disarmed* (an unreadable file must not be
 * able to fire a notification, and must not throw inside a fetch loop).
 */
@Category(ShortDuration::class)
class DominantTempWatchStoreTest {

    private fun tempStore(): Pair<DominantTempWatchStore, Path> {
        val dir = Files.createTempDirectory("dominant-temp-watch")
        val path = dir.resolve(DominantTempWatchStore.FILE_NAME)
        return DominantTempWatchStore(path = path) to path
    }

    @Test
    fun `a missing file reads as disarmed`() {
        val (store, _) = tempStore()
        assertEquals(DominantTempWatchState.DISARMED, store.load())
        assertFalse(store.isArmed())
    }

    @Test
    fun `state round-trips`() {
        val (store, _) = tempStore()
        store.save(
            DominantTempWatchState(armed = true, baselineStationId = "KNUQ", baselineTempF = 68.5f),
        )
        val loaded = store.load()
        assertTrue(loaded.armed)
        assertEquals("KNUQ", loaded.baselineStationId)
        assertEquals(68.5f, loaded.baselineTempF!!, 0.0001f)
    }

    @Test
    fun `arming drops any previous baseline`() {
        val (store, _) = tempStore()
        store.save(
            DominantTempWatchState(armed = true, baselineStationId = "KNUQ", baselineTempF = 68f),
        )
        store.setArmed(true)
        val loaded = store.load()
        assertTrue(loaded.armed)
        assertNull(loaded.baselineStationId)
        assertNull(loaded.baselineTempF)
    }

    @Test
    fun `disarming clears everything`() {
        val (store, _) = tempStore()
        store.save(
            DominantTempWatchState(armed = true, baselineStationId = "KNUQ", baselineTempF = 68f),
        )
        store.setArmed(false)
        assertEquals(DominantTempWatchState.DISARMED, store.load())
    }

    @Test
    fun `a corrupt file reads as disarmed instead of throwing`() {
        val (store, path) = tempStore()
        path.writeText("{ this is not json")
        assertEquals(DominantTempWatchState.DISARMED, store.load())
    }

    @Test
    fun `a non-finite persisted baseline is dropped rather than compared against`() {
        val (store, path) = tempStore()
        path.writeText("""{"armed":true,"baselineStationId":"KNUQ","baselineTempF":"NaN"}""")
        val loaded = store.load()
        // Either the decoder rejects the row (disarmed) or it survives with no baseline; both leave
        // nothing for DominantTempWatch to compare a real reading against.
        assertNull(loaded.baselineTempF)
    }

    private fun knuq(tempF: Float) = com.weatherwidget.shared.actuals.BlendContribution(
        stationId = "KNUQ",
        stationName = "Moffett Field",
        stationType = com.weatherwidget.data.model.StationType.OFFICIAL,
        distanceKm = 3.8f,
        lastReadingMs = 1_797_112_500_000L,
        rawTemp = tempF,
        resolvedTemp = tempF,
        sourceKind = "observed",
        ageMs = 600_000L,
        weight = 1.0,
        weightShare = 0.6,
    )

    /**
     * 2026-12-12: armed while KNUQ showed 55.4°; the daemon's next fetch brought 57.2° and recorded
     * THAT as the baseline, so nothing fired. Real file, then the daemon's own decision.
     */
    @Test
    fun `arm-time baseline lets the next fetched reading fire`() {
        val (store, _) = tempStore()
        store.setArmed(true)
        val primed = store.primeBaseline(knuq(55.4f))
        println("arm-time state: $primed")
        assertEquals(55.4f, store.load().baselineTempF!!, 0.0001f)

        val decision = com.weatherwidget.shared.notify.DominantTempWatch.evaluate(
            store.load(), knuq(57.2f), useCelsius = false,
        )
        val fire = decision as com.weatherwidget.shared.notify.DominantTempWatchDecision.Fire
        assertEquals("KNUQ 57.2°, was 55.4°", fire.body)
    }

    @Test
    fun `arm-time prime never overwrites a baseline the daemon already captured`() {
        val (store, _) = tempStore()
        store.save(DominantTempWatchState(armed = true, baselineStationId = "KNUQ", baselineTempF = 55.4f))
        assertNull(store.primeBaseline(knuq(60f)))
        assertEquals(55.4f, store.load().baselineTempF!!, 0.0001f)
    }

    @Test
    fun `arm-time prime never re-arms a watch that was cleared meanwhile`() {
        val (store, _) = tempStore()
        store.setArmed(true)
        store.setArmed(false)
        assertNull(store.primeBaseline(knuq(55.4f)))
        assertFalse(store.load().armed)
    }
}
