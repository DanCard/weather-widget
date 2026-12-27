package com.weatherwidget.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.weatherwidget.data.local.desktop.DesktopWeatherDao
import com.weatherwidget.data.local.desktop.toReading
import com.weatherwidget.data.model.DailyHistory
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.graph.DataScreenStyle
import com.weatherwidget.shared.graph.DaySourceComparison
import java.time.LocalDate
import java.time.format.TextStyle
import java.util.Locale

/** Desktop SQLite reads for the shared [DaySourceComparison] runner. */
internal class DesktopDaySourceComparisonHost(
    private val dao: DesktopWeatherDao,
    private val sources: List<WeatherSource>,
) : DaySourceComparison.Host {
    override suspend fun visibleSources(): List<WeatherSource> = sources

    override suspend fun forecastRows(targetDateEpoch: Long, lat: Double, lon: Double): List<DaySourceComparison.StoredRow> =
        dao.getForecastRowsForDate(targetDateEpoch, lat, lon)

    override suspend fun dailyHistory(targetDateEpoch: Long, lat: Double, lon: Double): List<DailyHistory> =
        dao.getExtremesInRange(targetDateEpoch, targetDateEpoch, lat, lon)

    // Every fetch, not the newest per hour: the shared runner stitches them (started hours keep their
    // pre-hour forecast), as the header's settled read does.
    override suspend fun hourly(startMs: Long, endMs: Long, lat: Double, lon: Double, sourceIds: List<String>): List<HourlyForecast> =
        dao.getHourlyHistorySnapshots(lat, lon, source = null, startMs, endMs + 1).filter { it.source in sourceIds }

    override suspend fun recentObservations(startMs: Long, endMs: Long, lat: Double, lon: Double): List<ObservationReading> =
        dao.getObservationsInRange(startMs, endMs, lat, lon).map { it.toReading() }
}

/**
 * "All sources for <day>": the [DaySourceComparison] rows, with Android's columns and short names
 * (`ForecastComparisonActivity.renderSourceComparison`). The viewed source is bold; an age past
 * [DaySourceComparison.STALE_AGE_MS] is dimmed. Clicking a header sorts by that column
 * ([DaySourceComparison.Sort.tapped]); the sorted header carries the arrow. A "Rain" group label
 * spans the shown rain columns ([DaySourceComparison.Layout.rainGroupBounds]); the layout re-runs on
 * every width change, so the optional Now column comes and goes with the window.
 */
