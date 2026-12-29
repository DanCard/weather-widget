package com.weatherwidget.shared.graph

import com.weatherwidget.data.local.LocationMatch
import com.weatherwidget.data.model.DailyForecast
import com.weatherwidget.data.model.DailyForecastSnapshot
import com.weatherwidget.data.model.DailyHistory
import com.weatherwidget.data.model.HistoricalDataKind
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.HourlyForecastStitcher
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.StationType
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.actuals.ObservedPrecip
import com.weatherwidget.shared.daily.DailyColumnBuilder
import com.weatherwidget.shared.fog.ActiveFogLift
import com.weatherwidget.shared.fog.FogLevel
import com.weatherwidget.shared.fog.FogOpacity
import com.weatherwidget.shared.fog.ForecastMorningFog
import com.weatherwidget.shared.fog.MorningFog
import com.weatherwidget.shared.fog.MorningFogWindow
import com.weatherwidget.shared.observations.NwsBlend
import com.weatherwidget.shared.settings.DisplaySettings
import com.weatherwidget.shared.stats.AccuracyBreakdown
import com.weatherwidget.shared.util.DailyDayValueResolver
import com.weatherwidget.shared.util.DailyRainLabels
import com.weatherwidget.shared.util.HeaderContent
import com.weatherwidget.shared.util.Log
import com.weatherwidget.shared.util.PartialForecastDays
import com.weatherwidget.shared.util.TempUtils
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToInt

/**
 * The Forecast Comparison screen's "All sources for <day>" table, both platforms
 * (plans/261105-all-sources-day-comparison.md): every visible source's forecast for one day,
 * sorted by high.
 *
 * Each row's values come from the daily column rule ([DailyColumnBuilder]) run with that source as
 * the display source, so a row shows the same high, rain % and noon cloud the widget's daily view
 * shows for that source. This object owns the whole rule (source scope, site choice, today's row,
 * sort, cell text and the log line). Platforms supply rows through [Host].
 *
 * Tapping a column header sorts by that column ([Sort.tapped], [sort]; plans/261112-all-sources-column-sort.md).
 * The choice is remembered across opens on both platforms as [Sort.encode] text.
 *
 * Today only, a Now column carries the widget header's rain % ([HeaderContent.headerRainProbability])
 * when the table has plenty of width ([HEADER_RAIN_MIN_GAP_DP]); the rain columns sit under one
 * "Rain" group label ([Layout.rainGroupSpan]; plans/261120-all-sources-header-rain-column.md).
 */
object DaySourceComparison {
    private const val TAG = "DaySourceComparison"
    private const val MS_IN_A_DAY = 86_400_000L
    private const val MINUTE_MS = 60_000L
    private const val HOUR_MS = 3_600_000L

    /**
     * Ages past this read as stale (dimmed): the background forecast interval on battery below 70 %,
     * so an older row missed at least one scheduled fetch.
     */
    const val STALE_AGE_MS = 24L * HOUR_MS

    /** Freshness window for the Today-only `Observed T−Td` ground-truth line above the legend. */
    const val OBSERVED_DEW_MAX_AGE_MS = 2L * HOUR_MS

    /** One stored `forecasts` row for the day: the shared models of it plus its storage-key site. */
    data class StoredRow(
        val forecast: DailyForecast,
        val snapshot: DailyForecastSnapshot,
        val lat: Double,
        val lon: Double,
    )

    data class Row(
        val source: WeatherSource,
        val high: Float?,
        val low: Float?,
        val dayRainPercent: Int?,
        val nightRainPercent: Int?,
        /** "2pm": when the day chance peaks, at any % (no daily-view floor); null when it has no hour. */
        val dayPeakLabel: String?,
        /** The instant [dayPeakLabel] names (sorts the Peak column); null whenever that label is. */
        val dayPeakAt: Long? = null,
        val amountMm: Float?,
        val noonCloudPercent: Int?,
        /** When a fetch last confirmed this source's forecast for the day; null = no row. */
        val lastConfirmedAt: Long?,
        /** Position in the user's visible-source order; every sort breaks ties by it. */
        val sourceOrder: Int = 0,
        /**
         * Today only: a later fetch of this source succeeded but no longer included today (Silurian's
         * UTC days after 4 PM Pacific), so [lastConfirmedAt] cannot advance. Age prints a star
         * ([AGE_STAR]) and the legend explains it ([showStarNote]).
         */
        val noLongerSent: Boolean = false,
        /**
         * Today only: the widget header's rain % for this source (next `headerRainLookaheadHours` h
         * from now, 0 kept); null on other days or with no hourly rows in the window.
         */
        val headerRainPercent: Int? = null,
        /** This source's own forecast dense morning fog (`>= FogLevel.DENSE`); null when not dense. */
        val denseFog: MorningFog? = null,
        /** Pre-formatted dense fog cell ("100m →11a", "200m"); null when [denseFog] is null. */
        val denseFogLabel: String? = null,
        /** Observed dense morning fog (`daily_history.observedFog`, `>= FogLevel.DENSE`); null otherwise. */
        val observedDenseFog: MorningFog? = null,
        /** Pre-formatted observed dense fog clear time ("10:35a"); null when ongoing or none. */
        val observedDenseFogClearedLabel: String? = null,
        /** Total forecast rain (mm) over the preceding 8pm–8am night window; null if incomplete. */
        val nightAmountMm: Float? = null,
        /** Today only: current `T − Td` spread (°F, clamped `>= 0`) from this source's hourly dew point; null off today or when unreported. */
        val currentDewSpreadF: Float? = null,
        /** Today only: this source's current hourly temperature (°F) paired with [currentDewSpreadF] (for frost tinting). */
        val currentTempF: Float? = null,
        /** Today only: freshest nearby observed `T − Td` reading (station ground truth for the legend); null off today or when unavailable. */
        val observedDewSpread: ObservedDewSpread? = null,
    ) {
        val hasForecast: Boolean get() = lastConfirmedAt != null
    }

    /** Today-only observed `T − Td` reading from the nearest fresh station, shown above the legend. */
    data class ObservedDewSpread(
        val tempF: Float,
        val dewPointF: Float,
        /** Real weather station ID (e.g. `"KNUQ"`), or null when falling back to a provider-native analysis row. */
        val stationLabel: String?,
        val timestampMs: Long,
    ) {
        val spreadF: Float get() = (tempF - dewPointF).coerceAtLeast(0f)
        val isSaturated: Boolean get() = DewPointMath.isSaturated(tempF, dewPointF)
        val isFrost: Boolean get() = DewPointMath.isFrostRisk(tempF, dewPointF)
    }

    /** Shared formatted fields for the `Observed T−Td` legend line on both Android and desktop. */
    data class ObservedDewSpreadDisplay(
        /** Formatted spread, e.g. `"0.0°"`. */
        val spreadText: String,
        /** Context inside parentheses, e.g. `"KNUQ 50°/50°"` or `"52°/51°"`. */
        val detailText: String,
        /** Accent ARGB for [spreadText] when saturated/frost; null for default text color. */
        val accentColorArgb: Int?,
    )

    /** Observed dense fog summary shown in the table legend when stations observed dense fog. */
    data class ObservedFogSummary(
        val visibilityText: String,
        /** Null while fog is still active / ongoing. */
        val clearedTimeText: String?,
    )

