package com.weatherwidget.shared.graph

import com.weatherwidget.data.local.LocationMatch
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.HourlyForecastStitcher
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.util.DailyHourlySummaries
import com.weatherwidget.shared.util.DailyRainLabels
import com.weatherwidget.shared.util.Log
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs

/**
 * Multi-day "Upcoming rainfall" forecast summary for Forecast Comparison (both Android and desktop;
 * `plans/261225-upcoming-rainfall-card-forecast-comparison.md`).
 *
 * Answers "which upcoming day gets the most rain across all enabled sources?" without forcing the
 * user to step day-by-day through single-day tables:
 * - Scans `today .. today + HORIZON_DAYS` across enabled non-gap sources.
 * - For each `(source, date)`, prefers the sum of stitched hourly `precipAmountMm` over the app's
 *   unified 24-hour rain window `[(date − 1) 8pm, date 8pm)` (`DailyRainLabels.nightWindowMs` +
 *   `DailyRainLabels.dayWindowMs`) when covered (`DailyHourlySummaries.windowCovered`), so each
 *   day matches `"All sources"` (`Night Total + Day Total`) and the daily widget, fixes today's
 *   elapsed rain, and aligns Google/Tomorrow.io's shifted daily windows; falls back to the newest
 *   non-climate daily `forecasts.precipAmountMm` past hourly reach.
 * - Keeps dry (`0.0`) forecasts in each day's denominator so a single wet outlier far out shows a
 *   `0` median and its `0–max` spread rather than looking like consensus.
 * - Omits completely dry days (`max < MEASURABLE_MM`), returning an empty list on dry weeks so the
 *   card hides cleanly.
 */
object UpcomingRainfall {
    private const val TAG = "UpcomingRainfall"
    private const val MS_IN_A_DAY = 86_400_000L

    /** Upcoming window: today through `today + HORIZON_DAYS` inclusive (11 calendar days). */
    const val HORIZON_DAYS = 10

    /** 0.01 in in mm: floor for a measurable rain day and for tie-sharing the wettest-day star. */
    const val MEASURABLE_MM = 0.254f

    /** Which window each row sums, selectable in the card header and remembered across opens. */
    enum class Period(val storedValue: String) {
        /** Daytime `8am–8pm` (`DailyRainLabels.dayWindowMs`), stitched hourly only. */
        DAY("DAY"),

        /** Preceding night `(date − 1) 8pm–date 8am` (`DailyRainLabels.nightWindowMs`), stitched hourly only. */
        NIGHT("NIGHT"),

        /** Full 24-hour window `(date − 1) 8pm–date 8pm` (stitched hourly, daily fallback past hourly reach). */
        ALL("ALL"),
        ;

        fun encode(): String = storedValue

        companion object {
            val DEFAULT: Period = ALL

            fun decode(text: String?): Period =
                entries.firstOrNull { it.storedValue.equals(text, ignoreCase = true) } ?: DEFAULT
        }
    }

    /** Sparse breadcrumb when the user switches the Day / Night / All selector, both platforms. */
    fun logPeriodChange(period: Period) {
        Log.d(TAG, "UPCOMING_RAINFALL_PERIOD period=${period.storedValue}")
    }

    /** All three period summaries computed from one load so toggling the selector is instantaneous. */
    data class SummaryByPeriod(
        val all: List<DaySummary>,
        val day: List<DaySummary>,
        val night: List<DaySummary>,
    ) {
        fun forPeriod(period: Period): List<DaySummary> = when (period) {
            Period.ALL -> all
            Period.DAY -> day
            Period.NIGHT -> night
        }

        /** True only when every period is dry (the whole card auto-hides). */
        val isEmpty: Boolean get() = all.isEmpty() && day.isEmpty() && night.isEmpty()

        companion object {
            val EMPTY = SummaryByPeriod(emptyList(), emptyList(), emptyList())
        }
    }

    /** One stored daily forecast row with its storage-key site coordinates. */
    data class StoredDaily(
        val sourceId: String,
        val date: LocalDate,
        val precipAmountMm: Float?,
        val isClimateNormal: Boolean,
        val lastConfirmedAt: Long,
        val fetchedAt: Long,
        val lat: Double,
        val lon: Double,
    )

    /** Aggregated multi-source forecast rainfall for one upcoming calendar day. */
    data class DaySummary(
        val date: LocalDate,
        val medianMm: Float,
        val minMm: Float,
        val maxMm: Float,
        val coveringSources: Int,
        val totalEnabledSources: Int,
        val wetSources: Int,
        val isWettest: Boolean,
        /** `medianMm / peakScaleMm` in `0..1` for the shared bar column. */
        val barFraction: Float,
        /** `minMm / peakScaleMm` in `0..1` for the min–max range track. */
        val minBarFraction: Float,
        /** `maxMm / peakScaleMm` in `0..1` for the min–max range track. */
        val maxBarFraction: Float,
    )

    interface Host {
        suspend fun visibleSources(): List<WeatherSource>
        suspend fun dailyForecasts(
            fromDateEpoch: Long,
            toDateEpoch: Long,
            lat: Double,
            lon: Double,
            sourceIds: List<String>,
        ): List<StoredDaily>

