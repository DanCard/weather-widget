package com.weatherwidget.widget

import android.content.Context
import android.graphics.*
import android.util.Log
import com.weatherwidget.widget.handlers.HeaderConstants
import com.weatherwidget.widget.DailyGraphLayoutInfo

internal object DailyForecastHeaderRenderer {
    private val HEADER_TEXT_COLOR = 0xAAFFFFFF.toInt()
    private const val TAG = "DailyHeaderRenderer"

    internal data class HeaderPaintSet(
        val tempPaint: Paint,
        val deltaPaint: Paint,
        val deltaLabelPaint: Paint,
        val precipPaint: Paint,
        val fogLiftPaint: Paint,
        val apiPaint: Paint,
        val datePaint: Paint,
        val dateMeasurePaint: Paint,
    )

    internal data class HeaderDateLayout(
        val bounds: RectF,
        val centerX: Float,
        val baseline: Float,
    )

    internal data class HeaderCursorLayout(
        val labelScale: Float,
        val upOffset: Float,
        val leftClusterRight: Float,
        val leftClusterWithLabelRight: Float,
        val apiLeft: Float,
        val contention: HeaderContention,
        val dateLayout: HeaderDateLayout?,
    )

    private data class HeaderPaintCache(val key: String, val set: HeaderPaintSet)
    @Volatile
    private var headerPaintCache: HeaderPaintCache? = null

    internal fun computeHeaderLayout(
        header: DailyForecastGraphRenderer.HeaderRenderData,
        widthPx: Int,
        layout: DailyGraphLayoutInfo,
        headerPaints: HeaderPaintSet,
    ): HeaderCursorLayout {
        val labelScale = layout.bitmapScale.coerceAtMost(1f) * header.headerScale
        val upOffset = -(2f * labelScale).dp(layout.density)
        val apiLeft = resolveApiLeftPx(header, widthPx, labelScale, layout.density, headerPaints.dateMeasurePaint)
        val leftClusterWithoutLabel = resolveLeftClusterRight(header, headerPaints, labelScale, layout.density, includeDeltaLabel = false)
        val leftClusterWithLabel = resolveLeftClusterRight(header, headerPaints, labelScale, layout.density, includeDeltaLabel = true)
        val contention = resolveHeaderVisibility(
            header = header,
            widthPx = widthPx,
            layout = layout,
            headerPaints = headerPaints,
            labelScale = labelScale,
            upOffset = upOffset,
            apiLeft = apiLeft,
            leftWithoutLabel = leftClusterWithoutLabel,
            leftWithLabel = leftClusterWithLabel,
        )
        val effectiveLeftCluster = if (contention.showDeltaLabel) leftClusterWithLabel else leftClusterWithoutLabel
        val effectiveDateRightBoundary = if (header.centerIconsWidthDp > 0f) {
            minOf(apiLeft, header.centerIconsLeftFraction * widthPx)
        } else {
            apiLeft
        }
        val dateLayout = if (contention.showDate) {
            resolveHeaderDateLayout(
                header = header,
                widthPx = widthPx,
                layout = layout,
                leftClusterRight = effectiveLeftCluster,
                dateRightBoundary = effectiveDateRightBoundary,
                headerPaints = headerPaints,
                labelScale = labelScale,
                upOffset = upOffset,
            )
        } else null

        return HeaderCursorLayout(
            labelScale = labelScale,
            upOffset = upOffset,
            leftClusterRight = effectiveLeftCluster,
            leftClusterWithLabelRight = leftClusterWithLabel,
            apiLeft = apiLeft,
            contention = contention,
            dateLayout = dateLayout,
        )
    }

