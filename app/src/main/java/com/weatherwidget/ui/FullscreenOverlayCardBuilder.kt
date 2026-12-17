package com.weatherwidget.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.weatherwidget.R
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.StationType
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.graph.FetchDotLabel
import com.weatherwidget.shared.graph.ForecastDeltaLabel
import com.weatherwidget.shared.graph.GraphPopupPositioner
import com.weatherwidget.shared.graph.TemperatureOverlayLogic
import com.weatherwidget.shared.observations.ObservationOrigin
import com.weatherwidget.shared.observations.SpatialOutlierWeight
import com.weatherwidget.shared.util.FetchScheduleFormatter
import com.weatherwidget.shared.util.FetchScheduleSnapshot
import com.weatherwidget.shared.util.TempUtils
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Populates and positions the floating inspection cards inside [FullscreenWidgetActivity]:
 * 1. Now-dot nearest official station card (desktop `NowDotStationsPopup` parity).
 * 2. Fetch-dot staleness age explanation card with live 1-second countdown (`FetchDotAgePopup`).
 * 3. Header source fetch schedule card with live 1-second countdown (`HeaderSourceSchedulePopup`).
 *
 * Placement uses `:shared` [GraphPopupPositioner] and station/age calculations use `:shared`
 * [TemperatureOverlayLogic], [FetchDotLabel], and [FetchScheduleFormatter].
 */
internal object FullscreenOverlayCardBuilder {
    private val timeFormatter = DateTimeFormatter.ofPattern("h:mm a").withZone(ZoneId.systemDefault())
    private const val PREFERRED_STATION_WIDTH_DP = 250f
    private const val PREFERRED_AGE_WIDTH_DP = 270f
    private const val PREFERRED_SCHEDULE_WIDTH_DP = 260f

    fun showStationCard(
        context: Context,
        card: LinearLayout,
        container: ViewGroup,
        selection: TemperatureOverlayLogic.NowDotStationSelection,
        anchor: GraphPopupPositioner.RectPx,
        useCelsius: Boolean,
        nowMs: Long,
    ) {
        card.removeAllViews()
        val density = context.resources.displayMetrics.density
        selection.shown.forEachIndexed { idx, obs ->
            if (idx > 0) {
                card.addView(divider(context, density))
            }
            val outlierStatus = selection.outlierStatuses[obs.stationId] ?: SpatialOutlierWeight.Status.NORMAL
            card.addView(buildStationRow(context, obs, useCelsius, nowMs, density, outlierStatus))
        }
        positionBesideAnchor(card, container, anchor, (PREFERRED_STATION_WIDTH_DP * density).toInt(), density)
    }

    fun showAgeExplanationCard(
        context: Context,
        card: LinearLayout,
        container: ViewGroup,
        details: FetchDotLabel.AgeDetails,
        schedule: FetchScheduleSnapshot?,
        anchor: GraphPopupPositioner.RectPx,
        nowMs: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
        locale: Locale = Locale.getDefault(),
    ) {
        card.removeAllViews()
        val density = context.resources.displayMetrics.density

        val title = if (details.ageMinutes == 0L) {
            context.getString(R.string.obs_age_title_just_now)
        } else {
            context.getString(R.string.obs_age_title, details.ageLabel)
        }
        val calculation = context.getString(
            R.string.obs_age_calculation,
            details.nowTimeText,
            details.observedTimeText,
            details.ageLabel,
        )
        val fetchedNote = details.fetchedTimeText?.let {
            context.getString(R.string.obs_age_last_fetched, it)
        }
        val nextFetchNote = formatNextObsLine(context, schedule, nowMs, zoneId, locale)
        val stations = details.newestStations
        val body = when (stations.size) {
            0 -> context.getString(R.string.obs_age_body_generic)
            1 -> context.getString(R.string.obs_age_body_single_station, stations[0])
            2 -> context.getString(R.string.obs_age_body_two_stations, stations[0], stations[1])
            else -> context.getString(R.string.obs_age_body_many_stations, stations[0], stations[1], stations.size - 2)
        }

        card.addView(lineText(context, title, 13f, Color.WHITE, bold = true))
        card.addView(lineText(context, calculation, 12f, Color.parseColor("#FFFF8AA8"), bold = true, topMarginDp = 4f, density = density))
        if (fetchedNote != null) {
            card.addView(lineText(context, fetchedNote, 11.5f, Color.parseColor("#FFD6DBE2"), topMarginDp = 3f, density = density))
        }
        if (nextFetchNote != null) {
            card.addView(lineText(context, nextFetchNote, 11.5f, Color.parseColor("#FF93D5FF"), bold = true, topMarginDp = 3f, density = density))
        }
        card.addView(lineText(context, body, 11.5f, Color.parseColor("#FFCCCCCC"), topMarginDp = 5f, density = density))

        positionBesideAnchor(card, container, anchor, (PREFERRED_AGE_WIDTH_DP * density).toInt(), density)
    }

