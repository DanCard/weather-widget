package com.weatherwidget.shared.fog

import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

/**
 * The fog ellipse's geometry and opacity, and which fog a column shows
 * (plans/261111-daily-bar-morning-fog.md).
 */
@Category(ShortDuration::class)
class FogPatchTest {
    // 50..80 °F over y 300..0: 10 px per degree.
    private val yAt: (Float) -> Float = { t -> (80f - t) * 10f }
    // Fog proper: mist (> 1 SM) is so faint its outer layers round to nothing.
    private val fog = MorningFog(FogLevel.FOG, topTempF = 56.9f, visibilityMi = 0.75f)

    /** Observed fog (or none observed) never reads the hours ahead. */
    private val noAhead: () -> MorningFog? = { error("ahead read") }

    @Test
    fun `fog proper scales across 200 m, 100 m and 30 m pea-soup, mist stays faint, hint draws nothing`() {
        fun alpha(v: Float, level: Int = FogLevel.FOG) = FogOpacity.alpha(MorningFog(level, 55f, v))
        // Fog proper (≤ 1 SM): 42 % at 1 SM -> 65 % at 200 m (⅛ SM) -> 78 % at 100 m -> 90 % at ≤ 30 m pea-soup.
        assertEquals(0.42f, alpha(1f), 0.002f)
        assertEquals(0.497f, alpha(0.5f), 0.002f)
        assertEquals(0.573f, alpha(0.25f), 0.002f)
        assertEquals(0.65f, alpha(0.125f, FogLevel.DENSE), 0.002f)
        assertEquals(0.78f, alpha(FogOpacity.FOG_100M_MI, FogLevel.DENSE), 0.002f)
        assertEquals(0.90f, alpha(FogOpacity.PEASOUP_30M_MI, FogLevel.DENSE), 0.001f)
        assertEquals(0.90f, alpha(0f, FogLevel.DENSE), 0.001f)
        // Mist above 1 SM: 32 % at 6 SM to 40 % at 1 SM (visible on pure-black OLED and desktop, ramping cleanly into 42 % at 1 SM).
        assertEquals(0.32f, alpha(6f, FogLevel.LIGHT), 0.001f)
        assertEquals(0.32f, alpha(10f, FogLevel.LIGHT), 0.001f)
        assertEquals(0.351f, alpha(3f, FogLevel.LIGHT), 0.002f)
        assertEquals(0.375f, alpha(1.75f, FogLevel.LIGHT), 0.002f)
        assertTrue(alpha(1.01f, FogLevel.LIGHT) <= FogOpacity.MIST_MAX_ALPHA)
        // Words only: NWS "Patchy fog" (LIGHT, stand-in 3 SM) stays soft; "Fog" (½ SM) and "Dense Fog" (⅛ SM / 200 m) scale cleanly.
        assertEquals(0.351f, FogOpacity.alpha(MorningFog(FogLevel.LIGHT, 55f, null)), 0.002f)
        assertEquals(0.497f, FogOpacity.alpha(MorningFog(FogLevel.FOG, 55f, null)), 0.002f)
        assertEquals(0.65f, FogOpacity.alpha(MorningFog(FogLevel.DENSE, 55f, null)), 0.002f)
        // A saturation hint is not fog anyone saw.
        assertEquals(0f, FogOpacity.alpha(MorningFog(FogLevel.HINT, 55f, 7f)), 0f)
        assertEquals(0f, FogOpacity.alpha(MorningFog.NONE), 0f)
        assertTrue(FogPatch.plan(MorningFog(FogLevel.HINT, 56f, 7f), 52.8f, 70.9f, yAt, 100f, 60f, 4.5f).isEmpty())
    }