    fun drawHeader(
        canvas: Canvas,
        context: Context,
        header: DailyForecastGraphRenderer.HeaderRenderData,
        widthPx: Int,
        layout: DailyGraphLayoutInfo,
    ) {
        val labelScale = layout.bitmapScale.coerceAtMost(1f) * header.headerScale
        val headerPaints = getHeaderPaintSet(header, labelScale, layout.density)
        val cursorLayout = computeHeaderLayout(header, widthPx, layout, headerPaints)

        val upOffset = cursorLayout.upOffset
        var cursorX = -(3f * labelScale).dp(layout.density)

        val apiLeft = cursorLayout.apiLeft
        val contention = cursorLayout.contention
        val deltaLabelText = header.deltaLabelText?.takeIf { it.isNotBlank() }
        val showDeltaLabel = deltaLabelText != null && contention.showDeltaLabel

        if (header.showIcon && header.iconRes != null && header.iconRes != 0) {
            val iconSizePx = (HeaderConstants.WEATHER_ICON_SIZE_DP * labelScale).dp(layout.density).toInt()
            try {
                val drawable = androidx.core.content.ContextCompat.getDrawable(context, header.iconRes)?.mutate()
                if (drawable != null) {
                    val iconTop = upOffset.toInt()
                    drawable.setBounds(
                        cursorX.toInt(), iconTop,
                        cursorX.toInt() + iconSizePx, iconTop + iconSizePx,
                    )
                    drawable.draw(canvas)
                }
            } catch (e: Exception) {
                Log.w(TAG, "drawHeader: failed to draw weather icon", e)
            }
            cursorX += ((HeaderConstants.WEATHER_ICON_SIZE_DP + HeaderConstants.WEATHER_ICON_END_MARGIN_DP) * labelScale).dp(layout.density)
        }

        val tempBaseline = -headerPaints.tempPaint.ascent() + upOffset
        val tempCenterY = tempBaseline + (headerPaints.tempPaint.ascent() + headerPaints.tempPaint.descent()) / 2f

        if (!header.currentTempText.isNullOrBlank()) {
            canvas.drawText(header.currentTempText, cursorX, tempBaseline, headerPaints.tempPaint)
            cursorX += headerPaints.tempPaint.measureText(header.currentTempText)
        }

        if (header.showDelta && !header.deltaText.isNullOrBlank()) {
            cursorX += (HeaderConstants.DELTA_MARGIN_START_DP * labelScale).dp(layout.density)
            // Align delta's visual center with the temperature's visual center
            val deltaBaseline = tempCenterY - (headerPaints.deltaPaint.ascent() + headerPaints.deltaPaint.descent()) / 2f
            canvas.drawText(header.deltaText, cursorX, deltaBaseline, headerPaints.deltaPaint)
            cursorX += headerPaints.deltaPaint.measureText(header.deltaText)

            if (showDeltaLabel) {
                cursorX += (HeaderConstants.DELTA_LABEL_MARGIN_START_DP * labelScale).dp(layout.density)
                val labelBaseline =
                    tempCenterY - (headerPaints.deltaLabelPaint.ascent() + headerPaints.deltaLabelPaint.descent()) / 2f
                canvas.drawText(deltaLabelText, cursorX, labelBaseline, headerPaints.deltaLabelPaint)
                cursorX += headerPaints.deltaLabelPaint.measureText(deltaLabelText)
            }
        }

        if (header.showPrecip && !header.precipText.isNullOrBlank()) {
            cursorX += (HeaderConstants.PRECIP_MARGIN_START_DP * labelScale).dp(layout.density)
            val precipBaseline = -headerPaints.precipPaint.ascent() + upOffset +
                (HeaderConstants.PRECIP_EXTRA_DROP_DP * labelScale).dp(layout.density)
            canvas.drawText(header.precipText, cursorX, precipBaseline, headerPaints.precipPaint)
            cursorX += headerPaints.precipPaint.measureText(header.precipText)
        }

        if (header.showFogLift && !header.fogLiftText.isNullOrBlank()) {
            cursorX += (HeaderConstants.FOG_LIFT_MARGIN_START_DP * labelScale).dp(layout.density)
            val fogBaseline = tempCenterY - (headerPaints.fogLiftPaint.ascent() + headerPaints.fogLiftPaint.descent()) / 2f
            canvas.drawText(header.fogLiftText, cursorX, fogBaseline, headerPaints.fogLiftPaint)
            cursorX += headerPaints.fogLiftPaint.measureText(header.fogLiftText)
        }

        if (header.settingsIconRes != 0) {
            val gearSizePx = (HeaderConstants.SETTINGS_ICON_SIZE_DP * labelScale).dp(layout.density).toInt()
            try {
                val drawable = androidx.core.content.ContextCompat.getDrawable(context, header.settingsIconRes)?.mutate()
                if (drawable != null) {
                    drawable.setTint(HEADER_TEXT_COLOR)
                    // Anchor gear at upOffset
                    val gearRight = widthPx - (2f * labelScale).dp(layout.density).toInt()
                    val gearTop = upOffset.toInt()
                    drawable.setBounds(
                        gearRight - gearSizePx, gearTop,
                        gearRight, gearTop + gearSizePx,
                    )
                    drawable.draw(canvas)
                }
            } catch (e: Exception) {
                Log.w(TAG, "drawHeader: failed to draw weather icon", e)
            }
        }

        if (!header.apiSourceText.isNullOrBlank()) {
            val apiMarginEndDp = HeaderConstants.API_SOURCE_MARGIN_END_DP + HeaderConstants.API_SINGLE_SOURCE_EXTRA_MARGIN_DP
            val apiX = widthPx - (apiMarginEndDp * labelScale).dp(layout.density) + (10f * labelScale).dp(layout.density)
            val apiY = -headerPaints.apiPaint.ascent() + upOffset
            canvas.drawText(header.apiSourceText, apiX, apiY, headerPaints.apiPaint)
        }

        if (contention.showDate) {
            cursorLayout.dateLayout?.let { dateLayout ->
                canvas.drawText(header.dateText!!, dateLayout.centerX, dateLayout.baseline, headerPaints.datePaint)
            }
        }
    }

