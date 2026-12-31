package com.weatherwidget.data.local.desktop

import com.weatherwidget.data.model.StationType
import com.weatherwidget.shared.util.PartialForecastDays
import com.weatherwidget.shared.util.DailyPrecipPeriods
import com.weatherwidget.shared.util.DailyForecastWrite
import com.weatherwidget.shared.util.PredictionDate
import com.weatherwidget.data.model.DailyHistory
import com.weatherwidget.data.model.DailyActual
import com.weatherwidget.data.model.DailyForecast
import com.weatherwidget.data.model.DailyForecastSnapshot
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.HourlyForecastStitcher
import com.weatherwidget.shared.graph.CloudBands
import com.weatherwidget.shared.util.VisibleCloudCover
import com.weatherwidget.shared.graph.PriorDayBandForecast
import com.weatherwidget.shared.graph.PriorDayCloudForecast
import com.weatherwidget.data.model.CurrentStatus
import com.weatherwidget.data.model.CloudVerticalKind
import com.weatherwidget.data.local.LocationMatch
import com.weatherwidget.shared.actuals.DailyHistoryKey
import com.weatherwidget.data.local.ObservationSiteMerge
import com.weatherwidget.data.local.RetiredActualsProducts
import com.weatherwidget.data.remote.NwsApi
import com.weatherwidget.data.remote.orNullIfImplausibleTempF
import com.weatherwidget.shared.actuals.MetarCloudBlender
import com.weatherwidget.shared.actuals.RetiredProductCleanup
import com.weatherwidget.shared.observations.ObservationWriteRun
import com.weatherwidget.shared.util.SameDayExtremeCutoff
import com.weatherwidget.shared.util.Log
import com.weatherwidget.shared.util.NetworkUsageReport
import com.weatherwidget.shared.util.NetworkUsageWindow
import com.weatherwidget.shared.util.TrafficBucket
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.Types
import java.time.LocalDate
import java.time.ZoneOffset

class DesktopWeatherDao(private val db: DesktopWeatherDatabase) {
    /** The database file this DAO reads and writes. */
    val databasePath: java.nio.file.Path get() = db.dbPath

    /**
     * [com.weatherwidget.shared.actuals.DailyBlendRecomputeRun]'s unchanged-day signatures for this
     * database. Here, not on a repository: repositories are rebuilt on every config or source change,
     * and the signatures describe this database's rows (keys carry the site), for as long as it is open.
     */
    val blendSignatures = com.weatherwidget.shared.actuals.InMemoryReducedSignatureStore()


    companion object {
        /** Tag of the per-site forecast-fetch marker rows (`DesktopForecastHorizon` writes them). */
        const val FORECAST_FETCH_MARKER_TAG = "FORECAST_LONG_FETCH"

        /** `source=… site=lat,lon` on the shared quantized grid: the one spelling writer and readers use. */
        fun forecastFetchMarkerPrefix(source: String, latitude: Double, longitude: Double): String =
            "source=$source site=${LocationMatch.quantize(latitude)},${LocationMatch.quantize(longitude)}"

        /** Tag of the per-site observation-feed fetch marker rows (`ViewingActualsRefresh` reads them). */
        const val OBSERVATION_FETCH_MARKER_TAG = "OBS_FEED_FETCH"

        /** `feed=… site=lat,lon` on the shared quantized grid: the one spelling writer and readers use. */
        fun observationFetchMarkerPrefix(feedId: String, latitude: Double, longitude: Double): String =
            "feed=$feedId site=${LocationMatch.quantize(latitude)},${LocationMatch.quantize(longitude)}"

        /** Marker in the NOT NULL `condition` column of prior-run cloud rows; never displayed. */
        private const val PRIOR_CLOUD_CONDITION = "prior-run cloud"

        /**
         * Global in-process write lock across all [DesktopWeatherDao] instances.
         * Serializes multi-statement write transactions in memory so concurrent coroutines
         * within this JVM never collide or compete for SQLite lock escalation.
         */
        val writeLock = Any()
    }

    inline fun <T> withWriteLock(block: () -> T): T = synchronized(writeLock) { block() }

    /**
     * Desktop executor for [RetiredProductCleanup] (Android: `RetiredProductCleanupRunner`): retires
     * replaced observation products for [api] at one site, and derived daily rows only alongside
     * them. Each product runs in one transaction so readers never see a half-retired cache. Empty
     * in the steady state.
     */
    fun retireProductsIfCovered(
        api: String,
        latitude: Double,
        longitude: Double,
    ): List<RetiredProductCleanup.Outcome> =
        RetiredActualsProducts.forApi(api).mapNotNull { product ->
            db.getConnection().use { conn ->
                conn.autoCommit = false
                try {
                    fun bindSite(stmt: PreparedStatement) {
                        stmt.setDouble(1, latitude)
                        stmt.setDouble(2, longitude)
                    }
                    fun delete(table: String, where: String): Int =
                        conn.prepareStatement("DELETE FROM $table WHERE $where").use { stmt ->
                            bindSite(stmt)
                            stmt.executeUpdate()
                        }
                    val outcome = RetiredProductCleanup.retireIfCovered(
                        product = product,
                        countObservations = { where ->
                            conn.prepareStatement("SELECT COUNT(*) FROM observations WHERE $where").use { stmt ->
                                bindSite(stmt)
                                stmt.executeQuery().use { rows ->
                                    rows.next()
                                    rows.getInt(1)
                                }
                            }
                        },
                        deleteObservations = { where -> delete("observations", where) },
                        deleteDailyRows = { where -> delete("daily_history", where) },
                    )
                    if (outcome == null) {
                        conn.rollback()
                        return@use null
                    }
                    conn.prepareStatement(
                        "INSERT INTO app_logs (timestamp, level, tag, message) VALUES (?, 'INFO', ?, ?)",
                    ).use { stmt ->
                        stmt.setLong(1, System.currentTimeMillis())
                        stmt.setString(2, RetiredProductCleanup.LOG_TAG)
                        stmt.setString(3, outcome.logMessage(latitude, longitude))
                        stmt.executeUpdate()
                    }
                    conn.commit()
                    outcome
                } catch (e: Exception) {
                    conn.rollback()
                    throw e
                }
            }
        }

    fun upsertHourlyForecasts(locationLat: Double, locationLon: Double, source: String, hourly: List<HourlyForecast>) = withWriteLock {
        db.getConnection().use { conn ->
            conn.autoCommit = false
            try {
                val sql = """
                    INSERT OR REPLACE INTO hourly_forecasts 
                    (timestampToGroupPredictions, dateTime, locationLat, locationLon, temperature, condition, source, precipProbability, cloudCover, cloudCoverLow, cloudCoverMid, cloudCoverHigh, precipAmountMm, fetchedAt, visibilityMi, issuedAt, dewPointF)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent()
                conn.prepareStatement(sql).use { stmt ->
                    val now = System.currentTimeMillis()
                    // Quantize the PK coordinate so geocoding/GPS jitter does not accumulate
                    // per-precision fragments (see LocationMatch.quantize).
                    val keyLat = LocationMatch.quantize(locationLat)
                    val keyLon = LocationMatch.quantize(locationLon)
                    for (h in hourly) {
                        val fetchedAt = h.fetchedAt.takeIf { it > 0L } ?: now
                        stmt.setLong(1, fetchedAt)
                        stmt.setLong(2, h.dateTime)
                        stmt.setDouble(3, keyLat)
                        stmt.setDouble(4, keyLon)
                        stmt.setFloat(5, h.temperature)
                        stmt.setString(6, h.condition)
                        stmt.setString(7, source)
                        stmt.setNullableInt(8, h.precipProbability)
                        stmt.setNullableInt(9, h.cloudCover)
                        stmt.setNullableInt(10, h.cloudCoverLow)
                        stmt.setNullableInt(11, h.cloudCoverMid)
                        stmt.setNullableInt(12, h.cloudCoverHigh)
                        stmt.setNullableFloat(13, h.precipAmountMm)
                        stmt.setLong(14, fetchedAt)
                        stmt.setNullableFloat(15, h.visibilityMi)
                        stmt.setNullableLong(16, h.issuedAt)
                        stmt.setNullableFloat(17, h.dewPointF)
                        stmt.addBatch()
                    }
                    stmt.executeBatch()
                }
                conn.commit()
            } catch (e: Exception) {
                conn.rollback()
                throw e
            }
        }
    }

    /**
     * Stores the day-ago cloud predictions backing the cloud graph's frozen forecast curve.
     *
     * Separate from [upsertHourlyForecastHistory] because each row needs its **own**
     * `timestampToGroupPredictions` — the nominal time that hour's prediction was made — rather than
     * one bucket for the whole batch. The bucket is derived, so refetching an hour REPLACEs in place.
     *
     * `temperature`/`condition` are NOT NULL in the schema but meaningless for this row; they are
     * filled with a neutral marker and must never be read. Only `cloudCover` carries meaning here,
     * and only [com.weatherwidget.shared.graph.PriorDayCloudForecast.SOURCE_ID] rows are ever read back.
     */
    fun upsertPriorDayCloudForecast(locationLat: Double, locationLon: Double, coverByHour: Map<Long, Int>) =
        upsertSyntheticCloudSeries(
            locationLat, locationLon, coverByHour,
            source = PriorDayCloudForecast.SOURCE_ID,
            condition = PRIOR_CLOUD_CONDITION,
            bucketFor = PriorDayCloudForecast::predictionBucketFor,
        )

    private fun upsertSyntheticCloudSeries(
        locationLat: Double,
        locationLon: Double,
        coverByHour: Map<Long, Int>,
        source: String,
        condition: String,
        bucketFor: (Long) -> Long,
    ) {
        if (coverByHour.isEmpty()) return
        db.getConnection().use { conn ->
            conn.autoCommit = false
            try {
                val sql = """
                    INSERT OR REPLACE INTO hourly_forecasts
                    (dateTime, locationLat, locationLon, temperature, condition, source, timestampToGroupPredictions, precipProbability, cloudCover, cloudCoverLow, cloudCoverMid, cloudCoverHigh, precipAmountMm, fetchedAt)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent()
                conn.prepareStatement(sql).use { stmt ->
                    val now = System.currentTimeMillis()
                    val keyLat = LocationMatch.quantize(locationLat)
                    val keyLon = LocationMatch.quantize(locationLon)
                    for ((hourMs, cover) in coverByHour) {
                        stmt.setLong(1, hourMs)
                        stmt.setDouble(2, keyLat)
                        stmt.setDouble(3, keyLon)
                        stmt.setFloat(4, 0f)
                        stmt.setString(5, condition)
                        stmt.setString(6, source)
                        stmt.setLong(7, bucketFor(hourMs))
                        stmt.setNull(8, java.sql.Types.INTEGER)
                        // The previous-runs variable is cloud_cover_previous_day1 — the total
                        // column — so it is filed where `cloudCover` means what it means everywhere
                        // else in the schema. Rows written while it was the LOW variable still carry
                        // their value on cloudCoverLow and are still read through
                        // VisibleCloudCover's band fallback; nothing needs migrating.
                        stmt.setInt(9, cover)
                        stmt.setNull(10, java.sql.Types.INTEGER)
                        stmt.setNull(11, java.sql.Types.INTEGER)
                        stmt.setNull(12, java.sql.Types.INTEGER)
                        stmt.setNull(13, java.sql.Types.REAL)
                        stmt.setLong(14, now)
                        stmt.addBatch()
                    }
                    stmt.executeBatch()
                }
                conn.commit()
            } catch (e: Exception) {
                conn.rollback()
                throw e
            }
        }
    }

    /**
     * Cloud actuals for the window, as timestamp -> visible-layer percent
     * ([com.weatherwidget.shared.util.VisibleCloudCover], the same resolver the forecast curve uses).
     *
     * Delegates the source-aware branch selection to the shared
     * [MetarCloudBlender.fromSiteRows]; this DAO contributes only the site-collapsed read. Mirrors
     * Android's `ObservationDao.getCloudActuals` by construction — same shared code.
     */
    suspend fun getCloudActuals(locationLat: Double, locationLon: Double, startMs: Long, endMs: Long, sourceId: String): MetarCloudBlender.Result =
        MetarCloudBlender.fromSiteRows(
            startMs = startMs,
            endMs = endMs,
            sourceId = sourceId,
        ) { readStart, readEnd ->
            getObservationsInRange(readStart, readEnd, locationLat, locationLon).map { it.toReading() }
        }

    /** Day-ago cloud predictions for the window, as hour -> percent. */
    fun getPriorDayCloudForecast(locationLat: Double, locationLon: Double, startMs: Long, endMs: Long): Map<Long, Int> =
        getSyntheticCloudSeries(locationLat, locationLon, PriorDayCloudForecast.SOURCE_ID, startMs, endMs)

    /**
     * Day-ago mid/high band predictions for [startMs, endMs), as hour -> bands, this site only
     * ([PriorDayBandForecast.selectAtSite], as Android).
     *
     * Its own query rather than [getHourlyHistory], which collapses to one freshest row per hour —
     * the opposite of what is needed here, where the point is to recover an OLD snapshot. Scoped to
     * the real source id because Open-Meteo's Previous Runs API has no band data at all; see
     * [PriorDayBandForecast].
     */
    fun getPriorDayBandForecast(locationLat: Double, locationLon: Double, source: String, startMs: Long, endMs: Long): Map<Long, CloudBands> {
        val snapshots = mutableListOf<PriorDayBandForecast.BandSnapshot>()
        db.getConnection().use { conn ->
            val sql = """
                SELECT dateTime, timestampToGroupPredictions, cloudCoverMid, cloudCoverHigh, locationLat, locationLon
                FROM hourly_forecasts
                WHERE ${LocationMatch.JDBC_WHERE} AND source = ?
                  AND dateTime >= ? AND dateTime < ?
                  AND timestampToGroupPredictions >= ? AND timestampToGroupPredictions <= ?
                  AND (cloudCoverMid IS NOT NULL OR cloudCoverHigh IS NOT NULL)
                ORDER BY dateTime ASC, timestampToGroupPredictions ASC
            """.trimIndent()
            conn.prepareStatement(sql).use { stmt ->
                stmt.setDouble(1, locationLat)
                stmt.setDouble(2, locationLon)
                stmt.setString(3, source)
                stmt.setLong(4, startMs)
                stmt.setLong(5, endMs)
                stmt.setLong(6, startMs - PriorDayBandForecast.MAX_LEAD_MS)
                stmt.setLong(7, endMs - PriorDayBandForecast.LEAD_MS)
                val rs = stmt.executeQuery()
                while (rs.next()) {
                    snapshots += PriorDayBandForecast.BandSnapshot(
                        hourMs = rs.getLong("dateTime"),
                        bucketMs = rs.getLong("timestampToGroupPredictions"),
                        bands = CloudBands(
                            mid = rs.getNullableInt("cloudCoverMid"),
                            high = rs.getNullableInt("cloudCoverHigh"),
                        ),
                        locationLat = rs.getDouble("locationLat"),
                        locationLon = rs.getDouble("locationLon"),
                    )
                }
            }
        }
        return PriorDayBandForecast.selectAtSite(snapshots, locationLat, locationLon)
    }

    /** [startMs, endMs), this site only — [PriorDayCloudForecast.coverByHour], as Android. */
    private fun getSyntheticCloudSeries(locationLat: Double, locationLon: Double, source: String, startMs: Long, endMs: Long): Map<Long, Int> =
        PriorDayCloudForecast.coverByHour(
            getHourlyHistorySnapshots(locationLat, locationLon, source, startMs, endMs), locationLat, locationLon,
        )

    /**
     * Hours in [startMs, endMs) that already have a `hourly_forecasts` row for [source] at
     * the same site as ([locationLat], [locationLon]) — any bucket, any jitter fragment within
     * [LocationMatch.sameSite]. The coverage set `ElapsedForecastBackfill.select` subtracts.
     */
    fun getHourlyHistoryCoveredHours(locationLat: Double, locationLon: Double, source: String, startMs: Long, endMs: Long): Set<Long> {
        val covered = mutableSetOf<Long>()
        db.getConnection().use { conn ->
            val sql = """
                SELECT DISTINCT dateTime, locationLat, locationLon FROM hourly_forecasts
                WHERE ${LocationMatch.JDBC_WHERE} AND source = ? AND dateTime >= ? AND dateTime < ?
            """.trimIndent()
            conn.prepareStatement(sql).use { stmt ->
                stmt.setDouble(1, locationLat)
                stmt.setDouble(2, locationLon)
                stmt.setString(3, source)
                stmt.setLong(4, startMs)
                stmt.setLong(5, endMs)
                val rs = stmt.executeQuery()
                while (rs.next()) {
                    if (LocationMatch.sameSite(locationLat, locationLon, rs.getDouble("locationLat"), rs.getDouble("locationLon"))) {
                        covered.add(rs.getLong("dateTime"))
                    }
                }
            }
        }
        return covered
    }