    @Test
    fun `light mist uses gentler outer falloff and outer halo grows monotonically into dense fog`() {
        val tiers = listOf(
            MorningFog(FogLevel.LIGHT, topTempF = 60f, visibilityMi = 6f),
            MorningFog(FogLevel.LIGHT, topTempF = 60f, visibilityMi = 3f),
            MorningFog(FogLevel.LIGHT, topTempF = 60f, visibilityMi = 1.01f),
            MorningFog(FogLevel.FOG, topTempF = 60f, visibilityMi = 1f),
            MorningFog(FogLevel.FOG, topTempF = 60f, visibilityMi = 0.5f),
            MorningFog(FogLevel.DENSE, topTempF = 60f, visibilityMi = FogOpacity.FOG_200M_MI),
            MorningFog(FogLevel.DENSE, topTempF = 60f, visibilityMi = FogOpacity.FOG_100M_MI),
            MorningFog(FogLevel.DENSE, topTempF = 60f, visibilityMi = FogOpacity.PEASOUP_30M_MI),
        )
        assertEquals(FogPatch.MIST_ALPHA_WEIGHT_POWER, FogPatch.style(tiers[0]).alphaWeightPower, 0.001)
        assertEquals(FogPatch.MIST_ALPHA_WEIGHT_POWER, FogPatch.style(tiers[3]).alphaWeightPower, 0.001)
        assertEquals(FogPatch.ALPHA_WEIGHT_POWER, FogPatch.style(tiers[5]).alphaWeightPower, 0.001)

        // Outer-half cumulative opacity (layers covering the visible wings outside Today's triple bars)
        // must be non-trivial at 6 SM (>= 7 %) and grow monotonically as visibility drops.
        fun midHaloAlpha(fog: MorningFog): Float {
            val ovals = FogPatch.plan(fog, lowTempF = 50f, highTempF = 70f, yAt = yAt, centerX = 100f, columnWidth = 60f, inkRadius = 4.5f)
            // Layers whose left edge is at or outside the mid-ellipse (25% in from outer edge).
            val outerHalf = ovals.take(FogPatch.LAYERS / 2)
            return 1f - outerHalf.fold(1f) { clear, o -> clear * (1f - (o.argb ushr 24) / 255f) }
        }
        val halos = tiers.map { midHaloAlpha(it) }
        println("mid-halo alphas across visibility tiers: $halos")
        assertTrue("6 SM mist outer half should be >= 7 % (was ${halos.first()})", halos.first() >= 0.07f)
        halos.zipWithNext().forEach { (lighter, denser) ->
            assertTrue("outer halo must not drop when fog gets denser: $lighter -> $denser", denser >= lighter - 0.002f)
        }
    }

    @Test
    fun `200 m, 100 m and 30 m pea-soup indicators step up monotonically and reserve full visual for 30 m`() {
        val fog200 = MorningFog(FogLevel.DENSE, topTempF = 64f, visibilityMi = FogOpacity.FOG_200M_MI)
        val fog100 = MorningFog(FogLevel.DENSE, topTempF = 64f, visibilityMi = FogOpacity.FOG_100M_MI)
        val fog30 = MorningFog(FogLevel.DENSE, topTempF = 64f, visibilityMi = FogOpacity.PEASOUP_30M_MI)

        val s200 = FogPatch.style(fog200)
        val s100 = FogPatch.style(fog100)
        val s30 = FogPatch.style(fog30)
        assertEquals(FogPatch.FOG_200M_WIDTH_FRACTION, s200.widthFraction, 0.001f)
        assertEquals(FogPatch.FOG_100M_WIDTH_FRACTION, s100.widthFraction, 0.001f)
        assertEquals(FogPatch.WIDTH_FRACTION, s30.widthFraction, 0.001f)
        assertEquals(FogPatch.ALPHA_WEIGHT_POWER, s200.alphaWeightPower, 0.001)
        assertEquals(FogPatch.ALPHA_WEIGHT_POWER, s100.alphaWeightPower, 0.001)
        assertEquals(FogPatch.ALPHA_WEIGHT_POWER, s30.alphaWeightPower, 0.001)

        fun plan(f: MorningFog) = FogPatch.plan(f, lowTempF = 52.8f, highTempF = 70.9f, yAt = yAt, centerX = 100f, columnWidth = 60f, inkRadius = 4.5f)
        fun combinedAlpha(ovals: List<FogPatch.Oval>) =
            1f - ovals.fold(1f) { clear, o -> clear * (1f - (o.argb ushr 24) / 255f) }

        val o200 = plan(fog200)
        val o100 = plan(fog100)
        val o30 = plan(fog30)
        val w200 = o200.first().right - o200.first().left
        val w100 = o100.first().right - o100.first().left
        val w30 = o30.first().right - o30.first().left
        println("200m: w=$w200 a=${combinedAlpha(o200)}; 100m: w=$w100 a=${combinedAlpha(o100)}; 30m: w=$w30 a=${combinedAlpha(o30)}")

        assertTrue("width increases 200m < 100m < 30m: $w200 / $w100 / $w30", w200 < w100 && w100 < w30)
        assertEquals(60f * FogPatch.WIDTH_FRACTION, w30, 0.01f)
        assertEquals(0.65f, combinedAlpha(o200), 0.006f)
        assertEquals(0.78f, combinedAlpha(o100), 0.006f)
        assertEquals(0.90f, combinedAlpha(o30), 0.004f)
        // Below 30 m clamps cleanly to the 30 m pea-soup ceiling.
        assertEquals(o30, plan(fog30.copy(visibilityMi = 0f)))
    }