    /** What [drawHeader] paints in the left cluster, by the same conditions and contention. */
    internal fun resolvePaintedCluster(
        header: DailyForecastGraphRenderer.HeaderRenderData,
        widthPx: Int,
        layout: DailyGraphLayoutInfo,
    ): DailyForecastGraphRenderer.PaintedHeaderCluster {
        val labelScale = layout.bitmapScale.coerceAtMost(1f) * header.headerScale
        val paints = getHeaderPaintSet(header, labelScale, layout.density)
        val contention = computeHeaderLayout(header, widthPx, layout, paints).contention
        val delta = header.showDelta && !header.deltaText.isNullOrBlank()
        return DailyForecastGraphRenderer.PaintedHeaderCluster(
            icon = header.showIcon && header.iconRes != null && header.iconRes != 0,
            temp = !header.currentTempText.isNullOrBlank(),
            delta = delta,
            deltaLabel = delta && !header.deltaLabelText.isNullOrBlank() && contention.showDeltaLabel,
            rain = header.showPrecip && !header.precipText.isNullOrBlank(),
        )
    }

    internal fun resolveHeaderDateBounds(
        header: DailyForecastGraphRenderer.HeaderRenderData,
        widthPx: Int,
        layout: DailyGraphLayoutInfo,
        extraPaddingPx: Float = 0f,
    ): RectF? {
        val labelScale = layout.bitmapScale.coerceAtMost(1f) * header.headerScale
        val headerPaints = getHeaderPaintSet(header, labelScale, layout.density)
        val cursorLayout = computeHeaderLayout(header, widthPx, layout, headerPaints)
        val bounds = cursorLayout.dateLayout?.bounds ?: return null
        val minVisibleBottom = (HeaderConstants.DATE_TEXT_SIZE_DP * labelScale).dp(layout.density)
        return RectF(
            bounds.left - extraPaddingPx,
            minOf(bounds.top - extraPaddingPx, 0f),
            bounds.right + extraPaddingPx,
            maxOf(bounds.bottom + extraPaddingPx, minVisibleBottom),
        )
    }

