package com.weatherwidget.data.repository

import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.remote.GoogleWeatherApi
import com.weatherwidget.data.remote.NwsApi
import com.weatherwidget.data.remote.OpenMeteoApi
import com.weatherwidget.shared.util.DailyHourlyConsistency
import com.weatherwidget.test.category.LongDuration
import com.weatherwidget.testutil.GoogleWeatherFixtures
import com.weatherwidget.testutil.TestDatabase
import com.weatherwidget.widget.WidgetStateManager
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestData
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * Real [ForecastRepository] → [ForecastFetchCoordinator] → [GoogleWeatherApi] (recorded responses
 * on a MockEngine) → Room. Proves where each part of a Google fetch lands, and that a forecast-only
 * source never files its own forecast as observations.
 */
@RunWith(RobolectricTestRunner::class)
@Category(LongDuration::class)
class GoogleWeatherFetchIntegrationTest {
    private lateinit var db: WeatherDatabase
    // Synchronized: the client issues its requests concurrently, and a plain list lost one.
    private val requests: MutableList<HttpRequestData> = java.util.Collections.synchronizedList(mutableListOf())
    private val lat = 37.422
    private val lon = -122.084
    private val source = WeatherSource.GOOGLE_WEATHER.id

    @Before
    fun setup() {
        db = TestDatabase.create()
    }

    @After
    fun tearDown() = db.close()

    private var hoursErrorBody: String? = null
    private var daysTransform: ((String) -> String)? = null
    private var hoursTransform: ((String) -> String)? = null
    private lateinit var widgetStateManager: WidgetStateManager

