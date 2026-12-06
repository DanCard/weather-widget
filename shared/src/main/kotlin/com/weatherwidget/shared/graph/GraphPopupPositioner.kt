package com.weatherwidget.shared.graph

import kotlin.math.roundToInt

/**
 * Pure pixel-space popup positioner shared by Desktop hover cards and Android full-screen tap cards.
 *
 * Rules, in order:
 * 1. [fitWidth] caps popup width to the roomier side of [anchor] so it can sit beside the target.
 * 2. [calculate] places the popup to the right of [anchor] with [gapPx] clearance, flips left if
 *    the right side overflows, else clamps to the roomier edge, and clamps vertically inside the
 *    container with a slight upward offset ([DEFAULT_VERTICAL_LIFT_PX]).
 */
object GraphPopupPositioner {
    const val DEFAULT_GAP_PX = 12f
    const val DEFAULT_VERTICAL_LIFT_PX = 10

    data class RectPx(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = (right - left).coerceAtLeast(0)
        val height: Int get() = (bottom - top).coerceAtLeast(0)
    }

    data class SizePx(val width: Int, val height: Int)

    data class OffsetPx(val x: Int, val y: Int)

    fun fitWidth(
        anchor: RectPx,
        containerWidth: Int,
        preferred: Int,
        gapPx: Float = DEFAULT_GAP_PX,
    ): Int {
        val gap = gapPx.roundToInt()
        val roomRight = containerWidth - anchor.right - gap
        val roomLeft = anchor.left - gap
        return minOf(preferred, maxOf(roomRight, roomLeft)).coerceAtLeast(0)
    }

    fun calculate(
        anchor: RectPx,
        container: SizePx,
        popup: SizePx,
        gapPx: Float = DEFAULT_GAP_PX,
        verticalLiftPx: Int = DEFAULT_VERTICAL_LIFT_PX,
    ): OffsetPx {
        val gap = gapPx.roundToInt()
        val right = anchor.right + gap
        val left = anchor.left - gap - popup.width
        val x = when {
            right + popup.width <= container.width -> right
            left >= 0 -> left
            container.width - anchor.right >= anchor.left -> (container.width - popup.width).coerceAtLeast(0)
            else -> 0
        }
        val preferredY = anchor.top - verticalLiftPx
        val maxY = (container.height - popup.height).coerceAtLeast(0)
        val y = preferredY.coerceIn(0, maxY)
        return OffsetPx(x, y)
    }
}
