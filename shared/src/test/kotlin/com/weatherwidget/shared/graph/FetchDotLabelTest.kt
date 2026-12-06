package com.weatherwidget.shared.graph

import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.experimental.categories.Category
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale

@Category(ShortDuration::class)
class FetchDotLabelTest {

    private val zone = ZoneId.of("America/Los_Angeles")

    private fun ms(hour: Int, minute: Int, second: Int = 0): Long =
        LocalDateTime.of(2026, 12, 6, hour, minute, second).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun `minutes under an hour format as Nm`() {
        assertEquals("17m", FetchDotLabel.formatAgeLabel(17, spanHours = 4))
        assertEquals("0m", FetchDotLabel.formatAgeLabel(0, spanHours = 4))
    }

    @Test
    fun `whole hours omit the minutes part`() {
        assertEquals("1h", FetchDotLabel.formatAgeLabel(60, spanHours = 4))
        assertEquals("2h", FetchDotLabel.formatAgeLabel(120, spanHours = 4))
    }

    @Test
    fun `hours with remainder show both parts`() {
        assertEquals("1h 5m", FetchDotLabel.formatAgeLabel(65, spanHours = 4))
        assertEquals("3h 1m", FetchDotLabel.formatAgeLabel(181, spanHours = 4))
    }

    @Test
    fun `wide window past the max span suppresses the label`() {
        assertNull(FetchDotLabel.formatAgeLabel(17, spanHours = 13))
        assertEquals("17m", FetchDotLabel.formatAgeLabel(17, spanHours = 12)) // boundary is inclusive
    }

    @Test
    fun `negative age suppresses the label`() {
        assertNull(FetchDotLabel.formatAgeLabel(-1, spanHours = 4))
    }

    @Test
    fun `ageDetails computes clock times, fetched time, and deduplicated stations`() {
        val details = FetchDotLabel.ageDetails(
            observedAtMs = ms(10, 20),
            nowMs = ms(10, 40),
            newestStations = listOf("KSJC", " ", "KNUQ", "KSJC"),
            fetchedAtMs = ms(10, 36),
            zoneId = zone,
            locale = Locale.US,
        )!!
        assertEquals(20L, details.ageMinutes)
        assertEquals("20m", details.ageLabel)
        assertEquals("10:40 am", details.nowTimeText)
        assertEquals("10:20 am", details.observedTimeText)
        assertEquals("10:36 am", details.fetchedTimeText)
        assertEquals(listOf("KSJC", "KNUQ"), details.newestStations)
    }

    @Test
    fun `ageDetails omits fetchedTimeText when fetchedAtMs is null or non-positive`() {
        assertNull(
            FetchDotLabel.ageDetails(
                observedAtMs = ms(10, 20),
                nowMs = ms(10, 40),
                fetchedAtMs = null,
                zoneId = zone,
                locale = Locale.US,
            )!!.fetchedTimeText,
        )
        assertNull(
            FetchDotLabel.ageDetails(
                observedAtMs = ms(10, 20),
                nowMs = ms(10, 40),
                fetchedAtMs = 0L,
                zoneId = zone,
                locale = Locale.US,
            )!!.fetchedTimeText,
        )
    }

    @Test
    fun `ageDetails handles zero minutes and multi-hour ages`() {
        val zero = FetchDotLabel.ageDetails(
            observedAtMs = ms(10, 40),
            nowMs = ms(10, 40),
            zoneId = zone,
            locale = Locale.US,
        )!!
        assertEquals(0L, zero.ageMinutes)
        assertEquals("0m", zero.ageLabel)

        val hourPlus = FetchDotLabel.ageDetails(
            observedAtMs = ms(9, 35),
            nowMs = ms(10, 40),
            zoneId = zone,
            locale = Locale.US,
        )!!
        assertEquals(65L, hourPlus.ageMinutes)
        assertEquals("1h 5m", hourPlus.ageLabel)
        assertEquals("9:35 am", hourPlus.observedTimeText)
    }

    @Test
    fun `ageDetails includes seconds when sub-minute truncation differs from whole-minute subtraction`() {
        val details = FetchDotLabel.ageDetails(
            observedAtMs = ms(10, 35, 40),
            nowMs = ms(10, 47, 10),
            zoneId = zone,
            locale = Locale.US,
        )!!
        assertEquals(11L, details.ageMinutes)
        assertEquals("11m", details.ageLabel)
        assertEquals("10:47:10 am", details.nowTimeText)
        assertEquals("10:35:40 am", details.observedTimeText)
    }

    @Test
    fun `ageDetails returns null for future or non-positive timestamps`() {
        assertNull(FetchDotLabel.ageDetails(observedAtMs = ms(10, 45), nowMs = ms(10, 40), zoneId = zone, locale = Locale.US))
        assertNull(FetchDotLabel.ageDetails(observedAtMs = 0L, nowMs = ms(10, 40), zoneId = zone, locale = Locale.US))
    }
}
