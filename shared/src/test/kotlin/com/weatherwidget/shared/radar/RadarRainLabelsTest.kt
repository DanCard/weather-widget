package com.weatherwidget.shared.radar

import com.weatherwidget.shared.graph.RadarTicks
import com.weatherwidget.shared.graph.RainPeriodSelection
import com.weatherwidget.shared.util.DailyRainLabels
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * Where radar shows: daily labels order measured > radar > chance; the hourly graph's radar label and
 * ticks (plans/261129-radar-observed-rain-history.md).
 */
@Category(ShortDuration::class)
class RadarRainLabelsTest {
    private val today = LocalDate.of(2026, 11, 29)
    private val yesterday = today.minusDays(1)
    private val sprinkles = RadarRain.Summary(RadarRain.Kind.SPRINKLES, 40)
    private val echo = RadarRain.Summary(RadarRain.Kind.LIGHT_ECHO, 170)

    private fun day(date: LocalDate, observed: Float?, radar: RadarRain.Summary?, chance: Int? = 30) =
        DailyRainLabels.buildDailyRainLabel(
            date = date, today = today, isPastDate = date.isBefore(today), precipAmountMm = null,
            dayPrecipProbability = chance, allowTodayRainChanceLabel = true,
            observedPrecipAmountMm = observed, radar = radar,
        )

    @Test
    fun `past day - a measured trace beats radar, radar beats the forecast chance`() {
        assertEquals("trace", day(yesterday, observed = 0.001f, radar = sprinkles))
        assertEquals("sprinkles", day(yesterday, observed = 0f, radar = sprinkles))
        assertEquals("light echo", day(yesterday, observed = null, radar = echo))
        assertEquals("30%", day(yesterday, observed = 0f, radar = null))
    }

    @Test
    fun `today shows radar once it saw rain no gauge measured`() {
        assertEquals("sprinkles", day(today, observed = null, radar = sprinkles, chance = 68))
        assertEquals("68%", day(today, observed = null, radar = null, chance = 68))
    }

    @Test
    fun `night - measured first, then radar, then chance, and tonight shows radar too`() {
        fun night(date: LocalDate, observed: Float?, radar: RadarRain.Summary?) = DailyRainLabels.buildNightRainLabel(
            date = date, today = today, isPastDate = date.isBefore(today), nightPrecipProbability = 40,
            observedNightPrecipMm = observed, radar = radar,
        )
        assertEquals("trace", night(yesterday, 0.001f, echo))
        assertEquals("light echo", night(yesterday, 0f, echo))
        assertEquals("40%", night(yesterday, 0f, null))
        assertEquals("sprinkles", night(today, null, sprinkles))
    }

    private fun hour(h: Int, actual: Float?, radar: RadarRain.Summary?) = RainPeriodSelection.RainHour(
        dateTime = LocalDateTime.of(2026, 11, 29, h, 0), precipAmountMm = 0.1f,
        actualPrecipAmountMm = actual, label = "${h}h", radar = radar,
    )

    @Test
    fun `hourly - radar over gauge zeros reads Act 0, a run with measured rain is left to Act`() {
        val hours = (6..13).map { h ->
            hour(h, actual = 0f, radar = if (h in 9..11) RadarRain.Summary(if (h == 9) RadarRain.Kind.SPRINKLES else RadarRain.Kind.LIGHT_ECHO, 60) else null)
        }
        val periods = RainPeriodSelection.selectPeriods(hours, RainPeriodSelection.Mode.DAY_NIGHT, hourWidth = 10f)
        println("RadarRainLabelsTest radar=${periods.radar}")
        assertEquals(listOf("Act 0 · radar sprinkles"), periods.radar.map { it.text })
        assertEquals(10f * (3 + 5) / 2f, periods.radar.single().anchorX)

        val measured = hours.map { if (it.dateTime.hour == 10) it.copy(actualPrecipAmountMm = 0.2f) else it }
        assertEquals(emptyList<String?>(), RainPeriodSelection.selectPeriods(measured, RainPeriodSelection.Mode.DAY_NIGHT, 10f).radar.map { it.text })

        val unknownGauge = hours.map { it.copy(actualPrecipAmountMm = null) }
        assertEquals(listOf("radar sprinkles"), RainPeriodSelection.selectPeriods(unknownGauge, RainPeriodSelection.Mode.PER_HOUR, 10f).radar.map { it.text })
    }

    /**
     * 2026-11-29 desktop: radar rain 7:16–7:46pm (MST clock), KNUQ's 7:55pm `RA … P0011` filed in the
     * 8pm hour, across the day/night split. One shower: "Act .11in" alone, no "Act 0 · radar rain".
     */
    @Test
    fun `gauge rain in the next hour, across the 8pm split, suppresses the radar label`() {
        val hours = (17..22).map { h ->
            hour(
                h,
                actual = if (h == 20) 2.794f else if (h < 20) 0f else null,
                radar = if (h == 19) RadarRain.Summary(RadarRain.Kind.RAIN, 40) else null,
            )
        }
        val periods = RainPeriodSelection.selectPeriods(hours, RainPeriodSelection.Mode.DAY_NIGHT, 10f)
        println("RadarRainLabelsTest split radar=${periods.radar.map { it.text }} actual=${periods.actual.map { it.totalAmountMm }}")
        assertEquals(emptyList<String?>(), periods.radar.map { it.text })
        assertEquals(1, RadarTicks.build(hours, { it * 10f }, 10f).size)
    }

    @Test
    fun `ticks start at the hour, run its wet minutes, thin for an unconfirmed echo`() {
        val hours = listOf(
            hour(9, 0f, RadarRain.Summary(RadarRain.Kind.SPRINKLES, 30)),
            hour(10, 0f, null),
            hour(11, 0f, RadarRain.Summary(RadarRain.Kind.LIGHT_ECHO, 90)),
        )
        val ticks = RadarTicks.build(hours, { it * 20f }, 20f)
        assertEquals(2, ticks.size)
        assertEquals(0f, ticks[0].left)
        assertEquals(10f, ticks[0].right)
        assertEquals(RadarTicks.SOLID_HEIGHT_DP, ticks[0].heightDp)
        assertEquals(60f, ticks[1].right) // capped at the hour
        assertEquals(RadarTicks.THIN_HEIGHT_DP, ticks[1].heightDp)
        assertNull(RadarTicks.build(listOf(hour(9, 0f, null)), { 0f }, 20f).firstOrNull())
    }
}
