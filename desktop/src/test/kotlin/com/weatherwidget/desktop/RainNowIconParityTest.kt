package com.weatherwidget.desktop

import com.weatherwidget.shared.util.WeatherConditionResolver
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.io.File

/**
 * The rain-now icons `ic_weather_rain_now_1` … `_14` exist twice, in `app/src/main/res/drawable/`
 * (Android) and `desktop/src/main/resources/drawable/` (Compose), both written by
 * `scripts/generate-rain-now-icons.py`: the copies must stay byte-identical, icon N must draw N
 * teardrops, and every teardrop must sit inside the 24×24 viewport (the old 14-dot heavy icon clipped
 * its right column; plans/261203-light-rain-teardrops.md, plans/261203-radar-gradient-drop-count.md).
 */
@Category(ShortDuration::class)
class RainNowIconParityTest {
    private val names = WeatherConditionResolver.RAIN_NOW_ICONS

    private val repoRoot: File = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
        .first { File(it, "settings.gradle.kts").isFile }

    private fun pathData(file: File): String =
        Regex("android:pathData=\"([^\"]*)\"").find(file.readText())!!.groupValues[1]

    @Test
    fun `app and desktop rain-now icons are byte-identical`() {
        for (name in names) {
            val app = File(repoRoot, "app/src/main/res/drawable/$name.xml")
            val desktop = File(repoRoot, "desktop/src/main/resources/drawable/$name.xml")
            println("parity $name app=${app.length()}B desktop=${desktop.length()}B")
            assertArrayEquals("$name differs between app and desktop", app.readBytes(), desktop.readBytes())
        }
    }

    /**
     * Teardrops are `M tip L side A r,r 0 1,1 side Z` with absolute coordinates: the tip, both tangent
     * points, and the round bottom (the arc's lowest point and its full width) must be inside 0..24.
     */
    @Test
    fun `every teardrop sits inside the 24x24 viewport`() {
        val drop = Regex("""M([\d.]+),([\d.]+)L([\d.]+),([\d.]+)A([\d.]+),[\d.]+ 0 1,1 ([\d.]+),([\d.]+)Z""")
        // Icon 1 is the trace drop, drawn with curves; 2–14 are generated straight-sided teardrops.
        val expectedCounts = (2..14).associateBy { WeatherConditionResolver.rainNowIconName(it) }
        for ((name, count) in expectedCounts) {
            val data = pathData(File(repoRoot, "app/src/main/res/drawable/$name.xml"))
            val drops = drop.findAll(data).toList()
            assertEquals("$name teardrop count", count, drops.size)
            assertEquals("$name path is only teardrops", data, drops.joinToString("") { it.value })
            for (m in drops) {
                val (tipX, tipY, rightX, sideY, r, leftX) = m.destructured
                val radius = r.toFloat()
                val centreX = (rightX.toFloat() + leftX.toFloat()) / 2
                // The bottom circle's centre is below the tangent points by sqrt(r² − halfChord²).
                val halfChord = (rightX.toFloat() - leftX.toFloat()) / 2
                val centreY = sideY.toFloat() + kotlin.math.sqrt(radius * radius - halfChord * halfChord)
                val box = listOf(centreX - radius, tipY.toFloat(), centreX + radius, centreY + radius)
                println("$name drop tip=($tipX,$tipY) r=$r box=${box.joinToString { "%.2f".format(it) }}")
                assertTrue("$name drop at $tipX,$tipY leaves the viewport: $box", box.all { it in 0f..24f })
            }
        }
    }
}
