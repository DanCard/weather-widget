package com.weatherwidget.data.local

import com.weatherwidget.data.model.StationType
import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Verifies MIGRATION_44_45 adds the hourly_forecast_history table WITHOUT dropping existing data
 * (the project previously relied solely on destructive fallback). Schemas come from the
 * androidTest assets dir (configured in app/build.gradle.kts sourceSets).
 */
@RunWith(AndroidJUnit4::class)
class WeatherDatabaseMigrationTest {

    private val testDb = "migration-test-db"

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        WeatherDatabase::class.java,
    )

    @Test
    fun migrate44To45_preservesExistingData_andCreatesHistoryTable() {
        // Seed a v44 database with one forecast row.
        helper.createDatabase(testDb, 44).apply {
            execSQL(
                "INSERT INTO forecasts (targetDate, forecastDate, locationLat, locationLon, " +
                    "locationName, highTemp, lowTemp, condition, nativeDailyIconToken, isClimateNormal, " +
                    "source, precipProbability, daytimePrecipProbability, nighttimePrecipProbability, " +
                    "periodStartTime, periodEndTime, precipAmountMm, batchFetchedAt, fetchedAt) " +
                    "VALUES (100, 99, 37.42, -122.08, 'HQ', 70.0, 50.0, 'Sunny', NULL, 0, 'NWS', " +
                    "NULL, NULL, NULL, NULL, NULL, NULL, 123, 123)",
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(testDb, 45, true, WeatherDatabase.MIGRATION_44_45)

        // The pre-existing forecast row survived the upgrade (no destructive drop).
        db.query("SELECT COUNT(*) FROM forecasts").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(1, c.getInt(0))
        }
        // The new history table was created and is empty.
        db.query("SELECT COUNT(*) FROM hourly_forecast_history").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(0, c.getInt(0))
        }
        db.close()
    }

    @Test
    fun migrate45To46_preservesExistingData_andAddsPrecipColumns() {
        // Seed a v45 database with one observation and one daily extreme row.
        helper.createDatabase(testDb, 45).apply {
            execSQL(
                "INSERT INTO observations (stationId, stationName, timestamp, temperature, condition, " +
                    "locationLat, locationLon, distanceKm, stationType, fetchedAt, api) " +
                    "VALUES ('STATION1', 'Test Station', 1000, 72.0, 'Sunny', 37.42, -122.08, 1.0, 'AIRPORT', 1000, 'NWS')",
            )
            execSQL(
                "INSERT INTO daily_extremes (date, source, locationLat, locationLon, " +
                    "highTemp, lowTemp, condition, updatedAt) " +
                    "VALUES (1000, 'NWS', 37.42, -122.08, 75.0, 55.0, 'Sunny', 1000)",
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(testDb, 46, true, WeatherDatabase.MIGRATION_45_46)

        // Existing observation row survived and precipAmountMm is null.
        db.query("SELECT COUNT(*) FROM observations WHERE precipAmountMm IS NULL").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(1, c.getInt(0))
        }
        // Existing daily extreme row survived and all precip columns are null.
        db.query("SELECT COUNT(*) FROM daily_extremes WHERE precipAmountMm IS NULL AND precipDayMm IS NULL AND precipNightMm IS NULL").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(1, c.getInt(0))
        }
        // Observation precip column accepts non-null values.
        db.execSQL("UPDATE observations SET precipAmountMm = 5.5 WHERE stationId = 'STATION1'")
        db.query("SELECT precipAmountMm FROM observations WHERE stationId = 'STATION1'").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(5.5f, c.getFloat(0), 0.01f)
        }
        // Daily extreme precip columns accept non-null values.
        db.execSQL("UPDATE daily_extremes SET precipAmountMm = 12.3, precipDayMm = 8.1, precipNightMm = 4.2 WHERE date = 1000")
        db.query("SELECT precipAmountMm, precipDayMm, precipNightMm FROM daily_extremes WHERE date = 1000").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(12.3f, c.getFloat(0), 0.01f)
            assertEquals(8.1f, c.getFloat(1), 0.01f)
            assertEquals(4.2f, c.getFloat(2), 0.01f)
        }
        db.close()
    }

    @Test
    fun migrate46To47_recreatesClimateNormalsWithRealColumns_andWipesStaleRows() {
        // Seed a v46 database with one (Int-typed) climate normal row.
        helper.createDatabase(testDb, 46).apply {
            execSQL(
                "INSERT INTO climate_normals (monthDay, locationKey, highTemp, lowTemp, fetchedAt) " +
                    "VALUES ('06-15', '37.4_-122.1', 90, 60, 1000)",
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(testDb, 47, true, WeatherDatabase.MIGRATION_46_47)

        // Stale (wrong) normals were wiped so corrected values refetch.
        db.query("SELECT COUNT(*) FROM climate_normals").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(0, c.getInt(0))
        }
        // Columns now accept fractional (REAL) values.
        db.execSQL(
            "INSERT INTO climate_normals (monthDay, locationKey, highTemp, lowTemp, fetchedAt) " +
                "VALUES ('06-15', '37.4_-122.1', 76.3, 54.1, 2000)",
        )
        db.query("SELECT highTemp, lowTemp FROM climate_normals WHERE monthDay = '06-15'").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(76.3f, c.getFloat(0), 0.01f)
            assertEquals(54.1f, c.getFloat(1), 0.01f)
        }
        db.close()
    }

    @Test
    fun migrate47To48_collapsesJitteredHourlyFragments_keepingFreshestOnQuantizedKey() {
        // Two rows for the SAME hour/source at ~10 cm-apart coordinates (GPS jitter): a stale one and
        // a fresh one. Pre-migration the float PK keeps both; the migration must collapse them to the
        // freshest, rounded onto the quantized grid. A genuinely different marker must survive.
        helper.createDatabase(testDb, 47).apply {
            execSQL(
                "INSERT INTO hourly_forecasts (dateTime, locationLat, locationLon, temperature, " +
                    "condition, source, precipProbability, cloudCover, precipAmountMm, fetchedAt) " +
                    "VALUES (5000, 37.4168014, -122.0888977, 82.0, 'Hot', 'NWS', NULL, NULL, NULL, 100)",
            )
            execSQL(
                "INSERT INTO hourly_forecasts (dateTime, locationLat, locationLon, temperature, " +
                    "condition, source, precipProbability, cloudCover, precipAmountMm, fetchedAt) " +
                    "VALUES (5000, 37.4168434, -122.0889969, 76.0, 'Mild', 'NWS', NULL, NULL, NULL, 9000)",
            )
            // Genuinely different marker (~0.5 km away) — must NOT be collapsed into the above.
            execSQL(
                "INSERT INTO hourly_forecasts (dateTime, locationLat, locationLon, temperature, " +
                    "condition, source, precipProbability, cloudCover, precipAmountMm, fetchedAt) " +
                    "VALUES (5000, 37.4220, -122.0841, 60.0, 'Cool', 'NWS', NULL, NULL, NULL, 9999)",
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(testDb, 48, true, WeatherDatabase.MIGRATION_47_48)

        // The two jittered fragments collapsed to one freshest row; the distinct marker survived.
        db.query("SELECT COUNT(*) FROM hourly_forecasts").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(2, c.getInt(0))
        }
        // Freshest wins at the user's site, on the quantized (3 dp) coordinate.
        db.query("SELECT temperature, locationLat, locationLon FROM hourly_forecasts WHERE ROUND(locationLat,3) = 37.417").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(76.0f, c.getFloat(0), 0.001f)
            assertEquals(37.417, c.getDouble(1), 0.0)
            assertEquals(-122.089, c.getDouble(2), 0.0)
        }
        db.close()
    }

    @Test
    fun migration48To49_addsIsWebFallbackColumnToObservations() {
        helper.createDatabase(testDb, 48).apply {
            execSQL(
                "INSERT INTO observations (stationId, stationName, timestamp, temperature, " +
                    "condition, locationLat, locationLon, distanceKm, stationType, fetchedAt, " +
                    "maxTempLast24h, minTempLast24h, api) " +
                    "VALUES ('KNUQ', 'Moffett Field', 1000, 72.0, 'Clear', 37.4, -122.0, 5.0, 'OFFICIAL', 2000, " +
                    "NULL, NULL, 'NWS')"
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(testDb, 49, true, WeatherDatabase.MIGRATION_48_49)

        db.query("SELECT * FROM observations WHERE stationId = 'KNUQ'").use { c ->
            assertTrue(c.moveToFirst())
            val isWebFallbackIdx = c.getColumnIndexOrThrow("isWebFallback")
            assertEquals(0, c.getInt(isWebFallbackIdx)) // default value is 0 (false)
        }
        db.close()
    }

    @Test
    fun migrate50To51_renamesDailyExtremesToDailyHistory_preservingDataAndAddingChanceColumns() {
        // Seed a v50 database (table still named daily_extremes at this point) with one row.
        helper.createDatabase(testDb, 50).apply {
            execSQL(
                "INSERT INTO daily_extremes (date, source, locationLat, locationLon, " +
                    "highTemp, lowTemp, condition, updatedAt, precipAmountMm, precipDayMm, precipNightMm) " +
                    "VALUES (1000, 'NWS', 37.42, -122.08, 75.0, 55.0, 'Sunny', 1000, 12.3, 8.1, 4.2)",
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(testDb, 51, true, WeatherDatabase.MIGRATION_50_51)

        // The pre-existing row survived the rename under the new table name.
        db.query("SELECT highTemp, lowTemp, precipAmountMm FROM daily_history WHERE date = 1000").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(75.0f, c.getFloat(0), 0.01f)
            assertEquals(55.0f, c.getFloat(1), 0.01f)
            assertEquals(12.3f, c.getFloat(2), 0.01f)
        }
        // New chance columns exist, default null, and accept values.
        db.query("SELECT forecastDayPrecipChance, forecastNightPrecipChance FROM daily_history WHERE date = 1000").use { c ->
            assertTrue(c.moveToFirst())
            assertTrue(c.isNull(0))
            assertTrue(c.isNull(1))
        }
        db.execSQL("UPDATE daily_history SET forecastDayPrecipChance = 30, forecastNightPrecipChance = 14 WHERE date = 1000")
        db.query("SELECT forecastDayPrecipChance, forecastNightPrecipChance FROM daily_history WHERE date = 1000").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(30, c.getInt(0))
            assertEquals(14, c.getInt(1))
        }
        db.close()
    }

    @Test
    fun migrate53To54_renamesForecastDateToDateOfPrediction() {
        helper.createDatabase(testDb, 53).apply {
            execSQL(
                "INSERT INTO forecasts (targetDate, forecastDate, locationLat, locationLon, " +
                    "locationName, highTemp, lowTemp, condition, nativeDailyIconToken, isClimateNormal, " +
                    "source, precipProbability, daytimePrecipProbability, nighttimePrecipProbability, " +
                    "periodStartTime, periodEndTime, precipAmountMm, batchFetchedAt, fetchedAt) " +
                    "VALUES (100, 99, 37.42, -122.08, 'HQ', 70.5, 50.5, 'Sunny', NULL, 0, 'NWS', " +
                    "NULL, NULL, NULL, NULL, NULL, NULL, 123, 123)",
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(testDb, 54, true, WeatherDatabase.MIGRATION_53_54)

        db.query(
            "SELECT targetDate, dateOfPrediction, locationLat, locationLon, locationName, highTemp, lowTemp, condition, " +
                "nativeDailyIconToken, isClimateNormal, source, precipProbability, daytimePrecipProbability, " +
                "nighttimePrecipProbability, periodStartTime, periodEndTime, precipAmountMm, batchFetchedAt, fetchedAt " +
                "FROM forecasts WHERE targetDate = 100",
        ).use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(
                listOf<String?>(
                    "100", "99", "37.42", "-122.08", "HQ", "70.5", "50.5", "Sunny", null, "0", "NWS",
                    null, null, null, null, null, null, "123", "123",
                ),
                (0 until c.columnCount).map { c.getString(it) },
            )
        }
        db.close()
    }

    @Test
    fun migrate54To55_dropsLocationNameColumn() {
        helper.createDatabase(testDb, 54).apply {
            execSQL(
                "INSERT INTO forecasts (targetDate, dateOfPrediction, locationLat, locationLon, " +
                    "locationName, highTemp, lowTemp, condition, nativeDailyIconToken, isClimateNormal, " +
                    "source, precipProbability, daytimePrecipProbability, nighttimePrecipProbability, " +
                    "periodStartTime, periodEndTime, precipAmountMm, batchFetchedAt, fetchedAt) " +
                    "VALUES (100, 99, 37.42, -122.08, 'HQ', 70.5, 50.5, 'Sunny', 'icon', 1, 'NWS', " +
                    "1, 2, 3, 4, 5, 6.5, 123, 456)",
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(testDb, 55, true, WeatherDatabase.MIGRATION_54_55)

        db.query(
            "SELECT targetDate, dateOfPrediction, locationLat, locationLon, highTemp, lowTemp, condition, " +
                "nativeDailyIconToken, isClimateNormal, source, precipProbability, daytimePrecipProbability, " +
                "nighttimePrecipProbability, periodStartTime, periodEndTime, precipAmountMm, batchFetchedAt, fetchedAt " +
                "FROM forecasts WHERE targetDate = 100",
        ).use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(
                listOf(
                    "100", "99", "37.42", "-122.08", "70.5", "50.5", "Sunny", "icon", "1", "NWS",
                    "1", "2", "3", "4", "5", "6.5", "123", "456",
                ),
                (0 until c.columnCount).map { c.getString(it) },
            )
        }
        db.close()
    }

    @Test
    fun migrate52To53_renamesSnapshotBucketAndKeepsEveryColumn() {
        helper.createDatabase(testDb, 52).apply {
            execSQL(
                "INSERT INTO hourly_forecast_history (dateTime, locationLat, locationLon, temperature, condition, source, " +
                    "snapshotBucket, precipProbability, cloudCover, precipAmountMm, fetchedAt) VALUES " +
                    "(1, 2.5, 3.5, 4.5, 'cond', 'SRC', 5, 6, 7, 8.5, 9)",
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(testDb, 53, true, WeatherDatabase.MIGRATION_52_53)

        db.query(
            "SELECT dateTime, locationLat, locationLon, temperature, condition, source, timestampToGroupPredictions, " +
                "precipProbability, cloudCover, precipAmountMm, fetchedAt FROM hourly_forecast_history",
        ).use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(
                listOf("1", "2.5", "3.5", "4.5", "cond", "SRC", "5", "6", "7", "8.5", "9"),
                (0 until c.columnCount).map { c.getString(it) },
            )
        }
        db.close()
    }

    @Test
    fun migrate55To56_addsQcFailedColumnToObservations() {
        helper.createDatabase(testDb, 55).apply {
            execSQL(
                "INSERT INTO observations (stationId, stationName, timestamp, temperature, " +
                    "condition, locationLat, locationLon, distanceKm, stationType, fetchedAt, " +
                    "maxTempLast24h, minTempLast24h, api, precipAmountMm, isWebFallback) " +
                    "VALUES ('KPAO', 'Palo Alto Airport', 1000, 50.0, 'broken', 37.4, -122.1, 6.1, 'OFFICIAL', 2000, " +
                    "NULL, NULL, 'NWS', NULL, 1)"
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(testDb, 56, true, WeatherDatabase.MIGRATION_55_56)

        // Pre-existing rows survive and default to not-QC-failed.
        db.query("SELECT qcFailed, isWebFallback FROM observations WHERE stationId = 'KPAO'").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(0, c.getInt(0))
            assertEquals(1, c.getInt(1))
        }
        // The column accepts the flagged state.
        db.execSQL("UPDATE observations SET qcFailed = 1 WHERE stationId = 'KPAO'")
        db.query("SELECT qcFailed FROM observations WHERE stationId = 'KPAO'").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(1, c.getInt(0))
        }
        db.close()
    }

    @Test
    fun migrate56To57_preservesRowsAndAllowsSameStationTimestampAtTwoSites() {
        helper.createDatabase(testDb, 56).apply {
            execSQL(
                "INSERT INTO observations (stationId, stationName, timestamp, temperature, " +
                    "condition, locationLat, locationLon, distanceKm, stationType, fetchedAt, " +
                    "maxTempLast24h, minTempLast24h, api, precipAmountMm, isWebFallback, qcFailed) " +
                    "VALUES ('KPAO', 'Palo Alto Airport', 1000, 70.0, 'Fair', 37.42, -122.08, 6.1, " +
                    "'OFFICIAL', 2000, NULL, NULL, 'NWS', NULL, 0, 0)",
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(testDb, 57, true, WeatherDatabase.MIGRATION_56_57)
        db.execSQL(
            "INSERT INTO observations (stationId, stationName, timestamp, temperature, " +
                "condition, locationLat, locationLon, distanceKm, stationType, fetchedAt, " +
                "maxTempLast24h, minTempLast24h, api, precipAmountMm, isWebFallback, qcFailed) " +
                "VALUES ('KPAO', 'Palo Alto Airport', 1000, 68.0, 'Fair', 38.58, -121.49, 15.0, " +
                "'OFFICIAL', 3000, NULL, NULL, 'NWS', NULL, 0, 0)",
        )

        db.query("SELECT locationLat, fetchedAt FROM observations WHERE stationId = 'KPAO' ORDER BY locationLat").use { c ->
            assertEquals(2, c.count)
            assertTrue(c.moveToFirst())
            assertEquals(37.42, c.getDouble(0), 0.0001)
            assertEquals(2000L, c.getLong(1))
            assertTrue(c.moveToNext())
            assertEquals(38.58, c.getDouble(0), 0.0001)
            assertEquals(3000L, c.getLong(1))
        }
        db.close()
    }
    /**
     * v59 adds the station-provenance columns and clears every stored NWS "API actual". Both
     * writers that ever populated them are gone — gridpoint FORECAST values, and Open-Meteo ERA5
     * filling their gaps — so no stored value is a genuine NWS measurement. Seeded with the exact
     * shapes found on the Pixel/Samsung backups of 2026-08-08.
     */
    @Test
    fun migrate58To59_clearsAllNwsApiActualsAndAddsStationColumns() {
        val date = 20180L * 86_400_000L
        helper.createDatabase(testDb, 58).apply {
            // Gridpoint forecast filed as an actual: apiHighTemp == this row's own forecast.
            execSQL(
                "INSERT INTO daily_history (date, source, locationLat, locationLon, " +
                    "computedHighTemp, computedLowTemp, condition, updatedAt, forecastHighTemp, " +
                    "forecastLowTemp, apiHighTemp, apiLowTemp) VALUES " +
                    "($date, 'NWS', 37.417, -122.089, 75.0, 60.7, 'Clear', 2000, 82.0, 59.0, 82.0, 56.1)",
            )
            // ERA5 backfill: differs from the forecast, but it is Open-Meteo's data in NWS's row.
            execSQL(
                "INSERT INTO daily_history (date, source, locationLat, locationLon, " +
                    "computedHighTemp, computedLowTemp, condition, updatedAt, forecastHighTemp, " +
                    "forecastLowTemp, apiHighTemp, apiLowTemp) VALUES " +
                    "($date, 'NWS', 37.4168, -122.0890, 75.0, 60.7, 'Clear', 1000, 82.0, 59.0, 77.2, 56.1)",
            )
            // Open-Meteo's own ERA5 actual is legitimate and must survive untouched.
            execSQL(
                "INSERT INTO daily_history (date, source, locationLat, locationLon, " +
                    "computedHighTemp, computedLowTemp, condition, updatedAt, forecastHighTemp, " +
                    "forecastLowTemp, apiHighTemp, apiLowTemp) VALUES " +
                    "($date, 'OPEN_METEO', 37.4168, -122.0890, 75.5, 59.1, 'Clear', 1000, 74.0, 58.0, 75.5, 59.1)",
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(testDb, 59, true, WeatherDatabase.MIGRATION_58_59)

        db.query(
            "SELECT apiHighTemp, apiLowTemp, apiStationId, apiStationDistanceKm FROM daily_history " +
                "WHERE source = 'NWS'",
        ).use { c ->
            assertEquals(2, c.count)
            while (c.moveToNext()) {
                assertTrue("gridpoint-forecast and ERA5 api actuals must both be cleared", c.isNull(0))
                assertTrue(c.isNull(1))
                assertTrue("new provenance columns start empty", c.isNull(2))
                assertTrue(c.isNull(3))
            }
        }

        db.query("SELECT apiHighTemp FROM daily_history WHERE source = 'OPEN_METEO'").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(75.5, c.getDouble(0), 0.001)
        }

        db.query("SELECT computedHighTemp FROM daily_history WHERE source = 'NWS' LIMIT 1").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("the blend must be untouched by the repair", 75.0, c.getDouble(0), 0.001)
        }
        db.close()
    }
    /** v60 adds actualsSource; existing rows get NULL and nothing else is disturbed. */
    @Test
    fun migrate59To60_addsActualsSourceWithoutTouchingOtherColumns() {
        val date = 20182L * 86_400_000L
        helper.createDatabase(testDb, 59).apply {
            execSQL(
                "INSERT INTO daily_history (date, source, locationLat, locationLon, " +
                    "computedHighTemp, computedLowTemp, condition, updatedAt, apiHighTemp, " +
                    "apiLowTemp, apiStationId, apiStationDistanceKm) VALUES " +
                    "($date, 'NWS', 37.4168, -122.0890, 75.0, 60.7, 'Clear', 1000, 75.2, 60.8, 'KNUQ', 3.83)",
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(testDb, 60, true, WeatherDatabase.MIGRATION_59_60)

        db.query(
            "SELECT actualsSource, apiHighTemp, apiStationId, computedHighTemp FROM daily_history",
        ).use { c ->
            assertTrue(c.moveToFirst())
            assertTrue("pre-v60 rows have no recorded provenance", c.isNull(0))
            assertEquals(75.2, c.getDouble(1), 0.001)
            assertEquals("KNUQ", c.getString(2))
            assertEquals(75.0, c.getDouble(3), 0.001)
        }
        db.close()
    }
    /** v61 adds lastWriter; existing rows get NULL and nothing else is disturbed. */
    @Test
    fun migrate60To61_addsLastWriterWithoutTouchingOtherColumns() {
        val date = 20183L * 86_400_000L
        helper.createDatabase(testDb, 60).apply {
            execSQL(
                "INSERT INTO daily_history (date, source, locationLat, locationLon, " +
                    "computedHighTemp, computedLowTemp, condition, updatedAt, apiHighTemp, " +
                    "apiLowTemp, apiStationId, actualsSource) VALUES " +
                    "($date, 'NWS', 37.4168, -122.0890, 75.0, 60.7, 'Clear', 1000, 75.2, 60.8, " +
                    "'KNUQ', 'nws_station_pull')",
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(testDb, 61, true, WeatherDatabase.MIGRATION_60_61)

        db.query("SELECT lastWriter, actualsSource, apiHighTemp, computedHighTemp FROM daily_history").use { c ->
            assertTrue(c.moveToFirst())
            assertTrue("pre-v61 rows have no recorded writer", c.isNull(0))
            assertEquals("nws_station_pull", c.getString(1))
            assertEquals(75.2, c.getDouble(2), 0.001)
            assertEquals(75.0, c.getDouble(3), 0.001)
        }
        db.close()
    }

    /**
     * v65 drops the NOT NULL constraint on daily_history.computedHighTemp/computedLowTemp so
     * forecast-only rows (DailyHistoryWriter.FORECAST_ONLY_ROW) can exist. Everything else —
     * row data, PK, index — must survive the table rebuild, and a NULL-computed row must insert
     * cleanly afterwards.
     */
    @Test
    fun migrate64To65_nullableComputedPreservesRowsAndAcceptsForecastOnlyRow() {
        val date = 20183L * 86_400_000L
        helper.createDatabase(testDb, 64).apply {
            execSQL(
                "INSERT INTO daily_history (date, source, locationLat, locationLon, " +
                    "computedHighTemp, computedLowTemp, condition, updatedAt, actualsSource, lastWriter) " +
                    "VALUES ($date, 'NWS', 37.4168, -122.0890, 75.0, 60.7, 'Clear', 1000, " +
                    "'nws_station_pull', 'forecast_freeze')",
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(testDb, 65, true, WeatherDatabase.MIGRATION_64_65)

        // Existing row survives the rebuild untouched.
        db.query(
            "SELECT computedHighTemp, computedLowTemp, actualsSource, lastWriter, forecastHighTemp " +
                "FROM daily_history WHERE source = 'NWS'",
        ).use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(75.0, c.getDouble(0), 0.001)
            assertEquals(60.7, c.getDouble(1), 0.001)
            assertEquals("nws_station_pull", c.getString(2))
            assertEquals("forecast_freeze", c.getString(3))
            assertTrue(c.isNull(4))
        }
        // A forecast-only row (NULL computed) inserts cleanly — the whole point of the migration.
        db.execSQL(
            "INSERT INTO daily_history (date, source, locationLat, locationLon, computedHighTemp, " +
                "computedLowTemp, condition, updatedAt, forecastHighTemp, forecastLowTemp, lastWriter) " +
                "VALUES ($date, 'OPEN_METEO', 37.4168, -122.0890, NULL, NULL, 'Clear', 2000, " +
                "73.6, 58.3, 'forecast_only_row')",
        )
        db.query(
            "SELECT computedHighTemp, forecastHighTemp, forecastLowTemp, lastWriter " +
                "FROM daily_history WHERE source = 'OPEN_METEO'",
        ).use { c ->
            assertTrue(c.moveToFirst())
            assertTrue(c.isNull(0))
            assertEquals(73.6, c.getDouble(1), 0.001)
            assertEquals(58.3, c.getDouble(2), 0.001)
            assertEquals("forecast_only_row", c.getString(3))
        }
        db.close()
    }

    @Test
    fun migrate67To68_addsMidAndHighCloudWithoutChangingExistingRows() {
        helper.createDatabase(testDb, 67).apply {
            execSQL(
                "INSERT INTO hourly_forecasts (dateTime, locationLat, locationLon, temperature, " +
                    "condition, source, precipProbability, cloudCover, precipAmountMm, fetchedAt, cloudCoverLow) " +
                    "VALUES (1000, 37.417, -122.089, 70.0, 'Cloudy', 'OPEN_METEO', 0, 100, 0.0, 2000, 4)",
            )
            execSQL(
                "INSERT INTO hourly_forecast_history (dateTime, locationLat, locationLon, temperature, " +
                    "condition, source, timestampToGroupPredictions, precipProbability, cloudCover, " +
                    "precipAmountMm, fetchedAt, cloudCoverLow) VALUES " +
                    "(1000, 37.417, -122.089, 70.0, 'Cloudy', 'OPEN_METEO', 1500, 0, 100, 0.0, 2000, 4)",
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(testDb, 68, true, WeatherDatabase.MIGRATION_67_68)

        for (table in listOf("hourly_forecasts", "hourly_forecast_history")) {
            db.query("SELECT cloudCover, cloudCoverLow, cloudCoverMid, cloudCoverHigh FROM $table").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(100, c.getInt(0))
                assertEquals(4, c.getInt(1))
                assertTrue("legacy $table mid cloud must remain unknown", c.isNull(2))
                assertTrue("legacy $table high cloud must remain unknown", c.isNull(3))
            }
        }
        db.close()
    }

    @Test
    fun migrate68To69_addsFlatObservedCloudFieldsAndPreservesLegacyRows() {
        helper.createDatabase(testDb, 68).apply {
            execSQL(
                "INSERT INTO observations (stationId, stationName, timestamp, temperature, " +
                    "condition, locationLat, locationLon, distanceKm, stationType, fetchedAt, api, " +
                    "isWebFallback, qcFailed, isMetar) VALUES " +
                    "('KNUQ', 'Moffett', 1000, 61.0, 'Cloudy', 37.417, -122.089, 2.0, " +
                    "'OFFICIAL', 2000, 'NWS', 0, 0, 1)",
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(testDb, 69, true, WeatherDatabase.MIGRATION_68_69)

        db.query(
            "SELECT cloudCoverMid, cloudCoverHigh, cloudBaseLowMeters, cloudBaseMidMeters, " +
                "cloudBaseHighMeters, cloudEnvelopeBaseMeters, cloudEnvelopeTopMeters, " +
                "cloudVerticalKind FROM observations WHERE stationId = 'KNUQ'",
        ).use { c ->
            assertTrue(c.moveToFirst())
            for (index in 0..6) {
                assertTrue("legacy vertical cloud column $index remains unknown", c.isNull(index))
            }
            assertEquals(0, c.getInt(7))
        }

        db.execSQL(
            "UPDATE observations SET cloudCoverMid = 75, cloudCoverHigh = 19, " +
                "cloudBaseLowMeters = 305, cloudBaseMidMeters = 3048, " +
                "cloudBaseHighMeters = 9144, cloudEnvelopeBaseMeters = 305, " +
                "cloudEnvelopeTopMeters = 10000, cloudVerticalKind = 20 " +
                "WHERE stationId = 'KNUQ'",
        )
        db.query(
            "SELECT cloudCoverMid, cloudCoverHigh, cloudBaseLowMeters, cloudBaseMidMeters, " +
                "cloudBaseHighMeters, cloudEnvelopeBaseMeters, cloudEnvelopeTopMeters, " +
                "cloudVerticalKind FROM observations WHERE stationId = 'KNUQ'",
        ).use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(75, c.getInt(0))
            assertEquals(19, c.getInt(1))
            assertEquals(305, c.getInt(2))
            assertEquals(3_048, c.getInt(3))
            assertEquals(9_144, c.getInt(4))
            assertEquals(305, c.getInt(5))
            assertEquals(10_000, c.getInt(6))
            assertEquals(20, c.getInt(7))
        }
        db.close()
    }

    /**
     * The 2026-08-31 defect, replayed through the migration. The corrupt KPAO report and the KRHV
     * malformed-group report were both stored unflagged before MetarPlausibility existed; the
     * migration must re-judge them without touching their valid neighbours or any row that carries
     * no raw report.
     */
    @Test
    fun migrate69To70_flagsStoredImpossibleReadingsAndLeavesValidOnesAlone() {
        fun insert(id: String, ts: Long, temp: Double, raw: String?) =
            "INSERT INTO observations (stationId, stationName, timestamp, temperature, " +
                "condition, locationLat, locationLon, distanceKm, stationType, fetchedAt, api, " +
                "isWebFallback, qcFailed, isMetar, rawMetar, cloudVerticalKind) VALUES " +
                "('$id', '$id site', $ts, $temp, 'Fair', 37.417, -122.089, 5.0, " +
                "'OFFICIAL', 2000, 'NWS', 0, 0, 1, ${raw?.let { "'$it'" } ?: "NULL"}, 0)"

        helper.createDatabase(testDb, 69).apply {
            // Dewpoint 12 C above a temperature of 10 C — impossible.
            execSQL(insert("KPAO", 2000, 50.0, "METAR KPAO 312347Z 32014G22KT 10SM SCT040 10/12 A2993"))
            // Its own valid neighbour an hour earlier.
            execSQL(insert("KPAO", 1000, 69.8, "KPAO 312247Z 33018G20KT 10SM SCT040 21/12 A2993"))
            // Three-digit temperature field — structurally invalid.
            execSQL(insert("KRHV", 3000, 48.2, "METAR KRHV 271547Z 00000KT 10SM FEW080 209/14 A2996"))
            // No raw report: nothing to cross-check, must be left alone.
            execSQL(insert("KNUQ", 4000, 68.0, null))
            close()
        }

        val db = helper.runMigrationsAndValidate(testDb, 70, true, WeatherDatabase.MIGRATION_69_70)

        fun qcFailedFor(id: String, ts: Long): Int =
            db.query("SELECT qcFailed FROM observations WHERE stationId = '$id' AND timestamp = $ts")
                .use { c ->
                    assertTrue("row $id@$ts survived the migration", c.moveToFirst())
                    c.getInt(0)
                }

        assertEquals("impossible dewpoint must be flagged", 1, qcFailedFor("KPAO", 2000))
        assertEquals("malformed temp group must be flagged", 1, qcFailedFor("KRHV", 3000))
        assertEquals("the valid neighbour must be untouched", 0, qcFailedFor("KPAO", 1000))
        assertEquals("a row with no raw report must be untouched", 0, qcFailedFor("KNUQ", 4000))

        // The flagged rows are kept, not deleted — the stations UI still shows them.
        db.query("SELECT COUNT(*) FROM observations").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(4, c.getInt(0))
        }
    }

    /**
     * v72 adds when the day's blended high/low was reached, for settling a past day's forecast
     * overlay (plans/261004-forecast-overlay-frozen-at-extreme-time.md). Existing rows keep every
     * value; the new columns start NULL (unknown), which leaves those rows unsettled.
     */
    @Test
    fun migrate71To72_addsExtremeTimeColumnsAsNullAndKeepsRows() {
        helper.createDatabase(testDb, 71).apply {
            execSQL(
                "INSERT INTO daily_history (date, source, locationLat, locationLon, computedHighTemp, " +
                    "computedLowTemp, condition, updatedAt, forecastHighTemp, forecastLowTemp) VALUES " +
                    "(1790985600000, 'OPEN_METEO', 37.417, -122.089, 91.6, 59.0, 'Clear', 5, 89.0, 58.0)",
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(testDb, 72, true, WeatherDatabase.MIGRATION_71_72)

        db.query(
            "SELECT computedHighTemp, forecastHighTemp, forecastLowTemp, computedHighAt, computedLowAt " +
                "FROM daily_history",
        ).use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(91.6, c.getDouble(0), 0.01)
            assertEquals(89.0, c.getDouble(1), 0.01)
            assertEquals(58.0, c.getDouble(2), 0.01)
            assertTrue("computedHighAt must start NULL", c.isNull(3))
            assertTrue("computedLowAt must start NULL", c.isNull(4))
        }
    }

    @Test
    fun migrate72To73_addsPriorForecastColumnsAsNullAndKeepsRows() {
        helper.createDatabase(testDb, 72).apply {
            execSQL(
                "INSERT INTO daily_history (date, source, locationLat, locationLon, computedHighTemp, " +
                    "computedLowTemp, condition, updatedAt, forecastHighTemp, forecastLowTemp, computedHighAt) VALUES " +
                    "(1790985600000, 'NWS', 37.417, -122.089, 91.6, 59.0, 'Clear', 5, 89.0, 58.0, 1791036000000)",
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(testDb, 73, true, WeatherDatabase.MIGRATION_72_73)

        db.query(
            "SELECT computedHighTemp, forecastHighTemp, computedHighAt, priorForecastHighTemp, priorForecastLowTemp " +
                "FROM daily_history",
        ).use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(91.6, c.getDouble(0), 0.01)
            assertEquals(89.0, c.getDouble(1), 0.01)
            assertEquals(1791036000000L, c.getLong(2))
            assertTrue("priorForecastHighTemp must start NULL", c.isNull(3))
            assertTrue("priorForecastLowTemp must start NULL", c.isNull(4))
        }
    }

    @Test
    fun migrate73To74_addsForecastHindcastColumnsAsNullAndKeepsRows() {
        helper.createDatabase(testDb, 73).apply {
            execSQL(
                "INSERT INTO forecasts (targetDate, dateOfPrediction, locationLat, locationLon, highTemp, lowTemp, " +
                    "condition, isClimateNormal, source, batchFetchedAt, fetchedAt) VALUES " +
                    "(1791244800000, 1791244800000, 37.417, -122.089, 83.8, NULL, 'Clear', 0, 'GOOGLE_WEATHER', 5, 5)",
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(testDb, 74, true, WeatherDatabase.MIGRATION_73_74)

        db.query("SELECT highTemp, lowTemp, hindcastHighTemp, hindcastLowTemp FROM forecasts").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(83.8, c.getDouble(0), 0.01)
            assertTrue(c.isNull(1))
            assertTrue("hindcastHighTemp must start NULL", c.isNull(2))
            assertTrue("hindcastLowTemp must start NULL", c.isNull(3))
        }
    }

    @Test
    fun migrate74To75_rebuildsApiUsageWithEndpointKeyAndKeepsTotals() {
        helper.createDatabase(testDb, 74).apply {
            execSQL("INSERT INTO api_usage_stats (date, apiSource, callCount) VALUES (1791417600000, 'GOOGLE_WEATHER', 18)")
            close()
        }

        val db = helper.runMigrationsAndValidate(testDb, 75, true, WeatherDatabase.MIGRATION_74_75)

        db.query("SELECT apiSource, endpoint, callCount, errorCount, quotaRefusedCount FROM api_usage_stats").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("GOOGLE_WEATHER", c.getString(0))
            assertEquals("", c.getString(1))
            assertEquals(18, c.getInt(2))
            assertEquals(0, c.getInt(3))
            assertEquals(0, c.getInt(4))
        }
        // The endpoint is part of the key now: a second endpoint on the same day is its own row.
        db.execSQL(
            "INSERT INTO api_usage_stats (date, apiSource, endpoint, callCount) " +
                "VALUES (1791417600000, 'GOOGLE_WEATHER', 'forecast/hours', 3)",
        )
        db.query("SELECT COUNT(*) FROM api_usage_stats").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(2, c.getInt(0))
        }
    }

    /**
     * observations.stationType TEXT -> INTEGER (StationType.dbCode). Every stored spelling maps by
     * name, a junk value becomes UNKNOWN rather than failing, and NWS_BLEND rows are dropped (the
     * blend is computed on read). plans/261009-station-type-enum-integer-codes-in-db.md
     */
    @Test
    fun migrate75To76_storesStationTypeAsIntegerCodes() {
        helper.createDatabase(testDb, 75).apply {
            fun insert(stationId: String, type: String) = execSQL(
                "INSERT INTO observations (stationId, stationName, timestamp, temperature, condition, " +
                    "locationLat, locationLon, distanceKm, stationType, fetchedAt, api, isWebFallback, " +
                    "qcFailed, isMetar, cloudVerticalKind) VALUES " +
                    "('$stationId', '$stationId', 1000, 68.0, 'Clear', 37.417, -122.089, 3.8, '$type', 1000, " +
                    "'NWS', 0, 0, 0, 0)",
            )
            insert("KNUQ", "OFFICIAL")
            insert("AW020", "PERSONAL")
            insert("LOAC1", "RAWS")
            insert("ODD1", "UNKNOWN")
            insert("JUNK1", "something-else")
            insert("NWS_BLEND", "BLENDED")
            close()
        }

        val db = helper.runMigrationsAndValidate(testDb, 76, true, WeatherDatabase.MIGRATION_75_76)

        val codes = db.query("SELECT stationId, stationType, typeof(stationType) FROM observations").use { c ->
            buildMap {
                while (c.moveToNext()) {
                    assertEquals("stationType must be stored as an integer", "integer", c.getString(2))
                    put(c.getString(0), c.getInt(1))
                }
            }
        }
        assertEquals(
            mapOf(
                "KNUQ" to StationType.OFFICIAL.dbCode,
                "AW020" to StationType.PERSONAL.dbCode,
                "LOAC1" to StationType.RAWS.dbCode,
                "ODD1" to StationType.UNKNOWN.dbCode,
                "JUNK1" to StationType.UNKNOWN.dbCode,
            ),
            codes,
        )
    }

    /**
     * source_view_days + source_view_tracking, created empty; the tracking row is today so the
     * estimator does not read the days before the upgrade as "never switched".
     * plans/261010-source-view-tracking-table.md
     */
    @Test
    fun migrate76To77_createsSourceViewTablesWithTrackingStart() {
        helper.createDatabase(testDb, 76).close()

        val db = helper.runMigrationsAndValidate(testDb, 77, true, WeatherDatabase.MIGRATION_76_77)

        val today = com.weatherwidget.shared.sourceview.SourceViewTally.dayMs(
            System.currentTimeMillis(),
            java.time.ZoneId.systemDefault(),
        )
        db.query("SELECT id, startedDate FROM source_view_tracking").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(1, c.getInt(0))
            assertEquals(today, c.getLong(1))
            assertEquals(1, c.count)
        }
        db.execSQL(
            "INSERT INTO source_view_days (date, sourceId, viewKind, triggerKind, wasPrimary, switches) " +
                "VALUES ($today, 'OPEN_METEO', 'DAILY', 'TOGGLE', 0, 1)",
        )
        db.query("SELECT switches FROM source_view_days").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(1, c.getInt(0))
        }
    }

    /**
     * The daily view's noon cloud and hourly rain maxima on `forecasts`, nullable and empty after the
     * upgrade (the next fetch fills them; until then the old hourly rows are still stored).
     * performance/261010-daily-view-summaries-instead-of-far-hourly.md
     */
    @Test
    fun migrate77To78_addsForecastHourlySummaryColumns() {
        helper.createDatabase(testDb, 77).apply {
            execSQL(
                "INSERT INTO forecasts (targetDate, dateOfPrediction, locationLat, locationLon, highTemp, lowTemp, " +
                    "condition, isClimateNormal, source, batchFetchedAt, fetchedAt) VALUES " +
                    "(1791244800000, 1791244800000, 37.417, -122.089, 70.0, 50.0, 'Clear', 0, 'OPEN_METEO', 5, 5)",
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(testDb, 78, true, WeatherDatabase.MIGRATION_77_78)

        db.query("SELECT highTemp, noonCloudPercent, hourlyDayPrecipMax, hourlyNightPrecipMax FROM forecasts").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(70.0, c.getDouble(0), 0.01)
            assertTrue(c.isNull(1))
            assertTrue(c.isNull(2))
            assertTrue(c.isNull(3))
        }
    }

    /**
     * Google's stored daily lows move to the morning they end: within each batch row D takes row
     * D−1's low; the batch's first day gets null; other sources untouched.
     * plans/261010-google-daily-low-filed-under-the-morning-it-ends.md
     */
    @Test
    fun migrate78To79_shiftsGoogleLowsToTheMorningTheyEnd() {
        val d10 = 1791590400000L // 2026-10-10 UTC midnight
        val day = 86_400_000L
        helper.createDatabase(testDb, 78).apply {
            listOf(49.0, 50.0, 48.0).forEachIndexed { i, low ->
                execSQL(
                    "INSERT INTO forecasts (targetDate, dateOfPrediction, locationLat, locationLon, highTemp, lowTemp, " +
                        "condition, isClimateNormal, source, batchFetchedAt, fetchedAt) VALUES " +
                        "(${d10 + i * day}, $d10, 37.417, -122.089, 70.0, $low, 'Clear', 0, 'GOOGLE_WEATHER', 5, 5)",
                )
            }
            execSQL(
                "INSERT INTO forecasts (targetDate, dateOfPrediction, locationLat, locationLon, highTemp, lowTemp, " +
                    "condition, isClimateNormal, source, batchFetchedAt, fetchedAt) VALUES " +
                    "(${d10 + day}, $d10, 37.417, -122.089, 70.0, 55.0, 'Clear', 0, 'OPEN_METEO', 5, 5)",
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(testDb, 79, true, WeatherDatabase.MIGRATION_78_79)

        db.query("SELECT lowTemp FROM forecasts WHERE source = 'GOOGLE_WEATHER' ORDER BY targetDate").use { c ->
            assertTrue(c.moveToFirst()); assertTrue("first day of the batch: no D−1", c.isNull(0))
            assertTrue(c.moveToNext()); assertEquals(49.0, c.getDouble(0), 0.01)
            assertTrue(c.moveToNext()); assertEquals(50.0, c.getDouble(0), 0.01)
        }
        db.query("SELECT lowTemp FROM forecasts WHERE source = 'OPEN_METEO'").use { c ->
            assertTrue(c.moveToFirst()); assertEquals(55.0, c.getDouble(0), 0.01)
        }
    }

    @Test
    fun migrate79To80_createsSourceLastView() {
        helper.createDatabase(testDb, 79).close()

        val db = helper.runMigrationsAndValidate(testDb, 80, true, WeatherDatabase.MIGRATION_79_80)

        db.execSQL("INSERT OR REPLACE INTO source_last_view (sourceId, lastViewedAtMs) VALUES ('NWS', 5)")
        db.execSQL("INSERT OR REPLACE INTO source_last_view (sourceId, lastViewedAtMs) VALUES ('NWS', 9)")
        db.query("SELECT lastViewedAtMs FROM source_last_view WHERE sourceId = 'NWS'").use { c ->
            assertTrue(c.moveToFirst()); assertEquals(9L, c.getLong(0))
            assertFalse("one row per source", c.moveToNext())
        }
    }

    /** The day rain chance's peak hour: a new nullable column, existing rows untouched. */
    @Test
    fun migrate80To81_addsForecastDayPrecipPeakColumn() {
        helper.createDatabase(testDb, 80).apply {
            execSQL(
                "INSERT INTO forecasts (targetDate, dateOfPrediction, locationLat, locationLon, highTemp, lowTemp, " +
                    "condition, isClimateNormal, source, batchFetchedAt, fetchedAt, hourlyDayPrecipMax) VALUES " +
                    "(1791244800000, 1791244800000, 37.417, -122.089, 70.0, 50.0, 'Clear', 0, 'OPEN_METEO', 5, 5, 45)",
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(testDb, 81, true, WeatherDatabase.MIGRATION_80_81)

        db.query("SELECT hourlyDayPrecipMax, hourlyDayPrecipPeakAt FROM forecasts").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(45, c.getInt(0))
            assertTrue(c.isNull(1))
        }
    }

    @Test
    fun migrate81To82_renamesBatchFetchedAtToLastConfirmedAt() {
        helper.createDatabase(testDb, 81).apply {
            execSQL(
                "INSERT INTO forecasts (targetDate, dateOfPrediction, locationLat, locationLon, highTemp, lowTemp, " +
                    "condition, isClimateNormal, source, batchFetchedAt, fetchedAt) VALUES " +
                    "(1791244800000, 1791244800000, 37.417, -122.089, 70.0, 50.0, 'Clear', 0, 'OPEN_METEO', 12345, 10000)",
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(testDb, 82, true, WeatherDatabase.MIGRATION_81_82)

        db.query("SELECT lastConfirmedAt, fetchedAt FROM forecasts").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(12345L, c.getLong(0))
            assertEquals(10000L, c.getLong(1))
        }
    }

    /** The rewrite recreates the table, so a misaligned column list would pass schema validation. */
    @Test
    fun migrate81To82_keepsEveryColumnsValue() {
        helper.createDatabase(testDb, 81).apply {
            execSQL(
                "INSERT INTO forecasts (targetDate, dateOfPrediction, locationLat, locationLon, highTemp, lowTemp, " +
                    "condition, nativeDailyIconToken, isClimateNormal, source, precipProbability, " +
                    "daytimePrecipProbability, nighttimePrecipProbability, periodStartTime, periodEndTime, " +
                    "precipAmountMm, batchFetchedAt, fetchedAt, hindcastHighTemp, hindcastLowTemp, noonCloudPercent, " +
                    "hourlyDayPrecipMax, hourlyNightPrecipMax, hourlyDayPrecipPeakAt) VALUES " +
                    "(1, 2, 3.5, 4.5, 5.5, 6.5, 'cond', 'icon', 1, 'SRC', 7, 8, 9, 10, 11, 12.5, 13, 14, 15.5, 16.5, 17, 18, 19, 20)",
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(testDb, 82, true, WeatherDatabase.MIGRATION_81_82)

        db.query(
            "SELECT targetDate, dateOfPrediction, locationLat, locationLon, highTemp, lowTemp, condition, " +
                "nativeDailyIconToken, isClimateNormal, source, precipProbability, daytimePrecipProbability, " +
                "nighttimePrecipProbability, periodStartTime, periodEndTime, precipAmountMm, lastConfirmedAt, fetchedAt, " +
                "hindcastHighTemp, hindcastLowTemp, noonCloudPercent, hourlyDayPrecipMax, hourlyNightPrecipMax, " +
                "hourlyDayPrecipPeakAt FROM forecasts",
        ).use { c ->
            assertTrue(c.moveToFirst())
            val actual = (0 until c.columnCount).map { c.getString(it) }
            assertEquals(
                listOf(
                    "1", "2", "3.5", "4.5", "5.5", "6.5", "cond", "icon", "1", "SRC", "7", "8", "9", "10", "11",
                    "12.5", "13", "14", "15.5", "16.5", "17", "18", "19", "20",
                ),
                actual,
            )
            assertFalse(c.moveToNext())
        }
        db.close()
    }

    /** NULLs in nullable columns survive the table recreation. */
    @Test
    fun migrate81To82_keepsNullsAndBothIndices() {
        helper.createDatabase(testDb, 81).apply {
            execSQL(
                "INSERT INTO forecasts (targetDate, dateOfPrediction, locationLat, locationLon, condition, " +
                    "isClimateNormal, source, batchFetchedAt, fetchedAt) VALUES (1, 2, 3.5, 4.5, 'cond', 0, 'SRC', 13, 14)",
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(testDb, 82, true, WeatherDatabase.MIGRATION_81_82)

        db.query("SELECT highTemp, nativeDailyIconToken, hourlyDayPrecipPeakAt FROM forecasts").use { c ->
            assertTrue(c.moveToFirst())
            assertTrue(c.isNull(0))
            assertTrue(c.isNull(1))
            assertTrue(c.isNull(2))
        }
        db.query("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'forecasts' AND sql IS NOT NULL ORDER BY name").use { c ->
            val names = generateSequence { if (c.moveToNext()) c.getString(0) else null }.toList()
            assertEquals(
                listOf(
                    "index_forecasts_locationLat_locationLon",
                    "index_forecasts_targetDate_source_locationLat_locationLon_lastConfirmedAt",
                ),
                names,
            )
        }
        db.close()
    }

    /** Two fragments of one day merge onto the rounded key: the newest blend, the older frozen forecast and api actual. */
    @Test
    fun migrate82To83_roundsDailyHistoryKeysAndMergesFragments() {
        helper.createDatabase(testDb, 82).apply {
            execSQL(
                "INSERT INTO daily_history (date, source, locationLat, locationLon, computedHighTemp, computedLowTemp, " +
                    "condition, updatedAt, forecastHighTemp, apiHighTemp, apiLowTemp, apiStationId, actualsSource) VALUES " +
                    "(1792800000000, 'NWS', 37.41683197021484, -122.08903503417969, 80.0, 50.0, 'Clear', 100, 86.0, " +
                    "84.0, 55.4, 'KNUQ', 'nws_station_pull')",
            )
            execSQL(
                "INSERT INTO daily_history (date, source, locationLat, locationLon, computedHighTemp, computedLowTemp, " +
                    "condition, updatedAt, lastWriter) VALUES " +
                    "(1792800000000, 'NWS', 37.417, -122.089, 81.0, 51.0, 'Sunny', 200, 'blend_recompute')",
            )
            execSQL(
                "INSERT INTO daily_history (date, source, locationLat, locationLon, computedHighTemp, computedLowTemp, " +
                    "condition, updatedAt) VALUES (1792800000000, 'OPEN_METEO', 37.4166014, -122.0888722, 70.0, 49.0, 'Clear', 5)",
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(testDb, 83, true, WeatherDatabase.MIGRATION_82_83)

        db.query(
            "SELECT source, locationLat, locationLon, computedHighTemp, forecastHighTemp, apiStationId, lastWriter " +
                "FROM daily_history ORDER BY source",
        ).use { c ->
            assertEquals(2, c.count)
            assertTrue(c.moveToFirst())
            assertEquals("NWS", c.getString(0))
            assertEquals(37.417, c.getDouble(1), 0.0)
            assertEquals(-122.089, c.getDouble(2), 0.0)
            assertEquals("the newest blend is the base", 81.0, c.getDouble(3), 0.001)
            assertEquals("the older fragment's frozen forecast fills the gap", 86.0, c.getDouble(4), 0.001)
            assertEquals("KNUQ", c.getString(5))
            assertEquals("blend_recompute", c.getString(6))
            assertTrue(c.moveToNext())
            assertEquals("OPEN_METEO", c.getString(0))
            assertEquals(37.417, c.getDouble(1), 0.0)
        }
    }

    /** plans/261101-one-hourly-forecast-table.md: live rows join the snapshots, none lost, one table left. */
    @Test
    fun migrate83To84_mergesLiveRowsIntoTheOneHourlyTable() {
        helper.createDatabase(testDb, 83).apply {
            val hour = 1_792_900_800_000L
            val live = "INSERT INTO hourly_forecasts (dateTime, locationLat, locationLon, temperature, condition, source, fetchedAt) VALUES "
            val history = "INSERT INTO hourly_forecast_history (dateTime, locationLat, locationLon, temperature, condition, source, " +
                "timestampToGroupPredictions, fetchedAt) VALUES "
            // Fetched at 200 and snapshotted then: one row after the merge, not two.
            execSQL("$live ($hour, 37.417, -122.089, 60.0, 'Cloudy', 'NWS', 200)")
            execSQL("$history ($hour, 37.417, -122.089, 60.0, 'Cloudy', 'NWS', 200, 200)")
            // An older snapshot of the same hour stays.
            execSQL("$history ($hour, 37.417, -122.089, 55.0, 'Clear', 'NWS', 100, 100)")
            // A live row with no snapshot joins under its fetch time.
            execSQL("$live (${hour + 3_600_000L}, 37.417, -122.089, 61.0, 'Rain', 'NWS', 300)")
            close()
        }

        val db = helper.runMigrationsAndValidate(testDb, 84, true, WeatherDatabase.MIGRATION_83_84)

        db.query("SELECT timestampToGroupPredictions, temperature FROM hourly_forecasts ORDER BY dateTime, fetchedAt").use { c ->
            val rows = mutableListOf<Pair<Long, Float>>()
            while (c.moveToNext()) rows += c.getLong(0) to c.getFloat(1)
            assertEquals(listOf(100L to 55f, 200L to 60f, 300L to 61f), rows)
        }
        db.query("SELECT COUNT(*) FROM sqlite_master WHERE name = 'hourly_forecast_history'").use { c ->
            c.moveToFirst()
            assertEquals(0, c.getInt(0))
        }
        db.close()
    }

    @Test
    fun migrate84To85CreatesHourlyActuals() {
        helper.createDatabase(testDb, 84).close()

        val db = helper.runMigrationsAndValidate(testDb, 85, true, WeatherDatabase.MIGRATION_84_85)

        db.execSQL(
            "INSERT INTO hourly_actuals (hourMs, source, locationLat, locationLon, temperature, archivedAt) " +
                "VALUES (100, 'NWS', 37.417, -122.089, 60.0, 200)",
        )
        db.query("SELECT temperature, precipAmountMm FROM hourly_actuals").use { c ->
            c.moveToFirst()
            assertEquals(60f, c.getFloat(0), 0f)
            assertTrue(c.isNull(1))
        }
        db.close()
    }

    /** plans/261111-daily-bar-morning-fog.md: fog columns added, existing rows keep their values and read null fog. */
    @Test
    fun migrate85To86AddsFogColumns() {
        helper.createDatabase(testDb, 85).use { db ->
            db.execSQL(
                "INSERT INTO daily_history (date, source, locationLat, locationLon, computedHighTemp, computedLowTemp, " +
                    "condition, updatedAt) VALUES (1794355200000, 'NWS', 37.417, -122.089, 70.0, 52.0, 'Clear', 1)",
            )
            db.execSQL(
                "INSERT INTO forecasts (targetDate, dateOfPrediction, locationLat, locationLon, highTemp, lowTemp, " +
                    "condition, isClimateNormal, source, lastConfirmedAt, fetchedAt) " +
                    "VALUES (1794355200000, 1794355200000, 37.417, -122.089, 70.9, 52.8, 'Light Fog', 0, 'OPEN_METEO', 5, 5)",
            )
        }

        val db = helper.runMigrationsAndValidate(testDb, 86, true, WeatherDatabase.MIGRATION_85_86)

        db.query("SELECT computedLowTemp, observedFogLevel FROM daily_history").use { c ->
            c.moveToFirst()
            assertEquals(52f, c.getFloat(0), 0f)
            assertTrue(c.isNull(1))
        }
        db.execSQL("UPDATE forecasts SET fogLevel = 2, fogTopTemp = 56.9, fogVisibilityMi = 0.06")
        db.query("SELECT highTemp, fogLevel, fogTopTemp FROM forecasts").use { c ->
            c.moveToFirst()
            assertEquals(70.9f, c.getFloat(0), 0.001f)
            assertEquals(2, c.getInt(1))
            assertEquals(56.9f, c.getFloat(2), 0.001f)
        }
        db.close()
    }

    /** Hourly visibility for today's fog ahead (plans/261111-daily-bar-morning-fog.md, change 7). */
    @Test
    fun migrate86To87AddsHourlyVisibility() {
        helper.createDatabase(testDb, 86).use { db ->
            db.execSQL(
                "INSERT INTO hourly_forecasts (dateTime, locationLat, locationLon, temperature, condition, source, " +
                    "timestampToGroupPredictions, fetchedAt) VALUES (100, 37.417, -122.089, 53.2, 'Light Fog', 'OPEN_METEO', 5, 5)",
            )
        }
        val db = helper.runMigrationsAndValidate(testDb, 87, true, WeatherDatabase.MIGRATION_86_87)
        db.query("SELECT condition, visibilityMi FROM hourly_forecasts").use { c ->
            c.moveToFirst()
            assertEquals("Light Fog", c.getString(0))
            assertTrue(c.isNull(1))
        }
        db.close()
    }

    /** plans/261112-observed-no-fog-vetoes-forecast.md: pre-dawn columns added; stored fog kept, flag null. */
    @Test
    fun migrate87To88AddsFogPredawn() {
        helper.createDatabase(testDb, 87).use { db ->
            db.execSQL(
                "INSERT INTO daily_history (date, source, locationLat, locationLon, computedHighTemp, computedLowTemp, " +
                    "condition, updatedAt, observedFogLevel, observedFogTopTemp, observedFogVisibilityMi) " +
                    "VALUES (1794441600000, 'NWS', 37.417, -122.089, 70.0, 50.0, 'Clear', 1, 3, 53.0, 0.5)",
            )
            db.execSQL(
                "INSERT INTO forecasts (targetDate, dateOfPrediction, locationLat, locationLon, highTemp, lowTemp, " +
                    "condition, isClimateNormal, source, lastConfirmedAt, fetchedAt, fogLevel, fogTopTemp, fogVisibilityMi) " +
                    "VALUES (1794441600000, 1794441600000, 37.417, -122.089, 72.0, 52.0, 'Mostly Sunny', 0, 'NWS', 5, 5, 4, 52.0, 0.24)",
            )
        }
        val db = helper.runMigrationsAndValidate(testDb, 88, true, WeatherDatabase.MIGRATION_87_88)
        db.query("SELECT observedFogLevel, observedFogPredawn FROM daily_history").use { c ->
            c.moveToFirst()
            assertEquals(3, c.getInt(0))
            assertTrue(c.isNull(1))
        }
        db.execSQL("UPDATE forecasts SET fogPredawn = 1")
        db.query("SELECT fogLevel, fogVisibilityMi, fogPredawn FROM forecasts").use { c ->
            c.moveToFirst()
            assertEquals(4, c.getInt(0))
            assertEquals(0.24f, c.getFloat(1), 0.001f)
            assertEquals(1, c.getInt(2))
        }
        db.close()
    }
    /** plans/261113-today-rain-peak-never-hidden.md: frozen chance kept, its peak hour null until refrozen. */
    @Test
    fun migrate88To89AddsFrozenDayPeak() {
        helper.createDatabase(testDb, 88).use { db ->
            db.execSQL(
                "INSERT INTO daily_history (date, source, locationLat, locationLon, computedHighTemp, computedLowTemp, " +
                    "condition, updatedAt, forecastDayPrecipChance) " +
                    "VALUES (1794441600000, 'NWS', 37.417, -122.089, 70.0, 50.0, 'Rain', 1, 99)",
            )
        }
        val db = helper.runMigrationsAndValidate(testDb, 89, true, WeatherDatabase.MIGRATION_88_89)
        db.query("SELECT forecastDayPrecipChance, forecastDayPrecipPeakAt FROM daily_history").use { c ->
            c.moveToFirst()
            println("migrate88To89: chance=${c.getInt(0)} peakIsNull=${c.isNull(1)}")
            assertEquals(99, c.getInt(0))
            assertTrue(c.isNull(1))
        }
        db.execSQL("UPDATE daily_history SET forecastDayPrecipPeakAt = 1794513600000")
        db.query("SELECT forecastDayPrecipPeakAt FROM daily_history").use { c ->
            c.moveToFirst()
            assertEquals(1794513600000L, c.getLong(0))
        }
        db.close()
    }

    /** plans/261114-nws-issuance-time-prior.md: hourly rows kept, issuedAt null until the next NWS fetch. */
    @Test
    fun migrate89To90AddsHourlyIssuedAt() {
        helper.createDatabase(testDb, 89).use { db ->
            db.execSQL(
                "INSERT INTO hourly_forecasts (dateTime, locationLat, locationLon, temperature, condition, source, " +
                    "precipProbability, fetchedAt, timestampToGroupPredictions) " +
                    "VALUES (1792954800000, 37.417, -122.089, 50.0, 'Cloudy', 'NWS', 40, 1, 1)",
            )
        }
        val db = helper.runMigrationsAndValidate(testDb, 90, true, WeatherDatabase.MIGRATION_89_90)
        db.query("SELECT precipProbability, issuedAt FROM hourly_forecasts").use { c ->
            c.moveToFirst()
            println("migrate89To90: chance=${c.getInt(0)} issuedAtIsNull=${c.isNull(1)}")
            assertEquals(40, c.getInt(0))
            assertTrue(c.isNull(1))
        }
        db.execSQL("UPDATE hourly_forecasts SET issuedAt = 1792953000000")
        db.query("SELECT issuedAt FROM hourly_forecasts").use { c ->
            c.moveToFirst()
            assertEquals(1792953000000L, c.getLong(0))
        }
        db.close()
    }

    /** plans/261117-google-combined-daily-rain-chance.md: rows kept, combined chances null until the next fetch. */
    @Test
    fun migrate90To91AddsForecastPrecipCombined() {
        helper.createDatabase(testDb, 90).use { db ->
            db.execSQL(
                "INSERT INTO forecasts (targetDate, dateOfPrediction, locationLat, locationLon, highTemp, lowTemp, " +
                    "condition, isClimateNormal, source, lastConfirmedAt, fetchedAt, hourlyDayPrecipMax) " +
                    "VALUES (1795046400000, 1794960000000, 37.417, -122.089, 60.0, 52.0, 'Heavy Rain', 0, 'GOOGLE_WEATHER', 5, 5, 85)",
            )
        }
        val db = helper.runMigrationsAndValidate(testDb, 91, true, WeatherDatabase.MIGRATION_90_91)
        db.query("SELECT hourlyDayPrecipMax, hourlyDayPrecipCombined, hourlyNightPrecipCombined FROM forecasts").use { c ->
            c.moveToFirst()
            println("migrate90To91: max=${c.getInt(0)} dayCombinedIsNull=${c.isNull(1)} nightCombinedIsNull=${c.isNull(2)}")
            assertEquals(85, c.getInt(0))
            assertTrue(c.isNull(1))
            assertTrue(c.isNull(2))
        }
        db.execSQL("UPDATE forecasts SET hourlyDayPrecipCombined = 100, hourlyNightPrecipCombined = 99")
        db.query("SELECT hourlyDayPrecipCombined, hourlyNightPrecipCombined FROM forecasts").use { c ->
            c.moveToFirst()
            assertEquals(100, c.getInt(0))
            assertEquals(99, c.getInt(1))
        }
        db.close()
    }

    /** plans/261128-google-hour-pages-skip-when-daily-unchanged.md: hourly rows kept, confirmedAt null until a skip confirms. */
    @Test
    fun migrate91To92AddsHourlyConfirmedAt() {
        helper.createDatabase(testDb, 91).use { db ->
            db.execSQL(
                "INSERT INTO hourly_forecasts (dateTime, locationLat, locationLon, temperature, condition, source, " +
                    "precipProbability, fetchedAt, timestampToGroupPredictions) " +
                    "VALUES (1792954800000, 37.417, -122.089, 50.0, 'Cloudy', 'GOOGLE_WEATHER', 40, 1, 1)",
            )
        }
        val db = helper.runMigrationsAndValidate(testDb, 92, true, WeatherDatabase.MIGRATION_91_92)
        db.query("SELECT precipProbability, confirmedAt FROM hourly_forecasts").use { c ->
            c.moveToFirst()
            println("migrate91To92: chance=${c.getInt(0)} confirmedAtIsNull=${c.isNull(1)}")
            assertEquals(40, c.getInt(0))
            assertTrue(c.isNull(1))
        }
        db.close()
    }

    /**
     * plans/261129-radar-observed-rain-history.md: radar_frames is created and matches the Room entity
     * (validated), observations survive, and a frame round-trips with stationRain defaulting to 0.
     */
    @Test
    fun migrate92To93AddsRadarFrames() {
        helper.createDatabase(testDb, 92).use { db ->
            db.execSQL(
                "INSERT INTO hourly_forecasts (dateTime, locationLat, locationLon, temperature, condition, source, " +
                    "precipProbability, fetchedAt, timestampToGroupPredictions) " +
                    "VALUES (1792954800000, 37.417, -122.089, 50.0, 'Cloudy', 'NWS', 40, 1, 1)",
            )
        }
        val db = helper.runMigrationsAndValidate(testDb, 93, true, WeatherDatabase.MIGRATION_92_93)
        db.execSQL(
            "INSERT INTO radar_frames (locationLat, locationLon, frameTimeMs, red, green, blue, alpha, fetchedAt) " +
                "VALUES (37.417, -122.089, 1795977540000, 86, 149, 193, 255, 1795977600000)",
        )
        db.query("SELECT blue, stationRain FROM radar_frames").use { c ->
            c.moveToFirst()
            println("migrate92To93: blue=${c.getInt(0)} stationRain=${c.getInt(1)}")
            assertEquals(193, c.getInt(0))
            assertEquals(0, c.getInt(1))
        }
        db.query("SELECT count(*) FROM hourly_forecasts").use { c ->
            c.moveToFirst()
            assertEquals(1, c.getInt(0))
        }
        db.close()
    }

    /**
     * plans/261210-nws-daily-high-from-hourly-and-archive-native-max.md: adds nativeDailyHighTemp
     * to forecasts and nativeDailyHighTemp + priorNativeDailyHighTemp to daily_history, preserving
     * existing rows as NULL and round-tripping new values.
     */
    @Test
    fun migrate93To94AddsNativeDailyHighColumns() {
        helper.createDatabase(testDb, 93).use { db ->
            db.execSQL(
                "INSERT INTO forecasts (targetDate, dateOfPrediction, locationLat, locationLon, highTemp, lowTemp, " +
                    "condition, isClimateNormal, source, lastConfirmedAt, fetchedAt) " +
                    "VALUES (1796860800000, 1796860800000, 37.417, -122.089, 60.0, 40.0, 'Sunny', 0, 'NWS', 1000, 1000)",
            )
            db.execSQL(
                "INSERT INTO daily_history (date, source, locationLat, locationLon, computedHighTemp, computedLowTemp, " +
                    "condition, updatedAt, forecastHighTemp, forecastLowTemp, priorForecastHighTemp, priorForecastLowTemp) " +
                    "VALUES (1796860800000, 'NWS', 37.417, -122.089, 60.5, 40.2, 'Sunny', 2000, 60.0, 40.0, 59.0, 41.0)",
            )
        }
        val db = helper.runMigrationsAndValidate(testDb, 94, true, WeatherDatabase.MIGRATION_93_94)
        db.query("SELECT highTemp, nativeDailyHighTemp FROM forecasts").use { c ->
            assertTrue(c.moveToFirst())
            println("migrate93To94 forecasts: high=${c.getFloat(0)} nativeIsNull=${c.isNull(1)}")
            assertEquals(60.0f, c.getFloat(0), 0.001f)
            assertTrue(c.isNull(1))
        }
        db.query("SELECT forecastHighTemp, nativeDailyHighTemp, priorNativeDailyHighTemp FROM daily_history").use { c ->
            assertTrue(c.moveToFirst())
            println("migrate93To94 daily_history: fcstHigh=${c.getFloat(0)} nativeIsNull=${c.isNull(1)} priorNativeIsNull=${c.isNull(2)}")
            assertEquals(60.0f, c.getFloat(0), 0.001f)
            assertTrue(c.isNull(1))
            assertTrue(c.isNull(2))
        }
        db.execSQL("UPDATE forecasts SET nativeDailyHighTemp = 62.0")
        db.execSQL("UPDATE daily_history SET nativeDailyHighTemp = 62.0, priorNativeDailyHighTemp = 61.0")
        db.query("SELECT nativeDailyHighTemp FROM forecasts").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(62.0f, c.getFloat(0), 0.001f)
        }
        db.query("SELECT nativeDailyHighTemp, priorNativeDailyHighTemp FROM daily_history").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(62.0f, c.getFloat(0), 0.001f)
            assertEquals(61.0f, c.getFloat(1), 0.001f)
        }
        db.close()
    }

    /**
     * plans/261215-dense-fog-lift-and-hourly-fog-band.md: adds fogClearedAt to forecasts and
     * observedFogClearedAt to daily_history, preserving existing rows as NULL and round-tripping values.
     */
    @Test
    fun migrate94To95AddsFogClearedAtColumns() {
        helper.createDatabase(testDb, 94).use { db ->
            db.execSQL(
                "INSERT INTO forecasts (targetDate, dateOfPrediction, locationLat, locationLon, highTemp, lowTemp, " +
                    "condition, isClimateNormal, source, lastConfirmedAt, fetchedAt, fogLevel, fogVisibilityMi) " +
                    "VALUES (1797292800000, 1797292800000, 37.417, -122.089, 60.0, 44.0, 'Fog', 0, 'OPEN_METEO', 1000, 1000, 4, 0.062)",
            )
            db.execSQL(
                "INSERT INTO daily_history (date, source, locationLat, locationLon, computedHighTemp, computedLowTemp, " +
                    "condition, updatedAt, observedFogLevel, observedFogVisibilityMi) " +
                    "VALUES (1797292800000, 'OPEN_METEO', 37.417, -122.089, 60.5, 44.2, 'Fog', 2000, 4, 0.125)",
            )
        }
        val db = helper.runMigrationsAndValidate(testDb, 95, true, WeatherDatabase.MIGRATION_94_95)
        db.query("SELECT fogLevel, fogClearedAt FROM forecasts").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(4, c.getInt(0))
            assertTrue(c.isNull(1))
        }
        db.query("SELECT observedFogLevel, observedFogClearedAt FROM daily_history").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(4, c.getInt(0))
            assertTrue(c.isNull(1))
        }
        val clearMs = 1797361200000L
        db.execSQL("UPDATE forecasts SET fogClearedAt = $clearMs")
        db.execSQL("UPDATE daily_history SET observedFogClearedAt = $clearMs")
        db.query("SELECT fogClearedAt FROM forecasts").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(clearMs, c.getLong(0))
        }
        db.query("SELECT observedFogClearedAt FROM daily_history").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(clearMs, c.getLong(0))
        }
        db.close()
    }

    /**
     * plans/261227-dew-point-and-dense-fog-header-icon.md: adds dewPointF to hourly_forecasts and
     * observations, preserving existing rows as NULL and round-tripping new values.
     */
    @Test
    fun migrate95To96AddsDewPointColumns() {
        helper.createDatabase(testDb, 95).use { db ->
            db.execSQL(
                "INSERT INTO hourly_forecasts (dateTime, locationLat, locationLon, temperature, condition, source, " +
                    "fetchedAt, timestampToGroupPredictions) " +
                    "VALUES (1798372800000, 37.417, -122.089, 48.0, 'Fog', 'NWS', 1000, 1000)",
            )
            db.execSQL(
                "INSERT INTO observations (stationId, stationName, timestamp, temperature, condition, locationLat, " +
                    "locationLon, distanceKm, stationType, fetchedAt, api, isWebFallback, qcFailed, isMetar, cloudVerticalKind) " +
                    "VALUES ('KNUQ', 'Moffett', 1798372800000, 48.2, 'Fog', 37.417, -122.089, 3.8, 1, 1000, 'NWS', 0, 0, 1, 0)",
            )
        }
        val db = helper.runMigrationsAndValidate(testDb, 96, true, WeatherDatabase.MIGRATION_95_96)
        db.query("SELECT temperature, dewPointF FROM hourly_forecasts").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(48.0f, c.getFloat(0), 0.001f)
            assertTrue(c.isNull(1))
        }
        db.query("SELECT temperature, dewPointF FROM observations").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(48.2f, c.getFloat(0), 0.001f)
            assertTrue(c.isNull(1))
        }
        db.execSQL("UPDATE hourly_forecasts SET dewPointF = 47.8")
        db.execSQL("UPDATE observations SET dewPointF = 48.1")
        db.query("SELECT dewPointF FROM hourly_forecasts").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(47.8f, c.getFloat(0), 0.001f)
        }
        db.query("SELECT dewPointF FROM observations").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(48.1f, c.getFloat(0), 0.001f)
        }
        db.close()
    }
}
