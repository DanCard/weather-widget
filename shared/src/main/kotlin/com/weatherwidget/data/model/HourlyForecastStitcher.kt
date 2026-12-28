package com.weatherwidget.data.model

import com.weatherwidget.data.local.LocationMatch
import com.weatherwidget.shared.graph.DayNightHours
import com.weatherwidget.shared.graph.PriorDayCloudForecast
import com.weatherwidget.shared.util.DailyDayValueResolver
import com.weatherwidget.shared.util.TodayLowSettle
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/**
 * Reduces every fetch's rows in `hourly_forecasts` to one forecast per hour, shared by Android
 * (`GraphDataLoader`) and desktop (`DesktopWeatherDao.getHourlyWithHistory`).
 *
 * Rule across all metrics (temperature, cloud cover, and precipitation probability/amount):
 * [SettledForecastPick] — an hour keeps updating until it starts ([nowMs]); then it keeps the last
 * forecast made at or before `hour - leadMs` unless that is missing or older than [HindcastGuard],
 * when the earliest fetch after the cutoff stands in. Historical days (`date < today`) and today's
 * completed hours past their typical extreme settle times (`09:00` for `00:00–08:00`, `17:00` for
 * remaining completed hours) use `leadMs = 5 h` ([SettledForecastPick.HISTORICAL_LEAD_MS]); today's
 * active/cheat hours, current clock hour, and today's rain stay at `leadMs = 0`. Rows compete on
 * `fetchedAt` alone, and a null field borrows
 * from the same window, nearest first. Rain chance and amount keep any pre-hour forecast, however
 * old (a hindcast only when none exists), and record their fetch in `precipFetchedAt`.
 * `HistorySnapshotRetention` keeps every row this can read.
 *
 * Rows first collapse same-site fragments via [LocationMatch.sameSite]: float-keyed rows that
 * GPS jitter splits into ~10 cm-apart silos are merged, and genuinely-different neighbouring markers
 * (farther than the same-site tolerance) lose to any same-site row, so the result is deterministic and
 * identical across devices.
 *
 * An hour with *no* same-site row is the exception, and the only one: it may borrow from a fragment
 * within [NEARBY_FALLBACK_TOLERANCE_DEG] rather than render blank. Anything farther is dropped and the
 * hour is left empty. This paragraph previously said such markers were "dropped" outright, which the
 * code did not do -- the fallback was unbounded, and that gap is what put another town's forecast into
 * the render list on 2026-08-28.
 */
object HourlyForecastStitcher {

    /**
     * How far an hour may reach for a row when **no** same-site fragment covers it.
     *
     * [LocationMatch.SAME_SITE_TOLERANCE_DEG] (0.002 deg, ~200 m) answers "is this literally the same
     * spot?" and is the right question for merging jitter silos. It is the wrong question for an hour
     * with nothing at the centre at all: a fragment sitting just outside it is still the same weather,
     * and blanking the hour rather than using it is the regression commit 72e5a033 fixed ("blank lines
     * from GPS jitter"). That boundary is reachable in practice -- `HourlyForecastLoader`'s own comment
     * records a fragment at 0.0021832886 deg, i.e. excluded by a hair.
     *
     * But the fallback it added was unbounded (`ifEmpty { hourRows }`), so an hour the configured site
     * did not cover took a row from **any** site inside the caller's [LocationMatch.ROOM_WHERE] box --
     * +/-0.1 deg, about 7 miles. On 2026-08-28 that put a fragment 6 km away (0.068 deg of longitude)
     * into the render list, and because the borrowed row carries its own coordinates, a downstream
     * `firstOrNull()` adopted that site as the render location and centred the observation blend three
     * hours in the past. A guard sized for metres was firing for kilometres.
     *
     * 0.01 deg is ~1.1 km of latitude and ~0.9 km of longitude at 37N: comfortably past the jitter
     * boundary, comfortably short of a different place, and finer than every forecast grid the app
     * reads (NWS ~2.5 km, Open-Meteo 1-11 km), so a borrowed row is drawn from the same grid cell the
     * centre would have resolved to anyway.
     *
     * Numerically equal to `ObservationSiteMerge.MERGE_TOLERANCE_DEG` and deliberately its own
     * constant: that one is sized by `distanceKm`'s IDW error budget for **observations**, this one by
     * forecast-grid resolution. Two different questions that happen to share an answer today.
     */
    const val NEARBY_FALLBACK_TOLERANCE_DEG = 0.01

