package com.weatherwidget.desktop

import androidx.compose.ui.res.loadXmlImageVector
import androidx.compose.ui.unit.Density
import com.weatherwidget.data.model.DailyForecast
import com.weatherwidget.data.model.ForecastSnapshot
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.RawFetch
import com.weatherwidget.data.model.ResolvedView
import com.weatherwidget.data.model.StationType
import com.weatherwidget.shared.observations.RadarNowSample
import com.weatherwidget.shared.observations.RainNow
import com.weatherwidget.shared.util.WeatherConditionResolver
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import org.xml.sax.InputSource
import java.io.File
import java.nio.file.Files
import java.time.LocalDateTime
import java.time.ZoneId

/** Desktop's rain-now header (plans/261115-header-rain-now-dots.md): the daemon's radar file and the snapshot's rows. */
@Category(ShortDuration::class)
class DesktopRainNowTest {
    private val zone = ZoneId.systemDefault()
    private val now = LocalDateTime.of(2026, 11, 15, 21, 0)
    private val nowMs = now.atZone(zone).toInstant().toEpochMilli()
    private val lat = 37.417
    private val lon = -122.089

    private fun knuq(raw: String, ageMin: Int) = ObservationReading(
        stationId = "KNUQ", stationName = "Moffett", timestamp = nowMs - ageMin * 60_000L, temperature = 54f,
        condition = "", locationLat = lat, locationLon = lon, distanceKm = 3.8f, stationType = StationType.OFFICIAL,
        api = "NWS", rawMetar = raw, isMetar = true,
    )

    private fun snapshot(observations: List<ObservationReading>) = ForecastSnapshot(
        sourceId = "NWS",
        raw = RawFetch(
            hourly = (20..23).map { h ->
                HourlyForecast(
                    dateTime = now.withHour(h).atZone(zone).toInstant().toEpochMilli(), temperature = 55f, condition = "Clear",
                    cloudCover = 0, source = "NWS", fetchedAt = 1L, locationLat = lat, locationLon = lon, precipProbability = 0,
                )
            },
            daily = listOf(DailyForecast(date = now.toLocalDate().toString(), highTemp = 60f, lowTemp = 50f, condition = "Clear")),
            rawObservations = observations,
        ),
        resolved = ResolvedView(currentTemp = 54f, currentCondition = "Clear"),
    )

    private fun store(dir: File) = FileRadarNowStore(File(dir, "radar-now.txt"))

    private fun headerIcon(snap: ForecastSnapshot, dir: File, label: String): Pair<RainNow.Now?, String?> {
        val rainNow = desktopRainNow(snap, lat, lon, nowMs, store(dir))
        val content = desktopHeaderContent(
            forecast = snap, displaySourceId = "NWS", viewMode = ViewMode.DAILY, currentTemp = 54f, deltaFromYesterday = null,
            now = now, centerTime = now, lat = lat, lon = lon, useCelsius = false, widthDp = 900, rainNow = rainNow,
        )
        println("HEADER $label rainNow=$rainNow icon=${content.iconName}")
        return rainNow to content.iconName
    }

    /** Snapshot rows → [desktopRainNow] → [desktopHeaderContent]: METAR intensity picks the drop count (plans/261203-radar-gradient-drop-count.md). */
    @Test
    fun `KNUQ drizzle, light, moderate and heavy rain draw 3, 4, 10 and 14 teardrops`() {
        val dir = Files.createTempDirectory("radar-now").toFile()
        fun header(wx: String) =
            headerIcon(snapshot(listOf(knuq("KNUQ 160455Z AUTO 33004KT 2SM $wx OVC008 12/12 A3008 RMK AO2", 5))), dir, "wx=$wx")
        assertEquals(RainNow.Now(RainNow.Level.LIGHT, 3) to "ic_weather_rain_now_3", header("-DZ"))
        assertEquals(RainNow.Now(RainNow.Level.LIGHT, 4) to "ic_weather_rain_now_4", header("-RA BR"))
        assertEquals(RainNow.Now(RainNow.Level.RAINING, 10) to "ic_weather_rain_now_10", header("RA BR"))
        assertEquals(RainNow.Now(RainNow.Level.HEAVY, 14) to "ic_weather_rain_now_14", header("+RA BR"))
    }