    /** Densest observed dense fog across [rows], or null when no dense fog was observed. */
    fun observedDenseFogSummary(rows: List<Row>): ObservedFogSummary? {
        val best = rows.mapNotNull { row -> row.observedDenseFog?.let { row to it } }
            .minByOrNull { (_, fog) -> fog.visibilityMi ?: FogOpacity.FOG_200M_MI }
            ?: return null
        return ObservedFogSummary(
            visibilityText = ActiveFogLift.formatVisibilityMeters(best.second.visibilityMi),
            clearedTimeText = best.first.observedDenseFogClearedLabel,
        )
    }

    /** Freshest observed `T − Td` summary carried on [rows] (Today only), or null when unavailable. */
    fun observedDewSpreadSummary(rows: List<Row>): ObservedDewSpread? =
        rows.firstNotNullOfOrNull { it.observedDewSpread }

    /**
     * Show the `Observed T−Td` ground-truth line whenever the `T−Td` column is visible (so users can
     * compare every source's forecast spread against live station truth), or when the air is
     * saturated even on a narrow screen where the column was dropped.
     */
    fun shouldShowObservedDewSpread(observed: ObservedDewSpread?, showDewSpread: Boolean): Boolean =
        observed != null && (showDewSpread || observed.isSaturated)

    /** Shared display formatting for [ObservedDewSpread] across Android and desktop. */
    fun formatObservedDewSpread(obs: ObservedDewSpread, useCelsius: Boolean): ObservedDewSpreadDisplay {
        val spreadText = formatDewSpread(obs.spreadF, useCelsius)
        val tText = TempUtils.formatDayTemp(obs.tempF, useCelsius, wholeDegrees = true).orEmpty()
        val tdText = TempUtils.formatDayTemp(obs.dewPointF, useCelsius, wholeDegrees = true).orEmpty()
        val temps = "$tText/$tdText"
        val detail = obs.stationLabel?.takeIf { it.isNotBlank() }?.let { "$it $temps" } ?: temps
        val accent = when {
            obs.isFrost -> DewPointSeries.FROST_HALO_ARGB
            obs.isSaturated -> DewPointSeries.LINE_ARGB
            else -> null
        }
        return ObservedDewSpreadDisplay(spreadText = spreadText, detailText = detail, accentColorArgb = accent)
    }

    /**
     * Picks the best fresh observed `T − Td` reading within [OBSERVED_DEW_MAX_AGE_MS] of [nowMs]:
     * 1. Nearest official weather station (NWS / METAR / Synoptic within 25 km), newest reading;
     * 2. Nearest non-official station (PWS/CWOP within 25 km), newest reading;
     * 3. Newest provider-native analysis row with dew point (when no local station reports one).
     */
    internal fun resolveObservedDewSpread(
        observations: List<ObservationReading>,
        nowMs: Long,
    ): ObservedDewSpread? {
        val minTs = nowMs - OBSERVED_DEW_MAX_AGE_MS
        data class Candidate(
            val tier: Int,
            val distanceKm: Float,
            val stationId: String,
            val stationLabel: String?,
            val timestampMs: Long,
            val tempF: Float,
            val dewPointF: Float,
        )
        val candidates = observations.mapNotNull { obs ->
            if (obs.qcFailed) return@mapNotNull null
            if (obs.timestamp !in minTs..nowMs) return@mapNotNull null
            if (obs.stationId == NwsBlend.STATION_ID) return@mapNotNull null
            if (!obs.temperature.isFinite()) return@mapNotNull null
            val dewF = DewPointSeries.resolveObservationDewPointF(obs) ?: return@mapNotNull null
            val isStationApi = WeatherSource.fromId(obs.api).historicalDataKind == HistoricalDataKind.STATION_OBSERVATION
            val tier = when {
                isStationApi && obs.stationType == StationType.OFFICIAL && obs.distanceKm <= ObservedPrecip.MAX_STATION_KM -> 0
                isStationApi && obs.distanceKm <= ObservedPrecip.MAX_STATION_KM -> 1
                !isStationApi -> 2
                else -> return@mapNotNull null
            }
            Candidate(
                tier = tier,
                distanceKm = obs.distanceKm,
                stationId = obs.stationId,
                stationLabel = if (isStationApi) obs.stationId else null,
                timestampMs = obs.timestamp,
                tempF = obs.temperature,
                dewPointF = dewF,
            )
        }
        if (candidates.isEmpty()) return null

        val best = candidates
            .groupBy { it.tier to it.stationId }
            .values
            .map { group ->
                val newest = group.maxBy { it.timestampMs }
                newest.copy(distanceKm = group.minOf { it.distanceKm })
            }
            .minWith(
                compareBy<Candidate> { it.tier }
                    .thenBy { if (it.tier < 2) it.distanceKm else 0f }
                    .thenByDescending { it.timestampMs },
            )
        return ObservedDewSpread(
            tempF = best.tempF,
            dewPointF = best.dewPointF,
            stationLabel = best.stationLabel,
            timestampMs = best.timestampMs,
        )
    }

    /** The text each column prints, identical on both platforms. Blank = "—". */
    data class Cells(
        val source: String,
        val high: String,
        val low: String,
        val dayRain: String,
        val peak: String,
        val nightRain: String,
        val amount: String,
        val cloud: String,
        val age: String,
        val ageIsStale: Boolean,
        /** [Row.noLongerSent]: [age] ends in [AGE_STAR]. */
        val ageNoLongerSent: Boolean = false,
        /** [low] rounded to whole degrees, for a table too narrow for decimals ([FitStep.wholeLows]). */
        val lowWhole: String = low,
        /** The Now column ([Row.headerRainPercent]); blank off today. */
        val headerRain: String = "",
        /** True when [Row.dayRainPercent] == 0: Peak renders empty ("") instead of a dash ("—"). */
        val peakIsDry: Boolean = false,
        /** The conditional Fog column ([Row.denseFogLabel]); blank when no dense fog forecast. */
        val fog: String = "",
        /** The conditional Night Total column ([Row.nightAmountMm] > 0); blank when zero or null. */
        val nightAmount: String = "",
        /** Today-only current `T − Td` spread ([Row.currentDewSpreadF]); blank off today or when unreported. */
        val dewSpread: String = "",
        /** Optional accent ARGB for [dewSpread] (teal when saturated `<= 1.0 °C`, icy blue on frost); null for default text color. */
        val dewSpreadColorArgb: Int? = null,
    ) {
        /** The cells in column order ([SortColumn]), blanks as "—" (except Peak on a 0% day, which stays empty). */
        fun values(): List<String> =
            listOf(source, high, low, headerRain, dayRain, amount, peak, nightRain, nightAmount, cloud, fog, dewSpread, age)
                .mapIndexed { i, text ->
                    if (i == SortColumn.PEAK.ordinal && peakIsDry) "" else text.ifEmpty { "—" }
                }
    }

    interface Host {
        /** The user's visible sources in their order (ties in the sort keep it). */
        suspend fun visibleSources(): List<WeatherSource>

        /** Every stored `forecasts` row for [targetDateEpoch] in the [LocationMatch] box, all sources. */
        suspend fun forecastRows(targetDateEpoch: Long, lat: Double, lon: Double): List<StoredRow>

