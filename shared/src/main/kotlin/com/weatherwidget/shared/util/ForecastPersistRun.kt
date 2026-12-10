package com.weatherwidget.shared.util

import com.weatherwidget.data.local.LocationMatch
import com.weatherwidget.data.model.DailyForecast
import com.weatherwidget.data.model.ElapsedForecastBackfill
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.remote.HourlyOnDemand
import kotlinx.coroutines.CancellationException
import java.time.LocalDate
import java.time.ZoneId

/**
 * What one source's fetch becomes in `hourly_forecasts`, `hourly_forecasts` and `forecasts`, in
 * one order on both platforms (user 2026-10-24; `plans/261024-shared-forecast-persist-rules.md`):
 *
 * 1. The live hours ([HourlyForecastWrite]) over this site's stored rows.
 * 2. Under the same label, the payload's elapsed hours where the site has none ([ElapsedForecastBackfill]).
 * 3. The daily rows ([DailyForecastWrite]): every day from today, each day's summaries from the whole download, else the row as sent, else the hours stored
 *    now (step 1's, plus hours a Google one-page fetch left in place) — [DailyHourlySummaries].
 *
 * Quota banners, horizon markers and observations stay with the caller; the Host reads and writes rows.
 */
class ForecastPersistRun<K>(
    private val host: Host<K>,
    private val version: StoredDataVersion = StoredDataVersion.process,
) {
    /** One source at one site; every read is on the site's exact quantized key. */
    interface Host<K> {
        val sourceId: String
        val latitude: Double
        val longitude: Double

        /** Active daily cloud-cover measurement hour (0..23, default 12). */
        val cloudCoverHour: Int
            get() = com.weatherwidget.shared.settings.DisplaySettings.DEFAULT_CLOUD_COVER_HOUR

        /** This source's live rows in [startMs]..[endMs]. */
        suspend fun storedHourly(startMs: Long, endMs: Long): List<HourlyForecast>

        /** Writes [rows] live, as given (fetchedAt included). */
        suspend fun writeHourly(rows: List<HourlyForecast>)

        /**
         * Sets `confirmedAt` = [nowMs] on the drawn row of every stored hour that has not started
         * (`HourlyForecastSql.CONFIRM_UNCHANGED`); returns the rows confirmed.
         */
        suspend fun confirmHourly(nowMs: Long): Int

        /** The elapsed-hour backfill's store, filing new rows under [label]. */
        fun elapsedStore(label: Long, nowMs: Long): ElapsedForecastBackfill.Store

        /** This source's daily rows dated [from]..[to]. */
        suspend fun storedDaily(from: LocalDate, to: LocalDate): List<DailyForecastWrite.Stored<K>>

        /** [write] as new rows (`dateOfPrediction` = today, both stamps [nowMs]); [restamp] take `lastConfirmedAt` = [nowMs]. */
        suspend fun writeDaily(write: List<DailyForecastWrite.Row>, restamp: List<K>, nowMs: Long)

        suspend fun log(tag: String, message: String, level: String)
    }

    /**
     * [hourly]: the download's hours, elapsed ones included; [elapsedHourly]: elapsed hours a provider
     * sends apart (NWS's grid). [daily]: null when the daily product was not asked for — a source that
     * cannot split still sends it, and it is dropped. [keep]: the fetch's live and snapshot horizon.
     * [confirmHourly]: the provider skipped its hourly download because the daily forecast did not move
     * (`RawFetch.hourlyConfirmedUnchanged`); the stored hours that have not started are confirmed.
     */
    data class Fetch(
        val hourly: List<HourlyForecast>,
        val elapsedHourly: List<HourlyForecast> = emptyList(),
        val daily: List<DailyForecast>?,
        val keep: HourlyOnDemand.KeepUntil?,
        val userRefresh: Boolean = false,
        val confirmHourly: Boolean = false,
    )

    data class Result(
        val liveHours: Int,
        val elapsed: ElapsedForecastBackfill.Summary?,
        val dailyWritten: Int,
        val dailyRestamped: Int,
        val confirmedHours: Int = 0,
    ) {
        val wroteAny: Boolean
            get() = liveHours > 0 || (elapsed?.let { it.stored > 0 } ?: false) ||
                dailyWritten > 0 || dailyRestamped > 0 || confirmedHours > 0
    }

    suspend fun persist(fetch: Fetch, nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): Result {
        val source = host.sourceId
        val hourlyPlan = HourlyForecastWrite.readRange(fetch.hourly)?.let { range ->
            HourlyForecastWrite.plan(fetch.hourly, host.storedHourly(range.first, range.last), source, nowMs, fetch.keep)
        }
        hourlyPlan?.trimLine?.let { host.log(HourlyOnDemand.TRIM_TAG, it, "VERBOSE") }
        if (!hourlyPlan?.live.isNullOrEmpty()) host.writeHourly(hourlyPlan!!.live)
        val confirmed = if (fetch.confirmHourly) host.confirmHourly(nowMs) else 0
        if (fetch.confirmHourly) {
            host.log(CONFIRM_TAG, "source=$source site=${LocationMatch.quantize(host.latitude)},${LocationMatch.quantize(host.longitude)} rows=$confirmed", "INFO")
        }

        val history = fetch.hourly + fetch.elapsedHourly
        val elapsed = if (history.isEmpty()) null else backfillElapsed(history, nowMs, nowMs)

        val daily = fetch.daily?.let { persistDaily(it, history, fetch.userRefresh, nowMs, zone) }
        val result = Result(
            liveHours = hourlyPlan?.live?.size ?: 0,
            elapsed = elapsed,
            dailyWritten = daily?.write?.size ?: 0,
            dailyRestamped = daily?.restamp?.size ?: 0,
            confirmedHours = confirmed,
        )
        // After every write, so a read cached mid-persist is stale too ([StoredDataVersion]).
        if (result.wroteAny) version.bump("forecast_persist source=$source")
        return result
    }

    /** Never fails the fetch: the live rows and the daily rows matter more than history for a blank site. */
    private suspend fun backfillElapsed(hours: List<HourlyForecast>, label: Long, nowMs: Long): ElapsedForecastBackfill.Summary? {
        val summary = try {
            val window = ElapsedForecastBackfill.window(nowMs)
            val stored = host.storedHourly(window.first, window.last)
            ElapsedForecastBackfill.backfill(hours, nowMs, host.elapsedStore(label, nowMs), stored)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            host.log("HOURLY_HISTORY_BACKFILL_FAIL", "source=${host.sourceId} ${e.javaClass.simpleName}: ${e.message}", "WARN")
            return null
        } ?: return null
        host.log(
            ElapsedForecastBackfill.LOG_TAG,
            ElapsedForecastBackfill.logMessage(host.sourceId, host.latitude, host.longitude, summary),
            ElapsedForecastBackfill.logLevel(summary),
        )
        return summary
    }

    private suspend fun persistDaily(
        daily: List<DailyForecast>,
        payload: List<HourlyForecast>,
        userRefresh: Boolean,
        nowMs: Long,
        zone: ZoneId,
    ): DailyForecastWrite.Plan<K>? {
        val source = host.sourceId
        val today = PredictionDate.of(nowMs, zone)
        val dated = daily.mapNotNull { day ->
            val date = runCatching { LocalDate.parse(day.date) }.getOrNull() ?: return@mapNotNull null
            (day to date).takeIf { !date.isBefore(today) }
        }
        if (dated.isEmpty()) return null

        DailyHourlyConsistency.check(dated.map { (day, date) -> DailyHourlyConsistency.Day(date, day.highTemp, day.lowTemp) }, payload, today, zone)
            .takeIf { it.isNotEmpty() }
            ?.let { host.log(DailyHourlyConsistency.LOG_TAG, DailyHourlyConsistency.logMessage(source, it), "WARN") }

        // From the earliest window any summary reads: the morning fog's 00:00–12:00 starts before the
        // rain day's 08:00. From 08:00 the stored hours never covered today's fog, so a download that
        // began after midnight kept an older fetch's fog (NWS 2026-11-17: 01:10 "Patchy Fog" held at
        // 53.5° all day though the 10:09 hours were clear). plans/261117-today-fog-stale-forecast-and-nws-metar-history-fill.md
        val firstDate = dated.minOf { it.second }
        val stored = host.storedHourly(
            minOf(
                DailyPrecipPeriods.readStartMs(firstDate, zone),
                com.weatherwidget.shared.fog.MorningFogWindow.startMs(firstDate, zone),
            ),
            DailyPrecipPeriods.readEndMs(dated.maxOf { it.second }, zone),
        )
        val cloudCoverHour = com.weatherwidget.shared.settings.DisplaySettings.clampCloudCoverHour(host.cloudCoverHour)
        val incoming = dated.map { (day, date) ->
            val fromPayload = DailyHourlySummaries.forDate(
                payload, date, source, zone, host.latitude, host.longitude, cloudCoverHour = cloudCoverHour,
            )
            val summary = DailyHourlySummaries.carryForward(
                DailyHourlySummaries.carryForward(fromPayload, day.hourlySummary),
                if (stored.isEmpty()) null else DailyHourlySummaries.forDate(
                    stored, date, source, zone, host.latitude, host.longitude, cloudCoverHour = cloudCoverHour,
                ),
            )
            DailyForecastWrite.Incoming(
                date = date,
                highTemp = day.highTemp,
                lowTemp = day.lowTemp,
                condition = day.condition,
                iconToken = day.iconToken,
                precipProbability = day.precipProbability,
                precipAmountMm = day.precipAmountMm,
                daytimePrecipProbability = day.daytimePrecipProbability,
                nighttimePrecipProbability = day.nighttimePrecipProbability,
                summary = summary,
                isClimateNormal = day.isClimateNormal,
                periodEndMs = day.periodEndMs,
                nativeDailyHighTemp = day.nativeDailyHighTemp,
            )
        }
        host.log(
            "DAILY_SUMMARY",
            "source=$source site=${LocationMatch.quantize(host.latitude)},${LocationMatch.quantize(host.longitude)} " +
                "days=${incoming.size} noon=${incoming.count { it.summary.noonCloudPercent != null }}@$cloudCoverHour " +
                "day=${incoming.count { it.summary.dayPrecipMax != null }} " +
                "night=${incoming.count { it.summary.nightPrecipMax != null }}",
            "VERBOSE",
        )

        val range = DailyForecastWrite.readRange(incoming, nowMs, zone)
        val storedDaily = range?.let { host.storedDaily(it.start, it.endInclusive) }.orEmpty()
        val plan = DailyForecastWrite.plan(incoming, storedDaily, source, nowMs, lastConfirmedAt = nowMs, userRefresh = userRefresh, zone = zone)
        plan.lines.forEach { host.log(it.tag, it.message, it.level) }
        if (plan.write.isNotEmpty() || plan.restamp.isNotEmpty()) host.writeDaily(plan.write, plan.restamp, nowMs)
        return plan
    }

    companion object {
        /** One line per confirming fetch: the stored hours it confirmed unchanged. */
        const val CONFIRM_TAG = "HOURLY_CONFIRMED"
    }
}
