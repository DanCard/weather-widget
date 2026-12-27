package com.weatherwidget.desktop

import com.weatherwidget.data.model.StationType
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.observations.ActualsProviderResolver
import com.weatherwidget.shared.observations.SpatialOutlierWeight
import com.weatherwidget.shared.actuals.BlendBreakdown
import com.weatherwidget.shared.actuals.BlendContribution
import com.weatherwidget.shared.graph.FetchDotLabel
import com.weatherwidget.shared.graph.ForecastDeltaLabel
import com.weatherwidget.shared.graph.GraphPopupPositioner
import com.weatherwidget.shared.graph.GraphRect
import com.weatherwidget.shared.graph.TemperatureOverlayLogic
import com.weatherwidget.shared.util.FetchScheduleFormatter
import com.weatherwidget.shared.util.FetchScheduleSnapshot
import kotlinx.coroutines.delay
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Hover the graph's "now" dot to see the stations behind the blended actual temperature.
 *
 * The dot is the one pixel on the graph that claims to be a measurement, and it is the least
 * self-explanatory: it is an IDW blend of several stations, some of them carried forward by the
 * forecast, so it can legitimately sit outside the range of every reading in the list (see the
 * `observed_dot_is_forecast_extrapolated` finding). This overlay answers "what are the nearby
 * thermometers reading right now" without leaving the graph.
 *
 * **Nothing is derived here.** The cards are the Current Observations window's Observations tab — its default
 * view — rendered by the same [ObservationCard] over the same [visibleStationRows] selection, so the
 * two surfaces list the same stations with the same values by construction. (The overlay used to
 * show the Blend tab's weight table; that answers "how was the blend weighted", which is the tab's
 * question, not the glance's.)
 */

/**
 * Where the now dot was last painted, in Canvas-local pixels.
 *
 * Deliberately **not** Compose state. The centre is only known inside the draw scope, and writing
 * state there that composition reads risks an invalidation loop. The pointer handler only ever runs
 * after a draw has populated this, so a plain holder is both sufficient and cheaper.
 */
class NowDotTarget {
    var centerX: Float? = null
    var centerY: Float? = null
    var radius: Float = 0f

    fun clear() {
        centerX = null
        centerY = null
        radius = 0f
    }

    fun set(x: Float, y: Float, r: Float) {
        centerX = x
        centerY = y
        radius = r
    }
}

/** Extra slop around the painted dot so a ~5 px target is comfortable to hit with a mouse. */
const val NOW_DOT_HOVER_SLOP_PX: Float = TemperatureOverlayLogic.MOUSE_DOT_SLOP_PX

/** Extra slop around the painted fetch-dot age label (`20m`), kept smaller than the dot's slop. */
const val FETCH_DOT_AGE_HOVER_SLOP_PX: Float = TemperatureOverlayLogic.MOUSE_AGE_SLOP_PX

/** Extra slop around the painted forecast-delta label (`+1.2 from forecast`). */
const val FORECAST_DELTA_HOVER_SLOP_PX: Float = TemperatureOverlayLogic.MOUSE_DELTA_SLOP_PX

/** Extra slop around the painted dominant-station label (`knuq 42.8° @ 7:55 am`). */
const val DOMINANT_STATION_HOVER_SLOP_PX: Float = TemperatureOverlayLogic.MOUSE_DOMINANT_STATION_SLOP_PX

/** Test tags for the hourly temperature graph hover overlays. */
const val NOW_DOT_POPUP_TAG: String = "now_dot_stations_popup"
const val FETCH_DOT_AGE_POPUP_TAG: String = "fetch_dot_age_popup"
const val FORECAST_DELTA_POPUP_TAG: String = "forecast_delta_popup"

/**
 * Where the fetch-dot staleness age label (`20m`) was last painted, in Canvas-local pixels.
 *
 * Deliberately **not** Compose state — same non-recomposition discipline as [NowDotTarget].
 */
class FetchDotAgeTarget {
    var bounds: Rect? = null
    var observedAtMs: Long? = null

    fun clear() {
        bounds = null
        observedAtMs = null
    }

    fun set(rect: Rect, observedAt: Long) {
        bounds = rect
        observedAtMs = observedAt
    }
}

/**
 * Where the forecast-delta label (`+1.2 from forecast`) was last painted, in Canvas-local pixels,
 * along with the exact resolver inputs that produced it.
 *
 * Deliberately **not** Compose state — same non-recomposition discipline as [NowDotTarget].
 */
class ForecastDeltaTarget {
    var bounds: Rect? = null
    var deltaF: Float? = null
    var observedTempF: Float? = null
    var forecastTempF: Float? = null
    var observedAtMs: Long? = null
    var forecastAnchorTimeMs: Long? = null
    var accentColorArgb: Int? = null

    fun clear() {
        bounds = null
        deltaF = null
        observedTempF = null
        forecastTempF = null
        observedAtMs = null
        forecastAnchorTimeMs = null
        accentColorArgb = null
    }

    fun set(
        rect: Rect,
        deltaF: Float,
        observedTempF: Float,
        forecastTempF: Float,
        observedAtMs: Long?,
        forecastAnchorTimeMs: Long?,
        accentColorArgb: Int,
    ) {
        this.bounds = rect
        this.deltaF = deltaF
        this.observedTempF = observedTempF
        this.forecastTempF = forecastTempF
        this.observedAtMs = observedAtMs
        this.forecastAnchorTimeMs = forecastAnchorTimeMs
        this.accentColorArgb = accentColorArgb
    }
}

/**
 * Where the clickable NWS dominant-station label (`knuq 42.8° @ 7:55 am`) was last painted, in
 * Canvas-local pixels, along with its resolved NWS station history URL. Cleared whenever the label
 * is hidden or actuals do not come from NWS.
 *
 * Deliberately **not** Compose state — same non-recomposition discipline as [NowDotTarget].
 */
class DominantStationTarget {
    var bounds: Rect? = null
    var historyUrl: String? = null

    fun clear() {
        bounds = null
        historyUrl = null
    }

    fun set(rect: Rect, url: String) {
        bounds = rect
        historyUrl = url
    }
}

/** Which hover target is currently active on [TemperatureGraph]; mutually exclusive by design. */
enum class TemperatureGraphHover {
    NONE,
    NOW_DOT,
    FETCH_DOT_AGE,
    FORECAST_DELTA,
    DOMINANT_STATION,
}

private fun NowDotTarget.toShared(): TemperatureOverlayLogic.DotGeometry? {
    val cx = centerX ?: return null
    val cy = centerY ?: return null
    return TemperatureOverlayLogic.DotGeometry(cx, cy, radius)
}

private fun FetchDotAgeTarget.toShared(): TemperatureOverlayLogic.AgeLabelGeometry? {
    val rect = bounds ?: return null
    return TemperatureOverlayLogic.AgeLabelGeometry(
        bounds = GraphRect(rect.left, rect.top, rect.right, rect.bottom),
        observedAtMs = observedAtMs ?: 0L,
    )
}

private fun ForecastDeltaTarget.toShared(): TemperatureOverlayLogic.DeltaLabelGeometry? {
    val rect = bounds ?: return null
    return TemperatureOverlayLogic.DeltaLabelGeometry(
        bounds = GraphRect(rect.left, rect.top, rect.right, rect.bottom),
    )
}

private fun DominantStationTarget.toShared(): TemperatureOverlayLogic.DominantStationLabelGeometry? {
    val rect = bounds ?: return null
    val url = historyUrl ?: return null
    return TemperatureOverlayLogic.DominantStationLabelGeometry(
        bounds = GraphRect(rect.left, rect.top, rect.right, rect.bottom),
        historyUrl = url,
    )
}

/** True when [pointer] is within the dot's painted radius plus [NOW_DOT_HOVER_SLOP_PX]. */
fun nowDotHitTest(target: NowDotTarget, pointer: Offset): Boolean =
    TemperatureOverlayLogic.hitNowDot(target.toShared(), pointer.x, pointer.y, NOW_DOT_HOVER_SLOP_PX)

/** True when [pointer] is inside the age label's painted bounds inflated by [slopPx]. */
fun fetchDotAgeHitTest(
    target: FetchDotAgeTarget,
    pointer: Offset,
    slopPx: Float = FETCH_DOT_AGE_HOVER_SLOP_PX,
): Boolean = TemperatureOverlayLogic.hitAgeLabel(target.toShared(), pointer.x, pointer.y, slopPx)

/** True when [pointer] is inside the forecast-delta label's painted bounds inflated by [slopPx]. */
fun forecastDeltaHitTest(
    target: ForecastDeltaTarget,
    pointer: Offset,
    slopPx: Float = FORECAST_DELTA_HOVER_SLOP_PX,
): Boolean = TemperatureOverlayLogic.hitDeltaLabel(target.toShared(), pointer.x, pointer.y, slopPx)

/** True when [pointer] is inside the clickable NWS dominant-station label's bounds inflated by [slopPx]. */
fun dominantStationHitTest(
    target: DominantStationTarget,
    pointer: Offset,
    slopPx: Float = DOMINANT_STATION_HOVER_SLOP_PX,
): Boolean = TemperatureOverlayLogic.hitDominantStationLabel(target.toShared(), pointer.x, pointer.y, slopPx)

/** Arbitrates hover/hit between the now dot, staleness age label (`20m`), forecast-delta label, and clickable NWS dominant-station label via `:shared` [TemperatureOverlayLogic]. */
fun resolveTemperatureGraphHover(
    dotTarget: NowDotTarget,
    ageTarget: FetchDotAgeTarget,
    pointer: Offset,
    deltaTarget: ForecastDeltaTarget? = null,
    dominantStationTarget: DominantStationTarget? = null,
): TemperatureGraphHover = when (
    TemperatureOverlayLogic.resolveTarget(
        dot = dotTarget.toShared(),
        age = ageTarget.toShared(),
        x = pointer.x,
        y = pointer.y,
        dotSlopPx = NOW_DOT_HOVER_SLOP_PX,
        ageSlopPx = FETCH_DOT_AGE_HOVER_SLOP_PX,
        delta = deltaTarget?.toShared(),
        deltaSlopPx = FORECAST_DELTA_HOVER_SLOP_PX,
        dominantStation = dominantStationTarget?.toShared(),
        dominantStationSlopPx = DOMINANT_STATION_HOVER_SLOP_PX,
    )
) {
    TemperatureOverlayLogic.Target.NOW_DOT -> TemperatureGraphHover.NOW_DOT
    TemperatureOverlayLogic.Target.FETCH_DOT_AGE -> TemperatureGraphHover.FETCH_DOT_AGE
    TemperatureOverlayLogic.Target.FORECAST_DELTA -> TemperatureGraphHover.FORECAST_DELTA
    TemperatureOverlayLogic.Target.DOMINANT_STATION -> TemperatureGraphHover.DOMINANT_STATION
    TemperatureOverlayLogic.Target.NONE -> TemperatureGraphHover.NONE
}

/**
 * Tracks whether the pointer is over the now dot, its staleness age label (`20m`), the
 * forecast-delta label (`+1.2 from forecast`), or the clickable NWS dominant-station label.
 *
 * [hovered] is passed as the `MutableState` itself rather than its value: only the sibling popups
 * and cursor wrapper read `.value`, which confines recomposition to them. If the graph's own body
 * read it, every mouse move would invalidate the graph and re-run the blend it performs while composing.
 */
@OptIn(ExperimentalComposeUiApi::class)
fun Modifier.temperatureGraphHoverInput(
    dotTarget: NowDotTarget,
    ageTarget: FetchDotAgeTarget,
    hovered: MutableState<TemperatureGraphHover>,
    deltaTarget: ForecastDeltaTarget? = null,
    dominantStationTarget: DominantStationTarget? = null,
): Modifier = this
    .onPointerEvent(PointerEventType.Enter) { event ->
        val position = event.changes.lastOrNull()?.position ?: return@onPointerEvent
        val next = resolveTemperatureGraphHover(dotTarget, ageTarget, position, deltaTarget, dominantStationTarget)
        if (hovered.value != next) hovered.value = next
    }
    .onPointerEvent(PointerEventType.Move) { event ->
        val position = event.changes.lastOrNull()?.position ?: return@onPointerEvent
        val next = resolveTemperatureGraphHover(dotTarget, ageTarget, position, deltaTarget, dominantStationTarget)
        if (hovered.value != next) hovered.value = next
    }
    .onPointerEvent(PointerEventType.Exit) {
        if (hovered.value != TemperatureGraphHover.NONE) hovered.value = TemperatureGraphHover.NONE
    }

/**
 * Applies a hand pointer cursor while hovering the clickable NWS dominant-station link.
 * Reads [hovered] inside its own composition scope so cursor flips never recompose [TemperatureGraph].
 */
@Composable
fun DominantStationCursorBox(
    hovered: MutableState<TemperatureGraphHover>,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val isLinkHovered by remember(hovered) {
        derivedStateOf { hovered.value == TemperatureGraphHover.DOMINANT_STATION }
    }
    Box(
        modifier = modifier.pointerHoverIcon(
            if (isLinkHovered) PointerIcon.Hand else PointerIcon.Default,
        ),
    ) {
        content()
    }
}

/** Real (non-synthetic, non-QC-failed) station IDs whose latest reading matches [observedAtMs]. */
fun newestStationsAt(
    observedAtMs: Long,
    observations: List<ObservationReading>,
    source: WeatherSource,
): List<String> = TemperatureOverlayLogic.newestStationsAt(observedAtMs, observations, source)

/** Most recent `fetchedAt` timestamp among observations belonging to [source]'s actuals provider. */
fun lastObservationFetchedAtMs(
    observations: List<ObservationReading>,
    source: WeatherSource,
): Long? = TemperatureOverlayLogic.lastObservationFetchedAtMs(observations, source)

typealias NowDotStationCards = TemperatureOverlayLogic.NowDotStationSelection

/** Selects the nearest official station card(s) via `:shared` [TemperatureOverlayLogic.selectNowDotStations]. */
fun nowDotStationCards(
    breakdowns: List<BlendBreakdown>,
    observations: List<ObservationReading>,
    source: WeatherSource,
    maxRows: Int = MAX_POPUP_ROWS,
): NowDotStationCards? = TemperatureOverlayLogic.selectNowDotStations(breakdowns, observations, source, maxRows)

/** The nearest official station only: one card is the glance. */
const val MAX_POPUP_ROWS: Int = TemperatureOverlayLogic.MAX_STATION_CARD_ROWS

/**
 * Places the overlay beside the dot, inside the graph's own bounds.
 *
 * Pure so the cases are testable without a UI harness. [anchor] is the dot's bounding box (centre ±
 * radius) and [container] the graph area, both in graph pixels. The overlay is a sibling of the
 * Canvas laid out by [NowDotStationsPopup]'s `Layout`, which is what lets it know its own measured
 * size and the graph's — the two things the old `offset()` Box lacked when it ran off both edges.
 *
 * Why not a `Popup`: tried first. A popup is a separate pointer layer, and opening one sends the
 * Canvas a pointer Exit even when the popup is nowhere near the pointer — hover false, popup gone,
 * hover true again: a flicker loop the moment the dot is touched.
 *
 * Rules, in order: [fitWidth] first so the overlay can always sit beside the dot; sit to the right
 * with [GAP_PX] clearance; flip left when the right would overflow; otherwise the wider side,
 * clamped to the edge; then clamp vertically. The overlay must never cover the dot — the pointer
 * landing on it would end the very hover that opened it.
 */
object NowDotPopupPositioner {
    fun fitWidth(anchor: IntRect, containerWidth: Int, preferred: Int): Int =
        GraphPopupPositioner.fitWidth(
            anchor = GraphPopupPositioner.RectPx(anchor.left, anchor.top, anchor.right, anchor.bottom),
            containerWidth = containerWidth,
            preferred = preferred,
            gapPx = GAP_PX,
        )

    fun calculate(anchor: IntRect, container: IntSize, popup: IntSize): IntOffset {
        val pos = GraphPopupPositioner.calculate(
            anchor = GraphPopupPositioner.RectPx(anchor.left, anchor.top, anchor.right, anchor.bottom),
            container = GraphPopupPositioner.SizePx(container.width, container.height),
            popup = GraphPopupPositioner.SizePx(popup.width, popup.height),
            gapPx = GAP_PX,
        )
        return IntOffset(pos.x, pos.y)
    }
}

/**
 * The overlay itself. Reads [hovered] internally — see [temperatureGraphHoverInput] for why that matters.
 *
 * A `Layout` filling the graph measures the card column with [NowDotPopupPositioner.fitWidth] as
 * its maximum (it wraps to its content below that) and places it where
 * [NowDotPopupPositioner.calculate] says. The layout node has no pointer-input
 * modifier of its own, and the cards are built non-clickable, so the Canvas underneath keeps the
 * hover; the positioner keeps the cards off the dot.
 */
@Composable
fun NowDotStationsPopup(
    hovered: MutableState<TemperatureGraphHover>,
    cards: NowDotStationCards?,
    target: NowDotTarget,
    scale: Float,
    nowMs: Long,
    useCelsius: Boolean,
    currentDewPoint: com.weatherwidget.shared.graph.DewPointSeries.Point? = null,
) {
    if (hovered.value != TemperatureGraphHover.NOW_DOT || cards == null) return
    val dotX = target.centerX ?: return
    val dotY = target.centerY ?: return

    val r = target.radius.roundToInt()
    val anchor = IntRect(dotX.roundToInt() - r, dotY.roundToInt() - r, dotX.roundToInt() + r, dotY.roundToInt() + r)
    val preferredWidthPx = with(LocalDensity.current) { (POPUP_WIDTH_DP * scale).dp.roundToPx() }
    // Card fonts are the Observations tab's sizes times this — a glance, smaller than the tab.
    val fontScale = scale * CARD_FONT_SCALE_PER_UI_SCALE

    Layout(
        modifier = Modifier.fillMaxSize(),
        content = {
            // IntrinsicSize.Max: the column is as wide as its widest line and no wider, and every
            // card fills that width, so the temperatures line up without a slab of empty space.
            Column(
                modifier = Modifier
                    .width(IntrinsicSize.Max)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xF01C1C1E))
                    .padding(horizontal = 4.dp, vertical = 6.dp)
                    .testTag(NOW_DOT_POPUP_TAG),
            ) {
                currentDewPoint?.let { dp ->
                    androidx.compose.material3.Text(
                        text = com.weatherwidget.shared.graph.DewPointMath.formatHoverReadout(
                            tempF = dp.tempF,
                            dewPointF = dp.dewPointF,
                            useCelsius = useCelsius,
                        ),
                        color = Color(com.weatherwidget.shared.graph.DewPointSeries.LINE_ARGB),
                        fontSize = (11f * fontScale).sp,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
                cards.shown.forEach { obs ->
                    ObservationCard(
                        obs = obs,
                        useCelsius = useCelsius,
                        nowMs = nowMs,
                        fontScale = fontScale,
                        showRawMetar = false,
                        clickable = false,
                        compact = true,
                        outlierStatus = cards.outlierStatuses[obs.stationId] ?: SpatialOutlierWeight.Status.NORMAL,
                    )
                }
                // Rows beyond the cap are not footnoted; the Current Observations window lists them.
            }
        },
    ) { measurables, constraints ->
        val container = IntSize(constraints.maxWidth, constraints.maxHeight)
        val width = NowDotPopupPositioner.fitWidth(anchor, container.width, preferredWidthPx)
        val placeable = measurables.single().measure(
            Constraints(maxWidth = width, maxHeight = container.height),
        )
        val pos = NowDotPopupPositioner.calculate(anchor, container, IntSize(placeable.width, placeable.height))
        layout(container.width, container.height) { placeable.place(pos) }
    }
}

/** Desktop English copy rendered inside [FetchDotAgePopup] from shared [FetchDotLabel.AgeDetails]. */
data class FetchDotAgeExplanation(
    val title: String,
    val calculation: String,
    val fetchedNote: String?,
    val body: String,
)

/**
 * Formats shared [FetchDotLabel.AgeDetails] into desktop English prose. Keeps user-facing copy at
 * the platform boundary while `:shared` owns the timing/seconds/station rules.
 */
fun formatFetchDotAgeExplanation(details: FetchDotLabel.AgeDetails): FetchDotAgeExplanation {
    val title = if (details.ageMinutes == 0L) {
        "Observation age: 0m (just now)"
    } else {
        "Observation age: ${details.ageLabel}"
    }
    val calculation =
        "System time ${details.nowTimeText} \u2212 Observed ${details.observedTimeText} = ${details.ageLabel}"
    val fetchedNote = details.fetchedTimeText?.let { fetchedTime ->
        "Last fetched: $fetchedTime (does not affect this calculation)"
    }
    val stations = details.newestStations
    val sourceClause = when (stations.size) {
        0 -> "the latest temperature observation was recorded"
        1 -> "the latest temperature reading from the dominant station (${stations[0]})"
        2 -> "the latest temperature readings from stations ${stations[0]} and ${stations[1]}"
        else -> "the latest temperature readings from stations ${stations[0]}, ${stations[1]}, and ${stations.size - 2} more"
    }
    val body =
        "This shows how much time has passed since $sourceClause. " +
            "The solid pink observed line ends at that reading (the white-and-pink dot), " +
            "and the forecast line takes over from there to NOW and into the future."
    return FetchDotAgeExplanation(
        title = title,
        calculation = calculation,
        fetchedNote = fetchedNote,
        body = body,
    )
}

/**
 * Formats the next scheduled observation fetch line (with seconds in both clock time and countdown)
 * for [FetchDotAgePopup], or null when no schedule snapshot is available.
 */
fun formatNextObservationFetchNote(
    schedule: FetchScheduleSnapshot?,
    nowMs: Long,
    zoneId: ZoneId = ZoneId.systemDefault(),
    locale: Locale = Locale.getDefault(),
): String? {
    schedule ?: return null
    val nextAtMs = schedule.observationNextAtMs
    if (nextAtMs == null) {
        return if (schedule.observationPaused) {
            "Next observation fetch: paused (low battery / screen off)"
        } else {
            null
        }
    }
    val clock = FetchScheduleFormatter.formatClockWithSeconds(nextAtMs, zoneId, locale) ?: return null
    val remainingMs = nextAtMs - nowMs
    return if (remainingMs <= 0L) {
        "Next observation fetch: $clock (due now)"
    } else {
        "Next observation fetch: $clock (in ${FetchScheduleFormatter.formatCountdownWithSeconds(remainingMs)})"
    }
}

/**
 * Hover explanation for the fetch-dot staleness age label (`20m` above the observation dot in
 * zoomed-in temperature views). Shares the sibling-`Layout` pattern and [NowDotPopupPositioner]
 * with [NowDotStationsPopup] so it never causes Compose `Popup` pointer-Exit flicker, stays inside
 * the graph bounds, and never covers the hovered label.
 */
@Composable
fun FetchDotAgePopup(
    hovered: MutableState<TemperatureGraphHover>,
    target: FetchDotAgeTarget,
    observations: List<ObservationReading>,
    source: WeatherSource,
    scale: Float,
    nowMs: Long,
    zoneId: ZoneId = ZoneId.systemDefault(),
    dominantContribution: BlendContribution? = null,
    fetchSchedule: FetchScheduleSnapshot? = null,
    liveClock: Boolean = true,
) {
    if (hovered.value != TemperatureGraphHover.FETCH_DOT_AGE) return
    val bounds = target.bounds ?: return
    val observedAtMs = target.observedAtMs ?: return

    var tickNowMs by remember(liveClock, nowMs) {
        mutableStateOf(if (liveClock) System.currentTimeMillis() else nowMs)
    }
    var liveSchedule by remember(fetchSchedule) {
        mutableStateOf(fetchSchedule ?: DesktopFetchSchedule.store.read())
    }
    if (liveClock) {
        LaunchedEffect(fetchSchedule) {
            while (true) {
                delay(1_000L)
                tickNowMs = System.currentTimeMillis()
                if (fetchSchedule == null) {
                    liveSchedule = DesktopFetchSchedule.store.read()
                }
            }
        }
    }
    val effectiveNowMs = if (liveClock) tickNowMs else nowMs
    val effectiveSchedule = fetchSchedule ?: liveSchedule

    val anchorStations =
        dominantContribution
            ?.takeUnless { it.isSynthetic }
            ?.takeIf { it.lastReadingMs == observedAtMs }
            ?.let { listOf(it.stationId) }
            ?: newestStationsAt(observedAtMs, observations, source)
    val details = FetchDotLabel.ageDetails(
        observedAtMs = observedAtMs,
        nowMs = effectiveNowMs,
        newestStations = anchorStations,
        fetchedAtMs = lastObservationFetchedAtMs(observations, source),
        zoneId = zoneId,
    ) ?: return
    val explanation = formatFetchDotAgeExplanation(details)
    val nextFetchNote = formatNextObservationFetchNote(
        schedule = effectiveSchedule,
        nowMs = effectiveNowMs,
        zoneId = zoneId,
    )

    val anchor = IntRect(
        left = bounds.left.roundToInt(),
        top = bounds.top.roundToInt(),
        right = bounds.right.roundToInt(),
        bottom = bounds.bottom.roundToInt(),
    )
    val preferredWidthPx = with(LocalDensity.current) { (AGE_POPUP_WIDTH_DP * scale).dp.roundToPx() }
    val hPad = (8f * scale).dp
    val vPad = (6f * scale).dp
    val titleSp = (AGE_POPUP_TITLE_SP * scale).sp
    val calcSp = (AGE_POPUP_CALC_SP * scale).sp
    val calcLineHeightSp = (AGE_POPUP_CALC_LINE_HEIGHT_SP * scale).sp
    val bodySp = (AGE_POPUP_BODY_SP * scale).sp
    val bodyLineHeightSp = (AGE_POPUP_BODY_LINE_HEIGHT_SP * scale).sp

    Layout(
        modifier = Modifier.fillMaxSize(),
        content = {
            Column(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xF01C1C1E))
                    .padding(horizontal = hPad, vertical = vPad)
                    .testTag(FETCH_DOT_AGE_POPUP_TAG),
            ) {
                Text(
                    text = explanation.title,
                    fontSize = titleSp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                )
                Spacer(Modifier.height((3f * scale).dp))
                Text(
                    text = explanation.calculation,
                    fontSize = calcSp,
                    lineHeight = calcLineHeightSp,
                    fontWeight = FontWeight.Medium,
                    color = Color(0xFFFF8AA8),
                )
                explanation.fetchedNote?.let { fetchedNote ->
                    Spacer(Modifier.height((2f * scale).dp))
                    Text(
                        text = fetchedNote,
                        fontSize = bodySp,
                        lineHeight = bodyLineHeightSp,
                        color = Color(0xFFD6DBE2),
                    )
                }
                nextFetchNote?.let { nextNote ->
                    Spacer(Modifier.height((2f * scale).dp))
                    Text(
                        text = nextNote,
                        fontSize = bodySp,
                        lineHeight = bodyLineHeightSp,
                        fontWeight = FontWeight.Medium,
                        color = Color(0xFF93D5FF),
                    )
                }
                Spacer(Modifier.height((4f * scale).dp))
                Text(
                    text = explanation.body,
                    fontSize = bodySp,
                    lineHeight = bodyLineHeightSp,
                    color = Color(0xFFCCCCCC),
                )
            }
        },
    ) { measurables, constraints ->
        val container = IntSize(constraints.maxWidth, constraints.maxHeight)
        val width = NowDotPopupPositioner.fitWidth(anchor, container.width, preferredWidthPx)
        val placeable = measurables.single().measure(
            Constraints(maxWidth = width, maxHeight = container.height),
        )
        val pos = NowDotPopupPositioner.calculate(anchor, container, IntSize(placeable.width, placeable.height))
        layout(container.width, container.height) { placeable.place(pos) }
    }
}

