package com.weatherwidget.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.semantics.SemanticsProperties
import com.weatherwidget.data.local.desktop.DesktopWeatherDao
import com.weatherwidget.data.local.desktop.DesktopWeatherDatabase
import com.weatherwidget.shared.graph.DaySourceComparison
import com.weatherwidget.test.category.LongDuration
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.time.format.TextStyle
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Forecast Comparison' "All sources for <day>" card through [ForecastComparisonContent] and the real
 * SQLite reads: sorted by high with Android's short names (`ForecastComparisonSourcesRoboTest`).
 * plans/261105-all-sources-day-comparison.md
 */
@Category(LongDuration::class)
class DesktopForecastComparisonSourcesTest {
    private val composeTestRule = createComposeRule()

    private lateinit var tempDir: Path
    private lateinit var db: DesktopWeatherDatabase
    private lateinit var ioExecutor: ExecutorService
    private lateinit var ioDispatcher: ExecutorCoroutineDispatcher

    // Outer rule runs after composeTestRule disposes the composition and drains any in-flight
    // loadComparison() JDBC reads before deleting tempDir (prevents SQLITE_CANTOPEN race).
    private val tempDirRule = object : ExternalResource() {
        override fun before() {
            tempDir = Files.createTempDirectory("desktop-source-compare")
            db = DesktopWeatherDatabase(tempDir.resolve("weather.db")).apply { initialize() }
            ioExecutor = Executors.newSingleThreadExecutor()
            ioDispatcher = ioExecutor.asCoroutineDispatcher()
            DesktopSourceViews.install(DesktopWeatherDao(db), executor = { it.run() })
        }

        override fun after() {
            ioExecutor.shutdown()
            ioExecutor.awaitTermination(5, TimeUnit.SECONDS)
            DesktopSourceViews.install(null)
            tempDir.toFile().deleteRecursively()
        }
    }

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(tempDirRule).around(composeTestRule)

    private val lat = 37.42
    private val lon = -122.08
    private val config = DesktopConfig(
        lat = lat,
        lon = lon,
        label = "Mountain View",
        settings = DesktopSettings(visibleSources = listOf("NWS", "OPEN_METEO", "SILURIAN"), weatherSource = "NWS"),
    )

    private fun seed(source: String, high: Float, low: Float, ageMs: Long, noonCloud: Int? = null, dayMax: Int? = null, dayOffset: Long = 1) {
        val today = LocalDate.now()
        val fetched = System.currentTimeMillis() - ageMs
        db.getConnection().use { conn ->
            conn.prepareStatement(
                "INSERT INTO forecasts (targetDate, dateOfPrediction, locationLat, locationLon, highTemp, lowTemp, condition, " +
                    "isClimateNormal, source, lastConfirmedAt, fetchedAt, noonCloudPercent, hourlyDayPrecipMax) VALUES (?, ?, ?, ?, ?, ?, 'Cloudy', 0, ?, ?, ?, ?, ?)",
            ).use { stmt ->
                listOf<Any?>(
                    today.plusDays(dayOffset).toEpochDay() * 86_400_000L, today.toEpochDay() * 86_400_000L, lat, lon, high, low,
                    source, fetched, fetched, noonCloud, dayMax,
                ).forEachIndexed { i, v -> stmt.setObject(i + 1, v) }
                stmt.executeUpdate()
            }
        }
    }

