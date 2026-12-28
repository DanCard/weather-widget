package com.weatherwidget.desktop

import com.weatherwidget.shared.util.PreferredSourceHome
import com.weatherwidget.data.model.StationType
import com.weatherwidget.data.model.*
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import org.junit.experimental.categories.Category

@Category(ShortDuration::class)
class DesktopDailyForecastModelTest {

    private val config = DesktopConfig(
lat = 37.4220,
lon = -122.0841,
label = "Test",
dateOffset = -1,
settings = DesktopSettings(weatherSource = "NWS"),
)

    @Test
    fun `popup columns are the widget's, capped at nine`() {
        // Shared cells and fit bias (DailyLayoutConstants); desktop's own +15 bias showed a day fewer.
        assertEquals(7, DesktopDailyForecastModel.dimensions(337, 200).cols) // (337+30)/55 = 6.7
        assertEquals(8, DesktopDailyForecastModel.dimensions(435, 200).cols) // (435+30)/55 = 8.5
        assertEquals(8, DesktopDailyForecastModel.dimensions(436, 200).cols) // (436+30)/60 = 7.8
        assertEquals(9, DesktopDailyForecastModel.dimensions(600, 200).cols) // capped
    }

    @Test
    fun `popup columns never decrease as width grows`() {
        var previous = DesktopDailyForecastModel.dimensions(0, 200).cols
        for (widthDp in 1..1000) {
            val columns = DesktopDailyForecastModel.dimensions(widthDp, 200).cols
            assertTrue("${widthDp}dp -> $columns columns, ${widthDp - 1}dp -> $previous", columns >= previous)
            previous = columns
        }
    }

    /** The snapshot's own current temp stands in for the published one (no daemon in these tests). */
    private fun buildModel(
        config: DesktopConfig,
        forecast: ForecastSnapshot,
        dimensions: DesktopWidgetDimensions,
        now: LocalDateTime = LocalDateTime.now(),
    ) = DesktopDailyForecastModel.build(config, forecast, dimensions, now, currentTemp = forecast.resolved.currentTemp)

    private fun extreme(date: String, high: Float, low: Float, condition: String) = DailyHistory(
        date = LocalDate.parse(date).toEpochDay() * 86_400_000L,
        source = "NWS",
        locationLat = 37.4220,
        locationLon = -122.0841,
        computedHighTemp = high,
        computedLowTemp = low,
        condition = condition,
        updatedAt = System.currentTimeMillis()
    )


    /** Test fixture: builds a [ForecastSnapshot] from the old flat ForecastResult-shaped args. */
    private fun snapshot(
        currentTemp: Float? = null,
        currentCondition: String? = null,
        currentObservedAt: Long? = null,
        appliedDelta: Float? = null,
        deltaFromYesterday: Float? = null,
        daily: List<DailyForecast> = emptyList(),
        hourly: List<HourlyForecast> = emptyList(),
        rawObservations: List<ObservationReading> = emptyList(),
        dailyActuals: Map<String, DailyHistory> = emptyMap(),
        dailySnapshots: Map<String, List<DailyForecastSnapshot>> = emptyMap(),
    ): ForecastSnapshot = ForecastSnapshot(
        sourceId = "NWS",
        raw = RawFetch(
            hourly = hourly,
            daily = daily,
            rawObservations = rawObservations,
            dailyActuals = dailyActuals,
            dailySnapshots = dailySnapshots,
        ),
        resolved = ResolvedView(
            currentTemp = currentTemp,
            currentCondition = currentCondition,
            currentObservedAt = currentObservedAt,
            appliedDelta = appliedDelta,
            deltaFromYesterday = deltaFromYesterday,
        ),
    )

    @Test
    fun `daily model ignores older 21 percent coordinate fragment`() {
        val targetDate = LocalDate.of(2026, 9, 8)
        val zone = java.time.ZoneId.systemDefault()
        fun hour(day: LocalDate, hour: Int, chance: Int, lat: Double, lon: Double, fetchedAt: Long) =
            HourlyForecast(
                dateTime = day.atTime(hour, 0).atZone(zone).toInstant().toEpochMilli(),
                temperature = 70f,
                condition = "Cloudy",
                precipProbability = chance,
                source = WeatherSource.NWS.id,
                fetchedAt = fetchedAt,
                locationLat = lat,
                locationLon = lon,
            )
        val siteConfig = config.copy(
            lat = 37.416805,
            lon = -122.088951,
            dateOffset = 0,
        )
        val state = buildModel(
            config = siteConfig,
            forecast = snapshot(
                daily = (6..10).map { day ->
                    DailyForecast("2026-09-${day.toString().padStart(2, '0')}", 80f, 60f, "Mostly Sunny")
                },
                hourly = listOf(
                    hour(targetDate.minusDays(1), 20, 11, 37.417, -122.089, 10_000L),
                    hour(targetDate.minusDays(1), 20, 21, 37.415, -122.087, 1_000L),
                    hour(targetDate, 10, 1, 37.417, -122.089, 10_000L),
                    hour(targetDate, 10, 21, 37.415, -122.087, 1_000L),
                ),
            ),
            dimensions = DesktopDailyForecastModel.dimensions(600, 400),
            now = LocalDateTime.of(2026, 9, 6, 9, 0),
        )

        val tuesday = state.days.single { it.date == targetDate }
        assertEquals(1, tuesday.dayPrecipProbability)
        assertEquals(11, tuesday.nightPrecipProbability)
    }