/** Desktop English copy rendered inside [ForecastDeltaPopup] from shared [ForecastDeltaLabel.DeltaDetails]. */
data class ForecastDeltaExplanation(
    val title: String,
    val calculation: String,
    val contextNote: String,
    val anchorNote: String?,
    val body: String,
)

/**
 * Formats shared [ForecastDeltaLabel.DeltaDetails] into desktop English prose. Keeps user-facing
 * copy at the platform boundary while `:shared` owns unit scaling, rounding consistency, and times.
 */
fun formatForecastDeltaExplanation(details: ForecastDeltaLabel.DeltaDetails): ForecastDeltaExplanation {
    val title = "Forecast delta: ${details.deltaLabel}"
    val calculation =
        "Observed ${details.observedTempText} \u2212 Forecast ${details.forecastTempText} = ${details.calculationDeltaText}"
    val sourceClause = if (details.forecastSourceName == details.actualsSourceName) {
        "${details.forecastSourceName} forecast vs observations"
    } else {
        "${details.forecastSourceName} forecast vs ${details.actualsSourceName} observations"
    }
    val contextNote = if (details.observedTimeText != null) {
        "At ${details.observedTimeText} \u00b7 $sourceClause"
    } else {
        sourceClause
    }
    val anchorNote = details.forecastAnchorTimeText?.let { anchorTime ->
        "Forecast anchored to newer $anchorTime run (earlier run contradicted it)"
    }
    val body =
        "Difference between the blended observed temperature (pink dot) and the interpolated " +
            "hourly forecast (white dashed line) at the observation time. " +
            "The shaded future curve shifts the forecast by this amount."
    return ForecastDeltaExplanation(
        title = title,
        calculation = calculation,
        contextNote = contextNote,
        anchorNote = anchorNote,
        body = body,
    )
}

