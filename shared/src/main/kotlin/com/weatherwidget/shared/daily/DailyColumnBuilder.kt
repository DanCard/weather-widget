package com.weatherwidget.shared.daily

import com.weatherwidget.data.model.DailyForecast
import com.weatherwidget.data.model.DailyForecastSnapshot
import com.weatherwidget.data.model.DailyHistory
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.util.Log
import com.weatherwidget.shared.util.PartialForecastDays
import com.weatherwidget.shared.util.PastDayForecastOverlay
import com.weatherwidget.shared.util.PriorDayForecast
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * One daily-view column's values, both platforms: bar and line values, the prior bar, icon names,
 * noon cloud, day / night rain and their labels, stand-in flags. No paint, no drawable ids.
 */
data class DailyColumn(
    val date: LocalDate,
    val label: String,
    val forecast: DailyForecast?,
    val actual: DailyHistory?,
    val snapshot: DailyForecastSnapshot?,
    val solidHigh: Float?,
    val solidLow: Float?,
    val forecastHigh: Float?,
    val forecastLow: Float?,
    /**
     * Thermostat bar top (shared [com.weatherwidget.shared.util.DailyDayValueResolver.TodayLineValues.barTopHigh]):
     * [solidHigh] ?: [forecastHigh]. Today's middle bar draws to this so it still rises to
     * today's high when the current reading and observed peak are both missing.
     */
    val barTopHigh: Float?,
    /** Today-only faint high-water mark (peak observed so far); ghost line reaches up to this. */
    val ghostHigh: Float?,
    val snapshotHigh: Float?,
    val snapshotLow: Float?,
    val iconCondition: String?,
    /**
     * Resolved + gated daily icon NAME (e.g. "ic_weather_mostly_clear"). Derived from [iconCondition]
     * with the source-filtered noon cloud % threaded in and the daily partly-cloudy floor applied,
     * so the displayed icon (and its painter/colors/tap-routing) match Android.
     */
    val iconName: String,
    val snapshotIconName: String? = null,
    /** The "yesterday's forecast" bar's rain chance (shared AdaptiveBarStrokes.priorBarRainPercent). */
    val priorBarRainPercent: Int? = null,
    val isToday: Boolean,
    val isPast: Boolean,
    /** True when this past day's solid line is a promoted forecast (no actuals) — render as forecast. */
    val solidIsForecastFallback: Boolean,
    val cloudCoverRatio: Float?,
    /** Daytime rain label drawn on top of the bar (observed amount, radar, forecast amount, or prob%). */
    val dailyRainLabelText: String?,
    /** [dailyRainLabelText] is what radar saw ("sprinkles"): drawn in [com.weatherwidget.shared.radar.RadarRain.LABEL_ARGB]. */
    val dailyRainLabelIsRadar: Boolean = false,
    /** [nightRainLabelText] is what radar saw, as [dailyRainLabelIsRadar]. */
    val nightRainLabelIsRadar: Boolean = false,
    /** When the daytime chance peaks ("1pm"), drawn above [dailyRainLabelText]; null = none. */
    val dailyRainPeakLabelText: String? = null,
    /**
     * What radar saw in the day window ("rain radar"), drawn small above the peak hour (or the %)
     * when [dailyRainLabelText] is still the chance/forecast: radar no longer hides the % (user,
     * 2026-11-30; plans/261130-daily-radar-label-above-chance.md). Null when radar is the main
     * label ([dailyRainLabelIsRadar]) or saw nothing.
     */
    val dailyRainRadarLabelText: String? = null,
    /**
     * What radar saw in the night window ("rain"), tiny under [nightRainLabelText] and never wider
     * than it; null when radar is the night label itself ([nightRainLabelIsRadar]) or saw nothing.
     */
    val nightRainRadarLabelText: String? = null,
    /**
     * Radar's estimated amount ([com.weatherwidget.shared.radar.RadarRain.Summary.estimatedMm]) for
     * the day / night radar label when shown (main slot or stacked): sizes it by amount, never by the
     * forecast % (plans/261130-rain-label-size-by-amount.md). 0 when no radar label is shown.
     */
    val dailyRainRadarMm: Float = 0f,
    val nightRainRadarMm: Float = 0f,
    /**
     * The gauge amount [dailyRainLabelText] / [nightRainLabelText] reads (".13in"); null when that
     * label is a chance, a forecast amount or radar. Measured labels are sized by this amount.
     */
    val dailyRainMeasuredMm: Float? = null,
    val nightRainMeasuredMm: Float? = null,
    /** The instant [dailyRainPeakLabelText] names; null whenever that label is. */
    val dailyRainPeakAt: Long? = null,
    /**
     * When the day chance peaks, with no label rules (no % floor): the All sources table's Peak
     * column (user, 2026-11-20). Null only when the day % has no hour behind it.
     */
    val dayPrecipPeakAt: Long? = null,
    /** Nighttime rain label tucked between columns (observed amount or prob%). */
    val nightRainLabelText: String?,
    /** Resolved day/night precip chance driving the rain-label FONT SIZE (shared scaling rule). */
    val dayPrecipProbability: Int?,
    val nightPrecipProbability: Int?,
    /** Signed offset from today (today=0, tomorrow=1, yesterday=-1); feeds the distance font term. */
    val daysFromToday: Int,
    val isClimateNormal: Boolean,
    /**
     * A future day with a real low whose high is the climate normal's
     * ([com.weatherwidget.shared.util.PartialForecastDays.fillPartial]): the bar's top half is green
     * ([com.weatherwidget.shared.graph.AdaptiveBarStrokes]) and the high prints its tenth.
     */
    val highIsClimateNormal: Boolean = false,
    /** Local hour-of-day (0–23) for the today column's high cutoff; null = legacy. */
    val nowHour: Int? = null,
    /** Today's low is settled ([com.weatherwidget.shared.util.TodayLowSettle]) — print the observed actual. */
    val lowSettled: Boolean = false,
    /** Today's or a future column's left bar was last confirmed over 48 h before its anchor — drawn dashed (StandInBarStyle). Mirrors Android. */
    val snapshotIsStale: Boolean = false,
    /** This past day's actuals were measured at a previous site (PreviousSiteHistory) — drawn dashed. */
    val actualsFromOtherSite: Boolean = false,
    /** A past day's right (settled forecast) bar has a fallback side (PastDayForecastOverlay) — dashed. */
    val forecastIsFallback: Boolean = false,
    /**
     * A future column draws its left "forecast from 24 h ago" bar ([snapshotHigh]/[snapshotLow] are
     * then that pick): the opt-in setting is on and both sides qualified
     * ([PriorDayForecast.selectAsOf], [com.weatherwidget.shared.graph.PriorBarSlot]). Always false on
     * today and past columns, whose left bar is their triple bar's.
     */
    val futurePriorBarDrawn: Boolean = false,
    /**
     * The morning fog the column's ellipse draws (shared `DailyMorningFog`): observed combined with the
     * provider's whole-morning forecast answer. Null = none known.
     * plans/261111-daily-bar-morning-fog.md
     */
    val fog: com.weatherwidget.shared.fog.MorningFog? = null,
    /** Compact provenance of the column's left ("yesterday's forecast") bar (logcat/console & change-gated app_logs). */
    val priorBarDiag: String? = null,
    /** Structural prior-bar signature for [PriorBarChangeLog] (excludes ticking `cutoff=` clock). */
    val priorBarSignature: String? = null,
) {
    /**
     * This column's temperature labels print whole degrees: a day after today showing a provider's
     * forecast. Today, past days and climate-normal days (including the GENERIC_GAP filler) keep the
     * tenth. Forecasts are stored at full precision; this is the one place a column rounds
     * (user, 2026-11-05; plans/261105-store-full-precision-forecast-temps.md).
     */
    val printsWholeDegrees: Boolean
        get() = !isToday && !isPast && !isClimateNormal && forecast?.source != WeatherSource.GENERIC_GAP.id

    /** [printsWholeDegrees] for the high label: a climate-normal high keeps its tenth, as climate days do. */
    val printsWholeHighDegrees: Boolean
        get() = printsWholeDegrees && !highIsClimateNormal
}