    fun showForecastDeltaCard(
        context: Context,
        card: LinearLayout,
        container: ViewGroup,
        details: ForecastDeltaLabel.DeltaDetails,
        anchor: GraphPopupPositioner.RectPx,
        accentColorArgb: Int? = null,
    ) {
        card.removeAllViews()
        val density = context.resources.displayMetrics.density

        val title = context.getString(R.string.forecast_delta_title, details.deltaLabel)
        val calculation = context.getString(
            R.string.forecast_delta_calculation,
            details.observedTempText,
            details.forecastTempText,
            details.calculationDeltaText,
        )
        val sourceClause = if (details.forecastSourceName == details.actualsSourceName) {
            context.getString(R.string.forecast_delta_source_same, details.forecastSourceName)
        } else {
            context.getString(
                R.string.forecast_delta_source_diff,
                details.forecastSourceName,
                details.actualsSourceName,
            )
        }
        val contextNote = if (details.observedTimeText != null) {
            context.getString(R.string.forecast_delta_context_at, details.observedTimeText, sourceClause)
        } else {
            sourceClause
        }
        val anchorNote = details.forecastAnchorTimeText?.let { anchorTime ->
            context.getString(R.string.forecast_delta_anchor_note, anchorTime)
        }
        val body = context.getString(R.string.forecast_delta_body)
        val calcColor = accentColorArgb ?: Color.parseColor("#FF93D5FF")

        card.addView(lineText(context, title, 13f, Color.WHITE, bold = true))
        card.addView(lineText(context, calculation, 12f, calcColor, bold = true, topMarginDp = 4f, density = density))
        card.addView(lineText(context, contextNote, 11.5f, Color.parseColor("#FFD6DBE2"), topMarginDp = 3f, density = density))
        if (anchorNote != null) {
            card.addView(lineText(context, anchorNote, 11.5f, Color.parseColor("#FFFFD180"), bold = true, topMarginDp = 3f, density = density))
        }
        card.addView(lineText(context, body, 11.5f, Color.parseColor("#FFCCCCCC"), topMarginDp = 5f, density = density))

        positionBesideAnchor(card, container, anchor, (PREFERRED_AGE_WIDTH_DP * density).toInt(), density)
    }