/**
 * Hover explanation for the forecast-delta label (`+1.2 from forecast` on the hourly temperature
 * graph). Shares the sibling-`Layout` pattern and [NowDotPopupPositioner] with
 * [NowDotStationsPopup] and [FetchDotAgePopup] so it never causes Compose `Popup` pointer-Exit
 * flicker, stays inside the graph bounds, and never covers the hovered label.
 */
@Composable
fun ForecastDeltaPopup(
    hovered: MutableState<TemperatureGraphHover>,
    target: ForecastDeltaTarget,
    source: WeatherSource,
    scale: Float,
    useCelsius: Boolean,
    zoneId: ZoneId = ZoneId.systemDefault(),
) {
    if (hovered.value != TemperatureGraphHover.FORECAST_DELTA) return
    val bounds = target.bounds ?: return
    val deltaF = target.deltaF ?: return
    val observedTempF = target.observedTempF ?: return
    val forecastTempF = target.forecastTempF ?: return

    val actualsSource = WeatherSource.fromId(ActualsProviderResolver.providerIdFor(source))
    val details = ForecastDeltaLabel.deltaDetails(
        deltaF = deltaF,
        observedTempF = observedTempF,
        forecastTempF = forecastTempF,
        observedAtMs = target.observedAtMs,
        forecastSourceName = source.displayName,
        actualsSourceName = actualsSource.displayName,
        useCelsius = useCelsius,
        forecastAnchorTimeMs = target.forecastAnchorTimeMs,
        zoneId = zoneId,
    ) ?: return
    val explanation = formatForecastDeltaExplanation(details)

    val anchor = IntRect(
        left = bounds.left.roundToInt(),
        top = bounds.top.roundToInt(),
        right = bounds.right.roundToInt(),
        bottom = bounds.bottom.roundToInt(),
    )
    val preferredWidthPx = with(LocalDensity.current) { (AGE_POPUP_WIDTH_DP * scale).dp.roundToPx() }
    val hPad = (8f * scale).dp
    val vPad = (6f * scale).dp
    val titleSp = (AGE_POPUP_TITLE_SP * scale).sp
    val calcSp = (AGE_POPUP_CALC_SP * scale).sp
    val calcLineHeightSp = (AGE_POPUP_CALC_LINE_HEIGHT_SP * scale).sp
    val bodySp = (AGE_POPUP_BODY_SP * scale).sp
    val bodyLineHeightSp = (AGE_POPUP_BODY_LINE_HEIGHT_SP * scale).sp
    val accentColor = target.accentColorArgb?.let { Color(it) } ?: Color(0xFF93D5FF)

    Layout(
        modifier = Modifier.fillMaxSize(),
        content = {
            Column(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xF01C1C1E))
                    .padding(horizontal = hPad, vertical = vPad)
                    .testTag(FORECAST_DELTA_POPUP_TAG),
            ) {
                Text(
                    text = explanation.title,
                    fontSize = titleSp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                )
                Spacer(Modifier.height((3f * scale).dp))
                Text(
                    text = explanation.calculation,
                    fontSize = calcSp,
                    lineHeight = calcLineHeightSp,
                    fontWeight = FontWeight.Medium,
                    color = accentColor,
                )
                Spacer(Modifier.height((2f * scale).dp))
                Text(
                    text = explanation.contextNote,
                    fontSize = bodySp,
                    lineHeight = bodyLineHeightSp,
                    color = Color(0xFFD6DBE2),
                )
                explanation.anchorNote?.let { note ->
                    Spacer(Modifier.height((2f * scale).dp))
                    Text(
                        text = note,
                        fontSize = bodySp,
                        lineHeight = bodyLineHeightSp,
                        fontWeight = FontWeight.Medium,
                        color = Color(0xFFFFD180),
                    )
                }
                Spacer(Modifier.height((4f * scale).dp))
                Text(
                    text = explanation.body,
                    fontSize = bodySp,
                    lineHeight = bodyLineHeightSp,
                    color = Color(0xFFCCCCCC),
                )
            }
        },
    ) { measurables, constraints ->
        val container = IntSize(constraints.maxWidth, constraints.maxHeight)
        val width = NowDotPopupPositioner.fitWidth(anchor, container.width, preferredWidthPx)
        val placeable = measurables.single().measure(
            Constraints(maxWidth = width, maxHeight = container.height),
        )
        val pos = NowDotPopupPositioner.calculate(anchor, container, IntSize(placeable.width, placeable.height))
        layout(container.width, container.height) { placeable.place(pos) }
    }
}

/** Upper bound; the column wraps to its content below this. */
private const val POPUP_WIDTH_DP = 220f

/** Upper bound for the fetch-dot age explanation card. */
private const val AGE_POPUP_WIDTH_DP = 265f
private const val AGE_POPUP_TITLE_SP = 9.5f
private const val AGE_POPUP_CALC_SP = 8.5f
private const val AGE_POPUP_CALC_LINE_HEIGHT_SP = 11.5f
private const val AGE_POPUP_BODY_SP = 8.2f
private const val AGE_POPUP_BODY_LINE_HEIGHT_SP = 11.2f

/** Card text = Observations-tab size × uiScale × this (0.5 read as a list, not a glance). */
private const val CARD_FONT_SCALE_PER_UI_SCALE = 0.36f

/** Clearance between the dot and the overlay, in px. */
private const val GAP_PX = 12f