@Composable
internal fun DaySourceComparisonTable(
    date: LocalDate,
    rows: List<DaySourceComparison.Row>,
    viewedSource: WeatherSource,
    useCelsius: Boolean,
    nowMs: Long,
    sort: DaySourceComparison.Sort = DaySourceComparison.Sort.DEFAULT,
    onSortTap: (DaySourceComparison.SortColumn) -> Unit = {},
    canApplyOrder: Boolean = false,
    onApplyOrder: (List<DaySourceComparison.Row>) -> Unit = {},
    /** A tapped row: makes that source the current source, as the pill does ([DaySourceComparison.rowTapTarget]). */
    onRowTap: (DaySourceComparison.Row) -> Unit = {},
    /** The header's lookahead, named in the Now legend line. */
    rainLookaheadHours: Int = com.weatherwidget.shared.settings.DisplaySettings.HEADER_RAIN_LOOKAHEAD.default,
    /** Settings → Daily cloud-cover measurement hour, named in the Cloud legend line. */
    cloudCoverHour: Int = com.weatherwidget.shared.settings.DisplaySettings.DEFAULT_CLOUD_COVER_HOUR,
) {
    val dayName = date.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.getDefault())
    val monthName = date.month.getDisplayName(TextStyle.SHORT, Locale.getDefault())
    val sorted = DaySourceComparison.sort(rows, sort)
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "All sources for $dayName $monthName ${date.dayOfMonth}",
            fontWeight = FontWeight.Bold,
            fontSize = 14.sp,
            modifier = Modifier.weight(1f),
        )
        Button(
            onClick = { onApplyOrder(sorted) },
            enabled = canApplyOrder,
            shape = RoundedCornerShape(DataScreenStyle.CARD_RADIUS_DP.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = ObsStyle.sourceButtonFill,
                contentColor = ObsStyle.accent,
                disabledContainerColor = ObsStyle.sourceButtonFill.copy(alpha = 0.4f),
                disabledContentColor = ObsStyle.accent.copy(alpha = 0.4f),
            ),
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            modifier = Modifier.heightIn(min = 30.dp).testTag("source_compare_apply_order"),
        ) {
            Text(
                APPLY_ORDER_LABEL,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
            )
        }
    }
    Spacer(Modifier.height(4.dp))
    DataCard(Modifier.fillMaxWidth()) {
        BoxWithConstraints(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
            val cells = sorted.map { DaySourceComparison.cells(it, nowMs, useCelsius) }
            val header = HEADERS.mapIndexed { i, h ->
                DaySourceComparison.headerLabel(h, DaySourceComparison.SortColumn.entries[i], sort)
            }
            val textMeasurer = rememberTextMeasurer()
            val density = LocalDensity.current.density
            val baseStyle = LocalTextStyle.current.copy(fontSize = DaySourceComparison.TABLE_FONT_SP.sp)
            val layout = DaySourceComparison.layout(maxWidth.value, DaySourceComparison.MIN_COLUMN_GAP_DP, header, cells) { text, bold ->
                val style = baseStyle.copy(fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal)
                textMeasurer.measure(text, style, maxLines = 1, softWrap = false).size.width / density
            }
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                layout.rainGroupBounds()?.let { (start, width) -> RainGroupLabel(start, width) }
                TableRow(
                    "source_compare_header",
                    layout.headers(header),
                    layout, color = ObsStyle.textSecondary, bold = false, staleAge = false,
                    onCellClick = { column -> onSortTap(DaySourceComparison.SortColumn.entries[column]) },
                )
                cells.forEachIndexed { i, c ->
                    TableRow(
                        "source_compare_row_$i",
                        layout.values(c),
                        layout,
                        color = Color.White,
                        bold = sorted[i].source == viewedSource,
                        staleAge = c.ageIsStale,
                        dewSpreadColor = c.dewSpreadColorArgb?.let(::Color),
                        onRowClick = { onRowTap(sorted[i]) },
                    )
                }
                Text(
                    legendText(
                        layout.showAmount,
                        DaySourceComparison.showStarNote(cells),
                        layout.showHeaderRain,
                        rainLookaheadHours,
                        cloudCoverHour,
                        showFog = layout.showFog,
                        observedDenseFog = DaySourceComparison.observedDenseFogSummary(sorted),
                        targetDate = date,
                        showNightAmount = layout.showNightAmount,
                        showDewSpread = layout.showDewSpread,
                        observedDewSpread = DaySourceComparison.observedDewSpreadSummary(sorted),
                        useCelsius = useCelsius,
                    ),
                    modifier = Modifier.padding(top = 5.dp).testTag("source_compare_legend"),
                    color = ObsStyle.textSecondary,
                    fontSize = DaySourceComparison.LEGEND_FONT_SP.sp,
                    lineHeight = 18.sp,
                )
            }
        }
    }
}

