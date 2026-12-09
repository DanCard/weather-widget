package com.weatherwidget.desktop

import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.shared.graph.HourlyZoomRules
import com.weatherwidget.shared.graph.ZoomStage
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.ZoneId

/**
 * Walks the desktop hourly zoom chain from discrete [ZoomStage] tap-cycling through continuous
 * `zoomFactor` down to the hours the hourly graphs actually paint (`WIDE` 18 h → `NARROW` 4 h →
 * `TWO_DAY` 48 h → `WIDE`).
 */
@Category(ShortDuration::class)
class NarrowZoomSpanDisplayedHoursTest {

    /** Fixed instant on an exact hour; the window math is offset-only. */
    private val centerMs = 1_754_000_000_000L / 3_600_000L * 3_600_000L

    private fun config(
        zoomFactor: Float = DesktopGraphUtils.DEFAULT_ZOOM_FACTOR,
    ) = DesktopConfig(
        lat = 37.42,
        lon = -122.08,
        label = "Test",
        zoomFactor = zoomFactor,
        settings = DesktopSettings(),
    )

    private data class RenderedWindow(val backHours: Int, val forwardHours: Int, val startMs: Long, val cutoffMs: Long) {
        val totalHours: Int get() = backHours + forwardHours
        val spanMs: Long get() = cutoffMs - startMs
    }

    private fun renderedWindow(config: DesktopConfig, centerMs: Long): RenderedWindow {
        val backHours = DesktopGraphUtils.backHoursFor(config.zoomFactor)
        val forwardHours = DesktopGraphUtils.forwardHoursFor(config.zoomFactor)
        return RenderedWindow(
            backHours = backHours,
            forwardHours = forwardHours,
            startMs = centerMs - backHours * 3_600_000L,
            cutoffMs = centerMs + forwardHours * 3_600_000L,
        )
    }

    private fun tapToggleZoom(config: DesktopConfig): DesktopConfig {
        val current = ZoomStage.nearestByTotalSpan(DesktopGraphUtils.totalSpanHoursFor(config.zoomFactor))
        val next = current.next()
        return config.copy(zoomFactor = DesktopGraphUtils.zoomFactorForStage(next))
    }

    private fun hourlySeries(centerMs: Long, hoursEitherSide: Int = 72): List<HourlyForecast> =
        (-hoursEitherSide..hoursEitherSide).map { h ->
            HourlyForecast(
                dateTime = centerMs / 3_600_000L * 3_600_000L + h * 3_600_000L,
                temperature = 60f,
                condition = "Clear",
                precipProbability = 0,
            )
        }

    private fun drawnSpanHours(config: DesktopConfig, centerMs: Long): Long {
        val backHours = DesktopGraphUtils.backHoursFor(config.zoomFactor)
        val forwardHours = DesktopGraphUtils.forwardHoursFor(config.zoomFactor)
        val window = temperatureGraphHourWindow(centerMs, backHours, forwardHours, ZoneId.of("UTC"))
        val points = hourlyPointsInWindow(
            hourlySeries(centerMs),
            window.startMs,
            window.endMs,
        )
        return (points.last().dateTime - points.first().dateTime) / 3_600_000L
    }

    @Test
    fun `the graph PAINTS exact spans for NARROW 4h, WIDE 18h, and TWO_DAY 48h`() {
        ZoomStage.entries.forEach { stage ->
            val cfg = config(zoomFactor = DesktopGraphUtils.zoomFactorForStage(stage))
            val expectedSpan = stage.window().totalSpanHours
            assertEquals(
                "stage $stage must paint ${expectedSpan}h",
                expectedSpan,
                drawnSpanHours(cfg, centerMs),
            )
        }
    }

    @Test
    fun `the drawn span matches the queried window`() {
        listOf(0f, 0.038f, 0.051f, 0.12f, DesktopGraphUtils.DEFAULT_ZOOM_FACTOR, 0.54f, 0.8f).forEach { z ->
            val backHours = DesktopGraphUtils.backHoursFor(z)
            val forwardHours = DesktopGraphUtils.forwardHoursFor(z)
            val window = temperatureGraphHourWindow(centerMs, backHours, forwardHours, ZoneId.of("UTC"))
            val points = hourlyPointsInWindow(
                hourlySeries(centerMs, hoursEitherSide = backHours + forwardHours + 24),
                window.startMs,
                window.endMs,
            )
            val drawn = (points.last().dateTime - points.first().dateTime) / 3_600_000L
            assertEquals(
                "at zoomFactor=$z the window is ${backHours + forwardHours}h but the graph paints ${drawn}h",
                (backHours + forwardHours).toLong(),
                drawn,
            )
        }
    }

    @Test
    fun `both window endpoints are included`() {
        val backHours = 2
        val forwardHours = 2
        val window = temperatureGraphHourWindow(centerMs, backHours, forwardHours, ZoneId.of("UTC"))
        val points = hourlyPointsInWindow(hourlySeries(centerMs), window.startMs, window.endMs)
        assertEquals("first point must be the window start", window.startMs, points.first().dateTime)
        assertEquals("last point must be the window end", window.endMs, points.last().dateTime)
        assertEquals("a 4h window on hourly data is 5 points", 5, points.size)
    }

    @Test
    fun `a window past the stored hours is empty, never another day's hours`() {
        val window = temperatureGraphHourWindow(centerMs + 6 * 24 * 3_600_000L, 3, 3, ZoneId.of("UTC"))
        assertEquals(emptyList<Any>(), hourlyPointsInWindow(hourlySeries(centerMs), window.startMs, window.endMs))
    }

    @Test
    fun `clicking through the zoom cycle always traverses WIDE 18h, NARROW 4h, TWO_DAY 48h, WIDE`() {
        var current = config(zoomFactor = DesktopGraphUtils.DEFAULT_ZOOM_FACTOR)
        assertEquals(18, renderedWindow(current, centerMs).totalHours)

        current = tapToggleZoom(current)
        val narrow = renderedWindow(current, centerMs)
        assertEquals(ZoomStage.NARROW, ZoomStage.nearestByTotalSpan(narrow.totalHours))
        assertEquals(HourlyZoomRules.NARROW_SPAN_HOURS, narrow.totalHours)
        assertEquals(2, narrow.backHours)
        assertEquals(2, narrow.forwardHours)
        assertEquals(4 * 3_600_000L, narrow.spanMs)

        current = tapToggleZoom(current)
        val twoDay = renderedWindow(current, centerMs)
        assertEquals(ZoomStage.TWO_DAY, ZoomStage.nearestByTotalSpan(twoDay.totalHours))
        assertEquals(48, twoDay.totalHours)
        assertEquals(36, twoDay.backHours)
        assertEquals(12, twoDay.forwardHours)

        current = tapToggleZoom(current)
        val backToWide = renderedWindow(current, centerMs)
        assertEquals(ZoomStage.WIDE, ZoomStage.nearestByTotalSpan(backToWide.totalHours))
        assertEquals(18, backToWide.totalHours)
    }
}
