package com.weatherwidget.shared.util

import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.test.category.ShortDuration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import org.junit.experimental.categories.Category

@Category(ShortDuration::class)
class DailyRainLabelsTest {

    @Test
    fun `header scale always rises with probability`() {
        (1 until 100).forEach { p ->
            assertTrue(
                "$p% must draw smaller than ${p + 1}%",
                DailyRainLabels.headerPrecipFontScale(p) < DailyRainLabels.headerPrecipFontScale(p + 1),
            )
        }
    }

    @Test
    fun `header scale meets the step table at each bucket top`() {
        listOf(1, 2, 4, 8, 16, 32, 64).forEach { p ->
            assertEquals(
                "$p%",
                DailyRainLabels.precipProbabilityScaleFactor(p),
                DailyRainLabels.headerPrecipFontScale(p),
                1e-5f,
            )
        }
        assertEquals(1f, DailyRainLabels.headerPrecipFontScale(100), 1e-6f)
        assertEquals(0.3f, DailyRainLabels.headerPrecipFontScale(0), 1e-6f)
    }

    private val originalLocale = Locale.getDefault()
    private val zone = ZoneId.systemDefault()
    private val today = LocalDate.of(2026, 6, 8)

    @After
    fun restoreLocale() {
        Locale.setDefault(originalLocale)
    }

    // ---- thresholds ----

    @Test
    fun thresholdScalesWithDistance() {
        assertEquals(1, DailyRainLabels.getMinimumPrecipProbabilityDay(0))
        assertEquals(5, DailyRainLabels.getMinimumPrecipProbabilityDay(1))
        assertEquals(9, DailyRainLabels.getMinimumPrecipProbabilityDay(2))
        // Night mirrors day.
        assertEquals(9, DailyRainLabels.getMinimumPrecipProbabilityNight(2))
    }

    // ---- rain-label font scale ----

    @Test
    fun probabilityScaleFactorStepsUpWithChance() {
        assertEquals(0.3f, DailyRainLabels.precipProbabilityScaleFactor(1), 1e-6f)
        assertEquals(0.7f, DailyRainLabels.precipProbabilityScaleFactor(15), 1e-6f)
        assertEquals(0.9f, DailyRainLabels.precipProbabilityScaleFactor(50), 1e-6f)
        assertEquals(1.0f, DailyRainLabels.precipProbabilityScaleFactor(90), 1e-6f)
    }

    @Test
    fun historyFontScaleIsProbabilityOnly() {
        // Past days ignore the distance term entirely: the scale is exactly the probability factor
        // regardless of the (meaningless for history) daysFromToday value.
        assertEquals(
            DailyRainLabels.precipProbabilityScaleFactor(15),
            DailyRainLabels.rainLabelFontScale(isPastDate = true, precipProbability = 15, daysFromToday = -1),
            1e-6f,
        )
        assertEquals(
            DailyRainLabels.rainLabelFontScale(isPastDate = true, precipProbability = 15, daysFromToday = -1),
            DailyRainLabels.rainLabelFontScale(isPastDate = true, precipProbability = 15, daysFromToday = -9),
            1e-6f,
        )
    }

    @Test
    fun futureFontScaleShrinksWithDistance() {
        val near = DailyRainLabels.rainLabelFontScale(isPastDate = false, precipProbability = 15, daysFromToday = 1)
        val far = DailyRainLabels.rainLabelFontScale(isPastDate = false, precipProbability = 15, daysFromToday = 6)
        assertEquals(true, far < near)
        // A near-certain day is barely distance-shrunk (probFraction≈1 zeroes the distance term).
        val certainFar = DailyRainLabels.rainLabelFontScale(isPastDate = false, precipProbability = 100, daysFromToday = 6)
        assertEquals(DailyRainLabels.precipProbabilityScaleFactor(100), certainFar, 1e-6f)
    }

    // ---- formatPrecipAmount ----

    @Test
    fun formatsInchesForUsLocale() {
        Locale.setDefault(Locale.US)
        assertEquals(".079in", DailyRainLabels.formatPrecipAmount(2f))    // 2mm ≈ 0.0787in, 3-dp
        assertEquals("1in", DailyRainLabels.formatPrecipAmount(25.4f))    // exactly 1 inch
    }

    @Test
    fun formatsMillimetersForMetricLocale() {
        Locale.setDefault(Locale.FRANCE)
        assertEquals("2mm", DailyRainLabels.formatPrecipAmount(2f))
        assertEquals("12mm", DailyRainLabels.formatPrecipAmount(12.4f))
    }

    @Test
    fun wholeMillimetreAmountsKeepTheirZeros() {
        Locale.setDefault(Locale.FRANCE)
        assertEquals("20mm", DailyRainLabels.formatPrecipAmount(20f))
        assertEquals("100mm", DailyRainLabels.formatPrecipAmount(100.2f))
        Locale.setDefault(Locale.US)
        assertEquals("10in", DailyRainLabels.formatPrecipAmount(254f))
    }

    @Test
    fun amountTooSmallToShowNeverPrintsABareUnit() {
        Locale.setDefault(Locale.US)
        assertEquals("<.001in", DailyRainLabels.formatPrecipAmount(0.01f)) // 0.0004in — was "in"
        assertEquals("0in", DailyRainLabels.formatPrecipAmount(0f))
        Locale.setDefault(Locale.FRANCE)
        assertEquals("<0.1mm", DailyRainLabels.formatPrecipAmount(0.04f)) // was "mm"
        assertEquals(".5mm", DailyRainLabels.formatPrecipAmount(0.5f))
        assertEquals("0mm", DailyRainLabels.formatPrecipAmount(0f))
    }

    // ---- buildDailyRainLabel ----

    @Test
    fun pastDayShowsObservedAmount() {
        Locale.setDefault(Locale.FRANCE)
        val label = DailyRainLabels.buildDailyRainLabel(
            date = today.minusDays(1),
            today = today,
            isPastDate = true,
            precipAmountMm = 99f, // forecast amount must be ignored for past days
            dayPrecipProbability = 80,
            allowTodayRainChanceLabel = true,
            observedPrecipAmountMm = 3f,
        )
        assertEquals("3mm", label)
    }

