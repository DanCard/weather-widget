package com.weatherwidget.shared.radar

import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.graph.DayNightHours
import com.weatherwidget.shared.observations.RadarNowSample
import com.weatherwidget.shared.observations.RainNow
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/**
 * One stored radar frame at a site (`radar_frames`, both platforms): the NWS mosaic pixel at
 * [frameTimeMs], one per [RadarRain.STEP_MS]. [stationRain]: a nearby station reported rain within
 * [RadarRain.CORROBORATION_WINDOW_MS] ([RadarRain.corroboratedFrameTimes]); only ever set, never cleared.
 */
data class RadarFrameRow(
    val locationLat: Double,
    val locationLon: Double,
    val frameTimeMs: Long,
    val red: Int,
    val green: Int,
    val blue: Int,
    val alpha: Int,
    val stationRain: Boolean = false,
    val fetchedAt: Long,
) {
    /** The colour rule the header's rain-now dots use ([RadarNowSample.level]). */
    val level: RainNow.Level?
        get() = RadarNowSample(locationLat, locationLon, frameTimeMs, red, green, blue, alpha).level()

    val isWet: Boolean get() = level != null

    fun rgbaText(): String = "$red,$green,$blue,$alpha"
}

/**
 * What radar saw over the site, from stored [RadarFrameRow]s — one rule for the daily labels, the
 * hourly rain graph and the logs, on both platforms (`plans/261129-radar-observed-rain-history.md`).
 *
 * Radar is not a gauge: it says an echo was overhead, never an amount and never "dry". A weak (blue)
 * echo can be rain that evaporates before it lands (2026-11-15: blue for an hour while KNUQ stayed
 * dry), so blue alone reads [Kind.LIGHT_ECHO]; it becomes [Kind.SPRINKLES] only when a station within
 * [CORROBORATION_RADIUS_KM] reported rain near that time. Green or stronger is [Kind.RAIN].
 */
object RadarRain {
    /** One frame kept per 10 min: each wet frame stands for 10 wet minutes. */
    const val STEP_MS = RadarFrameList.STEP_MS
    const val STEP_MINUTES = (STEP_MS / 60_000L).toInt()

    /** NOAA's mosaic lists ~2 h of frames (60 measured 2026-11-29); older ones cannot be read again. */
    const val WINDOW_MS = RadarFrameList.WINDOW_MS

    /** A station this close that reported rain confirms a weak echo. */
    const val CORROBORATION_RADIUS_KM = 25f

    /** ± around a station report: its `P` group covers the hour before it, `RAB..E..` times sit inside that. */
    const val CORROBORATION_WINDOW_MS = 60 * 60_000L

    /** Frames this recent are re-checked against station reports, which land up to ~80 min late. */
    const val CORROBORATION_LOOKBACK_MS = 26 * 60 * 60_000L

    enum class Kind(
        /** Daily bar label: the day or night window. */
        val dailyLabel: String,
        /** Hourly rain graph label, after "Act 0 · " when a gauge measured 0. */
        val hourlyLabel: String,
        /**
         * The tiny word above a night chance ("rain" over "40%"), never wider than the % (user,
         * 2026-11-30; plans/261130-daily-radar-label-above-chance.md).
         */
        val nightStackLabel: String = dailyLabel,
    ) {
        LIGHT_ECHO("light echo", "radar light echo"),
        SPRINKLES("sprinkles", "radar sprinkles"),
        RAIN("rain radar", "radar rain", "rain"),
        ;

        companion object {
            /** True when [text] is one of the daily radar labels. */
            fun isDailyLabel(text: String): Boolean = entries.any { it.dailyLabel == text }
        }
    }

