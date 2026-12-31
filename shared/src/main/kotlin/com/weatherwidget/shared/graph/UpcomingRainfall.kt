package com.weatherwidget.shared.graph

import com.weatherwidget.data.local.LocationMatch
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.HourlyForecastStitcher
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.util.DailyHourlySummaries
import com.weatherwidget.shared.util.DailyRainLabels
import com.weatherwidget.shared.util.Log
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs

/**
 * Multi-day "Upcoming rainfall" forecast summary for Forecast Comparison (both Android and desktop;
 * `plans/261225-upcoming-rainfall-card-forecast-comparison.md`,
 * `plans/261230-upcoming-rainfall-day-night-all-columns.md`).
 *
 * Answers "which upcoming day/night gets the most rain across all enabled sources?" in one view
 * with side-by-side **Day**, **Night**, and **All** median columns:
 * - Scans `firstDate .. today + HORIZON_DAYS` across enabled non-gap sources, where `firstDate` is
 *   `today` before `today 8pm` local and `today + 1` once `now >= today 8pm` (when `today`'s
 *   `prev 8pm–8pm` window is wholly in the past; at midnight `today` advances and reintroduces the
 *   new Today row).
 * - For each `(source, date)`:
 *   - **`All`** (`prev 8pm–8pm`): prefers the sum of stitched hourly `precipAmountMm` over
 *     `[(date − 1) 8pm, date 8pm)` (`DailyRainLabels.nightWindowMs` + `DailyRainLabels.dayWindowMs`)
 *     when covered (`DailyHourlySummaries.windowCovered`), falling back to the newest non-climate
 *     daily `forecasts.precipAmountMm` past hourly reach.
 *   - **`Day`** (`8am–8pm`) and **`Night`** (`prev 8pm–8am`): stitched hourly only (`dayWindowMs` /
 *     `nightWindowMs`, never falling back to 24h daily rows). Hourly-covered dry windows report
 *     `0f` (formats as `0`); uncovered days past hourly reach report `null` (formats as `—`).
 * - Keeps dry (`0.0`) forecasts in each day's denominator so a single wet outlier far out shows a
 *   `0` median and its `0–max` spread rather than looking like consensus.
 * - Omits completely dry days (`max < MEASURABLE_MM` across all three windows), returning an empty
 *   list on dry weeks so the card hides cleanly.
 */
object UpcomingRainfall {
    private const val TAG = "UpcomingRainfall"
    private const val MS_IN_A_DAY = 86_400_000L

    /** Upcoming window: today through `today + HORIZON_DAYS` inclusive (11 calendar days). */
    const val HORIZON_DAYS = 10

    /** 0.01 in in mm: floor for a measurable rain day and for tie-sharing wettest highlights. */
    const val MEASURABLE_MM = 0.254f

    private enum class Window {
        DAY,
        NIGHT,
        ALL,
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

