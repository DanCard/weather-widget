package com.weatherwidget.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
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
import com.weatherwidget.shared.stats.TemperatureAccuracyTable
import com.weatherwidget.shared.util.DailyRainLabels
import java.time.LocalDate

/**
 * Desktop table for Forecast Comparison's "Temperature" accuracy section, backed by the shared
 * [TemperatureAccuracyTable] model and layout (mirrors Android's `ForecastComparisonActivity`).
 */
@Composable
internal fun TemperatureAccuracyTableView(
    rows: List<TemperatureAccuracyTable.Row>,
    viewedSource: WeatherSource,
    useCelsius: Boolean,
    use24HourClock: Boolean = DailyRainLabels.localeUses24HourClock(),
    lat: Double? = null,
    lon: Double? = null,
    date: LocalDate = LocalDate.now(),
) {
    if (!TemperatureAccuracyTable.hasAnyData(rows)) {
        Text(
            "No accuracy history yet — comparisons build up over the following weeks.",
            color = ObsStyle.textSecondary,
            fontSize = TemperatureAccuracyTable.LEGEND_FONT_SP.sp,
            modifier = Modifier.testTag("temp_accuracy_empty"),
        )
        return
    }

    val cells = rows.map { TemperatureAccuracyTable.cells(it, useCelsius) }
    val headers = listOf(
        "Source",
        "±Err",
        "Bias",
        "±Err",
        "Bias",
        TemperatureAccuracyTable.withinLimitHeader(useCelsius),
        "Days",
    )

    DataCard(Modifier.fillMaxWidth().testTag("temp_accuracy_card")) {
        BoxWithConstraints(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
            val textMeasurer = rememberTextMeasurer()
            val density = LocalDensity.current.density
            val baseStyle = LocalTextStyle.current.copy(fontSize = TemperatureAccuracyTable.TABLE_FONT_SP.sp)
            val layout = TemperatureAccuracyTable.layout(maxWidth.value, headers, cells) { text, bold ->
                val style = baseStyle.copy(fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal)
                textMeasurer.measure(text, style, maxLines = 1, softWrap = false).size.width / density
            }
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                TemperatureAccuracyGroupRow(layout)
                TemperatureAccuracyRow(
                    tag = "temp_accuracy_header",
                    values = headers,
                    layout = layout,
                    color = ObsStyle.textSecondary,
                    bold = false,
                )
                cells.forEachIndexed { i, c ->
                    TemperatureAccuracyRow(
                        tag = "temp_accuracy_row_$i",
                        values = c.values(),
                        layout = layout,
                        color = Color.White,
                        bold = rows[i].source == viewedSource,
                    )
                }
                Text(
                    temperatureAccuracyLegendText(useCelsius, use24HourClock, lat = lat, lon = lon, date = date),
                    modifier = Modifier.padding(top = 6.dp).testTag("temp_accuracy_legend"),
                    color = ObsStyle.textSecondary,
                    fontSize = TemperatureAccuracyTable.LEGEND_FONT_SP.sp,
                    lineHeight = 18.sp,
                )
            }
        }
    }
}

@Composable
private fun TemperatureAccuracyGroupRow(layout: TemperatureAccuracyTable.Layout) {
    val (highStart, highWidth) = layout.highGroupBounds()
    val (lowStart, lowWidth) = layout.lowGroupBounds()
    Box(Modifier.fillMaxWidth().testTag("temp_accuracy_group_row")) {
        GroupLabel("High", highStart, highWidth)
        GroupLabel("Low", lowStart, lowWidth)
    }
}

@Composable
private fun GroupLabel(title: String, startDp: Float, widthDp: Float) {
    Row(Modifier.fillMaxWidth()) {
        Spacer(Modifier.width(startDp.dp))
        Column(Modifier.width(widthDp.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(title, color = ObsStyle.textSecondary, fontSize = TemperatureAccuracyTable.TABLE_FONT_SP.sp, maxLines = 1)
            Spacer(
                Modifier.padding(top = 1.dp).fillMaxWidth().height(1.dp)
                    .background(ObsStyle.textSecondary.copy(alpha = 0.5f)),
            )
        }
    }
}

@Composable
private fun TemperatureAccuracyRow(
    tag: String,
    values: List<String>,
    layout: TemperatureAccuracyTable.Layout,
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
                textAlign = if (i == 0) TextAlign.Start else TextAlign.End,
                maxLines = 1,
            )
        }
    }
}

internal fun temperatureAccuracyLegendText(
    useCelsius: Boolean,
    use24HourClock: Boolean = DailyRainLabels.localeUses24HourClock(),
    lat: Double? = null,
    lon: Double? = null,
    date: LocalDate = LocalDate.now(),
): AnnotatedString = buildAnnotatedString {
    val (highCutoff, lowCutoff) = TemperatureAccuracyTable.cutoffTimeLabels(
        use24HourClock = use24HourClock,
        date = date,
        lat = lat,
        lon = lon,
    )
    val afterHigh = TemperatureAccuracyTable.afterHighCutoffLabel(
        use24HourClock = use24HourClock,
        date = date,
        lat = lat,
        lon = lon,
    )
    val withinDeg = TemperatureAccuracyTable.withinLimitDeg(useCelsius)
    val entries = listOf(
        "Cutoff" to "forecasts are cut off 5 h before typical extremes ($highCutoff for high, $lowCutoff for low), so a $afterHigh change to today's high is ignored",
        "±Err" to "average absolute error, last 30 days",
        "Bias" to "average forecast minus actual (+ = ran warm, − = ran cool)",
        TemperatureAccuracyTable.withinLimitHeader(useCelsius) to "% of days with both high and low within ±$withinDeg",
    )
    entries.forEachIndexed { i, (label, note) ->
        if (i > 0) append("\n")
        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(label) }
        append(" ")
        append(note)
    }
}
