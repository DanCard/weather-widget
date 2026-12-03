package com.weatherwidget.widget

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.util.Log
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationServices
import com.weatherwidget.data.local.AppLogDao
import com.weatherwidget.data.local.LocationMatch
import com.weatherwidget.data.local.log
import com.weatherwidget.data.repository.SharedLocationResolver
import com.weatherwidget.ui.LocationUpdater
import com.weatherwidget.util.LocationMode
import com.weatherwidget.util.SharedPreferencesUtil
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Samples the cached Fused last-known location and moves the display location to it as soon as it
 * is no longer same-site with the active widget location
 * ([LocationMatch.sameSite][com.weatherwidget.data.local.LocationMatch]).
 *
 * **Immediately, with no readiness gate.** The handoff policy that used to hold a detected move
 * pending until the new site had "enough" data was removed 2026-08-28
 * (plans/260828-remove-the-location-handoff-policy.md): if the user is looking at the phone they
 * should see where they are. Fetch cost stays bounded by the battery-aware cadence, which is
 * location-scoped and therefore already treats a new site as due and a jittering fix as not.
 *
 * No handoff path here requests an active GPS fix: passive [lastLocation][com.google.android.gms.location.FusedLocationProviderClient.lastLocation]
 * reads don't power up GPS and don't trigger Samsung's "app got your precise location" notice.
 * (The only active fix in the app is the user-initiated "Use precise device location" button in
 * [ConfigActivity][com.weatherwidget.ui.ConfigActivity] — foreground and explicit.) The cache is
 * refreshed whenever any other app on the device obtains a fix, which is sufficient for
 * weather-granularity tracking; when the cache is empty the run is a no-op (best-effort).
 *
 * When the user pins a location (zip/address/coordinates → [LocationMode.FIXED]), both sampling paths
 * skip with an `outcome=skipped_pinned` breadcrumb so a deliberate choice is never clobbered.
 *
 * The location acquisition, permission check, and location application are injected so the decision
 * pipeline is unit-testable without Play services or WorkManager; production wiring in
 * [com.weatherwidget.di.AppModule] uses the defaults. Every run leaves a [LOG_TAG] breadcrumb in
 * app_logs recording the outcome, queryable from a pulled DB.
 */