    /**
     * A one-sided past-day row draws no overlay. Desktop used to fall back to it and draw half a bar;
     * Android never did. The shared rule (PastDayForecastOverlay) now decides for both.
     */
    @Test
    fun `past day with only a high-only snapshot draws no forecast overlay`() {
        val state = buildModel(
            config = config,
            forecast = snapshot(
                daily = listOf(DailyForecast("2026-06-03", 80f, 60f, "Sunny")),
                dailyActuals = mapOf("2026-06-02" to extreme("2026-06-02", 78f, 57f, "Fair")),
                dailySnapshots = mapOf(
                    "2026-06-02" to listOf(DailyForecastSnapshot("2026-06-02", 76f, null, "Cloudy", fetchedAt = 1L)),
                ),
            ),
            dimensions = DesktopDailyForecastModel.dimensions(600, 400),
            now = LocalDateTime.parse("2026-06-03T07:00:00"),
        )

        val jun2 = state.days.single { it.date == LocalDate.parse("2026-06-02") }
        assertNull("a high-only row would draw half a bar", jun2.forecastHigh)
        assertNull(jun2.forecastLow)
        assertEquals("the actual still draws", 78f, jun2.solidHigh)
    }

    /** A today row missing its low (with no complete row to swap in) uses the day's hourly minimum, as on Android. */
    @Test
    fun `today with a missing low falls back to the hourly minimum`() {
        val zone = java.time.ZoneId.systemDefault()
        val date = LocalDate.parse("2026-06-03")
        val hourly = listOf(3 to 57f, 9 to 63f, 15 to 79f, 21 to 66f).map { (h, t) ->
            HourlyForecast(date.atTime(h, 0).atZone(zone).toInstant().toEpochMilli(), t, "Clear", source = WeatherSource.NWS.id)
        }
        val state = buildModel(
            config = config.copy(dateOffset = 0),
            forecast = snapshot(
                daily = listOf(DailyForecast("2026-06-03", 80f, null, "Sunny")),
                hourly = hourly,
            ),
            dimensions = DesktopDailyForecastModel.dimensions(600, 400),
            now = LocalDateTime.parse("2026-06-03T20:00:00"),
        )

        val today = state.days.single { it.date == date }
        assertEquals(80f, today.forecastHigh)
        assertEquals("missing low comes from the hourly series, not null", 57f, today.forecastLow)
    }

    @Test
    fun `build properly groups and maps daily data`() {
        val now = LocalDateTime.parse("2026-06-03T07:00:00")
        val state = buildModel(
            config = config,
            forecast = snapshot(
                currentTemp = 72.4f,
                currentCondition = "Sunny",
                daily = listOf(
                    DailyForecast("2026-06-03", 80f, 60f, "Sunny"),
                    DailyForecast("2026-06-04", 82f, 61f, "Partly Cloudy"),
                    DailyForecast("2026-06-05", 83f, 62f, "Rain", precipProbability = 40),
                ),
                dailyActuals = mapOf(
                    "2026-06-01" to extreme("2026-06-01", 77f, 56f, "Fair"),
                    "2026-06-02" to extreme("2026-06-02", 78f, 57f, "Fair"),
                ),
                dailySnapshots = mapOf(
                    "2026-06-01" to listOf(
                        DailyForecastSnapshot("2026-06-01", 75f, 57f, "Cloudy", fetchedAt = 1L),
                        DailyForecastSnapshot("2026-06-01", 51f, 51f, "Cloudy", fetchedAt = 2L),
                    ),
                    "2026-06-02" to listOf(
                        DailyForecastSnapshot("2026-06-02", 76f, 58f, "Cloudy", fetchedAt = 1L),
                    )
                )
            ),
            dimensions = DesktopDailyForecastModel.dimensions(600, 400),
            now = now
        )

        assertEquals(9, state.days.size) // detailed Today mode preserves all 9 columns
        assertTrue(state.largeTodayOverlayEnabled)

        val jun1 = state.days.find { it.date == LocalDate.parse("2026-06-01") }!!
        assertEquals(77f, jun1.solidHigh)
        assertEquals(56f, jun1.solidLow)
        assertEquals(75f, jun1.forecastHigh)
        assertEquals(57f, jun1.forecastLow)

        val jun3 = state.days.find { it.date == LocalDate.parse("2026-06-03") }!!
        assertTrue(jun3.isToday)
        assertEquals(80f, jun3.forecastHigh)
        assertEquals(60f, jun3.forecastLow)
        // Today's solid high is max(actual.high, current)
        assertEquals(72.4f, jun3.solidHigh) 
    }

    @Test
    fun `today column uses the passed current temp, not the snapshot's`() {
        // Header 73.4 (published current_status) vs a snapshot resolved earlier at 71.76: today's
        // bar must follow the header (plans/261013-desktop-today-column-uses-published-current-temp.md).
        val now = LocalDateTime.parse("2026-06-03T14:00:00")
        val forecast = snapshot(
            currentTemp = 71.76f,
            currentCondition = "Sunny",
            daily = listOf(DailyForecast("2026-06-03", 80f, 60f, "Sunny")),
        )
        val dims = DesktopDailyForecastModel.dimensions(600, 400)

        val published = DesktopDailyForecastModel.build(config, forecast, dims, now, currentTemp = 73.4f)
        val today = published.days.single { it.isToday }
        assertEquals(73.4f, today.solidHigh)

        // No current temp at all: the actual high (none here) — never the snapshot's value.
        val none = DesktopDailyForecastModel.build(config, forecast, dims, now, currentTemp = null)
        assertNotEquals(71.76f, none.days.single { it.isToday }.solidHigh)
    }

