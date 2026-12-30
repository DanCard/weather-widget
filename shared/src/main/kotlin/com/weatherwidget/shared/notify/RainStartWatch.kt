package com.weatherwidget.shared.notify

import com.weatherwidget.shared.observations.RainNow
import java.util.Locale

/**
 * Persisted state for the one-shot "notify once when rain starts" watch, shared by Android and
 * desktop (`plans/261230-rain-starting-one-shot-alert.md`).
 */
data class RainStartWatchState(
    val armed: Boolean = false,
    /**
     * True when the user armed the watch while qualifying rain was already falling. The watch holds
     * until a dry evaluation clears this flag so arming during an ongoing shower (or while a recent
     * wet station report is still on screen) does not immediately fire for the old rain.
     */
    val waitingForDry: Boolean = false,
) {
    companion object {
        val DISARMED = RainStartWatchState()
    }
}

/**
 * User-visible wording, supplied by the caller.
 *
 * `:shared` has no Android resources, so Android passes localized strings from `strings.xml` while
 * desktop takes the English defaults.
 */
data class RainStartWatchStrings(
    val title: String = "Rain starting",
    val levelLight: String = "Light rain",
    val levelRain: String = "Rain",
    val levelHeavy: String = "Heavy rain",
    /** `%1$s` = intensity label (e.g. "Light rain"), `%2$s` = uppercased station id (e.g. "KNUQ"). */
    val bodyStationFormat: String = "%1\$s at %2\$s",
    /** `%1$s` = intensity label (e.g. "Rain"). */
    val bodyRadarFormat: String = "%1\$s on radar",
    /** `%1$s` = intensity label (e.g. "Rain"). */
    val bodyTomorrowFormat: String = "%1\$s (Tomorrow.io)",
)

sealed interface RainStartWatchDecision {
    /** Not armed. No notification, no state write. */
    data object Idle : RainStartWatchDecision

    /** Armed, but this evaluation does not advance or fire the watch. [reason] is for logs. */
    data class Hold(val reason: String) : RainStartWatchDecision

    /**
     * Was waiting for an ongoing rain event to end, and conditions are now dry: persist [state]
     * (`waitingForDry = false`) and keep watching for the next rain start.
     */
    data class DrySeen(val state: RainStartWatchState) : RainStartWatchDecision

    /** Rain started: persist [state] (disarmed) and post the notification. */
    data class Fire(
        val title: String,
        val body: String,
        val level: RainNow.Level,
        val state: RainStartWatchState,
    ) : RainStartWatchDecision
}

/**
 * Pure decision engine for the one-shot rain-starting alert, built directly on [RainNow.Verdict].
 *
 * Qualifying rain is [RainNow.Level.LIGHT] or stronger: nearest official station rain / drizzle /
 * measurable last-hour precip, NOAA radar teal/green or stronger, or Tomorrow.io 5-minute rain when
 * Tomorrow.io is displayed. Weak blue [RainNow.Level.RADAR_TRACE] alone is ignored because it is
 * frequently virga or clutter without surface rain.
 */
object RainStartWatch {

    data class PrimeResult(
        val state: RainStartWatchState,
        val alreadyRaining: Boolean,
    )

    /** True for any live rain level stronger than an uncorroborated blue [RainNow.Level.RADAR_TRACE]. */
    fun isQualifyingRain(level: RainNow.Level?): Boolean =
        level != null && level != RainNow.Level.RADAR_TRACE

    /**
     * Computes the arm-time state from what is already on screen when the user turns the switch on.
     * Returns null when [state] is not armed.
     */
    fun primeOnArm(state: RainStartWatchState, verdict: RainNow.Verdict): PrimeResult? {
        if (!state.armed) return null
        val alreadyRaining = isQualifyingRain(verdict.level)
        return PrimeResult(
            state = state.copy(waitingForDry = alreadyRaining),
            alreadyRaining = alreadyRaining,
        )
    }

    fun evaluate(
        state: RainStartWatchState,
        verdict: RainNow.Verdict,
        strings: RainStartWatchStrings = RainStartWatchStrings(),
    ): RainStartWatchDecision {
        if (!state.armed) return RainStartWatchDecision.Idle

        val level = verdict.level
        val qualifying = isQualifyingRain(level)

        if (state.waitingForDry) {
            return if (qualifying) {
                RainStartWatchDecision.Hold("already_raining")
            } else {
                RainStartWatchDecision.DrySeen(state.copy(waitingForDry = false))
            }
        }

        if (!qualifying || level == null) {
            val reason = if (level == RainNow.Level.RADAR_TRACE) "radar_trace" else "dry"
            return RainStartWatchDecision.Hold(reason)
        }

        return RainStartWatchDecision.Fire(
            title = strings.title,
            body = formatBody(verdict, level, strings),
            level = level,
            state = RainStartWatchState.DISARMED,
        )
    }

    fun formatBody(
        verdict: RainNow.Verdict,
        level: RainNow.Level,
        strings: RainStartWatchStrings = RainStartWatchStrings(),
    ): String {
        val levelLabel = when (level) {
            RainNow.Level.LIGHT -> strings.levelLight
            RainNow.Level.RAINING -> strings.levelRain
            RainNow.Level.HEAVY -> strings.levelHeavy
            RainNow.Level.RADAR_TRACE -> strings.levelLight
        }
        val stationId = verdict.stationReading?.stationId?.trim()?.takeIf { it.isNotEmpty() }
        // Blue radar (verdict.radar == LIGHT) only contributes RADAR_TRACE to verdict.level, so it
        // must never be credited as the qualifying radar trigger.
        val effectiveRadar = verdict.radar?.takeIf { it != RainNow.Level.LIGHT }

        return when {
            verdict.station != null && verdict.station >= level && stationId != null ->
                String.format(
                    Locale.getDefault(),
                    strings.bodyStationFormat,
                    levelLabel,
                    stationId.uppercase(Locale.ROOT),
                )
            effectiveRadar != null && effectiveRadar >= level ->
                String.format(Locale.getDefault(), strings.bodyRadarFormat, levelLabel)
            verdict.tomorrow != null && verdict.tomorrow >= level ->
                String.format(Locale.getDefault(), strings.bodyTomorrowFormat, levelLabel)
            stationId != null ->
                String.format(
                    Locale.getDefault(),
                    strings.bodyStationFormat,
                    levelLabel,
                    stationId.uppercase(Locale.ROOT),
                )
            effectiveRadar != null ->
                String.format(Locale.getDefault(), strings.bodyRadarFormat, levelLabel)
            verdict.tomorrow != null ->
                String.format(Locale.getDefault(), strings.bodyTomorrowFormat, levelLabel)
            else -> levelLabel
        }
    }
}