/**
 * The daily column rule, both platforms (plans/261023-shared-daily-column-builder.md): which row,
 * which values per line, which icon, which rain chances and labels, for a past, today or future
 * column. Moved from desktop's `DesktopDailyForecastModel.buildDay`; the parity fixtures
 * (`:shared` testFixtures `DailyParity`) pin what it produces.
 *
 * Inputs are what both platforms' daily reads return: `forecast` the row the day shows (today and
 * future only — from the newest batch's first day on; today's by [PartialForecastDays.todayRow]),
 * `snapshots` the day's older fetches (the shown row skipped).
 */
object DailyColumnBuilder {

    /**
     * The high a text-mode column prints (1-row widget, desktop text popup): past and future the
     * column's own (actual, else the forecast it stands on); today the highest it shows — tracked,
     * forecast or the day's peak so far. Never "yesterday's forecast" (desktop used to fold it in).
     */
    fun textHigh(c: DailyColumn): Float? =
        if (c.isToday) listOfNotNull(c.solidHigh, c.forecastHigh, c.ghostHigh).maxOrNull() else c.solidHigh

    /**
     * The temperatures the fog ellipse spans between (shared FogPatch): the column's lowest and highest
     * drawn bar ends, so a triple bar's cold ends all sit in the same fog.
     */
    fun fogSpan(c: DailyColumn): Pair<Float?, Float?> =
        listOfNotNull(c.solidLow, c.forecastLow, c.snapshotLow).minOrNull() to
            listOfNotNull(c.barTopHigh, c.solidHigh, c.forecastHigh, c.snapshotHigh, c.ghostHigh).maxOrNull()

    /** The low a text-mode column prints: today the tracked low, else the forecast low; otherwise its own. */
    fun textLow(c: DailyColumn): Float? = if (c.isToday) c.solidLow ?: c.forecastLow else c.solidLow

