package com.weatherwidget.shared.util

import com.weatherwidget.shared.settings.Platform

/**
 * Canonical YouTube explainer video URLs shared by Android and Desktop UIs.
 *
 * Portrait phones open the 9:16 vertical cut so it fills the screen without rotating;
 * landscape Android devices (tablets, foldables, rotated phones) and Linux Desktop open
 * the 16:9 widescreen cut.
 */
object HelpVideoLinks {
    const val OVERVIEW_LANDSCAPE_URL: String = "https://youtu.be/JQdu9zcy-W8"
    const val OVERVIEW_VERTICAL_URL: String = "https://youtube.com/shorts/lGNKJwYAStA"

    enum class Chapter(val startSeconds: Int) {
        DAILY_OVERVIEW(0),
        HOURLY_GRAPHS(32),
        HISTORY_AND_SOURCES(50),
        FULLSCREEN(66),
        STATIONS_AND_RADAR(81),
        ACCURACY(93),
        SETTINGS(108),
    }

    /** Returns the best overview video URL for [platform] and current orientation. */
    fun overviewUrl(platform: Platform, isPortrait: Boolean = false): String =
        if (platform == Platform.ANDROID && isPortrait) OVERVIEW_VERTICAL_URL else OVERVIEW_LANDSCAPE_URL

    /** Returns a direct timestamped link into the 16:9 overview video for [chapter]. */
    fun chapterUrl(chapter: Chapter): String =
        if (chapter.startSeconds == 0) OVERVIEW_LANDSCAPE_URL
        else "$OVERVIEW_LANDSCAPE_URL?t=${chapter.startSeconds}"
}