    private fun resolveHeaderDateLayout(
        header: DailyForecastGraphRenderer.HeaderRenderData,
        widthPx: Int,
        layout: DailyGraphLayoutInfo,
        leftClusterRight: Float,
        dateRightBoundary: Float,
        headerPaints: HeaderPaintSet,
        labelScale: Float,
        upOffset: Float,
    ): HeaderDateLayout? {
        val dateText = header.dateText?.takeIf { it.isNotBlank() } ?: return null
        val dateWidth = headerPaints.datePaint.measureText(dateText)
        val dateBaseline = -headerPaints.datePaint.ascent() + upOffset

        val drawX = resolveDateDrawX(
            dateLeftX = header.dateLeftFraction?.let { it * widthPx },
            dateWidth = dateWidth,
            leftClusterRight = leftClusterRight,
            dateRightBoundary = dateRightBoundary,
        ) ?: return null

        return HeaderDateLayout(
            bounds = RectF(
                drawX - dateWidth / 2f,
                dateBaseline + headerPaints.datePaint.ascent(),
                drawX + dateWidth / 2f,
                dateBaseline + headerPaints.datePaint.descent(),
            ),
            centerX = drawX,
            baseline = dateBaseline,
        )
    }

    /**
     * Where the header date is drawn (its centre), or `null` to drop it.
     *
     * The shared fit places it (`HeaderFit.dateLeft`: just after the line the buttons end on, so a
     * source switch that adds or removes the home button never moves it); this is only the painted
     * geometry's safety net — a date that would overlap the painted left cluster or the API label is
     * dropped, never moved. Pure, so it is tested without a font engine.
     */
    internal fun resolveDateDrawX(
        dateLeftX: Float?,
        dateWidth: Float,
        leftClusterRight: Float,
        dateRightBoundary: Float,
    ): Float? {
        if (dateLeftX == null) return null
        if (dateLeftX < leftClusterRight || dateLeftX + dateWidth > dateRightBoundary) return null
        return dateLeftX + dateWidth / 2f
    }

    private fun resolveLeftClusterRight(
        header: DailyForecastGraphRenderer.HeaderRenderData,
        paints: HeaderPaintSet,
        labelScale: Float,
        density: Float,
        includeDeltaLabel: Boolean = false,
    ): Float {
        var cursorX = -(3f * labelScale).dp(density)
        if (header.showIcon && header.iconRes != null && header.iconRes != 0) {
            cursorX += ((HeaderConstants.WEATHER_ICON_SIZE_DP + HeaderConstants.WEATHER_ICON_END_MARGIN_DP) * labelScale).dp(density)
        }
        if (!header.currentTempText.isNullOrBlank()) {
            cursorX += paints.tempPaint.measureText(header.currentTempText)
        }
        if (header.showDelta && !header.deltaText.isNullOrBlank()) {
            cursorX += (HeaderConstants.DELTA_MARGIN_START_DP * labelScale).dp(density)
            cursorX += paints.deltaPaint.measureText(header.deltaText)
            if (includeDeltaLabel && !header.deltaLabelText.isNullOrBlank()) {
                cursorX += (HeaderConstants.DELTA_LABEL_MARGIN_START_DP * labelScale).dp(density)
                cursorX += paints.deltaLabelPaint.measureText(header.deltaLabelText)
            }
        }
        if (header.showPrecip && !header.precipText.isNullOrBlank()) {
            cursorX += (HeaderConstants.PRECIP_MARGIN_START_DP * labelScale).dp(density)
            cursorX += paints.precipPaint.measureText(header.precipText)
        }
        if (header.showFogLift && !header.fogLiftText.isNullOrBlank()) {
            cursorX += (HeaderConstants.FOG_LIFT_MARGIN_START_DP * labelScale).dp(density)
            cursorX += paints.fogLiftPaint.measureText(header.fogLiftText)
        }
        return cursorX
    }

