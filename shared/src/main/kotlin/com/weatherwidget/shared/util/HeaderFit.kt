package com.weatherwidget.shared.util

/**
 * What a header row shows when it does not all fit — one rule for Android and desktop.
 *
 * Priority, highest first: source label + gear (always; the caller's [Measured.rightCluster]),
 * current temperature, rain %, delta, action buttons (base buttons, then home, then months),
 * weather icon, date, "from yest". Items are offered room in that order and each is kept only if
 * the row still fits with it, so a higher item never loses room to a lower one; a lower item may
 * still take room that a higher one could not use.
 *
 * "from yest" never shows beside a rain %.
 *
 * **Button placement (right-of-center):** Action buttons are right-anchored directly to the left of
 * the right cluster (`buttonsRight = width - rightCluster - gap`) and grow leftward into the open
 * corridor. Because [HeaderButtons.ORDER] puts `HOME` first (leftmost) and `COMPARISON` last
 * (rightmost), adding/removing `HOME` or switching daily ↔ hourly leaves the rightmost buttons
 * pinned. When the corridor is narrower than the preferred button width, buttons narrow evenly down
 * to [Measured.minButtonWidth]. The weather icon may narrow them; the date and "from yest" never do.
 *
 * **Date placement (daily and hourly):** Placed strictly to the left of the buttons inside the
 * open corridor `[leftCluster + gap, buttonsLeft - gap]` (or dropped if it does not fit without
 * narrowing buttons). Prefers the widget's horizontal center `(width - date) / 2` when that fits
 * cleanly in the corridor, and otherwise centers within the corridor.
 *
 * Pure: widths come in already measured, in any one unit (Android px, desktop dp), each including
 * its own leading margin. Each platform measures and draws; this only decides.
 */
object HeaderFit {
    const val LOG_TAG = "HEADER_FIT"

    /**
     * The [LOG_TAG] line, both platforms: view, width (dp), header scale, the plan and what it was
     * resolved from. [measured] is in each platform's own units (Android px, desktop dp).
     */
    fun logLine(view: String, widthDp: Float, scale: Float, plan: Plan, measured: Measured): String =
        "view=$view widthDp=${"%.0f".format(widthDp)} scale=${"%.2f".format(scale)} $plan $measured"

    /**
     * The bug-report summary's one-line form: `daily 384dp buttons=SHOWN 3 +home`, short enough not
     * to be wrapped by mail clients. [logLine] carries the widths that explain it.
     */
    fun shortLine(view: String, widthDp: Float, plan: Plan): String =
        "$view ${"%.0f".format(java.util.Locale.US, widthDp)}dp buttons=${plan.placement}" +
            (if (plan.placement == ButtonPlacement.SHOWN) " ${plan.buttons}" else "") +
            (if (plan.homeShown) " +home" else "") +
            (if (plan.monthsShown) " +months" else "") +
            (if (plan.fullscreenShown) " +fullscreen" else "")

    /** Whether action buttons are shown (right-anchored before the right cluster) or hidden. */
    enum class ButtonPlacement { SHOWN, HIDDEN }

    data class Measured(
        val width: Float,
        /** Source label and gear pinned at the right edge. Always shown. */
        val rightCluster: Float,
        /** Minimum horizontal space between adjacent header clusters. */
        val gap: Float,
        val temp: Float = 0f,
        val rain: Float = 0f,
        val delta: Float = 0f,
        val icon: Float = 0f,
        val date: Float = 0f,
        val caption: Float = 0f,
        /** Active dense-fog lift tag width including leading margin (0 when hidden). */
        val fogLift: Float = 0f,
        /** Buttons that are always wanted (observations, history, etc.); home and months come on top. */
        val baseButtons: Int = 0,
        val wantHome: Boolean = false,
        val wantMonths: Boolean = false,
        val wantFullscreen: Boolean = false,
        /** Preferred width of one action button; [buttonSpacing] between neighbours. */
        val buttonWidth: Float = 0f,
        /** Narrowest an action button may be squeezed to; 0 = not at all. */
        val minButtonWidth: Float = 0f,
        val buttonSpacing: Float = 0f,
        /**
         * Minimum button count the date leaves room for (e.g. Daily's count including `HOME` even
         * while on the preferred source) so showing/hiding `HOME` never shifts the date. `0` = use
         * `plan.buttons` only.
         */
        val dateReservedButtons: Int = 0,
    )

