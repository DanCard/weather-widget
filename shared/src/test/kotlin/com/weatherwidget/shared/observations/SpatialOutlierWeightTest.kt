package com.weatherwidget.shared.observations

import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.StationType
import com.weatherwidget.shared.observations.SpatialOutlierWeight.Status
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

@Category(ShortDuration::class)
class SpatialOutlierWeightTest {

    @Test
    fun `fewer than three stations stay at full weight`() {
        assertEquals(emptyList<Double>(), SpatialOutlierWeight.multipliers(emptyList()).toList())
        assertEquals(listOf(1.0), SpatialOutlierWeight.multipliers(listOf(66.2f)).toList())
        assertEquals(listOf(1.0, 1.0), SpatialOutlierWeight.multipliers(listOf(51.8f, 66.2f)).toList())
    }

    @Test
    fun `real 2026-12-17 KPAO 5-station scene zeroes KPAO and keeps all four peers at full weight`() {
        // AW020=53.0, KNUQ=51.8, KPAO=66.2 (typo 19/09), LOAC1=54.0, KSJC=53.6
        val factors = SpatialOutlierWeight.multipliers(listOf(53.0f, 51.8f, 66.2f, 54.0f, 53.6f))
        assertEquals(1.0, factors[0], 1e-9)
        assertEquals(1.0, factors[1], 1e-9)
        assertEquals(0.0, factors[2], 1e-9)
        assertEquals(1.0, factors[3], 1e-9)
        assertEquals(1.0, factors[4], 1e-9)
        assertEquals(Status.IGNORED, SpatialOutlierWeight.statusOf(factors[2]))
    }

    @Test
    fun `official-only 3-station KPAO scene zeroes KPAO and protects both valid peers`() {
        // KNUQ=51.8, KSJC=53.6, KPAO=66.2 (when personal stations are 100% discounted)
        val factors = SpatialOutlierWeight.multipliers(listOf(51.8f, 53.6f, 66.2f))
        assertEquals(1.0, factors[0], 1e-9)
        assertEquals(1.0, factors[1], 1e-9)
        assertEquals(0.0, factors[2], 1e-9)
    }

    @Test
    fun `soft taper smoothly downgrades deviations between 8F and 12F on a tight cluster`() {
        // Tight cluster at 52.0°F (MAD = 0 -> softStart = 8.0°F, zeroCutoff = 12.0°F)
        val at8 = SpatialOutlierWeight.multipliers(listOf(52.0f, 52.0f, 52.0f, 60.0f))[3]
        val at9 = SpatialOutlierWeight.multipliers(listOf(52.0f, 52.0f, 52.0f, 61.0f))[3]
        val at10 = SpatialOutlierWeight.multipliers(listOf(52.0f, 52.0f, 52.0f, 62.0f))[3]
        val at11 = SpatialOutlierWeight.multipliers(listOf(52.0f, 52.0f, 52.0f, 63.0f))[3]
        val at12 = SpatialOutlierWeight.multipliers(listOf(52.0f, 52.0f, 52.0f, 64.0f))[3]

        assertEquals(1.0, at8, 1e-9)
        assertTrue("expected strictly decreasing taper: $at9 > $at10 > $at11", at9 in 0.0..1.0 && at9 > at10 && at10 > at11 && at11 > 0.0)
        // Midpoint u = 0.5 -> (1 - 0.25)^2 = 0.5625
        assertEquals(0.5625, at10, 1e-6)
        assertEquals(0.0, at12, 1e-9)
        assertEquals(Status.SUSPECT, SpatialOutlierWeight.statusOf(at10))
    }

    @Test
    fun `bimodal coastal-inland split keeps full weight on every station`() {
        // Two foggy coastal stations at 55°F and two sunny inland stations at 70°F:
        // med = 62.5, MAD = 7.5, 2*MAD = 15.0 -> softStart = 22.5 -> dev = 7.5 stays 1.0.
        val factors = SpatialOutlierWeight.multipliers(listOf(55.0f, 55.0f, 70.0f, 70.0f))
        assertEquals(listOf(1.0, 1.0, 1.0, 1.0), factors.toList())
    }

    @Test
    fun `even spatial gradient keeps full weight on every station`() {
        val factors = SpatialOutlierWeight.multipliers(listOf(50.0f, 60.0f, 70.0f))
        assertEquals(listOf(1.0, 1.0, 1.0), factors.toList())
    }