    @Test
    fun pastDayWithNoObservedRainShowsForecastChance() {
        // No measurable rain fell, but the forecast chance must stay visible in history
        // instead of silently vanishing when the day turns into the past.
        val label = DailyRainLabels.buildDailyRainLabel(
            date = today.minusDays(1),
            today = today,
            isPastDate = true,
            precipAmountMm = 5f, // forecast amount must be ignored for past days
            dayPrecipProbability = 80,
            allowTodayRainChanceLabel = true,
            observedPrecipAmountMm = null,
        )
        assertEquals("80%", label)
    }

    @Test
    fun pastDayWithNoObservedRainAndZeroChanceIsNull() {
        // Dry, zero-chance history stays clean (no clutter of "0%").
        assertNull(
            DailyRainLabels.buildDailyRainLabel(
                date = today.minusDays(1),
                today = today,
                isPastDate = true,
                precipAmountMm = null,
                dayPrecipProbability = 0,
                allowTodayRainChanceLabel = true,
                observedPrecipAmountMm = null,
            ),
        )
        assertNull(
            DailyRainLabels.buildDailyRainLabel(
                date = today.minusDays(1),
                today = today,
                isPastDate = true,
                precipAmountMm = null,
                dayPrecipProbability = null,
                allowTodayRainChanceLabel = true,
                observedPrecipAmountMm = null,
            ),
        )
    }

    @Test
    fun todayShowsAmountWhenTierQualified() {
        Locale.setDefault(Locale.FRANCE)
        // 96% needs > 0.20 in (5.08 mm): 6 mm qualifies, 4 mm stays "96%".
        assertEquals(
            "6mm",
            DailyRainLabels.buildDailyRainLabel(
                date = today,
                today = today,
                isPastDate = false,
                precipAmountMm = 6f,
                dayPrecipProbability = 96,
                allowTodayRainChanceLabel = true,
                observedPrecipAmountMm = null,
            ),
        )
        assertEquals(
            "96%",
            DailyRainLabels.buildDailyRainLabel(
                date = today,
                today = today,
                isPastDate = false,
                precipAmountMm = 4f,
                dayPrecipProbability = 96,
                allowTodayRainChanceLabel = true,
                observedPrecipAmountMm = null,
            ),
        )
    }

    @Test
    fun todayFallsBackToProbabilityWhenAllowed() {
        val label = DailyRainLabels.buildDailyRainLabel(
            date = today,
            today = today,
            isPastDate = false,
            precipAmountMm = null,
            dayPrecipProbability = 40,
            allowTodayRainChanceLabel = true,
            observedPrecipAmountMm = null,
        )
        assertEquals("40%", label)
    }

    @Test
    fun futureSuppressedBelowDistanceThreshold() {
        // 3 days out → threshold = 4*3+1 = 13; 10% is below it.
        val label = DailyRainLabels.buildDailyRainLabel(
            date = today.plusDays(3),
            today = today,
            isPastDate = false,
            precipAmountMm = 2f,
            dayPrecipProbability = 10,
            allowTodayRainChanceLabel = true,
            observedPrecipAmountMm = null,
        )
        assertNull(label)
    }

    @Test
    fun futureShowsProbabilityAboveThreshold() {
        val label = DailyRainLabels.buildDailyRainLabel(
            date = today.plusDays(3),
            today = today,
            isPastDate = false,
            precipAmountMm = null,
            dayPrecipProbability = 60,
            allowTodayRainChanceLabel = true,
            observedPrecipAmountMm = null,
        )
        assertEquals("60%", label)
    }

    @Test
    fun futureShowsAmountAtVeryHighProbability() {
        Locale.setDefault(Locale.FRANCE)
        val label = DailyRainLabels.buildDailyRainLabel(
            date = today.plusDays(2),
            today = today,
            isPastDate = false,
            precipAmountMm = 6f,
            dayPrecipProbability = 100,
            allowTodayRainChanceLabel = true,
            observedPrecipAmountMm = null,
        )
        assertEquals("6mm", label)
    }

    private fun futureDayLabel(probability: Int, amountMm: Float?) = DailyRainLabels.buildDailyRainLabel(
        date = today.plusDays(2),
        today = today,
        isPastDate = false,
        precipAmountMm = amountMm,
        dayPrecipProbability = probability,
        allowTodayRainChanceLabel = true,
        observedPrecipAmountMm = null,
    )

    @Test
    fun shouldShowForecastAmountTierBoundaries() {
        Locale.setDefault(Locale.US)
        // Below 85%: never shows amount even with heavy rain.
        assertFalse(DailyRainLabels.shouldShowForecastAmount(84, 2.0f * 25.4f))

        // >= 85%: requires > 0.25 in (6.35 mm).
        assertFalse(DailyRainLabels.shouldShowForecastAmount(85, 0.25f * 25.4f))
        assertTrue(DailyRainLabels.shouldShowForecastAmount(85, 0.26f * 25.4f))
        assertFalse(DailyRainLabels.shouldShowForecastAmount(94, 0.25f * 25.4f))
        assertTrue(DailyRainLabels.shouldShowForecastAmount(94, 0.26f * 25.4f))

        // >= 95%: requires > 0.20 in (5.08 mm).
        assertFalse(DailyRainLabels.shouldShowForecastAmount(95, 0.20f * 25.4f))
        assertTrue(DailyRainLabels.shouldShowForecastAmount(95, 0.21f * 25.4f))
        assertFalse(DailyRainLabels.shouldShowForecastAmount(96, 0.20f * 25.4f))
        assertTrue(DailyRainLabels.shouldShowForecastAmount(96, 0.21f * 25.4f))

        // >= 97%: requires > 0.15 in (3.81 mm).
        assertFalse(DailyRainLabels.shouldShowForecastAmount(97, 0.15f * 25.4f))
        assertTrue(DailyRainLabels.shouldShowForecastAmount(97, 0.16f * 25.4f))
        assertFalse(DailyRainLabels.shouldShowForecastAmount(99, 0.15f * 25.4f))
        assertTrue(DailyRainLabels.shouldShowForecastAmount(99, 0.16f * 25.4f))

        // 100%: any positive amount qualifies; null or 0 mm does not.
        assertTrue(DailyRainLabels.shouldShowForecastAmount(100, 0.01f * 25.4f))
        assertFalse(DailyRainLabels.shouldShowForecastAmount(100, 0f))
        assertFalse(DailyRainLabels.shouldShowForecastAmount(100, null))
        assertFalse(DailyRainLabels.shouldShowForecastAmount(null, 20f))
    }

