package com.weatherwidget.shared.util

import com.weatherwidget.shared.settings.Platform
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

@Category(ShortDuration::class)
class HelpVideoLinksTest {

    @Test
    fun `portrait Android opens vertical video, landscape Android and Desktop open widescreen`() {
        assertEquals(
            HelpVideoLinks.OVERVIEW_VERTICAL_URL,
            HelpVideoLinks.overviewUrl(Platform.ANDROID, isPortrait = true),
        )
        assertEquals(
            HelpVideoLinks.OVERVIEW_LANDSCAPE_URL,
            HelpVideoLinks.overviewUrl(Platform.ANDROID, isPortrait = false),
        )
        assertEquals(
            HelpVideoLinks.OVERVIEW_LANDSCAPE_URL,
            HelpVideoLinks.overviewUrl(Platform.DESKTOP, isPortrait = true),
        )
        assertEquals(
            HelpVideoLinks.OVERVIEW_LANDSCAPE_URL,
            HelpVideoLinks.overviewUrl(Platform.DESKTOP, isPortrait = false),
        )
    }

    @Test
    fun `chapter links target landscape video with matching timestamps`() {
        assertEquals(
            HelpVideoLinks.OVERVIEW_LANDSCAPE_URL,
            HelpVideoLinks.chapterUrl(HelpVideoLinks.Chapter.DAILY_OVERVIEW),
        )
        assertEquals(
            "${HelpVideoLinks.OVERVIEW_LANDSCAPE_URL}?t=32",
            HelpVideoLinks.chapterUrl(HelpVideoLinks.Chapter.HOURLY_GRAPHS),
        )
        assertEquals(
            "${HelpVideoLinks.OVERVIEW_LANDSCAPE_URL}?t=93",
            HelpVideoLinks.chapterUrl(HelpVideoLinks.Chapter.ACCURACY),
        )
        HelpVideoLinks.Chapter.entries.zipWithNext().forEach { (earlier, later) ->
            assertTrue(
                "${earlier.name} (${earlier.startSeconds}s) should precede ${later.name} (${later.startSeconds}s)",
                earlier.startSeconds < later.startSeconds,
            )
        }
    }
}