    @Test
    fun `two simultaneous outliers in five stations are both zeroed`() {
        // Same direction
        val sameDir = SpatialOutlierWeight.multipliers(listOf(51.8f, 53.0f, 53.6f, 66.2f, 68.0f))
        assertEquals(1.0, sameDir[0], 1e-9)
        assertEquals(1.0, sameDir[1], 1e-9)
        assertEquals(1.0, sameDir[2], 1e-9)
        assertEquals(0.0, sameDir[3], 1e-9)
        assertEquals(0.0, sameDir[4], 1e-9)

        // Opposite directions
        val oppDir = SpatialOutlierWeight.multipliers(listOf(35.0f, 51.8f, 53.0f, 53.6f, 66.2f))
        assertEquals(0.0, oppDir[0], 1e-9)
        assertEquals(1.0, oppDir[1], 1e-9)
        assertEquals(1.0, oppDir[2], 1e-9)
        assertEquals(1.0, oppDir[3], 1e-9)
        assertEquals(0.0, oppDir[4], 1e-9)
    }

    @Test
    fun `classifyLatestRows matches blend cohort rules and ignores stale or qcFailed rows`() {
        val nowMs = 1_797_535_800_000L
        fun row(
            id: String,
            tempF: Float,
            ageMin: Long = 5,
            type: StationType = StationType.OFFICIAL,
            qcFailed: Boolean = false,
        ) = ObservationReading(
            stationId = id,
            stationName = id,
            timestamp = nowMs - ageMin * 60_000L,
            temperature = tempF,
            condition = "Clear",
            locationLat = 37.417,
            locationLon = -122.089,
            distanceKm = 5f,
            stationType = type,
            api = "NWS",
            qcFailed = qcFailed,
        )

        val rows = listOf(
            row("KNUQ", 51.8f, ageMin = 5),
            row("KSJC", 53.6f, ageMin = 5),
            row("KPAO", 66.2f, ageMin = 5),
            row("STALE", 99.0f, ageMin = 200), // past BLEND_MAX_AGE_MS -> excluded from cohort
            row("BADQC", 10.0f, ageMin = 5, qcFailed = true), // qcFailed -> excluded from cohort
        )
        val statuses = SpatialOutlierWeight.classifyLatestRows(
            rows = rows,
            nowMs = nowMs,
            personalStationWeight = 0.05,
            stationIdOf = { it.stationId },
            temperatureOf = { it.temperature },
            timestampOf = { it.timestamp },
            qcFailedOf = { it.qcFailed },
            stationTypeOf = { it.stationType },
        )
        assertEquals(mapOf("KPAO" to Status.IGNORED), statuses)
    }

    @Test
    fun `ObservationOrigin precedence keeps QC_FAILED and STALE above OUTLIER and SUSPECT`() {
        val nowMs = 1_797_535_800_000L
        val freshMs = nowMs - 10 * 60_000L
        val staleMs = nowMs - ObservationOrigin.BLEND_MAX_AGE_MS

        assertEquals(
            ObservationOrigin.Kind.QC_FAILED,
            ObservationOrigin.of(freshMs, qcFailed = true, isWebFallback = false, nowMs = nowMs, outlierStatus = Status.IGNORED),
        )
        assertEquals(
            ObservationOrigin.Kind.STALE,
            ObservationOrigin.of(staleMs, qcFailed = false, isWebFallback = false, nowMs = nowMs, outlierStatus = Status.IGNORED),
        )
        assertEquals(
            ObservationOrigin.Kind.OUTLIER,
            ObservationOrigin.of(freshMs, qcFailed = false, isWebFallback = false, nowMs = nowMs, outlierStatus = Status.IGNORED),
        )
        assertEquals(
            ObservationOrigin.Kind.SUSPECT,
            ObservationOrigin.of(freshMs, qcFailed = false, isWebFallback = true, nowMs = nowMs, outlierStatus = Status.SUSPECT),
        )
        assertEquals(
            ObservationOrigin.Kind.WEB,
            ObservationOrigin.of(freshMs, qcFailed = false, isWebFallback = true, nowMs = nowMs, outlierStatus = Status.NORMAL),
        )
    }
}
