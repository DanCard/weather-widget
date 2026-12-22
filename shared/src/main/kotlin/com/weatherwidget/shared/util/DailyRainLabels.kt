package com.weatherwidget.shared.util

import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.actuals.HourlyForecastSelector
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.log10
import kotlin.math.log2

/**
 * Pure logic for the rain labels shown on the daily-forecast graph (both the Android widget and the
 * desktop port). Produces the *text* of the daytime label (drawn on top of each bar) and the
 * nighttime label (tucked between columns); the actual Canvas/Compose drawing stays platform-side.
 *
 * Ported from the Android-only logic that lived in `DailyForecastIconResolver`,
 * `WidgetFormatUtils.formatPrecipAmount`, and `DailyViewLogic.build{Daily,Night}RainLabel` so both
 * platforms render identical strings.
 */
object DailyRainLabels {
    private const val TAG = "DailyRainLabels"

    // ── Shared placement constants (consumed by both Android and desktop renderers) ───────────────
    // The drawing math stays platform-specific (Canvas vs Compose), but these dp values are the
    // single source of truth so the two platforms stay visually identical and a tweak is made once.

    /**
     * Gap (dp) between the day rain label's BOTTOM and the high-temp label's TOP. Negative means a
     * slight overlap (the percentage tucks onto the top of the temperature). Each platform applies
     * its own density/scale. IMPORTANT: anchor to the high label's *rendered* top — a wide temp
     * (e.g. "75.6°") is shrunk to fit a narrow column, so its real top is lower than full-size
     * metrics imply; ignoring that leaves a large floating gap.
     */
    const val RAIN_HIGH_TEMP_GAP_DP = -3f

    /**
     * The peak-hour label ("1pm") above the day rain %: its font relative to the % label's, and the
     * gap (dp) between its bottom and the % label's top (negative = tucked into the %'s ascent
     * padding, as [RAIN_HIGH_TEMP_GAP_DP]). Drawn in the % label's own blue (user, 2026-10-18).
     * Must stay at least 15% smaller than the % label (≤ 0.85) for chances of 30% and below
     * (user, 2026-11-04); DailyRainLabelLayoutTest guards it.
     */
    const val RAIN_PEAK_FONT_SCALE = 0.75f

    /**
     * Font scale of a daily rain label reading "trace" ([PrecipTrace.LABEL]), on top of the label's
     * usual scale, day or night: at an amount's size it was "too big for the info it conveys"
     * (user, 2026-11-15; plans/261115-night-amount-leading-dot-and-small-trace.md).
     */
    const val TRACE_FONT_SCALE = 0.75f

    /**
     * Font scale of a label that stands for an amount of rain that fell: a gauge's measured amount
     * (".13in") or radar's estimate ([com.weatherwidget.shared.radar.RadarRain.Summary.estimatedMm]).
     * Sized by the amount, never by the forecast % (user, 2026-11-30: "Should not be based on
     * precipitation probability, but on amount of rain"; plans/261130-rain-label-size-by-amount.md).
     * A log curve from [AMOUNT_FONT_SCALE_MIN] at ≤ [AMOUNT_MIN_MM] (0.01 in) to
     * [AMOUNT_FONT_SCALE_MAX] at ≥ [AMOUNT_MAX_MM] (1 in; 0.75 since user, 2026-11-30: "Reduce max size to
     * 0.75"). Callers multiply by
     * [DAY_AMOUNT_FONT_SCALE] (day) or [NIGHT_SCALE] (night).
     */
    const val AMOUNT_FONT_SCALE_MIN = 0.45f
    const val AMOUNT_FONT_SCALE_MAX = 0.75f
    const val AMOUNT_MIN_MM = 0.25f
    const val AMOUNT_MAX_MM = 25f

    fun amountFontScale(mm: Float): Float {
        val t = (log10(mm.coerceAtLeast(AMOUNT_MIN_MM) / AMOUNT_MIN_MM) / log10(AMOUNT_MAX_MM / AMOUNT_MIN_MM)).coerceIn(0f, 1f)
        return AMOUNT_FONT_SCALE_MIN + (AMOUNT_FONT_SCALE_MAX - AMOUNT_FONT_SCALE_MIN) * t
    }

    /**
     * The radar word under a night chance, relative to the night radar size: "just a tiny font"
     * (user, 2026-11-30). It shrinks further when needed so it is never wider than the chance.
     */
    const val NIGHT_RADAR_STACK_SCALE = 0.6f

    /**
     * [TRACE_FONT_SCALE] for "trace", 1 for any other. Night non-radar labels use this.
     */
    fun traceFontScale(text: String): Float = if (text == PrecipTrace.LABEL) TRACE_FONT_SCALE else 1f

    /**
     * Font scale of a **day** rain label reading an amount (".91in", "3mm"), on top of the label's
     * usual scale: drawn at the chance's size it read big and adjacent amounts ran together
     * (user, 2026-11-15: 15% smaller; day labels only, the small night labels are unchanged).
     */
    const val DAY_AMOUNT_FONT_SCALE = 0.85f

    /**
     * Day non-radar label: [TRACE_FONT_SCALE] for "trace", 1 for a chance ("40%"), else [DAY_AMOUNT_FONT_SCALE].
     */
    fun dayLabelKindFontScale(text: String): Float = when {
        text == PrecipTrace.LABEL -> TRACE_FONT_SCALE
        text.endsWith("%") -> 1f
        else -> DAY_AMOUNT_FONT_SCALE
    }
    const val RAIN_PEAK_GAP_DP = -2f

    /** Edge margin (dp) keeping a rain label inside the widget bounds. */
    const val RAIN_LABEL_EDGE_MARGIN_DP = 4f

