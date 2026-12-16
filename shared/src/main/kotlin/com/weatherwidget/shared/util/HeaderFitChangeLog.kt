package com.weatherwidget.shared.util

/**
 * Decides when a [HeaderFit.LOG_TAG] line is worth persisting: the first plan a header shows in
 * this process, then whenever its header buttons change (shown/hidden, count, home, months) or its
 * integer [widthDp] changes (e.g. device rotation or fold/unfold resize).
 *
 * Every render resolves a plan, and recompositions and 2-minute ticks repeat the same one at the
 * same width, so logging each would flood the persistent log. Button and width changes are what
 * "header buttons missing" and "header wrapped after rotate/fold" reports need; the persisted line
 * carries the widths that explain it. Text-only changes (date, rain %, caption) and button-zone
 * narrowing at the same width stay out.
 *
 * Shared by Android (keyed per widget and view) and desktop (keyed per view).
 */
class HeaderFitChangeLog {
    private val last = HashMap<String, String>()

    /** True when [plan]'s buttons (or [widthDp], when provided) differ from the last recorded for [key]. */
    @Synchronized
    fun changed(key: String, plan: HeaderFit.Plan, widthDp: Int? = null): Boolean {
        val signature = signature(plan, widthDp)
        if (last[key] == signature) return false
        last[key] = signature
        return true
    }

    companion object {
        fun buttonSignature(plan: HeaderFit.Plan): String =
            "${plan.placement} buttons=${plan.buttons} home=${plan.homeShown} months=${plan.monthsShown}"

        fun signature(plan: HeaderFit.Plan, widthDp: Int? = null): String =
            if (widthDp != null) "${buttonSignature(plan)} w=$widthDp" else buttonSignature(plan)
    }
}
