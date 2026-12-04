package com.weatherwidget.shared.rainmap

import com.weatherwidget.shared.util.DailyRainLabels
import java.time.Instant
import java.time.ZoneId
import java.time.chrono.IsoChronology
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.FormatStyle
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Locale-aware timestamp formatting shared by Android and desktop rain map viewers.
 */
object RainLoopTime {
    /**
     * "Tue, Oct 20, 10:00 AM" / "Di., 20. Okt., 08:00" / "10月20日火 8:00" — weekday, day and
     * month in the locale's own order, then its short time. Always renders in the device's local
     * zone without a timezone suffix.
     *
     * [use24HourClock] follows the device setting on Android (`DateFormat.is24HourFormat`), as
     * the daily peak-hour label does.
     */
    fun formatUtcToLocal(
        isoUtcStr: String?,
        zoneId: ZoneId = ZoneId.systemDefault(),
        locale: Locale = Locale.getDefault(),
        use24HourClock: Boolean = DailyRainLabels.localeUses24HourClock(locale),
    ): String {
        if (isoUtcStr.isNullOrBlank()) return "--"
        return try {
            formatEpochMsToLocal(Instant.parse(isoUtcStr).toEpochMilli(), zoneId, locale, use24HourClock)
        } catch (_: Exception) {
            isoUtcStr
        }
    }

    /** Formats a UTC epoch millisecond timestamp into the viewer's localized date + time string. */
    fun formatEpochMsToLocal(
        epochMs: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
        locale: Locale = Locale.getDefault(),
        use24HourClock: Boolean = DailyRainLabels.localeUses24HourClock(locale),
    ): String = Instant.ofEpochMilli(epochMs).atZone(zoneId).format(formatterFor(locale, use24HourClock))

    /** Short local clock time (e.g. "11:20 AM" or "11:20") for the "fetched at" header line. */
    fun formatShortClock(
        epochMs: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
        locale: Locale = Locale.getDefault(),
        use24HourClock: Boolean = DailyRainLabels.localeUses24HourClock(locale),
    ): String {
        val pattern = if (use24HourClock) "HH:mm" else "h:mm a"
        val fmt = clockFormatters.getOrPut(locale to use24HourClock) { DateTimeFormatter.ofPattern(pattern, locale) }
        return Instant.ofEpochMilli(epochMs).atZone(zoneId).format(fmt)
    }

    // The viewer formats on every 35 ms frame tick; build each locale's pattern once.
    private val formatters = ConcurrentHashMap<Pair<Locale, Boolean>, DateTimeFormatter>()
    private val clockFormatters = ConcurrentHashMap<Pair<Locale, Boolean>, DateTimeFormatter>()

    private fun formatterFor(locale: Locale, use24HourClock: Boolean): DateTimeFormatter =
        formatters.getOrPut(locale to use24HourClock) {
            DateTimeFormatter.ofPattern(localPattern(locale, use24HourClock), locale)
        }

    /**
     * The locale's FULL date pattern without its year, short names, plus its SHORT time.
     * Year forms seen in the JDK's CLDR data: "…, y" (en, vi, bn), "… 'de' y" (es, pt),
     * "… y 'г'." (ru, uk), "y年…" / "y년 …" (ja, zh, ko), "… G y" (th), "…، y" (ar, ur).
     */
    internal fun localPattern(locale: Locale, use24HourClock: Boolean): String {
        val full = DateTimeFormatterBuilder.getLocalizedDateTimePattern(
            FormatStyle.FULL, null, IsoChronology.INSTANCE, locale,
        )
        // CLDR separates "y 'г'." with a no-break space, which `\s` does not match.
        val ws = """[\s\u00A0\u202F]"""
        val date = full
            .replace(Regex("""G+$ws*"""), "")
            .replace(Regex("""y+[年년]$ws*"""), "")
            .replace(Regex("""[,،]?$ws*('[^']*'$ws*)?y+($ws*'[^']*'\.?)?"""), "")
            .trim()
            .replace("EEEE", "EEE")
            .replace("MMMM", "MMM")
        val short = DateTimeFormatterBuilder.getLocalizedDateTimePattern(
            null, FormatStyle.SHORT, IsoChronology.INSTANCE, locale,
        )
        val is12 = 'h' in short || 'K' in short
        val time = when {
            use24HourClock && is12 -> "HH:mm"
            !use24HourClock && !is12 -> "h:mm a"
            else -> short
        }
        val joiner = when (locale.language) {
            "ja", "zh", "ko" -> " "
            "ar", "ur" -> "، "
            else -> ", "
        }
        return date + joiner + time
    }
}
