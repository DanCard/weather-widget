package com.weatherwidget.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.junit4.createComposeRule
import com.weatherwidget.desktop.theme.WeatherTypography
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import com.weatherwidget.data.model.StationType
import com.weatherwidget.shared.actuals.BlendTable
import com.weatherwidget.shared.actuals.BlendTableRow
import com.weatherwidget.shared.observations.SpatialOutlierWeight
import com.weatherwidget.test.category.LongDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.experimental.categories.Category

/**
 * Blend tab columns are sized to their content (2026-11-06): fixed weights left a hole after the
 * one-letter type, clipped "45m" in the age column and wrapped the "type" header at the 500dp default.
 */
@Category(LongDuration::class)
class BlendTableViewTest {
    @get:Rule
    val compose = createComposeRule()

    private fun row(station: String, type: String, km: String, age: String, value: String, share: String) =
        BlendTableRow(
            station = station, type = type, km = km, lastRead = "07:50", age = age, raw = "47.0",
            valueFedToBlend = value, weightShare = share, isExtrapolated = value.endsWith("E"),
            stationType = if (type == "O") StationType.OFFICIAL else StationType.PERSONAL,
        )

    // The 2026-11-06 screenshot's rows.
    private val table = BlendTable(
        timeLabel = "08:35", blendedLabel = "56.23°", stationCount = 5,
        rows = listOf(
            row("AW020", "P", "2.21", "45m", "50.16 E", "7.6%"),
            row("KNUQ", "O", "3.80", "0m", "57.20 R", "68.4%"),
            row("KPAO", "O", "6.08", "48m", "55.22 E", "19.6%"),
            row("LOAC1", "F", "8.31", "25m", "57.67 E", "0.6%"),
            row("KSJC", "O", "15.89", "5m", "55.73 E", "3.8%"),
        ),
    )

    private fun SemanticsNodeInteraction.layout(): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        fetchSemanticsNode().config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results)
        return results.single()
    }

    @Test
    fun `at the user's 690dp window no cell is clipped and the type header stays on one line`() {
        // 2026-11-06 screenshot: the Current Observations window was 690 px at density 1.
        compose.setContent {
            MaterialTheme(typography = WeatherTypography) {
                Box(Modifier.width(690.dp)) { BlendTableView(listOf(table)) }
            }
        }
        for (h in com.weatherwidget.shared.actuals.BlendTableFormatter.COLUMN_HEADERS) {
            val b = compose.onNodeWithText(h).fetchSemanticsNode().boundsInRoot
            println("header '$h' left=${b.left} width=${b.width} density=${compose.density.density}")
        }
        val texts = table.rows.flatMap { r ->
            listOf(r.station, r.km, r.lastRead, r.age, r.raw, r.valueFedToBlend, r.weightShare)
        }.distinct()
        for (text in texts) {
            compose.onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().forEachIndexed { i, _ ->
                val layout = compose.onAllNodesWithText(text, useUnmergedTree = true)[i].layout()
                println("cell '$text' width=${layout.size.width} lineRight=${layout.getLineRight(0)} multi=${layout.multiParagraph.width} overflow=${layout.hasVisualOverflow}")
                assertFalse("'$text' is clipped", layout.hasVisualOverflow)
            }
        }
        val typeHeader = compose.onNodeWithText("t").layout()
        println("type header lines=${typeHeader.lineCount}")
        assertEquals("the type header wraps", 1, typeHeader.lineCount)
        val semantics = compose.onNodeWithText("t").fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text)
        println("type header semantics=$semantics")
    }

    @Test
    fun `at a 644dp window with three-digit ages all station IDs including LOAC1 and AW020 fit without truncation`() {
        // 2026-12-16 screenshot: 644px window with 140m/148m ages truncated AW020, KNUQ, and LOAC1
        // when the 1-letter type column carried a 4-letter "type" header.
        val staleTable = BlendTable(
            timeLabel = "16:15", blendedLabel = "58.07°", stationCount = 5,
            rows = listOf(
                row("AW020", "P", "2.21", "5m", "58.75 E", "65.5%"),
                row("KNUQ", "O", "3.80", "140m", "55.45 E", "3.5%"),
                row("KPAO", "O", "6.08", "148m", "55.45 E", "0.8%"),
                row("LOAC1", "F", "8.31", "5m", "55.75 E", "4.6%"),
                row("KSJC", "O", "15.89", "0m", "57.20 R", "25.5%"),
            ),
        )
        compose.setContent {
            MaterialTheme(typography = WeatherTypography) {
                Box(Modifier.width(644.dp)) { BlendTableView(listOf(staleTable)) }
            }
        }
        for (station in staleTable.rows.map { it.station }) {
            val layout = compose.onNodeWithText(station, useUnmergedTree = true).layout()
            println("644dp station '$station' width=${layout.size.width} lineRight=${layout.getLineRight(0)} overflow=${layout.hasVisualOverflow}")
            assertFalse("'$station' must not be truncated at 644dp", layout.hasVisualOverflow)
        }
    }

    @Test
    fun `at the 500dp default the station names stay readable at the header's width`() {
        compose.setContent {
            MaterialTheme(typography = WeatherTypography) {
                Box(Modifier.width(500.dp)) { BlendTableView(listOf(table)) }
            }
        }
        val station = compose.onNodeWithText("station").fetchSemanticsNode().boundsInRoot
        val cell = compose.onNodeWithText("KSJC", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        println("500dp: station header width=${station.width} KSJC cell width=${cell.width}")
        assertEquals(station.width, cell.width, 0.5f)
        org.junit.Assert.assertTrue("station column collapsed", cell.width > 40f)
    }

    @Test
    fun `outlier weight marker fits without clipping at 690dp and legend explains it`() {
        val outlierTable = BlendTable(
            timeLabel = "11:15", blendedLabel = "52.05°", stationCount = 5,
            rows = listOf(
                row("AW020", "P", "2.21", "0m", "53.00 R", "12.1%"),
                row("KNUQ", "O", "3.80", "0m", "51.80 R", "82.3%"),
                row("KPAO", "O", "6.08", "0m", "66.20 R", "0.0% !").copy(
                    raw = "66.2",
                    outlierStatus = SpatialOutlierWeight.Status.IGNORED,
                ),
                row("LOAC1", "F", "8.31", "5m", "54.00 E", "0.8%"),
                row("KSJC", "O", "15.89", "0m", "53.60 R", "4.8%"),
            ),
        )
        compose.setContent {
            MaterialTheme(typography = WeatherTypography) {
                Box(Modifier.width(690.dp)) { BlendTableView(listOf(outlierTable)) }
            }
        }
        val markerLayout = compose.onNodeWithText("0.0% !", useUnmergedTree = true).layout()
        assertFalse("'0.0% !' is clipped", markerLayout.hasVisualOverflow)
        compose.onNodeWithText(
            com.weatherwidget.shared.actuals.BlendTableFormatter.LEGEND.last(),
            useUnmergedTree = true,
        ).fetchSemanticsNode()
    }
}
