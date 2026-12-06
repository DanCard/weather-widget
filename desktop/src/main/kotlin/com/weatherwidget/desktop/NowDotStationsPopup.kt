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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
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
import com.weatherwidget.shared.actuals.BlendBreakdown
import com.weatherwidget.shared.actuals.BlendContribution
import com.weatherwidget.shared.graph.FetchDotLabel
import com.weatherwidget.shared.observations.ObservationSourceMatcher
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
const val NOW_DOT_HOVER_SLOP_PX: Float = 7f

/** Extra slop around the painted fetch-dot age label (`20m`), kept smaller than the dot's slop. */
const val FETCH_DOT_AGE_HOVER_SLOP_PX: Float = 4f

/** Test tags for the hourly temperature graph and header hover overlays. */
const val NOW_DOT_POPUP_TAG: String = "now_dot_stations_popup"
const val FETCH_DOT_AGE_POPUP_TAG: String = "fetch_dot_age_popup"
const val HEADER_SOURCE_SCHEDULE_POPUP_TAG: String = "header_source_schedule_popup"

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

/** Which hover overlay is currently active on [TemperatureGraph]; mutually exclusive by design. */
enum class TemperatureGraphHover {
    NONE,
    NOW_DOT,
    FETCH_DOT_AGE,
}

/**
 * True when [pointer] is within the dot's painted radius plus [NOW_DOT_HOVER_SLOP_PX].
 *
 * Pure so the geometry is testable without a UI harness, the same reason [nowDotStationCards] is. A target with no centre (the dot is off-window, or nothing has been drawn yet) never hits.
 */
fun nowDotHitTest(target: NowDotTarget, pointer: Offset): Boolean {
    val cx = target.centerX ?: return false
    val cy = target.centerY ?: return false
    val dx = pointer.x - cx
    val dy = pointer.y - cy
    return sqrt(dx * dx + dy * dy) <= target.radius + NOW_DOT_HOVER_SLOP_PX
}

/** True when [pointer] is inside the age label's painted bounds inflated by [slopPx]. */
fun fetchDotAgeHitTest(
    target: FetchDotAgeTarget,
    pointer: Offset,
    slopPx: Float = FETCH_DOT_AGE_HOVER_SLOP_PX,
): Boolean {
    val rect = target.bounds ?: return false
    return rect.inflate(slopPx).contains(pointer)
}

/**
 * Arbitrates hover between the now dot and the staleness age label (`20m`) sitting right above it.
 *
 * The dot's [NOW_DOT_HOVER_SLOP_PX] extends close enough to reach the bottom pixels of the age
 * label at 1x scale, so exact hits inside the age label's painted text bounds take priority first;
 * otherwise the dot (center + slop) wins before the age label's outer slop.
 */
fun resolveTemperatureGraphHover(
    dotTarget: NowDotTarget,
    ageTarget: FetchDotAgeTarget,
    pointer: Offset,
): TemperatureGraphHover = when {
    ageTarget.bounds?.contains(pointer) == true -> TemperatureGraphHover.FETCH_DOT_AGE
    nowDotHitTest(dotTarget, pointer) -> TemperatureGraphHover.NOW_DOT
    fetchDotAgeHitTest(ageTarget, pointer) -> TemperatureGraphHover.FETCH_DOT_AGE
    else -> TemperatureGraphHover.NONE
}

/**
 * Tracks whether the pointer is over the now dot or its staleness age label (`20m`).
 *
 * [hovered] is passed as the `MutableState` itself rather than its value: only the sibling popups
 * read `.value`, which confines recomposition to the popups. If the graph's own body read it,
 * every mouse move would invalidate the graph and re-run the blend it performs while composing.
 */
@OptIn(ExperimentalComposeUiApi::class)
fun Modifier.temperatureGraphHoverInput(
    dotTarget: NowDotTarget,
    ageTarget: FetchDotAgeTarget,
    hovered: MutableState<TemperatureGraphHover>,
): Modifier = this
    .onPointerEvent(PointerEventType.Enter) { event ->
        val position = event.changes.lastOrNull()?.position ?: return@onPointerEvent
        val next = resolveTemperatureGraphHover(dotTarget, ageTarget, position)
        if (hovered.value != next) hovered.value = next
    }
    .onPointerEvent(PointerEventType.Move) { event ->
        val position = event.changes.lastOrNull()?.position ?: return@onPointerEvent
        val next = resolveTemperatureGraphHover(dotTarget, ageTarget, position)
        if (hovered.value != next) hovered.value = next
    }
    .onPointerEvent(PointerEventType.Exit) {
        if (hovered.value != TemperatureGraphHover.NONE) hovered.value = TemperatureGraphHover.NONE
    }