    @Test
    fun `ellipse sits on the low, reaches the burn-off, wider than the bar`() {
        val ovals = FogPatch.plan(fog, lowTempF = 52.8f, highTempF = 70.9f, yAt = yAt, centerX = 100f, columnWidth = 60f, inkRadius = 4.5f)
        println("ovals=$ovals")
        assertTrue(ovals.size in (FogPatch.LAYERS - 3)..FogPatch.LAYERS) // faint outer layers rounding to 0 are skipped
        val outer = ovals.first()
        val expectedBaseWidth = 60f * FogPatch.style(fog).widthFraction
        // The outermost layers' weighted alpha can round to 0 and be skipped: allow up to three layers' inset.
        fun nearWidth(w: Float, expected: Float) =
            assertTrue("width $w vs $expected", w <= expected + 0.01f && w >= expected * (1f - 6f * FogPatch.INSET_FRACTION))
        // A short fog (top 4° above the low) gets the minimum circle scaled from its base width.
        assertTrue(outer.right - outer.left in expectedBaseWidth * (1f - 6f * FogPatch.INSET_FRACTION)..(expectedBaseWidth * FogPatch.MIN_PATCH_SCALE))
        // A tall fog is its tier's width (~111 % of column at 0.75 SM; 130 % at 30 m pea-soup).
        val tall = FogPatch.plan(fog.copy(topTempF = 66f), 52.8f, 70.9f, yAt, 100f, 60f, 4.5f).first()
        nearWidth(tall.right - tall.left, expectedBaseWidth)
        val peaSoupTall = FogPatch.plan(fog.copy(topTempF = 66f, visibilityMi = FogOpacity.PEASOUP_30M_MI), 52.8f, 70.9f, yAt, 100f, 60f, 4.5f).first()
        assertEquals(60f * FogPatch.WIDTH_FRACTION, peaSoupTall.right - peaSoupTall.left, 0.01f)
        assertTrue(outer.right - outer.left > 9f) // much wider than the 9 px bar
        assertEquals(yAt(52.8f) + 4.5f, outer.bottom, (outer.bottom - outer.top) * FogPatch.BOTTOM_SHRINK * 4f / (FogPatch.LAYERS - 1))
        // Reaches past y(56.9) by the tip allowance.
        assertTrue(outer.top < yAt(56.9f))
        // Nested: each inside the last.
        ovals.zipWithNext().forEach { (a, b) ->
            assertTrue(b.left > a.left && b.right < a.right && b.top > a.top && b.bottom < a.bottom)
        }
        // The layers compound to the target opacity at the centre.
        val combined = 1f - ovals.fold(1f) { clear, o -> clear * (1f - (o.argb ushr 24) / 255f) }
        assertEquals(FogOpacity.alpha(fog), combined, 0.005f)
    }

