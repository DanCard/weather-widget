package com.weatherwidget.ui

import android.appwidget.AppWidgetManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import android.os.Build
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import com.google.android.flexbox.FlexboxLayout
import dagger.hilt.android.AndroidEntryPoint

import com.weatherwidget.R
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.remote.BuiltInApiKeys
import com.weatherwidget.data.repository.FetchMetadata
import com.weatherwidget.shared.settings.Platform
import com.weatherwidget.shared.util.ApiKeySignupUrls
import com.weatherwidget.shared.util.BugReportFormat
import com.weatherwidget.shared.util.HelpVideoLinks
import com.weatherwidget.shared.util.RefreshNotice
import com.weatherwidget.shared.util.SettingsRefreshAllSources
import com.weatherwidget.shared.util.RefreshOutcome
import com.weatherwidget.shared.util.SourceListEdit
import com.weatherwidget.widget.RefreshToast
import com.weatherwidget.shared.util.WeatherSourceOrdering
import android.Manifest
import android.content.SharedPreferences
import android.content.pm.PackageManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.weatherwidget.widget.DominantTempWatchPreferences
import com.weatherwidget.widget.RainStartWatchPreferences
import com.weatherwidget.widget.WidgetActionReceiver
import com.weatherwidget.widget.WeatherWidgetWorker
import com.weatherwidget.widget.WidgetStateManager
import com.weatherwidget.shared.util.PreviousLocationToggle
import com.weatherwidget.widget.ActiveLocationResolver
import com.weatherwidget.widget.SettingsRefreshPartitionLoader
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.local.log
import com.weatherwidget.widget.WidgetWorkScheduler
import java.util.UUID

import javax.inject.Inject

@AndroidEntryPoint
class SettingsActivity : AppCompatActivity() {
    @Inject
    lateinit var widgetStateManager: WidgetStateManager

    @Inject
    lateinit var sharedLocationResolver: com.weatherwidget.data.repository.SharedLocationResolver

    @Inject
    lateinit var eventLogger: com.weatherwidget.widget.WidgetStateEventLogger

    @Inject
    lateinit var weatherRepository: com.weatherwidget.data.repository.WeatherRepository

    /** Outlives this screen: closing Settings right after arming must not cancel the baseline write. */
    @Inject
    @com.weatherwidget.di.ApplicationIoScope
    lateinit var applicationIoScope: kotlinx.coroutines.CoroutineScope

    private lateinit var notifyDominantTempSwitch: androidx.appcompat.widget.SwitchCompat
    private lateinit var notifyRainStartSwitch: androidx.appcompat.widget.SwitchCompat