    // Night rain label (between two columns; placed by NightRainLabelPlacer).
    /** Night label font is this fraction of the day label size. */
    const val NIGHT_SCALE = 0.72f

    /** Furthest a night label's ink centre may move off the gap centre, as a fraction of the column width. */
    const val NIGHT_NUDGE_MAX_SHIFT_FRACTION = 0.3f

    // ── Rain-label font scaling (shared so Android and desktop size labels identically) ───────────

    /** Distance-scale slope: how aggressively far-out low-confidence labels shrink. */
    const val RAIN_FONT_SCALE_K = 0.6f
    /** Distance normalizer (days); the distance term saturates around this horizon. */
    const val RAIN_FONT_SCALE_MAX_DAYS = 7f

    /** [headerPrecipFontScale] follows a log curve up to this chance, then a line to 100%. */
    private const val HEADER_SCALE_LOG_MAX_PROBABILITY = 64f
    /** Floor on the day count fed to the distance term so today/tomorrow aren't over-shrunk. */
    const val RAIN_FONT_DISTANCE_MIN_DAYS = 1.5f

    /**
     * Probability→font-scale step table for a daily rain label (0.3 at a trace chance up to 1.0 above
     * ~64%). Higher chance ⇒ larger label. The header uses the smooth [headerPrecipFontScale].
     */
    fun precipProbabilityScaleFactor(precipProbability: Int): Float = when {
        precipProbability <= 1  -> 0.3f
        precipProbability <= 2  -> 0.4f
        precipProbability <= 4  -> 0.5f
        precipProbability <= 8  -> 0.6f
        precipProbability <= 16 -> 0.7f
        precipProbability <= 32 -> 0.8f
        precipProbability <= 64 -> 0.9f
        else                    -> 1.0f
    }

    /**
     * Platform-neutral header scale; renderers apply their own base text size and UI scale. It is
     * probability only and strictly rising, so toggling sources can never draw a higher chance
     * smaller (user, 2026-10-31: 5% beside 8%). Passes through the step table's bucket tops up to 64%,
     * then rises to 1.0 at 100%.
     */
    fun headerPrecipFontScale(precipProbability: Int): Float {
        val probability = precipProbability.coerceIn(1, 100).toFloat()
        return if (probability <= HEADER_SCALE_LOG_MAX_PROBABILITY) {
            0.3f + 0.1f * log2(probability)
        } else {
            0.9f + 0.1f * (probability - HEADER_SCALE_LOG_MAX_PROBABILITY) / (100f - HEADER_SCALE_LOG_MAX_PROBABILITY)
        }
    }

    /**
     * Font *scale* (a multiplier on the renderer's base rain-label text size) for a daily rain label.
     * - **Future / today:** probability-weighted AND distance-weighted — a far-out low-confidence
     *   drizzle shrinks, a near-term or near-certain day stays near full size.
     * - **Past (history):** probability-weighted ONLY — a settled day has no "days into the future",
     *   so the distance term is dropped and history sizes exactly like a same-probability future day
     *   at zero distance.
     *
     * Night labels multiply the result by [NIGHT_SCALE] at the call site; each renderer also applies
     * its own base size and any reduced-fit shrink.
     */
    fun rainLabelFontScale(
        isPastDate: Boolean,
        precipProbability: Int?,
        daysFromToday: Int,
    ): Float {
        val prob = precipProbability ?: 0
        val probScale = precipProbabilityScaleFactor(prob)
        if (isPastDate) return probScale
        val probFraction = prob.toFloat() / 100f
        val effectiveDays = daysFromToday.toFloat().coerceAtLeast(RAIN_FONT_DISTANCE_MIN_DAYS)
        val distanceScale = 1f - RAIN_FONT_SCALE_K * (1f - probFraction) * (effectiveDays / RAIN_FONT_SCALE_MAX_DAYS)
        return probScale * distanceScale
    }

    /**
     * Max precip probability over the daytime (8am–8pm) and nighttime (8pm–8am) windows.
     * [dayPeakAt] is the epoch-ms start of the first hour holding [dayMax] (a plateau's first hour).
     */
    data class DayNightPrecip(
        val dayMax: Int?,
        val nightMax: Int?,
        val dayPeakAt: Long? = null,
        // The window's chance of rain in at least one hour (CombinedRainChance.combine), paired with
        // the max of the same rows.
        val dayCombined: Int? = null,
        val nightCombined: Int? = null,
    )

    /**
     * Minimum daytime precip probability before a forecast day shows a rain label/icon. Scales with
     * distance so far-out low-confidence drizzle is suppressed: `4 * daysFromToday + 1`.
     */
    fun getMinimumPrecipProbabilityDay(daysFromToday: Int): Int = (4 * daysFromToday) + 1

    /** Nighttime threshold mirrors the daytime one. */
    fun getMinimumPrecipProbabilityNight(daysFromToday: Int): Int = getMinimumPrecipProbabilityDay(daysFromToday)

    /**
     * Formats a precip amount in mm as a compact string. US/GB locales get inches (".08in"),
     * everyone else gets millimeters ("3mm"). Leading zeros are trimmed.
     */
    fun formatPrecipAmount(amountMm: Float): String {
        val country = Locale.getDefault().country.uppercase(Locale.US)
        return if (country == "US" || country == "GB") {
            formatInches(amountMm / 25.4f)
        } else {
            formatMillimeters(amountMm)
        }
    }

    /**
     * [formatPrecipAmount] for an amount that was **observed**: a total of traces only reads
     * "trace" ([PrecipTrace]). Forecast amounts never take this path — a tiny forecast is "<.001in".
     */
    fun formatObservedPrecipAmount(amountMm: Float): String =
        if (PrecipTrace.isTrace(amountMm)) PrecipTrace.LABEL else formatPrecipAmount(amountMm)