    data class Plan(
        val showTemp: Boolean = false,
        val showRain: Boolean = false,
        val showDelta: Boolean = false,
        val showIcon: Boolean = false,
        val showDate: Boolean = false,
        val showCaption: Boolean = false,
        val showFogLift: Boolean = false,
        /** Total buttons shown, home and months included. */
        val buttons: Int = 0,
        val homeShown: Boolean = false,
        val monthsShown: Boolean = false,
        val fullscreenShown: Boolean = false,
        val placement: ButtonPlacement = ButtonPlacement.HIDDEN,
        /** Resolved width of one action button (<= [Measured.buttonWidth] when narrowed); 0 when hidden. */
        val buttonZone: Float = 0f,
    )

    fun resolve(m: Measured): Plan {
        var plan = Plan()
        fun offer(candidate: Plan, narrowButtons: Boolean = true): Boolean =
            fitted(m, candidate, narrowButtons)?.also { plan = it } != null

        if (m.temp > 0f) offer(plan.copy(showTemp = true))
        if (m.rain > 0f) offer(plan.copy(showRain = true))
        if (m.delta > 0f) offer(plan.copy(showDelta = true))
        offerButtons(m, plan)?.let { plan = it }
        if (m.icon > 0f) offer(plan.copy(showIcon = true))
        if (m.fogLift > 0f) offer(plan.copy(showFogLift = true))
        if (m.date > 0f) offer(plan.copy(showDate = true), narrowButtons = false)
        if (m.caption > 0f && plan.showDelta && !plan.showRain && !plan.showFogLift) {
            offer(plan.copy(showCaption = true), narrowButtons = false)
        }
        return plan
    }

    private fun offerButtons(m: Measured, from: Plan): Plan? {
        if (m.baseButtons <= 0 || m.buttonWidth <= 0f) return null
        var placed = fitted(
            m,
            from.copy(buttons = m.baseButtons, placement = ButtonPlacement.SHOWN, buttonZone = 0f),
        ) ?: return null
        if (m.wantHome) {
            fitted(m, placed.copy(buttons = placed.buttons + 1))?.let {
                placed = it.copy(homeShown = true)
            }
        }
        if (m.wantMonths) {
            fitted(m, placed.copy(buttons = placed.buttons + 1))?.let {
                placed = it.copy(monthsShown = true)
            }
        }
        if (m.wantFullscreen) {
            fitted(m, placed.copy(buttons = placed.buttons + 1))?.let {
                placed = it.copy(fullscreenShown = true)
            }
        }
        return placed
    }

    /** Whether [plan] fits the row as [m] measures it, narrowing buttons down to [Measured.minButtonWidth] if allowed. */
    fun fits(m: Measured, plan: Plan): Boolean = fitted(m, plan) != null