    @Test
    fun `past day with forecast-only row labels the frozen forecast from the row alone`() {
        // Desktop regression guard for plans/260822-daily-history-forecast-only-rows.md: no
        // actuals on the row (Open-Meteo), snapshots aged out — the frozen values still become
        // the labeled solid high/low.
        val now = LocalDateTime.parse("2026-06-03T07:00:00")
        val state = buildModel(
            config = config,
            forecast = snapshot(
                currentTemp = 72.4f,
                currentCondition = "Sunny",
                daily = listOf(DailyForecast("2026-06-03", 80f, 60f, "Sunny")),
                dailyActuals = mapOf(
                    "2026-06-01" to extreme("2026-06-01", 0f, 0f, "Fair").copy(
                        computedHighTemp = null,
                        computedLowTemp = null,
                        forecastHighTemp = 73.6f,
                        forecastLowTemp = 58.3f,
                    ),
                ),
                dailySnapshots = emptyMap(),
            ),
            dimensions = DesktopDailyForecastModel.dimensions(600, 400),
            now = now,
        )

        val jun1 = state.days.find { it.date == LocalDate.parse("2026-06-01") }!!
        assertEquals(73.6f, jun1.solidHigh)
        assertEquals(58.3f, jun1.solidLow)
        assertEquals(73.6f, jun1.forecastHigh)
        assertEquals(58.3f, jun1.forecastLow)
        assertTrue("Forecast-only past day must be flagged to render as forecast", jun1.solidIsForecastFallback)
    }

    @Test
    fun `past day with real actuals keeps the actual as the label`() {
        val now = LocalDateTime.parse("2026-06-03T07:00:00")
        val state = buildModel(
            config = config,
            forecast = snapshot(
                currentTemp = 72.4f,
                currentCondition = "Sunny",
                daily = listOf(DailyForecast("2026-06-03", 80f, 60f, "Sunny")),
                dailyActuals = mapOf(
                    "2026-06-01" to extreme("2026-06-01", 77f, 56f, "Fair").copy(
                        forecastHighTemp = 74f,
                        forecastLowTemp = 52f,
                    ),
                ),
                dailySnapshots = emptyMap(),
            ),
            dimensions = DesktopDailyForecastModel.dimensions(600, 400),
            now = now,
        )

        val jun1 = state.days.find { it.date == LocalDate.parse("2026-06-01") }!!
        assertEquals(77f, jun1.solidHigh)
        assertEquals(56f, jun1.solidLow)
        assertEquals(74f, jun1.forecastHigh)
        assertEquals(52f, jun1.forecastLow)
        assertTrue(!jun1.solidIsForecastFallback)
    }

    @Test
    fun `past day prefers frozen overlay and noon cloud from daily_history over snapshots`() {
        val now = LocalDateTime.parse("2026-06-03T07:00:00")
        val state = buildModel(
            config = config,
            forecast = snapshot(
                currentTemp = 72.4f,
                currentCondition = "Sunny",
                daily = listOf(DailyForecast("2026-06-03", 80f, 60f, "Sunny")),
                dailyActuals = mapOf(
                    "2026-06-01" to extreme("2026-06-01", 77f, 56f, "Fair").copy(
                        forecastHighTemp = 74f,
                        forecastLowTemp = 52f,
                        noonCloudPercent = 60,
                    ),
                ),
                dailySnapshots = mapOf(
                    // Bait: the snapshot table must lose to the frozen daily_history values.
                    "2026-06-01" to listOf(
                        DailyForecastSnapshot("2026-06-01", 75f, 57f, "Cloudy", fetchedAt = 1L),
                    ),
                ),
            ),
            dimensions = DesktopDailyForecastModel.dimensions(600, 400),
            now = now,
        )

        val jun1 = state.days.find { it.date == LocalDate.parse("2026-06-01") }!!
        assertEquals(74f, jun1.forecastHigh)
        assertEquals(52f, jun1.forecastLow)
        assertEquals(0.6f, jun1.cloudCoverRatio!!, 0.001f)
    }

    @Test
    fun `past day falls back to snapshot when frozen columns are null`() {
        val now = LocalDateTime.parse("2026-06-03T07:00:00")
        val state = buildModel(
            config = config,
            forecast = snapshot(
                currentTemp = 72.4f,
                currentCondition = "Sunny",
                daily = listOf(DailyForecast("2026-06-03", 80f, 60f, "Sunny")),
                dailyActuals = mapOf(
                    "2026-06-01" to extreme("2026-06-01", 77f, 56f, "Fair"),
                ),
                dailySnapshots = mapOf(
                    "2026-06-01" to listOf(
                        DailyForecastSnapshot("2026-06-01", 75f, 57f, "Cloudy", fetchedAt = 1L),
                    ),
                ),
            ),
            dimensions = DesktopDailyForecastModel.dimensions(600, 400),
            now = now,
        )

        val jun1 = state.days.find { it.date == LocalDate.parse("2026-06-01") }!!
        assertEquals(75f, jun1.forecastHigh)
        assertEquals(57f, jun1.forecastLow)
    }