    /**
     * Whether a row may serve an hour the centre's own site does not cover.
     *
     * PUBLIC because `GraphDataLoader.unifyToNearestSite` must ask the *same* question. That
     * collapse used to keep only rows `sameSite` (0.002 deg) with the nearest site, which deleted
     * every row this fallback had just admitted -- silently, and only for hours the nearest site
     * could not cover itself, so the graph simply ended. Two layers disagreeing about one rule is
     * the defect; sharing the predicate rather than the constant is the fix.
     * See plans/260903-unify-must-keep-hours-the-nearest-site-cannot-cover.md.
     */
    fun withinNearbyFallback(
        centerLat: Double,
        centerLon: Double,
        rowLat: Double,
        rowLon: Double,
    ): Boolean =
        kotlin.math.abs(centerLat - rowLat) <= NEARBY_FALLBACK_TOLERANCE_DEG &&
            kotlin.math.abs(centerLon - rowLon) <= NEARBY_FALLBACK_TOLERANCE_DEG

    /**
     * Rows the merge must never consider, whatever the caller passed.
     *
     * [PriorDayCloudForecast.SOURCE_ID] rows live in `hourly_forecasts` beside the app's own
     * snapshots, but they describe a *deliberately stale* prediction (~24h before the hour) while
     * carrying a fresh `fetchedAt`. A fetchedAt-ordered pick could therefore promote one to "the
     * forecast" for an hour the live table has dropped — changing the temperature and precipitation
     * lines, which read this same stitched list.
     *
     * Every production caller happens to scope its history query to one real source today, so this
     * is belt-and-braces. It is here rather than in the callers because the failure is silent and
     * the next caller to add an all-sources read would not know to look.
     */
    private fun List<HourlyForecast>.withoutSyntheticSources(): List<HourlyForecast> =
        filter { it.source != PriorDayCloudForecast.SOURCE_ID }

    /** Rain's age limit: none, so any pre-hour forecast wins (plans/261113-rain-no-hindcast-any-prior.md). */
    private const val RAIN_MAX_PRIOR_AGE_MS = Long.MAX_VALUE

