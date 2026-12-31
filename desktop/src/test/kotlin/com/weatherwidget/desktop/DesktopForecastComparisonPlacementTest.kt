package com.weatherwidget.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.weatherwidget.data.local.desktop.DesktopWeatherDao
import com.weatherwidget.data.local.desktop.DesktopWeatherDatabase
import com.weatherwidget.test.category.MediumDuration
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Verifies dynamic vertical placement of "Upcoming rainfall" and "Rain chance evolution" in
 * [ForecastComparisonContent] against real desktop SQLite across all four
 * [com.weatherwidget.shared.graph.UpcomingRainfallPlacement.Slot] tiers.
 */
@Category(MediumDuration::class)
class DesktopForecastComparisonPlacementTest {
    private val composeTestRule = createComposeRule()

    private lateinit var tempDir: Path
    private lateinit var db: DesktopWeatherDatabase
    private lateinit var ioExecutor: ExecutorService
    private lateinit var ioDispatcher: ExecutorCoroutineDispatcher

    private val tempDirRule = object : ExternalResource() {
        override fun before() {
            tempDir = Files.createTempDirectory("desktop-rain-placement")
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
        settings = DesktopSettings(visibleSources = listOf("NWS"), weatherSource = "NWS"),
    )

    private fun seedDaily(vararg offsetsAndInches: Pair<Long, Float>) {
        val today = LocalDate.now()
        val now = System.currentTimeMillis()
        db.getConnection().use { conn ->
            conn.createStatement().use { it.execute("DELETE FROM forecasts") }
            conn.prepareStatement(
                "INSERT INTO forecasts (targetDate, dateOfPrediction, locationLat, locationLon, highTemp, lowTemp, condition, " +
                    "isClimateNormal, source, precipProbability, daytimePrecipProbability, nighttimePrecipProbability, " +
                    "precipAmountMm, lastConfirmedAt, fetchedAt, hourlyDayPrecipMax, hourlyNightPrecipMax) " +
                    "VALUES (?, ?, ?, ?, 60, 48, 'Rain', 0, 'NWS', 80, 80, 40, ?, ?, ?, 80, 40)",
            ).use { stmt ->
                for ((offset, amtIn) in offsetsAndInches) {
                    val targetEpoch = today.plusDays(offset).toEpochDay() * 86_400_000L
                    val predEpoch = today.toEpochDay() * 86_400_000L
                    // Two snapshots so the Rain chance evolution card renders.
                    for (k in listOf(2, 1)) {
                        val fAt = now - k * 3_600_000L
                        stmt.setLong(1, targetEpoch)
                        stmt.setLong(2, predEpoch)
                        stmt.setDouble(3, lat)
                        stmt.setDouble(4, lon)
                        stmt.setFloat(5, amtIn * 25.4f)
                        stmt.setLong(6, fAt)
                        stmt.setLong(7, fAt)
                        stmt.executeUpdate()
                    }
                }
            }
        }
    }

    private fun renderAndTopOf(tag: String): Float =
        composeTestRule.onNodeWithTag(tag).getUnclippedBoundsInRoot().top.value

    private fun mount(targetDate: LocalDate) {
        composeTestRule.setContent {
            Box(Modifier.width(700.dp).height(3000.dp)) {
                ForecastComparisonContent(
                    weatherDao = DesktopWeatherDao(db),
                    config = config,
                    initialDate = targetDate,
                    onClose = {},
                    ioDispatcher = ioDispatcher,
                )
            }
        }
        composeTestRule.waitUntil(5_000) {
            composeTestRule.onAllNodesWithTag("upcoming_rainfall_section").fetchSemanticsNodes().isNotEmpty() &&
                composeTestRule.onAllNodesWithTag("rain_evolution_card").fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun `tier 1 heavy rain places Upcoming rainfall under All sources with Rain evolution below it`() {
        val target = LocalDate.now().plusDays(1)
        seedDaily(1L to 0.10f, 2L to 0.10f, 3L to 0.10f, 4L to 0.10f)
        mount(target)

        val allSources = renderAndTopOf("source_compare_header")
        val upcoming = renderAndTopOf("upcoming_rainfall_section")
        val rainEvo = renderAndTopOf("rain_evolution_card")
        val highEvo = renderAndTopOf("high_evolution_card")

        assertTrue("Upcoming ($upcoming) below All sources ($allSources)", allSources < upcoming)
        assertTrue("Rain evolution ($rainEvo) below Upcoming ($upcoming)", upcoming < rainEvo)
        assertTrue("Rain evolution ($rainEvo) above High evolution ($highEvo)", rainEvo < highEvo)
    }

    @Test
    fun `tier 2 moderate rain places Upcoming rainfall under High and Low with Rain evolution below it`() {
        val target = LocalDate.now().plusDays(1)
        seedDaily(1L to 0.10f, 2L to 0.10f, 3L to 0.10f)
        mount(target)

        val lowEvo = renderAndTopOf("low_evolution_card")
        val upcoming = renderAndTopOf("upcoming_rainfall_section")
        val rainEvo = renderAndTopOf("rain_evolution_card")
        val freshness = renderAndTopOf("snapshot_freshness_text")

        assertTrue("Upcoming ($upcoming) below Low evolution ($lowEvo)", lowEvo < upcoming)
        assertTrue("Rain evolution ($rainEvo) below Upcoming ($upcoming)", upcoming < rainEvo)
        assertTrue("Rain evolution ($rainEvo) above Freshness ($freshness)", rainEvo < freshness)
    }

    @Test
    fun `tier 3 two light rain days place Upcoming rainfall above Accuracy with Rain evolution below it`() {
        val target = LocalDate.now().plusDays(1)
        seedDaily(1L to 0.10f, 2L to 0.10f)
        mount(target)

        val freshness = renderAndTopOf("snapshot_freshness_text")
        val upcoming = renderAndTopOf("upcoming_rainfall_section")
        val rainEvo = renderAndTopOf("rain_evolution_card")
        val accuracy = renderAndTopOf("accuracy_section_title")

        assertTrue("Upcoming ($upcoming) below Freshness ($freshness)", freshness < upcoming)
        assertTrue("Rain evolution ($rainEvo) below Upcoming ($upcoming)", upcoming < rainEvo)
        assertTrue("Rain evolution ($rainEvo) above Accuracy ($accuracy)", rainEvo < accuracy)
    }

    @Test
    fun `tier 4 one light rain day places Rain evolution above Upcoming rainfall at the bottom`() {
        val target = LocalDate.now().plusDays(1)
        seedDaily(1L to 0.10f)
        mount(target)

        val accuracy = renderAndTopOf("accuracy_section_title")
        val rainEvo = renderAndTopOf("rain_evolution_card")
        val upcoming = renderAndTopOf("upcoming_rainfall_section")

        assertTrue("Rain evolution ($rainEvo) below Accuracy ($accuracy)", accuracy < rainEvo)
        assertTrue("Upcoming ($upcoming) below Rain evolution ($rainEvo) at bottom", rainEvo < upcoming)
    }
}
