package com.weatherwidget.shared.util

import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import java.io.ByteArrayOutputStream
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.zip.ZipInputStream

@Category(ShortDuration::class)
class BugReportLogsTest {
    private val zone = ZoneId.of("America/Phoenix")
    private val now = ZonedDateTime.of(2026, 11, 21, 21, 10, 0, 0, zone).toInstant().toEpochMilli()
    private val hour = 60 * 60 * 1000L

    private fun row(hoursAgo: Double, tag: String, level: String = "DEBUG", msg: String = "m") =
        BugReportLogs.Row((now - hoursAgo * hour).toLong(), level, tag, msg)

    @Test
    fun recentWindowKeepsEverythingAndOlderKeepsOnlyKeyEvents() {
        val rows = listOf(
            row(0.1, "SNAPSHOT_SKIP"),
            row(1.9, "WIDGET_PAINT"),
            row(2.1, "SNAPSHOT_SKIP"),
            row(5.0, "SYNC_CANCELLED", "INFO"),
            row(10.0, "FETCH_METEO_FAIL", "WARN"),
            row(30.0, HeaderFit.LOG_TAG, "INFO"),
            row(71.0, "CONFIG"),
            row(73.0, "SYNC_CANCELLED", "INFO"),
            row(80.0, "ANYTHING", "ERROR"),
        )
        val selected = BugReportLogs.select(rows, now)
        println("BugReportLogsTest selected: ${selected.map { "${it.part.label}:${it.row.tag}" }}")

        assertEquals(
            listOf("CONFIG", HeaderFit.LOG_TAG, "FETCH_METEO_FAIL", "SYNC_CANCELLED", "WIDGET_PAINT", "SNAPSHOT_SKIP"),
            selected.map { it.row.tag },
        )
        assertEquals("oldest first", selected.map { it.row.epochMs }.sorted(), selected.map { it.row.epochMs })
        assertTrue(selected.takeLast(2).all { it.part == BugReportLogs.Part.RECENT })
        assertTrue(selected.dropLast(2).all { it.part == BugReportLogs.Part.KEY })
    }

    @Test
    fun keyEventInRecentWindowIsLabelledRecent() {
        val selected = BugReportLogs.select(listOf(row(0.5, "SYNC_CANCELLED", "WARN")), now)
        assertEquals(BugReportLogs.Part.RECENT, selected.single().part)
    }

    @Test
    fun tsvEscapesSeparatorsSoEveryRowIsOneLine() {
        val tricky = row(0.0, "T", msg = "a\tb\nc\r\\d ünï")
        val line = BugReportLogs.tsvLine(BugReportLogs.Selected(tricky, BugReportLogs.Part.RECENT), zone)
        println("BugReportLogsTest tsv line: $line")
        assertFalse(line.contains('\n'))
        assertFalse(line.contains('\r'))
        assertEquals(6, line.split('\t').size)
        assertEquals("a\\tb\\nc\\r\\\\d ünï", line.split('\t')[5])
        assertEquals("2026-11-21 21:10:00.000", line.split('\t')[1])
        assertEquals("recent", line.split('\t')[2])
    }

    @Test
    fun tsvStartsWithHeader() {
        val tsv = BugReportLogs.tsv(emptyList(), zone)
        assertEquals(BugReportLogs.TSV_HEADER + "\n", tsv)
    }

    @Test
    fun tapLinesAreNewestLastAndFitMailWidth() {
        val rows = (1..15).map { row(it / 100.0, "INTERACTION_E2E", msg = "action=ACTION_SHOW_TOAST widget=12 " + "x".repeat(it * 8)) } +
            row(0.0, "SNAPSHOT_SKIP")
        val lines = BugReportLogs.tapLines(BugReportLogs.select(rows, now), zone)
        println("BugReportLogsTest tap lines:\n${lines.joinToString("\n")}")
        assertEquals(10, lines.size)
        assertTrue(lines.all { it.length <= 76 })
        assertTrue(lines.none { it.contains("SNAPSHOT_SKIP") })
        assertTrue("newest last", lines.last().startsWith("21:09:"))
    }

    @Test
    fun subjectCarriesShortDescriptionAndVersion() {
        assertEquals(
            "Weather widget bug report: back button doesn't work (26111801)",
            BugReportFormat.subject("back button doesn't work\nmore detail", "26111801"),
        )
        val long = BugReportFormat.subject("header buttons are missing in hourly graph after resizing", "1")
        assertTrue(long.startsWith("Weather widget bug report: header buttons are missing in hour"))
        assertTrue(long.endsWith("… (1)"))
        assertEquals("Weather widget bug report (1)", BugReportFormat.subject("  \n ", "1"))
    }