    private fun repository(): ForecastRepository {
        val google = GoogleWeatherApi(
            HttpClient(
                GoogleWeatherFixtures.engine(
                    requests,
                    hoursErrorBody = hoursErrorBody,
                    daysTransform = daysTransform,
                    hoursTransform = hoursTransform,
                ),
            ),
            Json { ignoreUnknownKeys = true },
        ) { "test-key" }
        val nwsApi = mockk<NwsApi>()
        coEvery { nwsApi.getGridPoint(any(), any()) } throws Exception("NWS not under test")
        widgetStateManager = mockk<WidgetStateManager>(relaxed = true)
        every { widgetStateManager.isSourceVisible(any()) } answers { firstArg<WeatherSource>() == WeatherSource.GOOGLE_WEATHER }
        every { widgetStateManager.getVisibleSourcesOrder() } returns listOf(WeatherSource.GOOGLE_WEATHER)
        every { widgetStateManager.getPrimarySource() } returns WeatherSource.GOOGLE_WEATHER
        every { widgetStateManager.getActiveDisplaySourceIds() } returns setOf(source)
        return ForecastRepository(
            RuntimeEnvironment.getApplication(),
            db.forecastDao(),
            db.hourlyForecastDao(),
            db.hourlyForecastHistoryDao(),
            db.appLogDao(),
            nwsApi,
            mockk<OpenMeteoApi>(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            widgetStateManager,
            db.climateNormalDao(),
            db.observationDao(),
            db.dailyHistoryDao(),
            mockk(relaxed = true),
            null,
            null,
            mockk(relaxed = true),
            googleWeatherApi = google,
        )
    }

    private fun count(sql: String, vararg args: Any): Long =
        db.openHelper.readableDatabase.query(sql, args).use { c -> c.moveToFirst(); c.getLong(0) }

    @Test
    fun `a full fetch stores daily, future hourly and elapsed history, and no observations`() = runTest {
        repository().getWeatherData(lat, lon, forceRefresh = true)

        // current + days + 3 hour pages + history = the billed cost of one fetch.
        val googleRequests = requests.filter { it.url.host == "weather.googleapis.com" }
        assertEquals(6, googleRequests.size)

        val dailyDates = count("SELECT COUNT(DISTINCT targetDate) FROM forecasts WHERE source = ?", source)
        assertTrue("expected ~10 daily rows, got $dailyDates", dailyDates >= 9)

        val nowHour = Instant.now().truncatedTo(ChronoUnit.HOURS).toEpochMilli()
        val future = count("SELECT COUNT(*) FROM hourly_forecasts WHERE source = ? AND dateTime >= $nowHour", source)
        assertTrue("72 forecast hours expected in hourly_forecasts, got $future", future in 70..74)
        val maxFuture = count("SELECT MAX(dateTime) FROM hourly_forecasts WHERE source = ?", source)
        assertEquals(nowHour + 71 * 3_600_000L, maxFuture)

        val elapsedHistory = count(
            "SELECT COUNT(DISTINCT dateTime) FROM hourly_forecasts WHERE source = ? AND dateTime < ?",
            source,
            nowHour,
        )
        assertTrue("elapsed hours should backfill history on a fresh site, got $elapsedHistory", elapsedHistory > 0)

        // Forecast-only: neither the forecast nor its history is ever re-filed as observations.
        assertEquals(0L, count("SELECT COUNT(*) FROM observations WHERE api = ?", source))
    }

    /**
     * plans/261021-google-daily-low-from-hourly-morning.md: Google's day minimum (07:00 → 07:00) can
     * be the previous morning's 07:00, so a day whose 00:00–09:00 is in the download takes its low
     * from those forecast hours — through the real parse, coordinator and Room. The recording's day
     * minima already match its mornings, so every day minimum is replaced with 40°: a covered morning
     * must store its hourly minimum, a day past the hours the shifted 40°.
     */
    @Test
    fun `stored daily lows of covered mornings equal the stored hourly morning minimum`() = runTest {
        daysTransform = { days -> days.replace(Regex("""("minTemperature":\{[^}]*"degrees":)[0-9.]+""")) { it.groupValues[1] + "40" } }
        repository().getWeatherData(lat, lon, forceRefresh = true)

        val zone = java.time.ZoneId.systemDefault()
        val hourly = db.openHelper.readableDatabase
            .query("SELECT dateTime, temperature FROM hourly_forecasts WHERE source = ?", arrayOf<Any>(source))
            .use { c -> buildList { while (c.moveToNext()) add(c.getLong(0) to c.getFloat(1)) } }
        val lows = db.openHelper.readableDatabase
            .query("SELECT targetDate, lowTemp FROM forecasts WHERE source = ? AND lowTemp IS NOT NULL", arrayOf<Any>(source))
            .use { c -> buildList { while (c.moveToNext()) add(java.time.LocalDate.ofEpochDay(c.getLong(0) / 86_400_000L) to c.getFloat(1)) } }

        var checkedFull = 0
        var checkedMorning = 0
        lows.forEach { (date, low) ->
            val dayStart = date.atStartOfDay(zone).toInstant().toEpochMilli()
            val dayEnd = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            val morningEnd = date.atTime(9, 0).atZone(zone).toInstant().toEpochMilli()
            val fullDay = hourly.filter { it.first in dayStart until dayEnd }
            val morning = hourly.filter { it.first in dayStart until morningEnd }
            val fullDayHours = (dayEnd - dayStart) / 3_600_000L
            val morningHours = (morningEnd - dayStart) / 3_600_000L
            when {
                fullDay.size.toLong() == fullDayHours -> {
                    val expected = fullDay.minOf { it.second }
                    assertEquals("$date low vs its 00:00–24:00 hourly minimum", expected, low, 0.01f)
                    checkedFull++
                }
                morning.size.toLong() == morningHours -> {
                    val expected = morning.minOf { it.second }
                    assertEquals("$date low vs its 00:00–09:00 hourly minimum fallback", expected, low, 0.01f)
                    checkedMorning++
                }
                else -> {
                    assertEquals("$date is past the hours: Google's shifted day minimum", 40f, low, 0.01f)
                }
            }
        }
        // 72 forecast hours always hold at least two full calendar days.
        assertTrue("expected ≥ 2 fully covered days, checkedFull=$checkedFull checkedMorning=$checkedMorning", checkedFull >= 2)
        assertTrue("expected days past the hourly reach", lows.size > checkedFull + checkedMorning)
    }

    /**
     * plans/261225-calendar-day-hourly-extremes-tomorrow-google.md: on a cold-front day whose
     * evening drops below the morning low, Google persists the full 00:00–24:00 hourly minimum into
     * Room, and an unchanged follow-up fetch still skips `forecast/hours` via [GoogleHourPaging].
     */
    @Test
    fun `cold-front day stores full calendar-day evening low and unchanged repeat fetch still skips hours`() = runTest {
        val zone = java.time.ZoneId.systemDefault()
        val tomorrow = java.time.LocalDate.now(zone).plusDays(1)
        val coldEveningStart = tomorrow.atTime(22, 0).atZone(zone).toInstant().toString()
        hoursTransform = { page ->
            val root = Json.parseToJsonElement(page) as kotlinx.serialization.json.JsonObject
            val forecastHours = root["forecastHours"] as? kotlinx.serialization.json.JsonArray
            if (forecastHours == null) {
                page
            } else {
                val updated = forecastHours.map { el ->
                    val obj = el as kotlinx.serialization.json.JsonObject
                    val startTime = (obj["interval"] as? kotlinx.serialization.json.JsonObject)
                        ?.get("startTime")?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
                    if (startTime == coldEveningStart) {
                        kotlinx.serialization.json.JsonObject(
                            obj.toMutableMap().apply {
                                put(
                                    "temperature",
                                    kotlinx.serialization.json.JsonObject(
                                        mapOf(
                                            "degrees" to kotlinx.serialization.json.JsonPrimitive(46.2),
                                            "unit" to kotlinx.serialization.json.JsonPrimitive("FAHRENHEIT"),
                                        ),
                                    ),
                                )
                            },
                        )
                    } else {
                        el
                    }
                }
                Json.encodeToString(
                    kotlinx.serialization.json.JsonElement.serializer(),
                    kotlinx.serialization.json.JsonObject(root.toMutableMap().apply { put("forecastHours", kotlinx.serialization.json.JsonArray(updated)) }),
                )
            }
        }

        val repo = repository()
        repo.getWeatherData(lat, lon, forceRefresh = true)

        val tomorrowEpoch = tomorrow.toEpochDay() * 86_400_000L
        val storedLow = db.openHelper.readableDatabase
            .query("SELECT lowTemp FROM forecasts WHERE source = ? AND targetDate = ?", arrayOf<Any>(source, tomorrowEpoch))
            .use { c -> assertTrue(c.moveToFirst()); c.getFloat(0) }
        assertEquals("tomorrow low must reflect the 22:00 cold-front minimum", 46.2f, storedLow, 0.01f)

        // Second fetch with unchanged daily reply must still skip all forecast/hours pages.
        repo.getWeatherData(lat, lon, forceRefresh = true)
        assertEquals(
            "unchanged second fetch must keep 3 hour pages from first fetch only",
            3,
            requests.count { it.url.encodedPath.endsWith("forecast/hours:lookup") },
        )
    }

    /** A daily high its own hourly never reaches is logged as DAILY_HOURLY_MISMATCH (WARN), per fetch. */
    @Test
    fun `a daily high far from the fetch's own hourly is logged as a mismatch`() = runTest {
        daysTransform = { days -> days.replace(Regex("""("maxTemperature":\{[^}]*"degrees":)[0-9.]+""")) { it.groupValues[1] + "120" } }
        repository().getWeatherData(lat, lon, forceRefresh = true)

        val logs = db.openHelper.readableDatabase
            .query("SELECT level, message FROM app_logs WHERE tag = ?", arrayOf<Any>(DailyHourlyConsistency.LOG_TAG))
            .use { c -> buildList { while (c.moveToNext()) add(c.getString(0) to c.getString(1)) } }
        assertEquals("one line per fetch", 1, logs.size)
        val (level, message) = logs.single()
        assertEquals("WARN", level)
        assertTrue(message, message.startsWith("source=$source "))
        // Every fully covered day after today: 72 forecast hours hold at least two.
        assertTrue(message, Regex(""":high daily=120\.0 hourly=""").findAll(message).count() >= 2)
        assertTrue("lows come from the hourly morning, so none mismatch: $message", ":low " !in message)
    }

    @Test
    fun `a fetch whose daily agrees with its hourly logs no mismatch`() = runTest {
        repository().getWeatherData(lat, lon, forceRefresh = true)
        assertEquals(0L, count("SELECT COUNT(*) FROM app_logs WHERE tag = ?", DailyHourlyConsistency.LOG_TAG))
    }

    @Test
    fun `a second fetch at the same site skips the quota-limited history call`() = runTest {
        val repo = repository()
        repo.getWeatherData(lat, lon, forceRefresh = true)
        repo.getWeatherData(lat, lon, forceRefresh = true)

        val historyCalls = requests.count { it.url.encodedPath.endsWith("history/hours:lookup") }
        assertEquals("history only for the first fetch at a site", 1, historyCalls)
        // First fetch: current + days + 3 hour pages + history = 6. Second: the same daily reply, so no
        // hour page at all (GoogleHourPaging) = current + days = 2.
        // plans/261128-google-hour-pages-skip-when-daily-unchanged.md
        val hourPages = requests.count { it.url.encodedPath.endsWith("forecast/hours:lookup") }
        assertEquals("3 pages, then none for an unchanged daily forecast", 3, hourPages)
        assertEquals(8, requests.count { it.url.host == "weather.googleapis.com" })
    }

    /** The skip confirms the stored hours on the real Room table; it rewrites nothing (user: no fake data). */
    @Test
    fun `an unchanged second fetch confirms the stored hours and keeps their download time`() = runTest {
        val repo = repository()
        repo.getWeatherData(lat, lon, forceRefresh = true)
        val firstRows = googleRows()
        repo.getWeatherData(lat, lon, forceRefresh = true)
        val rows = googleRows()

        println("confirm: rows=${rows.size} confirmed=${rows.count { it.confirmedAt != null }} logs=${logMessages(com.weatherwidget.shared.util.ForecastPersistRun.CONFIRM_TAG)}")
        assertEquals("no new run: the hours were not downloaded again", firstRows.size, rows.size)
        assertEquals(firstRows.map { it.fetchedAt }, rows.map { it.fetchedAt })
        assertEquals(firstRows.map { it.temperature }, rows.map { it.temperature })
        val now = System.currentTimeMillis()
        val ahead = rows.filter { it.dateTime > now + 60_000L }
        assertTrue(ahead.isNotEmpty())
        assertTrue("every hour ahead is confirmed", ahead.all { it.confirmedAt != null && it.confirmedAt!! >= it.fetchedAt })
        assertEquals(1, logMessages(com.weatherwidget.shared.util.ForecastPersistRun.CONFIRM_TAG).size)
        assertTrue(
            logMessages(GoogleWeatherApi.HOURS_PAGES_TAG).toString(),
            logMessages(GoogleWeatherApi.HOURS_PAGES_TAG).last().startsWith("pages=0 reason=unchanged"),
        )
    }

    private suspend fun googleRows() =
        db.hourlyForecastHistoryDao().getAllInDateTimeRange(0L, Long.MAX_VALUE).filter { it.source == source }.sortedWith(compareBy({ it.dateTime }, { it.fetchedAt }))

    private fun logMessages(tag: String): List<String> = db.openHelper.readableDatabase
        .query("SELECT message FROM app_logs WHERE tag = ? ORDER BY id", arrayOf<Any>(tag))
        .use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }

    // --- No refill (plans/261027-remove-google-history-refill.md): stale elapsed hours stay as forecast ---

    private val hourMs = 3_600_000L
    private val nowHour get() = Instant.now().truncatedTo(ChronoUnit.HOURS).toEpochMilli()
    /** Elapsed hours inside the 24 h history window, all kept from one fetch 30 h ago (2026-10-09's shape). */
    private val staleHours get() = (3..20).map { nowHour - it * hourMs }

    /** Live rows with an old fetchedAt, and one history snapshot so the site is not "fresh". */
    private suspend fun seedStaleHours() {
        val fetchedAt = nowHour - 30 * hourMs
        val key = com.weatherwidget.data.local.LocationMatch
        db.hourlyForecastDao().insertAll(
            staleHours.map {
                com.weatherwidget.data.local.HourlyForecastEntity(
                    dateTime = it, locationLat = key.quantize(lat), locationLon = key.quantize(lon),
                    temperature = 99f, condition = "Clear", source = source, fetchedAt = fetchedAt,
                )
            },
        )
        db.hourlyForecastHistoryDao().insertAll(
            listOf(
                com.weatherwidget.data.local.HourlyForecastEntity(
                    dateTime = staleHours.last(), locationLat = key.quantize(lat), locationLon = key.quantize(lon),
                    temperature = 99f, condition = "Clear", source = source,
                    timestampToGroupPredictions = fetchedAt, fetchedAt = fetchedAt,
                ),
            ),
        )
    }