    private fun resolveApiLeftPx(
        header: DailyForecastGraphRenderer.HeaderRenderData,
        widthPx: Int,
        labelScale: Float,
        density: Float,
        measurePaint: Paint,
    ): Float {
        val apiMarginEndDp = HeaderConstants.API_SOURCE_MARGIN_END_DP + HeaderConstants.API_SINGLE_SOURCE_EXTRA_MARGIN_DP
        val apiMarginEndPx = (apiMarginEndDp * labelScale).dp(density)
        val apiShiftPx = (10f * labelScale).dp(density)
        val apiContainerWidth = (HeaderConstants.API_SOURCE_CONTAINER_PADDING_DP * labelScale).dp(density) +
            measurePaint.measureText(header.apiSourceText ?: "")
        return widthPx - apiMarginEndPx - apiContainerWidth + apiShiftPx
    }

    /** Which of the header date / "from yest" caption survive the row. */
    internal data class HeaderContention(
        val showDeltaLabel: Boolean,
        val showDate: Boolean,
    )

    /**
     * Measures the header and resolves the date-vs-caption contention for [drawHeader],
     * [resolveHeaderDateBounds] and [resolveHeaderInkBottom] alike, so all three agree on what is
     * actually painted.
     */
    private fun resolveHeaderVisibility(
        header: DailyForecastGraphRenderer.HeaderRenderData,
        widthPx: Int,
        layout: DailyGraphLayoutInfo,
        headerPaints: HeaderPaintSet,
        labelScale: Float,
        upOffset: Float,
        apiLeft: Float,
        leftWithoutLabel: Float = resolveLeftClusterRight(header, headerPaints, labelScale, layout.density, includeDeltaLabel = false),
        leftWithLabel: Float = resolveLeftClusterRight(header, headerPaints, labelScale, layout.density, includeDeltaLabel = true),
    ): HeaderContention {
        val hasDateText = !header.dateText.isNullOrBlank()
        val effectiveDateRightBoundary = if (header.centerIconsWidthDp > 0f) {
            minOf(apiLeft, header.centerIconsLeftFraction * widthPx)
        } else {
            apiLeft
        }
        fun dateFits(includeDeltaLabel: Boolean): Boolean =
            hasDateText &&
                resolveHeaderDateLayout(
                    header = header,
                    widthPx = widthPx,
                    layout = layout,
                    leftClusterRight = if (includeDeltaLabel) leftWithLabel else leftWithoutLabel,
                    dateRightBoundary = effectiveDateRightBoundary,
                    headerPaints = headerPaints,
                    labelScale = labelScale,
                    upOffset = upOffset,
                ) != null

        val hasLabel = header.showDelta &&
            !header.deltaText.isNullOrBlank() &&
            !header.deltaLabelText.isNullOrBlank()
        if (!hasLabel) {
            return HeaderContention(showDeltaLabel = false, showDate = dateFits(includeDeltaLabel = false))
        }

        val gapPx = (HeaderConstants.DATE_HORIZONTAL_GAP_DP * labelScale).dp(layout.density)
        return resolveHeaderContention(
            hasDateText = hasDateText,
            dateFitsWithLabel = dateFits(includeDeltaLabel = true),
            dateFitsWithoutLabel = dateFits(includeDeltaLabel = false),
            labelFitsAlone = leftWithLabel + gapPx <= apiLeft,
        )
    }

