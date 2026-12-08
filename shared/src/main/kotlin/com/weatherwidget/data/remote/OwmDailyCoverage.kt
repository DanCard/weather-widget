package com.weatherwidget.data.remote

/**
 * How much of a calendar day OpenWeatherMap's free `/2.5/forecast` covers. It returns 40
 * forward-only three-hour slots from fetch time, so BOTH ends of the batch are cut off at a
 * different hour on every fetch:
 * - the **first** date (today): a fetch after the pre-dawn low slot (`04/05/06`) misses the
 *   overnight/morning low (Fold-4 2026-12-07 12:46 fetch had only 13:00–22:00 slots and emitted
 *   52.3° as today's low against 38.8° observed / 41.2° prior; Desktop 2026-12-08 06:14 PST fetch
 *   had only 07:00–22:00 after `01:00`/`04:00` elapsed and emitted 48.7° against 38.3° observed /
 *   44.5° overnight prior); an evening fetch after the afternoon high slot (`15/16/17`) misses
 *   both extremes;
 * - the **last** date (`today+5`): a morning fetch reaches only pre-dawn hours, and the max of
 *   those was drawn as the day's high (Sunday 2026-11-29: 57.5° vs 72–75° from every other source).
 *
 * Classified by the local hour span `[minHour..maxHour]` of the date's slots. The bounds hold for
 * all three 3-hour UTC alignments a zone can have:
 * - tail-cut future days (`minHour` = 0/1/2) cover the morning low once `maxHour >= 5` (`05/06/07`);
 * - head-cut today covers the morning low only while `minHour <= 6` (`00/03/06`, `01/04`, `02/05`),
 *   aligning with `SameDayExtremeCutoff.LOW_CUTOFF` (06:00) so no post-06:00 fetch in any timezone
 *   (including PST/EST `06:00–06:59`, whose first slot is `07:00`) can pass as `FULL`;
 * - the afternoon high falls in the `15/16/17` slot (`minHour <= 17 && maxHour >= 15`).
 * See `plans/261124-partial-high-days-shared-row-choice-claude.md` and
 * `plans/261207-owm-today-partial-coverage.md`.
 */
object OwmDailyCoverage {
    enum class Coverage {
        /** Neither the morning low nor the afternoon high: no row (climate normal fills future days; prior row stands for today). */
        OMIT,

        /** The morning low but not the afternoon high: a low-only row (tail-cut future day; high filled at read time). */
        LOW_ONLY,

        /** The afternoon high but not the morning low: a high-only row (head-cut today; prior low kept at write time). */
        HIGH_ONLY,

        /** Both: a complete row. */
        FULL,
    }

    /** First local hour whose slot can hold the morning low (05/06/07 across the three 3 h alignments). */
    const val LOW_COVERED_FROM_HOUR = 5

    /**
     * Last local `minHour` that still covers the morning low (04/05/06 across the three 3 h
     * alignments, matching `SameDayExtremeCutoff.LOW_CUTOFF` = 06:00). In `01/04/07` zones
     * (PST/EST), a `04:01–06:59` fetch has already lost `04:00` and starts at `07:00`, so it is
     * `HIGH_ONLY` rather than overwriting the overnight low with a single post-06:00 slot.
     */
    const val LOW_COVERED_UNTIL_HOUR = 6

    /** First local hour whose slot can hold the afternoon high (15/16/17 across the three 3 h alignments). */
    const val HIGH_COVERED_FROM_HOUR = 15

    /** Last local hour whose slot can hold the afternoon high (15/16/17 across the three 3 h alignments). */
    const val HIGH_COVERED_UNTIL_HOUR = 17

    /** Whether a contiguous local-hour span `[minHour..maxHour]` covers the morning low slot. */
    fun coversLow(minHour: Int, maxHour: Int): Boolean =
        minHour <= LOW_COVERED_UNTIL_HOUR && maxHour >= LOW_COVERED_FROM_HOUR

    /** Whether a contiguous local-hour span `[minHour..maxHour]` covers the afternoon high slot. */
    fun coversHigh(minHour: Int, maxHour: Int): Boolean =
        minHour <= HIGH_COVERED_UNTIL_HOUR && maxHour >= HIGH_COVERED_FROM_HOUR

    fun classify(minHour: Int, maxHour: Int): Coverage {
        val hasLow = coversLow(minHour, maxHour)
        val hasHigh = coversHigh(minHour, maxHour)
        return when {
            hasLow && hasHigh -> Coverage.FULL
            hasLow -> Coverage.LOW_ONLY
            hasHigh -> Coverage.HIGH_ONLY
            else -> Coverage.OMIT
        }
    }

    /** Tail-cut classification for a day whose slots start at midnight (`minHour = 0`). */
    fun classify(maxHour: Int): Coverage = classify(minHour = 0, maxHour = maxHour)
}
