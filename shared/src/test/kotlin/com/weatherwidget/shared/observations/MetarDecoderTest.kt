package com.weatherwidget.shared.observations

import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.*
import org.junit.Test
import org.junit.experimental.categories.Category

@Category(ShortDuration::class)
class MetarDecoderTest {

    @Test
    fun `decode returns null for blank or missing sentinel`() {
        assertNull(MetarDecoder.decode(null))
        assertNull(MetarDecoder.decode(""))
        assertNull(MetarDecoder.decode("   "))
        assertNull(MetarDecoder.decode("M"))
    }

    @Test
    fun `decode full standard KSJC METAR with remarks T-group and extremes`() {
        val raw = "METAR KSJC 231653Z 00000KT 10SM SCT080 BKN100 20/14 A2996 RMK AO2 SLP144 T02000144 10244 20133 402560122 P0002"
        val report = MetarDecoder.decode(raw)

        assertNotNull(report)
        assertEquals(MetarDecoder.ReportType.METAR, report!!.reportType)
        assertEquals("KSJC", report.stationId)
        assertFalse(report.isAuto)
        assertEquals(20f, report.bodyTemperatureCelsius)
        assertEquals(14f, report.bodyDewpointCelsius)
        assertEquals(29.96f, report.altimeterInHg!!, 0.001f)
        assertEquals(2, report.skyLayers.size)

        val rmk = report.remarks
        assertNotNull(rmk)
        assertTrue(rmk!!.isAutoStation)
        assertTrue(rmk.hasPrecipDiscriminator)
        assertFalse(rmk.maintenanceNeeded)
        assertEquals(1014.4f, rmk.seaLevelPressureHpa!!, 0.1f)
        assertEquals(20.0f, rmk.preciseTempCelsius!!, 0.01f)
        assertEquals(14.4f, rmk.preciseDewpointCelsius!!, 0.01f)
        assertEquals(24.4f, rmk.max6HourTempCelsius!!, 0.01f)
        assertEquals(13.3f, rmk.min6HourTempCelsius!!, 0.01f)
        assertEquals(25.6f, rmk.max24HourTempCelsius!!, 0.01f)
        assertEquals(12.2f, rmk.min24HourTempCelsius!!, 0.01f)
        // P0002 -> 0.02 inches = 0.508 mm
        assertEquals(0.508f, rmk.hourlyPrecipMm!!, 0.001f)
    }

    @Test
    fun `decode negative temperatures in T-group and body`() {
        val raw = "SPECI KMSP 151253Z AUTO 34015KT 10SM CLR M05/M12 A3012 RMK AO2 T10561122 11044 21088 $"
        val report = MetarDecoder.decode(raw)

        assertNotNull(report)
        assertEquals(MetarDecoder.ReportType.SPECI, report!!.reportType)
        assertEquals("KMSP", report.stationId)
        assertTrue(report.isAuto)
        assertEquals(-5f, report.bodyTemperatureCelsius)
        assertEquals(-12f, report.bodyDewpointCelsius)
        assertEquals(30.12f, report.altimeterInHg!!, 0.001f)

        val rmk = report.remarks
        assertNotNull(rmk)
        assertTrue(rmk!!.maintenanceNeeded)
        assertEquals(-5.6f, rmk.preciseTempCelsius!!, 0.01f)
        assertEquals(-12.2f, rmk.preciseDewpointCelsius!!, 0.01f)
        assertEquals(-4.4f, rmk.max6HourTempCelsius!!, 0.01f)
        assertEquals(-8.8f, rmk.min6HourTempCelsius!!, 0.01f)
    }