    /** Aggregated multi-source forecast rainfall for one upcoming calendar day across Day, Night, and All windows. */
    data class DaySummary(
        val date: LocalDate,
        /** Full 24h (`prev 8pm–8pm`) median in mm (`0f` when [hasAllCoverage] is false). */
        val medianMm: Float,
        /** Full 24h min in mm across covering sources (`0f` when [hasAllCoverage] is false). */
        val minMm: Float,
        /** Full 24h max in mm across covering sources (`0f` when [hasAllCoverage] is false). */
        val maxMm: Float,
        /** Daytime (`8am–8pm`, hourly only) median in mm; null when no source covers the day hourly window. */
        val dayMedianMm: Float? = null,
        /** Preceding night (`prev 8pm–8am`, hourly only) median in mm; null when no source covers the night hourly window. */
        val nightMedianMm: Float? = null,
        val coveringSources: Int,
        val totalEnabledSources: Int,
        val wetSources: Int,
        /** Wettest overall by `All` median (within `MEASURABLE_MM`, or max if all medians are 0). */
        val isWettest: Boolean,
        /** Wettest daytime (`8am–8pm`) by median across the upcoming list (within `MEASURABLE_MM`, requires measurable median). */
        val isWettestDay: Boolean = false,
        /** Wettest preceding night (`prev 8pm–8am`) by median across the upcoming list (within `MEASURABLE_MM`, requires measurable median). */
        val isWettestNight: Boolean = false,
        /** `medianMm / peakScaleMm` in `0..1` for the shared bar column (based on `All`). */
        val barFraction: Float,
        /** `minMm / peakScaleMm` in `0..1` for the min–max range track (based on `All`). */
        val minBarFraction: Float,
        /** `maxMm / peakScaleMm` in `0..1` for the min–max range track (based on `All`). */
        val maxBarFraction: Float,
        /** False only when a day had hourly coverage in Day or Night alone without 24h All coverage. */
        val hasAllCoverage: Boolean = true,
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

    /**
     * First calendar day included in "Upcoming rainfall": `today` while its `prev 8pm–8pm` window
     * is still open (`now < today 20:00` local), else `today + 1` from `20:00` until midnight (when
     * `today` advances and reintroduces the new Today row).
     */
    internal fun firstDate(today: LocalDate, nowMs: Long, zone: ZoneId): LocalDate =
        if (nowMs >= DailyRainLabels.dayWindowMs(today, zone).second) today.plusDays(1) else today

    suspend fun load(
        host: Host,
        lat: Double,
        lon: Double,
        today: LocalDate = LocalDate.now(),
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<DaySummary> {
        val sources = host.visibleSources().filter { it != WeatherSource.GENERIC_GAP }.distinct()
        if (sources.isEmpty()) return emptyList()
        val startDate = firstDate(today, nowMs, zone)
        val endDate = today.plusDays(HORIZON_DAYS.toLong())
        val fromEpoch = startDate.toEpochDay() * MS_IN_A_DAY
        val toEpoch = endDate.toEpochDay() * MS_IN_A_DAY
        val startMs = DailyRainLabels.nightWindowMs(startDate, zone).first
        val endMs = DailyRainLabels.dayWindowMs(endDate, zone).second
        val sourceIds = sources.map { it.id }

        val daily = host.dailyForecasts(fromEpoch, toEpoch, lat, lon, sourceIds)
        val hourly = host.hourly(startMs, endMs, lat, lon, sourceIds)
        val result = summarize(sources, daily, hourly, lat, lon, today, nowMs, zone)
        Log.v(TAG) {
            "UPCOMING_RAINFALL days=${result.size} " +
                "wettestAll=${result.filter { it.isWettest }.map { it.date }} " +
                "wettestDay=${result.filter { it.isWettestDay }.map { it.date }} " +
                "wettestNight=${result.filter { it.isWettestNight }.map { it.date }} " +
                "sources=${sources.size} dailyRows=${daily.size} hourlyRows=${hourly.size}"
        }
        return result
    }

    /** Pure aggregation over pre-loaded rows computing Day, Night, and All medians in one pass. */
    fun summarize(
        sources: List<WeatherSource>,
        daily: List<StoredDaily>,
        hourly: List<HourlyForecast>,
        lat: Double,
        lon: Double,
        today: LocalDate,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<DaySummary> {
        val enabled = sources.filter { it != WeatherSource.GENERIC_GAP }.distinct()
        if (enabled.isEmpty()) return emptyList()
        val startDate = firstDate(today, nowMs, zone)
        val endDate = today.plusDays(HORIZON_DAYS.toLong())
        val dates = generateSequence(startDate) { it.plusDays(1) }
            .takeWhile { !it.isAfter(endDate) }
            .toList()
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
                resolveWindowTotalMm(date, hourlyWithPrecip, dailyRow, zone, Window.ALL)
                    ?.let { allByDate.getValue(date).add(it) }
                resolveWindowTotalMm(date, hourlyWithPrecip, dailyRow, zone, Window.DAY)
                    ?.let { dayByDate.getValue(date).add(it) }
                resolveWindowTotalMm(date, hourlyWithPrecip, dailyRow, zone, Window.NIGHT)
                    ?.let { nightByDate.getValue(date).add(it) }
            }
        }

        return aggregateDays(dates, allByDate, dayByDate, nightByDate, enabled.size)
    }

    private fun aggregateDays(
        dates: List<LocalDate>,
        allByDate: Map<LocalDate, List<Float>>,
        dayByDate: Map<LocalDate, List<Float>>,
        nightByDate: Map<LocalDate, List<Float>>,
        totalEnabledSources: Int,
    ): List<DaySummary> {
        data class RawDay(
            val date: LocalDate,
            val hasAllCoverage: Boolean,
            val medianMm: Float,
            val minMm: Float,
            val maxMm: Float,
            val dayMedianMm: Float?,
            val nightMedianMm: Float?,
            val coveringSources: Int,
            val wetSources: Int,
        )

        val kept = dates.mapNotNull { date ->
            val allSorted = allByDate.getValue(date).sorted()
            val daySorted = dayByDate.getValue(date).sorted()
            val nightSorted = nightByDate.getValue(date).sorted()
            val maxAny = maxOf(
                allSorted.lastOrNull() ?: 0f,
                daySorted.lastOrNull() ?: 0f,
                nightSorted.lastOrNull() ?: 0f,
            )
            if (maxAny < MEASURABLE_MM) return@mapNotNull null

            val hasAll = allSorted.isNotEmpty()
            val allMedian = if (hasAll) median(allSorted) else 0f
            val allMin = if (hasAll) allSorted.first() else 0f
            val allMax = if (hasAll) allSorted.last() else 0f
            val dayMedian = if (daySorted.isNotEmpty()) median(daySorted) else null
            val nightMedian = if (nightSorted.isNotEmpty()) median(nightSorted) else null
            val covering = if (hasAll) allSorted.size else maxOf(daySorted.size, nightSorted.size)
            val wet = if (hasAll) {
                allSorted.count { it >= MEASURABLE_MM }
            } else {
                maxOf(
                    daySorted.count { it >= MEASURABLE_MM },
                    nightSorted.count { it >= MEASURABLE_MM },
                )
            }
            RawDay(
                date = date,
                hasAllCoverage = hasAll,
                medianMm = allMedian,
                minMm = allMin,
                maxMm = allMax,
                dayMedianMm = dayMedian,
                nightMedianMm = nightMedian,
                coveringSources = covering,
                wetSources = wet,
            )
        }
        if (kept.isEmpty()) return emptyList()

        val allCovered = kept.filter { it.hasAllCoverage }
        val peakMedian = allCovered.maxOfOrNull { it.medianMm } ?: 0f
        val peakMax = allCovered.maxOfOrNull { it.maxMm } ?: 0f
        val rankByMedian = peakMedian >= MEASURABLE_MM
        val peakScaleMm = maxOf(peakMax, MEASURABLE_MM)

        val peakDayMedian = kept.mapNotNull { it.dayMedianMm }.maxOrNull() ?: 0f
        val peakNightMedian = kept.mapNotNull { it.nightMedianMm }.maxOrNull() ?: 0f

        return kept.map { day ->
            val isWettest = day.hasAllCoverage && if (rankByMedian) {
                abs(peakMedian - day.medianMm) <= MEASURABLE_MM
            } else {
                abs(peakMax - day.maxMm) <= MEASURABLE_MM
            }
            val isWettestDay = peakDayMedian >= MEASURABLE_MM &&
                day.dayMedianMm != null &&
                abs(peakDayMedian - day.dayMedianMm) <= MEASURABLE_MM
            val isWettestNight = peakNightMedian >= MEASURABLE_MM &&
                day.nightMedianMm != null &&
                abs(peakNightMedian - day.nightMedianMm) <= MEASURABLE_MM

            DaySummary(
                date = day.date,
                medianMm = day.medianMm,
                minMm = day.minMm,
                maxMm = day.maxMm,
                dayMedianMm = day.dayMedianMm,
                nightMedianMm = day.nightMedianMm,
                coveringSources = day.coveringSources,
                totalEnabledSources = totalEnabledSources,
                wetSources = day.wetSources,
                isWettest = isWettest,
                isWettestDay = isWettestDay,
                isWettestNight = isWettestNight,
                barFraction = if (day.hasAllCoverage) (day.medianMm / peakScaleMm).coerceIn(0f, 1f) else 0f,
                minBarFraction = if (day.hasAllCoverage) (day.minMm / peakScaleMm).coerceIn(0f, 1f) else 0f,
                maxBarFraction = if (day.hasAllCoverage) (day.maxMm / peakScaleMm).coerceIn(0f, 1f) else 0f,
                hasAllCoverage = day.hasAllCoverage,
            )
        }
    }

    private fun median(sorted: List<Float>): Float {
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2f
    }

    private fun resolveWindowTotalMm(
        date: LocalDate,
        hourlyWithPrecip: List<HourlyForecast>,
        dailyRow: StoredDaily?,
        zone: ZoneId,
        window: Window,
    ): Float? {
        val (startMs, endMs) = when (window) {
            Window.ALL -> DailyRainLabels.nightWindowMs(date, zone).first to DailyRainLabels.dayWindowMs(date, zone).second
            Window.DAY -> DailyRainLabels.dayWindowMs(date, zone)
            Window.NIGHT -> DailyRainLabels.nightWindowMs(date, zone)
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
        if (window != Window.ALL) return null
        return dailyRow?.precipAmountMm?.takeIf { it.isFinite() }?.coerceAtLeast(0f)
    }

    private fun selectNearestHourly(rows: List<HourlyForecast>, lat: Double, lon: Double): List<HourlyForecast> {
        if (rows.isEmpty()) return emptyList()
        val located = rows.filter { it.locationLat != null && it.locationLon != null }
        if (located.isEmpty()) return rows
        return LocationMatch.selectNearestSite(located, lat, lon, { it.locationLat!! }, { it.locationLon!! })
    }
}
