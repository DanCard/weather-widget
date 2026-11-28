package com.weatherwidget.desktop

import com.weatherwidget.data.local.desktop.DesktopWeatherDao
import com.weatherwidget.data.local.desktop.DesktopWeatherDatabase
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.graph.StaleForecastSpans
import com.weatherwidget.shared.util.ForecastPersistRun
import com.weatherwidget.test.category.ShortDuration
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.nio.file.Files
import java.sql.DriverManager

/**
 * `hourly_forecasts.confirmedAt` on real SQLite: a v43 database gains it with its rows kept, and a
 * skip-fetch's confirmation, saved through the shared [ForecastPersistRun] and read back through the
 * stitched read, keeps the hours just ahead from fading while their download time stays true.
 * plans/261128-google-hour-pages-skip-when-daily-unchanged.md
 */
@Category(ShortDuration::class)
class DesktopHourlyConfirmedAtStorageTest {
    private val path = Files.createTempFile("weather-confirmed-at-test", ".db")
    private val lat = 37.417
    private val lon = -122.089
    private val hourMs = 3_600_000L
    private val now = 1_792_954_800_000L / hourMs * hourMs + 20 * 60_000L // 20 past an hour
    private val google = WeatherSource.GOOGLE_WEATHER.id

    @After
    fun tearDown() {
        Files.deleteIfExists(path)
    }

    private fun stitchedAhead(dao: DesktopWeatherDao, readAt: Long) =
        dao.getHourlyWithHistory(lat, lon, google, now, now + 6 * hourMs, nowMs = readAt).filter { it.dateTime > now }

    /** The last full download 8 h ago; then a skip-fetch now; read 2 h later, when 2 of its hours have started. */
    private fun fetchThenSkip(confirm: Boolean): Pair<DesktopWeatherDao, List<HourlyForecast>> = runBlocking {
        val dao = DesktopWeatherDao(DesktopWeatherDatabase(path).apply { initialize() })
        val downloadedAt = now - 8 * hourMs
        val host = DesktopForecastPersistHost(dao, google, lat, lon)
        host.writeHourly((0..10).map { HourlyForecast(now - now % hourMs + it * hourMs, 60f + it, "Clear", precipProbability = 20, fetchedAt = downloadedAt) })
        ForecastPersistRun(host).persist(ForecastPersistRun.Fetch(hourly = emptyList(), daily = null, keep = null, confirmHourly = confirm), now)
        dao to stitchedAhead(dao, readAt = now + 2 * hourMs)
    }

    @Test
    fun `a confirmed hour does not fade, and keeps its download time`() {
        val (_, rows) = fetchThenSkip(confirm = true)
        val readAt = now + 2 * hourMs
        val started = rows.filter { it.dateTime < readAt }
        println("confirmed: ${rows.map { "${(it.dateTime - now) / 60_000}m f=${(it.fetchedAt - now) / hourMs}h c=${it.confirmedAt?.minus(now)}" }}")
        assertEquals("two hours have started since the skip", 2, started.size)
        assertEquals(emptySet<Long>(), StaleForecastSpans.staleHourStarts(started, readAt))
        assertTrue("the rain fade reads it too", started.none { StaleForecastSpans.isStale(it.dateTime, it.rainCurrentAt, readAt) })
        assertTrue(rows.all { it.fetchedAt == now - 8 * hourMs && it.confirmedAt == now })
        assertEquals("the settled pick and history still say 8 h ago", setOf(now - 8 * hourMs), rows.map { it.madeAt }.toSet())
    }

    @Test
    fun `without the confirmation the same hours fade, as before`() {
        val (_, rows) = fetchThenSkip(confirm = false)
        val readAt = now + 2 * hourMs
        val started = rows.filter { it.dateTime < readAt }
        assertEquals(started.map { it.dateTime }.toSet(), StaleForecastSpans.staleHourStarts(started, readAt))
    }

    @Test
    fun `a v43 database gains the column and keeps its rows`() {
        DesktopWeatherDatabase(path).initialize()
        DriverManager.getConnection("jdbc:sqlite:$path").use { conn ->
            conn.createStatement().use { st ->
                st.execute(
                    "INSERT INTO hourly_forecasts (dateTime, locationLat, locationLon, temperature, condition, source, " +
                        "timestampToGroupPredictions, precipProbability, fetchedAt) VALUES ($now, $lat, $lon, 50.0, 'Cloudy', '$google', 1, 40, 1)",
                )
                st.execute("ALTER TABLE hourly_forecasts DROP COLUMN ${DesktopWeatherDatabase.HOURLY_CONFIRMED_AT_COLUMN}")
                st.execute("PRAGMA user_version = 43")
            }
        }

        DesktopWeatherDatabase(path).initialize()

        DriverManager.getConnection("jdbc:sqlite:$path").use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery("PRAGMA user_version").use { assertEquals(DesktopWeatherDatabase.SCHEMA_VERSION, it.getInt(1)) }
                st.executeQuery("SELECT precipProbability, confirmedAt FROM hourly_forecasts").use {
                    assertTrue(it.next())
                    assertEquals(40, it.getInt(1))
                    it.getLong(2); assertTrue("old rows carry no confirmation", it.wasNull())
                }
            }
        }
    }
}