    /**
     * 2026-12-03 05:29–05:31: the daemon's radar file with KNUQ dry. Cyan `92,181,198` drew 1 teardrop
     * and teal `83,210,167` 10 under the old colour rule; now 2 and 4.
     */
    @Test
    fun `radar file colours draw the gradient - this morning's cyan 2, teal 4`() {
        val dir = Files.createTempDirectory("radar-now").toFile()
        val dry = snapshot(listOf(knuq("KNUQ 031315Z AUTO 00000KT 9SM BKN025 OVC029 12/10 A2996 RMK AO2", 5)))
        store(dir).write(RadarNowSample(lat, lon, nowMs - 60_000, 92, 181, 198, 255))
        assertEquals(RainNow.Now(RainNow.Level.RADAR_TRACE, 2) to "ic_weather_rain_now_2", headerIcon(dry, dir, "cyan"))
        store(dir).write(RadarNowSample(lat, lon, nowMs - 60_000, 83, 210, 167, 255))
        assertEquals(RainNow.Now(RainNow.Level.RAINING, 4) to "ic_weather_rain_now_4", headerIcon(dry, dir, "teal"))
        // A station's light rain and teal radar agree on 4; yellow radar outranks it with 10.
        val light = snapshot(listOf(knuq("KNUQ 031255Z AUTO 00000KT 8SM -RA BKN024 OVC031 12/10 A2995 RMK AO2", 5)))
        assertEquals("ic_weather_rain_now_4", headerIcon(light, dir, "-RA+teal").second)
        store(dir).write(RadarNowSample(lat, lon, nowMs - 60_000, 250, 240, 0, 255))
        assertEquals(RainNow.Now(RainNow.Level.RAINING, 10) to "ic_weather_rain_now_10", headerIcon(light, dir, "-RA+yellow"))
    }

    @Test
    fun `the daemon's radar file turns the dots on when stations are dry`() {
        val dir = Files.createTempDirectory("radar-now").toFile()
        val dry = snapshot(listOf(knuq("KNUQ 160455Z AUTO 33004KT 10SM OVC008 12/11 A3008 RMK AO2", 5)))
        assertNull(desktopRainNow(dry, lat, lon, nowMs, store(dir)))

        // Written by one store (the daemon), read by another (the UI process).
        store(dir).write(RadarNowSample(lat, lon, nowMs - 3 * 60_000, 86, 149, 193, 255))
        // Blue alone is a trace: one teardrop (plans/261130-rain-now-radar-trace-drop.md).
        assertEquals(RainNow.Now(RainNow.Level.RADAR_TRACE, 1), desktopRainNow(dry, lat, lon, nowMs, store(dir)))
    }

    /** Radar file + snapshot rows → [desktopRainNow] → [desktopHeaderContent]: one teardrop, then station drizzle's 3. */
    @Test
    fun `radar blue with a dry KNUQ shows one teardrop, KNUQ drizzle three`() {
        val dir = Files.createTempDirectory("radar-now").toFile()
        store(dir).write(RadarNowSample(lat, lon, nowMs - 60_000, 73, 99, 161, 255))
        val dry = snapshot(listOf(knuq("KNUQ 160455Z AUTO 00000KT 10SM BKN060 BKN110 15/12 A2974 RMK AO2", 9)))
        assertEquals("ic_weather_rain_now_1", headerIcon(dry, dir, "blue").second)
        val drizzle = snapshot(listOf(knuq("KNUQ 160455Z AUTO 00000KT 6SM -DZ BKN060 15/12 A2974 RMK AO2", 9)))
        assertEquals("ic_weather_rain_now_3", headerIcon(drizzle, dir, "blue+-DZ").second)
    }

    @Test
    fun `the rain-now drawables load as Compose vectors`() {
        val names = WeatherConditionResolver.RAIN_NOW_ICONS
        for (name in names) {
            val stream = javaClass.classLoader.getResourceAsStream("drawable/$name.xml")
            assertTrue("drawable/$name.xml on the classpath", stream != null)
            val vector = stream!!.use { loadXmlImageVector(InputSource(it), Density(1f)) }
            println("$name viewport=${vector.viewportWidth}x${vector.viewportHeight}")
            assertEquals(24f, vector.viewportWidth)
            assertEquals(24f, vector.viewportHeight)
        }
    }
}
