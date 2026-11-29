package com.weatherwidget.desktop

import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.experimental.categories.Category
import java.io.File

/**
 * Every desktop forecast fetch goes through [DaemonRuntime.runForecastSync], so `:shared`
 * ForecastSyncOrder decides its order and whether someone is looking is read when it runs
 * (plans/261128-uniform-forecast-sync.md). Before, six daemon call sites each called a different
 * repository method, and the desktop-only resume order never reached Android. A seventh path that calls
 * the repository's refresh directly fails here.
 */
@Category(ShortDuration::class)
class DesktopForecastFetchGuardTest {
    private val fetchCall = Regex("""\.(refresh|refreshWithOutcome)\(""")

    /** The repository defines them; the nowcast's `refresh(latitude, longitude)` is not a forecast fetch. */
    private val notCallers = setOf("DesktopWeatherRepository.kt")
    private val allowedLine = Regex("""NowcastFetcher""")

    @Test
    fun `forecast fetches run only inside runForecastSync`() {
        val root = listOf(
            File("src/main/kotlin/com/weatherwidget/desktop"),
            File("desktop/src/main/kotlin/com/weatherwidget/desktop"),
        ).firstOrNull { it.isDirectory }
        assertTrue("could not locate desktop sources from ${File(".").absolutePath}", root != null)

        var inside = 0
        val offenders = mutableListOf<String>()
        root!!.walkTopDown().filter { it.isFile && it.extension == "kt" && it.name !in notCallers }.forEach { file ->
            val lines = file.readLines()
            // runForecastSync, someoneLooking and refreshPaintFirst sit together in DaemonRuntime.
            val start = lines.indexOfFirst { "suspend fun runForecastSync(" in it }
            val end = if (start < 0) -1 else (start until lines.size).firstOrNull { "private var lastResumeKickMs" in lines[it] } ?: -1
            lines.forEachIndexed { i, line ->
                if (!fetchCall.containsMatchIn(line) || allowedLine.containsMatchIn(line)) return@forEachIndexed
                if (line.trimStart().startsWith("//") || line.trimStart().startsWith("*")) return@forEachIndexed
                if (i in start..end) inside++ else offenders += "${file.name}:${i + 1}: ${line.trim()}"
            }
        }
        println("fetch calls inside runForecastSync=$inside offenders=${offenders.size}")
        // Inline + paint-first; a rename must not make this pass vacuously.
        assertTrue("expected the entry point's own fetch calls, found $inside", inside >= 2)
        if (offenders.isNotEmpty()) {
            fail("Forecast fetch(es) outside DaemonRuntime.runForecastSync:\n" + offenders.joinToString("\n"))
        }
    }
}