/**
 * Real (non-synthetic, non-QC-failed) station IDs whose latest reading matches [observedAtMs],
 * ordered nearest-first via the same [visibleStationRows] selection used by Current Observations.
 */
fun newestStationsAt(
    observedAtMs: Long,
    observations: List<ObservationReading>,
    source: WeatherSource,
): List<String> =
    visibleStationRows(observations.filterNot { it.qcFailed }, source)
        .filter { it.timestamp == observedAtMs }
        .map { it.stationId }

/**
 * Most recent `fetchedAt` timestamp among observations belonging to [source]'s actuals provider,
 * or null when none carry a positive fetch time.
 */
fun lastObservationFetchedAtMs(
    observations: List<ObservationReading>,
    source: WeatherSource,
): Long? =
    observations
        .asSequence()
        .filter { it.fetchedAt > 0L && ObservationSourceMatcher.matchesActualSource(it.stationId, it.api, source) }
        .maxOfOrNull { it.fetchedAt }

/**
 * What the overlay shows: station cards, nothing else (a header naming the blended figure was tried
 * and cut — the dot's own label already says it).
 *
 * [shown] is the [visibleStationRows] selection over [observations] — the Observations tab's exact
 * row set — reduced to OFFICIAL stations and capped at [maxRows] (the nearest first); [remaining] is
 * how many the cap cut.
 */
data class NowDotStationCards(
    val officialOnly: Boolean,
    val shown: List<ObservationReading>,
    val remaining: Int,
)

/**
 * The cards to show, or null when there is nothing worth popping up.
 *
 * Personal stations are dropped when at least one OFFICIAL station is present: near a city the PWS
 * rows outnumber the official ones two to one, and the overlay is a glance, not the list. When the
 * selection has no official station at all (a Synoptic-borrowing setup in PWS-only country) every
 * row is kept rather than showing nothing — [NowDotStationCards.officialOnly] reports which happened.
 *
 * Null rather than an empty frame when the blend produced no point (there is no dot to explain) or
 * the selection is empty, so the caller draws nothing at all.
 */
fun nowDotStationCards(
    breakdowns: List<BlendBreakdown>,
    observations: List<ObservationReading>,
    source: WeatherSource,
    maxRows: Int = MAX_POPUP_ROWS,
): NowDotStationCards? {
    val newest = breakdowns.firstOrNull() ?: return null
    if (newest.contributions.isEmpty()) return null
    val all = visibleStationRows(observations, source)
    if (all.isEmpty()) return null
    val official = all.filter { it.stationType == StationType.OFFICIAL }
    val officialOnly = official.isNotEmpty()
    val rows = if (officialOnly) official else all
    return NowDotStationCards(
        officialOnly = officialOnly,
        shown = rows.take(maxRows),
        remaining = (rows.size - maxRows).coerceAtLeast(0),
    )
}