    fun build(
        date: LocalDate,
        /** The column's caption ("Today", "Sat") — a platform string. */
        label: String,
        today: LocalDate,
        now: LocalDateTime,
        forecast: DailyForecast?,
        actual: DailyHistory?,
        snapshots: List<DailyForecastSnapshot>,
        hourly: List<HourlyForecast>,
        currentTemp: Float?,
        displaySourceId: String,
        centerLat: Double,
        centerLon: Double,
        use24HourClock: Boolean = com.weatherwidget.shared.util.DailyRainLabels.localeUses24HourClock(),
        /** Today's rain-chance label; every production caller allows it. */
        allowTodayRainChanceLabel: Boolean = true,
        /**
         * The "Show forecast from 24 h ago on future days" setting (default off, both platforms;
         * plans/261110-future-days-prior-forecast-bar.md).
         */
        showFuturePriorBar: Boolean = false,
        /**
         * Settings → Header rain lookahead (hours): today's icon turns rainy when the header's rain %
         * over this window reaches 70 % (plans/261120-today-icon-hourly-rain-override.md).
         */
        rainLookaheadHours: Int = com.weatherwidget.shared.settings.DisplaySettings.HEADER_RAIN_LOOKAHEAD.default,
        /**
         * What radar saw over the site on [date] ([com.weatherwidget.shared.radar.RadarRain.dayNight]);
         * null when it saw nothing or nothing is stored (plans/261129-radar-observed-rain-history.md).
         */
        radar: com.weatherwidget.shared.radar.RadarRain.DayNight? = null,
        /**
         * Settings → Daily cloud cover measurement hour (0..23, default 12 / noon;
         * plans/261203-cloud-cover-measurement-hour-setting.md).
         */
        cloudCoverHour: Int = com.weatherwidget.shared.settings.DisplaySettings.DEFAULT_CLOUD_COVER_HOUR,
        /**
         * Live observations at the site (used on `isToday` only to damp unconfirmed forecast fog
         * when a fresh clear station contradicts the current hour's fog forecast;
         * plans/261216-hourly-fog-intensity-and-live-damping.md).
         */
        observations: List<com.weatherwidget.data.model.ObservationReading> = emptyList(),
    ): DailyColumn {
        // Radar yields to a gauge that filed the same shower across the 8am split.
        val radar = radar?.yieldingToGauges(actual?.precipDayMm, actual?.precipNightMm)
        val isToday = date == today
        val isPast = date.isBefore(today)
        // The past-day row (shared rule, PastDayForecastOverlay). A one-sided row still supplies the
        // non-overlay fields (rain chance, condition); it never draws the overlay bar — see below.
        val snapshot = PastDayForecastOverlay.pick(snapshots, { it.highTemp }, { it.lowTemp }, { it.fetchedAt })
            ?: snapshots
                .filter { it.highTemp != null || it.lowTemp != null }
                .maxByOrNull { it.fetchedAt }

        // Today's left bar: "yesterday's forecast" — low from the newest fetch before 07:00 yesterday,
        // high from the newest before 17:00 yesterday (PriorDayForecast, shared with Android and the
        // history freeze). Its condition follows the high's row.
        val zone = ZoneId.systemDefault()
        // The shown row is a candidate too when it was first seen before yesterday's cutoffs: an
        // unchanged forecast is stored once and re-stamped (DailyForecastWrite), so one first seen days
        // ago and confirmed since is the shown row, not an older fetch — skipping it left today with no
        // left bar (2026-10-24). One first seen later is today's forecast, never yesterday's.
        val shownAsSnapshot = forecast?.takeIf { !it.isClimateNormal }?.let { row ->
            val firstSeen = row.fetchedAt ?: return@let null
            DailyForecastSnapshot(
                date = row.date, highTemp = row.highTemp, lowTemp = row.lowTemp, condition = row.condition,
                iconToken = row.iconToken, precipProbability = row.precipProbability, precipAmountMm = row.precipAmountMm,
                fetchedAt = firstSeen, daytimePrecipProbability = row.daytimePrecipProbability,
                nighttimePrecipProbability = row.nighttimePrecipProbability,
                lastConfirmedAt = row.lastConfirmedAt ?: firstSeen,
            )
        }
        val shownCandidate = shownAsSnapshot?.takeIf { it.fetchedAt < PriorDayForecast.highCutoffMs(date, zone) }
        val todayPick = PriorDayForecast.select(
            snapshots + listOfNotNull(shownCandidate), date, zone,
            fetchedAt = { it.fetchedAt }, high = { it.highTemp }, low = { it.lowTemp },
            fallbackToEarliest = true, lastConfirmedAt = { it.lastConfirmedAt },
        )
        val todaySnapshot = todayPick.highRow ?: todayPick.lowRow
        val displaySnapshot = if (isToday) todaySnapshot else snapshot
        // A past day's left bar: the pair frozen into daily_history (planPriorForecasts), else picked
        // live from the stored fetches until the freeze has run. Drawn only when both ends are known.
        val pastPrior = if (isPast) {
            PriorDayForecast.resolvePast(
                actual?.priorForecastHighTemp, actual?.priorForecastLowTemp, snapshots, date, zone,
                fetchedAt = { it.fetchedAt }, high = { it.highTemp }, low = { it.lowTemp },
                hindcastHigh = { it.hindcastHighTemp }, hindcastLow = { it.hindcastLowTemp },
                lastConfirmedAt = { it.lastConfirmedAt },
            )
        } else {
            null
        }
        // A future day's left bar (opt-in): the forecast as it stood 24 h ago, per side, no fallback
        // (PriorDayForecast.selectAsOf). Real provider forecasts only — never climate filler. The shown
        // row is a candidate: an unchanged forecast is stored once and re-stamped, so it may be the
        // version that was current a day ago.
        val nowMs = now.atZone(zone).toInstant().toEpochMilli()
        val futureCandidates = snapshots + listOfNotNull(shownAsSnapshot)
        val isClimateOrGap = forecast == null || forecast.isClimateNormal || forecast.source == WeatherSource.GENERIC_GAP.id
        val futurePick = if (showFuturePriorBar && !isPast && !isToday && !isClimateOrGap) {
            PriorDayForecast.selectAsOf(
                futureCandidates, nowMs,
                fetchedAt = { it.fetchedAt }, high = { it.highTemp }, low = { it.lowTemp },
                lastConfirmedAt = { it.lastConfirmedAt },
            )
        } else {
            null
        }
        val futurePriorHigh = futurePick?.highRow?.highTemp
        val futurePriorLow = futurePick?.lowRow?.lowTemp
        val futurePriorBarDrawn = futurePriorHigh != null && futurePriorLow != null
        val futurePriorRow = if (futurePriorBarDrawn) futurePick?.highRow ?: futurePick?.lowRow else null
        val futurePriorStale = futurePriorBarDrawn && futurePick != null &&
            PriorDayForecast.isFuturePickStale(futurePick, nowMs) { it.lastConfirmedAt }
        if (showFuturePriorBar && !isPast && !isToday) {
            com.weatherwidget.shared.util.Log.v(TAG) {
                "futurePrior date=$date drawn=$futurePriorBarDrawn high=$futurePriorHigh low=$futurePriorLow " +
                    "highFetchedAt=${futurePick?.highRow?.fetchedAt} lowFetchedAt=${futurePick?.lowRow?.fetchedAt} " +
                    "stale=$futurePriorStale candidates=${snapshots.size + if (shownAsSnapshot != null) 1 else 0} " +
                    "now=${forecast?.highTemp}/${forecast?.lowTemp}"
            }
        }

        val solidHigh: Float?
        val solidLow: Float?
        val forecastHigh: Float?
        val forecastLow: Float?
        // Ghost (high-water mark) is a today-only affordance, matching Android.
        var ghostHigh: Float? = null
        var barTopHigh: Float? = null
        var solidIsForecastFallback = false
        var forecastIsFallback = false
        var lowSettled = false

        when {
            isPast -> {
                // Prefer the overlay frozen into daily_history while the day was live (see
                // DailyHistoryFreeze) — it survives the forecasts table's retention and can't
                // hindcast-drift. High/low are written as a unit, so checking both guards against
                // mixing a frozen value with a snapshot one. Pre-feature rows fall back to the
                // snapshot table.
                // Shared chain with Android (PastDayForecastOverlay.resolve): frozen, newest pair,
                // per-side stored value, then the dashed fallbacks — post-cutoff value, hourly forecast
                // range, hourly hindcast range.
                // `snapshots` excludes the newest fetch batch; its row for this day is `forecast`,
                // which ranks newest.
                val pastSourceId = WeatherSource.fromDisplaySource(displaySourceId).id
                val dayHourly = hourly.filter {
                    Instant.ofEpochMilli(it.dateTime).atZone(zone).toLocalDate() == date &&
                        (it.source == null || it.source == pastSourceId)
                }
                val baseHighCutoff = com.weatherwidget.shared.stats.AccuracyBreakdown.highCutoffMs(date, zone, centerLat, centerLon)
                val highCutoff = actual?.computedHighAt?.let { minOf(it, baseHighCutoff) } ?: baseHighCutoff
                val highExtremeLimit = com.weatherwidget.shared.stats.AccuracyBreakdown.highExtremeLimitMs(
                    date, zone, centerLat, centerLon, actual?.computedHighAt,
                )
                val baseLowCutoff = com.weatherwidget.shared.stats.AccuracyBreakdown.lowCutoffMs(date, zone, centerLat, centerLon)
                val lowCutoff = actual?.computedLowAt?.let { minOf(it, baseLowCutoff) } ?: baseLowCutoff
                val lowExtremeLimit = com.weatherwidget.shared.stats.AccuracyBreakdown.lowExtremeLimitMs(
                    date, zone, centerLat, centerLon, actual?.computedLowAt,
                )
                val overlay = PastDayForecastOverlay.resolve(
                    frozenHigh = actual?.forecastHighTemp,
                    frozenLow = actual?.forecastLowTemp,
                    candidates = snapshots +
                        listOfNotNull(
                            forecast?.let {
                                val fAt = it.fetchedAt ?: Long.MAX_VALUE
                                DailyForecastSnapshot(
                                    date = it.date, highTemp = it.highTemp, lowTemp = it.lowTemp,
                                    condition = it.condition, fetchedAt = fAt,
                                    lastConfirmedAt = it.lastConfirmedAt ?: fAt,
                                )
                            },
                        ),
                    high = { it.highTemp },
                    low = { it.lowTemp },
                    fetchedAt = { it.fetchedAt },
                    hindcastHigh = { it.hindcastHighTemp },
                    hindcastLow = { it.hindcastLowTemp },
                    hourlyTemps = PastDayForecastOverlay.forecastHourlyTemps(
                        dayHourly, { it.dateTime }, { it.fetchedAt }, { it.temperature },
                    ),
                    hourlyHindcastTemps = dayHourly.map { it.temperature },
                    highCutoffMs = highCutoff,
                    lowCutoffMs = lowCutoff,
                    highExtremeLimitMs = highExtremeLimit,
                    lowExtremeLimitMs = lowExtremeLimit,
                    lastConfirmedAt = { it.lastConfirmedAt },
                )
                forecastHigh = overlay?.high
                forecastLow = overlay?.low
                forecastIsFallback = overlay?.isFallback == true
                // A past day may have no daily_history actual row (forecast-only sources like
                // Open-Meteo, or pre-tracking days for Tomorrow.io). Fall back to the forecast
                // values so the column still labels its high/low (parity with Android; see
                // DailyDayValueResolver.resolvePastLineValues).
                val pastValues = com.weatherwidget.shared.util.DailyDayValueResolver.resolvePastLineValues(
                    actualHigh = actual?.computedHighTemp,
                    actualLow = actual?.computedLowTemp,
                    forecastHigh = forecastHigh,
                    forecastLow = forecastLow,
                )
                solidHigh = pastValues.solidHigh
                solidLow = pastValues.solidLow
                solidIsForecastFallback = pastValues.solidIsForecastFallback
                barTopHigh = solidHigh ?: forecastHigh
            }
            isToday -> {
                // A partial today row (after the DAO's complete-row swap found nothing) falls back to
                // the day's hourly max/min — shared with Android's DailyActualsEstimator.
                val sourceId = WeatherSource.fromDisplaySource(displaySourceId).id
                val zone = ZoneId.systemDefault()
                val todayHourly = hourly.filter {
                    Instant.ofEpochMilli(it.dateTime).atZone(zone).toLocalDate() == today &&
                        (it.source == null || it.source == sourceId || it.source == WeatherSource.GENERIC_GAP.id)
                }
                // Settled from sunrise + 30 min if the next 3 h are not forecast colder; at 09:00 regardless (shared with Android).
                lowSettled = com.weatherwidget.shared.util.TodayLowSettle.decide(
                    now = now,
                    lat = centerLat,
                    lon = centerLon,
                    zone = zone,
                    actualLow = actual?.computedLowTemp,
                    todayHourly = todayHourly,
                    epochMs = { it.dateTime },
                    temperature = { it.temperature },
                ).settled
                val (liveForecastHigh, liveForecastLow) = PartialForecastDays.todayForecastRange(
                    dailyHigh = forecast?.highTemp,
                    dailyLow = forecast?.lowTemp,
                    todayHourly = todayHourly,
                    hourOf = { Instant.ofEpochMilli(it.dateTime).atZone(zone).hour },
                    temperature = { it.temperature },
                )
                // Once an extreme is settled, revert that side of today's yellow (forecast) bar from the
                // live up-to-the-minute forecast back to the non-cheating solar 5h-prior forecast (same
                // ForecastOverlaySettle.pickSide rule with 8 h staleness fallback).
                // plans/261210-today-column-revert-to-non-cheat-after-extremes.md
                val lowRevertsToNonCheat = lowSettled ||
                    now.hour >= com.weatherwidget.shared.util.TodayLowSettle.ABSOLUTE_CUTOFF_HOUR
                val highRevertsToNonCheat =
                    com.weatherwidget.shared.util.DailyDayValueResolver.isHighSettled(now.hour)
                val todayNonCheatCandidates = if (lowRevertsToNonCheat || highRevertsToNonCheat) {
                    val shownNonGap = if (forecast?.source == WeatherSource.GENERIC_GAP.id) null else shownAsSnapshot
                    (snapshots + listOfNotNull(shownNonGap)).filter {
                        !(it.highTemp != null && it.lowTemp != null && it.highTemp == it.lowTemp)
                    }
                } else {
                    emptyList()
                }
                val todayForecastHigh = if (highRevertsToNonCheat) {
                    val baseHighCutoff = com.weatherwidget.shared.stats.AccuracyBreakdown.highCutoffMs(date, zone, centerLat, centerLon)
                    val highCutoff = actual?.computedHighAt?.let { minOf(it, baseHighCutoff) } ?: baseHighCutoff
                    val highExtremeLimit = com.weatherwidget.shared.stats.AccuracyBreakdown.highExtremeLimitMs(
                        date, zone, centerLat, centerLon, actual?.computedHighAt,
                    )
                    com.weatherwidget.shared.stats.AccuracyBreakdown.pickSide(
                        usableRows = todayNonCheatCandidates.filter { it.highTemp != null },
                        cutoffMs = highCutoff,
                        extremeLimitMs = highExtremeLimit,
                        fetchedAt = { it.fetchedAt },
                        lastConfirmedAt = { it.lastConfirmedAt },
                    )?.highTemp ?: liveForecastHigh
                } else {
                    liveForecastHigh
                }
                val todayForecastLow = if (lowRevertsToNonCheat) {
                    val baseLowCutoff = com.weatherwidget.shared.stats.AccuracyBreakdown.lowCutoffMs(date, zone, centerLat, centerLon)
                    val settledLowAt = actual?.computedLowAt?.takeIf { lowSettled }
                    val lowCutoff = settledLowAt?.let { minOf(it, baseLowCutoff) } ?: baseLowCutoff
                    val lowExtremeLimit = com.weatherwidget.shared.stats.AccuracyBreakdown.lowExtremeLimitMs(
                        date, zone, centerLat, centerLon, settledLowAt,
                    )
                    com.weatherwidget.shared.stats.AccuracyBreakdown.pickSide(
                        usableRows = todayNonCheatCandidates.filter { it.lowTemp != null },
                        cutoffMs = lowCutoff,
                        extremeLimitMs = lowExtremeLimit,
                        fetchedAt = { it.fetchedAt },
                        lastConfirmedAt = { it.lastConfirmedAt },
                    )?.lowTemp ?: liveForecastLow
                } else {
                    liveForecastLow
                }
                val todayValues = com.weatherwidget.shared.util.DailyDayValueResolver.resolveTodayLineValues(
                    actualHigh = actual?.computedHighTemp,
                    actualLow = actual?.computedLowTemp,
                    forecastHigh = todayForecastHigh,
                    forecastLow = todayForecastLow,
                    currentTemp = currentTemp,
                )
                solidHigh = todayValues.solidHigh
                solidLow = todayValues.solidLow
                forecastHigh = todayValues.forecastHigh
                forecastLow = todayValues.forecastLow
                ghostHigh = todayValues.ghostHigh
                barTopHigh = todayValues.barTopHigh
            }
            else -> {
                solidHigh = forecast?.highTemp
                solidLow = forecast?.lowTemp
                forecastHigh = null
                forecastLow = null
                barTopHigh = solidHigh
            }
        }

        // Rain labels (text-building logic shared with the Android widget). The daytime label sits
        // on the bar; the night label tucks between columns. The day/night precip % is chosen by the
        // shared resolveDailyLabelPrecip so desktop and Android pick identical values. Non-past days
        // use the hourly 8am–8pm / 8pm–8am window max, with the row's period fields as fallback. Past
        // days replay the value snapshotted into daily_history while the day was still live
        // (actual?.forecastDayPrecipChance / forecastNightPrecipChance), falling back to the raw
        // period fields for history written before that snapshot existed.
        // Past days have no live `forecast` row (the daily list holds only today + future), so the
        // forecast rain chance to keep visible in history comes from the day's snapshot instead —
        // only then: a live row's missing chance stays missing, never an older fetch's (Android's
        // rule; a Silurian evening batch with no night % showed an old 0 %, 2026-10-23 parity harness).
        val chanceRow = if (forecast != null) null else displaySnapshot
        val resolvedPrecip = com.weatherwidget.shared.util.DailyRainLabels.resolveDailyLabelPrecipAtSite(
            isPast = isPast,
            displaySourceId = displaySourceId,
            daytimePrecipProbability = forecast?.daytimePrecipProbability ?: chanceRow?.daytimePrecipProbability,
            nighttimePrecipProbability = forecast?.nighttimePrecipProbability ?: chanceRow?.nighttimePrecipProbability,
            precipProbability = forecast?.precipProbability ?: chanceRow?.precipProbability,
            hourly = hourly,
            centerLat = centerLat,
            centerLon = centerLon,
            targetDate = date,
            storedDayPrecipChance = actual?.forecastDayPrecipChance,
            storedNightPrecipChance = actual?.forecastNightPrecipChance,
            storedDayPrecipPeakAt = actual?.forecastDayPrecipPeakAt,
            hourlySummary = forecast?.hourlySummary,
            // Today matches the hourly graph: the stitched rows it draws.
            today = today,
        )
        // The day label's amount covers 8am–8pm, like its chance; the night label owns 8pm–8am.
        // Not the row's midnight-to-midnight total, which counted 8pm–midnight twice (Silurian
        // 2026-11-13). Past days show the measured split and never read this.
        val forecastAmountMm = if (isPast) null else com.weatherwidget.shared.util.DailyRainLabels.dayForecastAmountMm(
            hourly = hourly,
            displaySourceId = displaySourceId,
            centerLat = centerLat,
            centerLon = centerLon,
            targetDate = date,
        )
        val observedDayMm = com.weatherwidget.shared.util.DailyRainLabels.resolveObservedDayPrecip(
            dayMm = actual?.precipDayMm,
            nightMm = actual?.precipNightMm,
            totalMm = actual?.precipAmountMm,
        )
        fun dayLabel(radarSummary: com.weatherwidget.shared.radar.RadarRain.Summary?) =
            com.weatherwidget.shared.util.DailyRainLabels.buildDailyRainLabel(
                date = date,
                today = today,
                isPastDate = isPast,
                precipAmountMm = forecastAmountMm,
                dayPrecipProbability = resolvedPrecip.dayPrecip,
                allowTodayRainChanceLabel = allowTodayRainChanceLabel,
                observedPrecipAmountMm = observedDayMm,
                radar = radarSummary,
            )
        val withRadar = dayLabel(radar?.day)
        val radarWon = withRadar != null && withRadar == radar?.day?.kind?.dailyLabel
        // Radar sits above the chance and its peak hour, never in their place (user, 2026-11-30);
        // it takes the main slot only when there is no other label.
        val withoutRadar = if (radarWon) dayLabel(null) else withRadar
        val dailyRainLabelText = withoutRadar ?: withRadar
        val dailyRainLabelIsRadar = radarWon && withoutRadar == null
        val dailyRainRadarLabelText = withRadar.takeIf { radarWon && withoutRadar != null }
        val dailyRainPeakLabelText = com.weatherwidget.shared.util.DailyRainLabels.buildDailyRainPeakLabel(
            // The forecast's peak hour above a radar label would read as when the radar rain fell.
            dailyRainLabelText = dailyRainLabelText.takeUnless { dailyRainLabelIsRadar },
            dayPrecipProbability = resolvedPrecip.dayPrecip,
            dayPeakAt = resolvedPrecip.dayPeakAt,
            use24HourClock = use24HourClock,
        )
        val forecastNightAmountMm = com.weatherwidget.shared.util.DailyRainLabels.nightForecastAmountMm(
            hourly = hourly,
            displaySourceId = displaySourceId,
            centerLat = centerLat,
            centerLon = centerLon,
            targetDate = date,
        )
        val nightInProgress = com.weatherwidget.shared.util.DailyRainLabels.isNightInProgress(date, now)
        fun nightLabel(radarSummary: com.weatherwidget.shared.radar.RadarRain.Summary?) =
            com.weatherwidget.shared.util.DailyRainLabels.buildNightRainLabel(
                date = date,
                today = today,
                isPastDate = isPast,
                nightPrecipProbability = resolvedPrecip.nightPrecip,
                observedNightPrecipMm = actual?.precipNightMm,
                forecastNightAmountMm = forecastNightAmountMm,
                nightInProgress = nightInProgress,
                radar = radarSummary,
            )
        // As the day: the night keeps its chance and radar's word rides above it, tiny (user, 2026-11-30).
        val nightWithRadar = nightLabel(radar?.night)
        val nightRadarWon = nightWithRadar != null && nightWithRadar == radar?.night?.kind?.dailyLabel
        val nightWithoutRadar = if (nightRadarWon) nightLabel(null) else nightWithRadar
        val nightRainLabelText = nightWithoutRadar ?: nightWithRadar
        val nightRainLabelIsRadar = nightRadarWon && nightWithoutRadar == null
        val nightRainRadarLabelText = radar?.night?.kind?.nightStackLabel?.takeIf { nightRadarWon && nightWithoutRadar != null }

        // Source-filtered noon cloud cover (shared with Android) drives both the bar split ratio and
        // the daily icon. The GENERIC_GAP exception applies only to climate-normal future days.
        val rowSourceId = if (forecast?.isClimateNormal == true) WeatherSource.GENERIC_GAP.id else null
        // Past days prefer the noon cloud % frozen into daily_history while the day was live (see
        // DailyHistoryFreeze); live derivation stays for today/future and pre-feature rows.
        // Today/future: the forecast row's own noon cloud first (DailyHourlySummaries, same as
        // Android's DailyViewLogic — hours past the 72 h store may be older than the row), else the
        // hourly noon row for rows written before it existed.
        val measuredNoonCloudPercent = com.weatherwidget.shared.util.DailyNoonCloudCover.forColumn(
            isPast = isPast,
            frozenPercent = actual?.noonCloudPercent,
            rowPercent = forecast?.noonCloudPercent,
            // The forecast snapshot holds the displayed source's rows only.
            rowIsDisplaySource = true,
            rowIsClimateNormal = forecast?.isClimateNormal == true,
            isToday = isToday,
        ) {
            com.weatherwidget.shared.util.DailyNoonCloudCover.resolveMeasuredNoonCloudCoverPercent(
                hourly = hourly,
                date = date,
                displaySourceId = displaySourceId,
                rowSourceId = rowSourceId,
                zone = zone,
                hour = cloudCoverHour,
            )
        }
        val rawCondition = forecast?.condition ?: actual?.condition ?: displaySnapshot?.condition
        // The column icon is Android's rule (:shared DailyIconName): the day's forecast row — today and
        // future the live row, a past day its newest stored row, as Android's newest-row-per-day read —
        // with its native token, the day/night rain chances (a rain icon both fall below becomes
        // cloud), the noon cloud % and the partly-cloudy floor; today draws night after dark. Only a
        // day with no forecast row at all falls back to the observed condition.
        val iconRow = forecast?.let { DailyIconRow(it.source ?: displaySourceId, it.iconToken, it.condition, it.precipProbability) }
            ?: snapshots.takeIf { isPast }?.maxByOrNull { it.fetchedAt }
                ?.let { DailyIconRow(displaySourceId, it.iconToken, it.condition, it.precipProbability) }
        val gatedIconName = if (iconRow != null) {
            com.weatherwidget.shared.util.DailyIconName.resolve(
                sourceId = iconRow.sourceId,
                nativeToken = iconRow.nativeToken,
                condition = iconRow.condition,
                precipProbability = iconRow.precipProbability,
                targetDate = date,
                now = now,
                latitude = centerLat,
                longitude = centerLon,
                dayPrecipProbability = resolvedPrecip.dayPrecip,
                nightPrecipProbability = resolvedPrecip.nightPrecip,
                cloudCover = measuredNoonCloudPercent,
            )
        } else {
            com.weatherwidget.shared.util.WeatherConditionResolver.resolveIconName(
                condition = actual?.condition ?: displaySnapshot?.condition,
            )
        }.let { dailyIcon ->
            // Today only: the header's rain % or the current hour's cloud wins a clear conflict with the daily icon
            // (plans/261120-today-icon-hourly-rain-override.md), so the icon follows the clock.
            if (isToday && forecast != null && !forecast.isClimateNormal) {
                com.weatherwidget.shared.util.DailyIconName.todayCurrentHourOverride(
                    dailyIcon = dailyIcon,
                    hourly = hourly,
                    displaySourceId = displaySourceId,
                    centerLat = centerLat,
                    centerLon = centerLon,
                    now = now,
                    rainLookaheadHours = rainLookaheadHours,
                    zone = zone,
                ) ?: dailyIcon
            } else {
                dailyIcon
            }
        }
        // Today's left bar ("yesterday's forecast"): its own row's chances, no cloud %, as Android.
        val snapshotIconName = when {
            isToday && displaySnapshot != null -> com.weatherwidget.shared.util.DailyIconName.resolve(
                sourceId = displaySourceId,
                nativeToken = displaySnapshot.iconToken,
                condition = displaySnapshot.condition,
                precipProbability = displaySnapshot.precipProbability,
                targetDate = date,
                now = now,
                latitude = centerLat,
                longitude = centerLon,
                dayPrecipProbability = displaySnapshot.daytimePrecipProbability ?: displaySnapshot.precipProbability,
                nightPrecipProbability = displaySnapshot.nighttimePrecipProbability,
            )
            // Only when its bar is drawn (the day's icon, as Android: `snapshotIconRes ?: iconRes` when snapshotHigh != null).
            isPast && pastPrior?.high != null -> gatedIconName
            // A future day's "forecast from 24 h ago": that row's own icon and chances, as today's left bar.
            futurePriorRow != null -> com.weatherwidget.shared.util.DailyIconName.resolve(
                sourceId = displaySourceId,
                nativeToken = futurePriorRow.iconToken,
                condition = futurePriorRow.condition,
                precipProbability = futurePriorRow.precipProbability,
                targetDate = date,
                now = now,
                latitude = centerLat,
                longitude = centerLon,
                dayPrecipProbability = futurePriorRow.daytimePrecipProbability ?: futurePriorRow.precipProbability,
                nightPrecipProbability = futurePriorRow.nighttimePrecipProbability,
            )
            else -> null
        }

        val todaySnapshotIsStale = isToday && PriorDayForecast.isPickStale(todayPick, date, zone) { it.lastConfirmedAt }
        val priorBarEntry = when {
            isPast -> PriorBarDiag.formatPast(
                pastPrior = pastPrior,
                frozenHigh = actual?.priorForecastHighTemp,
                frozenLow = actual?.priorForecastLowTemp,
                candidateCount = snapshots.size,
            )
            isToday -> PriorBarDiag.formatToday(
                pick = todayPick,
                isStale = todaySnapshotIsStale,
                zone = zone,
            )
            else -> PriorBarDiag.formatFuture(
                showFuturePriorBar = showFuturePriorBar,
                isClimateOrGap = isClimateOrGap,
                pick = futurePick,
                isStale = futurePriorStale,
                candidates = futureCandidates,
                nowMs = nowMs,
                zone = zone,
            )
        }

        return DailyColumn(
            date = date,
            label = label,
            forecast = forecast,
            actual = actual,
            snapshot = displaySnapshot,
            solidHigh = solidHigh,
            solidLow = solidLow,
            forecastHigh = forecastHigh,
            forecastLow = forecastLow,
            barTopHigh = barTopHigh,
            ghostHigh = ghostHigh,
            snapshotHigh = when {
                isToday -> todayPick.highRow?.highTemp
                isPast -> pastPrior?.high
                futurePriorBarDrawn -> futurePriorHigh
                else -> displaySnapshot?.highTemp
            },
            snapshotLow = when {
                isToday -> todayPick.lowRow?.lowTemp
                isPast -> pastPrior?.low
                futurePriorBarDrawn -> futurePriorLow
                else -> displaySnapshot?.lowTemp
            },
            iconCondition = rawCondition,
            iconName = gatedIconName,
            snapshotIconName = snapshotIconName,
            priorBarRainPercent = com.weatherwidget.shared.graph.AdaptiveBarStrokes.priorBarRainPercent(
                isPast = isPast,
                priorRowDaytime = if (isToday) todaySnapshot?.daytimePrecipProbability else futurePriorRow?.daytimePrecipProbability,
                priorRowWholeDay = if (isToday) todaySnapshot?.precipProbability else futurePriorRow?.precipProbability,
                dayRainPercent = resolvedPrecip.dayPrecip,
            ),
            isToday = isToday,
            isPast = isPast,
            solidIsForecastFallback = solidIsForecastFallback,
            snapshotIsStale = (isPast && pastPrior?.isFallback == true) ||
                todaySnapshotIsStale ||
                futurePriorStale,
            forecastIsFallback = forecastIsFallback,
            actualsFromOtherSite = isPast && !solidIsForecastFallback && actual?.isActualsBorrowed == true,
            // Null = unknown: the bar falls back to the icon's sky (AdaptiveBarStrokes).
            cloudCoverRatio = measuredNoonCloudPercent?.let { it / 100f },
            dailyRainLabelText = dailyRainLabelText,
            dailyRainLabelIsRadar = dailyRainLabelIsRadar,
            nightRainLabelIsRadar = nightRainLabelIsRadar,
            dailyRainPeakLabelText = dailyRainPeakLabelText,
            dailyRainRadarLabelText = dailyRainRadarLabelText,
            nightRainRadarLabelText = nightRainRadarLabelText,
            dailyRainRadarMm = if (radarWon) radar.day.estimatedMm() else 0f,
            nightRainRadarMm = if (nightRadarWon) radar.night.estimatedMm() else 0f,
            // Measured-amount font scaling applies only when the label actually reads a gauge
            // measurement (past days; finished nights). Today's day label is always a forecast
            // amount or %, so a matching actual.precipDayMm (e.g. from today's forecast fallback)
            // must never shrink Today's label and peak hour to the measured-gauge scale.
            dailyRainMeasuredMm = if (isPast) measuredMmFor(dailyRainLabelText, observedDayMm) else null,
            nightRainMeasuredMm = if (isPast || (isToday && !nightInProgress)) {
                measuredMmFor(nightRainLabelText, actual?.precipNightMm)
            } else {
                null
            },
            dailyRainPeakAt = resolvedPrecip.dayPeakAt.takeIf { dailyRainPeakLabelText != null },
            dayPrecipPeakAt = resolvedPrecip.dayPeakAt,
            nightRainLabelText = nightRainLabelText,
            dayPrecipProbability = resolvedPrecip.dayPrecip,
            nightPrecipProbability = resolvedPrecip.nightPrecip,
            daysFromToday = java.time.temporal.ChronoUnit.DAYS.between(today, date).toInt(),
            isClimateNormal = forecast?.isClimateNormal == true,
            highIsClimateNormal = !isToday && !isPast && forecast?.highIsClimateNormal == true,
            nowHour = if (isToday) now.hour else null,
            lowSettled = lowSettled,
            futurePriorBarDrawn = futurePriorBarDrawn,
            fog = resolveFog(date, isToday, actual, forecast, hourly, displaySourceId, now, centerLat, centerLon, observations),
            priorBarDiag = priorBarEntry.diag,
            priorBarSignature = priorBarEntry.signature,
        )
    }

