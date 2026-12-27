package com.weatherwidget.data.local

import android.content.Context
import android.util.Log
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.RoomDatabase.JournalMode
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.weatherwidget.shared.observations.MetarPlausibility

@Database(
    entities = [ForecastEntity::class, HourlyForecastEntity::class, AppLogEntity::class, ClimateNormalEntity::class, ObservationEntity::class, ApiUsageEntity::class, DailyHistoryEntity::class, SourceViewDayEntity::class, SourceViewTrackingEntity::class, SourceLastViewEntity::class, HourlyActualEntity::class, RadarFrameEntity::class],
    version = 96,
    exportSchema = true,
)
@TypeConverters(CloudVerticalKindConverters::class, StationTypeConverters::class)
abstract class WeatherDatabase : RoomDatabase() {
    abstract fun forecastDao(): ForecastDao

    abstract fun hourlyForecastDao(): HourlyForecastDao

    abstract fun hourlyForecastHistoryDao(): HourlyForecastHistoryDao

    abstract fun appLogDao(): AppLogDao

    abstract fun climateNormalDao(): ClimateNormalDao

    abstract fun hourlyActualDao(): HourlyActualDao

    abstract fun radarFrameDao(): RadarFrameDao

    abstract fun observationDao(): ObservationDao

    abstract fun apiUsageDao(): ApiUsageDao

    abstract fun dailyHistoryDao(): DailyHistoryDao

    abstract fun sourceViewDao(): SourceViewDao

