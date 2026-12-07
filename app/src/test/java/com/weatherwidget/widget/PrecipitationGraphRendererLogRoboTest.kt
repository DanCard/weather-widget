package com.weatherwidget.widget

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDateTime
import com.weatherwidget.test.category.LongDuration
import org.junit.experimental.categories.Category

@Category(LongDuration::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PrecipitationGraphRendererLogRoboTest {
    private lateinit var context: Context

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
    }

    @Test
    fun renderGraph_logsEndLabelPlacement() {
        val start = LocalDateTime.now().minusHours(24)
        val hours =
            (0..24).map { index ->
                val probability =
                    when {
                        index < 6 -> 20
                        index < 10 -> 5
                        else -> 0
                    }
                PrecipitationGraphRenderer.PrecipHourData(
                    dateTime = start.plusHours(index.toLong()),
                    precipProbability = probability,
                    label = "${index}h",
                    isCurrentHour = false,
                    showLabel = false,
                )
            }

        val debugLogs = mutableListOf<String>()

        PrecipitationGraphRenderer.renderGraph(
            context = context,
            hours = hours,
            widthPx = 700,
            heightPx = 320,
            currentTime = LocalDateTime.now(),
            onDebugLog = { debugLogs.add(it) }
        )

        val logFound = debugLogs.any { it.contains("PLACED end label: 0%") }

        assertTrue(
            "Expected end label placement log in PrecipGraph, but did not find it.\nCaptured logs: $debugLogs",
            logFound,
        )
    }

    @Test
    fun renderGraph_placesFirstRisingLabelBelow() {
        val start = LocalDateTime.now().minusHours(12)
        val hours = listOf(
            PrecipitationGraphRenderer.PrecipHourData(start, 0, "12a", showLabel = false),
            PrecipitationGraphRenderer.PrecipHourData(start.plusHours(1), 0, "1a", showLabel = false),
            PrecipitationGraphRenderer.PrecipHourData(start.plusHours(2), 0, "2a", showLabel = false),
            PrecipitationGraphRenderer.PrecipHourData(start.plusHours(3), 0, "3a", showLabel = false),
            PrecipitationGraphRenderer.PrecipHourData(start.plusHours(4), 0, "4a", showLabel = false),
            PrecipitationGraphRenderer.PrecipHourData(start.plusHours(5), 46, "5a", showLabel = true),
            PrecipitationGraphRenderer.PrecipHourData(start.plusHours(6), 60, "6a", showLabel = true),
            PrecipitationGraphRenderer.PrecipHourData(start.plusHours(7), 70, "7a", showLabel = true)
        )

        val placements = mutableListOf<PrecipitationGraphRenderer.LabelPlacementDebug>()

        PrecipitationGraphRenderer.renderGraph(
            context = context,
            hours = hours,
            widthPx = 800,
            heightPx = 400,
            currentTime = start,
            onLabelPlaced = { placements.add(it) }
        )

        val labelAt5 = placements.find { it.index == 5 }

        assertNotNull("Should have placed a label at index 5", labelAt5)
        assertEquals("Label at index 5 should be the raw 46% (no smoothing)", 46, labelAt5!!.probability)
        assertTrue("Label at index 5 should have 'firstLabelBelowRuleApplied' set", labelAt5.firstLabelBelowRuleApplied)
        assertFalse("Label at index 5 (first rising labeled) should be placed BELOW (placedAbove=false)", labelAt5.placedAbove)
    }

    @Test
    fun renderGraph_drawsHourIconsForEveryHourInZoomedInSpacing() {
        val start = LocalDateTime.now().minusHours(3)
        val hours =
            (0..5).map { index ->
                PrecipitationGraphRenderer.PrecipHourData(
                    dateTime = start.plusHours(index.toLong()),
                    precipProbability = 30 + index,
                    label = "${index}h",
                    iconRes = R.drawable.ic_weather_clear,
                    isSunny = true,
                    showLabel = true,
                )
            }

        val tallIconDrawnIndices = mutableListOf<Int>()

        PrecipitationGraphRenderer.renderGraph(
            context = context,
            hours = hours,
            widthPx = 800,
            heightPx = 600,
            currentTime = start,
            hourLabelSpacingDp = 18f,
            onHourIconDrawn = { tallIconDrawnIndices.add(it) },
        )

        assertEquals(
            "Very tall canvas (>=450dp) stacks icons above labels and keeps every hourly icon including the last",
            hours.indices.toList(),
            tallIconDrawnIndices,
        )

        val compactIconDrawnIndices = mutableListOf<Int>()

        PrecipitationGraphRenderer.renderGraph(
            context = context,
            hours = hours,
            widthPx = 800,
            heightPx = 341,
            currentTime = start,
            hourLabelSpacingDp = 18f,
            onHourIconDrawn = { compactIconDrawnIndices.add(it) },
        )

        assertEquals(
            "Inline canvas (<450dp) omits the last hourly icon to avoid right-edge crowding",
            hours.indices.toList().dropLast(1),
            compactIconDrawnIndices,
        )
    }

    @Test
    fun renderGraph_skipsHourIconsWhenGraphWidthIsTooNarrow() {
        val start = LocalDateTime.now().minusHours(2)
        val hours =
            (0..3).map { index ->
                PrecipitationGraphRenderer.PrecipHourData(
                    dateTime = start.plusHours(index.toLong()),
                    precipProbability = 20 + index,
                    label = "${index}h",
                    iconRes = R.drawable.ic_weather_clear,
                    isSunny = true,
                    showLabel = true,
                )
            }

        val iconDrawnIndices = mutableListOf<Int>()

        PrecipitationGraphRenderer.renderGraph(
            context = context,
            hours = hours,
            widthPx = 360,
            heightPx = 320,
            currentTime = start,
            hourLabelSpacingDp = 18f,
            onHourIconDrawn = { iconDrawnIndices.add(it) },
        )

        assertTrue(
            "Expected no icon callbacks when graph width is below threshold",
            iconDrawnIndices.isEmpty(),
        )
    }
}