    @Test
    fun `stand-in flags - borrowed yesterday and a snapshot older than 48h`() {
        // Mirrors Android's DayData flags; both bars are then drawn dashed (StandInBarStyle).
        val now = LocalDateTime.parse("2026-06-03T07:00:00")
        val nowMs = now.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val hour = 3_600_000L
        fun build(snapshotAgeHours: Long, borrowedKm: Double?) = buildModel(
            config = config,
            forecast = snapshot(
                currentTemp = 72.4f,
                currentCondition = "Sunny",
                daily = listOf(DailyForecast("2026-06-03", 80f, 60f, "Sunny")),
                dailyActuals = mapOf(
                    "2026-06-02" to extreme("2026-06-02", 77f, 56f, "Fair").copy(actualsBorrowedFromKm = borrowedKm),
                ),
                dailySnapshots = mapOf(
                    "2026-06-03" to listOf(
                        DailyForecastSnapshot("2026-06-03", 79f, 58f, "Sunny", fetchedAt = nowMs - snapshotAgeHours * hour),
                    ),
                ),
            ),
            dimensions = DesktopDailyForecastModel.dimensions(600, 400),
            now = now,
        ).days

        // 73 h before 07:00 = 49 h before the 07:00 low anchor: past STALE_SLACK_HOURS (48 h).
        val flagged = build(snapshotAgeHours = 73, borrowedKm = 460.0)
        assertTrue(flagged.first { it.date == LocalDate.parse("2026-06-02") }.actualsFromOtherSite)
        assertTrue(flagged.first { it.isToday }.snapshotIsStale)

        // 50 h before 07:00 = 26 h before the 07:00 low anchor: inside STALE_SLACK_HOURS (48 h) -> solid.
        val insideSlack = build(snapshotAgeHours = 50, borrowedKm = null)
        assertTrue(!insideSlack.first { it.isToday }.snapshotIsStale)

        // A week-old fetch is never frozen as one (2026-10-09), but with nothing newer today shows it,
        // dashed, rather than no bar (user, 2026-10-23).
        val weekOld = build(snapshotAgeHours = 150, borrowedKm = null).first { it.isToday }
        assertEquals(79f, weekOld.snapshotHigh)
        assertTrue(weekOld.snapshotIsStale)

        val plain = build(snapshotAgeHours = 30, borrowedKm = null)
        assertTrue(!plain.first { it.date == LocalDate.parse("2026-06-02") }.actualsFromOtherSite)
        assertTrue(!plain.first { it.isToday }.snapshotIsStale)
    }

    @Test
    fun `left bar - today uses the 06 00 and 16 00 anchors, past days the frozen pair`() {
        // plans/261005-past-days-triple-bar-prior-forecast-at-cutoffs.md
        val now = LocalDateTime.parse("2026-06-03T20:00:00")
        val zone = java.time.ZoneId.systemDefault()
        fun ms(t: String) = LocalDateTime.parse(t).atZone(zone).toInstant().toEpochMilli()
        val days = buildModel(
            config = config,
            forecast = snapshot(
                currentTemp = 72.4f,
                currentCondition = "Sunny",
                daily = listOf(DailyForecast("2026-06-03", 80f, 60f, "Sunny")),
                dailyActuals = mapOf(
                    "2026-06-02" to extreme("2026-06-02", 77f, 56f, "Fair")
                        .copy(priorForecastHighTemp = 75f, priorForecastLowTemp = 54f),
                    "2026-06-01" to extreme("2026-06-01", 77f, 56f, "Fair")
                        .copy(priorForecastHighTemp = 75f, priorForecastLowTemp = null),
                ),
                dailySnapshots = mapOf(
                    "2026-06-03" to listOf(
                        DailyForecastSnapshot("2026-06-03", 78f, 57f, "Sunny", fetchedAt = ms("2026-06-02T05:00:00")),
                        DailyForecastSnapshot("2026-06-03", 79f, 59f, "Sunny", fetchedAt = ms("2026-06-02T15:00:00")),
                        // After both anchors, and only 5h ago: the old "24h before now" rule would pick it.
                        DailyForecastSnapshot("2026-06-03", 81f, 61f, "Sunny", fetchedAt = ms("2026-06-02T19:00:00")),
                    ),
                ),
            ),
            dimensions = DesktopDailyForecastModel.dimensions(600, 400),
            now = now,
        ).days

        val today = days.first { it.isToday }
        assertEquals(79f, today.snapshotHigh)
        assertEquals(57f, today.snapshotLow)
        assertTrue(!today.snapshotIsStale)

        val jun2 = days.first { it.date == LocalDate.parse("2026-06-02") }
        assertEquals(75f, jun2.snapshotHigh)
        assertEquals(54f, jun2.snapshotLow)

        val jun1 = days.first { it.date == LocalDate.parse("2026-06-01") }
        assertEquals("half a pair draws nothing", null, jun1.snapshotHigh)
    }

    @Test
    fun `past day left bar is picked live from stored fetches before the freeze has run`() {
        val now = LocalDateTime.parse("2026-06-03T20:00:00")
        val zone = java.time.ZoneId.systemDefault()
        fun ms(t: String) = LocalDateTime.parse(t).atZone(zone).toInstant().toEpochMilli()
        val days = buildModel(
            config = config,
            forecast = snapshot(
                currentTemp = 72.4f,
                currentCondition = "Sunny",
                daily = listOf(DailyForecast("2026-06-03", 80f, 60f, "Sunny")),
                dailyActuals = mapOf("2026-06-02" to extreme("2026-06-02", 77f, 56f, "Fair")),
                dailySnapshots = mapOf(
                    "2026-06-02" to listOf(
                        DailyForecastSnapshot("2026-06-02", 80f, 59f, "Sunny", fetchedAt = ms("2026-06-02T10:00:00")),
                        DailyForecastSnapshot("2026-06-02", 75f, 53f, "Sunny", fetchedAt = ms("2026-06-01T15:00:00")),
                        DailyForecastSnapshot("2026-06-02", 74f, 52f, "Sunny", fetchedAt = ms("2026-06-01T05:00:00")),
                    ),
                ),
            ),
            dimensions = DesktopDailyForecastModel.dimensions(600, 400),
            now = now,
        ).days
        val jun2 = days.first { it.date == LocalDate.parse("2026-06-02") }
        assertEquals(75f, jun2.snapshotHigh)
        assertEquals(52f, jun2.snapshotLow)
    }

