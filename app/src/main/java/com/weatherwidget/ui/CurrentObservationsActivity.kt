package com.weatherwidget.ui

import com.weatherwidget.data.model.StationType
import android.content.Context
import android.appwidget.AppWidgetManager
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.method.ScrollingMovementMethod
import android.text.style.AbsoluteSizeSpan
import android.text.style.ClickableSpan
import android.text.style.ForegroundColorSpan
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TableLayout
import android.widget.TableRow
import android.widget.TextView
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.weatherwidget.R
import com.weatherwidget.data.local.AppLogEntity
import com.weatherwidget.data.local.log
import com.weatherwidget.data.local.LocationMatch
import com.weatherwidget.data.local.ObservationDao
import com.weatherwidget.data.local.ObservationEntity
import com.weatherwidget.data.local.toHourlyForecast
import com.weatherwidget.data.local.toReading
import com.weatherwidget.data.repository.FetchMetadata
import com.weatherwidget.data.repository.writeObservations
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.repository.WeatherRepository
import com.weatherwidget.shared.util.UserRefreshThrottle
import com.weatherwidget.shared.actuals.ActualTemperatureSeriesBuilder
import com.weatherwidget.shared.actuals.BlendTable
import com.weatherwidget.shared.actuals.BlendTableFormatter
import com.weatherwidget.shared.observations.ObservationOrigin
import com.weatherwidget.shared.observations.ObservationsTabs
import com.weatherwidget.shared.observations.SpatialOutlierWeight
import com.weatherwidget.shared.observations.ObservationSourceMatcher
import com.weatherwidget.shared.observations.StaleObservationFallback
import com.weatherwidget.shared.observations.StationsList
import com.weatherwidget.util.StationHistoryUrl
import com.weatherwidget.widget.GpsResampler
import com.weatherwidget.widget.StaleDisplayRefreshPolicy
import com.weatherwidget.shared.observations.ActualsPickerLabels
import com.weatherwidget.shared.observations.ActualsProviderResolver
import com.weatherwidget.widget.WidgetStateManager
import com.weatherwidget.widget.handlers.GraphDataLoader
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.inject.Inject

@AndroidEntryPoint
class CurrentObservationsActivity : AppCompatActivity() {
    private val TAG = "CurrentObservationsActivity"

    /**
     * Dispatcher used for background operations.
     * Can be overridden in tests to provide synchronous execution.
     */
    internal var ioDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO

    /**
     * Passive GPS resample seam (test override point). Production wiring is the injected
     * [GpsResampler] — a cached-fix read, never an active GPS request.
     */
    internal var resampleLocation: suspend (Context, String) -> Unit = { ctx, trigger ->
        gpsResampler.resample(ctx, trigger)
    }

    /**
     * Test override for the automatic stale-display repair's network call. Null in production: the
     * same call the manual refresh button makes, under a distinct reason token, inside the runner.
     */
    internal var forceRefreshDisplayedSource: (suspend (Double, Double) -> Unit)? = null

    /** Test override for the Refresh button's network calls. Null in production; runs inside the runner. */
    internal var refreshFetchOverride: (suspend (Double, Double, WeatherSource) -> Unit)? = null

    
    @Inject
    lateinit var weatherRepository: WeatherRepository

    @Inject
    lateinit var userRefreshRunner: com.weatherwidget.shared.util.UserRefreshRunner
    
    @Inject
    lateinit var widgetStateManager: WidgetStateManager

    @Inject
    lateinit var observationRepository: com.weatherwidget.data.repository.ObservationRepository

    @Inject
    lateinit var appLogDao: com.weatherwidget.data.local.AppLogDao

    /** Outlives this screen: a source switch finishes (persist, paint, count) after a quick back. */
    @Inject
    @com.weatherwidget.di.ApplicationIoScope
    lateinit var applicationIoScope: kotlinx.coroutines.CoroutineScope

    @Inject
    lateinit var observationDao: ObservationDao

    @Inject
    lateinit var dailyHistoryDao: com.weatherwidget.data.local.DailyHistoryDao

    @Inject
    lateinit var forecastDao: com.weatherwidget.data.local.ForecastDao

    @Inject
    lateinit var hourlyForecastDao: com.weatherwidget.data.local.HourlyForecastDao

    @Inject
    lateinit var hourlyForecastHistoryDao: com.weatherwidget.data.local.HourlyForecastHistoryDao

    @Inject
    lateinit var gpsResampler: GpsResampler

    @Inject
    lateinit var metarObservationSource: com.weatherwidget.data.repository.MetarObservationSource

