package com.weatherwidget.shared.graph

import com.weatherwidget.shared.util.Log

/**
 * The forced-direction placers for the observed (actual) extremes. ACTUAL_HIGH is always placed
 * ABOVE its spike; ACTUAL_LOW tight BELOW its trough. Both force a direction instead of searching,
 * so they must yield to what is already drawn or they simply overprint it — they step up/down over
 * each substantial blocker via CollisionTester's shared rule, and drop the label if clearing it
 * would push it out of the plot.
 *
 * A blocker that only clips the label's side — two neighbouring labels a sliver too close in x —
 * is cleared by sliding the label over instead: stepping a whole label height off its trough for a
 * sub-pixel touch put the desktop's 48.3° actual low in the hour-label row, ~90 px from its line.
 *
 * Dropping is the right end state here: a second extreme this close to a placed one comes from
 * near-equal turning points on the same plateau, where it says nothing the survivor does not.
 *
 * [place] is the unified form of the former placeActualHighAboveCurve / placeActualLowBelowCurve
 * pair; the only direction-specific differences are the gap constant, the curve-extreme scan, and
 * the stack/leader direction.
 */
internal object ActualExtremePlacers {
    private const val TAG = "ActualExtremePlacers"

    private const val ACTUAL_EXTREME_STACK_GAP_DP = 1.5f
    private const val ACTUAL_EXTREME_STACK_MAX_STEPS = 4

    // Largest horizontal overlap (fraction of the label's width) cleared by a side slide; past
    // this the label would leave its extreme, so it steps vertically as before.
    internal const val SIDE_SLIDE_MAX_WIDTH_FRACTION = 0.25f

    // Horizontal separation (dp) between two high labels placed side by side (e.g. "61°  60.9°").
    // Digit glyphs have almost no horizontal side-bearing padding, so 5dp (~one space width) keeps
    // the pair clearly distinct.
    internal const val HIGH_SIDE_BY_SIDE_GAP_DP = 5f
    private const val SIDE_ORDER_TIE_EPSILON_DP = 2f

    internal data class ShiftedBlocker(
        val metaIndex: Int,
        val resultIndex: Int,
        val x: Float,
        val baselineY: Float,
        val bounds: GraphRect,
    )

    internal data class SideBySidePlacement(
        val x: Float,
        val baselineY: Float,
        val bounds: GraphRect,
        val shiftedBlocker: ShiftedBlocker? = null,
    )

    /**
     * Applies [SideBySidePlacement.shiftedBlocker] to [drawnLabelMetas] and [resultPlacements] when
     * the side-by-side pair was jointly centered around the peak(s).
     */
    internal fun applyShiftedBlocker(
        shifted: ShiftedBlocker?,
        drawnLabelMetas: MutableList<PlacedLabelMeta>,
        resultPlacements: MutableList<PlacedLabel>,
    ) {
        if (shifted == null) return
        val oldMeta = drawnLabelMetas[shifted.metaIndex]
        drawnLabelMetas[shifted.metaIndex] = oldMeta.copy(bounds = shifted.bounds)
        val oldResult = resultPlacements[shifted.resultIndex]
        resultPlacements[shifted.resultIndex] = oldResult.copy(
            x = shifted.x,
            baselineY = shifted.baselineY,
            drawLeaderLine = false,
            leaderToY = shifted.bounds.bottom,
        )
    }