        /** `daily_history` rows for [targetDateEpoch] in the box, all sources. */
        suspend fun dailyHistory(targetDateEpoch: Long, lat: Double, lon: Double): List<DailyHistory>

        /**
         * Every stored fetch's hourly row per hour/source/site in the box (not only the newest), carrying
         * source and site: [load] reduces them with [HourlyForecastStitcher], as the widget and header do.
         */
        suspend fun hourly(startMs: Long, endMs: Long, lat: Double, lon: Double, sourceIds: List<String>): List<HourlyForecast>

        /** Recent observations in `[startMs, endMs]` near `(lat, lon)` (Today only, for `Observed T−Td`). */
        suspend fun recentObservations(startMs: Long, endMs: Long, lat: Double, lon: Double): List<ObservationReading> = emptyList()
    }

    suspend fun load(
        host: Host,
        date: LocalDate,
        lat: Double,
        lon: Double,
        now: LocalDateTime,
        zone: ZoneId = ZoneId.systemDefault(),
        use24HourClock: Boolean = DailyRainLabels.localeUses24HourClock(),
        /** The header's lookahead (`headerRainLookaheadHours`), for the Now column. */
        rainLookaheadHours: Int = DisplaySettings.HEADER_RAIN_LOOKAHEAD.default,
        /** Settings → Daily cloud cover measurement hour (0..23, default 12 / noon). */
        cloudCoverHour: Int = DisplaySettings.DEFAULT_CLOUD_COVER_HOUR,
    ): List<Row> {
        val sources = host.visibleSources().filter { it != WeatherSource.GENERIC_GAP }
        if (sources.isEmpty()) {
            Log.d(TAG, "DAY_SOURCE_COMPARE date=$date rows=0 reason=no_visible_sources")
            return emptyList()
        }
        val targetEpoch = date.toEpochDay() * MS_IN_A_DAY
        val stored = host.forecastRows(targetEpoch, lat, lon)
        val history = host.dailyHistory(targetEpoch, lat, lon)
        // The day plus its preceding night ((date - 1) 8pm until date 8am), as the daily column
        // reads; today also the header's rain window (an hour back to the lookahead's end) for the Now column.
        var startMs = DailyRainLabels.nightWindowMs(date, zone).first
        var endMs = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        if (date == now.toLocalDate()) {
            val rain = HeaderContent.precipReserveWindowMs(now, zone, rainLookaheadHours)
            startMs = minOf(startMs, rain.first)
            endMs = maxOf(endMs, rain.last)
        }
        val fetched = host.hourly(
            startMs,
            endMs,
            lat, lon,
            sources.map { it.id } + WeatherSource.GENERIC_GAP.id,
        )
        // One row per hour by the widget's and header's rule: a started hour keeps its pre-hour rain
        // forecast rather than a later hindcast (desktop 2026-11-20: header 13 % vs Now 0 % for Tmrw,
        // whose 10:42 fetch hindcast 0 % for the 10am hour the 09:02 fetch had at 47 %).
        val nowMs = now.atZone(zone).toInstant().toEpochMilli()
        val hourly = HourlyForecastStitcher.stitchBySource(fetched, lat, lon, nowMs)
        // Today: tomorrow's rows tell a dropped day from a failed refresh ([Row.noLongerSent]),
        // and recent observations supply the `Observed T−Td` ground-truth line above the legend.
        val isToday = date == now.toLocalDate()
        val nextDay = if (isToday) host.forecastRows(targetEpoch + MS_IN_A_DAY, lat, lon) else emptyList()
        val observations = if (isToday) {
            host.recentObservations(nowMs - OBSERVED_DEW_MAX_AGE_MS, nowMs, lat, lon)
        } else {
            emptyList()
        }
        val clampedCloudHour = DisplaySettings.clampCloudCoverHour(cloudCoverHour)
        val rows = build(
            date, now, lat, lon, sources, stored, history, hourly, use24HourClock, zone,
            nextDay, rainLookaheadHours, clampedCloudHour, observations,
        )
        Log.d(
            TAG,
            "DAY_SOURCE_COMPARE date=$date site=%.4f,%.4f rows=${rows.size} stored=${stored.size} hourly=${hourly.size}/${fetched.size} order=${rows.joinToString(",") { it.source.id }} missing=${rows.filterNot { it.hasForecast }.joinToString(",") { it.source.id }.ifEmpty { "none" }} headerRain=${rows.filter { it.headerRainPercent != null }.joinToString(",") { "${it.source.id}:${it.headerRainPercent}" }.ifEmpty { "none" }}@${rainLookaheadHours}h cloudHour=$clampedCloudHour noLongerSent=${rows.filter { it.noLongerSent }.joinToString(",") { it.source.id }.ifEmpty { "none" }}"
                .format(Locale.US, lat, lon),
        )
        return rows
    }

    fun build(
        date: LocalDate,
        now: LocalDateTime,
        lat: Double,
        lon: Double,
        sources: List<WeatherSource>,
        stored: List<StoredRow>,
        history: List<DailyHistory>,
        hourly: List<HourlyForecast>,
        use24HourClock: Boolean,
        zone: ZoneId = ZoneId.systemDefault(),
        /** The next day's stored rows; read only when [date] is today ([Row.noLongerSent]). */
        nextDay: List<StoredRow> = emptyList(),
        /** The header's lookahead for [Row.headerRainPercent] (today only). */
        rainLookaheadHours: Int = DisplaySettings.HEADER_RAIN_LOOKAHEAD.default,
        /** Settings → Daily cloud cover measurement hour (0..23, default 12 / noon). */
        cloudCoverHour: Int = DisplaySettings.DEFAULT_CLOUD_COVER_HOUR,
        /** Recent site observations; read only when [date] is today ([Row.observedDewSpread]). */
        observations: List<ObservationReading> = emptyList(),
    ): List<Row> {
        val today = now.toLocalDate()
        val observedDew = if (date == today) {
            resolveObservedDewSpread(observations, now.atZone(zone).toInstant().toEpochMilli())
        } else {
            null
        }
        val rows = sources.filter { it != WeatherSource.GENERIC_GAP }.mapIndexed { index, source ->
            val row = rowFor(source, date, today, now, lat, lon, stored, history, hourly, use24HourClock, zone, rainLookaheadHours, cloudCoverHour)
            val todayConfirmed = row.lastConfirmedAt
            val nextConfirmed = if (date == today) lastConfirmed(sitedRows(source, nextDay, lat, lon)) else null
            row.copy(
                sourceOrder = index,
                noLongerSent = todayConfirmed != null && nextConfirmed != null &&
                    nextConfirmed - todayConfirmed > NO_LONGER_SENT_SLACK_MS,
                observedDewSpread = observedDew,
            )
        }
        // Highest high first; no high last; ties keep the user's source order.
        return sort(rows, Sort.DEFAULT)
    }

    /** The table's columns, in display order: [ordinal] is the column index. */
    enum class SortColumn(
        /** Direction of the first tap on this column. */
        val firstDescending: Boolean,
    ) {
        SOURCE(false), HIGH(true), LOW(false), HEADER_RAIN(true), DAY_RAIN(true), AMOUNT(true), PEAK(false),
        NIGHT_RAIN(true), NIGHT_AMOUNT(true), CLOUD(true), FOG(false), DEW_SPREAD(false), AGE(false),
        ;

        /** Under the "Rain" group label ([Layout.rainGroupSpan]); contiguous in this order. */
        val isRain: Boolean get() = this in RAIN_COLUMNS
    }