        /**
         * All stored hourly snapshots overlapping `[startMs, endMs)` for [sourceIds] in the
         * [LocationMatch] box. The shared runner selects the nearest site and stitches per source.
         */
        suspend fun hourly(
            startMs: Long,
            endMs: Long,
            lat: Double,
            lon: Double,
            sourceIds: List<String>,
        ): List<HourlyForecast>
    }

    suspend fun loadAll(
        host: Host,
        lat: Double,
        lon: Double,
        today: LocalDate = LocalDate.now(),
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): SummaryByPeriod {
        val sources = host.visibleSources().filter { it != WeatherSource.GENERIC_GAP }.distinct()
        if (sources.isEmpty()) return SummaryByPeriod.EMPTY
        val endDate = today.plusDays(HORIZON_DAYS.toLong())
        val fromEpoch = today.toEpochDay() * MS_IN_A_DAY
        val toEpoch = endDate.toEpochDay() * MS_IN_A_DAY
        val startMs = DailyRainLabels.nightWindowMs(today, zone).first
        val endMs = DailyRainLabels.dayWindowMs(endDate, zone).second
        val sourceIds = sources.map { it.id }

        val daily = host.dailyForecasts(fromEpoch, toEpoch, lat, lon, sourceIds)
        val hourly = host.hourly(startMs, endMs, lat, lon, sourceIds)
        val result = summarizeAll(sources, daily, hourly, lat, lon, today, nowMs, zone)
        Log.v(TAG) {
            "UPCOMING_RAINFALL all=${result.all.size} day=${result.day.size} night=${result.night.size} " +
                "wettestAll=${result.all.filter { it.isWettest }.map { it.date }} " +
                "sources=${sources.size} dailyRows=${daily.size} hourlyRows=${hourly.size}"
        }
        return result
    }

    suspend fun load(
        host: Host,
        lat: Double,
        lon: Double,
        today: LocalDate = LocalDate.now(),
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
        period: Period = Period.ALL,
    ): List<DaySummary> = loadAll(host, lat, lon, today, nowMs, zone).forPeriod(period)

    /** Pure aggregation over pre-loaded rows for a single [period] (defaults to [Period.ALL]). */
    fun summarize(
        sources: List<WeatherSource>,
        daily: List<StoredDaily>,
        hourly: List<HourlyForecast>,
        lat: Double,
        lon: Double,
        today: LocalDate,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        period: Period = Period.ALL,
    ): List<DaySummary> = summarizeAll(sources, daily, hourly, lat, lon, today, nowMs, zone).forPeriod(period)

    /** Pure aggregation over pre-loaded rows computing [Period.ALL], [Period.DAY], and [Period.NIGHT] in one pass. */
    fun summarizeAll(
        sources: List<WeatherSource>,
        daily: List<StoredDaily>,
        hourly: List<HourlyForecast>,
        lat: Double,
        lon: Double,
        today: LocalDate,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): SummaryByPeriod {
        val enabled = sources.filter { it != WeatherSource.GENERIC_GAP }.distinct()
        if (enabled.isEmpty()) return SummaryByPeriod.EMPTY
        val dates = (0..HORIZON_DAYS).map { today.plusDays(it.toLong()) }
        val dateSet = dates.toSet()

        val dailyBySource = daily.groupBy { it.sourceId }
        val hourlyBySource = hourly.groupBy { it.source }

        val allByDate = linkedMapOf<LocalDate, MutableList<Float>>()
        val dayByDate = linkedMapOf<LocalDate, MutableList<Float>>()
        val nightByDate = linkedMapOf<LocalDate, MutableList<Float>>()
        dates.forEach {
            allByDate[it] = mutableListOf()
            dayByDate[it] = mutableListOf()
            nightByDate[it] = mutableListOf()
        }

        for (source in enabled) {
            val srcDaily = dailyBySource[source.id].orEmpty()
            val nearestDaily = if (srcDaily.isEmpty()) {
                emptyList()
            } else {
                LocationMatch.selectNearestSite(srcDaily, lat, lon, { it.lat }, { it.lon })
            }
            val latestDailyByDate = nearestDaily
                .asSequence()
                .filter { !it.isClimateNormal && it.date in dateSet }
                .groupBy { it.date }
                .mapValues { (_, rows) ->
                    rows.maxWithOrNull(compareBy<StoredDaily> { it.lastConfirmedAt }.thenBy { it.fetchedAt })
                }

            val srcHourlyRaw = hourlyBySource[source.id].orEmpty()
            val nearestHourly = selectNearestHourly(srcHourlyRaw, lat, lon)
            // historicalLeadMs = 0L so today's elapsed rain hours keep their pre-hour forecast.
            val stitchedHourly = if (nearestHourly.isEmpty()) {
                emptyList()
            } else {
                HourlyForecastStitcher.stitch(
                    rows = nearestHourly,
                    centerLat = lat,
                    centerLon = lon,
                    nowMs = nowMs,
                    zone = zone,
                    historicalLeadMs = 0L,
                )
            }
            val hourlyWithPrecip = stitchedHourly.filter {
                val mm = it.precipAmountMm
                mm != null && mm.isFinite()
            }

            for (date in dates) {
                val dailyRow = latestDailyByDate[date]
                resolveDayTotalMm(date, hourlyWithPrecip, dailyRow, zone, Period.ALL)
                    ?.let { allByDate.getValue(date).add(it) }
                resolveDayTotalMm(date, hourlyWithPrecip, dailyRow, zone, Period.DAY)
                    ?.let { dayByDate.getValue(date).add(it) }
                resolveDayTotalMm(date, hourlyWithPrecip, dailyRow, zone, Period.NIGHT)
                    ?.let { nightByDate.getValue(date).add(it) }
            }
        }

        return SummaryByPeriod(
            all = aggregateDays(dates, allByDate, enabled.size),
            day = aggregateDays(dates, dayByDate, enabled.size),
            night = aggregateDays(dates, nightByDate, enabled.size),
        )
    }