    fun stitch(
        rows: List<HourlyForecast>,
        centerLat: Double,
        centerLon: Double,
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
        historicalLeadMs: Long = SettledForecastPick.HISTORICAL_LEAD_MS,
    ): List<HourlyForecast> {
        val nowZdt = Instant.ofEpochMilli(nowMs).atZone(zone)
        val today = nowZdt.toLocalDate()
        val todayStartMs = today
            .atStartOfDay(zone)
            .toInstant()
            .toEpochMilli()
        val todayNightStartMs = today
            .minusDays(1)
            .atTime(DayNightHours.DAY_END_HOUR, 0)
            .atZone(zone)
            .toInstant()
            .toEpochMilli()
        val nowHourStartMs = nowZdt
            .truncatedTo(ChronoUnit.HOURS)
            .toInstant()
            .toEpochMilli()
        val nowHour = nowZdt.hour
        val byTime = groupSameSite(rows.withoutSyntheticSources(), centerLat, centerLon)
        return byTime.keys.sorted().mapNotNull { time ->
            val hourRows = byTime.getValue(time)
            // Past days always use the 5h-prior historical lead. On today, future hours and the
            // current clock hour stay live/pre-hour (keeping cheat forecasts visible during cheat
            // time and keeping NOW / CurrentTemperatureResolver anchored pre-hour), while completed
            // earlier hours revert to 5h-prior once their typical extreme time passes: morning
            // hours (00:00..08:00) at 09:00 and remaining completed hours at 17:00 (5 PM),
            // mirroring DailyColumnBuilder. plans/261212-cheat-forecast-hourly-revert-and-strict-comparison.md
            val tempLeadMs = when {
                historicalLeadMs == 0L -> 0L
                time < todayStartMs -> historicalLeadMs
                time >= nowHourStartMs -> 0L
                else -> {
                    val hourLocal = Instant.ofEpochMilli(time).atZone(zone).hour
                    val morningSettled = hourLocal < TodayLowSettle.ABSOLUTE_CUTOFF_HOUR &&
                        nowHour >= TodayLowSettle.ABSOLUTE_CUTOFF_HOUR
                    val highSettled = DailyDayValueResolver.isHighSettled(nowHour)
                    if (morningSettled || highSettled) historicalLeadMs else 0L
                }
            }
            // Keep today's rain — including today's preceding night ((today - 1) 8pm -> today 8am)
            // — pre-hour so today's live 8pm-8am night and 8am-8pm day rain do not split across
            // midnight or jump mid-day at 09:00 / 17:00; earlier nights still use historicalLeadMs.
            val rainLeadMs = if (time < todayNightStartMs) historicalLeadMs else 0L
            val backfillPool = SettledForecastPick.backfillOrder(hourRows, hourMs = time, nowMs = nowMs, leadMs = tempLeadMs)
            val base = backfillPool.firstOrNull() ?: return@mapNotNull null
            // Rain keeps any pre-cutoff forecast, however old (plans/261113-rain-no-hindcast-any-prior.md).
            val rainPool = SettledForecastPick.backfillOrder(
                hourRows, time, nowMs, maxPriorAgeMs = RAIN_MAX_PRIOR_AGE_MS, leadMs = rainLeadMs,
            ) { it.madeAt }
            val rainChanceRow = rainPool.firstOrNull { it.precipProbability != null }
            val rainAmountRow = rainPool.firstOrNull { it.precipAmountMm != null }
            val rainRow = rainChanceRow ?: rainAmountRow
            val rainFetchedAt = rainRow?.madeAt
            base.copy(
                cloudCover = base.cloudCover ?: backfillPool.firstNotNullOfOrNull { it.cloudCover },
                cloudCoverLow = base.cloudCoverLow ?: backfillPool.firstNotNullOfOrNull { it.cloudCoverLow },
                cloudCoverMid = base.cloudCoverMid ?: backfillPool.firstNotNullOfOrNull { it.cloudCoverMid },
                cloudCoverHigh = base.cloudCoverHigh ?: backfillPool.firstNotNullOfOrNull { it.cloudCoverHigh },
                dewPointF = base.dewPointF ?: backfillPool.firstNotNullOfOrNull { it.dewPointF },
                precipProbability = rainChanceRow?.precipProbability,
                precipAmountMm = rainAmountRow?.precipAmountMm,
                precipFetchedAt = rainFetchedAt?.takeIf { it != base.madeAt },
                precipConfirmedAt = rainRow?.confirmedAt?.takeIf { rainFetchedAt != base.madeAt },
            )
        }
    }

    /**
     * Multi-source variant of [stitch], for loaders that read several sources in one query (the
     * display source of every installed widget plus `GENERIC_GAP`).
     *
     * [stitch] collapses to **one row per hour**, so handing it rows from several sources at once
     * silently drops every source but the one picked for that hour. This stitches each source
     * independently and concatenates, so per-hour [SettledForecastPick] selection still happens — just scoped
     * within a source, which is the only comparison that means anything.
     */
    fun stitchBySource(
        rows: List<HourlyForecast>,
        centerLat: Double,
        centerLon: Double,
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
        historicalLeadMs: Long = SettledForecastPick.HISTORICAL_LEAD_MS,
    ): List<HourlyForecast> =
        rows.withoutSyntheticSources().groupBy { it.source }.values
            .flatMap { sourceRows -> stitch(sourceRows, centerLat, centerLon, nowMs, zone, historicalLeadMs) }
            .sortedBy { it.dateTime }

    private fun groupSameSite(
        rows: List<HourlyForecast>,
        centerLat: Double,
        centerLon: Double,
    ): Map<Long, List<HourlyForecast>> =
        rows.groupBy { it.dateTime }
            .mapNotNull { (time, hourRows) ->
                val sameSite = hourRows.filter { row ->
                    val lat = row.locationLat
                    val lon = row.locationLon
                    lat == null || lon == null || LocationMatch.sameSite(centerLat, centerLon, lat, lon)
                }.ifEmpty {
                    // An hour no same-site row covers may borrow from a NEARBY fragment, never from
                    // any fragment the query box happened to return. This fallback used to be a bare
                    // `hourRows`, which handed such an hour to a site ~7 miles away -- see
                    // [NEARBY_FALLBACK_TOLERANCE_DEG].
                    hourRows.filter { row ->
                        val lat = row.locationLat
                        val lon = row.locationLon
                        lat == null || lon == null || withinNearbyFallback(centerLat, centerLon, lat, lon)
                    }
                }
                if (sameSite.isEmpty()) null else time to sameSite
            }
            .toMap()
}