    @Test
    fun `today thermostat tracks high-water mark via ghostHigh`() {
        // Evening case: the day already peaked above the current reading, so the solid mercury
        // sits at the current temp while the ghost preserves the day's high.
        val now = LocalDateTime.parse("2026-06-03T20:00:00")
        val state = buildModel(
            config = config,
            forecast = snapshot(
                currentTemp = 72.4f,
                currentCondition = "Sunny",
                daily = listOf(DailyForecast("2026-06-03", 97f, 60f, "Sunny")),
                dailyActuals = mapOf(
                    "2026-06-03" to extreme("2026-06-03", 97.7f, 60.3f, "Sunny"),
                ),
            ),
            dimensions = DesktopDailyForecastModel.dimensions(600, 400),
            now = now,
        )

        val today = state.days.find { it.date == LocalDate.parse("2026-06-03") }!!
        assertTrue(today.isToday)
        // Mercury sits at the current temp...
        assertEquals(72.4f, today.solidHigh)
        assertEquals(72.4f, today.barTopHigh)
        // ...while the ghost preserves the day's observed peak.
        assertEquals(97.7f, today.ghostHigh)
    }

    @Test
    fun `today thermostat barTop rises to forecast high when no current or actual`() {
        // Silurian before borrowed actuals land (or no current reading): the middle column
        // must still rise to today's high (shared barTopHigh = solidHigh ?: forecastHigh).
        val now = LocalDateTime.parse("2026-06-03T12:00:00")
        val state = buildModel(
            config = config,
            forecast = snapshot(
                currentTemp = null,
                daily = listOf(DailyForecast("2026-06-03", 88f, 58f, "Sunny")),
            ),
            dimensions = DesktopDailyForecastModel.dimensions(600, 400),
            now = now,
        )

        val today = state.days.find { it.date == LocalDate.parse("2026-06-03") }!!
        assertNull(today.solidHigh)
        assertEquals(88f, today.barTopHigh)
        assertNull(today.ghostHigh)
    }

    @Test
    fun `today ghost and bar top use synoptic observed high`() {
        // Silurian + Synoptic actuals: current temp is 72.4, Synoptic peak is 97.7 —
        // the middle column must rise to 97.7 (today's high from the actuals provider).
        val now = LocalDateTime.parse("2026-06-03T15:00:00")
        val state = buildModel(
            config = config,
            forecast = snapshot(
                currentTemp = 72.4f,
                currentCondition = "Sunny",
                daily = listOf(DailyForecast("2026-06-03", 97f, 60f, "Sunny")),
                dailyActuals = mapOf(
                    "2026-06-03" to extreme("2026-06-03", 97.7f, 60.3f, "Sunny"),
                ),
            ),
            dimensions = DesktopDailyForecastModel.dimensions(600, 400),
            now = now,
        )

        val today = state.days.find { it.date == LocalDate.parse("2026-06-03") }!!
        assertEquals(97.7f, today.ghostHigh)
        // Drawn bar top reaches the observed high (max of mercury and peak).
        val drawnBarTop = listOfNotNull(today.barTopHigh, today.ghostHigh).maxOrNull()
        assertEquals(97.7f, drawnBarTop)
    }

    @Test
    fun `isIconWidth detection works`() {
        val narrow = DesktopDailyForecastModel.dimensions(120, 100)
        assertTrue(narrow.isIconWidth)
        assertFalse(narrow.useGraph)

        val wide = DesktopDailyForecastModel.dimensions(600, 400)
        assertFalse(wide.isIconWidth)
        assertTrue(wide.useGraph)
    }

    // --- Scroll-wheel zoom (history-biased) ---------------------------------------------------

    private fun actualsRange(startDate: String, days: Int): Map<String, DailyHistory> {
        val start = LocalDate.parse(startDate)
        return (0 until days).associate { i ->
            val d = start.plusDays(i.toLong()).toString()
            d to extreme(d, 70f, 50f, "Fair")
        }
    }

    private fun forecastRange(startDate: String, days: Int): List<DailyForecast> {
        val start = LocalDate.parse(startDate)
        return (0 until days).map { i -> DailyForecast(start.plusDays(i.toLong()).toString(), 80f, 60f, "Sunny") }
    }

    /**
     * Midnight rollover: one minute either side of midnight, the Today column sits at the same index
     * and every column's date has advanced by exactly one day — across widths (narrow today-first and
     * wide yesterday-first), nav offsets, and zoom-out history columns, which `getVisibleDateRange`
     * knows nothing about. See plans/261002-today-column-fixed-position-across-midnight.md.
     */
    @Test
    fun `today column keeps its position across midnight`() {
        val before = LocalDateTime.parse("2026-10-02T23:59:00")
        val after = LocalDateTime.parse("2026-10-03T00:01:00")
        // Ample data both sides so neither offset clamping nor zoom clamping touches the window.
        val forecast = snapshot(
            daily = forecastRange("2026-09-12", 45),
            dailyActuals = actualsRange("2026-09-12", 21),
        )
        for (widthDp in listOf(300, 420, 600, 800)) {
            val dims = DesktopDailyForecastModel.dimensions(widthDp, 400)
            for (offset in listOf(-3, 0, 3)) {
                for (extraHistory in listOf(0, 3)) {
                    val cfg = config.copy(dateOffset = offset, dailyExtraHistory = extraHistory)
                    val a = buildModel(cfg, forecast, dims, before)
                    val b = buildModel(cfg, forecast, dims, after)
                    val label = "width=$widthDp cols=${dims.cols} offset=$offset extra=$extraHistory"
                    assertEquals("$label: column count", a.days.size, b.days.size)
                    assertEquals(
                        "$label: Today column index",
                        a.days.indexOfFirst { it.isToday },
                        b.days.indexOfFirst { it.isToday },
                    )
                    assertEquals(
                        "$label: every date advances one day",
                        a.days.map { it.date.plusDays(1) },
                        b.days.map { it.date },
                    )
                    assertEquals("$label: Today overlay", a.largeTodayOverlayEnabled, b.largeTodayOverlayEnabled)
                }
            }
        }
    }

