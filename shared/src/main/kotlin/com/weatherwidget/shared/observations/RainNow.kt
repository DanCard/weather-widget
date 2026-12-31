package com.weatherwidget.shared.observations

import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.StationType
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.remote.WeatherCodeMapper
import com.weatherwidget.shared.actuals.ObservedPrecip
import com.weatherwidget.shared.actuals.TomorrowIoActuals
import com.weatherwidget.shared.util.Log
import com.weatherwidget.shared.util.PrecipTrace

/**
 * Is it raining here now? Drives the header's rain-now dots (`plans/261115-header-rain-now-dots.md`;
 * user, 2026-11-15: "I love option E", "I like the idea that radar turns on rain dots. Tomorrow.io
 * should only turn it on if we are viewing tomorrow api or source is tomorrow.io").
 *
 * Three inputs, the strongest wins, any one turns the dots on:
 *  1. **Station**: the nearest official station's newest report ([stationLevel]): rain falling, or
 *     a measured last-hour amount without it (light).
 *  2. **Radar**: the NOAA mosaic pixel at the site ([RadarNowSample], sampled by [RadarNowSampler]);
 *     its blue (weak echo) counts only as [Level.RADAR_TRACE].
 *  3. **Tomorrow.io**: its 5-minute history, only while Tomorrow.io is the displayed source.
 *
 * Model "Rain" labels are never an input: on 2026-11-15 OWM said `Rain` at 14:10 while every gauge
 * read dry.
 */
object RainNow {
    const val LOG_TAG = "RAIN_NOW"

    /**
     * Weakest first: [resolve] keeps the strongest input. [RADAR_TRACE] is the radar's blue echo
     * with no other input agreeing, one teardrop instead of four small ones: 2026-11-30 18:43 `73,99,161`
     * 1 km from the site while KNUQ read `BKN060 BKN110` dry (plans/261130-rain-now-radar-trace-drop.md).
     * Only [resolve] produces it; the radar's own colour rule ([RadarNowSample.levelOf]) reads blue as
     * [LIGHT] for `radar_frames` and the daily radar labels. [LIGHT] is light rain or drizzle (it was
     * `SPRINKLING`): METAR `-RA` lands here, not in [RAINING] (2026-12-03 KNUQ `-RA` drew the 10-dot
     * icon; plans/261203-light-rain-teardrops.md).
     */
    enum class Level { RADAR_TRACE, LIGHT, RAINING, HEAVY }

    /** A station report older than this says nothing: hourly METAR plus one late report. */
    const val STATION_MAX_AGE_MS = 75 * 60_000L

    /** Tolerated clock skew for a report stamped in the future. */
    const val FUTURE_SKEW_MS = 5 * 60_000L

    /** A Tomorrow.io 5-minute row older than this says nothing. */
    const val TOMORROW_MAX_AGE_MS = 30 * 60_000L

    /** Late-run allowance on top of the interval (job scheduling jitter, a slow request). */
    const val RADAR_SLACK_MS = 5 * 60_000L

    /**
     * A radar sample older than this says nothing: the screen-on battery run interval (20 min, the
     * longest regular screen-on gap) plus [RADAR_SLACK_MS], so radar-only dots do not blink off
     * between two runs (a 15-min limit went dark 5 min in every 20 on battery). The 66–69 % band's
     * 45-min runs can still leave gaps; a stale radar reading there says nothing on purpose.
     */
    const val RADAR_MAX_AGE_MS =
        com.weatherwidget.shared.util.CurrentTempCadence.BATTERY_SCREEN_ON_MINUTES * 60_000L + RADAR_SLACK_MS


    /** Rows from these feeds are station reports; Tomorrow.io's and model currents are not. */
    private val STATION_APIS = setOf(WeatherSource.NWS.id, WeatherSource.METAR.id)

    /**
     * Rain falling now, as the headers draw it: [drops] picks the teardrop icon (1–14,
     * [RainNowDrops]); [level] is the coarse family for logs and repaint keys.
     */
    data class Now(val level: Level, val drops: Int)