    @Test
    fun futureDayUsesTieredAmountRule() {
        Locale.setDefault(Locale.US)
        assertEquals("84%", futureDayLabel(probability = 84, amountMm = 2.6f * 25.4f))
        assertEquals("85%", futureDayLabel(probability = 85, amountMm = 0.25f * 25.4f))
        assertEquals(".26in", futureDayLabel(probability = 85, amountMm = 0.26f * 25.4f))
        assertEquals("95%", futureDayLabel(probability = 95, amountMm = 0.20f * 25.4f))
        assertEquals(".21in", futureDayLabel(probability = 95, amountMm = 0.21f * 25.4f))
        assertEquals("97%", futureDayLabel(probability = 97, amountMm = 0.15f * 25.4f))
        assertEquals(".16in", futureDayLabel(probability = 97, amountMm = 0.16f * 25.4f))
        assertEquals("99%", futureDayLabel(probability = 99, amountMm = 0.15f * 25.4f))
        assertEquals(".01in", futureDayLabel(probability = 100, amountMm = 0.01f * 25.4f))
        assertEquals("100%", futureDayLabel(probability = 100, amountMm = 0f))
        assertEquals("97%", futureDayLabel(probability = 97, amountMm = null))
    }

    @Test
    fun todayUsesSameTieredAmountRuleAsFutureDays() {
        Locale.setDefault(Locale.US)
        fun todayLabel(probability: Int, amountMm: Float?) = DailyRainLabels.buildDailyRainLabel(
            date = today,
            today = today,
            isPastDate = false,
            precipAmountMm = amountMm,
            dayPrecipProbability = probability,
            allowTodayRainChanceLabel = true,
            observedPrecipAmountMm = null,
        )
        assertEquals("84%", todayLabel(84, 50f))
        assertEquals("90%", todayLabel(90, 0.25f * 25.4f))
        assertEquals(".31in", todayLabel(90, 0.31f * 25.4f))
        assertEquals(".16in", todayLabel(97, 0.16f * 25.4f))
        assertEquals(".01in", todayLabel(100, 0.01f * 25.4f))
        assertEquals("100%", todayLabel(100, 0f))
    }

    // ---- buildNightRainLabel ----

    private fun laterNightLabel(probability: Int, amountMm: Float?) = DailyRainLabels.buildNightRainLabel(
        date = today.plusDays(2),
        today = today,
        isPastDate = false,
        nightPrecipProbability = probability,
        observedNightPrecipMm = null,
        forecastNightAmountMm = amountMm,
    )

    @Test
    fun laterNightUsesTieredAmountRule() {
        Locale.setDefault(Locale.US)
        assertEquals("84%", laterNightLabel(probability = 84, amountMm = 2.6f * 25.4f))
        assertEquals("85%", laterNightLabel(probability = 85, amountMm = 0.25f * 25.4f))
        assertEquals(".26in", laterNightLabel(probability = 85, amountMm = 0.26f * 25.4f))
        assertEquals("95%", laterNightLabel(probability = 95, amountMm = 0.20f * 25.4f))
        assertEquals(".21in", laterNightLabel(probability = 95, amountMm = 0.21f * 25.4f))
        assertEquals("97%", laterNightLabel(probability = 97, amountMm = 0.15f * 25.4f))
        assertEquals(".16in", laterNightLabel(probability = 97, amountMm = 0.16f * 25.4f))
        assertEquals(".01in", laterNightLabel(probability = 100, amountMm = 0.01f * 25.4f))
        assertEquals("97%", laterNightLabel(probability = 97, amountMm = null))
    }

    @Test
    fun nightPastShowsObservedAmount() {
        Locale.setDefault(Locale.FRANCE)
        val label = DailyRainLabels.buildNightRainLabel(
            date = today.minusDays(1),
            today = today,
            isPastDate = true,
            nightPrecipProbability = 50,
            observedNightPrecipMm = 2f,
        )
        assertEquals("2mm", label)
    }

    @Test
    fun nightPastWithNoObservedRainShowsForecastChance() {
        // Reported case: NWS forecast 15% night chance, no measurable rain fell — the label
        // must stay as "15%" in history instead of disappearing.
        assertEquals(
            "15%",
            DailyRainLabels.buildNightRainLabel(
                date = today.minusDays(1),
                today = today,
                isPastDate = true,
                nightPrecipProbability = 15,
                observedNightPrecipMm = null,
            ),
        )
        // Zero/absent chance with no observed rain stays blank.
        assertNull(
            DailyRainLabels.buildNightRainLabel(
                date = today.minusDays(1),
                today = today,
                isPastDate = true,
                nightPrecipProbability = 0,
                observedNightPrecipMm = null,
            ),
        )
    }

    @Test
    fun nightFutureGatedByThreshold() {
        // 3 days out → 2 nights ahead → threshold 9; 5% suppressed, 30% shown.
        assertNull(
            DailyRainLabels.buildNightRainLabel(
                date = today.plusDays(3), today = today, isPastDate = false,
                nightPrecipProbability = 5, observedNightPrecipMm = null,
            ),
        )
        assertEquals(
            "30%",
            DailyRainLabels.buildNightRainLabel(
                date = today.plusDays(3), today = today, isPastDate = false,
                nightPrecipProbability = 30, observedNightPrecipMm = null,
            ),
        )
        // Tomorrow's night (tonight, 0 nights ahead) has threshold 1%: 4% shown.
        assertEquals(
            "4%",
            DailyRainLabels.buildNightRainLabel(
                date = today.plusDays(1), today = today, isPastDate = false,
                nightPrecipProbability = 4, observedNightPrecipMm = null,
            ),
        )
    }

    // ---- calculateDayNightPrecipProbabilities ----

    private fun hour(date: LocalDate, h: Int, prob: Int, source: String = WeatherSource.NWS.id): HourlyForecast {
        val ms = date.atTime(h, 0).atZone(zone).toInstant().toEpochMilli()
        return HourlyForecast(dateTime = ms, temperature = 60f, condition = "Rain", precipProbability = prob, source = source)
    }