    /**
     * Tries placing a high label side by side with [blocker] (right or left) at the same vertical
     * band, avoiding screen edges, obstacles, and plotted curves. When [blockerMeta] matches a
     * leader-less placed high label in [resultPlacements], first attempts to shift BOTH labels
     * symmetrically so the `5 dp` gap between them is centered on the peak midpoint
     * `(blockerCenterX + sx) / 2` (clamped within `[0, widthPx]`), falling back to keeping
     * [blocker] fixed if shifting it hits an obstacle or curve. Shared by [place] (for
     * `ACTUAL_HIGH` colliding with a forecast high or top ceiling) and `TemperatureLabelEngine`
     * (for a forecast high whose below-peak slot is blocked under a warmer `ACTUAL_HIGH`).
     */
    internal fun tryHighSideBySide(
        role: TemperatureRole,
        widthPx: Int,
        heightPx: Int,
        density: Float,
        sx: Float,
        halfWidth: Float,
        labelHeight: Float,
        labelAscent: Float,
        baseTop: Float,
        blocker: GraphRect,
        minTopPx: Float,
        actualVisiblePoints: List<Pair<Float, Float>>,
        forecastPoints: List<Pair<Float, Float>>,
        drawnLabelMetas: List<PlacedLabelMeta>,
        drawnIconBounds: List<GraphRect>,
        reservedHardBounds: List<GraphRect>,
        verticalFor: ((left: Float, right: Float) -> GraphLabelPlacementUtils.LabelVerticalPlacement)? = null,
        checkActualCurve: Boolean = true,
        blockerMeta: PlacedLabelMeta? = null,
        resultPlacements: List<PlacedLabel> = emptyList(),
    ): SideBySidePlacement? {
        val sideGapPx = HIGH_SIDE_BY_SIDE_GAP_DP * density
        val blockerCenterX = (blocker.left + blocker.right) / 2f
        val tieEpsilon = SIDE_ORDER_TIE_EPSILON_DP * density
        // Preserve chronological left-to-right order when the peaks are offset in x; on coincident
        // peaks expand inward away from the nearest canvas edge (and its edge day label).
        val preferRight = if (kotlin.math.abs(sx - blockerCenterX) > tieEpsilon) {
            sx >= blockerCenterX
        } else {
            blockerCenterX < widthPx / 2f
        }

        val effectiveMinTop = maxOf(GraphLabelArea.TOP, minTopPx)
        // On compact 2-row widgets where MAX_HEADROOM_FRACTION placed blocker slightly above
        // headerBandBottomPx, allow its side-by-side partner to match blocker.top without climbing
        // any higher into the header.
        val sideMinTop = maxOf(GraphLabelArea.TOP, minOf(effectiveMinTop, blocker.top))
        val actualPtsForCheck = if (checkActualCurve) actualVisiblePoints else emptyList()

        // 1. Try jointly centering the pair so the peak midpoint points straight into the gap
        // between the two labels (rather than leaving one centered on the peak and the other off
        // to the side).
        val blockerMetaIdx = if (blockerMeta != null) drawnLabelMetas.indexOfFirst { it === blockerMeta } else -1
        val blockerResultIdx = if (blockerMeta != null && blockerMetaIdx >= 0) {
            resultPlacements.indexOfLast {
                it.role == blockerMeta.role &&
                    kotlin.math.abs(it.x - blockerCenterX) <= 1f &&
                    kotlin.math.abs(it.displayTemperature - blockerMeta.temperature) <= 0.01f
            }
        } else {
            -1
        }
        val candWidth = halfWidth * 2f
        val blockerWidth = blocker.right - blocker.left
        val totalWidth = blockerWidth + sideGapPx + candWidth
        if (blockerMeta != null && blockerMetaIdx >= 0 && blockerResultIdx >= 0 &&
            !resultPlacements[blockerResultIdx].drawLeaderLine &&
            totalWidth <= widthPx
        ) {
            val pairCenterX = (blockerCenterX + sx) / 2f
            val otherLabelMetas = drawnLabelMetas.filterIndexed { i, _ -> i != blockerMetaIdx }
            val blockerActualPtsForCheck =
                if (blockerMeta.role in TemperatureLabelResolver.FORECAST_HIGH_ROLES) emptyList() else actualVisiblePoints
            val orders = if (preferRight) listOf(true, false) else listOf(false, true)
            for (candOnRight in orders) {
                val leftWidth = if (candOnRight) blockerWidth else candWidth
                val pairLeft = (pairCenterX - sideGapPx / 2f - leftWidth)
                    .coerceIn(0f, (widthPx - totalWidth).coerceAtLeast(0f))
                val newBlockerLeft = if (candOnRight) pairLeft else pairLeft + candWidth + sideGapPx
                val newBlockerRight = newBlockerLeft + blockerWidth
                val newCandLeft = if (candOnRight) newBlockerRight + sideGapPx else pairLeft
                val newCandRight = newCandLeft + candWidth

                val curveTop = verticalFor?.invoke(newCandLeft, newCandRight)?.top
                val pairTop = if (curveTop != null) minOf(baseTop, curveTop) else baseTop
                val pairBottom = pairTop + labelHeight
                if (pairTop < sideMinTop || pairBottom > heightPx) continue

                val newCandBounds = GraphRect(newCandLeft, pairTop, newCandRight, pairBottom)
                val newBlockerBounds = GraphRect(newBlockerLeft, pairTop, newBlockerRight, pairBottom)
                if (blocked(role, newCandBounds, placeAbove = true, otherLabelMetas, drawnIconBounds, reservedHardBounds, labelHeight)) {
                    continue
                }
                if (blocked(blockerMeta.role, newBlockerBounds, placeAbove = true, otherLabelMetas, drawnIconBounds, reservedHardBounds, labelHeight)) {
                    continue
                }
                if (!combinedCurveIntrusion(actualPtsForCheck, forecastPoints, newCandBounds).isEmpty) {
                    continue
                }
                if (!combinedCurveIntrusion(blockerActualPtsForCheck, forecastPoints, newBlockerBounds).isEmpty) {
                    continue
                }
                val baselineY = pairTop - labelAscent
                return SideBySidePlacement(
                    x = (newCandLeft + newCandRight) / 2f,
                    baselineY = baselineY,
                    bounds = newCandBounds,
                    shiftedBlocker = ShiftedBlocker(
                        metaIndex = blockerMetaIdx,
                        resultIndex = blockerResultIdx,
                        x = (newBlockerLeft + newBlockerRight) / 2f,
                        baselineY = baselineY,
                        bounds = newBlockerBounds,
                    ),
                )
            }
        }

        // 2. Fallback: keep blocker fixed and slide the candidate cleanly beside it.
        val rightX = blocker.right + sideGapPx + halfWidth
        val leftX = blocker.left - sideGapPx - halfWidth
        val candidateXs = if (preferRight) listOf(rightX, leftX) else listOf(leftX, rightX)

        for (candX in candidateXs) {
            val candLeft = candX - halfWidth
            val candRight = candX + halfWidth
            if (candLeft < 0f || candRight > widthPx) continue

            val curveTop = verticalFor?.invoke(candLeft, candRight)?.top
            val candTop = if (curveTop != null) minOf(baseTop, curveTop) else baseTop
            val candBottom = candTop + labelHeight
            if (candTop < sideMinTop || candBottom > heightPx) continue

            val candBounds = GraphRect(candLeft, candTop, candRight, candBottom)
            if (blocked(role, candBounds, placeAbove = true, drawnLabelMetas, drawnIconBounds, reservedHardBounds, labelHeight)) {
                continue
            }
            if (!combinedCurveIntrusion(actualPtsForCheck, forecastPoints, candBounds).isEmpty) {
                continue
            }
            return SideBySidePlacement(
                x = candX,
                baselineY = candTop - labelAscent,
                bounds = candBounds,
            )
        }
        return null
    }

