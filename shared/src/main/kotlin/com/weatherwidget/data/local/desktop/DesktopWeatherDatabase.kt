package com.weatherwidget.data.local.desktop

import com.weatherwidget.shared.observations.NwsBlend
import com.weatherwidget.shared.observations.MetarPlausibility
import com.weatherwidget.data.local.LocationMatch
import com.weatherwidget.shared.util.Log
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import kotlin.io.path.createDirectories

class DesktopWeatherDatabase(
    /** The database file; the METAR reconcile's boot marker sits beside it. */
    val dbPath: Path,
    private val writeTiming: DesktopWriteTiming = DesktopWriteTiming(),
) {

    init {
        dbPath.parent.createDirectories()
    }

    /** A new connection, timed by [DesktopWriteTiming] so slow writes name themselves (`DB_WRITE_SLOW`). */
    fun getConnection(): Connection {
        val url = "jdbc:sqlite:${dbPath.toAbsolutePath()}"
        val config = org.sqlite.SQLiteConfig().apply {
            setTransactionMode(org.sqlite.SQLiteConfig.TransactionMode.IMMEDIATE)
            setBusyTimeout(5000)
            setJournalMode(org.sqlite.SQLiteConfig.JournalMode.WAL)
        }
        return writeTiming.open { config.createConnection(url) }
    }

    fun initialize() {
        getConnection().use { conn ->
            conn.createStatement().use { stmt ->
                // Forecasts
                stmt.execute("""
                    CREATE TABLE IF NOT EXISTS forecasts (
                        targetDate INTEGER NOT NULL,
                        dateOfPrediction INTEGER NOT NULL,
                        locationLat REAL NOT NULL,
                        locationLon REAL NOT NULL,
                        highTemp REAL,
                        lowTemp REAL,
                        condition TEXT NOT NULL,
                        nativeDailyIconToken TEXT,
                        isClimateNormal INTEGER NOT NULL DEFAULT 0,
                        source TEXT NOT NULL,
                        precipProbability INTEGER,
                        daytimePrecipProbability INTEGER,
                        nighttimePrecipProbability INTEGER,
                        periodStartTime INTEGER,
                        periodEndTime INTEGER,
                        precipAmountMm REAL,
                        lastConfirmedAt INTEGER NOT NULL,
                        fetchedAt INTEGER NOT NULL,
                        PRIMARY KEY (targetDate, dateOfPrediction, locationLat, locationLon, source, fetchedAt)
                    )
                """.trimIndent())
                stmt.execute("CREATE INDEX IF NOT EXISTS idx_forecasts_location ON forecasts(locationLat, locationLon)")
                if (tableColumns(stmt, "forecasts").contains("lastConfirmedAt")) {
                    stmt.execute("CREATE INDEX IF NOT EXISTS idx_forecasts_confirmed ON forecasts(targetDate, source, locationLat, locationLon, lastConfirmedAt)")
                }

                // Hourly forecasts: one table since v36. A database still below v36 keeps its two
                // old tables until migrate() merges them.
                val hourlyVersion = stmt.executeQuery("PRAGMA user_version").use { if (it.next()) it.getInt(1) else 0 }
                if (hourlyVersion in 1 until HOURLY_TABLE_MERGE_VERSION) {
                    createLegacyHourlyTables(stmt)
                } else {
                    stmt.execute(HOURLY_FORECASTS_DDL)
                    stmt.execute(HOURLY_FORECASTS_INDEX)
                }

                // Observations
                stmt.execute(OBSERVATIONS_DDL)
                stmt.execute("CREATE INDEX IF NOT EXISTS idx_observations_location ON observations(locationLat, locationLon)")
                stmt.execute("CREATE INDEX IF NOT EXISTS idx_observations_time_loc ON observations(timestamp, locationLat, locationLon)")
                stmt.execute("CREATE INDEX IF NOT EXISTS idx_observations_api ON observations(api)")

                // Daily history: high/low extremes, observed day/night precip, (from v6) the
                // resolved forecast rain-chance % snapshotted while each day was current, and
                // (from v7) the frozen forecast overlay + noon cloud % (DailyHistoryFreeze) so the
                // daily bar view can render past days from this table alone.
                // Single source of truth for the DDL so fresh installs and the v19 rebuild can
                // never drift (see companion).
                stmt.execute(Companion.DAILY_HISTORY_NULLABLE_COMPUTED_DDL.trimIndent())
                stmt.execute("CREATE INDEX IF NOT EXISTS idx_daily_history_lookup ON daily_history(date, locationLat, locationLon)")

                // App log — persistent, queryable record of pipeline health (mirrors the Android
                // app_logs table). timestamp is epoch ms so `datetime(timestamp/1000,'unixepoch',
                // 'localtime')` works the same as on Android.
                stmt.execute("""
                    CREATE TABLE IF NOT EXISTS app_logs (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        timestamp INTEGER NOT NULL,
                        level TEXT NOT NULL,
                        tag TEXT NOT NULL,
                        message TEXT NOT NULL
                    )
                """.trimIndent())
                stmt.execute("CREATE INDEX IF NOT EXISTS idx_app_logs_time ON app_logs(timestamp)")

                stmt.execute("""
                    CREATE TABLE IF NOT EXISTS station_cache (
                        cacheKey TEXT PRIMARY KEY,
                        stations TEXT NOT NULL,
                        updatedAt INTEGER NOT NULL
                    )
                """.trimIndent())

                // Climate normals — 12 monthly-average rows per location (mirrors the Android
                // climate_normals table). highTemp/lowTemp are REAL so one-decimal normals survive.
                stmt.execute("""
                    CREATE TABLE IF NOT EXISTS climate_normals (
                        monthDay TEXT NOT NULL,
                        locationKey TEXT NOT NULL,
                        highTemp REAL NOT NULL,
                        lowTemp REAL NOT NULL,
                        fetchedAt INTEGER NOT NULL,
                        PRIMARY KEY (monthDay, locationKey)
                    )
                """.trimIndent())

                // Current status — the daemon's published resolved current-temperature snapshot.
                // Single row per (location, source), overwritten on every fetch. The genmon panel
                // and the UI popup read this instead of re-deriving the value themselves, so the
                // two displays cannot drift. display/applied/delta columns are REAL so one-decimal
                // values survive; nullable because a fresh install resolves nothing until its first
                // fetch.
                stmt.execute("""
                    CREATE TABLE IF NOT EXISTS current_status (
                        locationLat REAL NOT NULL,
                        locationLon REAL NOT NULL,
                        source TEXT NOT NULL,
                        displayTempF REAL,
                        appliedDeltaF REAL,
                        deltaFromYesterdayF REAL,
                        observedAtMs INTEGER,
                        condition TEXT,
                        updatedAt INTEGER NOT NULL,
                        PRIMARY KEY (locationLat, locationLon, source)
                    )
                """.trimIndent())

                // Network usage — persistent record of network data usage (request + response bytes)
                stmt.execute(HOURLY_ACTUALS_DDL)
                // Radar over the site every 10 min (v45, Room MIGRATION_92_93).
                stmt.execute(com.weatherwidget.data.local.RadarFrameSql.DDL)
                stmt.execute("""
                    CREATE TABLE IF NOT EXISTS network_usage (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        timestamp INTEGER NOT NULL,
                        bytes INTEGER NOT NULL,
                        networkType TEXT NOT NULL DEFAULT 'WIFI',
                        isForeground INTEGER NOT NULL DEFAULT 0
                    )
                """.trimIndent())
                stmt.execute("CREATE INDEX IF NOT EXISTS idx_network_usage_timestamp ON network_usage(timestamp)")

                // Requests per day, source and endpoint — same table as Android's (Room v75).
                stmt.execute(API_USAGE_STATS_DDL)

                // How often the user switches sources, per day — same tables as Android's (Room v77).
                // The tracking row records the day these tables first existed (INSERT OR IGNORE).
                stmt.execute(com.weatherwidget.data.local.SourceViewSql.DAYS_DDL)
                stmt.execute(com.weatherwidget.data.local.SourceViewSql.TRACKING_DDL)
                // The last switch to each source (Room v80): HourlyCadence's view age.
                stmt.execute(com.weatherwidget.data.local.SourceViewSql.LAST_VIEW_DDL)
                stmt.execute(
                    com.weatherwidget.data.local.SourceViewSql.trackingStartSql(
                        com.weatherwidget.shared.sourceview.SourceViewTally.dayMs(
                            System.currentTimeMillis(),
                            java.time.ZoneId.systemDefault(),
                        ),
                    ),
                )

                // Migration / Versioning
                val rs = stmt.executeQuery("PRAGMA user_version")
                val currentVersion = if (rs.next()) rs.getInt(1) else 0
                rs.close()
                if (currentVersion == 0) {
                    // A fresh database skips migrate(), so columns added after the shared DDL froze
                    // are added here. Never on an existing database before migrate(): the v19
                    // rebuild copies daily_history with a positional SELECT *.
                    addDailyHistoryExtremeTimeColumns(stmt)
                    addDailyHistoryPriorForecastColumns(stmt)
                    addForecastHindcastColumns(stmt)
                    addForecastHourlySummaryColumns(stmt)
                    addColumnIfMissing(stmt, "forecasts", FORECAST_DAY_PRECIP_PEAK_COLUMN, "INTEGER")
                    addFogColumns(stmt)
                    addFogPredawnColumns(stmt)
                    addColumnIfMissing(stmt, "daily_history", DAILY_HISTORY_DAY_PRECIP_PEAK_COLUMN, "INTEGER")
                    addColumnIfMissing(stmt, "hourly_forecasts", HOURLY_ISSUED_AT_COLUMN, "INTEGER")
                    addForecastPrecipCombinedColumns(stmt)
                    addColumnIfMissing(stmt, "hourly_forecasts", HOURLY_CONFIRMED_AT_COLUMN, "INTEGER")
                    addNativeDailyHighColumns(stmt)
                    addFogClearedAtColumns(stmt)
                    addDewPointColumns(stmt)
                    stmt.execute("PRAGMA user_version = $SCHEMA_VERSION")
                } else {
                    migrate(conn, currentVersion, SCHEMA_VERSION)
                }
                quantizeObservationSites(conn)
            }
        }
        // daily_history needs its rows merged, not just re-keyed, so it runs through the DAO's mapper.
        DesktopWeatherDao(this).quantizeDailyHistoryKeys().takeIf { it > 0 }?.let {
            Log.i("DesktopWeatherDatabase", "quantizeDailyHistoryKeys: rewrote rows=$it")
        }
    }

    /**
     * Observation rows written before desktop quantized their key (2026-10-24; Android always has,
     * `withQuantizedLocation`) moved onto [LocationMatch.quantize]d coordinates, so a re-fetch at a
     * jittered fix replaces rather than adds. Idempotent and cheap once done: one indexed DISTINCT.
     * "Desktop" may be a laptop that moves (user, 2026-10-24). A clash with a row already on the
     * quantized key is the same report; REPLACE keeps one.
     */
    private fun quantizeObservationSites(conn: Connection) {
        val raw = mutableListOf<Pair<Double, Double>>()
        conn.createStatement().use { stmt ->
            stmt.executeQuery("SELECT DISTINCT locationLat, locationLon FROM observations").use { rs ->
                while (rs.next()) {
                    val lat = rs.getDouble(1)
                    val lon = rs.getDouble(2)
                    if (lat != LocationMatch.quantize(lat) || lon != LocationMatch.quantize(lon)) raw += lat to lon
                }
            }
        }
        if (raw.isEmpty()) return
        conn.prepareStatement(
            "UPDATE OR REPLACE observations SET locationLat = ?, locationLon = ? WHERE locationLat = ? AND locationLon = ?",
        ).use { update ->
            raw.forEach { (lat, lon) ->
                update.setDouble(1, LocationMatch.quantize(lat))
                update.setDouble(2, LocationMatch.quantize(lon))
                update.setDouble(3, lat)
                update.setDouble(4, lon)
                update.addBatch()
            }
            update.executeBatch()
        }
        Log.i("DesktopWeatherDatabase", "quantizeObservationSites: moved sites=${raw.size}")
    }

    /** Shared with Android by way of [MetarPlausibility]; see the v24 block in [migrate]. */
    private fun requalifyStoredMetars(conn: Connection) {
        data class Key(
            val stationId: String,
            val timestamp: Long,
            val lat: Double,
            val lon: Double,
            val api: String,
        )

        val failed = mutableListOf<Key>()
        conn.prepareStatement(
            "SELECT stationId, timestamp, locationLat, locationLon, api, temperature, rawMetar " +
                "FROM observations WHERE qcFailed = 0 AND rawMetar IS NOT NULL AND rawMetar != ''",
        ).use { select ->
            select.executeQuery().use { rs ->
                while (rs.next()) {
                    val temperature = rs.getFloat("temperature")
                    val rawMetar = rs.getString("rawMetar")
                    if (!MetarPlausibility.check(temperature, rawMetar).failed) continue
                    failed += Key(
                        stationId = rs.getString("stationId"),
                        timestamp = rs.getLong("timestamp"),
                        lat = rs.getDouble("locationLat"),
                        lon = rs.getDouble("locationLon"),
                        api = rs.getString("api"),
                    )
                }
            }
        }
        if (failed.isEmpty()) return

        conn.prepareStatement(
            "UPDATE observations SET qcFailed = 1 WHERE stationId = ? AND timestamp = ? " +
                "AND locationLat = ? AND locationLon = ? AND api = ?",
        ).use { update ->
            failed.forEach { key ->
                update.setString(1, key.stationId)
                update.setLong(2, key.timestamp)
                update.setDouble(3, key.lat)
                update.setDouble(4, key.lon)
                update.setString(5, key.api)
                update.addBatch()
            }
            update.executeBatch()
        }
    }

    private fun migrate(conn: Connection, from: Int, to: Int) {
        if (from >= to) return
        conn.createStatement().use { stmt ->
            // v3: collapse coordinate-fragmented hourly rows (float lat/lon in the PK let GPS jitter
            // accumulate one row per precision for the same hour) — keep the freshest per quantized
            // key and round survivors onto the grid LocationMatch.quantize now writes to.
            if (from < 3) {
                dedupeQuantizeHourly(stmt, "hourly_forecasts", "")
                dedupeQuantizeHourly(stmt, "hourly_forecast_history", ", h.timestampToGroupPredictions")
            }
            if (from < 4) {
                addColumnIfMissing(stmt, "observations", "isWebFallback", "INTEGER NOT NULL DEFAULT 0")
            }
            // v5: round forecasts lat/lon onto the LocationMatch.quantize grid (the daily-view
            // counterpart of the v3 hourly collapse). Unlike hourly, forecasts keeps per-batch
            // history for accuracy/evolution, so dedupe ONLY true rounded-PK collisions
            // (fetchedAt is ms-precision, so genuine collisions are vanishingly rare).
            if (from < 5) {
                stmt.execute(
                    "DELETE FROM forecasts WHERE rowid NOT IN (" +
                        "SELECT MAX(rowid) FROM forecasts GROUP BY targetDate, dateOfPrediction, source, fetchedAt, " +
                        "ROUND(locationLat, 3), ROUND(locationLon, 3))",
                )
                stmt.execute("UPDATE forecasts SET locationLat = ROUND(locationLat, 3), locationLon = ROUND(locationLon, 3)")
            }
            // v6: daily_extremes -> daily_history (the table now also holds displayed forecast
            // rain-chance snapshots, not just temperature extremes), plus the two chance columns.
            if (from < 6) {
                if (hasTable(stmt, "daily_extremes")) {
                    if (!hasTable(stmt, "daily_history")) {
                        stmt.execute("ALTER TABLE daily_extremes RENAME TO daily_history")
                    } else {
                        // daily_history already exists (fresh CREATE TABLE with latest schema
                        // ran first). Merge data, adapting to whatever columns are present.
                        val dailyHistoryCols = tableColumns(stmt, "daily_history")
                        val targetHigh = if (dailyHistoryCols.contains("computedHighTemp")) "computedHighTemp" else "highTemp"
                        val targetLow = if (dailyHistoryCols.contains("computedLowTemp")) "computedLowTemp" else "lowTemp"
                        stmt.execute("""
                            INSERT OR IGNORE INTO daily_history (date, source, locationLat, locationLon, $targetHigh, $targetLow, condition, updatedAt, precipAmountMm, precipDayMm, precipNightMm)
                            SELECT date, source, locationLat, locationLon, highTemp, lowTemp, condition, updatedAt, precipAmountMm, precipDayMm, precipNightMm FROM daily_extremes
                        """.trimIndent())
                        stmt.execute("DROP TABLE daily_extremes")
                    }
                }
                addColumnIfMissing(stmt, "daily_history", "forecastDayPrecipChance", "INTEGER")
                addColumnIfMissing(stmt, "daily_history", "forecastNightPrecipChance", "INTEGER")
            }
            // v7: frozen forecast-overlay + noon-cloud columns (DailyHistoryFreeze) — the daily bar
            // view's remaining external display inputs, archived so past days render from this row
            // alone once the forecasts / hourly tables age out.
            if (from < 7) {
                addColumnIfMissing(stmt, "daily_history", "forecastHighTemp", "REAL")
                addColumnIfMissing(stmt, "daily_history", "forecastLowTemp", "REAL")
                addColumnIfMissing(stmt, "daily_history", "forecastPrecipAmountMm", "REAL")
                addColumnIfMissing(stmt, "daily_history", "noonCloudPercent", "INTEGER")
            }
            if (from < 8) {
                val rs = stmt.executeQuery("PRAGMA table_info(hourly_forecast_history)")
                var hasSnapshotBucket = false
                while (rs.next()) {
                    if (rs.getString("name") == "snapshotBucket") {
                        hasSnapshotBucket = true
                        break
                    }
                }
                rs.close()
                if (hasSnapshotBucket) {
                    stmt.execute("DROP INDEX IF EXISTS idx_hourly_history_lookup")
                    stmt.execute("ALTER TABLE hourly_forecast_history RENAME COLUMN snapshotBucket TO timestampToGroupPredictions")
                    stmt.execute("CREATE INDEX IF NOT EXISTS idx_hourly_history_lookup ON hourly_forecast_history(locationLat, locationLon, source, timestampToGroupPredictions)")
                }
            }
            if (from < 9) {
                val rs = stmt.executeQuery("PRAGMA table_info(forecasts)")
                var hasForecastDate = false
                while (rs.next()) {
                    if (rs.getString("name") == "forecastDate") {
                        hasForecastDate = true
                        break
                    }
                }
                rs.close()
                if (hasForecastDate) {
                    stmt.execute("ALTER TABLE forecasts RENAME COLUMN forecastDate TO dateOfPrediction")
                }
            }
            if (from < 10) {
                val rs = stmt.executeQuery("PRAGMA table_info(forecasts)")
                var hasLocationName = false
                while (rs.next()) {
                    if (rs.getString("name") == "locationName") {
                        hasLocationName = true
                        break
                    }
                }
                rs.close()
                if (hasLocationName) {
                    stmt.execute("ALTER TABLE forecasts DROP COLUMN locationName")
                }
            }
            // v11: mark readings rejected by upstream QC (Synoptic qc_flags) so the stations UI
            // can show them without letting them into blends.
            if (from < 11) {
                addColumnIfMissing(stmt, "observations", "qcFailed", "INTEGER NOT NULL DEFAULT 0")
            }
            // v12: rename highTemp/lowTemp → computedHighTemp/computedLowTemp to clarify these
            // are the IDW-blended extremes ("Location actual"), and add apiHighTemp/apiLowTemp
            // for provider-reported observed values ("API actual").
            if (from < 12) {
                val cols = tableColumns(stmt, "daily_history")
                val hasHighTemp = cols.contains("highTemp")
                val hasLowTemp = cols.contains("lowTemp")
                if (hasHighTemp || hasLowTemp) {
                    stmt.execute("""
                        CREATE TABLE daily_history_new (
                            date INTEGER NOT NULL,
                            source TEXT NOT NULL,
                            locationLat REAL NOT NULL,
                            locationLon REAL NOT NULL,
                            computedHighTemp REAL NOT NULL,
                            computedLowTemp REAL NOT NULL,
                            condition TEXT NOT NULL,
                            updatedAt INTEGER NOT NULL,
                            precipAmountMm REAL,
                            precipDayMm REAL,
                            precipNightMm REAL,
                            forecastDayPrecipChance INTEGER,
                            forecastNightPrecipChance INTEGER,
                            forecastHighTemp REAL,
                            forecastLowTemp REAL,
                            forecastPrecipAmountMm REAL,
                            noonCloudPercent INTEGER,
                            apiHighTemp REAL,
                            apiLowTemp REAL,
                            PRIMARY KEY (date, source, locationLat, locationLon)
                        )
                    """.trimIndent())
                    val highSrc = if (hasHighTemp) "highTemp" else "computedHighTemp"
                    val lowSrc = if (hasLowTemp) "lowTemp" else "computedLowTemp"
                    stmt.execute("""
                        INSERT INTO daily_history_new (
                            date, source, locationLat, locationLon,
                            computedHighTemp, computedLowTemp, condition, updatedAt,
                            precipAmountMm, precipDayMm, precipNightMm,
                            forecastDayPrecipChance, forecastNightPrecipChance,
                            forecastHighTemp, forecastLowTemp,
                            forecastPrecipAmountMm, noonCloudPercent
                        )
                        SELECT
                            date, source, locationLat, locationLon,
                            COALESCE($highSrc, 0), COALESCE($lowSrc, 0), condition, updatedAt,
                            precipAmountMm, precipDayMm, precipNightMm,
                            forecastDayPrecipChance, forecastNightPrecipChance,
                            forecastHighTemp, forecastLowTemp,
                            forecastPrecipAmountMm, noonCloudPercent
                        FROM daily_history
                        WHERE $highSrc IS NOT NULL AND $lowSrc IS NOT NULL
                    """.trimIndent())
                    stmt.execute("DROP TABLE daily_history")
                    stmt.execute("ALTER TABLE daily_history_new RENAME TO daily_history")
                    stmt.execute("CREATE INDEX IF NOT EXISTS idx_daily_history_lookup ON daily_history(date, locationLat, locationLon)")
                } else {
                    // Fresh v11 install already has computedHighTemp/computedLowTemp — just add api
                    addColumnIfMissing(stmt, "daily_history", "apiHighTemp", "REAL")
                    addColumnIfMissing(stmt, "daily_history", "apiLowTemp", "REAL")
                }
            }
            // v13: add the station provenance columns, and repair NWS api actuals that were
            // really gridpoint FORECAST values. persistNwsApiActuals used to file the leftover
            // past-date windows of the NDFD forecast grid as observations, so a past day's
            // "actual" was that day's forecast. Mirrors Room MIGRATION_58_59 on Android; see
            // plans/260808-nws-actuals-forecast-contamination.md.
            if (from < 13) {
                addColumnIfMissing(stmt, "daily_history", "apiStationId", "TEXT")
                addColumnIfMissing(stmt, "daily_history", "apiStationDistanceKm", "REAL")
                // Both writers that ever populated NWS api actuals are gone (gridpoint FORECAST
                // values, and Open-Meteo ERA5 filling their gaps), so none of the stored values
                // are legitimate. Clear them all; the station resolver refills from observations.
                stmt.execute("UPDATE daily_history SET apiHighTemp = NULL, apiLowTemp = NULL WHERE source = 'NWS'")
            }
            // v14: record which pipeline produced a row's NWS actuals (DailyActualsSource), which
            // also replaces the implicit `apiStationId != null` freeze marker.
            if (from < 14) {
                addColumnIfMissing(stmt, "daily_history", "actualsSource", "TEXT")
            }
            // v15: record which code path last wrote the row (DailyHistoryWriter). Diagnostic.
            if (from < 15) {
                addColumnIfMissing(stmt, "daily_history", "lastWriter", "TEXT")
            }
            // v16: low-layer cloud cover on the hourly rows, alongside the existing total column.
            // The cloud graph draws the low layer — it is what someone outside would call
            // cloudiness — while the total still drives sun dimming and the condition icon.
            if (from < 16) {
                addColumnIfMissing(stmt, "hourly_forecasts", "cloudCoverLow", "INTEGER")
                addColumnIfMissing(stmt, "hourly_forecast_history", "cloudCoverLow", "INTEGER")
            }
            // v17: cloud cover on observations, retiring the parallel OPEN_METEO_RETRO series that
            // v16 added. See the Room MIGRATION_62_63 comment for the reasoning; the two schemas
            // move together.
            if (from < 17) {
                addColumnIfMissing(stmt, "observations", "cloudCover", "INTEGER")
                addColumnIfMissing(stmt, "observations", "cloudCoverLow", "INTEGER")
                stmt.execute("DELETE FROM hourly_forecast_history WHERE source = 'OPEN_METEO_RETRO'")
            }
            // v18: isMetar on observations, so the cloud blend can prefer an actual METAR over the
            // ASOS 5-minute row that would otherwise win on nearest-to-the-hour. Backfilled as 0 —
            // minute-of-hour cannot re-derive it (KNUQ's METARs land on :15/:35/:55). Moves with
            // the Room MIGRATION_63_64.
            if (from < 18) {
                addColumnIfMissing(stmt, "observations", "isMetar", "INTEGER NOT NULL DEFAULT 0")
            }
            // v19: computedHighTemp/computedLowTemp become nullable, making room for forecast-only
            // rows (DailyHistoryWriter.FORECAST_ONLY_ROW): a source with no actuals product freezes
            // its final forecast into the overlay columns so daily history renders from the row
            // alone, while NULL computed* marks the absence of observations and keeps the row out
            // of accuracy baselines. Moves with the Room MIGRATION_64_65. NOT NULL removal in
            // SQLite is a table rebuild.
            if (from < 19) {
                rebuildDailyHistoryNullableComputed(stmt)
            }
            // v20: rawMetar on observations, storing the original raw METAR string for
            // inspection and diagnostics. Moves with the Room MIGRATION_65_66.
            if (from < 20) {
                addColumnIfMissing(stmt, "observations", "rawMetar", "TEXT")
            }
            if (from < 21) {
                // Widen the observations key to (stationId, timestamp, locationLat, locationLon, api),
                // matching Android's v67. SQLite cannot alter a primary key, so recreate and copy.
                // Rows already lost to the old key cannot be recovered; they rebuild on next fetch.
                stmt.execute("ALTER TABLE observations RENAME TO observations_old_v20")
                stmt.execute(
                    """
                    CREATE TABLE observations (
                        stationId TEXT NOT NULL,
                        stationName TEXT NOT NULL,
                        timestamp INTEGER NOT NULL,
                        temperature REAL NOT NULL,
                        condition TEXT NOT NULL,
                        locationLat REAL NOT NULL,
                        locationLon REAL NOT NULL,
                        distanceKm REAL NOT NULL DEFAULT 0,
                        stationType TEXT NOT NULL DEFAULT 'UNKNOWN',
                        fetchedAt INTEGER NOT NULL,
                        maxTempLast24h REAL,
                        minTempLast24h REAL,
                        api TEXT NOT NULL,
                        precipAmountMm REAL,
                        isWebFallback INTEGER NOT NULL DEFAULT 0,
                        qcFailed INTEGER NOT NULL DEFAULT 0,
                        cloudCover INTEGER,
                        cloudCoverLow INTEGER,
                        isMetar INTEGER NOT NULL DEFAULT 0,
                        rawMetar TEXT,
                        PRIMARY KEY (stationId, timestamp, locationLat, locationLon, api)
                    )
                    """.trimIndent(),
                )
                stmt.execute(
                    """
                    INSERT INTO observations SELECT
                        stationId, stationName, timestamp, temperature, condition,
                        locationLat, locationLon, distanceKm, stationType, fetchedAt,
                        maxTempLast24h, minTempLast24h, api, precipAmountMm,
                        isWebFallback, qcFailed, cloudCover, cloudCoverLow, isMetar, rawMetar
                    FROM observations_old_v20
                    """.trimIndent(),
                )
                stmt.execute("DROP TABLE observations_old_v20")
                stmt.execute("CREATE INDEX IF NOT EXISTS idx_observations_location ON observations(locationLat, locationLon)")
                stmt.execute("CREATE INDEX IF NOT EXISTS idx_observations_time_loc ON observations(timestamp, locationLat, locationLon)")
                stmt.execute("CREATE INDEX IF NOT EXISTS idx_observations_api ON observations(api)")
            }
            if (from < 22) {
                addColumnIfMissing(stmt, "hourly_forecasts", "cloudCoverMid", "INTEGER")
                addColumnIfMissing(stmt, "hourly_forecasts", "cloudCoverHigh", "INTEGER")
                addColumnIfMissing(stmt, "hourly_forecast_history", "cloudCoverMid", "INTEGER")
                addColumnIfMissing(stmt, "hourly_forecast_history", "cloudCoverHigh", "INTEGER")
            }
            if (from < 23) {
                addColumnIfMissing(stmt, "observations", "cloudCoverMid", "INTEGER")
                addColumnIfMissing(stmt, "observations", "cloudCoverHigh", "INTEGER")
                addColumnIfMissing(stmt, "observations", "cloudBaseLowMeters", "INTEGER")
                addColumnIfMissing(stmt, "observations", "cloudBaseMidMeters", "INTEGER")
                addColumnIfMissing(stmt, "observations", "cloudBaseHighMeters", "INTEGER")
                addColumnIfMissing(stmt, "observations", "cloudEnvelopeBaseMeters", "INTEGER")
                addColumnIfMissing(stmt, "observations", "cloudEnvelopeTopMeters", "INTEGER")
                addColumnIfMissing(stmt, "observations", "cloudVerticalKind", "INTEGER NOT NULL DEFAULT 0")
            }
            // v24: data-only repair, mirroring Android's MIGRATION_69_70. Re-runs MetarPlausibility
            // over stored readings that still carry a raw report, so ones written before the check
            // existed are judged by it too. Future-only would leave a corrupt reading poisoning the
            // 72-hour hourly blend window for days, and the sticky daily-low ratchet could latch it
            // permanently. Flagging is reversible and keeps the row visible in the stations UI.
            if (from < 24) {
                requalifyStoredMetars(conn)
            }
            // v25: when the day's blended high/low was reached, so a past day's forecast overlay can
            // be settled to the last forecast fetched before it (ForecastOverlaySettle). Moves with
            // the Room MIGRATION_71_72.
            if (from < 25) {
                addDailyHistoryExtremeTimeColumns(stmt)
            }
            // v26: the frozen "yesterday's forecast" (left bar of a past day's triple bar), picked at
            // 24h before the low/high cutoffs (PriorDayForecast). Moves with Room MIGRATION_72_73.
            if (from < 26) {
                addDailyHistoryPriorForecastColumns(stmt)
            }
            // v27: the raw same-day extreme a source sent after its cutoff, kept beside the forecast
            // columns (which still ignore it) for the past-day dashed fallback. Moves with Room
            // MIGRATION_73_74.
            if (from < 27) {
                addForecastHindcastColumns(stmt)
            }
            // v28: api_usage_stats (requests per day/source/endpoint). Created by initialize()'s
            // CREATE TABLE IF NOT EXISTS before migrate() runs; nothing to move. Room MIGRATION_74_75.
            // v29: observations.stationType TEXT -> INTEGER (StationType.dbCode). SQLite cannot change
            // a column type, so rebuild. Room MIGRATION_75_76.
            // plans/261009-station-type-enum-integer-codes-in-db.md
            if (from < 29) {
                stmt.execute("ALTER TABLE observations RENAME TO observations_old_v29")
                stmt.execute(OBSERVATIONS_DDL)
                stmt.execute(observationStationTypeCopySql("observations_old_v29", "observations"))
                stmt.execute("DROP TABLE observations_old_v29")
                stmt.execute("CREATE INDEX IF NOT EXISTS idx_observations_location ON observations(locationLat, locationLon)")
                stmt.execute("CREATE INDEX IF NOT EXISTS idx_observations_time_loc ON observations(timestamp, locationLat, locationLon)")
                stmt.execute("CREATE INDEX IF NOT EXISTS idx_observations_api ON observations(api)")
            }
            // v30: source_view_days + source_view_tracking (how often the user switches sources).
            // Created by initialize()'s CREATE TABLE IF NOT EXISTS before migrate() runs; nothing to
            // move. Room MIGRATION_76_77. plans/261010-source-view-tracking-table.md
            // v31: the daily view's noon cloud and hourly rain maxima on the forecast row, so hourly is
            // stored to 72 h only. Room MIGRATION_77_78.
            // performance/261010-daily-view-summaries-instead-of-far-hourly.md
            if (from < 31) {
                addForecastHourlySummaryColumns(stmt)
            }
            // v32: Google's daily low moved to the morning it ends; stored rows shifted the same way,
            // once. Room MIGRATION_78_79. plans/261010-google-daily-low-filed-under-the-morning-it-ends.md
            if (from < 32) {
                val batchCol = if (tableColumns(stmt, "forecasts").contains("lastConfirmedAt")) "lastConfirmedAt" else "batchFetchedAt"
                googleLowShiftSql(batchCol).forEach { stmt.execute(it) }
            }
            // v33: `source_last_view`, created by initialize()'s CREATE TABLE IF NOT EXISTS before
            // migrate() runs; nothing to move. Room MIGRATION_79_80.
            // performance/261011-hourly-cadence-by-last-view-and-fuzzy-full-window.md
            // v34: forecasts.hourlyDayPrecipPeakAt, the hour the day's rain chance peaks.
            // Room MIGRATION_80_81. plans/261018-daily-rain-chance-peak-hour.md
            if (from < 34) {
                addColumnIfMissing(stmt, "forecasts", FORECAST_DAY_PRECIP_PEAK_COLUMN, "INTEGER")
            }
            // v35: rename forecasts.batchFetchedAt to lastConfirmedAt.
            // Room MIGRATION_81_82. plans/261025-rename-batchfetchedat-to-lastconfirmedat.md
            if (from < 35) {
                if (tableColumns(stmt, "forecasts").contains("batchFetchedAt")) {
                    stmt.execute("DROP INDEX IF EXISTS idx_forecasts_batch")
                    stmt.execute("ALTER TABLE forecasts RENAME COLUMN batchFetchedAt TO lastConfirmedAt")
                    stmt.execute("CREATE INDEX IF NOT EXISTS idx_forecasts_confirmed ON forecasts(targetDate, source, locationLat, locationLon, lastConfirmedAt)")
                }
            }
            // v36: one hourly table. Room MIGRATION_83_84. plans/261101-one-hourly-forecast-table.md
            if (from < HOURLY_TABLE_MERGE_VERSION) {
                com.weatherwidget.data.local.HourlyTableMerge.STATEMENTS.forEach(stmt::execute)
                stmt.execute("DROP INDEX IF EXISTS idx_hourly_location")
                stmt.execute(HOURLY_FORECASTS_INDEX)
            }
            // v37: hourly_actuals, created by initialize() before migrate() runs. Room MIGRATION_84_85.
            // v38: morning fog on forecasts (ForecastMorningFog) and observed fog on daily_history
            // (ObservedMorningFog). Room MIGRATION_85_86. plans/261111-daily-bar-morning-fog.md
            if (from < 38) {
                addFogColumns(stmt)
            }
            // v39: hourly_forecasts.visibilityMi, so today's fog still ahead reads the provider's
            // visibility from stored hours (Room MIGRATION_86_87).
            if (from < 39) {
                addColumnIfMissing(stmt, "hourly_forecasts", HOURLY_VISIBILITY_COLUMN, "REAL")
            }
            // v40: fog that ended before sunrise draws petite (MorningFog.predawn). Room MIGRATION_87_88.
            // plans/261112-observed-no-fog-vetoes-forecast.md
            if (from < 40) {
                addFogPredawnColumns(stmt)
            }
            // v41: daily_history.forecastDayPrecipPeakAt, frozen with forecastDayPrecipChance so a past
            // day keeps its peak hour. Room MIGRATION_88_89. plans/261113-today-rain-peak-never-hidden.md
            if (from < 41) {
                addColumnIfMissing(stmt, "daily_history", DAILY_HISTORY_DAY_PRECIP_PEAK_COLUMN, "INTEGER")
            }
            // v42: hourly_forecasts.issuedAt, the provider's issuance (NWS updateTime), which the
            // settled pick compares. Room MIGRATION_89_90. plans/261114-nws-issuance-time-prior.md
            if (from < 42) {
                addColumnIfMissing(stmt, "hourly_forecasts", HOURLY_ISSUED_AT_COLUMN, "INTEGER")
            }
            // v43: forecasts.hourly{Day,Night}PrecipCombined, each window's chance of rain in at least
            // one hour (CombinedRainChance). Room MIGRATION_90_91.
            // plans/261117-google-combined-daily-rain-chance.md
            if (from < 43) {
                addForecastPrecipCombinedColumns(stmt)
            }
            // v44: hourly_forecasts.confirmedAt, the last time a fetch checked the row and judged it
            // unchanged (Google's skipped hour pages). Room MIGRATION_91_92.
            // plans/261128-google-hour-pages-skip-when-daily-unchanged.md
            if (from < 44) {
                addColumnIfMissing(stmt, "hourly_forecasts", HOURLY_CONFIRMED_AT_COLUMN, "INTEGER")
            }
            // v45: radar_frames, the radar pixel over the site every 10 min. initialize() creates it
            // before migrate() runs, as hourly_actuals; this keeps the step explicit. Room MIGRATION_92_93.
            // plans/261129-radar-observed-rain-history.md
            if (from < 45) {
                stmt.execute(com.weatherwidget.data.local.RadarFrameSql.DDL)
            }
            // v46: NWS native daily MaxT archived alongside hourly-max highTemp on forecasts and
            // daily_history (same-day + prior-day). Room MIGRATION_93_94.
            // plans/261210-nws-daily-high-from-hourly-and-archive-native-max.md
            if (from < 46) {
                addNativeDailyHighColumns(stmt)
            }
            // v47: morning fog burn-off/clear timestamp (`MorningFog.clearedAtMs`) on forecasts and
            // daily_history. Room MIGRATION_94_95.
            // plans/261215-dense-fog-lift-and-hourly-fog-band.md
            if (from < 47) {
                addFogClearedAtColumns(stmt)
            }
            // v48: dew point (°F) on hourly_forecasts and observations. Room MIGRATION_95_96.
            // plans/261227-dew-point-and-dense-fog-header-icon.md
            if (from < 48) {
                addDewPointColumns(stmt)
            }
            stmt.execute("PRAGMA user_version = $to")
        }
    }

    /** The two hourly tables as they stood before v36, for the migrations that still touch them. */
    private fun createLegacyHourlyTables(stmt: java.sql.Statement) {
        stmt.execute(
            HOURLY_FORECASTS_DDL
                .replace("hourly_forecasts", "hourly_forecast_history"),
        )
        stmt.execute(
            HOURLY_FORECASTS_DDL.lines()
                .filterNot { "timestampToGroupPredictions INTEGER" in it }
                .joinToString("\n")
                .replace(", timestampToGroupPredictions)", ")"),
        )
        stmt.execute("CREATE INDEX IF NOT EXISTS idx_hourly_location ON hourly_forecasts(locationLat, locationLon)")
        stmt.execute("CREATE INDEX IF NOT EXISTS idx_hourly_history_lookup ON hourly_forecast_history(locationLat, locationLon, source, timestampToGroupPredictions)")
    }

    private fun hasTable(stmt: java.sql.Statement, table: String): Boolean {
        val rs = stmt.executeQuery("SELECT name FROM sqlite_master WHERE type='table' AND name='$table'")
        val exists = rs.next()
        rs.close()
        return exists
    }

    private fun addDailyHistoryExtremeTimeColumns(stmt: java.sql.Statement) {
        DAILY_HISTORY_EXTREME_TIME_COLUMNS.forEach { addColumnIfMissing(stmt, "daily_history", it, "INTEGER") }
    }

    private fun addDewPointColumns(stmt: java.sql.Statement) {
        addColumnIfMissing(stmt, "hourly_forecasts", HOURLY_DEW_POINT_COLUMN, "REAL")
        addColumnIfMissing(stmt, "observations", OBSERVATION_DEW_POINT_COLUMN, "REAL")
    }

    private fun addDailyHistoryPriorForecastColumns(stmt: java.sql.Statement) {
        DAILY_HISTORY_PRIOR_FORECAST_COLUMNS.forEach { addColumnIfMissing(stmt, "daily_history", it, "REAL") }
    }

    private fun addForecastHindcastColumns(stmt: java.sql.Statement) {
        FORECAST_HINDCAST_COLUMNS.forEach { addColumnIfMissing(stmt, "forecasts", it, "REAL") }
    }

    private fun addForecastHourlySummaryColumns(stmt: java.sql.Statement) {
        FORECAST_HOURLY_SUMMARY_COLUMNS.forEach { addColumnIfMissing(stmt, "forecasts", it, "INTEGER") }
    }

    private fun addFogColumns(stmt: java.sql.Statement) {
        FORECAST_FOG_COLUMNS.forEach { (column, type) -> addColumnIfMissing(stmt, "forecasts", column, type) }
        DAILY_HISTORY_FOG_COLUMNS.forEach { (column, type) -> addColumnIfMissing(stmt, "daily_history", column, type) }
        if (hasTable(stmt, "hourly_forecasts")) addColumnIfMissing(stmt, "hourly_forecasts", HOURLY_VISIBILITY_COLUMN, "REAL")
    }

    private fun addForecastPrecipCombinedColumns(stmt: java.sql.Statement) {
        FORECAST_PRECIP_COMBINED_COLUMNS.forEach { addColumnIfMissing(stmt, "forecasts", it, "INTEGER") }
    }

    private fun addFogPredawnColumns(stmt: java.sql.Statement) {
        addColumnIfMissing(stmt, "forecasts", FORECAST_FOG_PREDAWN_COLUMN, "INTEGER")
        addColumnIfMissing(stmt, "daily_history", DAILY_HISTORY_FOG_PREDAWN_COLUMN, "INTEGER")
    }

    private fun addNativeDailyHighColumns(stmt: java.sql.Statement) {
        addColumnIfMissing(stmt, "forecasts", FORECAST_NATIVE_DAILY_HIGH_COLUMN, "REAL")
        addColumnIfMissing(stmt, "daily_history", DAILY_HISTORY_NATIVE_DAILY_HIGH_COLUMN, "REAL")
        addColumnIfMissing(stmt, "daily_history", DAILY_HISTORY_PRIOR_NATIVE_DAILY_HIGH_COLUMN, "REAL")
    }

    private fun addFogClearedAtColumns(stmt: java.sql.Statement) {
        addColumnIfMissing(stmt, "forecasts", FORECAST_FOG_CLEARED_AT_COLUMN, "INTEGER")
        addColumnIfMissing(stmt, "daily_history", DAILY_HISTORY_FOG_CLEARED_AT_COLUMN, "INTEGER")
    }

    private fun addColumnIfMissing(stmt: java.sql.Statement, table: String, column: String, type: String) {
        val columns = tableColumns(stmt, table)
        if (!columns.contains(column)) {
            stmt.execute("ALTER TABLE $table ADD COLUMN $column $type")
        }
    }

    private fun tableColumns(stmt: java.sql.Statement, table: String): List<String> {
        val columns = mutableListOf<String>()
        stmt.executeQuery("PRAGMA table_info($table)").use { rs ->
            while (rs.next()) {
                columns.add(rs.getString("name"))
            }
        }
        return columns
    }

    /** Keep the freshest row per (dateTime, source[, snapshotBucket], rounded lat/lon), then round
     *  the surviving coordinates so future REPLACE upserts overwrite instead of fragmenting. */
    private fun dedupeQuantizeHourly(stmt: java.sql.Statement, table: String, bucketCol: String) {
        val bucketJoin = if (bucketCol.isEmpty()) "" else " AND h2.timestampToGroupPredictions = h.timestampToGroupPredictions"
        stmt.execute(
            "DELETE FROM $table WHERE rowid NOT IN (" +
                "SELECT rowid FROM $table h WHERE fetchedAt = (" +
                "SELECT MAX(fetchedAt) FROM $table h2 WHERE " +
                "h2.dateTime = h.dateTime AND h2.source = h.source$bucketJoin AND " +
                "ROUND(h2.locationLat, 3) = ROUND(h.locationLat, 3) AND " +
                "ROUND(h2.locationLon, 3) = ROUND(h.locationLon, 3)) " +
                "GROUP BY h.dateTime, h.source$bucketCol, ROUND(h.locationLat, 3), ROUND(h.locationLon, 3))",
        )
        stmt.execute("UPDATE $table SET locationLat = ROUND(locationLat, 3), locationLon = ROUND(locationLon, 3)")
    }

    companion object {
        /**
         * The observations table, shared by initialize() (fresh installs) and the v29 rebuild so the
         * two cannot drift. `stationType` is [com.weatherwidget.data.model.StationType.dbCode].
         */
        val OBSERVATIONS_DDL = """
                    CREATE TABLE IF NOT EXISTS observations (
                        stationId TEXT NOT NULL,
                        stationName TEXT NOT NULL,
                        timestamp INTEGER NOT NULL,
                        temperature REAL NOT NULL,
                        condition TEXT NOT NULL,
                        locationLat REAL NOT NULL,
                        locationLon REAL NOT NULL,
                        distanceKm REAL NOT NULL DEFAULT 0,
                        stationType INTEGER NOT NULL DEFAULT 0,
                        fetchedAt INTEGER NOT NULL,
                        maxTempLast24h REAL,
                        minTempLast24h REAL,
                        api TEXT NOT NULL,
                        precipAmountMm REAL,
                        isWebFallback INTEGER NOT NULL DEFAULT 0,
                        qcFailed INTEGER NOT NULL DEFAULT 0,
                        cloudCover INTEGER,
                        cloudCoverLow INTEGER,
                        isMetar INTEGER NOT NULL DEFAULT 0,
                        rawMetar TEXT,
                        cloudCoverMid INTEGER,
                        cloudCoverHigh INTEGER,
                        cloudBaseLowMeters INTEGER,
                        cloudBaseMidMeters INTEGER,
                        cloudBaseHighMeters INTEGER,
                        cloudEnvelopeBaseMeters INTEGER,
                        cloudEnvelopeTopMeters INTEGER,
                        cloudVerticalKind INTEGER NOT NULL DEFAULT 0,
                        -- Location AND api are part of the identity. Two sources can observe the
                        -- same station at the same instant (aviationweather and api.weather.gov both
                        -- serve KNUQ), and one physical site can be observed from two fetch
                        -- coordinates. Without them, an INSERT OR REPLACE silently destroys the other
                        -- row and flips its provenance — measured on Android 2026-08-23, KNUQ was cut
                        -- to 1 NWS row against 70 METAR rows. Matches Android's key exactly.
                        PRIMARY KEY (stationId, timestamp, locationLat, locationLon, api)
                    )
                """.trimIndent()

        /** Every observations column, in DDL order; the v29 rebuild copies them by name. */
        val OBSERVATION_COLUMNS = listOf(
            "stationId", "stationName", "timestamp", "temperature", "condition", "locationLat",
            "locationLon", "distanceKm", "stationType", "fetchedAt", "maxTempLast24h", "minTempLast24h",
            "api", "precipAmountMm", "isWebFallback", "qcFailed", "cloudCover", "cloudCoverLow",
            "isMetar", "rawMetar", "cloudCoverMid", "cloudCoverHigh", "cloudBaseLowMeters",
            "cloudBaseMidMeters", "cloudBaseHighMeters", "cloudEnvelopeBaseMeters",
            "cloudEnvelopeTopMeters", "cloudVerticalKind",
        )

        /**
         * `INSERT … SELECT` body for rebuilding observations with integer station types: every
         * column by name, `stationType` converted by the shared CASE, `NWS_BLEND` rows skipped (the
         * blend is computed on read now). Shared by desktop v29 and Room MIGRATION_75_76.
         */
        fun observationStationTypeCopySql(from: String, to: String): String {
            val columns = OBSERVATION_COLUMNS.joinToString(", ")
            val select = OBSERVATION_COLUMNS.joinToString(", ") {
                if (it == "stationType") com.weatherwidget.data.model.StationType.SQL_CODE_FROM_LEGACY_NAME else it
            }
            return "INSERT INTO $to ($columns) SELECT $select FROM $from WHERE stationId != '${NwsBlend.STATION_ID}'"
        }

        /**
         * Public so tests can assert "initialize() migrates all the way to current" rather than
         * hardcoding a literal — a hardcoded 23 in DesktopObservedCloudSchemaTest is what broke on
         * the v24 bump, even though that test is about the v22 cloud columns and not about the
         * version number at all.
         */
        const val SCHEMA_VERSION = 48
        private const val HOURLY_TABLE_MERGE_VERSION = 36

        /** Room's `HourlyActualEntity` declares the same columns (MIGRATION_84_85). */
        const val HOURLY_ACTUALS_DDL =
            "CREATE TABLE IF NOT EXISTS `hourly_actuals` (`hourMs` INTEGER NOT NULL, `source` TEXT NOT NULL, " +
                "`locationLat` REAL NOT NULL, `locationLon` REAL NOT NULL, `temperature` REAL, " +
                "`precipAmountMm` REAL, `cloudCover` INTEGER, `cloudCoverLow` INTEGER, `cloudCoverMid` INTEGER, " +
                "`cloudCoverHigh` INTEGER, `archivedAt` INTEGER NOT NULL, " +
                "PRIMARY KEY(`hourMs`, `source`, `locationLat`, `locationLon`))"

        private val HOURLY_FORECASTS_DDL = """
            CREATE TABLE IF NOT EXISTS hourly_forecasts (
                        dateTime INTEGER NOT NULL,
                        locationLat REAL NOT NULL,
                        locationLon REAL NOT NULL,
                        temperature REAL NOT NULL,
                        condition TEXT NOT NULL,
                        source TEXT NOT NULL,
                        timestampToGroupPredictions INTEGER NOT NULL,
                        precipProbability INTEGER,
                        cloudCover INTEGER,
                        cloudCoverLow INTEGER,
                        cloudCoverMid INTEGER,
                        cloudCoverHigh INTEGER,
                        precipAmountMm REAL,
                        fetchedAt INTEGER NOT NULL,
                        PRIMARY KEY (dateTime, source, locationLat, locationLon, timestampToGroupPredictions)
            )
        """.trimIndent()

        private const val HOURLY_FORECASTS_INDEX =
            "CREATE INDEX IF NOT EXISTS idx_hourly_site ON hourly_forecasts(locationLat, locationLon, source, dateTime, fetchedAt)"

        /**
         * Requests per local day, source and endpoint ([com.weatherwidget.data.remote.ApiUsageClassifier]).
         * Android's Room `ApiUsageEntity` declares the same columns; its MIGRATION_74_75 rebuilds the
         * old (date, apiSource) table into this one. Backticks and defaults match what Room expects.
         */
        const val API_USAGE_STATS_DDL =
            "CREATE TABLE IF NOT EXISTS `api_usage_stats` (`date` INTEGER NOT NULL, `apiSource` TEXT NOT NULL, " +
                "`endpoint` TEXT NOT NULL DEFAULT '', `callCount` INTEGER NOT NULL, " +
                "`errorCount` INTEGER NOT NULL DEFAULT 0, `quotaRefusedCount` INTEGER NOT NULL DEFAULT 0, " +
                "PRIMARY KEY(`date`, `apiSource`, `endpoint`))"

        /**
         * `daily_history` columns added after [DAILY_HISTORY_NULLABLE_COMPUTED_DDL] (which the v19
         * rebuild and Room MIGRATION_64_65 replay, so it must not grow). Nullable INTEGER epoch ms;
         * shared by desktop v25 and Room MIGRATION_71_72.
         */
        val DAILY_HISTORY_EXTREME_TIME_COLUMNS = listOf("computedHighAt", "computedLowAt")

        /**
         * The frozen "yesterday's forecast" for a day (PriorDayForecast), nullable REAL °F. Shared by
         * desktop v26 and Room MIGRATION_72_73.
         */
        val DAILY_HISTORY_PRIOR_FORECAST_COLUMNS = listOf("priorForecastHighTemp", "priorForecastLowTemp")

        /**
         * `forecasts` columns holding the same-day high/low a source sent **after** its
         * [com.weatherwidget.shared.util.SameDayExtremeCutoff] cutoff: kept, never read as a forecast
         * (`highTemp`/`lowTemp` still hold the last pre-cutoff value or null). Nullable REAL °F.
         * `hindcastLowTemp` is no longer written (today's low is never frozen since 2026-11-06).
         * Shared by desktop v27 and Room MIGRATION_73_74.
         */
        val FORECAST_HINDCAST_COLUMNS = listOf("hindcastHighTemp", "hindcastLowTemp")

        /**
         * `forecasts` columns holding what the daily view reads from hourly rows — noon cloud % and the
         * 8am–8pm / 8pm–8am rain maxima ([com.weatherwidget.shared.util.DailyHourlySummaries]) — so
         * hourly is stored to 72 h only. Nullable INTEGER 0–100. Shared by desktop v31 and Room
         * MIGRATION_77_78.
         */
        val FORECAST_HOURLY_SUMMARY_COLUMNS = listOf("noonCloudPercent", "hourlyDayPrecipMax", "hourlyNightPrecipMax")
        const val FORECAST_DAY_PRECIP_PEAK_COLUMN = "hourlyDayPrecipPeakAt"

        /**
         * Each daily window's chance of rain in at least one hour (`CombinedRainChance`): nullable
         * INTEGER on `forecasts`. Shared by desktop v43 and Room MIGRATION_90_91.
         * plans/261117-google-combined-daily-rain-chance.md
         */
        val FORECAST_PRECIP_COMBINED_COLUMNS = listOf("hourlyDayPrecipCombined", "hourlyNightPrecipCombined")

        /**
         * The morning's forecast fog on the daily row (`ForecastMorningFog`) and the provider's
         * observed fog on `daily_history` (`ObservedMorningFog`): level code, burn-off °F, lowest
         * visibility (statute miles). Shared by desktop v38 and Room MIGRATION_85_86.
         */
        /** Provider visibility per hour (statute miles). Desktop v39, Room MIGRATION_86_87. */
        const val HOURLY_VISIBILITY_COLUMN = "visibilityMi"
        const val HOURLY_ISSUED_AT_COLUMN = "issuedAt"
        const val HOURLY_CONFIRMED_AT_COLUMN = "confirmedAt"
        /** Forecast and observed dew point (°F). Desktop v48, Room MIGRATION_95_96. */
        const val HOURLY_DEW_POINT_COLUMN = "dewPointF"
        const val OBSERVATION_DEW_POINT_COLUMN = "dewPointF"

        /**
         * NWS native daily `MaxT` preserved alongside the hourly-max `highTemp` / `forecastHighTemp`
         * / `priorForecastHighTemp` for multi-season accuracy tracking. Nullable REAL °F. Shared by
         * desktop v46 and Room MIGRATION_93_94.
         * plans/261210-nws-daily-high-from-hourly-and-archive-native-max.md
         */
        const val FORECAST_NATIVE_DAILY_HIGH_COLUMN = "nativeDailyHighTemp"
        const val DAILY_HISTORY_NATIVE_DAILY_HIGH_COLUMN = "nativeDailyHighTemp"
        const val DAILY_HISTORY_PRIOR_NATIVE_DAILY_HIGH_COLUMN = "priorNativeDailyHighTemp"

        val FORECAST_FOG_COLUMNS = listOf("fogLevel" to "INTEGER", "fogTopTemp" to "REAL", "fogVisibilityMi" to "REAL")
        val DAILY_HISTORY_FOG_COLUMNS = listOf(
            "observedFogLevel" to "INTEGER",
            "observedFogTopTemp" to "REAL",
            "observedFogVisibilityMi" to "REAL",
        )

        /**
         * Fog whose every hour or report came before sunrise (`MorningFog.predawn`, drawn petite):
         * nullable INTEGER 0/1 on `forecasts` and `daily_history`. Shared by desktop v40 and Room
         * MIGRATION_87_88. plans/261112-observed-no-fog-vetoes-forecast.md
         */
        const val FORECAST_FOG_PREDAWN_COLUMN = "fogPredawn"
        const val DAILY_HISTORY_FOG_PREDAWN_COLUMN = "observedFogPredawn"

        /**
         * Epoch ms of the first clear hour/report after the morning's fog (`MorningFog.clearedAtMs`):
         * nullable INTEGER on `forecasts` and `daily_history`. Shared by desktop v47 and Room
         * MIGRATION_94_95. plans/261215-dense-fog-lift-and-hourly-fog-band.md
         */
        const val FORECAST_FOG_CLEARED_AT_COLUMN = "fogClearedAt"
        const val DAILY_HISTORY_FOG_CLEARED_AT_COLUMN = "observedFogClearedAt"

        /**
         * The hour (epoch ms) the frozen daytime chance peaked, paired with
         * `daily_history.forecastDayPrecipChance` so past days keep their peak-hour label. Shared by
         * desktop v41 and Room MIGRATION_88_89. plans/261113-today-rain-peak-never-hidden.md
         */
        const val DAILY_HISTORY_DAY_PRECIP_PEAK_COLUMN = "forecastDayPrecipPeakAt"

        /**
         * One-time repair matching `GoogleWeatherApi.lowsFiledUnderTheirMorning`: Google's daily low
         * was filed under the day its 07:00→07:00 interval starts, one night late. Within each fetch
         * batch at each site, row D takes row D−1's original low (and hindcast low); a row with no
         * D−1 in its batch — the batch's first day — gets null, as a fetch now writes it. Reads the
         * originals from a copy so no row sees an already-shifted neighbour. Shared by desktop v32
         * and Room MIGRATION_78_79. plans/261010-google-daily-low-filed-under-the-morning-it-ends.md
         */
        fun googleLowShiftSql(batchCol: String = "batchFetchedAt") = listOf(
            "DROP TABLE IF EXISTS google_low_shift_src",
            "CREATE TEMP TABLE google_low_shift_src AS SELECT targetDate, locationLat, locationLon, " +
                "$batchCol, fetchedAt, lowTemp, hindcastLowTemp FROM forecasts WHERE source = 'GOOGLE_WEATHER'",
            "UPDATE forecasts SET " +
                "lowTemp = (SELECT p.lowTemp FROM google_low_shift_src p WHERE p.locationLat = forecasts.locationLat " +
                "AND p.locationLon = forecasts.locationLon AND p.$batchCol = forecasts.$batchCol " +
                "AND p.targetDate = forecasts.targetDate - 86400000 ORDER BY p.fetchedAt DESC LIMIT 1), " +
                "hindcastLowTemp = (SELECT p.hindcastLowTemp FROM google_low_shift_src p WHERE p.locationLat = forecasts.locationLat " +
                "AND p.locationLon = forecasts.locationLon AND p.$batchCol = forecasts.$batchCol " +
                "AND p.targetDate = forecasts.targetDate - 86400000 ORDER BY p.fetchedAt DESC LIMIT 1) " +
                "WHERE source = 'GOOGLE_WEATHER'",
            "DROP TABLE google_low_shift_src",
        )

        val GOOGLE_LOW_SHIFT_SQL = googleLowShiftSql("batchFetchedAt")

        /**
         * Column list shared by the desktop `daily_history` CREATE TABLE and the v19 rebuild (and by
         * the Android Room MIGRATION_64_65 rebuild) so the two schemas can never drift apart.
         */
        const val DAILY_HISTORY_NULLABLE_COMPUTED_DDL = """
            CREATE TABLE IF NOT EXISTS daily_history (
                date INTEGER NOT NULL,
                source TEXT NOT NULL,
                locationLat REAL NOT NULL,
                locationLon REAL NOT NULL,
                computedHighTemp REAL,
                computedLowTemp REAL,
                condition TEXT NOT NULL,
                updatedAt INTEGER NOT NULL,
                precipAmountMm REAL,
                precipDayMm REAL,
                precipNightMm REAL,
                forecastDayPrecipChance INTEGER,
                forecastNightPrecipChance INTEGER,
                forecastHighTemp REAL,
                forecastLowTemp REAL,
                forecastPrecipAmountMm REAL,
                noonCloudPercent INTEGER,
                apiHighTemp REAL,
                apiLowTemp REAL,
                apiStationId TEXT,
                apiStationDistanceKm REAL,
                actualsSource TEXT,
                lastWriter TEXT,
                PRIMARY KEY (date, source, locationLat, locationLon)
            )
        """
    }

    /** Rebuild `daily_history` dropping the NOT NULL constraint on computedHighTemp/LowTemp. */
    private fun rebuildDailyHistoryNullableComputed(stmt: java.sql.Statement) {
        stmt.execute("ALTER TABLE daily_history RENAME TO daily_history_old")
        stmt.execute(Companion.DAILY_HISTORY_NULLABLE_COMPUTED_DDL.trimIndent())
        stmt.execute("INSERT INTO daily_history SELECT * FROM daily_history_old")
        stmt.execute("DROP TABLE daily_history_old")
        stmt.execute("DROP INDEX IF EXISTS idx_daily_history_lookup")
        stmt.execute("CREATE INDEX idx_daily_history_lookup ON daily_history(date, locationLat, locationLon)")
    }
}
