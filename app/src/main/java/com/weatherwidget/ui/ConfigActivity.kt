package com.weatherwidget.ui

import android.Manifest
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import com.weatherwidget.data.local.LocationMatch
import com.weatherwidget.data.model.RecentLocation
import com.weatherwidget.shared.settings.Platform
import com.weatherwidget.shared.util.CurrentLocationSetting
import com.weatherwidget.shared.util.HelpVideoLinks
import com.weatherwidget.shared.util.PreviousLocationToggle
import com.weatherwidget.shared.util.RecentLocationsHelper
import com.weatherwidget.util.SharedPreferencesUtil
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.Button
import android.widget.EditText
import android.widget.Filter
import android.widget.Filterable
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import com.google.android.gms.tasks.Task
import com.weatherwidget.R
import com.weatherwidget.data.local.AppLogDao
import com.weatherwidget.data.local.log
import com.weatherwidget.data.model.ResolvedLocation
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.util.FriendlyLocationName
import com.weatherwidget.util.LocationMode
import com.weatherwidget.widget.WeatherWidgetWorker
import com.weatherwidget.widget.WidgetStateManager
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.Locale
import javax.inject.Inject
import kotlin.coroutines.resume

/**
 * The location setup screen, serving two entry points:
 * - Widget configuration (APPWIDGET_CONFIGURE): saves to the single widget's prefs and completes
 *   the RESULT_OK handshake.
 * - Settings ("Set Location…", launched with [EXTRA_GLOBAL_CONFIG]): applies to all widgets via
 *   [LocationUpdater.applyToAllWidgets] and finishes without a result.
 *
 * "Use precise device location" sets [LocationMode.FOLLOW_DEVICE] (background sampling keeps
 * widgets tracking the device); search results and manual coordinates set [LocationMode.FIXED],
 * which pins the choice against that sampling.
 *
 * Widget setup auto-fills but never auto-exits: the device fix starts on open and, once
 * resolved, turns the GPS button into a one-tap "Use this location" confirm — the screen only
 * closes on an explicit user choice (confirm, search pick, or coordinates). An earlier version
 * saved and finished as soon as the auto-started fix resolved, which yanked the screen away
 * from users who wanted to pick a location. Only a user-tapped GPS request saves directly.
 *
 * Backing out of widget setup still completes the handshake ([completeWidgetAddOnExit]):
 * RESULT_CANCELED makes the launcher delete the pending widget, which users experience as
 * "adding the widget failed" after they'd already granted permissions (2026-07-09). Back in
 * global (Settings) mode remains "leave without changes".
 */
@AndroidEntryPoint
class ConfigActivity : AppCompatActivity() {
    private var appWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID
    private var isGlobalMode = false

    /** True while the fix flow was started by onCreate rather than a user tap. */
    private var autoFillFlow = false

    /** Device fix resolved by the auto-fill flow, awaiting the user's confirm tap. */
    private var prefetchedFix: LocationFixFlow.Coordinates? = null

    /**
     * True while the device fix runs (bounded by the [LocationFixFlow] timeouts). Back during it
     * asks to wait rather than cancelling it: the fix lives in this screen's lifecycle, and with
     * while-in-use permission it could not land after the screen is gone anyway
     * (plans/261022-setup-back-waits-for-running-location-fix.md).
     */
    private var fixInFlight = false

    /** Back during a fix chose Wait: save the fix when it lands and finish. */
    private var finishWhenFixLands = false

    /** The Wait/Skip question, while it is showing. */
    private var waitForFixDialog: AlertDialog? = null

    /** Set by [finishWithSuccess]; onDestroy logs any widget-add exit that never got here. */
    private var completedOk = false

    /** Guards the one-time setup network decision and duplicate save taps. */
    private var saveInProgress = false
    private var saveJob: Job? = null
    private var recentAdapter: RecentLocationAdapter? = null

    /** Opened by Settings' previous-location toggle: a completed save stamps the toggle as used. */
    private var fromLocationToggle = false

    @Inject
    lateinit var widgetStateManager: WidgetStateManager

    @Inject
    lateinit var appLogDao: AppLogDao

    @Inject
    lateinit var sharedLocationResolver: com.weatherwidget.data.repository.SharedLocationResolver