    @Test
    fun `home offset shows yesterday then today at every width`() {
        // The daily home button's recentre target (plans/261015-daily-home-button-recentres-today.md).
        val now = LocalDateTime.parse("2026-10-02T12:00:00")
        val forecast = snapshot(
            daily = forecastRange("2026-09-12", 45),
            dailyActuals = actualsRange("2026-09-12", 21),
        )
        val today = now.toLocalDate()
        for (widthDp in listOf(200, 300, 420, 600, 800)) {
            for (extra in 0..4) {
                val dims = DesktopDailyForecastModel.dimensions(widthDp, 400)
                val zoomed = config.copy(dailyExtraHistory = extra)
                val probe = buildModel(zoomed.copy(dateOffset = 12), forecast, dims, now)
                val label = "width=$widthDp cols=${dims.cols} extra=$extra"
                assertEquals("$label: today off screen at +12", -1, probe.days.indexOfFirst { it.isToday })
                val home = buildModel(zoomed.copy(dateOffset = probe.homeDateOffset), forecast, dims, now)
                assertEquals("$label: first column", today.minusDays(1), home.days.first().date)
                assertEquals("$label: today column", 1, home.days.indexOfFirst { it.isToday })
                assertEquals("$label: zoom kept", extra, home.clampedExtraHistory)
                // Today on screen may switch the large-Today overlay on (one column fewer at 9
                // cols) — that is the zoom-0 home view's count too; zoom adds exactly its days.
                val unzoomedHome = buildModel(
                    config.copy(dateOffset = PreferredSourceHome.homeDateOffset(home.days.size - extra, home.skipYesterday)),
                    forecast, dims, now,
                )
                assertEquals("$label: zoom adds its days", unzoomedHome.days.size + extra, home.days.size)
            }
        }
    }

    @Test
    fun `zoom-out prepends history days and anchors the right edge`() {
        val now = LocalDateTime.parse("2026-06-10T07:00:00")
        val forecast = snapshot(
            daily = forecastRange("2026-06-10", 8),       // today..+7
            dailyActuals = actualsRange("2026-06-01", 9), // 06-01..06-09
        )
        val cfg = config.copy(dateOffset = 0, dailyExtraHistory = 3)
        val state = buildModel(cfg, forecast, DesktopDailyForecastModel.dimensions(600, 400), now)

        // Overlay-enabled → 9 base columns + 3 prepended history days.
        assertEquals(3, state.clampedExtraHistory)
        assertEquals(12, state.days.size)
        // Base left edge is yesterday (06-09); three more history days push it to 06-06.
        assertEquals(LocalDate.parse("2026-06-06"), state.days.first().date)
        // Right edge stays anchored at the base rightmost (06-17).
        assertEquals(LocalDate.parse("2026-06-17"), state.days.last().date)
        assertTrue(state.canZoomOut) // 3 < available history (8)
        assertTrue(state.canZoomIn)  // 3 > 0
    }

    @Test
    fun `zoom-out clamps to the earliest available history date`() {
        val now = LocalDateTime.parse("2026-06-10T07:00:00")
        val forecast = snapshot(
            daily = forecastRange("2026-06-10", 8),
            dailyActuals = actualsRange("2026-06-01", 9), // earliest = 06-01
        )
        val cfg = config.copy(dateOffset = 0, dailyExtraHistory = 20)
        val state = buildModel(cfg, forecast, DesktopDailyForecastModel.dimensions(600, 400), now)

        // Available history left of the base edge (06-09) is 8 days, so extra clamps to 8.
        assertEquals(8, state.clampedExtraHistory)
        assertEquals(LocalDate.parse("2026-06-01"), state.days.first().date)
        assertFalse(state.canZoomOut) // already at the earliest data
        assertTrue(state.canZoomIn)
    }

    @Test
    fun `zoom-out is capped even when more history data exists`() {
        val now = LocalDateTime.parse("2026-06-10T07:00:00")
        val forecast = snapshot(
            daily = forecastRange("2026-06-10", 8),
            dailyActuals = actualsRange("2026-05-20", 21), // 05-20..06-09, 20 days left of base edge
        )
        val cfg = config.copy(dateOffset = 0, dailyExtraHistory = 30)
        val state = buildModel(cfg, forecast, DesktopDailyForecastModel.dimensions(600, 400), now)

        // Capped at DAILY_MAX_EXTRA_HISTORY (14) despite 20 days of available history.
        assertEquals(14, state.clampedExtraHistory)
        assertEquals(9 + 14, state.days.size)
        assertEquals(LocalDate.parse("2026-05-26"), state.days.first().date) // 06-09 minus 14
        assertFalse(state.canZoomOut)
    }

    @Test
    fun `default view has no extra history but can still zoom out`() {
        val now = LocalDateTime.parse("2026-06-10T07:00:00")
        val forecast = snapshot(
            daily = forecastRange("2026-06-10", 8),
            dailyActuals = actualsRange("2026-06-01", 9),
        )
        val cfg = config.copy(dateOffset = 0, dailyExtraHistory = 0)
        val state = buildModel(cfg, forecast, DesktopDailyForecastModel.dimensions(600, 400), now)

        assertEquals(0, state.clampedExtraHistory)
        assertEquals(9, state.days.size)
        assertTrue(state.largeTodayOverlayEnabled)
        assertFalse(state.canZoomIn) // nothing to trim
        assertTrue(state.canZoomOut) // history available to reveal
    }

