package com.weatherwidget.shared.graph

import com.weatherwidget.shared.util.DailyRainLabels
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

@Category(ShortDuration::class)
class DailyRainLabelLayoutTest {

    /** Every label measures 10 px per character × its font scale, 14 px tall, baseline 11 px down. */
    private val host = DailyRainLabelLayout.Host { text, _, fontScale ->
        DailyRainLabelLayout.TextSize(width = text.length * 10f * fontScale, height = 14f, baseline = 11f)
    }

    private fun day(
        highLabelTop: Float?,
        ceiling: Float = 0f,
        peakText: String? = null,
        rawHighLabelTop: Float? = highLabelTop,
        probability: Int = 40,
        daysFromToday: Int = 0,
        peakCeiling: Float = ceiling,
        rainText: String = "$probability%",
        radarText: String? = null,
    ) = DailyRainLabelLayout.layoutDay(
        host,
        DailyRainLabelLayout.DayInput(
            date = "d", rainText = rainText, peakText = peakText, probability = probability, isPast = false,
            daysFromToday = daysFromToday, centerX = 50f, highLabelTop = highLabelTop, snapshotBarTop = null,
            rawHighLabelTop = rawHighLabelTop, ceiling = ceiling, peakCeiling = peakCeiling, pxPerDp = 1f,
            radarText = radarText,
        ),
        "test",
    )

    @Test
    fun `a day amount is laid out 15 percent smaller than a chance`() {
        // emulator-5556, 2026-11-15: Wed ".91in" and Thu ".29in" ran together at the chance's size.
        val chance = day(highLabelTop = 100f, probability = 100)!!
        val amount = day(highLabelTop = 100f, probability = 100, rainText = ".91in")!!
        println("day chance scale=${chance.rain.fontScale} amount scale=${amount.rain.fontScale}")
        assertEquals(DailyRainLabels.DAY_AMOUNT_FONT_SCALE, amount.rain.fontScale / chance.rain.fontScale, 0.001f)
    }

    @Test
    fun `day label tucks onto the high label`() {
        val labels = day(highLabelTop = 100f)!!
        // bottom = high top − RAIN_HIGH_TEMP_GAP_DP (−3 dp → 3 px into the high label).
        assertEquals(100f - DailyRainLabels.RAIN_HIGH_TEMP_GAP_DP, labels.rain.bottom, 0.01f)
        assertEquals(labels.rain.top, labels.rawTop, 0.01f)
    }

    @Test
    fun `day label clamps to the ceiling and reports its unclamped top`() {
        val labels = day(highLabelTop = 10f, ceiling = 5f)!!
        assertEquals(5f, labels.rain.top, 0.01f)
        assertTrue("rawTop=${labels.rawTop}", labels.rawTop < 5f)
    }

    @Test
    fun `raw top follows the unclamped high label`() {
        val labels = day(highLabelTop = 20f, rawHighLabelTop = -30f, ceiling = 0f)!!
        assertEquals(-30f - DailyRainLabels.RAIN_HIGH_TEMP_GAP_DP - 14f, labels.rawTop, 0.01f)
    }

    @Test
    fun `peak sits on the chance label and is dropped at the ceiling`() {
        val fits = day(highLabelTop = 100f, peakText = "1pm")!!
        val peak = checkNotNull(fits.peak)
        assertEquals(fits.rain.top - DailyRainLabels.RAIN_PEAK_GAP_DP, peak.bottom, 0.01f)
        assertTrue("rawTop includes the peak", fits.rawTop <= peak.top)

        val tooHigh = day(highLabelTop = 30f, peakText = "1pm", ceiling = 10f)!!
        assertNull(tooHigh.peak)
        assertTrue("the chance label stays put", tooHigh.rain.top >= 10f)
    }

