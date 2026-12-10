package com.weatherwidget.data.model

/**
 * How old the last forecast made before a period may be and still stand for it, so that a later
 * fetch (a hindcast) cannot replace it. A prior forecast older than this counts as missing, and the
 * first fetch after the period starts stands in.
 *
 * User, 2026-11-13: "don't allow hindcasts unless prior data is missing". The age was a temporary
 * Settings → Experimental slider until 2026-12-10, when the user had it deleted and the values
 * below hard-coded. See plans/261113-no-hindcasts-unless-prior-missing.md.
 *
 * - Daily low/high ([com.weatherwidget.shared.util.SameDayExtremeCutoff]): [maxPriorAgeMs] (6 h)
 *   before the fixed 06:00 / 16:00 cutoff.
 * - Started hours ([SettledForecastPick]): [hourlyMaxPriorAgeMs] (8 h) before the hour. The extra
 *   [HOURLY_EXTRA_PRIOR_AGE_HOURS] covers a 07:00–08:00 winter low: any fetch the daily low keeps
 *   (made by 00:00 for the 06:00 cutoff) is also kept for those hours, so the hourly graph and the
 *   daily low do not split (user, 2026-12-10).
 */
object HindcastGuard {
    const val MAX_PRIOR_AGE_HOURS = 6
    const val HOURLY_EXTRA_PRIOR_AGE_HOURS = 2
    private const val HOUR_MS = 3_600_000L

    const val maxPriorAgeMs: Long = MAX_PRIOR_AGE_HOURS * HOUR_MS

    const val hourlyMaxPriorAgeMs: Long = (MAX_PRIOR_AGE_HOURS + HOURLY_EXTRA_PRIOR_AGE_HOURS) * HOUR_MS
}
