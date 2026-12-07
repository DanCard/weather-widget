package com.weatherwidget.shared.graph

/**
 * Shared placement planner and vertical-band geometry for hourly graph footers (time/date labels
 * plus optional weather icons) across Android widgets, Android fullscreen, and desktop.
 *
 * Compact canvases (`< [HourlyGraphDefaults.STACKED_FOOTER_MIN_HEIGHT_DP]`) keep a single inline
 * row (`<time><icon>`) to preserve vertical plot room. Tall canvases stack the weather icon
 * vertically centered above each time/date label, keeping every tick aligned (including the last
 * label on the right edge) and cutting per-slot horizontal width to `max(textWidth, iconSize)`.
 */
object HourlyFooterLayoutPlanner {
    data class LabelInput(
        val itemIndex: Int,
        val centerX: Float,
        val text: String,
        val showLabel: Boolean,
        val hasIcon: Boolean,
        val isDateLabel: Boolean,
    )

    data class LabelPlacement(
        val itemIndex: Int,
        val text: String,
        val textCenterX: Float,
        val baselineY: Float,
        val textBounds: GraphRect,
        val iconBounds: GraphRect?,
    ) {
        /**
         * Collision obstacle for graph value/overlay labels. When [stacked], covers the full
         * vertical slot from icon top through label bottom so labels cannot slip underneath a
         * stacked icon onto the time label below it.
         */
        fun obstacleBounds(stacked: Boolean): GraphRect? = when {
            stacked && iconBounds != null -> GraphRect(
                left = minOf(iconBounds.left, textBounds.left),
                top = minOf(iconBounds.top, textBounds.top),
                right = maxOf(iconBounds.right, textBounds.right),
                bottom = maxOf(iconBounds.bottom, textBounds.bottom),
            )
            else -> iconBounds
        }
    }

    data class Plan(
        val spacingPx: Float,
        val drawsIcons: Boolean,
        val usedFallback: Boolean,
        val placements: List<LabelPlacement>,
        val stacked: Boolean = false,
    )

    /**
     * Vertical layout coordinates for the footer band at the bottom of a graph canvas.
     * Shared by plot-bottom reservation and icon/text rendering so both agree to the subpixel.
     */
    data class VerticalBand(
        val bandHeightPx: Float,
        val footerTopPx: Float,
        val textTopPx: Float,
        val textBottomPx: Float,
        val baselineY: Float,
        val iconTopPx: Float,
        val iconBottomPx: Float,
    )

    /** Positioned single footer slot for renderers that draw each selected label directly (desktop). */
    data class SlotPlacement(
        val textLeftPx: Float,
        val textTopPx: Float,
        val textCenterX: Float,
        val baselineY: Float,
        val iconBounds: GraphRect?,
    )

    private data class LayoutConfig(
        val spacingPx: Float,
        val drawsIcons: Boolean,
    )

    private sealed interface Attempt {
        data class Fits(val placements: List<LabelPlacement>) : Attempt
        data object Overlaps : Attempt
        data object IconGroupTooWide : Attempt
    }

    /**
     * Screen-equivalent logical canvas height in dp.
     *
     * On Android widget bitmaps downscaled by [scale] (`bitmapScale.coerceAtMost(1f)`), dividing
     * by `density * scale` recovers the true rendered height in dp (e.g. a 465dp Fold 4 widget
     * downscaled to 398px still resolves to 465dp). On desktop, [scale] is `1f` because Compose
     * canvas height is already in display pixels (`heightPx / density`).
     */
    fun logicalHeightDp(heightPx: Float, density: Float, scale: Float = 1f): Float {
        val denom = density * scale.coerceAtLeast(0.01f)
        return if (denom > 0f) heightPx / denom else 0f
    }

    /** True when a graph canvas of [logicalHeightDp] dp should stack icon above time/date label. */
    fun shouldStack(logicalHeightDp: Float): Boolean =
        logicalHeightDp >= HourlyGraphDefaults.STACKED_FOOTER_MIN_HEIGHT_DP

    /** Total vertical band height reserved by the footer strip (excluding bottom inset/margin). */
    fun bandHeightPx(
        stacked: Boolean,
        drawsIcons: Boolean,
        textHeightPx: Float,
        iconSizePx: Float,
        stackedIconGapPx: Float,
        textBlankAboveInkPx: Float = 0f,
    ): Float = when {
        stacked && drawsIcons && iconSizePx > 0f -> {
            val trimmedBlank = textBlankAboveInkPx.coerceIn(0f, textHeightPx.coerceAtLeast(0f))
            iconSizePx + stackedIconGapPx + (textHeightPx - trimmedBlank).coerceAtLeast(0f)
        }
        drawsIcons && iconSizePx > 0f -> maxOf(textHeightPx, iconSizePx)
        else -> textHeightPx
    }