    @Test
    fun zipHoldsEntriesInOrder() {
        val out = ByteArrayOutputStream()
        val names = BugReportZip.write(
            out,
            listOf(
                BugReportZip.Entry.Bytes(BugReportZip.SUMMARY, "s".toByteArray()),
                BugReportZip.Entry.Bytes(BugReportZip.LOGS, "l".toByteArray()),
            ),
        )
        val read = mutableListOf<Pair<String, String>>()
        ZipInputStream(out.toByteArray().inputStream()).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                read += e.name to zip.readBytes().decodeToString()
            }
        }
        assertEquals(listOf("summary.txt", "logs.tsv"), names)
        assertEquals(listOf("summary.txt" to "s", "logs.tsv" to "l"), read)
        assertEquals(
            "weather-widget-report-20261121-211000.zip",
            BugReportZip.fileName(ZonedDateTime.of(2026, 11, 21, 21, 10, 0, 0, zone)),
        )
    }

    @Test
    fun tapLinesSkipKeyEventTapsOlderThanTheRecentWindow() {
        val rows = listOf(
            row(30.0, "SETTINGS_REFRESH", "INFO", "partition fetch=NWS"),
            row(0.5, "CLICK_DAILY", msg = "date=2026-11-21"),
        )
        val selected = BugReportLogs.select(rows, now)
        assertEquals("the old refresh is still attached as a key event", 2, selected.size)
        val lines = BugReportLogs.tapLines(selected, zone)
        println("BugReportLogsTest recent-only taps: $lines")
        assertEquals(listOf("20:40:00 CLICK_DAILY date=2026-11-21"), lines)
    }

    @Test
    fun settingsAndFullscreenOpenAppearInRecentTapsAndHeaderWrapIsKeyEvent() {
        val rows = listOf(
            row(30.0, BugReportFormat.TAG_HEADER_WRAP, "INFO", "surface=widget widget=383 issues=wrap(api_source=2L)"),
            row(0.2, BugReportFormat.TAG_FULLSCREEN_OPEN, "INFO", BugReportFormat.fullscreenOpenLog(392, "DAILY", "NWS")),
            row(0.1, BugReportFormat.TAG_SETTINGS_OPEN, "INFO", BugReportFormat.settingsOpenLog(BugReportFormat.ORIGIN_WIDGET, 392, "DAILY", "NWS")),
        )
        val selected = BugReportLogs.select(rows, now)
        println("BugReportLogsTest origin/wrap selected: ${selected.map { "${it.part.label}:${it.row.tag}:${it.row.message}" }}")
        assertEquals("30h HEADER_WRAP must be retained as key event", 3, selected.size)
        assertEquals(BugReportLogs.Part.KEY, selected.first().part)
        assertEquals(BugReportFormat.TAG_HEADER_WRAP, selected.first().row.tag)

        val taps = BugReportLogs.tapLines(selected, zone)
        println("BugReportLogsTest origin taps: $taps")
        assertEquals(2, taps.size)
        assertTrue(taps[0].contains("FULLSCREEN_OPEN widget=392 view=DAILY source=NWS"))
        assertTrue(taps[1].contains("SETTINGS_OPEN origin=widget widget=392 view=DAILY source=NWS"))
    }

    @Test
    fun openedFromLineAndHeaderWrapLogFormatClearly() {
        assertEquals(
            "Opened from: Widget #392 (DAILY, NWS)",
            BugReportFormat.openedFromLine(BugReportFormat.ORIGIN_WIDGET, 392, "DAILY", "NWS"),
        )
        assertEquals(
            "Opened from: Fullscreen (Widget #392, TEMPERATURE, NWS)",
            BugReportFormat.openedFromLine(BugReportFormat.ORIGIN_FULLSCREEN, 392, "TEMPERATURE", "NWS"),
        )
        assertEquals(
            "Opened from: Desktop (DAILY, NWS)",
            BugReportFormat.openedFromLine(BugReportFormat.ORIGIN_DESKTOP, view = "DAILY", source = "NWS"),
        )
        assertEquals(
            "Opened from: Launcher / unknown",
            BugReportFormat.openedFromLine(null),
        )
        assertEquals(
            "surface=widget widget=383 view=TEMPERATURE widthDp=337 fontScale=1.15 issues=wrap(api_source=2L:\"NWS\")",
            BugReportFormat.headerWrapLog(
                surface = BugReportFormat.ORIGIN_WIDGET,
                widgetId = 383,
                view = "TEMPERATURE",
                widthDp = 337,
                fontScale = 1.15f,
                issues = listOf("wrap(api_source=2L:\"NWS\")"),
            ),
        )
    }
}