    @Test
    fun `all sources card lists tomorrow's forecasts sorted by high with short names`() {
        seed("NWS", 66f, 50f, ageMs = 3_600_000L)
        seed("OPEN_METEO", 68f, 52f, ageMs = 2 * 3_600_000L, noonCloud = 40, dayMax = 15)
        val tomorrow = LocalDate.now().plusDays(1)

        composeTestRule.setContent {
            ForecastComparisonContent(weatherDao = DesktopWeatherDao(db), config = config, initialDate = tomorrow, onClose = {}, ioDispatcher = ioDispatcher)
        }
        composeTestRule.waitForIdle()
        composeTestRule.waitUntil(timeoutMillis = 10_000) {
            composeTestRule.onAllNodesWithText("Silur").fetchSemanticsNodes().isNotEmpty()
        }

        val title = "All sources for ${tomorrow.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.getDefault())} " +
            "${tomorrow.month.getDisplayName(TextStyle.SHORT, Locale.getDefault())} ${tomorrow.dayOfMonth}"
        composeTestRule.onNodeWithText(title).assertExists()
        fun rowTexts(i: Int): List<String> =
            composeTestRule.onNodeWithTag("source_compare_row_$i", useUnmergedTree = true)
                .fetchSemanticsNode().children.map { it.config[SemanticsProperties.Text].joinToString() }
        val rows = (0..2).map { rowTexts(it) }
        println("DesktopForecastComparisonSourcesTest rows: $rows")
        assertEquals(listOf("Meteo", "NWS", "Silur"), rows.map { it.first() })
        assertEquals(listOf("Meteo", "68°", "52°", "15%", "—", "—", "40%", "2h"), rows[0])
        assertEquals("1h", rows[1].last())
        assertEquals(List(7) { "—" }, rows[2].drop(1))
        assertTrue(composeTestRule.onAllNodesWithText("68°").fetchSemanticsNodes().isNotEmpty())
        assertTrue(composeTestRule.onAllNodesWithText("40%").fetchSemanticsNodes().isNotEmpty())
        assertTrue(composeTestRule.onAllNodesWithText("2h").fetchSemanticsNodes().isNotEmpty())
        assertTrue(composeTestRule.onAllNodesWithText("1h").fetchSemanticsNodes().isNotEmpty())
        val legend = composeTestRule.onNodeWithTag("source_compare_legend", useUnmergedTree = true)
            .fetchSemanticsNode().config[SemanticsProperties.Text].joinToString()
        println("DesktopForecastComparisonSourcesTest legend: $legend")
        assertTrue(legend, legend.startsWith("Day highest hourly chance, 8am–8pm\nPeak hour of the highest daytime chance\n"))
        assertTrue(legend, legend.contains("\nCloud cloud cover at noon\n"))
        assertTrue(legend, legend.endsWith("Age time since the source last confirmed this forecast; grey after 24 h\n$APPLY_ORDER_LABEL $APPLY_ORDER_NOTE"))
        assertTrue(legend, legend.endsWith("\nSet API order puts your weather sources in this table's order; the top one becomes your primary source."))
        assertEquals(
            "every legend column has text",
            DaySourceComparison.legendColumns(showAmount = true, showFog = true, showNightAmount = true, showDewSpread = true).toSet(),
            LEGEND_TEXT.keys,
        )
    }