    @Test
    fun `layers gather low in the ellipse, so the top fades`() {
        val tall = FogPatch.plan(fog.copy(topTempF = 62f, visibilityMi = FogOpacity.PEASOUP_30M_MI), 52.8f, 70.9f, yAt, 100f, 60f, 4.5f)
        val outer = tall.first()
        val inner = tall.last()
        val height = outer.bottom - outer.top
        println("outer=$outer inner=$inner")
        // The innermost (densest) layer sits in the bottom third; its centre well below the outer's.
        assertTrue(inner.top > outer.top + 0.6f * height)
        assertTrue(inner.bottom > outer.bottom - 0.15f * height)
        // Centre-line opacity a quarter of the way up is well over twice that three quarters up.
        fun alphaAt(y: Float) = 1f - tall.filter { y in it.top..it.bottom }
            .fold(1f) { clear, o -> clear * (1f - (o.argb ushr 24) / 255f) }
        val low = alphaAt(outer.bottom - 0.25f * height)
        val high = alphaAt(outer.bottom - 0.75f * height)
        println("alpha low=$low high=$high")
        assertTrue(low > 2.5f * high)
        // Relative to the cap: the layers compound, so a higher cap lifts the top proportionally (0.28 of 0.90).
        assertTrue(high < 0.35f * FogOpacity.MAX_ALPHA)
    }

    @Test
    fun `short patch is a circle, long fog stops at the bar top, none draws nothing`() {
        // Pea-soup (30 m), so full 1.30× width and even the outermost layer's weighted alpha rounds above 0.
        val peaSoup = fog.copy(visibilityMi = FogOpacity.PEASOUP_30M_MI)
        val atLow = FogPatch.plan(peaSoup.copy(topTempF = 52.9f), 52.8f, 70.9f, yAt, 100f, 60f, 4.5f).first()
        assertEquals(atLow.right - atLow.left, atLow.bottom - atLow.top, 0.01f)
        assertEquals(78f * FogPatch.MIN_PATCH_SCALE, atLow.right - atLow.left, 0.01f) // 1.25 × the ellipse width

        val allDay = FogPatch.plan(peaSoup.copy(topTempF = 90f), 52.8f, 70.9f, yAt, 100f, 60f, 4.5f).first()
        assertEquals(yAt(70.9f) - 4.5f, allDay.top, 0.01f)

        assertTrue(FogPatch.plan(MorningFog.NONE, 52.8f, 70.9f, yAt, 100f, 60f, 4.5f).isEmpty())
        assertTrue(FogPatch.plan(null, 52.8f, 70.9f, yAt, 100f, 60f, 4.5f).isEmpty())
        assertTrue(FogPatch.plan(fog, null, 70.9f, yAt, 100f, 60f, 4.5f).isEmpty())
    }

    @Test
    fun `column fog - observed combined with the whole-morning forecast, whatever the time`() {
        val observed = MorningFog(FogLevel.LIGHT, 50f, 3f)
        val forecast = MorningFog(FogLevel.FOG, 56.9f, 0.5f)

        // Open-Meteo, Fold 4 2026-11-11 11:00: observations say only "Light Fog" (3 mi stand-in) while
        // the 11:01 fetch's row holds the morning's 0.0 mi. The old rule read the hours still ahead
        // (one clear hour) and drew the faint observation; the row's dense fog wins now.
        val openMeteoRow = MorningFog(FogLevel.DENSE, 55.3f, 0f)
        val today = DailyMorningFog.forColumn(observed, openMeteoRow, aheadOfNow = noAhead) { null }
        assertEquals(FogLevel.DENSE, today.fog!!.level)
        assertEquals(55.3f, today.fog!!.topTempF!!, 0f)
        assertEquals(0f, today.fog!!.visibilityMi!!, 0f)
        assertEquals("observed+row", today.from)

        // Stronger level, higher top, lower visibility.
        val both = DailyMorningFog.forColumn(observed, forecast, aheadOfNow = noAhead) { null }.fog!!
        assertEquals(FogLevel.FOG, both.level)
        assertEquals(56.9f, both.topTempF!!, 0f)
        assertEquals(0.5f, both.visibilityMi!!, 0f)

        // NWS 2026-11-11: observed mist, the row clear: the observation stands.
        assertEquals(observed, DailyMorningFog.forColumn(observed, MorningFog.NONE, aheadOfNow = noAhead) { null }.fog)

        // No row (a past day fetched before the fog columns): the stored hours.
        val hourly = DailyMorningFog.forColumn(observed, null, aheadOfNow = noAhead) { forecast }
        assertEquals(FogLevel.FOG, hourly.fog!!.level)
        assertEquals("observed+hourly", hourly.from)
        // The row beats the stored hours; the hours are not even read.
        assertEquals(forecast, DailyMorningFog.forColumn(null, forecast, aheadOfNow = noAhead) { error("hours read") }.fog)

        // Future: no observation, the row else the hours.
        assertEquals(forecast, DailyMorningFog.forColumn(null, null, aheadOfNow = noAhead) { forecast }.fog)
        val nothing = DailyMorningFog.forColumn(null, null, aheadOfNow = noAhead) { null }
        assertNull(nothing.fog)
        assertEquals("none", nothing.from)
    }