    fun upsertHourlyForecastHistory(locationLat: Double, locationLon: Double, source: String, timestampToGroupPredictions: Long, hourly: List<HourlyForecast>) {
        db.getConnection().use { conn ->
            conn.autoCommit = false
            try {
                val sql = """
                    INSERT OR REPLACE INTO hourly_forecasts 
                    (dateTime, locationLat, locationLon, temperature, condition, source, timestampToGroupPredictions, precipProbability, cloudCover, cloudCoverLow, cloudCoverMid, cloudCoverHigh, precipAmountMm, fetchedAt, visibilityMi, issuedAt, dewPointF)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent()
                conn.prepareStatement(sql).use { stmt ->
                    val now = System.currentTimeMillis()
                    // Quantize the PK coordinate so jitter overwrites instead of fragmenting.
                    val keyLat = LocationMatch.quantize(locationLat)
                    val keyLon = LocationMatch.quantize(locationLon)
                    for (h in hourly) {
                        stmt.setLong(1, h.dateTime)
                        stmt.setDouble(2, keyLat)
                        stmt.setDouble(3, keyLon)
                        stmt.setFloat(4, h.temperature)
                        stmt.setString(5, h.condition)
                        stmt.setString(6, source)
                        stmt.setLong(7, timestampToGroupPredictions)
                        stmt.setNullableInt(8, h.precipProbability)
                        stmt.setNullableInt(9, h.cloudCover)
                        stmt.setNullableInt(10, h.cloudCoverLow)
                        stmt.setNullableInt(11, h.cloudCoverMid)
                        stmt.setNullableInt(12, h.cloudCoverHigh)
                        stmt.setNullableFloat(13, h.precipAmountMm)
                        stmt.setLong(14, h.fetchedAt.takeIf { it > 0L } ?: now)
                        stmt.setNullableFloat(15, h.visibilityMi)
                        stmt.setNullableLong(16, h.issuedAt)
                        stmt.setNullableFloat(17, h.dewPointF)
                        stmt.addBatch()
                    }
                    stmt.executeBatch()
                }
                conn.commit()
            } catch (e: Exception) {
                conn.rollback()
                throw e
            }
        }
    }

    /** A stored `forecasts` row's primary key, for re-stamping its `lastConfirmedAt`. */
    data class ForecastKey(val targetDate: Long, val dateOfPrediction: Long, val fetchedAt: Long)

    /**
     * [source]'s rows dated [start]..[end] on this site — the prior rows [DailyForecastWrite] reads: the
     * exact quantized key, plus GPS-jitter keys ([LocationMatch.sameSite]) flagged `exactKey = false`.
     */
    private fun storedAtSite(
        conn: Connection,
        keyLat: Double,
        keyLon: Double,
        source: String,
        start: LocalDate,
        end: LocalDate,
    ): List<DailyForecastWrite.Stored<ForecastKey>> {
        val sql = """
            SELECT * FROM forecasts
            WHERE ${LocationMatch.JDBC_SAME_SITE_WHERE} AND source = ? AND targetDate >= ? AND targetDate <= ?
        """.trimIndent()
        return conn.prepareStatement(sql).use { stmt ->
            stmt.setDouble(1, keyLat)
            stmt.setDouble(2, keyLon)
            stmt.setString(3, source)
            stmt.setLong(4, start.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
            stmt.setLong(5, end.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
            val rs = stmt.executeQuery()
            buildList {
                while (rs.next()) {
                    val targetDate = rs.getLong("targetDate")
                    val dateOfPrediction = rs.getLong("dateOfPrediction")
                    val fetchedAt = rs.getLong("fetchedAt")
                    add(
                        DailyForecastWrite.Stored(
                            date = LocalDate.ofEpochDay(targetDate / 86_400_000L),
                            values = DailyForecastWrite.Values(
                                highTemp = rs.getNullableFloat("highTemp"),
                                lowTemp = rs.getNullableFloat("lowTemp"),
                                condition = rs.getString("condition"),
                                iconToken = rs.getString("nativeDailyIconToken"),
                                precipProbability = rs.getNullableInt("precipProbability"),
                                precipAmountMm = rs.getNullableFloat("precipAmountMm"),
                                daytimePrecipProbability = rs.getNullableInt("daytimePrecipProbability"),
                                nighttimePrecipProbability = rs.getNullableInt("nighttimePrecipProbability"),
                                hindcastHighTemp = rs.getNullableFloat("hindcastHighTemp"),
                                hindcastLowTemp = rs.getNullableFloat("hindcastLowTemp"),
                                summary = com.weatherwidget.shared.util.DailyHourlySummaries.Summary(
                                    noonCloudPercent = rs.getNullableInt("noonCloudPercent"),
                                    dayPrecipMax = rs.getNullableInt("hourlyDayPrecipMax"),
                                    nightPrecipMax = rs.getNullableInt("hourlyNightPrecipMax"),
                                    dayPrecipPeakAt = rs.getNullableLong("hourlyDayPrecipPeakAt"),
                                    fog = com.weatherwidget.shared.fog.MorningFog.fromColumns(
                                        rs.getNullableInt("fogLevel"), rs.getNullableFloat("fogTopTemp"), rs.getNullableFloat("fogVisibilityMi"),
                                        rs.getNullableInt("fogPredawn")?.let { it != 0 },
                                        rs.getNullableLong("fogClearedAt"),
                                    ),
                                ),
                                nativeDailyHighTemp = rs.getNullableFloat("nativeDailyHighTemp"),
                            ),
                            dateOfPrediction = dateOfPrediction,
                            lastConfirmedAt = rs.getLong("lastConfirmedAt"),
                            fetchedAt = fetchedAt,
                            ref = ForecastKey(targetDate, dateOfPrediction, fetchedAt),
                            exactKey = rs.getDouble("locationLat") == keyLat && rs.getDouble("locationLon") == keyLon,
                        ),
                    )
                }
            }
        }
    }

    /** [storedAtSite] on its own connection: the desktop `ForecastPersistRun` Host's daily read. */
    fun storedForecastsAtSite(
        locationLat: Double,
        locationLon: Double,
        source: String,
        start: LocalDate,
        end: LocalDate,
    ): List<DailyForecastWrite.Stored<ForecastKey>> = db.getConnection().use { conn ->
        storedAtSite(conn, LocationMatch.quantize(locationLat), LocationMatch.quantize(locationLon), source, start, end)
    }

    /** A [DailyForecastWrite.Plan]'s rows and re-stamps, in one transaction (the `ForecastPersistRun` Host's daily write). */
    fun writeForecastPlan(
        locationLat: Double,
        locationLon: Double,
        source: String,
        write: List<DailyForecastWrite.Row>,
        restamp: List<ForecastKey>,
        nowMs: Long,
    ) = withWriteLock {
        db.getConnection().use { conn ->
            conn.autoCommit = false
            try {
                writeForecastPlan(conn, LocationMatch.quantize(locationLat), LocationMatch.quantize(locationLon), source, write, restamp, nowMs)
                conn.commit()
            } catch (e: Exception) {
                conn.rollback()
                throw e
            }
        }
    }

    private fun writeForecastPlan(
        conn: Connection,
        keyLat: Double,
        keyLon: Double,
        source: String,
        write: List<DailyForecastWrite.Row>,
        restamp: List<ForecastKey>,
        nowMs: Long,
    ) {
        if (restamp.isNotEmpty()) {
            conn.prepareStatement(
                "UPDATE forecasts SET lastConfirmedAt = ? WHERE targetDate = ? AND dateOfPrediction = ? " +
                    "AND locationLat = ? AND locationLon = ? AND source = ? AND fetchedAt = ?",
            ).use { stmt ->
                for (key in restamp) {
                    stmt.setLong(1, nowMs)
                    stmt.setLong(2, key.targetDate)
                    stmt.setLong(3, key.dateOfPrediction)
                    stmt.setDouble(4, keyLat)
                    stmt.setDouble(5, keyLon)
                    stmt.setString(6, source)
                    stmt.setLong(7, key.fetchedAt)
                    stmt.addBatch()
                }
                stmt.executeBatch()
            }
        }
        if (write.isEmpty()) return
        val sql = """
            INSERT OR REPLACE INTO forecasts
            (targetDate, dateOfPrediction, locationLat, locationLon, highTemp, lowTemp, condition,
             nativeDailyIconToken, isClimateNormal, source, precipProbability, precipAmountMm,
             daytimePrecipProbability, nighttimePrecipProbability, lastConfirmedAt, fetchedAt,
             hindcastHighTemp, hindcastLowTemp, noonCloudPercent, hourlyDayPrecipMax, hourlyNightPrecipMax,
             hourlyDayPrecipPeakAt, fogLevel, fogTopTemp, fogVisibilityMi, fogPredawn,
             nativeDailyHighTemp, fogClearedAt)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """.trimIndent()
        conn.prepareStatement(sql).use { stmt ->
            // The local date of this write (shared with Android), never the UTC date.
            val todayEpoch = PredictionDate.epochMs(nowMs)
            for (row in write) {
                val v = row.values
                stmt.setLong(1, row.date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
                stmt.setLong(2, todayEpoch)
                stmt.setDouble(3, keyLat)
                stmt.setDouble(4, keyLon)
                // NULL is a real value: NWS drops today's low in the evening and ends on a
                // low-only day. Readers handle the gap (DailyPartialDayRepair).
                stmt.setNullableFloat(5, v.highTemp)
                stmt.setNullableFloat(6, v.lowTemp)
                stmt.setString(7, v.condition)
                stmt.setString(8, v.iconToken)
                stmt.setInt(9, 0)
                stmt.setString(10, source)
                stmt.setNullableInt(11, v.precipProbability)
                stmt.setNullableFloat(12, v.precipAmountMm)
                stmt.setNullableInt(13, v.daytimePrecipProbability)
                stmt.setNullableInt(14, v.nighttimePrecipProbability)
                stmt.setLong(15, nowMs)
                stmt.setLong(16, nowMs)
                stmt.setNullableFloat(17, v.hindcastHighTemp)
                stmt.setNullableFloat(18, v.hindcastLowTemp)
                stmt.setNullableInt(19, v.summary.noonCloudPercent)
                stmt.setNullableInt(20, v.summary.dayPrecipMax)
                stmt.setNullableInt(21, v.summary.nightPrecipMax)
                stmt.setNullableLong(22, v.summary.dayPrecipPeakAt)
                stmt.setNullableInt(23, v.summary.fog?.level)
                stmt.setNullableFloat(24, v.summary.fog?.topTempF)
                stmt.setNullableFloat(25, v.summary.fog?.visibilityMi)
                stmt.setNullableInt(26, com.weatherwidget.shared.fog.MorningFog.predawnColumn(v.summary.fog)?.let { if (it) 1 else 0 })
                stmt.setNullableFloat(27, v.nativeDailyHighTemp)
                stmt.setNullableLong(28, com.weatherwidget.shared.fog.MorningFog.clearedAtColumn(v.summary.fog))
                stmt.addBatch()
            }
            stmt.executeBatch()
        }
    }

    /**
     * One fetch's daily rows for [source] at this site: the `:shared` [DailyForecastWrite] rule (same
     * as Android's `ForecastSnapshotStore.saveForecastSnapshot`) decides which rows are written and
     * which existing ones only take this fetch's `lastConfirmedAt` ([nowMs]); this writes the plan.
     */
    fun upsertForecasts(
        locationLat: Double,
        locationLon: Double,
        source: String,
        daily: List<DailyForecast>,
        nowMs: Long = System.currentTimeMillis(),
        userRefresh: Boolean = false,
    ) = withWriteLock {
        val keyLat = LocationMatch.quantize(locationLat)
        val keyLon = LocationMatch.quantize(locationLon)
        val incoming = daily.mapNotNull { d ->
            val date = runCatching { LocalDate.parse(d.date) }.getOrNull() ?: return@mapNotNull null
            DailyForecastWrite.Incoming(
                date = date,
                highTemp = d.highTemp,
                lowTemp = d.lowTemp,
                condition = d.condition,
                iconToken = d.iconToken,
                precipProbability = d.precipProbability,
                precipAmountMm = d.precipAmountMm,
                daytimePrecipProbability = d.daytimePrecipProbability,
                nighttimePrecipProbability = d.nighttimePrecipProbability,
                summary = d.hourlySummary,
                isClimateNormal = d.isClimateNormal,
                periodEndMs = d.periodEndMs,
                nativeDailyHighTemp = d.nativeDailyHighTemp,
            )
        }
        // app_logs writes use their own connection; never call log() inside this transaction.
        var lines: List<DailyForecastWrite.Line> = emptyList()
        db.getConnection().use { conn ->
            conn.autoCommit = false
            try {
                val stored = DailyForecastWrite.readRange(incoming, nowMs)
                    ?.let { storedAtSite(conn, keyLat, keyLon, source, it.start, it.endInclusive) }
                    .orEmpty()
                val plan = DailyForecastWrite.plan(incoming, stored, source, nowMs, lastConfirmedAt = nowMs, userRefresh = userRefresh)
                lines = plan.lines
                writeForecastPlan(conn, keyLat, keyLon, source, plan.write, plan.restamp, nowMs)
                conn.commit()
            } catch (e: Exception) {
                conn.rollback()
                throw e
            }
        }
        lines.forEach { log(tag = it.tag, message = it.message, level = it.level) }
    }

    /**
     * One-time repair for rows written while [upsertForecasts] took "today" from the UTC date:
     * a fetch made after local midnight UTC (17:00 PDT) carries `dateOfPrediction` one day late.
     * Such a row is recognised by `dateOfPrediction` equal to the UTC date of its `fetchedAt`
     * where that differs from the local date, and it is rewritten to
     * `min(local date, targetDate)`, which is what the current writer stores.
     * `fetchedAt` is in the primary key, so no rewrite can collide. [zone] judges every row,
     * including ones fetched while travelling (user's call, 2026-10-05). Returns rows changed.
     */
    fun repairUtcDatedPredictions(zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): Int {
        val msPerDay = 86_400_000L
        db.getConnection().use { conn ->
            data class Fix(val rowid: Long, val dateOfPrediction: Long)
            val fixes = conn.prepareStatement(
                "SELECT rowid, targetDate, dateOfPrediction, fetchedAt FROM forecasts WHERE isClimateNormal = 0",
            ).use { stmt ->
                val rs = stmt.executeQuery()
                buildList {
                    while (rs.next()) {
                        val fetchedAt = rs.getLong("fetchedAt")
                        val utcDay = Math.floorDiv(fetchedAt, msPerDay) * msPerDay
                        val localDay = PredictionDate.epochMs(fetchedAt, zone)
                        val stored = rs.getLong("dateOfPrediction")
                        if (stored != utcDay || utcDay == localDay) continue
                        val repaired = minOf(localDay, rs.getLong("targetDate"))
                        if (repaired != stored) add(Fix(rs.getLong("rowid"), repaired))
                    }
                }
            }
            if (fixes.isEmpty()) return 0
            conn.autoCommit = false
            try {
                conn.prepareStatement("UPDATE forecasts SET dateOfPrediction = ? WHERE rowid = ?").use { stmt ->
                    fixes.forEach { fix ->
                        stmt.setLong(1, fix.dateOfPrediction)
                        stmt.setLong(2, fix.rowid)
                        stmt.addBatch()
                    }
                    stmt.executeBatch()
                }
                conn.commit()
            } catch (e: Exception) {
                conn.rollback()
                throw e
            }
            return fixes.size
        }
    }

    /**
     * Sets [stationType] on every stored [api] row of [stationIds] that carries a different type —
     * a station's type is a property of the station, not of the fetch. Same rule as Android's
     * `ObservationDao.retagStationType`, both called by `ObservationWriteRun`; see plans/261003-raws-station-type.md.
     */
    /** [com.weatherwidget.data.local.HourlyForecastSql.CONFIRM_UNCHANGED] on the exact site key; Room `HourlyForecastDao.confirmUnchanged`. */
    fun confirmUnchangedHourly(locationLat: Double, locationLon: Double, source: String, nowMs: Long): Int = withWriteLock {
        db.getConnection().use { conn ->
            conn.prepareStatement(com.weatherwidget.data.local.HourlyForecastSql.CONFIRM_UNCHANGED).use { stmt ->
                stmt.setLong(1, nowMs)
                stmt.setString(2, source)
                stmt.setDouble(3, locationLat)
                stmt.setDouble(4, locationLon)
                stmt.executeUpdate()
            }
        }
    }

    fun retagStationType(api: String, stationIds: Collection<String>, stationType: StationType): Int {
        if (stationIds.isEmpty()) return 0
        val placeholders = stationIds.joinToString(",") { "?" }
        db.getConnection().use { conn ->
            conn.prepareStatement(
                "UPDATE observations SET stationType = ? WHERE api = ? AND stationId IN ($placeholders) AND stationType != ?",
            ).use { stmt ->
                stmt.setInt(1, stationType.dbCode)
                stmt.setString(2, api)
                stationIds.forEachIndexed { i, id -> stmt.setString(3 + i, id) }
                stmt.setInt(3 + stationIds.size, stationType.dbCode)
                return stmt.executeUpdate()
            }
        }
    }

    /** [api]'s [stationIds] rows on the exact quantized site, `timestamp` in [startMs, endMs). Android: `ObservationDao.getKeysAtSite`. */
    fun observationKeysAtSite(
        api: String,
        stationIds: Collection<String>,
        locationLat: Double,
        locationLon: Double,
        startMs: Long,
        endMs: Long,
    ): List<ObservationWriteRun.StoredKey> {
        if (stationIds.isEmpty()) return emptyList()
        val placeholders = stationIds.joinToString(",") { "?" }
        val result = mutableListOf<ObservationWriteRun.StoredKey>()
        db.getConnection().use { conn ->
            conn.prepareStatement(
                "SELECT stationId, timestamp, stationType FROM observations " +
                    "WHERE api = ? AND stationId IN ($placeholders) AND locationLat = ? AND locationLon = ? " +
                    "AND timestamp >= ? AND timestamp < ?",
            ).use { stmt ->
                var i = 1
                stmt.setString(i++, api)
                stationIds.forEach { stmt.setString(i++, it) }
                stmt.setDouble(i++, locationLat)
                stmt.setDouble(i++, locationLon)
                stmt.setLong(i++, startMs)
                stmt.setLong(i, endMs)
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        result += ObservationWriteRun.StoredKey(
                            rs.getString("stationId"),
                            rs.getLong("timestamp"),
                            StationType.fromDbCode(rs.getInt("stationType")),
                        )
                    }
                }
            }
        }
        return result
    }

    /** Deletes [api]'s [stationId] rows on the exact quantized site at [timestamps]. Android: `ObservationDao.deleteAtSite`. */
    fun deleteObservationsAtSite(
        api: String,
        stationId: String,
        locationLat: Double,
        locationLon: Double,
        timestamps: Collection<Long>,
    ): Int = withWriteLock {
        if (timestamps.isEmpty()) return@withWriteLock 0
        db.getConnection().use { conn ->
            timestamps.chunked(500).sumOf { chunk ->
                conn.prepareStatement(
                    "DELETE FROM observations WHERE api = ? AND stationId = ? AND locationLat = ? AND locationLon = ? " +
                        "AND timestamp IN (${chunk.joinToString(",") { "?" }})",
                ).use { stmt ->
                    stmt.setString(1, api)
                    stmt.setString(2, stationId)
                    stmt.setDouble(3, locationLat)
                    stmt.setDouble(4, locationLon)
                    chunk.forEachIndexed { index, ts -> stmt.setLong(5 + index, ts) }
                    stmt.executeUpdate()
                }
            }
        }
    }

    fun upsertObservations(observations: List<DesktopObservationEntity>) = withWriteLock {
        db.getConnection().use { conn ->
            conn.autoCommit = false
            try {
                val sql = """
                    INSERT OR REPLACE INTO observations 
                    (stationId, stationName, timestamp, temperature, condition, locationLat, locationLon, distanceKm, stationType, fetchedAt, maxTempLast24h, minTempLast24h, api, precipAmountMm, isWebFallback, qcFailed, cloudCover, cloudCoverLow, isMetar, rawMetar, cloudCoverMid, cloudCoverHigh, cloudBaseLowMeters, cloudBaseMidMeters, cloudBaseHighMeters, cloudEnvelopeBaseMeters, cloudEnvelopeTopMeters, cloudVerticalKind, dewPointF)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent()
                conn.prepareStatement(sql).use { stmt ->
                    for (obs in observations) {
                        stmt.setString(1, obs.stationId)
                        stmt.setString(2, obs.stationName)
                        stmt.setLong(3, obs.timestamp)
                        stmt.setFloat(4, obs.temperature)
                        stmt.setString(5, obs.condition)
                        // Quantized like every other coordinate key (and Android's
                        // withQuantizedLocation), so a re-fetch at a jittered fix replaces the row.
                        stmt.setDouble(6, LocationMatch.quantize(obs.locationLat))
                        stmt.setDouble(7, LocationMatch.quantize(obs.locationLon))
                        stmt.setFloat(8, obs.distanceKm)
                        stmt.setInt(9, obs.stationType.dbCode)
                        stmt.setLong(10, obs.fetchedAt)
                        stmt.setNullableFloat(11, obs.maxTempLast24h)
                        stmt.setNullableFloat(12, obs.minTempLast24h)
                        stmt.setString(13, obs.api)
                        stmt.setNullableFloat(14, obs.precipAmountMm)
                        stmt.setInt(15, if (obs.isWebFallback) 1 else 0)
                        stmt.setInt(16, if (obs.qcFailed) 1 else 0)
                        stmt.setNullableInt(17, obs.cloudCover)
                        stmt.setNullableInt(18, obs.cloudCoverLow)
                        stmt.setInt(19, if (obs.isMetar) 1 else 0)
                        stmt.setString(20, obs.rawMetar)
                        stmt.setNullableInt(21, obs.cloudCoverMid)
                        stmt.setNullableInt(22, obs.cloudCoverHigh)
                        stmt.setNullableInt(23, obs.cloudBaseLowMeters)
                        stmt.setNullableInt(24, obs.cloudBaseMidMeters)
                        stmt.setNullableInt(25, obs.cloudBaseHighMeters)
                        stmt.setNullableInt(26, obs.cloudEnvelopeBaseMeters)
                        stmt.setNullableInt(27, obs.cloudEnvelopeTopMeters)
                        stmt.setInt(28, obs.cloudVerticalKind.dbCode)
                        stmt.setNullableFloat(29, obs.dewPointF)
                        stmt.addBatch()
                    }
                    stmt.executeBatch()
                }
                conn.commit()
            } catch (e: Exception) {
                conn.rollback()
                throw e
            }
        }
    }