    private val RAIN_COLUMNS = setOf(
        SortColumn.HEADER_RAIN, SortColumn.DAY_RAIN, SortColumn.AMOUNT, SortColumn.PEAK,
        SortColumn.NIGHT_RAIN, SortColumn.NIGHT_AMOUNT,
    )

    data class Sort(val column: SortColumn, val descending: Boolean) {
        /** The sort after a tap on [tapped]'s header: the same column flips, another starts in its first direction. */
        fun tapped(tapped: SortColumn): Sort =
            if (tapped == column) copy(descending = !descending) else Sort(tapped, tapped.firstDescending)

        /** Stored form, both platforms: `DAY_RAIN:desc`. */
        fun encode(): String = "${column.name}:${if (descending) "desc" else "asc"}"

        companion object {
            /** Highest high first, as the table opened before sorting existed. */
            val DEFAULT = Sort(SortColumn.HIGH, descending = true)

            /** [encode]'s text back; null, blank or unknown text reads as [DEFAULT]. */
            fun decode(text: String?): Sort {
                val parts = text?.split(':') ?: return DEFAULT
                val column = SortColumn.entries.firstOrNull { it.name == parts.getOrNull(0) } ?: return DEFAULT
                return when (parts.getOrNull(1)) {
                    "desc" -> Sort(column, true)
                    "asc" -> Sort(column, false)
                    else -> DEFAULT
                }
            }
        }
    }

    /** The value a row sorts on for [column]; null = blank cell. */
    private fun sortKey(row: Row, column: SortColumn): Comparable<*>? = when (column) {
        SortColumn.SOURCE -> row.source.shortDisplayName.lowercase(Locale.ROOT)
        SortColumn.HIGH -> row.high
        SortColumn.LOW -> row.low
        SortColumn.HEADER_RAIN -> row.headerRainPercent
        SortColumn.DAY_RAIN -> row.dayRainPercent
        // Earliest peak first on the first tap.
        SortColumn.PEAK -> row.dayPeakAt
        SortColumn.NIGHT_RAIN -> row.nightRainPercent
        // The cell is blank for a zero amount, so a zero sorts with the blanks.
        SortColumn.NIGHT_AMOUNT -> row.nightAmountMm?.takeIf { it > 0f }
        // The cell is blank for a zero amount, so a zero sorts with the blanks.
        SortColumn.AMOUNT -> row.amountMm?.takeIf { it > 0f }
        SortColumn.CLOUD -> row.noonCloudPercent
        // Densest visibility first on the first tap.
        SortColumn.FOG -> row.denseFog?.let { it.visibilityMi ?: FogOpacity.FOG_200M_MI }
        // Smallest (most saturated) spread first on the first tap.
        SortColumn.DEW_SPREAD -> row.currentDewSpreadF
        // Newest confirmation = youngest age.
        SortColumn.AGE -> row.lastConfirmedAt?.let { -it }
    }

    /**
     * Secondary tie-breaker column for [column], or null when ties fall straight through to
     * [Row.sourceOrder]: Day rain chance breaks ties by Day rain amount, and Night rain chance
     * breaks ties by Night rain amount (`plans/261229-remove-combined-rain-chance-and-amount-tiers.md`).
     */
    internal fun secondarySortColumn(column: SortColumn): SortColumn? = when (column) {
        SortColumn.DAY_RAIN -> SortColumn.AMOUNT
        SortColumn.NIGHT_RAIN -> SortColumn.NIGHT_AMOUNT
        else -> null
    }

    /**
     * [rows] ordered by [sort]. Blank cells go last in either direction; ties on `DAY_RAIN` /
     * `NIGHT_RAIN` break by `AMOUNT` / `NIGHT_AMOUNT` (same direction, blank/zero amounts last
     * within the tie group), and remaining ties keep the user's source order ([Row.sourceOrder]).
     */
    fun sort(rows: List<Row>, sort: Sort): List<Row> {
        val (valued, blank) = rows.partition { sortKey(it, sort.column) != null }
        val primary = if (sort.descending) {
            compareByDescending<Row> { sortKey(it, sort.column) }
        } else {
            compareBy<Row> { sortKey(it, sort.column) }
        }
        val secondaryCol = secondarySortColumn(sort.column)
        val comparator = if (secondaryCol != null) {
            val secondaryOrder = if (sort.descending) {
                compareByDescending<Row> { sortKey(it, secondaryCol) }
            } else {
                compareBy<Row> { sortKey(it, secondaryCol) }
            }
            primary
                .thenBy { sortKey(it, secondaryCol) == null }
                .then(secondaryOrder)
                .thenBy { it.sourceOrder }
        } else {
            primary.thenBy { it.sourceOrder }
        }
        return valued.sortedWith(comparator) + blank.sortedBy { it.sourceOrder }
    }

    /** A header's text with the sort arrow on the sorted column: "Rain ▾" (descending) or "Rain ▴". */
    fun headerLabel(base: String, column: SortColumn, sort: Sort): String =
        if (column != sort.column) base else "$base ${if (sort.descending) "▾" else "▴"}"

    /** The sparse log line for a header tap, both platforms. */
    fun logSortTap(date: LocalDate, sort: Sort, rows: List<Row>) {
        Log.d(TAG, "DAY_SOURCE_SORT date=$date sort=${sort.encode()} order=${rows.joinToString(",") { it.source.id }}")
    }

    /**
     * Applies [sortedRows]' ordering to the user's [enabledIds] list, keeping any enabled source
     * not shown at the active location (e.g. NWS abroad) at the end in its existing relative order.
     */
    fun reorderedEnabledIds(enabledIds: List<String>, sortedRows: List<Row>): List<String> =
        com.weatherwidget.shared.util.WeatherSourceOrdering.reorderEnabled(enabledIds, sortedRows.map { it.source.id })

    /**
     * True when the "Set API order" button can change the user's API order: at least two rows in
     * the table and the table's current order differs from [enabledIds].
     */
    fun canApplyOrder(enabledIds: List<String>, sortedRows: List<Row>): Boolean =
        sortedRows.size > 1 &&
            reorderedEnabledIds(enabledIds, sortedRows) !=
            com.weatherwidget.shared.util.WeatherSourceOrdering.sanitizeVisibleIds(enabledIds)

    /**
     * The source a tap on [row] switches to — the same switch as the screen's source pill, jumping
     * straight to that row (plans/261212-all-sources-row-tap-switches-source.md). Null when the row
     * is already the viewed source (a no-op, not a re-switch) or is not among [switchableIds], the
     * visible sources the pill can reach.
     */
    fun rowTapTarget(row: Row, viewedSourceId: String?, switchableIds: List<String>): WeatherSource? {
        if (row.source.id == viewedSourceId) return null
        if (row.source.id !in switchableIds) return null
        return row.source
    }

