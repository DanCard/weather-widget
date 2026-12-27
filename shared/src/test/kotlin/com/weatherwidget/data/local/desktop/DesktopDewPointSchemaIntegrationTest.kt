package com.weatherwidget.data.local.desktop

import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.StationType
import com.weatherwidget.test.category.ShortDuration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import java.nio.file.Files
import java.nio.file.Path

/**
 * Integration test for Desktop SQLite v47 → v48 migration and `dewPointF` round-trips across
 * `hourly_forecasts` and `observations` (`plans/261227-dew-point-and-dense-fog-header-icon.md`).
 */
@Category(ShortDuration::class)
class DesktopDewPointSchemaIntegrationTest {
    private lateinit var tempDbPath: Path
    private lateinit var db: DesktopWeatherDatabase
    private lateinit var dao: DesktopWeatherDao

    private val lat = 37.417
    private val lon = -122.089
    private val hourMs = 1_798_372_800_000L

    @Before
    fun setUp() {
        tempDbPath = Files.createTempFile("dew_point_migration_test", ".db")
        db = DesktopWeatherDatabase(tempDbPath)
        db.initialize()
        dao = DesktopWeatherDao(db)
    }

    @After
    fun tearDown() {
        Files.deleteIfExists(tempDbPath)
    }

    @Test
    fun `migrates v47 database to v48, preserves legacy nulls, and round-trips dewPointF`() {
        // Re-create a v47-shaped database (lacking dewPointF on hourly_forecasts and observations)
        Files.deleteIfExists(tempDbPath)
        val legacyDb = DesktopWeatherDatabase(tempDbPath)
        legacyDb.initialize()
        legacyDb.getConnection().use { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute("ALTER TABLE hourly_forecasts RENAME TO hourly_v48")
                stmt.execute(
                    """
                    CREATE TABLE hourly_forecasts (
                        dateTime INTEGER NOT NULL, locationLat REAL NOT NULL, locationLon REAL NOT NULL,
                        temperature REAL NOT NULL, condition TEXT NOT NULL, source TEXT NOT NULL,
                        timestampToGroupPredictions INTEGER NOT NULL, precipProbability INTEGER,
                        cloudCover INTEGER, cloudCoverLow INTEGER, cloudCoverMid INTEGER, cloudCoverHigh INTEGER,
                        precipAmountMm REAL, fetchedAt INTEGER NOT NULL, visibilityMi REAL, issuedAt INTEGER, confirmedAt INTEGER,
                        PRIMARY KEY (dateTime, source, locationLat, locationLon, timestampToGroupPredictions)
                    )
                    """.trimIndent(),
                )
                stmt.execute("DROP TABLE hourly_v48")
                stmt.execute(
                    "INSERT INTO hourly_forecasts (dateTime, locationLat, locationLon, temperature, condition, source, timestampToGroupPredictions, fetchedAt) " +
                        "VALUES ($hourMs, $lat, $lon, 48.0, 'Fog', 'NWS', 1000, 1000)",
                )

                stmt.execute("ALTER TABLE observations RENAME TO obs_v48")
                stmt.execute(DesktopWeatherDatabase.OBSERVATIONS_DDL)
                stmt.execute("DROP TABLE obs_v48")
                stmt.execute(
                    "INSERT INTO observations (stationId, stationName, timestamp, temperature, condition, locationLat, locationLon, api, fetchedAt) " +
                        "VALUES ('KNUQ', 'Moffett', $hourMs, 48.2, 'Fog', $lat, $lon, 'NWS', 1000)",
                )
                stmt.execute("PRAGMA user_version = 47")
            }
        }

        // Run migration to current SCHEMA_VERSION (48)
        val migrated = DesktopWeatherDatabase(tempDbPath)
        migrated.initialize()
        val migratedDao = DesktopWeatherDao(migrated)

        migrated.getConnection().use { conn ->
            conn.createStatement().use { stmt ->
                stmt.executeQuery("PRAGMA user_version").use { rs ->
                    rs.next()
                    assertEquals(DesktopWeatherDatabase.SCHEMA_VERSION, rs.getInt(1))
                }
            }
        }

        // Legacy rows read back with dewPointF = null
        val legacyHourly = migratedDao.getHourlyForecasts(lat, lon, "NWS", hourMs, hourMs).single()
        assertNull(legacyHourly.dewPointF)
        val legacyObs = migratedDao.getObservationsInRange(hourMs - 1000, hourMs + 1000, lat, lon).single()
        assertNull(legacyObs.dewPointF)

        // New rows with dewPointF round-trip through every hourly & observation query
        val nextHour = hourMs + 3_600_000L
        migratedDao.upsertHourlyForecasts(
            lat, lon, "NWS",
            listOf(HourlyForecast(nextHour, 48.0f, "Fog", source = "NWS", fetchedAt = System.currentTimeMillis(), dewPointF = 47.8f)),
        )
        assertEquals(47.8f, migratedDao.getHourlyForecasts(lat, lon, "NWS", nextHour, nextHour).single().dewPointF!!, 0.001f)
        assertEquals(47.8f, migratedDao.getHourlyForecastsAllSources(lat, lon, nextHour, nextHour).single().dewPointF!!, 0.001f)
        assertEquals(47.8f, migratedDao.getHourlyHistory(lat, lon, "NWS", nextHour, nextHour).single().dewPointF!!, 0.001f)
        assertEquals(47.8f, migratedDao.getHourlyHistorySnapshots(lat, lon, "NWS", nextHour, nextHour + 1).single().dewPointF!!, 0.001f)

        migratedDao.upsertObservations(
            listOf(
                DesktopObservationEntity(
                    stationId = "KNUQ",
                    stationName = "Moffett",
                    timestamp = nextHour,
                    temperature = 48.2f,
                    condition = "Fog",
                    locationLat = lat,
                    locationLon = lon,
                    distanceKm = 3.8f,
                    stationType = StationType.OFFICIAL,
                    fetchedAt = System.currentTimeMillis(),
                    api = "NWS",
                    dewPointF = 48.0f,
                ),
            ),
        )
        assertEquals(48.0f, migratedDao.getObservationsInRange(nextHour - 1000, nextHour + 1000, lat, lon).single().dewPointF!!, 0.001f)
        assertEquals(48.0f, migratedDao.getLatestObservation(lat, lon, Long.MAX_VALUE / 2)!!.dewPointF!!, 0.001f)
    }
}