/** "Rain" centred over the rain columns, a hairline under it marking their extent. */
@Composable
private fun RainGroupLabel(startDp: Float, widthDp: Float) {
    Row(Modifier.fillMaxWidth().testTag("source_compare_rain_group")) {
        Spacer(Modifier.width(startDp.dp))
        Column(Modifier.width(widthDp.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(RAIN_GROUP, color = ObsStyle.textSecondary, fontSize = DaySourceComparison.TABLE_FONT_SP.sp, maxLines = 1)
            Spacer(
                Modifier.padding(top = 1.dp).fillMaxWidth().height(1.dp)
                    .background(ObsStyle.textSecondary.copy(alpha = 0.5f)),
            )
        }
    }
}

/** The group label over the rain columns (Android: `source_compare_group_rain`). */
internal const val RAIN_GROUP = "Rain"

/** One line per column, "Day highest hourly chance, 8am–8pm", names bold (Android: `sourceComparisonLegend`). */
internal fun legendText(
    showAmount: Boolean,
    showStar: Boolean,
    showHeaderRain: Boolean = false,
    rainLookaheadHours: Int = com.weatherwidget.shared.settings.DisplaySettings.HEADER_RAIN_LOOKAHEAD.default,
    cloudCoverHour: Int = com.weatherwidget.shared.settings.DisplaySettings.DEFAULT_CLOUD_COVER_HOUR,
    use24HourClock: Boolean = com.weatherwidget.shared.util.DailyRainLabels.localeUses24HourClock(),
    showFog: Boolean = false,
    observedDenseFog: DaySourceComparison.ObservedFogSummary? = null,
    targetDate: LocalDate? = null,
    showNightAmount: Boolean = false,
    showDewSpread: Boolean = false,
    observedDewSpread: DaySourceComparison.ObservedDewSpread? = null,
    useCelsius: Boolean = false,
): AnnotatedString = buildAnnotatedString {
    var hasLines = false
    if (observedDenseFog != null) {
        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append("Observed dense fog: ") }
        append(observedDenseFog.visibilityText)
        append(observedDenseFog.clearedTimeText?.let { " (cleared $it)" } ?: " (active)")
        hasLines = true
    }
    if (DaySourceComparison.shouldShowObservedDewSpread(observedDewSpread, showDewSpread)) {
        val display = DaySourceComparison.formatObservedDewSpread(observedDewSpread!!, useCelsius)
        if (hasLines) append("\n")
        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append("Observed T−Td: ") }
        val spreadStyle = display.accentColorArgb?.let { SpanStyle(color = Color(it), fontWeight = FontWeight.Bold) }
            ?: SpanStyle(fontWeight = FontWeight.Bold)
        withStyle(spreadStyle) { append(display.spreadText) }
        append(" (${display.detailText})")
        hasLines = true
    }
    DaySourceComparison.legendColumns(showAmount, showHeaderRain, showFog, showNightAmount, showDewSpread).forEach { column ->
        if (hasLines) append("\n")
        hasLines = true
        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(HEADERS[column.ordinal]) }
        append(" ")
        append(
            when (column) {
                DaySourceComparison.SortColumn.HEADER_RAIN -> nowLegend(rainLookaheadHours)
                DaySourceComparison.SortColumn.NIGHT_RAIN -> targetDate?.let { nightLegend(it, use24HourClock) } ?: LEGEND_TEXT.getValue(column)
                DaySourceComparison.SortColumn.NIGHT_AMOUNT -> targetDate?.let { nightAmountLegend(it, use24HourClock) } ?: LEGEND_TEXT.getValue(column)
                DaySourceComparison.SortColumn.CLOUD -> cloudLegend(cloudCoverHour, use24HourClock)
                else -> LEGEND_TEXT.getValue(column)
            },
        )
    }
    // Only while some Age carries the star (DaySourceComparison.Row.noLongerSent).
    if (showStar) {
        append("\n")
        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(DaySourceComparison.AGE_STAR) }
        append(" ")
        append(STAR_NOTE)
    }
    // The button above the table: what a click changes (user wording, 2026-11-20). Always shown.
    append("\n")
    withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(APPLY_ORDER_LABEL) }
    append(" ")
    append(APPLY_ORDER_NOTE)
}

/** The "Set API order" button's label (Android: `source_compare_set_api_order`). */
internal const val APPLY_ORDER_LABEL = "Set API order"

/** Its legend note (Android: `source_compare_legend_apply_order`). */
internal const val APPLY_ORDER_NOTE = "puts your weather sources in this table's order; the top one becomes your primary source."

/** Desktop wording of the Age star's note; Android: `source_compare_legend_star`. */
internal const val STAR_NOTE = "The source no longer sends today (its days run on UTC); the age is from its last forecast that did."

/** The Now column's note, naming the header's lookahead (Android: `source_compare_legend_now`). */
internal fun nowLegend(hours: Int): String = "highest hourly chance in the next $hours h, as the widget header shows"

/** The Night column's note, naming the preceding-evening span (Android: `source_compare_legend_night_span`). */
internal fun nightLegend(
    targetDate: LocalDate,
    use24HourClock: Boolean = com.weatherwidget.shared.util.DailyRainLabels.localeUses24HourClock(),
): String = "highest hourly chance, ${com.weatherwidget.shared.graph.ForecastEvolutionGeometry.nightWindowSpanLabel(targetDate, use24HourClock)}"