    private fun rowFor(
        source: WeatherSource,
        date: LocalDate,
        today: LocalDate,
        now: LocalDateTime,
        lat: Double,
        lon: Double,
        stored: List<StoredRow>,
        history: List<DailyHistory>,
        hourly: List<HourlyForecast>,
        use24HourClock: Boolean,
        zone: ZoneId,
        rainLookaheadHours: Int,
        cloudCoverHour: Int,
    ): Row {
        val isPast = date.isBefore(today)
        val mine = ownRows(source, stored)
        val sited = LocationMatch.selectNearestSite(mine, lat, lon, { it.lat }, { it.lon })
        val newest = sited.maxWithOrNull(
            compareBy<StoredRow> { it.forecast.lastConfirmedAt ?: 0L }.thenBy { it.forecast.fetchedAt ?: 0L },
        )
        val shown: StoredRow? = when {
            isPast -> null
            date == today -> todayRow(newest, mine)
            else -> newest
        }
        val older = sited.filter { it !== shown }.map { it.snapshot }
        val actual = LocationMatch.selectNearestSite(
            history.filter { it.source == source.id }, lat, lon, { it.locationLat }, { it.locationLon },
        ).firstOrNull()
        val sourceHourly = siteHourly(hourly, source.id, lat, lon) + siteHourly(hourly, WeatherSource.GENERIC_GAP.id, lat, lon)

        val column = DailyColumnBuilder.build(
            date = date,
            label = source.shortDisplayName,
            today = today,
            now = now,
            forecast = shown?.forecast,
            actual = actual,
            snapshots = older,
            hourly = sourceHourly,
            currentTemp = null,
            displaySourceId = source.id,
            centerLat = lat,
            centerLon = lon,
            use24HourClock = use24HourClock,
            cloudCoverHour = cloudCoverHour,
        )
        val isFuture = date.isAfter(today)
        // The forecast, never the observed line: future days keep the live forecast, while today
        // and past days apply the symmetric solar 5-hour-prior cutoffs (sunset − 5 h for high,
        // sunrise − 5 h for low; fallback 12:00 / 02:00) with the shared 8-hour missing-prior
        // threshold (AccuracyBreakdown.pickSide), matching ForecastEvolutionCutoff,
        // AccuracyBreakdown, and ForecastOverlaySettle (plans/261220-symmetric-solar-5h-cutoffs-and-missing-prior-threshold.md).
        // Past days older than forecasts-table retention (no raw `sited` rows left) fall back to
        // `daily_history` via `column.forecastHigh/Low`.
        val high: Float?
        val low: Float?
        if (isFuture) {
            high = column.solidHigh
            low = column.solidLow
        } else if (date == today || sited.isNotEmpty()) {
            val usableSited = sited.filter {
                val f = it.forecast
                !(f.highTemp != null && f.lowTemp != null && f.highTemp == f.lowTemp)
            }
            val baseHighCutoff = AccuracyBreakdown.highCutoffMs(date, zone, lat, lon)
            // On today, `actual.computedHighAt` is only the running high so far until 5 PM
            // (`isHighSettled`), matching ForecastComparisonViewLogic.locationActuals.
            val capHighAtActual = isPast || DailyDayValueResolver.isHighSettled(now.hour)
            val settledHighAt = actual?.computedHighAt?.takeIf { capHighAtActual }
            val highCutoff = settledHighAt?.let { minOf(it, baseHighCutoff) } ?: baseHighCutoff
            val highExtremeLimit = AccuracyBreakdown.highExtremeLimitMs(date, zone, lat, lon, settledHighAt)

            val baseLowCutoff = AccuracyBreakdown.lowCutoffMs(date, zone, lat, lon)
            // On today, `actual.computedLowAt` is only settled once `TodayLowSettle` settles it
            // (`column.lowSettled`), matching ForecastComparisonViewLogic.locationActuals.
            val capLowAtActual = isPast || column.lowSettled
            val settledLowAt = actual?.computedLowAt?.takeIf { capLowAtActual }
            val lowCutoff = settledLowAt?.let { minOf(it, baseLowCutoff) } ?: baseLowCutoff
            val lowExtremeLimit = AccuracyBreakdown.lowExtremeLimitMs(date, zone, lat, lon, settledLowAt)

            high = AccuracyBreakdown.pickSide(
                usableRows = usableSited.filter { it.forecast.highTemp != null },
                cutoffMs = highCutoff,
                extremeLimitMs = highExtremeLimit,
                fetchedAt = { it.forecast.fetchedAt ?: Long.MAX_VALUE },
                lastConfirmedAt = { it.forecast.lastConfirmedAt ?: it.forecast.fetchedAt ?: Long.MAX_VALUE },
            )?.forecast?.highTemp
            low = AccuracyBreakdown.pickSide(
                usableRows = usableSited.filter { it.forecast.lowTemp != null },
                cutoffMs = lowCutoff,
                extremeLimitMs = lowExtremeLimit,
                fetchedAt = { it.forecast.fetchedAt ?: Long.MAX_VALUE },
                lastConfirmedAt = { it.forecast.lastConfirmedAt ?: it.forecast.fetchedAt ?: Long.MAX_VALUE },
            )?.forecast?.lowTemp
        } else {
            high = column.forecastHigh
            low = column.forecastLow
        }
        // The widget's day amount: the source's hourly forecast summed over 8am–8pm, null unless every
        // hour is covered. Not the row's midnight-to-midnight total, which also holds 8pm–midnight.
        // Past days read the same stored hours; past their hourly retention the cell is blank.
        val amount = DailyRainLabels.dayForecastAmountMm(
            hourly = sourceHourly, displaySourceId = source.id, centerLat = lat, centerLon = lon,
            targetDate = date, zoneId = zone,
        )
        // The widget's preceding-night amount: summed over (date - 1) 8pm–date 8am, null unless covered.
        val nightAmount = DailyRainLabels.nightForecastAmountMm(
            hourly = sourceHourly, displaySourceId = source.id, centerLat = lat, centerLon = lon,
            targetDate = date, zoneId = zone,
        )
        val lastConfirmed = lastConfirmed(sited)
        val hasDayRainChance = (column.dayPrecipProbability ?: 0) > 0
        val peakAt = column.dayPrecipPeakAt?.takeIf { hasDayRainChance }
        val sunriseMs = MorningFogWindow.sunriseMs(date, lat, lon)
        val forecastFog = (shown ?: newest)?.forecast?.hourlySummary?.fog
            ?: ForecastMorningFog.forDate(sourceHourly.filter { it.source == null || it.source == source.id }, date, zone, sunriseMs)
        val denseFog = forecastFog?.takeIf { it.level >= FogLevel.DENSE }
        val denseFogLabel = denseFog?.let { fog ->
            val vis = ActiveFogLift.formatVisibilityMeters(fog.visibilityMi)
            val lift = fog.clearedAtMs?.let { " →${ActiveFogLift.formatCompactTime(it, zone, use24HourClock)}" } ?: ""
            "$vis$lift"
        }
        val observedDenseFog = actual?.observedFog?.takeIf { it.level >= FogLevel.DENSE }
        val observedDenseCleared = observedDenseFog?.clearedAtMs?.let {
            ActiveFogLift.formatCompactTime(it, zone, use24HourClock)
        }
        val currentDew = if (date == today) currentDewSpread(sourceHourly, source.id, now, zone) else null
        return Row(
            source = source,
            high = high,
            low = low,
            dayRainPercent = column.dayPrecipProbability,
            nightRainPercent = column.nightPrecipProbability,
            // Any positive daytime rain chance names its peak hour; 0% leaves Peak empty (user, 2026-12-08).
            dayPeakLabel = peakAt?.let {
                DailyRainLabels.formatPeakHour(java.time.Instant.ofEpochMilli(it).atZone(zone).hour, use24HourClock)
            },
            dayPeakAt = peakAt,
            amountMm = amount,
            noonCloudPercent = column.cloudCoverRatio?.let { (it * 100f).roundToInt() },
            lastConfirmedAt = lastConfirmed,
            // The header's own rule over the same sited rows (with the gap fill), from now: today only.
            headerRainPercent = if (date == today) {
                HeaderContent.headerRainProbability(sourceHourly, source.id, now, rainLookaheadHours)
            } else {
                null
            },
            denseFog = denseFog,
            denseFogLabel = denseFogLabel,
            observedDenseFog = observedDenseFog,
            observedDenseFogClearedLabel = observedDenseCleared,
            nightAmountMm = nightAmount,
            currentDewSpreadF = currentDew?.second,
            currentTempF = currentDew?.first,
        )
    }