    /**
     * Pure decision for the header date / "from yest" caption contention, extracted for
     * framework-free tests. Assumes a caption candidate exists; callers short-circuit when it
     * does not.
     *
     * The two are not symmetric. The caption sits in the LEFT cluster, so its own fit is only
     * against the API label ([labelFitsAlone]); the date is centred, so dropping the caption
     * shortens the left cluster and can free the date's slot, while dropping the date frees centre
     * space the caption cannot use. The date ranks above the caption (`HeaderFit`; user,
     * 2026-10-22), so it is tried first, and the caption is tried alone before giving up on both.
     * The shared fit has already made the call; this is the painted geometry's safety net.
     */
    internal fun resolveHeaderContention(
        hasDateText: Boolean,
        dateFitsWithLabel: Boolean,
        dateFitsWithoutLabel: Boolean,
        labelFitsAlone: Boolean,
    ): HeaderContention {
        if (!hasDateText) return HeaderContention(showDeltaLabel = labelFitsAlone, showDate = false)
        if (dateFitsWithLabel) return HeaderContention(showDeltaLabel = true, showDate = true)

        val dateOnly = HeaderContention(showDeltaLabel = false, showDate = true)
        val labelOnly = HeaderContention(showDeltaLabel = true, showDate = false)
        val neither = HeaderContention(showDeltaLabel = false, showDate = false)

        return if (dateFitsWithoutLabel) dateOnly else if (labelFitsAlone) labelOnly else neither
    }

