package com.weatherwidget.shared.actuals

import com.weatherwidget.data.model.StationType
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

/** Which clear readings can see the sky they are reporting on. */
@Category(ShortDuration::class)
class CeilometerBlindSpotTest {

    private fun reading(
        station: String,
        distanceKm: Float = 5f,
        raw: String? = null,
        isMetar: Boolean = raw != null,
        lowBase: Int? = null,
        midBase: Int? = null,
        highBase: Int? = null,
        lowCover: Int? = null,
        midCover: Int? = null,
        highCover: Int? = null,
    ) = ObservationReading(
        stationId = station,
        stationName = station,
        timestamp = 0L,
        temperature = 60f,
        condition = "Clear",
        locationLat = 37.42,
        locationLon = -122.08,
        distanceKm = distanceKm,
        stationType = StationType.OFFICIAL,
        api = WeatherSource.NWS.id,
        rawMetar = raw,
        isMetar = isMetar,
        cloudCoverLow = lowCover,
        cloudCoverMid = midCover,
        cloudCoverHigh = highCover,
        cloudBaseLowMeters = lowBase,
        cloudBaseMidMeters = midBase,
        cloudBaseHighMeters = highBase,
    )

    // --- classification -----------------------------------------------------

    @Test
    fun `a five-minute ASOS row is automated by construction`() {
        val row = reading("KNUQ", raw = null, isMetar = false)
        assertTrue(CeilometerBlindSpot.isAutomatedClear(row, cover = 0))
    }

    @Test
    fun `a CLR metar is automated`() {
        val row = reading("KNUQ", raw = "KNUQ 272035Z AUTO 36007KT 10SM CLR 24/16 A2998 RMK AO2")
        assertTrue(CeilometerBlindSpot.isAutomatedClear(row, cover = 0))
    }

    /** A human observer looked at the whole sky. That reading is trusted. */
    @Test
    fun `an SKC metar is a human observation and is never dropped`() {
        val row = reading("KPAO", raw = "KPAO 271947Z 33007KT 10SM SKC 23/16 A2998")
        assertFalse(CeilometerBlindSpot.isAutomatedClear(row, cover = 0))
    }

    @Test
    fun `CAVOK is a human observation too`() {
        val row = reading("KPAO", raw = "KPAO 271947Z 33007KT CAVOK 23/16 A2998")
        assertFalse(CeilometerBlindSpot.isAutomatedClear(row, cover = 0))
    }

    /** Absence of an SKC marker is not proof of automation; keep the measurement. */
    @Test
    fun `an unclassifiable metar is trusted`() {
        val row = reading("KPAO", raw = null, isMetar = true)
        assertFalse(CeilometerBlindSpot.isAutomatedClear(row, cover = 0))
    }

    @Test
    fun `a non-clear automated reading is not a clear reading`() {
        val row = reading("KNUQ", raw = "KNUQ 272035Z AUTO 36007KT 10SM CLR 24/16", isMetar = false)
        assertFalse(CeilometerBlindSpot.isAutomatedClear(row, cover = 75))
    }

    // --- the filter ---------------------------------------------------------

    private fun filter(vararg entries: Pair<ObservationReading, Int?>) =
        CeilometerBlindSpot.filterBlindClears(entries.toList(), { it.first }, { it.second })

    /** The measured 2026-08-27 scene: an 18,000 ft deck the nearest station cannot see. */
    @Test
    fun `a blind clear is dropped against a layer above the ceiling`() {
        val knuq = reading("KNUQ", distanceKm = 3.8f, isMetar = false) to 0
        val kpao = reading("KPAO", distanceKm = 6.1f, raw = "KPAO 272047Z BKN180", midBase = 5486) to 75

        val kept = filter(knuq, kpao)

        assertEquals(listOf(kpao), kept)
    }

    /**
     * The patchy marine layer: an 800 ft deck is well inside every ceilometer's range, so the
     * disagreement is real spatial variation and the 0 is a true measurement.
     */
    @Test
    fun `a blind clear keeps full weight against a low deck`() {
        val knuq = reading("KNUQ", distanceKm = 3.8f, isMetar = false) to 0
        val kpao = reading("KPAO", distanceKm = 6.1f, raw = "KPAO 272047Z BKN008", lowBase = 244) to 75

        assertEquals(listOf(knuq, kpao), filter(knuq, kpao))
    }

