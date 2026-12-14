package com.weatherwidget.shared.ui

/**
 * Shared visual tokens for the compact bottom-center transient/refresh notice pill across desktop
 * (Compose `NoticePill` / `RefreshNoticePill`) and Android (home-screen widget `widget_message_banner`
 * and full-screen viewer `fullscreen_banner`).
 *
 * Pure JVM so desktop reads these directly and Android XML parity is pinned by
 * `NoticePillTokenParityTest` (plans/261214-unified-notice-pill-cross-platform.md).
 */
object NoticePillStyle {
    /** Translucent dark pill fill — `#E6202124`. */
    const val BACKGROUND_ARGB: Long = 0xE6202124

    /** White foreground text — `#FFFFFFFF`. */
    const val TEXT_ARGB: Long = 0xFFFFFFFF

    /** Pill corner radius in dp. */
    const val CORNER_RADIUS_DP: Int = 20

    /** Horizontal outer margin from the edges of the popup / widget / viewer in dp. */
    const val MARGIN_HORIZONTAL_DP: Int = 16

    /** Bottom outer margin from the bottom edge of the popup / widget / viewer in dp. */
    const val MARGIN_BOTTOM_DP: Int = 16

    /** Horizontal inner padding between pill edge and text in dp. */
    const val PADDING_HORIZONTAL_DP: Int = 16

    /** Vertical inner padding between pill edge and text in dp. */
    const val PADDING_VERTICAL_DP: Int = 8

    /** Fixed body text size in sp across both hourly and daily views. */
    const val TEXT_SIZE_SP: Int = 14

    /** Maximum lines before truncation for longer rate-limit or no-hourly messages. */
    const val MAX_LINES: Int = 3
}

/**
 * Priority and selection rule for the single bottom-center notice pill slot in the desktop popup
 * and Android full-screen viewer.
 *
 * Ensures hourly and daily views render the exact same notice in one slot without overlapping
 * multiple pills when, for example, an on-demand hourly fetch or location change runs alongside
 * a refresh toast.
 */
object PopupNoticeSlot {
    enum class Source {
        NO_HOURLY,
        LOCATION_OR_HISTORY,
        REFRESH,
    }

    data class Resolved(
        val text: String,
        val source: Source,
    )

    fun resolve(
        noHourlyMessage: String?,
        transientMessage: String?,
        refreshNoticeText: String?,
    ): Resolved? = when {
        !noHourlyMessage.isNullOrBlank() -> Resolved(noHourlyMessage, Source.NO_HOURLY)
        !transientMessage.isNullOrBlank() -> Resolved(transientMessage, Source.LOCATION_OR_HISTORY)
        !refreshNoticeText.isNullOrBlank() -> Resolved(refreshNoticeText, Source.REFRESH)
        else -> null
    }
}