    @Test
    fun `peak may overlap the header up to the drawable top`() {
        // Fold 4, 2026-11-04 (WAPI, Thu 11%): the graph top was solved so the peak ended exactly on
        // the header ceiling, and the strict check dropped it on a float sliver. The peak may now
        // rise into the header; only the drawable top (Android bitmap top) drops it.
        val ceiling = 20f
        val atTie = checkNotNull(day(highLabelTop = 40f, peakText = "7pm", ceiling = ceiling, peakCeiling = 0f))
        val peak = checkNotNull(atTie.peak) { "peak dropped although it is inside the bitmap" }
        println("peak over header: rainTop=${atTie.rain.top} peakTop=${peak.top} headerCeiling=$ceiling")
        assertTrue("the peak reaches into the header", peak.top < ceiling)
        assertTrue("the chance label still keeps to the header ceiling", atTie.rain.top >= ceiling)

        // The % clamps to a ceiling of 5, so the peak (14 tall, tucked 2) would start at −7.
        val offBitmap = checkNotNull(day(highLabelTop = 10f, peakText = "7pm", ceiling = 5f, peakCeiling = 0f))
        assertNull("a peak above the bitmap top is still dropped", offBitmap.peak)
    }

    @Test
    fun `peak hour font is at least 15 percent smaller than a chance of 30 or less`() {
        // User, 2026-11-04: with the threshold lowered to > 10 %, the hour must not compete with a small %.
        for (probability in 11..30) for (daysFromToday in 0..7) {
            val labels = checkNotNull(day(highLabelTop = 200f, peakText = "1pm", probability = probability, daysFromToday = daysFromToday))
            val peak = checkNotNull(labels.peak) { "peak dropped at $probability% day+$daysFromToday" }
            val ratio = peak.fontScale / labels.rain.fontScale
            println("peak font ratio: $probability% day+$daysFromToday rain=${labels.rain.fontScale} peak=${peak.fontScale} ratio=$ratio")
            assertTrue("$probability% day+$daysFromToday ratio=$ratio", ratio <= 0.85f + 1e-4f)
        }
    }

    @Test
    fun `no high label means no day label`() {
        assertNull(day(highLabelTop = null))
    }

    @Test
    fun `the last column's night label slides right to the canvas edge margin, not centred under its low`() {
        // Emulator 2026-11-18: Wed "60%" sat centred under Wed's low (555.5), 1.9 dp off Tue's "85%".
        val canvasWidth = 586f // the gap centre (582.5) is inside the edge margin, as on the widget
        val columnCenterX = 555f
        val lowInk = DailyRainLabelPlanner.Box(541f, 200f, 569f, 220f)
        val input = DailyRainLabelLayout.NightInput(
            date = "2026-11-25", text = "60%", probability = 60, isPast = false, daysFromToday = 7,
            columnCenterX = columnCenterX, gapCenterX = columnCenterX + 55f / 2f, columnWidth = 55f,
            leftLowInk = lowInk, rightLowInk = null, obstacles = listOf(lowInk),
            floorInkTop = 300f, canvasWidth = canvasWidth, pxPerDp = 1f,
        )
        val label = DailyRainLabelLayout.layoutNights(host, listOf(input), "test").single()
        val right = label.centerX + label.width / 2f
        println("last-column night: centerX=${label.centerX} width=${label.width} right=$right top=${label.top} placement=${label.placement}")
        assertEquals("NIGHT_AT_EDGE", label.placement)
        assertEquals(canvasWidth - DailyRainLabels.RAIN_LABEL_EDGE_MARGIN_DP, right, 0.5f)
        assertTrue("moved right of its column centre", label.centerX > columnCenterX + 1f)
        assertTrue("still below its low", label.top >= lowInk.bottom)
    }