    /**
     * Today's current `(tempF, spreadF)` for [sourceId] at [now], linearly interpolated across
     * bracketing hourly rows of [sourceId] (never `GENERIC_GAP`) or falling back to the nearest
     * row within 90 min. Returns null when the source carries no dew point near [now].
     */
    internal fun currentDewSpread(
        hourly: List<HourlyForecast>,
        sourceId: String,
        now: LocalDateTime,
        zone: ZoneId,
    ): Pair<Float, Float>? {
        val nowMs = now.atZone(zone).toInstant().toEpochMilli()
        val own = hourly.asSequence()
            .filter { (it.source == null || it.source == sourceId) && it.dewPointF != null && it.temperature.isFinite() }
            .mapNotNull { row ->
                val dew = DewPointMath.clampDewPointF(row.dewPointF, row.temperature) ?: return@mapNotNull null
                Triple(row.dateTime, row.temperature, dew)
            }
            .sortedBy { it.first }
            .toList()
        if (own.isEmpty()) return null
        val afterIdx = own.indexOfFirst { it.first >= nowMs }
        if (afterIdx > 0) {
            val prev = own[afterIdx - 1]
            val next = own[afterIdx]
            val span = next.first - prev.first
            if (span in 1..(2 * HOUR_MS)) {
                val t = ((nowMs - prev.first).toFloat() / span.toFloat()).coerceIn(0f, 1f)
                val temp = prev.second + (next.second - prev.second) * t
                val dew = (prev.third + (next.third - prev.third) * t).coerceAtMost(temp)
                return temp to (temp - dew).coerceAtLeast(0f)
            }
        }
        val nearest = own.minByOrNull { kotlin.math.abs(it.first - nowMs) } ?: return null
        if (kotlin.math.abs(nearest.first - nowMs) > 90 * MINUTE_MS) return null
        return nearest.second to (nearest.second - nearest.third).coerceAtLeast(0f)
    }

    /** As the newest-row-per-day reads: [source]'s own real forecasts with a temperature. */
    private fun ownRows(source: WeatherSource, stored: List<StoredRow>): List<StoredRow> = stored.filter {
        it.forecast.source == source.id && !it.forecast.isClimateNormal &&
            (it.forecast.highTemp != null || it.forecast.lowTemp != null)
    }

    private fun sitedRows(source: WeatherSource, stored: List<StoredRow>, lat: Double, lon: Double): List<StoredRow> =
        LocationMatch.selectNearestSite(ownRows(source, stored), lat, lon, { it.lat }, { it.lon })

    /** The newest confirmation among [sited]; null when none. */
    private fun lastConfirmed(sited: List<StoredRow>): Long? =
        sited.maxOfOrNull { it.forecast.lastConfirmedAt ?: it.forecast.fetchedAt ?: 0L }?.takeIf { it > 0L }

    /**
     * Today's row by the shared rule ([PartialForecastDays.todayRowNearestSite]). When a stored
     * complete row stands in for a partial newest one, it lends its temperatures and condition and
     * the newest keeps its newer rain fields, as desktop's daily read does.
     */
    private fun todayRow(newest: StoredRow?, boxRows: List<StoredRow>): StoredRow? {
        val anchorLat = newest?.lat ?: return null
        val anchorLon = newest.lon
        val chosen = PartialForecastDays.todayRowNearestSite(
            newest, boxRows, anchorLat, anchorLon,
            { it.lat }, { it.lon }, { it.forecast.highTemp }, { it.forecast.lowTemp }, { it.forecast.fetchedAt ?: 0L },
        ) ?: return null
        if (chosen === newest) return newest
        return newest.copy(
            forecast = newest.forecast.copy(
                highTemp = chosen.forecast.highTemp,
                lowTemp = chosen.forecast.lowTemp,
                condition = chosen.forecast.condition,
            ),
        )
    }

    /** [sourceId]'s hourly rows at the nearest site; rows without coordinates cannot be placed. */
    private fun siteHourly(hourly: List<HourlyForecast>, sourceId: String, lat: Double, lon: Double): List<HourlyForecast> =
        LocationMatch.selectNearestSite(
            hourly.filter { it.source == sourceId && it.locationLat != null && it.locationLon != null },
            lat, lon, { it.locationLat ?: lat }, { it.locationLon ?: lon },
        )

    fun cells(row: Row, nowMs: Long, useCelsius: Boolean): Cells {
        val age = row.lastConfirmedAt?.let { (nowMs - it).coerceAtLeast(0L) }
        return Cells(
            source = row.source.shortDisplayName,
            high = TempUtils.formatTemp(row.high, useCelsius).orEmpty(),
            low = TempUtils.formatTemp(row.low, useCelsius).orEmpty(),
            dayRain = row.dayRainPercent?.let { "$it%" }.orEmpty(),
            peak = row.dayPeakLabel.orEmpty(),
            nightRain = row.nightRainPercent?.let { "$it%" }.orEmpty(),
            amount = row.amountMm?.takeIf { it > 0f }?.let { DailyRainLabels.formatPrecipAmount(it) }.orEmpty(),
            cloud = row.noonCloudPercent?.let { "$it%" }.orEmpty(),
            age = age?.let { formatAge(it) + if (row.noLongerSent) AGE_STAR else "" }.orEmpty(),
            ageIsStale = age != null && age > STALE_AGE_MS,
            ageNoLongerSent = age != null && row.noLongerSent,
            lowWhole = TempUtils.formatDayTemp(row.low, useCelsius, wholeDegrees = true).orEmpty(),
            headerRain = row.headerRainPercent?.let { "$it%" }.orEmpty(),
            peakIsDry = row.dayRainPercent == 0,
            fog = row.denseFogLabel.orEmpty(),
            nightAmount = row.nightAmountMm?.takeIf { it > 0f }?.let { DailyRainLabels.formatPrecipAmount(it) }.orEmpty(),
            dewSpread = row.currentDewSpreadF?.let { formatDewSpread(it, useCelsius) }.orEmpty(),
            dewSpreadColorArgb = dewSpreadColorArgb(row),
        )
    }

