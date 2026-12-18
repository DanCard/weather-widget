package com.weatherwidget.shared.graph

import com.weatherwidget.shared.util.Log
import java.time.LocalDateTime
import kotlin.math.abs
import kotlin.math.roundToInt

data class PlacedLabel(
    val index: Int,
    val role: TemperatureRole,
    val text: String,
    val x: Float,
    val baselineY: Float,
    val placedAbove: Boolean,
    val drawLeaderLine: Boolean,
    val leaderFromY: Float,
    val leaderToY: Float,
    val isFuture: Boolean,
    val rawTemperature: Float,
    val displayTemperature: Float,
    val reason: String = "",
    val displacementSteps: Int = 0,
)

object TemperatureLabelEngine {
    private const val TAG = "TempLabelEngine"
    private const val MAX_LEADER_DISPLACEMENT_STEPS = 3
    private const val HARD_BOUND_CLEARANCE_DP = 1f


    private val LOGGED_ROLES: Set<TemperatureRole> = setOf(
        TemperatureRole.ACTUAL_LOW, TemperatureRole.LOW,
        TemperatureRole.ACTUAL_HIGH, TemperatureRole.HIGH,
        TemperatureRole.ACTUAL_END, TemperatureRole.LOCAL,
        TemperatureRole.CENTER,
        TemperatureRole.START, TemperatureRole.END,
    )

    internal fun shouldLogPlacement(role: TemperatureRole): Boolean = role in LOGGED_ROLES

    // prefersAbovePlacement looks at ±VALUE_NEIGHBOR_WINDOW samples and places a value above its
    // curve when the local maximum is within SIGNIFICANT_MAX_GAP degrees of it — i.e. the value sits
    // on (or very near) the top of its neighbourhood. 5 samples and 1° were tuned so a START/END/LOCAL
    // value on a shallow local crest stays above the line instead of flipping below into a pocket.
    private const val VALUE_NEIGHBOR_WINDOW = 5
    private const val SIGNIFICANT_MAX_GAP = 1.0f

    private fun prefersAbovePlacement(candidate: TempLabelCandidate): Boolean {
        val temps = candidate.labelTemps
        val i = candidate.index
        if (i !in temps.indices) return true
        val v = temps[i]
        val lo = maxOf(0, i - VALUE_NEIGHBOR_WINDOW)
        val hi = minOf(temps.lastIndex, i + VALUE_NEIGHBOR_WINDOW)
        var nearMax = v
        for (k in lo..hi) {
            val t = temps[k]
            if (t > nearMax) nearMax = t
        }
        return (nearMax - v) < SIGNIFICANT_MAX_GAP
    }

    /**
     * Do two lows' BELOW slots actually contend for space?
     *
     * [tempToY] is monotonic, so a cooler low always anchors LOWER on the canvas. When both lows sit
     * below their own curves the warmer one therefore reads above the cooler one for free — the
     * ordering the forced-above rule protects is self-enforcing, and can only be inverted when the
     * two below-boxes overlap and the de-collision cascade shifts one of them. Once the anchors are
     * a label-height-plus-gap apart the boxes cannot overlap at all, so the flip buys nothing while
     * costing the low its natural slot under its own trough.
     *
     * (Samsung Fold 2026-08-15: `60.9°` on the observed line vs a `59°` forecast low ~40px lower.
     * Nothing was contending, but the label was lifted into the crook of its own curve anyway.)
     */
    private fun belowSlotsContend(
        warmerAnchorY: Float,
        coolerAnchorY: Float,
        labelHeight: Float,
        belowGapPx: Float,
    ): Boolean = abs(coolerAnchorY - warmerAnchorY) < labelHeight + belowGapPx

    private fun computeForcedAboveLowIndices(
        candidates: List<TempLabelCandidate>,
        tempToY: (Float) -> Float,
        labelHeight: Float,
        belowGapPx: Float,
    ): Set<Int> {
        val lowRoles = setOf(
            TemperatureRole.LOW, TemperatureRole.ACTUAL_LOW,
            TemperatureRole.FORECAST_LOW, TemperatureRole.PAST_FORECAST_LOW,
        )
        val lows = candidates.filter { it.role in lowRoles }
        if (lows.size < 2) return emptySet()
        val window = GraphLabelPlacementUtils.NEARBY_LABEL_WINDOW
        val forced = mutableSetOf<Int>()
        for (c in lows) {
            if (c.role != TemperatureRole.ACTUAL_LOW) continue
            val cVal = c.labelTemps[c.index].roundToInt()
            // Anchor y via tempToY rather than the resolved geometry: this pre-pass runs before any
            // geometry exists, and both an actual low (on originalPoints) and a forecast low (on
            // forecastPoints) anchor at exactly tempToY of their own labelled temperature.
            val cAnchorY = tempToY(c.labelTemps[c.index])
            val hasLowerNeighbor = lows.any { other ->
                other.index != c.index &&
                    abs(other.index - c.index) <= window &&
                    other.labelTemps[other.index].roundToInt() < cVal &&
                    belowSlotsContend(
                        warmerAnchorY = cAnchorY,
                        coolerAnchorY = tempToY(other.labelTemps[other.index]),
                        labelHeight = labelHeight,
                        belowGapPx = belowGapPx,
                    )
            }
            if (hasLowerNeighbor) forced.add(c.index)
        }
        return forced
    }