    @Test
    fun `decode KNUQ auto report without T-group`() {
        val raw = "KNUQ 231655Z AUTO 34005KT 10SM CLR 19/15 A2996 RMK AO2"
        val report = MetarDecoder.decode(raw)

        assertNotNull(report)
        assertEquals("KNUQ", report!!.stationId)
        assertTrue(report.isAuto)
        assertEquals(19f, report.bodyTemperatureCelsius)
        assertEquals(15f, report.bodyDewpointCelsius)

        val rmk = report.remarks
        assertNotNull(rmk)
        assertTrue(rmk!!.isAutoStation)
        assertTrue(rmk.hasPrecipDiscriminator)
        assertNull(rmk.preciseTempCelsius)
        assertNull(rmk.preciseDewpointCelsius)
    }

    @Test
    fun `decode SLP with low pressure under 500`() {
        val rmk = MetarDecoder.decodeRemarks("AO2 SLP985 T01500100")
        assertEquals(998.5f, rmk.seaLevelPressureHpa!!, 0.1f)
        assertEquals(15.0f, rmk.preciseTempCelsius!!, 0.01f)
        assertEquals(10.0f, rmk.preciseDewpointCelsius!!, 0.01f)
    }

    @Test
    fun `decode precipitation multi-hour groups`() {
        val rmk = MetarDecoder.decodeRemarks("AO2 60015 70045")
        // 60015 -> 0.15 in = 3.81 mm
        assertEquals(3.81f, rmk.precip3or6HourMm!!, 0.01f)
        // 70045 -> 0.45 in = 11.43 mm
        assertEquals(11.43f, rmk.precip24HourMm!!, 0.01f)
    }

    /** A precip group is only written when precipitation fell, so all-zero is a trace (plans/261021-observed-rain-trace.md). */
    @Test
    fun `an all-zero precip group is a trace, not dry`() {
        val rmk = MetarDecoder.decode("KSJC 211953Z 36003KT 10SM OVC110 18/11 A2986 RMK AO2 RAB39E50 SLP109 P0000 60000 70000 T01780111")!!.remarks!!
        assertEquals(com.weatherwidget.shared.util.PrecipTrace.MM, rmk.hourlyPrecipMm!!, 0f)
        assertEquals(com.weatherwidget.shared.util.PrecipTrace.MM, rmk.precip3or6HourMm!!, 0f)
        assertEquals(com.weatherwidget.shared.util.PrecipTrace.MM, rmk.precip24HourMm!!, 0f)
        assertNull("no P group at all is not a trace", MetarDecoder.decode("KNUQ 211955Z AUTO 35007KT 9SM SCT019 18/13 A2985 RMK AO2")!!.remarks!!.hourlyPrecipMm)
    }

    @Test
    fun `visibilityBelowFloor flags M-prefixed automated floor reports only`() {
        val mQuarter = MetarDecoder.decode("KNUQ 151555Z AUTO 36006KT M1/4SM FG OVC002 09/09 A3023 RMK AO2")!!
        assertEquals(0.125f, mQuarter.visibilityStatuteMiles!!, 0f)
        assertTrue(mQuarter.visibilityBelowFloor)

        val exactCases = listOf(
            "KNUQ 151535Z AUTO 00000KT 1/4SM FG OVC003 10/09 A3021 RMK AO2" to 0.25f,
            "KPAO 151530Z 00000KT 1/8SM OVC001 09/09 A3022" to 0.125f,
            "KPAO 111447Z 00000KT 1/16SM VV001 12/12 A3019" to 0.0625f,
            "KPAO 111447Z 00000KT 0SM FG VV000 12/12 A3019" to 0f,
            "KNUQ 151555Z AUTO 00000KT P6SM CLR 15/08 A3020 RMK AO2" to 6f,
            "KNUQ 151555Z AUTO 00000KT 10SM CLR 15/08 A3020 RMK AO2" to 10f,
        )
        exactCases.forEach { (raw, expected) ->
            val decoded = MetarDecoder.decode(raw)!!
            assertEquals(raw, expected, decoded.visibilityStatuteMiles!!, 0.0001f)
            assertFalse(raw, decoded.visibilityBelowFloor)
        }
    }
}
