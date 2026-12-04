package com.weatherwidget.debug

import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log
import com.weatherwidget.BuildConfig
import com.weatherwidget.ui.WidgetImageCapture
import com.weatherwidget.widget.WeatherWidgetProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Debug-only adb hook that replays [com.weatherwidget.widget.WidgetViewsHistory] into PNGs under
 * `cache/debug_widgets/widget-<id>.png` (same [WidgetImageCapture] renderer bug reports use), so
 * rendered widgets can be inspected without touching or waking the screen or leaving a foreground app:
 *
 * ```bash
 * adb -s <serial> shell am broadcast -a com.weatherwidget.debug.DUMP_WIDGETS \
 *   -n com.weatherwidget/com.weatherwidget.debug.DebugWidgetDumpReceiver
 * # Optional single widget:
 * adb -s <serial> shell am broadcast -a com.weatherwidget.debug.DUMP_WIDGETS \
 *   --ei appWidgetId <id> -n com.weatherwidget/com.weatherwidget.debug.DebugWidgetDumpReceiver
 * # Pull PNG without screencap's multi-display warning prefix:
 * adb -s <serial> exec-out run-as com.weatherwidget cat cache/debug_widgets/widget-<id>.png > /tmp/widget-<id>.png
 * ```
 *
 * Lives in `src/debug` (absent from release builds) and gated on `android.permission.DUMP`.
 */
class DebugWidgetDumpReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.DEBUG) return
        if (intent.action != ACTION_DUMP_WIDGETS) {
            Log.w(TAG, "unhandled action ${intent.action}")
            return
        }
        val appContext = context.applicationContext
        val requestedId = intent.getIntExtra(
            AppWidgetManager.EXTRA_APPWIDGET_ID,
            AppWidgetManager.INVALID_APPWIDGET_ID,
        )
        val pending = goAsync()
        CoroutineScope(Dispatchers.Main.immediate).launch {
            try {
                dumpWidgets(appContext, requestedId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "DUMP_WIDGETS failed", e)
            } finally {
                pending.finish()
            }
        }
    }

    internal data class DumpEntry(
        val widgetId: Int,
        val pngPath: String?,
        val note: String,
    )

    companion object {
        private const val TAG = "DebugWidgetDumpReceiver"
        const val ACTION_DUMP_WIDGETS = "com.weatherwidget.debug.DUMP_WIDGETS"
        const val OUTPUT_DIR_NAME = "debug_widgets"
        const val MANIFEST_NAME = "manifest.txt"

        /**
         * Captures on the calling thread (must be Main for RemoteViews inflation) and writes files
         * on [ioDispatcher].
         */
        internal suspend fun dumpWidgets(
            appContext: Context,
            requestedWidgetId: Int = AppWidgetManager.INVALID_APPWIDGET_ID,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        ): List<DumpEntry> {
            val manager = AppWidgetManager.getInstance(appContext)
            val dumpAll = requestedWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID
            val widgetIds = if (dumpAll) {
                manager.getAppWidgetIds(ComponentName(appContext, WeatherWidgetProvider::class.java)).toList()
            } else {
                listOf(requestedWidgetId)
            }
            val captured = widgetIds.map { id ->
                id to WidgetImageCapture.capture(appContext, manager, id)
            }
            return withContext(ioDispatcher) {
                val outDir = File(appContext.cacheDir, OUTPUT_DIR_NAME).apply { mkdirs() }
                if (dumpAll) {
                    outDir.listFiles { _, name -> name.startsWith("widget-") && name.endsWith(".png") }
                        ?.forEach { it.delete() }
                }
                val entries = captured.map { (id, result) ->
                    val png = result.png
                    val relPath = if (png != null) {
                        val file = File(outDir, "widget-$id.png")
                        file.writeBytes(png)
                        "cache/$OUTPUT_DIR_NAME/${file.name}"
                    } else {
                        null
                    }
                    Log.i(
                        TAG,
                        "DUMP_WIDGETS widget=$id status=${if (relPath != null) "ok" else "missing"} " +
                            "path=${relPath ?: "-"} ${result.note}",
                    )
                    DumpEntry(id, relPath, result.note)
                }
                val manifest = buildString {
                    if (entries.isEmpty()) {
                        appendLine("no active widgets")
                    } else {
                        entries.forEach { e ->
                            appendLine(
                                "widget=${e.widgetId} status=${if (e.pngPath != null) "ok" else "missing"} " +
                                    "path=${e.pngPath ?: "-"} ${e.note}",
                            )
                        }
                    }
                }
                File(outDir, MANIFEST_NAME).writeText(manifest)
                Log.i(TAG, "DUMP_WIDGETS done count=${entries.size} ok=${entries.count { it.pngPath != null }}")
                entries
            }
        }
    }
}