    private fun fitted(m: Measured, plan: Plan, narrowButtons: Boolean = true): Plan? {
        val left = leftClusterWidth(m, plan)
        val rightEdge = m.width - m.rightCluster
        if (left > 0f && left + m.gap > rightEdge) return null

        val corridorLeft = if (left > 0f) left + m.gap else 0f
        val corridorRight = rightEdge - m.gap
        val corridor = corridorRight - corridorLeft

        if (plan.placement != ButtonPlacement.SHOWN || plan.buttons <= 0) {
            if (plan.showDate && m.date > 0f && corridor < m.date) return null
            return plan.copy(buttonZone = 0f)
        }

        val ceiling = zoneWidth(m, plan)
        if (ceiling <= 0f) return null
        val spacing = (plan.buttons - 1) * m.buttonSpacing
        val buttonsMinLeft = if (plan.showDate && m.date > 0f) {
            corridorLeft + m.date + m.gap
        } else {
            corridorLeft
        }
        val roomForZones = corridorRight - buttonsMinLeft - spacing
        val maxPerButton = roomForZones / plan.buttons

        if (maxPerButton >= ceiling) return plan.copy(buttonZone = ceiling)
        if (!narrowButtons) return null
        val floor = if (m.minButtonWidth > 0f) minOf(m.minButtonWidth, ceiling) else ceiling
        return if (maxPerButton >= floor) plan.copy(buttonZone = maxPerButton) else null
    }

    private fun zoneWidth(m: Measured, plan: Plan): Float =
        plan.buttonZone.takeIf { it > 0f } ?: m.buttonWidth

    /**
     * Left and right edges of the action buttons as [plan] lays them out (right-anchored before
     * [Measured.rightCluster]); null when hidden.
     */
    fun buttonsSpan(m: Measured, plan: Plan): Pair<Float, Float>? {
        if (plan.placement != ButtonPlacement.SHOWN || plan.buttons <= 0) return null
        val width = plan.buttons * zoneWidth(m, plan) + (plan.buttons - 1) * m.buttonSpacing
        val right = m.width - m.rightCluster - m.gap
        return (right - width) to right
    }

    /**
     * Left edge of the date as [plan] lays it out, or null when not shown.
     *
     * Prefers the widget's horizontal center when it fits cleanly inside `[freeLeft, effectiveRight]`,
     * where `effectiveRight` also reserves room for [Measured.dateReservedButtons] (e.g. Daily's
     * `HOME` button slot even while on the preferred source). When horizontal center extends past
     * `effectiveRight` (e.g. 4–5 buttons on Fold-4 or scaled Desktop), right-anchors the date to
     * `effectiveRight - date` so toggling `HOME` or changing left-cluster width (temp/rain/caption)
     * never shifts the date horizontally.
     */
    fun dateLeft(m: Measured, plan: Plan): Float? {
        if (!plan.showDate || m.date <= 0f) return null
        val left = leftClusterWidth(m, plan)
        val freeLeft = if (left > 0f) left + m.gap else 0f
        val actualButtons = buttonsSpan(m, plan)
        val freeRight = actualButtons?.first?.minus(m.gap) ?: (m.width - m.rightCluster - m.gap)
        if (freeRight - freeLeft < m.date) return null

        val reservedCount = maxOf(plan.buttons, m.dateReservedButtons)
        val reservedFreeRight = if (actualButtons != null && reservedCount > plan.buttons) {
            val z = zoneWidth(m, plan)
            val reservedWidth = reservedCount * z + (reservedCount - 1) * m.buttonSpacing
            val reservedLeft = (m.width - m.rightCluster - m.gap) - reservedWidth
            (reservedLeft - m.gap).coerceAtLeast(freeLeft + m.date)
        } else {
            freeRight
        }
        val effectiveRight = minOf(freeRight, reservedFreeRight)
        val center = (m.width - m.date) / 2f
        return when {
            center >= freeLeft && center + m.date <= effectiveRight -> center
            effectiveRight - m.date >= freeLeft -> effectiveRight - m.date
            else -> (freeLeft + freeRight - m.date) / 2f
        }
    }

    private fun leftClusterWidth(m: Measured, plan: Plan): Float =
        (if (plan.showIcon) m.icon else 0f) +
            (if (plan.showTemp) m.temp else 0f) +
            (if (plan.showDelta) m.delta else 0f) +
            (if (plan.showCaption) m.caption else 0f) +
            (if (plan.showRain) m.rain else 0f) +
            (if (plan.showFogLift) m.fogLift else 0f)
}
