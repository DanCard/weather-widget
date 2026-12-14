package com.weatherwidget.shared.ui

import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.experimental.categories.Category

@Category(ShortDuration::class)
class NoticePillTest {

    @Test
    fun `style tokens match canonical compact bottom-center pill spec`() {
        assertEquals(0xE6202124L, NoticePillStyle.BACKGROUND_ARGB)
        assertEquals(0xFFFFFFFFL, NoticePillStyle.TEXT_ARGB)
        assertEquals(20, NoticePillStyle.CORNER_RADIUS_DP)
        assertEquals(16, NoticePillStyle.MARGIN_HORIZONTAL_DP)
        assertEquals(16, NoticePillStyle.MARGIN_BOTTOM_DP)
        assertEquals(16, NoticePillStyle.PADDING_HORIZONTAL_DP)
        assertEquals(8, NoticePillStyle.PADDING_VERTICAL_DP)
        assertEquals(14, NoticePillStyle.TEXT_SIZE_SP)
        assertEquals(3, NoticePillStyle.MAX_LINES)
    }

    @Test
    fun `resolve returns null when all candidates are null or blank`() {
        assertNull(PopupNoticeSlot.resolve(null, null, null))
        assertNull(PopupNoticeSlot.resolve("", "   ", "\t"))
    }

    @Test
    fun `resolve prioritizes no-hourly over location or history over refresh notice`() {
        assertEquals(
            PopupNoticeSlot.Resolved("Fetching hourly forecast for Tue…", PopupNoticeSlot.Source.NO_HOURLY),
            PopupNoticeSlot.resolve(
                noHourlyMessage = "Fetching hourly forecast for Tue…",
                transientMessage = "Getting weather for Scottsdale…",
                refreshNoticeText = "NWS · Forecast refresh queued",
            ),
        )
        assertEquals(
            PopupNoticeSlot.Resolved("Getting weather for Scottsdale…", PopupNoticeSlot.Source.LOCATION_OR_HISTORY),
            PopupNoticeSlot.resolve(
                noHourlyMessage = null,
                transientMessage = "Getting weather for Scottsdale…",
                refreshNoticeText = "NWS · Forecast refresh queued",
            ),
        )
        assertEquals(
            PopupNoticeSlot.Resolved("NWS · Forecast refresh queued", PopupNoticeSlot.Source.REFRESH),
            PopupNoticeSlot.resolve(
                noHourlyMessage = null,
                transientMessage = null,
                refreshNoticeText = "NWS · Forecast refresh queued",
            ),
        )
    }

    @Test
    fun `resolve skips blank higher-priority strings and falls through`() {
        assertEquals(
            PopupNoticeSlot.Resolved("NWS refreshed", PopupNoticeSlot.Source.REFRESH),
            PopupNoticeSlot.resolve(
                noHourlyMessage = "  ",
                transientMessage = "",
                refreshNoticeText = "NWS refreshed",
            ),
        )
    }
}
