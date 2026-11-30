package com.weatherwidget.desktop

import com.weatherwidget.data.local.desktop.DesktopRadarFrameStore
import com.weatherwidget.data.local.desktop.DesktopWeatherDao
import com.weatherwidget.data.local.desktop.DesktopWeatherDatabase
import com.weatherwidget.data.local.desktop.toEntity
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.shared.contract.RadarFrameStoreContract
import com.weatherwidget.shared.observations.RadarNowSampler
import com.weatherwidget.test.category.MediumDuration
import org.junit.After
import org.junit.experimental.categories.Category
import java.nio.file.Files

/** Desktop SQLite half of [RadarFrameStoreContract]; the Room half is `RoomRadarFrameStoreContractTest` (`:app`). */
@Category(MediumDuration::class)
class DesktopRadarFrameStoreContractTest : RadarFrameStoreContract() {
    private val path = Files.createTempFile("weather_radar_contract", ".db")
    private lateinit var dao: DesktopWeatherDao

    override fun open(): RadarNowSampler.FrameStore {
        Files.deleteIfExists(path)
        dao = DesktopWeatherDao(DesktopWeatherDatabase(path).apply { initialize() })
        return DesktopRadarFrameStore(dao)
    }

    override suspend fun seedObservation(reading: ObservationReading) =
        dao.upsertObservations(listOf(reading.toEntity(fetchedAt = reading.fetchedAt)))

    override suspend fun pruneRadarFramesOlderThan(cutoffMs: Long) =
        DesktopHistoryPruneHost(dao).deleteRadarFramesOlderThan(cutoffMs)

    /** v44 → v45: an existing database gains radar_frames and keeps its rows (Room MIGRATION_92_93). */
    @org.junit.Test
    fun `a v44 database gains radar_frames and keeps its rows`() {
        Files.deleteIfExists(path)
        DesktopWeatherDatabase(path).initialize()
        java.sql.DriverManager.getConnection("jdbc:sqlite:$path").use { conn ->
            conn.createStatement().use { st ->
                st.execute(
                    "INSERT INTO hourly_forecasts (dateTime, locationLat, locationLon, temperature, condition, source, " +
                        "timestampToGroupPredictions, precipProbability, fetchedAt) VALUES (1, 37.417, -122.089, 50.0, 'Cloudy', 'NWS', 1, 40, 1)",
                )
                st.execute("DROP TABLE radar_frames")
                st.execute("PRAGMA user_version = 44")
            }
        }

        DesktopWeatherDatabase(path).initialize()

        java.sql.DriverManager.getConnection("jdbc:sqlite:$path").use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery("PRAGMA user_version").use {
                    org.junit.Assert.assertEquals(DesktopWeatherDatabase.SCHEMA_VERSION, it.getInt(1))
                }
                st.executeQuery("SELECT count(*) FROM hourly_forecasts").use { org.junit.Assert.assertEquals(1, it.getInt(1)) }
                st.execute(
                    "INSERT INTO radar_frames (locationLat, locationLon, frameTimeMs, red, green, blue, alpha, fetchedAt) " +
                        "VALUES (37.417, -122.089, 1, 86, 149, 193, 255, 1)",
                )
                st.executeQuery("SELECT stationRain FROM radar_frames").use { org.junit.Assert.assertEquals(0, it.getInt(1)) }
            }
        }
    }

    @After
    fun deleteDatabase() {
        Files.deleteIfExists(path)
    }
}