    @Test
    fun `pre-dawn fog is a third the height and half the width, still on the low`() {
        // User 2026-11-12: "predawn fog [should be] petite. Not very tall. Maybe a third height? Not very wide either."
        val dense = fog.copy(visibilityMi = FogOpacity.PEASOUP_30M_MI) // pea-soup so no outer layer rounds away
        for (top in listOf(52.9f, 56.9f, 66f)) {
            val day = FogPatch.plan(dense.copy(topTempF = top), 52.8f, 70.9f, yAt, 100f, 60f, 4.5f).first()
            val dawn = FogPatch.plan(dense.copy(topTempF = top, predawn = true), 52.8f, 70.9f, yAt, 100f, 60f, 4.5f).first()
            println("top=$top day=$day predawn=$dawn")
            assertEquals((day.bottom - day.top) / 3f, dawn.bottom - dawn.top, 0.01f)
            assertEquals((day.right - day.left) / 2f, dawn.right - dawn.left, 0.01f)
            assertEquals(day.bottom, dawn.bottom, 0.01f)
            assertEquals((day.left + day.right) / 2f, (dawn.left + dawn.right) / 2f, 0.01f)
        }
        // Same opacity: the size says when, the visibility says how thick.
        val dawnLayers = FogPatch.plan(dense.copy(predawn = true), 52.8f, 70.9f, yAt, 100f, 60f, 4.5f)
        val combined = 1f - dawnLayers.fold(1f) { clear, o -> clear * (1f - (o.argb ushr 24) / 255f) }
        assertEquals(FogOpacity.alpha(dense), combined, 0.004f)
    }

    @Test
    fun `combine is pre-dawn only when both sides are`() {
        val dawn = MorningFog(FogLevel.FOG, 53f, 0.5f, predawn = true)
        val daylight = MorningFog(FogLevel.LIGHT, 55f, 3f, predawn = false)
        assertTrue(MorningFog.combine(dawn, dawn.copy(level = FogLevel.DENSE))!!.predawn)
        assertEquals(false, MorningFog.combine(dawn, daylight)!!.predawn)
        assertEquals(false, MorningFog.combine(daylight, dawn)!!.predawn)
        // A clear side leaves the other as it is.
        assertTrue(MorningFog.combine(MorningFog.NONE, dawn)!!.predawn)
        // Stored columns: null predawn (rows before v88) reads as daylight; NONE stores null.
        assertEquals(false, MorningFog.fromColumns(FogLevel.FOG, 53f, 0.5f, null)!!.predawn)
        assertTrue(MorningFog.fromColumns(FogLevel.FOG, 53f, 0.5f, true)!!.predawn)
        assertNull(MorningFog.predawnColumn(MorningFog.NONE))
        assertEquals(true, MorningFog.predawnColumn(dawn))
        // No usable site (NaN before the first fix): no sunrise, never a crash.
        val day = java.time.LocalDate.of(2026, 11, 12)
        assertNull(MorningFogWindow.sunriseMs(day, Double.NaN, Double.NaN))
        assertNull(MorningFogWindow.sunriseMs(day, null, -122.0))
        assertNull(MorningFogWindow.sunriseMs(day, 120.0, -122.0))
    }

