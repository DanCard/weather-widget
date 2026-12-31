package com.weatherwidget.shared.graph

/**
 * Pure sub-pixel drag-preview translation math for interactive hourly graph panning.
 *
 * When a user drags across whole-hour boundaries while an asynchronous graph bitmap is still
 * rendering for a newer [stateOffset] than the currently displayed [renderedOffset], the displayed
 * bitmap must continue translating smoothly by the pending step difference rather than snapping
 * back to `dragAccumPx` (`0`) and jumping forward when the new bitmap lands.
 */
object HourlyDragPreview {
    /** Result of applying a drag delta (`dragAccumPx`) against a step size (`pxPerStep`). */
    data class StepResult(
        val stepCount: Int,
        val remainingAccumPx: Float,
    )

    /**
     * Splits [dragAccumPx] into whole pan steps (positive = pan forward/right in time when dragging
     * left, matching `-dragAccumPx / pxPerStep`) and the sub-step remainder kept in [dragAccumPx].
     */
    fun stepDrag(dragAccumPx: Float, pxPerStep: Float): StepResult {
        if (!pxPerStep.isFinite() || pxPerStep <= 0f) return StepResult(0, dragAccumPx)
        val steps = (-dragAccumPx / pxPerStep).toInt()
        if (steps == 0) return StepResult(0, dragAccumPx)
        return StepResult(steps, dragAccumPx + steps * pxPerStep)
    }

    /**
     * Visual X translation (px) to apply to the currently displayed bitmap (rendered at
     * [renderedOffset]) so the user sees exact continuous motion matching [stateOffset] +
     * [dragAccumPx], with zero jump when [renderedOffset] catches up to [stateOffset].
     */
    fun previewOffsetPx(
        dragAccumPx: Float,
        stateOffset: Int,
        renderedOffset: Int,
        pxPerStep: Float,
    ): Float {
        if (!pxPerStep.isFinite() || pxPerStep <= 0f) return 0f
        return dragAccumPx - (stateOffset - renderedOffset) * pxPerStep
    }
}