    /** Horizontal footprint of one footer slot (used by cadence budgets and overlap checks). */
    fun slotWidthPx(
        textWidthPx: Float,
        iconSizePx: Float,
        inlineGapPx: Float,
        stacked: Boolean,
        drawIcon: Boolean = true,
    ): Float = when {
        !drawIcon || iconSizePx <= 0f -> textWidthPx
        stacked -> maxOf(textWidthPx, iconSizePx)
        else -> textWidthPx + inlineGapPx + iconSizePx
    }

    /**
     * Resolves the vertical coordinates of the footer text and icon rows at the bottom of a canvas
     * of height [heightPx].
     *
     * For top-left text renderers (Compose `TextMeasurer`), pass `textAscent = -textHeightPx` and
     * `textDescent = 0f`; `textTopPx` and `iconTopPx` then give direct top-left y coordinates.
     */
    fun verticalBand(
        heightPx: Float,
        textAscent: Float,
        textDescent: Float,
        iconSizePx: Float,
        stackedIconGapPx: Float,
        footerBottomInsetPx: Float,
        stacked: Boolean,
        drawsIcons: Boolean,
        textBlankAboveInkPx: Float = 0f,
    ): VerticalBand {
        val textHeightPx = (textDescent - textAscent).coerceAtLeast(0f)
        val hasIcon = drawsIcons && iconSizePx > 0f
        val footerBottom = heightPx - footerBottomInsetPx

        if (stacked && hasIcon) {
            val trimmedBlank = textBlankAboveInkPx.coerceIn(0f, textHeightPx)
            val textBottom = footerBottom
            val baselineY = textBottom - textDescent
            val textTop = baselineY + textAscent
            val inkTop = textTop + trimmedBlank
            val iconBottom = inkTop - stackedIconGapPx
            val iconTop = iconBottom - iconSizePx
            val bandHeight = (footerBottom - iconTop).coerceAtLeast(0f)
            return VerticalBand(
                bandHeightPx = bandHeight,
                footerTopPx = iconTop,
                textTopPx = textTop,
                textBottomPx = textBottom,
                baselineY = baselineY,
                iconTopPx = iconTop,
                iconBottomPx = iconBottom,
            )
        }

        val bandHeight = if (hasIcon) maxOf(textHeightPx, iconSizePx) else textHeightPx
        val footerTop = footerBottom - bandHeight
        val bandCenterY = footerBottom - bandHeight / 2f
        val iconTop = bandCenterY - iconSizePx / 2f
        val iconBottom = bandCenterY + iconSizePx / 2f
        val baselineY = bandCenterY - (textAscent + textDescent) / 2f
        val textTop = baselineY + textAscent
        val textBottom = baselineY + textDescent
        return VerticalBand(
            bandHeightPx = bandHeight,
            footerTopPx = footerTop,
            textTopPx = textTop,
            textBottomPx = textBottom,
            baselineY = baselineY,
            iconTopPx = iconTop,
            iconBottomPx = iconBottom,
        )
    }

    /**
     * Positions a single footer slot (text + optional icon) horizontally and vertically within
     * `[edgeMarginPx, widthPx - edgeMarginPx]`, using [band] for vertical alignment.
     */
    fun placeSlot(
        centerX: Float,
        textWidthPx: Float,
        textHeightPx: Float,
        iconSizePx: Float,
        inlineGapPx: Float,
        widthPx: Float,
        edgeMarginPx: Float,
        band: VerticalBand,
        stacked: Boolean,
        drawIcon: Boolean,
    ): SlotPlacement {
        val showIcon = drawIcon && iconSizePx > 0f
        val textTop = (band.textTopPx + band.textBottomPx) / 2f - textHeightPx / 2f

        if (stacked && showIcon) {
            val halfWidth = maxOf(textWidthPx, iconSizePx) / 2f
            val minCenter = edgeMarginPx + halfWidth
            val maxCenter = (widthPx - edgeMarginPx - halfWidth).coerceAtLeast(minCenter)
            val clampedCenter = centerX.coerceIn(minCenter, maxCenter)
            val iconLeft = clampedCenter - iconSizePx / 2f
            return SlotPlacement(
                textLeftPx = clampedCenter - textWidthPx / 2f,
                textTopPx = textTop,
                textCenterX = clampedCenter,
                baselineY = band.baselineY,
                iconBounds = GraphRect(iconLeft, band.iconTopPx, iconLeft + iconSizePx, band.iconBottomPx),
            )
        }

        if (showIcon) {
            val totalWidth = textWidthPx + inlineGapPx + iconSizePx
            val maxStart = (widthPx - edgeMarginPx - totalWidth).coerceAtLeast(edgeMarginPx)
            val startX = (centerX - totalWidth / 2f).coerceIn(edgeMarginPx, maxStart)
            val iconLeft = startX + textWidthPx + inlineGapPx
            return SlotPlacement(
                textLeftPx = startX,
                textTopPx = textTop,
                textCenterX = startX + textWidthPx / 2f,
                baselineY = band.baselineY,
                iconBounds = GraphRect(iconLeft, band.iconTopPx, iconLeft + iconSizePx, band.iconBottomPx),
            )
        }

        val maxLeft = (widthPx - edgeMarginPx - textWidthPx).coerceAtLeast(edgeMarginPx)
        val left = (centerX - textWidthPx / 2f).coerceIn(edgeMarginPx, maxLeft)
        return SlotPlacement(
            textLeftPx = left,
            textTopPx = textTop,
            textCenterX = left + textWidthPx / 2f,
            baselineY = band.baselineY,
            iconBounds = null,
        )
    }