    fun place(
        placeAbove: Boolean,
        widthPx: Int,
        heightPx: Int,
        density: Float,
        actualVisiblePoints: List<Pair<Float, Float>>,
        candidate: TempLabelCandidate,
        geometry: ResolvedLabelGeometry,
        labelAscent: Float,
        labelDescent: Float,
        drawnLabelMetas: MutableList<PlacedLabelMeta>,
        drawnIconBounds: List<GraphRect>,
        reservedHardBounds: List<GraphRect>,
        idx: Int,
        temps: List<Float>,
        resultPlacements: MutableList<PlacedLabel>,
        forecastPoints: List<Pair<Float, Float>> = emptyList(),
        minTopPx: Float = GraphLabelArea.TOP,
    ) {
        val halfWidth = geometry.textWidth / 2f
        var x = geometry.clampedX

        // Gap off the visible actual LINE's extreme across [l, r] (falls back to the hourly anchor):
        // above → highest (smallest y), below → lowest (largest y). This clears the jagged
        // high-resolution observed line rather than the hourly anchor. Measured by interpolating the
        // segments crossing the span, not by testing which vertices land inside it: on a sparsely
        // sampled line the neighbouring vertices sit outside a narrow label, which would leave the
        // label hugging its anchor while the line runs straight through it.
        // The observed high rides right on its spike and the low hugs its trough, so use the tighter
        // actual-specific gaps rather than the shared above/below gaps.
        val gapPx = (if (placeAbove) GraphLabelPlacementUtils.TEMP_ACTUAL_HIGH_ABOVE_GAP_DP else GraphLabelPlacementUtils.TEMP_ACTUAL_LOW_BELOW_GAP_DP) * density
        fun verticalFor(l: Float, r: Float): GraphLabelPlacementUtils.LabelVerticalPlacement {
            var curveExtremeY = geometry.sy
            val extent = curveYExtentInXSpan(actualVisiblePoints, l, r)
            if (!extent.isEmpty) {
                if (placeAbove) {
                    if (extent.minY < curveExtremeY) curveExtremeY = extent.minY
                } else {
                    if (extent.maxY > curveExtremeY) curveExtremeY = extent.maxY
                }
            }
            return GraphLabelPlacementUtils.computeLabelVerticalPlacement(
                pointY = curveExtremeY,
                placeAbove = placeAbove,
                gapPx = gapPx,
                textAscent = labelAscent,
                textDescent = labelDescent,
            )
        }

        val placement = verticalFor(x - halfWidth, x + halfWidth)
        var top = placement.top
        var bottom = placement.bottom
        var baselineY = placement.baselineY
        if (placeAbove && top < GraphLabelArea.TOP) {
            val shift = GraphLabelArea.TOP - top
            top += shift
            bottom += shift
            baselineY += shift
        } else if (!placeAbove && bottom > heightPx) {
            val shift = heightPx - bottom
            top += shift
            bottom += shift
            baselineY += shift
        }

        val labelHeight = labelDescent - labelAscent
        var bounds = GraphRect(x - halfWidth, top, x + halfWidth, bottom)
        val stackGapPx = ACTUAL_EXTREME_STACK_GAP_DP * density
        val effectiveMinTop = maxOf(GraphLabelArea.TOP, minTopPx)
        var steps = 0
        var verticalSteps = 0
        var placedSideBySide = false
        while (steps++ < ACTUAL_EXTREME_STACK_MAX_STEPS) {
            if (!blocked(candidate.role, bounds, placeAbove, drawnLabelMetas, drawnIconBounds, reservedHardBounds, labelHeight)) break
            val blockerMeta = drawnLabelMetas.firstOrNull { it.bounds.intersects(bounds) }
            val blocker = blockerMeta?.bounds
                ?: drawnIconBounds.firstOrNull { it.intersects(bounds) }
                ?: reservedHardBounds.firstOrNull { it.intersects(bounds) }
                ?: break

            val isForecastHighBlocker = placeAbove && blockerMeta?.role in TemperatureLabelResolver.FORECAST_HIGH_ROLES
            val overlapX = minOf(bounds.right, blocker.right) - maxOf(bounds.left, blocker.left)
            if (!isForecastHighBlocker && overlapX <= geometry.textWidth * SIDE_SLIDE_MAX_WIDTH_FRACTION) {
                val awayFromBlocker = if (bounds.left + bounds.right >= blocker.left + blocker.right) 1f else -1f
                val slidX = x + awayFromBlocker * (overlapX + stackGapPx)
                // Re-measure the line under the slid span: it may dip deeper there. Only the
                // un-stepped slot is re-measured; a stepped box already clears the line.
                val slidV = if (steps == 1) verticalFor(slidX - halfWidth, slidX + halfWidth) else null
                val slidTop = when {
                    slidV == null -> top
                    placeAbove -> minOf(top, slidV.top)
                    else -> maxOf(top, slidV.top)
                }
                val slid = GraphRect(slidX - halfWidth, slidTop, slidX + halfWidth, slidTop + (bottom - top))
                val slideMinTop = if (verticalSteps > 0) effectiveMinTop else GraphLabelArea.TOP
                val onScreen = slid.left >= 0f && slid.right <= widthPx && slid.top >= slideMinTop && slid.bottom <= heightPx
                if (onScreen && !blocked(candidate.role, slid, placeAbove, drawnLabelMetas, drawnIconBounds, reservedHardBounds, labelHeight)) {
                    Log.d(
                        TAG,
                        "SideSlide: role=${candidate.role} idx=$idx dx=${String.format("%.1f", slidX - x)} " +
                            "overlapX=${String.format("%.1f", overlapX)} dy=${String.format("%.1f", slid.top - top)}",
                    )
                    baselineY += slid.top - top
                    top = slid.top
                    bottom = slid.bottom
                    x = slidX
                    bounds = slid
                    break
                }
            }

            val shift = if (placeAbove) bounds.bottom - blocker.top + stackGapPx else blocker.bottom - bounds.top + stackGapPx
            // Place a blocked above-peak extreme side by side with its blocking forecast high
            // (or whenever stacking upward would enter the header band / top edge), avoiding both
            // header overlap and an inverted cooler-over-warmer stack with a leader through the
            // forecast label.
            if (placeAbove && steps == 1 && (isForecastHighBlocker || (top - shift) < effectiveMinTop)) {
                val sideClearGapPx = GraphLabelPlacementUtils.TEMP_PREFERRED_ABOVE_GAP_DP * density
                val sideResult = tryHighSideBySide(
                    role = candidate.role,
                    widthPx = widthPx,
                    heightPx = heightPx,
                    density = density,
                    sx = geometry.sx,
                    halfWidth = halfWidth,
                    labelHeight = labelHeight,
                    labelAscent = labelAscent,
                    baseTop = if (isForecastHighBlocker) blocker.top else top,
                    blocker = blocker,
                    minTopPx = effectiveMinTop,
                    actualVisiblePoints = actualVisiblePoints,
                    forecastPoints = forecastPoints,
                    drawnLabelMetas = drawnLabelMetas,
                    drawnIconBounds = drawnIconBounds,
                    reservedHardBounds = reservedHardBounds,
                    verticalFor = { l, r ->
                        val extent = curveYExtentInXSpan(actualVisiblePoints, l, r)
                        val curveY = if (!extent.isEmpty) minOf(geometry.sy, extent.minY) else geometry.sy
                        GraphLabelPlacementUtils.computeLabelVerticalPlacement(
                            pointY = curveY,
                            placeAbove = true,
                            gapPx = sideClearGapPx,
                            textAscent = labelAscent,
                            textDescent = labelDescent,
                        )
                    },
                    blockerMeta = blockerMeta,
                    resultPlacements = resultPlacements,
                )
                if (sideResult != null) {
                    applyShiftedBlocker(sideResult.shiftedBlocker, drawnLabelMetas, resultPlacements)
                    Log.d(
                        TAG,
                        "SideBySide: role=${candidate.role} idx=$idx dx=${String.format("%.1f", sideResult.x - x)} " +
                            "dy=${String.format("%.1f", sideResult.bounds.top - top)} blocker=${blockerMeta?.role} centered=${sideResult.shiftedBlocker != null}",
                    )
                    x = sideResult.x
                    baselineY = sideResult.baselineY
                    top = sideResult.bounds.top
                    bottom = sideResult.bounds.bottom
                    bounds = sideResult.bounds
                    placedSideBySide = true
                    break
                }
            }

            verticalSteps++
            if (placeAbove) {
                top -= shift
                bottom -= shift
                baselineY -= shift
            } else {
                top += shift
                bottom += shift
                baselineY += shift
            }
            bounds = GraphRect(x - halfWidth, top, x + halfWidth, bottom)
        }

        val topLimit = if (verticalSteps > 0) effectiveMinTop else GraphLabelArea.TOP
        val offscreen = if (placeAbove) top < topLimit else bottom > heightPx
        if (offscreen || blocked(candidate.role, bounds, placeAbove, drawnLabelMetas, drawnIconBounds, reservedHardBounds, labelHeight)) {
            Log.d(
                TAG,
                "PlaceDrop: role=${candidate.role} idx=$idx reason=${if (placeAbove) "noRoomAboveActualCurve" else "noRoomBelowActualCurve"} " +
                    "edge=${if (placeAbove) top.toInt() else bottom.toInt()} topLimit=${topLimit.toInt()} heightPx=$heightPx steps=${steps - 1} " +
                    "overlap=${GraphLabelPlacementUtils.maxVerticalOverlap(bounds, drawnLabelMetas.map { it.bounds }).toInt()} " +
                    "labelHeight=${labelHeight.toInt()}",
            )
            return
        }

        // Only the vertically-anchored above placer may draw a leader line (the low hugs its
        // trough and a side-by-side high sits beside its partner with no vertical leader).
        val drawLeader = placeAbove && !placedSideBySide && geometry.sy - bottom > labelDescent

        resultPlacements.add(
            PlacedLabel(
                index = idx,
                role = candidate.role,
                text = geometry.label,
                x = x,
                baselineY = baselineY,
                placedAbove = placeAbove,
                drawLeaderLine = drawLeader,
                leaderFromY = geometry.sy,
                leaderToY = if (placeAbove) bottom else geometry.sy,
                isFuture = geometry.isFuture,
                rawTemperature = candidate.rawTemperature,
                displayTemperature = temps[idx],
                reason = when {
                    placedSideBySide -> "sideBySideAbove"
                    placeAbove -> "aboveActualCurve"
                    else -> "belowActualCurve"
                },
                displacementSteps = 0,
            )
        )
        drawnLabelMetas.add(PlacedLabelMeta(bounds, isValleyBelow = !placeAbove, role = candidate.role, temperature = temps[idx]))
    }

    /**
     * True when the placer must yield: the candidate box overlaps an already-drawn label, icon, or
     * hard bound beyond CollisionTester's standard minor-overlap budgets — the same rule the main
     * placement loop and the curve-avoidance pre-pass apply. (The forced placers never test the curve
     * itself: they are pinned to it by design.)
     */
    private fun blocked(
        role: TemperatureRole,
        bounds: GraphRect,
        placeAbove: Boolean,
        drawnLabelMetas: List<PlacedLabelMeta>,
        drawnIconBounds: List<GraphRect>,
        reservedHardBounds: List<GraphRect>,
        labelHeight: Float,
    ): Boolean = CollisionTester.obstacles(
        role = role,
        bounds = bounds,
        isValley = !placeAbove,
        placeAbove = placeAbove,
        drawnLabelMetas = drawnLabelMetas,
        drawnIconBounds = drawnIconBounds,
        reservedHardBounds = reservedHardBounds,
        labelHeight = labelHeight,
    ).anyBlocked
}