    @Test
    fun `on a downscaled bitmap the last night label's edge margin is 4 screen dp, not 4 device-density dp`() {
        // Fold 4, 2026-11-18: a 0.33x bitmap at density 2.625 showed the 4 dp margin as ~10 dp.
        val p = 2.625f
        val scale = 0.33f
        val canvasWidth = 566f
        val lowInk = DailyRainLabelPlanner.Box(520f, 200f, 548f, 220f)
        val input = DailyRainLabelLayout.NightInput(
            date = "2026-11-25", text = "60%", probability = 60, isPast = false, daysFromToday = 7,
            columnCenterX = 538f, gapCenterX = canvasWidth, columnWidth = 56f,
            leftLowInk = lowInk, rightLowInk = null, obstacles = listOf(lowInk),
            floorInkTop = 380f, canvasWidth = canvasWidth, pxPerDp = p, bitmapScale = scale,
        )
        val label = DailyRainLabelLayout.layoutNights(host, listOf(input), "test").single()
        val right = label.centerX + label.width / 2f
        val expectedMargin = DailyRainLabels.RAIN_LABEL_EDGE_MARGIN_DP * p * scale
        println("downscaled last-column night: right=$right margin=${canvasWidth - right} expected=$expectedMargin placement=${label.placement}")
        assertEquals("NIGHT_AT_EDGE", label.placement)
        // Within one placer search step (stepDp at pxPerDp) of the edge margin; the old margin was 10.5 px.
        val step = NightRainLabelPlacer.DEFAULT_WEIGHTS.stepDp * p
        assertTrue("right $right within a step of ${canvasWidth - expectedMargin}", right <= canvasWidth - expectedMargin + 0.01f && right >= canvasWidth - expectedMargin - step)
    }

    @Test
    fun `column 0 night label slides left to the left canvas edge margin, anchored below its own low`() {
        val canvasWidth = 586f
        val columnCenterX = 31f
        val lowInk = DailyRainLabelPlanner.Box(17f, 200f, 45f, 220f)
        val input = DailyRainLabelLayout.NightInput(
            date = "2026-12-22", text = "60%", probability = 60, isPast = false, daysFromToday = 0,
            columnCenterX = columnCenterX, gapCenterX = columnCenterX - 55f / 2f, columnWidth = 55f,
            leftLowInk = null, rightLowInk = lowInk, obstacles = listOf(lowInk),
            floorInkTop = 300f, canvasWidth = canvasWidth, pxPerDp = 1f,
        )
        val label = DailyRainLabelLayout.layoutNights(host, listOf(input), "test").single()
        val left = label.centerX - label.width / 2f
        println("first-column night: centerX=${label.centerX} width=${label.width} left=$left top=${label.top} placement=${label.placement}")
        assertEquals("NIGHT_AT_EDGE", label.placement)
        assertEquals(DailyRainLabels.RAIN_LABEL_EDGE_MARGIN_DP, left, 0.5f)
        assertTrue("moved left of its column centre", label.centerX < columnCenterX - 1f)
        assertTrue("still below its low", label.top >= lowInk.bottom)
    }

    @Test
    fun `radar line sits on the chance without a peak hour and drops past the peak ceiling`() {
        val noPeak = day(highLabelTop = 100f, radarText = "rain radar")!!
        println("DailyRainLabelLayoutTest radar noPeak rain=${noPeak.rain.top} radar=${noPeak.radar?.top} rawTop=${noPeak.rawTop}")
        assertEquals(noPeak.rain.top - 14f - DailyRainLabels.RAIN_PEAK_GAP_DP, noPeak.radar!!.top, 0.01f)
        assertEquals("ABOVE_RAIN", noPeak.radar!!.placement)
        assertEquals(noPeak.radar!!.top, noPeak.rawTop, 0.01f)

        val withPeak = day(highLabelTop = 100f, peakText = "1pm", radarText = "rain radar")!!
        assertEquals("ABOVE_PEAK", withPeak.radar!!.placement)
        assertTrue(withPeak.radar!!.top < withPeak.peak!!.top)

        // Room for the chance and the peak only: the radar line is dropped, never pushes them down.
        val tight = day(highLabelTop = 30f, peakText = "1pm", radarText = "rain radar", peakCeiling = 0f)!!
        println("DailyRainLabelLayoutTest radar tight rain=${tight.rain.top} peak=${tight.peak?.top} radar=${tight.radar}")
        assertNull(tight.radar)
        assertEquals(withPeak.rain.top - 70f, tight.rain.top, 0.01f)
        assertTrue(tight.peak != null)
    }

