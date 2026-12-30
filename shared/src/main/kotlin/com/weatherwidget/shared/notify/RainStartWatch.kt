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
        val details: String = "",
    ) : RainStartWatchDecision
}

/**
 * Pure decision engine for the one-shot rain-starting alert, built directly on [RainNow.Verdict].
 *
 * Qualifying rain requires active precipitation: nearest official station actively reporting
 * falling rain or drizzle (`-RA`/`DZ`/`RA`/`+RA`/etc. — past-hour `Pxxxx` tipping-bucket
 * accumulations with `wx=none` are ignored to avoid windy/residual false alarms like Fold 7
 * 2026-12-30 12:55 KNUQ `FEW025 RMK AO2 P0001`), NOAA radar teal/green or stronger, or Tomorrow.io
 * 5-minute rain when Tomorrow.io is displayed. Weak blue [RainNow.Level.RADAR_TRACE] alone is also
 * ignored because it is frequently virga or clutter without surface rain.
 */
object RainStartWatch {

    data class PrimeResult(
        val state: RainStartWatchState,
        val alreadyRaining: Boolean,
    )

    /** True for any live rain level stronger than an uncorroborated blue [RainNow.Level.RADAR_TRACE]. */
    fun isQualifyingRain(level: RainNow.Level?): Boolean =
        level != null && level != RainNow.Level.RADAR_TRACE

    private fun stationFallingLevel(verdict: RainNow.Verdict): RainNow.Level? =
        verdict.stationReading?.let(RainNow::stationFallingLevel)

    private fun effectiveRadarLevel(verdict: RainNow.Verdict): RainNow.Level? =
        verdict.radar?.takeIf { it != RainNow.Level.LIGHT }

    /**
     * Strongest qualifying active rain level in [verdict], or null when only dry, blue radar trace,
     * or a past-hour gauge-only station accumulation (`wx=none` + `Pxxxx`) is present.
     */
    fun qualifyingLevel(verdict: RainNow.Verdict): RainNow.Level? =
        listOfNotNull(
            stationFallingLevel(verdict),
            effectiveRadarLevel(verdict),
            verdict.tomorrow,
        ).maxOrNull()?.takeIf(::isQualifyingRain)

    /**
     * Computes the arm-time state from what is already on screen when the user turns the switch on.
     * Returns null when [state] is not armed.
     */
    fun primeOnArm(state: RainStartWatchState, verdict: RainNow.Verdict): PrimeResult? {
        if (!state.armed) return null
        val alreadyRaining = qualifyingLevel(verdict) != null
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

        val level = qualifyingLevel(verdict)

        if (state.waitingForDry) {
            return if (level != null) {
                RainStartWatchDecision.Hold("already_raining")
            } else {
                RainStartWatchDecision.DrySeen(state.copy(waitingForDry = false))
            }
        }

        if (level == null) {
            val reason = when {
                verdict.station != null && stationFallingLevel(verdict) == null -> "station_hourly_amount_only"
                verdict.level == RainNow.Level.RADAR_TRACE -> "radar_trace"
                else -> "dry"
            }
            return RainStartWatchDecision.Hold(reason)
        }

        return RainStartWatchDecision.Fire(
            title = strings.title,
            body = formatBody(verdict, level, strings),
            level = level,
            state = RainStartWatchState.DISARMED,
            details = formatDetails(verdict),
        )
    }

    /**
     * Compact detection breakdown for the desktop dismissible banner, summarizing the station,
     * radar, and Tomorrow.io inputs that produced [verdict] (e.g.
     * `KNUQ (3.8 km): -RA · Radar: clear` or `Radar: raining (6 drops) · KNUQ (3.8 km): dry`).
     */
    fun formatDetails(verdict: RainNow.Verdict): String {
        val parts = mutableListOf<String>()
        val stationFalling = stationFallingLevel(verdict)
        val effectiveRadar = effectiveRadarLevel(verdict)

        val stationPart = verdict.stationReading?.let { reading ->
            val id = reading.stationId.trim().uppercase(Locale.ROOT)
            if (id.isEmpty()) return@let null
            val dist = String.format(Locale.US, "%.1f km", reading.distanceKm)
            val status = if (stationFalling != null) {
                val metarWx = reading.rawMetar?.takeIf { it.isNotBlank() }
                    ?.let(com.weatherwidget.shared.observations.MetarDecoder::decode)
                    ?.presentWeather
                    ?.filterNot { it.startsWith("VC") }
                    ?.takeIf { it.isNotEmpty() }
                    ?.joinToString(" ")
                metarWx ?: reading.condition.trim().ifEmpty { stationFalling.name.lowercase(Locale.ROOT) }
            } else {
                "dry"
            }
            "$id ($dist): $status"
        }

        val radarPart = verdict.radarSample?.let {
            val radarLabel = when (verdict.radar) {
                RainNow.Level.HEAVY -> "heavy"
                RainNow.Level.RAINING -> "raining"
                RainNow.Level.LIGHT, RainNow.Level.RADAR_TRACE -> "trace"
                null -> "clear"
            }
            val drops = verdict.radarDrops
            if (drops != null && drops > 0) {
                val unit = if (drops == 1) "drop" else "drops"
                "Radar: $radarLabel ($drops $unit)"
            } else {
                "Radar: $radarLabel"
            }
        }

        val tomorrowPart = if (verdict.tomorrow != null && verdict.tomorrowReading != null) {
            "Tomorrow.io: ${verdict.tomorrowReading.condition.trim()}"
        } else {
            null
        }

        // Put the triggering source first so the most relevant evidence leads the line.
        val radarTriggeredFirst = effectiveRadar != null && (stationFalling == null || effectiveRadar > stationFalling)
        if (radarTriggeredFirst) {
            radarPart?.let(parts::add)
            stationPart?.let(parts::add)
            tomorrowPart?.let(parts::add)
        } else {
            stationPart?.let(parts::add)
            radarPart?.let(parts::add)
            tomorrowPart?.let(parts::add)
        }
        return parts.joinToString(" · ")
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
        val stationFalling = stationFallingLevel(verdict)
        // Blue radar (verdict.radar == LIGHT) only contributes RADAR_TRACE to verdict.level, so it
        // must never be credited as the qualifying radar trigger.
        val effectiveRadar = effectiveRadarLevel(verdict)

        return when {
            stationFalling != null && stationFalling >= level && stationId != null ->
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
            stationFalling != null && stationId != null ->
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