    private fun aggregateDays(
        dates: List<LocalDate>,
        amountsByDate: Map<LocalDate, List<Float>>,
        totalEnabledSources: Int,
    ): List<DaySummary> {
        data class RawDay(
            val date: LocalDate,
            val medianMm: Float,
            val minMm: Float,
            val maxMm: Float,
            val coveringSources: Int,
            val wetSources: Int,
        )

        val kept = dates.mapNotNull { date ->
            val values = amountsByDate.getValue(date)
            if (values.isEmpty()) return@mapNotNull null
            val sorted = values.sorted()
            val maxMm = sorted.last()
            if (maxMm < MEASURABLE_MM) return@mapNotNull null
            val minMm = sorted.first()
            val mid = sorted.size / 2
            val medianMm = if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2f
            val wetSources = sorted.count { it >= MEASURABLE_MM }
            RawDay(
                date = date,
                medianMm = medianMm,
                minMm = minMm,
                maxMm = maxMm,
                coveringSources = sorted.size,
                wetSources = wetSources,
            )
        }
        if (kept.isEmpty()) return emptyList()

        val peakMedian = kept.maxOf { it.medianMm }
        val peakMax = kept.maxOf { it.maxMm }
        val rankByMedian = peakMedian >= MEASURABLE_MM
        val peakScaleMm = maxOf(peakMax, MEASURABLE_MM)

        return kept.map { day ->
            val isWettest = if (rankByMedian) {
                abs(peakMedian - day.medianMm) <= MEASURABLE_MM
            } else {
                abs(peakMax - day.maxMm) <= MEASURABLE_MM
            }
            DaySummary(
                date = day.date,
                medianMm = day.medianMm,
                minMm = day.minMm,
                maxMm = day.maxMm,
                coveringSources = day.coveringSources,
                totalEnabledSources = totalEnabledSources,
                wetSources = day.wetSources,
                isWettest = isWettest,
                barFraction = (day.medianMm / peakScaleMm).coerceIn(0f, 1f),
                minBarFraction = (day.minMm / peakScaleMm).coerceIn(0f, 1f),
                maxBarFraction = (day.maxMm / peakScaleMm).coerceIn(0f, 1f),
            )
        }
    }

    private fun resolveDayTotalMm(
        date: LocalDate,
        hourlyWithPrecip: List<HourlyForecast>,
        dailyRow: StoredDaily?,
        zone: ZoneId,
        period: Period,
    ): Float? {
        val (startMs, endMs) = when (period) {
            Period.ALL -> DailyRainLabels.nightWindowMs(date, zone).first to DailyRainLabels.dayWindowMs(date, zone).second
            Period.DAY -> DailyRainLabels.dayWindowMs(date, zone)
            Period.NIGHT -> DailyRainLabels.nightWindowMs(date, zone)
        }
        if (hourlyWithPrecip.isNotEmpty() && DailyHourlySummaries.windowCovered(hourlyWithPrecip, startMs, endMs)) {
            var sum = 0.0
            for (h in hourlyWithPrecip) {
                if (h.dateTime in startMs until endMs) {
                    val mm = h.precipAmountMm
                    if (mm != null && mm.isFinite() && mm > 0f) sum += mm
                }
            }
            return sum.toFloat()
        }
        // Only the full 24h ALL window may fall back to daily forecasts.precipAmountMm beyond
        // hourly reach; DAY (8am-8pm) and NIGHT (prev 8pm-8am) must never mix in 24h totals.
        if (period != Period.ALL) return null
        return dailyRow?.precipAmountMm?.takeIf { it.isFinite() }?.coerceAtLeast(0f)
    }

    private fun selectNearestHourly(rows: List<HourlyForecast>, lat: Double, lon: Double): List<HourlyForecast> {
        if (rows.isEmpty()) return emptyList()
        val located = rows.filter { it.locationLat != null && it.locationLon != null }
        if (located.isEmpty()) return rows
        return LocationMatch.selectNearestSite(located, lat, lon, { it.locationLat!! }, { it.locationLon!! })
    }
}