    /**
     * What radar saw over a span: the strongest [kind] and how many minutes were wet; [firstWetMs] and
     * [lastWetMs] bound the wet frames (0 where unknown). [frames] are the wet frames themselves,
     * oldest first, so the hourly graph can mark each at its own time (empty where not kept).
     */
    data class Summary(
        val kind: Kind,
        val wetMinutes: Int,
        val firstWetMs: Long = 0L,
        val lastWetMs: Long = 0L,
        val frames: List<RadarFrameRow> = emptyList(),
    ) {
        /**
         * Weighted intensity + detection count over this window, used to size daily radar labels
         * independently of forecast % chance (`plans/261130-radar-label-size-by-intensity-and-count.md`):
         * blue (`SPRINKLING`) = 1, green (`RAINING`) = 2, red/yellow (`HEAVY`) = 4 per 10-min wet frame.
         * Falls back to `kind` × frame count when [frames] is empty (synthetic summaries).
         */
        fun weightedScore(): Int {
            if (frames.isNotEmpty()) {
                return frames.sumOf { frameWeight(it) }.coerceAtLeast(1)
            }
            val count = (wetMinutes / STEP_MINUTES).coerceAtLeast(1)
            val perFrame = if (kind == Kind.RAIN) FRAME_WEIGHT_RAIN else FRAME_WEIGHT_LIGHT
            return count * perFrame
        }
    }

    const val FRAME_WEIGHT_LIGHT = 1
    const val FRAME_WEIGHT_RAIN = 2
    const val FRAME_WEIGHT_HEAVY = 4

    fun frameWeight(frame: RadarFrameRow): Int = when (frame.level) {
        RainNow.Level.HEAVY -> FRAME_WEIGHT_HEAVY
        RainNow.Level.RAINING -> FRAME_WEIGHT_RAIN
        RainNow.Level.SPRINKLING -> FRAME_WEIGHT_LIGHT
        null -> 0
    }

    /**
     * A day's two windows, as the daily labels split them: 8am–8pm and the night that follows;
     * [nightStartMs] is the 8pm split.
     */
    data class DayNight(val day: Summary?, val night: Summary?, val nightStartMs: Long = 0L) {
        /**
         * Drops a window's radar when a gauge measured rain in the other window within
         * [CORROBORATION_WINDOW_MS] of the split: radar frames and a gauge's hourly report period
         * (:55 to :55) need not fall on the same side of 8pm for one shower. Seen 2026-11-29 while
         * desktop misfiled KNUQ's 7:55pm `P0011` into the night (plans/261129-routine-minute-tie-splits-rain-hour.md);
         * the rule stands for showers that really straddle the split.
         */
        fun yieldingToGauges(dayMeasuredMm: Float?, nightMeasuredMm: Float?): DayNight = copy(
            day = day?.takeUnless { (nightMeasuredMm ?: 0f) > 0f && it.lastWetMs >= nightStartMs - CORROBORATION_WINDOW_MS },
            night = night?.takeUnless { (dayMeasuredMm ?: 0f) > 0f && it.firstWetMs < nightStartMs + CORROBORATION_WINDOW_MS },
        )
    }

    /**
     * [frames] summed into one [Summary], null when none was wet (no frames is unknown, not dry —
     * callers show nothing either way).
     */
    fun summarize(frames: List<RadarFrameRow>): Summary? {
        val wet = frames.filter { it.isWet }
        if (wet.isEmpty()) return null
        val kind = when {
            wet.any { it.level == RainNow.Level.RAINING || it.level == RainNow.Level.HEAVY } -> Kind.RAIN
            wet.any { it.stationRain } -> Kind.SPRINKLES
            else -> Kind.LIGHT_ECHO
        }
        val distinct = wet.distinctBy { it.frameTimeMs }.sortedBy { it.frameTimeMs }
        return Summary(kind, distinct.size * STEP_MINUTES, distinct.first().frameTimeMs, distinct.last().frameTimeMs, distinct)
    }

    /** [summarize] over frames in `[startMs, endMs)`. */
    fun window(frames: List<RadarFrameRow>, startMs: Long, endMs: Long): Summary? =
        summarize(frames.filter { it.frameTimeMs in startMs until endMs })

