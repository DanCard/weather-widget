package com.weatherwidget.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import com.weatherwidget.data.remote.QuotaScope
import com.weatherwidget.shared.util.RefreshNotice
import com.weatherwidget.shared.util.RefreshOutcome
import com.weatherwidget.shared.util.RefreshNotice.Kind
import com.weatherwidget.shared.util.RefreshNotice.NotQueued
import com.weatherwidget.shared.util.RefreshNotice.Queued
import com.weatherwidget.shared.util.RefreshNotice.Reason
import com.weatherwidget.test.category.MediumDuration
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.experimental.categories.Category

/**
 * The desktop's two-second refresh toast: [RefreshNoticeState] (gate, surfaces, expiry, log rows), the
 * source-cycle decision it shares with the daemon, and the pill in a window.
 * plans/261015-refresh-queued-toast-all-surfaces.md
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Category(MediumDuration::class)
class RefreshNoticeStateTest {
    @get:Rule
    val compose = createComposeRule()

    private var nowMs = 1_000_000L
    private val logged = mutableListOf<String>()
    private val state = RefreshNoticeState(log = { logged += it }, clock = { nowMs }, formatTime = { "T$it" })

    @Test
    fun `a notice shows on its own surface only and is logged`() {
        state.show(Queued(Kind.FORECAST), RefreshNoticeSurface.SETTINGS, "settings")

        assertEquals("Forecast refresh queued", state.textFor(RefreshNoticeSurface.SETTINGS))
        assertNull(state.textFor(RefreshNoticeSurface.POPUP))
        assertEquals(listOf("origin=settings queued=FORECAST shown"), logged)
    }

    @Test
    fun `rate limited notice displays formatted message on desktop surface`() {
        state.show(
            NotQueued(Reason.RATE_LIMITED, elapsedMinutes = 3, remainingMinutes = 7),
            RefreshNoticeSurface.SETTINGS,
            "settings",
        )

        assertEquals(
            "Not doing because last refresh was 3 minutes ago, and wait another 7 minutes before asking for a refresh",
            state.textFor(RefreshNoticeSurface.SETTINGS),
        )
        assertEquals(
            listOf("origin=settings none=RATE_LIMITED elapsedMin=3 waitMin=7 shown"),
            logged,
        )
    }

    @Test
    fun `rate limited notice with sourceName logs source`() {
        state.show(
            NotQueued(Reason.RATE_LIMITED, sourceName = "NWS", elapsedMinutes = 0, remainingMinutes = 10),
            RefreshNoticeSurface.COMPARISON,
            "history",
        )

        assertEquals(
            "Not doing because last refresh was 0 minutes ago, and wait another 10 minutes before asking for a refresh",
            state.textFor(RefreshNoticeSurface.COMPARISON),
        )
        assertEquals(
            listOf("origin=history none=RATE_LIMITED source=NWS elapsedMin=0 waitMin=10 shown"),
            logged,
        )
    }

    @Test
    fun `a second notice within four seconds is suppressed and logged`() {
        state.show(Queued(Kind.OBSERVATIONS), RefreshNoticeSurface.CURRENT_OBSERVATIONS, "observations")
        nowMs += 500L
        state.show(NotQueued(Reason.IN_PROGRESS), RefreshNoticeSurface.CURRENT_OBSERVATIONS, "observations")

        assertEquals("Observations refresh queued", state.textFor(RefreshNoticeSurface.CURRENT_OBSERVATIONS))
        assertEquals("origin=observations none=IN_PROGRESS suppressed", logged.last())

        nowMs += RefreshNotice.DURATION_MS
        state.show(NotQueued(Reason.IN_PROGRESS), RefreshNoticeSurface.CURRENT_OBSERVATIONS, "observations")
        assertEquals("Refresh already in progress", state.textFor(RefreshNoticeSurface.CURRENT_OBSERVATIONS))
    }

    @Test
    fun `a notice clears at exactly four seconds`() = runTest {
        state.show(Queued(Kind.FORECAST), RefreshNoticeSurface.COMPARISON, "history")
        launch { state.expire(state.current!!) }

        advanceTimeBy(RefreshNotice.DURATION_MS - 1)
        runCurrent()
        assertEquals("Forecast refresh queued", state.textFor(RefreshNoticeSurface.COMPARISON))
        advanceTimeBy(1)
        runCurrent()
        assertNull(state.current)
    }

    @Test
    fun `an older expiry never clears a newer notice`() = runTest {
        state.show(Queued(Kind.FORECAST), RefreshNoticeSurface.COMPARISON, "history")
        val first = state.current!!
        nowMs += RefreshNotice.DURATION_MS
        state.show(Queued(Kind.OBSERVATIONS), RefreshNoticeSurface.CURRENT_OBSERVATIONS, "observations")

        launch { state.expire(first) }
        advanceTimeBy(RefreshNotice.DURATION_MS + 1)
        runCurrent()

        assertEquals("Observations refresh queued", state.textFor(RefreshNoticeSurface.CURRENT_OBSERVATIONS))
    }

    @Test
    fun `refresh origins map to their window`() {
        assertEquals(RefreshNoticeSurface.SETTINGS, refreshNoticeSurface("settings"))
        assertEquals(RefreshNoticeSurface.COMPARISON, refreshNoticeSurface("history"))
        assertEquals(RefreshNoticeSurface.CURRENT_OBSERVATIONS, refreshNoticeSurface("observations"))
    }

    @Test
    fun `the pill shows the window's notice and nothing for other windows`() {
        state.show(NotQueued(Reason.IN_PROGRESS), RefreshNoticeSurface.SETTINGS, "settings")
        compose.setContent {
            CompositionLocalProvider(LocalRefreshNotice provides state) {
                Box {
                    RefreshNoticePill(RefreshNoticeSurface.SETTINGS)
                    RefreshNoticePill(RefreshNoticeSurface.COMPARISON)
                }
            }
        }

        compose.onNodeWithText("Refresh already in progress").assertIsDisplayed()
        compose.onNodeWithTag("refresh_notice_settings").assertIsDisplayed()
        compose.onNodeWithTag("refresh_notice_comparison").assertDoesNotExist()
    }

    @Test
    fun `every surface a notice can target has a pill that draws it`() {
        // The popup's notices logged "shown" with nothing on screen until 2026-11-01.
        val sources = java.io.File("src/main/kotlin").walkTopDown().filter { it.extension == "kt" }.map { it.readText() }.joinToString("\n")
        RefreshNoticeSurface.entries.forEach { surface ->
            assertEquals(surface.name, true, sources.contains("RefreshNoticePill(RefreshNoticeSurface.${surface.name}"))
        }
    }

    @Test
    fun `settings refresh data ends without naming a source, since it covers them all`() {
        state.showAllSourcesOutcome(RefreshOutcome.Refreshed, RefreshNoticeSurface.SETTINGS, "settings")
        assertEquals("Refresh complete", state.textFor(RefreshNoticeSurface.SETTINGS))
        assertEquals("origin=settings done=Refreshed shown", logged.last())

        state.showAllSourcesOutcome(RefreshOutcome.Failed(), RefreshNoticeSurface.SETTINGS, "settings")
        assertEquals("Refresh failed", state.textFor(RefreshNoticeSurface.SETTINGS))
    }

    @Test
    fun `a refresh outcome replaces the queued notice inside the window and restarts it`() {
        state.show(Queued(Kind.FORECAST), RefreshNoticeSurface.COMPARISON, "history")
        nowMs += 500
        state.showOutcome(
            RefreshOutcome.Refused(QuotaScope.HOURLY_FORECAST, 42L),
            "Google",
            RefreshNoticeSurface.COMPARISON,
            "history",
        )

        assertEquals(
            "Google refreshed · Hourly forecast quota used · resets T42",
            state.textFor(RefreshNoticeSurface.COMPARISON),
        )
        assertEquals("origin=history done=Refused refused=HOURLY_FORECAST until=42 shown", logged.last())

        // The four seconds restart at the outcome: a notice 3.9 s later is still suppressed.
        nowMs += RefreshNotice.DURATION_MS - 100
        state.show(Queued(Kind.FORECAST), RefreshNoticeSurface.COMPARISON, "history")
        assertEquals(true, logged.last().endsWith("suppressed"))
    }

    // --- A source's notice shows only while that source is displayed (SourceBanner;
    // plans/261128-source-banners-follow-displayed-source.md). Emulator 2026-11-28: "Silur refreshed" sat over NWS.

    @Test
    fun `a source's notice is held back while another source is displayed`() {
        state.showOutcome(RefreshOutcome.Refreshed, "Silur", RefreshNoticeSurface.POPUP, "source_switch", ownerSourceId = "SILURIAN")

        assertEquals("Silur refreshed", state.textFor(RefreshNoticeSurface.POPUP, "SILURIAN"))
        assertNull(state.textFor(RefreshNoticeSurface.POPUP, "NWS"))
        assertEquals("no displayed source given: unfiltered", "Silur refreshed", state.textFor(RefreshNoticeSurface.POPUP))
    }

    @Test
    fun `an all-sources notice shows under any source`() {
        state.showAllSourcesOutcome(RefreshOutcome.Refreshed, RefreshNoticeSurface.POPUP, "settings")

        assertEquals("Refresh complete", state.textFor(RefreshNoticeSurface.POPUP, "NWS"))
    }

    @Test
    fun `the popup pill drops the old source's notice when the source switches`() {
        var displayed by androidx.compose.runtime.mutableStateOf("SILURIAN")
        compose.setContent {
            CompositionLocalProvider(LocalRefreshNotice provides state) {
                Box { RefreshNoticePill(RefreshNoticeSurface.POPUP, displayedSourceId = displayed) }
            }
        }
        compose.runOnIdle {
            state.showOutcome(RefreshOutcome.Refreshed, "Silur", RefreshNoticeSurface.POPUP, "source_switch", ownerSourceId = "SILURIAN")
        }
        compose.onNodeWithText("Silur refreshed").assertIsDisplayed()

        compose.runOnIdle { displayed = "NWS" }
        println("pill after switch to NWS: text=${state.textFor(RefreshNoticeSurface.POPUP, "NWS")}")

        compose.onNodeWithTag("refresh_notice_popup").assertDoesNotExist()
    }
}