    @Test
    fun `large desktop Today overlay uses dominant raw temperature`() {
        val now = LocalDateTime.parse("2026-08-04T08:20:00")
        val forecast = overlayForecast()

        val state = buildModel(
            config.copy(dateOffset = 0,
settings = config.settings.copy(useCelsius = false,
todayOverlayDelta = true,
todayOverlayDominantTemp = true)),
            forecast,
            DesktopDailyForecastModel.dimensions(600, 400),
            now,
        )

        assertTrue(state.largeTodayOverlayEnabled)
        assertEquals(9, state.days.size)
        assertEquals("62.6°", state.todayOverlay?.dominantTempText)
        assertEquals("fcst", state.todayOverlay?.deltaCaptionText)
        assertEquals("+0.4", state.todayOverlay?.deltaValueText)
    }

    @Test
    fun `large desktop Today overlay is null when all overlay toggles default off`() {
        val now = LocalDateTime.parse("2026-08-04T08:20:00")
        val state = buildModel(
            config.copy(dateOffset = 0,
settings = config.settings.copy(useCelsius = false)),
            overlayForecast(),
            DesktopDailyForecastModel.dimensions(600, 400),
            now,
        )

        assertTrue(state.largeTodayOverlayEnabled)
        assertNull(state.todayOverlay)
    }

    private fun overlayForecast(): ForecastSnapshot {
        fun reading(station: String, local: String, temp: Float, distanceKm: Float) =
            ObservationReading(
                stationId = station,
                stationName = station,
                timestamp = LocalDateTime.parse(local).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli(),
                temperature = temp,
                condition = "observed",
                locationLat = config.lat,
                locationLon = config.lon,
                distanceKm = distanceKm,
                stationType = StationType.OFFICIAL,
                api = WeatherSource.NWS.id,
                fetchedAt = LocalDateTime.parse(local).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli(),
            )
        return snapshot(
            daily = forecastRange("2026-08-04", 8),
            // The overlay delta row shows the FORECAST delta (swapped with the header).
            appliedDelta = 0.4f,
            rawObservations = listOf(
                reading("DOM", "2026-08-03T08:20:00", 60f, 0.2f),
                reading("FAR", "2026-08-03T08:20:00", 70f, 20f),
                reading("DOM", "2026-08-04T08:20:00", 62.6f, 0.2f),
                reading("FAR", "2026-08-04T08:20:00", 70f, 20f),
            ),
        )
    }

    @Test
    fun `zoom reveals history even when skip-yesterday drops it`() {
        // Narrow (5 col) widget after 8am: skip-yesterday normally hides history at offset 0.
        val now = LocalDateTime.parse("2026-06-10T09:00:00")
        val forecast = snapshot(
            daily = forecastRange("2026-06-10", 5),
            dailyActuals = actualsRange("2026-06-01", 9),
        )
        val cfg = config.copy(dateOffset = 0, dailyExtraHistory = 2)
        val state = buildModel(cfg, forecast, DesktopDailyForecastModel.dimensions(300, 400), now)

        assertTrue(state.skipYesterday)
        assertEquals(2, state.clampedExtraHistory)
        // Base window is today-first (06-10..); the 2 extra history days bring back 06-08 and 06-09.
        assertEquals(LocalDate.parse("2026-06-08"), state.days.first().date)
        assertTrue(state.days.any { it.date == LocalDate.parse("2026-06-10") && it.isToday })
    }

    @Test
    fun `detects available dates correctly for navigation`() {
        val now = LocalDateTime.parse("2026-06-03T07:00:00")
        val forecast = snapshot(
            daily = listOf(DailyForecast("2026-06-03", 80f, 60f, "Sunny")),
            dailyActuals = mapOf("2026-06-01" to extreme("2026-06-01", 77f, 56f, "Fair"))
        )
        val state = buildModel(config, forecast, DesktopDailyForecastModel.dimensions(600, 400), now)
        
        assertFalse(state.canNavigateLeft) // Already at the earliest date (June 1st)
        assertFalse(state.canNavigateRight) // No data past today
    }

    // A8: the column icon is Android's rule (:shared DailyIconName), not the condition text alone.
    @Test
    fun `column icon follows the provider's native token over its condition text`() {
        val now = LocalDateTime.parse("2026-10-17T07:00:00")
        val forecast = snapshot(
            daily = listOf(
                DailyForecast("2026-10-17", 80f, 60f, "Sunny"),
                DailyForecast("2026-10-20", 70f, 52f, "Mostly Cloudy", iconToken = "Sunny", source = "NWS"),
            ),
        )
        val state = buildModel(config, forecast, DesktopDailyForecastModel.dimensions(600, 400), now)
        val day = state.days.single { it.date == LocalDate.parse("2026-10-20") }
        assertEquals("ic_weather_clear", day.iconName)
    }

    @Test
    fun `rain icon becomes cloud when the day and night chances are both low`() {
        val now = LocalDateTime.parse("2026-10-17T07:00:00")
        val forecast = snapshot(
            daily = listOf(
                DailyForecast("2026-10-17", 80f, 60f, "Sunny"),
                DailyForecast(
                    "2026-10-20", 70f, 52f, "Rain", precipProbability = 60, source = "NWS",
                    daytimePrecipProbability = 5, nighttimePrecipProbability = 5,
                ),
            ),
        )
        val state = buildModel(config, forecast, DesktopDailyForecastModel.dimensions(600, 400), now)
        val day = state.days.single { it.date == LocalDate.parse("2026-10-20") }
        assertFalse(
            "5 % by day and night is not a rain icon (Android parity): ${day.iconName}",
            com.weatherwidget.shared.util.WeatherConditionResolver.isRainIndicator(day.iconName),
        )
    }