    /** Each local hour's [Summary]; hours with no wet frame are absent. */
    fun hourly(frames: List<RadarFrameRow>, zone: ZoneId): Map<LocalDateTime, Summary> =
        frames.groupBy { LocalDateTime.ofInstant(Instant.ofEpochMilli(it.frameTimeMs), zone).truncatedTo(ChronoUnit.HOURS) }
            .mapNotNull { (hour, rows) -> summarize(rows)?.let { hour to it } }
            .toMap()

    /** [date]'s day (8am–8pm) and the night after it (8pm–8am next day), local time. */
    fun dayNight(frames: List<RadarFrameRow>, date: LocalDate, zone: ZoneId): DayNight {
        fun ms(t: LocalDateTime) = t.atZone(zone).toInstant().toEpochMilli()
        val dayStart = ms(date.atTime(DayNightHours.DAY_START_HOUR, 0))
        val dayEnd = ms(date.atTime(DayNightHours.DAY_END_HOUR, 0))
        val nightEnd = ms(date.plusDays(1).atTime(DayNightHours.DAY_START_HOUR, 0))
        return DayNight(window(frames, dayStart, dayEnd), window(frames, dayEnd, nightEnd), nightStartMs = dayEnd)
    }

    /** [dayNight] for each of [dates], dropping dates radar saw nothing on. */
    fun dayNightByDate(frames: List<RadarFrameRow>, dates: Collection<LocalDate>, zone: ZoneId): Map<LocalDate, DayNight> =
        dates.associateWith { dayNight(frames, it, zone) }.filterValues { it.day != null || it.night != null }

    /**
     * A gauge's report of rain near the site: an NWS station (METARs, mesonets — never a provider's
     * `_MAIN` model rows, which said "Patchy rain nearby" all of 2026-11-29) within
     * [CORROBORATION_RADIUS_KM] whose report shows rain falling ([RainNow.stationLevel]) or a measured
     * amount, traces included (KSJC `RAB32E46 … P0000`, no rain in its present weather).
     */
    fun stationReportsRain(reading: ObservationReading): Boolean =
        reading.api == WeatherSource.NWS.id &&
            !reading.qcFailed &&
            reading.distanceKm <= CORROBORATION_RADIUS_KM &&
            ((reading.precipAmountMm ?: 0f) > 0f || RainNow.stationLevel(reading) != null)

    /**
     * The wet, not yet confirmed [frames] a rain report in [readings] lands within
     * ±[CORROBORATION_WINDOW_MS] of.
     */
    fun corroboratedFrameTimes(frames: List<RadarFrameRow>, readings: List<ObservationReading>): List<Long> {
        val reportTimes = readings.filter(::stationReportsRain).map { it.timestamp }
        if (reportTimes.isEmpty()) return emptyList()
        return frames
            .filter { it.isWet && !it.stationRain }
            .filter { f -> reportTimes.any { kotlin.math.abs(it - f.frameTimeMs) <= CORROBORATION_WINDOW_MS } }
            .map { it.frameTimeMs }
            .distinct()
    }

    /**
     * Which of the mosaic's listed frame times to read: one per [STEP_MS] over the last [WINDOW_MS]
     * ([RadarFrameList.thin]), keeping only those a full step after [newestStoredMs] so stored frames
     * stay 10 min apart (each stands for 10 wet minutes). Oldest first.
     */
    fun framesToFetch(availableMs: List<Long>, newestStoredMs: Long?): List<Long> {
        val thinned = RadarFrameList.thin(availableMs)
        if (newestStoredMs == null) return thinned
        return thinned.filter { it - newestStoredMs >= STEP_MS - RadarFrameList.STEP_SLACK_MS }
    }

    /** Muted blue for radar labels on both platforms, so they never read as a gauge "Act" amount. */
    const val LABEL_ARGB: Long = 0xFF8FB4D4

    /** One frame's [Kind], by the same rule as [summarize]. */
    fun frameKind(frame: RadarFrameRow): Kind = when {
        frame.level == RainNow.Level.RAINING || frame.level == RainNow.Level.HEAVY -> Kind.RAIN
        frame.stationRain -> Kind.SPRINKLES
        else -> Kind.LIGHT_ECHO
    }

