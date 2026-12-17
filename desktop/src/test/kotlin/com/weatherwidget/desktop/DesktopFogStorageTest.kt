package com.weatherwidget.desktop

import com.weatherwidget.data.local.desktop.DesktopObservationEntity
import com.weatherwidget.data.local.desktop.DesktopWeatherDao
import com.weatherwidget.data.local.desktop.DesktopWeatherDatabase
import com.weatherwidget.data.local.desktop.toReading
import com.weatherwidget.data.model.DailyForecast
import com.weatherwidget.data.model.DailyHistory
import com.weatherwidget.data.model.StationType
import com.weatherwidget.shared.actuals.DailyBlendRecomputeRun
import com.weatherwidget.shared.actuals.InMemoryReducedSignatureStore
import com.weatherwidget.shared.fog.FogLevel
import com.weatherwidget.shared.fog.FogOpacity
import com.weatherwidget.shared.fog.FogPatch
import com.weatherwidget.shared.fog.MorningFog
import com.weatherwidget.shared.fog.ObservedMorningFog
import com.weatherwidget.test.category.ShortDuration
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.nio.file.Files
import java.sql.DriverManager
import java.time.LocalDate
import java.time.ZoneId

/**
 * The fog columns on real SQLite (plans/261111-daily-bar-morning-fog.md): forecast fog round-trips
 * through the daily write, observed fog through `daily_history` and the blend's conditional update,
 * and a v37 database gains the columns without losing its rows.
 */
@Category(ShortDuration::class)
class DesktopFogStorageTest {
    private val path = Files.createTempFile("weather-fog-test", ".db")
    private val lat = 37.417
    private val lon = -122.089

    @After
    fun tearDown() {
        Files.deleteIfExists(path)
    }

    @Test
    fun `forecast fog round-trips on the daily row`() {
        val dao = DesktopWeatherDao(DesktopWeatherDatabase(path).apply { initialize() })
        val today = LocalDate.now()
        val fog = MorningFog(FogLevel.LIGHT, topTempF = 56.9f, visibilityMi = 0.06f)
        dao.upsertForecasts(
            lat, lon, "OPEN_METEO",
            listOf(
                DailyForecast(today.plusDays(1).toString(), 70.9f, 52.8f, "Light Fog", source = "OPEN_METEO")
                    .let { it.withHourlySummary(it.hourlySummary.copy(fog = fog)) },
                DailyForecast(today.plusDays(2).toString(), 71f, 52f, "Clear", source = "OPEN_METEO")
                    .let { it.withHourlySummary(it.hourlySummary.copy(fog = MorningFog.NONE)) },
            ),
        )
        val rows = dao.getDailyForecasts(lat, lon, "OPEN_METEO").associateBy { it.date }
        println("rows=${rows.mapValues { it.value.hourlySummary.fog }}")
        assertEquals(fog, rows.getValue(today.plusDays(1).toString()).hourlySummary.fog)
        assertEquals(MorningFog.NONE, rows.getValue(today.plusDays(2).toString()).hourlySummary.fog)
    }

    @Test
    fun `observed fog round-trips and the blend update writes it`() {
        val dao = DesktopWeatherDao(DesktopWeatherDatabase(path).apply { initialize() })
        val date = LocalDate.of(2026, 11, 9).toEpochDay() * 86_400_000L
        val row = DailyHistory(date, "NWS", lat, lon, 69.8f, 49.8f, "Fog", updatedAt = 1_000L)
        dao.upsertDailyHistory(listOf(row))
        assertNull(dao.getExtremesInRange(date, date, lat, lon).single().observedFog)

        val dense = MorningFog(FogLevel.DENSE, topTempF = 59f, visibilityMi = 0.125f)
        assertEquals(1, dao.updateBlendIfUnchanged(row.withObservedFog(dense), newUpdatedAt = 2_000L, expectedUpdatedAt = 1_000L))
        val stored = dao.getExtremesInRange(date, date, lat, lon).single()
        assertEquals(dense, stored.observedFog)
        assertEquals(49.8f, stored.computedLowTemp)
    }

