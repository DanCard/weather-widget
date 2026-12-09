package com.weatherwidget.shared.actuals

import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.graph.HourlyZoomRules
import com.weatherwidget.shared.graph.ZoomStage
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * The hour marks [ActualTemperatureSeriesBuilder.build] emits must cover the configured NARROW span.
 *
 * This is the platform-independent half of the "Hourly Zoom says 8, the graph shows 8" promise, and
 * it belongs here because this builder is the code Android and desktop genuinely share —
 * `TemperatureHourDataBuilder` (Android) and `TemperatureGraph` (desktop) both call it for the same
 * window. Desktop's [NarrowZoomSpanDisplayedHoursTest] and Android's HourlyZoomSpanSettingRoboTest
 * cover the per-platform chain from the setting down to here; neither could catch a shared
 * off-by-one, since both inherit it.
 *
 * The assertion is **elapsed coverage** — last mark minus first — not the number of marks. A window
 * spanning `start..start+n` is `n` hours wide and needs `n + 1` marks; emitting `n` marks covers
 * `n - 1` hours. That is precisely the defect this test was written for: the top-hour loop ran
 * `while (currentHour.isBefore(endHour))`, dropping the end mark, so an 8h setting drew `12a…7a` and
 * the widget showed 7 hours of weather. Desktop had hit the same off-by-one one layer up in its own
 * point filter and fixed it there ("6h rendered a 5h graph"); this end of it survived because the
 * builder's own actuals filter is already inclusive (`!obsTime.isAfter(endHour)`) — the two halves
 * of one window disagreed.
 */
@Category(ShortDuration::class)
class SharedNarrowSpanDisplayedHoursTest {

    private val zone: ZoneId = ZoneId.systemDefault()

    /** Top of the hour and in the past, so the window math is offset-only. */
    private val centerTime = LocalDateTime.of(2026, 3, 15, 12, 0)

    @Test
    fun `narrow stage emits four hours of marks`() {
        val window = ZoomStage.NARROW.window()
        val marks = topHourMarks(window.backHours, window.forwardHours)
        val covered = java.time.Duration.between(marks.first(), marks.last()).toHours()

        assertEquals(
            "a 4h narrow span must emit 4h of marks, got ${marks.size} marks " +
                "${marks.first()}..${marks.last()}",
            HourlyZoomRules.NARROW_SPAN_HOURS.toLong(),
            covered,
        )
    }

    @Test
    fun `every zoom stage emits exactly the hours its window promises`() {
        ZoomStage.entries.forEach { stage ->
            val window = stage.window()
            val marks = topHourMarks(window.backHours, window.forwardHours)
            val covered = java.time.Duration.between(marks.first(), marks.last()).toHours()
            assertEquals(
                "${stage.name} must emit ${window.totalSpanHours}h of marks",
                window.totalSpanHours,
                covered,
            )
        }
    }

    @Test
    fun `the emitted window is symmetric — both edge marks belong to the view`() {
        val window = ZoomStage.NARROW.window()
        val marks = topHourMarks(window.backHours, window.forwardHours)

        assertEquals(centerTime.minusHours(window.backHours), marks.first())
        assertEquals(centerTime.plusHours(window.forwardHours), marks.last())
    }

    /** The top-of-hour marks the graph draws its axis from. */
    private fun topHourMarks(backHours: Long, forwardHours: Long): List<LocalDateTime> =
        ActualTemperatureSeriesBuilder.build(
            hourlyForecasts = sampleHourlyForecasts(),
            observations = emptyList(),
            centerTime = centerTime,
            displaySourceId = WeatherSource.NWS.id,
            userLat = LAT,
            userLon = LON,
            backHours = backHours,
            forwardHours = forwardHours,
            contextLookbackHours = 12,
            contextLookaheadHours = 12,
            now = centerTime,
            zoneId = zone,
        ).points.map {
            java.time.Instant.ofEpochMilli(it.timeMs).atZone(zone).toLocalDateTime()
        }

    private fun sampleHourlyForecasts(count: Int = 96): List<HourlyForecast> {
        val base = centerTime.minusHours(48)
        return (0 until count).map { hourIndex ->
            HourlyForecast(
                dateTime = base.plusHours(hourIndex.toLong()).atZone(zone).toInstant().toEpochMilli(),
                temperature = 50f + hourIndex,
                condition = "Partly Cloudy",
                source = WeatherSource.NWS.id,
                precipProbability = 10,
                cloudCover = 55,
                fetchedAt = 1L,
                locationLat = LAT,
                locationLon = LON,
            )
        }
    }

    private companion object {
        const val LAT = 37.42
        const val LON = -122.08
    }
}
