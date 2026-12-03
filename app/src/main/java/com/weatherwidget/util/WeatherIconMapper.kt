package com.weatherwidget.util

import androidx.annotation.VisibleForTesting
import com.weatherwidget.R
import com.weatherwidget.shared.util.WeatherConditionResolver
import com.weatherwidget.shared.util.WeatherConditionResolver.ConditionFlags

/**
 * Maps shared icon **names** to Android drawable resource IDs.
 *
 * All condition classification (sunny / rainy / mixed / rain-indicator / cloud-forecast-eligible)
 * and cloud-ratio decisions are delegated to [WeatherConditionResolver], which owns the canonical
 * icon-name sets. Android only contributes the name → `R.drawable.*` dictionary (plus the text-mode
 * tint decision, which references Android color resources).
 */
object WeatherIconMapper {

    /** Map from shared icon name to Android drawable resource ID. */
    private val NAME_TO_RES: Map<String, Int> = mapOf(
        WeatherConditionResolver.IC_UNKNOWN to R.drawable.ic_weather_unknown,
        WeatherConditionResolver.IC_CLEAR to R.drawable.ic_weather_clear,
        WeatherConditionResolver.IC_NIGHT to R.drawable.ic_weather_night,
        WeatherConditionResolver.IC_MOSTLY_CLEAR to R.drawable.ic_weather_mostly_clear,
        WeatherConditionResolver.IC_PARTLY_CLOUDY to R.drawable.ic_weather_partly_cloudy,
        WeatherConditionResolver.IC_PARTLY_CLOUDY_NIGHT to R.drawable.ic_weather_partly_cloudy_night,
        WeatherConditionResolver.IC_MOSTLY_CLOUDY to R.drawable.ic_weather_mostly_cloudy,
        WeatherConditionResolver.IC_MOSTLY_CLOUDY_NIGHT to R.drawable.ic_weather_mostly_cloudy_night,
        WeatherConditionResolver.IC_CLOUDY to R.drawable.ic_weather_cloudy,
        WeatherConditionResolver.IC_RAIN to R.drawable.ic_weather_rain,
        WeatherConditionResolver.IC_STORM to R.drawable.ic_weather_storm,
        WeatherConditionResolver.IC_SNOW to R.drawable.ic_weather_snow,
        WeatherConditionResolver.IC_FOG to R.drawable.ic_weather_fog,
        WeatherConditionResolver.IC_FOG_DENSE to R.drawable.ic_weather_fog_dense,
        WeatherConditionResolver.IC_FOG_LIGHT to R.drawable.ic_weather_fog_light,
        WeatherConditionResolver.IC_FOG_LIGHT_NIGHT to R.drawable.ic_weather_fog_light_night,
        WeatherConditionResolver.IC_FOG_NIGHT to R.drawable.ic_weather_fog_night,
        WeatherConditionResolver.IC_FOG_SUNNY to R.drawable.ic_weather_fog_sunny,
        WeatherConditionResolver.IC_FOG_CLOUDY to R.drawable.ic_weather_fog_cloudy,
        WeatherConditionResolver.IC_WIND to R.drawable.ic_weather_wind,
        WeatherConditionResolver.IC_HORIZON_SUN to R.drawable.ic_weather_horizon_sun,
        WeatherConditionResolver.IC_PARTLY_CLOUDY_CHANCE_RAIN to R.drawable.ic_weather_partly_cloudy_chance_rain,
        WeatherConditionResolver.IC_PARTLY_CLOUDY_CHANCE_RAIN_NIGHT to R.drawable.ic_weather_partly_cloudy_chance_rain_night,
        WeatherConditionResolver.IC_PARTLY_CLOUDY_SLIGHT_CHANCE_RAIN to R.drawable.ic_weather_partly_cloudy_slight_chance_rain,
        WeatherConditionResolver.IC_PARTLY_CLOUDY_SLIGHT_CHANCE_RAIN_NIGHT to R.drawable.ic_weather_partly_cloudy_slight_chance_rain_night,
        WeatherConditionResolver.IC_CLOUDY_CHANCE_RAIN to R.drawable.ic_weather_cloudy_chance_rain,
        WeatherConditionResolver.IC_CLOUDY_SLIGHT_CHANCE_RAIN to R.drawable.ic_weather_cloudy_slight_chance_rain,
    ) + WeatherConditionResolver.RAIN_NOW_ICONS.zip(RAIN_NOW_DRAWABLES())

