package com.weatherwidget.ui

import android.content.Context
import android.content.Intent
import android.widget.Button
import android.widget.SeekBar
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.R
import com.weatherwidget.shared.settings.DisplaySettings
import com.weatherwidget.test.category.LongDuration
import com.weatherwidget.widget.WidgetStateManager
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDateTime

/**
 * Daily cloud-cover measurement hour setting (slider 8am–8pm, stored/button 0..23, default 12 / noon)
 * backed by [DisplaySettings]. Desktop twin: `DesktopCloudCoverHourTest` / `DesktopCloudCoverHourUiTest`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en")
@Category(LongDuration::class)
class CloudCoverHourRoboTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun `default is noon and clamping allows full 0 to 23 range including off-slider hours`() {
        val state = WidgetStateManager(context)
        assertEquals(12, state.getCloudCoverHour())
        assertEquals(12, state.getDisplaySettings().cloudCoverHour)

        state.setCloudCoverHour(-5)
        assertEquals(0, state.getCloudCoverHour())

        state.setCloudCoverHour(99)
        assertEquals(23, state.getCloudCoverHour())

        state.setCloudCoverHour(22)
        assertEquals(22, state.getCloudCoverHour())
        assertEquals(22, state.getDisplaySettings().cloudCoverHour)

        state.setCloudCoverHour(6)
        assertEquals(6, state.getCloudCoverHour())
        assertEquals(6, state.getDisplaySettings().cloudCoverHour)
    }

    @Test
    fun `Settings slider spans 8am to 8pm and preserves off-slider value labels`() {
        val state = WidgetStateManager(context)
        state.setCloudCoverHour(12)
        ActivityScenario.launch<SettingsActivity>(Intent(context, SettingsActivity::class.java)).use { scenario ->
            scenario.onActivity { activity ->
                val seekBar = activity.findViewById<SeekBar>(R.id.cloud_cover_hour_seekbar)
                val label = activity.findViewById<TextView>(R.id.cloud_cover_hour_value)
                val minLabel = activity.findViewById<TextView>(R.id.cloud_cover_hour_min)
                val maxLabel = activity.findViewById<TextView>(R.id.cloud_cover_hour_max)
                println("noon: seekbar=${seekBar.progress}/${seekBar.max} label=${label.text} range=${minLabel.text}..${maxLabel.text}")
                assertEquals(12, seekBar.max)
                assertEquals(4, seekBar.progress) // 12 - 8
                assertEquals("12pm (noon)", label.text.toString())
                assertEquals("8am", minLabel.text.toString())
                assertEquals("8pm", maxLabel.text.toString())
            }
        }

        // Off-slider hour (10pm = 22): thumb rests at 8pm end, bold label still shows 10pm.
        state.setCloudCoverHour(22)
        ActivityScenario.launch<SettingsActivity>(Intent(context, SettingsActivity::class.java)).use { scenario ->
            scenario.onActivity { activity ->
                val seekBar = activity.findViewById<SeekBar>(R.id.cloud_cover_hour_seekbar)
                val label = activity.findViewById<TextView>(R.id.cloud_cover_hour_value)
                println("off-slider 22: seekbar=${seekBar.progress}/${seekBar.max} label=${label.text}")
                assertEquals(12, seekBar.progress) // clamped to 8pm end
                assertEquals("10pm", label.text.toString())
            }
        }
    }

    @Test
    fun `Set to current hour button sets rounded hour including off-slider nighttime hours`() {
        val state = WidgetStateManager(context)
        state.setCloudCoverHour(12)
        ActivityScenario.launch<SettingsActivity>(Intent(context, SettingsActivity::class.java)).use { scenario ->
            scenario.onActivity { activity ->
                val seekBar = activity.findViewById<SeekBar>(R.id.cloud_cover_hour_seekbar)
                val label = activity.findViewById<TextView>(R.id.cloud_cover_hour_value)
                val button = activity.findViewById<Button>(R.id.cloud_cover_hour_current_button)
                val defaultButton = activity.findViewById<Button>(R.id.cloud_cover_hour_default_button)

                // Daytime 1:40 PM -> rounds half-up to 2pm (14)
                activity.cloudCoverNowProvider = { LocalDateTime.of(2026, 12, 3, 13, 40) }
                activity.refreshCloudCoverCurrentButton()
                assertEquals("Set to current hour (2pm)", button.text.toString())
                button.performClick()
                assertEquals(14, state.getCloudCoverHour())
                assertEquals(6, seekBar.progress) // 14 - 8
                assertEquals("2pm", label.text.toString())

                // Nighttime 10:15 PM -> rounds to 10pm (22), outside 8am-8pm slider
                activity.cloudCoverNowProvider = { LocalDateTime.of(2026, 12, 3, 22, 15) }
                activity.refreshCloudCoverCurrentButton()
                assertEquals("Set to current hour (10pm)", button.text.toString())
                button.performClick()
                assertEquals(22, state.getCloudCoverHour())
                assertEquals(12, seekBar.progress) // thumb rests at 8pm end
                assertEquals("10pm", label.text.toString())

                // Late night 11:45 PM -> rounds to midnight (0), outside 8am-8pm slider
                activity.cloudCoverNowProvider = { LocalDateTime.of(2026, 12, 3, 23, 45) }
                activity.refreshCloudCoverCurrentButton()
                assertEquals("Set to current hour (12am)", button.text.toString())
                button.performClick()
                assertEquals(0, state.getCloudCoverHour())
                assertEquals(0, seekBar.progress) // thumb rests at 8am end
                assertEquals("12am (midnight)", label.text.toString())

                // Default (noon) button resets back to 12pm (noon)
                assertEquals("Set to default (noon)", defaultButton.text.toString())
                defaultButton.performClick()
                assertEquals(12, state.getCloudCoverHour())
                assertEquals(4, seekBar.progress) // 12 - 8
                assertEquals("12pm (noon)", label.text.toString())
            }
        }
    }
}