class GpsResampler(
    private val appLogDao: AppLogDao,
    private val sharedLocationResolver: SharedLocationResolver,
    private val locationProvider: suspend (context: Context) -> Location? = ::awaitLastLocation,
    private val permissionChecker: (Context, String) -> Boolean = { context, permission ->
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    },
    private val applyLocation: (Context, Double, Double, String, Boolean) -> Boolean =
        { context, lat, lon, label, enqueueRefresh ->
            LocationUpdater.applyFollowDeviceLocation(context, lat, lon, label, enqueueRefresh)
    },
) {
    /**
     * Background entry point: permission check → cached location → [followDeviceIfMoved].
     *
     * [trigger] names the caller in the breadcrumb and, via [followDeviceIfMoved], decides whether a
     * move also enqueues a refresh: the periodic worker is already mid-sync so it fetches the new
     * location itself, while event-driven callers (charger plug-in, unlock) must ask for one. Keep
     * the worker's value as `"worker"` for that reason.
     */
    /**
     * [resample], rate-limited to at most once per [RESAMPLE_COOLDOWN_MS].
     *
     * Resampling used to be coupled to *sync kind*: it ran on full syncs and nowhere else, because
     * `FullSyncPipeline` listed the kinds it must not run in. That coupling was accidental. The
     * reason not to resample on every opportunistic tick, every paint and every screen-on is
     * **cost**, and cost is a rate question — so the limit belongs here, once, rather than being
     * re-expressed as a different exclusion list at each call site.
     *
     * The cooldown gates the *read*, never the result: a move already read is always applied.
     *
     * Sized against what it protects. [awaitLastLocation] is a cached read, and the expensive part
     * (reverse geocoding in [followDeviceIfMoved]) only runs when the site actually changed, which
     * is rare. A minute is enough to stop a burst of widget taps issuing a Play services call each,
     * and short enough that "the user picked up the phone" is still answered promptly.
     *
     * See plans/260828-detect-the-move-when-the-user-is-looking.md.
     */
    suspend fun maybeResample(context: Context, trigger: String): Boolean {
        val prefs = SharedPreferencesUtil.getPrefs(context, COOLDOWN_PREFS)
        val lastMs = prefs.getLong(KEY_LAST_RESAMPLE_MS, 0L)
        val nowMs = System.currentTimeMillis()
        // `nowMs < lastMs` catches a backwards clock, which would otherwise latch the cooldown on
        // until wall-clock time caught up again.
        if (lastMs != 0L && nowMs - lastMs in 0 until RESAMPLE_COOLDOWN_MS) {
            appLogDao.log(LOG_TAG, "outcome=skipped_cooldown trigger=$trigger ageMs=${nowMs - lastMs}")
            return false
        }
        prefs.edit().putLong(KEY_LAST_RESAMPLE_MS, nowMs).apply()
        return resample(context, trigger)
    }

    suspend fun resample(context: Context, trigger: String = "worker"): Boolean {
        if (!permissionChecker(context, Manifest.permission.ACCESS_FINE_LOCATION)) {
            appLogDao.log(LOG_TAG, "outcome=skipped_no_permission trigger=$trigger")
            return false
        }

        // Checked again in followDeviceIfMoved; checking here too skips the Play services call.
        if (LocationMode.get(context) == LocationMode.FIXED) {
            appLogDao.log(LOG_TAG, "outcome=skipped_pinned trigger=$trigger")
            return false
        }

        val location = locationProvider(context)
        if (location == null) {
            appLogDao.log(LOG_TAG, "outcome=no_fix mode=last_location trigger=$trigger")
            return false
        }
        return followDeviceIfMoved(context, location.latitude, location.longitude, trigger = trigger)
    }

    /**
     * Shared tail of the background and foreground sampling paths. A different fix becomes the
     * active location there and then.
     *
     * @return true when the active location changed.
     */
    suspend fun followDeviceIfMoved(context: Context, lat: Double, lon: Double, trigger: String): Boolean {
        if (LocationMode.get(context) == LocationMode.FIXED) {
            appLogDao.log(LOG_TAG, "outcome=skipped_pinned trigger=$trigger")
            return false
        }
        val ids = LocationUpdater.getWidgetIds(context)
        if (ids.isEmpty()) {
            // Its own token, not same_site: these breadcrumbs are how "why didn't it move?" gets
            // answered from a pulled database, and an outcome that names the wrong reason is worse
            // than no row at all.
            appLogDao.log(LOG_TAG, "outcome=skipped_no_widgets trigger=$trigger")
            return false
        }
        val stateManager = WidgetStateManager(context)
        // `getStoredWidgetLocation`, never `getWidgetLocation`: the latter falls back through the
        // legacy delta store, and used to fall through to the historical-POI list as well. Comparing a
        // fresh fix against an *inferred* coordinate is how a widget with no location reads as
        // "already located" — same site, no move, no escape from the no-location state for a user
        // standing exactly where the app could have fixed it. Null here is the real answer: a fresh fix
        // can never be the same site as nothing, so it falls through and is applied.
        val active = ActiveLocationResolver.current(context)
            ?: ids.toList().firstNotNullOfOrNull(stateManager::getStoredWidgetLocation)
        if (active != null && LocationMatch.sameSite(active.first, active.second, lat, lon)) {
            appLogDao.log(LOG_TAG, "outcome=same_site trigger=$trigger lat=$lat lon=$lon")
            return false
        }
        // Within the weather-site radius: the same weather, so not a move. Measured from the ACTIVE
        // site, never the last fix, so a walk in short steps cannot drift the site along with it.
        if (active != null && LocationMatch.sameWeatherSite(active.first, active.second, lat, lon)) {
            val distKm = com.weatherwidget.shared.observations.NwsObservationMapper
                .distanceKm(active.first, active.second, lat, lon)
            appLogDao.log(
                LOG_TAG,
                "outcome=same_weather_site trigger=$trigger lat=$lat lon=$lon distKm=${"%.2f".format(java.util.Locale.US, distKm)}",
            )
            return false
        }
        val label = try {
            sharedLocationResolver.fromCoordinates(lat, lon).label
        } catch (e: Exception) {
            // Don't fail silently: a revoked permission or geocoder error would otherwise just
            // show raw coordinates with no clue why. Surface it to logcat/bug report.
            Log.w(TAG, "Location label lookup failed for ($lat, $lon); using raw coordinates", e)
            String.format("%.4f, %.4f", lat, lon)
        }
        val applied = applyLocation(context, lat, lon, label, trigger != "worker")
        appLogDao.log(
            LOG_TAG,
            "outcome=location_moved trigger=$trigger lat=$lat lon=$lon label=$label applied=$applied",
            "INFO",
        )
        return applied
    }

    companion object {
        private const val TAG = "GpsResampler"

        /** app_logs tag; one row per resample attempt with an outcome= token. */
        const val LOG_TAG = "GPS_RESAMPLE"

        /** See [maybeResample]. */
        @VisibleForTesting
        internal const val RESAMPLE_COOLDOWN_MS = 60_000L

        private const val COOLDOWN_PREFS = "weather_prefs"
        private const val KEY_LAST_RESAMPLE_MS = "gps_resample_last_ms"

        /**
         * Production location source: the passive cached fix only. Suspends until the Play
         * services task completes; resolves null on any failure (best-effort, never throws).
         */
        suspend fun awaitLastLocation(context: Context): Location? {
            // Debug-only, and null in release — see DebugLocationOverride for why the seam has to be
            // inside the process. Checked before the Play services call rather than after: the point
            // is to stand in for a fix that never arrives on an emulator, so falling back to the real
            // read when the override is armed would defeat it.
            DebugLocationOverride.get(context)?.let { return it }
            // Never read Play Services' live FusedLocationProvider during instrumented tests: a
            // fire-and-forget paint-time resample from an earlier test reads the emulator's default
            // GPS fix (37.775, -122.419), reverse-geocodes it over the network, and writes it into
            // prefs right as NoLocationWidgetIntegrationTest asserts no location exists.
            // Unit tests of GpsResampler inject their own locationProvider and bypass this method.
            if (com.weatherwidget.data.local.WeatherDatabase.isTestingMode()) return null
            return realLastLocation(context)
        }

        private suspend fun realLastLocation(context: Context): Location? =
            try {
                val task = LocationServices.getFusedLocationProviderClient(context).lastLocation
                suspendCancellableCoroutine { cont ->
                    task.addOnCompleteListener { t ->
                        cont.resume(if (t.isSuccessful) t.result else null)
                    }
                }
            } catch (e: Exception) {
                null
            }
    }
}