    private lateinit var recyclerView: RecyclerView
    private lateinit var adapter: ObservationAdapter
    private var currentSource: WeatherSource = WeatherSource.NWS
    private var appWidgetId: Int = android.appwidget.AppWidgetManager.INVALID_APPWIDGET_ID
    private var loadObservationsJob: Job? = null
    private var loadFetchLogsJob: Job? = null
    private var loadBlendTableJob: Job? = null
    private var selectedTab: Int = ObservationsTabs.OBSERVATIONS
    private var widgetContentChanged = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_current_observations)

        recyclerView = findViewById(R.id.observations_list)
        recyclerView.layoutManager = LinearLayoutManager(this)
        adapter = ObservationAdapter(widgetStateManager.useCelsius()) { entity ->
            if (entity.stationId.contains("_HIST_")) {
                showRenameDialog(entity)
            } else {
                // NWS stations link to their public web history page; other sources have none. Keyed on
                // the row's own provider: with actuals redirected the displayed source is not NWS.
                StationHistoryUrl.forStation(entity.api, entity.stationId)
                    ?.let { openStationHistory(it) }
            }
        }
        recyclerView.adapter = adapter

        appWidgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        currentSource = if (appWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
            widgetStateManager.getCurrentDisplaySource(appWidgetId)
        } else {
            effectiveVisibleSources().firstOrNull() ?: WeatherSource.NWS
        }
        updateApiButton()

        findViewById<View>(R.id.back_button).setOnClickListener { finish() }
        findViewById<TextView>(R.id.title).setOnClickListener { finish() }
        findViewById<Button>(R.id.close_button).setOnClickListener { finish() }

        val prefs = com.weatherwidget.util.SharedPreferencesUtil.getPrefs(this, PREFS_NAME)
        val defaultTab = prefs.getInt(PREF_KEY_LAST_TAB, ObservationsTabs.OBSERVATIONS)
        selectedTab = savedInstanceState?.getInt(STATE_SELECTED_TAB, defaultTab) ?: defaultTab
        widgetContentChanged = savedInstanceState?.getBoolean(STATE_WIDGET_CONTENT_CHANGED, false) ?: false
        findViewById<View>(R.id.blend_tab).setOnClickListener {
            showTab(ObservationsTabs.BLEND)
        }
        findViewById<View>(R.id.observations_tab).setOnClickListener {
            showTab(ObservationsTabs.OBSERVATIONS)
        }
        findViewById<View>(R.id.fetch_logs_tab).setOnClickListener {
            showTab(ObservationsTabs.FETCH_LOGS)
        }
        showTab(selectedTab)

        // android:scrollbars only draws the scrollbar track; the movement method is what lets the
        // user drag-scroll through the full-height Fetch Logs tab.
        findViewById<TextView>(R.id.fetch_logs).movementMethod = ScrollingMovementMethod.getInstance()

        findViewById<TextView>(R.id.api_source_button).setOnClickListener {
            cycleSource()
        }

        findViewById<View>(R.id.refresh_button).setOnClickListener {
            refreshData()
        }

        findViewById<View>(R.id.settings_button).setOnClickListener {
            startActivity(
                SettingsActivity.createIntent(
                    this,
                    com.weatherwidget.shared.util.BugReportFormat.ORIGIN_OBSERVATIONS,
                    appWidgetId,
                ),
            )
        }

        loadObservations()
        loadFetchLogs()
        observeCurrentObservationUpdates()
        if (savedInstanceState == null) checkForecastOnOpen()
    }

    /**
     * Opening this screen is a known look at its source, so its forecast is held to the 2-hour limit
     * (user, 2026-11-01; [com.weatherwidget.shared.util.ViewingForecastRefresh]). Separate from
     * Refresh, which fetches observations only, and from the stale-observations auto refresh.
     */
    private fun checkForecastOnOpen() {
        val source = currentSource
        val origin = "observations_open"
        lifecycleScope.launch {
            val (lat, lon) = withContext(ioDispatcher) { resolveLocation() } ?: return@launch
            com.weatherwidget.widget.ViewingForecastRefresher.onScreenOpen(this@CurrentObservationsActivity, source, lat, lon, origin) {
                com.weatherwidget.widget.RefreshToast.show(
                    this@CurrentObservationsActivity,
                    origin,
                    com.weatherwidget.shared.util.RefreshNotice.Queued(com.weatherwidget.shared.util.RefreshNotice.Kind.FORECAST, source.shortDisplayName),
                )
                val startedAtMs = System.currentTimeMillis()
                val repository = weatherRepository
                val ok = try {
                    userRefreshRunner.start(origin, afterDetached = repaintWidgetAfterDetach()) {
                        repository.fetchSourceOnDemand(lat, lon, source, request = null, userRefresh = false)
                    }.await()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Forecast check failed for ${source.id}", e)
                    false
                }
                if (ok) widgetContentChanged = true
                val outcome = com.weatherwidget.widget.SyncDoneNotice.outcome(widgetStateManager, source, ok, startedAtMs)
                com.weatherwidget.widget.RefreshToast.showOutcome(
                    this@CurrentObservationsActivity,
                    origin,
                    outcome,
                    ForecastComparisonActivity.refreshOutcomeText(this@CurrentObservationsActivity, outcome, source.shortDisplayName),
                )
            }
            com.weatherwidget.widget.ViewingActualsRefresher.onScreenOpen(this@CurrentObservationsActivity, source, lat, lon, origin)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt(STATE_SELECTED_TAB, selectedTab)
        outState.putBoolean(STATE_WIDGET_CONTENT_CHANGED, widgetContentChanged)
        super.onSaveInstanceState(outState)
    }

    private fun showTab(tab: Int) {
        selectedTab = tab
        val prefs = com.weatherwidget.util.SharedPreferencesUtil.getPrefs(this, PREFS_NAME)
        prefs.edit().putInt(PREF_KEY_LAST_TAB, tab).apply()

        findViewById<View>(R.id.observations_content).visibility =
            if (tab == ObservationsTabs.OBSERVATIONS) View.VISIBLE else View.GONE
        findViewById<View>(R.id.blend_content).visibility =
            if (tab == ObservationsTabs.BLEND) View.VISIBLE else View.GONE
        findViewById<View>(R.id.fetch_logs_content).visibility =
            if (tab == ObservationsTabs.FETCH_LOGS) View.VISIBLE else View.GONE

        updateTab(
            tabView = findViewById(R.id.observations_tab),
            indicatorView = findViewById(R.id.observations_tab_indicator),
            selected = tab == ObservationsTabs.OBSERVATIONS,
        )
        updateTab(
            tabView = findViewById(R.id.blend_tab),
            indicatorView = findViewById(R.id.blend_tab_indicator),
            selected = tab == ObservationsTabs.BLEND,
        )
        updateTab(
            tabView = findViewById(R.id.fetch_logs_tab),
            indicatorView = findViewById(R.id.fetch_logs_tab_indicator),
            selected = tab == ObservationsTabs.FETCH_LOGS,
        )

        // Runs the blend, so only pay for it while the tab is on screen.
        if (tab == ObservationsTabs.BLEND) loadBlendTable()
    }

    /**
     * Fills the Blend tab: for every recent blended point, which station contributed what.
     *
     * **Inputs must mirror the graph's.** The table exists to explain the observed dot, so it is
     * computed by the same shared function the widget renders from
     * ([ActualTemperatureSeriesBuilder.blendObservationSeries]) over the same location-scoped
     * observations, the same source, and the same personal-station weight. A table built from
     * different inputs would show numbers the dot never had.
     */
    @VisibleForTesting
    internal fun loadBlendTable() {
        loadBlendTableJob?.cancel()
        loadBlendTableJob = lifecycleScope.launch(ioDispatcher) {
            var error: String? = null
            val tables: List<BlendTable> = try {
                val location = resolveLocation()
                if (location == null) {
                    error = getString(R.string.blend_no_location)
                    emptyList()
                } else {
                    val (lat, lon) = location
                    val now = System.currentTimeMillis()
                    val sinceMs = now - (24 * 60 * 60 * 1000)
                    val observations = LocationMatch.selectNearestSite(
                        observationRepository.getRecentObservationsNear(sinceMs, lat, lon),
                        lat,
                        lon,
                        { it.locationLat },
                        { it.locationLon },
                    ).map { it.toReading() }
                    // Settled, as desktop's table and the graph: this table explains the dot the graph
                    // draws, so it must read the same forecast at this site, not the raw box rows.
                    val hourly = GraphDataLoader.loadSettledHourlyForecasts(
                        hourlyForecastDao,
                        hourlyForecastHistoryDao,
                        lat,
                        lon,
                        sinceMs,
                        now + (48 * 60 * 60 * 1000),
                        listOf(currentSource.id),
                        now,
                    ).map { it.toHourlyForecast() }

                    val result = ActualTemperatureSeriesBuilder.blendObservationSeries(
                        observations = observations,
                        hourlyForecasts = hourly,
                        displaySourceId = currentSource.id,
                        userLat = lat,
                        userLon = lon,
                        startMs = sinceMs,
                        endMs = now,
                        personalStationWeight = widgetStateManager.getPersonalStationWeight(),
                        captureBreakdowns = ObservationsTabs.BLEND_TABLE_POINTS,
                    )
                    BlendTableFormatter.format(result.breakdowns, widgetStateManager.useCelsius())
                }
            } catch (e: Exception) {
                Log.e(TAG, "loadBlendTable failed", e)
                error = getString(R.string.blend_load_failed, e.message ?: e::class.java.simpleName)
                emptyList()
            }
            withContext(Dispatchers.Main) { renderBlendTable(tables.firstOrNull(), error) }
        }
    }

    private fun updateTab(
        tabView: TextView,
        indicatorView: View,
        selected: Boolean,
    ) {
        tabView.isSelected = selected
        tabView.setTextColor(Color.parseColor(if (selected) "#4FC3F7" else "#AAAAAA"))
        indicatorView.visibility = if (selected) View.VISIBLE else View.INVISIBLE
    }

    /**
     * Resolved on **every** load, never cached in a field.
     *
     * It used to be read once in `onCreate`. An activity created during a GPS excursion then held
     * the abandoned coordinate for its whole lifetime, and since every read here is location-scoped,
     * all three consumers went wrong together: the stations list and the Blend tab scoped to a site
     * the user had left, and the refresh button *fetched* for it. The screen showed "No recent
     * observations found for NWS" through eleven automatic reloads while five NWS stations sat in
     * the DB, and only a back-and-relaunch cleared it (2026-08-15, Samsung Fold — see
     * `plans/260815-observations-empty-list-stale-location-scope-opus.md`).
     *
     * Note that `onResume` would not have been enough: those reloads were driven by the DB flow in
     * [observeCurrentObservationUpdates] with the activity foreground and resumed throughout.
     *
     * Both steps are cheap — a `SharedPreferences` read, then at most one indexed row — so there is
     * no reason to hold the result beyond the load that asked for it.
     */
    private suspend fun resolveLocation(): Pair<Double, Double>? =
        (
            if (appWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
                widgetStateManager.getWidgetLocation(appWidgetId)
            } else {
                null
            }
            ) ?: weatherRepository.getLatestLocation()

    @OptIn(kotlinx.coroutines.FlowPreview::class)
    private fun observeCurrentObservationUpdates() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(
                    observationDao.observeLatestFetchedAt(),
                    appLogDao.observeLatestCurrentObservationFetchLogAt(),
                ) { latestObservationFetchAt, latestFetchLogAt ->
                    latestObservationFetchAt to latestFetchLogAt
                }
                    .distinctUntilChanged()
                    .debounce(autoRefreshDebounceMs)
                    .collect {
                        loadObservations()
                        loadFetchLogs()
                    }
            }
        }
    }

    private fun refreshData() {
        lifecycleScope.launch {
            val location = withContext(ioDispatcher) { resolveLocation() }

            if (location == null) {
                com.weatherwidget.widget.RefreshToast.show(
                    this@CurrentObservationsActivity,
                    "observations_refresh",
                    com.weatherwidget.shared.util.RefreshNotice.NotQueued(com.weatherwidget.shared.util.RefreshNotice.Reason.NO_LOCATION),
                )
                return@launch
            }

            val source = currentSource
            val obsKey = com.weatherwidget.widget.SettingsRefreshPartitionLoader.userRefreshKey("${source.id}:observations", location)
            val nowMs = System.currentTimeMillis()
            val lastRefresh = FetchMetadata.getLastUserRefreshTime(this@CurrentObservationsActivity, obsKey)
            when (val decision = UserRefreshThrottle.check(lastRefresh, nowMs, lastFetchMs = null)) {
                is UserRefreshThrottle.Decision.Throttled -> {
                    // Observations stay throttled, but still allow a free radar check (2-min throttle).
                    com.weatherwidget.widget.AndroidUserRadarRefresh.trigger(
                        this@CurrentObservationsActivity,
                        reason = "user_refresh:observations",
                    )
                    val notice = com.weatherwidget.shared.util.RefreshNotice.NotQueued(
                        com.weatherwidget.shared.util.RefreshNotice.Reason.RATE_LIMITED,
                        sourceName = source.name,
                        elapsedMinutes = decision.elapsedMinutes,
                        remainingMinutes = decision.remainingMinutes,
                    )
                    com.weatherwidget.widget.RefreshToast.show(this@CurrentObservationsActivity, "observations_refresh", notice)
                    return@launch
                }
                is UserRefreshThrottle.Decision.Allowed -> {
                    FetchMetadata.setLastUserRefreshTime(this@CurrentObservationsActivity, nowMs, obsKey)
                }
            }

            findViewById<View>(R.id.refresh_button).isEnabled = false
            findViewById<View>(R.id.refresh_button).alpha = 0.5f
            com.weatherwidget.widget.RefreshToast.show(this@CurrentObservationsActivity, "observations_refresh", com.weatherwidget.shared.util.RefreshNotice.Queued(com.weatherwidget.shared.util.RefreshNotice.Kind.OBSERVATIONS, source.shortDisplayName))
            
            // In the app scope, not lifecycleScope: closing this screen mid-fetch cancelled the
            // fetch and stored nothing (Fold 4, 2026-10-13). Leaving now cancels only the waiting.
            val (lat, lon) = location
            val repository = weatherRepository
            val stateManager = widgetStateManager
            val metar = metarObservationSource
            val dao = observationDao
            val historyDao = dailyHistoryDao
            val logDao = appLogDao
            suspend fun store(rows: List<ObservationEntity>) {
                if (rows.isNotEmpty()) writeObservations(dao, historyDao, logDao, lat, lon, rows.map { it.toReading() })
            }
            val override = refreshFetchOverride
            userRefreshRunner.start("user_observations_screen", afterDetached = repaintWidgetAfterDetach()) {
                if (override != null) {
                    override(lat, lon, source)
                    return@start
                }
                repository.refreshCurrentTemperature(
                    lat,
                    lon,
                    source = source,
                    reason = "user_observations_screen",
                    forceRefresh = true
                )
                // Every other feed (NWS, Tomorrow.io, ...) was already fetched by the call above:
                // ActualsFeedPolicy.currentTempFeeds reaches a borrowed feed even when it is not
                // visible. The station networks have their own fetchers. This used to call
                // refreshCurrentTemperature(source = provider), which dropped any provider that
                // was not itself visible, so Google borrowing NWS fetched nothing here.
                when (
                    com.weatherwidget.shared.util.ActualsFeedPolicy.feedFor(source, lat, lon) {
                        stateManager.getActualsProvider(it)
                    }
                ) {
                    // Through the shared write (ObservationWriteRun), as every other observation path.
                    WeatherSource.METAR -> store(metar.fetchObservations(lat, lon, hours = 24))
                    else -> Unit
                }
            }.await()
            widgetContentChanged = true
            
            loadObservations()
            loadFetchLogs()
            
            findViewById<View>(R.id.refresh_button).isEnabled = true
            findViewById<View>(R.id.refresh_button).alpha = 1.0f
            
            android.widget.Toast.makeText(this@CurrentObservationsActivity, getString(R.string.obs_refreshed_source, currentSource.shortDisplayName), android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateApiButton() {
        findViewById<TextView>(R.id.api_source_button).text = currentSource.shortDisplayName
        updateActualsSourceRow()
    }

    /**
     * Shows which feed supplies the displayed source's actuals, and lets the user change it.
     *
     * Sources that allow alternative providers (e.g. Silurian borrowing, or Open-Meteo) get the control.
     */
    private fun updateActualsSourceRow() {
        val row = findViewById<android.view.View>(R.id.actuals_source_row) ?: return
        if (!ActualsProviderResolver.allowsAlternativeProvider(currentSource)) {
            row.visibility = android.view.View.GONE
            return
        }
        row.visibility = android.view.View.VISIBLE
        val preference: (WeatherSource) -> WeatherSource? = { widgetStateManager.getActualsProvider(it) }
        val activeId = ActualsProviderResolver.providerIdFor(currentSource, preference)
        findViewById<TextView>(R.id.actuals_source_value).text = ActualsPickerLabels.value(
            activeId,
            ActualsProviderResolver.overriddenChoice(currentSource, preference),
        )
        row.setOnClickListener { showActualsSourceChooser(activeId) }
    }

    private fun showActualsSourceChooser(activeId: String) {
        val options = ActualsProviderResolver.candidateOptions(
            defaultProvider = ActualsProviderResolver.defaultProviderFor(currentSource),
        ) { com.weatherwidget.data.remote.BuiltInApiKeys.hasEffectiveKey(it, widgetStateManager) }
        if (options.isEmpty()) return
        ActualsProviderResolver.logPickerOpen(currentSource, options)
        // Tier is shown inline rather than as section headers: an AlertDialog list has no grouping,
        // and presenting Tomorrow.io's six-hour analysis window as equivalent to a thermometer would
        // be the one thing this picker must not do. Rows that cannot serve here stay in place,
        // greyed with the reason, so the list does not reshuffle as the user travels.
        val labels = options.map(ActualsPickerLabels::row)
        val adapter = ActualsOptionAdapter(this, labels, options.map { it.unavailable == null })

        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.obs_actuals_source_label)
            .setSingleChoiceItems(adapter, options.indexOfFirst { it.source.id == activeId }) { dialog, which ->
                if (!adapter.isEnabled(which)) return@setSingleChoiceItems
                val chosen = options[which].source
                ActualsProviderChangeCoordinator.apply(
                    context = this,
                    widgetStateManager = widgetStateManager,
                    displaySource = currentSource,
                    chosenProvider = chosen,
                )
                // A forced full sync of the displayed source: it re-reads that source's actuals.
                lifecycleScope.launch {
                    com.weatherwidget.widget.RefreshToast.show(this@CurrentObservationsActivity, "actuals_provider", com.weatherwidget.shared.util.RefreshNotice.Queued(com.weatherwidget.shared.util.RefreshNotice.Kind.FORECAST))
                }
                widgetContentChanged = true
                dialog.dismiss()
                updateActualsSourceRow()
                // The provider preference affects the local query immediately. Fresh network data
                // is app-owned WorkManager work, so closing this activity cannot cancel it.
                loadObservations()
                loadFetchLogs()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        val handled = AndroidKeyShortcuts.dispatch(
            event = event,
            currentFocus = currentFocus,
            resolveAction = { key, hasModifier ->
                com.weatherwidget.shared.util.WidgetKeyShortcuts.resolveSourceWindow(
                    key = key,
                    allowHorizontal = false,
                    hasModifier = hasModifier,
                )
            },
            allowRepeat = { it is com.weatherwidget.shared.util.WidgetKeyShortcuts.SourceWindowAction.CycleSource },
            onAction = { action ->
                when (action) {
                    com.weatherwidget.shared.util.WidgetKeyShortcuts.SourceWindowAction.Close -> {
                        finish()
                        true
                    }
                    is com.weatherwidget.shared.util.WidgetKeyShortcuts.SourceWindowAction.CycleSource -> {
                        cycleSource(forward = action.forward)
                        true
                    }
                    is com.weatherwidget.shared.util.WidgetKeyShortcuts.SourceWindowAction.StepHorizontal -> false
                }
            },
        )
        return if (handled) true else super.dispatchKeyEvent(event)
    }

    private fun cycleSource(forward: Boolean = true) {
        val visibleSources = effectiveVisibleSources()
        val nextIndex = com.weatherwidget.shared.util.WidgetKeyShortcuts.nextSourceIndex(
            currentIndex = visibleSources.indexOf(currentSource),
            size = visibleSources.size,
            forward = forward,
        ) ?: return
        currentSource = visibleSources[nextIndex]
        // The widget's source follows: the API button's switch (persist, paint, count, stale refresh),
        // which also paints the widget, so nothing is owed on exit for it.
        // plans/261119-sync-data-screen-sources-with-main.md
        DataScreenSourceSwitch.launch(
            applicationContext, applicationIoScope, appWidgetId, weatherRepository,
            com.weatherwidget.widget.handlers.WidgetIntentActionHandler.SwitchKind.OBSERVATIONS, currentSource,
        )

        updateApiButton()
        loadObservations()
        loadFetchLogs()
    }

    private fun effectiveVisibleSources(): List<WeatherSource> {
        return widgetStateManager.getVisibleSourcesOrder()
    }

    /**
     * The repaint [onDestroy] would have sent had the fetch landed first: a fetch that outlives this
     * screen asks for it itself. Captures only the application context and the widget id.
     */
    private fun <T> repaintWidgetAfterDetach(): suspend (T) -> Unit {
        val appContext = applicationContext
        val widgetId = appWidgetId
        return {
            if (CurrentObservationsSupport.shouldRefreshWidgetOnExit(widgetId, widgetContentChanged = true)) {
                appContext.sendBroadcast(
                    Intent(appContext, com.weatherwidget.widget.WidgetActionReceiver::class.java).apply {
                        action = com.weatherwidget.widget.WidgetActions.ACTION_REFRESH
                        putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
                        putExtra(com.weatherwidget.widget.WidgetActions.EXTRA_UI_ONLY, true)
                    },
                )
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // A simple inspection does not invalidate the widget. Repaint only the originating widget
        // after this activity actually changed its source or fetched fresh observations.
        if (CurrentObservationsSupport.shouldRefreshWidgetOnExit(appWidgetId, widgetContentChanged)) {
            val refreshIntent = Intent(this, com.weatherwidget.widget.WidgetActionReceiver::class.java).apply {
                action = com.weatherwidget.widget.WidgetActions.ACTION_REFRESH
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                putExtra(com.weatherwidget.widget.WidgetActions.EXTRA_UI_ONLY, true)
            }
            sendBroadcast(refreshIntent)
        }
    }


    /**
     * Paints the Blend tab: one table for the CURRENT blended point.
     *
     * Built as real per-column views rather than preformatted monospace text — a proportional font at
     * this size cannot hold fixed-width columns in alignment, and real rows also restore the
     * per-station tap target that opens the NWS time-series page (same affordance as the Observations
     * tab).
     */
    private fun renderBlendTable(table: BlendTable?, error: String?) {
        val summary = findViewById<TextView>(R.id.blend_summary)
        val rows = findViewById<TableLayout>(R.id.blend_rows)
        val legend = findViewById<TextView>(R.id.blend_legend)
        rows.removeAllViews()
        // TableLayout is a LinearLayout, so its own divider machinery draws the rules between rows —
        // no spacer views to keep in sync with the row list.
        //
        // GradientDrawable.setSize, NOT ColorDrawable: LinearLayout reads the divider height from the
        // drawable's INTRINSIC height, and ColorDrawable reports -1 (setBounds does not change that),
        // so a ColorDrawable divider draws at zero height and is silently invisible.
        val rulePx = (BLEND_RULE_DP * resources.displayMetrics.density).toInt().coerceAtLeast(1)
        rows.dividerDrawable = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            setColor(BLEND_RULE_COLOR)
            setSize(0, rulePx)
        }
        rows.showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE or LinearLayout.SHOW_DIVIDER_BEGINNING

        if (table == null) {
            summary.text = error ?: getString(R.string.blend_no_points)
            legend.text = ""
            return
        }

        summary.text = "${table.timeLabel}  \u2192  ${table.blendedLabel}   " +
            getString(R.string.blend_stations_count, table.stationCount)
        summary.setTextColor(BLEND_COLOR_PRIMARY)

        rows.addView(
            blendRowView(
                cells = BlendTableFormatter.COLUMN_HEADERS,
                colors = List(BlendTableFormatter.COLUMN_HEADERS.size) { BLEND_COLOR_SECONDARY },
                textSizeSp = BLEND_HEADER_SP,
                bold = true,
            ),
        )

        table.rows.forEach { row ->
            val historyUrl = row.historyUrl
            val rawColor = when (row.outlierStatus) {
                SpatialOutlierWeight.Status.IGNORED -> BLEND_COLOR_ERROR
                SpatialOutlierWeight.Status.SUSPECT -> BLEND_COLOR_DERIVED
                SpatialOutlierWeight.Status.NORMAL -> BLEND_COLOR_PRIMARY
            }
            val valueColor = when {
                row.outlierStatus == SpatialOutlierWeight.Status.IGNORED -> BLEND_COLOR_ERROR
                row.outlierStatus == SpatialOutlierWeight.Status.SUSPECT || row.isExtrapolated -> BLEND_COLOR_DERIVED
                else -> BLEND_COLOR_PRIMARY
            }
            val weightColor = when (row.outlierStatus) {
                SpatialOutlierWeight.Status.IGNORED -> BLEND_COLOR_ERROR
                SpatialOutlierWeight.Status.SUSPECT -> BLEND_COLOR_DERIVED
                SpatialOutlierWeight.Status.NORMAL -> BLEND_COLOR_SECONDARY
            }
            val view = blendRowView(
                cells = listOf(
                    row.station,
                    row.type,
                    row.km,
                    row.lastRead,
                    row.age,
                    row.raw,
                    row.valueFedToBlend,
                    row.weightShare,
                ),
                colors = listOf(
                    if (historyUrl != null) BLEND_COLOR_LINK else BLEND_COLOR_PRIMARY,
                    if (row.stationType == StationType.OFFICIAL) BLEND_COLOR_OFFICIAL else BLEND_COLOR_PERSONAL,
                    BLEND_COLOR_SECONDARY,
                    BLEND_COLOR_DERIVED,
                    BLEND_COLOR_SECONDARY,
                    rawColor,
                    valueColor,
                    weightColor,
                ),
                textSizeSp = BLEND_DATA_SP,
                bold = false,
            )
            if (historyUrl != null) {
                view.isClickable = true
                view.setOnClickListener { openStationHistory(historyUrl) }
            }
            rows.addView(view)
        }

        legend.text = BlendTableFormatter.LEGEND.joinToString("\n")
    }

    /** One [TableRow] of right-sized, right-coloured cells. Column 2/4/6 are numeric, so right-align. */
    private fun blendRowView(
        cells: List<String>,
        colors: List<Int>,
        textSizeSp: Float,
        bold: Boolean,
    ): TableRow {
        val row = TableRow(this)
        cells.forEachIndexed { index, text ->
            val cell = TextView(this)
            cell.text = text
            cell.setTextColor(colors[index])
            cell.textSize = textSizeSp
            cell.maxLines = 1
            if (bold) cell.setTypeface(cell.typeface, android.graphics.Typeface.BOLD)
            cell.gravity = when (index) {
                in BLEND_NUMERIC_COLUMNS -> Gravity.END
                in BlendTableFormatter.CENTERED_COLUMNS -> Gravity.CENTER_HORIZONTAL
                else -> Gravity.START
            }
            // Generous vertical padding: the rows are the thing being compared line-for-line against
            // the Observations tab, and tightly packed large text is hard to track across seven columns.
            cell.setPadding(0, BLEND_ROW_PAD_PX, BLEND_CELL_GAP_PX, BLEND_ROW_PAD_PX)
            row.addView(cell)
        }
        return row
    }

    private fun openStationHistory(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)))
        } catch (e: android.content.ActivityNotFoundException) {
            Log.w(TAG, "No browser to open $url", e)
        }
    }

    private fun showRenameDialog(entity: ObservationEntity) {
        val editText = android.widget.EditText(this).apply {
            setText(
                entity.stationName
                    .replace("Meteo: Recent: ", "")
                    .replace("VisCr: Recent: ", "")
                    .replace("WAPI: Recent: ", ""),
            )
            setSelectAllOnFocus(true)
        }

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.name_location_title)
            .setMessage(R.string.name_location_message)
            .setView(editText)
            .setPositiveButton(R.string.save) { _, _ ->
                val newName = editText.text.toString().trim()
                if (newName.isNotEmpty()) {
                    saveLocationAlias(entity.locationLat, entity.locationLon, newName)
                    loadObservations() // Refresh UI
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun saveLocationAlias(lat: Double, lon: Double, name: String) {
        val prefs = com.weatherwidget.util.SharedPreferencesUtil.getPrefs(this, "weather_widget_prefs")
        val key = String.format("alias_%.3f_%.3f", lat, lon)
        prefs.edit().putString(key, name).apply()
    }

    @VisibleForTesting
    internal fun loadObservations() {
        loadObservationsJob?.cancel()
        loadObservationsJob = lifecycleScope.launch(ioDispatcher) {
            try {
                // The rule — site scope, recent else newest stored, latest per station, the main-reading
                // fallback, the subtitle — is :shared StationsList (desktop's Current Observations window too).
                val location = resolveLocation()
                val source = currentSource
                val host = RoomStationsListHost(observationDao, location)
                val result = StationsList.load(host, source, location, System.currentTimeMillis())
                val observations = result.rows

                withContext(Dispatchers.Main) {
                    Log.d(TAG, StationsList.line(host, source, result))
                    adapter.submitList(observations, widgetStateManager.getPersonalStationWeight())
                    val subtitleView = findViewById<TextView>(R.id.subtitle)
                    val actualsName = StationsList.actualsDisplayName(source) { widgetStateManager.getActualsProvider(it) }
                    val subtitleText = when (result.subtitle) {
                        StationsList.Subtitle.NONE_FOUND -> getString(R.string.obs_subtitle_none_found, actualsName)
                        // Everything shown is older than the 24h window; say how old rather than
                        // letting it pass for current.
                        StationsList.Subtitle.STALE -> getString(
                            R.string.obs_subtitle_stale,
                            actualsName,
                            StaleObservationFallback.formatAge(result.staleAgeMs ?: 0L),
                        )
                        null -> null
                    }
                    subtitleView.text = subtitleText.orEmpty()
                    subtitleView.visibility = if (subtitleText != null) View.VISIBLE else View.GONE

                    maybeAutoRefreshStaleDisplay(location, observations)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error loading observations", e)
            }
        }
    }

    @VisibleForTesting
    internal fun loadFetchLogs() {
        loadFetchLogsJob?.cancel()
        loadFetchLogsJob = lifecycleScope.launch(ioDispatcher) {
            try {
                val filteredLogs = appLogDao.getCurrentObservationFetchLogs(200)
                    .filter { CurrentObservationsSupport.matchesFetchLog(it, currentSource) }

                val logText = filteredLogs.joinToString("\n") { log ->
                    val time = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(log.timestamp))
                    "[$time] ${CurrentObservationsSupport.formatFetchLog(log, currentSource)}"
                }
                withContext(Dispatchers.Main) {
                    findViewById<TextView>(R.id.fetch_logs).text =
                        if (logText.isEmpty()) {
                            getString(R.string.obs_no_fetch_logs, currentSource.shortDisplayName)
                        } else {
                            logText
                        }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error loading fetch logs", e)
            }
        }
    }

    /**
     * Phase C of plans/260821-observations-stale-site-autorefresh.md: when what this screen is
     * showing is stale, repair it now instead of waiting for a periodic loop to happen to write
     * our key (the 2026-08-21 incident: 78 minutes of "Fetched 7:17 PM" while plugged in).
     *
     * Runs on every load's Main-thread render, but [StaleDisplayRefreshPolicy]'s debounce keeps
     * the actual resample+fetch to at most one per [StaleDisplayRefreshPolicy.TRIGGER_DEBOUNCE_MS]
     * even though the insert-flow observer reloads on every DB change.
     */
    private fun maybeAutoRefreshStaleDisplay(
        location: Pair<Double, Double>?,
        observations: List<ObservationEntity>,
    ) {
        val prefs = com.weatherwidget.util.SharedPreferencesUtil.getPrefs(this, PREFS_NAME)
        val decision = StaleDisplayRefreshPolicy.evaluate(
            nowMs = System.currentTimeMillis(),
            newestFetchedMs = observations.maxOfOrNull { it.fetchedAt },
            newestReportedMs = observations.maxOfOrNull { it.timestamp },
            lastTriggerMs = prefs.getLong(KEY_LAST_STALE_AUTO_REFRESH_MS, 0L),
        )
        // SKIP_FRESH is the common case and RECENT_TRIGGER is derivable from the preceding `fired`
        // row's timestamp — persisting either would make this the noisiest tag in app_logs.
        if (decision != StaleDisplayRefreshPolicy.Decision.SKIP_FRESH &&
            decision != StaleDisplayRefreshPolicy.Decision.RECENT_TRIGGER
        ) {
            Log.d(TAG, "stale display auto-refresh decision=${decision.name} rows=${observations.size}")
            lifecycleScope.launch(ioDispatcher) {
                appLogDao.log(
                    OBS_STALE_AUTO_REFRESH_TAG,
                    "source=${currentSource.id} outcome=${decision.outcomeToken}",
                )
            }
        }
        if (decision != StaleDisplayRefreshPolicy.Decision.FIRE || location == null) return

        prefs.edit().putLong(KEY_LAST_STALE_AUTO_REFRESH_MS, System.currentTimeMillis()).apply()
        lifecycleScope.launch {
            try {
                val refreshedLocation = withContext(ioDispatcher) {
                    resampleLocation(applicationContext, TRIGGER_SOURCE)
                    // Re-resolve after the resample: if it detected a move, the anchor may have
                    // just changed, and fetching under the abandoned coordinate would write
                    // another orphan fragment.
                    resolveLocation() ?: location
                }
                val (lat, lon) = refreshedLocation
                val source = currentSource
                val repository = weatherRepository
                val override = forceRefreshDisplayedSource
                // App scope, as the Refresh button: leaving the screen must not discard the fetch.
                userRefreshRunner.start("stale_observations_screen", afterDetached = repaintWidgetAfterDetach()) {
                    if (override != null) {
                        override(lat, lon)
                    } else {
                        repository.refreshCurrentTemperature(
                            lat,
                            lon,
                            source = source,
                            reason = "stale_observations_screen",
                            forceRefresh = true,
                        )
                    }
                }.await()
                widgetContentChanged = true
                loadObservations()
                loadFetchLogs()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Stale-display auto refresh failed", e)
                withContext(ioDispatcher) {
                    appLogDao.log(
                        OBS_STALE_AUTO_REFRESH_TAG,
                        "source=${currentSource.id} outcome=failed error=${e.message ?: e::class.java.simpleName}",
                        "WARN",
                    )
                }
            }
        }
    }



    internal companion object {
        private const val STATE_SELECTED_TAB = "selected_tab"
        private const val STATE_WIDGET_CONTENT_CHANGED = "widget_content_changed"
        private const val PREF_KEY_LAST_TAB = "last_selected_obs_tab"
        private const val PREFS_NAME = "weather_widget_prefs"

        @VisibleForTesting
        internal const val KEY_LAST_STALE_AUTO_REFRESH_MS = "last_stale_obs_auto_refresh_ms"

        /** GpsResampler trigger name and app_logs outcome prefix live on this token. */
        internal const val TRIGGER_SOURCE = "observations_screen"
        private const val OBS_STALE_AUTO_REFRESH_TAG = "OBS_STALE_AUTO_REFRESH"

        private const val BLEND_DATA_SP = 20f
        private const val BLEND_HEADER_SP = 16f
        private const val BLEND_ROW_PAD_PX = 14
        private const val BLEND_CELL_GAP_PX = 34
        private const val BLEND_RULE_DP = 1f

        /** km, age, raw and weight share read as numbers, so they right-align. */
        private val BLEND_NUMERIC_COLUMNS = BlendTableFormatter.NUMERIC_COLUMNS

        /**
         * Hairline rules between rows. Barely-there on purpose: the table is scanned column-wise (raw
         * vs fed-to-blend), so the rules only need to stop the eye drifting a row — anything stronger
         * competes with the amber/white value colouring that carries the meaning.
         */
        private val BLEND_RULE_COLOR = Color.parseColor("#2A2A2E")

        private val BLEND_COLOR_PRIMARY = Color.parseColor("#FFFFFF")
        private val BLEND_COLOR_SECONDARY = Color.parseColor("#AAAAAA")
        private val BLEND_COLOR_LINK = Color.parseColor("#4FC3F7")
        private val BLEND_COLOR_OFFICIAL = Color.parseColor("#2BFF88")
        private val BLEND_COLOR_PERSONAL = Color.parseColor("#B0B0B8")

        /** Amber: this number was derived from the forecast, not measured (or suspect outlier). */
        private val BLEND_COLOR_DERIVED = Color.parseColor("#E8A24E")

        /** Red: reading ignored as a spatial outlier (0% blend weight). */
        private val BLEND_COLOR_ERROR = Color.parseColor("#FF3366")
        @VisibleForTesting
        internal var autoRefreshDebounceMs: Long = 500L
    }
}

/**
 * A single-choice row list whose unusable rows are greyed and not selectable. `AlertDialog`'s
 * `setSingleChoiceItems(Array)` has no per-row enabled state; `isEnabled` here is what the
 * `ListView` consults before it checks or reports a row.
 */
internal class ActualsOptionAdapter(
    context: android.content.Context,
    labels: List<String>,
    private val enabled: List<Boolean>,
) : android.widget.ArrayAdapter<String>(context, android.R.layout.simple_list_item_single_choice, labels) {
    override fun areAllItemsEnabled(): Boolean = enabled.all { it }

    override fun isEnabled(position: Int): Boolean = enabled[position]

    override fun getView(position: Int, convertView: android.view.View?, parent: android.view.ViewGroup): android.view.View =
        super.getView(position, convertView, parent).apply {
            isEnabled = enabled[position]
            alpha = if (enabled[position]) 1f else 0.45f
        }
}