    @Test
    fun dayNightWindowsTakeMaxPerWindow() {
        val target = today
        val hourly = listOf(
            hour(target.minusDays(1), 22, 40), // preceding night (after 8pm)
            hour(target, 5, 90),               // preceding night (before 8am) -> nightMax 90
            hour(target, 9, 20),               // day
            hour(target, 15, 70),              // day  -> dayMax 70
        )
        val result = DailyRainLabels.calculateDayNightPrecipProbabilities(hourly, target, WeatherSource.NWS.id, zoneId = zone)
        assertEquals(70, result.dayMax)
        assertEquals(90, result.nightMax)
    }

    @Test
    fun fallsBackToGenericGapWhenNoSourceRows() {
        val target = today
        val hourly = listOf(
            hour(target, 15, 55, source = WeatherSource.GENERIC_GAP.id),
        )
        // Display source has no rows → fall back to GENERIC_GAP.
        val result = DailyRainLabels.calculateDayNightPrecipProbabilities(hourly, target, WeatherSource.NWS.id, zoneId = zone)
        assertEquals(55, result.dayMax)
        assertNull(result.nightMax)
    }

    // ---- resolveDailyLabelPrecip (Android/desktop parity for the daily rain %) ----

    @Test
    fun nwsUsesHourlyWindowMaxLikeOtherSources() {
        // NWS shown as NWS gets NO special treatment: the hourly 8am-8pm window max wins over NWS's
        // native period chance. (Deliberate reversal of the old NWS-direct branch — NWS periods run
        // 6am/6pm, so trusting them made the effective night cutoff 6am instead of the app-wide 8am
        // and dropped 6-8am rain from "tonight".)
        val hourly = listOf(hour(today, 14, 2))
        val resolved = DailyRainLabels.resolveDailyLabelPrecip(
            isPast = false,
            displaySourceId = WeatherSource.NWS.id,
            daytimePrecipProbability = 15,
            nighttimePrecipProbability = 8,
            precipProbability = 99,
            hourly = hourly,
            targetDate = today,
            zoneId = zone,
        )
        assertEquals(2, resolved.dayPrecip)
        assertEquals(8, resolved.nightPrecip) // no hourly night rows -> period fallback
    }

    @Test
    fun nightWindowIncludesEarlyMorningHoursNwsPeriodExcludes() {
        // Regression (2026-07-04): NWS hourly said 14% at 7am but the night label showed NWS's
        // period chance of 9% — NWS periods end at 6am, orphaning 6-8am rain. The night window
        // max ((date-1) 8pm -> date 8am) must win over the period field.
        val hourly = listOf(
            hour(today, 5, 9),
            hour(today, 7, 14),
        )
        val resolved = DailyRainLabels.resolveDailyLabelPrecip(
            isPast = false,
            displaySourceId = WeatherSource.NWS.id,
            daytimePrecipProbability = 0,
            nighttimePrecipProbability = 9,
            precipProbability = null,
            hourly = hourly,
            targetDate = today,
            zoneId = zone,
        )
        assertEquals(14, resolved.nightPrecip)
    }

    @Test
    fun fallsBackToDailyPrecipWhenHourlyAndPeriodChanceMissing() {
        val resolved = DailyRainLabels.resolveDailyLabelPrecip(
            isPast = false,
            displaySourceId = WeatherSource.NWS.id,
            daytimePrecipProbability = null,
            nighttimePrecipProbability = null,
            precipProbability = 30,
            hourly = emptyList(),
            targetDate = today,
            zoneId = zone,
        )
        assertEquals(30, resolved.dayPrecip)
        assertNull(resolved.nightPrecip)
    }

    @Test
    fun nonNwsUsesHourlyWindowMaxWithPeriodFallback() {
        // Open-Meteo shown as Open-Meteo: not the direct-NWS path → hourly 8am-8pm / preceding 8pm-8am max wins.
        val hourly = listOf(
            hour(today.minusDays(1), 22, 40, source = WeatherSource.OPEN_METEO.id),
            hour(today, 15, 60, source = WeatherSource.OPEN_METEO.id),
        )
        val resolved = DailyRainLabels.resolveDailyLabelPrecip(
            isPast = false,
            displaySourceId = WeatherSource.OPEN_METEO.id,
            daytimePrecipProbability = 99, // period fields ignored when hourly has rows
            nighttimePrecipProbability = 99,
            precipProbability = null,
            hourly = hourly,
            targetDate = today,
            zoneId = zone,
        )
        assertEquals(60, resolved.dayPrecip)
        assertEquals(40, resolved.nightPrecip)
    }

    @Test
    fun pastDayReturnsPeriodFieldsForIconNotHourly() {
        // Past days label from observed amounts; these resolved values only feed the icon, and must
        // mirror Android's past-day path (period fields, no hourly recompute).
        val resolved = DailyRainLabels.resolveDailyLabelPrecip(
            isPast = true,
            displaySourceId = WeatherSource.OPEN_METEO.id,
            daytimePrecipProbability = 12,
            nighttimePrecipProbability = 7,
            precipProbability = 50,
            hourly = listOf(hour(today.minusDays(1), 15, 90, source = WeatherSource.OPEN_METEO.id)),
            targetDate = today.minusDays(1),
            zoneId = zone,
        )
        assertEquals(12, resolved.dayPrecip)
        assertEquals(7, resolved.nightPrecip)
    }

    @Test
    fun pastNwsNightOnlyChanceDoesNotLeakIntoDaytimeLabel() {
        // Regression: a past NWS day with a night-only chance (daytime=null, night=15,
        // precipProbability=15). The isPast branch must NOT apply the `?: precipProbability` daytime
        // fallback, so the night chance does not surface as a spurious daytime label on the bar.
        val resolved = DailyRainLabels.resolveDailyLabelPrecip(
            isPast = true,
            displaySourceId = WeatherSource.NWS.id,
            daytimePrecipProbability = null,
            nighttimePrecipProbability = 15,
            precipProbability = 15,
            hourly = emptyList(),
            targetDate = today.minusDays(1),
            zoneId = zone,
        )
        assertNull(resolved.dayPrecip)
        assertEquals(15, resolved.nightPrecip)
    }