    data class Verdict(
        val level: Level?,
        val station: Level?,
        val radar: Level?,
        val tomorrow: Level?,
        /** The station report that decided the station input, null when none could speak. */
        val stationReading: ObservationReading?,
        val radarSample: RadarNowSample?,
        val tomorrowReading: ObservationReading?,
        /** The strongest input's teardrops ([RainNowDrops]); null exactly when [level] is. */
        val drops: Int? = null,
        val stationDrops: Int? = null,
        val radarDrops: Int? = null,
        val tomorrowDrops: Int? = null,
    ) {
        /** What the header draws; null when it is not raining now. */
        val now: Now? get() = if (level != null && drops != null) Now(level, drops) else null

        /** `level=LIGHT drops=4 station=KNUQ@3.8km age=3m wx=-RA→LIGHT/4 radar=83,210,167,255 age=0m→RAINING/4 tomorrow=off`. */
        fun describe(nowMs: Long): String {
            val s = stationReading?.let { r ->
                "${r.stationId}@${"%.1f".format(r.distanceKm)}km age=${(nowMs - r.timestamp) / 60_000}m " +
                    "wx=${decisiveText(r)}→${station?.let { "$it/$stationDrops" } ?: "dry"}"
            } ?: "none"
            val rad = radarSample?.let {
                "${it.rgbaText()} age=${(nowMs - it.sampledAtMs) / 60_000}m→${radar?.let { l -> "$l/$radarDrops" } ?: "none"}"
            } ?: "none"
            val t = tomorrowReading?.let {
                "'${it.condition.trim()}' age=${(nowMs - it.timestamp) / 60_000}m→${tomorrow?.let { l -> "$l/$tomorrowDrops" } ?: "dry"}"
            } ?: "off"
            return "level=${level ?: "off"} drops=${drops ?: 0} station=$s radar=$rad tomorrow=$t"
        }
    }

    fun resolve(
        readings: List<ObservationReading>,
        radar: RadarNowSample?,
        displaySourceId: String,
        nowMs: Long,
        zone: java.time.ZoneId = java.time.ZoneId.systemDefault(),
    ): Verdict {
        val stationReading = stationReport(readings, nowMs)
        val stationDrops = stationReading?.let { reading ->
            val falling = stationFallingDrops(reading)
            if (falling != null) {
                falling
            } else if (
                measuredHourMm(reading) != null &&
                ObservedPrecip.gaugeFaultAt(readings, reading.stationId, reading.api, reading.timestamp, zone) == null
            ) {
                RainNowDrops.DRIZZLE
            } else {
                null
            }
        }
        val station = stationDrops?.let(RainNowDrops::level)
        val freshRadar = radar?.takeIf { nowMs - it.sampledAtMs in -FUTURE_SKEW_MS..RADAR_MAX_AGE_MS }
        val radarLevel = freshRadar?.level()
        val radarDrops = freshRadar?.drops()
        // Blue alone is the weakest evidence (often rain aloft): a trace, outranked by any other input.
        val radarInput = if (radarLevel == Level.LIGHT) Level.RADAR_TRACE else radarLevel
        val tomorrowReading = if (displaySourceId == WeatherSource.TOMORROW_IO.id) tomorrowRow(readings, nowMs) else null
        val tomorrowDrops = tomorrowReading?.let { tomorrowDrops(it.condition) }
        val tomorrow = tomorrowDrops?.let(RainNowDrops::level)
        val level = listOfNotNull(station, radarInput, tomorrow).maxOrNull()
        // The most teardrops any input asks for (plans/261203-radar-gradient-drop-count.md).
        val drops = if (level == null) null else listOfNotNull(stationDrops, radarDrops, tomorrowDrops).maxOrNull()
        return Verdict(
            level, station, radarLevel, tomorrow, stationReading, freshRadar, tomorrowReading,
            drops = drops, stationDrops = stationDrops, radarDrops = radarDrops, tomorrowDrops = tomorrowDrops,
        )
    }

