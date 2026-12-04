package com.weatherwidget.debug

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.widget.RemoteViews
import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.R
import com.weatherwidget.test.category.MediumDuration
import com.weatherwidget.widget.WeatherWidgetProvider
import com.weatherwidget.widget.WidgetViewsHistory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(MediumDuration::class)
class DebugWidgetDumpReceiverRoboTest {

    private lateinit var context: Context
    private lateinit var outDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        outDir = File(context.cacheDir, DebugWidgetDumpReceiver.OUTPUT_DIR_NAME)
        outDir.deleteRecursively()
        WidgetViewsHistory.resetForTest()
    }

    @After
    fun tearDown() {
        WidgetViewsHistory.resetForTest()
        outDir.deleteRecursively()
    }

    private fun widgetViews(label: String) = RemoteViews(context.packageName, R.layout.widget_weather).apply {
        setTextViewText(R.id.api_source, label)
    }

    private fun bindWidget(widgetId: Int) {
        val manager = AppWidgetManager.getInstance(context)
        val shadow = Shadows.shadowOf(manager)
        val info = AppWidgetProviderInfo().apply {
            provider = ComponentName(context, WeatherWidgetProvider::class.java)
        }
        shadow.addBoundWidget(widgetId, info)
        manager.updateAppWidgetOptions(
            widgetId,
            Bundle().apply {
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 320)
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 180)
                putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 320)
                putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 180)
            },
        )
    }

    @Test
    fun singleWidgetDumpWritesValidPngAndManifestAndHandlesMissingHistory() = runTest {
        bindWidget(101)
        WidgetViewsHistory.recordFull(101, widgetViews("OWM"), "DAILY")

        val okEntries = DebugWidgetDumpReceiver.dumpWidgets(
            appContext = context,
            requestedWidgetId = 101,
            ioDispatcher = Dispatchers.Unconfined,
        )
        assertEquals(1, okEntries.size)
        assertEquals("cache/debug_widgets/widget-101.png", okEntries.single().pngPath)

        val pngFile = File(outDir, "widget-101.png")
        assertTrue("PNG file should exist", pngFile.exists())
        val bytes = pngFile.readBytes()
        assertTrue("PNG must be non-empty", bytes.size > 100)
        assertEquals(0x89.toByte(), bytes[0])
        assertEquals('P'.code.toByte(), bytes[1])
        assertEquals('N'.code.toByte(), bytes[2])
        assertEquals('G'.code.toByte(), bytes[3])

        val manifest = File(outDir, DebugWidgetDumpReceiver.MANIFEST_NAME).readText()
        println("DebugWidgetDumpReceiverRoboTest manifest:\n$manifest")
        assertTrue(manifest.contains("widget=101 status=ok"))

        // Missing widget does not crash and does not delete widget-101.png on single-id dump.
        val missingEntries = DebugWidgetDumpReceiver.dumpWidgets(
            appContext = context,
            requestedWidgetId = 202,
            ioDispatcher = Dispatchers.Unconfined,
        )
        assertEquals(1, missingEntries.size)
        assertNull(missingEntries.single().pngPath)
        assertTrue(missingEntries.single().note.contains("not rendered"))
        assertTrue("single-widget dump preserves other PNGs", pngFile.exists())
    }

    @Test
    fun fullDumpCleansStalePngsAndWritesAllBoundWidgets() = runTest {
        outDir.mkdirs()
        val staleFile = File(outDir, "widget-999.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }

        val activeId = 301
        val unrenderedId = 302
        bindWidget(activeId)
        bindWidget(unrenderedId)
        WidgetViewsHistory.recordFull(activeId, widgetViews("NWS"), "DAILY")

        val entries = DebugWidgetDumpReceiver.dumpWidgets(
            appContext = context,
            requestedWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID,
            ioDispatcher = Dispatchers.Unconfined,
        )
        assertEquals(2, entries.size)
        assertNotNull(entries.single { it.widgetId == activeId }.pngPath)
        assertNull(entries.single { it.widgetId == unrenderedId }.pngPath)
        assertFalse("full dump cleans stale widget-*.png files", staleFile.exists())
        assertTrue(File(outDir, "widget-$activeId.png").exists())
        assertFalse(File(outDir, "widget-$unrenderedId.png").exists())
    }
}
