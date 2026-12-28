package com.weatherwidget.shared.actuals

import com.weatherwidget.data.model.StationType
import com.weatherwidget.data.model.CloudVerticalKind
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.observations.CloudHourBucket
import com.weatherwidget.test.category.ShortDuration
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

/**
 * [CeilometerBlindSpot] driven through the real station blend, on the scene measured 2026-08-27.
 *
 * The unit test pins the rule; this pins that the rule is actually reached by
 * [MetarCloudBlender.blend], survives IDW weighting, and shows up in the stats a reader would
 * consult from `app_logs`.
 */
@Category(ShortDuration::class)
class CeilometerBlindSpotBlendIntegrationTest {

    private val hour = CloudHourBucket.startMsOf(1_787_602_800_000L)
    private val lat = 37.417
    private val lon = -122.089

    private fun station(
        id: String,
        distanceKm: Float,
        cover: Int?,
        raw: String?,
        isMetar: Boolean,
        lowBase: Int? = null,
        midBase: Int? = null,
    ) = ObservationReading(
        stationId = id,
        stationName = id,
        timestamp = hour,
        temperature = 70f,
        condition = "Cloudy",
        locationLat = lat,
        locationLon = lon,
        distanceKm = distanceKm,
        stationType = StationType.OFFICIAL,
        api = WeatherSource.NWS.id,
        rawMetar = raw,
        isMetar = isMetar,
        cloudCoverLow = if (lowBase != null || cover == 0) cover else null,
        cloudCoverMid = if (midBase != null) cover else null,
        cloudBaseLowMeters = lowBase,
        cloudBaseMidMeters = midBase,
        cloudVerticalKind = CloudVerticalKind.CUMULATIVE_LAYERS,
    )

    private fun blend(rows: List<ObservationReading>) = runBlocking {
        MetarCloudBlender.fromSiteRows(
            startMs = hour,
            endMs = hour + 3_600_000L,
            sourceId = WeatherSource.NWS.id,
            readSiteRows = { _, _ -> rows },
        )
    }

    /**
     * The report, verbatim: KNUQ `CLR` at 3.8 km (69% of the IDW weight), KPAO `BKN180` — a broken
     * deck at 18,000 ft — at 6.1 km, KSJC the same at 15.9 km. Blending KNUQ's silence as a vote
     * produced 2%.
     */
    @Test
    fun `an eighteen-thousand-foot deck is not outvoted by the nearest ceilometer`() {
        val result = blend(
            listOf(
                station("KNUQ", 3.8f, 0, "KNUQ 272035Z AUTO 36007KT 10SM CLR 24/16 A2998 RMK AO2", isMetar = true),
                station("KPAO", 6.1f, 75, "KPAO 272047Z 34008KT 10SM BKN180 23/17 A2999", isMetar = true, midBase = 5486),
                station("KSJC", 15.9f, 75, "KSJC 272053Z 31009KT 10SM BKN100 24/15 A2998", isMetar = true, midBase = 3048),
            ),
        )

        val value = result.hours[hour]
        assertTrue("expected the deck to survive the blend, got $value", value != null && value >= 70)
        assertEquals(1, result.stats.ceilometerBlindBuckets)
        assertTrue("the decision must be readable in app_logs", result.stats.summary().contains("ceilometerBlind=1"))
    }

    /**
     * The case the rule must NOT fire on: an 800 ft deck is inside every ceilometer's range, so
     * KNUQ's 0 is a real measurement of a patchy marine layer and keeps its weight.
     */
    @Test
    fun `a low deck leaves the nearest station's clear reading fully weighted`() {
        val result = blend(
            listOf(
                station("KNUQ", 3.8f, 0, "KNUQ 272035Z AUTO 36007KT 10SM CLR 24/16 A2998 RMK AO2", isMetar = true),
                station("KPAO", 6.1f, 75, "KPAO 272047Z 34008KT 4SM BKN008 17/16 A2999", isMetar = true, lowBase = 244),
            ),
        )

        val value = result.hours[hour]
        assertTrue("the near clear reading must still dominate, got $value", value != null && value < 30)
        assertEquals(0, result.stats.ceilometerBlindBuckets)
    }