    private fun liveTemp(dateTime: Long): Long = count(
        "SELECT CAST(temperature AS INTEGER) FROM hourly_forecasts WHERE source = ? AND dateTime = ?",
        source, dateTime,
    )

    /** The History screen's Refresh, on any day: a covered site never spends `history/hours` quota. */
    @Test
    fun `a history refresh leaves stale hours and skips history on a covered site`() = runTest {
        seedStaleHours()

        repository().fetchSourceOnDemand(lat, lon, WeatherSource.GOOGLE_WEATHER, request = null, userRefresh = true)

        assertEquals(0, requests.count { it.url.encodedPath.endsWith("history/hours:lookup") })
        staleHours.forEach { assertEquals(99L, liveTemp(it)) }
    }

    /** A tapped day's forced sync (HourlyOnDemand) asks Google for that day's horizon, every page. */
    @Test
    fun `a sync with an on-demand horizon asks for it`() = runTest {
        val context = com.weatherwidget.widget.ForecastFetchContext(
            isCharging = true,
            isScreenInteractive = true,
            batteryLevel = 100,
            activeSourceIds = setOf(source),
            hourlyAhead = com.weatherwidget.data.remote.HourlyOnDemand.Request(source, 120),
        )
        repository().getWeatherData(lat, lon, forceRefresh = true, fetchContext = context)

        val hourPages = requests.filter { it.url.encodedPath.endsWith("forecast/hours:lookup") }
        assertTrue(hourPages.isNotEmpty())
        assertTrue(hourPages.all { it.url.parameters["hours"] == "120" })
    }

