package com.weatherwidget.data.repository

import android.content.Context
import android.util.Log
import com.weatherwidget.data.local.AppLogDao
import com.weatherwidget.data.local.DailyHistoryDao
import com.weatherwidget.data.local.DailyHistoryEntity
import com.weatherwidget.data.local.ForecastDao
import com.weatherwidget.data.local.ForecastEntity
import com.weatherwidget.data.local.HourlyForecastDao
import com.weatherwidget.data.local.HourlyForecastHistoryDao
import com.weatherwidget.data.local.log
import com.weatherwidget.data.local.toHourlyForecast
import com.weatherwidget.shared.actuals.DailyHistoryMaintenance
import com.weatherwidget.shared.actuals.DailyHistoryRun
import com.weatherwidget.shared.actuals.DailyHistoryWriter
import com.weatherwidget.shared.util.FrozenRainChanceRepair
import com.weatherwidget.util.SharedPreferencesUtil
import com.weatherwidget.widget.WidgetConstants
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

private const val TAG = "DailyHistorySnapshotter"

/**
 * Owns daily-history freeze windows and one-time repair/backfill policies.
 *
 * The passes are [DailyHistoryRun] (`:shared`), the same run desktop makes; this class is its Room
 * and prefs [DailyHistoryRun.Host]. [repairFrozenRainChanceIfNeeded] is Android-only (a
 * one-time repair of rows written before the site-aware chance resolution existed).
 */
