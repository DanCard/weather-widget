package com.weatherwidget.desktop

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.weatherwidget.data.local.desktop.DesktopWeatherDao
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.graph.UpcomingRainfall
import com.weatherwidget.shared.graph.UpcomingRainfallTable
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/** Desktop SQLite reads for the shared [UpcomingRainfall] runner. */
internal class DesktopUpcomingRainfallHost(
    private val dao: DesktopWeatherDao,
    private val sources: List<WeatherSource>,
) : UpcomingRainfall.Host {
    override suspend fun visibleSources(): List<WeatherSource> = sources

    override suspend fun dailyForecasts(
        fromDateEpoch: Long,
        toDateEpoch: Long,
        lat: Double,
        lon: Double,
        sourceIds: List<String>,
    ): List<UpcomingRainfall.StoredDaily> {
        if (sourceIds.isEmpty()) return emptyList()
        val allowed = sourceIds.toSet()
        return dao.getForecastFetchesInRange(fromDateEpoch, toDateEpoch, lat, lon)
            .asSequence()
            .filter { it.source in allowed }
            .map { row ->
                UpcomingRainfall.StoredDaily(
                    sourceId = row.source,
                    date = Instant.ofEpochMilli(row.targetDate).atZone(ZoneOffset.UTC).toLocalDate(),
                    precipAmountMm = row.precipAmountMm,
                    isClimateNormal = row.isClimateNormal,
                    lastConfirmedAt = row.lastConfirmedAt ?: row.fetchedAt,
                    fetchedAt = row.fetchedAt,
                    lat = row.locationLat ?: lat,
                    lon = row.locationLon ?: lon,
                )
            }
            .toList()
    }

    override suspend fun hourly(
        startMs: Long,
        endMs: Long,
        lat: Double,
        lon: Double,
        sourceIds: List<String>,
    ): List<HourlyForecast> {
        if (sourceIds.isEmpty()) return emptyList()
        val allowed = sourceIds.toSet()
        return dao.getHourlyHistorySnapshots(lat, lon, source = null, startMs, endMs)
            .filter { it.source in allowed }
    }
}

/**
 * Multi-day "Upcoming rainfall" card at the bottom of Forecast Comparison, backed by the shared
 * [UpcomingRainfall] / [UpcomingRainfallTable] model (mirrors Android's `ForecastComparisonActivity`).
 *
 * Hides completely when [summary] is dry across all periods; if the selected [period] is dry while
 * another period has rain, keeps the header + selector visible with a concise empty-period note so
 * the user can always switch back.
 */
