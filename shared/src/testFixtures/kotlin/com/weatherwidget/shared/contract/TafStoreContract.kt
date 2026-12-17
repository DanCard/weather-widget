package com.weatherwidget.shared.contract

import com.weatherwidget.shared.fog.TafPeriod
import com.weatherwidget.shared.fog.TafReport
import com.weatherwidget.shared.fog.TafSnapshot
import com.weatherwidget.shared.fog.TafStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Contract for [TafStore] on Android (SharedPreferences) and desktop (atomic cache file),
 * mirroring [RadarNowStoreContract] (`plans/261217-aviation-taf-fog-lift.md`).
 */
abstract class TafStoreContract {
    /** A fresh, empty storage; each call to the returned factory opens a new instance over it. */
    protected abstract fun open(): () -> TafStore

    @Test
    fun `empty storage reads nothing`() {
        assertNull(open()().read())
    }

    @Test
    fun `a snapshot written by one instance is read back exactly by another`() {
        val instance = open()
        instance().write(KSJC_SNAPSHOT)
        assertEquals(KSJC_SNAPSHOT, instance().read())
    }

    @Test
    fun `a newer snapshot replaces the older one`() {
        val instance = open()
        instance().write(EMPTY_SNAPSHOT)
        instance().write(KSJC_SNAPSHOT)
        assertEquals(KSJC_SNAPSHOT, instance().read())
    }

    companion object {
        val EMPTY_SNAPSHOT = TafSnapshot(37.4166014, -122.0888722, 1_797_530_000_000L, emptyList())
        val KSJC_SNAPSHOT = TafSnapshot(
            latitude = 37.4166014,
            longitude = -122.0888722,
            fetchedAtMs = 1_797_531_000_000L,
            reports = listOf(
                TafReport(
                    icaoId = "KSJC",
                    latitude = 37.35938,
                    longitude = -121.92444,
                    issuedAtMs = 1_797_529_800_000L,
                    validFromMs = 1_797_530_400_000L,
                    validToMs = 1_797_616_800_000L,
                    periods = listOf(
                        TafPeriod(1_797_530_400_000L, 1_797_537_600_000L, null, 10f, null, 600),
                        TafPeriod(1_797_537_600_000L, 1_797_573_600_000L, "FM", 10f, null, null),
                    ),
                    rawTaf = "TAF KSJC 171750Z 1718/1818 VRB03KT P6SM BKN006 BKN030 FM172000 33003KT P6SM SCT020",
                ),
            ),
        )
    }
}