    /** Formats a non-negative `T − Td` spread in display units: 1 decimal below 10°, whole degrees at 10°+. */
    fun formatDewSpread(spreadF: Float, useCelsius: Boolean): String {
        val display = TempUtils.displayDelta(spreadF.coerceAtLeast(0f), useCelsius).toFloat()
        return if (display < 9.95f) {
            String.format(Locale.getDefault(), "%.1f°", display)
        } else {
            String.format(Locale.getDefault(), "%.0f°", display)
        }
    }

    /** Accent color for the `T−Td` cell: icy blue on frost risk, cyan-teal when saturated (`<= 1.0 °C`), else null (default text color). */
    fun dewSpreadColorArgb(row: Row): Int? {
        val spread = row.currentDewSpreadF ?: return null
        val temp = row.currentTempF
        val dew = temp?.minus(spread)
        return when {
            temp != null && dew != null && DewPointMath.isFrostRisk(temp, dew) -> DewPointSeries.FROST_HALO_ARGB
            spread <= DewPointMath.SATURATION_SPREAD_F + 0.02f -> DewPointSeries.LINE_ARGB
            else -> null
        }
    }

    /** Marks an Age the source can no longer advance ([Row.noLongerSent]); the legend's last line explains it. */
    const val AGE_STAR = "*"

    /**
     * One fetch writes today's and tomorrow's rows within moments; a tomorrow confirmed more than this
     * after today means a later fetch left today out.
     */
    private const val NO_LONGER_SENT_SLACK_MS = 60_000L

    /** Both platforms: the legend adds the star's note only while some Age carries the star. */
    fun showStarNote(cells: List<Cells>): Boolean = cells.any { it.ageNoLongerSent }

    /** Index of the Amount column in the shared column order ([SortColumn]). */
    val AMOUNT_COLUMN = SortColumn.AMOUNT.ordinal

    /** Index of the Night Amount column in the shared column order ([SortColumn]). */
    val NIGHT_AMOUNT_COLUMN = SortColumn.NIGHT_AMOUNT.ordinal

    /** Index of the Now column (header rain %) in the shared column order ([SortColumn]). */
    val HEADER_RAIN_COLUMN = SortColumn.HEADER_RAIN.ordinal

    /** Index of the conditional Fog column in the shared column order ([SortColumn]). */
    val FOG_COLUMN = SortColumn.FOG.ordinal

    /** Index of the Today-only `T−Td` column in the shared column order ([SortColumn]). */
    val DEW_SPREAD_COLUMN = SortColumn.DEW_SPREAD.ordinal

    /** Index of the Low column in the shared column order ([SortColumn]). */
    private val LOW_COLUMN = SortColumn.LOW.ordinal

    /** Smallest space (dp) between two columns' text before the table steps down ([layout]). */
    const val MIN_COLUMN_GAP_DP = 5f

    /** Shared text sizes (sp) for both Android and desktop rendering of the "All sources" table. */
    const val TABLE_FONT_SP = 14f
    const val LEGEND_FONT_SP = 13f

    /**
     * "Plenty of width" for the optional Now column (user, 2026-11-20): it shows only when every gap
     * stays at least this wide with it (Claude proposal: twice [MIN_COLUMN_GAP_DP]).
     */
    const val HEADER_RAIN_MIN_GAP_DP = 10f

    /** How the table fits its width, tried in this order ([layout]; plans/261117-all-sources-content-sized-columns.md). */
    enum class FitStep(val showAmount: Boolean, val wholeLows: Boolean) {
        ALL(true, false),
        WHOLE_LOWS(true, true),
        NO_AMOUNT(false, false),
        NO_AMOUNT_WHOLE_LOWS(false, true),
    }

    /**
     * The table's columns, both platforms: [columns] are the shown column indices (shared order) and
     * [widths] their widths in the caller's unit, summing to the table width. [showHeaderRain] = the
     * optional Now column is shown (only on top of the widest [step]).
     */
    data class Layout(
        val step: FitStep,
        val columns: List<Int>,
        val widths: List<Float>,
        val showHeaderRain: Boolean = false,
        /** Each shown column's text width (widest header or cell); [widths] adds the gap left of it. */
        val contentWidths: List<Float> = emptyList(),
        /** True when the conditional dense-fog column is shown. */
        val showFog: Boolean = false,
        /** True when the conditional nighttime rain amount column is shown. */
        val showNightAmount: Boolean = false,
        /** True when the Today-only `T−Td` dew-point spread column is shown. */
        val showDewSpread: Boolean = false,
    ) {
        val showAmount: Boolean get() = step.showAmount

        /**
         * The positions in [columns] under the "Rain" group label (first..last shown rain column);
         * null when none is shown.
         */
        fun rainGroupSpan(): IntRange? {
            val shown = columns.indices.filter { SortColumn.entries[columns[it]].isRain }
            return if (shown.isEmpty()) null else shown.first()..shown.last()
        }

        /**
         * The "Rain" label's left edge and width, in [widths]' unit; null when no rain column is shown.
         * It starts where the first rain column's text starts, not at its gap, so the line keeps clear
         * of Low's text (user, 2026-11-20: "Rain header too close to temperature low"), and ends at the
         * last rain column's right edge (its text is end-aligned).
         */
        fun rainGroupBounds(): Pair<Float, Float>? {
            val span = rainGroupSpan() ?: return null
            val gap = contentWidths.getOrNull(span.first)?.let { (widths[span.first] - it).coerceAtLeast(0f) } ?: 0f
            val start = widths.take(span.first).sum() + gap
            return start to widths.subList(span.first, span.last + 1).sum() - gap
        }

        /** [cells]' text for the shown columns, Low rounded to whole degrees under [FitStep.wholeLows]. */
        fun values(cells: Cells): List<String> {
            val all = cells.values().toMutableList()
            if (step.wholeLows) all[LOW_COLUMN] = cells.lowWhole.ifEmpty { "—" }
            return columns.map { all[it] }
        }

        /** The header texts for the shown columns. */
        fun headers(all: List<String>): List<String> = columns.map { all[it] }
    }

    /**
     * Sizes the columns to their text, both platforms: each shown column is as wide as its widest
     * header or cell, and the spare width is shared evenly as the gap left of each end-aligned column
     * (Source, start-aligned, gets none). Steps through [FitStep] until every gap is at least [minGap];
     * Amount is never shown when no row has one. When nothing fits, the last step's columns shrink in
     * proportion (cells clip on one line). [measure] is the platform's width of a text at 12sp, in the
     * same unit as [tableWidth] and [minGap]; [headers] are the header texts in column order.
     *
     * The Now column (header rain %) is tried first, on top of the widest step, and kept only when
     * every gap stays at least [HEADER_RAIN_MIN_GAP_DP] (scaled from [minGap]); it goes before Low
     * loses its decimals or Amount drops. Never offered when no row has a value (any day but today).
     * Desktop re-runs this on every width change, so the column comes and goes with the window.
     */
    private data class LayoutAttempt(
        val step: FitStep,
        val withNow: Boolean,
        val withNightAmount: Boolean,
        val withFog: Boolean,
        val withDewSpread: Boolean,
        val needGap: Float,
    )