@Composable
internal fun UpcomingRainfallCard(
    summary: UpcomingRainfall.SummaryByPeriod,
    period: UpcomingRainfall.Period,
    onPeriodChange: (UpcomingRainfall.Period) -> Unit,
    selectedDate: LocalDate,
    onDayClick: (LocalDate) -> Unit,
    today: LocalDate = LocalDate.now(),
) {
    if (summary.isEmpty) return

    val rows = summary.forPeriod(period)
    val cells = rows.map { row ->
        UpcomingRainfallTable.cells(row = row, today = today, selectedDate = selectedDate)
    }
    val dayHeader = "Day"
    val medianHeader = "Median"
    val rangeHeader = "Range"
    val sourcesHeader = "Src"

    Column(Modifier.fillMaxWidth().testTag("upcoming_rainfall_section")) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "Upcoming rainfall",
                fontWeight = FontWeight.Bold,
                fontSize = 16.sp,
                modifier = Modifier.weight(1f),
            )
            UpcomingRainfallPeriodSelector(
                selected = period,
                onSelect = onPeriodChange,
            )
        }
        Spacer(Modifier.height(4.dp))
        DataCard(Modifier.fillMaxWidth().testTag("upcoming_rainfall_card")) {
            if (rows.isEmpty()) {
                Text(
                    upcomingRainfallEmptyText(period),
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp).testTag("upcoming_rainfall_empty"),
                    color = ObsStyle.textSecondary,
                    fontSize = UpcomingRainfallTable.LEGEND_FONT_SP.sp,
                )
            } else {
                BoxWithConstraints(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                    val textMeasurer = rememberTextMeasurer()
                    val density = LocalDensity.current.density
                    val baseStyle = LocalTextStyle.current.copy(fontSize = UpcomingRainfallTable.TABLE_FONT_SP.sp)
                    val layout = UpcomingRainfallTable.layout(
                        tableWidth = maxWidth.value,
                        dayHeader = dayHeader,
                        medianHeader = medianHeader,
                        rangeHeader = rangeHeader,
                        sourcesHeader = sourcesHeader,
                        cells = cells,
                        minGap = UpcomingRainfallTable.MIN_GAP_DP,
                        minBarWidth = UpcomingRainfallTable.MIN_BAR_WIDTH_DP,
                        maxBarWidth = UpcomingRainfallTable.MAX_BAR_WIDTH_DP,
                    ) { text, bold ->
                        val style = baseStyle.copy(fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal)
                        textMeasurer.measure(text, style, maxLines = 1, softWrap = false).size.width / density
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        UpcomingRainfallHeaderRow(dayHeader, medianHeader, rangeHeader, sourcesHeader, layout)
                        cells.forEach { cell ->
                            UpcomingRainfallDataRow(cell, layout, onClick = { onDayClick(cell.date) })
                        }
                        Text(
                            upcomingRainfallLegendText(period),
                            modifier = Modifier.padding(top = 6.dp).testTag("upcoming_rainfall_legend"),
                            color = ObsStyle.textSecondary,
                            fontSize = UpcomingRainfallTable.LEGEND_FONT_SP.sp,
                            lineHeight = 18.sp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun UpcomingRainfallPeriodSelector(
    selected: UpcomingRainfall.Period,
    onSelect: (UpcomingRainfall.Period) -> Unit,
) {
    val shape = RoundedCornerShape(UpcomingRainfallTable.SELECTOR_RADIUS_DP.dp)
    Row(
        modifier = Modifier
            .clip(shape)
            .background(ObsStyle.cardFill)
            .border(BorderStroke(1.dp, ObsStyle.cardBorder), shape)
            .padding(2.dp)
            .testTag("upcoming_rainfall_period_selector"),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        UpcomingRainfallTable.SELECTOR_OPTIONS.forEach { option ->
            val isSelected = option == selected
            val label = when (option) {
                UpcomingRainfall.Period.DAY -> "Day"
                UpcomingRainfall.Period.NIGHT -> "Night"
                UpcomingRainfall.Period.ALL -> "All"
            }
            Text(
                text = label,
                color = if (isSelected) ObsStyle.accent else ObsStyle.textSecondary,
                fontSize = UpcomingRainfallTable.SELECTOR_FONT_SP.sp,
                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier
                    .clip(RoundedCornerShape((UpcomingRainfallTable.SELECTOR_RADIUS_DP - 2f).dp))
                    .background(if (isSelected) ObsStyle.sourceButtonFill else Color.Transparent)
                    .pointerHoverIcon(PointerIcon.Hand)
                    .clickable { if (!isSelected) onSelect(option) }
                    .padding(horizontal = 9.dp, vertical = 4.dp)
                    .testTag("upcoming_rainfall_period_${option.storedValue.lowercase()}"),
            )
        }
    }
}

internal fun upcomingRainfallLegendText(period: UpcomingRainfall.Period): String = when (period) {
    UpcomingRainfall.Period.ALL ->
        "★ wettest day by median (prev 8pm–8pm) · bar shows median and min–max across sources · click a day to inspect"
    UpcomingRainfall.Period.DAY ->
        "★ wettest day by median (8am–8pm) · bar shows median and min–max across sources · click a day to inspect"
    UpcomingRainfall.Period.NIGHT ->
        "★ wettest night by median (prev 8pm–8am) · bar shows median and min–max across sources · click a day to inspect"
}

internal fun upcomingRainfallEmptyText(period: UpcomingRainfall.Period): String = when (period) {
    UpcomingRainfall.Period.ALL -> "No measurable rain forecast."
    UpcomingRainfall.Period.DAY -> "No measurable daytime rain forecast (8am–8pm)."
    UpcomingRainfall.Period.NIGHT -> "No measurable nighttime rain forecast (prev 8pm–8am)."
}

@Composable
private fun UpcomingRainfallHeaderRow(
    dayHeader: String,
    medianHeader: String,
    rangeHeader: String,
    sourcesHeader: String,
    layout: UpcomingRainfallTable.Layout,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp).testTag("upcoming_rainfall_header"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(dayHeader, Modifier.width(layout.dayWidth.dp), color = ObsStyle.textSecondary, fontSize = UpcomingRainfallTable.TABLE_FONT_SP.sp, maxLines = 1, softWrap = false)
        Text(medianHeader, Modifier.width((layout.medianWidth + layout.gap).dp), color = ObsStyle.textSecondary, fontSize = UpcomingRainfallTable.TABLE_FONT_SP.sp, textAlign = TextAlign.End, maxLines = 1, softWrap = false)
        Text(rangeHeader, Modifier.width((layout.rangeWidth + layout.gap).dp), color = ObsStyle.textSecondary, fontSize = UpcomingRainfallTable.TABLE_FONT_SP.sp, textAlign = TextAlign.End, maxLines = 1, softWrap = false)
        if (layout.showBar) {
            Spacer(Modifier.width((layout.gap + layout.barWidth).dp))
        }
        Text(sourcesHeader, Modifier.weight(1f), color = ObsStyle.textSecondary, fontSize = UpcomingRainfallTable.TABLE_FONT_SP.sp, textAlign = TextAlign.End, maxLines = 1, softWrap = false)
    }
}

@Composable
private fun UpcomingRainfallDataRow(
    cell: UpcomingRainfallTable.Cells,
    layout: UpcomingRainfallTable.Layout,
    onClick: () -> Unit,
) {
    val bold = cell.isWettest || cell.isSelected
    val rowBg = if (cell.isSelected) Color(UpcomingRainfallTable.SELECTED_ROW_BG_ARGB) else Color.Transparent
    val trackColor = Color(UpcomingRainfallTable.BAR_TRACK_ARGB)
    val rangeColor = Color(UpcomingRainfallTable.BAR_RANGE_ARGB)
    val medianColor = Color(
        if (cell.isWettest) UpcomingRainfallTable.BAR_WETTEST_ARGB else UpcomingRainfallTable.BAR_MEDIAN_ARGB,
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(4.dp))
            .background(rowBg)
            .clickable(onClick = onClick)
            .padding(vertical = 3.dp)
            .testTag("upcoming_rainfall_row_${cell.date}"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            cell.day,
            Modifier.width(layout.dayWidth.dp),
            color = Color.White,
            fontSize = UpcomingRainfallTable.TABLE_FONT_SP.sp,
            fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
            maxLines = 1,
            softWrap = false,
        )
        Text(
            cell.median,
            Modifier.width((layout.medianWidth + layout.gap).dp),
            color = Color.White,
            fontSize = UpcomingRainfallTable.TABLE_FONT_SP.sp,
            fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
            textAlign = TextAlign.End,
            maxLines = 1,
            softWrap = false,
        )
        Text(
            cell.range,
            Modifier.width((layout.rangeWidth + layout.gap).dp),
            color = Color.White,
            fontSize = UpcomingRainfallTable.TABLE_FONT_SP.sp,
            fontWeight = if (cell.isSelected) FontWeight.Bold else FontWeight.Normal,
            textAlign = TextAlign.End,
            maxLines = 1,
            softWrap = false,
        )
        if (layout.showBar) {
            Spacer(Modifier.width(layout.gap.dp))
            Canvas(Modifier.width(layout.barWidth.dp).height(UpcomingRainfallTable.BAR_HEIGHT_DP.dp)) {
                val w = size.width
                val h = size.height
                val radius = CornerRadius(h / 2f, h / 2f)
                drawRoundRect(color = trackColor, size = Size(w, h), cornerRadius = radius)
                val rangeStart = (cell.minBarFraction * w).coerceIn(0f, w)
                val rangeEnd = (cell.maxBarFraction * w).coerceIn(rangeStart, w)
                if (rangeEnd > rangeStart) {
                    drawRoundRect(
                        color = rangeColor,
                        topLeft = Offset(rangeStart, 0f),
                        size = Size(rangeEnd - rangeStart, h),
                        cornerRadius = radius,
                    )
                }
                val medEnd = (cell.barFraction * w).coerceIn(0f, w)
                if (medEnd > 0f) {
                    drawRoundRect(
                        color = medianColor,
                        topLeft = Offset.Zero,
                        size = Size(medEnd.coerceAtLeast(h * 0.4f), h),
                        cornerRadius = radius,
                    )
                }
            }
        }
        Text(
            cell.sources,
            Modifier.weight(1f),
            color = Color.White,
            fontSize = UpcomingRainfallTable.TABLE_FONT_SP.sp,
            fontWeight = if (cell.isSelected) FontWeight.Bold else FontWeight.Normal,
            textAlign = TextAlign.End,
            maxLines = 1,
            softWrap = false,
        )
    }
}
