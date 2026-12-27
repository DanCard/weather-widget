package com.weatherwidget.shared.util

import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.shared.actuals.HourlyForecastSelector
import com.weatherwidget.util.SunPhase
import com.weatherwidget.util.SunPositionUtils
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * The header's weather icon, one rule for Android and desktop: the displayed source's hourly
 * forecast row for the coming hour (daily view) or the current hour (hourly views), drawn with its
 * cloud cover, rain chance and day/night.
 *
 * Never a station's text condition: an automated (AUTO) METAR reports `CLR` whenever nothing is below
 * ~12,000 ft, so a high overcast read "Clear" and desktop drew a sun under 99 % cloud (2026-10-21,
 * KNUQ; `plans/261021-desktop-header-icon-from-shared-current-hour-rule.md`).
 */
object HeaderConditionIcon {

    /**
     * Hour keys to try, in order. The daily header shows the coming hour first (still today), then
     * the current one; hourly headers show the current hour. Keys align half-up to the nearest hour,
     * like the stored rows' lookup on both platforms.
     */
    fun candidateHourKeys(
        now: LocalDateTime,
        preferNextHour: Boolean,
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<Long> {
        val times = buildList {
            if (preferNextHour) now.plusHours(1).takeIf { it.toLocalDate() == now.toLocalDate() }?.let(::add)
            add(now)
        }
        return times.map { WeatherTimeUtils.alignToNearestHourHalfUp(it).atZone(zone).toInstant().toEpochMilli() }
    }

    /** The displayed source's row for the first of [candidateHourKeys] it has, at the newest fetch's site. */
    fun pickRow(
        hourly: List<HourlyForecast>,
        displaySourceId: String,
        now: LocalDateTime,
        preferNextHour: Boolean,
        zone: ZoneId = ZoneId.systemDefault(),
    ): HourlyForecast? {
        val anchor = hourly.maxByOrNull { it.fetchedAt } ?: return null
        val byTime = HourlyForecastSelector.selectForecastsByTime(
            rows = hourly,
            displaySourceId = displaySourceId,
            centerLat = anchor.locationLat ?: Double.NaN,
            centerLon = anchor.locationLon ?: Double.NaN,
        )
        return candidateHourKeys(now, preferNextHour, zone).firstNotNullOfOrNull { byTime[it] }
    }

    private val SKY_CLOUD_RANK = mapOf(
        WeatherConditionResolver.IC_CLEAR to 0,
        WeatherConditionResolver.IC_NIGHT to 0,
        WeatherConditionResolver.IC_HORIZON_SUN to 0,
        WeatherConditionResolver.IC_MOSTLY_CLEAR to 1,
        WeatherConditionResolver.IC_PARTLY_CLOUDY to 2,
        WeatherConditionResolver.IC_PARTLY_CLOUDY_NIGHT to 2,
        WeatherConditionResolver.IC_MOSTLY_CLOUDY to 3,
        WeatherConditionResolver.IC_MOSTLY_CLOUDY_NIGHT to 3,
        WeatherConditionResolver.IC_CLOUDY to 4,
    )

    /**
     * Upgrades a sky-only icon when fresh [observedCloudCover] is cloudier than the forecast icon
     * (floor only, so an automated station's 12,000 ft `CLR` blind spot cannot erase high overcast).
     * Rain, storm, snow, fog, and wind icons pass through unchanged.
     */
    fun applyObservedCloudFloor(iconName: String, observedCloudCover: Int?, isNight: Boolean): String {
        val obs = observedCloudCover?.coerceIn(0, 100) ?: return iconName
        if (obs <= 25) return iconName
        val currentRank = SKY_CLOUD_RANK[iconName] ?: return iconName
        val observedIcon = WeatherConditionResolver.getCloudCoverIcon(isNight, obs)
        val observedRank = SKY_CLOUD_RANK[observedIcon] ?: return iconName
        return if (observedRank > currentRank) observedIcon else iconName
    }

    /**
     * Icon name for [row]; night from the sun at [now] (unknown location → day). Hourly headers also
     * draw twilight and the sunrise/sunset hour ([withTwilight]); the daily header does not. When
     * [observedCloudCover] is present, it acts as a cloudiness floor so real observed overcast
     * overrides an optimistic sunny/partly-cloudy forecast without letting an `AUTO CLR` blind spot
     * erase high clouds.
     */
    fun iconName(
        row: HourlyForecast,
        now: LocalDateTime,
        lat: Double?,
        lon: Double?,
        withTwilight: Boolean = false,
        observedCloudCover: Int? = null,
    ): String {
        val sun = SunPositionUtils.getSunInfoOrUnknown(now, lat, lon)
        val obsCloud = observedCloudCover?.coerceIn(0, 100)
        val effectiveCloud = when {
            obsCloud == null -> row.cloudCover
            row.cloudCover == null -> obsCloud
            else -> maxOf(row.cloudCover, obsCloud)
        }
        val resolved = WeatherConditionResolver.resolveIconName(
            condition = row.condition,
            isNight = sun.isNight,
            cloudCover = effectiveCloud,
            precipProbability = row.precipProbability,
            isTwilight = withTwilight && sun.phase == SunPhase.TWILIGHT,
            isSunBoundary = withTwilight && sun.isSunBoundary,
        )
        // Providers like OpenWeatherMap ("Clouds", 0.03 mi) and Open-Meteo ("Light Fog", 0.06 mi)
        // omit "Dense Fog" from their text labels even at advisory-level visibility (<= 1/4 mi).
        val vis = row.visibilityMi
        if (vis != null && vis <= com.weatherwidget.shared.fog.ActiveFogLift.DENSE_ADVISORY_MAX_MI &&
            !WeatherConditionResolver.isPrecipitation(resolved)
        ) {
            return WeatherConditionResolver.IC_FOG_DENSE
        }
        return applyObservedCloudFloor(resolved, obsCloud, sun.isNight)
    }

    fun iconName(condition: String?, cloudCover: Int?, precipProbability: Int?, isNight: Boolean): String =
        WeatherConditionResolver.resolveIconName(
            condition = condition,
            isNight = isNight,
            cloudCover = cloudCover,
            precipProbability = precipProbability,
        )
}
