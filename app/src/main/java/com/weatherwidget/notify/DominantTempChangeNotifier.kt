package com.weatherwidget.notify

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.weatherwidget.R
import com.weatherwidget.data.local.AppLogDao
import com.weatherwidget.data.local.log
import com.weatherwidget.data.local.toHourlyForecast
import com.weatherwidget.data.local.toReading
import com.weatherwidget.data.repository.WeatherRepository
import com.weatherwidget.shared.actuals.ActualsAggregator
import com.weatherwidget.shared.notify.DominantTempWatch
import com.weatherwidget.shared.notify.DominantTempWatchDecision
import com.weatherwidget.shared.notify.DominantTempWatchStrings
import com.weatherwidget.widget.CurrentTemperatureResolver
import com.weatherwidget.widget.HourlyForecastLoader
import com.weatherwidget.widget.WidgetStateManager
import com.weatherwidget.ui.MainActivity
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Android half of the one-shot dominant-station temperature watch.
 *
 * Owns everything platform-specific — the channel, the permission check, the observation/hourly
 * loads — and delegates every decision to [DominantTempWatch] so Android and desktop cannot drift
 * on what counts as a change.
 *
 * **Cost when disarmed is one boolean read.** [check] is called from the sync paths, which run
 * every few minutes; it must not touch the database unless the user actually asked for this.
 */
object DominantTempChangeNotifier {

    private const val TAG = "DOMINANT_TEMP_WATCH"
    private const val LEGACY_CHANNEL_ID = "dominant_temp_change"
    internal const val CHANNEL_ID = "dominant_temp_change_v2"
    private const val NOTIFICATION_ID = 4201

    /**
     * Evaluates the watch and, when the dominant reading changed, notifies once and disarms.
     *
     * Resolves against the **primary** source and the current location's observations, using the
     * same current-temperature window the widget renders from
     * ([CurrentTemperatureResolver.buildCurrentTempResolutionWindow]) — a different window would
     * select a different "latest" reading than the one on screen, and the notification would
     * disagree with the widget it came from.
     */
    suspend fun check(
        context: Context,
        repository: WeatherRepository,
        stateManager: WidgetStateManager,
        appLogDao: AppLogDao,
        lat: Double,
        lon: Double,
        origin: String,
    ) {
        val store = stateManager.dominantTempWatchPreferences
        if (!store.isArmed()) return

        val displaySource = primarySource(stateManager)
        val (dominant, obsCount) = resolveDominant(context, repository, stateManager, displaySource, lat, lon)
        val decision = DominantTempWatch.evaluate(
            state = store.load(),
            dominant = dominant,
            useCelsius = stateManager.useCelsius(),
            strings = DominantTempWatchStrings(
                title = context.getString(R.string.notify_dominant_temp_title),
                bodyFormat = context.getString(R.string.notify_dominant_temp_body_format),
                bodyStationChangedFormat =
                    context.getString(R.string.notify_dominant_temp_body_station_changed_format),
            ),
        )

        when (decision) {
            is DominantTempWatchDecision.Idle -> Unit
            is DominantTempWatchDecision.Hold ->
                appLogDao.log(
                    TAG,
                    "hold reason=${decision.reason} origin=$origin source=${displaySource.id} " +
                        "obs=$obsCount",
                    "DEBUG",
                )
            is DominantTempWatchDecision.Capture -> {
                store.save(decision.state)
                appLogDao.log(
                    TAG,
                    "baseline station=${decision.state.baselineStationId} " +
                        "tempF=${decision.state.baselineTempF} origin=$origin source=${displaySource.id}",
                    "INFO",
                )
            }
            is DominantTempWatchDecision.Fire -> {
                // Disarm FIRST. A notification that throws (or is dropped for a missing permission)
                // must still be one-shot: leaving it armed would re-fire on every sync until it
                // happened to succeed, which is the opposite of what the setting promises.
                store.save(decision.state)
                val posted = notify(context, decision.title, decision.body)
                appLogDao.log(
                    TAG,
                    "fired posted=$posted body=\"${decision.body}\" origin=$origin source=${displaySource.id}",
                    "INFO",
                )
            }
        }
    }