    @Test
    fun pastDayPrefersStoredSnapshotOverRawPeriodFields() {
        // Once a day is history, the label should replay the value snapshotted into daily_history
        // while the day was still live (e.g. 14%, the hourly window max) rather than falling back to
        // NWS's raw period fields (9%), which is exactly the bug this storage feature fixes.
        val resolved = DailyRainLabels.resolveDailyLabelPrecip(
            isPast = true,
            displaySourceId = WeatherSource.NWS.id,
            daytimePrecipProbability = 0,
            nighttimePrecipProbability = 9,
            precipProbability = null,
            hourly = emptyList(),
            targetDate = today.minusDays(1),
            zoneId = zone,
            storedDayPrecipChance = 2,
            storedNightPrecipChance = 14,
        )
        assertEquals(2, resolved.dayPrecip)
        assertEquals(14, resolved.nightPrecip)
    }

    @Test
    fun pastDayFallsBackToPeriodFieldsWhenNoStoredSnapshot() {
        // Rows written before this feature existed have null stored chances; must fall back to the
        // legacy raw period fields rather than surfacing null/blank labels.
        val resolved = DailyRainLabels.resolveDailyLabelPrecip(
            isPast = true,
            displaySourceId = WeatherSource.NWS.id,
            daytimePrecipProbability = 12,
            nighttimePrecipProbability = 9,
            precipProbability = null,
            hourly = emptyList(),
            targetDate = today.minusDays(1),
            zoneId = zone,
            storedDayPrecipChance = null,
            storedNightPrecipChance = null,
        )
        assertEquals(12, resolved.dayPrecip)
        assertEquals(9, resolved.nightPrecip)
    }

    @Test
    fun resolveLiveDayNightChanceMatchesNonPastResolveDailyLabelPrecip() {
        // Anti-drift: the function used to snapshot storage values must be identical to what the
        // live (non-past) label path computes, for the same inputs.
        val hourly = listOf(
            hour(today, 7, 14, source = WeatherSource.NWS.id),
            hour(today, 14, 2),
        )
        val live = DailyRainLabels.resolveLiveDayNightChance(
            displaySourceId = WeatherSource.NWS.id,
            daytimePrecipProbability = 15,
            nighttimePrecipProbability = 9,
            precipProbability = 99,
            hourly = hourly,
            targetDate = today,
            zoneId = zone,
        )
        val viaResolve = DailyRainLabels.resolveDailyLabelPrecip(
            isPast = false,
            displaySourceId = WeatherSource.NWS.id,
            daytimePrecipProbability = 15,
            nighttimePrecipProbability = 9,
            precipProbability = 99,
            hourly = hourly,
            targetDate = today,
            zoneId = zone,
        )
        assertEquals(live, viaResolve)
        assertEquals(2, live.dayPrecip)
        assertEquals(14, live.nightPrecip)
    }

    @Test
    fun `night-only rain does not repeat the total on the day label`() {
        // Emulator, 2026-09-03 NWS: every observation with a non-null amount fell between 22:31
        // and 23:55, so the row stored total=1.1, day=null, night=1.1. The old
        // `precipDayMm ?: precipAmountMm` printed .043in on BOTH labels.
        assertNull(
            DailyRainLabels.resolveObservedDayPrecip(dayMm = null, nightMm = 1.1f, totalMm = 1.1f),
        )
    }

    @Test
    fun `day-only rain still shows on the day label`() {
        assertEquals(
            0.8f,
            DailyRainLabels.resolveObservedDayPrecip(dayMm = 0.8f, nightMm = null, totalMm = 0.8f),
        )
    }

    @Test
    fun `a real split is passed through untouched`() {
        assertEquals(
            0.052f,
            DailyRainLabels.resolveObservedDayPrecip(dayMm = 0.052f, nightMm = 0.021f, totalMm = 0.073f),
        )
    }

    @Test
    fun `an unsplit row falls back to the daily total`() {
        // Pre-split rows and total-only sources: the day label is the only place the amount can go.
        assertEquals(
            1.1f,
            DailyRainLabels.resolveObservedDayPrecip(dayMm = null, nightMm = null, totalMm = 1.1f),
        )
    }

    @Test
    fun `a measured-dry daytime keeps a zero rather than borrowing the night`() {
        assertEquals(
            0f,
            DailyRainLabels.resolveObservedDayPrecip(dayMm = 0f, nightMm = 0.508f, totalMm = 0.508f),
        )
    }

    @Test
    fun `night-only rain leaves the day label showing the forecast chance`() {
        Locale.setDefault(Locale.US)
        val today = LocalDate.of(2026, 9, 4)
        val yesterday = today.minusDays(1)
        val label = DailyRainLabels.buildDailyRainLabel(
            date = yesterday,
            today = today,
            isPastDate = true,
            precipAmountMm = null,
            dayPrecipProbability = 31,
            allowTodayRainChanceLabel = true,
            observedPrecipAmountMm = DailyRainLabels.resolveObservedDayPrecip(
                dayMm = null,
                nightMm = 1.1f,
                totalMm = 1.1f,
            ),
        )
        val nightLabel = DailyRainLabels.buildNightRainLabel(
            date = yesterday,
            today = today,
            isPastDate = true,
            nightPrecipProbability = 25,
            observedNightPrecipMm = 1.1f,
        )
        assertEquals("31%", label)
        assertEquals(".043in", nightLabel)
    }

    // ---- days past the 72 h hourly store (performance/261010-daily-view-summaries-instead-of-far-hourly.md) ----

    /**
     * NWS day 5: its own 12-hour period chance (30) is on the row, and so is the hourly max the fetch
     * saw (60). The display has always preferred the hourly max; with hourly stored to 72 h it comes
     * from the row, so the label does not change.
     */
    @Test
    fun `a day past the stored hourly shows the row's hourly max before the provider's period chance`() {
        val day5 = today.plusDays(5)
        val resolved = DailyRainLabels.resolveDailyLabelPrecip(
            isPast = false,
            displaySourceId = WeatherSource.NWS.id,
            daytimePrecipProbability = 30,
            nighttimePrecipProbability = 20,
            precipProbability = 30,
            hourly = emptyList(),
            targetDate = day5,
            zoneId = zone,
            hourlySummary = DailyHourlySummaries.Summary(noonCloudPercent = null, dayPrecipMax = 60, nightPrecipMax = 45),
        )
        assertEquals(60, resolved.dayPrecip)
        assertEquals(45, resolved.nightPrecip)
    }