    fun plan(
        items: List<LabelInput>,
        widthPx: Int,
        heightPx: Int,
        minSpacingPx: Float,
        textAscent: Float,
        textDescent: Float,
        measureText: (String) -> Float,
        iconSizePx: Float,
        iconTextGapPx: Float,
        footerBottomInsetPx: Float,
        minLabelGapPx: Float,
        dateLabelGapPx: Float,
        iconsAvailable: Boolean,
        stacked: Boolean = false,
        stackedIconGapPx: Float = 0f,
        textBlankAboveInkPx: Float = 0f,
    ): Plan {
        if (widthPx <= 0 || heightPx <= 0 || items.isEmpty()) {
            return Plan(
                spacingPx = minSpacingPx,
                drawsIcons = false,
                usedFallback = false,
                placements = emptyList(),
                stacked = false,
            )
        }

        val configs = listOf(
            LayoutConfig(minSpacingPx, drawsIcons = true),
            LayoutConfig(minSpacingPx, drawsIcons = false),
            LayoutConfig(minSpacingPx * 1.4f, drawsIcons = true),
            LayoutConfig(minSpacingPx * 1.4f, drawsIcons = false),
            LayoutConfig(minSpacingPx * 1.8f, drawsIcons = true),
            LayoutConfig(minSpacingPx * 1.8f, drawsIcons = false),
            LayoutConfig(minSpacingPx * 2.2f, drawsIcons = false),
        )

        for (config in configs) {
            val effectiveConfig = config.copy(drawsIcons = config.drawsIcons && iconsAvailable)
            when (
                val attempt = attemptLayout(
                    items = items,
                    widthPx = widthPx,
                    heightPx = heightPx,
                    config = effectiveConfig,
                    textAscent = textAscent,
                    textDescent = textDescent,
                    measureText = measureText,
                    iconSizePx = iconSizePx,
                    iconTextGapPx = iconTextGapPx,
                    footerBottomInsetPx = footerBottomInsetPx,
                    minLabelGapPx = minLabelGapPx,
                    dateLabelGapPx = dateLabelGapPx,
                    dropOrdinaryOverlaps = false,
                    stacked = stacked,
                    stackedIconGapPx = stackedIconGapPx,
                    textBlankAboveInkPx = textBlankAboveInkPx,
                )
            ) {
                is Attempt.Fits ->
                    return Plan(
                        spacingPx = effectiveConfig.spacingPx,
                        drawsIcons = effectiveConfig.drawsIcons,
                        usedFallback = false,
                        placements = attempt.placements,
                        stacked = stacked && effectiveConfig.drawsIcons,
                    )

                Attempt.IconGroupTooWide,
                Attempt.Overlaps,
                -> Unit
            }
        }

        val safest = configs.last()
        val fallback = attemptLayout(
            items = items,
            widthPx = widthPx,
            heightPx = heightPx,
            config = safest,
            textAscent = textAscent,
            textDescent = textDescent,
            measureText = measureText,
            iconSizePx = iconSizePx,
            iconTextGapPx = iconTextGapPx,
            footerBottomInsetPx = footerBottomInsetPx,
            minLabelGapPx = minLabelGapPx,
            dateLabelGapPx = dateLabelGapPx,
            dropOrdinaryOverlaps = true,
            stacked = false,
            stackedIconGapPx = 0f,
            textBlankAboveInkPx = 0f,
        )
        return Plan(
            spacingPx = safest.spacingPx,
            drawsIcons = false,
            usedFallback = true,
            placements = (fallback as? Attempt.Fits)?.placements.orEmpty(),
            stacked = false,
        )
    }

    fun placeDateLabelCenter(
        centerX: Float,
        leftExtent: Float,
        rightExtent: Float,
        widthPx: Int,
        previousRightPx: Float,
        minGapPx: Float,
    ): Float? {
        if (widthPx <= 0 || leftExtent + rightExtent > widthPx) return null
        val clamped = centerX.coerceIn(leftExtent, widthPx - rightExtent)
        if (clamped - leftExtent < previousRightPx + minGapPx) return null
        return clamped
    }