    /**
     * One frame's colour on the hourly rain graph (plans/261130-hourly-radar-drops-and-detail.md):
     * pale blue light echo, blue sprinkles, green rain, yellow heavy — the mosaic's own families.
     */
    fun markArgb(frame: RadarFrameRow): Long =
        if (frame.level == RainNow.Level.HEAVY) HEAVY_ARGB else tickArgb(frameKind(frame))

    const val HEAVY_ARGB: Long = 0xFFE6C619

    /** One word per frame for the detail text: "echo", "sprinkles", "rain", "heavy". */
    fun frameWord(frame: RadarFrameRow): String =
        if (frame.level == RainNow.Level.HEAVY) "heavy" else when (frameKind(frame)) {
            Kind.LIGHT_ECHO -> "echo"
            Kind.SPRINKLES -> "sprinkles"
            Kind.RAIN -> "rain"
        }

    /** "6:34a", the hourly graph's clock form with minutes. */
    fun clockText(ms: Long, zone: ZoneId): String {
        val t = LocalDateTime.ofInstant(Instant.ofEpochMilli(ms), zone)
        val (h, m) = com.weatherwidget.shared.util.HourLabelFormatter.hourLabelParts(t.hour)
        return "$h:${"%02d".format(t.minute)}$m"
    }

    /** "6:34–7:23a" (one meridiem), "11:54a–12:13p", or "8:53a" for one frame. */
    fun spanText(firstMs: Long, lastMs: Long, zone: ZoneId): String {
        val a = clockText(firstMs, zone)
        if (lastMs <= firstMs) return a
        val b = clockText(lastMs, zone)
        return if (a.last() == b.last()) "${a.dropLast(1)}–$b" else "$a–$b"
    }

    /**
     * What radar saw, frame by frame, for the hourly graph's detail: consecutive frames with the same
     * word merge into a span. "Radar 6:34a echo · 6:54a rain · 7:04–7:23a echo · 8:53a rain".
     */
    fun detailText(frames: List<RadarFrameRow>, zone: ZoneId): String? {
        val wet = frames.filter { it.isWet }.distinctBy { it.frameTimeMs }.sortedBy { it.frameTimeMs }
        if (wet.isEmpty()) return null
        val parts = mutableListOf<String>()
        var start = wet.first()
        var prev = start
        fun close() { parts += "${spanText(start.frameTimeMs, prev.frameTimeMs, zone)} ${frameWord(start)}" }
        for (f in wet.drop(1)) {
            val contiguous = f.frameTimeMs - prev.frameTimeMs <= STEP_MS + 2 * 60_000L
            if (contiguous && frameWord(f) == frameWord(start)) { prev = f; continue }
            close()
            start = f
            prev = f
        }
        close()
        return "Radar " + parts.joinToString(" · ")
    }

    /** [frames] split where radar saw nothing for over [gapMs]: one detail per shower. */
    fun stretches(frames: List<RadarFrameRow>, gapMs: Long = 30 * 60_000L): List<List<RadarFrameRow>> {
        val wet = frames.filter { it.isWet }.distinctBy { it.frameTimeMs }.sortedBy { it.frameTimeMs }
        val out = mutableListOf<MutableList<RadarFrameRow>>()
        for (f in wet) {
            val last = out.lastOrNull()?.last()
            if (last == null || f.frameTimeMs - last.frameTimeMs > gapMs) out += mutableListOf(f) else out.last() += f
        }
        return out
    }

    /** Tick colours on the hourly rain graph: thin pale blue, solid blue, green. */
    fun tickArgb(kind: Kind): Long = when (kind) {
        Kind.LIGHT_ECHO -> 0x998FB4D4
        Kind.SPRINKLES -> 0xFF5695C1
        Kind.RAIN -> 0xFF2EB82E
    }
}