    /**
     * A human observer's SKC is a whole-sky assessment: it is never displaced by the blind-spot
     * rule (ceilometerBlind=0) and it still votes — on the bands it reported. An explicit clear
     * yields low=0 and null mid/high, so the low band reads 0. The LINE, however, is the
     * opacity-weighted max of the blended bands, so it follows KSJC's mid deck regardless of the
     * SKC low vote.
     */
    @Test
    fun `an SKC station casts its clear vote on the low band while the line follows the opacity-weighted max`() {
        val result = blend(
            listOf(
                station("KPAO", 3.0f, 0, "KPAO 271947Z 33007KT 10SM SKC 23/16 A2998", isMetar = true),
                station("KSJC", 15.9f, 75, "KSJC 272053Z 31009KT 10SM BKN180 24/15 A2998", isMetar = true, midBase = 5486),
            ),
        )

        assertEquals(0, result.stats.ceilometerBlindBuckets)
        assertEquals("the SKC low vote is kept", 0, result.bands[hour]?.low)
        assertEquals("the line is max(low=0, mid=75) = 75", 75, result.hours[hour])
    }

    /**
     * Measured 2026-12-28 Mountain View: KNUQ `AUTO CLR` at 3.8 km paired with KSJC
     * `FEW028 SCT050 OVC110` (`L=44, M=100 @ 3350m`) at 15.9 km previously drew 35% (and 83% once
     * KNUQ saw `BKN060`). Opacity-weighted max + near-ceiling blind-spot filter both preserve 100%.
     */
    @Test
    fun `near-ceiling OVC110 deck reads 100 percent and drops KNUQ AUTO CLR`() {
        val ksjcOvc110 = ObservationReading(
            stationId = "KSJC",
            stationName = "KSJC",
            timestamp = hour,
            temperature = 55f,
            condition = "Cloudy",
            locationLat = lat,
            locationLon = lon,
            distanceKm = 15.9f,
            stationType = StationType.OFFICIAL,
            api = WeatherSource.NWS.id,
            rawMetar = "KSJC 281553Z 11015KT 10SM FEW028 SCT050 OVC110 13/06 A2988 RMK AO2",
            isMetar = true,
            cloudCoverLow = 44,
            cloudCoverMid = 100,
            cloudBaseLowMeters = 1520,
            cloudBaseMidMeters = 3350,
            cloudVerticalKind = CloudVerticalKind.CUMULATIVE_LAYERS,
        )
        val resultWithClr = blend(
            listOf(
                station("KNUQ", 3.8f, 0, "KNUQ 281555Z AUTO 15008G16KT 10SM CLR 15/08 A2988 RMK AO2", isMetar = true),
                ksjcOvc110,
            ),
        )
        assertEquals(1, resultWithClr.stats.ceilometerBlindBuckets)
        assertEquals(44, resultWithClr.bands[hour]?.low)
        assertEquals(100, resultWithClr.bands[hour]?.mid)
        assertEquals(100, resultWithClr.hours[hour])

        // Once KNUQ reports BKN060 (L=75) alongside KSJC BKN060 OVC110 (L=75, M=100), curve is still 100%.
        val resultWithBkn = blend(
            listOf(
                station("KNUQ", 3.8f, 75, "KNUQ 281655Z AUTO 17010G18KT 10SM FEW025 SCT034 BKN060", isMetar = true, lowBase = 1830),
                ksjcOvc110.copy(cloudCoverLow = 75, cloudBaseLowMeters = 1830),
            ),
        )
        assertEquals(0, resultWithBkn.stats.ceilometerBlindBuckets)
        assertEquals(75, resultWithBkn.bands[hour]?.low)
        assertEquals(100, resultWithBkn.bands[hour]?.mid)
        assertEquals(100, resultWithBkn.hours[hour])
    }
}