    /**
     * Records the arm-time baseline right after the user turns the switch on: the dominant station's
     * reading as the widget shows it now ([DominantTempWatch.primeBaseline]). Without it the next
     * sync's fetch set the baseline, swallowing the change that fetch carried.
     */
    suspend fun primeBaseline(
        context: Context,
        repository: WeatherRepository,
        stateManager: WidgetStateManager,
        appLogDao: AppLogDao,
        lat: Double,
        lon: Double,
    ) {
        val store = stateManager.dominantTempWatchPreferences
        if (!store.isArmed()) return
        val displaySource = primarySource(stateManager)
        val (dominant, obsCount) = resolveDominant(context, repository, stateManager, displaySource, lat, lon)
        val saved = DominantTempWatch.primeBaseline(store.load(), dominant)?.also(store::save)
        appLogDao.log(
            TAG,
            if (saved != null) {
                "baseline station=${saved.baselineStationId} tempF=${saved.baselineTempF} origin=arm " +
                    "source=${displaySource.id}"
            } else {
                "arm_no_baseline dominant=${dominant?.stationId} obs=$obsCount origin=arm source=${displaySource.id}"
            },
            "INFO",
        )
    }

    /**
     * The dominant contribution behind the temperature the widget shows now, resolved over the same
     * current-temperature window the widget renders from
     * ([CurrentTemperatureResolver.resolutionWindowMs]) — a different window would select a
     * different "latest" reading than the one on screen. Shared by arm time and every check, so the
     * baseline and the comparison cannot disagree on what "the reading" is.
     *
     * @return the contribution (null when nothing blended) and the observation count, for the log.
     */
    private suspend fun resolveDominant(
        context: Context,
        repository: WeatherRepository,
        stateManager: WidgetStateManager,
        displaySource: com.weatherwidget.data.model.WeatherSource,
        lat: Double,
        lon: Double,
    ): Pair<com.weatherwidget.shared.actuals.BlendContribution?, Int> {
        val now = LocalDateTime.now()
        val zoneId = ZoneId.systemDefault()
        val window = CurrentTemperatureResolver.resolutionWindowMs(
            com.weatherwidget.shared.util.WeatherTimeUtils.liveEpochMs(now),
        )
        // Scoped: resolveCurrentObservationDetails filters by this same rule, so the other apis
        // were read only to be dropped.
        val observations = repository.getObservationsInRange(
            window.first, window.last, lat, lon,
            com.weatherwidget.widget.handlers.ActualsReadScope.apisFor(displaySource),
        )
        val hourly = HourlyForecastLoader(context, stateManager)
            .load(lat, lon, listOf(displaySource.id))

        val details = ActualsAggregator.resolveCurrentObservationDetails(
            observations = observations.map { it.toReading() },
            hourlyForecasts = hourly.map { it.toHourlyForecast() },
            displaySourceId = displaySource.id,
            userLat = lat,
            userLon = lon,
            nowMs = com.weatherwidget.shared.util.WeatherTimeUtils.liveEpochMs(now, zoneId),
            lookbackHours = CurrentTemperatureResolver.RESOLUTION_LOOKBACK_HOURS,
            lookaheadHours = CurrentTemperatureResolver.RESOLUTION_LOOKAHEAD_HOURS,
            personalStationWeight = stateManager.getPersonalStationWeight(),
        )
        return details?.dominantContribution?.contribution to observations.size
    }

    /**
     * The source this alert is about.
     *
     * "Primary" in this app means the *displayed* source (`getActiveDisplaySourceIds`), not simply
     * the top of the configured order — tapping a widget's API indicator changes what is on screen
     * without reordering anything. That is a per-widget value though, and this notification is a
     * single app-wide message, so it is usable only when every installed widget agrees. When they
     * disagree (or none is installed) there is no single displayed source and the configured primary
     * is the only defensible answer.
     */
    private fun primarySource(stateManager: WidgetStateManager): com.weatherwidget.data.model.WeatherSource {
        val displayed = stateManager.getActiveDisplaySourceIds()
        return displayed.singleOrNull()
            ?.let { com.weatherwidget.data.model.WeatherSource.fromId(it) }
            ?: stateManager.getPrimarySource()
    }

    /** @return false when the OS-level permission is missing, so the log can say why nothing appeared. */
    private fun notify(context: Context, title: String, body: String): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        ensureChannel(context)

        val contentIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val sound = soundUri(context)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_thermometer)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setSound(sound)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .build()

        return runCatching {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
            true
        }.getOrDefault(false)
    }

    internal fun soundUri(context: Context): Uri =
        Uri.parse("android.resource://${context.packageName}/${R.raw.temperature_change}")

    internal fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        // Android O+ channel sounds are immutable once created, so drop the legacy default-sound
        // channel and register a v2 channel bound to our custom "temperature change" audio.
        if (manager.getNotificationChannel(LEGACY_CHANNEL_ID) != null) {
            manager.deleteNotificationChannel(LEGACY_CHANNEL_ID)
        }
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.notify_dominant_temp_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = context.getString(R.string.notify_dominant_temp_channel_description)
                setSound(soundUri(context), audioAttributes)
            },
        )
    }
}
