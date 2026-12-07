package com.weatherwidget.widget

import com.weatherwidget.shared.graph.DailyBarWidths
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.weatherwidget.test.category.LongDuration
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlinx.coroutines.runBlocking
import java.time.LocalDate


@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(LongDuration::class)
class DailyForecastGraphRendererSizingTest {

    @Test
    fun `day label width scale shrinks only slightly on tight columns`() {
        val scale = DailyGraphLayoutResolver.computeDayLabelWidthScale(dayWidthDp = 60f)

        assertEquals(0.96f, scale, 0.0001f)
    }

    @Test
    fun `day label width scale stays at baseline on standard columns`() {
        val scale = DailyGraphLayoutResolver.computeDayLabelWidthScale(dayWidthDp = 70f)

        assertEquals(1.0f, scale, 0.0001f)
    }

    @Test
    fun `forecast temperature label size uses larger daily baseline`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()

        val sizePx = DailyGraphLayoutResolver.dailyForecastTempLabelSizePx(context.resources.displayMetrics.density)

        assertEquals(24f * context.resources.displayMetrics.density, sizePx, 0.01f)
    }

    @Test
    fun `forecast temperature label size compensates for bitmap downscale`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()

        val sizePx = DailyGraphLayoutResolver.dailyForecastTempLabelSizePx(context.resources.displayMetrics.density, bitmapScale = 0.34f)

        assertEquals(12f * context.resources.displayMetrics.density, sizePx, 0.01f)
    }

    @Test
    fun `forecast temperature label size uses smaller scale for short widgets`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()

        val sizePx = DailyGraphLayoutResolver.dailyForecastTempLabelSizePx(context.resources.displayMetrics.density, heightScaleFactor = 0.92f)

        assertEquals(22.08f * context.resources.displayMetrics.density, sizePx, 0.01f)
    }

    @Test
    fun `forecast temperature label size stays at baseline for tall widgets`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()

        val sizePx = DailyGraphLayoutResolver.dailyForecastTempLabelSizePx(context.resources.displayMetrics.density, heightScaleFactor = 1.0f)

        assertEquals(24f * context.resources.displayMetrics.density, sizePx, 0.01f)
    }

    @Test
    fun `daily bar stroke uses wider baseline and bitmap scale floor`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()

        val density = context.resources.displayMetrics.density
        val fullScale = DailyBarWidths.resolve(
            DailyBarRenderer.barPxPerDp(density), dayWidthPx = 1_000f, todayWidened = false,
        ).forecastPx
        val downscaled = DailyBarWidths.resolve(
            DailyBarRenderer.barPxPerDp(density, bitmapScale = 0.34f), dayWidthPx = 1_000f, todayWidened = false,
        ).forecastPx

        assertEquals(9f * context.resources.displayMetrics.density, fullScale, 0.01f)
        assertEquals(4.5f * context.resources.displayMetrics.density, downscaled, 0.01f)
    }

    @Test
    fun `day label layout keeps baseline size when labels fit`() {
        val today = LocalDate.of(2026, 4, 21)

        val layout = DailyGraphLayoutResolver.resolveDayLabelLayout(
            labels = listOf(
                DailyDayLabelInput(today, "Today", isToday = true),
                DailyDayLabelInput(today.plusDays(1), "Wed"),
                DailyDayLabelInput(today.plusDays(2), "Thu"),
            ),
            baseTextSizePx = 24f,
            maxTextWidthPx = 120f,
        )

        assertEquals(1f, layout.scale, 0.0001f)
        assertEquals(24f, layout.textSizePx, 0.0001f)
        assertFalse(layout.shortenedLabels)
        assertEquals("Today", layout.textByDate[today])
    }

    @Test
    fun `day label layout shrinks labels when shortening does not apply`() {
        val today = LocalDate.of(2026, 4, 21)

        val layout = DailyGraphLayoutResolver.resolveDayLabelLayout(
            labels = listOf(
                DailyDayLabelInput(today, "Monday"),
                DailyDayLabelInput(today.plusDays(1), "Wednesday"),
                DailyDayLabelInput(today.plusDays(2), "Thu"),
            ),
            baseTextSizePx = 40f,
            maxTextWidthPx = 1f,
        )

        assertTrue("Expected labels to shrink. Layout=$layout", layout.scale < 1f)
        assertFalse("Labels should not shorten when no today label is present. Layout=$layout", layout.shortenedLabels)
        assertEquals("Monday", layout.textByDate[today])
    }

    @Test
    fun `day label layout shortens today when minimum scale is not enough`() {
        val today = LocalDate.of(2026, 4, 21)

        val layout = DailyGraphLayoutResolver.resolveDayLabelLayout(
            labels = listOf(
                DailyDayLabelInput(today, "Today", isToday = true),
                DailyDayLabelInput(today.plusDays(1), "Wed"),
                DailyDayLabelInput(today.plusDays(2), "Thu"),
            ),
            baseTextSizePx = 80f,
            maxTextWidthPx = 1f,
        )

        assertTrue(layout.shortenedLabels)
        assertEquals("Tue", layout.textByDate[today])
    }

    @Test
    fun `renderGraph daily labels do not overlap in tight three column layout`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val today = LocalDate.of(2026, 4, 21)
        val labels = mutableListOf<DailyForecastGraphRenderer.DayLabelDrawnDebug>()

        runBlocking {
            DailyForecastGraphRenderer.renderGraph(
                context = context,
                days = listOf(
                    DailyForecastGraphRenderer.DayData(today, "Today", solidLineHigh = 69f, solidLineLow = 54f, isToday = true),
                    DailyForecastGraphRenderer.DayData(today.plusDays(1), "Wed", solidLineHigh = 65f, solidLineLow = 48f),
                    DailyForecastGraphRenderer.DayData(today.plusDays(2), "Thu", solidLineHigh = 68f, solidLineLow = 50f),
                ),
                widthPx = 430,
                heightPx = 518,
                onDayLabelDrawn = labels::add, useCelsius = false,
            )
        }

        assertEquals(3, labels.size)
        labels.zipWithNext().forEach { (left, right) ->
            assertTrue(
                "Expected adjacent day labels not to overlap. left=$left right=$right",
                left.rightX < right.leftX,
            )
        }
    }

    @Test
    fun `undrawn future snapshot does not raise the axis`() {
        // A future column never draws its prior-day snapshot (desktop Nov 3 2026: a 75° snapshot
        // over a 71° bar left the top of the graph empty).
        val today = LocalDate.of(2026, 10, 29)
        val days = listOf(
            DailyForecastGraphRenderer.DayData(today, "Today", 66f, 48f, isToday = true, columnIndex = 0),
            DailyForecastGraphRenderer.DayData(
                today.plusDays(1), "Fri", 71f, 57f, columnIndex = 1, snapshotHigh = 75f, snapshotLow = 58f,
            ),
        )

        val layout = DailyGraphLayoutResolver.resolve(
            days = days, widthPx = 400, heightPx = 300, columns = 2,
            bitmapScale = 1f, density = 1f, useCelsius = false,
        )

        assertEquals(71f, layout.maxTemp, 0.0001f)
    }

    /**
     * Pins Android's bottom stack (graph bottom, low-label baseline) at a phone widget and the Fold
     * cover, so moving it onto the shared DailyBottomStack changes no pixel
     * (plans/261029-shared-daily-bottom-stack.md).
     */
    @Test
    fun `bottom stack geometry is pinned`() {
        val today = LocalDate.of(2026, 10, 29)
        fun pin(widthPx: Int, heightPx: Int, columns: Int, density: Float): Pair<Float, Float?> {
            val days = (0 until columns).map { index ->
                DailyForecastGraphRenderer.DayData(
                    today.plusDays(index.toLong()), if (index == 0) "Today" else "D$index",
                    70f - index, 45f + index, isToday = index == 0, columnIndex = index,
                )
            }
            val layout = DailyGraphLayoutResolver.resolve(
                days = days, widthPx = widthPx, heightPx = heightPx, columns = columns,
                bitmapScale = 1f, density = density, useCelsius = false, todayColumnIndex = 0,
            )
            return layout.graphBottom to DailyColumnRenderer.resolveLowLabelBaseline(days[0], layout)
        }
        val phone = pin(widthPx = 1_008, heightPx = 600, columns = 7, density = 2.625f)
        val cover = pin(widthPx = 884, heightPx = 500, columns = 6, density = 2.625f)
        // Values captured from the pre-DailyBottomStack resolver.
        assertEquals(358.601f, phone.first, 0.01f)
        assertEquals(520.851f, phone.second!!, 0.01f)
        assertEquals(258.601f, cover.first, 0.01f)
        assertEquals(420.851f, cover.second!!, 0.01f)
    }

    @Test
    fun `tall canvas renders day-of-month sub-row below weekday and shows month on 1st`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val dec31 = LocalDate.of(2026, 12, 31)
        val labels = mutableListOf<DailyForecastGraphRenderer.DayLabelDrawnDebug>()

        runBlocking {
            DailyForecastGraphRenderer.renderGraph(
                context = context,
                days = listOf(
                    DailyForecastGraphRenderer.DayData(dec31, "Thu", solidLineHigh = 58f, solidLineLow = 42f, isToday = true),
                    DailyForecastGraphRenderer.DayData(dec31.plusDays(1), "Fri", solidLineHigh = 60f, solidLineLow = 44f),
                    DailyForecastGraphRenderer.DayData(dec31.plusDays(2), "Sat", solidLineHigh = 61f, solidLineLow = 45f),
                ),
                widthPx = 540,
                heightPx = 420,
                onDayLabelDrawn = labels::add,
                useCelsius = false,
            )
        }

        assertEquals(3, labels.size)
        assertEquals("31", labels[0].dateSubLabel)
        assertEquals("Jan 1", labels[1].dateSubLabel)
        assertEquals("2", labels[2].dateSubLabel)
        labels.forEach { label ->
            val subBaseline = requireNotNull(label.dateSubLabelBaselineY)
            assertTrue(
                "Expected date sub-row below weekday label: $label",
                subBaseline > label.baselineY,
            )
        }
    }

    @Test
    fun `compact canvas omits day-of-month sub-row`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val today = LocalDate.of(2026, 12, 7)
        val labels = mutableListOf<DailyForecastGraphRenderer.DayLabelDrawnDebug>()

        runBlocking {
            DailyForecastGraphRenderer.renderGraph(
                context = context,
                days = listOf(
                    DailyForecastGraphRenderer.DayData(today, "Today", solidLineHigh = 58f, solidLineLow = 42f, isToday = true),
                    DailyForecastGraphRenderer.DayData(today.plusDays(1), "Tue", solidLineHigh = 60f, solidLineLow = 44f),
                ),
                widthPx = 400,
                heightPx = 220,
                onDayLabelDrawn = labels::add,
                useCelsius = false,
            )
        }

        assertEquals(2, labels.size)
        labels.forEach { label ->
            assertEquals(null, label.dateSubLabel)
            assertEquals(null, label.dateSubLabelBaselineY)
        }
    }

    @Test
    fun `downscaled tall widget still enables day-of-month sub-row`() {
        val today = LocalDate.of(2026, 12, 7)
        val days = listOf(
            DailyForecastGraphRenderer.DayData(today, "Today", solidLineHigh = 58f, solidLineLow = 42f, isToday = true, columnIndex = 0),
            DailyForecastGraphRenderer.DayData(today.plusDays(1), "Tue", solidLineHigh = 60f, solidLineLow = 44f, columnIndex = 1),
        )
        // 465dp tall widget downscaled to 0.5x bitmap scale at density 2.625 => heightPx = 610
        val layout = DailyGraphLayoutResolver.resolve(
            days = days,
            widthPx = 868,
            heightPx = 610,
            columns = 2,
            bitmapScale = 0.5f,
            density = 2.625f,
            useCelsius = false,
            todayColumnIndex = 0,
        )

        assertTrue(layout.showDateSubLabel)
        assertTrue(layout.bottomStack.hasDateSubLabel)
        assertEquals("7", layout.dateSubLabelTextByDate[today])
        assertEquals("8", layout.dateSubLabelTextByDate[today.plusDays(1)])
    }

    @Test
    fun `three-row inner widget below threshold stays single-row`() {
        val today = LocalDate.of(2026, 12, 7)
        val days = listOf(
            DailyForecastGraphRenderer.DayData(today, "Today", solidLineHigh = 58f, solidLineLow = 42f, isToday = true, columnIndex = 0),
            DailyForecastGraphRenderer.DayData(today.plusDays(1), "Tue", solidLineHigh = 60f, solidLineLow = 44f, columnIndex = 1),
        )
        // Fold 4 3-row inner widget: 662x341dp at density 2.625 downscaled to 661x340px (scale ≈ 0.3799)
        val layout = DailyGraphLayoutResolver.resolve(
            days = days,
            widthPx = 661,
            heightPx = 340,
            columns = 2,
            bitmapScale = 340f / (341f * 2.625f),
            density = 2.625f,
            useCelsius = false,
            todayColumnIndex = 0,
        )

        assertFalse(layout.showDateSubLabel)
        assertFalse(layout.bottomStack.hasDateSubLabel)
        assertTrue(layout.dateSubLabelTextByDate.isEmpty())
    }

    @Test
    fun `foldable emulator widget at 392dp enables day-of-month sub-row`() {
        val today = LocalDate.of(2026, 12, 7)
        val days = listOf(
            DailyForecastGraphRenderer.DayData(today, "Today", solidLineHigh = 58f, solidLineLow = 42f, isToday = true, columnIndex = 0),
            DailyForecastGraphRenderer.DayData(today.plusDays(1), "Tue", solidLineHigh = 60f, solidLineLow = 44f, columnIndex = 1),
        )
        // Generic foldable emulator widget: 594x392dp at density 2.625 downscaled to 584x385px
        val layout = DailyGraphLayoutResolver.resolve(
            days = days,
            widthPx = 584,
            heightPx = 385,
            columns = 2,
            bitmapScale = 385f / (392f * 2.625f),
            density = 2.625f,
            useCelsius = false,
            todayColumnIndex = 0,
        )

        assertTrue(layout.showDateSubLabel)
        assertTrue(layout.bottomStack.hasDateSubLabel)
        assertEquals("7", layout.dateSubLabelTextByDate[today])
        assertEquals("8", layout.dateSubLabelTextByDate[today.plusDays(1)])
    }
}