    @Test
    fun `clicking a header sorts by that column, again reverses it, and the sort is reported for saving`() {
        // NWS: hotter but drier; Open-Meteo: cooler but wetter. Default (high) puts NWS first.
        seed("NWS", 70f, 50f, ageMs = 3_600_000L, dayMax = 10)
        seed("OPEN_METEO", 68f, 52f, ageMs = 2 * 3_600_000L, dayMax = 60)
        val tomorrow = LocalDate.now().plusDays(1)
        val saved = mutableListOf<String>()

        composeTestRule.setContent {
            ForecastComparisonContent(
                weatherDao = DesktopWeatherDao(db), config = config, initialDate = tomorrow, onClose = {},
                // The sort is the window's own save (never the source): read it off that channel.
                saves = DataWindowSaves(window = { saved += it.sourceCompareSort.orEmpty() }, sourceSwitch = {}),
                ioDispatcher = ioDispatcher,
            )
        }
        composeTestRule.waitUntil(timeoutMillis = 10_000) {
            composeTestRule.onAllNodesWithText("Silur").fetchSemanticsNodes().isNotEmpty()
        }
        fun sourcesInOrder(): List<String> = (0..2).map {
            composeTestRule.onNodeWithTag("source_compare_row_$it", useUnmergedTree = true)
                .fetchSemanticsNode().children.first().config[SemanticsProperties.Text].joinToString()
        }.also { println("DesktopForecastComparisonSourcesTest order: $it saved=$saved") }

        assertEquals(listOf("NWS", "Meteo", "Silur"), sourcesInOrder())
        composeTestRule.onNodeWithText("High ▾").assertExists()

        composeTestRule.onNodeWithTag("source_compare_header_4", useUnmergedTree = true).performClick()
        composeTestRule.waitForIdle()
        assertEquals(listOf("Meteo", "NWS", "Silur"), sourcesInOrder())
        composeTestRule.onNodeWithText("Day ▾").assertExists()
        composeTestRule.onNodeWithText("High").assertExists()

        composeTestRule.onNodeWithTag("source_compare_header_4", useUnmergedTree = true).performClick()
        composeTestRule.waitForIdle()
        assertEquals("blank stays last when reversed", listOf("NWS", "Meteo", "Silur"), sourcesInOrder())
        composeTestRule.onNodeWithText("Day ▴").assertExists()

        // Clicking Low starts low-to-high (NWS 50 before Meteo 52), then flips high-to-low.
        composeTestRule.onNodeWithTag("source_compare_header_2", useUnmergedTree = true).performClick()
        composeTestRule.waitForIdle()
        assertEquals("Low starts low-to-high", listOf("NWS", "Meteo", "Silur"), sourcesInOrder())
        composeTestRule.onNodeWithText("Low ▴").assertExists()

        composeTestRule.onNodeWithTag("source_compare_header_2", useUnmergedTree = true).performClick()
        composeTestRule.waitForIdle()
        assertEquals("Low second click reverses to high-to-low", listOf("Meteo", "NWS", "Silur"), sourcesInOrder())
        composeTestRule.onNodeWithText("Low ▾").assertExists()
        assertEquals(listOf("DAY_RAIN:desc", "DAY_RAIN:asc", "LOW:asc", "LOW:desc"), saved)
    }

    @Test
    fun `a saved sort is applied when the window opens`() {
        seed("NWS", 70f, 50f, ageMs = 3_600_000L, dayMax = 10)
        seed("OPEN_METEO", 68f, 52f, ageMs = 2 * 3_600_000L, dayMax = 60)
        val tomorrow = LocalDate.now().plusDays(1)
        composeTestRule.setContent {
            ForecastComparisonContent(
                weatherDao = DesktopWeatherDao(db), config = config.copy(sourceCompareSort = "DAY_RAIN:desc"),
                initialDate = tomorrow, onClose = {}, ioDispatcher = ioDispatcher,
            )
        }
        composeTestRule.waitUntil(timeoutMillis = 10_000) {
            composeTestRule.onAllNodesWithText("Silur").fetchSemanticsNodes().isNotEmpty()
        }
        val first = composeTestRule.onNodeWithTag("source_compare_row_0", useUnmergedTree = true)
            .fetchSemanticsNode().children.first().config[SemanticsProperties.Text].joinToString()
        println("DesktopForecastComparisonSourcesTest saved-sort first row: $first")
        assertEquals("Meteo", first)
        composeTestRule.onNodeWithText("Day ▾").assertExists()
    }