    @Test
    fun `no hourly and no row max still falls back to the provider's period chance`() {
        val resolved = DailyRainLabels.resolveDailyLabelPrecip(
            isPast = false,
            displaySourceId = WeatherSource.NWS.id,
            daytimePrecipProbability = 30,
            nighttimePrecipProbability = 20,
            precipProbability = 35,
            hourly = emptyList(),
            targetDate = today.plusDays(5),
            zoneId = zone,
            hourlySummary = DailyHourlySummaries.Summary(),
        )
        assertEquals(30, resolved.dayPrecip)
        assertEquals(20, resolved.nightPrecip)
    }

    @Test
    fun `the row's value wins over stored hourly, which may be older`() {
        val day = today.plusDays(1)
        val hourly = (0 until 48).map { h ->
            HourlyForecast(
                dateTime = day.atStartOfDay(zone).toInstant().toEpochMilli() + h * 3_600_000L,
                temperature = 60f,
                condition = "Rain",
                precipProbability = 25,
                source = WeatherSource.NWS.id,
            )
        }
        val resolved = DailyRainLabels.resolveDailyLabelPrecip(
            isPast = false,
            displaySourceId = WeatherSource.NWS.id,
            daytimePrecipProbability = 30,
            nighttimePrecipProbability = 20,
            precipProbability = 30,
            hourly = hourly,
            targetDate = day,
            zoneId = zone,
            hourlySummary = DailyHourlySummaries.Summary(dayPrecipMax = 90, nightPrecipMax = 90),
        )
        assertEquals(90, resolved.dayPrecip)
        assertEquals(90, resolved.nightPrecip)
    }

    @Test
    fun `a row without its hourly max still reads the stored hourly, as before`() {
        val day = today.plusDays(1)
        val hourly = (0 until 48).map { h ->
            HourlyForecast(
                dateTime = day.atStartOfDay(zone).toInstant().toEpochMilli() + h * 3_600_000L,
                temperature = 60f,
                condition = "Rain",
                precipProbability = 25,
                source = WeatherSource.NWS.id,
            )
        }
        val resolved = DailyRainLabels.resolveDailyLabelPrecip(
            isPast = false,
            displaySourceId = WeatherSource.NWS.id,
            daytimePrecipProbability = 30,
            nighttimePrecipProbability = 20,
            precipProbability = 30,
            hourly = hourly,
            targetDate = day,
            zoneId = zone,
            hourlySummary = DailyHourlySummaries.Summary(),
        )
        assertEquals(25, resolved.dayPrecip)
        assertEquals(25, resolved.nightPrecip)
    }

    // ---- observed trace (plans/261021-observed-rain-trace.md) ----

    @Test
    fun `night labels shrink only trace`() {
        assertEquals(0.75f, DailyRainLabels.traceFontScale(PrecipTrace.LABEL), 0f)
        assertEquals(1f, DailyRainLabels.traceFontScale(".01in"), 0f)
        assertEquals(1f, DailyRainLabels.traceFontScale("40%"), 0f)
    }

    @Test
    fun `day labels draw an amount 15 percent smaller than a chance`() {
        assertEquals(0.75f, DailyRainLabels.dayLabelKindFontScale(PrecipTrace.LABEL), 0f)
        assertEquals(0.85f, DailyRainLabels.dayLabelKindFontScale(".91in"), 0f)
        assertEquals(0.85f, DailyRainLabels.dayLabelKindFontScale("3mm"), 0f)
        assertEquals(0.85f, DailyRainLabels.dayLabelKindFontScale("<.001in"), 0f)
        assertEquals(1f, DailyRainLabels.dayLabelKindFontScale("40%"), 0f)
    }

    @Test
    fun `amountFontScale grows on a log curve from 0_45 at a hundredth of an inch to 0_75 at an inch`() {
        assertEquals(0.45f, DailyRainLabels.amountFontScale(0f), 1e-5f)
        assertEquals(0.45f, DailyRainLabels.amountFontScale(0.25f), 1e-5f)
        assertEquals(0.60f, DailyRainLabels.amountFontScale(2.5f), 1e-4f)
        assertEquals(0.75f, DailyRainLabels.amountFontScale(25f), 1e-5f)
        assertEquals(0.75f, DailyRainLabels.amountFontScale(250f), 1e-5f)
        val steps = listOf(0.3f, 0.6f, 1.2f, 5f, 12f, 24f).map(DailyRainLabels::amountFontScale)
        println("amountFontScale steps=$steps")
        assertEquals(steps.sorted(), steps)
        assertEquals(steps.size, steps.toSet().size)
    }

    /** Rate × 10-min step per frame colour; 2026-11-30's day window: 19 blue, 3 green, 2 heavy → 5.6 mm. */
    @Test
    fun `radar estimated amount sums each frame's colour rate over its 10-minute step`() {
        fun frame(r: Int, g: Int, b: Int, min: Long) = com.weatherwidget.shared.radar.RadarFrameRow(
            37.417, -122.089, min * 60_000L, r, g, b, 255, fetchedAt = 0L,
        )
        val sum = { frames: List<com.weatherwidget.shared.radar.RadarFrameRow> ->
            com.weatherwidget.shared.radar.RadarRain.summarize(frames)!!.estimatedMm()
        }
        assertEquals(0.2f / 6, sum(listOf(frame(86, 149, 193, 10))), 1e-5f)
        assertEquals(2f / 6, sum(listOf(frame(34, 214, 63, 10))), 1e-5f)
        assertEquals(12f / 6, sum(listOf(frame(230, 30, 30, 10))), 1e-5f)
        val today = (0 until 19).map { frame(73, 99, 161, 10L * it) } +
            (19 until 22).map { frame(34, 214, 63, 10L * it) } +
            (22 until 24).map { frame(230, 30, 30, 10L * it) }
        val mm = sum(today)
        println("radar estimatedMm 2026-11-30 mix=$mm scale=${DailyRainLabels.amountFontScale(mm)}")
        assertEquals(5.633f, mm, 1e-3f)
        // Synthetic summary without frames: wet minutes at the kind's rate.
        assertEquals(1f, com.weatherwidget.shared.radar.RadarRain.Summary(com.weatherwidget.shared.radar.RadarRain.Kind.RAIN, 30).estimatedMm(), 1e-5f)
    }