/** The nearest official station only: one card is the glance. */
const val MAX_POPUP_ROWS: Int = 1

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
    /**
     * The widest the overlay may be and still fit beside the dot on its roomier side, capped at
     * [preferred]. Near the centre of a default-zoom graph the dot leaves under half the width on
     * either side; a card list wider than that has nowhere to go, so the cards narrow (station names
     * ellipsize, as they do in a narrow Current Observations window) rather than the overlay covering the dot.
     */
    fun fitWidth(anchor: IntRect, containerWidth: Int, preferred: Int): Int {
        val gap = GAP_PX.roundToInt()
        val roomRight = containerWidth - anchor.right - gap
        val roomLeft = anchor.left - gap
        return minOf(preferred, maxOf(roomRight, roomLeft)).coerceAtLeast(0)
    }

    fun calculate(anchor: IntRect, container: IntSize, popup: IntSize): IntOffset {
        val gap = GAP_PX.roundToInt()
        val right = anchor.right + gap
        val left = anchor.left - gap - popup.width
        val x = when {
            right + popup.width <= container.width -> right
            left >= 0 -> left
            // Neither side fits (popup wider than fitWidth allows only if the caller ignored it):
            // take the roomier side and clamp to that edge.
            container.width - anchor.right >= anchor.left -> (container.width - popup.width).coerceAtLeast(0)
            else -> 0
        }
        // Top edge a little above the dot, as before, then kept inside the graph.
        val preferredY = anchor.top - 10
        val maxY = (container.height - popup.height).coerceAtLeast(0)
        val y = preferredY.coerceIn(0, maxY)
        return IntOffset(x, y)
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
                cards.shown.forEach { obs ->
                    ObservationCard(
                        obs = obs,
                        useCelsius = useCelsius,
                        nowMs = nowMs,
                        fontScale = fontScale,
                        showRawMetar = false,
                        clickable = false,
                        compact = true,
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

/** Structured copy for [HeaderSourceSchedulePopup] (hovering the header's `NWS`/`WAPI` source label). */
data class HeaderSourceScheduleContent(
    val title: String,
    val observationNextLine: String,
    val observationLastLine: String?,
    val forecastNextLine: String,
    val forecastLastLine: String?,
    val switchHint: String?,
)

fun formatHeaderSourceSchedule(
    sourceName: String,
    sourceId: String,
    lastObservationFetchedAtMs: Long?,
    lastForecastFetchedAtMs: Long?,
    schedule: FetchScheduleSnapshot?,
    nowMs: Long,
    canSwitchSource: Boolean,
    zoneId: ZoneId = ZoneId.systemDefault(),
    locale: Locale = Locale.getDefault(),
): HeaderSourceScheduleContent {
    fun formatNext(atMs: Long?, paused: Boolean): String {
        if (atMs == null) {
            return if (paused) "Next: paused (low battery / screen off)" else "Next: —"
        }
        val clock = FetchScheduleFormatter.formatClockWithSeconds(atMs, zoneId, locale) ?: return "Next: —"
        val remainingMs = atMs - nowMs
        return if (remainingMs <= 0L) {
            "Next: $clock (due now)"
        } else {
            "Next: $clock (in ${FetchScheduleFormatter.formatCountdownWithSeconds(remainingMs)})"
        }
    }

    val obsLast = lastObservationFetchedAtMs?.takeIf { it > 0L }?.let { ms ->
        FetchScheduleFormatter.formatClockWithSeconds(ms, zoneId, locale)?.let { "Last: $it" }
    }
    val forecastLast = lastForecastFetchedAtMs?.takeIf { it > 0L }?.let { ms ->
        FetchScheduleFormatter.formatClockWithSeconds(ms, zoneId, locale)?.let { "Last: $it" }
    }
    return HeaderSourceScheduleContent(
        title = sourceName,
        observationNextLine = formatNext(
            atMs = schedule?.observationNextAtMs,
            paused = schedule?.observationPaused == true,
        ),
        observationLastLine = obsLast,
        forecastNextLine = formatNext(
            atMs = schedule?.forecastNextAtFor(sourceId),
            paused = false,
        ),
        forecastLastLine = forecastLast,
        switchHint = if (canSwitchSource) "Click to switch source" else null,
    )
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

/**
 * Hover overlay for the header's source label (`NWS`, `WAPI`, etc.), showing both observation and
 * forecast next-fetch times with live second-accurate countdowns in every view.
 *
 * Rendered as a non-clickable sibling overlay positioned strictly below the header so it never
 * steals hover from `header_source_label` (zero flicker, click-to-switch stays unobstructed).
 */
@Composable
fun HeaderSourceSchedulePopup(
    hovered: MutableState<Boolean>,
    source: WeatherSource,
    lastObservationFetchedAtMs: Long?,
    lastForecastFetchedAtMs: Long?,
    canSwitchSource: Boolean,
    headerHeightPx: Float,
    scale: Float,
    nowMs: Long? = null,
    zoneId: ZoneId = ZoneId.systemDefault(),
    fetchSchedule: FetchScheduleSnapshot? = null,
) {
    if (!hovered.value) return
    val liveClock = nowMs == null
    var tickNowMs by remember(liveClock, nowMs) {
        mutableStateOf(nowMs ?: System.currentTimeMillis())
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
    val effectiveNowMs = nowMs ?: tickNowMs
    val effectiveSchedule = fetchSchedule ?: liveSchedule
    val content = formatHeaderSourceSchedule(
        sourceName = source.displayName,
        sourceId = source.id,
        lastObservationFetchedAtMs = lastObservationFetchedAtMs,
        lastForecastFetchedAtMs = lastForecastFetchedAtMs,
        schedule = effectiveSchedule,
        nowMs = effectiveNowMs,
        canSwitchSource = canSwitchSource,
        zoneId = zoneId,
    )

    val topOffsetDp = with(LocalDensity.current) { headerHeightPx.toDp() } + 16.dp
    val hPad = (9f * scale).dp
    val vPad = (7f * scale).dp
    val titleSp = (AGE_POPUP_TITLE_SP * scale).sp
    val sectionSp = (AGE_POPUP_BODY_SP * scale).sp
    val detailSp = (AGE_POPUP_BODY_SP * scale).sp
    val detailLineHeightSp = (AGE_POPUP_BODY_LINE_HEIGHT_SP * scale).sp

    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(top = topOffsetDp, end = 12.dp, start = 12.dp, bottom = 12.dp),
        contentAlignment = Alignment.TopEnd,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = (HEADER_SCHEDULE_POPUP_WIDTH_DP * scale).dp)
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0xF21C1C1E))
                .padding(horizontal = hPad, vertical = vPad)
                .testTag(HEADER_SOURCE_SCHEDULE_POPUP_TAG),
        ) {
            Text(
                text = content.title,
                fontSize = titleSp,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
            )
            Spacer(Modifier.height((4f * scale).dp))
            Text(
                text = "Observations",
                fontSize = sectionSp,
                fontWeight = FontWeight.SemiBold,
                color = Color(0xFFFF8AA8),
            )
            Text(
                text = content.observationNextLine,
                fontSize = detailSp,
                lineHeight = detailLineHeightSp,
                fontWeight = FontWeight.Medium,
                color = Color(0xFF93D5FF),
            )
            content.observationLastLine?.let { last ->
                Text(
                    text = last,
                    fontSize = detailSp,
                    lineHeight = detailLineHeightSp,
                    color = Color(0xFFCCCCCC),
                )
            }
            Spacer(Modifier.height((4f * scale).dp))
            Text(
                text = "Forecast",
                fontSize = sectionSp,
                fontWeight = FontWeight.SemiBold,
                color = Color(0xFFE5E7EB),
            )
            Text(
                text = content.forecastNextLine,
                fontSize = detailSp,
                lineHeight = detailLineHeightSp,
                fontWeight = FontWeight.Medium,
                color = Color(0xFF93D5FF),
            )
            content.forecastLastLine?.let { last ->
                Text(
                    text = last,
                    fontSize = detailSp,
                    lineHeight = detailLineHeightSp,
                    color = Color(0xFFCCCCCC),
                )
            }
            content.switchHint?.let { hint ->
                Spacer(Modifier.height((4f * scale).dp))
                Text(
                    text = hint,
                    fontSize = (7.5f * scale).sp,
                    color = Color(0xFF9CA3AF),
                )
            }
        }
    }
}

/** Upper bound; the column wraps to its content below this. */
private const val POPUP_WIDTH_DP = 220f

/** Upper bound for the fetch-dot age explanation card. */
private const val AGE_POPUP_WIDTH_DP = 265f
private const val HEADER_SCHEDULE_POPUP_WIDTH_DP = 240f
private const val AGE_POPUP_TITLE_SP = 9.5f
private const val AGE_POPUP_CALC_SP = 8.5f
private const val AGE_POPUP_CALC_LINE_HEIGHT_SP = 11.5f
private const val AGE_POPUP_BODY_SP = 8.2f
private const val AGE_POPUP_BODY_LINE_HEIGHT_SP = 11.2f

/** Card text = Observations-tab size × uiScale × this (0.5 read as a list, not a glance). */
private const val CARD_FONT_SCALE_PER_UI_SCALE = 0.36f

/** Clearance between the dot and the overlay, in px. */
private const val GAP_PX = 12f