    /**
     * The lowest y the header's ink reaches **within `xLeft..xRight`**, in bitmap pixels — i.e. how
     * far down the header actually intrudes over one column, not over the widget as a whole.
     *
     * `DailyGraphLayoutResolver.TOP_PADDING_DP` reserves 50dp above `graphTop` for this header, but
     * the header fills well under half of it, and over any given column usually far less than that.
     * The large-Today overlay needs the remainder: it was fenced out by a guessed constant
     * (`TodayColumnOverlayRenderer.HEADER_BAND_RECLAIM_FRACTION`) which cost the Samsung fold's
     * overlay every row it had — all three drew across the forecast bars while ~17 px of empty band
     * sat above them.
     *
     * The x test is not a refinement, it is the point. Measured full-width on that same fold this
     * returns 30.6 — the 24dp weather icon in the far-left corner, x ≈ -6..27, against a Today
     * column at x 122..199 — which is 0.3 px worse than useless: still short of a row, having
     * reserved space for something nowhere near the column.
     *
     * Measured, not assumed: every branch mirrors [drawHeader]'s own geometry — same `labelScale`,
     * same `upOffset`, same paints, same cursor walk, same date placement. Text uses real ink bounds
     * and falls back to the font box when the platform reports none, so Robolectric — which has no
     * font engine — reads the header as DEEPER than it draws and pushes the overlay down rather than
     * silently over the header. Icons have no ink to measure and always use their full drawn box.
     *
     * Resolved from the pre-suppression header data on purpose: the date may still be dropped later,
     * and an item reported that is not drawn only pushes the overlay down.
     */
    internal fun resolveHeaderInkBottom(
        header: DailyForecastGraphRenderer.HeaderRenderData,
        widthPx: Int,
        layout: DailyGraphLayoutInfo,
        xLeft: Float,
        xRight: Float,
    ): Float {
        val labelScale = layout.bitmapScale.coerceAtMost(1f) * header.headerScale
        val paints = getHeaderPaintSet(header, labelScale, layout.density)
        val cursorLayout = computeHeaderLayout(header, widthPx, layout, paints)
        val upOffset = cursorLayout.upOffset
        val apiLeft = cursorLayout.apiLeft
        val contention = cursorLayout.contention
        var bottom = 0f

        // Strict inequality, matching Bounds.intersects: an item that merely touches the column edge
        // is not over it.
        fun consider(left: Float, right: Float, itemBottom: Float) {
            if (left < xRight && xLeft < right) bottom = maxOf(bottom, itemBottom)
        }
        fun considerText(text: String?, paint: Paint, left: Float, baseline: Float): Float {
            if (text.isNullOrBlank()) return 0f
            val width = paint.measureText(text)
            consider(left, left + width, baseline + inkBottomBelowBaseline(paint, text))
            return width
        }

        // --- left cluster: the same cursor walk drawHeader performs ---
        var cursorX = -(3f * labelScale).dp(layout.density)
        if (header.showIcon && header.iconRes != null && header.iconRes != 0) {
            val iconSize = (HeaderConstants.WEATHER_ICON_SIZE_DP * labelScale).dp(layout.density)
            consider(cursorX, cursorX + iconSize, upOffset + iconSize)
            cursorX += ((HeaderConstants.WEATHER_ICON_SIZE_DP + HeaderConstants.WEATHER_ICON_END_MARGIN_DP) * labelScale)
                .dp(layout.density)
        }

        val tempBaseline = -paints.tempPaint.ascent() + upOffset
        cursorX += considerText(header.currentTempText, paints.tempPaint, cursorX, tempBaseline)

        // Delta and its caption are centred on the temperature's visual centre, so they sit lower
        // than their own baseline math alone suggests.
        val tempCenterY = tempBaseline + (paints.tempPaint.ascent() + paints.tempPaint.descent()) / 2f
        if (header.showDelta && !header.deltaText.isNullOrBlank()) {
            cursorX += (HeaderConstants.DELTA_MARGIN_START_DP * labelScale).dp(layout.density)
            cursorX += considerText(
                header.deltaText,
                paints.deltaPaint,
                cursorX,
                tempCenterY - (paints.deltaPaint.ascent() + paints.deltaPaint.descent()) / 2f,
            )
            val deltaLabelText = header.deltaLabelText?.takeIf { it.isNotBlank() }
            if (deltaLabelText != null && contention.showDeltaLabel) {
                cursorX += (HeaderConstants.DELTA_LABEL_MARGIN_START_DP * labelScale).dp(layout.density)
                cursorX += considerText(
                    deltaLabelText,
                    paints.deltaLabelPaint,
                    cursorX,
                    tempCenterY - (paints.deltaLabelPaint.ascent() + paints.deltaLabelPaint.descent()) / 2f,
                )
            }
        }
        if (header.showPrecip && !header.precipText.isNullOrBlank()) {
            cursorX += (HeaderConstants.PRECIP_MARGIN_START_DP * labelScale).dp(layout.density)
            // Mirrors drawHeader's extra drop, so the overlay ceiling knows how low the % reaches.
            cursorX += considerText(
                header.precipText,
                paints.precipPaint,
                cursorX,
                -paints.precipPaint.ascent() + upOffset +
                    (HeaderConstants.PRECIP_EXTRA_DROP_DP * labelScale).dp(layout.density),
            )
        }
        if (header.showFogLift && !header.fogLiftText.isNullOrBlank()) {
            cursorX += (HeaderConstants.FOG_LIFT_MARGIN_START_DP * labelScale).dp(layout.density)
            cursorX += considerText(
                header.fogLiftText,
                paints.fogLiftPaint,
                cursorX,
                tempCenterY - (paints.fogLiftPaint.ascent() + paints.fogLiftPaint.descent()) / 2f,
            )
        }
        val leftClusterRight = cursorX

        // --- right cluster: gear anchored to the right edge, API label right-aligned ---
        if (header.settingsIconRes != 0) {
            val gearSize = (HeaderConstants.SETTINGS_ICON_SIZE_DP * labelScale).dp(layout.density)
            val gearRight = widthPx - (2f * labelScale).dp(layout.density)
            consider(gearRight - gearSize, gearRight, upOffset + gearSize)
        }
        if (!header.apiSourceText.isNullOrBlank()) {
            val apiMarginEndDp = HeaderConstants.API_SOURCE_MARGIN_END_DP + HeaderConstants.API_SINGLE_SOURCE_EXTRA_MARGIN_DP
            val apiX = widthPx - (apiMarginEndDp * labelScale).dp(layout.density) +
                (10f * labelScale).dp(layout.density)
            // Drawn with Align.RIGHT, so apiX is the text's right edge.
            val apiWidth = paints.apiPaint.measureText(header.apiSourceText)
            consider(
                apiX - apiWidth,
                apiX,
                -paints.apiPaint.ascent() + upOffset + inkBottomBelowBaseline(paints.apiPaint, header.apiSourceText),
            )
        }

        // --- centred RemoteViews icon pair overlaid on the header ---
        // Not painted here, but it is header ink over these columns as far as the large-Today
        // overlay is concerned: reserving nothing would let the overlay draw under the buttons.
        if (header.centerIconsWidthDp > 0f) {
            val iconBox = (HeaderConstants.CENTER_ICON_SIZE_DP * labelScale).dp(layout.density)
            val slotWidth = (header.centerIconsWidthDp * labelScale).dp(layout.density)
            val slotLeft = widthPx * header.centerIconsLeftFraction
            consider(slotLeft, slotLeft + slotWidth, upOffset + iconBox)
        }

        // --- centre date, placed exactly as drawHeader places it ---
        if (contention.showDate) {
            cursorLayout.dateLayout?.let { dateLayout ->
                consider(
                    dateLayout.bounds.left,
                    dateLayout.bounds.right,
                    dateLayout.baseline + inkBottomBelowBaseline(paints.datePaint, header.dateText.orEmpty()),
                )
            }
        }

        return bottom
    }