internal class DailyHistorySnapshotter(
    context: Context,
    private val forecastDao: ForecastDao,
    private val hourlyForecastDao: HourlyForecastDao,
    private val hourlyForecastHistoryDao: HourlyForecastHistoryDao,
    private val dailyHistoryDao: DailyHistoryDao,
    private val appLogDao: AppLogDao,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val prefs by lazy {
        SharedPreferencesUtil.getPrefs(context, "weather_prefs")
    }

    private val run = DailyHistoryRun(
        RoomDailyHistoryHost(context, forecastDao, hourlyForecastDao, hourlyForecastHistoryDao, dailyHistoryDao, appLogDao),
    )

    /** [DailyHistoryRun.afterFetch]. */
    suspend fun afterFetch(latitude: Double, longitude: Double) =
        run.afterFetch(latitude, longitude, clock())

    /** [DailyHistoryRun.upkeepIfDue]. */
    suspend fun upkeepIfDue(latitude: Double, longitude: Double, isCharging: Boolean) =
        run.upkeepIfDue(latitude, longitude, clock(), isCharging)

    /** [DailyHistoryRun.ensureForecastOnlyHistoryRows]. */
    suspend fun ensureForecastOnlyHistoryRows(latitude: Double, longitude: Double) =
        run.ensureForecastOnlyHistoryRows(latitude, longitude, clock())

    /** [DailyHistoryRun.settlePastForecastOverlays]. */
    suspend fun settlePastForecastOverlays(latitude: Double, longitude: Double) =
        run.settlePastForecastOverlays(latitude, longitude, clock())

    /** [DailyHistoryRun.snapshotDisplayedRainChance]. */
    suspend fun snapshotDisplayedRainChance(latitude: Double, longitude: Double) =
        run.snapshotDisplayedRainChance(latitude, longitude, clock())

    suspend fun repairFrozenRainChanceIfNeeded(
        latitude: Double,
        longitude: Double,
    ) {
        if (prefs.getBoolean(PREF_CHANCE_REPAIR_DONE, false)) return
        val zoneId = ZoneId.systemDefault()
        val today = Instant.ofEpochMilli(clock()).atZone(zoneId).toLocalDate()
        val startMs = today.minusDays(CHANCE_BACKFILL_LOOKBACK_DAYS)
            .toEpochDay() * WidgetConstants.MS_IN_A_DAY
        val endMs = today.toEpochDay() * WidgetConstants.MS_IN_A_DAY
        val rows = dailyHistoryDao.getExtremesInRange(
            startMs,
            endMs,
            latitude,
            longitude,
        ).filter {
            it.forecastDayPrecipChance != null ||
                it.forecastNightPrecipChance != null
        }
        if (rows.isEmpty()) {
            prefs.edit().putBoolean(PREF_CHANCE_REPAIR_DONE, true).apply()
            return
        }

        val toInsert = mutableListOf<DailyHistoryEntity>()
        for (row in rows) {
            val date = LocalDate.ofEpochDay(row.date / WidgetConstants.MS_IN_A_DAY)
            val history = hourlyForecastHistoryDao.getHistoryInRangeAllSnapshots(
                startDateTime = com.weatherwidget.shared.util.DailyRainLabels.nightWindowMs(date, zoneId).first,
                endDateTime = date.plusDays(1).atStartOfDay(zoneId)
                    .toInstant().toEpochMilli(),
                lat = latitude,
                lon = longitude,
            ).map { it.toHourlyForecast() }
            if (history.isEmpty()) continue

            val rederived = FrozenRainChanceRepair.rederive(
                history = history,
                displaySourceId = row.source,
                centerLat = latitude,
                centerLon = longitude,
                date = date,
                zoneId = zoneId,
            )
            val newDay = rederived.dayPrecip ?: row.forecastDayPrecipChance
            // The peak travels with the chance it belongs to (plans/261113-today-rain-peak-never-hidden.md).
            val newDayPeak = if (rederived.dayPrecip != null) rederived.dayPeakAt else row.forecastDayPrecipPeakAt
            val newNight = rederived.nightPrecip ?: row.forecastNightPrecipChance
            if (
                newDay == row.forecastDayPrecipChance &&
                newDayPeak == row.forecastDayPrecipPeakAt &&
                newNight == row.forecastNightPrecipChance
            ) {
                continue
            }
            appLogDao.log(
                "RAIN_CHANCE_REPAIR",
                "date=$date src=${row.source} " +
                    "day=${row.forecastDayPrecipChance}->$newDay " +
                    "dayPeakAt=${row.forecastDayPrecipPeakAt}->$newDayPeak " +
                    "night=${row.forecastNightPrecipChance}->$newNight",
                "INFO",
            )
            toInsert.add(
                row.copy(
                    lastWriter = DailyHistoryWriter.FORECAST_FREEZE.storedValue,
                    forecastDayPrecipChance = newDay,
                    forecastDayPrecipPeakAt = newDayPeak,
                    forecastNightPrecipChance = newNight,
                ),
            )
        }
        if (toInsert.isNotEmpty()) dailyHistoryDao.insertAll(toInsert)
        prefs.edit().putBoolean(PREF_CHANCE_REPAIR_DONE, true).apply()
    }

    /** [DailyHistoryRun.backfillForecastChanceSnapshotsIfNeeded]. */
    suspend fun backfillForecastChanceSnapshotsIfNeeded(latitude: Double, longitude: Double) =
        run.backfillForecastChanceSnapshotsIfNeeded(latitude, longitude, clock())

    /** [DailyHistoryRun.backfillFrozenDisplayColumnsIfNeeded]. */
    suspend fun backfillFrozenDisplayColumnsIfNeeded(latitude: Double, longitude: Double) =
        run.backfillFrozenDisplayColumnsIfNeeded(latitude, longitude, clock())

    companion object {
        private const val PREF_CHANCE_REPAIR_DONE = "rain_chance_site_repair_done_v1"
        private const val CHANCE_BACKFILL_LOOKBACK_DAYS = 30L
    }
}

/** Flattens a Room forecast row into the shared planner's row type. */
internal fun ForecastEntity.toMaintenanceRow() =
    DailyHistoryMaintenance.ForecastHistoryRow(
        dateMs = targetDate,
        source = source,
        locationLat = locationLat,
        locationLon = locationLon,
        highTemp = highTemp,
        lowTemp = lowTemp,
        precipAmountMm = precipAmountMm,
        condition = condition,
        fetchedAt = fetchedAt,
        isClimateNormal = isClimateNormal,
        precipProbability = precipProbability,
        daytimePrecipProbability = daytimePrecipProbability,
        nighttimePrecipProbability = nighttimePrecipProbability,
        lastConfirmedAt = lastConfirmedAt,
        nativeDailyHighTemp = nativeDailyHighTemp,
    )