/** The Night Total column's note, naming the preceding-evening span (Android: `source_compare_legend_night_amount_span`). */
internal fun nightAmountLegend(
    targetDate: LocalDate,
    use24HourClock: Boolean = com.weatherwidget.shared.util.DailyRainLabels.localeUses24HourClock(),
): String = "forecast total, ${com.weatherwidget.shared.graph.ForecastEvolutionGeometry.nightWindowSpanLabel(targetDate, use24HourClock)}"

/** The Cloud column's note, naming the configured measurement hour (Android: `source_compare_legend_cloud` / `_at`). */
internal fun cloudLegend(
    cloudCoverHour: Int,
    use24HourClock: Boolean = com.weatherwidget.shared.util.DailyRainLabels.localeUses24HourClock(),
): String {
    val clamped = com.weatherwidget.shared.settings.DisplaySettings.clampCloudCoverHour(cloudCoverHour)
    return if (clamped == com.weatherwidget.shared.settings.DisplaySettings.DEFAULT_CLOUD_COVER_HOUR) {
        "cloud cover at noon"
    } else {
        "cloud cover at ${com.weatherwidget.shared.util.DailyRainLabels.formatPeakHour(clamped, use24HourClock)}"
    }
}

/** Desktop legend wording; Android carries the same in its `source_compare_legend_*` strings. */
internal val LEGEND_TEXT: Map<DaySourceComparison.SortColumn, String> = mapOf(
    DaySourceComparison.SortColumn.DAY_RAIN to "highest hourly chance, 8am–8pm",
    DaySourceComparison.SortColumn.PEAK to "hour of the highest daytime chance",
    DaySourceComparison.SortColumn.NIGHT_RAIN to "highest hourly chance, 8pm–8am",
    DaySourceComparison.SortColumn.NIGHT_AMOUNT to "forecast total, 8pm–8am",
    DaySourceComparison.SortColumn.AMOUNT to "forecast total, 8am–8pm",
    DaySourceComparison.SortColumn.CLOUD to "cloud cover at noon",
    DaySourceComparison.SortColumn.FOG to "dense morning fog (< ¼ mi) and when it lifts",
    DaySourceComparison.SortColumn.DEW_SPREAD to "forecast temp minus forecast dew point now; ≤ 1°C (1.8°F) is saturated (fog/dew/frost)",
    DaySourceComparison.SortColumn.AGE to "time since the source last confirmed this forecast; grey after 24 h",
)

/** Column headers in [DaySourceComparison.SortColumn] order; Now…Night Total sit under [RAIN_GROUP]. */
internal val HEADERS = listOf("Source", "High", "Low", "Now", "Day", "Total", "Peak", "Night", "Total", "Cloud", "Fog", "T−Td", "Age")

/** One table row: [values] are the [layout]'s shown columns; cell tags and [onCellClick] use the shared column index. */
@Composable
private fun TableRow(
    tag: String,
    values: List<String>,
    layout: DaySourceComparison.Layout,
    color: Color,
    bold: Boolean,
    staleAge: Boolean,
    dewSpreadColor: Color? = null,
    onCellClick: ((Int) -> Unit)? = null,
    onRowClick: (() -> Unit)? = null,
) {
    val rowModifier = Modifier.fillMaxWidth()
        .then(
            if (onRowClick != null) {
                Modifier.pointerHoverIcon(PointerIcon.Hand).clickable(onClick = onRowClick)
            } else {
                Modifier
            },
        )
        .testTag(tag)
    Row(rowModifier) {
        values.forEachIndexed { i, v ->
            val column = layout.columns[i]
            val isAge = column == DaySourceComparison.SortColumn.AGE.ordinal
            val isDewSpread = column == DaySourceComparison.SortColumn.DEW_SPREAD.ordinal
            Text(
                v,
                modifier = Modifier.width(layout.widths[i].dp)
                    .then(if (onCellClick != null) Modifier.clickable { onCellClick(column) }.testTag("${tag}_$column") else Modifier),
                color = when {
                    isAge && staleAge -> ObsStyle.textSecondary
                    isDewSpread && dewSpreadColor != null -> dewSpreadColor
                    else -> color
                },
                fontSize = DaySourceComparison.TABLE_FONT_SP.sp,
                fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
                textAlign = if (i == 0) TextAlign.Start else TextAlign.End,
                maxLines = 1,
            )
        }
    }
}
