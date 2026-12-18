package com.weatherwidget.widget

import com.weatherwidget.shared.graph.*
import android.content.Context
import android.graphics.Paint
import android.graphics.Typeface
import android.util.DisplayMetrics
import android.util.TypedValue
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDateTime
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import com.weatherwidget.test.category.LongDuration
import org.junit.experimental.categories.Category



@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(LongDuration::class)
class TemperatureGraphLabelPlacementRobolectricTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun buildHours(
        temps: List<Float>,
        startTime: LocalDateTime = LocalDateTime.of(2026, 3, 19, 10, 0),
    ): List<HourData> =
        temps.mapIndexed { index, temp ->
            val dateTime = startTime.plusHours(index.toLong())
            HourData(
                dateTime = dateTime,
                temperature = temp,
                label = "${dateTime.hour}",
                showLabel = true,
            )
        }

    @Test
    fun `wide widget injects middle label when only edge temperature labels are present`() {
        val placements = mutableListOf<LabelPlacementDebug>()
        val start = LocalDateTime.of(2026, 3, 19, 10, 0)
        val temps = (50..61).map { it.toFloat() }

        TemperatureGraphRenderer.renderGraph(
            context = context,
            hours = buildHours(temps, start),
            widthPx = 800,
            heightPx = 400,
            currentTime = start,
            numColumns = 5,
            onLabelPlaced = { placements.add(it) }, useCelsius = false,
        )

        val indices = placements.map { it.index }.sorted()
        assertEquals("Expected start, midpoint, and end labels on a wide sparse graph. placements=$placements", listOf(0, 5, 11), indices)
        assertTrue("Expected injected midpoint to be a CENTER label. placements=$placements", placements.any { it.index == 5 && it.role == TemperatureRole.CENTER })
    }

    @Test
    fun `narrow widget does not inject middle label when only edge temperature labels are present`() {
        val placements = mutableListOf<LabelPlacementDebug>()
        val start = LocalDateTime.of(2026, 3, 19, 10, 0)
        val temps = (50..61).map { it.toFloat() }

        TemperatureGraphRenderer.renderGraph(
            context = context,
            hours = buildHours(temps, start),
            widthPx = 400,
            heightPx = 400,
            currentTime = start,
            numColumns = 4,
            onLabelPlaced = { placements.add(it) }, useCelsius = false,
        )

        val indices = placements.map { it.index }.sorted()
        assertEquals("Expected only edge labels on a narrow sparse graph. placements=$placements", listOf(0, 11), indices)
    }

    @Test
    fun `wide widget keeps center label when temperature graph already has interior labels`() {
        val placements = mutableListOf<LabelPlacementDebug>()
        val start = LocalDateTime.of(2026, 3, 19, 10, 0)
        // Interior LOW at idx 2 (18%, >25% from idx 5 center) and HIGH at idx 9 (82%, >25% from
        // center) leave the middle half unlabeled, so CENTER at idx 5 survives.
        val temps = listOf(58f, 52f, 48f, 50f, 52f, 54f, 56f, 58f, 60f, 66f, 62f, 58f)

        TemperatureGraphRenderer.renderGraph(
            context = context,
            hours = buildHours(temps, start),
            widthPx = 800,
            heightPx = 400,
            currentTime = start,
            numColumns = 5,
            onLabelPlaced = { placements.add(it) }, useCelsius = false,
        )

        assertTrue("Center should remain labeled when interior extrema sit outside the middle half. placements=$placements", placements.any { it.index == 5 && it.role == TemperatureRole.CENTER })
        assertTrue("Expected at least one real interior extrema label. placements=$placements", placements.any { it.index !in listOf(0, temps.lastIndex) && it.role != TemperatureRole.CENTER })
    }

    @Test
    fun `peak stays above and may run off the top of the graph`() {
        val placements = mutableListOf<LabelPlacementDebug>()

        runBlocking {
            TemperatureGraphRenderer.renderGraph(
                context = context,
                hours = buildHours(listOf(0f, 50f, 98f, 50f, 0f)),
                widthPx = 700,
                heightPx = 24, // Small enough that an above slot's top is off-screen
                currentTime = LocalDateTime.of(2026, 3, 19, 12, 0),
                onLabelPlaced = { placements.add(it) }, useCelsius = false,
            )
        }

        // A high placed above may be clipped by the top edge rather than flipping below its peak,
        // as long as part of it stays inside the graph.
        val highPlacement = placements.find { it.role == TemperatureRole.HIGH }
        assertNotNull("Expected the HIGH label to be placed. placements=$placements", highPlacement)
        assertTrue("Expected HIGH above its peak even though it runs off the top. placement=$highPlacement", highPlacement!!.placedAbove)
        assertTrue("Expected part of the HIGH label to stay on the graph. placement=$highPlacement", highPlacement.y > 0f)
    }

    @Test
    fun `peak label above stays close to the forecast line`() {
        val placements = mutableListOf<LabelPlacementDebug>()
        var points: PointsDebug? = null

        runBlocking {
            TemperatureGraphRenderer.renderGraph(
                context = context,
                hours = buildHours(listOf(40f, 55f, 70f, 89f, 70f, 55f, 40f)),
                widthPx = 700,
                heightPx = 420,
                currentTime = LocalDateTime.of(2026, 3, 19, 12, 0),
                onLabelPlaced = { placements.add(it) },
                onPointsResolved = { points = it }, useCelsius = false,
            )
        }

        val highPlacement = placements.find { it.role == TemperatureRole.HIGH }
        assertNotNull("Expected HIGH label to be drawn. placements=$placements", highPlacement)
        assertTrue("Expected HIGH label to prefer above when room exists. placement=$highPlacement", highPlacement!!.placedAbove)

        val highPoint = requireNotNull(points).forecast[3]
        
        // Calculate font metrics exactly how the renderer's fallback does
        val textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 23f, context.resources.displayMetrics)
        val fallbackDescent = textSize * 0.2f
        
        // In the renderer: baselineY = sy - aboveGap - labelDescent
        // Label bottom edge = baselineY + labelDescent = (sy - aboveGap - labelDescent) + labelDescent = sy - aboveGap
        val labelBottom = highPlacement.y + fallbackDescent
        val gap = highPoint.second - labelBottom
        val expectedGap = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 1f, context.resources.displayMetrics)

        assertEquals(
            "Expected above-label bottom edge to sit close to the curve. pointY=${highPoint.second} labelBottom=$labelBottom placement=$highPlacement",
            expectedGap,
            gap,
            2f,
        )
    }

    @Test
    fun `actual and forecast highs are both labeled when peaks differ`() {
        val placements = mutableListOf<LabelPlacementDebug>()

        val start = LocalDateTime.of(2026, 3, 19, 6, 0)
        // 20-hour span so edge suppression doesn't interfere.
        // Forecast peaks at idx=12 (89°), actual peaks at idx=8 (86.2°) — different indices.
        val forecastTemps = listOf(75f, 77f, 79f, 81f, 83f, 85f, 86f, 87f, 88f, 88.5f, 88.8f, 88.9f, 89f, 88f, 86f, 84f, 82f, 81f, 80f, 79f)
        val actualTemps =   listOf(75f, 77f, 79f, 82f, 84f, 85.5f, 86f, 86.1f, 86.2f, 85f, 84f, 83f, null, null, null, null, null, null, null, null)
        val hours = (0 until 20).map { i ->
            HourData(
                dateTime = start.plusHours(i.toLong()),
                temperature = forecastTemps[i],
                actualTemperature = actualTemps[i],
                isActual = actualTemps[i] != null,
                label = "${(6 + i) % 24}",
            )
        }

        runBlocking {
            TemperatureGraphRenderer.renderGraph(
                context = context,
                hours = hours,
                widthPx = 700,
                heightPx = 450,
                currentTime = start.plusHours(14),
                onLabelPlaced = { placements.add(it) }, useCelsius = false,
            )
        }

        val actualHigh = placements.find { it.role == TemperatureRole.ACTUAL_HIGH }
        val forecastHigh = placements.find { it.role == TemperatureRole.HIGH || it.role == TemperatureRole.FORECAST_HIGH || it.role == TemperatureRole.PAST_FORECAST_HIGH }

        assertNotNull("Expected ACTUAL_HIGH label. placements=$placements", actualHigh)
        assertNotNull("Expected forecast-series HIGH label. placements=$placements", forecastHigh)
        assertEquals(86.2f, actualHigh!!.temperature, 0.1f)
        assertEquals(89.0f, forecastHigh!!.temperature, 0.1f)
    }

    @Test
    fun `end label is still emitted when observedAt lands on the final point`() {
        val placements = mutableListOf<LabelPlacementDebug>()
        val start = LocalDateTime.of(2026, 3, 19, 15, 0)
        val observedAtMs = start.plusHours(4).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val hours =
            listOf(
                HourData(dateTime = start.plusHours(0), temperature = 84.0f, actualTemperature = 84.0f, isActual = true, label = "3p"),
                HourData(dateTime = start.plusHours(1), temperature = 85.0f, actualTemperature = 85.0f, isActual = true, label = "4p"),
                HourData(dateTime = start.plusHours(2), temperature = 86.0f, actualTemperature = 86.0f, isActual = true, label = "5p"),
                HourData(dateTime = start.plusHours(3), temperature = 87.0f, label = "6p"),
                HourData(dateTime = start.plusHours(4), temperature = 88.0f, label = "7p"),
            )

        runBlocking {
            TemperatureGraphRenderer.renderGraph(
                context = context,
                hours = hours,
                widthPx = 500,
                heightPx = 450,
                currentTime = start.plusHours(4),
                observedAt = observedAtMs,
                lastObservedTemp = 88.0f,
                onLabelPlaced = { placements.add(it) }, useCelsius = false,
            )
        }

        val endPlacement = placements.find { it.role == TemperatureRole.END }
        assertNotNull("Expected END label even when observedAt is on the final point. placements=$placements", endPlacement)
        assertEquals(88.0f, endPlacement!!.temperature, 0.01f)
    }

    @Test
    fun `end label uses forecast temperature after fetch transition not ghost line when endpoint is uncrowded`() {
        val placements = mutableListOf<LabelPlacementDebug>()
        val start = LocalDateTime.of(2026, 3, 19, 15, 0)
        val observedAtMs = start.plusHours(1).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val hours =
            listOf(
                HourData(dateTime = start.plusHours(0), temperature = 70.0f, actualTemperature = 70.0f, isActual = true, label = "3p"),
                HourData(dateTime = start.plusHours(1), temperature = 75.0f, actualTemperature = 75.0f, isActual = true, label = "4p"),
                HourData(dateTime = start.plusHours(2), temperature = 74.0f, label = "5p"),
                HourData(dateTime = start.plusHours(3), temperature = 73.0f, label = "6p"),
            )

        runBlocking {
            TemperatureGraphRenderer.renderGraph(
                context = context,
                hours = hours,
                widthPx = 500,
                heightPx = 450,
                currentTime = start.plusHours(1),
                observedAt = observedAtMs,
                lastObservedTemp = 75.0f,
                appliedDelta = 5.0f,
                onLabelPlaced = { placements.add(it) }, useCelsius = false,
            )
        }

        val endPlacement = placements.find { it.role == TemperatureRole.END }
        assertNotNull("Expected END label to be drawn. placements=$placements", endPlacement)
        assertEquals("END label should stay on forecast line value, not ghost line", 73.0f, endPlacement!!.temperature, 0.01f)
        assertEquals("forecast", endPlacement.series)
        assertEquals("forecast", endPlacement.colorFamily)
    }

    @Test
    fun `end label drops below forecast curve when descending peak intrudes above`() {
        val placements = mutableListOf<LabelPlacementDebug>()
        val start = LocalDateTime.of(2026, 3, 19, 10, 0)
        val hours = listOf(
            HourData(dateTime = start.plusHours(0), temperature = 70.0f, label = "10a"),
            HourData(dateTime = start.plusHours(1), temperature = 75.0f, label = "11a"),
            HourData(dateTime = start.plusHours(2), temperature = 80.0f, label = "12p"),
            HourData(dateTime = start.plusHours(3), temperature = 84.0f, label = "1p"),
            HourData(dateTime = start.plusHours(4), temperature = 82.0f, label = "2p"),
            HourData(dateTime = start.plusHours(5), temperature = 79.0f, label = "3p"),
        )

        runBlocking {
            TemperatureGraphRenderer.renderGraph(
                context = context,
                hours = hours,
                widthPx = 500,
                heightPx = 450,
                currentTime = start,
                onLabelPlaced = { placements.add(it) }, useCelsius = false,
            )
        }

        val endPlacement = placements.find { it.role == TemperatureRole.END }
        assertNotNull("Expected END label to be drawn. placements=$placements", endPlacement)
        assertFalse("END should land below to clear the descending forecast peak. placements=$placements", endPlacement!!.placedAbove)
        assertEquals("forecast", endPlacement.series)
    }

    @Test
    fun `end label is suppressed when same-index high already labels final point`() {
        val placements = mutableListOf<LabelPlacementDebug>()

        runBlocking {
            TemperatureGraphRenderer.renderGraph(
                context = context,
                hours = buildHours(listOf(70f, 75f, 81f)),
                widthPx = 500,
                heightPx = 450,
                currentTime = LocalDateTime.of(2026, 3, 19, 12, 0),
                onLabelPlaced = { placements.add(it) }, useCelsius = false,
            )
        }

        assertNotNull("HIGH or END should label the final point. placements=$placements", placements.find { it.role == TemperatureRole.HIGH || it.role == TemperatureRole.END })
        assertNotNull("HIGH should remain when it already labels the final point. placements=$placements", placements.find { it.role == TemperatureRole.HIGH })
    }

    @Test
    fun `placeTemperatureLabels thins out redundant labels on a monotonic rise`() {
        val placements = mutableListOf<LabelPlacementDebug>()
        val start = LocalDateTime.of(2026, 3, 19, 12, 0)
        // Monotonic rise from 50 to 70 over 20 hours
        val signal = (50..70).map { it.toFloat() }
        
        runBlocking {
            TemperatureGraphRenderer.renderGraph(
                context = context,
                hours = buildHours(signal, start),
                widthPx = 500,
                heightPx = 400,
                currentTime = start,
                onLabelPlaced = { placements.add(it) }, useCelsius = false
            )
        }

        assertTrue("Should have at most 6 labels. Placed: ${placements.size}", placements.size <= 6)
        assertTrue("Should have START or LOW label at the beginning", placements.any { (it.role == TemperatureRole.START || it.role == TemperatureRole.LOW) && it.index == 0 })
        assertTrue("Should have HIGH or END label at the end", placements.any { (it.role == TemperatureRole.HIGH || it.role == TemperatureRole.END) && it.index == signal.lastIndex })
        // Middle points should be thinned out
        val intermediate = placements.filter { it.index != 0 && it.index != signal.lastIndex }
        assertTrue("Should have thinned out most intermediate labels. Found: ${intermediate.size}", intermediate.size < 5)
    }

    @Test
    fun `end label is shown even when another label is near the endpoint`() {
        val placements = mutableListOf<LabelPlacementDebug>()
        val start = LocalDateTime.of(2026, 3, 19, 15, 0)
        val observedAtMs = start.plusHours(1).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val hours =
            listOf(
                HourData(dateTime = start.plusHours(0), temperature = 52.0f, actualTemperature = 53.5f, isActual = true, label = "3p"),
                HourData(dateTime = start.plusHours(1), temperature = 81.0f, actualTemperature = 82.0f, isActual = true, label = "4p"),
                HourData(dateTime = start.plusHours(2), temperature = 79.0f, label = "5p"),
                HourData(dateTime = start.plusHours(3), temperature = 77.0f, label = "6p"),
                HourData(dateTime = start.plusHours(4), temperature = 54.0f, label = "7p"),
                HourData(dateTime = start.plusHours(5), temperature = 57.0f, label = "8p"),
            )

        runBlocking {
            TemperatureGraphRenderer.renderGraph(
                context = context,
                hours = hours,
                widthPx = 584,
                heightPx = 385,
                currentTime = start.plusHours(1),
                observedAt = observedAtMs,
                lastObservedTemp = 82.0f,
                onLabelPlaced = { placements.add(it) }, useCelsius = false,
            )
        }

        val endPlacement = placements.find { it.role == TemperatureRole.END }
        assertNotNull("END should always be shown as an essential boundary marker. placements=$placements", endPlacement)
    }

    @Test
    fun `actuals end does not produce a label (fetch dot shows observed temp instead)`() {
        val placements = mutableListOf<LabelPlacementDebug>()

        val start = LocalDateTime.of(2026, 3, 19, 15, 0)
        val hours =
            listOf(
                HourData(dateTime = start.plusHours(0), temperature = 84.0f, actualTemperature = 84.0f, isActual = true, label = "3p"),
                HourData(dateTime = start.plusHours(1), temperature = 85.0f, actualTemperature = 85.0f, isActual = true, label = "4p"),
                HourData(dateTime = start.plusHours(2), temperature = 86.0f, actualTemperature = 86.0f, isActual = true, label = "5p"),
                HourData(dateTime = start.plusHours(3), temperature = 87.0f, label = "6p"),
                HourData(dateTime = start.plusHours(4), temperature = 88.0f, label = "7p"),
            )

        runBlocking {
            TemperatureGraphRenderer.renderGraph(
                context = context,
                hours = hours,
                widthPx = 500,
                heightPx = 450,
                currentTime = start.plusHours(2),
                onLabelPlaced = { placements.add(it) }, useCelsius = false,
            )
        }

        val actualEnd = placements.find { it.role == TemperatureRole.ACTUAL_END }
        assertNull("ACTUAL_END label should not be placed (fetch dot covers this)", actualEnd)
    }

    @Test
    fun `actual and forecast lows are both labeled when peaks differ`() {
        val placements = mutableListOf<LabelPlacementDebug>()
        val start = LocalDateTime.of(2026, 3, 19, 6, 0)
        // 20-hour span so edge suppression doesn't interfere.
        // Forecast low at idx=12 (58°), actual low at idx=8 (55°) — different indices.
        val forecastTemps = listOf(70f, 69f, 67f, 65f, 64f, 63f, 62f, 61f, 60.5f, 60f, 59.5f, 59f, 58f, 59f, 60f, 61f, 62f, 63f, 64f, 65f)
        val actualTemps =   listOf(70f, 68f, 65f, 62f, 60f, 58f, 57f, 56f, 55f, 56f, 57f, 58f, null, null, null, null, null, null, null, null)
        val hours = (0 until 20).map { i ->
            HourData(
                dateTime = start.plusHours(i.toLong()),
                temperature = forecastTemps[i],
                actualTemperature = actualTemps[i],
                isActual = actualTemps[i] != null,
                label = "${(6 + i) % 24}",
            )
        }

        TemperatureGraphRenderer.renderGraph(
            context = context,
            hours = hours,
            widthPx = 700,
            heightPx = 400,
            currentTime = start.plusHours(14),
            onLabelPlaced = { placements.add(it) }, useCelsius = false,
        )

        val actualLow = placements.find { it.role == TemperatureRole.ACTUAL_LOW }
        val forecastLow = placements.find { it.role == TemperatureRole.LOW || it.role == TemperatureRole.FORECAST_LOW }

        assertNotNull("Expected ACTUAL_LOW label. placements=$placements", actualLow)
        assertNotNull("Expected forecast LOW label. placements=$placements", forecastLow)
        assertEquals(55.0f, actualLow!!.temperature, 0.1f)
        assertEquals(58.0f, forecastLow!!.temperature, 0.1f)
    }

    @Test
    fun `extrapolated actualTemperature on future hours does not produce HIGH label at extrapolated value`() {
        val placements = mutableListOf<LabelPlacementDebug>()
        val start = LocalDateTime.of(2026, 3, 19, 10, 0)
        // transitionX is driven by observedAt (fetch dot), not currentTime.
        // Hours after the fetch dot are "future" on the graph even if their timestamp is in the past.
        // Scenario: fetch dot at hour 1 (observedAt), but station has isActual=true readings up to hour 3.
        val observedAtMs = start.plusHours(1).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val hours = listOf(
            HourData(dateTime = start.plusHours(0), temperature = 74f, actualTemperature = 74f, isActual = true, label = "10a"),
            HourData(dateTime = start.plusHours(1), temperature = 76f, actualTemperature = 76f, isActual = true, label = "11a"),  // fetch dot here
            // These hours are past currentTime but AFTER the fetch dot — graph treats them as future
            HourData(dateTime = start.plusHours(2), temperature = 77f, actualTemperature = 82f, isActual = true, label = "12p"),
            HourData(dateTime = start.plusHours(3), temperature = 77f, actualTemperature = 82f, isActual = true, label = "1p"),
            HourData(dateTime = start.plusHours(4), temperature = 76f, label = "2p"),
        )

        TemperatureGraphRenderer.renderGraph(
            context = context,
            hours = hours,
            widthPx = 500,
            heightPx = 400,
            currentTime = start.plusHours(3),  // currentTime is past hour 3, but fetch dot is at hour 1
            observedAt = observedAtMs,
            onLabelPlaced = { placements.add(it) }, useCelsius = false,
        )

        assertTrue(
            "No label should show extrapolated future temperature (~82°). placements=$placements",
            placements.none { it.temperature > 79f },
        )
        val highLabel = placements.find { it.role == TemperatureRole.HIGH }
        assertNotNull("Expected a HIGH label from actual observations. placements=$placements", highLabel)
        assertTrue(
            "HIGH label temperature should reflect actual observation peak (78°), not extrapolated future value. placement=$highLabel",
            highLabel!!.temperature <= 78f + 0.1f,
        )
    }

    @Test
    fun `label Y positions are consistent with their temperature values`() {
        val placements = mutableListOf<LabelPlacementDebug>()
        val start = LocalDateTime.of(2026, 3, 19, 10, 0)
        val hours = listOf(
            HourData(dateTime = start.plusHours(0), temperature = 70f, actualTemperature = 73f, isActual = true, label = "10a"),
            HourData(dateTime = start.plusHours(1), temperature = 74f, actualTemperature = 77f, isActual = true, label = "11a"),
            HourData(dateTime = start.plusHours(2), temperature = 76f, actualTemperature = 79f, isActual = true, label = "12p"),
            HourData(dateTime = start.plusHours(3), temperature = 74f, label = "1p"),
            HourData(dateTime = start.plusHours(4), temperature = 71f, label = "2p"),
        )

        TemperatureGraphRenderer.renderGraph(
            context = context,
            hours = hours,
            widthPx = 500,
            heightPx = 400,
            currentTime = start.plusHours(2),
            appliedDelta = 3f,
            onLabelPlaced = { placements.add(it) }, useCelsius = false,
        )

        val sorted = placements.sortedByDescending { it.temperature }
        for (i in 0 until sorted.size - 1) {
            val higher = sorted[i]
            val lower = sorted[i + 1]
            if (higher.temperature != lower.temperature) {
                assertTrue(
                    "Higher temp (${higher.temperature}) should have lower Y pixel than (${lower.temperature}). " +
                    "higher.y=${higher.y} lower.y=${lower.y} — label positions are inverted (ghost line influence?)",
                    higher.y < lower.y,
                )
            }
        }
    }

    @Test
    fun `essential labels are forced into fallback position if preferred is off-screen and fallback collides`() {
        // This test simulates the Samsung failure where LOW was rejected from both above and below.
        val placements = mutableListOf<LabelPlacementDebug>()
        val start = LocalDateTime.of(2026, 3, 19, 10, 0)
        
        // Use a real drawable ID from the project
        val iconRes = com.weatherwidget.R.drawable.ic_weather_clear

        // We'll place a LOW at the very bottom edge to force it off-screen for 'drawBelow'
        val hours =
            listOf(
                HourData(dateTime = start.plusHours(0), temperature = 90.0f, label = "10a"),
                HourData(dateTime = start.plusHours(1), temperature = 10.0f, label = "11a", showLabel = true, iconRes = iconRes), // LOW
                HourData(dateTime = start.plusHours(2), temperature = 90.0f, label = "12p"),
            )

        TemperatureGraphRenderer.renderGraph(
            context = context,
            hours = hours,
            widthPx = 400,
            heightPx = 80, // Increased from 60 to fit 23dp fonts
            currentTime = start,
            onLabelPlaced = { placements.add(it) }, useCelsius = false,
        )

        val lowLabel = placements.find { it.role == TemperatureRole.LOW }
        if (lowLabel == null || lowLabel.placedAbove) {
            println("Placements: $placements")
        }
        assertNotNull("LOW label should be present. Placements=$placements", lowLabel)

        // With updated graph padding and icon sizing, above placement now has room
        // and the label placer correctly prefers above for the LOW at the bottom edge.
        assertTrue("Expected label above line with updated layout", lowLabel!!.placedAbove)
        assertTrue("Expected reason to be above", lowLabel.reason.startsWith("above"))
    }

    @Test
    fun `lowest plotted point stays above footer icon band`() {
        var points: PointsDebug? = null
        val start = LocalDateTime.of(2026, 3, 19, 10, 0)
        val iconRes = com.weatherwidget.R.drawable.ic_weather_clear
        val hours =
            listOf(
                HourData(dateTime = start.plusHours(0), temperature = 90.0f, label = "10a"),
                HourData(dateTime = start.plusHours(1), temperature = 10.0f, label = "11a", showLabel = true, iconRes = iconRes),
                HourData(dateTime = start.plusHours(2), temperature = 90.0f, label = "12p"),
            )

        val heightPx = 120
        TemperatureGraphRenderer.renderGraph(
            context = context,
            hours = hours,
            widthPx = 400,
            heightPx = heightPx,
            currentTime = start,
            onPointsResolved = { points = it }, useCelsius = false,
        )

        // Footer icon size derives from the hour-label text, same as renderGraph computes it.
        val footerIconSize = HourlyFooterRenderer.iconSize(
            TemperatureGraphStyle.ensurePaints(context, 1f).hourLabelTextPaint,
        )
        val layout = GraphLayout.computeLayout(context, heightPx, 1f, footerIconSize)
        val footerTop = layout.footerTop
        val lowestY = requireNotNull(points).original.maxOf { it.second }

        assertTrue(
            "Lowest plotted point should stay above the footer/icon band. lowestY=$lowestY footerTop=$footerTop",
            lowestY < footerTop,
        )
    }

    @Test
    fun `testForecastLabelsInHistoryAreColoredBlue`() {
        val placements = mutableListOf<LabelPlacementDebug>()
        val start = LocalDateTime.of(2026, 4, 6, 15, 0)
        
        // Setup hours: Past (idx 0-11), Future (idx 12-20)
        // Global LOW (forecast 51) at idx 5 (Past)
        // ACTUAL_LOW (observed 48.0) at idx 4 (Past) - Avoid edge suppression (min dist 4)
        // Global HIGH (forecast 80) at idx 15 (Future)
        // LOCAL Peak (forecast 75) at idx 13 (Future)
        // ACTUAL_HIGH (observed 65) at idx 8 (Past)
        val hours = (0..20).map { i ->
            val time = start.plusHours(i.toLong())
            val temp = when(i) {
                5 -> 51.0f  // Global LOW (Forecast)
                15 -> 80.0f // Global HIGH (Forecast)
                13 -> 75.0f // LOCAL Peak (Forecast)
                else -> 60.0f
            }
            val actualTemp = when(i) {
                4 -> 48.0f  // ACTUAL_LOW (Observed)
                8 -> 65.0f  // ACTUAL_HIGH (Observed)
                else -> temp
            }
            HourData(
                dateTime = time,
                temperature = temp,
                actualTemperature = actualTemp,
                isActual = i <= 11,
                label = "${time.hour}h"
            )
        }

        val observedAtMs = start.plusHours(11).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()

        TemperatureGraphRenderer.renderGraph(
            context = context,
            hours = hours,
            widthPx = 1000,
            heightPx = 500,
            currentTime = start.plusHours(11),
            observedAt = observedAtMs,
            lastObservedTemp = hours[11].actualTemperature,
            onLabelPlaced = { placements.add(it) }, useCelsius = false
        )

        // 1. HIGH (idx 15, Future) -> forecast
        val high = placements.find { it.role == TemperatureRole.HIGH }
        assertNotNull("HIGH label missing", high)
        assertEquals("forecast", high!!.series)

        // 2. LOW (idx 5, Past) -> forecast
        val low = placements.find { it.role == TemperatureRole.LOW }
        assertNotNull("LOW label missing", low)
        assertEquals("LOW at idx 5 (past) should be marked as forecast", "forecast", low!!.series)

        // 3. LOCAL (idx 13, Future) -> forecast
        val local = placements.find { it.role == TemperatureRole.LOCAL && it.index == 13 }
        assertNotNull("LOCAL label at idx 13 missing", local)
        assertEquals("LOCAL peak at idx 13 (future) should be marked as forecast", "forecast", local!!.series)

        // 4. ACTUAL_LOW (idx 4, Past) -> actual
        val actualLow = placements.find { it.role == TemperatureRole.ACTUAL_LOW && it.index == 4 }
        assertNotNull("ACTUAL_LOW label missing", actualLow)
        assertEquals("actual", actualLow!!.series)
        assertEquals(48.0f, actualLow.temperature, 0.1f)

        // 5. ACTUAL_HIGH (idx 8, Past) -> actual
        val actualHigh = placements.find { it.role == TemperatureRole.ACTUAL_HIGH && it.index == 8 }
        assertNotNull("ACTUAL_HIGH label missing", actualHigh)
        assertEquals("actual", actualHigh!!.series)

        // 6. START (idx 0, Past) -> forecast (Fixed role expansion)
        val startLabel = placements.find { it.index == 0 }
        assertNotNull("Label at idx 0 missing", startLabel)
        assertEquals("Label at start (past) should be forecast series (blue)", "forecast", startLabel!!.series)

        // 7. END (idx 20, Future) -> forecast
        val endLabel = placements.find { it.role == TemperatureRole.END }
        assertNotNull("END label missing", endLabel)
        assertEquals("forecast", endLabel!!.series)
    }

    @Test
    fun `testStartLabelInHistoryUsesCorrectSeries`() {
        val placements = mutableListOf<LabelPlacementDebug>()
        val start = LocalDateTime.of(2026, 4, 6, 10, 0)
        
        // Setup: Monotonic rise so idx 0 is LOW.
        val hours = (0..10).map { i ->
            val time = start.plusHours(i.toLong())
            HourData(
                dateTime = time,
                temperature = 70.0f + i,
                actualTemperature = 72.0f + i,
                isActual = i <= 5,
                label = "${time.hour}h"
            )
        }

        val observedAtMs = start.plusHours(5).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()

        TemperatureGraphRenderer.renderGraph(
            context = context,
            hours = hours,
            widthPx = 1000,
            heightPx = 500,
            currentTime = start.plusHours(5),
            observedAt = observedAtMs,
            lastObservedTemp = hours[5].actualTemperature,
            onLabelPlaced = { placements.add(it) }, useCelsius = false
        )

        val startLabel = placements.find { it.index == 0 }
        assertNotNull("Label at idx 0 missing", startLabel)
        assertEquals("Label at start should be forecast series (blue)", "forecast", startLabel!!.series)
    }

    @Test
    fun `forecast low is suppressed when actual low is nearby with similar value`() {
        val placements = mutableListOf<LabelPlacementDebug>()
        val start = LocalDateTime.of(2026, 4, 8, 0, 0)
        val observedAtMs = start.plusHours(10).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()

        // 25-hour span. Actual zone: 0-10, Forecast zone: 11-24.
        // Global LOW at idx 9 (52.5), ACTUAL_LOW also at idx 9 (52.3).
        // FORECAST_LOW at idx 13 (52.8) — 4 indices from actualLowIndex, 0.5° apart.
        val forecastTemps = listOf(
            70f, 68f, 66f, 64f, 62f, 60f, 58f, 56f, 54f, 52.5f, 52.5f,
            54f, 53f, 52.8f, 54f, 56f, 58f, 60f, 62f, 64f, 66f, 68f, 70f, 72f, 74f
        )
        val hours = forecastTemps.mapIndexed { i, temp ->
            val time = start.plusHours(i.toLong())
            val actualTemp = if (i <= 10) temp - 0.2f else null
            HourData(
                dateTime = time,
                temperature = temp,
                actualTemperature = actualTemp,
                isActual = i <= 10,
                label = "${time.hour}",
            )
        }

        TemperatureGraphRenderer.renderGraph(
            context = context,
            hours = hours,
            widthPx = 700,
            heightPx = 400,
            currentTime = start.plusHours(15),
            observedAt = observedAtMs,
            lastObservedTemp = forecastTemps[10] - 0.2f,
            onLabelPlaced = { placements.add(it) }, useCelsius = false,
        )

        assertNull(
            "FORECAST_LOW should be suppressed when ACTUAL_LOW is nearby with similar value. placements=$placements",
            placements.find { it.role == TemperatureRole.FORECAST_LOW },
        )
        assertNotNull(
            "Actual low label should still be placed. placements=$placements",
            placements.find { it.role == TemperatureRole.LOW || it.role == TemperatureRole.ACTUAL_LOW },
        )
    }

    @Test
    fun `forecast high is suppressed when actual high is nearby with similar value`() {
        val placements = mutableListOf<LabelPlacementDebug>()
        val start = LocalDateTime.of(2026, 4, 8, 0, 0)
        val observedAtMs = start.plusHours(10).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()

        // 25-hour span. Actual zone: 0-10, Forecast zone: 11-24.
        // Global HIGH at idx 9 (72), ACTUAL_HIGH also at idx 9 (71.8).
        // FORECAST_HIGH at idx 12 (70.5) — 3 indices from actualHighIndex, 1.3° apart.
        val forecastTemps = listOf(
            50f, 54f, 58f, 60f, 62f, 64f, 66f, 68f, 70f, 72f, 70f,
            69f, 70.5f, 69f, 66f, 62f, 58f, 54f, 50f, 48f, 46f, 44f, 42f, 40f, 38f
        )
        val hours = forecastTemps.mapIndexed { i, temp ->
            val time = start.plusHours(i.toLong())
            val actualTemp = if (i <= 10) temp - 0.2f else null
            HourData(
                dateTime = time,
                temperature = temp,
                actualTemperature = actualTemp,
                isActual = i <= 10,
                label = "${time.hour}",
            )
        }

        TemperatureGraphRenderer.renderGraph(
            context = context,
            hours = hours,
            widthPx = 700,
            heightPx = 400,
            currentTime = start.plusHours(15),
            observedAt = observedAtMs,
            lastObservedTemp = forecastTemps[10] - 0.2f,
            onLabelPlaced = { placements.add(it) }, useCelsius = false,
        )

        assertNull(
            "FORECAST_HIGH should be suppressed when ACTUAL_HIGH is nearby with similar value. placements=$placements",
            placements.find { it.role == TemperatureRole.FORECAST_HIGH },
        )
        assertNotNull(
            "Actual high label should still be placed. placements=$placements",
            placements.find { it.role == TemperatureRole.HIGH || it.role == TemperatureRole.ACTUAL_HIGH },
        )
    }

    @Test
    fun `staleness time label is placed above dot when colliding with bottom bounds or other labels`() {
        val start = LocalDateTime.of(2026, 4, 6, 10, 0)
        val hours =
            (0..5).map { index ->
                val time = start.plusHours(index.toLong())
                HourData(
                    dateTime = time,
                    temperature = 50f,
                    label = "${time.hour}h",
                )
            }
        val observedAtMs =
            start
                .plusHours(2)
                .atZone(java.time.ZoneId.systemDefault())
                .toInstant()
                .toEpochMilli()
        var fetchDotDebug: FetchDotDebug? = null
        val input =
            TemperatureFetchDotRenderer.Input(
            context = context,
                canvas =
                    android.graphics.Canvas(
                        android.graphics.Bitmap.createBitmap(
                            800,
                            180,
                            android.graphics.Bitmap.Config.ARGB_8888,
                        ),
                    ),
                widthPx = 800,
                heightPx = 180,
                labelScale = 1f,
                graphTop = 20f,
                graphHeight = 150f,
                minTemp = 40f,
                tempRange = 10f,
                fetchTime = start.plusHours(2),
                fetchDotX = 400f,
                lastObservedTemp = 40f,
                observedAt = observedAtMs,
                currentTime = start.plusHours(2).plusMinutes(90),
            hours = hours,
                paints = TemperatureGraphStyle.ensurePaints(context, 1f),
                useCelsius = false,
                onResolved = { fetchDotDebug = it },
            )
        val plan = requireNotNull(TemperatureFetchDotRenderer.plan(input))
        val obstacles = TemperatureGraphObstacleRegistry()
        TemperatureFetchDotRenderer.reserve(plan, obstacles)
        TemperatureFetchDotRenderer.draw(plan, input, obstacles)

        val resolved = requireNotNull(fetchDotDebug) { "fetchDotDebug must be captured" }
        val fetchY = requireNotNull(resolved.fetchY) { "fetchY must be captured" }
        val labelY =
            requireNotNull(resolved.stalenessLabelY) {
                "stalenessLabelY must be captured"
            }
        
        assertTrue("Staleness label ($labelY) should be placed ABOVE the dot ($fetchY) due to collision", labelY < fetchY)
    }

    @Test
    fun `staleness time label sits above an unobstructed middle dot`() {
        val start = LocalDateTime.of(2026, 4, 6, 10, 0)
        val hours =
            listOf(50f, 52f, 54f, 52f, 50f).mapIndexed { index, temp ->
                HourData(
                    dateTime = start.plusHours(index.toLong()),
                    temperature = temp,
                    label = "${start.plusHours(index.toLong()).hour}h",
                    showLabel = false,
                    isCurrentHour = index == 2,
                )
            }
        val observedAtMs =
            start
                .plusHours(2)
                .atZone(java.time.ZoneId.systemDefault())
                .toInstant()
                .toEpochMilli()
        var fetchDotDebug: FetchDotDebug? = null

        TemperatureGraphRenderer.renderGraph(
            context = context,
            hours = hours,
            widthPx = 800,
            heightPx = 300,
            currentTime = start.plusHours(2).plusMinutes(25),
            observedAt = observedAtMs,
            lastObservedTemp = 52f,
            onFetchDotResolved = { fetchDotDebug = it },
            useCelsius = false,
        )

        val resolved = requireNotNull(fetchDotDebug) { "fetchDotDebug must be captured" }
        val labelY =
            requireNotNull(resolved.stalenessLabelY) {
                "stalenessLabelY must be captured"
            }
        val fetchY = requireNotNull(resolved.fetchY) { "fetchY must be captured" }
        val stalenessBounds = requireNotNull(resolved.stalenessBounds) { "stalenessBounds must be captured" }
        assertTrue(
            "Unobstructed staleness label ($labelY) should sit above " +
                "the middle fetch dot ($fetchY)",
            labelY < fetchY && stalenessBounds.bottom < fetchY,
        )
    }

    @Test
    fun `staleness time label flips below dot when top edge clips above`() {
        val start = LocalDateTime.of(2026, 4, 6, 10, 0)
        val hours =
            (0..5).map { index ->
                val time = start.plusHours(index.toLong())
                HourData(
                    dateTime = time,
                    temperature = 50f,
                    label = "${time.hour}h",
                )
            }
        val observedAtMs =
            start
                .plusHours(2)
                .atZone(java.time.ZoneId.systemDefault())
                .toInstant()
                .toEpochMilli()
        var fetchDotDebug: FetchDotDebug? = null
        val input =
            TemperatureFetchDotRenderer.Input(
                context = context,
                canvas =
                    android.graphics.Canvas(
                        android.graphics.Bitmap.createBitmap(
                            800,
                            240,
                            android.graphics.Bitmap.Config.ARGB_8888,
                        ),
                    ),
                widthPx = 800,
                heightPx = 240,
                labelScale = 1f,
                graphTop = 6f,
                graphHeight = 200f,
                minTemp = 40f,
                tempRange = 10f,
                fetchTime = start.plusHours(2),
                fetchDotX = 400f,
                lastObservedTemp = 50f, // lands right at graphTop = 6px -> above clips topLimit (0)
                observedAt = observedAtMs,
                currentTime = start.plusHours(2).plusMinutes(30),
                hours = hours,
                paints = TemperatureGraphStyle.ensurePaints(context, 1f),
                useCelsius = false,
                onResolved = { fetchDotDebug = it },
            )
        val plan = requireNotNull(TemperatureFetchDotRenderer.plan(input))
        val obstacles = TemperatureGraphObstacleRegistry()
        TemperatureFetchDotRenderer.reserve(plan, obstacles)
        TemperatureFetchDotRenderer.draw(plan, input, obstacles)

        val resolved = requireNotNull(fetchDotDebug) { "fetchDotDebug must be captured" }
        val fetchY = requireNotNull(resolved.fetchY) { "fetchY must be captured" }
        val labelY = requireNotNull(resolved.stalenessLabelY) { "stalenessLabelY must be captured" }
        assertTrue(
            "Staleness label ($labelY) should flip BELOW the dot ($fetchY) when above clips top edge",
            labelY > fetchY,
        )
    }

    @Test
    fun `staleness time label flips below dot when obstacle occupies space above`() {
        val start = LocalDateTime.of(2026, 4, 6, 10, 0)
        val hours =
            (0..5).map { index ->
                val time = start.plusHours(index.toLong())
                HourData(
                    dateTime = time,
                    temperature = 50f,
                    label = "${time.hour}h",
                )
            }
        val observedAtMs =
            start
                .plusHours(2)
                .atZone(java.time.ZoneId.systemDefault())
                .toInstant()
                .toEpochMilli()
        var fetchDotDebug: FetchDotDebug? = null
        val input =
            TemperatureFetchDotRenderer.Input(
                context = context,
                canvas =
                    android.graphics.Canvas(
                        android.graphics.Bitmap.createBitmap(
                            800,
                            300,
                            android.graphics.Bitmap.Config.ARGB_8888,
                        ),
                    ),
                widthPx = 800,
                heightPx = 300,
                labelScale = 1f,
                graphTop = 20f,
                graphHeight = 220f,
                minTemp = 40f,
                tempRange = 20f,
                fetchTime = start.plusHours(2),
                fetchDotX = 400f,
                lastObservedTemp = 50f, // lands at fetchY = 130f (plenty of room both above and below)
                observedAt = observedAtMs,
                currentTime = start.plusHours(2).plusMinutes(30),
                hours = hours,
                paints = TemperatureGraphStyle.ensurePaints(context, 1f),
                useCelsius = false,
                onResolved = { fetchDotDebug = it },
            )
        val plan = requireNotNull(TemperatureFetchDotRenderer.plan(input))
        val obstacles = TemperatureGraphObstacleRegistry()
        TemperatureFetchDotRenderer.reserve(plan, obstacles)
        // Simulate a temperature or day label occupying the space directly above the dot.
        obstacles.add(
            TemperatureGraphObstacleType.TEMPERATURE_LABEL,
            android.graphics.RectF(360f, 95f, 440f, 125f),
        )
        TemperatureFetchDotRenderer.draw(plan, input, obstacles)

        val resolved = requireNotNull(fetchDotDebug) { "fetchDotDebug must be captured" }
        val fetchY = requireNotNull(resolved.fetchY) { "fetchY must be captured" }
        val labelY = requireNotNull(resolved.stalenessLabelY) { "stalenessLabelY must be captured" }
        assertTrue(
            "Staleness label ($labelY) should flip BELOW the dot ($fetchY) when above is blocked",
            labelY > fetchY,
        )
    }

    @Test
    fun `steeply rising observed curve places 30m staleness label above dot clear of other labels`() {
        // Integration test reproducing Fold-4 4h narrow window (12p..4p): steep observed rise up to
        // 62.6° at 12:55 pm with currentTime = 1:25 pm (30m age).
        val start = LocalDateTime.of(2026, 12, 8, 12, 0)
        val observedAtMs =
            start
                .plusMinutes(55)
                .atZone(java.time.ZoneId.systemDefault())
                .toInstant()
                .toEpochMilli()
        val hours =
            listOf(
                HourData(start.plusHours(0), temperature = 58.4f, actualTemperature = 59.8f, isActual = true, label = "12p", showLabel = true),
                HourData(start.plusHours(1), temperature = 60.0f, actualTemperature = 62.6f, isActual = true, label = "1p", showLabel = true, isCurrentHour = true),
                HourData(start.plusHours(2), temperature = 61.6f, label = "2p", showLabel = true),
                HourData(start.plusHours(3), temperature = 61.7f, label = "3p", showLabel = true),
                HourData(start.plusHours(4), temperature = 59.8f, label = "4p", showLabel = true),
            )
        var fetchDotDebug: FetchDotDebug? = null
        val labelPlacements = mutableListOf<LabelPlacementDebug>()
        val dayPlacements = mutableListOf<DayLabelPlacementDebug>()

        TemperatureGraphRenderer.renderGraph(
            context = context,
            hours = hours,
            widthPx = 1080,
            heightPx = 900,
            currentTime = start.plusHours(1).plusMinutes(25),
            appliedDelta = 1.0f,
            observedAt = observedAtMs,
            lastObservedTemp = 62.6f,
            onLabelPlaced = { labelPlacements.add(it) },
            onDayLabelPlaced = { dayPlacements.add(it) },
            onFetchDotResolved = { fetchDotDebug = it },
            useCelsius = false,
            hasHeaderOverlay = false,
        )

        val resolved = requireNotNull(fetchDotDebug) { "fetchDotDebug must be captured" }
        val fetchY = requireNotNull(resolved.fetchY)
        val stalenessBounds = requireNotNull(resolved.stalenessBounds)
        assertTrue("Expected age text to include 30m, got ${resolved.ageText}", resolved.ageText?.contains("30m") == true)
        assertTrue(
            "30m label ($stalenessBounds) should sit cleanly above the fetch dot ($fetchY)",
            stalenessBounds.bottom < fetchY,
        )
        assertTrue(
            "30m label ($stalenessBounds) must stay inside top canvas limit",
            stalenessBounds.top >= com.weatherwidget.shared.graph.GraphLabelArea.TOP,
        )
        val paints = TemperatureGraphStyle.ensurePaints(context, 1f)
        val tempAscent = TemperatureGraphStyle.fontAscent(paints.forecastTempLabelTextPaint)
        val tempDescent = TemperatureGraphStyle.fontDescent(paints.forecastTempLabelTextPaint)
        labelPlacements.forEach { placement ->
            val halfW = paints.forecastTempLabelTextPaint.measureText("${placement.temperature}°") / 2f
            val box = android.graphics.RectF(
                placement.x - halfW,
                placement.y + tempAscent,
                placement.x + halfW,
                placement.y + tempDescent,
            )
            assertFalse(
                "30m label ($stalenessBounds) must not intersect temp label ${placement.role} ($box)",
                android.graphics.RectF.intersects(stalenessBounds, box),
            )
        }
        val dayAscent = TemperatureGraphStyle.fontAscent(paints.dayLabelTextPaint)
        val dayDescent = TemperatureGraphStyle.fontDescent(paints.dayLabelTextPaint)
        dayPlacements.forEach { day ->
            val w = paints.dayLabelTextPaint.measureText(day.dayText)
            val left = if (day.side == "LEFT") day.x else day.x - w
            val box = android.graphics.RectF(left, day.y + dayAscent, left + w, day.y + dayDescent)
            assertFalse(
                "30m label ($stalenessBounds) must not intersect day label ${day.dayText} ($box)",
                android.graphics.RectF.intersects(stalenessBounds, box),
            )
        }
    }

    @Test
    fun `steeply falling observed curve places 26m staleness label below dot clear of actual line and labels`() {
        // Integration test reproducing Fold-4 / Desktop 4h narrow window (5a..9a): steep observed
        // drop from 47° into 43.2° at 6:55 am with currentTime = 7:21 am (26m age) and 42° forecast low.
        val start = LocalDateTime.of(2026, 12, 9, 5, 0)
        val observedAtMs =
            start
                .plusHours(1)
                .plusMinutes(55)
                .atZone(java.time.ZoneId.systemDefault())
                .toInstant()
                .toEpochMilli()
        val hours =
            listOf(
                HourData(start.plusHours(0), temperature = 43.0f, actualTemperature = 47.0f, isActual = true, label = "5a", showLabel = true),
                HourData(start.plusHours(1), temperature = 43.0f, actualTemperature = 46.8f, isActual = true, label = "6a", showLabel = true),
                HourData(start.plusHours(1).plusMinutes(35), temperature = 42.4f, actualTemperature = 46.8f, isActual = true, label = "", showLabel = false),
                HourData(start.plusHours(1).plusMinutes(55), temperature = 42.1f, actualTemperature = 43.2f, isActual = true, label = "", showLabel = false),
                HourData(start.plusHours(2), temperature = 42.0f, label = "7a", showLabel = true, isCurrentHour = true),
                HourData(start.plusHours(3), temperature = 44.0f, label = "8a", showLabel = true),
                HourData(start.plusHours(4), temperature = 49.0f, label = "9a", showLabel = true),
            )
        var fetchDotDebug: FetchDotDebug? = null
        val labelPlacements = mutableListOf<LabelPlacementDebug>()
        val dayPlacements = mutableListOf<DayLabelPlacementDebug>()

        TemperatureGraphRenderer.renderGraph(
            context = context,
            hours = hours,
            widthPx = 1080,
            heightPx = 760,
            currentTime = start.plusHours(2).plusMinutes(21),
            appliedDelta = 1.1f,
            observedAt = observedAtMs,
            lastObservedTemp = 43.2f,
            onLabelPlaced = { labelPlacements.add(it) },
            onDayLabelPlaced = { dayPlacements.add(it) },
            onFetchDotResolved = { fetchDotDebug = it },
            useCelsius = false,
            hasHeaderOverlay = false,
        )

        val resolved = requireNotNull(fetchDotDebug) { "fetchDotDebug must be captured" }
        val fetchY = requireNotNull(resolved.fetchY)
        val stalenessBounds = requireNotNull(resolved.stalenessBounds)
        assertTrue("Expected age text to include 26m, got ${resolved.ageText}", resolved.ageText?.contains("26m") == true)
        assertTrue(
            "26m label ($stalenessBounds) should flip BELOW fetch dot ($fetchY) to avoid falling pink actual line",
            stalenessBounds.top > fetchY,
        )
        val paints = TemperatureGraphStyle.ensurePaints(context, 1f)
        val tempAscent = TemperatureGraphStyle.fontAscent(paints.forecastTempLabelTextPaint)
        val tempDescent = TemperatureGraphStyle.fontDescent(paints.forecastTempLabelTextPaint)
        labelPlacements.forEach { placement ->
            val halfW = paints.forecastTempLabelTextPaint.measureText("${placement.temperature}°") / 2f
            val box = android.graphics.RectF(
                placement.x - halfW,
                placement.y + tempAscent,
                placement.x + halfW,
                placement.y + tempDescent,
            )
            assertFalse(
                "26m label ($stalenessBounds) must not intersect temp label ${placement.role} ($box)",
                android.graphics.RectF.intersects(stalenessBounds, box),
            )
        }
        val dayAscent = TemperatureGraphStyle.fontAscent(paints.dayLabelTextPaint)
        val dayDescent = TemperatureGraphStyle.fontDescent(paints.dayLabelTextPaint)
        dayPlacements.forEach { day ->
            val w = paints.dayLabelTextPaint.measureText(day.dayText)
            val left = if (day.side == "LEFT") day.x else day.x - w
            val box = android.graphics.RectF(left, day.y + dayAscent, left + w, day.y + dayDescent)
            assertFalse(
                "26m label ($stalenessBounds) must not intersect day label ${day.dayText} ($box)",
                android.graphics.RectF.intersects(stalenessBounds, box),
            )
        }
    }

    @Test
    fun `ghost fill render does not mutate cached base paint shader`() {
        val start = LocalDateTime.of(2026, 4, 6, 10, 0)
        val hours =
            (0..4).map { index ->
                HourData(
                    dateTime = start.plusHours(index.toLong()),
                    temperature = 50f + index,
                    label = "${start.plusHours(index.toLong()).hour}h",
                    showLabel = false,
                    isCurrentHour = index == 2,
                )
            }
        val observedAtMs =
            start
                .plusHours(2)
                .atZone(java.time.ZoneId.systemDefault())
                .toInstant()
                .toEpochMilli()
        val cachedPaint = TemperatureGraphStyle.ensurePaints(context, 1f).expectedFillPaint
        assertNull("Cached base fill paint must begin without a shader", cachedPaint.shader)

        TemperatureGraphRenderer.renderGraph(
            context = context,
            hours = hours,
            widthPx = 800,
            heightPx = 300,
            currentTime = start.plusHours(2),
            appliedDelta = 2f,
            observedAt = observedAtMs,
            lastObservedTemp = 54f,
            useCelsius = false,
        )

        assertNull(
            "Render-specific ghost gradient must not be retained by the shared cached PaintSet",
            cachedPaint.shader,
        )
    }

    @Test
    fun `parallel same-scale renders match their serial bitmap baselines`() {
        val start = LocalDateTime.of(2026, 4, 6, 10, 0)

        fun hours(base: Float): List<HourData> =
            (0..6).map { index ->
                HourData(
                    dateTime = start.plusHours(index.toLong()),
                    temperature = base + index * 2f,
                    label = "${start.plusHours(index.toLong()).hour}h",
                    showLabel = index % 2 == 0,
                    isCurrentHour = index == 2,
                )
            }

        fun render(
            values: List<HourData>,
            width: Int,
            height: Int,
            lastObservedTemp: Float,
        ) = TemperatureGraphRenderer.renderGraph(
            context = context,
            hours = values,
            widthPx = width,
            heightPx = height,
            currentTime = start.plusHours(2),
            appliedDelta = 2f,
            observedAt =
                start
                    .plusHours(2)
                    .atZone(java.time.ZoneId.systemDefault())
                    .toInstant()
                    .toEpochMilli(),
            lastObservedTemp = lastObservedTemp,
            useCelsius = false,
        )

        val coldHours = hours(20f)
        val hotHours = hours(80f)
        val expectedCold = render(coldHours, 640, 280, 25f)
        val expectedHot = render(hotHours, 920, 420, 85f)
        val executor = Executors.newFixedThreadPool(2)

        try {
            repeat(4) {
                val cold = executor.submit<android.graphics.Bitmap> {
                    render(coldHours, 640, 280, 25f)
                }
                val hot = executor.submit<android.graphics.Bitmap> {
                    render(hotHours, 920, 420, 85f)
                }
                assertTrue(
                    "Concurrent cold graph must match its serial-render baseline",
                    expectedCold.sameAs(cold.get(20, TimeUnit.SECONDS)),
                )
                assertTrue(
                    "Concurrent hot graph must match its serial-render baseline",
                    expectedHot.sameAs(hot.get(20, TimeUnit.SECONDS)),
                )
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `replacing fetch age reservation preserves unrelated obstacles`() {
        val registry = TemperatureGraphObstacleRegistry()
        val dayBounds = android.graphics.RectF(0f, 0f, 20f, 10f)
        val reservation = android.graphics.RectF(40f, 40f, 60f, 50f)
        val finalAge = android.graphics.RectF(40f, 60f, 60f, 70f)
        registry.add(TemperatureGraphObstacleType.DAY_LABEL, dayBounds)
        registry.add(
            TemperatureGraphObstacleType.FETCH_DOT_AGE_RESERVATION,
            reservation,
        )

        registry.replace(
            removedType = TemperatureGraphObstacleType.FETCH_DOT_AGE_RESERVATION,
            finalType = TemperatureGraphObstacleType.FETCH_DOT_AGE,
            bounds = finalAge,
        )

        val snapshot = registry.snapshot()
        assertEquals(
            1,
            snapshot.count { it.type == TemperatureGraphObstacleType.DAY_LABEL },
        )
        assertEquals(
            dayBounds,
            snapshot.single { it.type == TemperatureGraphObstacleType.DAY_LABEL }.bounds,
        )
        assertEquals(
            0,
            snapshot.count {
                it.type == TemperatureGraphObstacleType.FETCH_DOT_AGE_RESERVATION
            },
        )
        assertEquals(
            finalAge,
            snapshot.single { it.type == TemperatureGraphObstacleType.FETCH_DOT_AGE }.bounds,
        )
    }

    @Test
    fun `test colliding labels stack in correct temperature order`() {
        val start = LocalDateTime.of(2026, 4, 8, 0, 0)
        
        // Scenario 1: Valley Collision (Bottom Labels)
        // ACTUAL_LOW (48) at idx 2, FORECAST_LOW (50) at idx 3
        val valleyHours = (0..5).map { i ->
            val temp = when (i) {
                0 -> 60f
                1 -> 55f
                2 -> 52f
                3 -> 50f // FORECAST_LOW
                4 -> 55f
                5 -> 60f
                else -> 60f
            }
            val actualTemp = when (i) {
                0 -> 60f
                1 -> 55f
                2 -> 48f // ACTUAL_LOW (interior valley)
                3 -> 55f // observed neighbour so idx 2 is a genuine turning point (not a bare edge)
                else -> null
            }
            HourData(
                dateTime = start.plusHours(i.toLong()),
                temperature = temp,
                actualTemperature = actualTemp,
                isActual = actualTemp != null,
                label = "${start.plusHours(i.toLong()).hour}h"
            )
        }

        val valleyPlacements = mutableListOf<LabelPlacementDebug>()
        TemperatureGraphRenderer.renderGraph(
            context = context,
            hours = valleyHours,
            widthPx = 200, // Small width to force horizontal collision
            heightPx = 400,
            currentTime = start.plusHours(1),
            onLabelPlaced = { valleyPlacements.add(it) }, useCelsius = false
        )

        val actualLow = valleyPlacements.find { it.role == TemperatureRole.ACTUAL_LOW }
        val forecastLow = valleyPlacements.find { it.role == TemperatureRole.LOW || it.role == TemperatureRole.FORECAST_LOW }

        assertNotNull("Expected ACTUAL_LOW label", actualLow)
        assertNotNull("Expected FORECAST_LOW label", forecastLow)
        
        assertTrue(
            "Expected lower temperature (48) to have a larger Y (lower on screen) than higher temperature (50). " +
            "actualLow.y=${actualLow!!.y} (temp=${actualLow.temperature}) vs forecastLow.y=${forecastLow!!.y} (temp=${forecastLow.temperature})",
            actualLow.y > forecastLow.y
        )

        // Scenario 2: Peak Collision (Top Labels)
        // ACTUAL_HIGH (64) at idx 2, FORECAST_HIGH (62) at idx 3
        val peakHours = (0..5).map { i ->
            val temp = when (i) {
                0 -> 50f
                1 -> 55f
                2 -> 60f
                3 -> 62f // FORECAST_HIGH
                4 -> 55f
                5 -> 50f
                else -> 50f
            }
            val actualTemp = when (i) {
                0 -> 50f
                1 -> 55f
                2 -> 64f // ACTUAL_HIGH (interior peak)
                3 -> 55f // observed neighbour so idx 2 is a genuine turning point (not a bare edge)
                else -> null
            }
            HourData(
                dateTime = start.plusHours(i.toLong()),
                temperature = temp,
                actualTemperature = actualTemp,
                isActual = actualTemp != null,
                label = "${start.plusHours(i.toLong()).hour}h"
            )
        }

        val peakPlacements = mutableListOf<LabelPlacementDebug>()
        TemperatureGraphRenderer.renderGraph(
            context = context,
            hours = peakHours,
            widthPx = 200, // Small width to force horizontal collision
            heightPx = 400,
            currentTime = start.plusHours(1),
            onLabelPlaced = { peakPlacements.add(it) }, useCelsius = false
        )

        val actualHigh = peakPlacements.find { it.role == TemperatureRole.ACTUAL_HIGH }
        val forecastHigh = peakPlacements.find { it.role == TemperatureRole.HIGH || it.role == TemperatureRole.FORECAST_HIGH }

        assertNotNull("Expected ACTUAL_HIGH label", actualHigh)
        assertNotNull("Expected FORECAST_HIGH label", forecastHigh)
        
        assertTrue(
            "Expected higher temperature (64) to have a smaller Y (higher on screen) than lower temperature (62). " +
            "actualHigh.y=${actualHigh!!.y} (temp=${actualHigh.temperature}) vs forecastHigh.y=${forecastHigh!!.y} (temp=${forecastHigh.temperature})",
            actualHigh.y < forecastHigh.y
        )
    }

    @Test
    fun `forecast low flips above the curve when it would collide with the fetch dot value label`() {
        // End-to-end guard that render() routes the fetch-dot bounds into the label engine as HARD
        // obstacles (the Samsung/desktop "631°" bug). The actual low coincides with the fetch dot so
        // its ACTUAL_LOW is suppressed (reason=FETCH_DOT) and the pink number is the dot value label.
        // The adjacent forecast LOW must flip ABOVE the curve rather than draw on top of that label.
        val placements = mutableListOf<LabelPlacementDebug>()
        var fetchDotDebug: FetchDotDebug? = null
        val start = LocalDateTime.of(2026, 4, 8, 0, 0)

        // Forecast dips to a UNIQUE minimum 63° at idx 3 -> forecast LOW. The observed line bottoms
        // out at 61° at the same idx 3 = the fetch dot, so the forecast LOW (63°) and the pink dot
        // value label (61°) land at the same x and collide head-on (the "631°" overlap).
        val forecastTemps = listOf(75f, 70f, 66f, 63f, 66f, 70f, 73f, 75f)
        val actualTemps = listOf<Float?>(75f, 69f, 64f, 61f, null, null, null, null)
        val hours = forecastTemps.indices.map { i ->
            HourData(
                dateTime = start.plusHours(i.toLong()),
                temperature = forecastTemps[i],
                actualTemperature = actualTemps[i],
                isActual = actualTemps[i] != null,
                label = "${start.plusHours(i.toLong()).hour}h",
            )
        }
        val observedAtMs = start.plusHours(3).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()

        TemperatureGraphRenderer.renderGraph(
            context = context,
            hours = hours,
            widthPx = 700,
            heightPx = 220, // short, so the below-slot is tight against the dot value label
            currentTime = start.plusHours(3),
            observedAt = observedAtMs,
            lastObservedTemp = 61f,
            onLabelPlaced = { placements.add(it) },
            onFetchDotResolved = { fetchDotDebug = it }, useCelsius = false,
        )

        // The actual low at the dot is suppressed; the pink number is the fetch-dot value label.
        assertNull(
            "ACTUAL_LOW should be suppressed at the fetch dot. placements=$placements",
            placements.find { it.role == TemperatureRole.ACTUAL_LOW },
        )
        val forecastLow = placements.find {
            (it.role == TemperatureRole.LOW || it.role == TemperatureRole.FORECAST_LOW) && it.temperature == 63f
        }
        assertNotNull("Expected a forecast LOW (63°) label. placements=$placements", forecastLow)
        assertTrue(
            "Forecast LOW must flip ABOVE the curve to clear the fetch-dot value label " +
                "(reason=${forecastLow!!.reason}, y=${forecastLow.y}, fetchY=${fetchDotDebug?.fetchY}). placements=$placements",
            forecastLow.placedAbove,
        )
    }

    @Test
    fun `actual low label stays below dip even with significant icon overlap`() {
        val start = LocalDateTime.of(2026, 4, 19, 10, 0)
        
        // 20-hour span. Sharp dip at idx 10 (40 degrees).
        // Rest of the graph is at 80 degrees to force a large range and push the 40-degree point 
        // to the very bottom of the graph.
        val hours = (0 until 20).map { i ->
            val actualTemp = if (i == 10) 40f else 80f
            HourData(
                dateTime = start.plusHours(i.toLong()),
                temperature = 80f,
                actualTemperature = actualTemp,
                isActual = true,
                label = "${start.plusHours(i.toLong()).hour}h",
                iconRes = com.weatherwidget.R.drawable.ic_weather_clear // Add icon to trigger collision
            )
        }

        val placements = mutableListOf<LabelPlacementDebug>()
        TemperatureGraphRenderer.renderGraph(
            context = context,
            hours = hours,
            widthPx = 800,
            heightPx = 400, // Standard height
            currentTime = start.plusHours(12),
            onLabelPlaced = { placements.add(it) }, useCelsius = false
        )

        val actualLow = placements.find { it.role == TemperatureRole.ACTUAL_LOW }
        assertNotNull("Expected ACTUAL_LOW label to be placed", actualLow)
        
        // Before the fix, this label might have been pushed above due to >45% icon overlap.
        // After the fix, it should stay below.
        assertFalse(
            "ACTUAL_LOW label should be placed BELOW the dip. placement=$actualLow",
            actualLow!!.placedAbove
        )
        assertTrue(
            "ACTUAL_LOW label should have some displacement steps if it's hitting icons but stay below",
            actualLow.reason.startsWith("below")
        )
    }

    @Test
    fun `actual low at valley with forecast curve dipping below places tight below trough with no leader`() {
        val start = LocalDateTime.of(2026, 6, 25, 8, 0)
        // 20 hours: actual temps form a valley at index 13 (50°) (to stay outside the left-edge start window).
        // Forecast temps are equal except at the valley where the forecast is 45° — since lower temps
        // map to higher y (visually lower) on the graph, the forecast line dips BELOW the actual trough,
        // causing curve intrusion in the below direction, which previously flipped the label above.
        val actualTemps = listOf(
            70f, 70f, 70f, 70f, 70f, 70f, 70f, 70f,
            70f, 65f, 60f, 55f, 52f, 50f, 53f, 58f, 63f, 68f, 72f, 75f
        )
        val forecastTemps = listOf(
            70f, 70f, 70f, 70f, 70f, 70f, 70f, 70f,
            70f, 65f, 60f, 55f, 52f, 48f, 53f, 58f, 63f, 68f, 72f, 75f
        )
        val hours = (0 until 20).map { i ->
            HourData(
                dateTime = start.plusHours(i.toLong()),
                temperature = forecastTemps[i],
                actualTemperature = actualTemps[i],
                isActual = true,
                label = "${start.plusHours(i.toLong()).hour}h",
            )
        }

        val placements = mutableListOf<LabelPlacementDebug>()
        TemperatureGraphRenderer.renderGraph(
            context = context,
            hours = hours,
            widthPx = 800,
            heightPx = 400,
            currentTime = start.plusHours(19),
            onLabelPlaced = { placements.add(it) }, useCelsius = false,
        )

        val actualLow = placements.find { it.role == TemperatureRole.ACTUAL_LOW }
        assertNotNull("Expected ACTUAL_LOW label. placements=$placements", actualLow)
        assertFalse(
            "ACTUAL_LOW should be placed BELOW the trough, not above. placement=$actualLow",
            actualLow!!.placedAbove,
        )
        assertEquals(
            "ACTUAL_LOW should have no displacement steps (tight below trough, no leader)",
            0,
            actualLow.displacementSteps,
        )
        assertEquals(
            "ACTUAL_LOW reason should be belowActualCurve",
            "belowActualCurve",
            actualLow.reason,
        )
    }

    @Test
    fun `drawHourLabels resolves crowding by choosing denser spacing or dropping icons`() {
        val paint = Paint().apply {
            textSize = 23f
        }
        val bitmap = android.graphics.Bitmap.createBitmap(800, 200, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bitmap)

        val items = (0 until 24).map { i ->
            HourData(
                dateTime = LocalDateTime.now().plusHours(i.toLong()),
                temperature = 60f,
                label = "${i}p",
                showLabel = true,
                iconRes = 12345
            )
        }
        val points = (0 until 24).map { i ->
            Pair(i * 30f, 100f)
        }

        var iconDrawCount = 0
        val footerPlan = HourlyFooterRenderer.planHourLabels(
            items = items,
            points = points,
            widthPx = 400,
            heightPx = 200,
            minHourLabelSpacing = 40f,
            hourLabelTextPaint = paint,
            dpToPx = { it * 2f },
            showLabel = { it.showLabel },
            labelText = { it.label },
            iconSize = 15f,
            iconTextGapDp = 2f,
            hasIcon = { true },
            isDateLabel = { false },
            iconsAvailable = true,
        )
        HourlyFooterRenderer.drawPlan(
            canvas = canvas,
            plan = footerPlan,
            hourLabelTextPaint = paint,
            drawIcon = { _, _ ->
                iconDrawCount++
            },
        )
        // Check that layout runs successfully, and the icons are either dropped or some labels skipped.
        assertTrue("Icon draw count should be limited to prevent crowding", iconDrawCount == 0 || iconDrawCount < items.size)
    }

    @Test
    fun `tall and downscaled tall temperature graphs stack footer icons and keep trough above footer`() {
        val start = LocalDateTime.of(2026, 12, 7, 3, 0)
        val iconRes = com.weatherwidget.R.drawable.ic_weather_clear
        val hours = (0..18).map { i ->
            HourData(
                dateTime = start.plusHours(i.toLong()),
                temperature = if (i == 4) 38.8f else 58f,
                label = "${(3 + i) % 12}a",
                showLabel = i % 4 == 0 || i == 18,
                iconRes = iconRes,
            )
        }

        // Very tall canvas (600dp @ density 1f): stacks footer and reserves taller footerTop than inline.
        val tallHeightPx = 600
        var tallPoints: PointsDebug? = null
        TemperatureGraphRenderer.renderGraph(
            context = context,
            hours = hours,
            widthPx = 600,
            heightPx = tallHeightPx,
            currentTime = start.plusHours(9),
            onPointsResolved = { tallPoints = it },
            useCelsius = false,
        )
        val paints = TemperatureGraphStyle.ensurePaints(context, 1f)
        val iconSize = HourlyFooterRenderer.iconSize(paints.hourLabelTextPaint)
        val textHeight = HourlyFooterRenderer.textHeight(paints.hourLabelTextPaint)
        val tallLayout = GraphLayout.computeLayout(context, tallHeightPx, 1f, iconSize, textHeight)
        val inlineLayout = GraphLayout.computeLayout(context, tallHeightPx, 1f, iconSize, textHeight, stackedFooter = false)
        assertTrue("Expected very tall graph (>=550dp) to enable stacked footer", tallLayout.stackedFooter)
        assertTrue(
            "Stacked footerTop (${tallLayout.footerTop}) must sit above inline footerTop (${inlineLayout.footerTop})",
            tallLayout.footerTop < inlineLayout.footerTop - iconSize * 0.5f,
        )
        val lowestY = requireNotNull(tallPoints).original.maxOf { it.second }
        assertTrue("Lowest plotted point ($lowestY) must stay above stacked footerTop (${tallLayout.footerTop})", lowestY < tallLayout.footerTop)

        // Downscaled very tall widget (e.g. 600dp logical height downscaled to 210px @ bitmapScale=0.35, density=1f).
        val downscaledScale = 0.35f
        val downscaledPaints = TemperatureGraphStyle.ensurePaints(context, downscaledScale)
        val downscaledLayout = GraphLayout.computeLayout(
            context = context,
            heightPx = 210,
            labelScale = downscaledScale,
            footerIconSize = HourlyFooterRenderer.iconSize(downscaledPaints.hourLabelTextPaint),
            hourLabelTextHeightPx = HourlyFooterRenderer.textHeight(downscaledPaints.hourLabelTextPaint),
        )
        assertTrue("Downscaled very tall canvas (>=550dp) should still stack footer", downscaledLayout.stackedFooter)

        // Regular/3-row widgets (<450dp, including 341dp Fold 4 widget #345) stay inline for maximum plot height.
        val widgetLayout = GraphLayout.computeLayout(context, 341, 1f, iconSize, textHeight)
        assertFalse("3-row home-screen widget (<450dp) should keep inline footer", widgetLayout.stackedFooter)
    }

    @Test
    fun `testTallFullscreenGraphStretchesVerticallyWithPixelHeadroomAndKeepsGhostInBounds`() {
        val start = LocalDateTime.of(2026, 12, 7, 11, 0)
        // Zoomed-in 4h window (54°..58° forecast, +2.1° ghost -> 60.1° expected): previously 3°+2.5°
        // degree buffers left ~47% empty vertical space on a 750dp Fold-4 fullscreen canvas.
        val hours = (0..4).map { i ->
            val temp = 54f + i * 1.0f // 54, 55, 56, 57, 58
            HourData(
                dateTime = start.plusHours(i.toLong()),
                temperature = temp,
                label = "${11 + i}",
                showLabel = true,
                isActual = i <= 2,
                isObservedActual = i <= 2,
                actualTemperature = if (i <= 2) temp + 2.0f else null,
                isCurrentHour = i == 2,
                iconRes = com.weatherwidget.R.drawable.ic_weather_clear,
            )
        }
        val heightPx = 750
        val observedAtMs = start.plusHours(2).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        var points: PointsDebug? = null
        val labels = mutableListOf<LabelPlacementDebug>()
        TemperatureGraphRenderer.renderGraph(
            context = context,
            hours = hours,
            widthPx = 690,
            heightPx = heightPx,
            currentTime = start.plusHours(2),
            appliedDelta = 2.1f,
            observedAt = observedAtMs,
            lastObservedTemp = 58.0f,
            headerBandBottomPx = 0f, // Fullscreen header sits above the canvas
            hasHeaderOverlay = false,
            onPointsResolved = { points = it },
            onLabelPlaced = { labels.add(it) },
            useCelsius = false,
        )

        val resolved = requireNotNull(points)
        val paints = TemperatureGraphStyle.ensurePaints(context, 1f)
        val ascent = TemperatureGraphStyle.fontAscent(paints.forecastTempLabelTextPaint)
        val descent = TemperatureGraphStyle.fontDescent(paints.forecastTempLabelTextPaint)
        val layout = GraphLayout.computeLayout(
            context = context,
            heightPx = heightPx,
            labelScale = 1f,
            footerIconSize = HourlyFooterRenderer.iconSize(paints.hourLabelTextPaint),
            hourLabelTextHeightPx = HourlyFooterRenderer.textHeight(paints.hourLabelTextPaint),
            hasHeaderOverlay = false,
        )
        val allPlottedYs = (resolved.forecast + resolved.expected.drop(2)).map { it.second }
        val highestY = allPlottedYs.min()
        val lowestY = allPlottedYs.max()
        val verticalUtilization = (lowestY - highestY) / layout.graphHeight
        assertTrue(
            "Expected tall fullscreen zoomed curve to use >80% of plot height (got ${(verticalUtilization * 100).toInt()}%)",
            verticalUtilization > 0.80f,
        )
        assertTrue("Ghost curve top ($highestY) must stay below graphTop (${layout.graphTop})", highestY > layout.graphTop)
        assertTrue("Curve bottom ($lowestY) must stay above footerTop (${layout.footerTop})", lowestY < layout.footerTop)
        assertTrue("Expected at least one temperature label to be placed", labels.isNotEmpty())
        val footerTextTop = heightPx - HourlyFooterRenderer.textHeight(paints.hourLabelTextPaint)
        for (lbl in labels) {
            val top = lbl.y + ascent
            // Temperature digits have no descenders, so the visible ink bottom sits at the baseline
            // (`lbl.y`). Stacked footers intentionally apply negative `BOTTOM_EXTRA_BREATHING_STACKED_DP`
            // so troughs and low labels can sit tight against the stacked icon band while staying well
            // above the bottom time-label text row.
            assertTrue("Label ${lbl.role} (${lbl.temperature}) top ($top) clipped above canvas", top >= 0f)
            assertTrue("Label ${lbl.role} (${lbl.temperature}) baseline (${lbl.y}) reached footer text row ($footerTextTop)", lbl.y < footerTextTop)
        }
    }

    @Test
    fun `Fold-4 overlay widget clears header band for actual-high and day labels without overlapping stacked footer`() {
        // Reproduces Fold-4 widget 392 (662x465dp -> 566x398px bitmap, bitmapScale=0.326,
        // zoomed 1p..5p with sub-hourly actuals peaking at 63.94° at 13:15 and fetch dot at 14:35).
        val start = LocalDateTime.of(2026, 12, 8, 13, 0)
        val hours = listOf(
            HourData(start, temperature = 61.0f, actualTemperature = 62.6f, isActual = true, isObservedActual = true, label = "1p", showLabel = true, iconRes = com.weatherwidget.R.drawable.ic_weather_clear),
            HourData(start.plusMinutes(15), temperature = 61.25f, actualTemperature = 63.94f, isActual = true, isObservedActual = true, label = "", showLabel = false),
            HourData(start.plusMinutes(30), temperature = 61.5f, actualTemperature = 63.4f, isActual = true, isObservedActual = true, label = "", showLabel = false),
            HourData(start.plusHours(1), temperature = 62.0f, actualTemperature = 62.8f, isActual = true, isObservedActual = true, label = "2p", showLabel = true, iconRes = com.weatherwidget.R.drawable.ic_weather_clear),
            HourData(start.plusHours(1).plusMinutes(35), temperature = 62.0f, actualTemperature = 62.75f, isActual = true, isObservedActual = true, label = "", showLabel = false),
            HourData(start.plusHours(2), temperature = 62.0f, label = "3p", showLabel = true, isCurrentHour = true, iconRes = com.weatherwidget.R.drawable.ic_weather_clear),
            HourData(start.plusHours(3), temperature = 61.0f, label = "4p", showLabel = true, iconRes = com.weatherwidget.R.drawable.ic_weather_clear),
            HourData(start.plusHours(4), temperature = 58.0f, label = "5p", showLabel = true, iconRes = com.weatherwidget.R.drawable.ic_weather_clear),
        )
        val bitmapScale = 0.326f
        val density = context.resources.displayMetrics.density
        val headerBandBottomPx =
            com.weatherwidget.shared.graph.GraphLabelArea.headerBandBottomPx(
                rowCenterDp = 15f,
                tallestItemDp = 24f * 1.35f,
                unitScalePx = density * bitmapScale,
            )
        val observedAtMs = start.plusHours(1).plusMinutes(35)
            .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val labels = mutableListOf<LabelPlacementDebug>()
        val dayLabels = mutableListOf<DayLabelPlacementDebug>()
        var forecastDelta: ForecastDeltaDebug? = null
        var points: PointsDebug? = null

        TemperatureGraphRenderer.renderGraph(
            context = context,
            hours = hours,
            widthPx = 566,
            heightPx = 398,
            currentTime = start.plusHours(1).plusMinutes(45),
            bitmapScale = bitmapScale,
            appliedDelta = 0.75f,
            observedAt = observedAtMs,
            lastObservedTemp = 62.75f,
            headerBandBottomPx = headerBandBottomPx,
            hasHeaderOverlay = true,
            onLabelPlaced = { labels.add(it) },
            onDayLabelPlaced = { dayLabels.add(it) },
            onForecastDeltaPlaced = { forecastDelta = it },
            onPointsResolved = { points = it },
            useCelsius = false,
        )

        val paints = TemperatureGraphStyle.ensurePaints(context, bitmapScale)
        val tempAscent = TemperatureGraphStyle.fontAscent(paints.actualTempLabelTextPaint)
        val dayAscent = TemperatureGraphStyle.fontAscent(paints.dayLabelTextPaint)
        val dayDescent = TemperatureGraphStyle.fontDescent(paints.dayLabelTextPaint)
        val layout = GraphLayout.computeLayout(
            context = context,
            heightPx = 398,
            labelScale = bitmapScale,
            footerIconSize = HourlyFooterRenderer.iconSize(paints.hourLabelTextPaint),
            hourLabelTextHeightPx = HourlyFooterRenderer.textHeight(paints.hourLabelTextPaint),
            hasHeaderOverlay = true,
        )

        val actualHigh = labels.firstOrNull { it.role == TemperatureRole.ACTUAL_HIGH }
        assertNotNull("Expected ACTUAL_HIGH label to be placed, got $labels", actualHigh)
        val actualHighTop = actualHigh!!.y + tempAscent
        println("Fold-4 overlay: headerBandBottomPx=$headerBandBottomPx actualHighTop=$actualHighTop deltaBox=${forecastDelta?.box} dayLabels=$dayLabels graphBottom=${layout.graphBottom}")
        assertTrue(
            "ACTUAL_HIGH top ($actualHighTop) must sit below headerBandBottomPx ($headerBandBottomPx)",
            actualHighTop >= headerBandBottomPx,
        )
        forecastDelta?.box?.let { box ->
            assertTrue(
                "Forecast delta label ($box) must stay below headerBandBottomPx ($headerBandBottomPx)",
                box.top >= headerBandBottomPx - 0.5f,
            )
        }
        assertEquals(2, dayLabels.size)
        val resolvedPoints = requireNotNull(points)
        val actualCurve = resolvedPoints.original.take(5)
        for (day in dayLabels) {
            val top = day.y + dayAscent
            val bottom = day.y + dayDescent
            val halfW = paints.dayLabelTextPaint.measureText(day.dayText) / 2f
            val dayBox = com.weatherwidget.shared.graph.GraphRect(day.x - halfW, top, day.x + halfW, bottom)
            assertTrue("Day label ${day.side} top ($top) must clear headerBandBottomPx ($headerBandBottomPx)", top >= headerBandBottomPx - 0.5f)
            assertTrue("Day label ${day.side} bottom ($bottom) must stay above graphBottom (${layout.graphBottom})", bottom <= layout.graphBottom + 0.5f)
            if (day.side == "LEFT") {
                val hitsActual = actualCurve.any { (px, py) ->
                    px in dayBox.left..dayBox.right && py in dayBox.top..dayBox.bottom
                }
                assertFalse("Left day label ($dayBox) must not overlap actual curve points ($actualCurve)", hitsActual)
            }
        }
    }

    @Test
    fun `Pixel 7 Pro widget 88 places 60_9 actual high side by side with 61 forecast high below header`() {
        // Reproduces Pixel 7 Pro widget 88 (373x310dp, Thu 12p..Fri 4a, WIDE past window):
        // forecast HIGH (61°) and ACTUAL_HIGH (60.9°) share the Thu ~3p peak while Thu sits on the left.
        // Previously 60.9° stacked vertically above 61° into the header row over "46.2° -0.6".
        val start = LocalDateTime.of(2026, 12, 17, 12, 0)
        val hours = (0..64).map { step ->
            val dt = start.plusMinutes(step * 15L)
            val hrsFromPeak = (step * 15L - 180L) / 60f
            val forecastTemp = when {
                hrsFromPeak < 0f -> (61f - kotlin.math.abs(hrsFromPeak) * 1.1f).coerceAtLeast(43f)
                else -> (61f - hrsFromPeak * 1.6f).coerceAtLeast(43f)
            }
            val actualTemp = when {
                hrsFromPeak < 0f -> (60.9f - kotlin.math.abs(hrsFromPeak) * 1.5f).coerceAtLeast(40.8f)
                else -> (60.9f - hrsFromPeak * 1.7f).coerceAtLeast(40.8f)
            }
            HourData(
                dateTime = dt,
                temperature = forecastTemp,
                actualTemperature = actualTemp,
                isActual = true,
                isObservedActual = true,
                label = if (dt.minute == 0 && dt.hour % 4 == 0) "${dt.hour}" else "",
                showLabel = dt.minute == 0 && dt.hour % 4 == 0,
            )
        }
        val bitmapScale = 0.56f
        val density = context.resources.displayMetrics.density
        val widthPx = (373f * density * bitmapScale).toInt()
        val heightPx = (310f * density * bitmapScale).toInt()
        val headerBandBottomPx =
            com.weatherwidget.shared.graph.GraphLabelArea.headerBandBottomPx(
                rowCenterDp = 15f,
                tallestItemDp = 24f,
                unitScalePx = density * bitmapScale,
            )
        val observedAtMs = hours.last().dateTime
            .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val labels = mutableListOf<LabelPlacementDebug>()
        val dayLabels = mutableListOf<DayLabelPlacementDebug>()

        TemperatureGraphRenderer.renderGraph(
            context = context,
            hours = hours,
            widthPx = widthPx,
            heightPx = heightPx,
            currentTime = start.plusHours(20),
            bitmapScale = bitmapScale,
            observedAt = observedAtMs,
            lastObservedTemp = hours.last().actualTemperature,
            headerBandBottomPx = headerBandBottomPx,
            hasHeaderOverlay = true,
            onLabelPlaced = { labels.add(it) },
            onDayLabelPlaced = { dayLabels.add(it) },
            useCelsius = false,
        )

        val paints = TemperatureGraphStyle.ensurePaints(context, bitmapScale)
        val tempAscent = TemperatureGraphStyle.fontAscent(paints.actualTempLabelTextPaint)
        val forecastHigh = labels.firstOrNull { it.role == TemperatureRole.HIGH }
        val actualHigh = labels.firstOrNull { it.role == TemperatureRole.ACTUAL_HIGH }
        assertNotNull("Expected forecast HIGH (61°), got $labels", forecastHigh)
        assertNotNull("Expected ACTUAL_HIGH (60.9°), got $labels", actualHigh)

        val fHalfW = paints.forecastTempLabelTextPaint.measureText("61°") / 2f
        val aHalfW = paints.actualTempLabelTextPaint.measureText("60.9°") / 2f
        val fTop = forecastHigh!!.y + tempAscent
        val aTop = actualHigh!!.y + tempAscent
        val expectedPeakX = (3f / 16f) * widthPx
        val gapCenterX = ((forecastHigh.x + fHalfW) + (actualHigh.x - aHalfW)) / 2f
        println("P7P w88: headerBandBottomPx=$headerBandBottomPx peakX=$expectedPeakX gapCenterX=$gapCenterX f=(x=${forecastHigh.x}, top=$fTop) a=(x=${actualHigh.x}, top=$aTop, reason=${actualHigh.reason}) dayLabels=$dayLabels")

        assertTrue("Forecast HIGH top ($fTop) must clear header ($headerBandBottomPx)", fTop >= headerBandBottomPx - 0.5f)
        assertTrue("ACTUAL_HIGH top ($aTop) must clear header ($headerBandBottomPx)", aTop >= headerBandBottomPx - 0.5f)
        assertEquals("60.9° and 61° should align horizontally side by side", forecastHigh.y, actualHigh.y, 1f)
        assertTrue(
            "60.9° left (${actualHigh.x - aHalfW}) should sit cleanly right of 61° right (${forecastHigh.x + fHalfW})",
            actualHigh.x - aHalfW >= forecastHigh.x + fHalfW + 1f,
        )
        assertTrue("Forecast HIGH (${forecastHigh.x}) and ACTUAL_HIGH (${actualHigh.x}) should straddle peak ($expectedPeakX)", forecastHigh.x < expectedPeakX && actualHigh.x > expectedPeakX)
        assertEquals("Gap between 61° and 60.9° should center on the peak", expectedPeakX, gapCenterX, 2f)
        assertEquals("sideBySideAbove", actualHigh.reason)
        val leftDay = dayLabels.firstOrNull { it.side == "LEFT" }
        assertNotNull("Left day label (Thu) should still be placed", leftDay)
        assertTrue("Left day label top must clear header", leftDay!!.y + TemperatureGraphStyle.fontAscent(paints.dayLabelTextPaint) >= headerBandBottomPx - 0.5f)
    }
}