    /**
     * A tapped or panned-to day (plans/261009-on-demand-hourly-shared-single-source-fetch.md): the
     * source's own fetch-and-save, nothing else — its hours stored live, its daily rows saved, no
     * history call, no other source.
     */
    @Test
    fun `an on-demand fetch runs that source alone, asks the day's horizon, and stores it`() = runTest {
        val answered = repository().fetchSourceOnDemand(
            lat,
            lon,
            WeatherSource.GOOGLE_WEATHER,
            com.weatherwidget.data.remote.HourlyOnDemand.Request(source, 120),
        )

        assertTrue(answered)
        assertTrue("only Google", requests.all { it.url.host == "weather.googleapis.com" })
        assertEquals("no history call on demand", 0, requests.count { it.url.encodedPath.endsWith("history/hours:lookup") })
        val hourPages = requests.filter { it.url.encodedPath.endsWith("forecast/hours:lookup") }
        assertTrue(hourPages.isNotEmpty() && hourPages.all { it.url.parameters["hours"] == "120" })
        assertTrue("hours stored live", count("SELECT COUNT(*) FROM hourly_forecasts WHERE source = ?", source) >= 60)
        assertTrue("daily rows saved", count("SELECT COUNT(DISTINCT targetDate) FROM forecasts WHERE source = ?", source) >= 7)
    }

    /** targetDate -> (day, night) precip on the newest batch of Google daily rows. */
    private fun storedPeriods(): Map<Long, Pair<Int?, Int?>> =
        db.openHelper.readableDatabase.query(
            "SELECT targetDate, daytimePrecipProbability, nighttimePrecipProbability FROM forecasts " +
                "WHERE source = ? AND lastConfirmedAt = (SELECT MAX(lastConfirmedAt) FROM forecasts WHERE source = ?)",
            arrayOf(source, source),
        ).use { c ->
            buildMap {
                while (c.moveToNext()) {
                    put(c.getLong(0), (if (c.isNull(1)) null else c.getInt(1)) to (if (c.isNull(2)) null else c.getInt(2)))
                }
            }
        }