    /**
     * 2026-11-30: radar's word goes tiny under the night chance ("40%" over "rain"), never wider than
     * it. The % is placed exactly as without the word, and the word shows only with clear room
     * ("if there isn't room for rain then it shouldn't show").
     */
    @Test
    fun `night radar word goes tiny under the chance only when there is room`() {
        val lowInk = DailyRainLabelPlanner.Box(80f, 200f, 120f, 220f)
        fun input(text: String, radarText: String?, gap: Float, canvasHeight: Float = 600f, obstacles: List<DailyRainLabelPlanner.Box> = listOf(lowInk)) =
            DailyRainLabelLayout.NightInput(
                date = "2026-11-30", text = text, probability = 40, isPast = false, daysFromToday = 0,
                columnCenterX = gap - 50f, gapCenterX = gap, columnWidth = 100f,
                leftLowInk = lowInk, rightLowInk = null, obstacles = obstacles,
                floorInkTop = 400f, canvasWidth = 600f, pxPerDp = 1f, radarText = radarText, canvasHeight = canvasHeight,
            )
        val plain = DailyRainLabelLayout.layoutNights(host, listOf(input("40%", null, 150f)), "test").single()
        assertNull(plain.below)
        listOf("rain", "light echo").forEach { word ->
            val label = DailyRainLabelLayout.layoutNights(host, listOf(input("40%", word, 150f)), "test").single()
            val below = label.below!!
            println("night radar below word=$word main=${label.text}@${label.top} w=${label.width} below=${below.text}@${below.top} w=${below.width} scale=${below.fontScale}/${label.fontScale}")
            // The % does not move for the word.
            assertEquals(plain.top, label.top, 0.01f)
            assertEquals(plain.centerX, label.centerX, 0.01f)
            assertTrue(below.radar)
            assertTrue(below.top > label.top)
            assertTrue(below.width <= label.width + 0.01f)
            assertEquals(label.centerX, below.centerX, 0.01f)
            assertTrue(below.fontScale <= DailyRainLabels.amountFontScale(0f) * DailyRainLabels.NIGHT_SCALE * DailyRainLabels.NIGHT_RADAR_STACK_SCALE + 1e-4f)
        }
        // No room under the %: the canvas ends, or a day name sits there. The word is dropped, the % stays.
        val atBottom = DailyRainLabelLayout.layoutNights(host, listOf(input("40%", "rain", 150f, canvasHeight = plain.bottom + 1f)), "test").single()
        assertNull(atBottom.below)
        assertEquals(plain.top, atBottom.top, 0.01f)
        val dayName = DailyRainLabelPlanner.Box(plain.left, plain.bottom + 2f, plain.right, plain.bottom + 20f)
        val blocked = DailyRainLabelLayout.layoutNights(host, listOf(input("40%", "rain", 150f, obstacles = listOf(lowInk, dayName))), "test").single()
        println("night radar blocked main=${blocked.top} below=${blocked.below}")
        assertNull(blocked.below)
    }