    @Test
    fun `future day with chance of rain resolves chance rain icon`() {
        val now = LocalDateTime.parse("2026-10-17T07:00:00")
        val forecast = snapshot(
            daily = listOf(
                DailyForecast("2026-10-17", 80f, 60f, "Sunny"),
                DailyForecast("2026-10-21", 68f, 51f, "Rain Showers", precipProbability = 65, noonCloudPercent = 99),
            ),
        )
        val state = buildModel(config, forecast, DesktopDailyForecastModel.dimensions(600, 400), now)
        val wed = state.days.single { it.date == LocalDate.parse("2026-10-21") }
        assertEquals("ic_weather_cloudy_chance_rain", wed.iconName)
        assertEquals(0.99f, wed.cloudCoverRatio)

        val sky = com.weatherwidget.shared.graph.AdaptiveBarStrokes.sky(wed.cloudCoverRatio, wed.iconName, wed.dayPrecipProbability)
        assertEquals("The bar's blue share is the day's rain chance", 0.65f, sky.rain, 1e-6f)
    }

    /**
     * The snapshot's radar frames reach the daily columns (plans/261129-radar-observed-rain-history.md):
     * yesterday's 9am blue, confirmed by a station, reads "sprinkles" in the radar colour.
     */
    @Test
    fun `radar frames in the snapshot label yesterday sprinkles`() {
        val now = LocalDateTime.parse("2026-11-30T10:00:00")
        val zone = java.time.ZoneId.systemDefault()
        val sunday = LocalDate.parse("2026-11-29")
        val frame = com.weatherwidget.shared.radar.RadarFrameRow(
            37.4220, -122.0841, sunday.atTime(9, 0).atZone(zone).toInstant().toEpochMilli(),
            86, 149, 193, 255, stationRain = true, fetchedAt = 0L,
        )
        val forecast = snapshot(
            daily = listOf(DailyForecast("2026-11-30", 62f, 50f, "Cloudy")),
            dailyActuals = mapOf("2026-11-29" to extreme("2026-11-29", 69.5f, 52.2f, "Cloudy").copy(precipDayMm = 0f, precipNightMm = 0f, precipAmountMm = 0f)),
        ).copy(radarFrames = listOf(frame))
        val state = buildModel(config.copy(dateOffset = 0), forecast, DesktopDailyForecastModel.dimensions(600, 400), now)
        val yesterday = state.days.single { it.date == sunday }
        println("radarSnapshot: day=${yesterday.dailyRainLabelText} radar=${yesterday.dailyRainLabelIsRadar}")
        assertEquals("sprinkles", yesterday.dailyRainLabelText)
        assertTrue(yesterday.dailyRainLabelIsRadar)
    }

    @Test
    fun `desktop persists DAILY_PRIOR_BARS on first render and transitions only`() {
        val zone = java.time.ZoneId.systemDefault()
        val dec3At1357 = LocalDateTime.parse("2026-12-03T13:57:00").atZone(zone).toInstant().toEpochMilli()
        val dec4At0542 = LocalDateTime.parse("2026-12-04T05:42:00").atZone(zone).toInstant().toEpochMilli()
        val forecast = snapshot(
            daily = listOf(
                DailyForecast("2026-12-04", 54.3f, 46.7f, "Clear", source = "OPEN_WEATHER_MAP", fetchedAt = dec4At0542),
                DailyForecast("2026-12-07", 57.6f, 45.3f, "Clear", source = "OPEN_WEATHER_MAP", fetchedAt = dec4At0542),
            ),
            dailySnapshots = mapOf(
                "2026-12-07" to listOf(
                    DailyForecastSnapshot("2026-12-07", 58.1f, 44.3f, "Clear", fetchedAt = dec3At1357, lastConfirmedAt = dec3At1357),
                ),
            ),
        ).copy(sourceId = "OPEN_WEATHER_MAP")
        val cfg = config.copy(
            dateOffset = 0,
            settings = config.settings.copy(showFuturePriorForecast = true),
        )
        val dims = DesktopDailyForecastModel.dimensions(600, 400)
        val captured = mutableListOf<Triple<String, String, String>>()
        DesktopDailyForecastModel.priorBarChangeLog.clear()
        com.weatherwidget.shared.util.AppLog.install { tag, message, level ->
            captured.add(Triple(tag, level, message))
        }
        try {
            buildModel(cfg, forecast, dims, LocalDateTime.parse("2026-12-04T05:45:00"))
            buildModel(cfg, forecast, dims, LocalDateTime.parse("2026-12-04T05:47:00"))
            val beforeCrossing = captured.filter { it.first == com.weatherwidget.shared.daily.PriorBarDiag.LOG_TAG }
            println("DesktopDailyForecastModelTest prior logs before crossing: $beforeCrossing")
            assertEquals("2-min repeat must not re-persist", 1, beforeCrossing.size)
            assertEquals("INFO", beforeCrossing.single().second)
            assertTrue(beforeCrossing.single().third.contains("2026-12-07:none(earliest=12-03T13:57>cutoff=12-03T05:45)"))

            buildModel(cfg, forecast, dims, LocalDateTime.parse("2026-12-04T14:00:00"))
            val afterCrossing = captured.filter { it.first == com.weatherwidget.shared.daily.PriorBarDiag.LOG_TAG }
            println("DesktopDailyForecastModelTest prior logs after crossing: $afterCrossing")
            assertEquals("crossing cutoff must persist transition", 2, afterCrossing.size)
        } finally {
            com.weatherwidget.shared.util.AppLog.resetToDefault()
            DesktopDailyForecastModel.priorBarChangeLog.clear()
        }
    }
}