    /**
     * How far [text]'s ink drops below the baseline, falling back to the font's descent when the
     * platform reports no ink bounds. Digits and degree signs have no descenders at all, so the
     * fallback is the conservative direction.
     */
    private fun inkBottomBelowBaseline(paint: Paint, text: String): Float {
        val ink = Rect()
        paint.getTextBounds(text, 0, text.length, ink)
        return if (ink.isEmpty) paint.descent() else ink.bottom.toFloat()
    }

    private fun getHeaderPaintSet(
        header: DailyForecastGraphRenderer.HeaderRenderData,
        labelScale: Float,
        density: Float,
    ): HeaderPaintSet {
        // Density is in the key: every text size below is dp × density, and a Screen zoom change
        // keeps the process (and this cache) alive (2026-11-19, DailyHeaderPaintDensityRoboTest).
        val key = "$labelScale-$density-${header.deltaColor}-${header.precipColor}-${header.precipTextSizeDp}-${header.apiTextSizeDp}"
        val cache = headerPaintCache
        if (cache?.key == key) return cache.set

        val tempTextSizePx = (HeaderConstants.DAILY_CURRENT_TEMP_TEXT_SIZE_DP * labelScale).dp(density)
        val set = HeaderPaintSet(
            tempPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = HEADER_TEXT_COLOR
                textSize = tempTextSizePx
                textAlign = Paint.Align.LEFT
            },
            deltaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = header.deltaColor
                textSize = (HeaderConstants.DELTA_TEXT_SIZE_DP * labelScale).dp(density)
                textAlign = Paint.Align.LEFT
            },
            // Same hue as the delta, dimmed and smaller so the caption reads as secondary text.
            deltaLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = (header.deltaColor and 0x00FFFFFF) or 0xB3000000.toInt()
                textSize = (HeaderConstants.DELTA_LABEL_TEXT_SIZE_DP * labelScale).dp(density)
                textAlign = Paint.Align.LEFT
            },
            precipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = header.precipColor
                textSize = (header.precipTextSizeDp * labelScale).dp(density)
                textAlign = Paint.Align.LEFT
            },
            fogLiftPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = com.weatherwidget.shared.fog.ActiveFogLift.HEADER_COLOR_ARGB
                textSize = (HeaderConstants.FOG_LIFT_TEXT_SIZE_DP * labelScale).dp(density)
                textAlign = Paint.Align.LEFT
            },
            apiPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = HEADER_TEXT_COLOR
                textSize = (header.apiTextSizeDp * labelScale).dp(density)
                textAlign = Paint.Align.RIGHT
            },
            datePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = HEADER_TEXT_COLOR
                textSize = (HeaderConstants.DATE_TEXT_SIZE_DP * labelScale).dp(density)
                textAlign = Paint.Align.CENTER
            },
            dateMeasurePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = (header.apiTextSizeDp * labelScale).dp(density)
            },
        )
        headerPaintCache = HeaderPaintCache(key, set)
        return set
    }

}