    @Test
    fun `today - a source whose later fetch left today out gets a starred age and the footnote`() {
        // Desktop 2026-11-13: Silurian today 12:10, tomorrow 16:59 (UTC days after 4 PM Pacific).
        seed("NWS", 63f, 54f, ageMs = 60_000L, dayOffset = 0)
        seed("NWS", 65f, 48f, ageMs = 60_000L, dayOffset = 1)
        seed("SILURIAN", 64f, 53f, ageMs = 5 * 3_600_000L, dayOffset = 0)
        seed("SILURIAN", 66f, 50f, ageMs = 12 * 60_000L, dayOffset = 1)
        composeTestRule.setContent {
            ForecastComparisonContent(weatherDao = DesktopWeatherDao(db), config = config, initialDate = LocalDate.now(), onClose = {}, ioDispatcher = ioDispatcher)
        }
        composeTestRule.waitForIdle()
        composeTestRule.waitUntil(timeoutMillis = 10_000) {
            composeTestRule.onAllNodesWithText("5h*").fetchSemanticsNodes().isNotEmpty()
        }
        val legend = composeTestRule.onNodeWithTag("source_compare_legend", useUnmergedTree = true)
            .fetchSemanticsNode().config[SemanticsProperties.Text].joinToString()
        println("DesktopForecastComparisonSourcesTest today legend: $legend")
        assertTrue(legend, legend.endsWith("grey after 24 h\n* $STAR_NOTE\n$APPLY_ORDER_LABEL $APPLY_ORDER_NOTE"))
        assertTrue("NWS is not starred", composeTestRule.onAllNodesWithText("1m").fetchSemanticsNodes().isNotEmpty())
    }

    @Test
    fun `clicking Set API order saves reordered visibleSources through sourceOrder channel and disables button`() {
        // NWS: hotter (70°) but drier (10%); Open-Meteo: cooler (68°) but wetter (60%).
        seed("NWS", 70f, 50f, ageMs = 3_600_000L, dayMax = 10)
        seed("OPEN_METEO", 68f, 52f, ageMs = 2 * 3_600_000L, dayMax = 60)
        val tomorrow = LocalDate.now().plusDays(1)
        var liveConfig by mutableStateOf(config)
        val saveLabels = mutableListOf<String>()

        composeTestRule.setContent {
            ForecastComparisonContent(
                weatherDao = DesktopWeatherDao(db),
                config = liveConfig,
                initialDate = tomorrow,
                onClose = {},
                saves = DataWindowSaves.forForecastComparison { next, label ->
                    saveLabels += label
                    liveConfig = resolveDesktopConfigSave(liveConfig, next, label).config
                },
                ioDispatcher = ioDispatcher,
            )
        }
        composeTestRule.waitUntil(timeoutMillis = 10_000) {
            composeTestRule.onAllNodesWithText("Silur").fetchSemanticsNodes().isNotEmpty()
        }

        // Default High sort matches [NWS, OPEN_METEO, SILURIAN]: button starts disabled.
        composeTestRule.onNodeWithTag("source_compare_apply_order").assertIsNotEnabled()

        // Click Rain header -> [OPEN_METEO, NWS, SILURIAN]: button becomes enabled.
        composeTestRule.onNodeWithTag("source_compare_header_4", useUnmergedTree = true).performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("source_compare_apply_order").assertIsEnabled()

        // Click "Set API order": saves via COMPARISON_SOURCE_ORDER, keeps weatherSource, disables button.
        composeTestRule.onNodeWithTag("source_compare_apply_order").performClick()
        composeTestRule.waitForIdle()

        println("DesktopForecastComparisonSourcesTest applyOrder: sources=${liveConfig.settings.visibleSources} labels=$saveLabels")
        assertEquals(listOf("OPEN_METEO", "NWS", "SILURIAN"), liveConfig.settings.visibleSources)
        assertEquals("NWS", liveConfig.settings.weatherSource)
        assertEquals(ConfigSaveSource.COMPARISON_SOURCE_ORDER, saveLabels.last())
        composeTestRule.onNodeWithTag("source_compare_apply_order").assertIsNotEnabled()
    }

