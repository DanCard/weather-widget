package com.weatherwidget.shared.stats

import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDate
import java.util.Locale

@Category(ShortDuration::class)
class RainAccuracyTableTest {

    private fun report(scores: List<RainSourceScore>) = RainAccuracyReport(
        scores = scores,
        days = emptyList(),
        comparisons = emptyMap(),
        firstDate = LocalDate.of(2026, 11, 8),
        lastDate = LocalDate.of(2026, 12, 7),
    )

    @Test
    fun `cells format ranked, too-few-rain-days, and no-scored-days rows`() {
        val originalLocale = Locale.getDefault()
        Locale.setDefault(Locale.US)
        try {
            val r = report(
                listOf(
                    RainSourceScore(
                        source = WeatherSource.OPEN_METEO,
                        countedDays = 20,
                        rainDays = 10,
                        meanAbsErrorMm = 2.54f, // 0.10in
                        biasMm = 0.508f, // +0.02in (wet)
                        hitRate = 0.85f,
                    ),
                    RainSourceScore(
                        source = WeatherSource.NWS,
                        countedDays = 18,
                        rainDays = 8,
                        meanAbsErrorMm = 5.08f, // 0.20in
                        biasMm = 0f, // even
                        hitRate = 0.78f,
                    ),
                    RainSourceScore(
                        source = WeatherSource.WEATHER_API,
                        countedDays = 10,
                        rainDays = 2, // < MIN_RAIN_DAYS
                        meanAbsErrorMm = null,
                        biasMm = null,
                        hitRate = 0.90f,
                    ),
                    RainSourceScore(
                        source = WeatherSource.SILURIAN,
                        countedDays = 0,
                        rainDays = 0,
                        meanAbsErrorMm = null,
                        biasMm = null,
                        hitRate = null,
                    ),
                ),
            )

            val rows = RainAccuracyTable.rows(r)
            assertEquals(4, rows.size)

            val meteo = RainAccuracyTable.cells(rows[0]).values()
            assertEquals("1", meteo[0])
            assertEquals("Meteo", meteo[1])
            assertEquals(".1in", meteo[2])
            assertEquals("+.02in", meteo[3])
            assertEquals("85%", meteo[4])
            assertEquals("10", meteo[5])

            val nws = RainAccuracyTable.cells(rows[1]).values()
            assertEquals("2", nws[0])
            assertEquals("NWS", nws[1])
            assertEquals("0", nws[3])

            val wapi = RainAccuracyTable.cells(rows[2]).values()
            assertEquals(listOf("—", "WAPI", "—", "—", "90%", "2"), wapi)

            val silur = RainAccuracyTable.cells(rows[3]).values()
            assertEquals(listOf("—", "Silur", "—", "—", "—", "—"), silur)
        } finally {
            Locale.setDefault(originalLocale)
        }
    }

    @Test
    fun `rows is empty when no source has counted days`() {
        val r = report(
            listOf(
                RainSourceScore(WeatherSource.NWS, countedDays = 0, rainDays = 0, null, null, null),
            ),
        )
        assertTrue(RainAccuracyTable.rows(r).isEmpty())
    }

    @Test
    fun `layout sums to tableWidth for both roomy and narrow widths`() {
        val headers = listOf("#", "Source", "±Err", "Bias", "Hit", "Days")
        val cells = listOf(
            RainAccuracyTable.Cells("1", "Meteo", ".077in", "+.02in", "80%", "15"),
            RainAccuracyTable.Cells("2", "Tmrw", ".082in", "−.041in", "89%", "11"),
        )
        val roomy = RainAccuracyTable.layout(400f, headers, cells) { t, _ -> t.length * 10f }
        assertEquals(6, roomy.widths.size)
        assertEquals(400f, roomy.widths.sum(), 0.01f)
        // Rank column keeps a modest gap next to Source rather than taking an equal 1/5 share of wide slack.
        assertTrue(roomy.widths[0] < roomy.widths[2])

        val narrow = RainAccuracyTable.layout(160f, headers, cells) { t, _ -> t.length * 10f }
        assertEquals(160f, narrow.widths.sum(), 0.01f)
        assertTrue(narrow.widths.all { it > 0f })
    }
}