    /** A row that can say whether a station sees rain falling. */
    internal fun canSpeak(reading: ObservationReading, nowMs: Long): Boolean =
        reading.api in STATION_APIS &&
            reading.stationType == StationType.OFFICIAL &&
            !reading.qcFailed &&
            reading.stationId != NwsBlend.STATION_ID &&
            reading.stationId != TomorrowIoActuals.FIVE_MINUTE_HISTORY_STATION_ID &&
            reading.distanceKm <= ObservedPrecip.MAX_STATION_KM &&
            reading.timestamp > nowMs - STATION_MAX_AGE_MS &&
            reading.timestamp <= nowMs + FUTURE_SKEW_MS &&
            (!reading.rawMetar.isNullOrBlank() || reading.condition.isNotBlank())

    /** The nearest speaking station's newest speaking report: showers are local. */
    internal fun stationReport(readings: List<ObservationReading>, nowMs: Long): ObservationReading? {
        val speaking = readings.filter { canSpeak(it, nowMs) }
        val nearest = speaking.minByOrNull { it.distanceKm }?.stationId ?: return null
        return speaking.filter { it.stationId == nearest }.maxByOrNull { it.timestamp }
    }

    /**
     * One report's rain: its raw METAR when it has one (KPAO 17:57 said `VCSH` with condition " Rain"), else its words.
     * Without rain falling, a measured last-hour amount ([measuredHourMm]) reads [Level.LIGHT]:
     * 2026-11-29 KNUQ 19:55 `P0002` with no present weather while radar showed nothing
     * (plans/261129-rain-now-station-hourly-amount.md). The station's next report without rain or an
     * amount turns it off again.
     */
    fun stationLevel(reading: ObservationReading): Level? = stationDrops(reading)?.let(RainNowDrops::level)

    /**
     * Actively falling rain reported in the station's present weather (decoded METAR `presentWeather`
     * or NWS `condition` words), excluding past-hour gauge-only accumulations (`Pxxxx` /
     * `precipitationLastHour`).
     */
    fun stationFallingLevel(reading: ObservationReading): Level? =
        stationFallingDrops(reading)?.let(RainNowDrops::level)

    /** [stationFallingLevel]'s teardrops: drizzle 3, `-RA` 4, `RA` 10, heavy 14; null if not falling now. */
    fun stationFallingDrops(reading: ObservationReading): Int? {
        val report = reading.rawMetar?.takeIf { it.isNotBlank() }?.let(MetarDecoder::decode)
        return if (report != null) metarDrops(report.presentWeather) else conditionDrops(reading.condition)
    }

    /** [stationLevel]'s teardrops: drizzle or an amount alone 3, `-RA` 4, `RA` 10, heavy 14 ([RainNowDrops]). */
    fun stationDrops(reading: ObservationReading): Int? {
        val report = reading.rawMetar?.takeIf { it.isNotBlank() }?.let(MetarDecoder::decode)
        val falling = if (report != null) metarDrops(report.presentWeather) else conditionDrops(reading.condition)
        if (falling != null) return falling
        return if (measuredHourMm(reading, report) != null) RainNowDrops.DRIZZLE else null
    }

    /**
     * The report's measured last-hour rain in mm, null when none or only a trace: the stored amount
     * (METAR `Pxxxx` or NWS `precipitationLastHour`), else the METAR's own `P` group.
     */
    internal fun measuredHourMm(reading: ObservationReading, report: MetarDecoder.MetarReport? = null): Float? {
        val decoded = report ?: reading.rawMetar?.takeIf { it.isNotBlank() }?.let(MetarDecoder::decode)
        val mm = reading.precipAmountMm ?: decoded?.remarks?.hourlyPrecipMm
        return mm?.takeIf { it > PrecipTrace.MAX_MM }
    }

    /**
     * By intensity: `+RA`/`TSRA`/`+DZ` heavy, `RA`/`SHRA`/`FZRA`/`UP` raining, light `-RA`/`-SHRA`/`-FZRA`
     * and any `DZ` light; `VC*` and snow say nothing. The strongest group wins.
     */
    fun metarLevel(presentWeather: List<String>): Level? = metarDrops(presentWeather)?.let(RainNowDrops::level)