    @Test
    fun `nothing is dropped when no station reports a base at all`() {
        val knuq = reading("KNUQ", distanceKm = 3.8f, isMetar = false) to 0
        val other = reading("KSJC", distanceKm = 15.9f, isMetar = false) to 44

        assertEquals(listOf(knuq, other), filter(knuq, other))
    }

    /** A high layer nobody is actually reporting cover for cannot displace a measurement. */
    @Test
    fun `a high base with no cover does not trigger the rule`() {
        val knuq = reading("KNUQ", distanceKm = 3.8f, isMetar = false) to 0
        val quiet = reading("KSJC", distanceKm = 15.9f, isMetar = false, highBase = 9000) to 0

        assertEquals(listOf(knuq, quiet), filter(knuq, quiet))
    }

    @Test
    fun `the ceiling boundary is exclusive for scattered mid layers`() {
        fun at(base: Int) = filter(
            reading("KNUQ", distanceKm = 3.8f, isMetar = false) to 0,
            reading("KPAO", distanceKm = 6.1f, raw = "KPAO SCT", midBase = base, midCover = 44) to 44,
        ).size

        assertEquals("a scattered layer exactly at the ceiling is visible to the ceilometer", 2, at(CeilometerBlindSpot.ASOS_CEILING_M))
        assertEquals("one metre above it is not", 1, at(CeilometerBlindSpot.ASOS_CEILING_M + 1))
    }

    /**
     * Measured 2026-12-28: KSJC reported `OVC110` (3,350 m) and `BKN100` (3,050 m) while KNUQ
     * (`AUTO`) reported `CLR` for over an hour. A solid mid deck near the 12k ft ceiling drops
     * `AUTO CLR`; low decks (< 3,000 m) or low BKN + mid FEW do not.
     */
    @Test
    fun `near-ceiling mid BKN or OVC drops automated CLR while low BKN plus mid FEW does not`() {
        val knuq = reading("KNUQ", distanceKm = 3.8f, raw = "KNUQ 281555Z AUTO 10SM CLR") to 0
        val ksjcOvc110 = reading(
            "KSJC", distanceKm = 15.9f, raw = "KSJC 281553Z 10SM FEW028 SCT050 OVC110",
            lowBase = 1520, lowCover = 44, midBase = 3350, midCover = 100,
        ) to 100
        val ksjcBkn100 = reading(
            "KSJC", distanceKm = 15.9f, raw = "KSJC 281453Z 10SM FEW048 BKN100",
            lowBase = 1460, lowCover = 19, midBase = 3050, midCover = 75,
        ) to 75
        val ksjcLowBknMidFew = reading(
            "KSJC", distanceKm = 15.9f, raw = "KSJC 10SM BKN020 FEW100",
            lowBase = 610, lowCover = 75, midBase = 3050, midCover = 19,
        ) to 75
        val ksjcBelowMidFloor = reading(
            "KSJC", distanceKm = 15.9f, raw = "KSJC 10SM OVC095",
            lowBase = 2896, lowCover = 100,
        ) to 100

        assertEquals(listOf(ksjcOvc110), filter(knuq, ksjcOvc110))
        assertEquals(listOf(ksjcBkn100), filter(knuq, ksjcBkn100))
        assertEquals("low BKN + mid FEW must not trigger near-ceiling filter", listOf(knuq, ksjcLowBknMidFew), filter(knuq, ksjcLowBknMidFew))
        assertEquals("decks below 3,000 m keep AUTO CLR weighted", listOf(knuq, ksjcBelowMidFloor), filter(knuq, ksjcBelowMidFloor))
    }

    /** A degraded answer beats no answer: the bucket must never be emptied. */
    @Test
    fun `the list is never emptied`() {
        val a = reading("KNUQ", distanceKm = 3.8f, isMetar = false, highBase = 9000) to 0
        val b = reading("KSQL", distanceKm = 9f, isMetar = false, highBase = 9000) to 0

        // Both are blind clears, and neither reports cover above the ceiling, so nothing qualifies.
        assertEquals(listOf(a, b), filter(a, b))
    }

    @Test
    fun `an SKC station is kept even against a high layer`() {
        val kpao = reading("KPAO", distanceKm = 6.1f, raw = "KPAO 271947Z 10SM SKC 23/16") to 0
        val ksjc = reading("KSJC", distanceKm = 15.9f, raw = "KSJC BKN180", midBase = 5486) to 75

        assertEquals(listOf(kpao, ksjc), filter(kpao, ksjc))
    }
}
