package com.weatherwidget.shared.settings

import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

@Category(ShortDuration::class)
class SettingsSectionTest {

    @Test
    fun `titles are non-blank and unique`() {
        val titles = SettingsSection.entries.map { it.title }
        assertTrue(titles.all { it.isNotBlank() })
        assertEquals(titles.size, titles.toSet().size)
    }

    @Test
    fun `every section is shown on at least one platform`() {
        SettingsSection.entries.forEach { assertTrue("${it.name} has no platform", it.platforms.isNotEmpty()) }
    }

    /** forPlatform preserves declaration order, which is the on-screen order both screens follow. */
    @Test
    fun `forPlatform is declaration order filtered by membership`() {
        val android = SettingsSection.forPlatform(Platform.ANDROID)
        val desktop = SettingsSection.forPlatform(Platform.DESKTOP)
        assertEquals(SettingsSection.entries.filter { Platform.ANDROID in it.platforms }, android)
        assertEquals(SettingsSection.entries.filter { Platform.DESKTOP in it.platforms }, desktop)
        // Language is the only Android-only section; Desktop & Startup is the only desktop-only section.
        assertEquals(android - desktop.toSet(), listOf(SettingsSection.LANGUAGE))
        assertEquals(desktop - android.toSet(), listOf(SettingsSection.DESKTOP_INTEGRATION))
    }

    @Test
    fun `cloud cover measurement hour precedes today column and hourly zoom is removed`() {
        Platform.entries.forEach { platform ->
            val order = SettingsSection.forPlatform(platform)
            val cloudIdx = order.indexOf(SettingsSection.CLOUD_COVER_HOUR)
            val todayIdx = order.indexOf(SettingsSection.TODAY_COLUMN)
            assertTrue("$platform missing CLOUD_COVER_HOUR", cloudIdx >= 0)
            assertTrue("$platform CLOUD_COVER_HOUR should precede TODAY_COLUMN", cloudIdx < todayIdx)
            assertTrue(
                "$platform should not expose an Hourly Zoom section",
                order.none { it.title.equals("Hourly Zoom", ignoreCase = true) },
            )
            assertTrue(
                "$platform should fold Icon gallery into How to Use",
                order.none { it.title.equals("Icon gallery", ignoreCase = true) },
            )
            assertEquals("$platform should place How to Use last", SettingsSection.HOW_TO_USE, order.last())
        }
    }
}