    /**
     * A one-page fetch returns 24 h. Day/night precip are resolved from the hourly rows as stored
     * (shared DailyPrecipPeriods), so days 2–3 keep the values the full fetch gave them instead of
     * dropping to the provider-only value or null.
     */
    @Test
    fun `a fetch that skips the hour pages keeps day and night precip from the stored hours`() = runTest {
        val repo = repository()
        repo.getWeatherData(lat, lon, forceRefresh = true)
        val afterFull = storedPeriods()
        val firstFetchRequests = requests.size
        repo.getWeatherData(lat, lon, forceRefresh = true)
        // Every request, split by fetch, so a short count says which fetch skipped a page.
        fun describe(list: List<io.ktor.client.request.HttpRequestData>) =
            list.joinToString { "${it.url.encodedPath.split('/').takeLast(2).joinToString("/")}?pageToken=${it.url.parameters["pageToken"] ?: "-"}" }
        // Flaky in full runs only (2026-10-13: 3 instead of 4); what each fetch planned and paged.
        val planLogs = listOf("FETCH_PLAN", "GOOGLE_HOURS_PAGES", "HOURLY_FETCH").flatMap { tag ->
            db.appLogDao().getLogsByTag(tag, 20).map { "${it.timestamp} $tag ${it.message}" }
        }.sorted()
        assertEquals(
            "second fetch must skip every hour page (unchanged daily); first=[${describe(requests.take(firstFetchRequests))}] " +
                "second=[${describe(requests.drop(firstFetchRequests))}] logs=$planLogs",
            3,
            requests.count { it.url.encodedPath.endsWith("forecast/hours:lookup") },
        )
        val afterSkip = storedPeriods()

        val hourlyCovered = afterFull.filterValues { (d, n) -> d != null || n != null }.keys
        assertTrue("fixture should give several days hourly-derived periods", hourlyCovered.size >= 3)
        hourlyCovered.forEach { date -> assertEquals("date=$date", afterFull[date], afterSkip[date]) }
    }

    /**
     * forecast/hours has its own daily quota. Spending it must not cost the daily forecast or put a
     * source failure on every view (user, 2026-10-07): the daily rows are saved, only the hourly
     * product is recorded as blocked.
     */
    @Test
    fun `an hours-only quota 429 still saves the daily forecast and blocks only hourly`() = runTest {
        hoursErrorBody = """{"error":{"code":429,"status":"RESOURCE_EXHAUSTED","details":[{"metadata":{""" +
            """"quota_unit":"1/d/{project}","quota_limit":"ForecastHoursQueriesPerDay",""" +
            """"quota_metric":"weather.googleapis.com/forecast/hours"}}]}}"""
        com.weatherwidget.data.remote.SourceQuotaBlocks.reset()
        repository().getWeatherData(lat, lon, forceRefresh = true)

        assertTrue("daily rows saved", count("SELECT COUNT(DISTINCT targetDate) FROM forecasts WHERE source = ?", source) >= 7)
        assertEquals("no hourly rows from a refused product", 0L, count("SELECT COUNT(*) FROM hourly_forecasts WHERE source = ?", source))
        io.mockk.verify(exactly = 0) { widgetStateManager.recordSourceFetchFailure(WeatherSource.GOOGLE_WEATHER, any(), any()) }
        io.mockk.verify { widgetStateManager.recordProductQuota(WeatherSource.GOOGLE_WEATHER, com.weatherwidget.data.model.ForecastProduct.HOURLY, any(), any()) }
        io.mockk.verify { widgetStateManager.clearProductQuota(WeatherSource.GOOGLE_WEATHER, com.weatherwidget.data.model.ForecastProduct.DAILY) }
        com.weatherwidget.data.remote.SourceQuotaBlocks.reset()
    }
}