    private fun formatInches(amountInches: Float): String {
        val precision = when {
            amountInches < 0.01f -> 3
            amountInches < 0.1f -> 3
            amountInches < 1f -> 2
            else -> 1
        }
        return compact(amountInches, precision, smallest = ".001", unit = "in")
    }

    private fun formatMillimeters(amountMm: Float): String {
        val precision = if (amountMm < 10f) 1 else 0
        return compact(amountMm, precision, smallest = "0.1", unit = "mm")
    }

    /**
     * Trailing and leading zeros trimmed (".08in", "3mm"). An amount that rounds away entirely used
     * to trim to nothing and print a bare unit — "Pred in" on the Pixel's precip graph (2026-10-20)
     * for a 0.0004in total. Zero now reads "0in"; anything above zero but below the display
     * precision reads "<.001in" / "<0.1mm". Zeros are trimmed only after a decimal point.
     */
    private fun compact(value: Float, precision: Int, smallest: String, unit: String): String {
        if (value <= 0f) return "0$unit"
        val fixed = String.format(Locale.US, "%.${precision}f", value)
        // Only fractional zeros are padding: "20" is twenty, not "2" (whole-mm amounts ≥ 10mm used to
        // print "2mm" for 20mm).
        val trimmed = if ('.' in fixed) fixed.trimEnd('0').trimEnd('.') else fixed
        val formatted = trimmed.removePrefix("0")
        return if (formatted.isEmpty()) "<$smallest$unit" else "$formatted$unit"
    }

    /**
     * Computes the max precip probability over the daytime (8am–8pm) and nighttime (8pm–8am next
     * day) windows for [targetDate], reading from hourly rows of [displaySourceId] (falling back to
     * [fallbackSourceId] only if the display source has no rows at all).
     */
    fun calculateDayNightPrecipProbabilities(
        hourly: List<HourlyForecast>,
        targetDate: LocalDate,
        displaySourceId: String,
        fallbackSourceId: String = WeatherSource.GENERIC_GAP.id,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): DayNightPrecip {
        val sourceForecasts = hourly.filter { it.source == displaySourceId }
        val candidates = if (sourceForecasts.isNotEmpty()) {
            sourceForecasts
        } else {
            hourly.filter { it.source == fallbackSourceId }
        }
        return periodMaxima(candidates, targetDate, zoneId)
    }

    /**
     * Daytime window `[date 08:00, date 20:00)` in epoch millis.
     */
    fun dayWindowMs(targetDate: LocalDate, zoneId: ZoneId = ZoneId.systemDefault()): Pair<Long, Long> {
        val start = targetDate.atTime(com.weatherwidget.shared.graph.DayNightHours.DAY_START_HOUR, 0)
            .atZone(zoneId).toInstant().toEpochMilli()
        val end = targetDate.atTime(com.weatherwidget.shared.graph.DayNightHours.DAY_END_HOUR, 0)
            .atZone(zoneId).toInstant().toEpochMilli()
        return start to end
    }

    /**
     * Nighttime window `[(date - 1) 20:00, date 08:00)` in epoch millis: the 8pm–8am night whose
     * midnight-to-8am morning falls on [targetDate] (plans/261222-night-rain-preceding-evening-window.md).
     */
    fun nightWindowMs(targetDate: LocalDate, zoneId: ZoneId = ZoneId.systemDefault()): Pair<Long, Long> {
        val start = targetDate.minusDays(1).atTime(com.weatherwidget.shared.graph.DayNightHours.DAY_END_HOUR, 0)
            .atZone(zoneId).toInstant().toEpochMilli()
        val end = targetDate.atTime(com.weatherwidget.shared.graph.DayNightHours.DAY_START_HOUR, 0)
            .atZone(zoneId).toInstant().toEpochMilli()
        return start to end
    }

    /**
     * Max precip probability over the daytime (8am–8pm) and nighttime (preceding 8pm–8am) windows of
     * [targetDate], over [rows] as given (no source selection). The one window definition, used by
     * the display ([calculateDayNightPrecipProbabilities]) and by storage ([DailyPrecipPeriods]).
     */
    fun periodMaxima(
        rows: List<HourlyForecast>,
        targetDate: LocalDate,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): DayNightPrecip {
        val (dayStartMs, dayEndMs) = dayWindowMs(targetDate, zoneId)
        val (nightStartMs, nightEndMs) = nightWindowMs(targetDate, zoneId)
        // One chance per hour: the max of any duplicates, so the combined chance never counts an hour twice.
        fun hoursIn(start: Long, end: Long) = rows
            .filter { it.dateTime in start until end && it.precipProbability != null }
            .groupBy { it.dateTime }
            .values.map { hour -> hour.maxOf { it.precipProbability!! } }
        val dayHours = hoursIn(dayStartMs, dayEndMs)
        val nightHours = hoursIn(nightStartMs, nightEndMs)
        val dayMax = dayHours.maxOrNull()
        val dayPeakAt = dayMax?.let { max ->
            rows.filter { it.dateTime in dayStartMs until dayEndMs && it.precipProbability == max }
                .minOfOrNull { it.dateTime }
        }
        return DayNightPrecip(
            dayMax = dayMax,
            nightMax = nightHours.maxOrNull(),
            dayPeakAt = dayPeakAt,
            dayCombined = CombinedRainChance.combine(dayHours),
            nightCombined = CombinedRainChance.combine(nightHours),
        )
    }