    fun showSourceScheduleCard(
        context: Context,
        card: LinearLayout,
        container: ViewGroup,
        source: WeatherSource,
        lastObservationFetchedAtMs: Long?,
        lastForecastFetchedAtMs: Long?,
        schedule: FetchScheduleSnapshot?,
        canSwitchSource: Boolean,
        nowMs: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
        locale: Locale = Locale.getDefault(),
    ) {
        card.removeAllViews()
        val density = context.resources.displayMetrics.density

        card.addView(lineText(context, source.displayName, 13.5f, Color.WHITE, bold = true))
        card.addView(
            lineText(
                context,
                context.getString(R.string.schedule_section_observations),
                11.5f,
                Color.parseColor("#FFD6DBE2"),
                bold = true,
                topMarginDp = 6f,
                density = density,
            ),
        )
        card.addView(
            lineText(
                context,
                formatScheduleNextLine(
                    context = context,
                    atMs = schedule?.observationNextAtMs,
                    paused = schedule?.observationPaused == true,
                    nowMs = nowMs,
                    zoneId = zoneId,
                    locale = locale,
                ),
                11.5f,
                Color.parseColor("#FF93D5FF"),
                bold = true,
                topMarginDp = 2f,
                density = density,
            ),
        )
        lastObservationFetchedAtMs?.takeIf { it > 0L }?.let { ms ->
            FetchScheduleFormatter.formatClockWithSeconds(ms, zoneId, locale)?.let { clock ->
                card.addView(
                    lineText(
                        context,
                        context.getString(R.string.schedule_last, clock),
                        11f,
                        Color.parseColor("#FFBBBBBB"),
                        topMarginDp = 1f,
                        density = density,
                    ),
                )
            }
        }

        card.addView(
            lineText(
                context,
                context.getString(R.string.schedule_section_forecast),
                11.5f,
                Color.parseColor("#FFD6DBE2"),
                bold = true,
                topMarginDp = 6f,
                density = density,
            ),
        )
        card.addView(
            lineText(
                context,
                formatScheduleNextLine(
                    context = context,
                    atMs = schedule?.forecastNextAtFor(source.id),
                    paused = false,
                    nowMs = nowMs,
                    zoneId = zoneId,
                    locale = locale,
                ),
                11.5f,
                Color.parseColor("#FF93D5FF"),
                bold = true,
                topMarginDp = 2f,
                density = density,
            ),
        )
        lastForecastFetchedAtMs?.takeIf { it > 0L }?.let { ms ->
            FetchScheduleFormatter.formatClockWithSeconds(ms, zoneId, locale)?.let { clock ->
                card.addView(
                    lineText(
                        context,
                        context.getString(R.string.schedule_last, clock),
                        11f,
                        Color.parseColor("#FFBBBBBB"),
                        topMarginDp = 1f,
                        density = density,
                    ),
                )
            }
        }

        if (canSwitchSource) {
            card.addView(
                lineText(
                    context,
                    context.getString(R.string.schedule_switch_hint),
                    10.5f,
                    Color.parseColor("#FF999999"),
                    topMarginDp = 6f,
                    density = density,
                ),
            )
        }

        val preferredW = (PREFERRED_SCHEDULE_WIDTH_DP * density).toInt()
        val containerW = container.width.takeIf { it > 0 } ?: (preferredW + (24 * density).toInt())
        val containerH = container.height.takeIf { it > 0 } ?: (400 * density).toInt()
        val maxW = minOf(preferredW, (containerW - 16 * density).toInt().coerceAtLeast(1))
        card.measure(
            View.MeasureSpec.makeMeasureSpec(maxW, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(containerH, View.MeasureSpec.AT_MOST),
        )
        val lp = (card.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(card.measuredWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.width = card.measuredWidth
        lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
        lp.gravity = Gravity.TOP or Gravity.START
        lp.leftMargin = (containerW - card.measuredWidth - (8 * density).toInt()).coerceAtLeast((8 * density).toInt())
        lp.topMargin = (6 * density).toInt()
        card.layoutParams = lp
        card.visibility = View.VISIBLE
    }

    private fun buildStationRow(
        context: Context,
        obs: ObservationReading,
        useCelsius: Boolean,
        nowMs: Long,
        density: Float,
        outlierStatus: SpatialOutlierWeight.Status = SpatialOutlierWeight.Status.NORMAL,
    ): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val leftCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val name = ObservationAdapter.stationDisplayName(context, obs.stationId, obs.stationName)
        leftCol.addView(lineText(context, name, 12.5f, Color.WHITE, bold = true))

        val dist = if (obs.distanceKm > 0.0) String.format(Locale.getDefault(), " \u2022 %.1f mi", obs.distanceKm * 0.621371) else ""
        val origin = ObservationOrigin.of(obs.timestamp, obs.qcFailed, obs.isWebFallback, nowMs, outlierStatus)
        val badgeColor = when {
            origin == ObservationOrigin.Kind.QC_FAILED ||
                origin == ObservationOrigin.Kind.STALE ||
                origin == ObservationOrigin.Kind.OUTLIER -> Color.parseColor("#FFFF6B6B")
            origin == ObservationOrigin.Kind.SUSPECT -> Color.parseColor("#FFE8A24E")
            obs.stationType == StationType.OFFICIAL -> Color.parseColor("#FF4FC3F7")
            else -> Color.parseColor("#FFA5D6A7")
        }
        val typeText = when (origin) {
            ObservationOrigin.Kind.OUTLIER -> context.getString(
                R.string.station_type_origin_format,
                obs.stationType.name,
                context.getString(R.string.station_origin_outlier),
            )
            ObservationOrigin.Kind.SUSPECT -> context.getString(
                R.string.station_type_origin_format,
                obs.stationType.name,
                context.getString(R.string.station_origin_suspect),
            )
            else -> obs.stationType.name
        }
        leftCol.addView(
            lineText(
                context,
                "${obs.stationId}$dist \u2022 $typeText",
                10.5f,
                badgeColor,
                topMarginDp = 2f,
                density = density,
            ),
        )
        val reported = timeFormatter.format(Instant.ofEpochMilli(obs.timestamp))
        val fetched = if (obs.fetchedAt > 0L) timeFormatter.format(Instant.ofEpochMilli(obs.fetchedAt)) else "—"
        leftCol.addView(
            lineText(
                context,
                "${context.getString(R.string.obs_reported_prefix)}$reported${context.getString(R.string.obs_fetched_separator)}$fetched",
                10.5f,
                Color.parseColor("#FFCCCCCC"),
                topMarginDp = 2f,
                density = density,
            ),
        )
        if (obs.condition.isNotBlank()) {
            leftCol.addView(lineText(context, obs.condition, 10.5f, Color.parseColor("#FFAAAAAA"), topMarginDp = 1f, density = density))
        }

        val tempText = if (origin == ObservationOrigin.Kind.QC_FAILED || origin == ObservationOrigin.Kind.STALE) {
            "—"
        } else {
            val v = if (useCelsius) TempUtils.fahrenheitToCelsius(obs.temperature) else obs.temperature
            String.format(Locale.getDefault(), "%.1f\u00B0", v)
        }
        val tempColor = when (origin) {
            ObservationOrigin.Kind.OUTLIER -> Color.parseColor("#FFFF6B6B")
            ObservationOrigin.Kind.SUSPECT -> Color.parseColor("#FFE8A24E")
            else -> ObservationAdapter.obsTempToColor(obs.temperature)
        }
        val tempView = TextView(context).apply {
            text = tempText
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(tempColor)
            setPadding((10 * density).toInt(), 0, 0, 0)
        }

        row.addView(leftCol)
        row.addView(tempView)
        return row
    }

    private fun positionBesideAnchor(
        card: LinearLayout,
        container: ViewGroup,
        anchor: GraphPopupPositioner.RectPx,
        preferredWidthPx: Int,
        density: Float,
    ) {
        val containerW = container.width.takeIf { it > 0 } ?: (preferredWidthPx + (40 * density).toInt())
        val containerH = container.height.takeIf { it > 0 } ?: (400 * density).toInt()
        val gapPx = GraphPopupPositioner.DEFAULT_GAP_PX * density
        val fitW = GraphPopupPositioner.fitWidth(anchor, containerW, preferredWidthPx, gapPx)
            .coerceAtLeast(minOf(preferredWidthPx, (containerW - 16 * density).toInt()).coerceAtLeast(1))
        card.measure(
            View.MeasureSpec.makeMeasureSpec(fitW, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(containerH, View.MeasureSpec.AT_MOST),
        )
        val pos = GraphPopupPositioner.calculate(
            anchor = anchor,
            container = GraphPopupPositioner.SizePx(containerW, containerH),
            popup = GraphPopupPositioner.SizePx(card.measuredWidth, card.measuredHeight),
            gapPx = gapPx,
        )
        val lp = (card.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(card.measuredWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.width = card.measuredWidth
        lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
        lp.gravity = Gravity.TOP or Gravity.START
        lp.leftMargin = pos.x
        lp.topMargin = pos.y
        card.layoutParams = lp
        card.visibility = View.VISIBLE
    }

    private fun formatNextObsLine(
        context: Context,
        schedule: FetchScheduleSnapshot?,
        nowMs: Long,
        zoneId: ZoneId,
        locale: Locale,
    ): String? {
        schedule ?: return null
        val nextAt = schedule.observationNextAtMs
        if (nextAt == null) {
            return if (schedule.observationPaused) context.getString(R.string.obs_age_next_fetch_paused) else null
        }
        val clock = FetchScheduleFormatter.formatClockWithSeconds(nextAt, zoneId, locale) ?: return null
        val remaining = nextAt - nowMs
        return if (remaining <= 0L) {
            context.getString(R.string.obs_age_next_fetch_due, clock)
        } else {
            context.getString(
                R.string.obs_age_next_fetch_countdown,
                clock,
                FetchScheduleFormatter.formatCountdownWithSeconds(remaining),
            )
        }
    }

    private fun formatScheduleNextLine(
        context: Context,
        atMs: Long?,
        paused: Boolean,
        nowMs: Long,
        zoneId: ZoneId,
        locale: Locale,
    ): String {
        if (atMs == null) {
            return if (paused) {
                context.getString(R.string.schedule_next_paused)
            } else {
                context.getString(R.string.schedule_next_unknown)
            }
        }
        val clock = FetchScheduleFormatter.formatClockWithSeconds(atMs, zoneId, locale)
            ?: return context.getString(R.string.schedule_next_unknown)
        val remaining = atMs - nowMs
        return if (remaining <= 0L) {
            context.getString(R.string.schedule_next_due, clock)
        } else {
            context.getString(
                R.string.schedule_next_countdown,
                clock,
                FetchScheduleFormatter.formatCountdownWithSeconds(remaining),
            )
        }
    }

    private fun lineText(
        context: Context,
        text: CharSequence,
        sizeSp: Float,
        color: Int,
        bold: Boolean = false,
        topMarginDp: Float = 0f,
        density: Float = 1f,
    ): TextView = TextView(context).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        if (topMarginDp > 0f) {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = (topMarginDp * density).toInt() }
        }
    }

    private fun divider(context: Context, density: Float): View = View(context).apply {
        setBackgroundColor(Color.parseColor("#26FFFFFF"))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            (1f * density).toInt().coerceAtLeast(1),
        ).apply {
            topMargin = (6 * density).toInt()
            bottomMargin = (6 * density).toInt()
        }
    }
}