    /**
     * Settings adds or removes a source while the window stays open: "All sources" follows at once.
     * A removal writes nothing to the DB, so no dataUpdateCount bump reloads it; the old window kept
     * the removed row until something else reloaded it.
     */
    @Test
    fun `removing and adding a source in Settings updates the open window without a data write`() {
        seed("NWS", 70f, 50f, ageMs = 3_600_000L)
        seed("OPEN_METEO", 68f, 52f, ageMs = 2 * 3_600_000L)
        val tomorrow = LocalDate.now().plusDays(1)
        var liveConfig by mutableStateOf(config)
        composeTestRule.setContent {
            ForecastComparisonContent(weatherDao = DesktopWeatherDao(db), config = liveConfig, initialDate = tomorrow, onClose = {}, ioDispatcher = ioDispatcher)
        }
        fun shown(text: String) = composeTestRule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        composeTestRule.waitUntil(timeoutMillis = 10_000) { shown("Silur") }
        assertTrue(shown("Meteo"))

        // Settings removes Silurian; the window stays composed with the same dataUpdateCount.
        liveConfig = liveConfig.copy(settings = liveConfig.settings.copy(visibleSources = listOf("NWS", "OPEN_METEO")))
        composeTestRule.waitUntil(timeoutMillis = 10_000) { !shown("Silur") }
        println("DesktopForecastComparisonSourcesTest after remove: Silur=${shown("Silur")} Meteo=${shown("Meteo")}")
        assertTrue("remaining sources still listed", shown("Meteo"))

        // Settings adds Silurian back (no fetch has landed yet): its blank row appears.
        liveConfig = liveConfig.copy(settings = liveConfig.settings.copy(visibleSources = listOf("NWS", "OPEN_METEO", "SILURIAN")))
        composeTestRule.waitUntil(timeoutMillis = 10_000) { shown("Silur") }
        println("DesktopForecastComparisonSourcesTest after add: Silur=${shown("Silur")}")
        composeTestRule.onNodeWithText("Loading…").assertDoesNotExist()
    }

