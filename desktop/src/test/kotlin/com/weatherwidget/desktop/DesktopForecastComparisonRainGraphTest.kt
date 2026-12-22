package com.weatherwidget.desktop

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.performClick
import com.weatherwidget.data.local.desktop.DesktopWeatherDao
import com.weatherwidget.data.local.desktop.DesktopWeatherDatabase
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
import java.time.ZoneId
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Desktop Compose UI + real SQLite test for the Forecast Comparison "Rain chance evolution" graph
 * card (`ForecastComparisonContent`).
 */
@Category(LongDuration::class)
class DesktopForecastComparisonRainGraphTest {
    private val composeTestRule = createComposeRule()

    private lateinit var tempDir: Path
    private lateinit var db: DesktopWeatherDatabase
    private lateinit var ioExecutor: ExecutorService
    private lateinit var ioDispatcher: ExecutorCoroutineDispatcher

    private val tempDirRule = object : ExternalResource() {
        override fun before() {
            tempDir = Files.createTempDirectory("desktop-rain-evolution")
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
        settings = DesktopSettings(visibleSources = listOf("SILURIAN", "NWS"), weatherSource = "SILURIAN"),
    )

    private fun seedForecast(
        targetDate: LocalDate,
        predictionDate: LocalDate,
        fetchedAt: Long,
        dayMax: Int?,
        nightMax: Int?,
        dailyProb: Int? = dayMax,
        source: String = "SILURIAN",
    ) {
        db.getConnection().use { conn ->
            conn.prepareStatement(
                """
                INSERT INTO forecasts (
                    targetDate, dateOfPrediction, locationLat, locationLon,
                    highTemp, lowTemp, condition, isClimateNormal, source,
                    precipProbability, hourlyDayPrecipMax, hourlyNightPrecipMax,
                    lastConfirmedAt, fetchedAt
                ) VALUES (?, ?, ?, ?, 57.0, 46.0, 'Rain', 0, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
            ).use { stmt ->
                listOf<Any?>(
                    targetDate.toEpochDay() * 86_400_000L,
                    predictionDate.toEpochDay() * 86_400_000L,
                    lat, lon, source, dailyProb, dayMax, nightMax, fetchedAt, fetchedAt,
                ).forEachIndexed { i, v -> stmt.setObject(i + 1, v) }
                stmt.executeUpdate()
            }
        }
    }

    private fun seedPastActual(date: LocalDate, source: String = "SILURIAN") {
        db.getConnection().use { conn ->
            conn.prepareStatement(
                """
                INSERT INTO daily_history (
                    date, source, locationLat, locationLon,
                    computedHighTemp, computedLowTemp, condition, updatedAt
                ) VALUES (?, ?, ?, ?, 58.0, 45.0, 'Rain', ?)
                """.trimIndent(),
            ).use { stmt ->
                stmt.setLong(1, date.toEpochDay() * 86_400_000L)
                stmt.setString(2, source)
                stmt.setDouble(3, lat)
                stmt.setDouble(4, lon)
                stmt.setLong(5, System.currentTimeMillis())
                stmt.executeUpdate()
            }
        }
    }

    @Test
    fun `rain chance evolution card renders for tomorrow with Day and Night legends`() {
        val today = LocalDate.now()
        val tomorrow = today.plusDays(1)
        val now = System.currentTimeMillis()
        seedForecast(tomorrow, today.minusDays(1), now - 16 * 3_600_000L, dayMax = 45, nightMax = 10)
        seedForecast(tomorrow, today, now - 2 * 3_600_000L, dayMax = 80, nightMax = 0)

        composeTestRule.setContent {
            ForecastComparisonContent(
                weatherDao = DesktopWeatherDao(db),
                config = config,
                initialDate = tomorrow,
                onClose = {},
                ioDispatcher = ioDispatcher,
            )
        }
        composeTestRule.waitUntil(timeoutMillis = 10_000) {
            composeTestRule.onAllNodesWithTag("rain_evolution_graph").fetchSemanticsNodes().isNotEmpty()
        }

        composeTestRule.onNodeWithText("Rain chance evolution (7d)").assertExists()
        composeTestRule.onNodeWithTag("rain_evolution_card").assertExists()
        composeTestRule.onNodeWithTag("rain_evolution_graph").assertExists()
        val expectedDayLegend = com.weatherwidget.shared.graph.ForecastEvolutionGeometry.rainDayLegendLabel(tomorrow)
        val expectedNightLegend = com.weatherwidget.shared.graph.ForecastEvolutionGeometry.rainNightLegendLabel(tomorrow)
        assertTrue(composeTestRule.onAllNodesWithText(expectedDayLegend).fetchSemanticsNodes().isNotEmpty())
        assertTrue(composeTestRule.onAllNodesWithText(expectedNightLegend).fetchSemanticsNodes().isNotEmpty())
    }

    @Test
    fun `rain chance evolution card hides in Error mode on a past day and returns in Evolution mode`() {
        val yesterday = LocalDate.now().minusDays(1)
        val baseMs = yesterday.minusDays(1).atTime(10, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        seedForecast(yesterday, yesterday.minusDays(1), baseMs, dayMax = 50, nightMax = null)
        seedForecast(yesterday, yesterday.minusDays(1), baseMs + 6 * 3_600_000L, dayMax = 75, nightMax = null)
        seedPastActual(yesterday)

        composeTestRule.setContent {
            ForecastComparisonContent(
                weatherDao = DesktopWeatherDao(db),
                config = config,
                initialDate = yesterday,
                onClose = {},
                ioDispatcher = ioDispatcher,
            )
        }
        composeTestRule.waitUntil(timeoutMillis = 10_000) {
            composeTestRule.onAllNodesWithTag("rain_evolution_graph").fetchSemanticsNodes().isNotEmpty()
        }

        // Toggle to Error mode -> rain card hides.
        composeTestRule.onNodeWithTag("graph_mode_button").performClick()
        composeTestRule.waitForIdle()
        assertEquals(0, composeTestRule.onAllNodesWithTag("rain_evolution_graph").fetchSemanticsNodes().size)

        // Toggle back to Evolution mode -> rain card returns.
        composeTestRule.onNodeWithTag("graph_mode_button").performClick()
        composeTestRule.waitForIdle()
        assertEquals(1, composeTestRule.onAllNodesWithTag("rain_evolution_graph").fetchSemanticsNodes().size)
    }

    @Test
    fun `rain chance evolution card is absent when snapshots have no rain data`() {
        val today = LocalDate.now()
        val tomorrow = today.plusDays(1)
        val now = System.currentTimeMillis()
        seedForecast(tomorrow, today, now - 6 * 3_600_000L, dayMax = null, nightMax = null, dailyProb = null)
        seedForecast(tomorrow, today, now - 3_600_000L, dayMax = null, nightMax = null, dailyProb = null)

        composeTestRule.setContent {
            ForecastComparisonContent(
                weatherDao = DesktopWeatherDao(db),
                config = config,
                initialDate = tomorrow,
                onClose = {},
                ioDispatcher = ioDispatcher,
            )
        }
        composeTestRule.waitUntil(timeoutMillis = 10_000) {
            composeTestRule.onAllNodesWithText("High forecast evolution").fetchSemanticsNodes().isNotEmpty()
        }

        assertEquals(0, composeTestRule.onAllNodesWithTag("rain_evolution_graph").fetchSemanticsNodes().size)
    }

    /**
     * The selected-source legend label ("Silurian") above "High forecast evolution" is drawn at the
     * shared ForecastEvolutionStyle.SOURCE_LEGEND_TEXT_SIZE_SP (22 sp, doubled on request 2026-12-12):
     * its line box must be clearly taller than the 12 sp card title right below it.
     */
    @Test
    fun `source legend label above the evolution graphs is drawn at double size`() {
        val today = LocalDate.now()
        val tomorrow = today.plusDays(1)
        val now = System.currentTimeMillis()
        seedForecast(tomorrow, today.minusDays(1), now - 16 * 3_600_000L, dayMax = 45, nightMax = 10)
        seedForecast(tomorrow, today, now - 2 * 3_600_000L, dayMax = 80, nightMax = 0)

        composeTestRule.setContent {
            ForecastComparisonContent(
                weatherDao = DesktopWeatherDao(db),
                config = config,
                initialDate = tomorrow,
                onClose = {},
                ioDispatcher = ioDispatcher,
            )
        }
        composeTestRule.waitUntil(timeoutMillis = 10_000) {
            composeTestRule.onAllNodesWithText("High forecast evolution").fetchSemanticsNodes().isNotEmpty()
        }

        val label = com.weatherwidget.data.model.WeatherSource.SILURIAN.shortDisplayName
        val legendHeight = composeTestRule.onNodeWithTag("legend_source_$label")
            .fetchSemanticsNode().size.height
        val titleHeight = composeTestRule.onAllNodesWithText("High forecast evolution")
            .fetchSemanticsNodes().first().size.height
        println("source legend '$label' height=$legendHeight px, card title height=$titleHeight px")
        assertTrue(
            "legend $legendHeight px should be ~1.8x the 12 sp title $titleHeight px",
            legendHeight >= titleHeight * 1.6,
        )

        // Kept for eyeballing the row's fit next to the Mode button.
        val out = java.io.File("build/test-screens/forecast-comparison-source-legend.png")
        out.parentFile.mkdirs()
        javax.imageio.ImageIO.write(composeTestRule.onRoot().captureToImage().toAwtImage(), "png", out)
        println("screenshot: ${out.absolutePath}")
    }
}