    /**
     * Rain-now teardrops, 1–14 in order ([WeatherConditionResolver.RAIN_NOW_ICONS];
     * plans/261203-radar-gradient-drop-count.md). A function so it is built before [NAME_TO_RES].
     */
    private fun RAIN_NOW_DRAWABLES(): List<Int> = listOf(
        R.drawable.ic_weather_rain_now_1, R.drawable.ic_weather_rain_now_2, R.drawable.ic_weather_rain_now_3,
        R.drawable.ic_weather_rain_now_4, R.drawable.ic_weather_rain_now_5, R.drawable.ic_weather_rain_now_6,
        R.drawable.ic_weather_rain_now_7, R.drawable.ic_weather_rain_now_8, R.drawable.ic_weather_rain_now_9,
        R.drawable.ic_weather_rain_now_10, R.drawable.ic_weather_rain_now_11, R.drawable.ic_weather_rain_now_12,
        R.drawable.ic_weather_rain_now_13, R.drawable.ic_weather_rain_now_14,
    ).also { check(it.size == WeatherConditionResolver.RAIN_NOW_ICONS.size) }

    private val RES_TO_NAME: Map<Int, String> = NAME_TO_RES.entries.associate { (name, res) -> res to name }

    /**
     * The set of mixed-condition drawable IDs, derived from the shared [WeatherConditionResolver]
     * mixed set rather than hard-coded. Kept for the test suite, which iterates it to assert every
     * mixed icon has a cloud ratio.
     */
    @VisibleForTesting
    internal val MIXED_ICONS: Set<Int> =
        RES_TO_NAME.keys.filter { WeatherConditionResolver.isMixed(RES_TO_NAME.getValue(it)) }.toSet()

    private fun iconNameToRes(iconName: String): Int =
        NAME_TO_RES[iconName] ?: R.drawable.ic_weather_unknown

    fun iconResToName(iconRes: Int): String? = RES_TO_NAME[iconRes]

    /** A shared icon name (e.g. from `DailyIconName` / `HeaderContent`) as a drawable. */
    fun fromIconName(iconName: String): Int = iconNameToRes(iconName)

    fun getIconResource(
        condition: String?,
        isNight: Boolean = false,
        cloudCover: Int? = null,
        precipProbability: Int? = null,
        isTwilight: Boolean = false,
        isSunBoundary: Boolean = false,
    ): Int {
        val iconName = WeatherConditionResolver.resolveIconName(
            condition = condition,
            isNight = isNight,
            cloudCover = cloudCover,
            precipProbability = precipProbability,
            isTwilight = isTwilight,
            isSunBoundary = isSunBoundary,
        )
        val result = iconNameToRes(iconName)
        android.util.Log.d("WeatherIconMapper", "getIconResource: condition=$condition isNight=$isNight cloudCover=$cloudCover -> ${if (result == R.drawable.ic_weather_night) "ic_weather_night" else if (result == R.drawable.ic_weather_partly_cloudy_night) "ic_weather_partly_cloudy_night" else "icon=$result"}")
        return result
    }

    fun getCloudCoverIcon(isNight: Boolean, cloudCover: Int?): Int {
        val iconName = WeatherConditionResolver.getCloudCoverIcon(isNight, cloudCover)
        return iconNameToRes(iconName)
    }

    fun getConditionFlags(iconName: String, isNight: Boolean = false): ConditionFlags {
        return WeatherConditionResolver.getConditionFlags(iconName, isNight)
    }

    fun isSunny(iconRes: Int): Boolean =
        RES_TO_NAME[iconRes]?.let(WeatherConditionResolver::isSunny) ?: false

    fun isPrecipitation(iconRes: Int): Boolean =
        RES_TO_NAME[iconRes]?.let(WeatherConditionResolver::isPrecipitation) ?: false

    fun isRainIndicator(iconRes: Int): Boolean =
        RES_TO_NAME[iconRes]?.let(WeatherConditionResolver::isRainIndicator) ?: false

    fun isMixed(iconRes: Int): Boolean =
        RES_TO_NAME[iconRes]?.let(WeatherConditionResolver::isMixed) ?: false

    fun isCloudForecastEligible(iconRes: Int): Boolean =
        RES_TO_NAME[iconRes]?.let(WeatherConditionResolver::isCloudForecastEligible) ?: false

    /**
     * Tint decision for a daily text-mode icon cell. Returns the color resource id to apply
     * via `RemoteViews.setInt(..., "setColorFilter", color)`, or null to clear the filter
     * (used for precipitation/mixed icons that should display their natural colors).
     *
     * Centralized here so the predicate→color mapping lives next to the predicates
     * themselves rather than being re-derived at each call site.
     */
    fun resolveDailyTextIconTint(iconRes: Int): Int? =
        if (!isPrecipitation(iconRes) && !isMixed(iconRes)) {
            if (isSunny(iconRes)) R.color.sunny_yellow else R.color.weather_icon_tint_default
        } else {
            null
        }
}