    @Test
    fun `graph mode toggle is hidden on today and shown on past days near the graphs`() {
        seed("NWS", 70f, 50f, ageMs = 3_600_000L, dayOffset = 0)
        seed("NWS", 66f, 48f, ageMs = 3_600_000L, dayOffset = -1)

        composeTestRule.setContent {
            ForecastComparisonContent(
                weatherDao = DesktopWeatherDao(db),
                config = config,
                initialDate = LocalDate.now(),
                onClose = {},
                ioDispatcher = ioDispatcher,
            )
        }
        composeTestRule.waitUntil(timeoutMillis = 10_000) {
            composeTestRule.onAllNodesWithText("Silur").fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithTag("graph_mode_button").assertDoesNotExist()

        // Navigate back to yesterday: the mode toggle appears and switches Evolution <-> Error.
        composeTestRule.onNodeWithTag("prev_day_button").performClick()
        composeTestRule.waitUntil(timeoutMillis = 10_000) {
            composeTestRule.onAllNodesWithText("Mode: Evolution").fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithTag("graph_mode_button").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Mode: Error").assertExists()
    }

    /**
     * The Now column (header rain %) through the real SQLite rows and the shared runner: today, a wide
     * table shows it under the "Rain" group; shrinking the same composition drops it, widening brings
     * it back (plans/261120-all-sources-header-rain-column.md).
     */
    @Test
    fun `today's Now column appears and disappears as the window width changes`() {
        seed("NWS", 66.4f, 50.2f, ageMs = 3_600_000L, noonCloud = 80, dayMax = 30, dayOffset = 0)
        seed("OPEN_METEO", 68.1f, 52.6f, ageMs = 2 * 3_600_000L, noonCloud = 40, dayMax = 70, dayOffset = 0)
        val today = LocalDate.now()
        val zone = java.time.ZoneId.systemDefault()
        val dao = DesktopWeatherDao(db)
        val fetched = System.currentTimeMillis()
        // Every hour from yesterday evening to tomorrow morning, so "now + 1 h" is covered at any test time.
        val hours = (-6..33).map { today.atStartOfDay(zone).plusHours(it.toLong()).toInstant().toEpochMilli() }
        for ((source, chance) in listOf("NWS" to 30, "OPEN_METEO" to 70)) {
            dao.upsertHourlyForecasts(
                lat, lon, source,
                hours.map {
                    com.weatherwidget.data.model.HourlyForecast(
                        it, 60f, "Cloudy", precipProbability = chance, source = source, fetchedAt = fetched,
                        locationLat = lat, locationLon = lon,
                    )
                },
            )
        }
        var widthDp by mutableStateOf(1000)
        composeTestRule.setContent {
            Box(Modifier.width(widthDp.dp)) {
                ForecastComparisonContent(weatherDao = dao, config = config, initialDate = today, onClose = {}, ioDispatcher = ioDispatcher)
            }
        }
        composeTestRule.waitUntil(timeoutMillis = 10_000) {
            composeTestRule.onAllNodesWithText("Silur").fetchSemanticsNodes().isNotEmpty()
        }
        val nowTag = "source_compare_header_${DaySourceComparison.HEADER_RAIN_COLUMN}"
        fun shown(tag: String) =
            composeTestRule.onAllNodes(androidx.compose.ui.test.hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        fun rowTexts(i: Int): List<String> =
            composeTestRule.onNodeWithTag("source_compare_row_$i", useUnmergedTree = true)
                .fetchSemanticsNode().children.map { it.config[SemanticsProperties.Text].joinToString() }

        println("DesktopForecastComparisonSourcesTest wide rows: ${(0..2).map { rowTexts(it) }}")
        assertTrue("wide: Now shown", shown(nowTag))
        assertTrue("Rain group label", shown("source_compare_rain_group"))
        val meteo = (0..2).map { rowTexts(it) }.first { it.first() == "Meteo" }
        assertEquals("Meteo's Now = its header chance", "70%", meteo[3])
        val legend = composeTestRule.onNodeWithTag("source_compare_legend", useUnmergedTree = true)
            .fetchSemanticsNode().config[SemanticsProperties.Text].joinToString()
        assertTrue(legend, legend.startsWith("Now ${nowLegend(1)}\nDay "))
        // A look at the real rendering (Rain label vs Low), kept as a diagnostic.
        val shot = java.io.File("build/test-screens/source_compare_wide.png").apply { parentFile.mkdirs() }
        javax.imageio.ImageIO.write(
            composeTestRule.onRoot().captureToImage().toAwtImage(), "png", shot,
        )
        println("DesktopForecastComparisonSourcesTest screenshot: ${shot.absolutePath}")

        widthDp = 420
        composeTestRule.waitForIdle()
        println("DesktopForecastComparisonSourcesTest narrow rows: ${(0..2).map { rowTexts(it) }}")
        assertTrue("narrow: Now dropped", !shown(nowTag))
        assertTrue("Rain group still over Day..", shown("source_compare_rain_group"))
        assertTrue("Day column still shown", shown("source_compare_header_${DaySourceComparison.SortColumn.DAY_RAIN.ordinal}"))

        widthDp = 1000
        composeTestRule.waitForIdle()
        assertTrue("widened again: Now back", shown(nowTag))
    }

    @Test
    fun `night rain amount column appears and disappears dynamically with width and hides when all zero or null`() {
        val tomorrow = LocalDate.now().plusDays(1)
        val zone = java.time.ZoneId.systemDefault()
        val dao = DesktopWeatherDao(db)
        val fetched = System.currentTimeMillis()
        seed("NWS", 66.4f, 50.2f, ageMs = 3_600_000L, noonCloud = 80, dayMax = 60, dayOffset = 1)
        seed("OPEN_METEO", 68.1f, 52.6f, ageMs = 2 * 3_600_000L, noonCloud = 40, dayMax = 70, dayOffset = 1)

        // Both day (8am..7pm) and preceding night ((tomorrow-1) 8pm..tomorrow 7am) have positive rain for Open-Meteo,
        // while NWS has 0 mm over the night.
        val nightHours = (0 until 12).map {
            tomorrow.minusDays(1).atTime(20, 0).plusHours(it.toLong()).atZone(zone).toInstant().toEpochMilli()
        }
        val dayHours = (8 until 20).map {
            tomorrow.atTime(it, 0).atZone(zone).toInstant().toEpochMilli()
        }
        dao.upsertHourlyForecasts(
            lat, lon, "OPEN_METEO",
            nightHours.map {
                com.weatherwidget.data.model.HourlyForecast(
                    it, 52f, "Rain", precipProbability = 80, precipAmountMm = 1.0f,
                    source = "OPEN_METEO", fetchedAt = fetched, locationLat = lat, locationLon = lon,
                )
            } + dayHours.map {
                com.weatherwidget.data.model.HourlyForecast(
                    it, 60f, "Rain", precipProbability = 70, precipAmountMm = 0.5f,
                    source = "OPEN_METEO", fetchedAt = fetched, locationLat = lat, locationLon = lon,
                )
            },
        )
        dao.upsertHourlyForecasts(
            lat, lon, "NWS",
            nightHours.map {
                com.weatherwidget.data.model.HourlyForecast(
                    it, 52f, "Cloudy", precipProbability = 10, precipAmountMm = 0f,
                    source = "NWS", fetchedAt = fetched, locationLat = lat, locationLon = lon,
                )
            },
        )

        var widthDp by mutableStateOf(700)
        composeTestRule.setContent {
            Box(Modifier.width(widthDp.dp)) {
                ForecastComparisonContent(weatherDao = dao, config = config, initialDate = tomorrow, onClose = {}, ioDispatcher = ioDispatcher)
            }
        }
        composeTestRule.waitUntil(timeoutMillis = 10_000) {
            composeTestRule.onAllNodesWithText("Silur").fetchSemanticsNodes().isNotEmpty()
        }
        val nightAmtTag = "source_compare_header_${DaySourceComparison.NIGHT_AMOUNT_COLUMN}"
        fun shown(tag: String) =
            composeTestRule.onAllNodes(androidx.compose.ui.test.hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        fun legendTextNow(): String =
            composeTestRule.onNodeWithTag("source_compare_legend", useUnmergedTree = true)
                .fetchSemanticsNode().config[SemanticsProperties.Text].joinToString()

        assertTrue("wide: Night Total shown", shown(nightAmtTag))
        val expectedNightAmtLegend = "Total ${nightAmountLegend(tomorrow)}"
        assertTrue("wide legend includes Night Total: ${legendTextNow()}", legendTextNow().contains(expectedNightAmtLegend))

        // Narrow window: no room for both Day Total and Night Total -> Night Total and its legend line disappear.
        widthDp = 360
        composeTestRule.waitForIdle()
        assertTrue("narrow: Night Total dropped", !shown(nightAmtTag))
        assertTrue("narrow legend omits Night Total: ${legendTextNow()}", !legendTextNow().contains(expectedNightAmtLegend))

        // Widening brings Night Total back.
        widthDp = 700
        composeTestRule.waitForIdle()
        assertTrue("widened again: Night Total back", shown(nightAmtTag))
        assertTrue("widened legend restores Night Total", legendTextNow().contains(expectedNightAmtLegend))
    }

    @Test
    fun `night rain amount column stays hidden at wide width when all night amounts are zero or null`() {
        val tomorrow = LocalDate.now().plusDays(1)
        val zone = java.time.ZoneId.systemDefault()
        val dao = DesktopWeatherDao(db)
        val fetched = System.currentTimeMillis()
        seed("NWS", 66.4f, 50.2f, ageMs = 3_600_000L, dayOffset = 1)
        seed("OPEN_METEO", 68.1f, 52.6f, ageMs = 2 * 3_600_000L, dayOffset = 1)
        val nightHours = (0 until 12).map {
            tomorrow.minusDays(1).atTime(20, 0).plusHours(it.toLong()).atZone(zone).toInstant().toEpochMilli()
        }
        dao.upsertHourlyForecasts(
            lat, lon, "NWS",
            nightHours.map {
                com.weatherwidget.data.model.HourlyForecast(
                    it, 52f, "Clear", precipProbability = 0, precipAmountMm = 0f,
                    source = "NWS", fetchedAt = fetched, locationLat = lat, locationLon = lon,
                )
            },
        )
        composeTestRule.setContent {
            Box(Modifier.width(1000.dp)) {
                ForecastComparisonContent(weatherDao = dao, config = config, initialDate = tomorrow, onClose = {}, ioDispatcher = ioDispatcher)
            }
        }
        composeTestRule.waitUntil(timeoutMillis = 10_000) {
            composeTestRule.onAllNodesWithText("Silur").fetchSemanticsNodes().isNotEmpty()
        }
        val nightAmtTag = "source_compare_header_${DaySourceComparison.NIGHT_AMOUNT_COLUMN}"
        assertTrue(
            "all zero/null -> Night Total never added",
            composeTestRule.onAllNodes(androidx.compose.ui.test.hasTestTag(nightAmtTag), useUnmergedTree = true).fetchSemanticsNodes().isEmpty(),
        )
    }

    @Test
    fun `today table shows forecast T-Td legend wording and Observed T-Td ground truth line`() {
        val today = LocalDate.now()
        val zone = java.time.ZoneId.systemDefault()
        val now = java.time.LocalDateTime.now()
        val nowMs = now.atZone(zone).toInstant().toEpochMilli()
        val h0 = now.truncatedTo(java.time.temporal.ChronoUnit.HOURS).atZone(zone).toInstant().toEpochMilli()
        val h1 = h0 + 3_600_000L
        val dao = DesktopWeatherDao(db)
        seed("NWS", 61f, 40f, ageMs = 180_000L, dayOffset = 0)
        seed("OPEN_METEO", 58.3f, 46.5f, ageMs = 120_000L, dayOffset = 0)
        dao.upsertHourlyForecasts(
            lat, lon, "NWS",
            listOf(
                com.weatherwidget.data.model.HourlyForecast(h0, 54f, "Fog", precipProbability = 0, source = "NWS", fetchedAt = nowMs - 60_000L, locationLat = lat, locationLon = lon, dewPointF = 51f),
                com.weatherwidget.data.model.HourlyForecast(h1, 57f, "Clear", precipProbability = 0, source = "NWS", fetchedAt = nowMs - 60_000L, locationLat = lat, locationLon = lon, dewPointF = 53f),
            ),
        )
        dao.upsertObservations(
            listOf(
                com.weatherwidget.data.local.desktop.DesktopObservationEntity(
                    stationId = "KNUQ",
                    stationName = "Moffett Field",
                    timestamp = nowMs - 15 * 60_000L,
                    temperature = 50.0f,
                    condition = "Overcast",
                    locationLat = lat,
                    locationLon = lon,
                    distanceKm = 3.8f,
                    stationType = com.weatherwidget.data.model.StationType.OFFICIAL,
                    fetchedAt = nowMs - 10 * 60_000L,
                    api = "NWS",
                    dewPointF = 50.0f,
                ),
            ),
        )

        composeTestRule.setContent {
            Box(Modifier.width(1000.dp)) {
                ForecastComparisonContent(weatherDao = dao, config = config, initialDate = today, onClose = {}, ioDispatcher = ioDispatcher)
            }
        }
        composeTestRule.waitUntil(timeoutMillis = 10_000) {
            composeTestRule.onAllNodesWithText("Silur").fetchSemanticsNodes().isNotEmpty()
        }
        val legend = composeTestRule.onNodeWithTag("source_compare_legend", useUnmergedTree = true)
            .fetchSemanticsNode().config[SemanticsProperties.Text].joinToString()
        println("DesktopForecastComparisonSourcesTest today legend:\n$legend")
        assertTrue("Expected Observed T−Td line in:\n$legend", legend.contains("Observed T−Td: 0.0° (KNUQ 50°/50°)"))
        assertTrue(
            "Expected explicit forecast wording in T−Td legend:\n$legend",
            legend.contains("T−Td forecast temp minus forecast dew point now"),
        )
    }
}