    fun getLatestObservation(locationLat: Double, locationLon: Double, maxAgeMs: Long): DesktopObservationEntity? {
        val minTimestamp = System.currentTimeMillis() - maxAgeMs
        db.getConnection().use { conn ->
            val sql = """
                SELECT * FROM observations 
                WHERE ${LocationMatch.JDBC_WHERE} AND timestamp >= ?
                ORDER BY timestamp DESC LIMIT 1
            """.trimIndent()
            conn.prepareStatement(sql).use { stmt ->
                stmt.setDouble(1, locationLat)
                stmt.setDouble(2, locationLon)
                stmt.setLong(3, minTimestamp)
                val rs = stmt.executeQuery()
                if (rs.next()) {
                    return DesktopObservationEntity(
                        stationId = rs.getString("stationId"),
                        stationName = rs.getString("stationName"),
                        timestamp = rs.getLong("timestamp"),
                        temperature = rs.getFloat("temperature"),
                        condition = rs.getString("condition"),
                        locationLat = rs.getDouble("locationLat"),
                        locationLon = rs.getDouble("locationLon"),
                        distanceKm = rs.getFloat("distanceKm"),
                        stationType = StationType.fromDbCode(rs.getInt("stationType")),
                        fetchedAt = rs.getLong("fetchedAt"),
                        maxTempLast24h = rs.getNullableFloat("maxTempLast24h"),
                        minTempLast24h = rs.getNullableFloat("minTempLast24h"),
                        api = rs.getString("api"),
                        precipAmountMm = rs.getNullableFloat("precipAmountMm"),
                        isWebFallback = rs.getInt("isWebFallback") == 1,
                        qcFailed = rs.getInt("qcFailed") == 1,
                        cloudCover = rs.getNullableInt("cloudCover"),
                        cloudCoverLow = rs.getNullableInt("cloudCoverLow"),
                        isMetar = rs.getInt("isMetar") == 1,
                        rawMetar = rs.getString("rawMetar"),
                        cloudCoverMid = rs.getNullableInt("cloudCoverMid"),
                        cloudCoverHigh = rs.getNullableInt("cloudCoverHigh"),
                        cloudBaseLowMeters = rs.getNullableInt("cloudBaseLowMeters"),
                        cloudBaseMidMeters = rs.getNullableInt("cloudBaseMidMeters"),
                        cloudBaseHighMeters = rs.getNullableInt("cloudBaseHighMeters"),
                        cloudEnvelopeBaseMeters = rs.getNullableInt("cloudEnvelopeBaseMeters"),
                        cloudEnvelopeTopMeters = rs.getNullableInt("cloudEnvelopeTopMeters"),
                        cloudVerticalKind = CloudVerticalKind.fromDbCode(rs.getInt("cloudVerticalKind")),
                        dewPointF = rs.getNullableFloat("dewPointF"),
                    )
                }
            }
        }
        return null
    }

    /**
     * The blend recompute's write ([com.weatherwidget.shared.actuals.DailyBlendWrite]): only the
     * columns it owns, and only while the row's `updatedAt` is still [expectedUpdatedAt] — a
     * concurrent writer's provenance columns are never overwritten (Android's
     * `DailyHistoryDao.updateBlendIfUnchanged`). Returns the rows updated (0 = changed meanwhile).
     */
    fun updateBlendIfUnchanged(merged: DailyHistory, newUpdatedAt: Long, expectedUpdatedAt: Long): Int =
        db.getConnection().use { conn ->
            conn.prepareStatement(
                """
                UPDATE daily_history SET
                    computedHighTemp = ?, computedLowTemp = ?, computedHighAt = ?, computedLowAt = ?,
                    condition = ?, precipAmountMm = ?, precipDayMm = ?, precipNightMm = ?,
                    lastWriter = ?, updatedAt = ?,
                    observedFogLevel = ?, observedFogTopTemp = ?, observedFogVisibilityMi = ?, observedFogPredawn = ?, observedFogClearedAt = ?
                WHERE date = ? AND source = ? AND locationLat = ? AND locationLon = ? AND updatedAt = ?
                """.trimIndent(),
            ).use { stmt ->
                stmt.setNullableFloat(1, merged.computedHighTemp)
                stmt.setNullableFloat(2, merged.computedLowTemp)
                stmt.setNullableLong(3, merged.computedHighAt)
                stmt.setNullableLong(4, merged.computedLowAt)
                stmt.setString(5, merged.condition)
                stmt.setNullableFloat(6, merged.precipAmountMm)
                stmt.setNullableFloat(7, merged.precipDayMm)
                stmt.setNullableFloat(8, merged.precipNightMm)
                stmt.setString(9, merged.lastWriter)
                stmt.setLong(10, newUpdatedAt)
                stmt.setNullableInt(11, merged.observedFogLevel)
                stmt.setNullableFloat(12, merged.observedFogTopTemp)
                stmt.setNullableFloat(13, merged.observedFogVisibilityMi)
                stmt.setNullableInt(14, merged.observedFogPredawn?.let { if (it) 1 else 0 })
                stmt.setNullableLong(15, merged.observedFogClearedAt)
                stmt.setLong(16, merged.date)
                stmt.setString(17, merged.source)
                stmt.setDouble(18, merged.locationLat)
                stmt.setDouble(19, merged.locationLon)
                stmt.setLong(20, expectedUpdatedAt)
                stmt.executeUpdate()
            }
        }

    /** Every row is filed under its rounded site ([DailyHistoryKey]), the same boundary Room applies. */
    fun upsertDailyHistory(extremes: List<DailyHistory>) {
        db.getConnection().use { conn ->
            conn.autoCommit = false
            try {
                insertDailyHistory(conn, extremes.map(DailyHistoryKey::quantized))
                conn.commit()
            } catch (e: Exception) {
                conn.rollback()
                throw e
            }
        }
    }

    /**
     * One-time move of every `daily_history` row onto its rounded key, colliding fragments merged
     * ([DailyHistoryKey.mergeAll]). Idempotent: once every row is rounded and alone, it reads and
     * returns 0. Returns the rows rewritten.
     */
    fun quantizeDailyHistoryKeys(): Int {
        val rows = db.getConnection().use { conn ->
            conn.createStatement().use { stmt ->
                stmt.executeQuery("SELECT * FROM daily_history").use { rs ->
                    buildList { while (rs.next()) add(readDailyHistoryRow(rs)) }
                }
            }
        }
        val merged = DailyHistoryKey.mergeAll(rows)
        if (merged.size == rows.size && rows.all(DailyHistoryKey::isQuantized)) return 0
        db.getConnection().use { conn ->
            conn.autoCommit = false
            try {
                conn.createStatement().use { it.execute("DELETE FROM daily_history") }
                insertDailyHistory(conn, merged)
                conn.commit()
            } catch (e: Exception) {
                conn.rollback()
                throw e
            }
        }
        return merged.size
    }

    private fun insertDailyHistory(conn: java.sql.Connection, extremes: List<DailyHistory>) {
        val sql = """
            INSERT OR REPLACE INTO daily_history
            (date, source, locationLat, locationLon, computedHighTemp, computedLowTemp, condition, updatedAt, precipAmountMm, precipDayMm, precipNightMm, forecastDayPrecipChance, forecastNightPrecipChance, forecastHighTemp, forecastLowTemp, forecastPrecipAmountMm, noonCloudPercent, apiHighTemp, apiLowTemp, apiStationId, apiStationDistanceKm, actualsSource, lastWriter, computedHighAt, computedLowAt, priorForecastHighTemp, priorForecastLowTemp, observedFogLevel, observedFogTopTemp, observedFogVisibilityMi, observedFogPredawn, forecastDayPrecipPeakAt, nativeDailyHighTemp, priorNativeDailyHighTemp, observedFogClearedAt)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """.trimIndent()
        conn.prepareStatement(sql).use { stmt ->
            for (ex in extremes) {
                stmt.setLong(1, ex.date)
                stmt.setString(2, ex.source)
                stmt.setDouble(3, ex.locationLat)
                stmt.setDouble(4, ex.locationLon)
                stmt.setNullableFloat(5, ex.computedHighTemp)
                stmt.setNullableFloat(6, ex.computedLowTemp)
                stmt.setString(7, ex.condition)
                stmt.setLong(8, ex.updatedAt)
                stmt.setNullableFloat(9, ex.precipAmountMm)
                stmt.setNullableFloat(10, ex.precipDayMm)
                stmt.setNullableFloat(11, ex.precipNightMm)
                stmt.setNullableInt(12, ex.forecastDayPrecipChance)
                stmt.setNullableInt(13, ex.forecastNightPrecipChance)
                stmt.setNullableFloat(14, ex.forecastHighTemp)
                stmt.setNullableFloat(15, ex.forecastLowTemp)
                stmt.setNullableFloat(16, ex.forecastPrecipAmountMm)
                stmt.setNullableInt(17, ex.noonCloudPercent)
                stmt.setNullableFloat(18, ex.apiHighTemp)
                stmt.setNullableFloat(19, ex.apiLowTemp)
                stmt.setString(20, ex.apiStationId)
                stmt.setNullableFloat(21, ex.apiStationDistanceKm)
                stmt.setString(22, ex.actualsSource)
                stmt.setString(23, ex.lastWriter)
                stmt.setNullableLong(24, ex.computedHighAt)
                stmt.setNullableLong(25, ex.computedLowAt)
                stmt.setNullableFloat(26, ex.priorForecastHighTemp)
                stmt.setNullableFloat(27, ex.priorForecastLowTemp)
                stmt.setNullableInt(28, ex.observedFogLevel)
                stmt.setNullableFloat(29, ex.observedFogTopTemp)
                stmt.setNullableFloat(30, ex.observedFogVisibilityMi)
                stmt.setNullableInt(31, ex.observedFogPredawn?.let { if (it) 1 else 0 })
                stmt.setNullableLong(32, ex.forecastDayPrecipPeakAt)
                stmt.setNullableFloat(33, ex.nativeDailyHighTemp)
                stmt.setNullableFloat(34, ex.priorNativeDailyHighTemp)
                stmt.setNullableLong(35, ex.observedFogClearedAt)
                stmt.addBatch()
            }
            stmt.executeBatch()
        }
    }