    @Test
    fun `column fog - stations that saw no fog cancel forecast fog for the hours gone`() {
        // NWS, Pixel 2026-11-12 07:28: the 00:14 fetch's row holds DENSE 0.24 mi (03-05 visibility only,
        // "Mostly Cloudy"); KNUQ read 10SM CLR all morning, so observed is NONE. The old combine drew it
        // at 77 %. User: "has fog indicator this morning, but there is no fog".
        val nwsRow = MorningFog(FogLevel.DENSE, 52f, 0.24f, predawn = true)
        val rowNeverRead: () -> MorningFog? = { error("hours read") }
        val gone = DailyMorningFog.forColumn(MorningFog.NONE, nwsRow, aheadOfNow = { MorningFog.NONE }, fromHourly = rowNeverRead)
        assertEquals(MorningFog.NONE, gone.fog)
        assertEquals("observed+ahead", gone.from)

        // 02:00, the same morning: nothing foggy observed yet, the forecast fog is still ahead.
        val stillAhead = MorningFog(FogLevel.DENSE, 52f, 0.24f, predawn = true)
        val early = DailyMorningFog.forColumn(MorningFog.NONE, nwsRow, aheadOfNow = { stillAhead }, fromHourly = rowNeverRead)
        assertEquals(stillAhead, early.fog)

        // A saturation hint is not fog seen: past-hour forecast fog stays out, and the hint draws as a hint.
        val hint = MorningFog(FogLevel.HINT, 52f, 8f)
        val hintOnly = DailyMorningFog.forColumn(hint, nwsRow, aheadOfNow = { MorningFog.NONE }, fromHourly = rowNeverRead)
        println("hint-only 07:30: ${hintOnly.fog} alpha=${FogOpacity.alpha(hintOnly.fog!!)}")
        assertEquals(hint, hintOnly.fog)
        assertEquals(0f, FogOpacity.alpha(hintOnly.fog!!), 0f)
        // Before the forecast fog's hours, the fog ahead still shows.
        assertEquals(FogLevel.DENSE, DailyMorningFog.forColumn(hint, nwsRow, aheadOfNow = { stillAhead }, fromHourly = rowNeverRead).fog!!.level)

        // Hours ahead not covered (null): the stations' answer stands.
        assertEquals(MorningFog.NONE, DailyMorningFog.forColumn(MorningFog.NONE, nwsRow, aheadOfNow = { null }, fromHourly = rowNeverRead).fog)

        // METAR light-mist elapsed-hour veto (Mountain View 2026-12-16 Tomorrow.io): overnight 2.5 SM BR
        // mist vetoes elapsed 03-05 dense forecast when vetoElapsedWhenLight=true, while non-METAR
        // word-only Light Fog (vetoElapsedWhenLight=false) keeps combining with the whole-morning row.
        val overnightMist = MorningFog(FogLevel.LIGHT, 39.2f, 2.5f, predawn = true)
        val vetoed = DailyMorningFog.forColumn(
            observed = overnightMist,
            row = nwsRow,
            aheadOfNow = { MorningFog.NONE },
            fromHourly = rowNeverRead,
            vetoElapsedWhenLight = true,
        )
        assertEquals(overnightMist, vetoed.fog)
        assertEquals("observed+ahead", vetoed.from)

        val nonMetarCombined = DailyMorningFog.forColumn(
            observed = overnightMist,
            row = nwsRow,
            aheadOfNow = { MorningFog.NONE },
            fromHourly = rowNeverRead,
            vetoElapsedWhenLight = false,
        )
        assertEquals(FogLevel.DENSE, nonMetarCombined.fog!!.level)
    }
}