    @Test
    fun `a past day with only a trace reads trace, day and night`() {
        Locale.setDefault(Locale.US)
        val yesterday = today.minusDays(1)
        assertEquals(
            "trace",
            DailyRainLabels.buildDailyRainLabel(
                date = yesterday, today = today, isPastDate = true, precipAmountMm = 2.33f,
                dayPrecipProbability = 80, allowTodayRainChanceLabel = true,
                observedPrecipAmountMm = PrecipTrace.MM,
            ),
        )
        assertEquals(
            "trace",
            DailyRainLabels.buildNightRainLabel(
                date = yesterday, today = today, isPastDate = true,
                nightPrecipProbability = 40, observedNightPrecipMm = 3 * PrecipTrace.MM,
            ),
        )
    }

    @Test
    fun `a trace plus a measured amount reads the amount`() {
        Locale.setDefault(Locale.US)
        assertEquals(".01in", DailyRainLabels.formatObservedPrecipAmount(0.254f + PrecipTrace.MM))
    }

    @Test
    fun `a tiny forecast amount is never called a trace`() {
        Locale.setDefault(Locale.US)
        assertEquals("<.001in", DailyRainLabels.formatPrecipAmount(PrecipTrace.MM))
    }

    // ---- night forecast amount ----

    private val nightZone = java.time.ZoneId.of("America/Los_Angeles")

    private fun nightRows(
        date: LocalDate,
        hours: Int = 12,
        stepHours: Int = 1,
        amount: (Int) -> Float? = { 0.5f },
    ): List<HourlyForecast> {
        val start = date.minusDays(1).atTime(20, 0).atZone(nightZone).toInstant().toEpochMilli()
        return (0 until hours step stepHours).map { h ->
            HourlyForecast(
                dateTime = start + h * 3_600_000L,
                temperature = 50f,
                condition = "Rain",
                precipProbability = 100,
                precipAmountMm = amount(h),
                source = "OPEN_WEATHER_MAP",
                locationLat = 37.42,
                locationLon = -122.09,
            )
        }
    }

    private fun nightAmount(rows: List<HourlyForecast>, date: LocalDate) =
        DailyRainLabels.nightForecastAmountMm(rows, "OPEN_WEATHER_MAP", 37.42, -122.09, date, nightZone)

    @Test
    fun nightAmountSumsTheWholeWindow() {
        val date = LocalDate.of(2026, 11, 10)
        assertEquals(6f, nightAmount(nightRows(date), date)!!, 0.001f)
    }

    @Test
    fun nightAmountCountsTheExtraHourWhenClocksFallBack() {
        // Fall-back night is Sat 2026-10-31 20:00 -> Sun 2026-11-01 08:00 (13 hours), belonging to Sun Nov 1.
        val date = LocalDate.of(2026, 11, 1)
        assertEquals(6.5f, nightAmount(nightRows(date, hours = 13), date)!!, 0.001f)
    }

    @Test
    fun nightAmountSumsAThreeHourlySeries() {
        val date = LocalDate.of(2026, 11, 10)
        val rows = nightRows(date, stepHours = 3, amount = { 1.5f })
        assertEquals(6f, nightAmount(rows, date)!!, 0.001f)
    }

    @Test
    fun nightAmountIsNullWhenTheWindowIsNotFullyCovered() {
        val date = LocalDate.of(2026, 11, 10)
        assertNull(nightAmount(nightRows(date, hours = 8), date))
        assertNull(nightAmount(nightRows(date).drop(3), date))
    }

    @Test
    fun nightAmountIsNullForAHoleInsideTheWindow() {
        val date = LocalDate.of(2026, 11, 10)
        assertNull(nightAmount(nightRows(date).filterIndexed { i, _ -> i != 5 }, date))
    }

    @Test
    fun nightAmountIsNullWhenAnHourHasNoAmount() {
        val date = LocalDate.of(2026, 11, 10)
        assertNull(nightAmount(nightRows(date, amount = { if (it == 4) null else 0.5f }), date))
    }

    @Test
    fun nightAmountIgnoresOtherSourcesAndClimateFiller() {
        val date = LocalDate.of(2026, 11, 10)
        val rows = nightRows(date).map { it.copy(source = WeatherSource.GENERIC_GAP.id) }
        assertNull(nightAmount(rows, date))
    }

    // ---- day forecast amount (8am–8pm) ----

    private fun dayRows(date: LocalDate, from: Int = 0, until: Int = 24, amount: (Int) -> Float? = { 0.5f }) =
        (from until until).map { h ->
            HourlyForecast(
                dateTime = date.atTime(h, 0).atZone(nightZone).toInstant().toEpochMilli(),
                temperature = 50f,
                condition = "Rain",
                precipProbability = 100,
                precipAmountMm = amount(h),
                source = "OPEN_WEATHER_MAP",
                locationLat = 37.42,
                locationLon = -122.09,
            )
        }

    private fun dayAmount(rows: List<HourlyForecast>, date: LocalDate) =
        DailyRainLabels.dayForecastAmountMm(rows, "OPEN_WEATHER_MAP", 37.42, -122.09, date, nightZone)

    @Test
    fun dayAmountSumsOnlyEightAmToEightPm() {
        val date = LocalDate.of(2026, 11, 13)
        // 1 mm every evening hour, 0.1 mm otherwise: the 8pm–midnight rain belongs to the night.
        val rows = dayRows(date) { if (it >= 20) 1f else 0.1f }
        val amount = dayAmount(rows, date)
        println("day amount 08-20 = $amount (calendar-day total ${rows.sumOf { it.precipAmountMm!!.toDouble() }})")
        assertEquals(1.2f, amount!!, 0.001f)
    }