    /**
     * Deletes rows past [com.weatherwidget.data.local.RetentionPolicy] — the same policy Android
     * applies (daily_history 18 months, network_usage and api_usage_stats 90 days, everything else —
     * source_view_days included — at most a month).
     *
     * [protectedLogTags] survive the app_logs window: desktop keeps a few permanent "done" markers
     * in app_logs (one-time backfills), and losing them would re-run those backfills and stop the
     * history prune, which is gated on them.
     */
    fun applyRetention(nowMs: Long, protectedLogTags: Collection<String> = emptyList()) {
        val policy = com.weatherwidget.data.local.RetentionPolicy
        val defaultCutoff = policy.daysAgo(nowMs, policy.DEFAULT_DAYS)
        db.getConnection().use { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute("DELETE FROM forecasts WHERE fetchedAt < $defaultCutoff")
                stmt.execute("DELETE FROM daily_history WHERE updatedAt < ${policy.daysAgo(nowMs, policy.DAILY_HISTORY_DAYS)}")
                stmt.execute("DELETE FROM station_cache WHERE updatedAt < $defaultCutoff")
                stmt.execute("DELETE FROM current_status WHERE updatedAt < $defaultCutoff")
                stmt.execute("DELETE FROM network_usage WHERE timestamp < ${policy.daysAgo(nowMs, policy.USAGE_DAYS)}")
                stmt.execute("DELETE FROM api_usage_stats WHERE date < ${policy.daysAgo(nowMs, policy.USAGE_DAYS)}")
                stmt.execute(
                    "DELETE FROM source_view_days WHERE date < " +
                        com.weatherwidget.shared.sourceview.SourceViewTally.retentionCutoffMs(nowMs, java.time.ZoneId.systemDefault()),
                )
            }
            conn.prepareStatement(
                "DELETE FROM app_logs WHERE timestamp < ?" +
                    if (protectedLogTags.isEmpty()) "" else " AND tag NOT IN (${protectedLogTags.joinToString(",") { "?" }})",
            ).use { st ->
                st.setLong(1, policy.hoursAgo(nowMs, policy.APP_LOG_HOURS))
                protectedLogTags.forEachIndexed { i, tag -> st.setString(i + 2, tag) }
                st.executeUpdate()
            }
        }
    }

    /** Raw observations behind the archive; runs in the housekeeping pass only ([HistoryPruneRun]). */
    fun deleteOldObservations(cutoffMs: Long) {
        db.getConnection().use { conn ->
            conn.prepareStatement("DELETE FROM observations WHERE timestamp < ?").use { st ->
                st.setLong(1, cutoffMs)
                st.executeUpdate()
            }
        }
    }

    fun deleteOldHourlyActuals(cutoffMs: Long) {
        db.getConnection().use { conn ->
            conn.prepareStatement("DELETE FROM hourly_actuals WHERE hourMs < ?").use { st ->
                st.setLong(1, cutoffMs)
                st.executeUpdate()
            }
        }
    }

    fun latestArchivedHour(): Long? = singleLong("SELECT MAX(hourMs) FROM hourly_actuals")

    // --- radar_frames (RadarFrameSql; Android RadarFrameDao) ---

    /** Stored frames are kept: a frame is read once ([RadarNowSampler.FrameStore.insertFrames]). */
    fun insertRadarFrames(rows: List<com.weatherwidget.shared.radar.RadarFrameRow>) {
        if (rows.isEmpty()) return
        db.getConnection().use { conn ->
            conn.autoCommit = false
            try {
                conn.prepareStatement(
                    "INSERT OR IGNORE INTO radar_frames (locationLat, locationLon, frameTimeMs, red, green, blue, alpha, stationRain, fetchedAt) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                ).use { st ->
                    rows.forEach { r ->
                        st.setDouble(1, r.locationLat)
                        st.setDouble(2, r.locationLon)
                        st.setLong(3, r.frameTimeMs)
                        st.setInt(4, r.red)
                        st.setInt(5, r.green)
                        st.setInt(6, r.blue)
                        st.setInt(7, r.alpha)
                        st.setInt(8, if (r.stationRain) 1 else 0)
                        st.setLong(9, r.fetchedAt)
                        st.addBatch()
                    }
                    st.executeBatch()
                }
                conn.commit()
            } catch (e: Exception) {
                conn.rollback()
                throw e
            } finally {
                conn.autoCommit = true
            }
        }
    }

    /** The site's newest stored frame time, null when none. */
    fun newestRadarFrameMs(locationLat: Double, locationLon: Double): Long? = db.getConnection().use { conn ->
        conn.prepareStatement("SELECT MAX(frameTimeMs) FROM radar_frames WHERE ${LocationMatch.JDBC_SAME_SITE_WHERE}").use { st ->
            st.setDouble(1, locationLat)
            st.setDouble(2, locationLon)
            st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1).takeUnless { rs.wasNull() } else null }
        }
    }

    /**
     * The site's wet frames (an echo: alpha ≥ [com.weatherwidget.shared.observations.RadarNowSample.ECHO_MIN_ALPHA])
     * in [startMs, endMs), oldest first. Every reader needs only these, and dry frames are most of the
     * table (144 a day per site).
     */
    fun getWetRadarFrames(locationLat: Double, locationLon: Double, startMs: Long, endMs: Long): List<com.weatherwidget.shared.radar.RadarFrameRow> =
        db.getConnection().use { conn ->
            conn.prepareStatement(
                "SELECT * FROM radar_frames WHERE ${LocationMatch.JDBC_SAME_SITE_WHERE} AND frameTimeMs >= ? AND frameTimeMs < ? " +
                    "AND alpha >= ${com.weatherwidget.shared.observations.RadarNowSample.ECHO_MIN_ALPHA} ORDER BY frameTimeMs ASC",
            ).use { st ->
                st.setDouble(1, locationLat)
                st.setDouble(2, locationLon)
                st.setLong(3, startMs)
                st.setLong(4, endMs)
                st.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(
                                com.weatherwidget.shared.radar.RadarFrameRow(
                                    locationLat = rs.getDouble("locationLat"),
                                    locationLon = rs.getDouble("locationLon"),
                                    frameTimeMs = rs.getLong("frameTimeMs"),
                                    red = rs.getInt("red"),
                                    green = rs.getInt("green"),
                                    blue = rs.getInt("blue"),
                                    alpha = rs.getInt("alpha"),
                                    stationRain = rs.getInt("stationRain") != 0,
                                    fetchedAt = rs.getLong("fetchedAt"),
                                ),
                            )
                        }
                    }
                }
            }
        }

    /** Sets `stationRain` on the site's frames at [frameTimesMs] (never clears it). */
    fun markRadarStationRain(locationLat: Double, locationLon: Double, frameTimesMs: List<Long>) {
        if (frameTimesMs.isEmpty()) return
        db.getConnection().use { conn ->
            conn.prepareStatement(
                "UPDATE radar_frames SET stationRain = 1 WHERE ${LocationMatch.JDBC_SAME_SITE_WHERE} AND frameTimeMs = ?",
            ).use { st ->
                frameTimesMs.forEach { t ->
                    st.setDouble(1, locationLat)
                    st.setDouble(2, locationLon)
                    st.setLong(3, t)
                    st.addBatch()
                }
                st.executeBatch()
            }
        }
    }

    fun deleteOldRadarFrames(cutoffMs: Long) {
        db.getConnection().use { conn ->
            conn.prepareStatement("DELETE FROM radar_frames WHERE frameTimeMs < ?").use { st ->
                st.setLong(1, cutoffMs)
                st.executeUpdate()
            }
        }
    }

    fun oldestObservation(): Long? = singleLong("SELECT MIN(timestamp) FROM observations")

    private fun singleLong(sql: String): Long? = db.getConnection().use { conn ->
        conn.createStatement().use { st ->
            st.executeQuery(sql).use { rs -> if (rs.next()) rs.getLong(1).takeUnless { rs.wasNull() } else null }
        }
    }

    /** Exact stored sites of the observations in [startMs, endMs), with their row counts. */
    fun observationSites(startMs: Long, endMs: Long): Map<Pair<Double, Double>, Int> = db.getConnection().use { conn ->
        conn.prepareStatement(
            "SELECT locationLat, locationLon, COUNT(*) FROM observations WHERE timestamp >= ? AND timestamp < ? " +
                "GROUP BY locationLat, locationLon",
        ).use { st ->
            st.setLong(1, startMs)
            st.setLong(2, endMs)
            st.executeQuery().use { rs ->
                buildMap { while (rs.next()) put(rs.getDouble(1) to rs.getDouble(2), rs.getInt(3)) }
            }
        }
    }

    /** Frozen: an existing hour is never rewritten. */
    fun insertHourlyActuals(rows: List<com.weatherwidget.data.model.HourlyActual>) {
        if (rows.isEmpty()) return
        db.getConnection().use { conn ->
            conn.autoCommit = false
            try {
                conn.prepareStatement(
                    "INSERT OR IGNORE INTO hourly_actuals (hourMs, source, locationLat, locationLon, temperature, " +
                        "precipAmountMm, cloudCover, cloudCoverLow, cloudCoverMid, cloudCoverHigh, archivedAt) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                ).use { st ->
                    rows.forEach { r ->
                        st.setLong(1, r.hourMs)
                        st.setString(2, r.source)
                        st.setDouble(3, r.locationLat)
                        st.setDouble(4, r.locationLon)
                        st.setObject(5, r.temperature?.toDouble())
                        st.setObject(6, r.precipAmountMm?.toDouble())
                        st.setObject(7, r.cloudCover)
                        st.setObject(8, r.cloudCoverLow)
                        st.setObject(9, r.cloudCoverMid)
                        st.setObject(10, r.cloudCoverHigh)
                        st.setLong(11, r.archivedAt)
                        st.addBatch()
                    }
                    st.executeBatch()
                }
                conn.commit()
            } catch (e: Exception) {
                conn.rollback()
                throw e
            } finally {
                conn.autoCommit = true
            }
        }
    }

    /** This source's archived hours in [startMs, endMs) at the site, oldest first. */
    fun getHourlyActuals(
        locationLat: Double,
        locationLon: Double,
        source: String,
        startMs: Long,
        endMs: Long,
    ): List<com.weatherwidget.data.model.HourlyActual> = db.getConnection().use { conn ->
        conn.prepareStatement(
            "SELECT * FROM hourly_actuals WHERE ${LocationMatch.JDBC_WHERE} AND source = ? AND hourMs >= ? AND hourMs < ? " +
                "ORDER BY hourMs ASC",
        ).use { st ->
            st.setDouble(1, locationLat)
            st.setDouble(2, locationLon)
            st.setString(3, source)
            st.setLong(4, startMs)
            st.setLong(5, endMs)
            st.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        add(
                            com.weatherwidget.data.model.HourlyActual(
                                hourMs = rs.getLong("hourMs"),
                                source = rs.getString("source"),
                                locationLat = rs.getDouble("locationLat"),
                                locationLon = rs.getDouble("locationLon"),
                                temperature = rs.getNullableFloat("temperature"),
                                precipAmountMm = rs.getNullableFloat("precipAmountMm"),
                                cloudCover = rs.getNullableInt("cloudCover"),
                                cloudCoverLow = rs.getNullableInt("cloudCoverLow"),
                                cloudCoverMid = rs.getNullableInt("cloudCoverMid"),
                                cloudCoverHigh = rs.getNullableInt("cloudCoverHigh"),
                                archivedAt = rs.getLong("archivedAt"),
                            ),
                        )
                    }
                }
            }
        }
    }

    /** The age limit on `hourly_forecasts`, by forecast hour; runs in the housekeeping pass, not on every fetch. */
    fun deleteOldHourlyForecasts(cutoffMs: Long) {
        db.getConnection().use { conn ->
            conn.prepareStatement("DELETE FROM hourly_forecasts WHERE dateTime < ?").use { st ->
                st.setLong(1, cutoffMs)
                st.executeUpdate()
            }
        }
    }

    /** Result of [pruneHourlyHistorySnapshots]. */
    data class HistoryPruneResult(val days: Int, val scanned: Int, val deleted: Int, val elapsedMs: Long)

    /**
     * Deletes the `hourly_forecasts` snapshots no reader uses — the shared
     * [com.weatherwidget.data.local.HistorySnapshotRetention] rule, run one local day of hours at a
     * time in its own transaction (the rule is about local calendar days, which SQL date math gets
     * wrong across DST). See performance/260929-hourly-history-snapshot-retention.md.
     */
    fun pruneHourlyHistorySnapshots(zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): HistoryPruneResult {
        val startNs = System.nanoTime()
        var days = 0
        var scanned = 0
        var deleted = 0
        db.getConnection().use { conn ->
            val (min, max) = conn.createStatement().use { st ->
                st.executeQuery("SELECT MIN(dateTime), MAX(dateTime) FROM hourly_forecasts").use { rs ->
                    if (!rs.next() || rs.getObject(1) == null) return HistoryPruneResult(0, 0, 0, 0)
                    rs.getLong(1) to rs.getLong(2)
                }
            }
            var day = java.time.Instant.ofEpochMilli(min).atZone(zone).toLocalDate()
            val lastDay = java.time.Instant.ofEpochMilli(max).atZone(zone).toLocalDate()
            val select = conn.prepareStatement(
                "SELECT dateTime, source, locationLat, locationLon, timestampToGroupPredictions, fetchedAt, " +
                    "cloudCover, cloudCoverLow, cloudCoverMid, cloudCoverHigh, precipProbability, precipAmountMm, issuedAt " +
                    "FROM hourly_forecasts WHERE dateTime >= ? AND dateTime < ?",
            )
            val delete = conn.prepareStatement(
                "DELETE FROM hourly_forecasts WHERE dateTime = ? AND source = ? AND locationLat = ? " +
                    "AND locationLon = ? AND timestampToGroupPredictions = ?",
            )
            try {
                while (!day.isAfter(lastDay)) {
                    select.setLong(1, day.atStartOfDay(zone).toInstant().toEpochMilli())
                    select.setLong(2, day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli())
                    val rows = mutableListOf<com.weatherwidget.data.local.HistorySnapshotRetention.Row>()
                    select.executeQuery().use { rs ->
                        fun int(col: String): Int? = rs.getInt(col).takeUnless { rs.wasNull() }
                        while (rs.next()) {
                            rows += com.weatherwidget.data.local.HistorySnapshotRetention.Row(
                                source = rs.getString("source"),
                                dateTime = rs.getLong("dateTime"),
                                lat = rs.getDouble("locationLat"),
                                lon = rs.getDouble("locationLon"),
                                bucket = rs.getLong("timestampToGroupPredictions"),
                                fetchedAt = rs.getLong("fetchedAt"),
                                cloudCover = int("cloudCover"),
                                cloudCoverLow = int("cloudCoverLow"),
                                cloudCoverMid = int("cloudCoverMid"),
                                cloudCoverHigh = int("cloudCoverHigh"),
                                precipProbability = int("precipProbability"),
                                precipAmountMm = rs.getFloat("precipAmountMm").takeUnless { rs.wasNull() },
                                issuedAt = rs.getLong("issuedAt").takeUnless { rs.wasNull() },
                            )
                        }
                    }
                    if (rows.isNotEmpty()) {
                        val keep = com.weatherwidget.data.local.HistorySnapshotRetention.keptKeys(rows, zone)
                        val doomed = rows.filter { it.key !in keep }
                        if (doomed.isNotEmpty()) {
                            conn.autoCommit = false
                            try {
                                for (r in doomed) {
                                    delete.setLong(1, r.dateTime)
                                    delete.setString(2, r.source)
                                    delete.setDouble(3, r.lat)
                                    delete.setDouble(4, r.lon)
                                    delete.setLong(5, r.bucket)
                                    delete.addBatch()
                                }
                                delete.executeBatch()
                                conn.commit()
                            } catch (e: Exception) {
                                conn.rollback()
                                throw e
                            } finally {
                                conn.autoCommit = true
                            }
                        }
                        scanned += rows.size
                        deleted += doomed.size
                    }
                    days++
                    day = day.plusDays(1)
                }
            } finally {
                select.close()
                delete.close()
            }
        }
        val result = HistoryPruneResult(days, scanned, deleted, (System.nanoTime() - startNs) / 1_000_000)
        log(
            "HISTORY_PRUNE",
            "days=${result.days} scanned=${result.scanned} deleted=${result.deleted} " +
                "kept=${result.scanned - result.deleted} ms=${result.elapsedMs}",
        )
        return result
    }

    /** Bytes on SQLite's free list: space DELETE released but the file still holds. */
    fun freelistBytes(): Long = db.getConnection().use { conn ->
        conn.createStatement().use { st ->
            val pages = st.executeQuery("PRAGMA freelist_count").use { rs -> if (rs.next()) rs.getLong(1) else 0L }
            val size = st.executeQuery("PRAGMA page_size").use { rs -> if (rs.next()) rs.getLong(1) else 0L }
            pages * size
        }
    }

    /**
     * Rewrites the file without its free pages. Needs an exclusive lock: the daemon and UI share this
     * file, so a busy database throws — callers treat that as "try again next time".
     */
    fun vacuum() {
        db.getConnection().use { conn -> conn.createStatement().use { it.execute("VACUUM") } }
    }

    fun getCachedStations(cacheKey: String, maxAgeMs: Long): List<NwsApi.StationInfo>? {
        val minUpdatedAt = System.currentTimeMillis() - maxAgeMs
        db.getConnection().use { conn ->
            conn.prepareStatement("SELECT stations FROM station_cache WHERE cacheKey = ? AND updatedAt >= ?").use { stmt ->
                stmt.setString(1, cacheKey)
                stmt.setLong(2, minUpdatedAt)
                val rs = stmt.executeQuery()
                if (rs.next()) {
                    return rs.getString("stations")
                        .split("|")
                        .mapNotNull(NwsApi.Companion::decodeStationInfo)
                }
            }
        }
        return null
    }

    /**
     * Reads a `station_cache` entry regardless of age so callers ([NwsStationDiscovery]) can both
     * serve fresh hits and fall back to expired cached stations if NWS `/points/` or `/stations`
     * fails.
     */
    fun getCachedStationsEntry(cacheKey: String): Pair<List<NwsApi.StationInfo>, Long>? {
        db.getConnection().use { conn ->
            conn.prepareStatement("SELECT stations, updatedAt FROM station_cache WHERE cacheKey = ?").use { stmt ->
                stmt.setString(1, cacheKey)
                val rs = stmt.executeQuery()
                if (rs.next()) {
                    val stations = rs.getString("stations")
                        .split("|")
                        .mapNotNull(NwsApi.Companion::decodeStationInfo)
                    return stations to rs.getLong("updatedAt")
                }
            }
        }
        return null
    }

    fun upsertStationCache(cacheKey: String, stations: List<NwsApi.StationInfo>, updatedAtMs: Long = System.currentTimeMillis()) {
        db.getConnection().use { conn ->
            conn.prepareStatement(
                """
                INSERT OR REPLACE INTO station_cache (cacheKey, stations, updatedAt)
                VALUES (?, ?, ?)
                """.trimIndent()
            ).use { stmt ->
                stmt.setString(1, cacheKey)
                stmt.setString(2, stations.joinToString("|", transform = NwsApi.Companion::encodeStationInfo))
                stmt.setLong(3, updatedAtMs)
                stmt.executeUpdate()
            }
        }
    }

    /**
     * Replaces this location's cached climate normals with 12 monthly-mean rows (keyed "MM-15").
     * Clears other locations first so the cache holds one location at a time (matches Android).
     */
    fun upsertClimateNormals(locationKey: String, monthlyHigh: Map<Int, Float>, monthlyLow: Map<Int, Float>) {
        db.getConnection().use { conn ->
            conn.autoCommit = false
            try {
                conn.prepareStatement("DELETE FROM climate_normals WHERE locationKey != ?").use { stmt ->
                    stmt.setString(1, locationKey)
                    stmt.executeUpdate()
                }
                val now = System.currentTimeMillis()
                conn.prepareStatement(
                    """
                    INSERT OR REPLACE INTO climate_normals (monthDay, locationKey, highTemp, lowTemp, fetchedAt)
                    VALUES (?, ?, ?, ?, ?)
                    """.trimIndent()
                ).use { stmt ->
                    for (month in 1..12) {
                        val high = monthlyHigh[month] ?: continue
                        val low = monthlyLow[month] ?: continue
                        stmt.setString(1, "${month.toString().padStart(2, '0')}-15")
                        stmt.setString(2, locationKey)
                        stmt.setFloat(3, high)
                        stmt.setFloat(4, low)
                        stmt.setLong(5, now)
                        stmt.addBatch()
                    }
                    stmt.executeBatch()
                }
                conn.commit()
            } catch (e: Exception) {
                conn.rollback()
                throw e
            } finally {
                conn.autoCommit = true
            }
        }
    }

    /** Reads this location's 12 cached monthly normals as (month -> high, month -> low); empty if none. */
    fun getClimateNormals(locationKey: String): Pair<Map<Int, Float>, Map<Int, Float>> {
        val monthlyHigh = mutableMapOf<Int, Float>()
        val monthlyLow = mutableMapOf<Int, Float>()
        db.getConnection().use { conn ->
            conn.prepareStatement("SELECT monthDay, highTemp, lowTemp FROM climate_normals WHERE locationKey = ?").use { stmt ->
                stmt.setString(1, locationKey)
                val rs = stmt.executeQuery()
                while (rs.next()) {
                    val month = rs.getString("monthDay").take(2).toInt()
                    monthlyHigh[month] = rs.getFloat("highTemp")
                    monthlyLow[month] = rs.getFloat("lowTemp")
                }
            }
        }
        return monthlyHigh to monthlyLow
    }

    /**
     * Appends an app-log row. Best-effort: a logging failure must never break a fetch, so any error
     * is reported to the console logger and swallowed (this is the persistence backstop, not the
     * primary log path). [timestampMs] is when the event happened: a queued row (`DesktopAppLogQueue`)
     * is written later, but keeps its place in the log.
     */
    fun log(tag: String, message: String, level: String = "INFO", timestampMs: Long = System.currentTimeMillis()) {
        // Redacted at the write point so no caller can leak a `token=`/`appid=`/`key=` URL from
        // exception text into app_logs. See ApiKeyRedaction.
        val safe = com.weatherwidget.data.remote.ApiKeyRedaction.redact(message)
        // VERBOSE is console-only and never persisted, as in Android's AppLogDao.log. Shared runners
        // pass it through their Host: DAILY_HISTORY_BLEND alone was 43% of this table's text.
        if (level == "VERBOSE") {
            Log.v(tag, safe)
            return
        }
        try {
            db.getConnection().use { conn ->
                conn.prepareStatement(
                    "INSERT INTO app_logs (timestamp, level, tag, message) VALUES (?, ?, ?, ?)"
                ).use { stmt ->
                    stmt.setLong(1, timestampMs)
                    stmt.setString(2, level)
                    stmt.setString(3, tag)
                    stmt.setString(4, safe)
                    stmt.executeUpdate()
                }
            }
        } catch (e: Exception) {
            Log.w("DesktopWeatherDao", "app_logs write failed: $e")
        }
    }

    /**
     * One-time scrub of historical app_logs rows that still embed API credentials in their message
     * (Ktor exception text carries the full request URL — `token=…`, `appid=…`, `key=…`).
     * Rewrites only rows whose message actually changes. Idempotent; callers gate on a marker so
     * the scan is not repeated every refresh.
     */
    fun scrubCredentialsFromAppLogs(): Int {
        var updated = 0
        db.getConnection().use { conn ->
            conn.prepareStatement(
                "SELECT id, message FROM app_logs WHERE message LIKE '%token=%' OR message LIKE '%appid=%' " +
                    "OR message LIKE '%api_key=%' OR message LIKE '%apikey=%' OR message LIKE '%key=%'",
            ).use { stmt ->
                val rs = stmt.executeQuery()
                val rewrites = mutableListOf<Pair<Long, String>>()
                while (rs.next()) {
                    val id = rs.getLong(1)
                    val message = rs.getString(2) ?: continue
                    val redacted = com.weatherwidget.data.remote.ApiKeyRedaction.redact(message)
                    if (redacted != message) rewrites.add(id to redacted)
                }
                if (rewrites.isNotEmpty()) {
                    conn.prepareStatement("UPDATE app_logs SET message = ? WHERE id = ?").use { update ->
                        for ((id, redacted) in rewrites) {
                            update.setString(1, redacted)
                            update.setLong(2, id)
                            update.executeUpdate()
                            updated++
                        }
                    }
                }
            }
        }
        return updated
    }

    fun getLatestLogByTagAndMessagePrefix(
        tag: String,
        messagePrefix: String,
    ): DesktopLogEntity? {
        db.getConnection().use { conn ->
            conn.prepareStatement(
                """
                SELECT timestamp, level, tag, message
                FROM app_logs
                WHERE tag = ? AND message LIKE ?
                ORDER BY timestamp DESC, id DESC
                LIMIT 1
                """.trimIndent(),
            ).use { stmt ->
                stmt.setString(1, tag)
                stmt.setString(2, "$messagePrefix%")
                val rs = stmt.executeQuery()
                if (rs.next()) {
                    return DesktopLogEntity(
                        timestamp = rs.getLong("timestamp"),
                        level = rs.getString("level"),
                        tag = rs.getString("tag"),
                        message = rs.getString("message"),
                    )
                }
            }
        }
        return null
    }

    /**
     * [source]'s last answered forecast fetch at THIS site: the per-site `FORECAST_LONG_FETCH` marker
     * (`DesktopForecastHorizon`), Android's `getLastLongFetch(source, lat, lon)`. Null when this site
     * was never fetched, or not within the 72 h app_logs keep, which reads as stale.
     *
     * Freshness and throttle checks use this, never the site-blind [getLastSuccessfulFetch]: after a
     * move, a fetch at the old site made Settings → Refresh data skip a source whose data at the new
     * site was 10 h old (2026-11-21, plans/261121-desktop-location-change-freshness-and-config-clobber.md).
     */
    fun getLastSuccessfulFetch(source: String, latitude: Double, longitude: Double): Long? =
        getLatestLogByTagAndMessagePrefix(
            FORECAST_FETCH_MARKER_TAG,
            forecastFetchMarkerPrefix(source, latitude, longitude),
        )?.timestamp

    /** Records a successful observation fetch for [feedId] at this quantized site. */
    fun recordObservationFeedFetch(
        feedId: String,
        latitude: Double,
        longitude: Double,
        timestampMs: Long = System.currentTimeMillis(),
    ) = log(
        OBSERVATION_FETCH_MARKER_TAG,
        observationFetchMarkerPrefix(feedId, latitude, longitude),
        "INFO",
        timestampMs,
    )

    /** Last successful observation fetch for [feedId] at this quantized site, or null if none. */
    fun getLastObservationFeedFetch(feedId: String, latitude: Double, longitude: Double): Long? =
        getLatestLogByTagAndMessagePrefix(
            OBSERVATION_FETCH_MARKER_TAG,
            observationFetchMarkerPrefix(feedId, latitude, longitude),
        )?.timestamp

    /**
     * True when a `REFRESH` success row for [source] was logged after `(afterTimestamp, afterRowId)`.
     * Compares `(timestamp, id)` so a `SOURCE_RETRY_ARMED` row written in the same millisecond after
     * a `REFRESH` (incomplete-horizon retry) is not mistakenly treated as already cleared.
     */
    fun hasSuccessfulFetchAfter(source: String, afterTimestamp: Long, afterRowId: Long): Boolean {
        db.getConnection().use { conn ->
            conn.prepareStatement(
                "SELECT 1 FROM app_logs WHERE tag = 'REFRESH' AND level = 'INFO' AND message LIKE ? " +
                    "AND (timestamp > ? OR (timestamp = ? AND id > ?)) LIMIT 1"
            ).use { stmt ->
                stmt.setString(1, "source=$source %")
                stmt.setLong(2, afterTimestamp)
                stmt.setLong(3, afterTimestamp)
                stmt.setLong(4, afterRowId)
                return stmt.executeQuery().next()
            }
        }
    }

    /** Site-blind: the newest `REFRESH` row for [source] anywhere. Not for freshness; see the per-site overload. */
    fun getLastSuccessfulFetch(source: String? = null): Long? {
        db.getConnection().use { conn ->
            val sql = if (source != null) {
                "SELECT MAX(timestamp) FROM app_logs WHERE tag = 'REFRESH' AND level = 'INFO' AND message LIKE ?"
            } else {
                "SELECT MAX(timestamp) FROM app_logs WHERE tag = 'REFRESH' AND level = 'INFO'"
            }
            conn.prepareStatement(sql).use { stmt ->
                if (source != null) {
                    stmt.setString(1, "source=$source %")
                }
                val rs = stmt.executeQuery()
                if (rs.next()) {
                    val ts = rs.getLong(1)
                    return if (ts > 0L) ts else null
                }
            }
        }
        return null
    }

    fun getLastSuccessfulObservationFetch(source: String? = null): Long? {
        db.getConnection().use { conn ->
            val sql = if (source != null) {
                """
                    SELECT MAX(timestamp) FROM app_logs
                    WHERE tag IN ('REFRESH', 'OBS_REFRESH') AND level = 'INFO' AND message LIKE ?
                """.trimIndent()
            } else {
                "SELECT MAX(timestamp) FROM app_logs WHERE tag IN ('REFRESH', 'OBS_REFRESH') AND level = 'INFO'"
            }
            conn.prepareStatement(sql).use { stmt ->
                if (source != null) {
                    stmt.setString(1, "source=$source %")
                }
                val rs = stmt.executeQuery()
                if (rs.next()) {
                    val ts = rs.getLong(1)
                    return if (ts > 0L) ts else null
                }
            }
        }
        return null
    }

    /**
     * Timestamp of the newest stored observation row for [api] at this site, or null when there is
     * none. Used by [com.weatherwidget.shared.util.MetarFetchWindow] so a routine refresh only
     * requests the gap since the last store instead of the full 24 h.
     */
    fun getNewestObservationTimestampForApi(api: String, latitude: Double, longitude: Double): Long? {
        db.getConnection().use { conn ->
            conn.prepareStatement(
                "SELECT MAX(timestamp) FROM observations WHERE api = ? AND ${LocationMatch.JDBC_SAME_SITE_WHERE}",
            ).use { stmt ->
                stmt.setString(1, api)
                stmt.setDouble(2, latitude)
                stmt.setDouble(3, longitude)
                val rs = stmt.executeQuery()
                if (rs.next()) {
                    val ts = rs.getLong(1)
                    return if (rs.wasNull()) null else ts
                }
            }
        }
        return null
    }

    /**
     * The newest durable fetch time for the observation feed that actually supplies current
     * temperature. This is intentionally provider- and location-specific: a recent native
     * Open-Meteo row must not make borrowed METAR actuals look fresh, and another saved location
     * must not suppress this location's refresh.
     */
    fun getLatestObservationFetchedAt(
        locationLat: Double,
        locationLon: Double,
        providerId: String,
    ): Long? {
        db.getConnection().use { conn ->
            conn.prepareStatement(
                """
                    SELECT MAX(fetchedAt) FROM observations
                    WHERE ${LocationMatch.JDBC_SAME_SITE_WHERE} AND api = ?
                """.trimIndent(),
            ).use { stmt ->
                stmt.setDouble(1, locationLat)
                stmt.setDouble(2, locationLon)
                stmt.setString(3, providerId)
                val rs = stmt.executeQuery()
                if (rs.next()) {
                    val fetchedAt = rs.getLong(1)
                    return if (fetchedAt > 0L) fetchedAt else null
                }
            }
        }
        return null
    }

    /**
     * Timestamp of the newest wake/network transition the daemon recorded. WAKE_EVENT rows are a
     * dedicated contract written only at the three real transitions (resume kick accepted,
     * network-restored kick accepted, daemon startup) — deliberately NOT the diagnostic
     * RESUME_DETECT/NETWORK_DETECT rows, whose wording and levels are free to change. The UI uses
     * this to blame a fresh offline fetch failure on post-wake network warm-up rather than
     * surfacing it as a hard error.
     */
    fun getLatestWakeEventMs(): Long? {
        db.getConnection().use { conn ->
            conn.prepareStatement(
                "SELECT MAX(timestamp) FROM app_logs WHERE tag = '${WakeEventLog.TAG}'"
            ).use { stmt ->
                val rs = stmt.executeQuery()
                if (rs.next()) {
                    val ts = rs.getLong(1)
                    return if (ts > 0L) ts else null
                }
            }
        }
        return null
    }

    fun getLatestCurrentTempStatus(source: String): CurrentTempStatus? {
        db.getConnection().use { conn ->
            conn.prepareStatement(
                "SELECT timestamp, message FROM app_logs WHERE tag = '${CurrentTempStatusLog.TAG}' AND message LIKE ? ORDER BY timestamp DESC, id DESC LIMIT 1"
            ).use { stmt ->
                stmt.setString(1, "source=$source %")
                val rs = stmt.executeQuery()
                if (rs.next()) {
                    val timestamp = rs.getLong("timestamp")
                    val msg = rs.getString("message")
                    val ok = CurrentTempStatusLog.isOk(msg)
                    return CurrentTempStatus(timestamp, ok, msg)
                }
            }
        }
        return null
    }

    /**
     * Failed [CurrentTempStatusLog] rows for [source] since its newest `ok=true` one: the failure
     * streak the details card shows ("Failures in a row"; Android counts the same in prefs).
     */
    fun getCurrentTempFailureStreak(source: String): Int {
        db.getConnection().use { conn ->
            conn.prepareStatement(
                // By id, not timestamp: an ok row and the failures after it can share a millisecond.
                "SELECT COUNT(*) FROM app_logs WHERE tag = ? AND message LIKE ? AND message NOT LIKE '%ok=true%' " +
                    "AND id > COALESCE((SELECT MAX(id) FROM app_logs WHERE tag = ? AND message LIKE ? " +
                    "AND message LIKE '%ok=true%'), 0)"
            ).use { stmt ->
                stmt.setString(1, CurrentTempStatusLog.TAG)
                stmt.setString(2, "source=$source %")
                stmt.setString(3, CurrentTempStatusLog.TAG)
                stmt.setString(4, "source=$source %")
                val rs = stmt.executeQuery()
                return if (rs.next()) rs.getInt(1) else 0
            }
        }
    }

    /** The newest [ProductQuotaLog] row for [source]'s [product]: (timestamp, message), or null. */
    fun getLatestProductQuota(source: String, product: com.weatherwidget.data.model.ForecastProduct): Pair<Long, String>? {
        db.getConnection().use { conn ->
            conn.prepareStatement(
                "SELECT timestamp, message FROM app_logs WHERE tag = '${ProductQuotaLog.TAG}' AND message LIKE ? ORDER BY timestamp DESC LIMIT 1"
            ).use { stmt ->
                stmt.setString(1, "source=$source product=${product.name} %")
                val rs = stmt.executeQuery()
                if (rs.next()) return rs.getLong("timestamp") to rs.getString("message")
            }
        }
        return null
    }

    /** The newest [SourceRetryLog] row for [source]: (timestamp, message), or null. */
    fun getLatestSourceRetry(source: String): Pair<Long, String>? = latestContractRow(SourceRetryLog.TAG, "source=$source %")

    /** The newest [SourceRetryLog] row for [source]: (rowId, timestamp, message), or null. */
    fun getLatestSourceRetryWithId(source: String): Triple<Long, Long, String>? {
        db.getConnection().use { conn ->
            conn.prepareStatement(
                "SELECT id, timestamp, message FROM app_logs WHERE tag = ? AND message LIKE ? ORDER BY timestamp DESC, id DESC LIMIT 1"
            ).use { stmt ->
                stmt.setString(1, SourceRetryLog.TAG)
                stmt.setString(2, "source=$source %")
                val rs = stmt.executeQuery()
                if (rs.next()) return Triple(rs.getLong("id"), rs.getLong("timestamp"), rs.getString("message"))
            }
        }
        return null
    }

    /** The newest [SwitchRefreshLog] row: (timestamp, message), or null. */
    fun getLatestSwitchRefreshResult(): Pair<Long, String>? = latestContractRow(SwitchRefreshLog.TAG, "source=%")

    private fun latestContractRow(tag: String, messageLike: String): Pair<Long, String>? {
        db.getConnection().use { conn ->
            conn.prepareStatement(
                "SELECT timestamp, message FROM app_logs WHERE tag = ? AND message LIKE ? ORDER BY timestamp DESC, id DESC LIMIT 1"
            ).use { stmt ->
                stmt.setString(1, tag)
                stmt.setString(2, messageLike)
                val rs = stmt.executeQuery()
                if (rs.next()) return rs.getLong("timestamp") to rs.getString("message")
            }
        }
        return null
    }

    /** The newest [RateLimitLog] row for [source]: (timestamp, message). */
    fun getLatestRateLimit(source: String): Pair<Long, String>? {
        db.getConnection().use { conn ->
            conn.prepareStatement(
                "SELECT timestamp, message FROM app_logs WHERE tag = '${RateLimitLog.TAG}' AND message LIKE ? ORDER BY timestamp DESC LIMIT 1"
            ).use { stmt ->
                stmt.setString(1, "source=$source %")
                val rs = stmt.executeQuery()
                if (rs.next()) return rs.getLong("timestamp") to rs.getString("message")
            }
        }
        return null
    }

    /**
     * Bug-report rows ([com.weatherwidget.shared.util.BugReportLogs]): everything at or after
     * [recentSince], plus rows of [keyLevels] or [keyTags] at or after [keySince]. Oldest first.
     * Same rule as Android's `AppLogDao.getBugReportLogs`.
     */
    fun getBugReportLogs(
        recentSince: Long,
        keySince: Long,
        keyLevels: List<String>,
        keyTags: List<String>,
    ): List<DesktopLogEntity> {
        val levelMarks = keyLevels.joinToString(",") { "?" }.ifEmpty { "NULL" }
        val tagMarks = keyTags.joinToString(",") { "?" }.ifEmpty { "NULL" }
        val sql = "SELECT timestamp, level, tag, message FROM app_logs " +
            "WHERE timestamp >= ? OR (timestamp >= ? AND (level IN ($levelMarks) OR tag IN ($tagMarks))) " +
            "ORDER BY timestamp ASC"
        val result = mutableListOf<DesktopLogEntity>()
        db.getConnection().use { conn ->
            conn.prepareStatement(sql).use { stmt ->
                var i = 1
                stmt.setLong(i++, recentSince)
                stmt.setLong(i++, keySince)
                keyLevels.forEach { stmt.setString(i++, it) }
                keyTags.forEach { stmt.setString(i++, it) }
                val rs = stmt.executeQuery()
                while (rs.next()) {
                    result.add(
                        DesktopLogEntity(
                            timestamp = rs.getLong("timestamp"),
                            level = rs.getString("level"),
                            tag = rs.getString("tag"),
                            message = rs.getString("message"),
                        ),
                    )
                }
            }
        }
        return result
    }

    /** A self-contained copy of the database at [target] (`VACUUM INTO`), for a bug-report zip. */
    fun copyDatabaseTo(target: java.io.File) {
        target.delete()
        db.getConnection().use { conn ->
            conn.prepareStatement("VACUUM INTO ?").use { stmt ->
                stmt.setString(1, target.absolutePath)
                stmt.execute()
            }
        }
    }

    fun getRecentLogs(limit: Int = 200): List<DesktopLogEntity> {
        val result = mutableListOf<DesktopLogEntity>()
        db.getConnection().use { conn ->
            conn.prepareStatement("SELECT timestamp, level, tag, message FROM app_logs ORDER BY timestamp DESC LIMIT ?").use { stmt ->
                stmt.setInt(1, limit)
                val rs = stmt.executeQuery()
                while (rs.next()) {
                    result.add(DesktopLogEntity(
                        timestamp = rs.getLong("timestamp"),
                        level = rs.getString("level"),
                        tag = rs.getString("tag"),
                        message = rs.getString("message"),
                    ))
                }
            }
        }
        return result
    }

    /**
     * Marks a completed fetch *attempt* on a station's newest observation row. A fetch that
     * completes but yields nothing storable (station publishing null-temperature reports) would
     * otherwise leave fetchedAt frozen at the last stored data, making a silent station look like
     * a stalled pipeline in the stations list. Touching only the newest row is sufficient — the
     * UI displays one row per station. Scoped to the site (quantized coordinates, as rows are
     * written), as Android's `ObservationDao.touchLatestFetchedAt`: after a move the station's newest
     * row may belong to a previous site.
     */
    fun touchLatestObservationFetchedAt(stationId: String, latitude: Double, longitude: Double, nowMs: Long) {
        val lat = LocationMatch.quantize(latitude)
        val lon = LocationMatch.quantize(longitude)
        db.getConnection().use { conn ->
            conn.prepareStatement(
                """
                UPDATE observations SET fetchedAt = ?
                WHERE stationId = ? AND locationLat = ? AND locationLon = ?
                  AND timestamp = (
                      SELECT MAX(timestamp) FROM observations
                      WHERE stationId = ? AND locationLat = ? AND locationLon = ?
                  )
                """.trimIndent()
            ).use { stmt ->
                stmt.setLong(1, nowMs)
                stmt.setString(2, stationId)
                stmt.setDouble(3, lat)
                stmt.setDouble(4, lon)
                stmt.setString(5, stationId)
                stmt.setDouble(6, lat)
                stmt.setDouble(7, lon)
                stmt.executeUpdate()
            }
        }
    }

    /**
     * Like [getRecentLogs] but restricts to the given tags in SQL, so the [limit] counts only
     * matching rows. The verbose current-temp tags (e.g. CurrentTempResolver, ~21k rows) otherwise
     * swamp any all-tag fetch then in-memory filter, starving the result to near-zero rows.
     */
    /** Keeps [tag] to this one row: a marker whose only value is its latest timestamp. */
    fun replaceLogMarker(tag: String, message: String, timestampMs: Long) {
        db.getConnection().use { conn ->
            conn.autoCommit = false
            try {
                conn.prepareStatement("DELETE FROM app_logs WHERE tag = ?").use { st ->
                    st.setString(1, tag)
                    st.executeUpdate()
                }
                conn.prepareStatement("INSERT INTO app_logs (timestamp, level, tag, message) VALUES (?, 'INFO', ?, ?)").use { st ->
                    st.setLong(1, timestampMs)
                    st.setString(2, tag)
                    st.setString(3, message)
                    st.executeUpdate()
                }
                conn.commit()
            } catch (e: Exception) {
                conn.rollback()
                throw e
            }
        }
    }

    fun getRecentLogsByTags(tags: List<String>, limit: Int = 100): List<DesktopLogEntity> {
        if (tags.isEmpty()) return emptyList()
        val placeholders = tags.joinToString(",") { "?" }
        val result = mutableListOf<DesktopLogEntity>()
        db.getConnection().use { conn ->
            conn.prepareStatement(
                "SELECT timestamp, level, tag, message FROM app_logs " +
                    "WHERE tag IN ($placeholders) ORDER BY timestamp DESC LIMIT ?"
            ).use { stmt ->
                tags.forEachIndexed { i, t -> stmt.setString(i + 1, t) }
                stmt.setInt(tags.size + 1, limit)
                val rs = stmt.executeQuery()
                while (rs.next()) {
                    result.add(DesktopLogEntity(
                        timestamp = rs.getLong("timestamp"),
                        level = rs.getString("level"),
                        tag = rs.getString("tag"),
                        message = rs.getString("message"),
                    ))
                }
            }
        }
        return result
    }

    fun getLatestHourly(locationLat: Double, locationLon: Double, source: String, maxAgeMs: Long): List<HourlyForecast> {
        val now = System.currentTimeMillis()
        val minFetchedAt = now - maxAgeMs
        val result = mutableListOf<HourlyForecast>()
        db.getConnection().use { conn ->
            val sql = """
                SELECT ${com.weatherwidget.data.local.HourlyForecastSql.NEWEST_ROW_COLUMNS} FROM hourly_forecasts 
                WHERE ${LocationMatch.JDBC_WHERE} AND source = ? AND fetchedAt >= ?
                GROUP BY dateTime, source, locationLat, locationLon
                HAVING fetchedAt = MAX(fetchedAt)
                ORDER BY dateTime ASC
            """.trimIndent()
            conn.prepareStatement(sql).use { stmt ->
                stmt.setDouble(1, locationLat)
                stmt.setDouble(2, locationLon)
                stmt.setString(3, source)
                stmt.setLong(4, minFetchedAt)
                val rs = stmt.executeQuery()
                while (rs.next()) {
                    result.add(HourlyForecast(
                        dateTime = rs.getLong("dateTime"),
                        temperature = rs.getFloat("temperature"),
                        condition = rs.getString("condition"),
                        precipProbability = rs.getNullableInt("precipProbability"),
                        cloudCover = rs.getNullableInt("cloudCover"),
                        cloudCoverLow = rs.getNullableInt("cloudCoverLow"),
                        cloudCoverMid = rs.getNullableInt("cloudCoverMid"),
                        cloudCoverHigh = rs.getNullableInt("cloudCoverHigh"),
                        visibilityMi = rs.getNullableFloat("visibilityMi"),
                        issuedAt = rs.getNullableLong("issuedAt"),
                        confirmedAt = rs.getNullableLong("confirmedAt"),
                        dewPointF = rs.getNullableFloat("dewPointF"),
                        precipAmountMm = rs.getNullableFloat("precipAmountMm"),
                        source = source,
                        fetchedAt = rs.getLong("fetchedAt"),
                        locationLat = rs.getDouble("locationLat"),
                        locationLon = rs.getDouble("locationLon"),
                    ))
                }
            }
        }
        return result
    }

    /** The newest fetch's row per hour and site in the range (no settled pick). */
    fun getHourlyForecasts(locationLat: Double, locationLon: Double, source: String, startMs: Long, endMs: Long): List<HourlyForecast> {
        val result = mutableListOf<HourlyForecast>()
        db.getConnection().use { conn ->
            val sql = """
                SELECT ${com.weatherwidget.data.local.HourlyForecastSql.NEWEST_ROW_COLUMNS} FROM hourly_forecasts
                WHERE ${LocationMatch.JDBC_WHERE} AND source = ? AND dateTime >= ? AND dateTime <= ?
                GROUP BY dateTime, source, locationLat, locationLon
                HAVING fetchedAt = MAX(fetchedAt)
                ORDER BY dateTime ASC
            """.trimIndent()
            conn.prepareStatement(sql).use { stmt ->
                stmt.setDouble(1, locationLat)
                stmt.setDouble(2, locationLon)
                stmt.setString(3, source)
                stmt.setLong(4, startMs)
                stmt.setLong(5, endMs)
                val rs = stmt.executeQuery()
                while (rs.next()) {
                    result.add(HourlyForecast(
                        dateTime = rs.getLong("dateTime"),
                        temperature = rs.getFloat("temperature"),
                        condition = rs.getString("condition"),
                        precipProbability = rs.getNullableInt("precipProbability"),
                        cloudCover = rs.getNullableInt("cloudCover"),
                        cloudCoverLow = rs.getNullableInt("cloudCoverLow"),
                        cloudCoverMid = rs.getNullableInt("cloudCoverMid"),
                        cloudCoverHigh = rs.getNullableInt("cloudCoverHigh"),
                        visibilityMi = rs.getNullableFloat("visibilityMi"),
                        issuedAt = rs.getNullableLong("issuedAt"),
                        confirmedAt = rs.getNullableLong("confirmedAt"),
                        dewPointF = rs.getNullableFloat("dewPointF"),
                        precipAmountMm = rs.getNullableFloat("precipAmountMm"),
                        source = source,
                        fetchedAt = rs.getLong("fetchedAt"),
                        locationLat = rs.getDouble("locationLat"),
                        locationLon = rs.getDouble("locationLon"),
                    ))
                }
            }
        }
        return result
    }

    /** Live hourly rows at the site in [startMs]..[endMs], every source (Android `HourlyForecastDao.getHourlyForecasts`). */
    fun getHourlyForecastsAllSources(locationLat: Double, locationLon: Double, startMs: Long, endMs: Long): List<HourlyForecast> {
        val result = mutableListOf<HourlyForecast>()
        db.getConnection().use { conn ->
            val sql = """
                SELECT ${com.weatherwidget.data.local.HourlyForecastSql.NEWEST_ROW_COLUMNS} FROM hourly_forecasts
                WHERE ${LocationMatch.JDBC_WHERE} AND dateTime >= ? AND dateTime <= ?
                  AND source != '${com.weatherwidget.shared.graph.PriorDayCloudForecast.SOURCE_ID}'
                GROUP BY dateTime, source, locationLat, locationLon
                HAVING fetchedAt = MAX(fetchedAt)
                ORDER BY dateTime ASC
            """.trimIndent()
            conn.prepareStatement(sql).use { stmt ->
                stmt.setDouble(1, locationLat)
                stmt.setDouble(2, locationLon)
                stmt.setLong(3, startMs)
                stmt.setLong(4, endMs)
                val rs = stmt.executeQuery()
                while (rs.next()) {
                    result.add(HourlyForecast(
                        dateTime = rs.getLong("dateTime"),
                        temperature = rs.getFloat("temperature"),
                        condition = rs.getString("condition"),
                        precipProbability = rs.getNullableInt("precipProbability"),
                        cloudCover = rs.getNullableInt("cloudCover"),
                        cloudCoverLow = rs.getNullableInt("cloudCoverLow"),
                        cloudCoverMid = rs.getNullableInt("cloudCoverMid"),
                        cloudCoverHigh = rs.getNullableInt("cloudCoverHigh"),
                        visibilityMi = rs.getNullableFloat("visibilityMi"),
                        issuedAt = rs.getNullableLong("issuedAt"),
                        confirmedAt = rs.getNullableLong("confirmedAt"),
                        dewPointF = rs.getNullableFloat("dewPointF"),
                        precipAmountMm = rs.getNullableFloat("precipAmountMm"),
                        source = rs.getString("source"),
                        fetchedAt = rs.getLong("fetchedAt"),
                        locationLat = rs.getDouble("locationLat"),
                        locationLon = rs.getDouble("locationLon"),
                    ))
                }
            }
        }
        return result
    }

    /**
     * Every snapshot of [source] (plus future-only `Generic`) at the site with `dateTime` in
     * [startMs, endMs], freshest snapshot first per hour and unmerged: [getHourlyWithHistory]'s
     * history side, matching Android's render-path read. Pinned by `StitchedHourlyReadContract`.
     */
    fun getHourlyHistory(locationLat: Double, locationLon: Double, source: String, startMs: Long, endMs: Long, nowMs: Long = System.currentTimeMillis()): List<HourlyForecast> {
        val result = mutableListOf<HourlyForecast>()
        db.getConnection().use { conn ->
            // GENERIC_GAP ('Generic') is a FUTURE-ONLY filler — it covers forecast hours beyond the
            // selected API's horizon, and must NEVER stand in for history (its Open-Meteo decimals
            // would masquerade as the real, whole-degree NWS forecast that once existed for past hours,
            // or invent a forecast for hours we never actually forecast). So only admit Generic rows
            // for future timestamps; the real source supplies all past/near hours.
            val sql = """
                SELECT dateTime, temperature, condition, precipProbability, cloudCover, cloudCoverLow, cloudCoverMid, cloudCoverHigh, precipAmountMm, fetchedAt, source, locationLat, locationLon, visibilityMi, issuedAt, confirmedAt, dewPointF
                FROM hourly_forecasts
                WHERE ${LocationMatch.JDBC_WHERE} AND (source = ? OR (source = 'Generic' AND dateTime > ?)) AND dateTime >= ? AND dateTime <= ?
                ORDER BY dateTime ASC, (source = ?) DESC, timestampToGroupPredictions DESC
            """.trimIndent()
            conn.prepareStatement(sql).use { stmt ->
                stmt.setDouble(1, locationLat)
                stmt.setDouble(2, locationLon)
                stmt.setString(3, source)
                stmt.setLong(4, nowMs)
                stmt.setLong(5, startMs)
                stmt.setLong(6, endMs)
                stmt.setString(7, source)
                val rs = stmt.executeQuery()
                // Every snapshot, unmerged — the same rows Android's
                // `getHistoryInRangeForBucketWindow` hands the shared HourlyForecastStitcher, which
                // owns selection (SettledForecastPick) and the null-field backfill. This used to merge
                // to the freshest snapshot per hour here, which left the stitcher no pre-hour forecast
                // to freeze a past hour at: desktop drew the 12:27 hindcast (94%) for 2026-10-26 noon.
                while (rs.next()) {
                    result += HourlyForecast(
                        dateTime = rs.getLong("dateTime"),
                        temperature = rs.getFloat("temperature"),
                        condition = rs.getString("condition"),
                        precipProbability = rs.getNullableInt("precipProbability"),
                        cloudCover = rs.getNullableInt("cloudCover"),
                        cloudCoverLow = rs.getNullableInt("cloudCoverLow"),
                        cloudCoverMid = rs.getNullableInt("cloudCoverMid"),
                        cloudCoverHigh = rs.getNullableInt("cloudCoverHigh"),
                        visibilityMi = rs.getNullableFloat("visibilityMi"),
                        issuedAt = rs.getNullableLong("issuedAt"),
                        confirmedAt = rs.getNullableLong("confirmedAt"),
                        dewPointF = rs.getNullableFloat("dewPointF"),
                        precipAmountMm = rs.getNullableFloat("precipAmountMm"),
                        source = rs.getString("source"),
                        fetchedAt = rs.getLong("fetchedAt"),
                        locationLat = rs.getDouble("locationLat"),
                        locationLon = rs.getDouble("locationLon"),
                    )
                }
            }
        }
        return result
    }

    /**
     * Every `hourly_forecasts` snapshot of [source] at the site with `dateTime` in
     * [startMs, endMs), freshest snapshot first per hour, unmerged — Android's
     * `HourlyForecastHistoryDao.getHistoryInRangeForBucketWindow` (`DailyHistoryRun.Host.hourlyHistory`).
     * Unlike [getHourlyHistory] (also unmerged): source only, no `Generic`, end exclusive. A null
     * [source] reads every source.
     */
    fun getHourlyHistorySnapshots(locationLat: Double, locationLon: Double, source: String?, startMs: Long, endMs: Long): List<HourlyForecast> {
        val result = mutableListOf<HourlyForecast>()
        db.getConnection().use { conn ->
            val sql = """
                SELECT dateTime, temperature, condition, precipProbability, cloudCover, cloudCoverLow, cloudCoverMid, cloudCoverHigh, precipAmountMm, fetchedAt, source, locationLat, locationLon, visibilityMi, issuedAt, confirmedAt, dewPointF
                FROM hourly_forecasts
                WHERE ${LocationMatch.JDBC_WHERE} AND (? IS NULL OR source = ?) AND dateTime >= ? AND dateTime < ?
                ORDER BY dateTime ASC, timestampToGroupPredictions DESC
            """.trimIndent()
            conn.prepareStatement(sql).use { stmt ->
                stmt.setDouble(1, locationLat)
                stmt.setDouble(2, locationLon)
                stmt.setString(3, source)
                stmt.setString(4, source)
                stmt.setLong(5, startMs)
                stmt.setLong(6, endMs)
                val rs = stmt.executeQuery()
                while (rs.next()) {
                    result.add(HourlyForecast(
                        dateTime = rs.getLong("dateTime"),
                        temperature = rs.getFloat("temperature"),
                        condition = rs.getString("condition"),
                        precipProbability = rs.getNullableInt("precipProbability"),
                        cloudCover = rs.getNullableInt("cloudCover"),
                        cloudCoverLow = rs.getNullableInt("cloudCoverLow"),
                        cloudCoverMid = rs.getNullableInt("cloudCoverMid"),
                        cloudCoverHigh = rs.getNullableInt("cloudCoverHigh"),
                        visibilityMi = rs.getNullableFloat("visibilityMi"),
                        issuedAt = rs.getNullableLong("issuedAt"),
                        confirmedAt = rs.getNullableLong("confirmedAt"),
                        dewPointF = rs.getNullableFloat("dewPointF"),
                        precipAmountMm = rs.getNullableFloat("precipAmountMm"),
                        source = rs.getString("source"),
                        fetchedAt = rs.getLong("fetchedAt"),
                        locationLat = rs.getDouble("locationLat"),
                        locationLon = rs.getDouble("locationLon"),
                    ))
                }
            }
        }
        return result
    }

    /**
     * [source]'s precip snapshots for hours in [startMs, endMs) captured in [bucketStartMs, bucketEndMs),
     * freshest first per hour — Android's `HourlyForecastHistoryDao.getHistoryInRangeForBucketWindow`,
     * reduced to what `RainAccuracyRunner` reads.
     */
    fun getHourlyPrecipSnapshots(
        locationLat: Double,
        locationLon: Double,
        source: String,
        startMs: Long,
        endMs: Long,
        bucketStartMs: Long,
        bucketEndMs: Long,
    ): List<com.weatherwidget.shared.stats.RainAccuracyRunner.PrecipSnapshot> = db.getConnection().use { conn ->
        conn.prepareStatement(
            """
            SELECT dateTime, timestampToGroupPredictions, precipAmountMm FROM hourly_forecasts
            WHERE ${LocationMatch.JDBC_WHERE} AND source = ? AND dateTime >= ? AND dateTime < ?
              AND timestampToGroupPredictions >= ? AND timestampToGroupPredictions < ?
            ORDER BY dateTime ASC, timestampToGroupPredictions DESC
            """.trimIndent(),
        ).use { st ->
            st.setDouble(1, locationLat)
            st.setDouble(2, locationLon)
            st.setString(3, source)
            st.setLong(4, startMs)
            st.setLong(5, endMs)
            st.setLong(6, bucketStartMs)
            st.setLong(7, bucketEndMs)
            st.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        add(
                            com.weatherwidget.shared.stats.RainAccuracyRunner.PrecipSnapshot(
                                dateTime = rs.getLong("dateTime"),
                                timestampToGroupPredictions = rs.getLong("timestampToGroupPredictions"),
                                precipAmountMm = rs.getNullableFloat("precipAmountMm"),
                            ),
                        )
                    }
                }
            }
        }
    }

    fun getHourlyHistoryCount(locationLat: Double, locationLon: Double, source: String, startMs: Long, endMs: Long): Int {
        db.getConnection().use { conn ->
            val sql = """
                SELECT COUNT(DISTINCT dateTime) FROM hourly_forecasts
                WHERE ${LocationMatch.JDBC_WHERE} AND (source = ? OR source = 'Generic')
                AND dateTime >= ? AND dateTime <= ?
            """.trimIndent()
            conn.prepareStatement(sql).use { stmt ->
                stmt.setDouble(1, locationLat)
                stmt.setDouble(2, locationLon)
                stmt.setString(3, source)
                stmt.setLong(4, startMs)
                stmt.setLong(5, endMs)
                val rs = stmt.executeQuery()
                return if (rs.next()) rs.getInt(1) else 0
            }
        }
    }

    /**
     * Every source's settled hourly rows at the site in [startMs]..[endMs], through the shared stitcher
     * per source: Android's `GraphDataLoader.loadSettledHourlyForecasts`.
     */
    fun getHourlySettledAllSources(locationLat: Double, locationLon: Double, startMs: Long, endMs: Long, nowMs: Long = System.currentTimeMillis()): List<HourlyForecast> =
        HourlyForecastStitcher.stitchBySource(
            rows = getHourlyHistorySnapshots(locationLat, locationLon, source = null, startMs, endMs + 1),
            centerLat = locationLat,
            centerLon = locationLon,
            nowMs = nowMs,
        )

    fun getHourlyWithHistory(locationLat: Double, locationLon: Double, source: String, startMs: Long, endMs: Long, nowMs: Long = System.currentTimeMillis()): List<HourlyForecast> =
        HourlyForecastStitcher.stitch(getHourlyHistory(locationLat, locationLon, source, startMs, endMs, nowMs), locationLat, locationLon, nowMs)

    private data class TodayCandidate(val row: DailyForecast, val fetchedAt: Long, val lat: Double, val lon: Double)

    fun getDailyForecasts(locationLat: Double, locationLon: Double, source: String): List<DailyForecast> {
        val result = mutableListOf<DailyForecast>()
        db.getConnection().use { conn ->
            // The newest fetch: its site (the box can hold more than one quantized site) and its
            // first day, below which nothing is read — as when only that batch was read.
            val latestSiteSql = """
                SELECT locationLat, locationLon, lastConfirmedAt FROM forecasts
                WHERE ${LocationMatch.JDBC_WHERE} AND source = ?
                ORDER BY lastConfirmedAt DESC LIMIT 1
            """.trimIndent()
            val (site, latestBatch) = conn.prepareStatement(latestSiteSql).use { stmt ->
                stmt.setDouble(1, locationLat)
                stmt.setDouble(2, locationLon)
                stmt.setString(3, source)
                val rs = stmt.executeQuery()
                if (rs.next()) (rs.getDouble(1) to rs.getDouble(2)) to rs.getLong(3) else null
            } ?: return emptyList()
            val firstDay = conn.prepareStatement(
                "SELECT MIN(targetDate) FROM forecasts WHERE locationLat = ? AND locationLon = ? AND source = ? AND lastConfirmedAt = ?",
            ).use { stmt ->
                stmt.setDouble(1, site.first)
                stmt.setDouble(2, site.second)
                stmt.setString(3, source)
                stmt.setLong(4, latestBatch)
                val rs = stmt.executeQuery()
                if (rs.next()) rs.getLong(1) else 0L
            }

            // The newest row per day at that site, as Android's reads: a newer fetch that covers
            // fewer days leaves the later days to the previous fetch's rows. Reading only the newest
            // batch would drop them.
            val sql = """
                SELECT * FROM forecasts
                WHERE locationLat = ? AND locationLon = ? AND source = ? AND targetDate >= ?
                ORDER BY targetDate ASC, lastConfirmedAt DESC, fetchedAt DESC
            """.trimIndent()
            conn.prepareStatement(sql).use { stmt ->
                stmt.setDouble(1, site.first)
                stmt.setDouble(2, site.second)
                stmt.setString(3, source)
                stmt.setLong(4, firstDay)
                val rs = stmt.executeQuery()
                var lastTargetDate: Long? = null
                while (rs.next()) {
                    val targetDate = rs.getLong("targetDate")
                    if (targetDate == lastTargetDate) continue
                    lastTargetDate = targetDate
                    // Too old beside the newest fetch: the day is left to the climate normal.
                    if (!com.weatherwidget.data.remote.ForecastHorizonCadence.showsCarriedRow(rs.getLong("lastConfirmedAt"), latestBatch)) continue
                    val dateStr = LocalDate.ofInstant(java.time.Instant.ofEpochMilli(targetDate), ZoneOffset.UTC).toString()
                    result.add(DailyForecast(
                        date = dateStr,
                        highTemp = rs.getNullableFloat("highTemp"),
                        lowTemp = rs.getNullableFloat("lowTemp"),
                        condition = rs.getString("condition"),
                        iconToken = rs.getString("nativeDailyIconToken"),
                        precipProbability = rs.getNullableInt("precipProbability"),
                        precipAmountMm = rs.getNullableFloat("precipAmountMm"),
                        isClimateNormal = rs.getInt("isClimateNormal") == 1,
                        source = source,
                        daytimePrecipProbability = rs.getNullableInt("daytimePrecipProbability"),
                        nighttimePrecipProbability = rs.getNullableInt("nighttimePrecipProbability"),
                        noonCloudPercent = rs.getNullableInt("noonCloudPercent"),
                        hourlyDayPrecipMax = rs.getNullableInt("hourlyDayPrecipMax"),
                        hourlyNightPrecipMax = rs.getNullableInt("hourlyNightPrecipMax"),
                        hourlyDayPrecipPeakAt = rs.getNullableLong("hourlyDayPrecipPeakAt"),
                        fogLevel = rs.getNullableInt("fogLevel"),
                        fogTopTemp = rs.getNullableFloat("fogTopTemp"),
                        fogVisibilityMi = rs.getNullableFloat("fogVisibilityMi"),
                        fogPredawn = rs.getNullableInt("fogPredawn")?.let { it != 0 },
                        fogClearedAt = rs.getNullableLong("fogClearedAt"),
                        nativeDailyHighTemp = rs.getNullableFloat("nativeDailyHighTemp"),
                        fetchedAt = rs.getLong("fetchedAt"),
                        lastConfirmedAt = rs.getLong("lastConfirmedAt"),
                    ))
                }
            }

            // Today's row follows the shared rule (PartialForecastDays.todayRow, same as Android's
            // DailyViewLogic): a complete batch row stands; a partial one (NWS / Open-Meteo stop
            // reporting today's low in the evening) or a missing one (Silurian's evening batches
            // start at tomorrow, its days being UTC dates) is replaced from the stored rows for
            // today. Missing used to fall through to the repository's climate-normal fill
            // (plans/261004-desktop-today-column-climate-normal-when-batch-lacks-today.md).
            val today = LocalDate.now()
            val todayStr = today.toString()
            val batchIndex = result.indexOfFirst { it.date == todayStr && !it.isClimateNormal }
            val batchRow = result.getOrNull(batchIndex)
            if (batchRow == null || batchRow.highTemp == null || batchRow.lowTemp == null) {
                val targetEpoch = today.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
                val candidatesSql = """
                    SELECT highTemp, lowTemp, condition, nativeDailyIconToken,
                           precipProbability, precipAmountMm, isClimateNormal, fetchedAt,
                           daytimePrecipProbability, nighttimePrecipProbability, locationLat, locationLon,
                           nativeDailyHighTemp
                    FROM forecasts
                    WHERE ${LocationMatch.JDBC_WHERE} AND source = ? AND targetDate = ?
                        AND (highTemp IS NOT NULL OR lowTemp IS NOT NULL)
                """.trimIndent()
                val stored = conn.prepareStatement(candidatesSql).use { stmt ->
                    stmt.setDouble(1, locationLat)
                    stmt.setDouble(2, locationLon)
                    stmt.setString(3, source)
                    stmt.setLong(4, targetEpoch)
                    val rs = stmt.executeQuery()
                    buildList {
                        while (rs.next()) {
                            val row = DailyForecast(
                                date = todayStr,
                                highTemp = rs.getNullableFloat("highTemp"),
                                lowTemp = rs.getNullableFloat("lowTemp"),
                                condition = rs.getString("condition"),
                                iconToken = rs.getString("nativeDailyIconToken"),
                                precipProbability = rs.getNullableInt("precipProbability"),
                                precipAmountMm = rs.getNullableFloat("precipAmountMm"),
                                isClimateNormal = rs.getInt("isClimateNormal") == 1,
                                source = source,
                                daytimePrecipProbability = rs.getNullableInt("daytimePrecipProbability"),
                                nighttimePrecipProbability = rs.getNullableInt("nighttimePrecipProbability"),
                                nativeDailyHighTemp = rs.getNullableFloat("nativeDailyHighTemp"),
                            )
                            add(TodayCandidate(row, rs.getLong("fetchedAt"), rs.getDouble("locationLat"), rs.getDouble("locationLon")))
                        }
                    }
                }
                // The newest row for today ranks newest: every other stored row for today predates it.
                // It sits at the newest fetch's site, which anchors the same-site preference.
                val chosen = PartialForecastDays.todayRowNearestSite(
                    batchRow?.let { TodayCandidate(it, Long.MAX_VALUE, site.first, site.second) },
                    stored,
                    site.first,
                    site.second,
                    { it.lat },
                    { it.lon },
                    { it.row.highTemp },
                    { it.row.lowTemp },
                    { it.fetchedAt },
                )?.row
                when {
                    chosen == null || chosen === batchRow -> Unit
                    // As before this rule was shared: the stored row lends its temperatures and
                    // condition; the batch row keeps its newer day/night rain chances.
                    batchRow != null -> result[batchIndex] = batchRow.copy(
                        highTemp = chosen.highTemp,
                        lowTemp = chosen.lowTemp,
                        condition = chosen.condition,
                        iconToken = chosen.iconToken,
                        precipProbability = chosen.precipProbability,
                        precipAmountMm = chosen.precipAmountMm,
                        isClimateNormal = chosen.isClimateNormal,
                        nativeDailyHighTemp = chosen.nativeDailyHighTemp,
                    )
                    else -> {
                        val insertAt = result.indexOfFirst { it.date > todayStr }.let { if (it < 0) result.size else it }
                        result.add(insertAt, chosen)
                    }
                }
            }
        }
        return result
    }

    fun getDailyForecastSnapshots(
        startEpoch: Long,
        endEpoch: Long,
        locationLat: Double,
        locationLon: Double,
        source: String,
    ): Map<String, List<DailyForecastSnapshot>> {
        val result = linkedMapOf<String, MutableList<DailyForecastSnapshot>>()
        db.getConnection().use { conn ->
            val latestBatchSql = """
                SELECT MAX(lastConfirmedAt) FROM forecasts
                WHERE ${LocationMatch.JDBC_WHERE} AND source = ?
            """.trimIndent()
            val latestBatch = conn.prepareStatement(latestBatchSql).use { stmt ->
                stmt.setDouble(1, locationLat)
                stmt.setDouble(2, locationLon)
                stmt.setString(3, source)
                val rs = stmt.executeQuery()
                if (rs.next()) rs.getLong(1) else 0L
            }
            // The rows the daily view shows ([getDailyForecasts]): from the newest batch's first day
            // on, each day's newest batch. Skipped here, so these are the older forecasts. A SHORT
            // fetch leaves days past its 3 in an older batch, which is then the one shown.
            val shownBatchByDate: Map<Long, Long> = conn.prepareStatement(
                """
                SELECT targetDate, MAX(lastConfirmedAt) FROM forecasts
                WHERE ${LocationMatch.JDBC_WHERE} AND source = ?
                    AND targetDate >= (
                        SELECT MIN(targetDate) FROM forecasts
                        WHERE ${LocationMatch.JDBC_WHERE} AND source = ? AND lastConfirmedAt = ?
                    )
                GROUP BY targetDate
                """.trimIndent(),
            ).use { stmt ->
                stmt.setDouble(1, locationLat)
                stmt.setDouble(2, locationLon)
                stmt.setString(3, source)
                stmt.setDouble(4, locationLat)
                stmt.setDouble(5, locationLon)
                stmt.setString(6, source)
                stmt.setLong(7, latestBatch)
                val rs = stmt.executeQuery()
                buildMap {
                    while (rs.next()) {
                        val batch = rs.getLong(2)
                        if (com.weatherwidget.data.remote.ForecastHorizonCadence.showsCarriedRow(batch, latestBatch)) put(rs.getLong(1), batch)
                    }
                }
            }

            val sql = """
                SELECT targetDate, highTemp, lowTemp, condition, nativeDailyIconToken,
                    precipProbability, daytimePrecipProbability, nighttimePrecipProbability,
                    precipAmountMm, fetchedAt, lastConfirmedAt, hindcastHighTemp, hindcastLowTemp
                FROM forecasts
                WHERE ${LocationMatch.JDBC_WHERE} AND source = ?
                    AND targetDate >= ? AND targetDate <= ?
                ORDER BY targetDate ASC, fetchedAt DESC
            """.trimIndent()
            conn.prepareStatement(sql).use { stmt ->
                stmt.setDouble(1, locationLat)
                stmt.setDouble(2, locationLon)
                stmt.setString(3, source)
                stmt.setLong(4, startEpoch)
                stmt.setLong(5, endEpoch)
                val rs = stmt.executeQuery()
                while (rs.next()) {
                    val targetDate = rs.getLong("targetDate")
                    if (shownBatchByDate[targetDate] == rs.getLong("lastConfirmedAt")) continue
                    val dateStr = LocalDate.ofInstant(java.time.Instant.ofEpochMilli(targetDate), ZoneOffset.UTC).toString()
                    result.getOrPut(dateStr) { mutableListOf() }.add(
                        DailyForecastSnapshot(
                            date = dateStr,
                            // This query intentionally skips the rows shown, so it surfaces older
                            // rows — including any that predate the NWS sentinel filter.
                            highTemp = rs.getNullableFloat("highTemp").orNullIfImplausibleTempF(),
                            lowTemp = rs.getNullableFloat("lowTemp").orNullIfImplausibleTempF(),
                            condition = rs.getString("condition"),
                            iconToken = rs.getString("nativeDailyIconToken"),
                            precipProbability = rs.getNullableInt("precipProbability"),
                            precipAmountMm = rs.getNullableFloat("precipAmountMm"),
                            fetchedAt = rs.getLong("fetchedAt"),
                            daytimePrecipProbability = rs.getNullableInt("daytimePrecipProbability"),
                            nighttimePrecipProbability = rs.getNullableInt("nighttimePrecipProbability"),
                            hindcastHighTemp = rs.getNullableFloat("hindcastHighTemp").orNullIfImplausibleTempF(),
                            hindcastLowTemp = rs.getNullableFloat("hindcastLowTemp").orNullIfImplausibleTempF(),
                            // An unchanged forecast is stored once and re-stamped (DailyForecastWrite).
                            lastConfirmedAt = rs.getLong("lastConfirmedAt"),
                        )
                    )
                }
            }
        }
        return result
    }

    fun getRecentObservations(sinceMs: Long): List<DesktopObservationEntity> = recentObservations(sinceMs, null)

    /**
     * Rows within the proximity box at ([lat], [lon]) since [sinceMs], newest first, **uncollapsed** —
     * Android's `ObservationDao.getRecentObservationsNear`, for `StationsList`, which merges the sites
     * itself after keeping the displayed source's rows ([getObservationsInRange] merges all rows first).
     */
    fun getRecentObservationsNear(sinceMs: Long, lat: Double, lon: Double): List<DesktopObservationEntity> =
        recentObservations(sinceMs, lat to lon)

    private fun recentObservations(sinceMs: Long, near: Pair<Double, Double>?): List<DesktopObservationEntity> {
        val result = mutableListOf<DesktopObservationEntity>()
        db.getConnection().use { conn ->
            val sql = """
                SELECT * FROM observations 
                WHERE timestamp >= ?${if (near != null) " AND ${LocationMatch.JDBC_WHERE}" else ""}
                ORDER BY timestamp DESC
            """.trimIndent()
            conn.prepareStatement(sql).use { stmt ->
                stmt.setLong(1, sinceMs)
                if (near != null) {
                    stmt.setDouble(2, near.first)
                    stmt.setDouble(3, near.second)
                }
                val rs = stmt.executeQuery()
                while (rs.next()) {
                    result.add(
                        DesktopObservationEntity(
                            stationId = rs.getString("stationId"),
                            stationName = rs.getString("stationName"),
                            timestamp = rs.getLong("timestamp"),
                            temperature = rs.getFloat("temperature"),
                            condition = rs.getString("condition"),
                            locationLat = rs.getDouble("locationLat"),
                            locationLon = rs.getDouble("locationLon"),
                            distanceKm = rs.getFloat("distanceKm"),
                            stationType = StationType.fromDbCode(rs.getInt("stationType")),
                            fetchedAt = rs.getLong("fetchedAt"),
                            maxTempLast24h = if (rs.getObject("maxTempLast24h") != null) rs.getFloat("maxTempLast24h") else null,
                            minTempLast24h = if (rs.getObject("minTempLast24h") != null) rs.getFloat("minTempLast24h") else null,
                            api = rs.getString("api"),
                            precipAmountMm = if (rs.getObject("precipAmountMm") != null) rs.getFloat("precipAmountMm") else null,
                            isWebFallback = rs.getInt("isWebFallback") == 1,
                            qcFailed = rs.getInt("qcFailed") == 1,
                            cloudCover = rs.getNullableInt("cloudCover"),
                            cloudCoverLow = rs.getNullableInt("cloudCoverLow"),
                            isMetar = rs.getInt("isMetar") == 1,
                            rawMetar = rs.getString("rawMetar"),
                            cloudCoverMid = rs.getNullableInt("cloudCoverMid"),
                            cloudCoverHigh = rs.getNullableInt("cloudCoverHigh"),
                            cloudBaseLowMeters = rs.getNullableInt("cloudBaseLowMeters"),
                            cloudBaseMidMeters = rs.getNullableInt("cloudBaseMidMeters"),
                            cloudBaseHighMeters = rs.getNullableInt("cloudBaseHighMeters"),
                            cloudEnvelopeBaseMeters = rs.getNullableInt("cloudEnvelopeBaseMeters"),
                            cloudEnvelopeTopMeters = rs.getNullableInt("cloudEnvelopeTopMeters"),
                            cloudVerticalKind = CloudVerticalKind.fromDbCode(rs.getInt("cloudVerticalKind")),
                            dewPointF = rs.getNullableFloat("dewPointF"),
                        )
                    )
                }
            }
        }
        return result
    }

    /**
     * The day's observation content signature for [com.weatherwidget.shared.actuals.DailyBlendRecomputeRun]'s
     * unchanged skip — the same SQL as Android's `ObservationDao.observationSignatureInRange` (see its
     * note: every column the daily reduction reads is summed, so a revised row in place still counts).
     */
    fun observationSignatureInRange(startTs: Long, endTs: Long, locationLat: Double, locationLon: Double): String? =
        db.getConnection().use { conn ->
            conn.prepareStatement(
                """
                SELECT COUNT(*) || '|' || COALESCE(MAX(timestamp), 0) || '|' ||
                       COALESCE(SUM(CAST(ROUND(temperature * 100) AS INTEGER)), 0) || '|' ||
                       COALESCE(SUM(CAST(ROUND(precipAmountMm * 100) AS INTEGER)), 0) || '|' ||
                       COALESCE(SUM(cloudCover), 0) || '|' ||
                       COALESCE(SUM(cloudCoverLow), 0) || '|' ||
                       COALESCE(SUM(qcFailed), 0)
                FROM observations
                WHERE timestamp >= ? AND timestamp < ? AND ${LocationMatch.JDBC_WHERE}
                """.trimIndent(),
            ).use { stmt ->
                stmt.setLong(1, startTs)
                stmt.setLong(2, endTs)
                stmt.setDouble(3, locationLat)
                stmt.setDouble(4, locationLon)
                stmt.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
            }
        }

    fun getObservationsInRange(startTs: Long, endTs: Long, locationLat: Double, locationLon: Double): List<DesktopObservationEntity> {
        val result = mutableListOf<DesktopObservationEntity>()
        db.getConnection().use { conn ->
            val sql = """
                SELECT * FROM observations
                WHERE ${LocationMatch.JDBC_WHERE} AND timestamp >= ? AND timestamp < ?
                ORDER BY timestamp ASC
            """.trimIndent()
            conn.prepareStatement(sql).use { stmt ->
                stmt.setDouble(1, locationLat)
                stmt.setDouble(2, locationLon)
                stmt.setLong(3, startTs)
                stmt.setLong(4, endTs)
                val rs = stmt.executeQuery()
                while (rs.next()) {
                    result.add(DesktopObservationEntity(
                        stationId = rs.getString("stationId"),
                        stationName = rs.getString("stationName"),
                        timestamp = rs.getLong("timestamp"),
                        temperature = rs.getFloat("temperature"),
                        condition = rs.getString("condition"),
                        locationLat = rs.getDouble("locationLat"),
                        locationLon = rs.getDouble("locationLon"),
                        distanceKm = rs.getFloat("distanceKm"),
                        stationType = StationType.fromDbCode(rs.getInt("stationType")),
                        fetchedAt = rs.getLong("fetchedAt"),
                        maxTempLast24h = rs.getNullableFloat("maxTempLast24h"),
                        minTempLast24h = rs.getNullableFloat("minTempLast24h"),
                        api = rs.getString("api"),
                        precipAmountMm = rs.getNullableFloat("precipAmountMm"),
                        isWebFallback = rs.getInt("isWebFallback") == 1,
                        qcFailed = rs.getInt("qcFailed") == 1,
                        cloudCover = rs.getNullableInt("cloudCover"),
                        cloudCoverLow = rs.getNullableInt("cloudCoverLow"),
                        isMetar = rs.getInt("isMetar") == 1,
                        rawMetar = rs.getString("rawMetar"),
                        cloudCoverMid = rs.getNullableInt("cloudCoverMid"),
                        cloudCoverHigh = rs.getNullableInt("cloudCoverHigh"),
                        cloudBaseLowMeters = rs.getNullableInt("cloudBaseLowMeters"),
                        cloudBaseMidMeters = rs.getNullableInt("cloudBaseMidMeters"),
                        cloudBaseHighMeters = rs.getNullableInt("cloudBaseHighMeters"),
                        cloudEnvelopeBaseMeters = rs.getNullableInt("cloudEnvelopeBaseMeters"),
                        cloudEnvelopeTopMeters = rs.getNullableInt("cloudEnvelopeTopMeters"),
                        cloudVerticalKind = CloudVerticalKind.fromDbCode(rs.getInt("cloudVerticalKind")),
                        dewPointF = rs.getNullableFloat("dewPointF"),
                    ))
                }
            }
        }
        // The box read admits every device-site fragment within ~11 km with mixed `distanceKm`
        // frames and no dedup — the opposite failure from Android's single-site collapse, and it
        // bites a laptop that moves between home, office and cafe exactly as the phone's collapse
        // bit a walk to the park. Both platforms converge on one rule here. A machine that never
        // moves has one site and sees a no-op.
        return ObservationSiteMerge.merge(
            rows = result,
            lat = locationLat,
            lon = locationLon,
            latOf = DesktopObservationEntity::locationLat,
            lonOf = DesktopObservationEntity::locationLon,
            stationOf = DesktopObservationEntity::stationId,
            timestampOf = DesktopObservationEntity::timestamp,
            apiOf = DesktopObservationEntity::api,
            fetchedAtOf = DesktopObservationEntity::fetchedAt,
        )
    }

    fun getExtremesInRange(startEpoch: Long, endEpoch: Long, locationLat: Double, locationLon: Double): List<DailyHistory> {
        val result = mutableListOf<DailyHistory>()
        db.getConnection().use { conn ->
            val sql = """
                SELECT * FROM daily_history
                WHERE ${LocationMatch.JDBC_WHERE} AND date >= ? AND date <= ?
                ORDER BY date ASC
            """.trimIndent()
            conn.prepareStatement(sql).use { stmt ->
                stmt.setDouble(1, locationLat)
                stmt.setDouble(2, locationLon)
                stmt.setLong(3, startEpoch)
                stmt.setLong(4, endEpoch)
                val rs = stmt.executeQuery()
                while (rs.next()) {
                    result.add(readDailyHistoryRow(rs))
                }
            }
        }
        return result
    }

    /**
     * Measured rows for one day at ANY site. Deliberately not location-scoped: the donor pool for
     * `PreviousSiteHistory`, which shows yesterday's history from where the user was before a move.
     */
    fun getMeasuredExtremesForDateAnySite(dateEpoch: Long, source: String): List<DailyHistory> {
        val result = mutableListOf<DailyHistory>()
        db.getConnection().use { conn ->
            val sql = """
                SELECT * FROM daily_history
                WHERE date = ? AND source = ?
                  AND computedHighTemp IS NOT NULL AND computedLowTemp IS NOT NULL
            """.trimIndent()
            conn.prepareStatement(sql).use { stmt ->
                stmt.setLong(1, dateEpoch)
                stmt.setString(2, source)
                val rs = stmt.executeQuery()
                while (rs.next()) result.add(readDailyHistoryRow(rs))
            }
        }
        return result
    }

    private fun readDailyHistoryRow(rs: java.sql.ResultSet): DailyHistory =
        DailyHistory(
            date = rs.getLong("date"),
            source = rs.getString("source"),
            locationLat = rs.getDouble("locationLat"),
            locationLon = rs.getDouble("locationLon"),
            computedHighTemp = rs.getNullableFloat("computedHighTemp"),
            computedLowTemp = rs.getNullableFloat("computedLowTemp"),
            condition = rs.getString("condition"),
            updatedAt = rs.getLong("updatedAt"),
            precipAmountMm = rs.getNullableFloat("precipAmountMm"),
            precipDayMm = rs.getNullableFloat("precipDayMm"),
            precipNightMm = rs.getNullableFloat("precipNightMm"),
            forecastDayPrecipChance = rs.getNullableInt("forecastDayPrecipChance"),
            forecastNightPrecipChance = rs.getNullableInt("forecastNightPrecipChance"),
            forecastHighTemp = rs.getNullableFloat("forecastHighTemp"),
            forecastLowTemp = rs.getNullableFloat("forecastLowTemp"),
            forecastPrecipAmountMm = rs.getNullableFloat("forecastPrecipAmountMm"),
            noonCloudPercent = rs.getNullableInt("noonCloudPercent"),
            apiHighTemp = rs.getNullableFloat("apiHighTemp"),
            apiLowTemp = rs.getNullableFloat("apiLowTemp"),
            apiStationId = rs.getString("apiStationId"),
            apiStationDistanceKm = rs.getNullableFloat("apiStationDistanceKm"),
            actualsSource = rs.getString("actualsSource"),
            lastWriter = rs.getString("lastWriter"),
            computedHighAt = rs.getNullableLong("computedHighAt"),
            computedLowAt = rs.getNullableLong("computedLowAt"),
            priorForecastHighTemp = rs.getNullableFloat("priorForecastHighTemp"),
            priorForecastLowTemp = rs.getNullableFloat("priorForecastLowTemp"),
            observedFogLevel = rs.getNullableInt("observedFogLevel"),
            observedFogTopTemp = rs.getNullableFloat("observedFogTopTemp"),
            observedFogVisibilityMi = rs.getNullableFloat("observedFogVisibilityMi"),
            observedFogPredawn = rs.getNullableInt("observedFogPredawn")?.let { it != 0 },
            observedFogClearedAt = rs.getNullableLong("observedFogClearedAt"),
            forecastDayPrecipPeakAt = rs.getNullableLong("forecastDayPrecipPeakAt"),
            nativeDailyHighTemp = rs.getNullableFloat("nativeDailyHighTemp"),
            priorNativeDailyHighTemp = rs.getNullableFloat("priorNativeDailyHighTemp"),
        )

    fun getDailyActuals(startEpoch: Long, endEpoch: Long, locationLat: Double, locationLon: Double, source: String): Map<String, DailyHistory> {
        return getExtremesInRange(startEpoch, endEpoch, locationLat, locationLon)
            .filter { it.source == source }
            .associateBy { LocalDate.ofEpochDay(it.date / 86_400_000L).toString() }
    }

    fun getForecastsInRangeBySource(startEpoch: Long, endEpoch: Long, locationLat: Double, locationLon: Double, source: String): List<DesktopForecastRow> {
        val result = mutableListOf<DesktopForecastRow>()
        db.getConnection().use { conn ->
            val sql = """
                SELECT targetDate, dateOfPrediction, source, highTemp, lowTemp, fetchedAt,
                    lastConfirmedAt, condition, precipAmountMm, isClimateNormal, nativeDailyHighTemp FROM forecasts
                WHERE ${LocationMatch.JDBC_WHERE} AND source = ? AND targetDate >= ? AND targetDate <= ?
            """.trimIndent()
            conn.prepareStatement(sql).use { stmt ->
                stmt.setDouble(1, locationLat)
                stmt.setDouble(2, locationLon)
                stmt.setString(3, source)
                stmt.setLong(4, startEpoch)
                stmt.setLong(5, endEpoch)
                val rs = stmt.executeQuery()
                while (rs.next()) {
                    val fetchedAt = rs.getLong("fetchedAt")
                    result.add(DesktopForecastRow(
                        targetDate = rs.getLong("targetDate"),
                        dateOfPrediction = rs.getLong("dateOfPrediction"),
                        source = rs.getString("source"),
                        highTemp = rs.getNullableFloat("highTemp").orNullIfImplausibleTempF(),
                        lowTemp = rs.getNullableFloat("lowTemp").orNullIfImplausibleTempF(),
                        fetchedAt = fetchedAt,
                        condition = rs.getString("condition"),
                        precipAmountMm = rs.getNullableFloat("precipAmountMm"),
                        isClimateNormal = rs.getInt("isClimateNormal") == 1,
                        lastConfirmedAt = rs.getNullableLong("lastConfirmedAt") ?: fetchedAt,
                        nativeDailyHighTemp = rs.getNullableFloat("nativeDailyHighTemp").orNullIfImplausibleTempF(),
                    ))
                }
            }
        }
        return result
    }

    /**
     * Every stored `forecasts` row at the site in [startEpoch]..[endEpoch] (UTC-midnight
     * `targetDate`), all sources, every fetch — Android's `ForecastDao.getAllForecastsInRange`.
     */
    fun getForecastFetchesInRange(startEpoch: Long, endEpoch: Long, locationLat: Double, locationLon: Double): List<DesktopForecastRow> {
        val result = mutableListOf<DesktopForecastRow>()
        db.getConnection().use { conn ->
            val sql = """
                SELECT targetDate, dateOfPrediction, source, highTemp, lowTemp, fetchedAt, lastConfirmedAt,
                    locationLat, locationLon, condition, precipAmountMm, isClimateNormal,
                    precipProbability, daytimePrecipProbability, nighttimePrecipProbability,
                    nativeDailyHighTemp FROM forecasts
                WHERE ${LocationMatch.JDBC_WHERE} AND targetDate >= ? AND targetDate <= ?
                ORDER BY targetDate ASC, lastConfirmedAt DESC, fetchedAt DESC
            """.trimIndent()
            conn.prepareStatement(sql).use { stmt ->
                stmt.setDouble(1, locationLat)
                stmt.setDouble(2, locationLon)
                stmt.setLong(3, startEpoch)
                stmt.setLong(4, endEpoch)
                val rs = stmt.executeQuery()
                while (rs.next()) {
                    result.add(DesktopForecastRow(
                        targetDate = rs.getLong("targetDate"),
                        dateOfPrediction = rs.getLong("dateOfPrediction"),
                        source = rs.getString("source"),
                        highTemp = rs.getNullableFloat("highTemp").orNullIfImplausibleTempF(),
                        lowTemp = rs.getNullableFloat("lowTemp").orNullIfImplausibleTempF(),
                        fetchedAt = rs.getLong("fetchedAt"),
                        condition = rs.getString("condition"),
                        precipAmountMm = rs.getNullableFloat("precipAmountMm"),
                        isClimateNormal = rs.getInt("isClimateNormal") == 1,
                        locationLat = rs.getDouble("locationLat"),
                        locationLon = rs.getDouble("locationLon"),
                        lastConfirmedAt = rs.getLong("lastConfirmedAt"),
                        precipProbability = rs.getNullableInt("precipProbability"),
                        daytimePrecipProbability = rs.getNullableInt("daytimePrecipProbability"),
                        nighttimePrecipProbability = rs.getNullableInt("nighttimePrecipProbability"),
                        nativeDailyHighTemp = rs.getNullableFloat("nativeDailyHighTemp").orNullIfImplausibleTempF(),
                    ))
                }
            }
        }
        return result
    }

    /** Field-limited: only the forecast overlay, paired native high, and `lastWriter` of an existing row (Room `DailyHistoryDao.updateForecastOverlay`). */
    fun updateForecastOverlay(row: DailyHistory) = updateDailyHistoryTriple(
        row, "forecastHighTemp", "forecastLowTemp", "nativeDailyHighTemp",
        row.forecastHighTemp, row.forecastLowTemp, row.nativeDailyHighTemp,
    )

    /** Field-limited: only "yesterday's forecast", paired native high, and `lastWriter` of an existing row (Room `DailyHistoryDao.updatePriorForecast`). */
    fun updatePriorForecast(row: DailyHistory) = updateDailyHistoryTriple(
        row, "priorForecastHighTemp", "priorForecastLowTemp", "priorNativeDailyHighTemp",
        row.priorForecastHighTemp, row.priorForecastLowTemp, row.priorNativeDailyHighTemp,
    )

    private fun updateDailyHistoryTriple(
        row: DailyHistory,
        highColumn: String,
        lowColumn: String,
        nativeHighColumn: String,
        high: Float?,
        low: Float?,
        nativeHigh: Float?,
    ) {
        db.getConnection().use { conn ->
            val sql = """
                UPDATE daily_history SET $highColumn = ?, $lowColumn = ?, $nativeHighColumn = ?, lastWriter = ?
                WHERE date = ? AND source = ? AND locationLat = ? AND locationLon = ?
            """.trimIndent()
            conn.prepareStatement(sql).use { stmt ->
                stmt.setNullableFloat(1, high)
                stmt.setNullableFloat(2, low)
                stmt.setNullableFloat(3, nativeHigh)
                stmt.setString(4, row.lastWriter)
                stmt.setLong(5, row.date)
                stmt.setString(6, row.source)
                stmt.setDouble(7, row.locationLat)
                stmt.setDouble(8, row.locationLon)
                stmt.executeUpdate()
            }
        }
    }

    /**
     * All stored forecast snapshots for a single target day (every source, every fetch), used by the
     * forecast-history screen to plot how the prediction evolved. Mirrors Android
     * `ForecastDao.getForecastEvolution`: ordered by when the forecast was made, then batch/fetch time.
     */
    fun getForecastEvolution(targetDate: Long, locationLat: Double, locationLon: Double): List<DesktopForecastRow> {
        val result = mutableListOf<DesktopForecastRow>()
        db.getConnection().use { conn ->
            val sql = """
                SELECT targetDate, dateOfPrediction, source, highTemp, lowTemp, fetchedAt, lastConfirmedAt,
                       precipProbability, daytimePrecipProbability, nighttimePrecipProbability,
                       hourlyDayPrecipMax, hourlyNightPrecipMax
                FROM forecasts
                WHERE targetDate = ? AND dateOfPrediction <= ? AND ${LocationMatch.JDBC_WHERE}
                ORDER BY dateOfPrediction ASC, lastConfirmedAt ASC, fetchedAt ASC
            """.trimIndent()
            conn.prepareStatement(sql).use { stmt ->
                stmt.setLong(1, targetDate)
                stmt.setLong(2, targetDate)
                stmt.setDouble(3, locationLat)
                stmt.setDouble(4, locationLon)
                val rs = stmt.executeQuery()
                while (rs.next()) {
                    result.add(DesktopForecastRow(
                        targetDate = rs.getLong("targetDate"),
                        dateOfPrediction = rs.getLong("dateOfPrediction"),
                        source = rs.getString("source"),
                        highTemp = rs.getNullableFloat("highTemp").orNullIfImplausibleTempF(),
                        lowTemp = rs.getNullableFloat("lowTemp").orNullIfImplausibleTempF(),
                        fetchedAt = rs.getLong("fetchedAt"),
                        lastConfirmedAt = rs.getLong("lastConfirmedAt"),
                        precipProbability = rs.getNullableInt("precipProbability"),
                        daytimePrecipProbability = rs.getNullableInt("daytimePrecipProbability"),
                        nighttimePrecipProbability = rs.getNullableInt("nighttimePrecipProbability"),
                        hourlyDayPrecipMax = rs.getNullableInt("hourlyDayPrecipMax"),
                        hourlyNightPrecipMax = rs.getNullableInt("hourlyNightPrecipMax"),
                    ))
                }
            }
        }
        return result
    }

    /**
     * Every stored forecast row for [targetDate] in the [LocationMatch] box, all sources, with its
     * storage-key site: the input of the Forecast Comparison "All sources" table
     * ([com.weatherwidget.shared.graph.DaySourceComparison], which picks the site and the row).
     * Same rows as Android's `ForecastDao.getForecastEvolution`; implausible temperatures read as null.
     */
    fun getForecastRowsForDate(
        targetDate: Long,
        locationLat: Double,
        locationLon: Double,
    ): List<com.weatherwidget.shared.graph.DaySourceComparison.StoredRow> {
        val date = LocalDate.ofInstant(java.time.Instant.ofEpochMilli(targetDate), ZoneOffset.UTC)
        val result = mutableListOf<com.weatherwidget.shared.graph.DaySourceComparison.StoredRow>()
        db.getConnection().use { conn ->
            val sql = """
                SELECT * FROM forecasts
                WHERE targetDate = ? AND dateOfPrediction <= ? AND ${LocationMatch.JDBC_WHERE}
                ORDER BY dateOfPrediction ASC, lastConfirmedAt ASC, fetchedAt ASC
            """.trimIndent()
            conn.prepareStatement(sql).use { stmt ->
                stmt.setLong(1, targetDate)
                stmt.setLong(2, targetDate)
                stmt.setDouble(3, locationLat)
                stmt.setDouble(4, locationLon)
                val rs = stmt.executeQuery()
                while (rs.next()) {
                    val high = rs.getNullableFloat("highTemp").orNullIfImplausibleTempF()
                    val low = rs.getNullableFloat("lowTemp").orNullIfImplausibleTempF()
                    val fetchedAt = rs.getLong("fetchedAt")
                    val lastConfirmedAt = rs.getLong("lastConfirmedAt")
                    val forecast = DailyForecast(
                        date = date.toString(),
                        highTemp = high,
                        lowTemp = low,
                        condition = rs.getString("condition"),
                        iconToken = rs.getString("nativeDailyIconToken"),
                        precipProbability = rs.getNullableInt("precipProbability"),
                        precipAmountMm = rs.getNullableFloat("precipAmountMm"),
                        isClimateNormal = rs.getInt("isClimateNormal") == 1,
                        source = rs.getString("source"),
                        daytimePrecipProbability = rs.getNullableInt("daytimePrecipProbability"),
                        nighttimePrecipProbability = rs.getNullableInt("nighttimePrecipProbability"),
                        noonCloudPercent = rs.getNullableInt("noonCloudPercent"),
                        hourlyDayPrecipMax = rs.getNullableInt("hourlyDayPrecipMax"),
                        hourlyNightPrecipMax = rs.getNullableInt("hourlyNightPrecipMax"),
                        hourlyDayPrecipPeakAt = rs.getNullableLong("hourlyDayPrecipPeakAt"),
                        fogLevel = rs.getNullableInt("fogLevel"),
                        fogTopTemp = rs.getNullableFloat("fogTopTemp"),
                        fogVisibilityMi = rs.getNullableFloat("fogVisibilityMi"),
                        fogPredawn = rs.getNullableInt("fogPredawn")?.let { it != 0 },
                        fogClearedAt = rs.getNullableLong("fogClearedAt"),
                        fetchedAt = fetchedAt,
                        lastConfirmedAt = lastConfirmedAt,
                    )
                    val snapshot = DailyForecastSnapshot(
                        date = date.toString(),
                        highTemp = high,
                        lowTemp = low,
                        condition = forecast.condition,
                        iconToken = forecast.iconToken,
                        precipProbability = forecast.precipProbability,
                        precipAmountMm = forecast.precipAmountMm,
                        fetchedAt = fetchedAt,
                        daytimePrecipProbability = forecast.daytimePrecipProbability,
                        nighttimePrecipProbability = forecast.nighttimePrecipProbability,
                        hindcastHighTemp = rs.getNullableFloat("hindcastHighTemp").orNullIfImplausibleTempF(),
                        hindcastLowTemp = rs.getNullableFloat("hindcastLowTemp").orNullIfImplausibleTempF(),
                        lastConfirmedAt = lastConfirmedAt,
                    )
                    result.add(
                        com.weatherwidget.shared.graph.DaySourceComparison.StoredRow(
                            forecast, snapshot, rs.getDouble("locationLat"), rs.getDouble("locationLon"),
                        ),
                    )
                }
            }
        }
        return result
    }

    /**
     * Overwrites the single resolved-current-status row for (location, source). Written by the
     * daemon after each fetch; read by the genmon panel and the UI popup so they consume one
     * published value instead of re-deriving it independently.
     */
    fun upsertCurrentStatus(status: CurrentStatus) {
        db.getConnection().use { conn ->
            conn.prepareStatement(
                """
                INSERT OR REPLACE INTO current_status
                (locationLat, locationLon, source, displayTempF, appliedDeltaF, deltaFromYesterdayF, observedAtMs, condition, updatedAt)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent()
            ).use { stmt ->
                stmt.setDouble(1, LocationMatch.quantize(status.locationLat))
                stmt.setDouble(2, LocationMatch.quantize(status.locationLon))
                stmt.setString(3, status.source)
                stmt.setNullableFloat(4, status.displayTempF)
                stmt.setNullableFloat(5, status.appliedDeltaF)
                stmt.setNullableFloat(6, status.deltaFromYesterdayF)
                stmt.setNullableLong(7, status.observedAtMs)
                stmt.setString(8, status.condition)
                stmt.setLong(9, status.updatedAt)
                stmt.executeUpdate()
            }
        }
    }

    /** Reads the latest published [CurrentStatus] for (location, source), or null when none yet. */
    fun getCurrentStatus(locationLat: Double, locationLon: Double, source: String): CurrentStatus? {
        db.getConnection().use { conn ->
            conn.prepareStatement(
                """
                SELECT locationLat, locationLon, source, displayTempF, appliedDeltaF, deltaFromYesterdayF, observedAtMs, condition, updatedAt
                FROM current_status
                WHERE ${LocationMatch.JDBC_WHERE} AND source = ?
                ORDER BY updatedAt DESC LIMIT 1
                """.trimIndent()
            ).use { stmt ->
                stmt.setDouble(1, locationLat)
                stmt.setDouble(2, locationLon)
                stmt.setString(3, source)
                val rs = stmt.executeQuery()
                if (rs.next()) {
                    return CurrentStatus(
                        locationLat = rs.getDouble("locationLat"),
                        locationLon = rs.getDouble("locationLon"),
                        source = rs.getString("source"),
                        displayTempF = rs.getNullableFloat("displayTempF"),
                        appliedDeltaF = rs.getNullableFloat("appliedDeltaF"),
                        deltaFromYesterdayF = rs.getNullableFloat("deltaFromYesterdayF"),
                        observedAtMs = rs.getNullableLong("observedAtMs"),
                        condition = rs.getString("condition"),
                        updatedAt = rs.getLong("updatedAt"),
                    )
                }
            }
        }
        return null
    }

    /** One request into `api_usage_stats`; [date] is `ApiUsageClassifier.usageDayMs` (as on Android). */
    fun logApiCall(date: Long, apiSource: String, endpoint: String, status: Int) {
        logApiCall(
            date = date,
            apiSource = apiSource,
            endpoint = endpoint,
            isError = com.weatherwidget.data.remote.ApiUsageClassifier.isError(status),
            isQuotaRefusal = com.weatherwidget.data.remote.ApiUsageClassifier.isQuotaRefusal(status),
        )
    }

    /** Records one classified API attempt (response or thrown transport error) into `api_usage_stats`. */
    fun logApiCall(date: Long, apiSource: String, endpoint: String, isError: Boolean, isQuotaRefusal: Boolean = false) {
        val error = if (isError) 1 else 0
        val refused = if (isQuotaRefusal) 1 else 0
        db.getConnection().use { conn ->
            conn.prepareStatement(
                "INSERT INTO api_usage_stats (date, apiSource, endpoint, callCount, errorCount, quotaRefusedCount) " +
                    "VALUES (?, ?, ?, 1, ?, ?) ON CONFLICT(date, apiSource, endpoint) DO UPDATE SET " +
                    "callCount = callCount + 1, errorCount = errorCount + excluded.errorCount, " +
                    "quotaRefusedCount = quotaRefusedCount + excluded.quotaRefusedCount",
            ).use { stmt ->
                stmt.setLong(1, date)
                stmt.setString(2, apiSource)
                stmt.setString(3, endpoint)
                stmt.setInt(4, error)
                stmt.setInt(5, refused)
                stmt.executeUpdate()
            }
        }
    }

    /** One switch into `source_view_days` (same table as Android's; see SourceViewTally). */
    fun recordSourceSwitch(switch: com.weatherwidget.shared.sourceview.SourceViewSwitch) {
        db.getConnection().use { conn ->
            conn.prepareStatement(
                "INSERT INTO source_view_days (date, sourceId, viewKind, triggerKind, wasPrimary, switches) " +
                    "VALUES (?, ?, ?, ?, ?, 1) ON CONFLICT(date, sourceId, viewKind, triggerKind, wasPrimary) " +
                    "DO UPDATE SET switches = switches + 1",
            ).use { stmt ->
                stmt.setLong(1, switch.dateMs)
                stmt.setString(2, switch.sourceId)
                stmt.setString(3, switch.viewKind.name)
                stmt.setString(4, switch.trigger.name)
                stmt.setInt(5, if (switch.wasPrimary) 1 else 0)
                stmt.executeUpdate()
            }
        }
    }

    /** [sourceId]'s last view in `source_last_view` (same table as Android's; see SourceLastView). */
    fun recordLastView(sourceId: String, atMs: Long) {
        db.getConnection().use { conn ->
            conn.prepareStatement(com.weatherwidget.data.local.SourceViewSql.LAST_VIEW_UPSERT).use { stmt ->
                stmt.setString(1, sourceId)
                stmt.setLong(2, atMs)
                stmt.executeUpdate()
            }
        }
    }

    /** Every source's last view, sourceId → epoch ms. */
    fun lastViews(): Map<String, Long> =
        db.getConnection().use { conn ->
            conn.prepareStatement("SELECT sourceId, lastViewedAtMs FROM source_last_view").use { stmt ->
                stmt.executeQuery().use { rs ->
                    buildMap { while (rs.next()) put(rs.getString(1), rs.getLong(2)) }
                }
            }
        }

    /** `source_view_days` rows dated at or after [sinceDateMs], for SourceViewProbability. */
    fun sourceViewDaysSince(sinceDateMs: Long): List<com.weatherwidget.shared.sourceview.SourceViewDayRow> =
        db.getConnection().use { conn ->
            conn.prepareStatement(
                "SELECT date, sourceId, viewKind, triggerKind, wasPrimary, switches FROM source_view_days WHERE date >= ?",
            ).use { stmt ->
                stmt.setLong(1, sinceDateMs)
                stmt.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(
                                com.weatherwidget.shared.sourceview.SourceViewDayRow(
                                    dateMs = rs.getLong(1),
                                    sourceId = rs.getString(2),
                                    viewKind = rs.getString(3),
                                    trigger = rs.getString(4),
                                    wasPrimary = rs.getInt(5) != 0,
                                    switches = rs.getInt(6),
                                ),
                            )
                        }
                    }
                }
            }
        }

    /** The day `source_view_days` started counting (epoch-day ms), or null if the row is missing. */
    fun sourceViewTrackingStartMs(): Long? =
        db.getConnection().use { conn ->
            conn.createStatement().use { stmt ->
                stmt.executeQuery("SELECT startedDate FROM source_view_tracking WHERE id = 1").use { rs ->
                    if (rs.next()) rs.getLong(1) else null
                }
            }
        }

    /** `api_usage_stats` rows with a day key at or after [sinceDateMs], for Settings → Usage stats. */
    fun apiUsageSince(sinceDateMs: Long): List<com.weatherwidget.data.remote.ApiUsageRow> =
        db.getConnection().use { conn ->
            conn.prepareStatement(
                "SELECT date, apiSource, endpoint, callCount, errorCount, quotaRefusedCount " +
                    "FROM api_usage_stats WHERE date >= ?",
            ).use { stmt ->
                stmt.setLong(1, sinceDateMs)
                stmt.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(
                                com.weatherwidget.data.remote.ApiUsageRow(
                                    dateMs = rs.getLong(1),
                                    apiSource = rs.getString(2),
                                    endpoint = rs.getString(3),
                                    callCount = rs.getInt(4),
                                    errorCount = rs.getInt(5),
                                    quotaRefusedCount = rs.getInt(6),
                                ),
                            )
                        }
                    }
                }
            }
        }

    fun recordNetworkUsage(
        bytes: Long,
        isForeground: Boolean,
        networkType: String = "WIFI",
        timestamp: Long = System.currentTimeMillis(),
    ) {
        if (bytes <= 0L) return
        db.getConnection().use { conn ->
            conn.prepareStatement(
                "INSERT INTO network_usage (timestamp, bytes, networkType, isForeground) VALUES (?, ?, ?, ?)",
            ).use { stmt ->
                stmt.setLong(1, timestamp)
                stmt.setLong(2, bytes)
                stmt.setString(3, networkType)
                stmt.setInt(4, if (isForeground) 1 else 0)
                stmt.executeUpdate()
            }
        }
    }

    fun queryNetworkUsageReport(nowMs: Long = System.currentTimeMillis()): NetworkUsageReport {
        val w24h = nowMs - 24 * 60 * 60 * 1000L
        val w7d = nowMs - 7 * 24 * 60 * 60 * 1000L
        val w30d = nowMs - 30 * 24 * 60 * 60 * 1000L
        val w90d = nowMs - 90 * 24 * 60 * 60 * 1000L

        var cell24h = TrafficBucket()
        var cell7d = TrafficBucket()
        var cell30d = TrafficBucket()
        var cell90d = TrafficBucket()

        var wifi24h = TrafficBucket()
        var wifi7d = TrafficBucket()
        var wifi30d = TrafficBucket()
        var wifi90d = TrafficBucket()

        db.getConnection().use { conn ->
            conn.prepareStatement(
                "SELECT timestamp, bytes, networkType, isForeground FROM network_usage WHERE timestamp >= ?",
            ).use { stmt ->
                stmt.setLong(1, w90d)
                val rs = stmt.executeQuery()
                while (rs.next()) {
                    val ts = rs.getLong("timestamp")
                    val bytes = rs.getLong("bytes")
                    val netType = rs.getString("networkType") ?: "WIFI"
                    val isFg = rs.getInt("isForeground") != 0

                    val bucket = if (isFg) TrafficBucket(foregroundBytes = bytes) else TrafficBucket(backgroundBytes = bytes)
                    val isCell = netType.equals("CELLULAR", ignoreCase = true) || netType.equals("MOBILE", ignoreCase = true)

                    if (isCell) {
                        cell90d += bucket
                        if (ts >= w30d) cell30d += bucket
                        if (ts >= w7d) cell7d += bucket
                        if (ts >= w24h) cell24h += bucket
                    } else {
                        wifi90d += bucket
                        if (ts >= w30d) wifi30d += bucket
                        if (ts >= w7d) wifi7d += bucket
                        if (ts >= w24h) wifi24h += bucket
                    }
                }
            }
        }

        return NetworkUsageReport(
            past24Hours = NetworkUsageWindow(cellular = cell24h, wifi = wifi24h),
            past7Days = NetworkUsageWindow(cellular = cell7d, wifi = wifi7d),
            past30Days = NetworkUsageWindow(cellular = cell30d, wifi = wifi30d),
            past90Days = NetworkUsageWindow(cellular = cell90d, wifi = wifi90d),
        )
    }

    // Helper extensions for nullable types with JDBC
    private fun PreparedStatement.setNullableInt(index: Int, value: Int?) {
        if (value == null) setNull(index, Types.INTEGER) else setInt(index, value)
    }

    private fun PreparedStatement.setNullableFloat(index: Int, value: Float?) {
        if (value == null) setNull(index, Types.REAL) else setFloat(index, value)
    }

    private fun PreparedStatement.setNullableLong(index: Int, value: Long?) {
        if (value == null) setNull(index, Types.INTEGER) else setLong(index, value)
    }

    private fun java.sql.ResultSet.getNullableInt(column: String): Int? {
        val v = getInt(column)
        return if (wasNull()) null else v
    }

    private fun java.sql.ResultSet.getNullableFloat(column: String): Float? {
        val v = getFloat(column)
        return if (wasNull()) null else v
    }

    private fun java.sql.ResultSet.getNullableLong(column: String): Long? {
        val v = getLong(column)
        return if (wasNull()) null else v
    }
}
