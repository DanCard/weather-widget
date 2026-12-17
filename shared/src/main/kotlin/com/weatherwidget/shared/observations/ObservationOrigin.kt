package com.weatherwidget.shared.observations

import kotlin.math.exp

/**
 * What the stations list says about a single observation row: where the reading came from, or — more
 * usefully — that it is no longer being used at all.
 *
 * A station that stopped reporting hours ago kept showing its origin ("OFFICIAL (API)") as though it
 * were still contributing, while the blend had long since dropped it. [Kind.STALE] says so instead.
 *
 * The staleness cutoff is not a display choice: both blend estimators share [timeDecayFactor], which
 * applies a Gaussian decay ([TIME_DECAY_SIGMA_MS] = 45 min) and drops to zero at [BLEND_MAX_AGE_MS]
 * (3 h), so a reading at or beyond that age contributes nothing to the temperature the user sees.
 * Keeping both the curve and cutoff here — and having the estimators call them — is what stops the
 * badge and the two estimators from drifting apart.
 *
 * Distinct from [ObservationFallbackPolicy.STALE_AFTER_MS] (1h), which decides when to *re-fetch* a
 * lagging station from the web source. A station can be stale enough to re-fetch but still fresh
 * enough to blend.
 */
object ObservationOrigin {

    /**
     * A reading at least this old carries zero weight in the blend.
     *
     * @see com.weatherwidget.shared.util.SpatialInterpolator
     * @see com.weatherwidget.shared.actuals.ActualTemperatureSeriesBuilder
     */
    const val BLEND_MAX_AGE_MS = 3 * 60 * 60 * 1000L

    /**
     * Standard deviation (σ) of the Gaussian time-decay curve used by [timeDecayFactor].
     *
     * Flat near zero (`15m → 95%`, `30m → 80%`) so normal METAR reporting cadences keep official
     * stations dominant over closer personal stations or distant airports, while dropping steeply
     * past an hour (`60m → 41%`, `90m → 13.5%`, `120m → 2.8%`) so a stalled station yields to
     * fresh observations instead of holding majority weight on 2-hour-old forecast extrapolations.
     * See `plans/261216-gaussian-temperature-blend-time-decay.md`.
     */
    const val TIME_DECAY_SIGMA_MS = 45 * 60 * 1000L

    /**
     * Shared time-decay multiplier in `[0.0, 1.0]` for a station reading of age [ageMs].
     *
     * Gaussian (`exp(-0.5 * (age / σ)^2)`) inside [BLEND_MAX_AGE_MS], hard zero at or beyond it.
     */
    fun timeDecayFactor(ageMs: Long): Double {
        if (ageMs <= 0L) return 1.0
        if (ageMs >= BLEND_MAX_AGE_MS) return 0.0
        val ratio = ageMs.toDouble() / TIME_DECAY_SIGMA_MS.toDouble()
        return exp(-0.5 * ratio * ratio)
    }

    enum class Kind {
        /** Upstream QC rejected the reading; the value is bogus and excluded from the blend. */
        QC_FAILED,

        /** Station has not reported recently enough to carry any weight in the blend. */
        STALE,

        /** Spatial consensus rejected the reading (0% blend weight; e.g. manual METAR typo). */
        OUTLIER,

        /** Spatial consensus downgraded the reading (tapered blend weight). */
        SUSPECT,

        /** Fetched from the Synoptic web source after the API's value was missing or stale. */
        WEB,

        /** Fetched from the provider API. */
        API,
    }

    /** True when [timestampMs] (the reading's own time) is too old to carry weight in the blend. */
    fun isStale(timestampMs: Long, nowMs: Long): Boolean = nowMs - timestampMs >= BLEND_MAX_AGE_MS

    /**
     * Precedence: upstream QC failure > staleness > spatial outlier/suspect > transport origin.
     * Passing [outlierStatus] = [SpatialOutlierWeight.Status.NORMAL] preserves single-row behavior.
     */
    fun of(
        timestampMs: Long,
        qcFailed: Boolean,
        isWebFallback: Boolean,
        nowMs: Long,
        outlierStatus: SpatialOutlierWeight.Status = SpatialOutlierWeight.Status.NORMAL,
    ): Kind = when {
        qcFailed -> Kind.QC_FAILED
        isStale(timestampMs, nowMs) -> Kind.STALE
        outlierStatus == SpatialOutlierWeight.Status.IGNORED -> Kind.OUTLIER
        outlierStatus == SpatialOutlierWeight.Status.SUSPECT -> Kind.SUSPECT
        isWebFallback -> Kind.WEB
        else -> Kind.API
    }
}
