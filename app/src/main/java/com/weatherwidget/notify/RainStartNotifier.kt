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
import com.weatherwidget.data.local.ObservationDao
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.local.log
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.repository.AndroidRadarNowStore
import com.weatherwidget.shared.notify.RainStartWatchDecision
import com.weatherwidget.shared.notify.RainStartWatchRunner
import com.weatherwidget.shared.notify.RainStartWatchState
import com.weatherwidget.shared.notify.RainStartWatchStrings
import com.weatherwidget.shared.observations.RadarNowSampler
import com.weatherwidget.shared.observations.RainNow
import com.weatherwidget.ui.MainActivity
import com.weatherwidget.widget.AndroidRainNow
import com.weatherwidget.widget.WidgetStateManager

/**
 * Android adapter for the shared one-shot rain-starting alert ([RainStartWatchRunner]).
 *
 * Owns only platform plumbing — notification channel, permission check, localized strings, Room
 * observation + radar lookups — while `:shared` owns all evaluation, disarm-before-notify, and
 * `RAIN_START_WATCH` logging rules.
 *
 * **Cost when disarmed is one SharedPreferences boolean read.**
 */
object RainStartNotifier {

    internal const val CHANNEL_ID = "rain_start_v1"
    private const val NOTIFICATION_ID = 4202

    suspend fun check(
        context: Context,
        stateManager: WidgetStateManager,
        appLogDao: AppLogDao,
        lat: Double,
        lon: Double,
        origin: String,
        observationDao: ObservationDao = WeatherDatabase.getDatabase(context).observationDao(),
        radarStore: RadarNowSampler.Store = AndroidRadarNowStore(context),
        nowMs: () -> Long = System::currentTimeMillis,
    ): RainStartWatchDecision =
        runner(context, stateManager, appLogDao, observationDao, radarStore, nowMs)
            .check(lat, lon, origin)

    suspend fun primeOnArm(
        context: Context,
        stateManager: WidgetStateManager,
        appLogDao: AppLogDao,
        lat: Double,
        lon: Double,
        observationDao: ObservationDao = WeatherDatabase.getDatabase(context).observationDao(),
        radarStore: RadarNowSampler.Store = AndroidRadarNowStore(context),
        nowMs: () -> Long = System::currentTimeMillis,
    ) {
        runner(context, stateManager, appLogDao, observationDao, radarStore, nowMs)
            .primeOnArm(lat, lon)
    }

    internal fun host(
        context: Context,
        stateManager: WidgetStateManager,
        appLogDao: AppLogDao,
        observationDao: ObservationDao = WeatherDatabase.getDatabase(context).observationDao(),
        radarStore: RadarNowSampler.Store = AndroidRadarNowStore(context),
        notifyOverride: ((title: String, body: String) -> String)? = null,
    ): RainStartWatchRunner.Host {
        val store = stateManager.rainStartWatchPreferences
        return object : RainStartWatchRunner.Host {
            override fun loadState(): RainStartWatchState = store.load()
            override fun saveState(state: RainStartWatchState) = store.save(state)
            override suspend fun resolveRainVerdict(lat: Double, lon: Double, nowMs: Long): RainNow.Verdict =
                AndroidRainNow.verdict(
                    context = context,
                    lat = lat,
                    lon = lon,
                    displaySource = primarySource(stateManager),
                    nowMs = nowMs,
                    observationDao = observationDao,
                    radarStore = radarStore,
                )

            override fun strings(): RainStartWatchStrings = RainStartWatchStrings(
                title = context.getString(R.string.notify_rain_start_title),
                levelLight = context.getString(R.string.notify_rain_start_level_light),
                levelRain = context.getString(R.string.notify_rain_start_level_rain),
                levelHeavy = context.getString(R.string.notify_rain_start_level_heavy),
                bodyStationFormat = context.getString(R.string.notify_rain_start_body_station),
                bodyRadarFormat = context.getString(R.string.notify_rain_start_body_radar),
                bodyTomorrowFormat = context.getString(R.string.notify_rain_start_body_tomorrow),
            )

            override fun notifyUser(title: String, body: String): String =
                notifyOverride?.invoke(title, body) ?: "posted=${notify(context, title, body)}"

            override suspend fun log(tag: String, message: String, level: String) {
                appLogDao.log(tag, message, level)
            }
        }
    }

    private fun runner(
        context: Context,
        stateManager: WidgetStateManager,
        appLogDao: AppLogDao,
        observationDao: ObservationDao,
        radarStore: RadarNowSampler.Store,
        nowMs: () -> Long,
    ): RainStartWatchRunner =
        RainStartWatchRunner(
            host(context, stateManager, appLogDao, observationDao, radarStore),
            nowMs,
        )

    private fun primarySource(stateManager: WidgetStateManager): WeatherSource {
        val displayed = stateManager.getActiveDisplaySourceIds()
        return displayed.singleOrNull()
            ?.let { WeatherSource.fromId(it) }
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
            1,
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val sound = soundUri(context)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_weather_rain_now_10)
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
        Uri.parse("android.resource://${context.packageName}/${R.raw.rain_starting}")

    internal fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.notify_rain_start_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = context.getString(R.string.notify_rain_start_channel_description)
                setSound(soundUri(context), audioAttributes)
            },
        )
    }
}