    /** [metarLevel]'s teardrops: heavy 14, `RA` 10, `-RA` 4, drizzle 3; the strongest group wins. */
    fun metarDrops(presentWeather: List<String>): Int? =
        presentWeather.filterNot { it.startsWith("VC") }.mapNotNull { group ->
            val heavy = group.startsWith("+")
            val light = group.startsWith("-")
            val rain = "RA" in group || "UP" in group
            val drizzle = "DZ" in group
            when {
                rain && (heavy || group.contains("TS")) -> RainNowDrops.HEAVY
                drizzle && heavy -> RainNowDrops.HEAVY
                rain && !light -> RainNowDrops.RAIN
                rain -> RainNowDrops.LIGHT_RAIN
                drizzle -> RainNowDrops.DRIZZLE
                else -> null
            }
        }.maxOrNull()

    /** An NWS text description: "Light Rain and Fog/Mist" light, "Rain" raining, "Showers in Vicinity" nothing. */
    fun conditionLevel(condition: String): Level? = conditionDrops(condition)?.let(RainNowDrops::level)

    /** [conditionLevel]'s teardrops: "Heavy …" 14, "Rain" 10, "Light Rain" 4, "Drizzle" 3. */
    fun conditionDrops(condition: String): Int? {
        val c = condition.trim().lowercase()
        if (c.isEmpty() || "vicinity" in c || "snow" in c || "ice" in c || "hail" in c) return null
        return when {
            "heavy" in c && ("rain" in c || "drizzle" in c || "shower" in c) -> RainNowDrops.HEAVY
            "thunderstorm" in c && ("rain" in c || "shower" in c) -> RainNowDrops.HEAVY
            "light" in c && ("rain" in c || "shower" in c) -> RainNowDrops.LIGHT_RAIN
            "rain" in c || "shower" in c -> RainNowDrops.RAIN
            "drizzle" in c -> RainNowDrops.DRIZZLE
            else -> null
        }
    }

    private fun tomorrowRow(readings: List<ObservationReading>, nowMs: Long): ObservationReading? =
        readings.filter {
            it.stationId == TomorrowIoActuals.FIVE_MINUTE_HISTORY_STATION_ID &&
                it.timestamp > nowMs - TOMORROW_MAX_AGE_MS &&
                it.timestamp <= nowMs + FUTURE_SKEW_MS &&
                it.condition.isNotBlank()
        }.maxByOrNull { it.timestamp }

    /**
     * Tomorrow.io's stored condition, by the weather code it came from ([WeatherCodeMapper]): drizzle
     * 4000 light (3 drops); rain 4001, freezing rain 6001 and thunderstorm 8000 raining (10); heavy
     * rain 4201 heavy (14). Keyed through the mapper so the words cannot drift from what is stored.
     */
    private val TOMORROW_DROPS: Map<String, Int> = mapOf(
        4000 to RainNowDrops.DRIZZLE,
        4001 to RainNowDrops.RAIN,
        6001 to RainNowDrops.RAIN,
        8000 to RainNowDrops.RAIN,
        4201 to RainNowDrops.HEAVY,
    ).mapKeys { WeatherCodeMapper.tomorrowIoCodeToCondition(it.key) }

    fun tomorrowLevel(condition: String): Level? = tomorrowDrops(condition)?.let(RainNowDrops::level)

    fun tomorrowDrops(condition: String): Int? = TOMORROW_DROPS[condition.trim()]

    private fun decisiveText(reading: ObservationReading): String {
        val report = reading.rawMetar?.takeIf { it.isNotBlank() }?.let(MetarDecoder::decode)
        val wx = report?.presentWeather
        val words = if (wx != null) wx.joinToString(" ").ifEmpty { "none" } else "'${reading.condition.trim()}'"
        val amount = measuredHourMm(reading, report)?.let { " hourMm=${"%.2f".format(it)}" } ?: ""
        return words + amount
    }

    @Volatile private var lastLogged: Now? = null
    @Volatile private var logged = false

    /**
     * [LOG_TAG] once per change of what the header draws in this process (off→on, a new level or
     * drop count, on→off); every render logs its icon already.
     */
    fun logTransition(verdict: Verdict, where: String, nowMs: Long) {
        if (logged && lastLogged == verdict.now) return
        logged = true
        lastLogged = verdict.now
        Log.d(LOG_TAG, "where=$where ${verdict.describe(nowMs)}")
    }
}