    /** [com.weatherwidget.shared.fog.DailyMorningFog] for this column, logged per render (VERBOSE). */
    private fun resolveFog(
        date: LocalDate,
        isToday: Boolean,
        actual: DailyHistory?,
        forecast: DailyForecast?,
        hourly: List<HourlyForecast>,
        displaySourceId: String,
        now: LocalDateTime,
        centerLat: Double,
        centerLon: Double,
        observations: List<com.weatherwidget.data.model.ObservationReading>,
    ): com.weatherwidget.shared.fog.MorningFog? {
        val zone = ZoneId.systemDefault()
        val sunriseMs by lazy { com.weatherwidget.shared.fog.MorningFogWindow.sunriseMs(date, centerLat, centerLon) }
        // The display source's hours only — never another provider's fog.
        val sourceHours by lazy { hourly.filter { it.source == null || it.source == displaySourceId } }
        val providerApi = com.weatherwidget.shared.observations.ActualsProviderResolver.providerIdAt(
            WeatherSource.fromId(displaySourceId),
            centerLat,
            centerLon,
        )
        val observedIsWordOnlyLight = actual?.observedFog?.let {
            it.level == com.weatherwidget.shared.fog.FogLevel.LIGHT &&
                it.visibilityMi == com.weatherwidget.shared.fog.FogLevel.standInVisibility(com.weatherwidget.shared.fog.FogLevel.LIGHT)
        } == true
        val hasMetarObs = observations.any {
            it.api == providerApi &&
                !it.rawMetar.isNullOrBlank() &&
                com.weatherwidget.shared.fog.ObservedMorningFog.canSpeakToFog(it)
        }
        val vetoElapsedWhenLight = providerApi in com.weatherwidget.shared.fog.ActiveFogLift.STATION_APIS ||
            hasMetarObs ||
            !observedIsWordOnlyLight
        val resolved = com.weatherwidget.shared.fog.DailyMorningFog.forColumn(
            observed = actual?.observedFog,
            row = forecast?.hourlySummary?.fog,
            aheadOfNow = {
                // From the start of the current hour: it is not over yet, and stations may not have reported it.
                val startMs = maxOf(
                    now.truncatedTo(java.time.temporal.ChronoUnit.HOURS).atZone(zone).toInstant().toEpochMilli(),
                    com.weatherwidget.shared.fog.MorningFogWindow.startMs(date, zone),
                )
                val endMs = com.weatherwidget.shared.fog.MorningFogWindow.endMs(date, zone)
                if (startMs >= endMs) {
                    com.weatherwidget.shared.fog.MorningFog.NONE
                } else {
                    com.weatherwidget.shared.fog.ForecastMorningFog.forWindow(sourceHours, startMs, endMs, sunriseMs)
                }
            },
            fromHourly = { com.weatherwidget.shared.fog.ForecastMorningFog.forDate(sourceHours, date, zone, sunriseMs) },
            vetoElapsedWhenLight = vetoElapsedWhenLight,
        )
        var finalFog = resolved.fog
        // On Today only: if no real fog proper (>= FOG) has been observed yet and a fresh clear
        // station contradicts the displayed source's current-hour fog forecast, tone down Today's
        // forecast ellipse without dropping below what stations already observed.
        val observed = actual?.observedFog
        if (isToday &&
            finalFog != null &&
            finalFog.level >= com.weatherwidget.shared.fog.FogLevel.FOG &&
            (observed == null || observed.level < com.weatherwidget.shared.fog.FogLevel.FOG) &&
            observations.isNotEmpty()
        ) {
            val nowMs = now.atZone(zone).toInstant().toEpochMilli()
            val contradiction = com.weatherwidget.shared.fog.LiveFogContradiction.evaluate(
                observations = observations,
                hourly = sourceHours,
                displaySourceId = displaySourceId,
                nowMs = nowMs,
                zone = zone,
            )
            if (contradiction.alphaScale < 1f) {
                val baseAlpha = com.weatherwidget.shared.fog.FogOpacity.alpha(finalFog)
                val obsAlpha = observed?.let(com.weatherwidget.shared.fog.FogOpacity::alpha) ?: 0f
                val floorScale = if (baseAlpha > 0f) (obsAlpha / baseAlpha).coerceIn(0f, 1f) else 0f
                finalFog = finalFog.copy(alphaScale = maxOf(contradiction.alphaScale, floorScale))
            }
        }
        finalFog?.takeIf { it.isFoggy }?.let { fog ->
            Log.v(TAG) {
                val scaleNote = if (fog.alphaScale < 1f) " scale=${fog.alphaScale}" else ""
                "DAILY_FOG date=$date src=$displaySourceId level=${fog.level} top=${fog.topTempF} " +
                    "vis=${fog.visibilityMi} alpha=${com.weatherwidget.shared.fog.FogOpacity.alpha(fog)} predawn=${fog.predawn} " +
                    "from=${resolved.from}$scaleNote"
            }
        }
        return finalFog
    }

    private const val TAG = "DailyColumnBuilder"

    /** [mm] when [label] is exactly its measured reading (".13in", "trace"); else null. */
    internal fun measuredMmFor(label: String?, mm: Float?): Float? =
        mm?.takeIf { it > 0f && label != null && label == com.weatherwidget.shared.util.DailyRainLabels.formatObservedPrecipAmount(it) }
}

/** The fields of a daily forecast row the shared daily icon rule reads. */
private data class DailyIconRow(
    val sourceId: String,
    val nativeToken: String?,
    val condition: String?,
    val precipProbability: Int?,
)