    companion object {
        @Volatile
        private var INSTANCE: WeatherDatabase? = null
        @Volatile
        private var databaseNameOverride: String? = null
        @Volatile
        private var isTesting = false

        private const val DEFAULT_DATABASE_NAME = "weather_database"
        private const val DEFAULT_TEST_DATABASE_NAME = "weather_database_test_default"

        /**
         * Adds the `hourly_forecast_history` table (hourly forecast-history snapshots) without
         * dropping existing data. The CREATE statements must match Room's generated schema for v45
         * (see app/schemas/.../45.json) exactly, or Room's post-migration validation will throw.
         */
        val MIGRATION_44_45 = object : Migration(44, 45) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `hourly_forecast_history` (" +
                        "`dateTime` INTEGER NOT NULL, " +
                        "`locationLat` REAL NOT NULL, " +
                        "`locationLon` REAL NOT NULL, " +
                        "`temperature` REAL NOT NULL, " +
                        "`condition` TEXT NOT NULL, " +
                        "`source` TEXT NOT NULL, " +
                        "`snapshotBucket` INTEGER NOT NULL, " +
                        "`precipProbability` INTEGER, " +
                        "`cloudCover` INTEGER, " +
                        "`precipAmountMm` REAL, " +
                        "`fetchedAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`dateTime`, `source`, `locationLat`, `locationLon`, `snapshotBucket`))",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS " +
                        "`index_hourly_forecast_history_locationLat_locationLon_source_snapshotBucket` " +
                        "ON `hourly_forecast_history` (`locationLat`, `locationLon`, `source`, `snapshotBucket`)",
                )
                db.execSQL("ALTER TABLE `observations` ADD COLUMN `precipAmountMm` REAL")
                db.execSQL("ALTER TABLE `daily_extremes` ADD COLUMN `precipAmountMm` REAL")
            }
        }

        /**
         * Adds precipitation columns to observations and daily_extremes tables (renamed to
         * daily_history in MIGRATION_50_51 — this migration predates the rename and must keep
         * operating on the table's actual name at the time, `daily_extremes`).
         * Handles databases created at v45 with or without precipAmountMm (the column was
         * added mid-v45 lifecycle). Uses conditional ALTER to be idempotent.
         */
        val MIGRATION_45_46 = object : Migration(45, 46) {
            override fun migrate(db: SupportSQLiteDatabase) {
                addColumnIfMissing(db, "observations", "precipAmountMm", "REAL")
                addColumnIfMissing(db, "daily_extremes", "precipAmountMm", "REAL")
                addColumnIfMissing(db, "daily_extremes", "precipDayMm", "REAL")
                addColumnIfMissing(db, "daily_extremes", "precipNightMm", "REAL")
            }
        }

        // climate_normals high/low temps changed from Int to Float (one-tenth precision).
        // SQLite can't ALTER a column's affinity, and the cached values are disposable
        // (and were wrong — sourced from a single climate-model year), so recreate the
        // table with REAL columns. This also wipes the stale normals so they refetch.
        val MIGRATION_46_47 = object : Migration(46, 47) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("DROP TABLE IF EXISTS `climate_normals`")
                db.execSQL(
                    "CREATE TABLE `climate_normals` (`monthDay` TEXT NOT NULL, " +
                        "`locationKey` TEXT NOT NULL, `highTemp` REAL NOT NULL, " +
                        "`lowTemp` REAL NOT NULL, `fetchedAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`monthDay`, `locationKey`))",
                )
            }
        }

        // Data-only cleanup (table structure is unchanged from v47). Float lat/lon in the PK let
        // GPS/geocoding jitter accumulate one row per precision for the same hour; this collapses
        // those fragments — keeping the freshest per quantized key — and rounds the surviving rows
        // onto the same grid LocationMatch.quantize writes to going forward, so REPLACE overwrites
        // cleanly. No schema change, so 48.json is structurally identical to 47.json.
        val MIGRATION_47_48 = object : Migration(47, 48) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // hourly_forecasts: dedupe per (dateTime, source, rounded lat/lon), keep freshest.
                db.execSQL(
                    "DELETE FROM `hourly_forecasts` WHERE rowid NOT IN (" +
                        "SELECT rowid FROM `hourly_forecasts` h WHERE fetchedAt = (" +
                        "SELECT MAX(fetchedAt) FROM `hourly_forecasts` h2 WHERE " +
                        "h2.dateTime = h.dateTime AND h2.source = h.source AND " +
                        "ROUND(h2.locationLat, 3) = ROUND(h.locationLat, 3) AND " +
                        "ROUND(h2.locationLon, 3) = ROUND(h.locationLon, 3)) " +
                        "GROUP BY h.dateTime, h.source, ROUND(h.locationLat, 3), ROUND(h.locationLon, 3))",
                )
                db.execSQL("UPDATE `hourly_forecasts` SET `locationLat` = ROUND(`locationLat`, 3), `locationLon` = ROUND(`locationLon`, 3)")

                // hourly_forecast_history: same, but keyed also by snapshotBucket (each bucket is a
                // distinct as-predicted generation we want to preserve).
                db.execSQL(
                    "DELETE FROM `hourly_forecast_history` WHERE rowid NOT IN (" +
                        "SELECT rowid FROM `hourly_forecast_history` h WHERE fetchedAt = (" +
                        "SELECT MAX(fetchedAt) FROM `hourly_forecast_history` h2 WHERE " +
                        "h2.dateTime = h.dateTime AND h2.source = h.source AND h2.snapshotBucket = h.snapshotBucket AND " +
                        "ROUND(h2.locationLat, 3) = ROUND(h.locationLat, 3) AND " +
                        "ROUND(h2.locationLon, 3) = ROUND(h.locationLon, 3)) " +
                        "GROUP BY h.dateTime, h.source, h.snapshotBucket, ROUND(h.locationLat, 3), ROUND(h.locationLon, 3))",
                )
                db.execSQL("UPDATE `hourly_forecast_history` SET `locationLat` = ROUND(`locationLat`, 3), `locationLon` = ROUND(`locationLon`, 3)")
            }
        }

        val MIGRATION_48_49 = object : Migration(48, 49) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `observations` ADD COLUMN `isWebFallback` INTEGER NOT NULL DEFAULT 0")
            }
        }

        // Data-only cleanup: rounds `forecasts` lat/lon onto the LocationMatch.quantize grid, the
        // same treatment MIGRATION_47_48 gave the hourly tables. A fetch-coordinate jitter hop
        // (~1.5 m) strands the old exact-key site with its last batch, which the daily view can
        // then show days-stale. Unlike the hourly collapse we must NOT keep only the freshest row
        // per key — `forecasts` intentionally holds one row per batch for accuracy/evolution
        // history — so only rows colliding on the full rounded PK are deduped (fetchedAt is
        // ms-precision, so genuine collisions are vanishingly rare). No schema change.
        val MIGRATION_49_50 = object : Migration(49, 50) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "DELETE FROM `forecasts` WHERE rowid NOT IN (" +
                        "SELECT MAX(rowid) FROM `forecasts` GROUP BY targetDate, forecastDate, source, fetchedAt, " +
                        "ROUND(locationLat, 3), ROUND(locationLon, 3))",
                )
                db.execSQL("UPDATE `forecasts` SET `locationLat` = ROUND(`locationLat`, 3), `locationLon` = ROUND(`locationLon`, 3)")
            }
        }

        // Renames daily_extremes -> daily_history (the table now also holds displayed forecast
        // rain-chance snapshots, not just temperature extremes) and adds the two chance columns.
        // SQLite's ALTER TABLE RENAME does not rename dependent indices, so the old
        // index_daily_extremes_* index must be dropped and recreated under Room's expected name
        // for the new table name or schema validation will fail post-migration.
        val MIGRATION_50_51 = object : Migration(50, 51) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `daily_extremes` RENAME TO `daily_history`")
                db.execSQL("DROP INDEX IF EXISTS `index_daily_extremes_date_locationLat_locationLon`")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_daily_history_date_locationLat_locationLon` " +
                        "ON `daily_history` (`date`, `locationLat`, `locationLon`)",
                )
                db.execSQL("ALTER TABLE `daily_history` ADD COLUMN `forecastDayPrecipChance` INTEGER")
                db.execSQL("ALTER TABLE `daily_history` ADD COLUMN `forecastNightPrecipChance` INTEGER")
            }
        }

        // Frozen forecast-overlay + noon-cloud columns (see DailyHistoryFreeze): the daily bar
        // view's remaining external display inputs, archived per day so past days render from
        // daily_history alone once the forecasts / hourly tables age out.
        val MIGRATION_51_52 = object : Migration(51, 52) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `daily_history` ADD COLUMN `forecastHighTemp` REAL")
                db.execSQL("ALTER TABLE `daily_history` ADD COLUMN `forecastLowTemp` REAL")
                db.execSQL("ALTER TABLE `daily_history` ADD COLUMN `forecastPrecipAmountMm` REAL")
                db.execSQL("ALTER TABLE `daily_history` ADD COLUMN `noonCloudPercent` INTEGER")
            }
        }

        /**
         * Recreates the table: `RENAME COLUMN` needs SQLite 3.25 and API 28 has 3.22.
         * plans/261101-migrations-sqlite-compat-below-api-34.md
         */
        val MIGRATION_52_53 = object : Migration(52, 53) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE `hourly_forecast_history_new` (
                        `dateTime` INTEGER NOT NULL,
                        `locationLat` REAL NOT NULL,
                        `locationLon` REAL NOT NULL,
                        `temperature` REAL NOT NULL,
                        `condition` TEXT NOT NULL,
                        `source` TEXT NOT NULL,
                        `timestampToGroupPredictions` INTEGER NOT NULL,
                        `precipProbability` INTEGER,
                        `cloudCover` INTEGER,
                        `precipAmountMm` REAL,
                        `fetchedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`dateTime`, `source`, `locationLat`, `locationLon`, `timestampToGroupPredictions`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    INSERT INTO `hourly_forecast_history_new` (
                        `dateTime`, `locationLat`, `locationLon`, `temperature`, `condition`, `source`,
                        `timestampToGroupPredictions`, `precipProbability`, `cloudCover`, `precipAmountMm`, `fetchedAt`
                    )
                    SELECT
                        `dateTime`, `locationLat`, `locationLon`, `temperature`, `condition`, `source`,
                        `snapshotBucket`, `precipProbability`, `cloudCover`, `precipAmountMm`, `fetchedAt`
                    FROM `hourly_forecast_history`
                    """.trimIndent(),
                )
                db.execSQL("DROP TABLE `hourly_forecast_history`")
                db.execSQL("ALTER TABLE `hourly_forecast_history_new` RENAME TO `hourly_forecast_history`")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_hourly_forecast_history_locationLat_locationLon_source_timestampToGroupPredictions` " +
                        "ON `hourly_forecast_history` (`locationLat`, `locationLon`, `source`, `timestampToGroupPredictions`)",
                )
            }
        }

        /**
         * Recreates the table: `RENAME COLUMN` needs SQLite 3.25 and API 28 has 3.22.
         * plans/261101-migrations-sqlite-compat-below-api-34.md
         */
        val MIGRATION_53_54 = object : Migration(53, 54) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE `forecasts_new` (
                        `targetDate` INTEGER NOT NULL,
                        `dateOfPrediction` INTEGER NOT NULL,
                        `locationLat` REAL NOT NULL,
                        `locationLon` REAL NOT NULL,
                        `locationName` TEXT NOT NULL,
                        `highTemp` REAL,
                        `lowTemp` REAL,
                        `condition` TEXT NOT NULL,
                        `nativeDailyIconToken` TEXT,
                        `isClimateNormal` INTEGER NOT NULL,
                        `source` TEXT NOT NULL,
                        `precipProbability` INTEGER,
                        `daytimePrecipProbability` INTEGER,
                        `nighttimePrecipProbability` INTEGER,
                        `periodStartTime` INTEGER,
                        `periodEndTime` INTEGER,
                        `precipAmountMm` REAL,
                        `batchFetchedAt` INTEGER NOT NULL,
                        `fetchedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`targetDate`, `dateOfPrediction`, `locationLat`, `locationLon`, `source`, `fetchedAt`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    INSERT INTO `forecasts_new` (
                        `targetDate`, `dateOfPrediction`, `locationLat`, `locationLon`, `locationName`, `highTemp`, `lowTemp`,
                        `condition`, `nativeDailyIconToken`, `isClimateNormal`, `source`, `precipProbability`,
                        `daytimePrecipProbability`, `nighttimePrecipProbability`, `periodStartTime`, `periodEndTime`,
                        `precipAmountMm`, `batchFetchedAt`, `fetchedAt`
                    )
                    SELECT
                        `targetDate`, `forecastDate`, `locationLat`, `locationLon`, `locationName`, `highTemp`, `lowTemp`,
                        `condition`, `nativeDailyIconToken`, `isClimateNormal`, `source`, `precipProbability`,
                        `daytimePrecipProbability`, `nighttimePrecipProbability`, `periodStartTime`, `periodEndTime`,
                        `precipAmountMm`, `batchFetchedAt`, `fetchedAt`
                    FROM `forecasts`
                    """.trimIndent(),
                )
                db.execSQL("DROP TABLE `forecasts`")
                db.execSQL("ALTER TABLE `forecasts_new` RENAME TO `forecasts`")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_forecasts_locationLat_locationLon` ON `forecasts` (`locationLat`, `locationLon`)")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_forecasts_targetDate_source_locationLat_locationLon_batchFetchedAt` " +
                        "ON `forecasts` (`targetDate`, `source`, `locationLat`, `locationLon`, `batchFetchedAt`)",
                )
            }
        }

        /**
         * Recreates the table: `DROP COLUMN` needs SQLite 3.35, which Android only has from API 34.
         * plans/261101-migrations-sqlite-compat-below-api-34.md
         */
        val MIGRATION_54_55 = object : Migration(54, 55) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE `forecasts_new` (
                        `targetDate` INTEGER NOT NULL,
                        `dateOfPrediction` INTEGER NOT NULL,
                        `locationLat` REAL NOT NULL,
                        `locationLon` REAL NOT NULL,
                        `highTemp` REAL,
                        `lowTemp` REAL,
                        `condition` TEXT NOT NULL,
                        `nativeDailyIconToken` TEXT,
                        `isClimateNormal` INTEGER NOT NULL,
                        `source` TEXT NOT NULL,
                        `precipProbability` INTEGER,
                        `daytimePrecipProbability` INTEGER,
                        `nighttimePrecipProbability` INTEGER,
                        `periodStartTime` INTEGER,
                        `periodEndTime` INTEGER,
                        `precipAmountMm` REAL,
                        `batchFetchedAt` INTEGER NOT NULL,
                        `fetchedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`targetDate`, `dateOfPrediction`, `locationLat`, `locationLon`, `source`, `fetchedAt`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    INSERT INTO `forecasts_new` (
                        `targetDate`, `dateOfPrediction`, `locationLat`, `locationLon`, `highTemp`, `lowTemp`,
                        `condition`, `nativeDailyIconToken`, `isClimateNormal`, `source`, `precipProbability`,
                        `daytimePrecipProbability`, `nighttimePrecipProbability`, `periodStartTime`, `periodEndTime`,
                        `precipAmountMm`, `batchFetchedAt`, `fetchedAt`
                    )
                    SELECT
                        `targetDate`, `dateOfPrediction`, `locationLat`, `locationLon`, `highTemp`, `lowTemp`,
                        `condition`, `nativeDailyIconToken`, `isClimateNormal`, `source`, `precipProbability`,
                        `daytimePrecipProbability`, `nighttimePrecipProbability`, `periodStartTime`, `periodEndTime`,
                        `precipAmountMm`, `batchFetchedAt`, `fetchedAt`
                    FROM `forecasts`
                    """.trimIndent(),
                )
                db.execSQL("DROP TABLE `forecasts`")
                db.execSQL("ALTER TABLE `forecasts_new` RENAME TO `forecasts`")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_forecasts_locationLat_locationLon` ON `forecasts` (`locationLat`, `locationLon`)")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_forecasts_targetDate_source_locationLat_locationLon_batchFetchedAt` " +
                        "ON `forecasts` (`targetDate`, `source`, `locationLat`, `locationLon`, `batchFetchedAt`)",
                )
            }
        }

        /**
         * Marks readings rejected by upstream quality control (Synoptic qc_flags) so the stations
         * UI can show them without letting them into temperature blends.
         */
        val MIGRATION_55_56 = object : Migration(55, 56) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `observations` ADD COLUMN `qcFailed` INTEGER NOT NULL DEFAULT 0")
            }
        }

        /**
         * Makes the observation fetch site part of row identity. A station can serve multiple widget
         * locations at the same timestamp; the old (stationId, timestamp) key let the last location
         * silently replace the earlier site's coordinates, distance, and fetched-at state.
         */
        val MIGRATION_56_57 = object : Migration(56, 57) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `observations_new` (
                        `stationId` TEXT NOT NULL,
                        `stationName` TEXT NOT NULL,
                        `timestamp` INTEGER NOT NULL,
                        `temperature` REAL NOT NULL,
                        `condition` TEXT NOT NULL,
                        `locationLat` REAL NOT NULL,
                        `locationLon` REAL NOT NULL,
                        `distanceKm` REAL NOT NULL,
                        `stationType` TEXT NOT NULL,
                        `fetchedAt` INTEGER NOT NULL,
                        `maxTempLast24h` REAL,
                        `minTempLast24h` REAL,
                        `api` TEXT NOT NULL,
                        `precipAmountMm` REAL,
                        `isWebFallback` INTEGER NOT NULL,
                        `qcFailed` INTEGER NOT NULL,
                        PRIMARY KEY(`stationId`, `timestamp`, `locationLat`, `locationLon`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    INSERT INTO `observations_new` (
                        `stationId`, `stationName`, `timestamp`, `temperature`, `condition`,
                        `locationLat`, `locationLon`, `distanceKm`, `stationType`, `fetchedAt`,
                        `maxTempLast24h`, `minTempLast24h`, `api`, `precipAmountMm`,
                        `isWebFallback`, `qcFailed`
                    )
                    SELECT
                        `stationId`, `stationName`, `timestamp`, `temperature`, `condition`,
                        `locationLat`, `locationLon`, `distanceKm`, `stationType`, `fetchedAt`,
                        `maxTempLast24h`, `minTempLast24h`, `api`, `precipAmountMm`,
                        `isWebFallback`, `qcFailed`
                    FROM `observations`
                    """.trimIndent(),
                )
                db.execSQL("DROP TABLE `observations`")
                db.execSQL("ALTER TABLE `observations_new` RENAME TO `observations`")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_observations_locationLat_locationLon` " +
                        "ON `observations` (`locationLat`, `locationLon`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_observations_timestamp_locationLat_locationLon` " +
                        "ON `observations` (`timestamp`, `locationLat`, `locationLon`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_observations_api` ON `observations` (`api`)",
                )
            }
        }

        /**
         * Renames highTemp/lowTemp → computedHighTemp/computedLowTemp to clarify these are the
         * IDW-blended extremes ("Location actual"), and adds apiHighTemp/apiLowTemp for
         * provider-reported observed highs/lows ("API actual"). Uses table recreation since
         * minSdk < 30 does not support ALTER TABLE RENAME COLUMN in SQLite.
         */
        val MIGRATION_57_58 = object : Migration(57, 58) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `daily_history_new` (
                        `date` INTEGER NOT NULL,
                        `source` TEXT NOT NULL,
                        `locationLat` REAL NOT NULL,
                        `locationLon` REAL NOT NULL,
                        `computedHighTemp` REAL NOT NULL,
                        `computedLowTemp` REAL NOT NULL,
                        `condition` TEXT NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        `precipAmountMm` REAL,
                        `precipDayMm` REAL,
                        `precipNightMm` REAL,
                        `forecastDayPrecipChance` INTEGER,
                        `forecastNightPrecipChance` INTEGER,
                        `forecastHighTemp` REAL,
                        `forecastLowTemp` REAL,
                        `forecastPrecipAmountMm` REAL,
                        `noonCloudPercent` INTEGER,
                        `apiHighTemp` REAL,
                        `apiLowTemp` REAL,
                        PRIMARY KEY(`date`, `source`, `locationLat`, `locationLon`)
                    )
                    """.trimIndent(),
                )
                val existingColumns = mutableListOf<String>()
                db.query("PRAGMA table_info(daily_history)").use { cursor ->
                    while (cursor.moveToNext()) {
                        existingColumns.add(cursor.getString(cursor.getColumnIndexOrThrow("name")))
                    }
                }
                val hasHighTemp = existingColumns.contains("highTemp")
                val hasLowTemp = existingColumns.contains("lowTemp")
                // Columns already renamed (future proofing — Room re-runs migration on same version
                // after a destructive fallback); columns absent (fresh install at v57).
                val highCol = if (hasHighTemp) "highTemp" else if (existingColumns.contains("computedHighTemp")) "computedHighTemp" else null
                val lowCol = if (hasLowTemp) "lowTemp" else if (existingColumns.contains("computedLowTemp")) "computedLowTemp" else null
                if (highCol != null && lowCol != null) {
                    db.execSQL(
                        """
                        INSERT INTO `daily_history_new` (
                            `date`, `source`, `locationLat`, `locationLon`,
                            `computedHighTemp`, `computedLowTemp`, `condition`, `updatedAt`,
                            `precipAmountMm`, `precipDayMm`, `precipNightMm`,
                            `forecastDayPrecipChance`, `forecastNightPrecipChance`,
                            `forecastHighTemp`, `forecastLowTemp`,
                            `forecastPrecipAmountMm`, `noonCloudPercent`
                        )
                        SELECT
                            `date`, `source`, `locationLat`, `locationLon`,
                            `$highCol`, `$lowCol`, `condition`, `updatedAt`,
                            `precipAmountMm`, `precipDayMm`, `precipNightMm`,
                            `forecastDayPrecipChance`, `forecastNightPrecipChance`,
                            `forecastHighTemp`, `forecastLowTemp`,
                            `forecastPrecipAmountMm`, `noonCloudPercent`
                        FROM `daily_history`
                        """.trimIndent(),
                    )
                }
                db.execSQL("DROP TABLE `daily_history`")
                db.execSQL("ALTER TABLE `daily_history_new` RENAME TO `daily_history`")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_daily_history_date_locationLat_locationLon` " +
                        "ON `daily_history` (`date`, `locationLat`, `locationLon`)",
                )
            }
        }

        /**
         * Adds `apiStationId`/`apiStationDistanceKm`, and **clears every stored NWS "API actual"**.
         *
         * Exactly two writers ever populated `apiHighTemp`/`apiLowTemp` for NWS, and both were
         * removed on 2026-08-08:
         *
         *  1. `persistNwsGridpointActuals` filed the leftover past-date windows of the NWS
         *     gridpoint *forecast* grid, so a past day's "actual" was that day's forecast
         *     (measured: 2026-08-05 stored 82.0 against a real 75.0), and
         *  2. `backfillNwsApiActualsFromArchive` filled the gaps with Open-Meteo's ERA5 archive —
         *     another provider's data presented as NWS's own.
         *
         * So there is no such thing as a legitimate pre-v59 NWS api actual to preserve, and a
         * value-matching heuristic would only have caught case 1. Clear the lot; the station
         * writer refills whatever the retained observations cover (~10 days). Older dates stay
         * null and drop out of the statistics, which is correct — we have no measurement for them.
         *
         * Deliberately scoped to `source = 'NWS'`: this historical migration predates the later
         * Open-Meteo Forecast API provenance correction and its one-time data cleanup.
         */
        val MIGRATION_58_59 = object : Migration(58, 59) {
            override fun migrate(db: SupportSQLiteDatabase) {
                addColumnIfMissing(db, "daily_history", "apiStationId", "TEXT")
                addColumnIfMissing(db, "daily_history", "apiStationDistanceKm", "REAL")
                db.execSQL(
                    "UPDATE `daily_history` SET `apiHighTemp` = NULL, `apiLowTemp` = NULL " +
                        "WHERE `source` = 'NWS'",
                )
            }
        }

        /**
         * Adds `actualsSource`: which pipeline produced a row's NWS actuals (see
         * `DailyActualsSource`). Existing rows get NULL — they predate the distinction, and a null
         * source simply means "not resolved", which is the correct reading for them.
         *
         * This also replaces the implicit freeze marker. `persistExtremes` previously keyed its
         * "don't rebuild a past day's blend from the stored pool" guard on `apiStationId != null`,
         * conflating provenance with station identity.
         */
        val MIGRATION_59_60 = object : Migration(59, 60) {
            override fun migrate(db: SupportSQLiteDatabase) {
                addColumnIfMissing(db, "daily_history", "actualsSource", "TEXT")
            }
        }

        /**
         * Adds `lastWriter` — which code path last wrote the row (see `DailyHistoryWriter`).
         * Diagnostic only; existing rows get NULL, meaning "written before this was recorded".
         */
        val MIGRATION_60_61 = object : Migration(60, 61) {
            override fun migrate(db: SupportSQLiteDatabase) {
                addColumnIfMissing(db, "daily_history", "lastWriter", "TEXT")
            }
        }

        /**
         * Low-layer cloud cover on the live hourly rows. Added alongside the total column rather
         * than replacing it: the total is what dims the sun and drives the condition icon, while the
         * low layer is what someone outside would call cloudiness — and the two diverge hard under
         * cirrus (measured 2026-08-20: total 83-99% all afternoon, low 6-13%, surface stations
         * clear). The cloud graph draws the low layer on both curves; nothing else changes.
         */
        val MIGRATION_61_62 = object : Migration(61, 62) {
            override fun migrate(db: SupportSQLiteDatabase) {
                addColumnIfMissing(db, "hourly_forecasts", "cloudCoverLow", "INTEGER")
                addColumnIfMissing(db, "hourly_forecast_history", "cloudCoverLow", "INTEGER")
            }
        }

        /**
         * Cloud cover on `observations`, and the retirement of the parallel `OPEN_METEO_RETRO`
         * series that v62 introduced.
         *
         * v62 filed cloud actuals as synthetic rows in `hourly_forecast_history` because
         * `observations` had no cloud column — a second mechanism for a job
         * `HistoricalActualsBackfill` already did for temperature, precip and condition. With the
         * columns present the backfill carries cloud too, so the parallel path goes away and the
         * cloud actual becomes timestamp-keyed like every other actual (which is also what lets it
         * hold sub-hourly readings).
         */
        val MIGRATION_62_63 = object : Migration(62, 63) {
            override fun migrate(db: SupportSQLiteDatabase) {
                addColumnIfMissing(db, "observations", "cloudCover", "INTEGER")
                addColumnIfMissing(db, "observations", "cloudCoverLow", "INTEGER")
                // Superseded by the observations rows. Safe to drop rather than migrate: they are
                // re-derivable from the next Open-Meteo fetch, which carries 31 past days.
                db.execSQL("DELETE FROM hourly_forecast_history WHERE source = 'OPEN_METEO_RETRO'")
            }
        }

        /**
         * `observations.isMetar` — true for an actual METAR, false for the ASOS 5-minute rows
         * `/stations/{id}/observations` interleaves with them.
         *
         * The cloud blend picks each station's contribution by nearest-to-the-hour, and the
         * 5-minute feed publishes EXACTLY on the hour mark while the METAR sits at :53 — so the
         * official 30-minute sky assessment could never be selected at a station publishing both,
         * losing to an instantaneous single-point sample every time.
         *
         * Backfilled as 0, not re-derived: minute-of-hour cannot distinguish the two feeds (KNUQ's
         * METARs land on :15/:35/:55) and the raw payload is long gone. Existing rows therefore
         * keep resolving by nearest-to-the-hour, and the preference takes effect as fresh rows
         * arrive — a graceful fade-in rather than a wrong guess written into history.
         */
        val MIGRATION_63_64 = object : Migration(63, 64) {
            override fun migrate(db: SupportSQLiteDatabase) {
                addColumnIfMissing(db, "observations", "isMetar", "INTEGER NOT NULL DEFAULT 0")
            }
        }

        /**
         * `daily_history.computedHighTemp`/`computedLowTemp` become nullable, making room for
         * forecast-only rows (DailyHistoryWriter.FORECAST_ONLY_ROW): a source with no actuals
         * product (Open-Meteo, Silurian) or a day a real-actuals source never resolved (Tomorrow.io
         * before its tracking started) freezes its final forecast into the existing
         * forecastHighTemp/forecastLowTemp overlay columns, so daily history renders from the row
         * alone — no dependency on the forecasts table's retention. NULL computed* marks the
         * absence of observations and keeps the row out of accuracy baselines. Desktop moves with
         * this (its v19 uses the same DDL constant).
         *
         * Dropping NOT NULL in SQLite is a table rebuild. The DDL constant is shared with the
         * desktop schema so the two cannot drift.
         */
        val MIGRATION_64_65 = object : Migration(64, 65) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Guard: a partially-applied earlier attempt must be re-runnable.
                val computedIsNullable = run {
                    val cursor = db.query("PRAGMA table_info(daily_history)")
                    var nullable = false
                    while (cursor.moveToNext()) {
                        if (cursor.getString(cursor.getColumnIndexOrThrow("name")) == "computedHighTemp" &&
                            cursor.getInt(cursor.getColumnIndexOrThrow("notnull")) == 0
                        ) {
                            nullable = true
                        }
                    }
                    cursor.close()
                    nullable
                }
                if (computedIsNullable) return

                db.execSQL("ALTER TABLE daily_history RENAME TO daily_history_old")
                db.execSQL(
                    com.weatherwidget.data.local.desktop.DesktopWeatherDatabase
                        .DAILY_HISTORY_NULLABLE_COMPUTED_DDL.trimIndent(),
                )
                db.execSQL("INSERT INTO daily_history SELECT * FROM daily_history_old")
                db.execSQL("DROP TABLE daily_history_old")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_daily_history_date_locationLat_locationLon` " +
                        "ON `daily_history` (`date`, `locationLat`, `locationLon`)",
                )
            }
        }

        /**
         * Adds `observations.rawMetar` storing the original raw METAR message string for
         * diagnostics, inspection, and future re-parsing. Moves with Desktop SQLite v20.
         */
        /**
         * Adds `api` to the `observations` primary key.
         *
         * Two sources can observe the same physical station at the same instant, and those are two
         * rows, not one. Before this, REPLACE let a METAR row overwrite the NWS row for the same
         * station and timestamp and flip its `api`, removing that station from the NWS blend —
         * KNUQ, the nearest official station, was reduced to a single surviving NWS row.
         *
         * Rows already overwritten cannot be recovered; they rebuild as each source fetches. The
         * copy below is a plain INSERT SELECT because the surviving rows are, by definition, already
         * unique under the WIDER key.
         */
        val MIGRATION_66_67 = object : Migration(66, 67) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `observations_new` (
                        `stationId` TEXT NOT NULL,
                        `stationName` TEXT NOT NULL,
                        `timestamp` INTEGER NOT NULL,
                        `temperature` REAL NOT NULL,
                        `condition` TEXT NOT NULL,
                        `locationLat` REAL NOT NULL,
                        `locationLon` REAL NOT NULL,
                        `distanceKm` REAL NOT NULL,
                        `stationType` TEXT NOT NULL,
                        `fetchedAt` INTEGER NOT NULL,
                        `maxTempLast24h` REAL,
                        `minTempLast24h` REAL,
                        `api` TEXT NOT NULL,
                        `precipAmountMm` REAL,
                        `isWebFallback` INTEGER NOT NULL,
                        `qcFailed` INTEGER NOT NULL,
                        `cloudCover` INTEGER,
                        `cloudCoverLow` INTEGER,
                        `isMetar` INTEGER NOT NULL,
                        `rawMetar` TEXT,
                        PRIMARY KEY(`stationId`, `timestamp`, `locationLat`, `locationLon`, `api`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    INSERT INTO `observations_new` (
                        `stationId`, `stationName`, `timestamp`, `temperature`, `condition`,
                        `locationLat`, `locationLon`, `distanceKm`, `stationType`, `fetchedAt`,
                        `maxTempLast24h`, `minTempLast24h`, `api`, `precipAmountMm`,
                        `isWebFallback`, `qcFailed`, `cloudCover`, `cloudCoverLow`, `isMetar`,
                        `rawMetar`
                    )
                    SELECT
                        `stationId`, `stationName`, `timestamp`, `temperature`, `condition`,
                        `locationLat`, `locationLon`, `distanceKm`, `stationType`, `fetchedAt`,
                        `maxTempLast24h`, `minTempLast24h`, `api`, `precipAmountMm`,
                        `isWebFallback`, `qcFailed`, `cloudCover`, `cloudCoverLow`, `isMetar`,
                        `rawMetar`
                    FROM `observations`
                    """.trimIndent(),
                )
                db.execSQL("DROP TABLE `observations`")
                db.execSQL("ALTER TABLE `observations_new` RENAME TO `observations`")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_observations_locationLat_locationLon` " +
                        "ON `observations` (`locationLat`, `locationLon`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_observations_timestamp_locationLat_locationLon` " +
                        "ON `observations` (`timestamp`, `locationLat`, `locationLon`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_observations_api` ON `observations` (`api`)",
                )
            }
        }

        val MIGRATION_65_66 = object : Migration(65, 66) {
            override fun migrate(db: SupportSQLiteDatabase) {
                addColumnIfMissing(db, "observations", "rawMetar", "TEXT")
            }
        }

        /**
         * Persists Open-Meteo's middle and high cloud-cover bands alongside the existing total and
         * low columns. They are nullable so every other provider and every legacy row remains an
         * honest "not supplied" rather than a fabricated clear sky.
         */
        val MIGRATION_67_68 = object : Migration(67, 68) {
            override fun migrate(db: SupportSQLiteDatabase) {
                addColumnIfMissing(db, "hourly_forecasts", "cloudCoverMid", "INTEGER")
                addColumnIfMissing(db, "hourly_forecast_history", "cloudCoverMid", "INTEGER")
                addColumnIfMissing(db, "hourly_forecasts", "cloudCoverHigh", "INTEGER")
                addColumnIfMissing(db, "hourly_forecast_history", "cloudCoverHigh", "INTEGER")
            }
        }

        /**
         * Adds graph-friendly vertical cloud fields to actual observations. Heights are whole metres
         * and the representation kind uses the stable shared enum code, never its ordinal.
         */
        val MIGRATION_68_69 = object : Migration(68, 69) {
            override fun migrate(db: SupportSQLiteDatabase) {
                addColumnIfMissing(db, "observations", "cloudCoverMid", "INTEGER")
                addColumnIfMissing(db, "observations", "cloudCoverHigh", "INTEGER")
                addColumnIfMissing(db, "observations", "cloudBaseLowMeters", "INTEGER")
                addColumnIfMissing(db, "observations", "cloudBaseMidMeters", "INTEGER")
                addColumnIfMissing(db, "observations", "cloudBaseHighMeters", "INTEGER")
                addColumnIfMissing(db, "observations", "cloudEnvelopeBaseMeters", "INTEGER")
                addColumnIfMissing(db, "observations", "cloudEnvelopeTopMeters", "INTEGER")
                addColumnIfMissing(db, "observations", "cloudVerticalKind", "INTEGER NOT NULL DEFAULT 0")
            }
        }

        /**
         * Data-only repair; the schema is unchanged. Re-runs [MetarPlausibility] over every stored
         * reading that still carries its raw report, so readings written before the check existed
         * are judged by it too.
         *
         * Without this the fix is future-only, and the reading that motivated it keeps poisoning
         * the display for days: the hourly blend reads a 72-hour window, and the daily low uses a
         * sticky ratchet, so a corrupt 50 F would latch permanently into a day's low the first time
         * that day is recomputed. Flagging costs nothing and is reversible; deleting the rows is
         * not, and the stations UI deliberately still shows QC-failed readings for transparency.
         */
        val MIGRATION_69_70 = object : Migration(69, 70) {
            override fun migrate(db: SupportSQLiteDatabase) {
                data class Key(
                    val stationId: String,
                    val timestamp: Long,
                    val lat: Double,
                    val lon: Double,
                    val api: String,
                )

                val failed = mutableListOf<Key>()
                val cursor = db.query(
                    "SELECT `stationId`, `timestamp`, `locationLat`, `locationLon`, `api`, " +
                        "`temperature`, `rawMetar` FROM `observations` " +
                        "WHERE `qcFailed` = 0 AND `rawMetar` IS NOT NULL AND `rawMetar` != ''",
                )
                cursor.use {
                    while (it.moveToNext()) {
                        val temperature = it.getFloat(5)
                        val rawMetar = it.getString(6)
                        if (!MetarPlausibility.check(temperature, rawMetar).failed) continue
                        failed += Key(
                            stationId = it.getString(0),
                            timestamp = it.getLong(1),
                            lat = it.getDouble(2),
                            lon = it.getDouble(3),
                            api = it.getString(4),
                        )
                    }
                }

                failed.forEach { key ->
                    db.execSQL(
                        "UPDATE `observations` SET `qcFailed` = 1 " +
                            "WHERE `stationId` = ? AND `timestamp` = ? AND `locationLat` = ? " +
                            "AND `locationLon` = ? AND `api` = ?",
                        arrayOf<Any>(key.stationId, key.timestamp, key.lat, key.lon, key.api),
                    )
                }
            }
        }

        /**
         * Data-only repair; the schema is unchanged. Rewrites historical `app_logs` messages that
         * still embed API credentials (Ktor exception text carries the full request URL —
         * `token=…`, `appid=…`, `key=…`). Same scrub desktop runs behind its one-time marker.
         * See performance/261003-synoptic-fetch-cost-and-resilience.md.
         */
        val MIGRATION_70_71 = object : Migration(70, 71) {
            override fun migrate(db: SupportSQLiteDatabase) {
                val rewrites = mutableListOf<Pair<Long, String>>()
                val cursor = db.query(
                    "SELECT `id`, `message` FROM `app_logs` " +
                        "WHERE `message` LIKE '%token=%' OR `message` LIKE '%appid=%' " +
                        "OR `message` LIKE '%api_key=%' OR `message` LIKE '%apikey=%' OR `message` LIKE '%key=%'",
                )
                cursor.use {
                    while (it.moveToNext()) {
                        val id = it.getLong(0)
                        val message = it.getString(1) ?: continue
                        val redacted = com.weatherwidget.data.remote.ApiKeyRedaction.redact(message)
                        if (redacted != message) rewrites.add(id to redacted)
                    }
                }
                rewrites.forEach { (id, redacted) ->
                    db.execSQL(
                        "UPDATE `app_logs` SET `message` = ? WHERE `id` = ?",
                        arrayOf<Any>(redacted, id),
                    )
                }
            }
        }

        /**
         * When the day's blended high/low was reached, so a past day's forecast overlay can be
         * settled to the last forecast fetched before it (ForecastOverlaySettle). Same columns as
         * desktop schema v25. See plans/261004-forecast-overlay-frozen-at-extreme-time.md.
         */
        val MIGRATION_71_72 = object : Migration(71, 72) {
            override fun migrate(db: SupportSQLiteDatabase) {
                com.weatherwidget.data.local.desktop.DesktopWeatherDatabase.DAILY_HISTORY_EXTREME_TIME_COLUMNS
                    .forEach { addColumnIfMissing(db, "daily_history", it, "INTEGER") }
            }
        }

        /**
         * The frozen "yesterday's forecast" for each day (PriorDayForecast), the left bar of a past
         * day's triple bar. Same columns as desktop schema v26. See
         * plans/261005-past-days-triple-bar-prior-forecast-at-cutoffs.md.
         */
        val MIGRATION_72_73 = object : Migration(72, 73) {
            override fun migrate(db: SupportSQLiteDatabase) {
                com.weatherwidget.data.local.desktop.DesktopWeatherDatabase.DAILY_HISTORY_PRIOR_FORECAST_COLUMNS
                    .forEach { addColumnIfMissing(db, "daily_history", it, "REAL") }
            }
        }

        /**
         * The raw same-day high/low a source sent after its cutoff (`forecasts.hindcast*`), kept for
         * the past-day dashed fallback. Same columns as desktop schema v27. See
         * plans/261007-keep-hindcast-extremes-and-dashed-past-forecast-fallback.md.
         */
        val MIGRATION_73_74 = object : Migration(73, 74) {
            override fun migrate(db: SupportSQLiteDatabase) {
                com.weatherwidget.data.local.desktop.DesktopWeatherDatabase.FORECAST_HINDCAST_COLUMNS
                    .forEach { addColumnIfMissing(db, "forecasts", it, "REAL") }
            }
        }

        /**
         * `api_usage_stats` gains `endpoint` (now part of the primary key), `errorCount` and
         * `quotaRefusedCount`. A key change needs a rebuild; old rows keep their totals under
         * endpoint ''. Same table as desktop schema v28.
         */
        val MIGRATION_74_75 = object : Migration(74, 75) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `api_usage_stats` RENAME TO `api_usage_stats_old`")
                db.execSQL(com.weatherwidget.data.local.desktop.DesktopWeatherDatabase.API_USAGE_STATS_DDL)
                db.execSQL(
                    "INSERT INTO `api_usage_stats` (`date`, `apiSource`, `endpoint`, `callCount`) " +
                        "SELECT `date`, `apiSource`, '', `callCount` FROM `api_usage_stats_old`"
                )
                db.execSQL("DROP TABLE `api_usage_stats_old`")
            }
        }

        /**
         * `observations.stationType` TEXT -> INTEGER ([com.weatherwidget.data.model.StationType.dbCode]).
         * SQLite cannot change a column type, so rebuild; the copy (shared with desktop v29) converts
         * by name and drops any `NWS_BLEND` row. See
         * plans/261009-station-type-enum-integer-codes-in-db.md.
         */
        val MIGRATION_75_76 = object : Migration(75, 76) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `observations` RENAME TO `observations_old_v76`")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `observations` (`stationId` TEXT NOT NULL, " +
                        "`stationName` TEXT NOT NULL, `timestamp` INTEGER NOT NULL, `temperature` REAL NOT NULL, " +
                        "`condition` TEXT NOT NULL, `locationLat` REAL NOT NULL, `locationLon` REAL NOT NULL, " +
                        "`distanceKm` REAL NOT NULL, `stationType` INTEGER NOT NULL, `fetchedAt` INTEGER NOT NULL, " +
                        "`maxTempLast24h` REAL, `minTempLast24h` REAL, `api` TEXT NOT NULL, `precipAmountMm` REAL, " +
                        "`isWebFallback` INTEGER NOT NULL, `qcFailed` INTEGER NOT NULL, `cloudCover` INTEGER, " +
                        "`cloudCoverLow` INTEGER, `isMetar` INTEGER NOT NULL, `rawMetar` TEXT, " +
                        "`cloudCoverMid` INTEGER, `cloudCoverHigh` INTEGER, `cloudBaseLowMeters` INTEGER, " +
                        "`cloudBaseMidMeters` INTEGER, `cloudBaseHighMeters` INTEGER, " +
                        "`cloudEnvelopeBaseMeters` INTEGER, `cloudEnvelopeTopMeters` INTEGER, " +
                        "`cloudVerticalKind` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`stationId`, `timestamp`, `locationLat`, `locationLon`, `api`))",
                )
                db.execSQL(
                    com.weatherwidget.data.local.desktop.DesktopWeatherDatabase
                        .observationStationTypeCopySql("`observations_old_v76`", "`observations`"),
                )
                db.execSQL("DROP TABLE `observations_old_v76`")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_observations_locationLat_locationLon` " +
                        "ON `observations` (`locationLat`, `locationLon`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_observations_timestamp_locationLat_locationLon` " +
                        "ON `observations` (`timestamp`, `locationLat`, `locationLon`)",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_observations_api` ON `observations` (`api`)")
            }
        }

        /**
         * `source_view_days` + `source_view_tracking`: how often the user switches sources, per day
         * (same DDL as desktop v30). The tracking row is today: counting starts now.
         * plans/261010-source-view-tracking-table.md
         */
        val MIGRATION_76_77 = object : Migration(76, 77) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(SourceViewSql.DAYS_DDL)
                db.execSQL(SourceViewSql.TRACKING_DDL)
                insertSourceViewTrackingStart(db)
            }
        }

        /**
         * `forecasts` gains the daily view's noon cloud and hourly rain maxima, so hourly is stored to
         * 72 h only. Same columns as desktop v31.
         * performance/261010-daily-view-summaries-instead-of-far-hourly.md
         */
        val MIGRATION_77_78 = object : Migration(77, 78) {
            override fun migrate(db: SupportSQLiteDatabase) {
                com.weatherwidget.data.local.desktop.DesktopWeatherDatabase.FORECAST_HOURLY_SUMMARY_COLUMNS
                    .forEach { addColumnIfMissing(db, "forecasts", it, "INTEGER") }
            }
        }

        /**
         * Google's stored daily lows moved one day earlier, to the morning they end — no schema change.
         * Same SQL as desktop v32.
         * plans/261010-google-daily-low-filed-under-the-morning-it-ends.md
         */
        val MIGRATION_78_79 = object : Migration(78, 79) {
            override fun migrate(db: SupportSQLiteDatabase) {
                com.weatherwidget.data.local.desktop.DesktopWeatherDatabase.GOOGLE_LOW_SHIFT_SQL.forEach { db.execSQL(it) }
            }
        }

        /**
         * `source_last_view`: one timestamp per source, the user's last switch to it, for the hourly
         * cadence. Same DDL as desktop v33.
         * performance/261011-hourly-cadence-by-last-view-and-fuzzy-full-window.md
         */
        val MIGRATION_79_80 = object : Migration(79, 80) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(SourceViewSql.LAST_VIEW_DDL)
            }
        }

        /**
         * `forecasts.hourlyDayPrecipPeakAt`: the hour the day's rain chance peaks, for the daily
         * view's peak-hour label. Same column as desktop v34.
         * plans/261018-daily-rain-chance-peak-hour.md
         */
        val MIGRATION_80_81 = object : Migration(80, 81) {
            override fun migrate(db: SupportSQLiteDatabase) {
                addColumnIfMissing(
                    db,
                    "forecasts",
                    com.weatherwidget.data.local.desktop.DesktopWeatherDatabase.FORECAST_DAY_PRECIP_PEAK_COLUMN,
                    "INTEGER",
                )
            }
        }

        /**
         * Rename `forecasts.batchFetchedAt` to `lastConfirmedAt`. Same column rename as desktop v35.
         * plans/261025-rename-batchfetchedat-to-lastconfirmedat.md
         *
         * Recreates the table: `RENAME COLUMN` needs SQLite 3.25 and API 28 has 3.22.
         * plans/261101-migrations-sqlite-compat-below-api-34.md
         */
        val MIGRATION_81_82 = object : Migration(81, 82) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE `forecasts_new` (
                        `targetDate` INTEGER NOT NULL,
                        `dateOfPrediction` INTEGER NOT NULL,
                        `locationLat` REAL NOT NULL,
                        `locationLon` REAL NOT NULL,
                        `highTemp` REAL,
                        `lowTemp` REAL,
                        `condition` TEXT NOT NULL,
                        `nativeDailyIconToken` TEXT,
                        `isClimateNormal` INTEGER NOT NULL,
                        `source` TEXT NOT NULL,
                        `precipProbability` INTEGER,
                        `daytimePrecipProbability` INTEGER,
                        `nighttimePrecipProbability` INTEGER,
                        `periodStartTime` INTEGER,
                        `periodEndTime` INTEGER,
                        `precipAmountMm` REAL,
                        `lastConfirmedAt` INTEGER NOT NULL,
                        `fetchedAt` INTEGER NOT NULL,
                        `hindcastHighTemp` REAL,
                        `hindcastLowTemp` REAL,
                        `noonCloudPercent` INTEGER,
                        `hourlyDayPrecipMax` INTEGER,
                        `hourlyNightPrecipMax` INTEGER,
                        `hourlyDayPrecipPeakAt` INTEGER,
                        PRIMARY KEY(`targetDate`, `dateOfPrediction`, `locationLat`, `locationLon`, `source`, `fetchedAt`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    INSERT INTO `forecasts_new` (
                        `targetDate`, `dateOfPrediction`, `locationLat`, `locationLon`, `highTemp`, `lowTemp`,
                        `condition`, `nativeDailyIconToken`, `isClimateNormal`, `source`, `precipProbability`,
                        `daytimePrecipProbability`, `nighttimePrecipProbability`, `periodStartTime`, `periodEndTime`,
                        `precipAmountMm`, `lastConfirmedAt`, `fetchedAt`, `hindcastHighTemp`, `hindcastLowTemp`,
                        `noonCloudPercent`, `hourlyDayPrecipMax`, `hourlyNightPrecipMax`, `hourlyDayPrecipPeakAt`
                    )
                    SELECT
                        `targetDate`, `dateOfPrediction`, `locationLat`, `locationLon`, `highTemp`, `lowTemp`,
                        `condition`, `nativeDailyIconToken`, `isClimateNormal`, `source`, `precipProbability`,
                        `daytimePrecipProbability`, `nighttimePrecipProbability`, `periodStartTime`, `periodEndTime`,
                        `precipAmountMm`, `batchFetchedAt`, `fetchedAt`, `hindcastHighTemp`, `hindcastLowTemp`,
                        `noonCloudPercent`, `hourlyDayPrecipMax`, `hourlyNightPrecipMax`, `hourlyDayPrecipPeakAt`
                    FROM `forecasts`
                    """.trimIndent(),
                )
                db.execSQL("DROP TABLE `forecasts`")
                db.execSQL("ALTER TABLE `forecasts_new` RENAME TO `forecasts`")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_forecasts_locationLat_locationLon` ON `forecasts` (`locationLat`, `locationLon`)")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_forecasts_targetDate_source_locationLat_locationLon_lastConfirmedAt` " +
                        "ON `forecasts` (`targetDate`, `source`, `locationLat`, `locationLon`, `lastConfirmedAt`)",
                )
            }
        }

        // Data only: every daily_history row onto its rounded site (LocationMatch.quantize), colliding
        // fragments of one (date, source, site) merged by the shared rule desktop's
        // One hourly table: live rows join the snapshots under their fetch time, then the snapshot table
        // takes the live table's name. `plans/261101-one-hourly-forecast-table.md`; desktop schema v36.
        // Morning fog: forecasts.fogLevel/fogTopTemp/fogVisibilityMi (ForecastMorningFog) and
        // daily_history.observedFog* (ObservedMorningFog). ADD COLUMN only. Desktop schema v38.
        // plans/261111-daily-bar-morning-fog.md
        // hourly_forecasts.visibilityMi: today's fog still ahead reads the provider's visibility from
        // stored hours (the 86 build kept it in memory only). Desktop schema v39.
        // Fog that ended before sunrise draws petite: forecasts.fogPredawn, daily_history.observedFogPredawn.
        // ADD COLUMN only. Desktop schema v40. plans/261112-observed-no-fog-vetoes-forecast.md
        // daily_history.forecastDayPrecipPeakAt, frozen with forecastDayPrecipChance so past days keep
        // their peak hour. ADD COLUMN only. Desktop schema v41. plans/261113-today-rain-peak-never-hidden.md
        // hourly_forecasts.issuedAt: the provider's issuance (NWS updateTime), which SettledForecastPick
        // compares. ADD COLUMN only. Desktop schema v42. plans/261114-nws-issuance-time-prior.md
        // ADD COLUMN only. Desktop schema v43. plans/261117-google-combined-daily-rain-chance.md
        // hourly_forecasts.confirmedAt: the last time a fetch checked the row and judged it unchanged
        // (Google's skipped hour pages); only the stale-hour fade reads it. ADD COLUMN only. Desktop
        // schema v44. plans/261128-google-hour-pages-skip-when-daily-unchanged.md
        // radar_frames: the radar pixel over the site every 10 min (desktop v45).
        // plans/261129-radar-observed-rain-history.md
        // Morning fog burn-off/clear timestamp (`MorningFog.clearedAtMs`) on forecasts and
        // daily_history. ADD COLUMN only. Desktop schema v47.
        // plans/261215-dense-fog-lift-and-hourly-fog-band.md
        // Forecast and observed dew point (°F) on hourly_forecasts and observations. ADD COLUMN only.
        // Desktop schema v48. plans/261227-dew-point-and-dense-fog-header-icon.md
        val MIGRATION_95_96 = object : Migration(95, 96) {
            override fun migrate(db: SupportSQLiteDatabase) {
                addColumnIfMissing(
                    db, "hourly_forecasts",
                    com.weatherwidget.data.local.desktop.DesktopWeatherDatabase.HOURLY_DEW_POINT_COLUMN, "REAL",
                )
                addColumnIfMissing(
                    db, "observations",
                    com.weatherwidget.data.local.desktop.DesktopWeatherDatabase.OBSERVATION_DEW_POINT_COLUMN, "REAL",
                )
            }
        }

        val MIGRATION_94_95 = object : Migration(94, 95) {
            override fun migrate(db: SupportSQLiteDatabase) {
                addColumnIfMissing(
                    db, "forecasts",
                    com.weatherwidget.data.local.desktop.DesktopWeatherDatabase.FORECAST_FOG_CLEARED_AT_COLUMN, "INTEGER",
                )
                addColumnIfMissing(
                    db, "daily_history",
                    com.weatherwidget.data.local.desktop.DesktopWeatherDatabase.DAILY_HISTORY_FOG_CLEARED_AT_COLUMN, "INTEGER",
                )
            }
        }

        // NWS native daily MaxT preserved alongside hourly-max highTemp on forecasts and
        // daily_history (same-day + prior-day). ADD COLUMN only. Desktop schema v46.
        // plans/261210-nws-daily-high-from-hourly-and-archive-native-max.md
        val MIGRATION_93_94 = object : Migration(93, 94) {
            override fun migrate(db: SupportSQLiteDatabase) {
                addColumnIfMissing(
                    db, "forecasts",
                    com.weatherwidget.data.local.desktop.DesktopWeatherDatabase.FORECAST_NATIVE_DAILY_HIGH_COLUMN, "REAL",
                )
                addColumnIfMissing(
                    db, "daily_history",
                    com.weatherwidget.data.local.desktop.DesktopWeatherDatabase.DAILY_HISTORY_NATIVE_DAILY_HIGH_COLUMN, "REAL",
                )
                addColumnIfMissing(
                    db, "daily_history",
                    com.weatherwidget.data.local.desktop.DesktopWeatherDatabase.DAILY_HISTORY_PRIOR_NATIVE_DAILY_HIGH_COLUMN, "REAL",
                )
            }
        }

        val MIGRATION_92_93 = object : Migration(92, 93) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(RadarFrameSql.DDL)
            }
        }

        val MIGRATION_91_92 = object : Migration(91, 92) {
            override fun migrate(db: SupportSQLiteDatabase) {
                addColumnIfMissing(
                    db, "hourly_forecasts",
                    com.weatherwidget.data.local.desktop.DesktopWeatherDatabase.HOURLY_CONFIRMED_AT_COLUMN, "INTEGER",
                )
            }
        }

        val MIGRATION_90_91 = object : Migration(90, 91) {
            override fun migrate(db: SupportSQLiteDatabase) {
                com.weatherwidget.data.local.desktop.DesktopWeatherDatabase.FORECAST_PRECIP_COMBINED_COLUMNS
                    .forEach { addColumnIfMissing(db, "forecasts", it, "INTEGER") }
            }
        }

        val MIGRATION_89_90 = object : Migration(89, 90) {
            override fun migrate(db: SupportSQLiteDatabase) {
                addColumnIfMissing(
                    db, "hourly_forecasts",
                    com.weatherwidget.data.local.desktop.DesktopWeatherDatabase.HOURLY_ISSUED_AT_COLUMN, "INTEGER",
                )
            }
        }

        val MIGRATION_88_89 = object : Migration(88, 89) {
            override fun migrate(db: SupportSQLiteDatabase) {
                addColumnIfMissing(
                    db, "daily_history",
                    com.weatherwidget.data.local.desktop.DesktopWeatherDatabase.DAILY_HISTORY_DAY_PRECIP_PEAK_COLUMN, "INTEGER",
                )
            }
        }

        val MIGRATION_87_88 = object : Migration(87, 88) {
            override fun migrate(db: SupportSQLiteDatabase) {
                addColumnIfMissing(
                    db, "forecasts",
                    com.weatherwidget.data.local.desktop.DesktopWeatherDatabase.FORECAST_FOG_PREDAWN_COLUMN, "INTEGER",
                )
                addColumnIfMissing(
                    db, "daily_history",
                    com.weatherwidget.data.local.desktop.DesktopWeatherDatabase.DAILY_HISTORY_FOG_PREDAWN_COLUMN, "INTEGER",
                )
            }
        }

        val MIGRATION_86_87 = object : Migration(86, 87) {
            override fun migrate(db: SupportSQLiteDatabase) {
                addColumnIfMissing(
                    db, "hourly_forecasts",
                    com.weatherwidget.data.local.desktop.DesktopWeatherDatabase.HOURLY_VISIBILITY_COLUMN, "REAL",
                )
            }
        }

        val MIGRATION_85_86 = object : Migration(85, 86) {
            override fun migrate(db: SupportSQLiteDatabase) {
                com.weatherwidget.data.local.desktop.DesktopWeatherDatabase.FORECAST_FOG_COLUMNS.forEach { (column, type) ->
                    addColumnIfMissing(db, "forecasts", column, type)
                }
                com.weatherwidget.data.local.desktop.DesktopWeatherDatabase.DAILY_HISTORY_FOG_COLUMNS.forEach { (column, type) ->
                    addColumnIfMissing(db, "daily_history", column, type)
                }
            }
        }

        val MIGRATION_84_85 = object : Migration(84, 85) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(com.weatherwidget.data.local.desktop.DesktopWeatherDatabase.HOURLY_ACTUALS_DDL)
            }
        }

        val MIGRATION_83_84 = object : Migration(83, 84) {
            override fun migrate(db: SupportSQLiteDatabase) {
                com.weatherwidget.data.local.HourlyTableMerge.STATEMENTS.forEach(db::execSQL)
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_hourly_forecasts_locationLat_locationLon_source_dateTime_fetchedAt` " +
                        "ON `hourly_forecasts` (`locationLat`, `locationLon`, `source`, `dateTime`, `fetchedAt`)",
                )
            }
        }

        // quantizeDailyHistoryKeys uses (DailyHistoryKey.mergeAll: newest fragment, gaps filled).
        // Writers recorded the raw GPS fix of the moment — one site's days sat on 13 keys on the Pixel.
        // plans/261025-shared-daily-blend-recompute.md, phase 0. No schema change.
        val MIGRATION_82_83 = object : Migration(82, 83) {
            override fun migrate(db: SupportSQLiteDatabase) {
                val rows = mutableListOf<com.weatherwidget.data.model.DailyHistory>()
                db.query("SELECT * FROM `daily_history`").use { c ->
                    fun float(name: String) = c.getColumnIndexOrThrow(name).let { if (c.isNull(it)) null else c.getFloat(it) }
                    fun int(name: String) = c.getColumnIndexOrThrow(name).let { if (c.isNull(it)) null else c.getInt(it) }
                    fun long(name: String) = c.getColumnIndexOrThrow(name).let { if (c.isNull(it)) null else c.getLong(it) }
                    fun text(name: String) = c.getColumnIndexOrThrow(name).let { if (c.isNull(it)) null else c.getString(it) }
                    while (c.moveToNext()) {
                        rows += com.weatherwidget.data.model.DailyHistory(
                            date = long("date")!!, source = text("source")!!,
                            locationLat = c.getDouble(c.getColumnIndexOrThrow("locationLat")),
                            locationLon = c.getDouble(c.getColumnIndexOrThrow("locationLon")),
                            computedHighTemp = float("computedHighTemp"), computedLowTemp = float("computedLowTemp"),
                            condition = text("condition")!!, updatedAt = long("updatedAt")!!,
                            precipAmountMm = float("precipAmountMm"), precipDayMm = float("precipDayMm"),
                            precipNightMm = float("precipNightMm"),
                            forecastDayPrecipChance = int("forecastDayPrecipChance"),
                            forecastNightPrecipChance = int("forecastNightPrecipChance"),
                            forecastHighTemp = float("forecastHighTemp"), forecastLowTemp = float("forecastLowTemp"),
                            forecastPrecipAmountMm = float("forecastPrecipAmountMm"), noonCloudPercent = int("noonCloudPercent"),
                            apiHighTemp = float("apiHighTemp"), apiLowTemp = float("apiLowTemp"),
                            apiStationId = text("apiStationId"), apiStationDistanceKm = float("apiStationDistanceKm"),
                            actualsSource = text("actualsSource"), lastWriter = text("lastWriter"),
                            computedHighAt = long("computedHighAt"), computedLowAt = long("computedLowAt"),
                            priorForecastHighTemp = float("priorForecastHighTemp"),
                            priorForecastLowTemp = float("priorForecastLowTemp"),
                        )
                    }
                }
                val merged = com.weatherwidget.shared.actuals.DailyHistoryKey.mergeAll(rows)
                if (merged.size == rows.size && rows.all(com.weatherwidget.shared.actuals.DailyHistoryKey::isQuantized)) return
                db.execSQL("DELETE FROM `daily_history`")
                merged.forEach { r ->
                    db.execSQL(
                        "INSERT INTO `daily_history` (date, source, locationLat, locationLon, computedHighTemp, " +
                            "computedLowTemp, condition, updatedAt, precipAmountMm, precipDayMm, precipNightMm, " +
                            "forecastDayPrecipChance, forecastNightPrecipChance, forecastHighTemp, forecastLowTemp, " +
                            "forecastPrecipAmountMm, noonCloudPercent, apiHighTemp, apiLowTemp, apiStationId, " +
                            "apiStationDistanceKm, actualsSource, lastWriter, computedHighAt, computedLowAt, " +
                            "priorForecastHighTemp, priorForecastLowTemp) " +
                            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                        arrayOf<Any?>(
                            r.date, r.source, r.locationLat, r.locationLon, r.computedHighTemp, r.computedLowTemp,
                            r.condition, r.updatedAt, r.precipAmountMm, r.precipDayMm, r.precipNightMm,
                            r.forecastDayPrecipChance, r.forecastNightPrecipChance, r.forecastHighTemp, r.forecastLowTemp,
                            r.forecastPrecipAmountMm, r.noonCloudPercent, r.apiHighTemp, r.apiLowTemp, r.apiStationId,
                            r.apiStationDistanceKm, r.actualsSource, r.lastWriter, r.computedHighAt, r.computedLowAt,
                            r.priorForecastHighTemp, r.priorForecastLowTemp,
                        ),
                    )
                }
            }
        }

        /** First write wins, so running it on every open only ever fills a missing row. */
        private fun insertSourceViewTrackingStart(db: SupportSQLiteDatabase) {
            db.execSQL(
                SourceViewSql.trackingStartSql(
                    com.weatherwidget.shared.sourceview.SourceViewTally.dayMs(
                        System.currentTimeMillis(),
                        java.time.ZoneId.systemDefault(),
                    ),
                ),
            )
        }

        private fun addColumnIfMissing(db: SupportSQLiteDatabase, table: String, column: String, type: String) {
            val cursor = db.query("PRAGMA table_info($table)")
            val columns = mutableListOf<String>()
            while (cursor.moveToNext()) {
                columns.add(cursor.getString(cursor.getColumnIndexOrThrow("name")))
            }
            cursor.close()
            if (!columns.contains(column)) {
                db.execSQL("ALTER TABLE `$table` ADD COLUMN `$column` $type")
            }
        }

        fun getDatabase(context: Context): WeatherDatabase {
            return INSTANCE ?: synchronized(this) {
                // If we are in a test environment and no specific override is set,
                // use a default test database name instead of the production one.
                val dbName = if (databaseNameOverride != null) {
                    databaseNameOverride
                } else if (isTesting) {
                    DEFAULT_TEST_DATABASE_NAME
                } else {
                    DEFAULT_DATABASE_NAME
                }

                // Self-healing: if a previous destructive migration set the
                // database version to 46 but the schema is actually v45
                // (daily_extremes missing precipDayMm), reset version to 45
                // so Room will run MIGRATION_45_46 properly.
                healCorruptDatabaseVersion(context, dbName!!)

                val instance =
                    Room.databaseBuilder(
                        context.applicationContext,
                        WeatherDatabase::class.java,
                        dbName,
                    )
                        .addCallback(
                            object : RoomDatabase.Callback() {
                                override fun onCreate(db: SupportSQLiteDatabase) {
                                    super.onCreate(db)
                                    db.execSQL(
                                        "INSERT INTO app_logs (timestamp, tag, message, level) VALUES (?, ?, ?, ?)",
                                        arrayOf<Any>(System.currentTimeMillis(), "DB_CREATE", "Database created from scratch", "INFO"),
                                    )
                                }

                                // Fresh installs and destructive migrations have no tracking row yet.
                                override fun onOpen(db: SupportSQLiteDatabase) {
                                    super.onOpen(db)
                                    try {
                                        insertSourceViewTrackingStart(db)
                                    } catch (e: Exception) {
                                        Log.w("WeatherDatabase", "source_view_tracking start insert failed", e)
                                    }
                                }

                                override fun onDestructiveMigration(db: SupportSQLiteDatabase) {
                                    super.onDestructiveMigration(db)
                                    db.execSQL(
                                        "INSERT INTO app_logs (timestamp, tag, message, level) VALUES (?, ?, ?, ?)",
                                        arrayOf<Any>(
                                            System.currentTimeMillis(),
                                            "DB_DESTRUCTIVE_MIGRATION",
                                            "Database wiped due to missing migration path",
                                            "WARN",
                                        ),
                                    )
                                }

                            },
                        )
                        .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                        .addMigrations(MIGRATION_44_45, MIGRATION_45_46, MIGRATION_46_47, MIGRATION_47_48, MIGRATION_48_49, MIGRATION_49_50, MIGRATION_50_51, MIGRATION_51_52, MIGRATION_52_53, MIGRATION_53_54, MIGRATION_54_55, MIGRATION_55_56, MIGRATION_56_57, MIGRATION_57_58, MIGRATION_58_59, MIGRATION_59_60, MIGRATION_60_61, MIGRATION_61_62, MIGRATION_62_63, MIGRATION_63_64, MIGRATION_64_65, MIGRATION_65_66, MIGRATION_66_67, MIGRATION_67_68, MIGRATION_68_69, MIGRATION_69_70, MIGRATION_70_71, MIGRATION_71_72, MIGRATION_72_73, MIGRATION_73_74, MIGRATION_74_75, MIGRATION_75_76, MIGRATION_76_77, MIGRATION_77_78, MIGRATION_78_79, MIGRATION_79_80, MIGRATION_80_81, MIGRATION_81_82, MIGRATION_82_83, MIGRATION_83_84, MIGRATION_84_85, MIGRATION_85_86, MIGRATION_86_87, MIGRATION_87_88, MIGRATION_88_89, MIGRATION_89_90, MIGRATION_90_91, MIGRATION_91_92, MIGRATION_92_93, MIGRATION_93_94, MIGRATION_94_95, MIGRATION_95_96)
                        .fallbackToDestructiveMigration(dropAllTables = true)
                        .build()
                INSTANCE = instance
                instance
            }
        }

        @Synchronized
        fun setIsTesting(enabled: Boolean) {
            resetInstanceForTesting()
            isTesting = enabled
        }

        @Synchronized
        fun setDatabaseForTesting(db: WeatherDatabase) {
            resetInstanceForTesting()
            INSTANCE = db
            isTesting = true
        }

        @Synchronized
        fun isTestingMode(): Boolean = isTesting

        @Synchronized
        fun resetInstanceForTesting() {
            INSTANCE?.close()
            INSTANCE = null
        }

        @Synchronized
        fun setDatabaseNameOverrideForTesting(databaseName: String?) {
            resetInstanceForTesting()
            databaseNameOverride = databaseName
        }

        /**
         * Fixes corrupt database states that prevent Room migrations from running:
         *
         * 1. Version=46 but missing precipDayMm (from a previous destructive migration that
         *    set version to 46 without actually adding the columns). Resets to v45 so
         *    MIGRATION_45_46 will run.
         *
         * 2. Version=45 but missing precipAmountMm on observations (from old v45 code before
         *    commit 70e2241 added the column). Resets to v44 so MIGRATION_44_45 will add it.
         */
        private fun healCorruptDatabaseVersion(context: Context, dbName: String) {
            try {
                val dbPath = context.getDatabasePath(dbName)
                if (!dbPath.exists()) return

                val db = android.database.sqlite.SQLiteDatabase.openDatabase(
                    dbPath.absolutePath, null, android.database.sqlite.SQLiteDatabase.OPEN_READWRITE,
                )
                try {
                    val version = db.version
                    if (version == 46) {
                        val columns = getTableColumns(db, "daily_extremes")
                        if (!columns.contains("precipDayMm")) {
                            Log.w("WeatherDatabase", "healCorruptDatabaseVersion: DB v46 missing precipDayMm; resetting to v45")
                            db.version = 45
                        }
                    }
                    // Re-check after potential v46→v45 reset
                    if (db.version == 45) {
                        val columns = getTableColumns(db, "observations")
                        if (!columns.contains("precipAmountMm")) {
                            Log.w("WeatherDatabase", "healCorruptDatabaseVersion: DB v45 missing precipAmountMm; resetting to v44")
                            db.version = 44
                        }
                    }
                } finally {
                    db.close()
                }
            } catch (e: Exception) {
                Log.e("WeatherDatabase", "healCorruptDatabaseVersion: Error", e)
            }
        }

        private fun getTableColumns(db: android.database.sqlite.SQLiteDatabase, table: String): List<String> {
            val cursor = db.rawQuery("PRAGMA table_info($table)", null)
            val columns = mutableListOf<String>()
            while (cursor.moveToNext()) {
                columns.add(cursor.getString(cursor.getColumnIndexOrThrow("name")))
            }
            cursor.close()
            return columns
        }

    }
}
