package com.weatherwidget.shared.util

/**
 * Which source a widget/popup banner speaks for. A source's banner — "No hourly forecast for Tue…",
 * "Silur refreshed" — shows only while that source is displayed; a source-neutral one ("Getting
 * weather for {place}…", Settings' all-sources refresh) shows under any source. Judged where the banner
 * is drawn, so every way the source changes (API button, home button, Settings, data screens) hides the
 * old source's banner at once (user, 2026-11-28: "API specific messages should disappear when changing
 * api"; plans/261128-source-banners-follow-displayed-source.md).
 */
object SourceBanner {
    const val HIDDEN_TAG = "SOURCE_BANNER_HIDDEN"

    /** [ownerSourceId] and [displayedSourceId] are `WeatherSource.id`s; a null owner is source-neutral. */
    fun showsUnder(ownerSourceId: String?, displayedSourceId: String): Boolean =
        ownerSourceId == null || ownerSourceId == displayedSourceId

    /** VERBOSE line for a banner held back because another source is displayed (called per paint). */
    fun hiddenLine(ownerSourceId: String, displayedSourceId: String, text: String): String =
        "owner=$ownerSourceId displayed=$displayedSourceId text=\"$text\""
}