    // At the graph's LEFT EDGE the START (forecast) label and the nearest actual extreme label often
    // sit at nearly the same x but on opposite sides of their lines, which can invert their reading
    // order (cooler forecast above warmer actual). Scoped to the left edge (the actual label must be
    // within LEFT_EDGE_START_WINDOW of START) so the rest of the tuned placement logic is untouched.
    // Key by index AND role so a forecast and actual label sharing the same sample can still receive
    // independent directions.
    //
    // The remedy is a COMMON side, not opposite sides. Inversion is only possible when the two land
    // on opposite sides of their own curves; put both on the same side and correct order is free,
    // because tempToY is monotonic (warmer anchor = smaller y) and both take the same gap. Sending
    // them to opposite sides also produces correct order, but it buys that order by dragging one
    // label off its natural side — and for an ACTUAL_LOW that means lifting the low off its trough
    // into the crook of its own curve, which is exactly what the Samsung `60.9°` report was about.
    // So the pair adopts the ACTUAL label's natural side and the forecast START moves to meet it.
    private const val LEFT_EDGE_START_WINDOW = 8

    private data class LabelKey(
        val index: Int,
        val role: TemperatureRole,
    )

    private val LEFT_EDGE_ACTUAL_ROLES = setOf(
        TemperatureRole.ACTUAL_LOW, TemperatureRole.ACTUAL_HIGH, TemperatureRole.ACTUAL_END,
    )

    private fun computeLeftEdgeStartOrdering(candidates: List<TempLabelCandidate>, useCelsius: Boolean): Map<LabelKey, Boolean> {
        val start = candidates.firstOrNull { it.role == TemperatureRole.START } ?: return emptyMap()
        val actual = candidates
            .filter {
                it.role in LEFT_EDGE_ACTUAL_ROLES && it.index != start.index &&
                    abs(it.index - start.index) <= LEFT_EDGE_START_WINDOW
            }
            .minByOrNull { abs(it.index - start.index) } ?: return emptyMap()
        val startVal = start.labelTemps[start.index]
        val actualVal = actual.labelTemps[actual.index]
        // Identical displayed values have no order to preserve, so leave both to the normal logic.
        if (TemperatureLabelResolver.formatTemp(startVal, useCelsius) == TemperatureLabelResolver.formatTemp(actualVal, useCelsius)) return emptyMap()
        // The ACTUAL label keeps its natural side and START joins it there: an observed low belongs
        // under its trough and an observed high over its peak, while START has no such attachment.
        val sharedSide = when (actual.role) {
            TemperatureRole.ACTUAL_LOW -> false
            TemperatureRole.ACTUAL_HIGH -> true
            else -> prefersAbovePlacement(actual)
        }
        return mapOf(
            LabelKey(start.index, start.role) to sharedSide,
            LabelKey(actual.index, actual.role) to sharedSide,
        )
    }

    private val LEFT_EDGE_FORECAST_HIGH_ROLES = setOf(
        TemperatureRole.HIGH, TemperatureRole.FORECAST_HIGH, TemperatureRole.PAST_FORECAST_HIGH,
    )

    // Left-edge counterpart to computeLeftEdgeStartOrdering for when the forecast partner is a HIGH
    // (not a START). A left-edge forecast high and a near-coincident equal-or-cooler ACTUAL_HIGH
    // would both be force-placed above and stack (the actual via ActualExtremePlacers.place); drop
    // the cooler observed high BELOW its own peak while the warmer forecast high stays above. Scoped
    // to the left edge AND the equal-or-cooler case, so the lone actual high and the genuinely
    // warmer actual are untouched. Returns ONLY the actual override; the forecast high keeps its
    // existing default-above path.
    private fun computeLeftEdgeHighOrdering(candidates: List<TempLabelCandidate>, useCelsius: Boolean): Map<LabelKey, Boolean> {
        val forecast = candidates
            .filter { it.role in LEFT_EDGE_FORECAST_HIGH_ROLES }
            .minByOrNull { it.index } ?: return emptyMap()
        if (forecast.index > LEFT_EDGE_START_WINDOW) return emptyMap() // left edge only
        val actual = candidates
            .filter {
                it.role == TemperatureRole.ACTUAL_HIGH &&
                    abs(it.index - forecast.index) <= LEFT_EDGE_START_WINDOW
            }
            .minByOrNull { abs(it.index - forecast.index) } ?: return emptyMap()
        val forecastVal = forecast.labelTemps[forecast.index]
        val actualVal = actual.labelTemps[actual.index]
        if (TemperatureLabelResolver.formatTemp(forecastVal, useCelsius) == TemperatureLabelResolver.formatTemp(actualVal, useCelsius)) return emptyMap()
        // Only act when the forecast is the warmer one; a genuinely warmer actual keeps default above.
        if (forecastVal < actualVal) return emptyMap()
        return mapOf(LabelKey(actual.index, actual.role) to false)
    }

