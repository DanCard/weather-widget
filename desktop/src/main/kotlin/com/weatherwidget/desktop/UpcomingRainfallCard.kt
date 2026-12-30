package com.weatherwidget.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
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
 * Multi-day "Upcoming rainfall" card in Forecast Comparison, backed by the shared
 * [UpcomingRainfall] / [UpcomingRainfallTable] model (mirrors Android's `ForecastComparisonActivity`).
 *
 * Shows `Date | Day | Night | All | [Range] | [Bar] | Src` together in one view, dropping `[Bar]`
 * then `Range` cleanly on narrower viewports, and hides completely when [rows] is empty.
 */
@Composable
internal fun UpcomingRainfallCard(
    rows: List<UpcomingRainfall.DaySummary>,
    selectedDate: LocalDate,
    onDayClick: (LocalDate) -> Unit,
    today: LocalDate = LocalDate.now(),
) {
    if (rows.isEmpty()) return

    val cells = rows.map { row ->
        UpcomingRainfallTable.cells(row = row, today = today, selectedDate = selectedDate)
    }
    val dateHeader = "Date"
    val dayHeader = "Day"
    val nightHeader = "Night"
    val allHeader = "All"
    val rangeHeader = "Range"
    val sourcesHeader = "Src"

    Column(Modifier.fillMaxWidth().testTag("upcoming_rainfall_section")) {
        Text(
            "Upcoming rainfall",
            fontWeight = FontWeight.Bold,
            fontSize = 16.sp,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(4.dp))
        DataCard(Modifier.fillMaxWidth().testTag("upcoming_rainfall_card")) {
            BoxWithConstraints(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                val textMeasurer = rememberTextMeasurer()
                val density = LocalDensity.current.density
                val baseStyle = LocalTextStyle.current.copy(fontSize = UpcomingRainfallTable.TABLE_FONT_SP.sp)
                val layout = UpcomingRainfallTable.layout(
                    tableWidth = maxWidth.value,
                    dateHeader = dateHeader,
                    dayHeader = dayHeader,
                    nightHeader = nightHeader,
                    allHeader = allHeader,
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
                    val (groupStart, groupWidth) = layout.medianGroupBounds()
                    UpcomingRainfallMedianGroupRow(groupStart, groupWidth)
                    UpcomingRainfallHeaderRow(
                        dateHeader, dayHeader, nightHeader, allHeader, rangeHeader, sourcesHeader, layout,
                    )
                    cells.forEach { cell ->
                        UpcomingRainfallDataRow(cell, layout, onClick = { onDayClick(cell.date) })
                    }
                    Text(
                        upcomingRainfallLegendText(showBar = layout.showBar),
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

internal fun upcomingRainfallLegendText(showBar: Boolean): String = if (showBar) {
    "★ wettest All (blue = column peak) · Day 8am–8pm, Night prev 8pm–8am, All 24h · bar: solid = All, shaded = highest source · click a day to inspect"
} else {
    "★ wettest All (blue = column peak) · Day 8am–8pm, Night prev 8pm–8am, All 24h · click a day to inspect"
}

/** "Median" centred over the Day / Night / All columns with a hairline rule underneath, mirroring "Rain" in All sources. */
@Composable
private fun UpcomingRainfallMedianGroupRow(startDp: Float, widthDp: Float) {
    Row(Modifier.fillMaxWidth().testTag("upcoming_rainfall_median_group")) {
        Spacer(Modifier.width(startDp.dp))
        Column(Modifier.width(widthDp.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                "Median",
                color = ObsStyle.textSecondary,
                fontSize = UpcomingRainfallTable.TABLE_FONT_SP.sp,
                maxLines = 1,
                softWrap = false,
            )
            Spacer(
                Modifier.padding(top = 1.dp).fillMaxWidth().height(1.dp)
                    .background(ObsStyle.textSecondary.copy(alpha = 0.5f)),
            )
        }
    }
}

@Composable
private fun UpcomingRainfallHeaderRow(
    dateHeader: String,
    dayHeader: String,
    nightHeader: String,
    allHeader: String,
    rangeHeader: String,
    sourcesHeader: String,
    layout: UpcomingRainfallTable.Layout,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp).testTag("upcoming_rainfall_header"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(dateHeader, Modifier.width(layout.dateWidth.dp), color = ObsStyle.textSecondary, fontSize = UpcomingRainfallTable.TABLE_FONT_SP.sp, maxLines = 1, softWrap = false)
        Text(dayHeader, Modifier.width((layout.dayWidth + layout.gap).dp), color = ObsStyle.textSecondary, fontSize = UpcomingRainfallTable.TABLE_FONT_SP.sp, textAlign = TextAlign.End, maxLines = 1, softWrap = false)
        Text(nightHeader, Modifier.width((layout.nightWidth + layout.gap).dp), color = ObsStyle.textSecondary, fontSize = UpcomingRainfallTable.TABLE_FONT_SP.sp, textAlign = TextAlign.End, maxLines = 1, softWrap = false)
        Text(allHeader, Modifier.width((layout.allWidth + layout.gap).dp), color = ObsStyle.textSecondary, fontSize = UpcomingRainfallTable.TABLE_FONT_SP.sp, textAlign = TextAlign.End, maxLines = 1, softWrap = false)
        if (layout.showRange) {
            Text(rangeHeader, Modifier.width((layout.rangeWidth + layout.gap).dp), color = ObsStyle.textSecondary, fontSize = UpcomingRainfallTable.TABLE_FONT_SP.sp, textAlign = TextAlign.End, maxLines = 1, softWrap = false)
        }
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
    val dateBold = cell.isWettest || cell.isSelected
    val rowBg = if (cell.isSelected) Color(UpcomingRainfallTable.SELECTED_ROW_BG_ARGB) else Color.Transparent
    val accentColor = Color(UpcomingRainfallTable.WETTEST_TEXT_ARGB)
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
            cell.dateLabel,
            Modifier.width(layout.dateWidth.dp),
            color = Color.White,
            fontSize = UpcomingRainfallTable.TABLE_FONT_SP.sp,
            fontWeight = if (dateBold) FontWeight.Bold else FontWeight.Normal,
            maxLines = 1,
            softWrap = false,
        )
        Text(
            cell.day,
            Modifier.width((layout.dayWidth + layout.gap).dp),
            color = if (cell.isWettestDay) accentColor else Color.White,
            fontSize = UpcomingRainfallTable.TABLE_FONT_SP.sp,
            fontWeight = if (cell.isWettestDay || cell.isSelected) FontWeight.Bold else FontWeight.Normal,
            textAlign = TextAlign.End,
            maxLines = 1,
            softWrap = false,
        )
        Text(
            cell.night,
            Modifier.width((layout.nightWidth + layout.gap).dp),
            color = if (cell.isWettestNight) accentColor else Color.White,
            fontSize = UpcomingRainfallTable.TABLE_FONT_SP.sp,
            fontWeight = if (cell.isWettestNight || cell.isSelected) FontWeight.Bold else FontWeight.Normal,
            textAlign = TextAlign.End,
            maxLines = 1,
            softWrap = false,
        )
        Text(
            cell.all,
            Modifier.width((layout.allWidth + layout.gap).dp),
            color = if (cell.isWettest) accentColor else Color.White,
            fontSize = UpcomingRainfallTable.TABLE_FONT_SP.sp,
            fontWeight = if (cell.isWettest || cell.isSelected) FontWeight.Bold else FontWeight.Normal,
            textAlign = TextAlign.End,
            maxLines = 1,
            softWrap = false,
        )
        if (layout.showRange) {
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
        }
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
