package com.weatherwidget.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.stats.RainAccuracyReport
import com.weatherwidget.shared.stats.RainAccuracySummary
import com.weatherwidget.shared.stats.RainAccuracyTable
import com.weatherwidget.shared.stats.TemperatureAccuracyTable
import java.time.LocalDate

/**
 * Desktop table for Forecast Comparison's "Rain amount" accuracy section, backed by the shared
 * [RainAccuracyTable] model and layout (mirrors Android's `ForecastComparisonActivity`).
 */
@Composable
internal fun RainAccuracyTableView(
    report: RainAccuracyReport,
    viewedDate: LocalDate,
    today: LocalDate,
    viewedSource: WeatherSource,
) {
    val rows = RainAccuracyTable.rows(report)
    val dayLine = RainAccuracySummary.dayLine(report, viewedDate, today)?.let(DesktopRainAccuracyText::day)

    if (rows.isEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                "No scored rain days yet — needs measured rain and a forecast from the day before.",
                color = ObsStyle.textSecondary,
                fontSize = TemperatureAccuracyTable.LEGEND_FONT_SP.sp,
                modifier = Modifier.testTag("rain_accuracy_empty"),
            )
            dayLine?.let {
                Text(
                    it,
                    color = ObsStyle.textSecondary,
                    fontSize = TemperatureAccuracyTable.LEGEND_FONT_SP.sp,
                    modifier = Modifier.testTag("rain_accuracy_day"),
                )
            }
        }
        return
    }

    val cells = rows.map(RainAccuracyTable::cells)
    val headers = listOf("#", "Source", "±Err", "Bias", "Hit", "Days")

    DataCard(Modifier.fillMaxWidth().testTag("rain_accuracy_card")) {
        BoxWithConstraints(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
            val textMeasurer = rememberTextMeasurer()
            val density = LocalDensity.current.density
            val baseStyle = LocalTextStyle.current.copy(fontSize = TemperatureAccuracyTable.TABLE_FONT_SP.sp)
            val layout = RainAccuracyTable.layout(maxWidth.value, headers, cells) { text, bold ->
                val style = baseStyle.copy(fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal)
                textMeasurer.measure(text, style, maxLines = 1, softWrap = false).size.width / density
            }
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                RainAccuracyRow(
                    tag = "rain_accuracy_header",
                    values = headers,
                    layout = layout,
                    color = ObsStyle.textSecondary,
                    bold = false,
                )
                cells.forEachIndexed { i, c ->
                    RainAccuracyRow(
                        tag = "rain_accuracy_row_$i",
                        values = c.values(),
                        layout = layout,
                        color = Color.White,
                        bold = rows[i].source == viewedSource,
                    )
                }
                dayLine?.let {
                    Text(
                        it,
                        modifier = Modifier.padding(top = 6.dp).testTag("rain_accuracy_day"),
                        color = ObsStyle.textSecondary,
                        fontSize = TemperatureAccuracyTable.LEGEND_FONT_SP.sp,
                        lineHeight = 19.sp,
                    )
                }
                Text(
                    rainAccuracyLegendText(),
                    modifier = Modifier.padding(top = 6.dp).testTag("rain_accuracy_legend"),
                    color = ObsStyle.textSecondary,
                    fontSize = TemperatureAccuracyTable.LEGEND_FONT_SP.sp,
                    lineHeight = 19.sp,
                )
            }
        }
    }
}

@Composable
private fun RainAccuracyRow(
    tag: String,
    values: List<String>,
    layout: RainAccuracyTable.Layout,
    color: Color,
    bold: Boolean,
) {
    Row(Modifier.fillMaxWidth().testTag(tag)) {
        values.forEachIndexed { i, v ->
            Text(
                v,
                modifier = Modifier.width(layout.widths[i].dp),
                color = color,
                fontSize = TemperatureAccuracyTable.TABLE_FONT_SP.sp,
                fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
                textAlign = if (i <= 1) TextAlign.Start else TextAlign.End,
                maxLines = 1,
            )
        }
    }
}

internal fun rainAccuracyLegendText(): AnnotatedString = buildAnnotatedString {
    val entries = listOf(
        "1d prior" to "forecasts from the previous day (prev 8pm–8pm), graded against rain gauges",
        "±Err" to "average absolute error on rain days, last 30 days",
        "Bias" to "average forecast minus measured (+ = too wet, − = too dry)",
        "Hit" to "% of days rain / no-rain matched",
        "Days" to "rain days scored (needs ≥ 3 to rank)",
    )
    entries.forEachIndexed { i, (label, note) ->
        if (i > 0) append("\n")
        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(label) }
        append(" ")
        append(note)
    }
}