    // Forecast-series labels avoid only the FORECAST curve, never the actual curve. A forecast
    // extreme nested under a much taller/deeper actual curve must sit flush on its OWN forecast peak
    // or valley; treating the towering actual curve as an obstacle drives the label far off-anchor
    // with a long, unhelpful leader line. (ACTUAL_LOW is handled the same way via its own carve-out;
    // ACTUAL_HIGH uses ActualExtremePlacers.place; START/END/ACTUAL_END keep full avoidance.)
    private val FORECAST_ONLY_AVOIDANCE_ROLES = setOf(
        TemperatureRole.HIGH, TemperatureRole.LOW, TemperatureRole.LOCAL,
        TemperatureRole.FORECAST_HIGH, TemperatureRole.FORECAST_LOW,
        TemperatureRole.PAST_FORECAST_HIGH, TemperatureRole.PAST_FORECAST_LOW,
    )

    fun computePlacements(
        hours: List<HourData>,
        widthPx: Int,
        heightPx: Int,
        density: Float,
        originalPoints: List<Pair<Float, Float>>,
        forecastPoints: List<Pair<Float, Float>>,
        actualVisiblePoints: List<Pair<Float, Float>>,
        transitionX: Float?,
        fetchDotX: Float?,
        lastObservedTemp: Float?,
        observedAt: Long?,
        effectiveActualEndIndex: Int,
        fetchTime: LocalDateTime?,
        numColumns: Int,
        tempToY: (Float) -> Float,
        metrics: LabelTextMetrics,
        drawnIconBounds: List<GraphRect> = emptyList(),
        // Bounds (fetch-dot value/age labels) treated as HARD obstacles: a candidate overlapping
        // one is always a real collision — never softened by minor-overlap allowance — so e.g. a
        // valley forecast LOW landing on the fetch-dot's pink actual-temp label flips above the
        // curve instead of drawing on top of it. See plans/samsung-clash-of-labels-*.md.
        reservedHardBounds: List<GraphRect> = emptyList(),
        useCelsius: Boolean,
        minTopPx: Float = GraphLabelArea.TOP,
    ): List<PlacedLabel> {
        // A window with no hours (a tapped day whose hourly is still being fetched) has nothing to
        // label; the extrema pass would anchor START/END at index 0 of an empty list.
        if (hours.isEmpty()) return emptyList()
        val extrema = TemperatureLabelResolver.computeExtremaIndices(hours, transitionX, effectiveActualEndIndex, fetchTime, useCelsius)
        val candidates = TemperatureLabelResolver.collectLabelCandidates(
            hours = hours,
            extrema = extrema,
            effectiveActualEndIndex = effectiveActualEndIndex,
            transitionX = transitionX,
            observedAt = observedAt,
            numColumns = numColumns,
            widthPx = widthPx,
            fetchDotX = fetchDotX,
            useCelsius = useCelsius,
        ).toMutableList()

        TemperatureLabelResolver.sortLabelCandidates(candidates)

        val labelAscent = metrics.ascent
        val labelDescent = metrics.descent
        val labelHeight = metrics.height
        // Tighten the above-curve gap so high/peak temperature labels sit closer to the peak.
        // Below-gap (lows) is unchanged; precip/cloud %-labels are unaffected (own getLabelGapDp call).
        val gapDp = GraphLabelPlacementUtils.getLabelGapDp(isFallback = false)
            .copy(aboveDp = GraphLabelPlacementUtils.TEMP_PREFERRED_ABOVE_GAP_DP)

        // Needs labelHeight/gapDp, hence measured before the placement loop rather than with the
        // other pre-passes: the flip is gated on whether the two below-boxes could overlap at all.
        val forcedAboveLows = computeForcedAboveLowIndices(
            candidates = candidates,
            tempToY = tempToY,
            labelHeight = labelHeight,
            belowGapPx = gapDp.belowDp * density,
        )
        // computeLeftEdgeStartOrdering wins on any key collision (its START pairing is the tuned case).
        val leftEdgeOrder = computeLeftEdgeHighOrdering(candidates, useCelsius) + computeLeftEdgeStartOrdering(candidates, useCelsius)
        val drawnLabelMetas = mutableListOf<PlacedLabelMeta>()
        val resultPlacements = mutableListOf<PlacedLabel>()

        Log.v(TAG, "EngineInput: heightPx=$heightPx widthPx=$widthPx fetchDotX=${fetchDotX?.let { String.format("%.1f", it) }} transitionX=${transitionX?.let { String.format("%.1f", it) }} labelHeight=${String.format("%.1f", labelHeight)} hardBounds=${reservedHardBounds.map { "(${String.format("%.1f", it.left)},${String.format("%.1f", it.top)},${String.format("%.1f", it.right)},${String.format("%.1f", it.bottom)})" }}")

        for (candidate in candidates) {
            val idx = candidate.index
            val labelKey = LabelKey(idx, candidate.role)
            val temps = candidate.labelTemps
            val geometry = TemperatureLabelResolver.resolveCandidateGeometry(
                candidate = candidate,
                originalPoints = originalPoints,
                forecastPoints = forecastPoints,
                transitionX = transitionX,
                widthPx = widthPx,
                density = density,
                fetchDotX = fetchDotX,
                lastObservedTemp = lastObservedTemp,
                tempToY = tempToY,
                metrics = metrics,
                useCelsius = useCelsius,
            ) ?: continue

            val forceAbove = idx in forcedAboveLows
            val valueBasedRoles = candidate.role == TemperatureRole.ACTUAL_END ||
                candidate.role == TemperatureRole.LOCAL ||
                candidate.role == TemperatureRole.CENTER ||
                candidate.role == TemperatureRole.START ||
                candidate.role == TemperatureRole.END
            val preferAbove = when {
                labelKey in leftEdgeOrder -> leftEdgeOrder.getValue(labelKey)
                forceAbove -> true
                valueBasedRoles -> prefersAbovePlacement(candidate)
                else -> !geometry.isValley
            }
            val directions = if (preferAbove) listOf(true, false) else listOf(false, true)

            var placed = false
            var forceBaselineY = Float.NaN
            var forceBounds: GraphRect? = null
            var forceX = geometry.clampedX
            var forceDrawBelow = false
            var forceStep = 0
            var flipDecided = false

            // The observed high is the topmost point of its (jagged) line, so it should always sit
            // ABOVE that line — not flip below into a pocket when the high-resolution actual curve
            // spikes past the hourly anchor. Place it above the actual line's local peak under the
            // label, clamping into the header band if there is no room. Above the global observed
            // peak there is only headroom, so this never collides with meaningful data.
            // A left-edge ACTUAL_HIGH paired with a warmer forecast high is rerouted below the curve
            // via leftEdgeOrder; let it flow through the normal loop instead of forcing it above.
            if (candidate.role == TemperatureRole.ACTUAL_HIGH && labelKey !in leftEdgeOrder) {
                ActualExtremePlacers.place(
                    placeAbove = true,
                    widthPx = widthPx,
                    heightPx = heightPx,
                    density = density,
                    actualVisiblePoints = actualVisiblePoints,
                    candidate = candidate,
                    geometry = geometry,
                    labelAscent = labelAscent,
                    labelDescent = labelDescent,
                    drawnLabelMetas = drawnLabelMetas,
                    drawnIconBounds = drawnIconBounds,
                    reservedHardBounds = reservedHardBounds,
                    idx = idx,
                    temps = temps,
                    resultPlacements = resultPlacements,
                    forecastPoints = forecastPoints,
                    minTopPx = minTopPx,
                )
                continue
            }

            // A forced-above ACTUAL_LOW is in the same predicament as the observed high: it has been
            // pushed to the WRONG side of its own trough (so it reads in temperature order above a
            // cooler neighbouring low), which puts the whole local hump of the observed line between
            // the label and the sky. The normal loop anchors the box a fixed gap off the trough and
            // draws it straight across that hump — the Samsung "60.9° on the pink line" report. Use
            // the same forced placer the observed high uses: it sits above the highest observed
            // point across the label's own x-span. If it cannot fit, fall through to the normal loop
            // rather than dropping the label, since below is still a legitimate slot for a low.
            if (candidate.role == TemperatureRole.ACTUAL_LOW && forceAbove && labelKey !in leftEdgeOrder) {
                val before = resultPlacements.size
                ActualExtremePlacers.place(
                    placeAbove = true,
                    widthPx = widthPx,
                    heightPx = heightPx,
                    density = density,
                    actualVisiblePoints = actualVisiblePoints,
                    candidate = candidate,
                    geometry = geometry,
                    labelAscent = labelAscent,
                    labelDescent = labelDescent,
                    drawnLabelMetas = drawnLabelMetas,
                    drawnIconBounds = drawnIconBounds,
                    reservedHardBounds = reservedHardBounds,
                    idx = idx,
                    temps = temps,
                    resultPlacements = resultPlacements,
                    forecastPoints = forecastPoints,
                    minTopPx = minTopPx,
                )
                if (resultPlacements.size > before) continue
            }

            // The left-edge START/actual pair sits flush against its own line start (color-matched,
            // ordered by value), so skip curve avoidance entirely for it.
            val isCurveAvoidanceExempt = labelKey in leftEdgeOrder

            // Forecast-series labels avoid only the FORECAST curve, never the actual curve: a
            // forecast extreme nested under a much taller/deeper actual curve must sit flush on its
            // own forecast peak/valley rather than being driven off-anchor with a long leader line.
            // START/END/ACTUAL_END keep full avoidance.
            //
            // ACTUAL_LOW's carve-out is DIRECTIONAL. Below its trough it ignores its own observed
            // line, because the sub-hourly points dip a few px under the labeled hourly minimum and
            // that graze used to shove the label off-anchor. Above, that reasoning inverts: the
            // whole diurnal hump of the observed line stands between the label and the sky, so an
            // ACTUAL_LOW flipped above (value-ordering via forcedAboveLows) must see it or it gets
            // stamped straight onto the pink line. The cascade-flip case keeps its own graze
            // exemption via CollisionTester's allowFlippedAboveCurveGraze.
            val avoidanceActualPointsFor = { placeAbove: Boolean ->
                val exempt = candidate.role in FORECAST_ONLY_AVOIDANCE_ROLES ||
                    (candidate.role == TemperatureRole.ACTUAL_LOW && !placeAbove)
                if (exempt) emptyList() else actualVisiblePoints
            }

            if (candidate.role in CollisionTester.CURVE_AVOIDANCE_ROLES && !isCurveAvoidanceExempt) {
                placed = CurveFitPlacer.tryExactFit(
                    widthPx = widthPx,
                    heightPx = heightPx,
                    density = density,
                    avoidanceActualPointsFor = avoidanceActualPointsFor,
                    forecastPoints = forecastPoints,
                    candidate = candidate,
                    geometry = geometry,
                    directions = directions,
                    gapDp = gapDp,
                    labelAscent = labelAscent,
                    labelDescent = labelDescent,
                    drawnLabelMetas = drawnLabelMetas,
                    drawnIconBounds = drawnIconBounds,
                    reservedHardBounds = reservedHardBounds,
                    idx = idx,
                    temps = temps,
                    resultPlacements = resultPlacements,
                    allActualVisiblePoints = actualVisiblePoints,
                    minTopPx = minTopPx,
                )
                if (placed) continue
            }

            val gapAbovePx = gapDp.aboveDp * density
            val gapBelowPx = gapDp.belowDp * density
            val allowedCurveDipPxFor = { placeAbove: Boolean ->
                CollisionTester.allowedDipPxFor(candidate.role, density, labelDescent - labelAscent, placeAbove)
            }

            var step0AboveActualHighBlocker: PlacedLabelMeta? = null
            outer@ for (step in 0..MAX_LEADER_DISPLACEMENT_STEPS) {
                for (placeAbove in directions) {
                    if (flipDecided && !placeAbove) continue

                    val currentGapPx = if (placeAbove) gapAbovePx else gapBelowPx
                    val displacement = step * labelHeight

                    val verticalPlacement = GraphLabelPlacementUtils.computeLabelVerticalPlacement(
                        pointY = geometry.sy,
                        placeAbove = placeAbove,
                        gapPx = currentGapPx + displacement,
                        textAscent = labelAscent,
                        textDescent = labelDescent
                    )

                    val baselineY = verticalPlacement.baselineY
                    val bounds = GraphRect(
                        geometry.clampedX - geometry.textWidth / 2f,
                        verticalPlacement.top,
                        geometry.clampedX + geometry.textWidth / 2f,
                        verticalPlacement.bottom
                    )

                    // A high placed above at its natural peak slot (step == 0) may run off the top
                    // of a compact graph while part stays visible, rather than flipping below its
                    // own peak. Displaced steps (step >= 1) never climb into the header band.
                    val mayRunOffTop = step == 0 && placeAbove && candidate.role in TemperatureLabelResolver.FORECAST_HIGH_ROLES
                    val minAllowedTop = if (step > 0 && placeAbove) maxOf(GraphLabelArea.TOP, minTopPx) else GraphLabelArea.TOP
                    val onScreen = (bounds.top >= minAllowedTop || (mayRunOffTop && bounds.bottom > 0f)) && bounds.bottom <= heightPx
                    if (!onScreen) continue

                    val obstacles = CollisionTester.obstacles(
                        role = candidate.role,
                        bounds = bounds,
                        isValley = geometry.isValley,
                        placeAbove = placeAbove,
                        drawnLabelMetas = drawnLabelMetas,
                        drawnIconBounds = drawnIconBounds,
                        reservedHardBounds = reservedHardBounds,
                        labelHeight = labelHeight,
                    )
                    val curveResult = CollisionTester.curve(
                        role = candidate.role,
                        bounds = bounds,
                        placeAbove = placeAbove,
                        avoidanceActualPoints = avoidanceActualPointsFor(placeAbove),
                        forecastPoints = forecastPoints,
                        allowedDipPx = allowedCurveDipPxFor(placeAbove),
                        isCurveAvoidanceExempt = isCurveAvoidanceExempt,
                        flipDecided = flipDecided,
                    )

                    val hasCollision = obstacles.anyBlocked || curveResult.curveBlocked
                    if (hasCollision && step == 0 && placeAbove &&
                        candidate.role in TemperatureLabelResolver.FORECAST_HIGH_ROLES &&
                        obstacles.overlapsLabel
                    ) {
                        step0AboveActualHighBlocker = drawnLabelMetas
                            .firstOrNull { it.role == TemperatureRole.ACTUAL_HIGH && it.bounds.intersects(bounds) }
                    }

                    if (hasCollision && shouldLogPlacement(candidate.role)) {
                        val curveDepth = if (curveResult.curveBlocked) curveResult.curveDipDepth else 0f
                        Log.d(TAG, "PlaceReject: role=${candidate.role} idx=$idx step=$step above=$placeAbove " +
                            "blocker=[label=${obstacles.overlapsLabel}/${String.format("%.1f", obstacles.labelOverlapPx)}(minorOK=${obstacles.allowMinorLabelOverlap}) " +
                            "icon=${obstacles.overlapsIcon}/${String.format("%.1f", obstacles.iconOverlapPx)}(minorOK=${obstacles.allowMinorIconOverlap}) " +
                            "hard=${obstacles.overlapsHard}/${String.format("%.1f", obstacles.hardOverlapPx)}(minorOK=${obstacles.allowMinorHardOverlap}) " +
                            "curve=${curveResult.curveBlocked} depth=${String.format("%.2f", curveDepth)}] bounds=(${String.format("%.1f", bounds.top)},${String.format("%.1f", bounds.bottom)})")
                    }

                    // A high blocked above only by a reserved hard bound (the fetch-dot label) is lifted
                    // by just enough to clear it, rather than a whole label height: a full step left a
                    // ~40 px leader to clear a 7 px overlap. The overlap is measured from the label's ink:
                    // temperature text has no descenders, so the font box's descent band is blank and may
                    // sit over the blocker. A lift smaller than that band needs no leader.
                    if (hasCollision && placeAbove && step == 0 &&
                        candidate.role in TemperatureLabelResolver.FORECAST_HIGH_ROLES &&
                        obstacles.overlapsHard && !obstacles.overlapsLabel && !obstacles.overlapsIcon &&
                        !curveResult.curveBlocked
                    ) {
                        val liftPx = (obstacles.hardOverlapPx - labelDescent).coerceAtLeast(0f) +
                            HARD_BOUND_CLEARANCE_DP * density
                        if (liftPx < labelHeight) {
                            val lifted = GraphLabelPlacementUtils.computeLabelVerticalPlacement(
                                pointY = geometry.sy,
                                placeAbove = true,
                                gapPx = currentGapPx + liftPx,
                                textAscent = labelAscent,
                                textDescent = labelDescent
                            )
                            val liftedBounds = GraphRect(bounds.left, lifted.top, bounds.right, lifted.bottom)
                            val liftedInk = GraphRect(bounds.left, lifted.top, bounds.right, lifted.baselineY)
                            val liftedLeader = liftPx >= labelDescent
                            val liftedOnScreen = (liftedBounds.top >= 0f || (mayRunOffTop && liftedBounds.bottom > 0f))
                            val liftedClear = liftedOnScreen &&
                                !CollisionTester.obstacles(
                                    role = candidate.role, bounds = liftedInk, isValley = geometry.isValley,
                                    placeAbove = true, drawnLabelMetas = drawnLabelMetas,
                                    drawnIconBounds = drawnIconBounds, reservedHardBounds = reservedHardBounds,
                                    labelHeight = labelHeight,
                                ).anyBlocked &&
                                !CollisionTester.curve(
                                    role = candidate.role, bounds = liftedInk, placeAbove = true,
                                    avoidanceActualPoints = avoidanceActualPointsFor(true),
                                    forecastPoints = forecastPoints, allowedDipPx = allowedCurveDipPxFor(true),
                                    isCurveAvoidanceExempt = isCurveAvoidanceExempt, flipDecided = flipDecided,
                                ).curveBlocked
                            if (liftedClear) {
                                Log.d(TAG, "PlaceAccept: role=${candidate.role} idx=$idx lifted=${String.format("%.1f", liftPx)} above=true leader=$liftedLeader (cleared hard bound by ink)")
                                resultPlacements.add(
                                    PlacedLabel(
                                        index = idx,
                                        role = candidate.role,
                                        text = geometry.label,
                                        x = geometry.clampedX,
                                        baselineY = lifted.baselineY,
                                        placedAbove = true,
                                        drawLeaderLine = liftedLeader,
                                        leaderFromY = geometry.sy,
                                        leaderToY = lifted.baselineY,
                                        isFuture = geometry.isFuture,
                                        rawTemperature = candidate.rawTemperature,
                                        displayTemperature = temps[idx],
                                        reason = "above+lift",
                                        displacementSteps = 1,
                                    )
                                )
                                drawnLabelMetas.add(PlacedLabelMeta(liftedBounds, isValleyBelow = false, role = candidate.role, temperature = temps[idx]))
                                placed = true
                                break@outer
                            }
                        }
                    }

                    if (hasCollision && !placeAbove && geometry.isValley && step == 0 && !flipDecided) {
                        val outcome = ValleyCascade.tryBelow(
                            widthPx = widthPx,
                            heightPx = heightPx,
                            candidate = candidate,
                            geometry = geometry,
                            verticalPlacement = verticalPlacement,
                            drawnLabelMetas = drawnLabelMetas,
                            drawnIconBounds = drawnIconBounds,
                            reservedHardBounds = reservedHardBounds,
                            labelHeight = labelHeight,
                        )
                        when (outcome) {
                            is ValleyCascade.Outcome.Below -> {
                                val cascadeResult = outcome.result
                                resultPlacements.add(
                                    PlacedLabel(
                                        index = idx,
                                        role = candidate.role,
                                        text = geometry.label,
                                        x = cascadeResult.x,
                                        baselineY = cascadeResult.baselineY,
                                        placedAbove = false,
                                        drawLeaderLine = false,
                                        leaderFromY = geometry.sy,
                                        leaderToY = geometry.sy,
                                        isFuture = geometry.isFuture,
                                        rawTemperature = candidate.rawTemperature,
                                        displayTemperature = temps[idx],
                                        reason = cascadeResult.reason,
                                        displacementSteps = 0,
                                    )
                                )
                                drawnLabelMetas.add(PlacedLabelMeta(cascadeResult.bounds, isValleyBelow = true, role = candidate.role, temperature = temps[idx]))
                                placed = true
                                break@outer
                            }
                            ValleyCascade.Outcome.FlipAbove -> {
                                flipDecided = true
                                continue
                            }
                            ValleyCascade.Outcome.None -> {
                                // Mirror ValleyCascade's flip-above-warmer rule when the valley's
                                // below slot collides with the fetch-dot hard bound (whose value
                                // label replaced the suppressed ACTUAL_LOW): pushing a warmer
                                // forecast LOW further below a colder fetch dot inverts temperature
                                // order (e.g. 63° below 61°), so commit to flipping above instead.
                                val blockedByHard = obstacles.overlapsHard && !obstacles.allowMinorHardOverlap
                                if (blockedByHard && lastObservedTemp != null && geometry.displayTemperature > lastObservedTemp) {
                                    flipDecided = true
                                    continue
                                }
                            }
                        }
                    }

                    if (geometry.isEssential && forceBounds == null) {
                        forceBaselineY = baselineY
                        forceBounds = bounds
                        forceX = geometry.clampedX
                        forceDrawBelow = !placeAbove
                        forceStep = step
                    }

                    if (!hasCollision) {
                        val drawLeader = step > 0
                        val lineEndY = if (!placeAbove) bounds.top else bounds.bottom
                        if (shouldLogPlacement(candidate.role)) {
                            Log.d(TAG, "PlaceAccept: role=${candidate.role} idx=$idx step=$step above=$placeAbove leader=$drawLeader hardOverlap=${String.format("%.1f", obstacles.hardOverlapPx)} allowMinorHardOverlap=${obstacles.allowMinorHardOverlap}")
                        }
                        if (drawLeader && candidate.role == TemperatureRole.LOCAL) {
                            val distToTrans = transitionX?.let { kotlin.math.abs(geometry.clampedX - it) } ?: -1f
                            val distToFetch = fetchDotX?.let { kotlin.math.abs(geometry.clampedX - it) } ?: -1f
                            Log.d(TAG, "ForecastMidpointLeader: idx=$idx step=$step temp=${temps[idx]} x=${"%.1f".format(geometry.clampedX)} distToTransition=${"%.1f".format(distToTrans)} distToFetch=${"%.1f".format(distToFetch)} above=$placeAbove (driven by prior curve/hard rejections at step 0)")
                        }
                        resultPlacements.add(
                            PlacedLabel(
                                index = idx,
                                role = candidate.role,
                                text = geometry.label,
                                x = geometry.clampedX,
                                baselineY = baselineY,
                                placedAbove = placeAbove,
                                drawLeaderLine = drawLeader,
                                leaderFromY = geometry.sy,
                                leaderToY = lineEndY,
                                isFuture = geometry.isFuture,
                                rawTemperature = candidate.rawTemperature,
                                displayTemperature = temps[idx],
                                reason = if (step > 0) "${if (!placeAbove) "below" else "above"}+$step" else (if (!placeAbove) "below" else "above"),
                                displacementSteps = step,
                            )
                        )
                        drawnLabelMetas.add(PlacedLabelMeta(bounds, isValleyBelow = !placeAbove && geometry.isValley, role = candidate.role, temperature = temps[idx]))
                        placed = true
                        break@outer
                    }
                }
                // Symmetric fallback for the reverse peak case: a forecast high blocked above by a
                // warmer ACTUAL_HIGH whose step-0 below slot was also blocked (e.g. sharp peak
                // shoulders) sits side by side with ACTUAL_HIGH instead of stepping up into the
                // header band or dropping far below with a leader line.
                val actualBlocker = step0AboveActualHighBlocker
                if (step == 0 && !placed && actualBlocker != null) {
                    val sideResult = ActualExtremePlacers.tryHighSideBySide(
                        role = candidate.role,
                        widthPx = widthPx,
                        heightPx = heightPx,
                        density = density,
                        sx = geometry.sx,
                        halfWidth = geometry.textWidth / 2f,
                        labelHeight = labelHeight,
                        labelAscent = labelAscent,
                        baseTop = actualBlocker.bounds.top,
                        blocker = actualBlocker.bounds,
                        minTopPx = minTopPx,
                        actualVisiblePoints = actualVisiblePoints,
                        forecastPoints = forecastPoints,
                        drawnLabelMetas = drawnLabelMetas,
                        drawnIconBounds = drawnIconBounds,
                        reservedHardBounds = reservedHardBounds,
                        checkActualCurve = false,
                        blockerMeta = actualBlocker,
                        resultPlacements = resultPlacements,
                    )
                    if (sideResult != null) {
                        ActualExtremePlacers.applyShiftedBlocker(sideResult.shiftedBlocker, drawnLabelMetas, resultPlacements)
                        Log.d(TAG, "PlaceAccept: role=${candidate.role} idx=$idx sideBySide=true centered=${sideResult.shiftedBlocker != null} dx=${String.format("%.1f", sideResult.x - geometry.clampedX)}")
                        resultPlacements.add(
                            PlacedLabel(
                                index = idx,
                                role = candidate.role,
                                text = geometry.label,
                                x = sideResult.x,
                                baselineY = sideResult.baselineY,
                                placedAbove = true,
                                drawLeaderLine = false,
                                leaderFromY = geometry.sy,
                                leaderToY = sideResult.bounds.bottom,
                                isFuture = geometry.isFuture,
                                rawTemperature = candidate.rawTemperature,
                                displayTemperature = temps[idx],
                                reason = "sideBySideAbove",
                                displacementSteps = 0,
                            )
                        )
                        drawnLabelMetas.add(PlacedLabelMeta(sideResult.bounds, isValleyBelow = false, role = candidate.role, temperature = temps[idx]))
                        placed = true
                        break@outer
                    }
                }
            }

            // FORCED is the essential-label floor: an essential label that could not be placed cleanly
            // is still emitted at its last computed slot rather than dropped. This is deliberately
            // stricter than the forced-direction placers (ActualExtremePlacers), which DROP a
            // near-coincident second ACTUAL_HIGH/LOW: those are redundant by construction, whereas an
            // essential label must never vanish.
            if (!placed && geometry.isEssential && forceBounds != null) {
                val drawLeader = forceStep > 0
                val lineEndY = if (forceDrawBelow) forceBounds.top else forceBounds.bottom
                resultPlacements.add(
                    PlacedLabel(
                        index = idx,
                        role = candidate.role,
                        text = geometry.label,
                        x = forceX,
                        baselineY = forceBaselineY,
                        placedAbove = !forceDrawBelow,
                        drawLeaderLine = drawLeader,
                        leaderFromY = geometry.sy,
                        leaderToY = lineEndY,
                        isFuture = geometry.isFuture,
                        rawTemperature = candidate.rawTemperature,
                        displayTemperature = temps[idx],
                        reason = "FORCED",
                        displacementSteps = forceStep,
                    )
                )
                drawnLabelMetas.add(PlacedLabelMeta(forceBounds, isValleyBelow = forceDrawBelow, role = candidate.role, temperature = temps[idx]))
            }
        }

        return resultPlacements
    }

}
