package com.weatherwidget.ui

import android.content.Intent
import android.widget.Button
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.R
import com.weatherwidget.shared.util.HelpVideoLinks
import com.weatherwidget.test.category.LongDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * Verifies the "How to Use" video guide buttons in [SettingsActivity] and [ConfigActivity]
 * launch [Intent.ACTION_VIEW] with the orientation-matched URL from [HelpVideoLinks].
 */
@RunWith(RobolectricTestRunner::class)
@Category(LongDuration::class)
class HelpVideoLinksRoboTest {

    @Test
    @Config(sdk = [35], qualifiers = "en-port")
    fun `settings video button opens vertical cut in portrait`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        ActivityScenario.launch<SettingsActivity>(Intent(context, SettingsActivity::class.java)).use { scenario ->
            scenario.onActivity { activity ->
                val button = activity.findViewById<Button>(R.id.watch_video_guide_button)
                assertNotNull(button)
                button.performClick()
                val started = Shadows.shadowOf(activity).nextStartedActivity
                assertNotNull("Expected ACTION_VIEW intent for video guide", started)
                assertEquals(Intent.ACTION_VIEW, started.action)
                assertEquals(HelpVideoLinks.OVERVIEW_VERTICAL_URL, started.dataString)
            }
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "en-land")
    fun `settings video button opens landscape cut in landscape`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        ActivityScenario.launch<SettingsActivity>(Intent(context, SettingsActivity::class.java)).use { scenario ->
            scenario.onActivity { activity ->
                activity.findViewById<Button>(R.id.watch_video_guide_button).performClick()
                val started = Shadows.shadowOf(activity).nextStartedActivity
                assertNotNull("Expected ACTION_VIEW intent for video guide", started)
                assertEquals(Intent.ACTION_VIEW, started.action)
                assertEquals(HelpVideoLinks.OVERVIEW_LANDSCAPE_URL, started.dataString)
            }
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "en-port")
    fun `config setup video button opens vertical cut in portrait`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val intent = Intent(context, ConfigActivity::class.java).apply {
            putExtra(ConfigActivity.EXTRA_GLOBAL_CONFIG, true)
        }
        ActivityScenario.launch<ConfigActivity>(intent).use { scenario ->
            scenario.onActivity { activity ->
                val button = activity.findViewById<Button>(R.id.config_watch_video_button)
                assertNotNull(button)
                button.performClick()
                val started = Shadows.shadowOf(activity).nextStartedActivity
                assertNotNull("Expected ACTION_VIEW intent for config video guide", started)
                assertEquals(Intent.ACTION_VIEW, started.action)
                assertEquals(HelpVideoLinks.OVERVIEW_VERTICAL_URL, started.dataString)
            }
        }
    }
}