    @Test
    fun `radar and measured labels are sized by amount, never by forecast percent`() {
        fun dayMain(prob: Int?, mm: Float) = DailyRainLabelLayout.layoutDay(
            host,
            DailyRainLabelLayout.DayInput(
                date = "d", rainText = "rain radar", peakText = null, probability = prob, isPast = false,
                daysFromToday = 0, centerX = 50f, highLabelTop = 100f, snapshotBarTop = null,
                ceiling = 0f, pxPerDp = 1f, radar = true, radarMm = mm,
            ),
            "test",
        )!!.rain.fontScale

        fun dayStack(prob: Int, mm: Float) = DailyRainLabelLayout.layoutDay(
            host,
            DailyRainLabelLayout.DayInput(
                date = "d", rainText = "$prob%", peakText = null, probability = prob, isPast = false,
                daysFromToday = 0, centerX = 50f, highLabelTop = 100f, snapshotBarTop = null,
                ceiling = 0f, pxPerDp = 1f, radarText = "rain radar", radarMm = mm,
            ),
            "test",
        )!!.radar!!.fontScale

        val lowInk = DailyRainLabelPlanner.Box(80f, 200f, 120f, 220f)
        fun nightMain(prob: Int?, mm: Float) = DailyRainLabelLayout.layoutNights(
            host,
            listOf(
                DailyRainLabelLayout.NightInput(
                    date = "d", text = "rain radar", probability = prob, isPast = false, daysFromToday = 0,
                    columnCenterX = 100f, gapCenterX = 150f, columnWidth = 100f,
                    leftLowInk = lowInk, rightLowInk = null, obstacles = listOf(lowInk),
                    floorInkTop = 400f, canvasWidth = 600f, pxPerDp = 1f, radar = true, radarMm = mm,
                ),
            ),
            "test",
        ).single().fontScale

        // Invariant to forecast % (0% vs 100% produce identical radar fontScale).
        assertEquals(dayMain(0, 2f), dayMain(100, 2f), 1e-5f)
        assertEquals(dayMain(null, 2f), dayMain(90, 2f), 1e-5f)
        assertEquals(dayStack(5, 2f), dayStack(95, 2f), 1e-5f)
        assertEquals(nightMain(0, 2f), nightMain(100, 2f), 1e-5f)

        // Grows with the estimated amount, on the day amount scale.
        val amount = DailyRainLabels.DAY_AMOUNT_FONT_SCALE
        assertEquals(0.45f * amount, dayMain(0, 0.03f), 1e-5f)
        assertEquals(0.60f * amount, dayMain(0, 2.5f), 1e-4f)
        assertEquals(0.75f * amount, dayMain(0, 25f), 1e-5f)
        assertEquals(DailyRainLabels.amountFontScale(5.633f) * amount, dayStack(22, 5.633f), 1e-5f)
        assertTrue(dayStack(50, 8f) > dayStack(50, 0.5f))
        assertTrue(nightMain(0, 8f) > nightMain(0, 0.5f))

        // A measured ".13in" (3.3 mm) is sized by its amount, the same at a 4% and a 100% forecast.
        fun measured(prob: Int, mm: Float, text: String = ".13in") = DailyRainLabelLayout.layoutDay(
            host,
            DailyRainLabelLayout.DayInput(
                date = "d", rainText = text, peakText = null, probability = prob, isPast = true,
                daysFromToday = -1, centerX = 50f, highLabelTop = 100f, snapshotBarTop = null,
                ceiling = 0f, pxPerDp = 1f, measuredMm = mm,
            ),
            "test",
        )!!.rain.fontScale
        println("measured .13in scale at 4%=${measured(4, 3.3f)} at 100%=${measured(100, 3.3f)} 1in=${measured(4, 25.4f, "1.0in")}")
        assertEquals(measured(4, 3.3f), measured(100, 3.3f), 1e-5f)
        assertEquals(DailyRainLabels.amountFontScale(3.3f) * amount, measured(4, 3.3f), 1e-5f)
        assertTrue(measured(4, 25.4f, "1.0in") > measured(4, 3.3f))
        // Today's radar estimate is never bigger than a measured inch.
        assertTrue(dayStack(22, 5.633f) <= measured(4, 25.4f, "1.0in"))
        // "trace" keeps its own small size.
        assertEquals(DailyRainLabels.rainLabelFontScale(true, 4, -1) * DailyRainLabels.TRACE_FONT_SCALE, measured(4, 0.1f, "trace"), 1e-5f)
    }
}