    @Test
    fun dayAndNightAmountsDoNotOverlap() {
        val date = LocalDate.of(2026, 11, 13)
        // Thu 20:00 → Fri 20:00: every hour belongs to exactly one of Friday's two labels.
        val rows = dayRows(date.minusDays(1), from = 20) + dayRows(date, until = 20)
        val day = dayAmount(rows, date)!!
        val night = nightAmount(rows, date)!!
        println("day=$day night=$night rows=${rows.size}")
        assertEquals(6f, day, 0.001f)
        assertEquals(6f, night, 0.001f)
        assertEquals(rows.sumOf { it.precipAmountMm!!.toDouble() }.toFloat(), day + night, 0.001f)
    }

    @Test
    fun dayAmountIsNullWhenTheDaytimeIsNotFullyCoveredOrAnHourHasNoAmount() {
        val date = LocalDate.of(2026, 11, 13)
        assertNull(dayAmount(dayRows(date, from = 10), date))
        assertNull(dayAmount(dayRows(date, until = 15), date))
        assertNull(dayAmount(dayRows(date) { if (it == 12) null else 0.5f }, date))
    }

    @Test
    fun nightInProgressRunsFromEightPmUntilEightAm() {
        val date = LocalDate.of(2026, 11, 1)
        assertFalse(DailyRainLabels.isNightInProgress(date, date.minusDays(1).atTime(19, 59)))
        assertTrue(DailyRainLabels.isNightInProgress(date, date.minusDays(1).atTime(20, 0)))
        assertTrue(DailyRainLabels.isNightInProgress(date, date.atTime(7, 59)))
        assertFalse(DailyRainLabels.isNightInProgress(date, date.atTime(8, 0)))
    }

    private fun nightLabel(
        daysFromToday: Long,
        percent: Int,
        amountMm: Float? = 3.52f,
        observedMm: Float? = null,
        inProgress: Boolean = false,
    ): String? {
        val today = LocalDate.of(2026, 11, 1)
        val date = today.plusDays(daysFromToday)
        return DailyRainLabels.buildNightRainLabel(
            date = date,
            today = today,
            isPastDate = date.isBefore(today),
            nightPrecipProbability = percent,
            observedNightPrecipMm = observedMm,
            forecastNightAmountMm = amountMm,
            nightInProgress = inProgress,
        )
    }

    private fun amountText(mm: Float = 3.52f) = DailyRainLabels.formatPrecipAmount(mm)

    @Test
    fun tonightUsesTieredAmountRule() {
        // Upcoming night (today 8pm -> tomorrow 8am) belongs to tomorrow (daysFromToday = 1).
        // 3.52 mm (~0.14 in) only qualifies at 100%; 5.5 mm (~0.22 in) qualifies from 95%; 7 mm (~0.28 in) from 85%.
        assertEquals(amountText(3.52f), nightLabel(1, 100, amountMm = 3.52f))
        assertEquals("99%", nightLabel(1, 99, amountMm = 3.52f))
        assertEquals(amountText(5.5f), nightLabel(1, 95, amountMm = 5.5f))
        assertEquals("94%", nightLabel(1, 94, amountMm = 5.5f))
        assertEquals(amountText(7f), nightLabel(1, 85, amountMm = 7f))
        assertEquals("84%", nightLabel(1, 84, amountMm = 7f))
    }

    @Test
    fun laterNightsUseSameTieredAmountRule() {
        assertEquals(amountText(3.52f), nightLabel(2, 100, amountMm = 3.52f))
        assertEquals("99%", nightLabel(2, 99, amountMm = 3.52f))
        assertEquals(amountText(4.2f), nightLabel(2, 97, amountMm = 4.2f))
        assertEquals("96%", nightLabel(2, 96, amountMm = 4.2f))
        assertEquals(amountText(7f), nightLabel(2, 85, amountMm = 7f))
    }

    @Test
    fun nightUnderWayShowsForecastAmount() {
        // Today before 8am: night is under way on today (daysFromToday = 0, inProgress = true).
        assertEquals(amountText(), nightLabel(0, 100, inProgress = true))
        assertEquals(amountText(7f), nightLabel(0, 85, amountMm = 7f, inProgress = true))
        assertEquals("80%", nightLabel(0, 80, amountMm = 7f, inProgress = true))
    }

    @Test
    fun nightUnderWayPrefersForecastTotalOverRainMeasuredSoFar() {
        assertEquals(amountText(), nightLabel(0, 100, observedMm = 0.2f, inProgress = true))
    }

    @Test
    fun finishedNightTodayAfter8amPrefersMeasuredAmount() {
        // Today after 8am (inProgress = false): last night is finished and shows measured rain.
        assertEquals(
            DailyRainLabels.formatObservedPrecipAmount(1f),
            nightLabel(0, 100, observedMm = 1f, inProgress = false),
        )
    }

    @Test
    fun finishedNightWithNothingMeasuredUsesTieredAmountRule() {
        assertEquals(amountText(3.52f), nightLabel(-1, 100, amountMm = 3.52f))
        assertEquals("95%", nightLabel(-1, 95, amountMm = 3.52f))
        assertEquals(amountText(5.5f), nightLabel(-1, 95, amountMm = 5.5f))
        assertEquals(amountText(7f), nightLabel(-1, 85, amountMm = 7f))
        assertEquals("84%", nightLabel(-1, 84, amountMm = 7f))
    }

    @Test
    fun finishedNightPrefersTheMeasuredAmountOverTheForecast() {
        assertEquals(
            DailyRainLabels.formatObservedPrecipAmount(1f),
            nightLabel(-1, 100, observedMm = 1f),
        )
    }

    @Test
    fun finishedNightMeasuredDryKeepsThePercent() {
        assertEquals("100%", nightLabel(-1, 100, observedMm = 0f))
    }

    @Test
    fun finishedNightWithNoForecastTotalKeepsThePercent() {
        assertEquals("100%", nightLabel(-1, 100, amountMm = null))
        assertEquals("100%", nightLabel(-1, 100, amountMm = 0f))
    }

    @Test
    fun missingOrZeroAmountKeepsThePercent() {
        assertEquals("100%", nightLabel(1, 100, amountMm = null))
        assertEquals("100%", nightLabel(1, 100, amountMm = 0f))
        assertEquals("100%", nightLabel(0, 100, amountMm = 0f, inProgress = true))
    }
}