    /**
     * Total forecast rain over the preceding 8pm–8am night of [targetDate] for [displaySourceId] at
     * the site centred on ([centerLat], [centerLon]): the same window as the night chance. See
     * [windowForecastAmountMm] for when it is null.
     */
    fun nightForecastAmountMm(
        hourly: List<HourlyForecast>,
        displaySourceId: String,
        centerLat: Double,
        centerLon: Double,
        targetDate: LocalDate,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Float? {
        val (nightStartMs, nightEndMs) = nightWindowMs(targetDate, zoneId)
        return windowForecastAmountMm(
            hourly, displaySourceId, centerLat, centerLon,
            startMs = nightStartMs,
            endMs = nightEndMs,
        )
    }

    /**
     * Total forecast rain over the 8am–8pm day of [targetDate], the window of the day chance and the
     * complement of [nightForecastAmountMm]. The daily row's amount is midnight to midnight, so it
     * also holds the 8pm–midnight hours the night label already counts (Silurian Fri 2026-11-13:
     * day .26in + night .24in, of which .146in was in both).
     */
    fun dayForecastAmountMm(
        hourly: List<HourlyForecast>,
        displaySourceId: String,
        centerLat: Double,
        centerLon: Double,
        targetDate: LocalDate,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Float? = windowForecastAmountMm(
        hourly, displaySourceId, centerLat, centerLon,
        startMs = targetDate.atTime(8, 0).atZone(zoneId).toInstant().toEpochMilli(),
        endMs = targetDate.atTime(20, 0).atZone(zoneId).toInstant().toEpochMilli(),
    )

    /**
     * The whole local day's (00–24) forecast amount from the stitched hours: what `daily_history`
     * archives as `forecastPrecipAmountMm`, so it follows the hourly rain rule (no hindcast while a
     * pre-hour forecast exists) rather than the latest fetch's provider total.
     * plans/261113-rain-no-hindcast-any-prior.md
     */
    fun dayTotalForecastAmountMm(
        hourly: List<HourlyForecast>,
        displaySourceId: String,
        centerLat: Double,
        centerLon: Double,
        targetDate: LocalDate,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Float? = windowForecastAmountMm(
        hourly, displaySourceId, centerLat, centerLon,
        startMs = targetDate.atStartOfDay(zoneId).toInstant().toEpochMilli(),
        endMs = targetDate.plusDays(1).atStartOfDay(zoneId).toInstant().toEpochMilli(),
    )

    /**
     * Sum of [displaySourceId]'s hourly amounts over [startMs, endMs). A max can stand on any one
     * hour but a sum cannot, so this is null unless the rows cover the whole window with no hole and
     * every hour has an amount — a partial total never passes as the window's. GENERIC_GAP is
     * deliberately not a fallback: climate-normal filler is not a forecast.
     */
    private fun windowForecastAmountMm(
        hourly: List<HourlyForecast>,
        displaySourceId: String,
        centerLat: Double,
        centerLon: Double,
        startMs: Long,
        endMs: Long,
    ): Float? {
        val sited = HourlyForecastSelector
            .selectForecastsByTime(hourly, displaySourceId, centerLat, centerLon)
            .values.toList()
        if (!DailyHourlySummaries.windowCovered(sited, startMs, endMs)) return null
        val rows = sited.filter { it.dateTime in startMs until endMs }.sortedBy { it.dateTime }
        val steps = rows.zipWithNext { a, b -> b.dateTime - a.dateTime }
        if (steps.isNotEmpty() && steps.any { it != steps.min() }) return null
        val amounts = rows.map { it.precipAmountMm ?: return null }
        return amounts.sum().takeIf { rows.isNotEmpty() }
    }

    /** True while [date]'s preceding 8pm–8am night is under way: from (date-1) 8pm until date 8am. */
    fun isNightInProgress(date: LocalDate, now: java.time.LocalDateTime): Boolean =
        !now.isBefore(date.minusDays(1).atTime(20, 0)) && now.isBefore(date.atTime(8, 0))

    /**
     * The day/night precip % chosen for the daily label + icon (see [resolveDailyLabelPrecip]).
     * [dayPeakAt] is when [dayPrecip] peaks — set only when [dayPrecip] came from hourly data (the
     * row's stored max or the stored hours, or for a past day the chance frozen into daily_history
     * with its hour), never for a provider period value.
     */
    data class ResolvedDailyPrecip(
        val dayPrecip: Int?,
        val nightPrecip: Int?,
        val dayPeakAt: Long? = null,
    )

    /**
     * The day/night precip % for a currently-live (non-past) date — the hourly 8am–8pm / 8pm–8am
     * window max ([calculateDayNightPrecipProbabilities]), falling back to the row's period fields
     * only when there are no hourly rows. This is deliberate for NWS too: NWS's native 12-hour
     * periods run 6am/6pm, so its "tonight" chance excludes 6–8am rain that the app's 8pm–8am night
     * window (and users) consider part of tonight — e.g. a 14% chance at 7am showed as 9%.
     *
     * Used both for the live daily label ([resolveDailyLabelPrecip]) and to snapshot the displayed
     * value into daily_history while a day is still current, so history can later replay exactly
     * what was shown instead of recomputing from hindcast hourly rows (see
     * [com.weatherwidget.data.model.DailyHistory.forecastDayPrecipChance]).
     */
    /**
     * [resolveLiveDayNightChance] for a caller holding RAW hourly rows straight from the persistence
     * layer — i.e. every row the [LocationMatch][com.weatherwidget.data.local.LocationMatch]
     * proximity box gathered, including GPS-jitter fragments left at old fetch coordinates.
     *
     * Collapses those to the user's actual site (freshest row per hour) via [HourlyForecastSelector]
     * before taking the window max. Skipping this step is what produced the 2026-07-13 divergence:
     * the daily-history freeze read raw box rows and its `maxOrNull()` picked up a neighbouring
     * fragment's 9% while the real site (37.417,-122.089) said 4% — so the Samsung's daily bar
     * showed 9% for yesterday while its own hourly graph, which goes through the selector, showed 5%.
     * `max` is the worst possible reducer to run over a poisoned set: one bad fragment wins outright.
     *
     * Every display path already selects a site; snapshot/freeze paths must too, or the archive
     * disagrees with the graph drawn from the same database.
     */
    fun resolveLiveDayNightChanceAtSite(
        displaySourceId: String,
        daytimePrecipProbability: Int?,
        nighttimePrecipProbability: Int?,
        precipProbability: Int?,
        hourly: List<HourlyForecast>,
        centerLat: Double,
        centerLon: Double,
        targetDate: LocalDate,
        zoneId: ZoneId = ZoneId.systemDefault(),
        hourlySummary: DailyHourlySummaries.Summary? = null,
        // Today's day/night max from the stitched hours (DailyHourlySummaries.liveDayNight).
        today: LocalDate? = null,
    ): ResolvedDailyPrecip {
        val sited = selectSiteHourly(hourly, displaySourceId, centerLat, centerLon)
        return resolveLiveDayNightChance(
            displaySourceId = displaySourceId,
            daytimePrecipProbability = daytimePrecipProbability,
            nighttimePrecipProbability = nighttimePrecipProbability,
            precipProbability = precipProbability,
            hourly = sited,
            targetDate = targetDate,
            zoneId = zoneId,
            hourlySummary = hourlySummary,
            today = today,
        )
    }

    /**
     * One row per hour for [displaySourceId] at the site centred on ([centerLat], [centerLon]),
     * preserving [calculateDayNightPrecipProbabilities]'s GENERIC_GAP fallback (a source with no
     * hourly rows of its own falls back to the climate-normal filler) — but resolving the site
     * first, so the fallback can't be triggered or poisoned by a neighbouring fragment.
     */
    fun selectSiteHourly(
        hourly: List<HourlyForecast>,
        displaySourceId: String,
        centerLat: Double,
        centerLon: Double,
    ): List<HourlyForecast> {
        val sourceRows = HourlyForecastSelector
            .selectForecastsByTime(hourly, displaySourceId, centerLat, centerLon)
            .values.toList()
        if (sourceRows.isNotEmpty()) return sourceRows
        return HourlyForecastSelector
            .selectForecastsByTime(hourly, WeatherSource.GENERIC_GAP.id, centerLat, centerLon)
            .values.toList()
    }

    fun resolveLiveDayNightChance(
        displaySourceId: String,
        daytimePrecipProbability: Int?,
        nighttimePrecipProbability: Int?,
        precipProbability: Int?,
        hourly: List<HourlyForecast>,
        targetDate: LocalDate,
        zoneId: ZoneId = ZoneId.systemDefault(),
        hourlySummary: DailyHourlySummaries.Summary? = null,
        // Today's day/night max from the stitched hours (DailyHourlySummaries.liveDayNight).
        today: LocalDate? = null,
    ): ResolvedDailyPrecip {
        // The forecast row's own hourly max (DailyHourlySummaries, kept at fetch time from the whole
        // download), else the stored hours' window max for rows written before it existed.
        val sourceRows = hourly.filter { it.source == displaySourceId }
        val dayNight = DailyHourlySummaries.liveDayNight(
            sitedRows = sourceRows.ifEmpty { hourly.filter { it.source == WeatherSource.GENERIC_GAP.id } },
            date = targetDate,
            storedDayMax = hourlySummary?.dayPrecipMax,
            storedNightMax = hourlySummary?.nightPrecipMax,
            storedDayPeakAt = hourlySummary?.dayPrecipPeakAt,
            storedDayCombined = hourlySummary?.dayPrecipCombined,
            storedNightCombined = hourlySummary?.nightPrecipCombined,
            zoneId = zoneId,
            today = today,
        )
        // Google: the chance of rain in at least one hour once the window's max reaches 85%.
        val dayShown = CombinedRainChance.shown(displaySourceId, dayNight.dayMax, dayNight.dayCombined)
        val nightShown = CombinedRainChance.shown(displaySourceId, dayNight.nightMax, dayNight.nightCombined)
        if (dayShown != dayNight.dayMax || nightShown != dayNight.nightMax) {
            Log.v(TAG) {
                "COMBINED_RAIN_CHANCE source=$displaySourceId date=$targetDate " +
                    "day=${dayNight.dayMax}->$dayShown night=${dayNight.nightMax}->$nightShown"
            }
        }
        return ResolvedDailyPrecip(
            dayPrecip = dayShown ?: daytimePrecipProbability ?: precipProbability,
            nightPrecip = nightShown ?: nighttimePrecipProbability,
            dayPeakAt = dayNight.dayPeakAt.takeIf { dayNight.dayMax != null },
        )
    }

    /**
     * Picks the day/night precip % shown on the daily label and used for the daily icon — the single
     * source of truth shared by Android and desktop so the two never drift (e.g. today showing 15% on
     * one and 2% on the other).
     *
     * Past days prefer the value snapshotted into daily_history while the day was current
     * ([storedDayPrecipChance]/[storedNightPrecipChance]), falling back to the row's raw period
     * fields for history written before that snapshot existed. Non-past days always use
     * [resolveLiveDayNightChance].
     */
    fun resolveDailyLabelPrecip(
        isPast: Boolean,
        displaySourceId: String,
        daytimePrecipProbability: Int?,
        nighttimePrecipProbability: Int?,
        precipProbability: Int?,
        hourly: List<HourlyForecast>,
        targetDate: LocalDate,
        zoneId: ZoneId = ZoneId.systemDefault(),
        storedDayPrecipChance: Int? = null,
        storedNightPrecipChance: Int? = null,
        hourlySummary: DailyHourlySummaries.Summary? = null,
        // Today's day/night max from the stitched hours (DailyHourlySummaries.liveDayNight).
        today: LocalDate? = null,
        // The hour storedDayPrecipChance peaked (daily_history.forecastDayPrecipPeakAt).
        storedDayPrecipPeakAt: Long? = null,
    ): ResolvedDailyPrecip {
        if (isPast) {
            // Past days use the raw day/night period split with NO precipProbability→daytime fallback:
            // an NWS night-only chance (daytime=null, precipProbability=15) would otherwise surface as
            // a spurious daytime label on the bar. It also keeps Android (source-tagged row present)
            // and desktop (forecast row absent for past days) on the same path.
            return ResolvedDailyPrecip(
                dayPrecip = storedDayPrecipChance ?: daytimePrecipProbability,
                nightPrecip = storedNightPrecipChance ?: nighttimePrecipProbability,
                dayPeakAt = pastDayPeakAt(
                    storedDayPrecipChance, storedDayPrecipPeakAt, hourly, displaySourceId, targetDate, zoneId,
                ),
            )
        }
        val live = resolveLiveDayNightChance(
            displaySourceId = displaySourceId,
            daytimePrecipProbability = daytimePrecipProbability,
            nighttimePrecipProbability = nighttimePrecipProbability,
            precipProbability = precipProbability,
            hourly = hourly,
            targetDate = targetDate,
            zoneId = zoneId,
            hourlySummary = hourlySummary,
            today = today,
        )
        // Today's night ((today-1) 8pm → today 8am) may already have rolled out of live hourly after
        // 8am; fall back to the frozen daily_history night chance when live resolution has none.
        return if (live.nightPrecip == null && storedNightPrecipChance != null && today != null && targetDate == today) {
            live.copy(nightPrecip = storedNightPrecipChance)
        } else {
            live
        }
    }

    /**
     * A past day's peak hour, paired with the frozen chance it belongs to. A period value (no frozen
     * chance) has no hour. A row frozen before `forecastDayPrecipPeakAt` existed borrows the stored
     * hours' peak only when their day max equals the frozen chance — never an hour of a different %.
     */
    private fun pastDayPeakAt(
        storedChance: Int?,
        storedPeakAt: Long?,
        hourly: List<HourlyForecast>,
        displaySourceId: String,
        targetDate: LocalDate,
        zoneId: ZoneId,
    ): Long? {
        if (storedChance == null) return null
        if (storedPeakAt != null) return storedPeakAt
        val fromHours = calculateDayNightPrecipProbabilities(hourly, targetDate, displaySourceId, zoneId = zoneId)
        return fromHours.dayPeakAt.takeIf { fromHours.dayMax == storedChance }
    }

    /**
     * Site-aware counterpart to [resolveDailyLabelPrecip] for display callers holding raw hourly
     * persistence rows. Past-day snapshot semantics remain identical; only live today/future
     * windows need site selection before their maximum is calculated.
     */
    fun resolveDailyLabelPrecipAtSite(
        isPast: Boolean,
        displaySourceId: String,
        daytimePrecipProbability: Int?,
        nighttimePrecipProbability: Int?,
        precipProbability: Int?,
        hourly: List<HourlyForecast>,
        centerLat: Double,
        centerLon: Double,
        targetDate: LocalDate,
        zoneId: ZoneId = ZoneId.systemDefault(),
        storedDayPrecipChance: Int? = null,
        storedNightPrecipChance: Int? = null,
        hourlySummary: DailyHourlySummaries.Summary? = null,
        // Today's day/night max from the stitched hours (DailyHourlySummaries.liveDayNight).
        today: LocalDate? = null,
        // The hour storedDayPrecipChance peaked (daily_history.forecastDayPrecipPeakAt).
        storedDayPrecipPeakAt: Long? = null,
    ): ResolvedDailyPrecip {
        if (isPast) {
            return resolveDailyLabelPrecip(
                isPast = true,
                displaySourceId = displaySourceId,
                daytimePrecipProbability = daytimePrecipProbability,
                nighttimePrecipProbability = nighttimePrecipProbability,
                precipProbability = precipProbability,
                hourly = selectSiteHourly(hourly, displaySourceId, centerLat, centerLon),
                storedDayPrecipPeakAt = storedDayPrecipPeakAt,
                targetDate = targetDate,
                zoneId = zoneId,
                storedDayPrecipChance = storedDayPrecipChance,
                storedNightPrecipChance = storedNightPrecipChance,
            )
        }
        return resolveLiveDayNightChanceAtSite(
            displaySourceId = displaySourceId,
            daytimePrecipProbability = daytimePrecipProbability,
            nighttimePrecipProbability = nighttimePrecipProbability,
            precipProbability = precipProbability,
            hourly = hourly,
            centerLat = centerLat,
            centerLon = centerLon,
            targetDate = targetDate,
            zoneId = zoneId,
            hourlySummary = hourlySummary,
            today = today,
        )
    }

    /**
     * Picks the observed amount the *daytime* label should show, given a `daily_history` row's
     * three precip fields.
     *
     * The subtlety is what a null [dayMm] means, and it is not always the same thing:
     * - When [nightMm] is also null, no day/night split was ever computed for the row (pre-split
     *   rows, and sources that only ever report a daily total). The day label is then the only
     *   place the amount can appear, so it shows [totalMm].
     * - When [nightMm] is non-null, the split *was* computed and [dayMm] null means the daytime
     *   window measured no rain. Falling back to [totalMm] there prints the night's rain a second
     *   time, on the day label — observed 2026-09-04 on the emulator, where Sept 3 rendered
     *   `.043in` for both day and night off `total=1.1, day=null, night=1.1` (every NWS reading
     *   with a non-null amount was between 22:31 and 23:55). Callers used to write
     *   `precipDayMm ?: precipAmountMm` inline on both platforms, which is exactly that bug.
     *
     * Returning null here lets [buildDailyRainLabel]'s past-day branch fall through to the
     * forecast chance%, which is the honest thing to show for a dry daytime.
     */
    fun resolveObservedDayPrecip(dayMm: Float?, nightMm: Float?, totalMm: Float?): Float? =
        dayMm ?: totalMm?.takeIf { nightMm == null }

    /**
     * Daytime rain label drawn on top of a day's bar.
     * - Past days: observed amount when measurable rain fell, else the forecast chance% (so a real
     *   forecast doesn't silently vanish the moment the day turns into history), else null.
     * - Today: amount when day-prob ≥ 95% (and amount known), else day-prob% (if allowed), else null.
     * - Future: suppressed below the distance-scaled threshold; else amount when prob ≥ 99%, or when
     *   prob > [FUTURE_HEAVY_AMOUNT_MIN_EXCLUSIVE_PERCENT] and the amount exceeds
     *   [HEAVY_RAIN_MIN_EXCLUSIVE_MM] (user, 2026-11-15: "2.6 inches is more interesting" than 97%);
     *   else prob%.
     */
    fun buildDailyRainLabel(
        date: LocalDate,
        today: LocalDate,
        isPastDate: Boolean,
        precipAmountMm: Float?,
        dayPrecipProbability: Int?,
        allowTodayRainChanceLabel: Boolean,
        observedPrecipAmountMm: Float?,
        /**
         * What radar saw over the site in the day window ([com.weatherwidget.shared.radar.RadarRain]);
         * past days and today show it when no gauge measured rain (plans/261129-radar-observed-rain-history.md).
         */
        radar: com.weatherwidget.shared.radar.RadarRain.Summary? = null,
    ): String? {
        val measured = observedPrecipAmountMm != null && observedPrecipAmountMm > 0f
        if (isPastDate) {
            if (measured) {
                return formatObservedPrecipAmount(observedPrecipAmountMm!!)
            }
            // What happened beats what was predicted: radar saw rain no gauge measured.
            if (radar != null) return radar.kind.dailyLabel
            // No measurable rain fell, but keep the forecasted chance visible in history.
            if (dayPrecipProbability != null && dayPrecipProbability > 0) {
                return "$dayPrecipProbability%"
            }
            return null
        }
        if (date == today) {
            if (radar != null && !measured) return radar.kind.dailyLabel
            if (dayPrecipProbability != null && dayPrecipProbability >= 95 && precipAmountMm != null) {
                return formatPrecipAmount(precipAmountMm)
            }
            if (allowTodayRainChanceLabel && dayPrecipProbability != null && dayPrecipProbability > 0) {
                return "$dayPrecipProbability%"
            }
            return null
        }
        val daysFromToday = ChronoUnit.DAYS.between(today, date).toInt()
        val dayMinProb = getMinimumPrecipProbabilityDay(daysFromToday)
        val dayPrecip = dayPrecipProbability

        if (dayPrecip != null && dayPrecip < dayMinProb) {
            return null
        }
        return when {
            dayPrecip != null && dayPrecip >= 99 && precipAmountMm != null -> formatPrecipAmount(precipAmountMm)
            dayPrecip != null && dayPrecip > FUTURE_HEAVY_AMOUNT_MIN_EXCLUSIVE_PERCENT &&
                precipAmountMm != null && precipAmountMm > HEAVY_RAIN_MIN_EXCLUSIVE_MM ->
                formatPrecipAmount(precipAmountMm)
            dayPrecip != null && dayPrecip > 0 -> "$dayPrecip%"
            else -> null
        }
    }

    /** A future day's or later night's amount above this (1 inch) is heavy enough to show below 99%. */
    const val HEAVY_RAIN_MIN_EXCLUSIVE_MM = 25.4f

    /** Chance (exclusive) above which a heavy future day or later-night amount replaces the %. */
    const val FUTURE_HEAVY_AMOUNT_MIN_EXCLUSIVE_PERCENT = 95

    /** Night chance from which tonight (or the night under way) reads as an amount, as today's day label. */
    const val NIGHT_AMOUNT_MIN_PERCENT_NEAR = 95

    /** Night chance from which a later night reads as an amount, as a future day's label. */
    const val NIGHT_AMOUNT_MIN_PERCENT_LATER = 99

    /**
     * Nighttime rain label tucked between columns for [date]'s night (`(date - 1) 8pm → date 8am`).
     * [forecastNightAmountMm] is [nightForecastAmountMm]; a null or zero total keeps the %.
     * - Night under way ([nightInProgress]): the forecast total at ≥ 95%, ahead of the measured
     *   amount, which only holds the hours so far; radar if wet and no gauge measured rain.
     * - Finished nights ([isPastDate], or [date] == [today] once past 8am so ![nightInProgress]):
     *   observed night amount when measurable rain fell; else radar; with nothing measured, the
     *   forecast total at ≥ 95%; else the forecast night chance%, else null. A measured 0 keeps the
     *   %: a gauge saw no rain, so a forecast total would contradict it.
     * - Upcoming night ([date] == [today].plusDays(1)): forecast total at ≥ 95%, threshold at 0
     *   nights ahead (1%), else as a later night.
     * - Later nights: suppressed below the distance-scaled threshold (nights ahead = daysFromToday − 1);
     *   else forecast total at ≥ 99%, or above [FUTURE_HEAVY_AMOUNT_MIN_EXCLUSIVE_PERCENT] when the
     *   total exceeds [HEAVY_RAIN_MIN_EXCLUSIVE_MM], else night-prob%.
     */
    fun buildNightRainLabel(
        date: LocalDate,
        today: LocalDate,
        isPastDate: Boolean,
        nightPrecipProbability: Int?,
        observedNightPrecipMm: Float?,
        forecastNightAmountMm: Float? = null,
        nightInProgress: Boolean = false,
        /** What radar saw over the site in this night window; shown when no gauge measured rain. */
        radar: com.weatherwidget.shared.radar.RadarRain.Summary? = null,
    ): String? {
        val forecastAmount = forecastNightAmountMm?.takeIf { it > 0f }
        val measured = observedNightPrecipMm != null && observedNightPrecipMm > 0f
        val isFinishedNight = isPastDate || (date == today && !nightInProgress)
        // Night in progress (today before 8am, or tomorrow from 8pm): radar saw rain no gauge measured.
        if (nightInProgress && radar != null && !measured) return radar.kind.dailyLabel
        if (isFinishedNight) {
            if (measured) {
                return formatObservedPrecipAmount(observedNightPrecipMm!!)
            }
            if (radar != null) return radar.kind.dailyLabel
            if (observedNightPrecipMm == null && forecastAmount != null &&
                nightPrecipProbability != null && nightPrecipProbability >= NIGHT_AMOUNT_MIN_PERCENT_NEAR
            ) {
                return formatPrecipAmount(forecastAmount)
            }
            // No measurable rain fell, but keep the forecasted night chance visible in history.
            if (nightPrecipProbability != null && nightPrecipProbability > 0) {
                return "$nightPrecipProbability%"
            }
            return null
        }
        val probability = nightPrecipProbability ?: return null
        val daysFromToday = ChronoUnit.DAYS.between(today, date).toInt()
        if (daysFromToday < 0) return null

        // Tonight (date == tomorrow, daysFromToday == 1) and an in-progress night (date == today
        // before 8am, daysFromToday == 0) are 0 nights ahead.
        val nightsAhead = (daysFromToday - 1).coerceAtLeast(0)
        val threshold = getMinimumPrecipProbabilityNight(nightsAhead)
        if (probability < threshold) return null

        val amountFrom = if (nightsAhead == 0) NIGHT_AMOUNT_MIN_PERCENT_NEAR else NIGHT_AMOUNT_MIN_PERCENT_LATER
        if (forecastAmount != null && probability >= amountFrom) return formatPrecipAmount(forecastAmount)
        if (forecastAmount != null && probability > FUTURE_HEAVY_AMOUNT_MIN_EXCLUSIVE_PERCENT &&
            forecastAmount > HEAVY_RAIN_MIN_EXCLUSIVE_MM
        ) {
            return formatPrecipAmount(forecastAmount)
        }

        return "$probability%"
    }

    /**
     * Lowest daytime chance (exclusive) that gets its peak hour written above the % (user, 2026-10-18;
     * lowered from 30 to 10 on 2026-11-04).
     */
    const val PEAK_HOUR_MIN_EXCLUSIVE_PERCENT = 10

    /**
     * The hour the daytime chance peaks ("1pm" / "13:00"), drawn above the day rain label.
     * Shown on every day — past, today and future, whatever the clock — when that label shows a
     * percentage or rainfall amount above [PEAK_HOUR_MIN_EXCLUSIVE_PERCENT] (including at 100%) and
     * the % has a peak hour. [dayPeakAt] is [ResolvedDailyPrecip.dayPeakAt]: a plateau's first hour
     * (user, 2026-11-13). Today used to drop the hour once it passed and past days showed none; both
     * were Claude's additions, removed (user, 2026-11-13: plans/261113-today-rain-peak-never-hidden.md).
     */
    fun buildDailyRainPeakLabel(
        dailyRainLabelText: String?,
        dayPrecipProbability: Int?,
        dayPeakAt: Long?,
        use24HourClock: Boolean,
        zoneId: ZoneId = ZoneId.systemDefault(),
        locale: Locale = Locale.getDefault(),
    ): String? {
        if (dailyRainLabelText == null) return null
        val probability = dayPrecipProbability ?: return null
        if (probability <= PEAK_HOUR_MIN_EXCLUSIVE_PERCENT) return null
        val peakAt = dayPeakAt ?: return null
        val time = Instant.ofEpochMilli(peakAt).atZone(zoneId).toLocalTime()
        return formatPeakHour(time.hour, use24HourClock, locale)
    }

    /** "1pm" on a 12-hour clock (as the hourly view's labels); the locale's short time ("13:00") on 24. */
    fun formatPeakHour(hour: Int, use24HourClock: Boolean, locale: Locale = Locale.getDefault()): String =
        formatClockTime(java.time.LocalTime.of(hour, 0), use24HourClock, locale)

    /**
     * Compact clock time: on a 12-hour clock omits `:00` ("10am", "9:02am"); on a 24-hour clock
     * uses the locale's short time ("10:00", "09:02").
     */
    fun formatClockTime(time: java.time.LocalTime, use24HourClock: Boolean, locale: Locale = Locale.getDefault()): String =
        if (use24HourClock) {
            java.time.format.DateTimeFormatter.ofLocalizedTime(java.time.format.FormatStyle.SHORT)
                .withLocale(locale)
                .format(time)
        } else if (time.minute == 0) {
            HourLabelFormatter.hourLabel(time.hour) + "m"
        } else {
            val (h, meridiem) = HourLabelFormatter.hourLabelParts(time.hour)
            "$h:${"%02d".format(Locale.US, time.minute)}${meridiem}m"
        }

    /** True when [locale]'s short time pattern is a 24-hour clock (no `h`/`K` hour field). */
    fun localeUses24HourClock(locale: Locale = Locale.getDefault()): Boolean {
        val pattern = java.time.format.DateTimeFormatterBuilder.getLocalizedDateTimePattern(
            null,
            java.time.format.FormatStyle.SHORT,
            java.time.chrono.IsoChronology.INSTANCE,
            locale,
        )
        return 'h' !in pattern && 'K' !in pattern
    }

    private const val HOUR_MS = 3_600_000L
}
