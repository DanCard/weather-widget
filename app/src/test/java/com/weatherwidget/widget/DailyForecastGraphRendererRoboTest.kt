package com.weatherwidget.widget

import com.weatherwidget.shared.graph.DailyBarWidths
import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.R
import com.weatherwidget.test.category.LongDuration
import com.weatherwidget.util.WeatherConditionColors
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate

@Category(LongDuration::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DailyForecastGraphRendererRoboTest {
    /** Where `HeaderFit.dateLeft` would put the date: about where it was centred before 2026-10-22. */
    private val headerDateLeft = 0.47f

    private lateinit var context: Context

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
    }

    private fun render(
        days: List<DailyForecastGraphRenderer.DayData>,
        widthPx: Int = 300,
        heightPx: Int = 200,
        numColumns: Int = 0,
    ): List<DailyForecastGraphRenderer.BarDrawnDebug> {
        val results = mutableListOf<DailyForecastGraphRenderer.BarDrawnDebug>()
        val bitmap = runBlocking {
            DailyForecastGraphRenderer.renderGraph(
                context = context,
                days = days,
                widthPx = widthPx,
                heightPx = heightPx,
                numColumns = numColumns,
                onBarDrawn = { results.add(it) }, useCelsius = false,
            )
        }
        assertNotNull(bitmap)
        return results
    }

    private fun renderRainLabels(
        days: List<DailyForecastGraphRenderer.DayData>,
        widthPx: Int = 300,
        heightPx: Int = 200,
        numColumns: Int = 0,
        bitmapScale: Float = 1f,
    ): List<DailyForecastGraphRenderer.DailyRainLabelPlacement> {
        val results = mutableListOf<DailyForecastGraphRenderer.DailyRainLabelPlacement>()
        val bitmap = runBlocking {
            DailyForecastGraphRenderer.renderGraph(
                context = context,
                days = days,
                widthPx = widthPx,
                heightPx = heightPx,
                bitmapScale = bitmapScale,
                numColumns = numColumns,
                onRainLabelDrawn = { results.add(it) }, useCelsius = false,
            )
        }
        assertNotNull(bitmap)
        return results
    }

    private fun renderHeaderDraws(
        days: List<DailyForecastGraphRenderer.DayData>,
        widthPx: Int = 500,
        heightPx: Int = 200,
        headerData: DailyForecastGraphRenderer.HeaderRenderData = DailyForecastGraphRenderer.HeaderRenderData(dateText = "Mon", dateLeftFraction = headerDateLeft),
    ): List<DailyForecastGraphRenderer.HeaderDrawnDebug> {
        val results = mutableListOf<DailyForecastGraphRenderer.HeaderDrawnDebug>()
        val bitmap = runBlocking {
            DailyForecastGraphRenderer.renderGraph(
                context = context,
                days = days,
                widthPx = widthPx,
                heightPx = heightPx,
                headerData = headerData,
                onHeaderDrawn = { results.add(it) }, useCelsius = false,
            )
        }
        assertNotNull(bitmap)
        return results
    }

    @Test
    fun renderGraph_withForecastBarMode_showsForecastOverlayForHistoryDay() {
        val feb01 = LocalDate.of(2026, 2, 1)
        val feb02 = LocalDate.of(2026, 2, 2)
        val feb03 = LocalDate.of(2026, 2, 3)
        val days = listOf(
            DailyForecastGraphRenderer.DayData(
                date = feb01,
                label = "Sat",
                solidLineHigh = 65f,
                solidLineLow = 45f,
                isPast = true,
                dashedLineHigh = 67f,
                dashedLineLow = 44f,
            ),
            DailyForecastGraphRenderer.DayData(
                date = feb02,
                label = "Today",
                solidLineHigh = 68f,
                solidLineLow = 48f,
                isToday = true,
            ),
            DailyForecastGraphRenderer.DayData(
                date = feb03,
                label = "Mon",
                solidLineHigh = 70f,
                solidLineLow = 50f,
            ),
        )

        val bars = render(days)

        assertTrue(
            "Expected FORECAST_OVERLAY bar for historical day with forecast data",
            bars.any { it.date == feb01 && it.barType == "FORECAST_OVERLAY" },
        )
    }

    @Test
    fun renderGraph_withoutForecastData_noForecastOverlayForHistoryDay() {
        val feb01 = LocalDate.of(2026, 2, 1)
        val feb02 = LocalDate.of(2026, 2, 2)
        val days = listOf(
            DailyForecastGraphRenderer.DayData(
                date = feb01,
                label = "Sat",
                solidLineHigh = 65f,
                solidLineLow = 45f,
                isPast = true,
                dashedLineHigh = null,
                dashedLineLow = null,
            ),
            DailyForecastGraphRenderer.DayData(
                date = feb02,
                label = "Today",
                solidLineHigh = 68f,
                solidLineLow = 48f,
                isToday = true,
            ),
        )

        val bars = render(days)

        assertFalse(
            "Expected no FORECAST_OVERLAY when forecastHigh/Low are null",
            bars.any { it.date == feb01 && it.barType == "FORECAST_OVERLAY" },
        )
        assertTrue(
            "Expected HISTORY bar for past day",
            bars.any { it.date == feb01 && it.barType == "HISTORY" },
        )
    }

    @Test
    fun pastDay_singleMode_forecastOverlaySitsLeftOfActuals() {
        // Past-day layout: actuals (history) LEFT, forecast overlay RIGHT.
        val pastDate = LocalDate.of(2026, 2, 1)
        val days = listOf(
            DailyForecastGraphRenderer.DayData(
                date = pastDate, label = "Sat",
                solidLineHigh = 65f, solidLineLow = 45f,
                isPast = true,
                dashedLineHigh = 67f, dashedLineLow = 44f,
            ),
            DailyForecastGraphRenderer.DayData(
                date = pastDate.plusDays(1), label = "Today",
                isToday = true, solidLineHigh = 68f, solidLineLow = 48f,
            ),
        )

        val pastBars = render(days).filter { it.date == pastDate }
        val history = pastBars.single { it.barType == "HISTORY" }
        val overlay = pastBars.single { it.barType == "FORECAST_OVERLAY" }

        assertTrue(
            "Single-mode past day: overlay must be RIGHT of actuals (overlay.x=${overlay.centerX}, history.x=${history.centerX})",
            overlay.centerX > history.centerX,
        )
    }

    private fun pastAndToday(pastSnapshot: Boolean): List<DailyForecastGraphRenderer.DayData> {
        val pastDate = LocalDate.of(2026, 2, 1)
        return listOf(
            DailyForecastGraphRenderer.DayData(
                date = pastDate, label = "Sun",
                solidLineHigh = 65f, solidLineLow = 45f,
                isPast = true,
                dashedLineHigh = 67f, dashedLineLow = 44f,
                snapshotHigh = if (pastSnapshot) 69f else null,
                snapshotLow = if (pastSnapshot) 43f else null,
            ),
            DailyForecastGraphRenderer.DayData(
                date = pastDate.plusDays(1), label = "Today",
                isToday = true, solidLineHigh = 68f, solidLineLow = 48f,
                dashedLineHigh = 70f, dashedLineLow = 47f,
                snapshotHigh = 72f, snapshotLow = 46f,
            ),
        )
    }

    @Test
    fun pastDay_drawsTripleBar_yesterdaysForecastLeft_actualCentre_settledRight() {
        // plans/261005-past-days-triple-bar-prior-forecast-at-cutoffs.md
        val pastDate = LocalDate.of(2026, 2, 1)
        val pastBars = render(pastAndToday(pastSnapshot = true)).filter { it.date == pastDate }
        val prior = pastBars.single { it.barType == "PAST_SNAPSHOT" }
        val history = pastBars.single { it.barType == "HISTORY" }
        val overlay = pastBars.single { it.barType == "FORECAST_OVERLAY" }

        assertTrue("prior.x=${prior.centerX} history.x=${history.centerX}", prior.centerX < history.centerX)
        assertTrue("overlay.x=${overlay.centerX} history.x=${history.centerX}", overlay.centerX > history.centerX)
        assertEquals(
            "Flanks are symmetric about the actual",
            history.centerX - prior.centerX, overlay.centerX - history.centerX, 0.01f,
        )
        assertFalse("A past day's left bar is never dashed", prior.dashed)
    }

    private fun todayAndFuture(futurePrior: Boolean, stale: Boolean = false): List<DailyForecastGraphRenderer.DayData> {
        val today = LocalDate.of(2026, 2, 1)
        return listOf(
            DailyForecastGraphRenderer.DayData(
                date = today, label = "Today",
                isToday = true, solidLineHigh = 68f, solidLineLow = 48f,
                dashedLineHigh = 70f, dashedLineLow = 47f,
            ),
            // Open-Meteo Nov 13 2026 shape: 74° forecast a day ago beside today's 64°.
            DailyForecastGraphRenderer.DayData(
                date = today.plusDays(1), label = "Mon",
                solidLineHigh = 64f, solidLineLow = 58f,
                snapshotHigh = 74f, snapshotLow = 59f,
                futurePriorBarDrawn = futurePrior,
                snapshotIsStale = stale,
            ),
        )
    }

    @Test
    fun futureDay_optInPriorBar_drawsLeftOfTheUnmovedForecastBar() {
        // plans/261110-future-days-prior-forecast-bar.md
        val futureDate = LocalDate.of(2026, 2, 2)
        val off = render(todayAndFuture(futurePrior = false)).filter { it.date == futureDate }
        val on = render(todayAndFuture(futurePrior = true)).filter { it.date == futureDate }
        println("futureDay bars off=${off.map { "${it.barType}@${it.centerX}" }} on=${on.map { "${it.barType}@${it.centerX}" }}")

        assertTrue("setting off: no future left bar", off.none { it.barType == "FUTURE_PRIOR" })
        val forecastOff = off.single { it.barType == "FUTURE" }
        val forecastOn = on.single { it.barType == "FUTURE" }
        val prior = on.single { it.barType == "FUTURE_PRIOR" }
        assertEquals("the forecast bar does not move", forecastOff.centerX, forecastOn.centerX, 0.01f)
        assertTrue("prior.x=${prior.centerX} forecast.x=${forecastOn.centerX}", prior.centerX < forecastOn.centerX)
        assertTrue("the 74° prior reaches above the 64° forecast", prior.highY < forecastOn.highY)
        assertFalse(prior.dashed)
        assertTrue(render(todayAndFuture(futurePrior = true, stale = true)).single { it.barType == "FUTURE_PRIOR" }.dashed)
    }

    @Test
    fun pastDay_triplePitchIsPastWidthScaleOfToday() {
        // Touching bars: pitch = average width. Past bars share todayPx * PAST_WIDTH_SCALE, while
        // today's centre thermostat is TODAY_CENTER_EXTRA_DP wider than its flanks.
        val bars = render(pastAndToday(pastSnapshot = true), widthPx = 600)
        val pastDate = LocalDate.of(2026, 2, 1)
        val pastPitch = bars.single { it.date == pastDate && it.barType == "FORECAST_OVERLAY" }.centerX -
            bars.single { it.date == pastDate && it.barType == "HISTORY" }.centerX
        val todayPitch = bars.single { it.barType == "TODAY_FORECAST" }.centerX -
            bars.single { it.barType == "TODAY" }.centerX
        val expectedTodayPitchDp =
            DailyBarWidths.TODAY_BAR_WIDTH_DP + DailyBarWidths.TODAY_CENTER_EXTRA_DP / 2f
        val expectedRatio =
            (DailyBarWidths.TODAY_BAR_WIDTH_DP * DailyBarWidths.PAST_WIDTH_SCALE) / expectedTodayPitchDp
        assertEquals(expectedRatio, pastPitch / todayPitch, 0.02f)
    }

    @Test
    fun pastDay_withoutFrozenPrior_keepsTripleSlots() {
        // No left bar, but the actual and settled forecast stay where they would be with one, so
        // columns do not shift between days that have a frozen prior and days that do not.
        val pastDate = LocalDate.of(2026, 2, 1)
        val withPrior = render(pastAndToday(pastSnapshot = true)).filter { it.date == pastDate }
        val without = render(pastAndToday(pastSnapshot = false)).filter { it.date == pastDate }
        assertTrue(without.none { it.barType == "PAST_SNAPSHOT" })
        assertEquals(
            withPrior.single { it.barType == "FORECAST_OVERLAY" }.centerX,
            without.single { it.barType == "FORECAST_OVERLAY" }.centerX,
            0.01f,
        )
    }

    @Test
    fun renderGraph_todayShowsBarTypeTODAY() {
        val feb02 = LocalDate.of(2026, 2, 2)
        val days = listOf(
            DailyForecastGraphRenderer.DayData(
                date = feb02,
                label = "Today",
                solidLineHigh = 68f,
                solidLineLow = 48f,
                isToday = true,
            ),
        )

        val bars = render(days)

        assertTrue(
            "Expected TODAY bar for today",
            bars.any { it.date == feb02 && it.barType == "TODAY" },
        )
    }

    @Test
    fun renderGraph_todayMissingForecastLow_drawsObservedBarAndSkipsTodayForecastBar() {
        val dec07 = LocalDate.of(2026, 12, 7)
        val days = listOf(
            DailyForecastGraphRenderer.DayData(
                date = dec07,
                label = "Today",
                solidLineHigh = 59.3f,
                solidLineLow = 38.8f,
                dashedLineHigh = 59.0f,
                dashedLineLow = null,
                isToday = true,
            ),
        )

        val bars = render(days)
        println("today missing forecast low bars=${bars.map { "${it.barType} y=${it.highY}..${it.lowY}" }}")

        assertTrue("observed thermostat still draws", bars.any { it.date == dec07 && it.barType == "TODAY" })
        assertTrue("incomplete forecast bar does not borrow observed solidLineLow", bars.none { it.barType == "TODAY_FORECAST" })
    }

    @Test
    fun today_singleMode_forecastLeftOfThermostat_snapshotRight() {
        // Three-bar flip: in single-source mode, today's live forecast bar sits RIGHT of
        // the observed thermostat and the yesterday-snapshot sits LEFT.
        val today = LocalDate.of(2026, 2, 2)
        val days = listOf(
            DailyForecastGraphRenderer.DayData(
                date = today,
                label = "Today",
                isToday = true,
                solidLineHigh = 68f,
                solidLineLow = 48f,
                dashedLineHigh = 70f,
                dashedLineLow = 47f,
                snapshotHigh = 72f,
                snapshotLow = 46f,
            ),
        )

        val bars = render(days).filter { it.date == today }
        val thermostat = bars.single { it.barType == "TODAY" }
        val forecast = bars.single { it.barType == "TODAY_FORECAST" }
        val snapshot = bars.single { it.barType == "TODAY_SNAPSHOT" }

        assertTrue(
            "Today yellow snapshot must sit LEFT of thermostat (snapshot.x=${snapshot.centerX}, thermostat.x=${thermostat.centerX})",
            snapshot.centerX < thermostat.centerX,
        )
        assertTrue(
            "Today forecast must sit RIGHT of thermostat (forecast.x=${forecast.centerX}, thermostat.x=${thermostat.centerX})",
            forecast.centerX > thermostat.centerX,
        )
    }

    @Test
    fun today_thermostat_spansDownToForecastLow_whenNoActualLowObserved() {
        // Regression (Open-Meteo): with no daily_history row the low used to collapse to
        // the current temp, leaving the thermostat a zero-length dot and painting the
        // label red as a fake "settled actual". The forecast low now stands in, so the
        // TODAY bar must span from the mercury level down to the forecast low.
        val today = LocalDate.of(2026, 2, 2)
        val days = listOf(
            DailyForecastGraphRenderer.DayData(
                date = today,
                label = "Today",
                isToday = true,
                solidLineHigh = 72.3f,
                solidLineLow = 57.5f, // forecast stand-in (dashed low is also 57.5)
                dashedLineHigh = 73f,
                dashedLineLow = 57.5f,
                todayHasActualLow = false,
                nowHour = 16,
            ),
        )

        val bars = render(days).filter { it.date == today }
        val thermostat = bars.single { it.barType == "TODAY" }
        val forecast = bars.single { it.barType == "TODAY_FORECAST" }

        assertTrue(
            "Thermostat must graphically span downward (highY=${thermostat.highY}, lowY=${thermostat.lowY})",
            thermostat.lowY > thermostat.highY + 10f,
        )
        assertEquals(
            "Thermostat bottom must sit at the forecast-low Y (same temp as forecast bar bottom)",
            forecast.lowY,
            thermostat.lowY,
            0.5f,
        )
    }

    @Test
    fun standInBars_areDashed_onlyWhenFlagged() {
        // Borrowed previous-site history (past day) and a >48h-old snapshot (today) are stand-ins,
        // drawn dashed (StandInBarStyle); normal history and snapshot bars stay solid.
        val today = LocalDate.of(2026, 2, 2)
        fun days(flagged: Boolean) = listOf(
            DailyForecastGraphRenderer.DayData(
                date = today.minusDays(1), label = "Sun", solidLineHigh = 61f, solidLineLow = 45f,
                isPast = true, actualsFromOtherSite = flagged,
            ),
            DailyForecastGraphRenderer.DayData(
                date = today, label = "Today", isToday = true, solidLineHigh = 50f, solidLineLow = 46f,
                dashedLineHigh = 58f, dashedLineLow = 50f, snapshotHigh = 57f, snapshotLow = 46f,
                snapshotIsStale = flagged,
            ),
        )
        val flagged = render(days(true))
        assertTrue(flagged.single { it.barType == "HISTORY" }.dashed)
        assertTrue(flagged.single { it.barType == "TODAY_SNAPSHOT" }.dashed)
        assertFalse(flagged.single { it.barType == "TODAY" }.dashed)
        val plain = render(days(false))
        assertFalse(plain.single { it.barType == "HISTORY" }.dashed)
        assertFalse(plain.single { it.barType == "TODAY_SNAPSHOT" }.dashed)
    }

    @Test
    fun today_thermostat_bulbAtBottom_whenCurrentTempBelowStandInLow() {
        // Regression (Pixel 7 Pro, 2026-09-25 06:08, Open-Meteo): pre-dawn current temp 45.7
        // was already under the forecast-low stand-in 50.3. The TODAY line ran from the current
        // temp UP to the "low", so the bulb (drawn at lowY) sat on top of the mercury.
        val today = LocalDate.of(2026, 2, 2)
        val days = listOf(
            DailyForecastGraphRenderer.DayData(
                date = today,
                label = "Today",
                isToday = true,
                solidLineHigh = 45.7f, // current temp
                solidLineLow = 50.3f, // forecast stand-in, warmer than now
                dashedLineHigh = 57.9f,
                dashedLineLow = 50.3f,
                todayHasActualLow = false,
                nowHour = 6,
            ),
        )

        val bars = render(days).filter { it.date == today }
        val thermostat = bars.single { it.barType == "TODAY" }
        val forecast = bars.single { it.barType == "TODAY_FORECAST" }

        assertTrue(
            "Bulb end (lowY) must be at or below the mercury top " +
                "(highY=${thermostat.highY}, lowY=${thermostat.lowY})",
            thermostat.lowY > thermostat.highY,
        )
        assertTrue(
            "Mercury top is the current temp, colder than the forecast low " +
                "(thermostat.highY=${thermostat.highY}, forecast.lowY=${forecast.lowY})",
            thermostat.highY > forecast.lowY,
        )
    }

    @Test
    fun today_thermostat_bottomReachesDeeperThanForecastBar_whenActualLowIsColder() {
        // When a genuine observed low exists and is colder than the forecast low, the
        // thermostat bottom must extend past the forecast comparison bar's bottom.
        val today = LocalDate.of(2026, 2, 2)
        val days = listOf(
            DailyForecastGraphRenderer.DayData(
                date = today,
                label = "Today",
                isToday = true,
                solidLineHigh = 72.3f,
                solidLineLow = 50f, // observed actual low, colder than forecast 57.5
                dashedLineHigh = 73f,
                dashedLineLow = 57.5f,
                todayHasActualLow = true,
                nowHour = 16,
            ),
        )

        val bars = render(days).filter { it.date == today }
        val thermostat = bars.single { it.barType == "TODAY" }
        val forecast = bars.single { it.barType == "TODAY_FORECAST" }

        assertTrue(
            "Actual low is colder → thermostat bottom below forecast bar bottom " +
                "(thermostat.lowY=${thermostat.lowY}, forecast.lowY=${forecast.lowY})",
            thermostat.lowY > forecast.lowY + 1f,
        )
    }


    @Test
    fun renderGraph_historyShowsBarTypeHISTORY() {
        val feb01 = LocalDate.of(2026, 2, 1)
        val days = listOf(
            DailyForecastGraphRenderer.DayData(
                date = feb01,
                label = "Sat",
                solidLineHigh = 65f,
                solidLineLow = 45f,
                isPast = true,
            ),
        )

        val bars = render(days)

        assertTrue(
            "Expected HISTORY bar for past day",
            bars.any { it.date == feb01 && it.barType == "HISTORY" },
        )
    }

    @Test
    fun renderGraph_futureShowsBarTypeFUTURE() {
        val feb03 = LocalDate.of(2026, 2, 3)
        val days = listOf(
            DailyForecastGraphRenderer.DayData(
                date = feb03,
                label = "Mon",
                solidLineHigh = 70f,
                solidLineLow = 50f,
            ),
        )

        val bars = render(days)

        assertTrue(
            "Expected FUTURE bar for future day",
            bars.any { it.date == feb03 && it.barType == "FUTURE" },
        )
    }

    @Test
    fun renderGraph_forecastOverlayY_coversWiderRangeForPastDay() {
        val pastDay = LocalDate.of(2026, 2, 1)
        val days = listOf(
            DailyForecastGraphRenderer.DayData(
                date = pastDay,
                label = "Sat",
                solidLineHigh = 65f,
                solidLineLow = 45f,
                isPast = true,
                dashedLineHigh = 70f,
                dashedLineLow = 40f,
            ),
        )

        val bars = render(days)

        val history = bars.single { it.barType == "HISTORY" }
        val forecast = bars.single { it.barType == "FORECAST_OVERLAY" }

        assertTrue(
            "Forecast overlay should start higher than history bar on graph (smaller Y)",
            forecast.highY < history.highY,
        )
        assertTrue(
            "Forecast overlay should end lower than history bar on graph (larger Y)",
            forecast.lowY > history.lowY,
        )
    }

    @Test
    fun renderGraph_placesRainLabelAboveHighWhenRoomExists() {
        // Use a dummy day with high=100 to push the graph scale up,
        // so the 70f day has more headroom below the header.
        val labels = renderRainLabels(
            days = listOf(
                DailyForecastGraphRenderer.DayData(
                    date = LocalDate.of(2026, 2, 2),
                    label = "Sun",
                    solidLineHigh = 100f,
                    solidLineLow = 80f,
                ),
                DailyForecastGraphRenderer.DayData(
                    date = LocalDate.of(2026, 2, 3),
                    label = "Mon",
                    solidLineHigh = 70f,
                    solidLineLow = 50f,
                    rainData = DailyForecastGraphRenderer.RainLabelData(dailyRainLabelText = "65%"),
                ),
            ),
            widthPx = 800,
            heightPx = 500,
            numColumns = 4
        )

        assertEquals("Rain label should be shown when room exists", 1, labels.size)
        assertEquals("ABOVE_HIGH", labels.first().placement)
    }

    @Test
    fun renderGraph_drawsRainLabelInHeaderSpaceWhenHighTempIsNearTop() {
        // At 100px height, high temp at 100f is forced to graphTop (54px).
        // The rain label sits around 20-30px from top. With topMargin = graphTop * 0.2f (~11px),
        // the label fits in the header space above the graph area.
        val labels = renderRainLabels(
            days = listOf(
                DailyForecastGraphRenderer.DayData(
                    date = LocalDate.of(2026, 2, 3),
                    label = "Mon",
                    solidLineHigh = 100f,
                    solidLineLow = 50f,
                    rainData = DailyForecastGraphRenderer.RainLabelData(dailyRainLabelText = "65%"),
                ),
            ),
            widthPx = 800,
            heightPx = 100,
        )

        assertEquals("Rain label should be drawn in header space", 1, labels.size)
        assertEquals("65%", labels.first().text)
    }

    @Test
    fun renderGraph_placesRainLabelAboveHighWhenThereIsRoom() {
        val labels = renderRainLabels(
            days = listOf(
                DailyForecastGraphRenderer.DayData(
                    date = LocalDate.of(2026, 2, 2),
                    label = "Sun",
                    solidLineHigh = 150f,
                    solidLineLow = 32f,
                ),
                DailyForecastGraphRenderer.DayData(
                    date = LocalDate.of(2026, 2, 3),
                    label = "Mon",
                    solidLineHigh = 70f,
                    solidLineLow = 50f,
                    rainData = DailyForecastGraphRenderer.RainLabelData(dailyRainLabelText = "65%"),
                ),
            ),
            widthPx = 500,
            heightPx = 500,
        )

        assertEquals(1, labels.size)
        assertEquals("ABOVE_HIGH", labels.first().placement)
        assertEquals("65%", labels.first().text)
        assertTrue(
            "Rain label should sit near the high-temp label (allowing slight overlap for visual tightness). Label=${labels.first()}",
            labels.first().bottomY >= labels.first().anchorTopY - 2f,
        )
    }

    @Test
    fun renderGraph_rainLabelDoesNotOverlapHighLabelInCompressedLayout() {
        val labels = renderRainLabels(
            days = listOf(
                DailyForecastGraphRenderer.DayData(
                    date = LocalDate.of(2026, 2, 3),
                    label = "Mon",
                    solidLineHigh = 100f,
                    solidLineLow = 72f,
                    rainData = DailyForecastGraphRenderer.RainLabelData(dailyRainLabelText = "65%"),
                ),
                DailyForecastGraphRenderer.DayData(
                    date = LocalDate.of(2026, 2, 4),
                    label = "Tue",
                    solidLineHigh = 78f,
                    solidLineLow = 22f,
                ),
            ),
            widthPx = 500,
            heightPx = 100,
        )

        labels.forEach { label ->
            assertTrue(
                "Rain label should be near the high-temp label. Label=$label",
                label.bottomY >= label.anchorTopY - 2f,
            )
        }
    }

    @Test
    fun renderGraph_rainLabelIsDrawnAboveHighWhenTopSpaceIsTight() {
        val labels = renderRainLabels(
            days = listOf(
                DailyForecastGraphRenderer.DayData(
                    date = LocalDate.of(2026, 2, 3),
                    label = "Mon",
                    solidLineHigh = 100f,
                    solidLineLow = 72f,
                    rainData = DailyForecastGraphRenderer.RainLabelData(dailyRainLabelText = "65%"),
                ),
            ),
            widthPx = 500,
            heightPx = 100,
        )

        assertTrue(
            "Rain label should be drawn above high when header space is available. size=${labels.size}",
            labels.isNotEmpty()
        )
        assertEquals("ABOVE_HIGH", labels.first().placement)
    }

    @Test
    fun renderGraph_dailyRainLabelDrawsEvenWhenAboveHighTopMarginFails() {
        val labels = renderRainLabels(
            days = listOf(
                DailyForecastGraphRenderer.DayData(
                    date = LocalDate.of(2026, 2, 3),
                    label = "Mon",
                    solidLineHigh = 100f,
                    solidLineLow = 72f,
                    rainData = DailyForecastGraphRenderer.RainLabelData(
                        dailyPrecipProbability = 100,
                        dailyRainLabelText = "100%",
                    ),
                ),
            ),
            widthPx = 800,
            heightPx = 40,
        )

        assertEquals("Daily rain label should be drawn even when it breaches the top margin", 1, labels.size)
        assertEquals("ABOVE_HIGH", labels.first().placement)
        assertTrue(
            "Fixture should exercise the forced path where the label top is above the preferred margin. Label=${labels.first()}",
            labels.first().topY < 10f,
        )
    }

    @Test
    fun renderGraph_headerDrawsAfterDailyRainLabels() {
        val events = mutableListOf<String>()
        val day = DailyForecastGraphRenderer.DayData(
            date = LocalDate.of(2026, 2, 3),
            label = "Mon",
            solidLineHigh = 100f,
            solidLineLow = 72f,
            rainData = DailyForecastGraphRenderer.RainLabelData(
                dailyPrecipProbability = 100,
                dailyRainLabelText = "100%",
            ),
        )

        runBlocking {
            DailyForecastGraphRenderer.renderGraph(
                context = context,
                days = listOf(day),
                widthPx = 500,
                heightPx = 40,
                headerData = DailyForecastGraphRenderer.HeaderRenderData(dateText = "Mon", dateLeftFraction = headerDateLeft),
                onRainLabelDrawn = { events.add("rain") },
                onHeaderDrawn = { events.add("header") }, useCelsius = false,
            )
        }

        assertEquals(listOf("rain", "header"), events)
    }

    @Test
    fun renderGraph_headerDateRemainsWhenDailyRainLabelDoesNotOverlap() {
        val headerDraws = renderHeaderDraws(
            days = listOf(
                DailyForecastGraphRenderer.DayData(
                    date = LocalDate.of(2026, 2, 3),
                    label = "Mon",
                    solidLineHigh = 70f,
                    solidLineLow = 50f,
                ),
            ),
        )

        assertEquals(1, headerDraws.size)
        assertEquals("Mon", headerDraws.first().dateText)
        assertFalse(headerDraws.first().dateSuppressedForRainOverlap)
    }

    @Test
    fun headerRainOverlapDetection_ignoresSmallPaddedIntersection() {
        val density = context.resources.displayMetrics.density
        val dateBounds = android.graphics.RectF(100f, 0f, 180f, 24f)
        val rainBounds = android.graphics.RectF(120f, 21f, 160f, 40f)

        assertFalse(
            DailyForecastGraphRenderer.hasMeaningfulHeaderRainOverlap(
                dateBounds = dateBounds,
                rainBounds = rainBounds,
                density = density,
            ),
        )
    }

    @Test
    fun renderGraph_headerDateIsOmittedWhenDailyRainLabelOverlaps() {
        val headerDraws = renderHeaderDraws(
            days = listOf(
                DailyForecastGraphRenderer.DayData(
                    date = LocalDate.of(2026, 2, 3),
                    label = "Mon",
                    solidLineHigh = 100f,
                    solidLineLow = 72f,
                    rainData = DailyForecastGraphRenderer.RainLabelData(
                        dailyPrecipProbability = 100,
                        dailyRainLabelText = "100000000000000000000000000000000000000000000000000000%",
                    ),
                ),
            ),
            widthPx = 800,
            heightPx = 40,
            headerData = DailyForecastGraphRenderer.HeaderRenderData(
                dateText = "Mon",
                dateLeftFraction = headerDateLeft,
                headerScale = 3f,
            ),
        )

        assertEquals(1, headerDraws.size)
        assertNull(headerDraws.first().dateText)
        assertTrue(headerDraws.first().dateSuppressedForRainOverlap)
    }

    @Test
    fun renderGraph_equalDayAndNightRainTextUsesDayBoundsForHeaderOverlap() {
        val sameLabel = "100000000000000000000000000000000000000000000000000000%"
        val headerDraws = renderHeaderDraws(
            days = listOf(
                DailyForecastGraphRenderer.DayData(
                    date = LocalDate.of(2026, 2, 3),
                    label = "Mon",
                    solidLineHigh = 100f,
                    solidLineLow = 72f,
                    rainData = DailyForecastGraphRenderer.RainLabelData(
                        dailyPrecipProbability = 100,
                        nighttimePrecipProbability = 100,
                        dailyRainLabelText = sameLabel,
                        nightRainLabelText = sameLabel,
                    ),
                ),
            ),
            widthPx = 800,
            heightPx = 200,
            headerData = DailyForecastGraphRenderer.HeaderRenderData(
                dateText = "Mon",
                dateLeftFraction = headerDateLeft,
                headerScale = 6f,
            ),
        )

        assertEquals(1, headerDraws.size)
        assertNull(headerDraws.first().dateText)
        assertTrue(headerDraws.first().dateSuppressedForRainOverlap)
    }

    @Test
    fun renderGraph_nightRainLabelDoesNotSuppressHeaderDate() {
        val headerDraws = renderHeaderDraws(
            days = listOf(
                DailyForecastGraphRenderer.DayData(
                    date = LocalDate.of(2026, 2, 3),
                    label = "Mon",
                    solidLineHigh = 70f,
                    solidLineLow = 50f,
                    rainData = DailyForecastGraphRenderer.RainLabelData(
                        nighttimePrecipProbability = 100,
                        nightRainLabelText = "100%",
                    ),
                ),
            ),
            widthPx = 500,
            heightPx = 200,
        )

        assertEquals(1, headerDraws.size)
        assertEquals("Mon", headerDraws.first().dateText)
        assertFalse(headerDraws.first().dateSuppressedForRainOverlap)
    }

    @Test
    fun renderGraph_nightRainLabelDrawsBelowLowTemperature() {
        val labels = renderRainLabels(
            days = listOf(
                DailyForecastGraphRenderer.DayData(
                    date = LocalDate.of(2026, 2, 3),
                    label = "Mon",
                    solidLineHigh = 70f,
                    solidLineLow = 50f,
                    rainData = DailyForecastGraphRenderer.RainLabelData(nighttimePrecipProbability = 65, nightRainLabelText = "65%"),
                ),
                DailyForecastGraphRenderer.DayData(
                    date = LocalDate.of(2026, 2, 4),
                    label = "Tue",
                    solidLineHigh = 65f,
                    solidLineLow = 20f,
                ),
            ),
            widthPx = 800,
            heightPx = 500,
        )

        assertEquals(1, labels.size)
        assertEquals("NIGHT_SHIFTED_LEFT", labels.first().placement)
        assertEquals("65%", labels.first().text)
    }

    @Test
    fun renderGraph_nightRainLabelIsCentredBetweenColumnsWhenNothingIsInTheWay() {
        // 2026-10-17 Fold 4: "20%" drew ~2 dp right of the Mon/Tue gap from blind offsets. With no
        // obstacle in the way (Robolectric text measures 0 wide) it must sit exactly midway between
        // the two day labels' centres.
        val rain = mutableListOf<DailyForecastGraphRenderer.DailyRainLabelPlacement>()
        val dayLabels = mutableListOf<DailyForecastGraphRenderer.DayLabelDrawnDebug>()
        runBlocking {
            DailyForecastGraphRenderer.renderGraph(
                context = context,
                days = listOf(
                    DailyForecastGraphRenderer.DayData(
                        date = LocalDate.of(2026, 10, 19),
                        label = "Mon",
                        solidLineHigh = 66f,
                        solidLineLow = 54f,
                        rainData = DailyForecastGraphRenderer.RainLabelData(nighttimePrecipProbability = 20, nightRainLabelText = "20%"),
                    ),
                    DailyForecastGraphRenderer.DayData(
                        date = LocalDate.of(2026, 10, 20),
                        label = "Tue",
                        solidLineHigh = 68f,
                        solidLineLow = 51f,
                    ),
                ),
                widthPx = 800,
                heightPx = 500,
                onRainLabelDrawn = { rain.add(it) },
                onDayLabelDrawn = { dayLabels.add(it) },
                useCelsius = false,
            )
        }
        val night = rain.single { it.kind == DailyForecastGraphRenderer.RainLabelKind.NIGHT }
        val mon = dayLabels.single { it.text == "Mon" }.centerX
        val tue = dayLabels.single { it.text == "Tue" }.centerX
        assertEquals((mon + tue) / 2f, night.centerX, 0.01f)
    }

    @Test
    fun renderGraph_nightRainLabelIsDrawnWhenDayRainLabelExists() {
        val labels = renderRainLabels(
            days = listOf(
                DailyForecastGraphRenderer.DayData(
                    date = LocalDate.of(2026, 2, 2),
                    label = "Sun",
                    solidLineHigh = 150f,
                    solidLineLow = 32f,
                ),
                DailyForecastGraphRenderer.DayData(
                    date = LocalDate.of(2026, 2, 3),
                    label = "Mon",
                    solidLineHigh = 70f,
                    solidLineLow = 50f,
                    rainData = DailyForecastGraphRenderer.RainLabelData(dailyRainLabelText = "30%", nighttimePrecipProbability = 65, nightRainLabelText = "65%"),
                ),
                DailyForecastGraphRenderer.DayData(
                    date = LocalDate.of(2026, 2, 4),
                    label = "Tue",
                    solidLineHigh = 65f,
                    solidLineLow = 45f,
                ),
            ),
            widthPx = 800,
            heightPx = 500,
        )

        assertEquals(2, labels.size)
        assertTrue(labels.any { it.placement == "ABOVE_HIGH" && it.text == "30%" })
        assertTrue(labels.any { it.placement == "NIGHT_SHIFTED_LEFT" && it.text == "65%" })
    }

    @Test
    fun renderGraph_nightRainLabelFallsBackWhenBaselinesEqual() {
        val labels = renderRainLabels(
            days = listOf(
                DailyForecastGraphRenderer.DayData(
                    date = LocalDate.of(2026, 2, 3),
                    label = "Mon",
                    solidLineHigh = 70f,
                    solidLineLow = 50f,
                    rainData = DailyForecastGraphRenderer.RainLabelData(nighttimePrecipProbability = 65, nightRainLabelText = "65%"),
                ),
                DailyForecastGraphRenderer.DayData(
                    date = LocalDate.of(2026, 2, 4),
                    label = "Tue",
                    solidLineHigh = 65f,
                    solidLineLow = 50f,
                ),
            ),
            widthPx = 800,
            heightPx = 500,
        )

        assertEquals(1, labels.size)
        assertEquals("NIGHT_SHIFTED_LEFT", labels.first().placement)
    }

    @Test
    fun renderGraph_nightRainLabelInterstitialAnchorsBelowHigherLabel() {
        val labels = renderRainLabels(
            days = listOf(
                DailyForecastGraphRenderer.DayData(
                    date = LocalDate.of(2026, 2, 3),
                    label = "Mon",
                    solidLineHigh = 70f,
                    solidLineLow = 30f,
                    rainData = DailyForecastGraphRenderer.RainLabelData(nighttimePrecipProbability = 65, nightRainLabelText = "65%"),
                ),
                DailyForecastGraphRenderer.DayData(
                    date = LocalDate.of(2026, 2, 4),
                    label = "Tue",
                    solidLineHigh = 65f,
                    solidLineLow = 55f,
                ),
            ),
            widthPx = 800,
            heightPx = 500,
        )

        assertEquals(1, labels.size)
        val label = labels.first()
        assertEquals("NIGHT_SHIFTED_LEFT", label.placement)
        assertTrue("Interstitial baseline should be near the higher (lower-Y) temp label", label.baselineY < label.anchorBaselineY + 50f)
    }

    @Test
    fun renderGraph_lastColumnNightRainLabelSlidesToTheCanvasEdge() {
        // Emulator 2026-11-18: Wed "60%" (last column) sat centred under Wed's low, 1.9 dp off Tue's "85%".
        val widthPx = 800
        val labels = renderRainLabels(
            days = listOf(
                DailyForecastGraphRenderer.DayData(
                    date = LocalDate.of(2026, 11, 24),
                    label = "Tue",
                    solidLineHigh = 56f,
                    solidLineLow = 44f,
                    rainData = DailyForecastGraphRenderer.RainLabelData(nighttimePrecipProbability = 85, nightRainLabelText = "85%"),
                ),
                DailyForecastGraphRenderer.DayData(
                    date = LocalDate.of(2026, 11, 25),
                    label = "Wed",
                    solidLineHigh = 61f,
                    solidLineLow = 52f,
                    rainData = DailyForecastGraphRenderer.RainLabelData(nighttimePrecipProbability = 60, nightRainLabelText = "60%"),
                ),
            ),
            widthPx = widthPx,
            heightPx = 500,
        )

        labels.forEach { println("night label: text=${it.text} placement=${it.placement} left=${it.leftX} centre=${it.centerX} right=${it.rightX}") }
        val tue = labels.single { it.text == "85%" }
        val wed = labels.single { it.text == "60%" }
        val edge = com.weatherwidget.shared.util.DailyRainLabels.RAIN_LABEL_EDGE_MARGIN_DP * context.resources.displayMetrics.density
        assertEquals("NIGHT_AT_EDGE", wed.placement)
        assertEquals("pushed to the edge margin", widthPx - edge, wed.rightX, 1f)
        // Wed's column centre is 3/4 of the width; the old fallback centred the label there.
        assertTrue("right of Wed's column centre", wed.centerX > widthPx * 0.75f + 10f)
        assertTrue("clear of Tue's night label", wed.leftX > tue.rightX)
    }

    @Test
    fun renderGraph_lastColumnNightRainLabelEdgeMarginIsScreenDpOnADownscaledBitmap() {
        // Fold 4, 2026-11-18: the bitmap is drawn at 0.33x and stretched to the widget; with the device
        // density alone the 4 dp edge margin showed as ~10 dp and "60%" stopped short of the edge.
        val widthPx = 800
        val scale = 0.33f
        val labels = renderRainLabels(
            days = listOf(
                DailyForecastGraphRenderer.DayData(
                    date = LocalDate.of(2026, 11, 24), label = "Tue", solidLineHigh = 56f, solidLineLow = 44f,
                    rainData = DailyForecastGraphRenderer.RainLabelData(nighttimePrecipProbability = 85, nightRainLabelText = "85%"),
                ),
                DailyForecastGraphRenderer.DayData(
                    date = LocalDate.of(2026, 11, 25), label = "Wed", solidLineHigh = 61f, solidLineLow = 52f,
                    rainData = DailyForecastGraphRenderer.RainLabelData(nighttimePrecipProbability = 60, nightRainLabelText = "60%"),
                ),
            ),
            widthPx = widthPx,
            heightPx = 500,
            bitmapScale = scale,
        )
        val wed = labels.single { it.text == "60%" }
        val density = context.resources.displayMetrics.density
        val margin = com.weatherwidget.shared.util.DailyRainLabels.RAIN_LABEL_EDGE_MARGIN_DP * density * scale
        println("downscaled night label: placement=${wed.placement} right=${wed.rightX} expectedRight=${widthPx - margin} density=$density")
        assertEquals("NIGHT_AT_EDGE", wed.placement)
        assertEquals("edge margin in screen dp", widthPx - margin, wed.rightX, 0.5f)
    }

    @Test
    fun renderGraph_nightRainLabelIsDrawnEvenWhenTooWide() {
        val labels = renderRainLabels(
            days = listOf(
                DailyForecastGraphRenderer.DayData(
                    date = LocalDate.of(2026, 2, 3),
                    label = "Mon",
                    solidLineHigh = 70f,
                    solidLineLow = 50f,
                    rainData = DailyForecastGraphRenderer.RainLabelData(nighttimePrecipProbability = 100, nightRainLabelText = "100000000000000000000000000000000000000000000000000000%"),
                ),
            ),
            widthPx = 40,
            heightPx = 500,
        )

        assertFalse("Rain label should NOT be skipped anymore just because it is too wide for the column", labels.isEmpty())
    }

    @Test
    fun renderGraph_dailyRainLabelIsDrawnEvenWhenTooWide() {
        val labels = renderRainLabels(
            days = listOf(
                DailyForecastGraphRenderer.DayData(
                    date = LocalDate.of(2026, 2, 3),
                    label = "Mon",
                    solidLineHigh = 70f,
                    solidLineLow = 50f,
                    rainData = DailyForecastGraphRenderer.RainLabelData(dailyRainLabelText = "1000000%"),
                ),
            ),
            widthPx = 40,
            heightPx = 500,
        )

        assertFalse("Daily rain label should NOT be skipped anymore even if it is too wide for the column", labels.isEmpty())
        assertEquals("1000000%", labels.first().text)
    }

    @Test
    fun renderGraph_rainLabelScaling_doesNotMutateSharedPaint() {
        val today = LocalDate.now()
        val targetDay = today.plusDays(5)
        
        val days = listOf(
            DailyForecastGraphRenderer.DayData(
                date = today,
                label = "Today",
                solidLineHigh = 150f,
                solidLineLow = 48f,
                isToday = true,
            ),
            DailyForecastGraphRenderer.DayData(
                date = targetDay,
                label = "Mon",
                solidLineHigh = 70f,
                solidLineLow = 50f,
                rainData = DailyForecastGraphRenderer.RainLabelData(dailyRainLabelText = "39%", dailyPrecipProbability = 39),
                daysFromToday = 5
            ),
        )

        val width = 1000
        val height = 1000
        DailyGraphPaintCache.clearForTesting()
        runBlocking {
            DailyForecastGraphRenderer.renderGraph(context, listOf(DailyForecastGraphRenderer.DayData(date = today, label = "X", solidLineHigh = 0f, solidLineLow = 0f)), width, height, useCelsius = false)
        }
        val caches = DailyGraphPaintCache.entriesForTesting()
        assertTrue("paintCaches should have at least one entry after warmup render", caches.isNotEmpty())
        val paintSet = caches.first().set
        assertNotNull(paintSet)
        val rainPaint = paintSet.rainTextPaint
        
        var sizeDuringFirstRender: Float = 0f
        var sizeDuringSecondRender: Float = 0f
        var firstRenderCallbackFired = false
        var secondRenderCallbackFired = false

        runBlocking {
            DailyForecastGraphRenderer.renderGraph(
                context = context,
                days = days,
                widthPx = width,
                heightPx = height,
                onRainLabelDrawn = {
                    firstRenderCallbackFired = true
                    sizeDuringFirstRender = rainPaint.textSize
                    
                    runBlocking {
                        DailyForecastGraphRenderer.renderGraph(
                            context = context,
                            days = days,
                            widthPx = width,
                            heightPx = height,
                            onRainLabelDrawn = {
                                secondRenderCallbackFired = true
                                sizeDuringSecondRender = rainPaint.textSize
                            }, useCelsius = false
                        )
                    }
                },
                useCelsius = false,
            )
        }

        assertTrue("First render callback should have fired", firstRenderCallbackFired)
        assertTrue("Second render callback should have fired", secondRenderCallbackFired)
        assertEquals("Second render should have the SAME base text size as first", sizeDuringFirstRender, sizeDuringSecondRender, 0.01f)
    }

    @Test
    fun renderGraph_withPartialData_rendersWithoutCrash() {
        val days = listOf(
            DailyForecastGraphRenderer.DayData(
                date = LocalDate.now(),
                label = "Mon",
                solidLineHigh = null,
                solidLineLow = null,
            ),
        )
        runBlocking {
            DailyForecastGraphRenderer.renderGraph(context, days, 500, 300, useCelsius = false)
        }
    }

    @Test
    fun renderGraph_withUndersizedHeight_keepsBarGeometryNonInverted() {
        val day = LocalDate.of(2026, 2, 3)
        val bars = render(
            days = listOf(
                DailyForecastGraphRenderer.DayData(
                    date = day,
                    label = "Mon",
                    solidLineHigh = 70f,
                    solidLineLow = 50f,
                ),
            ),
            widthPx = 500,
            heightPx = 100,
        )

        val futureBar = bars.single { it.date == day && it.barType == "FUTURE" }
        assertTrue(
            "Expected highY to remain above lowY after undersized layout clamp. bar=$futureBar",
            futureBar.highY < futureBar.lowY,
        )
    }

    @Test
    fun renderGraph_historyMixedIcon_drawsActualRangeSolidRed() {
        val feb01 = LocalDate.of(2026, 2, 1)
        val day = DailyForecastGraphRenderer.DayData(
            date = feb01,
            label = "Sat",
            solidLineHigh = 65f,
            solidLineLow = 45f,
            isPast = true,
            isMixed = true,
        )

        val bars = render(listOf(day))
        assertTrue(bars.any { it.barType == "HISTORY" })
    }

    @Test
    fun renderGraph_multipleBarTypes_allFired() {
        val feb01 = LocalDate.of(2026, 2, 1)
        val feb02 = LocalDate.of(2026, 2, 2)
        val feb03 = LocalDate.of(2026, 2, 3)
        val days = listOf(
            DailyForecastGraphRenderer.DayData(date = feb01, label = "Sat", solidLineHigh = 60f, solidLineLow = 40f, isPast = true),
            DailyForecastGraphRenderer.DayData(date = feb02, label = "Today", solidLineHigh = 65f, solidLineLow = 45f, isToday = true),
            DailyForecastGraphRenderer.DayData(date = feb03, label = "Mon", solidLineHigh = 70f, solidLineLow = 50f),
        )

        val bars = render(days)
        assertTrue(bars.any { it.barType == "HISTORY" })
        assertTrue(bars.any { it.barType == "TODAY" })
        assertTrue(bars.any { it.barType == "FUTURE" })
    }

    @Test
    fun renderGraph_clampsOutOfRangeColumnIndex() {
        val today = LocalDate.of(2026, 2, 2)
        val days = listOf(
            DailyForecastGraphRenderer.DayData(
                date = today,
                label = "Far",
                solidLineHigh = 70f,
                solidLineLow = 50f,
                columnIndex = 99,
            ),
        )
        val widthPx = 500
        val heightPx = 200
        val results = mutableListOf<DailyForecastGraphRenderer.BarDrawnDebug>()
        runBlocking {
            DailyForecastGraphRenderer.renderGraph(
                context = context,
                days = days,
                widthPx = widthPx,
                heightPx = heightPx,
                numColumns = 5,
                onBarDrawn = { results.add(it) }, useCelsius = false,
            )
        }
        assertTrue("Should have drawn a bar even with out-of-range columnIndex", results.isNotEmpty())
        val bar = results.first()
        assertTrue(
            "centerX (${bar.centerX}) should be clamped within [0, $widthPx]",
            bar.centerX in 0f..widthPx.toFloat(),
        )
    }

    @Test
    fun renderGraph_clampedColumnParticipatesInResolvedNeighborTopology() {
        fun anchorWithRightColumn(rightColumn: Int): Float {
            val leftDate = LocalDate.of(2026, 2, 3)
            val labels = renderRainLabels(
                days = listOf(
                    DailyForecastGraphRenderer.DayData(
                        date = leftDate,
                        label = "Mon",
                        solidLineHigh = 70f,
                        solidLineLow = 20f,
                        columnIndex = 3,
                        rainData = DailyForecastGraphRenderer.RainLabelData(
                            nighttimePrecipProbability = 65,
                            nightRainLabelText = "65%",
                        ),
                    ),
                    DailyForecastGraphRenderer.DayData(
                        date = leftDate.plusDays(1),
                        label = "Tue",
                        solidLineHigh = 70f,
                        solidLineLow = 50f,
                        columnIndex = rightColumn,
                    ),
                ),
                widthPx = 500,
                heightPx = 400,
                numColumns = 5,
            )
            return labels.single {
                it.date == leftDate &&
                    it.kind == DailyForecastGraphRenderer.RainLabelKind.NIGHT
            }.anchorBaselineY
        }

        assertEquals(anchorWithRightColumn(4), anchorWithRightColumn(99), 0.01f)
    }

    @Test
    fun renderGraph_duplicateResolvedColumnsDrawOnlyFirstDay() {
        val firstDate = LocalDate.of(2026, 2, 2)
        val bars =
            render(
                days =
                    listOf(
                        DailyForecastGraphRenderer.DayData(
                            date = firstDate,
                            label = "Mon",
                            solidLineHigh = 70f,
                            solidLineLow = 50f,
                            columnIndex = 4,
                        ),
                        DailyForecastGraphRenderer.DayData(
                            date = firstDate.plusDays(1),
                            label = "Tue",
                            solidLineHigh = 75f,
                            solidLineLow = 55f,
                            columnIndex = 99,
                        ),
                    ),
                widthPx = 500,
                heightPx = 400,
                numColumns = 5,
            )

        assertEquals(listOf(firstDate), bars.map { it.date }.distinct())
    }

    @Test
    fun renderGraph_nonFiniteLabelInputsDoNotAbortRender() {
        val today = LocalDate.of(2026, 2, 2)
        val bars = mutableListOf<DailyForecastGraphRenderer.BarDrawnDebug>()
        val days = listOf(
            DailyForecastGraphRenderer.DayData(
                date = today,
                label = "Today",
                solidLineHigh = Float.NaN,
                solidLineLow = 50f,
                bottomStackLow = Float.NaN,
                isToday = true,
            ),
            DailyForecastGraphRenderer.DayData(
                date = today.plusDays(1),
                label = "Mon",
                solidLineHigh = 70f,
                solidLineLow = 50f,
                bottomStackLow = Float.POSITIVE_INFINITY,
                dashedLineHigh = Float.NEGATIVE_INFINITY,
                dashedLineLow = Float.NaN,
                snapshotHigh = Float.POSITIVE_INFINITY,
                snapshotLow = Float.NEGATIVE_INFINITY,
                ghostLineHigh = Float.NaN,
            ),
        )

        val result = runBlocking {
            DailyForecastGraphRenderer.renderGraph(
                context = context,
                days = days,
                widthPx = 500,
                heightPx = 300,
                onBarDrawn = bars::add,
                useCelsius = false,
            )
        }

        assertNotNull(result)
        assertTrue(bars.isNotEmpty())
        assertTrue(
            "Normalized overlays must not emit non-finite geometry: $bars",
            bars.all { it.highY.isFinite() && it.lowY.isFinite() && it.centerX.isFinite() },
        )
    }

    @Test
    fun renderGraph_paintCacheLruRetainsPriorEntries() {
        val today = LocalDate.of(2026, 2, 2)
        val days = listOf(
            DailyForecastGraphRenderer.DayData(date = today, label = "X", solidLineHigh = 70f, solidLineLow = 50f),
        )
        val width = 400
        val height = 200

        DailyGraphPaintCache.clearForTesting()

        runBlocking { DailyForecastGraphRenderer.renderGraph(context, days, width, height, bitmapScale = 1.0f, useCelsius = false) }
        val cachesAfter1 = DailyGraphPaintCache.entriesForTesting()
        assertEquals("First render should add one cache entry", 1, cachesAfter1.size)
        val firstSet = cachesAfter1.first().set

        runBlocking { DailyForecastGraphRenderer.renderGraph(context, days, width, height, bitmapScale = 0.8f, useCelsius = false) }
        runBlocking { DailyForecastGraphRenderer.renderGraph(context, days, width, height, bitmapScale = 0.6f, useCelsius = false) }

        val cachesAfter3 = DailyGraphPaintCache.entriesForTesting()
        assertEquals("LRU should hold exactly 3 entries after 3 distinct renders", 3, cachesAfter3.size)
        val setsRetained = cachesAfter3.map { it.set }
        assertTrue(
            "PaintSet from the first render should still live in the LRU",
            setsRetained.any { it === firstSet },
        )

        runBlocking { DailyForecastGraphRenderer.renderGraph(context, days, width, height, bitmapScale = 1.0f, useCelsius = false) }
        val cachesAfter4 = DailyGraphPaintCache.entriesForTesting()
        assertEquals("Re-rendering at a cached scale must not grow the LRU past 3", 3, cachesAfter4.size)
    }

    @Test
    fun renderGraph_mixedBarWithCompressedHeight_doesNotCrash() {
        val today = LocalDate.of(2026, 2, 2)
        val days = listOf(
            DailyForecastGraphRenderer.DayData(
                date = today,
                label = "Mix",
                solidLineHigh = 50f,
                solidLineLow = 50f,
                isMixed = true,
                iconRes = R.drawable.ic_weather_partly_cloudy,
            ),
        )
        val results = mutableListOf<DailyForecastGraphRenderer.BarDrawnDebug>()
        val bitmap = runBlocking {
            DailyForecastGraphRenderer.renderGraph(
                context = context,
                days = days,
                widthPx = 100,
                heightPx = 80,
                onBarDrawn = { results.add(it) }, useCelsius = false,
            )
        }
        assertNotNull("renderGraph must produce a bitmap when mixed bar height collapses to <= 1px", bitmap)
        assertEquals("Exactly one primary-bar callback should fire for the day", 1, results.size)
    }

    @Test
    fun snapshotBar_usesAdaptiveColor() {
        val date = LocalDate.of(2026, 2, 3)
        // Solid rain icon
        val snapshotIconRes = R.drawable.ic_weather_rain
        
        val days = listOf(
            DailyForecastGraphRenderer.DayData(
                date = date,
                label = "Today",
                solidLineHigh = 80f,
                solidLineLow = 60f,
                isToday = true,
                snapshotHigh = 75f,
                snapshotLow = 65f,
                snapshotIconRes = snapshotIconRes
            )
        )

        val results = render(days)
        val snapshotBar = results.find { it.barType == "TODAY_SNAPSHOT" }
        assertNotNull("Snapshot bar should be drawn", snapshotBar)
        
        // Since snapshotIconRes is solid rain, it should use FORECAST_RAINY (blue),
        // not the default yellow snapshot color.
        assertEquals(WeatherConditionColors.FORECAST_RAINY, snapshotBar!!.color)
    }

    @Test
    fun snapshotBar_mixedCondition_usesYellowTop() {
        val date = LocalDate.of(2026, 2, 3)
        // Mixed icon
        val snapshotIconRes = R.drawable.ic_weather_partly_cloudy_chance_rain
        
        val days = listOf(
            DailyForecastGraphRenderer.DayData(
                date = date,
                label = "Today",
                solidLineHigh = 80f,
                solidLineLow = 60f,
                isToday = true,
                snapshotHigh = 75f,
                snapshotLow = 65f,
                snapshotIconRes = snapshotIconRes
            )
        )

        val results = render(days)
        val snapshotBar = results.find { it.barType == "TODAY_SNAPSHOT" }
        assertNotNull("Snapshot bar should be drawn", snapshotBar)
        
        // Since it's mixed, sCondColor becomes todaySnapshotYellowPaint.color
        val expectedYellow = 0xFFFFFF00.toInt()
        assertEquals(expectedYellow, snapshotBar!!.color)
        assertTrue("Snapshot bar should have adaptive segments", snapshotBar.adaptiveSegments)
    }

    @Test
    fun snapshotBar_cloudyCondition_keepsYellowBase() {
        val date = LocalDate.of(2026, 2, 3)
        // A cloudy snapshot condition (e.g. NWS "Mostly Cloudy") must keep the bright yellow
        // base — cloudiness is carried by the adaptive split's grey bottom segment. A grey base
        // used to render the whole bar as a solid-grey slab.
        val snapshotIconRes = R.drawable.ic_weather_mostly_cloudy

        val days = listOf(
            DailyForecastGraphRenderer.DayData(
                date = date,
                label = "Today",
                solidLineHigh = 80f,
                solidLineLow = 60f,
                isToday = true,
                snapshotHigh = 75f,
                snapshotLow = 65f,
                snapshotIconRes = snapshotIconRes
            )
        )

        val results = render(days)
        val snapshotBar = results.find { it.barType == "TODAY_SNAPSHOT" }
        assertNotNull("Snapshot bar should be drawn", snapshotBar)

        val expectedYellow = 0xFFFFFF00.toInt()
        assertEquals(expectedYellow, snapshotBar!!.color)
        assertNotEquals(WeatherConditionColors.FORECAST_CLOUDY, snapshotBar.color)
        assertTrue("Snapshot bar should have adaptive segments", snapshotBar.adaptiveSegments)
    }

    @Test
    fun futureDay_solidRain_rendersBlueColumn() {
        val date = LocalDate.of(2026, 10, 21)
        val rainDay = DailyForecastGraphRenderer.DayData(
            date = date,
            label = "Wed",
            solidLineHigh = 68f,
            solidLineLow = 51f,
            iconRes = R.drawable.ic_weather_rain,
            isSunny = false,
            isRainy = true,
            isMixed = false,
            isToday = false,
            isPast = false,
        )

        val results = render(listOf(rainDay))
        val futureBar = results.find { it.barType == "FUTURE" }
        assertNotNull("Future rain bar should be drawn", futureBar)
        assertEquals(
            "Solid rain column must be colored FORECAST_RAINY (Steel Blue)",
            WeatherConditionColors.FORECAST_RAINY,
            futureBar!!.color,
        )
    }

    @Test
    fun futureDay_chanceOfRain_drawsBar() {
        val date = LocalDate.of(2026, 10, 21)
        // Wednesday Google Weather scenario: "Rain Showers", 65% pop, 99% cloud
        val chanceRainDay = DailyForecastGraphRenderer.DayData(
            date = date,
            label = "Wed",
            solidLineHigh = 68f,
            solidLineLow = 51f,
            iconRes = R.drawable.ic_weather_cloudy_chance_rain,
            isSunny = false,
            isRainy = false,
            isMixed = true,
            isToday = false,
            isPast = false,
            cloudCoverRatioOverride = 0.99f,
        )

        val results = render(listOf(chanceRainDay))
        val futureBar = results.find { it.barType == "FUTURE" }
        assertNotNull("Future bar should be drawn", futureBar)
    }

    private fun peakDays(highOfRainyDay: Float) = listOf(
        DailyForecastGraphRenderer.DayData(
            date = LocalDate.of(2026, 2, 2),
            label = "Sun",
            solidLineHigh = 100f,
            solidLineLow = 80f,
        ),
        DailyForecastGraphRenderer.DayData(
            date = LocalDate.of(2026, 2, 3),
            label = "Mon",
            solidLineHigh = highOfRainyDay,
            solidLineLow = 50f,
            rainData = DailyForecastGraphRenderer.RainLabelData(
                dailyPrecipProbability = 65,
                dailyRainLabelText = "65%",
                dailyRainPeakLabelText = "1pm",
            ),
        ),
    )

    /** plans/261018-daily-rain-chance-peak-hour.md: "1pm" sits on top of the rain %, centred on it. */
    @Test
    fun renderGraph_drawsPeakHourOnTopOfTheRainChance() {
        val labels = renderRainLabels(days = peakDays(highOfRainyDay = 70f), widthPx = 800, heightPx = 500, numColumns = 4)

        val rain = labels.single { it.kind == DailyForecastGraphRenderer.RainLabelKind.DAY }
        val peak = labels.single { it.kind == DailyForecastGraphRenderer.RainLabelKind.PEAK }
        assertEquals("1pm", peak.text)
        assertEquals(rain.centerX, peak.centerX, 0.01f)
        assertTrue("peak above the %: peak.baseline=${peak.baselineY} rain.baseline=${rain.baselineY}", peak.baselineY < rain.baselineY)
        assertTrue("peak bottom tucks onto the %'s top", peak.bottomY <= rain.topY + 3f * context.resources.displayMetrics.density)
        assertTrue("smaller than the %", peak.rightX - peak.leftX < rain.rightX - rain.leftX + 1f)
    }

    @Test
    fun renderGraph_drawsPeakHourOnTopOfTheRainfallAmount() {
        val days = listOf(
            DailyForecastGraphRenderer.DayData(
                date = LocalDate.of(2026, 2, 2),
                label = "Sun",
                solidLineHigh = 100f,
                solidLineLow = 80f,
            ),
            DailyForecastGraphRenderer.DayData(
                date = LocalDate.of(2026, 2, 3),
                label = "Mon",
                solidLineHigh = 70f,
                solidLineLow = 50f,
                rainData = DailyForecastGraphRenderer.RainLabelData(
                    dailyPrecipProbability = 100,
                    dailyRainLabelText = "0.25\"",
                    dailyRainPeakLabelText = "11am",
                ),
            ),
        )
        val labels = renderRainLabels(days = days, widthPx = 800, heightPx = 500, numColumns = 4)

        val rain = labels.single { it.kind == DailyForecastGraphRenderer.RainLabelKind.DAY }
        val peak = labels.single { it.kind == DailyForecastGraphRenderer.RainLabelKind.PEAK }
        assertEquals("0.25\"", rain.text)
        assertEquals("11am", peak.text)
        assertEquals(rain.centerX, peak.centerX, 0.01f)
        assertTrue("peak above amount: peak.baseline=${peak.baselineY} rain.baseline=${rain.baselineY}", peak.baselineY < rain.baselineY)
        assertTrue("peak bottom tucks onto the amount's top", peak.bottomY <= rain.topY + 3f * context.resources.displayMetrics.density)
    }

    @Test
    fun renderGraph_peakHourInTheRainLabelsOwnBlue() {
        val paints = DailyGraphPaintCache.get(
            DailyGraphLayoutResolver.resolve(
                days = peakDays(highOfRainyDay = 70f), widthPx = 300, heightPx = 200, columns = 2, bitmapScale = 1f,
                density = context.resources.displayMetrics.density, useCelsius = false,
            ),
        )
        val peakScale = com.weatherwidget.shared.util.DailyRainLabels.RAIN_PEAK_FONT_SCALE
        val peakPaint = DailyForecastRainLabelRenderer.createRainPaint(paints, peakScale)
        assertEquals(paints.rainTextPaint.color, peakPaint.color)
        assertEquals(paints.rainTextPaint.textSize * peakScale, peakPaint.textSize, 0.01f)
    }

    @Test
    fun renderGraph_peakHourThatWouldLeaveTheBitmapIsSkippedAndTheChanceStays() {
        val labels = renderRainLabels(days = peakDays(highOfRainyDay = 100f), widthPx = 300, heightPx = 70, numColumns = 2)

        val rain = labels.single { it.kind == DailyForecastGraphRenderer.RainLabelKind.DAY }
        val peak = labels.singleOrNull { it.kind == DailyForecastGraphRenderer.RainLabelKind.PEAK }
        if (peak != null) {
            assertTrue("a drawn peak never leaves the bitmap: top=${peak.topY}", peak.topY >= 0f)
        }
        assertEquals("65%", rain.text)
    }

    @Test
    fun renderGraph_topLabelsStayBelowSharedHeaderCeiling() {
        // The shared DailyTopStack solves the graph top so the hottest day's high label and rain %
        // rise at most HEADER_OVERLAP_FRACTION of the header's height into it; the old fixed 50dp band ran them into a
        // tall header (plans/261029-shared-daily-top-stack.md).
        val start = LocalDate.of(2026, 2, 2)
        val days = (0 until 4).map { i ->
            DailyForecastGraphRenderer.DayData(
                date = start.plusDays(i.toLong()),
                label = "D$i",
                solidLineHigh = if (i == 1) 80f else 60f + i,
                solidLineLow = 45f + i,
                rainData = DailyForecastGraphRenderer.RainLabelData(dailyRainLabelText = "65%"),
            )
        }
        val header = DailyForecastGraphRenderer.HeaderRenderData(iconRes = com.weatherwidget.R.drawable.ic_weather_clear, currentTempText = "72°", dateText = "Mon", dateLeftFraction = headerDateLeft, headerScale = 2f)
        val rain = mutableListOf<DailyForecastGraphRenderer.DailyRainLabelPlacement>()
        runBlocking {
            DailyForecastGraphRenderer.renderGraph(
                context = context, days = days, widthPx = 800, heightPx = 400, headerData = header,
                onRainLabelDrawn = { rain.add(it) }, useCelsius = false,
            )
        }
        val layout = DailyGraphLayoutResolver.resolve(
            days = days, widthPx = 800, heightPx = 400, columns = 4, bitmapScale = 1f,
            density = context.resources.displayMetrics.density, useCelsius = false,
        )
        val headerBottom = DailyForecastHeaderRenderer.resolveHeaderInkBottom(header, 800, layout, 0f, 800f)
        val ceiling = headerBottom * (1f - com.weatherwidget.shared.graph.DailyTopStack.HEADER_OVERLAP_FRACTION)
        val hottestRain = rain.single { it.date == start.plusDays(1) && it.kind == DailyForecastGraphRenderer.RainLabelKind.DAY }
        assertTrue(
            "hottest rain label top ${hottestRain.topY} must not rise above the ceiling $ceiling (header bottom $headerBottom)",
            hottestRain.topY >= ceiling - 0.5f,
        )
    }

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun renderGraph_omitsTodayHighlightPanelWhenTodayDrawsFog() {
        val today = LocalDate.of(2026, 12, 17)
        fun daysWith(fog: com.weatherwidget.shared.fog.MorningFog?) = listOf(
            DailyForecastGraphRenderer.DayData(
                date = today.minusDays(1), label = "Wed", isPast = true,
                solidLineHigh = 60f, solidLineLow = 40f,
            ),
            DailyForecastGraphRenderer.DayData(
                date = today, label = "Today", isToday = true,
                solidLineHigh = 48f, solidLineLow = 41f,
                dashedLineHigh = 61f, dashedLineLow = 42f,
                snapshotHigh = 60f, snapshotLow = 41f,
                fog = fog, fogLowTemp = 41f, fogHighTemp = 61f,
            ),
            DailyForecastGraphRenderer.DayData(
                date = today.plusDays(1), label = "Fri",
                solidLineHigh = 64f, solidLineLow = 43f,
            ),
        )
        val clearDays = daysWith(null)
        val lightFogDays = daysWith(
            com.weatherwidget.shared.fog.MorningFog(
                level = com.weatherwidget.shared.fog.FogLevel.LIGHT,
                topTempF = 51f,
                visibilityMi = 5.88f,
            ),
        )
        val clearBitmap = runBlocking {
            DailyForecastGraphRenderer.renderGraph(
                context = context, days = clearDays, widthPx = 400, heightPx = 300, numColumns = 7, useCelsius = false,
            ).bitmap
        }
        val foggyBitmap = runBlocking {
            DailyForecastGraphRenderer.renderGraph(
                context = context, days = lightFogDays, widthPx = 400, heightPx = 300, numColumns = 7, useCelsius = false,
            ).bitmap
        }
        val layout = DailyGraphLayoutResolver.resolve(
            days = clearDays, widthPx = 400, heightPx = 300, columns = 7, bitmapScale = 1f,
            density = context.resources.displayMetrics.density, useCelsius = false,
            todayColumnIndex = 1,
        )
        val centerX = layout.columnCenter(1)
        val panel = com.weatherwidget.shared.graph.TodayColumnHighlight.panelBounds(
            centerXPx = centerX,
            tripleBarOffsetPx = layout.tripleBarOffset,
            flankBarWidthPx = layout.barWidths.todayPx,
            dayWidthPx = layout.columnWidth(1),
            graphTopPx = layout.graphTop,
            canvasHeightPx = 300f,
            dayLabelBandPx = 300f - layout.bottomStack.dayLabelTop,
            horizontalPaddingPx = com.weatherwidget.shared.graph.TodayColumnHighlight.PANEL_HORIZONTAL_PADDING_DP * layout.density,
            topMarginPx = com.weatherwidget.shared.graph.TodayColumnHighlight.PANEL_TOP_MARGIN_DP * layout.density,
        )
        // Sample inside the panel's left margin, below its rounded top corner and well above the 51° fog top.
        val sampleX = (panel.left + 3f).toInt().coerceIn(0, 399)
        val sampleY = (panel.top + 16f).toInt().coerceIn(0, 299)
        val clearAlpha = Color.alpha(clearBitmap.getPixel(sampleX, sampleY))
        val foggyAlpha = Color.alpha(foggyBitmap.getPixel(sampleX, sampleY))
        println("Today panel sample ($sampleX,$sampleY): clearAlpha=$clearAlpha foggyAlpha=$foggyAlpha")
        assertEquals("clear Today should draw frosted highlight panel (0x1F)", 0x1F, clearAlpha)
        assertEquals("foggy Today should omit frosted highlight panel", 0, foggyAlpha)
    }
}