    fun layout(
        tableWidth: Float,
        minGap: Float,
        headers: List<String>,
        cells: List<Cells>,
        measure: (text: String, bold: Boolean) -> Float,
    ): Layout {
        val anyAmount = cells.any { it.amount.isNotEmpty() }
        val anyNightAmount = cells.any { it.nightAmount.isNotEmpty() }
        val anyHeaderRain = cells.any { it.headerRain.isNotEmpty() }
        val anyFog = cells.any { it.fog.isNotEmpty() }
        val anyDewSpread = cells.any { it.dewSpread.isNotEmpty() }
        val steps = FitStep.entries.filter { anyAmount || !it.showAmount }
        val plentyGap = minGap * HEADER_RAIN_MIN_GAP_DP / MIN_COLUMN_GAP_DP
        // (step, with Now, with Night Total, with Fog, with T−Td, gap it needs):
        // - T−Td is lowest priority (drops first, before Now), tried on top of the widest step at plentyGap.
        // - Now only on top of the widest available step, at the wider plentyGap (drops before Low loses decimals or Amount drops).
        // - Night Total whenever any row has > 0 night rain, trying decimal then whole-degree lows
        //   before dropping Night Total and stepping through Day Total / lows.
        // - Fog shows whenever any source has dense fog, dropping only if even the narrowest step cannot fit it.
        val attempts = buildList {
            if (anyHeaderRain && anyDewSpread) {
                add(LayoutAttempt(steps.first(), withNow = true, withNightAmount = anyNightAmount, withFog = anyFog, withDewSpread = true, needGap = plentyGap))
            }
            if (anyHeaderRain) {
                add(LayoutAttempt(steps.first(), withNow = true, withNightAmount = anyNightAmount, withFog = anyFog, withDewSpread = false, needGap = plentyGap))
            }
            if (anyDewSpread) {
                add(LayoutAttempt(steps.first(), withNow = false, withNightAmount = anyNightAmount, withFog = anyFog, withDewSpread = true, needGap = plentyGap))
            }
            if (anyNightAmount) {
                steps.take(2).forEach {
                    add(LayoutAttempt(it, withNow = false, withNightAmount = true, withFog = anyFog, withDewSpread = false, needGap = minGap))
                }
            }
            steps.forEach {
                add(LayoutAttempt(it, withNow = false, withNightAmount = false, withFog = anyFog, withDewSpread = false, needGap = minGap))
            }
            if (anyFog) {
                add(LayoutAttempt(steps.last(), withNow = false, withNightAmount = false, withFog = false, withDewSpread = false, needGap = minGap))
            }
        }
        for ((n, attempt) in attempts.withIndex()) {
            val (step, withNow, withNightAmount, withFog, withDewSpread, needGap) = attempt
            val columns = SortColumn.entries.indices.filter {
                (step.showAmount || it != AMOUNT_COLUMN) &&
                    (withNightAmount || it != NIGHT_AMOUNT_COLUMN) &&
                    (withNow || it != HEADER_RAIN_COLUMN) &&
                    (withFog || it != FOG_COLUMN) &&
                    (withDewSpread || it != DEW_SPREAD_COLUMN)
            }
            val draft = Layout(step, columns, emptyList(), withNow, showFog = withFog, showNightAmount = withNightAmount, showDewSpread = withDewSpread)
            val rows = cells.map { draft.values(it) }
            // Rows measured bold (the viewed source's row is), so switching source never re-lays out.
            val content = columns.indices.map { i ->
                maxOf(measure(headers[columns[i]], false), rows.maxOfOrNull { measure(it[i], true) } ?: 0f)
            }
            val gaps = columns.size - 1
            val slack = tableWidth - content.sum()
            val fits = slack >= needGap * gaps
            if (!fits && n < attempts.lastIndex) continue
            val widths = if (slack >= 0f) {
                content.mapIndexed { i, w -> if (i == 0) w else w + slack / gaps }
            } else {
                content.map { it * tableWidth / content.sum() }
            }
            Log.v(TAG) {
                "DAY_SOURCE_LAYOUT width=${"%.0f".format(Locale.US, tableWidth)} step=$step now=$withNow nightAmt=$withNightAmount fog=$withFog dew=$withDewSpread fits=$fits " +
                    "gap=${"%.1f".format(Locale.US, slack / gaps)} " +
                    "content=${content.joinToString(",") { "%.0f".format(Locale.US, it) }}"
            }
            return Layout(step, columns, widths, withNow, content, showFog = withFog, showNightAmount = withNightAmount, showDewSpread = withDewSpread)
        }
        error("no FitStep") // FitStep.entries always leaves the no-Amount steps.
    }

    /**
     * The legend under the table, both platforms: the columns whose header alone is ambiguous, in
     * column order. Day Amount and Night Amount appear only while their respective columns are shown.
     * Source, High and Low need no note. The wording is per platform (desktop `LEGEND_TEXT`, Android
     * `source_compare_legend_*`) and says exactly what each cell holds: Day/Night are the windowed
     * hourly max ([DailyRainLabels]), Total beside Day is the 8am–8pm hourly sum, Total beside Night
     * is the preceding-night 8pm–8am hourly sum, Now is the header's rain % over its lookahead, and
     * Fog is the dense morning fog and lift hour (each optional column shown only when visible).
     */
    fun legendColumns(
        showAmount: Boolean,
        showHeaderRain: Boolean = false,
        showFog: Boolean = false,
        showNightAmount: Boolean = false,
        showDewSpread: Boolean = false,
    ): List<SortColumn> =
        LEGEND_COLUMNS.filter {
            (showAmount || it != SortColumn.AMOUNT) &&
                (showNightAmount || it != SortColumn.NIGHT_AMOUNT) &&
                (showHeaderRain || it != SortColumn.HEADER_RAIN) &&
                (showFog || it != SortColumn.FOG) &&
                (showDewSpread || it != SortColumn.DEW_SPREAD)
        }

    private val LEGEND_COLUMNS = listOf(
        SortColumn.HEADER_RAIN, SortColumn.DAY_RAIN, SortColumn.AMOUNT, SortColumn.PEAK,
        SortColumn.NIGHT_RAIN, SortColumn.NIGHT_AMOUNT, SortColumn.CLOUD, SortColumn.FOG,
        SortColumn.DEW_SPREAD, SortColumn.AGE,
    )

    /** Signed bias in display units: "+2.1°", "−1.2°" (true minus), "0.0°". */
    fun formatBias(biasF: Double, useCelsius: Boolean): String {
        val v = TempUtils.displayDelta(biasF, useCelsius)
        val text = String.format(Locale.getDefault(), "%.1f°", kotlin.math.abs(v))
        return when {
            text.startsWith("0.0") || text.startsWith("0,0") -> text
            v > 0 -> "+$text"
            else -> "−$text"
        }
    }

    /** Compact age: "12m" under an hour, "3h" under a day, then "1d". */
    fun formatAge(ageMs: Long): String {
        val ms = ageMs.coerceAtLeast(0L)
        return when {
            ms < HOUR_MS -> "${ms / MINUTE_MS}m"
            ms < MS_IN_A_DAY -> "${ms / HOUR_MS}h"
            else -> "${ms / MS_IN_A_DAY}d"
        }
    }
}