    @Inject
    lateinit var setupSourceSelector: SetupSourceSelector

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_config)

        setResult(RESULT_CANCELED)

        isGlobalMode = intent?.getBooleanExtra(EXTRA_GLOBAL_CONFIG, false) ?: false
        appWidgetId = intent?.extras?.getInt(
            AppWidgetManager.EXTRA_APPWIDGET_ID,
            AppWidgetManager.INVALID_APPWIDGET_ID,
        ) ?: AppWidgetManager.INVALID_APPWIDGET_ID

        logConfig(
            "OPEN widget=$appWidgetId global=$isGlobalMode " +
                "finePerm=${hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)} " +
                "bgPerm=${hasPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION)}",
        )

        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID && !isGlobalMode) {
            logConfig("RESULT outcome=invalid_widget_id", "WARN")
            finish()
            return
        }

        if (isGlobalMode) {
            findViewById<TextView>(R.id.config_title).setText(R.string.widget_location_title)
        }

        setupViews()

        if (isGlobalMode && savedInstanceState == null) {
            startLocationToggleIfRequested()
        }

        // Initial widget setup defaults to the precise-location flow: most users want the widget
        // to follow the device, so kick off permissions → fix right away. The auto-fill flow
        // only pre-resolves the fix for a one-tap confirm — it never saves or finishes on its
        // own. Never auto-start from the Settings entry (savedInstanceState guard avoids
        // re-firing on configuration changes).
        if (!isGlobalMode && savedInstanceState == null) {
            autoFillFlow = true
            checkAndRequestLocationPermissions()
        }

        // System back (gesture or hardware key) must take the same save-and-complete path as
        // the in-app back button; the default dispatcher behavior would finish RESULT_CANCELED.
        if (!isGlobalMode) {
            onBackPressedDispatcher.addCallback(
                this,
                object : OnBackPressedCallback(true) {
                    override fun handleOnBackPressed() {
                        completeWidgetAddOnExit("system_back")
                    }
                },
            )
        }
    }

    private fun setupViews() {
        val useGpsButton = findViewById<Button>(R.id.use_gps_button)
        val searchInput = findViewById<AutoCompleteTextView>(R.id.location_search_input)
        val searchButton = findViewById<Button>(R.id.search_location_button)
        val latInput = findViewById<EditText>(R.id.lat_input)
        val lonInput = findViewById<EditText>(R.id.lon_input)
        val useCoordinatesButton = findViewById<Button>(R.id.use_coordinates_button)

        setupRecentLocationsAutocomplete(searchInput)
        // Flatten pasted multi-line addresses ("7900 East Princess Drive\nScottsdale, 85255 AZ\nUnit 1182.1")
        // into comma-separated segments before singleLine strips or truncates the newlines.
        val multilinePasteFilter = android.text.InputFilter { source, start, end, _, _, _ ->
            val slice = source.subSequence(start, end).toString()
            if (slice.contains('\n') || slice.contains('\r')) {
                com.weatherwidget.data.repository.AddressQueryCleaner.flattenMultilineInput(slice)
            } else {
                null
            }
        }
        searchInput.filters = searchInput.filters + multilinePasteFilter

        findViewById<TextView>(R.id.current_location_label).text =
            LocationUpdater.describeCurrentLocation(this)
        // Enrich with a reverse-geocoded place name once resolved (instant when cached).
        lifecycleScope.launch {
            val resolved = LocationUpdater.describeCurrentLocationResolved(this@ConfigActivity, sharedLocationResolver)
            findViewById<TextView>(R.id.current_location_label).text = resolved
        }

        // Widget-add: back saves a best-effort location so the pending widget survives.
        // Global (Settings) mode: leave without changes.
        findViewById<ImageButton>(R.id.config_back_button).setOnClickListener {
            if (isGlobalMode) {
                logConfig("BACK_TAP widget=$appWidgetId global=true")
                finish()
            } else {
                completeWidgetAddOnExit("back_tap")
            }
        }

        useGpsButton.setOnClickListener {
            // Confirm tap on an auto-filled fix: the coordinates are already resolved.
            prefetchedFix?.let { fix ->
                saveDeviceFix(fix.lat, fix.lon)
                return@setOnClickListener
            }
            autoFillFlow = false
            checkAndRequestLocationPermissions()
        }

        searchButton.setOnClickListener {
            val query = searchInput.text.toString().trim()
            if (query.isEmpty()) {
                Toast.makeText(this, getString(R.string.location_search_hint), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            searchButton.isEnabled = false
            lifecycleScope.launch {
                val results = try {
                    sharedLocationResolver.searchText(query)
                } catch (e: Exception) {
                    logConfig("SEARCH_FAILED query=\"$query\" error=${e.javaClass.simpleName}: ${e.message}")
                    searchButton.isEnabled = true
                    Toast.makeText(this@ConfigActivity, getString(R.string.location_search_failed), Toast.LENGTH_LONG).show()
                    return@launch
                }
                searchButton.isEnabled = true
                if (results.isEmpty()) {
                    Toast.makeText(this@ConfigActivity, getString(R.string.location_search_no_results), Toast.LENGTH_SHORT).show()
                } else {
                    // A single match still goes through the dialog so the user confirms the label.
                    // The title has to say this is a choice: with the raw query as the title the
                    // list read as search output and users did not realise a tap was required.
                    val title = if (results.size == 1) {
                        getString(R.string.location_search_confirm_title)
                    } else {
                        getString(R.string.location_search_choose_title, results.size)
                    }
                    AlertDialog.Builder(this@ConfigActivity)
                        .setTitle(title)
                        .setAdapter(LocationChoiceAdapter(this@ConfigActivity, results)) { _, which ->
                            val chosen = results[which]
                            saveChosenLocation(chosen.lat, chosen.lon, chosen.label, LocationMode.FIXED)
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                }
            }
        }

        searchInput.setOnEditorActionListener { _, actionId, event ->
            val isEnter = event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_SEARCH || isEnter) {
                if (searchButton.isEnabled) {
                    searchButton.performClick()
                }
                true
            } else {
                false
            }
        }

        useCoordinatesButton.setOnClickListener {
            val lat = latInput.text.toString().toDoubleOrNull()
            val lon = lonInput.text.toString().toDoubleOrNull()
            if (lat != null && lat in -90.0..90.0 && lon != null && lon in -180.0..180.0) {
                lifecycleScope.launch {
                    try {
                        val resolved = sharedLocationResolver.fromCoordinates(lat, lon)
                        Toast.makeText(this@ConfigActivity, getString(R.string.location_label_toast, resolved.label), Toast.LENGTH_LONG).show()
                        saveChosenLocation(lat, lon, resolved.label, LocationMode.FIXED)
                    } catch (e: Exception) {
                        Toast.makeText(this@ConfigActivity, getString(R.string.saving_coordinates_offline), Toast.LENGTH_SHORT).show()
                        saveChosenLocation(lat, lon, null, LocationMode.FIXED)
                    }
                }
            } else {
                Toast.makeText(this, getString(R.string.invalid_coordinates_range), Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<Button>(R.id.config_watch_video_button).setOnClickListener {
            val isPortrait = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
            val url = HelpVideoLinks.overviewUrl(Platform.ANDROID, isPortrait = isPortrait)
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (e: Exception) {
                Toast.makeText(this, getString(R.string.support_development_no_browser, url), Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun checkAndRequestLocationPermissions() {
        val fineLocationGranted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        if (!fineLocationGranted) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                LOCATION_PERMISSION_REQUEST
            )
        } else {
            checkAndRequestBackgroundLocation()
        }
    }

    private fun checkAndRequestBackgroundLocation() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val backgroundLocationGranted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.ACCESS_BACKGROUND_LOCATION
            ) == PackageManager.PERMISSION_GRANTED

            if (!backgroundLocationGranted) {
                showBackgroundLocationDisclosureDialog()
            } else {
                getCurrentLocation()
            }
        } else {
            getCurrentLocation()
        }
    }

    private fun showBackgroundLocationDisclosureDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.background_location_disclosure_title)
            .setMessage(R.string.background_location_disclosure_desc)
            .setPositiveButton(R.string.allow) { _, _ ->
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION),
                    BACKGROUND_LOCATION_PERMISSION_REQUEST
                )
            }
            .setNegativeButton(R.string.no_thanks) { _, _ ->
                getCurrentLocation() // Proceed with foreground only
            }
            .show()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        when (requestCode) {
            LOCATION_PERMISSION_REQUEST -> {
                logConfig("PERM_RESULT request=fine granted=$granted widget=$appWidgetId")
                if (granted) {
                    checkAndRequestBackgroundLocation()
                } else {
                    Toast.makeText(this, getString(R.string.location_permission_required), Toast.LENGTH_SHORT).show()
                }
            }
            BACKGROUND_LOCATION_PERMISSION_REQUEST -> {
                logConfig("PERM_RESULT request=background granted=$granted widget=$appWidgetId")
                getCurrentLocation() // Proceed regardless, system handles denied state
            }
        }
    }

    private fun getCurrentLocation() {
        if (ActivityCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_FINE_LOCATION,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        // The fix runs while the user is looking at this screen; the button itself must show
        // the in-flight state. A toast alone disappears in 2s while the fix can legitimately
        // take up to the LocationFixFlow timeouts, and a silently-disabled button reads as
        // broken — users back out, which cancels the widget-add handshake.
        val useGpsButton = findViewById<Button>(R.id.use_gps_button)
        useGpsButton.isEnabled = false
        useGpsButton.setText(R.string.getting_location)

        val stages = locationStagesForTesting ?: fusedLocationStages()
        val startMs = SystemClock.elapsedRealtime()

        val isAutoFill = autoFillFlow
        // Unowned log: the GPS_FIX outcome below is lifecycle-scoped and vanishes if the user
        // backs out mid-fix, so the flow's start must land independently.
        logConfig("FIX_START mode=${if (isAutoFill) "auto" else "manual"} widget=$appWidgetId")
        showFixProgress(true)
        lifecycleScope.launch {
            val outcome = LocationFixFlow().resolve(
                activeFix = stages.activeFix,
                cachedFix = stages.cachedFix,
            )
            showFixProgress(false)
            // Back was tapped during the fix: the user is leaving. Wait chosen, or the question
            // still up, means they want this fix — save it and finish. With the question still up
            // and no fix, finish as Skip would have. Wait and no fix: stay, with the options below.
            val askedToLeave = waitForFixDialog?.isShowing == true
            waitForFixDialog?.dismiss()
            waitForFixDialog = null
            if (finishWhenFixLands || askedToLeave) {
                finishWhenFixLands = false
                when {
                    outcome is LocationFixFlow.Outcome.Fix -> {
                        logConfig("BACK_WAIT choice=fix_landed widget=$appWidgetId")
                        saveDeviceFix(outcome.coordinates.lat, outcome.coordinates.lon)
                        return@launch
                    }
                    askedToLeave -> {
                        logConfig("BACK_WAIT choice=no_fix widget=$appWidgetId")
                        finishWidgetAddWithBestLocation("no_fix")
                        return@launch
                    }
                    else -> logConfig("BACK_WAIT choice=no_fix widget=$appWidgetId")
                }
            }
            appLogDao.log(
                "CONFIG",
                "GPS_FIX outcome=${outcome.source} mode=${if (isAutoFill) "auto" else "manual"} " +
                    "elapsedMs=${SystemClock.elapsedRealtime() - startMs} widget=$appWidgetId global=$isGlobalMode",
            )
            when (outcome) {
                is LocationFixFlow.Outcome.Fix ->
                    if (isAutoFill) {
                        offerPrefetchedFix(outcome.coordinates)
                    } else {
                        saveDeviceFix(outcome.coordinates.lat, outcome.coordinates.lon)
                    }
                LocationFixFlow.Outcome.NoFix ->
                    if (isAutoFill) {
                        // Leave the screen open with all options; no location is saved.
                        useGpsButton.isEnabled = true
                        useGpsButton.setText(R.string.use_precise_location)
                        Toast.makeText(this@ConfigActivity, getString(R.string.location_fix_failed), Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this@ConfigActivity, getString(R.string.location_fix_failed_default), Toast.LENGTH_SHORT).show()
                        // Still FOLLOW_DEVICE — a later sampled fix can replace the placeholder
                        // with a real fix. The placeholder is now "unset", not Google HQ: the widget
                        // shows a no-location message instead of another town's weather.
                        saveNoLocation(LocationMode.FOLLOW_DEVICE)
                    }
            }
        }
    }

    /**
     * The real fix stages, backed by the fused-location client.
     *
     * Active fix, deliberately: this is the ONE exception to the app's passive-lastLocation
     * rule. Samsung's "app got your precise location" notice targets background access; here
     * the user explicitly tapped "Use precise device location" in a foreground screen (or is
     * on the auto-filled setup screen for the widget they just added), so a fresh fix is
     * expected. Every background path must stay passive (see GpsResampler).
     */
    private fun fusedLocationStages(): LocationStages {
        val client = LocationServices.getFusedLocationProviderClient(this)
        return LocationStages(
            activeFix = { client.activeFixOrNull() },
            cachedFix = { client.lastLocation.awaitOrNull()?.toCoordinates() },
        )
    }

    private fun showFixProgress(running: Boolean) {
        fixInFlight = running
        findViewById<View>(R.id.location_progress_row)?.visibility = if (running) View.VISIBLE else View.GONE
        if (running) {
            val seconds = (LocationFixFlow.ACTIVE_FIX_TIMEOUT_MS + LocationFixFlow.CACHED_FIX_TIMEOUT_MS) / 1000
            findViewById<TextView>(R.id.location_progress_text)?.text =
                getString(R.string.location_progress_hint, seconds.toInt())
        }
    }

    /** Back during a running fix: Wait for it, or Skip and leave with no location. */
    private fun askToWaitForFix(trigger: String) {
        logConfig("BACK_DURING_FIX trigger=$trigger widget=$appWidgetId")
        waitForFixDialog = AlertDialog.Builder(this)
            .setTitle(R.string.location_wait_title)
            .setMessage(R.string.location_wait_message)
            .setPositiveButton(R.string.location_wait_button) { _, _ ->
                waitForFixDialog = null
                finishWhenFixLands = true
                logConfig("BACK_WAIT choice=wait widget=$appWidgetId")
            }
            .setNegativeButton(R.string.location_skip_button) { _, _ ->
                waitForFixDialog = null
                logConfig("BACK_WAIT choice=skip widget=$appWidgetId")
                finishWidgetAddWithBestLocation(trigger)
            }
            // Back on the question is a second back: leave now.
            .setOnCancelListener {
                waitForFixDialog = null
                logConfig("BACK_WAIT choice=second_back widget=$appWidgetId")
                finishWidgetAddWithBestLocation(trigger)
            }
            .show()
    }

    /** Auto-fill resolved: surface the fix and wait for the user's confirm tap. */
    private fun offerPrefetchedFix(fix: LocationFixFlow.Coordinates) {
        prefetchedFix = fix
        val coordsText = String.format(Locale.US, "%.4f, %.4f", fix.lat, fix.lon)
        findViewById<TextView>(R.id.current_location_label).text =
            getString(R.string.location_found_label, coordsText)
        // Upgrade the coordinates to "Name (coords)" once the reverse geocode lands, unless a
        // newer fix has replaced this one in the meantime.
        lifecycleScope.launch {
            val name = FriendlyLocationName.resolve(this@ConfigActivity, sharedLocationResolver, fix.lat, fix.lon)
            if (name != null && prefetchedFix == fix) {
                findViewById<TextView>(R.id.current_location_label).text =
                    getString(R.string.location_found_label, "$name ($coordsText)")
            }
        }
        val useGpsButton = findViewById<Button>(R.id.use_gps_button)
        useGpsButton.isEnabled = true
        useGpsButton.setText(R.string.use_this_location)
    }

    private suspend fun com.google.android.gms.location.FusedLocationProviderClient.activeFixOrNull(): LocationFixFlow.Coordinates? {
        val cancellation = CancellationTokenSource()
        return try {
            getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, cancellation.token)
                .awaitOrNull()
                ?.toCoordinates()
        } finally {
            // Reached on LocationFixFlow timeout too: stop the GPS request instead of
            // leaving it running after we've moved on to the cached fix.
            cancellation.cancel()
        }
    }

    private fun android.location.Location.toCoordinates() =
        LocationFixFlow.Coordinates(latitude, longitude)

    /** Failure and cancellation both resolve to null; LocationFixFlow treats null as "next stage". */
    private suspend fun <T> Task<T>.awaitOrNull(): T? =
        suspendCancellableCoroutine { cont ->
            addOnCompleteListener { task ->
                cont.resume(if (task.isSuccessful) task.result else null)
            }
        }

    /**
     * Single save sink for all four options. The application has one active location: its worker,
     * startup renderer, Settings surface, and GPS handoff all operate on one site. Coordinates are
     * replicated into the per-widget preference keys for compatibility, but every save synchronizes
     * all placed widgets rather than creating unsupported per-widget locations.
     */
    /**
     * "Use precise device location": follow the device from here on. A fix within
     * [LocationMatch.WEATHER_SITE_RADIUS_KM] of the active site keeps that site — the same weather —
     * rather than writing a new one a few hundred metres away (Warsaw centre -> Wola, 2026-09-29,
     * started an empty cache). Searched and typed-in places keep their exact coordinates.
     */
    private fun saveDeviceFix(lat: Double, lon: Double) {
        val active = com.weatherwidget.widget.ActiveLocationResolver.current(this)
        if (active != null && LocationMatch.sameWeatherSite(active.first, active.second, lat, lon)) {
            logConfig(
                "DEVICE_FIX snapped_to_active_site fixLat=$lat fixLon=$lon siteLat=${active.first} siteLon=${active.second}",
            )
            saveChosenLocation(active.first, active.second, null, LocationMode.FOLLOW_DEVICE)
            return
        }
        saveChosenLocation(lat, lon, null, LocationMode.FOLLOW_DEVICE)
    }

    /**
     * Settings' "↔ Place" button lands here with the target in the extras and runs the same save the
     * recents dropdown ("↔ Follow device": the "Use device location" button) would, so the toggle has
     * no save path of its own (plans/261126-previous-location-toggle.md).
     */
    private fun startLocationToggleIfRequested() {
        val extras = intent?.extras ?: return
        if (extras.getBoolean(EXTRA_TOGGLE_FOLLOW_DEVICE, false)) {
            fromLocationToggle = true
            logConfig("LOCATION_TOGGLE start target=follow-device")
            autoFillFlow = false
            checkAndRequestLocationPermissions()
            return
        }
        if (!extras.containsKey(EXTRA_TOGGLE_LAT) || !extras.containsKey(EXTRA_TOGGLE_LON)) return
        val lat = extras.getDouble(EXTRA_TOGGLE_LAT)
        val lon = extras.getDouble(EXTRA_TOGGLE_LON)
        val label = extras.getString(EXTRA_TOGGLE_LABEL)
        fromLocationToggle = true
        logConfig("LOCATION_TOGGLE start target=$lat,$lon label=\"$label\"")
        // The toggle already knows the place: no reverse-geocode round trip for the toast name.
        saveChosenLocation(lat, lon, label, LocationMode.FIXED, knownFriendlyName = label?.let(PreviousLocationToggle::shortLabel))
    }

    private fun saveChosenLocation(
        lat: Double,
        lon: Double,
        label: String?,
        mode: String,
        knownFriendlyName: String? = null,
    ) {
        // Captured before LocationMode.set overwrites it: the recents stamp the setting being left.
        val leaving = LocationUpdater.currentSetting(this)
        if (isGlobalMode) {
            LocationMode.set(this, mode)
            lifecycleScope.launch {
                // Same coverage check as widget-add: a Settings location change used to skip it,
                // so moving from the US to e.g. Lviv left NWS enabled (and displayed) even though
                // api.weather.gov 404s for the point — the widget kept painting the old site's
                // NWS forecast under the new label.
                applySetupSourceSelection(lat, lon, LocationUpdater.getWidgetIds(this@ConfigActivity))
                val resolvedLabel = label ?: try {
                    sharedLocationResolver.fromCoordinates(lat, lon).label
                } catch (e: Exception) {
                    String.format(Locale.US, "%.4f, %.4f", lat, lon)
                }
                // "Mountain View, California" for the toast; the full label is what gets stored.
                val friendlyName = knownFriendlyName
                    ?: runCatching { sharedLocationResolver.friendlyName(lat, lon) }.getOrNull()
                finishGlobalSave(lat, lon, resolvedLabel, mode, friendlyName, leaving)
            }
            return
        }

        if (saveInProgress || completedOk) {
            logConfig("SAVE_IGNORED widget=$appWidgetId inProgress=$saveInProgress completed=$completedOk")
            return
        }
        saveInProgress = true
        setSaveControlsEnabled(false)

        val widgetIds =
            (LocationUpdater.getWidgetIds(this).toList() + appWidgetId)
                .filter { it != AppWidgetManager.INVALID_APPWIDGET_ID }
                .distinct()
                .toIntArray()
        var saveSucceeded = false
        saveJob = lifecycleScope.launch {
            applySetupSourceSelection(lat, lon, widgetIds) ?: return@launch
            LocationMode.set(this@ConfigActivity, mode)
            persistWidgetLocation(lat, lon, label, mode, widgetIds, leaving)
            saveSucceeded = true
            checkAndPromptBackgroundDataRestrictions {
                finishWithSuccess()
            }
        }.also { job ->
            job.invokeOnCompletion {
                if (!saveSucceeded && !completedOk) {
                    runOnUiThread {
                        saveInProgress = false
                        setSaveControlsEnabled(true)
                    }
                }
            }
        }
    }

    /**
     * Probes source coverage for the new site (NWS is US-only; see [SetupSourceSelector]) and
     * rewrites the visible-source order for [widgetIds] accordingly. Returns null only when the
     * coroutine was cancelled mid-check, in which case nothing was written.
     */
    private suspend fun applySetupSourceSelection(
        lat: Double,
        lon: Double,
        widgetIds: IntArray,
    ): SetupSourceSelection? {
        val startedAt = SystemClock.elapsedRealtime()
        // The enabled list, not the location-filtered one: this writes it back.
        val currentSources = widgetStateManager.getEnabledSourcesOrder()
        val selection = try {
            setupSourceSelectorForTesting?.invoke(currentSources, lat, lon)
                ?: setupSourceSelector.select(
                    currentSources, lat, lon,
                    // Still the old site: the new one is persisted after this check.
                    previous = com.weatherwidget.widget.ActiveLocationResolver.current(this),
                )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            SetupSourceSelection(
                sources = currentSources,
                nwsCoverage = SetupNwsCoverage.INCONCLUSIVE,
                reason = "selector_${e.javaClass.simpleName}",
            )
        }
        if (!currentCoroutineContext().isActive) return null

        val sourceChanged = selection.sources != currentSources
        logSetupDecision(
            "widget=$appWidgetId global=$isGlobalMode lat=$lat lon=$lon " +
                "result=${selection.nwsCoverage.name.lowercase(Locale.US)} " +
                "weatherapi=${selection.weatherApiAvailability.name.lowercase(Locale.US)} " +
                "reason=${selection.reason ?: "none"} " +
                "sourceChange=${if (sourceChanged) "updated" else "none"} " +
                "elapsedMs=${SystemClock.elapsedRealtime() - startedAt}",
        )

        widgetStateManager.setVisibleSourcesOrderForSetup(selection.sources, widgetIds)
        return selection
    }

    private fun persistWidgetLocation(
        lat: Double,
        lon: Double,
        label: String?,
        mode: String,
        widgetIds: IntArray,
        leaving: CurrentLocationSetting,
    ) {
        LocationUpdater.applyActiveLocationToAllWidgets(
            context = this,
            lat = lat,
            lon = lon,
            label = label,
            ids = widgetIds,
        )

        val recentLabel = label ?: String.format(Locale.US, "%.4f, %.4f", lat, lon)
        widgetStateManager.addRecentLocation(
            RecentLocation(lat, lon, recentLabel, followDevice = mode == LocationMode.FOLLOW_DEVICE),
            leaving = leaving,
        )

        lifecycleScope.launch {
            appLogDao.log("CONFIG", "Widget $appWidgetId configured with lat=$lat, lon=$lon mode=$mode")
        }
    }

    private fun setSaveControlsEnabled(enabled: Boolean) {
        findViewById<Button>(R.id.use_gps_button)?.isEnabled = enabled
        findViewById<Button>(R.id.search_location_button)?.isEnabled = enabled
        findViewById<Button>(R.id.use_coordinates_button)?.isEnabled = enabled
        findViewById<AutoCompleteTextView>(R.id.location_search_input)?.isEnabled = enabled
        findViewById<EditText>(R.id.lat_input)?.isEnabled = enabled
        findViewById<EditText>(R.id.lon_input)?.isEnabled = enabled
    }

    /**
     * Completes the flow with **no location recorded at all** — the replacement for writing the
     * Google-HQ placeholder. [mode] stays FOLLOW_DEVICE, so `GpsResampler` keeps sampling: with no
     * stored coordinates to compare against, the next cached fix cannot be "the same site we already
     * show" and is proposed as a candidate.
     *
     * In widget-add mode this still finishes with RESULT_OK: cancelling would make the launcher delete
     * the pending widget, and a widget showing "No location — tap to set" is far better than no widget.
     */
    private fun saveNoLocation(mode: String) {
        LocationMode.set(this, mode)
        val widgetIds =
            (LocationUpdater.getWidgetIds(this).toList() + appWidgetId)
                .filter { it != AppWidgetManager.INVALID_APPWIDGET_ID }
                .distinct()
                .toIntArray()
        LocationUpdater.clearActiveLocationForAllWidgets(this, widgetIds)
        lifecycleScope.launch {
            appLogDao.log("CONFIG", "Widget $appWidgetId saved with no location mode=$mode")
        }
        if (isGlobalMode) {
            finish()
        } else {
            finishWithSuccess()
        }
    }

    private fun finishGlobalSave(
        lat: Double,
        lon: Double,
        label: String,
        mode: String,
        friendlyName: String?,
        leaving: CurrentLocationSetting,
    ) {
        // Name the place: "Location updated" alone left users unsure what was actually chosen.
        val displayName = friendlyName ?: label.takeUnless { FriendlyLocationName.isCoordinateLabel(it) }
        // Recents keep what the user chose ("860 Avery Dr, Mountain View, CA 94043"), as on desktop:
        // the dropdown filters by label, so storing only the city made the address unfindable.
        val recentLabel = label.takeUnless { FriendlyLocationName.isCoordinateLabel(it) } ?: displayName ?: label
        val chosen = RecentLocation(lat, lon, recentLabel, followDevice = mode == LocationMode.FOLLOW_DEVICE)
        if (fromLocationToggle) {
            val nowMs = System.currentTimeMillis()
            val line = PreviousLocationToggle.usedLogLine(leaving, chosen, widgetStateManager.getLastLocationToggleAt())
            logConfig(line)
            widgetStateManager.markLocationToggleUsed(nowMs)
        }
        widgetStateManager.addRecentLocation(chosen, leaving = leaving)
        // applyToAllWidgets enqueues its own force-refresh worker, and paints "Getting weather for
        // {place}…" on the widgets meanwhile when the new site has nothing cached for today. The
        // toast says the same thing unconditionally: a site that IS cached keeps its graph, so the
        // toast is the only sign the save registered and a fetch is under way (desktop parity:
        // the popup's location banner).
        LocationUpdater.applyToAllWidgets(this, lat, lon, label, displayName = displayName)
        lifecycleScope.launch {
            appLogDao.log("CONFIG", "Global location set lat=$lat lon=$lon mode=$mode label=$label")
        }
        val message = if (displayName != null) {
            getString(R.string.widget_fetching_location, displayName)
        } else {
            getString(R.string.location_saved_success)
        }
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        finish()
    }

    private fun triggerWidgetUpdate() {
        val workRequest = OneTimeWorkRequestBuilder<WeatherWidgetWorker>().build()
        WorkManager.getInstance(this).enqueue(workRequest)
    }

    /**
     * Back during widget-add while a device fix is still running first asks Wait / Skip
     * ([askToWaitForFix]); a second back leaves at once.
     *
     * Back during widget-add completes the handshake with the best location available instead
     * of cancelling (RESULT_CANCELED = launcher deletes the pending widget):
     * - the prefetched device fix, if the auto-fill flow resolved one;
     * - nothing, if the user has a pinned (FIXED) location — [ActiveLocationResolver] already
     *   covers the new widget from the other widgets' prefs, and writing FOLLOW_DEVICE here
     *   would unpin every widget;
     * - otherwise FOLLOW_DEVICE with **no location recorded**, which a later sampled fix replaces
     *   with a real one (same as the manual GPS-failure path). The widget paints "No location — tap to
     *   set" until then; it used to be given Google-HQ coordinates and shown Mountain View's weather.
     */
    private fun completeWidgetAddOnExit(trigger: String) {
        if (fixInFlight && prefetchedFix == null) {
            if (finishWhenFixLands) {
                // Back again while waiting: leave now.
                finishWhenFixLands = false
                logConfig("BACK_WAIT choice=second_back widget=$appWidgetId")
            } else {
                askToWaitForFix(trigger)
                return
            }
        }
        finishWidgetAddWithBestLocation(trigger)
    }

    private fun finishWidgetAddWithBestLocation(trigger: String) {
        val cancelledPendingCheck = saveInProgress
        if (cancelledPendingCheck) {
            saveJob?.cancel()
            saveJob = null
            saveInProgress = false
            setSaveControlsEnabled(true)
            logConfig("BACK_SAVE_CANCELLED_CHECK trigger=$trigger widget=$appWidgetId")
        }
        val fix = prefetchedFix
        val pinned = LocationMode.get(this) == LocationMode.FIXED
        logConfig("BACK_SAVE trigger=$trigger widget=$appWidgetId usedFix=${fix != null} pinned=$pinned")
        when {
            fix != null && cancelledPendingCheck ->
                finishWidgetLocationWithoutSourceCheck(fix.lat, fix.lon, null, LocationMode.FOLLOW_DEVICE)
            fix != null -> saveChosenLocation(fix.lat, fix.lon, null, LocationMode.FOLLOW_DEVICE)
            pinned -> {
                triggerWidgetUpdate()
                finishWithSuccess()
            }
            // No fix and not pinned: complete the widget-add handshake with no location at all, so the
            // launcher keeps the widget and it paints the no-location state until device sampling or the
            // user supplies one. Both branches are the same write now — the source-check that
            // distinguished them has no coordinates to check.
            else -> saveNoLocation(LocationMode.FOLLOW_DEVICE)
        }
    }

    private fun finishWidgetLocationWithoutSourceCheck(
        lat: Double,
        lon: Double,
        label: String?,
        mode: String,
    ) {
        val widgetIds =
            (LocationUpdater.getWidgetIds(this).toList() + appWidgetId)
                .filter { it != AppWidgetManager.INVALID_APPWIDGET_ID }
                .distinct()
                .toIntArray()
        val leaving = LocationUpdater.currentSetting(this)
        LocationMode.set(this, mode)
        persistWidgetLocation(lat, lon, label, mode, widgetIds, leaving)
        finishWithSuccess()
    }

    private fun checkAndPromptBackgroundDataRestrictions(onComplete: () -> Unit) {
        val prefs = SharedPreferencesUtil.getPrefs(this, "weather_prefs")
        val alreadyPrompted = prefs.getBoolean(KEY_BACKGROUND_DATA_PROMPTED, false)
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val isWhitelisted = cm?.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_WHITELISTED

        if (alreadyPrompted || isWhitelisted || isFinishing || isDestroyed) {
            onComplete()
            return
        }

        prefs.edit().putBoolean(KEY_BACKGROUND_DATA_PROMPTED, true).apply()

        var handled = false
        fun completeOnce() {
            if (!handled) {
                handled = true
                onComplete()
            }
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.background_data_disclosure_title)
            .setMessage(R.string.background_data_disclosure_desc)
            .setPositiveButton(R.string.settings) { _, _ ->
                val intent = Intent(Settings.ACTION_IGNORE_BACKGROUND_DATA_RESTRICTIONS_SETTINGS).apply {
                    data = Uri.parse("package:$packageName")
                }
                try {
                    startActivity(intent)
                } catch (e: Exception) {
                    val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    runCatching { startActivity(fallback) }
                }
                completeOnce()
            }
            .setNegativeButton(R.string.no_thanks) { _, _ ->
                completeOnce()
            }
            .setOnDismissListener {
                completeOnce()
            }
            .show()
    }

    private fun finishWithSuccess() {
        completedOk = true
        logConfig("RESULT outcome=saved widget=$appWidgetId", "INFO")
        val resultValue = Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
        setResult(RESULT_OK, resultValue)
        finish()
    }

    /**
     * Catch-all for any exit that skipped [finishWithSuccess]. Back now saves-and-completes
     * via [completeWidgetAddOnExit], so this fires only for the leftover paths (task
     * swipe-away, launcher timeout) where RESULT_CANCELED still makes the launcher delete
     * the pending widget.
     */
    override fun onDestroy() {
        if (isFinishing && !isGlobalMode && !completedOk &&
            appWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID
        ) {
            logConfig(
                "RESULT outcome=cancelled widget=$appWidgetId prefetchedFix=${prefetchedFix != null} " +
                    "— launcher will delete the pending widget",
                "WARN",
            )
        }
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        recentAdapter?.updateRecents(widgetStateManager.getRecentLocations())
    }

    private fun setupRecentLocationsAutocomplete(searchInput: AutoCompleteTextView) {
        val adapter = RecentLocationAdapter(this, widgetStateManager.getRecentLocations())
        recentAdapter = adapter
        searchInput.setAdapter(adapter)
        searchInput.threshold = 0

        searchInput.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus && (recentAdapter?.count ?: 0) > 0 && !isFinishing) {
                searchInput.post {
                    if (searchInput.hasFocus() && (recentAdapter?.count ?: 0) > 0 && !isFinishing) {
                        searchInput.showDropDown()
                    }
                }
            }
        }
        searchInput.setOnClickListener {
            if ((recentAdapter?.count ?: 0) > 0 && !searchInput.isPopupShowing && !isFinishing) {
                searchInput.showDropDown()
            }
        }
        searchInput.setOnItemClickListener { _, _, position, _ ->
            val chosen = recentAdapter?.getItem(position) ?: return@setOnItemClickListener
            searchInput.setText(chosen.label)
            saveChosenLocation(chosen.lat, chosen.lon, chosen.label, LocationMode.FIXED)
        }
    }

    private fun hasPermission(permission: String) =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    /**
     * Fire-and-forget breadcrumb on an unowned scope: finish-path logs must outlive
     * lifecycleScope, which is cancelled at onDestroy before the DB insert runs.
     */
    private fun logConfig(message: String, level: String = "DEBUG") {
        CoroutineScope(Dispatchers.IO).launch {
            appLogDao.log("CONFIG", message, level)
        }
    }

    private fun logSetupDecision(message: String) {
        CoroutineScope(Dispatchers.IO).launch {
            appLogDao.log("NWS_SETUP_CHECK", message)
        }
    }

    /** The two [LocationFixFlow] stages, as a swappable pair. */
    internal class LocationStages(
        val activeFix: suspend () -> LocationFixFlow.Coordinates?,
        val cachedFix: suspend () -> LocationFixFlow.Coordinates?,
    )

    /**
     * One bordered card per search match — name in bold, coordinates beneath, "USE" on the right.
     * Plain `setItems` rows had no separation, so a wrapped label and the next result read as one
     * paragraph and users did not see that there were several options to tap.
     */
    private class LocationChoiceAdapter(
        context: Context,
        results: List<ResolvedLocation>,
    ) : ArrayAdapter<ResolvedLocation>(context, R.layout.item_location_choice, results) {
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView
                ?: LayoutInflater.from(context).inflate(R.layout.item_location_choice, parent, false)
            val item = getItem(position)!!
            row.findViewById<TextView>(R.id.location_choice_label).text = item.label
            row.findViewById<TextView>(R.id.location_choice_coords).text =
                String.format(Locale.US, "%.4f, %.4f", item.lat, item.lon)
            return row
        }
    }

    private class RecentLocationAdapter(
        context: Context,
        private var allRecents: List<RecentLocation>,
    ) : ArrayAdapter<RecentLocation>(context, R.layout.item_recent_location), Filterable {

        private var filteredList: List<RecentLocation> = allRecents

        fun updateRecents(newRecents: List<RecentLocation>) {
            allRecents = newRecents
            filteredList = newRecents
            notifyDataSetChanged()
        }

        override fun getCount(): Int = filteredList.size
        override fun getItem(position: Int): RecentLocation? = filteredList.getOrNull(position)

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView
                ?: LayoutInflater.from(context).inflate(R.layout.item_recent_location, parent, false)
            val item = getItem(position) ?: return row
            row.findViewById<TextView>(R.id.recent_location_label).text = item.label
            row.findViewById<TextView>(R.id.recent_location_coords).text =
                String.format(Locale.US, "%.4f, %.4f", item.lat, item.lon)
            return row
        }

        override fun getFilter(): Filter {
            return object : Filter() {
                override fun performFiltering(constraint: CharSequence?): FilterResults {
                    val query = constraint?.toString().orEmpty()
                    val matches = RecentLocationsHelper.filterMatching(allRecents, query)
                    return FilterResults().apply {
                        values = matches
                        count = matches.size
                    }
                }

                @Suppress("UNCHECKED_CAST")
                override fun publishResults(constraint: CharSequence?, results: FilterResults?) {
                    filteredList = (results?.values as? List<RecentLocation>) ?: emptyList()
                    if (filteredList.isNotEmpty()) {
                        notifyDataSetChanged()
                    } else {
                        notifyDataSetInvalidated()
                    }
                }
            }
        }
    }

    companion object {
        private const val LOCATION_PERMISSION_REQUEST = 1001
        private const val BACKGROUND_LOCATION_PERMISSION_REQUEST = 1002
        const val PREFS_NAME = "weather_widget_prefs"
        const val KEY_LAT_PREFIX = "widget_lat_"
        const val KEY_LON_PREFIX = "widget_lon_"
        const val KEY_BACKGROUND_DATA_PROMPTED = "background_data_prompted"

        /** Launch extra: no widget id; saves apply to all widgets and no RESULT_OK is set. */
        const val EXTRA_GLOBAL_CONFIG = "extra_global_config"

        // Settings' previous-location toggle (with EXTRA_GLOBAL_CONFIG): a pinned target, or follow-device.
        const val EXTRA_TOGGLE_LAT = "extra_toggle_lat"
        const val EXTRA_TOGGLE_LON = "extra_toggle_lon"
        const val EXTRA_TOGGLE_LABEL = "extra_toggle_label"
        const val EXTRA_TOGGLE_FOLLOW_DEVICE = "extra_toggle_follow_device"

        /**
         * Test seam for the fix stages. The auto-fill flow starts inside [onCreate], before a
         * test can reach the instance, so the override has to be static. Null leaves the real
         * fused-location client in place; tests must null it out again in teardown.
         */
        @VisibleForTesting
        internal var locationStagesForTesting: LocationStages? = null

        /**
         * Test seam for the setup-only source decision. Production always uses the injected
         * selector; tests replace network coverage and credential calls with deterministic data.
         */
        @VisibleForTesting
        internal var setupSourceSelectorForTesting:
            (suspend (List<com.weatherwidget.data.model.WeatherSource>, Double, Double) -> SetupSourceSelection)? = null
    }
}