    @Test
    fun `a v37 database gains the fog columns and keeps its rows`() {
        DesktopWeatherDatabase(path).initialize()
        // Rewind to v37: drop the fog columns (rebuild without them) and set the old version.
        DriverManager.getConnection("jdbc:sqlite:$path").use { conn ->
            conn.createStatement().use { st ->
                st.execute(
                    "INSERT INTO daily_history (date, source, locationLat, locationLon, computedHighTemp, computedLowTemp, condition, updatedAt) " +
                        "VALUES (1794355200000, 'NWS', $lat, $lon, 70.0, 52.0, 'Clear', 1)",
                )
                DesktopWeatherDatabase.DAILY_HISTORY_FOG_COLUMNS.forEach { (c, _) -> st.execute("ALTER TABLE daily_history DROP COLUMN $c") }
                DesktopWeatherDatabase.FORECAST_FOG_COLUMNS.forEach { (c, _) -> st.execute("ALTER TABLE forecasts DROP COLUMN $c") }
                st.execute("ALTER TABLE hourly_forecasts DROP COLUMN ${DesktopWeatherDatabase.HOURLY_VISIBILITY_COLUMN}")
                st.execute("PRAGMA user_version = 37")
            }
        }

        val dao = DesktopWeatherDao(DesktopWeatherDatabase(path).apply { initialize() })

        DriverManager.getConnection("jdbc:sqlite:$path").use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery("PRAGMA user_version").use { assertEquals(DesktopWeatherDatabase.SCHEMA_VERSION, it.getInt(1)) }
                val columns = mutableSetOf<String>()
                st.executeQuery("PRAGMA table_info(forecasts)").use { while (it.next()) columns += it.getString("name") }
                st.executeQuery("PRAGMA table_info(daily_history)").use { while (it.next()) columns += it.getString("name") }
                st.executeQuery("PRAGMA table_info(hourly_forecasts)").use { while (it.next()) columns += "hourly." + it.getString("name") }
                assertTrue(columns.containsAll(listOf("fogLevel", "fogTopTemp", "fogVisibilityMi", "observedFogLevel", "observedFogTopTemp", "observedFogVisibilityMi", "hourly.visibilityMi")))
            }
        }
        val kept = dao.getExtremesInRange(1794355200000L, 1794355200000L, lat, lon).single()
        assertEquals(52f, kept.computedLowTemp)
        assertNull(kept.observedFog)
    }

    @Test
    fun `hourly visibility round-trips so today's fog ahead keeps the provider's number`() {
        val dao = DesktopWeatherDao(DesktopWeatherDatabase(path).apply { initialize() })
        val hour = 3_600_000L
        val start = (System.currentTimeMillis() / hour) * hour
        dao.upsertHourlyForecasts(
            lat, lon, "OPEN_METEO",
            listOf(
                com.weatherwidget.data.model.HourlyForecast(start, 53.2f, "Light Fog", source = "OPEN_METEO", fetchedAt = start, visibilityMi = 0f),
                com.weatherwidget.data.model.HourlyForecast(start + hour, 55f, "Light Fog", source = "OPEN_METEO", fetchedAt = start, visibilityMi = 0.06f),
            ),
        )
        val read = dao.getHourlyWithHistory(lat, lon, "OPEN_METEO", start, start + hour, nowMs = start)
        println("read=${read.map { it.dateTime to it.visibilityMi }}")
        assertEquals(listOf(0f, 0.06f), read.sortedBy { it.dateTime }.map { it.visibilityMi })
    }

    /** plans/261112-observed-no-fog-vetoes-forecast.md: pre-dawn fog draws petite, so the flag is stored. */
    @Test
    fun `pre-dawn flag round-trips on the daily row, daily_history and the blend update`() {
        val dao = DesktopWeatherDao(DesktopWeatherDatabase(path).apply { initialize() })
        val today = LocalDate.now()
        val dawn = MorningFog(FogLevel.DENSE, topTempF = 52f, visibilityMi = 0.24f, predawn = true)
        val daylight = dawn.copy(predawn = false)
        dao.upsertForecasts(
            lat, lon, "NWS",
            listOf(
                DailyForecast(today.plusDays(1).toString(), 72f, 52f, "Mostly Sunny", source = "NWS")
                    .let { it.withHourlySummary(it.hourlySummary.copy(fog = dawn)) },
                DailyForecast(today.plusDays(2).toString(), 72f, 52f, "Mostly Sunny", source = "NWS")
                    .let { it.withHourlySummary(it.hourlySummary.copy(fog = daylight)) },
            ),
        )
        val rows = dao.getDailyForecasts(lat, lon, "NWS").associateBy { it.date }
        println("rows=${rows.mapValues { it.value.hourlySummary.fog }}")
        assertEquals(dawn, rows.getValue(today.plusDays(1).toString()).hourlySummary.fog)
        assertEquals(daylight, rows.getValue(today.plusDays(2).toString()).hourlySummary.fog)

        val date = LocalDate.of(2026, 11, 12).toEpochDay() * 86_400_000L
        val row = DailyHistory(date, "NWS", lat, lon, null, 50f, "Clear", updatedAt = 1_000L).withObservedFog(daylight)
        dao.upsertDailyHistory(listOf(row))
        assertEquals(daylight, dao.getExtremesInRange(date, date, lat, lon).single().observedFog)
        assertEquals(1, dao.updateBlendIfUnchanged(row.withObservedFog(dawn), newUpdatedAt = 2_000L, expectedUpdatedAt = 1_000L))
        assertEquals(dawn, dao.getExtremesInRange(date, date, lat, lon).single().observedFog)
    }

    @Test
    fun `a v39 database gains the pre-dawn columns and keeps its fog`() {
        DesktopWeatherDatabase(path).initialize()
        DriverManager.getConnection("jdbc:sqlite:$path").use { conn ->
            conn.createStatement().use { st ->
                st.execute(
                    "INSERT INTO daily_history (date, source, locationLat, locationLon, computedHighTemp, computedLowTemp, condition, updatedAt, " +
                        "observedFogLevel, observedFogTopTemp, observedFogVisibilityMi) " +
                        "VALUES (1794441600000, 'NWS', $lat, $lon, 70.0, 50.0, 'Clear', 1, 3, 53.0, 0.5)",
                )
                st.execute("ALTER TABLE daily_history DROP COLUMN ${DesktopWeatherDatabase.DAILY_HISTORY_FOG_PREDAWN_COLUMN}")
                st.execute("ALTER TABLE forecasts DROP COLUMN ${DesktopWeatherDatabase.FORECAST_FOG_PREDAWN_COLUMN}")
                st.execute("PRAGMA user_version = 39")
            }
        }

        val dao = DesktopWeatherDao(DesktopWeatherDatabase(path).apply { initialize() })

        DriverManager.getConnection("jdbc:sqlite:$path").use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery("PRAGMA user_version").use { assertEquals(DesktopWeatherDatabase.SCHEMA_VERSION, it.getInt(1)) }
                val columns = mutableSetOf<String>()
                st.executeQuery("PRAGMA table_info(forecasts)").use { while (it.next()) columns += it.getString("name") }
                st.executeQuery("PRAGMA table_info(daily_history)").use { while (it.next()) columns += it.getString("name") }
                assertTrue(columns.containsAll(listOf("fogPredawn", "observedFogPredawn")))
            }
        }
        // The old row's fog is kept and reads as daylight fog (the size it drew at before).
        val kept = dao.getExtremesInRange(1794441600000L, 1794441600000L, lat, lon).single().observedFog!!
        println("kept=$kept")
        assertEquals(FogLevel.FOG, kept.level)
        assertEquals(false, kept.predawn)
    }

    /** End-to-end real SQLite + DailyBlendRecomputeRun + FogPatch for 200 m, 100 m, and 30 m KNUQ METARs. */
    @Test
    fun `recompute and FogPatch distinguish 200 m OVC002, 100 m VV001, and 30 m VV000 end to end`() = runBlocking {
        val dao = DesktopWeatherDao(DesktopWeatherDatabase(path).apply { initialize() })
        val zone = ZoneId.of("America/Los_Angeles")
        val day200 = LocalDate.of(2026, 12, 12)
        val day100 = LocalDate.of(2026, 12, 13)
        val day30 = LocalDate.of(2026, 12, 14)
        val nowMs = LocalDate.of(2026, 12, 15).atTime(9, 0).atZone(zone).toInstant().toEpochMilli()

        fun obs(day: LocalDate, h: Int, m: Int, tempF: Float, raw: String) = DesktopObservationEntity(
            stationId = "KNUQ",
            stationName = "Moffett",
            timestamp = day.atTime(h, m).atZone(zone).toInstant().toEpochMilli(),
            temperature = tempF,
            condition = "Fog",
            locationLat = lat,
            locationLon = lon,
            distanceKm = 3.8f,
            stationType = StationType.OFFICIAL,
            fetchedAt = nowMs,
            api = "NWS",
            isMetar = true,
            rawMetar = raw,
        )

        dao.upsertObservations(
            listOf(
                obs(day200, 7, 35, 48f, "KNUQ 121535Z AUTO 00000KT 1/4SM FG OVC003 09/09 A3021 RMK AO2"),
                obs(day200, 7, 55, 48f, "KNUQ 121555Z AUTO 36006KT M1/4SM FG OVC002 09/09 A3023 RMK AO2"),
                obs(day200, 10, 55, 62f, "KNUQ 121855Z AUTO 00000KT 10SM CLR 17/10 A3023 RMK AO2"),

                obs(day100, 7, 35, 48f, "KNUQ 131535Z AUTO 00000KT 1/4SM FG OVC002 09/09 A3021 RMK AO2"),
                obs(day100, 7, 55, 48f, "KNUQ 131555Z AUTO 00000KT M1/4SM FG VV001 09/09 A3023 RMK AO2"),
                obs(day100, 10, 55, 62f, "KNUQ 131855Z AUTO 00000KT 10SM CLR 17/10 A3023 RMK AO2"),

                obs(day30, 7, 35, 48f, "KNUQ 141535Z AUTO 00000KT M1/4SM FG VV001 09/09 A3021 RMK AO2"),
                obs(day30, 7, 55, 48f, "KNUQ 141555Z AUTO 00000KT M1/4SM FG VV000 09/09 A3023 RMK AO2"),
                obs(day30, 10, 55, 62f, "KNUQ 141855Z AUTO 00000KT 10SM CLR 17/10 A3023 RMK AO2"),
            ),
        )

        val host = DesktopDailyBlendRecomputeHost(
            weatherDao = dao,
            lat = lat,
            lon = lon,
            personalStationWeight = 0.35,
            signatures = InMemoryReducedSignatureStore(),
        )
        DailyBlendRecomputeRun.range(host, day200, day30, nowMs, zone, force = true)

        val byDate = dao.getExtremesInRange(
            day200.toEpochDay() * 86_400_000L,
            day30.toEpochDay() * 86_400_000L,
            lat,
            lon,
        ).filter { it.source == "NWS" }.associateBy { it.date }

        val fog200 = byDate.getValue(day200.toEpochDay() * 86_400_000L).observedFog!!
        val fog100 = byDate.getValue(day100.toEpochDay() * 86_400_000L).observedFog!!
        val fog30 = byDate.getValue(day30.toEpochDay() * 86_400_000L).observedFog!!
        println("stored fogs: 200m=$fog200, 100m=$fog100, 30m=$fog30")

        assertEquals(0.125f, fog200.visibilityMi!!, 0f)
        assertEquals(ObservedMorningFog.VV001_VISIBILITY_MI, fog100.visibilityMi!!, 0f)
        assertEquals(ObservedMorningFog.VV000_VISIBILITY_MI, fog30.visibilityMi!!, 0f)

        val yAt: (Float) -> Float = { t -> (80f - t) * 20f }
        fun plan(f: MorningFog) = FogPatch.plan(f, lowTempF = 48f, highTempF = 68f, yAt = yAt, centerX = 100f, columnWidth = 60f, inkRadius = 4.5f)
        fun combinedAlpha(ovals: List<FogPatch.Oval>) =
            1f - ovals.fold(1f) { clear, o -> clear * (1f - (o.argb ushr 24) / 255f) }

        val o200 = plan(fog200)
        val o100 = plan(fog100)
        val o30 = plan(fog30)
        assertEquals(0.65f, combinedAlpha(o200), 0.006f)
        assertEquals(0.78f, combinedAlpha(o100), 0.006f)
        assertEquals(0.90f, combinedAlpha(o30), 0.004f)
        val w200 = o200.first().right - o200.first().left
        val w100 = o100.first().right - o100.first().left
        val w30 = o30.first().right - o30.first().left
        assertTrue("width increases 200m < 100m < 30m: $w200 / $w100 / $w30", w200 < w100 && w100 < w30)
        assertEquals(60f * FogPatch.WIDTH_FRACTION, w30, 0.01f)
        // Observed clear timestamps round-tripped through recompute and SQLite.
        val expectedCleared200 = day200.atTime(10, 55).atZone(zone).toInstant().toEpochMilli()
        assertEquals(expectedCleared200, fog200.clearedAtMs)
    }

    /** v46 -> v47 migration + end-to-end DaySourceComparison conditional dense Fog column & observed note on real SQLite. */
    @Test
    fun `v46 migrates to v47 and DaySourceComparison loads dense fog lift times from real SQLite`() = runBlocking {
        DesktopWeatherDatabase(path).initialize()
        DriverManager.getConnection("jdbc:sqlite:$path").use { conn ->
            conn.createStatement().use { st ->
                st.execute("ALTER TABLE forecasts DROP COLUMN ${DesktopWeatherDatabase.FORECAST_FOG_CLEARED_AT_COLUMN}")
                st.execute("ALTER TABLE daily_history DROP COLUMN ${DesktopWeatherDatabase.DAILY_HISTORY_FOG_CLEARED_AT_COLUMN}")
                st.execute("PRAGMA user_version = 46")
            }
        }
        val dao = DesktopWeatherDao(DesktopWeatherDatabase(path).apply { initialize() })
        DriverManager.getConnection("jdbc:sqlite:$path").use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery("PRAGMA user_version").use { assertEquals(DesktopWeatherDatabase.SCHEMA_VERSION, it.getInt(1)) }
            }
        }

        val zone = ZoneId.of("America/Los_Angeles")
        val day = LocalDate.of(2026, 12, 15)
        val nowLocal = day.atTime(8, 30)
        val nowMs = nowLocal.atZone(zone).toInstant().toEpochMilli()
        val clear11 = day.atTime(11, 0).atZone(zone).toInstant().toEpochMilli()
        val obsClear = day.atTime(10, 35).atZone(zone).toInstant().toEpochMilli()

        val omFog = MorningFog(FogLevel.DENSE, topTempF = 52.4f, visibilityMi = 0.0621f, predawn = false, clearedAtMs = clear11)
        val nwsFog = MorningFog(FogLevel.FOG, topTempF = 55f, visibilityMi = 0.5f, predawn = false, clearedAtMs = clear11)
        dao.upsertForecasts(
            lat, lon, "OPEN_METEO",
            listOf(
                DailyForecast(day.toString(), 60f, 44f, "Light Fog", source = "OPEN_METEO")
                    .let { it.withHourlySummary(it.hourlySummary.copy(fog = omFog)) },
            ),
            nowMs = nowMs,
        )
        dao.upsertForecasts(
            lat, lon, "NWS",
            listOf(
                DailyForecast(day.toString(), 61f, 44f, "Areas Of Fog", source = "NWS")
                    .let { it.withHourlySummary(it.hourlySummary.copy(fog = nwsFog)) },
            ),
            nowMs = nowMs,
        )
        val obsFog = MorningFog(FogLevel.DENSE, topTempF = 52f, visibilityMi = 0.125f, predawn = false, clearedAtMs = obsClear)
        dao.upsertDailyHistory(
            listOf(
                DailyHistory(day.toEpochDay() * 86_400_000L, "OPEN_METEO", lat, lon, 60f, 44f, "Fog", updatedAt = nowMs).withObservedFog(obsFog),
                DailyHistory(day.toEpochDay() * 86_400_000L, "NWS", lat, lon, 60f, 44f, "Fog", updatedAt = nowMs).withObservedFog(obsFog),
            ),
        )

        val host = DesktopDaySourceComparisonHost(
            dao = dao,
            sources = listOf(com.weatherwidget.data.model.WeatherSource.OPEN_METEO, com.weatherwidget.data.model.WeatherSource.NWS),
        )
        val rows = com.weatherwidget.shared.graph.DaySourceComparison.load(host, day, lat, lon, nowLocal, zone, use24HourClock = false)
        val bySrc = rows.associateBy { it.source.id }
        println("comparison rows=${rows.map { "${it.source.id}:${it.denseFogLabel}" }}")
        // Open-Meteo had DENSE fog (100m ->11a); NWS only had FOG (0.5 mi) so stays null under dense-only gate.
        assertEquals("100m →11a", bySrc.getValue("OPEN_METEO").denseFogLabel)
        assertNull(bySrc.getValue("NWS").denseFogLabel)
        val obsSummary = com.weatherwidget.shared.graph.DaySourceComparison.observedDenseFogSummary(rows)!!
        assertEquals("200m", obsSummary.visibilityText)
        assertEquals("10:35a", obsSummary.clearedTimeText)
    }

    @Test
    fun `live clear KNUQ SQLite pipeline vetoes TomorrowIO elapsed dense fog, damps OpenMeteo Today ellipse, and scales HourlyFogBand`() {
        val dao = DesktopWeatherDao(DesktopWeatherDatabase(path).apply { initialize() })
        val zone = ZoneId.of("America/Los_Angeles")
        val day = LocalDate.of(2026, 12, 16)
        fun at(h: Int, m: Int = 0) = day.atTime(h, m).atZone(zone).toInstant().toEpochMilli()
        val nowLocal = day.atTime(6, 40)
        val nowMs = at(6, 40)

        fun metarEntity(h: Int, m: Int, tempF: Float, cond: String, raw: String) = DesktopObservationEntity(
            stationId = "KNUQ",
            stationName = "KNUQ",
            timestamp = at(h, m),
            temperature = tempF,
            condition = cond,
            locationLat = lat,
            locationLon = lon,
            distanceKm = 3.8f,
            stationType = StationType.OFFICIAL,
            fetchedAt = nowMs,
            api = "NWS",
            isMetar = true,
            rawMetar = raw,
        )

        // Store KNUQ METARs: overnight 2.5SM BR mist (cleared 03:35) and fresh 06:15 8SM CLR.
        dao.upsertObservations(
            listOf(
                metarEntity(0, 15, 44.6f, "Fog/Mist", "KNUQ 160815Z AUTO 00000KT 2 1/2SM BR CLR 07/07 A3013 RMK AO2"),
                metarEntity(0, 35, 42.8f, "Fog/Mist", "KNUQ 160835Z AUTO 00000KT 2 1/2SM BR CLR 06/06 A3013 RMK AO2"),
                metarEntity(3, 35, 39.2f, "Clear", "KNUQ 161135Z AUTO 00000KT 8SM CLR 04/04 A3015 RMK AO2"),
                metarEntity(6, 15, 37.4f, "Clear", "KNUQ 161415Z AUTO 00000KT 8SM CLR 03/03 A3016 RMK AO2"),
            ),
        )
        val obs = dao.getObservationsInRange(at(0, 0), at(7, 0), lat, lon).map { it.toReading() }
        val observedFog = ObservedMorningFog.forDate(obs, day, zone, nowMs)!!
        assertEquals(FogLevel.LIGHT, observedFog.level)
        assertEquals(2.5f, observedFog.visibilityMi!!, 0.01f)

        val omHourly = listOf(
            com.weatherwidget.data.model.HourlyForecast(at(6), 39.3f, "Light Fog", source = "OPEN_METEO", locationLat = lat, locationLon = lon, visibilityMi = 0.0621f, fetchedAt = nowMs),
            com.weatherwidget.data.model.HourlyForecast(at(7), 39.4f, "Light Fog", source = "OPEN_METEO", locationLat = lat, locationLon = lon, visibilityMi = 0.0621f, fetchedAt = nowMs),
            com.weatherwidget.data.model.HourlyForecast(at(8), 40.1f, "Light Fog", source = "OPEN_METEO", locationLat = lat, locationLon = lon, visibilityMi = 0.0f, fetchedAt = nowMs),
            com.weatherwidget.data.model.HourlyForecast(at(9), 41.6f, "Light Fog", source = "OPEN_METEO", locationLat = lat, locationLon = lon, visibilityMi = 0.0621f, fetchedAt = nowMs),
            com.weatherwidget.data.model.HourlyForecast(at(11), 48.3f, "Overcast", source = "OPEN_METEO", locationLat = lat, locationLon = lon, visibilityMi = 7.58f, fetchedAt = nowMs),
        )
        val tomHourly = listOf(
            com.weatherwidget.data.model.HourlyForecast(at(3), 42.1f, "Fog", source = "TOMORROW_IO", locationLat = lat, locationLon = lon, visibilityMi = 0.0f, fetchedAt = nowMs),
            com.weatherwidget.data.model.HourlyForecast(at(4), 43.2f, "Fog", source = "TOMORROW_IO", locationLat = lat, locationLon = lon, visibilityMi = 0.0f, fetchedAt = nowMs),
            com.weatherwidget.data.model.HourlyForecast(at(5), 43.3f, "Fog", source = "TOMORROW_IO", locationLat = lat, locationLon = lon, visibilityMi = 0.1f, fetchedAt = nowMs),
            com.weatherwidget.data.model.HourlyForecast(at(6), 41.9f, "Fog", source = "TOMORROW_IO", locationLat = lat, locationLon = lon, visibilityMi = 1.7f, fetchedAt = nowMs),
            com.weatherwidget.data.model.HourlyForecast(at(7), 40.7f, "Cloudy", source = "TOMORROW_IO", locationLat = lat, locationLon = lon, visibilityMi = 8.7f, fetchedAt = nowMs),
        )
        dao.upsertHourlyForecasts(lat, lon, "OPEN_METEO", omHourly)
        dao.upsertHourlyForecasts(lat, lon, "TOMORROW_IO", tomHourly)

        val omDaily = DailyForecast(day.toString(), 56.8f, 38.4f, "Light Fog", source = "OPEN_METEO")
            .let { it.withHourlySummary(it.hourlySummary.copy(fog = MorningFog(FogLevel.DENSE, 46.25f, 0.0f, predawn = false, clearedAtMs = at(11)))) }
        val tomDaily = DailyForecast(day.toString(), 58.2f, 40.7f, "Cloudy", source = "TOMORROW_IO")
            .let { it.withHourlySummary(it.hourlySummary.copy(fog = MorningFog(FogLevel.DENSE, 42.6f, 0.0f, predawn = true, clearedAtMs = at(6)))) }
        dao.upsertForecasts(lat, lon, "OPEN_METEO", listOf(omDaily), nowMs)
        dao.upsertForecasts(lat, lon, "TOMORROW_IO", listOf(tomDaily), nowMs)
        val histOm = DailyHistory(day.toEpochDay() * 86_400_000L, "OPEN_METEO", lat, lon, 56f, 37.3f, "Clear", updatedAt = nowMs).withObservedFog(observedFog)
        val histTom = histOm.copy(source = "TOMORROW_IO")
        dao.upsertDailyHistory(listOf(histOm, histTom))

        val loadedOmHourly = dao.getHourlyWithHistory(lat, lon, "OPEN_METEO", at(0), at(13), nowMs)
        val loadedTomHourly = dao.getHourlyWithHistory(lat, lon, "TOMORROW_IO", at(0), at(13), nowMs)
        val loadedOmDaily = dao.getDailyForecasts(lat, lon, "OPEN_METEO").single()
        val loadedTomDaily = dao.getDailyForecasts(lat, lon, "TOMORROW_IO").single()

        // 1. Tomorrow.io elapsed 03-05 dense fog is vetoed by KNUQ's METAR light-mist history.
        val tomCol = com.weatherwidget.shared.daily.DailyColumnBuilder.build(
            date = day, label = "Today", today = day, now = nowLocal, forecast = loadedTomDaily,
            actual = histTom, snapshots = emptyList(), hourly = loadedTomHourly, currentTemp = 37.4f,
            displaySourceId = "TOMORROW_IO", centerLat = lat, centerLon = lon, observations = obs,
        )
        assertEquals(FogLevel.LIGHT, tomCol.fog!!.level)

        // 2. Open-Meteo Today ellipse is damped by KNUQ 06:15 8SM CLR contradicting 06:00 100 m,
        //    floored at observed 2.5 SM mist's own opacity so damping never undercuts observed mist.
        val omCol = com.weatherwidget.shared.daily.DailyColumnBuilder.build(
            date = day, label = "Today", today = day, now = nowLocal, forecast = loadedOmDaily,
            actual = histOm, snapshots = emptyList(), hourly = loadedOmHourly, currentTemp = 37.4f,
            displaySourceId = "OPEN_METEO", centerLat = lat, centerLon = lon, observations = obs,
        )
        val expectedOmScale = maxOf(
            com.weatherwidget.shared.fog.LiveFogContradiction.DENSE_CONTRADICTION_DAMPING,
            com.weatherwidget.shared.fog.FogOpacity.alpha(observedFog) / com.weatherwidget.shared.fog.FogOpacity.MAX_ALPHA,
        )
        assertEquals(expectedOmScale, omCol.fog!!.alphaScale, 0.001f)

        // 3. HourlyFogBand suppresses busted 06:00, damps 07-09, and swells taller at 08:00 (0 m).
        val spans = com.weatherwidget.shared.fog.HourlyFogBand.spans(
            hourly = loadedOmHourly, observations = obs, displaySourceId = "OPEN_METEO",
            windowStartMs = at(4), windowEndMs = at(13), nowMs = nowMs, zone = zone,
        )
        assertEquals(1, spans.size)
        assertEquals(at(7), spans.single().startMs)
        assertEquals(at(10), spans.single().endMs)
        assertEquals(com.weatherwidget.shared.fog.LiveFogContradiction.DENSE_CONTRADICTION_DAMPING, spans.single().alphaScale, 0.001f)
    }

    @Test
    fun `SQLite end-to-end Open-Meteo own actuals preserves dense morning fog when NWS METARs coexist in observations`() {
        val dao = DesktopWeatherDao(DesktopWeatherDatabase(path).apply { initialize() })
        val zone = ZoneId.of("America/Los_Angeles")
        val day = LocalDate.of(2026, 12, 17)
        fun at(h: Int, m: Int = 0) = day.atTime(h, m).atZone(zone).toInstant().toEpochMilli()
        val nowLocal = day.atTime(8, 28)
        val nowMs = at(8, 28)
        val preHourFetchMs = at(5, 2)
        val liveFetchMs = at(8, 21)

        dao.upsertObservations(
            listOf(
                DesktopObservationEntity(
                    stationId = "KNUQ", stationName = "KNUQ", timestamp = at(8, 15), temperature = 44.6f,
                    condition = "Overcast", locationLat = lat, locationLon = lon, distanceKm = 3.8f,
                    stationType = StationType.OFFICIAL, fetchedAt = nowMs,
                    api = "NWS", isMetar = true,
                    rawMetar = "KNUQ 171615Z AUTO 00000KT 7SM OVC007 07/07 A3029 RMK AO2",
                ),
                DesktopObservationEntity(
                    stationId = "OPEN_METEO_MAIN", stationName = "Open-Meteo", timestamp = at(7, 30), temperature = 42.5f,
                    condition = "Light Fog", locationLat = lat, locationLon = lon, distanceKm = 0f,
                    stationType = StationType.OFFICIAL, fetchedAt = nowMs,
                    api = "OPEN_METEO", isMetar = false, rawMetar = null,
                ),
                DesktopObservationEntity(
                    stationId = "OPEN_METEO_MAIN", stationName = "Open-Meteo", timestamp = at(8, 0), temperature = 43.2f,
                    condition = "Light Fog", locationLat = lat, locationLon = lon, distanceKm = 0f,
                    stationType = StationType.OFFICIAL, fetchedAt = nowMs,
                    api = "OPEN_METEO", isMetar = false, rawMetar = null,
                ),
                DesktopObservationEntity(
                    stationId = "OPEN_METEO_MAIN", stationName = "Open-Meteo", timestamp = at(8, 15), temperature = 43.8f,
                    condition = "Overcast", locationLat = lat, locationLon = lon, distanceKm = 0f,
                    stationType = StationType.OFFICIAL, fetchedAt = nowMs,
                    api = "OPEN_METEO", isMetar = false, rawMetar = null,
                ),
            ),
        )
        val allObs = dao.getObservationsInRange(at(0, 0), at(9, 0), lat, lon).map { it.toReading() }
        val omObservedFog = ObservedMorningFog.forDate(allObs.filter { it.api == "OPEN_METEO" }, day, zone, nowMs)!!
        assertEquals(FogLevel.LIGHT, omObservedFog.level)
        assertEquals(FogLevel.standInVisibility(FogLevel.LIGHT), omObservedFog.visibilityMi)

        // Pre-hour fetch had clear 08:00; 08:21 fetch updated 06-08 to dense fog and stored the daily fog summary.
        dao.upsertHourlyForecasts(
            lat, lon, "OPEN_METEO",
            listOf(
                com.weatherwidget.data.model.HourlyForecast(at(8), 41.1f, "Clear", source = "OPEN_METEO", locationLat = lat, locationLon = lon, visibilityMi = 9.445f, fetchedAt = preHourFetchMs),
                com.weatherwidget.data.model.HourlyForecast(at(9), 46.0f, "Overcast", source = "OPEN_METEO", locationLat = lat, locationLon = lon, visibilityMi = 7.581f, fetchedAt = liveFetchMs),
                com.weatherwidget.data.model.HourlyForecast(at(10), 49.7f, "Partly Cloudy", source = "OPEN_METEO", locationLat = lat, locationLon = lon, visibilityMi = 7.581f, fetchedAt = liveFetchMs),
                com.weatherwidget.data.model.HourlyForecast(at(11), 52.9f, "Partly Cloudy", source = "OPEN_METEO", locationLat = lat, locationLon = lon, visibilityMi = 7.705f, fetchedAt = liveFetchMs),
            ),
        )
        val omDaily = DailyForecast(day.toString(), 57.5f, 39.7f, "Light Fog", source = "OPEN_METEO")
            .let { it.withHourlySummary(it.hourlySummary.copy(fog = MorningFog(FogLevel.DENSE, 44.6f, 0.124f, predawn = false, clearedAtMs = at(9)))) }
        dao.upsertForecasts(lat, lon, "OPEN_METEO", listOf(omDaily), liveFetchMs)
        val histOm = DailyHistory(day.toEpochDay() * 86_400_000L, "OPEN_METEO", lat, lon, 57.5f, 40.0f, "Light Fog", updatedAt = nowMs)
            .withObservedFog(omObservedFog)
        dao.upsertDailyHistory(listOf(histOm))

        val loadedHourly = dao.getHourlyWithHistory(lat, lon, "OPEN_METEO", at(0), at(13), nowMs)
        val loadedDaily = dao.getDailyForecasts(lat, lon, "OPEN_METEO").single()

        val col = com.weatherwidget.shared.daily.DailyColumnBuilder.build(
            date = day, label = "Today", today = day, now = nowLocal, forecast = loadedDaily,
            actual = histOm, snapshots = emptyList(), hourly = loadedHourly, currentTemp = 44.8f,
            displaySourceId = "OPEN_METEO", centerLat = lat, centerLon = lon, observations = allObs,
        )
        println("DesktopFogStorageTest Open-Meteo own actuals + KNUQ in pool: fog=${col.fog}")
        assertEquals(FogLevel.DENSE, col.fog!!.level)
        assertEquals(0.124f, col.fog!!.visibilityMi!!, 0.001f)
        assertEquals(1f, col.fog!!.alphaScale, 0f)
    }

    /**
     * End-to-end real SQLite + DailyBlendRecomputeRun + DailyColumnBuilder + HourlyFogBand for the
     * 2026-12-17 10:05 AM scenario: KNUQ low overcast (OVC005/OVC004) + KPAO 5SM BR keeps Today's
     * NWS daily bar light-fog ellipse visible past 10 AM while HourlyFogBand stays empty
     * (plans/261217-low-overcast-fog-corroboration-and-lift.md).
     */
    @Test
    fun `dec 17 low overcast plus KPAO BR persists light observed fog and keeps Today bar ellipse after 10am`() = runBlocking {
        val dao = DesktopWeatherDao(DesktopWeatherDatabase(path).apply { initialize() })
        val zone = ZoneId.of("America/Los_Angeles")
        val day = LocalDate.of(2026, 12, 17)
        fun at(h: Int, m: Int = 0) = day.atTime(h, m).atZone(zone).toInstant().toEpochMilli()
        val nowLocal = day.atTime(10, 5)
        val nowMs = at(10, 5)

        fun obs(station: String, km: Float, h: Int, m: Int, tempF: Float, raw: String) = DesktopObservationEntity(
            stationId = station,
            stationName = station,
            timestamp = at(h, m),
            temperature = tempF,
            condition = "",
            locationLat = lat,
            locationLon = lon,
            distanceKm = km,
            stationType = StationType.OFFICIAL,
            fetchedAt = nowMs,
            api = "NWS",
            isMetar = true,
            rawMetar = raw,
        )

        dao.upsertObservations(
            listOf(
                obs("KPAO", 6.1f, 7, 47, 44.6f, "KPAO 171547Z 00000KT 5SM BR BKN007 07/06 A3030"),
                obs("KNUQ", 3.8f, 7, 55, 44.6f, "KNUQ 171555Z AUTO 00000KT 7SM BKN007 OVC013 07/06 A3030 RMK AO2"),
                obs("KNUQ", 3.8f, 8, 35, 46.4f, "KNUQ 171635Z AUTO 00000KT 8SM OVC006 08/07 A3029 RMK AO2"),
                obs("KPAO", 6.1f, 8, 47, 46.4f, "KPAO 171647Z 00000KT 5SM BR OVC006 08/07 A3030"),
                obs("KNUQ", 3.8f, 9, 35, 50.0f, "KNUQ 171735Z AUTO 00000KT 8SM OVC005 10/08 A3029 RMK AO2"),
                obs("KPAO", 6.1f, 9, 47, 48.2f, "KPAO 171747Z 00000KT 5SM BR BKN008 09/08 A3030"),
                obs("KNUQ", 3.8f, 9, 55, 50.0f, "KNUQ 171755Z AUTO 00000KT 7SM OVC004 10/08 A3029 RMK AO2"),
            ),
        )
        dao.upsertHourlyForecasts(
            lat, lon, "NWS",
            listOf(
                com.weatherwidget.data.model.HourlyForecast(at(9), 48f, "Patchy Fog", source = "NWS", locationLat = lat, locationLon = lon, cloudCover = 13, visibilityMi = 5.88f, fetchedAt = at(9, 26)),
                com.weatherwidget.data.model.HourlyForecast(at(10), 54f, "Sunny", source = "NWS", locationLat = lat, locationLon = lon, cloudCover = 15, visibilityMi = 7.92f, fetchedAt = at(9, 26)),
                com.weatherwidget.data.model.HourlyForecast(at(11), 56f, "Sunny", source = "NWS", locationLat = lat, locationLon = lon, cloudCover = 22, visibilityMi = 10f, fetchedAt = at(9, 26)),
            ),
        )
        val nwsDaily = DailyForecast(day.toString(), 61f, 42f, "Patchy Fog then Sunny", source = "NWS")
            .let { it.withHourlySummary(it.hourlySummary.copy(fog = MorningFog(FogLevel.LIGHT, 51f, 5.88f, predawn = false, clearedAtMs = at(10)))) }
        dao.upsertForecasts(lat, lon, "NWS", listOf(nwsDaily), at(9, 26))

        val host = DesktopDailyBlendRecomputeHost(
            weatherDao = dao,
            lat = lat,
            lon = lon,
            personalStationWeight = 0.35,
            signatures = InMemoryReducedSignatureStore(),
        )
        DailyBlendRecomputeRun.range(host, day, day, nowMs, zone, force = true)

        val dateKey = day.toEpochDay() * 86_400_000L
        val histNws = dao.getExtremesInRange(dateKey, dateKey, lat, lon).single { it.source == "NWS" }
        val obsFog = histNws.observedFog!!
        println("dec17 persisted NWS observedFog=$obsFog")
        assertEquals(FogLevel.LIGHT, obsFog.level)
        assertEquals(5f, obsFog.visibilityMi!!, 0.01f)
        assertEquals(false, obsFog.predawn)

        val loadedObs = dao.getObservationsInRange(at(0), at(11), lat, lon).map { it.toReading() }
        val loadedHourly = dao.getHourlyWithHistory(lat, lon, "NWS", at(0), at(13), nowMs)
        val loadedDaily = dao.getDailyForecasts(lat, lon, "NWS").single()
        val col = com.weatherwidget.shared.daily.DailyColumnBuilder.build(
            date = day, label = "Today", today = day, now = nowLocal, forecast = loadedDaily,
            actual = histNws, snapshots = emptyList(), hourly = loadedHourly, currentTemp = 50f,
            displaySourceId = "NWS", centerLat = lat, centerLon = lon, observations = loadedObs,
        )
        println("dec17 Today column fog at 10:05=${col.fog} alpha=${col.fog?.let(FogOpacity::alpha)}")
        assertEquals(FogLevel.LIGHT, col.fog!!.level)
        assertTrue("Today bar mist ellipse must stay visible at 10:05", FogOpacity.alpha(col.fog!!) >= FogOpacity.MIST_MIN_ALPHA)

        val hourlySpans = com.weatherwidget.shared.fog.HourlyFogBand.spans(
            hourly = loadedHourly,
            observations = loadedObs,
            displaySourceId = "NWS",
            windowStartMs = at(6),
            windowEndMs = at(14),
            nowMs = nowMs,
            zone = zone,
        )
        assertTrue("HourlyFogBand stays off for light mist / low stratus (> 1 SM)", hourlySpans.isEmpty())
    }
}