    private fun attemptLayout(
        items: List<LabelInput>,
        widthPx: Int,
        heightPx: Int,
        config: LayoutConfig,
        textAscent: Float,
        textDescent: Float,
        measureText: (String) -> Float,
        iconSizePx: Float,
        iconTextGapPx: Float,
        footerBottomInsetPx: Float,
        minLabelGapPx: Float,
        dateLabelGapPx: Float,
        dropOrdinaryOverlaps: Boolean,
        stacked: Boolean,
        stackedIconGapPx: Float,
        textBlankAboveInkPx: Float,
    ): Attempt {
        val lastSelectedIndex = selectBySpacing(items, config.spacingPx).lastOrNull()?.itemIndex
        val band = verticalBand(
            heightPx = heightPx.toFloat(),
            textAscent = textAscent,
            textDescent = textDescent,
            iconSizePx = iconSizePx,
            stackedIconGapPx = stackedIconGapPx,
            footerBottomInsetPx = footerBottomInsetPx,
            stacked = stacked,
            drawsIcons = config.drawsIcons,
            textBlankAboveInkPx = textBlankAboveInkPx,
        )

        var previousRight = Float.NEGATIVE_INFINITY
        var previousDateRight = Float.NEGATIVE_INFINITY
        var previousPlacedCenterX = Float.NEGATIVE_INFINITY
        val placements = mutableListOf<LabelPlacement>()

        items.forEach { item ->
            if (
                !item.showLabel ||
                (
                    previousPlacedCenterX.isFinite() &&
                        item.centerX - previousPlacedCenterX < config.spacingPx
                )
            ) {
                return@forEach
            }
            val textWidth = measureText(item.text)
            val drawIcon =
                config.drawsIcons &&
                    iconSizePx > 0f &&
                    item.hasIcon &&
                    (stacked || item.itemIndex != lastSelectedIndex || item.isDateLabel)
            val leftExtent =
                if (stacked && drawIcon) {
                    maxOf(textWidth, iconSizePx) / 2f
                } else {
                    textWidth / 2f
                }
            val rightExtent =
                if (stacked && drawIcon) {
                    maxOf(textWidth, iconSizePx) / 2f
                } else {
                    textWidth / 2f + if (drawIcon) iconTextGapPx + iconSizePx else 0f
                }

            if (leftExtent + rightExtent > widthPx) {
                if (drawIcon) return Attempt.IconGroupTooWide
                return@forEach
            }

            val center =
                if (item.isDateLabel) {
                    placeDateLabelCenter(
                        centerX = item.centerX,
                        leftExtent = leftExtent,
                        rightExtent = rightExtent,
                        widthPx = widthPx,
                        previousRightPx = previousDateRight,
                        minGapPx = dateLabelGapPx,
                    ) ?: return@forEach
                } else {
                    item.centerX.coerceIn(leftExtent, widthPx - rightExtent)
                }

            val groupLeft = center - leftExtent
            val groupRight = center + rightExtent
            if (previousRight.isFinite() && groupLeft < previousRight + minLabelGapPx) {
                if (dropOrdinaryOverlaps) return@forEach
                return Attempt.Overlaps
            }

            val iconBounds =
                when {
                    !drawIcon -> null
                    stacked -> {
                        val iconLeft = center - iconSizePx / 2f
                        GraphRect(iconLeft, band.iconTopPx, iconLeft + iconSizePx, band.iconBottomPx)
                    }
                    else -> {
                        val iconLeft = center + textWidth / 2f + iconTextGapPx
                        GraphRect(iconLeft, band.iconTopPx, iconLeft + iconSizePx, band.iconBottomPx)
                    }
                }
            placements += LabelPlacement(
                itemIndex = item.itemIndex,
                text = item.text,
                textCenterX = center,
                baselineY = band.baselineY,
                textBounds = GraphRect(
                    center - textWidth / 2f,
                    band.baselineY + textAscent,
                    center + textWidth / 2f,
                    band.baselineY + textDescent,
                ),
                iconBounds = iconBounds,
            )
            previousRight = groupRight
            previousPlacedCenterX = item.centerX
            if (item.isDateLabel) previousDateRight = groupRight
        }
        return Attempt.Fits(placements)
    }

    private fun selectBySpacing(
        items: List<LabelInput>,
        spacingPx: Float,
    ): List<LabelInput> {
        var previousCenterX = Float.NEGATIVE_INFINITY
        return items.filter { item ->
            val selected =
                item.showLabel &&
                    (!previousCenterX.isFinite() || item.centerX - previousCenterX >= spacingPx)
            if (selected) previousCenterX = item.centerX
            selected
        }
    }
}