    /**
     * Keeps the switches honest while Settings is open: watches are armed here but *disarmed* by
     * the sync worker when they fire, and without this the screen would keep showing a checked box
     * for a watch that is already spent.
     */
    private val watchPrefsListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when (key) {
                DominantTempWatchPreferences.KEY_ARMED -> {
                    val armed = widgetStateManager.notifyOnDominantTempChange()
                    if (notifyDominantTempSwitch.isChecked != armed) {
                        // setChecked would re-enter the listener below and re-arm what just fired.
                        notifyDominantTempSwitch.setOnCheckedChangeListener(null)
                        notifyDominantTempSwitch.isChecked = armed
                        notifyDominantTempSwitch.setOnCheckedChangeListener(notifyDominantTempCheckedListener)
                    }
                }
                RainStartWatchPreferences.KEY_ARMED -> {
                    val armed = widgetStateManager.notifyOnRainStart()
                    if (notifyRainStartSwitch.isChecked != armed) {
                        notifyRainStartSwitch.setOnCheckedChangeListener(null)
                        notifyRainStartSwitch.isChecked = armed
                        notifyRainStartSwitch.setOnCheckedChangeListener(notifyRainStartCheckedListener)
                    }
                }
            }
        }

    private val notifyDominantTempCheckedListener =
        android.widget.CompoundButton.OnCheckedChangeListener { _, isChecked ->
            widgetStateManager.setNotifyOnDominantTempChange(isChecked)
            if (isChecked) {
                requestNotificationPermissionIfNeeded()
                primeDominantTempBaseline()
            }
        }

    private val notifyRainStartCheckedListener =
        android.widget.CompoundButton.OnCheckedChangeListener { _, isChecked ->
            widgetStateManager.setNotifyOnRainStart(isChecked)
            if (isChecked) {
                requestNotificationPermissionIfNeeded()
                primeRainStartBaseline()
            }
        }

    private fun primeRainStartBaseline() {
        val location = ActiveLocationResolver.current(this) ?: return
        val appContext = applicationContext
        applicationIoScope.launch {
            try {
                com.weatherwidget.notify.RainStartNotifier.primeOnArm(
                    context = appContext,
                    stateManager = widgetStateManager,
                    appLogDao = WeatherDatabase.getDatabase(appContext).appLogDao(),
                    lat = location.first,
                    lon = location.second,
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.e("SettingsActivity", "Rain-start watch arm-time baseline failed", e)
            }
        }
    }

    /**
     * Records the reading on screen now as the watch's baseline. Waiting for the next sync instead
     * let that sync's fetch become the baseline, swallowing the change it carried.
     */
    private fun primeDominantTempBaseline() {
        val location = ActiveLocationResolver.current(this) ?: return
        val appContext = applicationContext
        applicationIoScope.launch {
            try {
                com.weatherwidget.notify.DominantTempChangeNotifier.primeBaseline(
                    context = appContext,
                    repository = weatherRepository,
                    stateManager = widgetStateManager,
                    appLogDao = WeatherDatabase.getDatabase(appContext).appLogDao(),
                    lat = location.first,
                    lon = location.second,
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.e("SettingsActivity", "Dominant-temp watch arm-time baseline failed", e)
            }
        }
    }

    private val requestNotificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) {
                // The watch stays armed on purpose — the user can grant the permission later from
                // system settings and it will still be waiting. Only say that nothing will arrive.
                Toast.makeText(
                    this,
                    getString(R.string.notify_dominant_temp_permission_denied),
                    Toast.LENGTH_LONG,
                ).show()
            }
        }

    companion object {
        const val EXTRA_SETTINGS_ORIGIN = "com.weatherwidget.extra.SETTINGS_ORIGIN"

        fun createIntent(
            context: Context,
            origin: String,
            appWidgetId: Int = AppWidgetManager.INVALID_APPWIDGET_ID,
        ): Intent = Intent(context, SettingsActivity::class.java).apply {
            putExtra(EXTRA_SETTINGS_ORIGIN, origin)
            if (appWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
            }
        }
    }

    private var launchedOrigin: String? = null
    private var launchedWidgetId: Int = AppWidgetManager.INVALID_APPWIDGET_ID

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        launchedOrigin = intent.getStringExtra(EXTRA_SETTINGS_ORIGIN)
        launchedWidgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        if (savedInstanceState == null) {
            val widgetIdOrNull = launchedWidgetId.takeIf { it != AppWidgetManager.INVALID_APPWIDGET_ID }
            val view = widgetIdOrNull?.let { widgetStateManager.getViewMode(it).name }
            val source = widgetIdOrNull?.let { widgetStateManager.getCurrentDisplaySource(it).name }
            val logMessage = BugReportFormat.settingsOpenLog(launchedOrigin, widgetIdOrNull, view, source)
            val appContext = applicationContext
            lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    WeatherDatabase.getDatabase(appContext).appLogDao()
                        .log(BugReportFormat.TAG_SETTINGS_OPEN, logMessage, "INFO")
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e("SettingsActivity", "Could not persist SETTINGS_OPEN breadcrumb", e)
                }
            }
        }

        setupViews()
    }

    /**
     * ACTION_REFRESH repaints every widget directly from cache in the broadcast handler.
     * The old triggerUiOnlyUpdate() went through WorkManager, whose "expedited" request
     * silently degrades to deferred work under quota/Doze — the repaint then took minutes.
     */
    private fun repaintWidgets() {
        sendBroadcast(
            Intent(this, WidgetActionReceiver::class.java).apply {
                action = com.weatherwidget.widget.WidgetActions.ACTION_REFRESH
                putExtra(com.weatherwidget.widget.WidgetActions.EXTRA_UI_ONLY, true)
            },
        )
    }

    private fun setupViews() {
        // API Sources ordered checkable list
        setupApiSourcesList()

        // API Keys section
        setupApiKeysList()

        // Daily View: cloud cover measurement hour slider + current-hour button
        setupCloudCoverHour()

        // Personal weather station discount slider
        setupPersonalStationDiscount()

        // Header: rain forecast lookahead slider
        setupHeaderRainLookahead()

        // Location Settings
        setupLocationSettings()

        // Refresh data button
        val refreshDataButton = findViewById<Button>(R.id.refresh_data_button)
        refreshDataButton.setOnClickListener {
            // Free, non-blocking radar check (2-min throttle) even when all forecast sources are fresh.
            com.weatherwidget.widget.AndroidUserRadarRefresh.trigger(this, reason = "user_refresh:settings")
            // Every visible source not fetched or refreshed in the last 10 minutes; the rest are left to
            // their cadence (plans/261113-settings-refresh-skips-fresh-sources.md).
            val nowMs = System.currentTimeMillis()
            val location = ActiveLocationResolver.current(this)
            val partition = SettingsRefreshPartitionLoader.load(this, widgetStateManager, location, nowMs)
            lifecycleScope.launch {
                WeatherDatabase.getDatabase(this@SettingsActivity).appLogDao()
                    .log(SettingsRefreshAllSources.TAG, partition.logLine(), "INFO")
            }
            if (partition.allFresh) {
                lifecycleScope.launch {
                    RefreshToast.show(
                        this@SettingsActivity,
                        "settings_refresh",
                        RefreshNotice.NotQueued(RefreshNotice.Reason.ALL_FRESH),
                    )
                }
                return@setOnClickListener
            }
            partition.fetch.forEach {
                FetchMetadata.setLastUserRefreshTime(this, nowMs, SettingsRefreshPartitionLoader.userRefreshKey(it, location))
            }
            val primaryFetched = widgetStateManager.getPrimarySource().id in partition.fetch

            val forecastRefreshWork =
                WidgetWorkScheduler.enqueueRequiredImmediateSync(
                    context = this,
                    reason = "settings_manual_refresh",
                    userRefresh = true,
                    allSources = true,
                    skipSourceIds = partition.fresh.keys,
                )
            val currentRefreshWork =
                OneTimeWorkRequestBuilder<WeatherWidgetWorker>()
                    .setInputData(
                        Data.Builder()
                            .putBoolean(WeatherWidgetWorker.KEY_CURRENT_TEMP_ONLY, true)
                            .putBoolean(WeatherWidgetWorker.KEY_FORCE_REFRESH, true)
                            .putString(WeatherWidgetWorker.KEY_CURRENT_TEMP_REASON, "settings_manual_refresh")
                            .build(),
                    )
                    .setConstraints(
                        Constraints.Builder()
                            .setRequiredNetworkType(NetworkType.CONNECTED)
                            .build(),
                    )
                    .build()

            val workManager = WorkManager.getInstance(this)
            // A fresh displayed source is skipped whole: its observations too.
            if (primaryFetched) {
                workManager.enqueueUniqueWork(
                    // Run-now name: on the loop's chain this waited behind the delayed heartbeat.
                    WidgetWorkScheduler.WORK_NAME_CURRENT_TEMP_NOW,
                    ExistingWorkPolicy.APPEND_OR_REPLACE,
                    currentRefreshWork,
                )
            }

            lifecycleScope.launch {
                com.weatherwidget.widget.RefreshToast.show(
                    this@SettingsActivity,
                    "settings_refresh",
                    RefreshNotice.Queued(if (primaryFetched) RefreshNotice.Kind.BOTH else RefreshNotice.Kind.FORECAST),
                )
            }
            refreshDataButton.isEnabled = false

            observeRefreshCompletion(
                workManager = workManager,
                refreshButton = refreshDataButton,
                forecastWorkId = forecastRefreshWork.id,
                currentWorkId = currentRefreshWork.id.takeIf { primaryFetched },
            )
        }

        val viewAppLogsButton = findViewById<Button>(R.id.view_app_logs_button)
        viewAppLogsButton.setOnClickListener {
            val intent = Intent(this, AppLogsActivity::class.java)
            startActivity(intent)
        }

        findViewById<Button>(R.id.watch_video_guide_button).setOnClickListener {
            val isPortrait = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
            val url = HelpVideoLinks.overviewUrl(Platform.ANDROID, isPortrait = isPortrait)
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (e: Exception) {
                Toast.makeText(this, getString(R.string.support_development_no_browser, url), Toast.LENGTH_LONG).show()
            }
        }

        val submitBugReportButton = findViewById<Button>(R.id.submit_bug_report_button)
        submitBugReportButton.setOnClickListener {
            val intent = Intent(this, BugReportActivity::class.java).apply {
                launchedOrigin?.let { putExtra(EXTRA_SETTINGS_ORIGIN, it) }
                if (launchedWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
                    putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, launchedWidgetId)
                }
            }
            startActivity(intent)
        }

        findViewById<Button>(R.id.usage_stats_button).setOnClickListener {
            startActivity(Intent(this, UsageStatsActivity::class.java))
        }

        val viewIconGalleryButton = findViewById<Button>(R.id.view_icon_gallery_button)
        viewIconGalleryButton.setOnClickListener {
            val intent = Intent(this, IconGalleryActivity::class.java)
            startActivity(intent)
        }

        val supportDevelopmentButton = findViewById<Button>(R.id.support_development_button)
        supportDevelopmentButton.setOnClickListener {
            val url = "https://paypal.me/DannyCarde"
            try {
                startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)))
            } catch (e: Exception) {
                Toast.makeText(this, getString(R.string.support_development_no_browser, url), Toast.LENGTH_LONG).show()
            }
        }

        // Use Celsius Switch
        val useCelsiusSwitch = findViewById<androidx.appcompat.widget.SwitchCompat>(R.id.use_celsius_switch)
        useCelsiusSwitch.isChecked = widgetStateManager.useCelsius()
        useCelsiusSwitch.setOnCheckedChangeListener { _, isChecked ->
            widgetStateManager.setUseCelsius(isChecked)
            repaintWidgets()
        }

        // Daily View — Today Column overlay switches
        val overlayDeltaSwitch = findViewById<androidx.appcompat.widget.SwitchCompat>(R.id.today_overlay_delta_switch)
        overlayDeltaSwitch.isChecked = widgetStateManager.showTodayOverlayDelta()
        overlayDeltaSwitch.setOnCheckedChangeListener { _, isChecked ->
            widgetStateManager.setShowTodayOverlayDelta(isChecked)
            repaintWidgets()
        }

        val overlayDominantTempSwitch = findViewById<androidx.appcompat.widget.SwitchCompat>(R.id.today_overlay_dominant_temp_switch)
        overlayDominantTempSwitch.isChecked = widgetStateManager.showTodayOverlayDominantTemp()
        overlayDominantTempSwitch.setOnCheckedChangeListener { _, isChecked ->
            widgetStateManager.setShowTodayOverlayDominantTemp(isChecked)
            repaintWidgets()
        }

        val dailyZoomOutSwitch = findViewById<androidx.appcompat.widget.SwitchCompat>(R.id.daily_zoom_out_header_switch)
        dailyZoomOutSwitch.isChecked = widgetStateManager.showDailyZoomOutButton()
        dailyZoomOutSwitch.setOnCheckedChangeListener { _, isChecked ->
            widgetStateManager.setShowDailyZoomOutButton(isChecked)
            repaintWidgets()
        }

        val futurePriorSwitch = findViewById<androidx.appcompat.widget.SwitchCompat>(R.id.future_prior_forecast_switch)
        futurePriorSwitch.isChecked = widgetStateManager.showFuturePriorForecast()
        futurePriorSwitch.setOnCheckedChangeListener { _, isChecked ->
            widgetStateManager.setShowFuturePriorForecast(isChecked)
            repaintWidgets()
        }

        // Notifications — one-shot dominant-station temperature and rain-starting watches.
        notifyDominantTempSwitch = findViewById(R.id.notify_dominant_temp_change_switch)
        notifyDominantTempSwitch.isChecked = widgetStateManager.notifyOnDominantTempChange()
        notifyDominantTempSwitch.setOnCheckedChangeListener(notifyDominantTempCheckedListener)

        notifyRainStartSwitch = findViewById(R.id.notify_rain_start_switch)
        notifyRainStartSwitch.isChecked = widgetStateManager.notifyOnRainStart()
        notifyRainStartSwitch.setOnCheckedChangeListener(notifyRainStartCheckedListener)

        // App language: ACTION_APP_LOCALE_SETTINGS exists only on API 33+; older versions
        // have no per-app locale override, so the section stays gone there.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            findViewById<LinearLayout>(R.id.language_settings_section).visibility = View.VISIBLE
            findViewById<Button>(R.id.app_language_button).setOnClickListener {
                try {
                    startActivity(
                        Intent(
                            Settings.ACTION_APP_LOCALE_SETTINGS,
                            Uri.fromParts("package", packageName, null),
                        ),
                    )
                } catch (e: ActivityNotFoundException) {
                    // Some OEM builds ship API 33+ without the per-app locale screen.
                    Toast.makeText(
                        this,
                        getString(R.string.app_language_settings_unavailable),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }

        // Back button
        findViewById<android.widget.ImageButton>(R.id.back_button).setOnClickListener {
            finish()
        }

        findViewById<TextView>(R.id.settings_title).setOnClickListener {
            finish()
        }
    }

    private val sourcesRequiringKeys = ApiKeySignupUrls.sourcesRequiringKeys

    private fun setupApiKeysList() {
        val container = findViewById<LinearLayout>(R.id.api_keys_container)
        container.removeAllViews()

        for (source in sourcesRequiringKeys) {
            val row = LayoutInflater.from(this).inflate(R.layout.item_api_key, container, false)
            val nameView = row.findViewById<TextView>(R.id.source_name)
            val inputView = row.findViewById<EditText>(R.id.api_key_input)
            val getKeyButton = row.findViewById<Button>(R.id.get_api_key_button)

            nameView.text = source.displayName
            inputView.setText(widgetStateManager.getApiKey(source))

            val signupUrl = source.signupUrl
            getKeyButton.setOnClickListener {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(signupUrl)))
                } catch (e: Exception) {
                    Toast.makeText(this, getString(R.string.get_api_key_no_browser, signupUrl), Toast.LENGTH_LONG).show()
                }
            }

            inputView.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val key = s?.toString()?.trim()
                    widgetStateManager.setApiKey(source, if (key.isNullOrBlank()) null else key)
                }
            })

            container.addView(row)
        }
    }

    private fun sourceDescription(source: WeatherSource): String = when (source) {
        WeatherSource.SILURIAN -> getString(R.string.api_source_silurian_desc)
        WeatherSource.NWS -> getString(R.string.api_source_nws_desc)
        WeatherSource.TOMORROW_IO -> getString(R.string.api_source_tomorrowio_desc)
        WeatherSource.OPEN_METEO -> getString(R.string.api_source_openmeteo_desc)
        WeatherSource.WEATHER_API -> getString(R.string.api_source_weatherapi_desc)
        WeatherSource.OPEN_WEATHER_MAP -> getString(R.string.api_source_openweathermap_desc)
        WeatherSource.GOOGLE_WEATHER -> getString(R.string.api_source_google_desc)
        else -> ""
    }

    /**
     * Weather Data Sources in two groups: **In rotation** (the enabled list, in stored order; dragged
     * by its ≡ handles, ✕ removes) and **Available** (everything else; + or a row tap adds). See
     * `plans/261015-settings-sources-drag-reorder-and-two-groups.md`.
     */
    private fun setupApiSourcesList() {
        val recycler = findViewById<RecyclerView>(R.id.api_sources_rotation)
        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = rotationAdapter
        sourceDragHelper.attachToRecyclerView(recycler)
        rebuildSourceRows()
    }

    private fun rebuildSourceRows() {
        // The user's enabled list, unfiltered by location: a source that cannot serve the current
        // location (NWS outside the US) stays in rotation and is marked unavailable.
        val enabled = widgetStateManager.getEnabledSourcesOrder()
        rotationAdapter.submit(enabled.map { it.id })

        val availableContainer = findViewById<LinearLayout>(R.id.api_sources_available)
        availableContainer.removeAllViews()
        val available = WeatherSourceOrdering.available(enabled.map { it.id })
        findViewById<View>(R.id.api_sources_available_header).visibility =
            if (available.isEmpty()) View.GONE else View.VISIBLE
        for (source in available) {
            val row = LayoutInflater.from(this).inflate(R.layout.item_source_available, availableContainer, false)
            row.findViewById<TextView>(R.id.source_name).text = source.displayName
            row.findViewById<TextView>(R.id.source_description).text = sourceDescription(source)
            val addButton = row.findViewById<ImageButton>(R.id.source_add_button)
            addButton.contentDescription = getString(R.string.source_add, source.displayName)
            addButton.setOnClickListener { addSource(source) }
            row.setOnClickListener { addSource(source) }
            availableContainer.addView(row)
        }
    }

    private fun addSource(source: WeatherSource) {
        // Gate on the key the fetch path will actually use (user-entered, else the one this build
        // baked from local.properties) — not on a static per-source flag.
        if (source.requiresApiKey && !BuiltInApiKeys.hasEffectiveKey(source, widgetStateManager)) {
            Toast.makeText(
                this,
                getString(R.string.api_key_required_to_enable, source.displayName),
                Toast.LENGTH_LONG,
            ).show()
            val scrollView = findViewById<androidx.core.widget.NestedScrollView>(R.id.settings_scroll_view)
            val keysContainer = findViewById<View>(R.id.api_keys_container)
            scrollView?.post {
                if (keysContainer != null) scrollView.smoothScrollTo(0, keysContainer.top)
            }
            return
        }
        val currentIds = widgetStateManager.getEnabledSourcesOrder().map { it.id }
        val updatedIds = WeatherSourceOrdering.toggle(currentIds, source, makeVisible = true) ?: return
        if (updatedIds == currentIds) return
        persistSourceOrder("Add: ${source.name}, new list=$updatedIds", updatedIds)
        rebuildSourceRows()
    }

    private fun removeSource(source: WeatherSource) {
        val currentIds = widgetStateManager.getEnabledSourcesOrder().map { it.id }
        val updatedIds = WeatherSourceOrdering.toggle(currentIds, source, makeVisible = false)
        if (updatedIds == null) {
            Toast.makeText(this, getString(R.string.must_keep_one_source), Toast.LENGTH_SHORT).show()
            return
        }
        if (updatedIds == currentIds) return
        persistSourceOrder("Remove: ${source.name}, new list=$updatedIds", updatedIds)
        rebuildSourceRows()
    }

    /** Moves the In-rotation row at [from] to [to] and saves — the accessibility Move up / Move down. */
    private fun moveSource(from: Int, to: Int) {
        val currentIds = widgetStateManager.getEnabledSourcesOrder().map { it.id }
        val updatedIds = WeatherSourceOrdering.move(currentIds, from, to)
        if (updatedIds == currentIds) return
        persistSourceOrder("Move: ${currentIds[from]} $from→$to, new list=$updatedIds", updatedIds)
        rebuildSourceRows()
    }

    private fun persistSourceOrder(summary: String, updatedIds: List<String>) {
        Log.d("SOURCE_ORDER", summary)
        eventLogger.log("SOURCE_ORDER", summary)
        val previousIds = widgetStateManager.getEnabledSourcesOrder().map { it.id }
        widgetStateManager.setVisibleSourcesOrder(updatedIds.map(WeatherSource::fromId))
        // A list edit fetches nothing (SourceListEdit, shared with desktop): repaint only.
        SourceListEdit.classify(previousIds, updatedIds)?.let { change ->
            val message = SourceListEdit.logMessage("android", change, updatedIds)
            Log.d(SourceListEdit.LOG_TAG, message)
            eventLogger.log(SourceListEdit.LOG_TAG, message)
        }
        // The daily home button is bound from the order (first = preferred), and a removal can move
        // a widget's source: an unpainted widget kept a home button that pointed nowhere (Fold 4,
        // 2026-10-22 — Google dragged first while shown; every home tap was "stale", no-op).
        repaintWidgets()
    }

    /** The In-rotation list. Rows move in place while dragged; the order is saved on drop. */
    @VisibleForTesting
    internal inner class RotationAdapter : RecyclerView.Adapter<RotationAdapter.Holder>() {
        var ids: List<String> = emptyList()
            private set

        inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val name: TextView = view.findViewById(R.id.source_name)
            val description: TextView = view.findViewById(R.id.source_description)
            val text: View = view.findViewById(R.id.source_text)
            val handle: ImageView = view.findViewById(R.id.source_drag_handle)
            val remove: ImageButton = view.findViewById(R.id.source_remove_button)
            val a11yActionIds = mutableListOf<Int>()
        }

        @android.annotation.SuppressLint("NotifyDataSetChanged")
        fun submit(newIds: List<String>) {
            ids = newIds
            notifyDataSetChanged()
        }

        /** One drag step: moves the row on screen only. */
        fun moveRow(from: Int, to: Int) {
            val moved = WeatherSourceOrdering.move(ids, from, to)
            if (moved == ids) return
            ids = moved
            notifyItemMoved(from, to)
        }

        override fun getItemCount(): Int = ids.size

        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): Holder =
            Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_source_rotation, parent, false))

        @android.annotation.SuppressLint("ClickableViewAccessibility")
        override fun onBindViewHolder(holder: Holder, position: Int) {
            val source = WeatherSource.fromId(ids[position])
            holder.name.text = source.displayName
            holder.description.text = if (widgetStateManager.isSourceUnavailableHere(source)) {
                "${sourceDescription(source)}\n${getString(R.string.source_unavailable_at_location)}"
            } else {
                sourceDescription(source)
            }
            holder.remove.contentDescription = getString(R.string.source_remove, source.displayName)
            holder.remove.setOnClickListener { removeSource(source) }
            holder.handle.setOnTouchListener { _, event ->
                if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) sourceDragHelper.startDrag(holder)
                false
            }
            holder.text.setOnLongClickListener {
                sourceDragHelper.startDrag(holder)
                true
            }

            // A handle you can only drag is out of reach for TalkBack and switch access; these
            // actions do the same moves one slot at a time. Positions are read when invoked.
            holder.a11yActionIds.forEach { ViewCompat.removeAccessibilityAction(holder.itemView, it) }
            holder.a11yActionIds.clear()
            if (position > 0) {
                holder.a11yActionIds += ViewCompat.addAccessibilityAction(holder.itemView, getString(R.string.move_up)) { _, _ ->
                    val at = holder.bindingAdapterPosition
                    if (at > 0) moveSource(at, at - 1)
                    true
                }
            }
            if (position < ids.size - 1) {
                holder.a11yActionIds += ViewCompat.addAccessibilityAction(holder.itemView, getString(R.string.move_down)) { _, _ ->
                    val at = holder.bindingAdapterPosition
                    if (at in 0 until ids.size - 1) moveSource(at, at + 1)
                    true
                }
            }
        }
    }

    /**
     * Drags start from the ≡ handle or a long-press on a row's text, never from ✕ (ItemTouchHelper's
     * own long-press drag, which covers the whole row, is off), so scrolling Settings over the list
     * never picks up a row. Each step moves the row on screen; [clearView] saves once.
     */
    @VisibleForTesting
    internal inner class SourceDragCallback : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) {
        // Lazy: this callback is built at field init, before Hilt injects eventLogger.
        private val dragRun by lazy {
            com.weatherwidget.shared.sourceview.SourceDragRun(
                platform = "android",
                host = SettingsSourceDragHost(eventLogger) { persistSourceOrder("Drag: new list=$it", it) },
            )
        }

        override fun isLongPressDragEnabled(): Boolean = false

        override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
            super.onSelectedChanged(viewHolder, actionState)
            if (actionState == ItemTouchHelper.ACTION_STATE_DRAG && viewHolder != null) {
                dragRun.start(rotationAdapter.ids[viewHolder.bindingAdapterPosition], rotationAdapter.ids)
                viewHolder.itemView.elevation = 8f * resources.displayMetrics.density
            }
        }

        override fun onMove(
            recyclerView: RecyclerView,
            viewHolder: RecyclerView.ViewHolder,
            target: RecyclerView.ViewHolder,
        ): Boolean {
            rotationAdapter.moveRow(viewHolder.bindingAdapterPosition, target.bindingAdapterPosition)
            return true
        }

        override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit

        override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
            super.clearView(recyclerView, viewHolder)
            viewHolder.itemView.elevation = 0f
            if (!dragRun.finish(rotationAdapter.ids)) return
            // Rebind so each row's Move up / Move down actions match its new position. Posted:
            // clearView can run inside a layout pass, where notifyDataSetChanged throws.
            recyclerView.post { rebuildSourceRows() }
        }
    }

    @VisibleForTesting
    internal val rotationAdapter = RotationAdapter()

    @VisibleForTesting
    internal val sourceDragCallback = SourceDragCallback()

    private val sourceDragHelper = ItemTouchHelper(sourceDragCallback)

    private fun observeRefreshCompletion(
        workManager: WorkManager,
        refreshButton: Button,
        forecastWorkId: UUID,
        /** Null when the displayed source was fresh and no observations work was enqueued. */
        currentWorkId: UUID?,
    ) {
        var forecastFinished = false
        var currentFinished = currentWorkId == null
        var refreshSucceeded = false
        var handled = false

        fun onFinished(workInfo: WorkInfo?, isForecastWork: Boolean) {
            if (workInfo == null || !workInfo.state.isFinished || handled) return

            if (isForecastWork) {
                forecastFinished = true
            } else {
                currentFinished = true
            }
            refreshSucceeded = refreshSucceeded || workInfo.state == WorkInfo.State.SUCCEEDED

            if (forecastFinished && currentFinished) {
                handled = true
                refreshButton.isEnabled = true
                val outcome = if (refreshSucceeded) RefreshOutcome.Refreshed else RefreshOutcome.Failed()
                lifecycleScope.launch {
                    RefreshToast.showOutcome(
                        this@SettingsActivity,
                        "settings_refresh",
                        outcome,
                        // It covers every source, so its ending names none.
                        getString(if (refreshSucceeded) R.string.refresh_all_done else R.string.refresh_all_failed),
                    )
                }
            }
        }

        workManager.getWorkInfoByIdLiveData(forecastWorkId).observe(this) { workInfo ->
            onFinished(workInfo, isForecastWork = true)
        }
        currentWorkId?.let { id -> workManager.getWorkInfoByIdLiveData(id) }?.observe(this) { workInfo ->
            onFinished(workInfo, isForecastWork = false)
        }
    }

    /**
     * Binds a Settings [SeekBar] + bold value label using a shared [com.weatherwidget.shared.settings.IntSliderSpec]
     * so min/max/offset math stays identical to Desktop's Compose sliders.
     */
    private fun bindSlider(
        seekBarId: Int,
        valueLabelId: Int,
        spec: com.weatherwidget.shared.settings.IntSliderSpec,
        initialValue: Int,
        labelFor: (Int) -> String,
        onCommit: (Int) -> Unit,
    ) {
        val seekBar = findViewById<SeekBar>(seekBarId)
        val valueLabel = findViewById<TextView>(valueLabelId)
        val clamped = spec.clamp(initialValue)
        seekBar.max = spec.seekBarMax
        seekBar.progress = spec.toSeekBarProgress(clamped)
        valueLabel.text = labelFor(clamped)

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                valueLabel.text = labelFor(spec.fromSeekBarProgress(progress))
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}

            override fun onStopTrackingTouch(sb: SeekBar?) {
                val progress = sb?.progress ?: return
                onCommit(spec.fromSeekBarProgress(progress))
            }
        })
    }

    /** Overridable clock for Robolectric tests of the "Set to current hour" button. */
    internal var cloudCoverNowProvider: () -> java.time.LocalDateTime = { java.time.LocalDateTime.now() }

    /** Daily cloud-cover measurement hour: slider 8am–8pm, current-hour button may set any 0..23 hour; desktop: `CloudCoverHourSetting`. */
    private fun setupCloudCoverHour() {
        val spec = com.weatherwidget.shared.settings.DisplaySettings.CLOUD_COVER_HOUR_SLIDER
        val seekBar = findViewById<SeekBar>(R.id.cloud_cover_hour_seekbar)
        val valueLabel = findViewById<TextView>(R.id.cloud_cover_hour_value)
        val minLabel = findViewById<TextView>(R.id.cloud_cover_hour_min)
        val maxLabel = findViewById<TextView>(R.id.cloud_cover_hour_max)
        val currentButton = findViewById<Button>(R.id.cloud_cover_hour_current_button)
        val defaultButton = findViewById<Button>(R.id.cloud_cover_hour_default_button)

        val use24h = android.text.format.DateFormat.is24HourFormat(this)
        minLabel.text = com.weatherwidget.shared.util.DailyRainLabels.formatPeakHour(spec.min, use24h)
        maxLabel.text = com.weatherwidget.shared.util.DailyRainLabels.formatPeakHour(spec.max, use24h)

        val initialHour = widgetStateManager.getCloudCoverHour()
        seekBar.max = spec.seekBarMax
        seekBar.progress = spec.toSeekBarProgress(initialHour)
        valueLabel.text = formatCloudCoverHourLabel(initialHour, use24h)

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val hour = spec.fromSeekBarProgress(progress)
                valueLabel.text = formatCloudCoverHourLabel(hour, android.text.format.DateFormat.is24HourFormat(this@SettingsActivity))
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}

            override fun onStopTrackingTouch(sb: SeekBar?) {
                val progress = sb?.progress ?: return
                val hour = spec.fromSeekBarProgress(progress)
                widgetStateManager.setCloudCoverHour(hour)
                valueLabel.text = formatCloudCoverHourLabel(hour, android.text.format.DateFormat.is24HourFormat(this@SettingsActivity))
                Log.d("SETTINGS", "Daily cloud cover hour set to $hour")
                repaintWidgets()
            }
        })

        currentButton.setOnClickListener {
            val hour = com.weatherwidget.shared.settings.DisplaySettings.approximateCurrentHour(cloudCoverNowProvider())
            widgetStateManager.setCloudCoverHour(hour)
            seekBar.progress = spec.toSeekBarProgress(hour)
            valueLabel.text = formatCloudCoverHourLabel(hour, android.text.format.DateFormat.is24HourFormat(this))
            refreshCloudCoverCurrentButton()
            Log.d("SETTINGS", "Daily cloud cover hour set to $hour (current-hour button)")
            repaintWidgets()
        }
        defaultButton.setOnClickListener {
            val hour = com.weatherwidget.shared.settings.DisplaySettings.DEFAULT_CLOUD_COVER_HOUR
            widgetStateManager.setCloudCoverHour(hour)
            seekBar.progress = spec.toSeekBarProgress(hour)
            valueLabel.text = formatCloudCoverHourLabel(hour, android.text.format.DateFormat.is24HourFormat(this))
            Log.d("SETTINGS", "Daily cloud cover hour set to $hour (default-noon button)")
            repaintWidgets()
        }
        refreshCloudCoverCurrentButton()
    }

    internal fun refreshCloudCoverCurrentButton() {
        val currentButton = findViewById<Button>(R.id.cloud_cover_hour_current_button) ?: return
        val use24h = android.text.format.DateFormat.is24HourFormat(this)
        val approxHour = com.weatherwidget.shared.settings.DisplaySettings.approximateCurrentHour(cloudCoverNowProvider())
        currentButton.text = getString(
            R.string.cloud_cover_hour_current_button,
            com.weatherwidget.shared.util.DailyRainLabels.formatPeakHour(approxHour, use24h),
        )
    }

    private fun formatCloudCoverHourLabel(hour: Int, use24h: Boolean): String {
        val clamped = com.weatherwidget.shared.settings.DisplaySettings.clampCloudCoverHour(hour)
        val formatted = com.weatherwidget.shared.util.DailyRainLabels.formatPeakHour(clamped, use24h)
        return when (clamped) {
            12 -> getString(R.string.cloud_cover_hour_noon, formatted)
            0 -> getString(R.string.cloud_cover_hour_midnight, formatted)
            else -> formatted
        }
    }

    private fun setupPersonalStationDiscount() {
        bindSlider(
            seekBarId = R.id.personal_station_discount_seekbar,
            valueLabelId = R.id.personal_station_discount_value,
            spec = com.weatherwidget.shared.settings.DisplaySettings.PERSONAL_STATION_DISCOUNT,
            initialValue = widgetStateManager.getPersonalStationDiscountPercent(),
            labelFor = { percent -> com.weatherwidget.shared.util.formatPersonalStationDiscount(percent) },
            onCommit = { percent ->
                widgetStateManager.setPersonalStationDiscountPercent(percent)
                Log.d("SETTINGS", "Personal station discount set to $percent%")
            },
        )
    }

    /** Forward rain lookahead (1–8h) for both daily and hourly headers; desktop: `HeaderRainLookaheadSlider`. */
    private fun setupHeaderRainLookahead() {
        bindSlider(
            seekBarId = R.id.header_rain_lookahead_seekbar,
            valueLabelId = R.id.header_rain_lookahead_value,
            spec = com.weatherwidget.shared.settings.DisplaySettings.HEADER_RAIN_LOOKAHEAD,
            initialValue = widgetStateManager.getHeaderRainLookaheadHours(),
            labelFor = { hours ->
                if (hours == 1) getString(R.string.header_rain_lookahead_value_singular)
                else getString(R.string.header_rain_lookahead_value, hours)
            },
            onCommit = { hours ->
                widgetStateManager.setHeaderRainLookaheadHours(hours)
                Log.d("SETTINGS", "Header rain lookahead set to ${hours}h")
                repaintWidgets()
            },
        )
    }

    private fun setupLocationSettings() {
        findViewById<Button>(R.id.set_location_button).setOnClickListener {
            startActivity(
                Intent(this, ConfigActivity::class.java)
                    .putExtra(ConfigActivity.EXTRA_GLOBAL_CONFIG, true)
            )
        }
        refreshLocationLabel()
        refreshPreviousLocationButton()
    }

    override fun onResume() {
        super.onResume()
        // Refresh after returning from the location setup screen. The source rows too: saving a
        // site outside NWS coverage retires NWS from the visible list while this screen is paused,
        // and the rows built in onCreate would otherwise keep showing it ticked.
        refreshLocationLabel()
        refreshPreviousLocationButton()
        refreshCloudCoverCurrentButton()
        rebuildSourceRows()
        widgetStateManager.registerPreferenceListener(watchPrefsListener)
        // Catch a fire that landed while this screen was in the background — the listener only
        // covers writes that happen while it is registered.
        notifyDominantTempSwitch.setOnCheckedChangeListener(null)
        notifyDominantTempSwitch.isChecked = widgetStateManager.notifyOnDominantTempChange()
        notifyDominantTempSwitch.setOnCheckedChangeListener(notifyDominantTempCheckedListener)

        notifyRainStartSwitch.setOnCheckedChangeListener(null)
        notifyRainStartSwitch.isChecked = widgetStateManager.notifyOnRainStart()
        notifyRainStartSwitch.setOnCheckedChangeListener(notifyRainStartCheckedListener)
    }

    override fun onPause() {
        super.onPause()
        widgetStateManager.unregisterPreferenceListener(watchPrefsListener)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    /**
     * Settings → Location's "↔ Place" button. [PreviousLocationToggle] owns the rule; the tap hands the
     * target to [ConfigActivity], which saves it the way picking it from the recents would.
     */
    private fun refreshPreviousLocationButton() {
        val button = findViewById<Button>(R.id.previous_location_button)
        val current = LocationUpdater.currentSetting(this)
        val target = PreviousLocationToggle.target(
            recents = widgetStateManager.getRecentLocations(),
            current = current,
            lastToggleUsedAtMs = widgetStateManager.getLastLocationToggleAt(),
            nowMs = System.currentTimeMillis(),
        )
        if (target == null) {
            button.visibility = View.GONE
            button.setOnClickListener(null)
            return
        }
        val place = if (target.followDevice) {
            getString(R.string.toggle_previous_follow_device)
        } else {
            PreviousLocationToggle.shortLabel(target.label)
        }
        button.text = getString(R.string.toggle_previous_location, place)
        button.visibility = View.VISIBLE
        button.setOnClickListener {
            val intent = Intent(this, ConfigActivity::class.java)
                .putExtra(ConfigActivity.EXTRA_GLOBAL_CONFIG, true)
            if (target.followDevice) {
                intent.putExtra(ConfigActivity.EXTRA_TOGGLE_FOLLOW_DEVICE, true)
            } else {
                intent.putExtra(ConfigActivity.EXTRA_TOGGLE_LAT, target.lat)
                    .putExtra(ConfigActivity.EXTRA_TOGGLE_LON, target.lon)
                    .putExtra(ConfigActivity.EXTRA_TOGGLE_LABEL, target.label)
            }
            startActivity(intent)
        }
    }

    private fun refreshLocationLabel() {
        findViewById<TextView>(R.id.current_location_label).text =
            LocationUpdater.describeCurrentLocation(this)
        // Enrich with a reverse-geocoded place name once resolved (instant when cached).
        lifecycleScope.launch {
            val resolved = LocationUpdater.describeCurrentLocationResolved(this@SettingsActivity, sharedLocationResolver)
            findViewById<TextView>(R.id.current_location_label).text = resolved
        }
    }
}
