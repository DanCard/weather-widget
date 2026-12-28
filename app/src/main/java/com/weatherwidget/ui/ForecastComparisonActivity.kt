package com.weatherwidget.ui

import com.weatherwidget.shared.util.WeatherSourceOrdering
import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import com.weatherwidget.shared.graph.DaySourceComparison
import com.weatherwidget.shared.graph.ForecastEvolutionCutoff
import com.weatherwidget.shared.graph.ForecastComparisonHeader
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import android.util.TypedValue
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope

import dagger.hilt.android.AndroidEntryPoint
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

import com.weatherwidget.R
import com.weatherwidget.data.local.AppLogDao
import com.weatherwidget.data.local.log
import com.weatherwidget.data.local.DailyHistoryDao
import com.weatherwidget.data.local.DailyHistoryEntity
import com.weatherwidget.data.local.ForecastDao
import com.weatherwidget.data.local.ForecastEntity
import com.weatherwidget.data.remote.QuotaScope
import com.weatherwidget.shared.util.RefreshOutcome
import com.weatherwidget.shared.util.RetryWait
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.graph.ForecastComparisonViewLogic
import com.weatherwidget.shared.graph.ForecastComparisonViewLogic.ButtonMode
import com.weatherwidget.shared.graph.ForecastComparisonViewLogic.GraphMode
import com.weatherwidget.widget.handlers.GraphDataLoader
import com.weatherwidget.shared.actuals.DailyActualsSource
import com.weatherwidget.data.repository.FetchMetadata
import com.weatherwidget.data.repository.WeatherRepository
import com.weatherwidget.shared.util.UserRefreshThrottle
import com.weatherwidget.stats.AccuracyCalculator
import com.weatherwidget.stats.RainAccuracyCalculator
import com.weatherwidget.shared.stats.RainAccuracyReport
import com.weatherwidget.shared.stats.RainAccuracySummary
import com.weatherwidget.shared.stats.RainAccuracyTable
import com.weatherwidget.shared.stats.TemperatureAccuracyTable
import com.weatherwidget.widget.EvolutionPoint
import com.weatherwidget.widget.ForecastEvolutionRenderer
import com.weatherwidget.widget.ViewMode
import com.weatherwidget.widget.WidgetActionReceiver
import com.weatherwidget.widget.WidgetConstants
import com.weatherwidget.widget.WidgetStateManager
import com.weatherwidget.widget.handlers.DayClickHelper
import com.weatherwidget.widget.handlers.WidgetIntentRouter
import java.time.LocalDate
import java.time.Duration
import java.time.LocalDateTime
import javax.inject.Inject

@AndroidEntryPoint
class ForecastComparisonActivity : AppCompatActivity() {
    @Inject
    lateinit var forecastDao: ForecastDao

    @Inject
    lateinit var userRefreshRunner: com.weatherwidget.shared.util.UserRefreshRunner

    @Inject
    lateinit var dailyHistoryDao: DailyHistoryDao

    @Inject
    lateinit var hourlyForecastDao: com.weatherwidget.data.local.HourlyForecastDao

    @Inject
    lateinit var hourlyForecastHistoryDao: com.weatherwidget.data.local.HourlyForecastHistoryDao

    @Inject
    lateinit var observationDao: com.weatherwidget.data.local.ObservationDao

    @Inject
    lateinit var accuracyCalculator: AccuracyCalculator

    @Inject
    lateinit var rainAccuracyCalculator: RainAccuracyCalculator

    @Inject
    lateinit var weatherRepository: WeatherRepository

    @Inject
    lateinit var appLogDao: AppLogDao

    /** Outlives this screen: a source switch finishes (persist, paint, count) after a quick back. */
    @Inject
    @com.weatherwidget.di.ApplicationIoScope
    lateinit var applicationIoScope: kotlinx.coroutines.CoroutineScope

    /** A refresh is running; further taps are logged and ignored rather than swallowed unseen. */
    private var refreshInFlight = false

    companion object {
        /** Repaints the widget that opened this screen; application context only, so a detached fetch can call it. */
        private fun sendUiOnlyWidgetRefresh(appContext: android.content.Context, widgetId: Int) {
            if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return
            appContext.sendBroadcast(
                Intent(appContext, WidgetActionReceiver::class.java).apply {
                    action = com.weatherwidget.widget.WidgetActions.ACTION_REFRESH
                    putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
                    putExtra(com.weatherwidget.widget.WidgetActions.EXTRA_UI_ONLY, true)
                },
            )
        }

        /** [RetryWait] in the user's locale: ICU SHORT width ("20 sec", "1 min", "1 hr" in English). */
        fun retryWaitText(context: android.content.Context, wait: RetryWait): String {
            val unit = when (wait.unit) {
                RetryWait.WaitUnit.SECOND -> android.icu.util.MeasureUnit.SECOND
                RetryWait.WaitUnit.MINUTE -> android.icu.util.MeasureUnit.MINUTE
                RetryWait.WaitUnit.HOUR -> android.icu.util.MeasureUnit.HOUR
            }
            val locale = context.resources.configuration.locales[0]
            return android.icu.text.MeasureFormat.getInstance(locale, android.icu.text.MeasureFormat.FormatWidth.SHORT)
                .format(android.icu.util.Measure(wait.amount, unit))
        }

        const val EXTRA_TARGET_DATE = "target_date"
        const val EXTRA_LAT = "latitude"
        const val EXTRA_LON = "longitude"
        const val EXTRA_SOURCE = "source"
        private const val TAG = "ForecastComparisonActivity"

        /**
         * The localized [RefreshOutcome.text]: "Google refreshed · Hourly forecast quota used · resets
         * 12 AM", from existing strings only (plans/261016-history-refresh-outcome-shared-desktop-parity.md).
         */
        fun refreshOutcomeText(
            context: android.content.Context,
            outcome: RefreshOutcome,
            sourceName: String,
            nowMs: Long = System.currentTimeMillis(),
        ): String {
            if (outcome is RefreshOutcome.Failed) {
                return RefreshOutcome.failedText(
                    outcome,
                    sourceName,
                    couldNotRefresh = { context.getString(R.string.forecast_comparison_refresh_failed, it) },
                    errorCodeText = { com.weatherwidget.widget.GraphFailureWatermarkRenderer.localizedErrorCodeText(context, it) },
                    // "retrying in 1 min", not a clock time (user 2026-11-28).
                    retrying = {
                        context.getString(R.string.refresh_retrying_in, retryWaitText(context, RetryWait.of(it, nowMs)))
                    },
                )
            }
            val refreshed = context.getString(R.string.obs_refreshed_source, sourceName)
            val refused = when (outcome) {
                is RefreshOutcome.Refused -> {
                    val reset = android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(outcome.untilMs))
                    context.getString(
                        when (outcome.scope) {
                            QuotaScope.SOURCE -> R.string.watermark_quota_daily
                            QuotaScope.HOURLY_FORECAST -> R.string.watermark_quota_hourly_forecast
                            QuotaScope.DAILY_FORECAST -> R.string.watermark_quota_daily_forecast
                        },
                        reset,
                    )
                }
                RefreshOutcome.HourlyIncomplete -> context.getString(R.string.watermark_rate_limited_partial)
                else -> return refreshed
            }
            return "$refreshed · $refused"
        }

        fun hasRequiredHistoryExtras(
            targetDate: String?,
            hasLatExtra: Boolean,
            hasLonExtra: Boolean,
        ): Boolean = targetDate != null && hasLatExtra && hasLonExtra

        fun resolveForecastFetchTime(
            sourceSuccessMs: Long,
            lastFullFetchMs: Long,
        ): Long = if (sourceSuccessMs > 0L) sourceSuccessMs else lastFullFetchMs

        internal fun selectLatestCompleteActualFromForecasts(forecasts: List<ForecastEntity>): ForecastEntity? =
            forecasts
                .asSequence()
                .filter { it.highTemp != null && it.lowTemp != null }
                .maxByOrNull { it.fetchedAt }
    }

    private var graphMode = GraphMode.EVOLUTION
    private var cachedSnapshots: List<ForecastEntity> = emptyList()
    private var cachedApiActualRow: DailyHistoryEntity? = null
    private var cachedLocationActuals = ForecastComparisonViewLogic.LocationActuals.NONE
    private var cachedDate: LocalDate? = null
    private var cachedRequestedSource: WeatherSource? = null
    /** The last "All sources" rows, re-sorted in place on a header tap without reloading. */
    private var sourceCompareRows: Pair<LocalDate, List<DaySourceComparison.Row>>? = null
    /** The accuracy card's last-loaded sections; the rain day line follows [targetLocalDate] without reloading. */
    private var temperatureRows: List<TemperatureAccuracyTable.Row>? = null
    private var rainReport: RainAccuracyReport? = null
    /** The bottom "Upcoming rainfall" multi-day summaries; selected-day highlight and period filter follow state. */
    private var upcomingRainfallSummary: com.weatherwidget.shared.graph.UpcomingRainfall.SummaryByPeriod =
        com.weatherwidget.shared.graph.UpcomingRainfall.SummaryByPeriod.EMPTY
    private lateinit var targetDate: String
    private var targetLat: Double = 0.0
    private var targetLon: Double = 0.0
    private lateinit var targetLocalDate: LocalDate
    private lateinit var widgetStateManager: WidgetStateManager

    /** The stored-data version [loadData] last read at, so a write landing while away or on screen reloads. */
    private val dataSeen = com.weatherwidget.shared.util.StoredDataSeen()

    /**
     * One job per loader, cancelled when the next load starts: reloads now follow every stored write, so
     * an older, slower load must not paint over a newer one.
     */
    private var dataJob: Job? = null

    /** The enabled sources [loadData] last loaded with: a Settings add/remove/reorder reloads on return. */
    private var loadedSources: List<WeatherSource>? = null

    /** When [loadData] last ran: today's high line is decided then, so a later 2pm/5pm boundary reloads. */
    private var loadedAt: LocalDateTime = LocalDateTime.now()
    private var comparisonJob: Job? = null
    private var accuracyJob: Job? = null
    private var upcomingRainfallJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_forecast_comparison)

        val intentTargetDate = intent.getStringExtra(EXTRA_TARGET_DATE)
        val lat = intent.getDoubleExtra(EXTRA_LAT, 0.0)
        val lon = intent.getDoubleExtra(EXTRA_LON, 0.0)
        val requestedSource = ForecastComparisonViewLogic.normalizeSource(intent.getStringExtra(EXTRA_SOURCE))

        if (!hasRequiredHistoryExtras(intentTargetDate, intent.hasExtra(EXTRA_LAT), intent.hasExtra(EXTRA_LON))) {
            Log.e(TAG, "Missing required extras")
            finish()
            return
        }
        widgetStateManager = WidgetStateManager(this)
        targetDate = checkNotNull(intentTargetDate)
        targetLat = lat
        targetLon = lon
        targetLocalDate = LocalDate.parse(targetDate)

        Log.d(TAG, "Loading forecast history for $targetDate at $lat, $lon (source=$requestedSource)")

        findViewById<ImageButton>(R.id.back_button).setOnClickListener { finish() }
        findViewById<TextView>(R.id.title).setOnClickListener { finish() }
        findViewById<ImageButton>(R.id.prev_day_button).setOnClickListener {
            navigateToDay(targetLocalDate.minusDays(1))
        }
        findViewById<ImageButton>(R.id.next_day_button).setOnClickListener {
            navigateToDay(targetLocalDate.plusDays(1))
        }
        findViewById<View>(R.id.api_source_button).setOnClickListener {
            cycleApiSource()
        }
        findViewById<View>(R.id.refresh_button).setOnClickListener {
            refreshViewedSource()
        }
        findViewById<View>(R.id.settings_button).setOnClickListener {
            val widgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
            startActivity(
                SettingsActivity.createIntent(
                    this,
                    com.weatherwidget.shared.util.BugReportFormat.ORIGIN_COMPARISON,
                    widgetId,
                ),
            )
        }
        applyDataScreenStyle()
        findViewById<Button>(R.id.source_comparison_apply_order_button).setOnClickListener {
            applySourceComparisonOrder()
        }

        val visibleSources = effectiveVisibleSources()
        cachedRequestedSource = requestedSource?.takeIf { it in visibleSources } ?: visibleSources.firstOrNull()
        updateApiSourceButton()

        val graphModeButton = findViewById<Button>(R.id.graph_mode_button)
        graphModeButton.setOnClickListener {
            val date = cachedDate
            val hasActualValues = cachedApiActualRow?.apiHighTemp != null && cachedApiActualRow?.apiLowTemp != null
            val showTemperatureButton = ForecastComparisonViewLogic.shouldShowTemperatureButton(date, hasActualValues)
            if (ForecastComparisonViewLogic.shouldLaunchTemperature(date != null, showTemperatureButton)) {
                launchWidgetTemperatureMode(date!!)
                return@setOnClickListener
            }

            graphMode = if (graphMode == GraphMode.EVOLUTION) GraphMode.ERROR else GraphMode.EVOLUTION
            updateModeUi()
            if (cachedDate != null) {
                displayData(
                    cachedSnapshots, cachedApiActualRow, cachedLocationActuals, cachedDate!!, cachedRequestedSource,
                )
            }
        }
        updateModeUi()

        updateTitle()
        updatePrevButtonEnabled()

        loadData(
            targetDate = targetDate,
            lat = targetLat,
            lon = targetLon,
            date = targetLocalDate,
            requestedSource = checkNotNull(cachedRequestedSource),
        )
        loadAccuracySummary(targetLat, targetLon)
        loadUpcomingRainfall(targetLat, targetLon)
        watchStoredData()
        if (savedInstanceState == null) {
            val source = checkNotNull(cachedRequestedSource)
            lifecycleScope.launch {
                com.weatherwidget.widget.ViewingForecastRefresher.onScreenOpen(this@ForecastComparisonActivity, source, targetLat, targetLon, "history_open") {
                    fetchViewedSource(source, "history_open", userRefresh = false)
                }
                com.weatherwidget.widget.ViewingActualsRefresher.onScreenOpen(this@ForecastComparisonActivity, source, targetLat, targetLon, "history_open")
            }
        }
    }

    /**
     * Reloads when stored data changes, while resumed only:
     * - back from another screen (Settings → Refresh data starts on top of this one), the rows this screen
     *   read predate the refresh (plans/261113-android-data-screens-reload-after-settings-refresh.md);
     * - on screen, a fetch landing after the last load (Fold 4 2026-11-16: Google 0.5 s and Open-Meteo's
     *   retry 75 s after the return) left Age at `3h` (plans/261116-comparison-screen-reloads-while-open.md).
     * Paused under another screen, nothing reloads; the next resume catches up once.
     */
    private fun watchStoredData() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                dataSeen.reloads().collect { trigger ->
                    appLogDao.log(
                        com.weatherwidget.shared.util.StoredDataSeen.LOG_TAG,
                        com.weatherwidget.shared.util.StoredDataSeen.logMessage("history", trigger),
                        "INFO",
                    )
                    loadData(targetDate, targetLat, targetLon, targetLocalDate, cachedRequestedSource)
                    loadAccuracySummary(targetLat, targetLon)
                    loadUpcomingRainfall(targetLat, targetLon)
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) { reloadAtTodayHighBoundaries() }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) { reloadIfSourcesChanged() }
        }
    }

    /**
     * Back from Settings with sources added, removed or reordered: reload so "All sources" and the
     * accuracy summary list the new set. A removal writes nothing, so [watchStoredData]'s stored-data
     * reload never fires for it. A removed viewed source falls to the first enabled one.
     */
    private fun reloadIfSourcesChanged() {
        val current = effectiveVisibleSources()
        val loaded = loadedSources
        if (!ForecastComparisonViewLogic.sourcesChangedSinceLoad(loaded, current)) return
        ForecastComparisonViewLogic.logSourcesChangedReload(checkNotNull(loaded), current)
        cachedRequestedSource = ForecastComparisonViewLogic.sourceForList(cachedRequestedSource, current)
        updateApiSourceButton()
        loadData(targetDate, targetLat, targetLon, targetLocalDate, cachedRequestedSource)
        loadAccuracySummary(targetLat, targetLon)
        loadUpcomingRainfall(targetLat, targetLon)
    }

    /**
     * Today's high line is decided on load (2pm line, 5pm trim; [ForecastComparisonViewLogic.nextTodayHighBoundary]).
     * Waits for each boundary after the last load and reloads if today is still shown. Counting from
     * [loadedAt] rather than now makes a boundary that passed while paused reload at once on resume.
     */
    private suspend fun reloadAtTodayHighBoundaries() {
        var checkedThrough = loadedAt
        while (true) {
            val from = maxOf(checkedThrough, loadedAt)
            val boundary = ForecastComparisonViewLogic.nextTodayHighBoundary(from.toLocalDate(), from) ?: return
            delay(Duration.between(LocalDateTime.now(), boundary).toMillis().coerceAtLeast(0L) + 1_000L)
            checkedThrough = boundary
            if (loadedAt < boundary && targetLocalDate == boundary.toLocalDate()) {
                ForecastComparisonViewLogic.logTodayBoundaryReload(boundary)
                loadData(targetDate, targetLat, targetLon, targetLocalDate, cachedRequestedSource)
            }
        }
    }

    private fun navigateToDay(newDate: LocalDate) {
        targetLocalDate = newDate
        targetDate = newDate.toString()
        updateTitle()
        updatePrevButtonEnabled()
        loadData(
            targetDate = targetDate,
            lat = targetLat,
            lon = targetLon,
            date = targetLocalDate,
            requestedSource = cachedRequestedSource,
        )
        renderAccuracySummary()
        renderUpcomingRainfall()
    }

    private fun updateTitle() {
        val dateText = ForecastComparisonHeader.dateLabel(targetLocalDate)
        findViewById<TextView>(R.id.title).text =
            getString(R.string.forecast_comparison_title_format, dateText)
    }

    private fun updatePrevButtonEnabled() {
        val prevButton = findViewById<ImageButton>(R.id.prev_day_button)
        val canGoBack = ForecastComparisonHeader.canGoBack(targetLocalDate)
        prevButton.isEnabled = canGoBack
        prevButton.alpha = if (canGoBack) 1.0f else 0.3f
    }

    private fun loadData(
        targetDate: String,
        lat: Double,
        lon: Double,
        date: LocalDate,
        requestedSource: WeatherSource?,
    ) {
        val targetDateEpoch = date.toEpochDay() * WidgetConstants.MS_IN_A_DAY
        dataSeen.markLoaded() // before any read: a write landing mid-load must still read as a change
        loadedAt = LocalDateTime.now()
        loadedSources = effectiveVisibleSources()
        loadSourceComparison(date, lat, lon)
        dataJob?.cancel()
        dataJob = lifecycleScope.launch(Dispatchers.IO) {
            try {
                val allSnapshots = forecastDao.getForecastEvolution(targetDateEpoch, lat, lon)
                val snapshots =
                    if (requestedSource != null) {
                        allSnapshots.filter { it.source == requestedSource.id }
                    } else {
                        allSnapshots
                    }
                Log.d(TAG, "Found ${snapshots.size} snapshots for $targetDate")

                val isPastDate = date.isBefore(LocalDate.now())
                val apiActualRow: DailyHistoryEntity? = if (isPastDate && requestedSource != null) {
                    resolveApiActual(targetDateEpoch, lat, lon, requestedSource)
                } else {
                    null
                }

                val appActuals = dailyHistoryDao.getExtremesInRange(targetDateEpoch, targetDateEpoch, lat, lon)
                val zone = java.time.ZoneId.systemDefault()
                val todayHourly =
                    if (requestedSource != null && ForecastComparisonViewLogic.needsTodayHourly(date)) {
                        // Raw box read collapsed to one site: a stale GPS-fragment's hours must not
                        // drive the settle look-ahead (HourlyProximityQueryAllowlistTest).
                        GraphDataLoader.unifyToNearestSite(
                            hourlyForecastDao.getHourlyForecastsForSources(
                                date.atStartOfDay(zone).toInstant().toEpochMilli(),
                                date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli(),
                                lat, lon, listOf(requestedSource.id, WeatherSource.GENERIC_GAP.id),
                            ),
                            lat, lon,
                        )
                    } else {
                        emptyList()
                    }
                val locationActuals = ForecastComparisonViewLogic.locationActuals(
                    date = date,
                    now = java.time.LocalDateTime.now(zone),
                    zone = zone,
                    lat = lat,
                    lon = lon,
                    sourceId = requestedSource?.id,
                    rows = appActuals.map {
                        ForecastComparisonViewLogic.LocationActualRow(
                            it.source, it.locationLat, it.locationLon,
                            it.computedHighTemp, it.computedLowTemp, it.computedHighAt, it.computedLowAt,
                        )
                    },
                    todayHourly = todayHourly,
                    epochMs = { it.dateTime },
                    temperature = { it.temperature },
                )

                withContext(Dispatchers.Main) {
                    displayData(snapshots, apiActualRow, locationActuals, date, requestedSource)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Error loading forecast history", e)
            }
        }
    }

    /**
     * Finds the API-reported actual for [requestedSource] by looking in daily_history rows
     * that have non-null [DailyHistoryEntity.apiHighTemp]/[DailyHistoryEntity.apiLowTemp].
     *
     * Multiple same-site fragments can exist for one source/date (legacy un-quantized location
     * keys alongside the quantized grid). [ApiActualPicker.pickNearestComplete] picks the
     * NEAREST fragment with complete api values — not just the nearest fragment — so a partial
     * row (e.g. apiLowTemp null after a truncated NWS gridpoint response) never shadows a
     * complete one sitting a few metres away. Mirrors the desktop pick in ForecastComparisonWindow.
     */
    private suspend fun resolveApiActual(
        targetDateEpoch: Long,
        lat: Double,
        lon: Double,
        requestedSource: WeatherSource,
    ): DailyHistoryEntity? {
        val allRows = dailyHistoryDao.getExtremesInRange(targetDateEpoch, targetDateEpoch, lat, lon)

        val row = com.weatherwidget.shared.actuals.ApiActualPicker.pickNearestComplete(
            rows = allRows,
            lat = lat,
            lon = lon,
            sourceId = requestedSource.id,
            source = { it.source },
            locationLat = { it.locationLat },
            locationLon = { it.locationLon },
            apiHigh = { it.apiHighTemp },
            apiLow = { it.apiLowTemp },
        )
        if (row != null) {
            Log.d(TAG, "API actual for ${requestedSource.id}: apiHigh=${row.apiHighTemp} apiLow=${row.apiLowTemp}")
            return row
        }

        val sourceRows = allRows.filter { it.source == requestedSource.id }
        Log.d(
            TAG,
            "No API actual available for ${requestedSource.id} " +
                "(fragments=${sourceRows.size}, " +
                "partial=${sourceRows.count { it.apiHighTemp != null || it.apiLowTemp != null }})",
        )
        return null
    }

    private fun displayData(
        snapshots: List<ForecastEntity>,
        apiActualRow: DailyHistoryEntity?,
        locationActuals: ForecastComparisonViewLogic.LocationActuals,
        date: LocalDate,
        requestedSource: WeatherSource?,
    ) {
        cachedSnapshots = snapshots
        cachedApiActualRow = apiActualRow
        cachedLocationActuals = locationActuals
        cachedDate = date
        cachedRequestedSource = requestedSource
        updateApiSourceButton()

        // Drop temperature points fetched after the solar 5-hour-prior cutoffs (sunset − 5 h
        // high / sunrise − 5 h low) — or after the extreme was reached if earlier (extending to
        // the earliest pre-extreme post-cutoff fetch when pre-cutoff data is missing or > 8 h
        // stale; today's high only trims on highReachedAt once settled at 5pm).
        val evolutionPoints = ForecastEvolutionCutoff.points(
            rows = snapshots.map {
                ForecastEvolutionCutoff.Row(
                    dateOfPredictionMs = it.dateOfPrediction,
                    fetchedAt = it.fetchedAt,
                    highTemp = it.highTemp,
                    lowTemp = it.lowTemp,
                    sourceId = it.source,
                    lastConfirmedAt = it.lastConfirmedAt,
                    precipProbability = it.precipProbability,
                    daytimePrecipProbability = it.daytimePrecipProbability,
                    nighttimePrecipProbability = it.nighttimePrecipProbability,
                    hourlyDayPrecipMax = it.hourlyDayPrecipMax,
                    hourlyNightPrecipMax = it.hourlyNightPrecipMax,
                    hourlyDayPrecipCombined = it.hourlyDayPrecipCombined,
                    hourlyNightPrecipCombined = it.hourlyNightPrecipCombined,
                )
            },
            targetDate = date,
            highReachedAt = locationActuals.highReachedAt,
            lowReachedAt = locationActuals.lowReachedAt,
            lat = targetLat,
            lon = targetLon,
        )

        val snapshotSummaryView = findViewById<TextView>(R.id.snapshot_summary_text)
        // The view always shows a single selected API at a time (snapshots are pre-filtered to the
        // requested source in loadData), drawn as one forecast series in one color. The count is just
        // the snapshots for that API.
        val summaryCount = evolutionPoints.size
        val sourceLabelForSummary = requestedSource?.displayName
            ?: getString(R.string.forecast_comparison_api_fallback_label)
        snapshotSummaryView.text =
            getString(R.string.forecast_comparison_summary_single, summaryCount, sourceLabelForSummary)
        if (summaryCount == 0) {
            snapshotSummaryView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            snapshotSummaryView.setTextColor(resources.getColor(R.color.widget_text_primary, theme))
            snapshotSummaryView.setTypeface(snapshotSummaryView.typeface, android.graphics.Typeface.BOLD)
        } else {
            snapshotSummaryView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            snapshotSummaryView.setTextColor(resources.getColor(R.color.widget_text_secondary, theme))
            snapshotSummaryView.setTypeface(snapshotSummaryView.typeface, android.graphics.Typeface.NORMAL)
        }

        updateFreshnessCard()

        val isPastDate = date.isBefore(LocalDate.now())
        val todayCutoffWarningView = findViewById<TextView>(R.id.today_cutoff_warning_text)
        if (ForecastComparisonViewLogic.shouldShowTodayCutoffWarning(date)) {
            val use24h = android.text.format.DateFormat.is24HourFormat(this)
            val (highCutoffLabel, lowCutoffLabel) = com.weatherwidget.shared.stats.TemperatureAccuracyTable.cutoffTimeLabels(
                use24HourClock = use24h,
                date = date,
                lat = targetLat,
                lon = targetLon,
            )
            todayCutoffWarningView.text = getString(
                R.string.forecast_comparison_today_cutoff_warning,
                highCutoffLabel,
                lowCutoffLabel,
            )
            todayCutoffWarningView.setTextColor(android.graphics.Color.parseColor(com.weatherwidget.shared.graph.DataScreenStyle.WARNING_TEXT))
            todayCutoffWarningView.visibility = View.VISIBLE
        } else {
            todayCutoffWarningView.visibility = View.GONE
        }
        // Single forecast legend (one color for every API), relabeled to the selected API.
        findViewById<TextView>(R.id.legend_forecast_text).apply {
            text = requestedSource?.shortDisplayName ?: getString(R.string.forecast_comparison_api_fallback_label)
            setTextSize(
                android.util.TypedValue.COMPLEX_UNIT_SP,
                com.weatherwidget.shared.graph.ForecastEvolutionStyle.SOURCE_LEGEND_TEXT_SIZE_SP,
            )
        }

        val apiHigh = if (isPastDate) apiActualRow?.apiHighTemp else null
        val apiLow = if (isPastDate) apiActualRow?.apiLowTemp else null
        val computedHighTemp = locationActuals.high
        val computedLowTemp = locationActuals.low
        val actualsDisplay = ForecastComparisonViewLogic.actualsDisplay(isPastDate, apiHigh, apiLow, locationActuals)

        findViewById<View>(R.id.legend_actual_group).visibility =
            if (actualsDisplay.showApiActualLegend) View.VISIBLE else View.GONE
        findViewById<View>(R.id.legend_app_actual_group).visibility =
            if (actualsDisplay.showLocationActualLegend) View.VISIBLE else View.GONE

        // Single forecast legend (one color for every API), relabeled to the selected API.
        findViewById<TextView>(R.id.legend_forecast_text).text =
            requestedSource?.shortDisplayName ?: getString(R.string.forecast_comparison_api_fallback_label)

        val actualsLegendCard = findViewById<View>(R.id.actuals_legend_card)
        if (actualsDisplay.showFooterCard) {
            actualsLegendCard.visibility = View.VISIBLE

            val apiActualGroup = findViewById<View>(R.id.footer_api_actual_group)
            val apiActualText = findViewById<TextView>(R.id.footer_api_actual_text)
            val apiFooter = actualsDisplay.apiFooter
            if (apiFooter != null) {
                apiActualGroup.visibility = View.VISIBLE
                val sourceLabel = requestedSource?.displayName ?: getString(R.string.forecast_comparison_api_fallback_label)
                // Provenance: a station value derived from our retained observations, because the
                // endpoint could no longer serve that day, is not the same claim as a live pull.
                val provenance =
                    if (DailyActualsSource.fromStored(apiActualRow?.actualsSource) ==
                        DailyActualsSource.CACHED_OBSERVATIONS
                    ) {
                        " (" + getString(R.string.forecast_comparison_actual_from_cache) + ")"
                    } else {
                        ""
                    }
                apiActualText.text = getString(
                    R.string.forecast_comparison_api_actual,
                    sourceLabel,
                    formatTemp(apiFooter.high),
                    formatTemp(apiFooter.low),
                ) + provenance
            } else {
                apiActualGroup.visibility = View.GONE
            }

            val locationActualGroup = findViewById<View>(R.id.footer_location_actual_group)
            val locationActualText = findViewById<TextView>(R.id.footer_location_actual_text)
            val locationFooter = actualsDisplay.locationFooter
            if (locationFooter != null) {
                locationActualGroup.visibility = View.VISIBLE
                locationActualText.text = getString(
                    R.string.forecast_comparison_location_actual,
                    formatTemp(locationFooter.high),
                    formatTemp(locationFooter.low),
                )
            } else {
                locationActualGroup.visibility = View.GONE
            }
        } else {
            actualsLegendCard.visibility = View.GONE
        }

        val highGraphView = findViewById<ImageView>(R.id.high_temp_graph)
        val lowGraphView = findViewById<ImageView>(R.id.low_temp_graph)
        val rainGraphView = findViewById<ImageView>(R.id.rain_chance_graph)
        val highCard = findViewById<View>(R.id.high_graph_card)
        val lowCard = findViewById<View>(R.id.low_graph_card)
        val rainCard = findViewById<View>(R.id.rain_graph_card)
        val rainLegendDayGroup = findViewById<View>(R.id.rain_legend_day_group)
        val rainLegendNightGroup = findViewById<View>(R.id.rain_legend_night_group)
        val highTitle = findViewById<TextView>(R.id.high_graph_title)
        val lowTitle = findViewById<TextView>(R.id.low_graph_title)
        val rainTitle = findViewById<TextView>(R.id.rain_graph_title)
        val noDataTextView = findViewById<TextView>(R.id.no_data_text)
        val isErrorMode = graphMode == GraphMode.ERROR

        val displayMetrics = resources.displayMetrics
        val width = displayMetrics.widthPixels - dpToPx(44)
        val height = dpToPx(220)

        highTitle.text = if (isErrorMode) getString(R.string.forecast_error_high_title) else getString(R.string.forecast_evolution_high_title)
        lowTitle.text = if (isErrorMode) getString(R.string.forecast_error_low_title) else getString(R.string.forecast_evolution_low_title)
        rainTitle.text = getString(R.string.forecast_evolution_rain_title) + " " +
            getString(
                R.string.evolution_days_ahead_format,
                com.weatherwidget.shared.graph.ForecastEvolutionGeometry.RAIN_EVOLUTION_WINDOW_DAYS.toInt(),
            )

        val rainSeries = com.weatherwidget.shared.graph.ForecastEvolutionGeometry.rainSeries(evolutionPoints)
        val showRainCard = ForecastComparisonViewLogic.shouldShowRainEvolution(isErrorMode, rainSeries.hasAny)
        val hasTempPoints = evolutionPoints.any { it.highTemp != null || it.lowTemp != null }

        if (evolutionPoints.isNotEmpty()) {
            if (isErrorMode && !actualsDisplay.errorGraphAvailable) {
                noDataTextView.text = getString(R.string.forecast_error_requires_actuals)
                noDataTextView.visibility = View.VISIBLE
                highCard.visibility = View.GONE
                lowCard.visibility = View.GONE
                rainCard.visibility = View.GONE
                return
            }

            noDataTextView.visibility = View.GONE
            highCard.visibility = if (hasTempPoints) View.VISIBLE else View.GONE
            lowCard.visibility = if (hasTempPoints) View.VISIBLE else View.GONE

            if (hasTempPoints) {
                val useCelsius = widgetStateManager.useCelsius()
                fun render(actual: Float?, appActual: Float?, isHigh: Boolean) =
                    if (isErrorMode) {
                        if (isHigh) ForecastEvolutionRenderer.renderHighErrorGraph(
                            this, evolutionPoints, actual, appActual, width, height, useCelsius = useCelsius,
                        ) else ForecastEvolutionRenderer.renderLowErrorGraph(
                            this, evolutionPoints, actual, appActual, width, height, useCelsius = useCelsius,
                        )
                    } else {
                        if (isHigh) ForecastEvolutionRenderer.renderHighGraph(
                            this, evolutionPoints, actual, appActual, width, height, useCelsius = useCelsius,
                        ) else ForecastEvolutionRenderer.renderLowGraph(
                            this, evolutionPoints, actual, appActual, width, height, useCelsius = useCelsius,
                        )
                    }

                highGraphView.setImageBitmap(render(apiHigh, computedHighTemp, isHigh = true))
                lowGraphView.setImageBitmap(render(apiLow, computedLowTemp, isHigh = false))
            }

            if (showRainCard) {
                rainCard.visibility = View.VISIBLE
                val use24h = android.text.format.DateFormat.is24HourFormat(this)
                findViewById<TextView>(R.id.rain_legend_day_text).text =
                    com.weatherwidget.shared.graph.ForecastEvolutionGeometry.rainDayLegendLabel(
                        targetDate = targetLocalDate,
                        dayLabel = getString(R.string.forecast_evolution_rain_day),
                        use24HourClock = use24h,
                    )
                findViewById<TextView>(R.id.rain_legend_night_text).text =
                    com.weatherwidget.shared.graph.ForecastEvolutionGeometry.rainNightLegendLabel(
                        targetDate = targetLocalDate,
                        nightLabel = getString(R.string.forecast_evolution_rain_night),
                        use24HourClock = use24h,
                    )
                rainLegendDayGroup.visibility = if (rainSeries.day.isNotEmpty()) View.VISIBLE else View.GONE
                rainLegendNightGroup.visibility = if (rainSeries.night.isNotEmpty()) View.VISIBLE else View.GONE
                rainGraphView.setImageBitmap(
                    ForecastEvolutionRenderer.renderRainChanceGraph(this, evolutionPoints, width, height),
                )
            } else {
                rainCard.visibility = View.GONE
            }
        } else {
            val sourceLabel = requestedSource?.displayName ?: getString(R.string.forecast_comparison_no_data_fallback_source)
            noDataTextView.text = getString(R.string.forecast_comparison_no_data_for_source, sourceLabel)
            noDataTextView.visibility = View.VISIBLE
            highCard.visibility = View.GONE
            lowCard.visibility = View.GONE
            rainCard.visibility = View.GONE
        }
        updateModeUi()
    }

    private fun formatTemp(value: Float): String {
        return com.weatherwidget.shared.util.TempUtils.formatTemp(value, widgetStateManager.useCelsius()) ?: ""
    }

    /**
     * Recomputes daily_history from already-stored observations before falling back to a
     * background refresh for dates that still have no recoverable actuals.
     */
    private suspend fun backfillDailyExtremesIfNeeded(lat: Double, lon: Double) {
        val endDate = LocalDate.now()
        val startDate = endDate.minusDays(2)
        val startEpoch = startDate.toEpochDay() * WidgetConstants.MS_IN_A_DAY
        val endEpoch = endDate.toEpochDay() * WidgetConstants.MS_IN_A_DAY
        weatherRepository.recomputeDailyExtremesFromStoredObservations(lat, lon, startDate, endDate, force = true)
        val existingHistory = dailyHistoryDao.getExtremesInRange(startEpoch, endEpoch, lat, lon)
        val actualsSources = widgetStateManager.getVisibleSourcesOrder().filter { it.supportsTemperatureActuals }

        for (source in actualsSources) {
            val existingDates = existingHistory.filter { it.source == source.id }.map { it.date }.toSet()
            val forecastDates =
                forecastDao.getForecastsInRangeBySource(startEpoch, endEpoch, lat, lon, source.id)
                    .map { it.targetDate }
                    .toSet()

            val missingDates = forecastDates - existingDates
            if (missingDates.isNotEmpty()) {
                Log.d(TAG, "Still missing ${source.id} daily_history after local recompute for ${missingDates.size} date(s): $missingDates")
                // Opening history surfaces gaps in stored actuals; fetch that source in the
                // background so they are backfilled before the user looks at another day.
                HistoryGapRefresh.request(
                    context = this,
                    stateManager = widgetStateManager,
                    widgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID),
                    source = source,
                )
                break
            }
        }
    }

    private fun loadAccuracySummary(lat: Double, lon: Double) {
        accuracyJob?.cancel()
        accuracyJob = lifecycleScope.launch(Dispatchers.IO) {
            try {
                backfillDailyExtremesIfNeeded(lat, lon)
                val visibleSources = effectiveVisibleSources()
                val comparison = accuracyCalculator.calculateComparison(lat, lon, 30)
                val rows = visibleSources
                    .filter { it != WeatherSource.GENERIC_GAP }
                    .map { TemperatureAccuracyTable.Row(it, comparison.statsFor(it)) }
                // Rain is graded separately so a failure there never blanks the temperature section.
                val rain = try {
                    rainAccuracyCalculator.report(
                        visibleSources.filter { it != WeatherSource.GENERIC_GAP },
                        lat,
                        lon,
                        30,
                    )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Error loading rain accuracy", e)
                    null
                }
                withContext(Dispatchers.Main) {
                    temperatureRows = rows
                    rainReport = rain
                    renderAccuracySummary()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Error loading forecast accuracy summary", e)
                withContext(Dispatchers.Main) {
                    findViewById<View>(R.id.accuracy_temp_container).visibility = View.GONE
                    findViewById<View>(R.id.accuracy_rain_container).visibility = View.GONE
                    val summaryView = findViewById<TextView>(R.id.accuracy_summary_text)
                    summaryView.visibility = View.VISIBLE
                    summaryView.text = getString(R.string.error_loading_accuracy_summary)
                }
            }
        }
    }

    /** Temperature table + legend, then Rain amount table + day line + legend (main thread). */
    private fun renderAccuracySummary() {
        val rows = temperatureRows ?: return
        val tempContainer = findViewById<View>(R.id.accuracy_temp_container)
        val rainContainer = findViewById<View>(R.id.accuracy_rain_container)
        val summaryView = findViewById<TextView>(R.id.accuracy_summary_text)
        val text = android.text.SpannableStringBuilder()
        fun header(resId: Int) {
            val start = text.length
            text.append(getString(resId))
            text.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), start, text.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            text.append("\n")
        }

        if (TemperatureAccuracyTable.hasAnyData(rows)) {
            tempContainer.visibility = View.VISIBLE
            renderTemperatureAccuracyTable(rows)
        } else {
            tempContainer.visibility = View.GONE
            header(R.string.accuracy_section_temperature)
            text.append(getString(R.string.forecast_comparison_no_history_yet))
        }

        val report = rainReport
        if (report != null) {
            val rainRows = RainAccuracyTable.rows(report)
            if (rainRows.isNotEmpty()) {
                rainContainer.visibility = View.VISIBLE
                renderRainAccuracyTable(rainRows, report)
            } else {
                rainContainer.visibility = View.GONE
                if (text.isNotEmpty()) text.append("\n\n")
                header(R.string.accuracy_section_rain)
                text.append(getString(R.string.rain_score_no_data))
                RainAccuracySummary.dayLine(report, targetLocalDate, LocalDate.now())?.let {
                    text.append("\n\n").append(rainDayText(it))
                }
            }
        } else {
            rainContainer.visibility = View.GONE
        }

        if (text.isNotEmpty()) {
            summaryView.visibility = View.VISIBLE
            summaryView.text = text
        } else {
            summaryView.visibility = View.GONE
        }
    }

    private fun renderRainAccuracyTable(rows: List<RainAccuracyTable.Row>, report: RainAccuracyReport) {
        val table = findViewById<android.widget.LinearLayout>(R.id.accuracy_rain_table)
        table.removeAllViews()

        val cells = rows.map { RainAccuracyTable.cells(it) }
        val headers = listOf(
            getString(R.string.rain_table_col_rank),
            getString(R.string.source_compare_col_source),
            getString(R.string.accuracy_table_col_err),
            getString(R.string.source_compare_col_bias),
            getString(R.string.rain_table_col_hit),
            getString(R.string.accuracy_table_col_days),
        )
        val layout = RainAccuracyTable.layout(
            tableWidth = sourceCompareTableWidthPx().toFloat(),
            headers = headers,
            cells = cells,
            measure = comparisonTextMeasurer(TemperatureAccuracyTable.TABLE_FONT_SP),
        )
        val primary = DataScreenStyler.color(com.weatherwidget.shared.graph.DataScreenStyle.TEXT_PRIMARY)
        val secondary = DataScreenStyler.color(com.weatherwidget.shared.graph.DataScreenStyle.TEXT_SECONDARY)

        table.addView(rainAccuracyRow(headers, layout, secondary, bold = false))
        cells.forEachIndexed { i, c ->
            table.addView(
                rainAccuracyRow(
                    values = c.values(),
                    layout = layout,
                    color = primary,
                    bold = rows[i].source == cachedRequestedSource,
                ),
            )
        }

        val dayView = findViewById<TextView>(R.id.accuracy_rain_day_text)
        val dayLine = RainAccuracySummary.dayLine(report, targetLocalDate, LocalDate.now())
        if (dayLine != null) {
            dayView.visibility = View.VISIBLE
            dayView.text = rainDayText(dayLine)
        } else {
            dayView.visibility = View.GONE
        }
        findViewById<TextView>(R.id.accuracy_rain_legend).text = rainAccuracyLegend()
    }

    private fun rainAccuracyRow(
        values: List<String>,
        layout: RainAccuracyTable.Layout,
        color: Int,
        bold: Boolean,
    ): View {
        val row = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            setPadding(0, dpToPx(2), 0, dpToPx(2))
        }
        values.forEachIndexed { i, v ->
            row.addView(
                TextView(this).apply {
                    text = v
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, TemperatureAccuracyTable.TABLE_FONT_SP)
                    setTextColor(color)
                    if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
                    gravity = if (i <= 1) android.view.Gravity.START else android.view.Gravity.END
                    maxLines = 1
                    setPadding(0, 0, 0, 0)
                    layoutParams = android.widget.LinearLayout.LayoutParams(
                        layout.widths[i].toInt(),
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                },
            )
        }
        return row
    }

    private fun rainAccuracyLegend(): CharSequence {
        val entries = listOf(
            getString(R.string.rain_legend_lead_label) to getString(R.string.rain_legend_lead_note),
            getString(R.string.accuracy_table_col_err) to getString(R.string.rain_legend_err_note),
            getString(R.string.source_compare_col_bias) to getString(R.string.rain_legend_bias_note),
            getString(R.string.rain_table_col_hit) to getString(R.string.rain_legend_hit_note),
            getString(R.string.accuracy_table_col_days) to getString(R.string.rain_legend_days_note),
        )
        val text = android.text.SpannableStringBuilder()
        entries.forEachIndexed { i, (label, note) ->
            if (i > 0) text.append("\n")
            text.append(label, android.text.style.StyleSpan(android.graphics.Typeface.BOLD), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            text.append(" ").append(note)
        }
        return text
    }

    private fun renderTemperatureAccuracyTable(rows: List<TemperatureAccuracyTable.Row>) {
        val groupRow = findViewById<android.widget.FrameLayout>(R.id.accuracy_temp_group_row)
        val table = findViewById<android.widget.LinearLayout>(R.id.accuracy_temp_table)
        groupRow.removeAllViews()
        table.removeAllViews()

        val useCelsius = widgetStateManager.useCelsius()
        val cells = rows.map { TemperatureAccuracyTable.cells(it, useCelsius) }
        val errLabel = getString(R.string.accuracy_table_col_err)
        val biasLabel = getString(R.string.source_compare_col_bias)
        val withinHeader = TemperatureAccuracyTable.withinLimitHeader(useCelsius)
        val headers = listOf(
            getString(R.string.source_compare_col_source),
            errLabel,
            biasLabel,
            errLabel,
            biasLabel,
            withinHeader,
            getString(R.string.accuracy_table_col_days),
        )
        val layout = TemperatureAccuracyTable.layout(
            tableWidth = sourceCompareTableWidthPx().toFloat(),
            headers = headers,
            cells = cells,
            measure = comparisonTextMeasurer(TemperatureAccuracyTable.TABLE_FONT_SP),
        )
        val primary = DataScreenStyler.color(com.weatherwidget.shared.graph.DataScreenStyle.TEXT_PRIMARY)
        val secondary = DataScreenStyler.color(com.weatherwidget.shared.graph.DataScreenStyle.TEXT_SECONDARY)

        groupRow.addView(temperatureAccuracyGroupRow(layout, secondary))
        table.addView(temperatureAccuracyRow(headers, layout, secondary, bold = false))
        cells.forEachIndexed { i, c ->
            table.addView(
                temperatureAccuracyRow(
                    values = c.values(),
                    layout = layout,
                    color = primary,
                    bold = rows[i].source == cachedRequestedSource,
                ),
            )
        }
        findViewById<TextView>(R.id.accuracy_temp_legend).text = temperatureAccuracyLegend(
            useCelsius = useCelsius,
            use24HourClock = android.text.format.DateFormat.is24HourFormat(this),
            lat = targetLat,
            lon = targetLon,
        )
    }

    private fun temperatureAccuracyGroupRow(layout: TemperatureAccuracyTable.Layout, color: Int): View {
        val (highStart, highWidth) = layout.highGroupBounds()
        val (lowStart, lowWidth) = layout.lowGroupBounds()
        val row = android.widget.FrameLayout(this)
        fun addGroup(labelRes: Int, startPx: Float, widthPx: Float) {
            val group = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL }
            group.addView(
                TextView(this).apply {
                    text = getString(labelRes)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, TemperatureAccuracyTable.TABLE_FONT_SP)
                    setTextColor(color)
                    gravity = android.view.Gravity.CENTER_HORIZONTAL
                    maxLines = 1
                },
                android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            group.addView(
                View(this).apply { setBackgroundColor(color); alpha = 0.5f },
                android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    dpToPx(1),
                ).apply { topMargin = dpToPx(1) },
            )
            row.addView(
                group,
                android.widget.FrameLayout.LayoutParams(
                    widthPx.toInt(),
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = startPx.toInt() },
            )
        }
        addGroup(R.string.source_compare_col_high, highStart, highWidth)
        addGroup(R.string.source_compare_col_low, lowStart, lowWidth)
        return row
    }

    private fun temperatureAccuracyRow(
        values: List<String>,
        layout: TemperatureAccuracyTable.Layout,
        color: Int,
        bold: Boolean,
    ): View {
        val row = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            setPadding(0, dpToPx(2), 0, dpToPx(2))
        }
        values.forEachIndexed { i, v ->
            row.addView(
                TextView(this).apply {
                    text = v
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, TemperatureAccuracyTable.TABLE_FONT_SP)
                    setTextColor(color)
                    if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
                    gravity = if (i == 0) android.view.Gravity.START else android.view.Gravity.END
                    maxLines = 1
                    setPadding(0, 0, 0, 0)
                    layoutParams = android.widget.LinearLayout.LayoutParams(
                        layout.widths[i].toInt(),
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                },
            )
        }
        return row
    }

    internal fun temperatureAccuracyLegend(
        useCelsius: Boolean,
        use24HourClock: Boolean,
        lat: Double? = null,
        lon: Double? = null,
        date: LocalDate = LocalDate.now(),
    ): CharSequence {
        val (highCutoff, lowCutoff) = TemperatureAccuracyTable.cutoffTimeLabels(
            use24HourClock = use24HourClock,
            date = date,
            lat = lat,
            lon = lon,
        )
        val afterHigh = TemperatureAccuracyTable.afterHighCutoffLabel(
            use24HourClock = use24HourClock,
            date = date,
            lat = lat,
            lon = lon,
        )
        val withinDeg = TemperatureAccuracyTable.withinLimitDeg(useCelsius)
        val entries = listOf(
            getString(R.string.accuracy_legend_lead_label) to getString(R.string.accuracy_legend_lead_note, highCutoff, lowCutoff, afterHigh),
            getString(R.string.accuracy_table_col_err) to getString(R.string.accuracy_legend_err_note),
            getString(R.string.source_compare_col_bias) to getString(R.string.accuracy_legend_bias_note),
            TemperatureAccuracyTable.withinLimitHeader(useCelsius) to getString(R.string.accuracy_legend_within_note, withinDeg),
        )
        val text = android.text.SpannableStringBuilder()
        entries.forEachIndexed { i, (label, note) ->
            if (i > 0) text.append("\n")
            text.append(label, android.text.style.StyleSpan(android.graphics.Typeface.BOLD), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            text.append(" ").append(note)
        }
        return text
    }

    private fun rainScoreText(line: RainAccuracySummary.ScoreLine): String = when (line) {
        is RainAccuracySummary.ScoreLine.Ranked -> {
            val s = line.score
            val bias = s.biasMm ?: 0f
            val lean = when (RainAccuracySummary.lean(bias)) {
                RainAccuracySummary.Lean.WET -> getString(R.string.rain_lean_wet, RainAccuracySummary.signedAmount(bias))
                RainAccuracySummary.Lean.DRY -> getString(R.string.rain_lean_dry, RainAccuracySummary.signedAmount(bias))
                RainAccuracySummary.Lean.EVEN -> getString(R.string.rain_lean_even)
            }
            getString(
                R.string.rain_score_ranked,
                line.rank,
                s.source.displayName,
                RainAccuracySummary.amount(s.meanAbsErrorMm ?: 0f),
                lean,
                RainAccuracySummary.percent(s.hitRate ?: 0f),
                s.rainDays,
            )
        }
        is RainAccuracySummary.ScoreLine.TooFewRainDays ->
            getString(R.string.rain_score_too_few, line.score.source.displayName, line.score.rainDays)
        is RainAccuracySummary.ScoreLine.NoScoredDays ->
            getString(R.string.rain_score_no_days, line.source.displayName)
    }

    private fun rainDayText(line: RainAccuracySummary.DayLine): String = when (line) {
        is RainAccuracySummary.DayLine.Result -> getString(
            R.string.rain_day_result,
            ForecastComparisonHeader.dateLabel(line.date),
            RainAccuracySummary.measuredAmount(line.actualMm),
            line.entries.joinToString(" · ") { e ->
                (if (e.closest) "★ " else "") + "${e.source.displayName} ${e.predMm?.let(RainAccuracySummary::amount) ?: "—"}"
            },
        )
        is RainAccuracySummary.DayLine.Insufficient ->
            getString(R.string.rain_day_insufficient, ForecastComparisonHeader.dateLabel(line.date), line.hours)
        RainAccuracySummary.DayLine.Today -> getString(R.string.rain_day_today)
    }

    private fun formatBias(bias: Double, useCelsius: Boolean): String =
        ForecastComparisonViewLogic.formatBias(bias, useCelsius) { v, low ->
            getString(if (low) R.string.bias_low_suffix else R.string.bias_high_suffix, v)
        }

    private fun updateModeUi() {
        val modeButton = findViewById<Button>(R.id.graph_mode_button)
        val actualLegendText = findViewById<TextView>(R.id.legend_actual_text)
        val hasActualValues = cachedApiActualRow?.apiHighTemp != null && cachedApiActualRow?.apiLowTemp != null
        when (ForecastComparisonViewLogic.graphModeButton(cachedDate, hasActualValues, graphMode)) {
            ButtonMode.EVOLUTION -> {
                modeButton.text = getString(R.string.forecast_mode_evolution)
                actualLegendText.text = getString(R.string.legend_actual)
            }
            ButtonMode.ERROR -> {
                modeButton.text = getString(R.string.forecast_mode_error)
                actualLegendText.text = getString(R.string.legend_zero_error)
            }
            ButtonMode.TEMPERATURE -> {
                modeButton.text = getString(R.string.forecast_show_hourly)
                actualLegendText.text = getString(R.string.legend_actual)
            }
        }
    }

    private fun launchWidgetTemperatureMode(targetDay: LocalDate) {
        val appWidgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) {
            Log.w(TAG, "Cannot switch widget to hourly mode: missing appWidgetId")
            return
        }

        val offset = DayClickHelper.calculatePrecipitationOffset(LocalDateTime.now(), targetDay)
        val startMs = SystemClock.elapsedRealtime()
        Log.d(TAG, "launchWidgetTemperatureMode: start widget=$appWidgetId targetDay=$targetDay offset=$offset")
        lifecycleScope.launch(Dispatchers.IO) {
            WidgetIntentRouter.handleSetView(
                context = this@ForecastComparisonActivity,
                appWidgetId = appWidgetId,
                targetMode = ViewMode.TEMPERATURE,
                targetOffset = offset,
            )
            val afterSetViewMs = SystemClock.elapsedRealtime()
            Log.d(TAG, "launchWidgetTemperatureMode: handleSetView complete in ${afterSetViewMs - startMs}ms")
            withContext(Dispatchers.Main) {
                val beforeFinishMs = SystemClock.elapsedRealtime()
                Log.d(TAG, "launchWidgetTemperatureMode: finishing activity at +${beforeFinishMs - startMs}ms")
                finish()
            }
        }
    }

    private fun dpToPx(dp: Int): Int {
        return (dp * resources.displayMetrics.density).toInt()
    }

    /**
     * "All sources for <day>": every visible source's forecast for [date], sorted by the remembered
     * column (shared [DaySourceComparison]; desktop draws the same rows in `DaySourceComparisonTable`).
     */
    private fun loadSourceComparison(date: LocalDate, lat: Double, lon: Double) {
        val sources = effectiveVisibleSources()
        comparisonJob?.cancel()
        comparisonJob = lifecycleScope.launch(Dispatchers.IO) {
            try {
                val rows = DaySourceComparison.load(
                    host = RoomDaySourceComparisonHost(
                        forecastDao, dailyHistoryDao, hourlyForecastHistoryDao, observationDao, sources,
                    ),
                    date = date,
                    lat = lat,
                    lon = lon,
                    now = LocalDateTime.now(),
                    use24HourClock = android.text.format.DateFormat.is24HourFormat(this@ForecastComparisonActivity),
                    rainLookaheadHours = widgetStateManager.getHeaderRainLookaheadHours(),
                    cloudCoverHour = widgetStateManager.getCloudCoverHour(),
                )
                withContext(Dispatchers.Main) {
                    // A slower load for a day the user has since left must not paint over the new day.
                    if (date == targetLocalDate) renderSourceComparison(date, rows)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Error loading all-sources comparison for $date", e)
            }
        }
    }

    private fun renderSourceComparison(date: LocalDate, rows: List<DaySourceComparison.Row>) {
        val card = findViewById<View>(R.id.source_comparison_card)
        val table = findViewById<android.widget.LinearLayout>(R.id.source_comparison_table)
        table.removeAllViews()
        findViewById<android.widget.FrameLayout>(R.id.source_comparison_rain_group).removeAllViews()
        if (rows.isEmpty()) {
            card.visibility = View.GONE
            return
        }
        card.visibility = View.VISIBLE
        sourceCompareRows = date to rows
        val sort = DaySourceComparison.Sort.decode(widgetStateManager.sourceCompareSort())
        val sorted = DaySourceComparison.sort(rows, sort)
        val locale = java.util.Locale.getDefault()
        val dayText = "${date.dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, locale)} " +
            "${date.month.getDisplayName(java.time.format.TextStyle.SHORT, locale)} ${date.dayOfMonth}"
        findViewById<TextView>(R.id.source_comparison_title).text = getString(R.string.source_compare_title, dayText)
        val applyOrderButton = findViewById<Button>(R.id.source_comparison_apply_order_button)
        val canApplyOrder = DaySourceComparison.canApplyOrder(
            widgetStateManager.getEnabledSourcesOrder().map { it.id },
            sorted,
        )
        applyOrderButton.isEnabled = canApplyOrder
        applyOrderButton.alpha = if (canApplyOrder) 1.0f else 0.4f

        val useCelsius = widgetStateManager.useCelsius()
        val nowMs = System.currentTimeMillis()
        val cells = sorted.map { DaySourceComparison.cells(it, nowMs, useCelsius) }
        val primary = DataScreenStyler.color(com.weatherwidget.shared.graph.DataScreenStyle.TEXT_PRIMARY)
        val secondary = DataScreenStyler.color(com.weatherwidget.shared.graph.DataScreenStyle.TEXT_SECONDARY)
        val names = listOf(
            R.string.source_compare_col_source, R.string.source_compare_col_high, R.string.source_compare_col_low,
            R.string.source_compare_col_now, R.string.source_compare_col_rain, R.string.source_compare_col_amount,
            R.string.source_compare_col_peak, R.string.source_compare_col_night, R.string.source_compare_col_amount,
            R.string.source_compare_col_cloud, R.string.source_compare_col_fog, R.string.source_compare_col_dew_spread,
            R.string.source_compare_col_age,
        ).map { getString(it) }
        val header = names.mapIndexed { i, name -> DaySourceComparison.headerLabel(name, DaySourceComparison.SortColumn.entries[i], sort) }
        // Rotation recreates the activity, so landscape lays out again at its wider width (the Now
        // column may then fit).
        val tableWidthPx = sourceCompareTableWidthPx()
        val layout = DaySourceComparison.layout(
            tableWidthPx.toFloat(), DaySourceComparison.MIN_COLUMN_GAP_DP * resources.displayMetrics.density,
            header, cells, comparisonTextMeasurer(DaySourceComparison.TABLE_FONT_SP),
        )
        layout.rainGroupBounds()?.let { (start, width) ->
            findViewById<android.widget.FrameLayout>(R.id.source_comparison_rain_group).addView(rainGroupRow(start, width, secondary))
        }
        table.addView(
            comparisonRow(
                layout.headers(header), layout, secondary, bold = false, staleAge = false,
                onCellClick = { column -> onSourceCompareHeaderTap(DaySourceComparison.SortColumn.entries[column]) },
            ),
        )
        cells.forEachIndexed { i, c ->
            val row = sorted[i]
            table.addView(
                comparisonRow(
                    layout.values(c), layout, primary, bold = row.source == cachedRequestedSource, staleAge = c.ageIsStale,
                    dewSpreadColor = c.dewSpreadColorArgb,
                    // A tapped row becomes the current source, as the pill does
                    // (plans/261212-all-sources-row-tap-switches-source.md).
                    onRowClick = {
                        DaySourceComparison.rowTapTarget(
                            row, cachedRequestedSource?.id, effectiveVisibleSources().map { it.id },
                        )?.let(::switchToSource)
                    },
                ).apply { tag = sourceCompareRowTag(row.source) },
            )
        }
        findViewById<TextView>(R.id.source_comparison_legend).text = sourceComparisonLegend(
            names, layout.showAmount, DaySourceComparison.showStarNote(cells),
            showHeaderRain = layout.showHeaderRain,
            rainLookaheadHours = widgetStateManager.getHeaderRainLookaheadHours(),
            cloudCoverHour = widgetStateManager.getCloudCoverHour(),
            showFog = layout.showFog,
            observedDenseFog = DaySourceComparison.observedDenseFogSummary(sorted),
            targetDate = date,
            showNightAmount = layout.showNightAmount,
            showDewSpread = layout.showDewSpread,
            observedDewSpread = DaySourceComparison.observedDewSpreadSummary(sorted),
            useCelsius = useCelsius,
        )
    }

    /**
     * The table's width: the root's inner width less the card's margins (12 + 12) and padding
     * (12 + 12). The root's padding carries the system insets (`fitsSystemWindows`), so a landscape
     * camera cutout narrows the table instead of pushing Age off the card (Pixel 7 Pro, 2026-11-20).
     * The screen width only stands in before the root is laid out.
     */
    private fun sourceCompareTableWidthPx(): Int {
        val root = findViewById<View>(R.id.history_root)
        val inner = if (root.width > 0) root.width - root.paddingLeft - root.paddingRight else resources.displayMetrics.widthPixels
        Log.v(TAG, "SOURCE_COMPARE_WIDTH root=${root.width} pad=${root.paddingLeft}+${root.paddingRight} screen=${resources.displayMetrics.widthPixels} table=${inner - dpToPx(48)}")
        return inner - dpToPx(48)
    }

    /** "Rain" centred over the rain columns ([DaySourceComparison.Layout.rainGroupBounds], px), a hairline under it. */
    private fun rainGroupRow(startPx: Float, widthPx: Float, color: Int): View {
        val row = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            tag = "source_compare_rain_group"
        }
        row.addView(View(this), android.widget.LinearLayout.LayoutParams(startPx.toInt(), 1))
        val group = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL }
        group.addView(
            TextView(this).apply {
                text = getString(R.string.source_compare_group_rain)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, DaySourceComparison.TABLE_FONT_SP)
                setTextColor(color)
                gravity = android.view.Gravity.CENTER_HORIZONTAL
                maxLines = 1
            },
            android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        group.addView(
            View(this).apply { setBackgroundColor(color); alpha = 0.5f },
            android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, dpToPx(1)).apply { topMargin = dpToPx(1) },
        )
        row.addView(group, android.widget.LinearLayout.LayoutParams(widthPx.toInt(), android.view.ViewGroup.LayoutParams.WRAP_CONTENT))
        return row
    }

    /** One line per column, "Day highest hourly chance, 8am–8pm": shared column choice, bold names, localized notes. */
    internal fun sourceComparisonLegend(
        names: List<String>,
        showAmount: Boolean,
        showStar: Boolean,
        showHeaderRain: Boolean = false,
        rainLookaheadHours: Int = com.weatherwidget.shared.settings.DisplaySettings.HEADER_RAIN_LOOKAHEAD.default,
        cloudCoverHour: Int = com.weatherwidget.shared.settings.DisplaySettings.DEFAULT_CLOUD_COVER_HOUR,
        use24HourClock: Boolean = android.text.format.DateFormat.is24HourFormat(this),
        showFog: Boolean = false,
        observedDenseFog: DaySourceComparison.ObservedFogSummary? = null,
        targetDate: LocalDate? = null,
        showNightAmount: Boolean = false,
        showDewSpread: Boolean = false,
        observedDewSpread: DaySourceComparison.ObservedDewSpread? = null,
        useCelsius: Boolean = false,
    ): CharSequence {
        val notes = mapOf(
            DaySourceComparison.SortColumn.DAY_RAIN to R.string.source_compare_legend_rain,
            DaySourceComparison.SortColumn.PEAK to R.string.source_compare_legend_peak,
            DaySourceComparison.SortColumn.NIGHT_RAIN to R.string.source_compare_legend_night,
            DaySourceComparison.SortColumn.NIGHT_AMOUNT to R.string.source_compare_legend_night_amount,
            DaySourceComparison.SortColumn.AMOUNT to R.string.source_compare_legend_amount,
            DaySourceComparison.SortColumn.CLOUD to R.string.source_compare_legend_cloud,
            DaySourceComparison.SortColumn.FOG to R.string.source_compare_legend_fog,
            DaySourceComparison.SortColumn.DEW_SPREAD to R.string.source_compare_legend_dew_spread,
            DaySourceComparison.SortColumn.AGE to R.string.source_compare_legend_age,
        )
        val clampedCloudHour = com.weatherwidget.shared.settings.DisplaySettings.clampCloudCoverHour(cloudCoverHour)
        val text = android.text.SpannableStringBuilder()
        var hasLines = false
        if (observedDenseFog != null) {
            val obsLine = if (observedDenseFog.clearedTimeText != null) {
                getString(R.string.source_compare_observed_fog_cleared, observedDenseFog.visibilityText, observedDenseFog.clearedTimeText)
            } else {
                getString(R.string.source_compare_observed_fog_active, observedDenseFog.visibilityText)
            }
            text.append(obsLine, android.text.style.StyleSpan(android.graphics.Typeface.BOLD), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            hasLines = true
        }
        if (DaySourceComparison.shouldShowObservedDewSpread(observedDewSpread, showDewSpread)) {
            val display = DaySourceComparison.formatObservedDewSpread(observedDewSpread!!, useCelsius)
            if (hasLines) text.append("\n")
            val lineStart = text.length
            val obsLine = getString(R.string.source_compare_observed_dew_spread, display.spreadText, display.detailText)
            text.append(obsLine, android.text.style.StyleSpan(android.graphics.Typeface.BOLD), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            display.accentColorArgb?.let { color ->
                val spreadStart = obsLine.indexOf(display.spreadText)
                if (spreadStart >= 0) {
                    text.setSpan(
                        android.text.style.ForegroundColorSpan(color),
                        lineStart + spreadStart,
                        lineStart + spreadStart + display.spreadText.length,
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                }
            }
            hasLines = true
        }
        DaySourceComparison.legendColumns(showAmount, showHeaderRain, showFog, showNightAmount, showDewSpread).forEach { column ->
            if (hasLines) text.append("\n")
            hasLines = true
            text.append(names[column.ordinal], android.text.style.StyleSpan(android.graphics.Typeface.BOLD), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            val note = when (column) {
                DaySourceComparison.SortColumn.HEADER_RAIN -> getString(R.string.source_compare_legend_now, rainLookaheadHours)
                DaySourceComparison.SortColumn.NIGHT_RAIN -> if (targetDate != null) {
                    getString(
                        R.string.source_compare_legend_night_span,
                        com.weatherwidget.shared.graph.ForecastEvolutionGeometry.nightWindowSpanLabel(targetDate, use24HourClock),
                    )
                } else {
                    getString(notes.getValue(column))
                }
                DaySourceComparison.SortColumn.NIGHT_AMOUNT -> if (targetDate != null) {
                    getString(
                        R.string.source_compare_legend_night_amount_span,
                        com.weatherwidget.shared.graph.ForecastEvolutionGeometry.nightWindowSpanLabel(targetDate, use24HourClock),
                    )
                } else {
                    getString(notes.getValue(column))
                }
                DaySourceComparison.SortColumn.CLOUD -> if (clampedCloudHour == com.weatherwidget.shared.settings.DisplaySettings.DEFAULT_CLOUD_COVER_HOUR) {
                    getString(R.string.source_compare_legend_cloud)
                } else {
                    getString(
                        R.string.source_compare_legend_cloud_at,
                        com.weatherwidget.shared.util.DailyRainLabels.formatPeakHour(clampedCloudHour, use24HourClock),
                    )
                }
                else -> getString(notes.getValue(column))
            }
            text.append(" ").append(note)
        }
        // Only while some Age carries the star (DaySourceComparison.Row.noLongerSent).
        if (showStar) {
            text.append("\n")
            text.append(DaySourceComparison.AGE_STAR, android.text.style.StyleSpan(android.graphics.Typeface.BOLD), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            text.append(" ").append(getString(R.string.source_compare_legend_star))
        }
        // The button above the table: what a tap changes (user wording, 2026-11-20). Always shown.
        text.append("\n")
        text.append(getString(R.string.source_compare_set_api_order), android.text.style.StyleSpan(android.graphics.Typeface.BOLD), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        text.append(" ").append(getString(R.string.source_compare_legend_apply_order))
        return text
    }

    /** A header tap: flip or switch the sort, remember it, and redraw the loaded rows. */
    private fun onSourceCompareHeaderTap(column: DaySourceComparison.SortColumn) {
        val (date, rows) = sourceCompareRows ?: return
        val next = DaySourceComparison.Sort.decode(widgetStateManager.sourceCompareSort()).tapped(column)
        widgetStateManager.setSourceCompareSort(next.encode())
        DaySourceComparison.logSortTap(date, next, DaySourceComparison.sort(rows, next))
        renderSourceComparison(date, rows)
    }

    /** Applies the "All sources" table's current ordering to the enabled API list without fetching. */
    private fun applySourceComparisonOrder() {
        val (date, rows) = sourceCompareRows ?: return
        val sort = DaySourceComparison.Sort.decode(widgetStateManager.sourceCompareSort())
        val sorted = DaySourceComparison.sort(rows, sort)
        val previousIds = widgetStateManager.getEnabledSourcesOrder().map { it.id }
        val updatedIds = DaySourceComparison.reorderedEnabledIds(previousIds, sorted)
        if (updatedIds == previousIds) return
        val summary = "All sources (${sort.encode()}): $previousIds -> $updatedIds"
        Log.d("SOURCE_ORDER", summary)
        widgetStateManager.setVisibleSourcesOrder(updatedIds.map(WeatherSource::fromId))
        val change = com.weatherwidget.shared.util.SourceListEdit.classify(previousIds, updatedIds)
        val editMessage = change?.let { com.weatherwidget.shared.util.SourceListEdit.logMessage("android", it, updatedIds) }
        if (editMessage != null) Log.d(com.weatherwidget.shared.util.SourceListEdit.LOG_TAG, editMessage)
        lifecycleScope.launch(Dispatchers.IO) {
            appLogDao.log("SOURCE_ORDER", summary, "INFO")
            if (editMessage != null) {
                appLogDao.log(com.weatherwidget.shared.util.SourceListEdit.LOG_TAG, editMessage, "INFO")
            }
        }
        // Repaint all widgets from cache: the daily home button is bound to index 0 (primary source).
        sendBroadcast(
            Intent(this, WidgetActionReceiver::class.java).apply {
                action = com.weatherwidget.widget.WidgetActions.ACTION_REFRESH
                putExtra(com.weatherwidget.widget.WidgetActions.EXTRA_UI_ONLY, true)
            },
        )
        val newVisibleIds = effectiveVisibleSources().map { it.id }
        val reindexed = rows.map { row ->
            row.copy(sourceOrder = newVisibleIds.indexOf(row.source.id).takeIf { it >= 0 } ?: row.sourceOrder)
        }
        renderSourceComparison(date, reindexed)
        Toast.makeText(this, R.string.source_compare_order_applied, Toast.LENGTH_SHORT).show()
    }

    /** A cell's width in px at [fontSp], rounded up so a fixed-width TextView never clips it. */
    private fun comparisonTextMeasurer(fontSp: Float = 12f): (String, Boolean) -> Float {
        // Paints from TextViews set up as table cells, so the theme's font is the one measured.
        fun cellPaint(bold: Boolean) = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSp)
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        }.paint
        val regular = cellPaint(bold = false)
        val bold = cellPaint(bold = true)
        return { text, isBold -> kotlin.math.ceil((if (isBold) bold else regular).measureText(text)) }
    }

    /** One table row: [values] are the [layout]'s shown columns; [onCellClick] gets the shared column index. */
    private fun comparisonRow(
        values: List<String>,
        layout: DaySourceComparison.Layout,
        color: Int,
        bold: Boolean,
        staleAge: Boolean,
        dewSpreadColor: Int? = null,
        onCellClick: ((Int) -> Unit)? = null,
        onRowClick: (() -> Unit)? = null,
    ): View {
        val row = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            setPadding(0, dpToPx(2), 0, dpToPx(2))
            if (onRowClick != null) {
                setOnClickListener { onRowClick() }
                val ripple = TypedValue()
                context.theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
                setBackgroundResource(ripple.resourceId)
            }
        }
        val secondary = DataScreenStyler.color(com.weatherwidget.shared.graph.DataScreenStyle.TEXT_SECONDARY)
        values.forEachIndexed { i, v ->
            val column = layout.columns[i]
            val isAge = column == DaySourceComparison.SortColumn.AGE.ordinal
            val isDewSpread = column == DaySourceComparison.SortColumn.DEW_SPREAD.ordinal
            row.addView(
                TextView(this).apply {
                    text = v
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, DaySourceComparison.TABLE_FONT_SP)
                    setTextColor(
                        when {
                            isAge && staleAge -> secondary
                            isDewSpread && dewSpreadColor != null -> dewSpreadColor
                            else -> color
                        },
                    )
                    if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
                    gravity = if (i == 0) android.view.Gravity.START else android.view.Gravity.END
                    maxLines = 1
                    setPadding(0, 0, 0, 0)
                    layoutParams = android.widget.LinearLayout.LayoutParams(
                        layout.widths[i].toInt(), android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                    if (onCellClick != null) {
                        setOnClickListener { onCellClick(column) }
                        val ripple = TypedValue()
                        context.theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
                        setBackgroundResource(ripple.resourceId)
                        setPadding(0, 0, 0, 0)
                    }
                },
            )
        }
        return row
    }

    /** View tag of an "All sources" value row, for tests. */
    internal fun sourceCompareRowTag(source: WeatherSource): String = "source_compare_row_${source.id}"

    /** View tag of an "Upcoming rainfall" row, for tests. */
    internal fun upcomingRainfallRowTag(date: LocalDate): String = "upcoming_rainfall_row_$date"

    /** View tag of an "Upcoming rainfall" period button, for tests. */
    internal fun upcomingRainfallPeriodTag(period: com.weatherwidget.shared.graph.UpcomingRainfall.Period): String =
        "upcoming_rainfall_period_${period.storedValue.lowercase()}"

    private fun loadUpcomingRainfall(lat: Double, lon: Double) {
        val sources = effectiveVisibleSources()
        upcomingRainfallJob?.cancel()
        upcomingRainfallJob = lifecycleScope.launch(Dispatchers.IO) {
            try {
                val summary = com.weatherwidget.shared.graph.UpcomingRainfall.loadAll(
                    host = RoomUpcomingRainfallHost(forecastDao, hourlyForecastHistoryDao, sources),
                    lat = lat,
                    lon = lon,
                )
                withContext(Dispatchers.Main) {
                    upcomingRainfallSummary = summary
                    renderUpcomingRainfall()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Error loading upcoming rainfall summary", e)
            }
        }
    }

    private fun renderUpcomingRainfall() {
        val card = findViewById<View>(R.id.upcoming_rainfall_card)
        val table = findViewById<android.widget.LinearLayout>(R.id.upcoming_rainfall_table)
        val emptyView = findViewById<TextView>(R.id.upcoming_rainfall_empty)
        val legendView = findViewById<TextView>(R.id.upcoming_rainfall_legend)
        table.removeAllViews()
        positionRainCards()
        if (upcomingRainfallSummary.isEmpty) {
            card.visibility = View.GONE
            return
        }
        card.visibility = View.VISIBLE
        val period = com.weatherwidget.shared.graph.UpcomingRainfall.Period.decode(widgetStateManager.upcomingRainfallPeriod())
        renderUpcomingRainfallSelector(period)

        val rows = upcomingRainfallSummary.forPeriod(period)
        if (rows.isEmpty()) {
            table.visibility = View.GONE
            legendView.visibility = View.GONE
            emptyView.visibility = View.VISIBLE
            emptyView.text = getString(
                when (period) {
                    com.weatherwidget.shared.graph.UpcomingRainfall.Period.ALL -> R.string.upcoming_rainfall_empty_all
                    com.weatherwidget.shared.graph.UpcomingRainfall.Period.DAY -> R.string.upcoming_rainfall_empty_day
                    com.weatherwidget.shared.graph.UpcomingRainfall.Period.NIGHT -> R.string.upcoming_rainfall_empty_night
                },
            )
            return
        }
        emptyView.visibility = View.GONE
        table.visibility = View.VISIBLE
        legendView.visibility = View.VISIBLE
        legendView.text = getString(
            when (period) {
                com.weatherwidget.shared.graph.UpcomingRainfall.Period.ALL -> R.string.upcoming_rainfall_legend
                com.weatherwidget.shared.graph.UpcomingRainfall.Period.DAY -> R.string.upcoming_rainfall_legend_day
                com.weatherwidget.shared.graph.UpcomingRainfall.Period.NIGHT -> R.string.upcoming_rainfall_legend_night
            },
        )
        val today = LocalDate.now()
        val todayLabel = getString(R.string.today)
        val locale = java.util.Locale.getDefault()
        val cells = rows.map { row ->
            com.weatherwidget.shared.graph.UpcomingRainfallTable.cells(
                row = row,
                today = today,
                selectedDate = targetLocalDate,
                todayLabel = todayLabel,
                locale = locale,
            )
        }
        val primary = DataScreenStyler.color(com.weatherwidget.shared.graph.DataScreenStyle.TEXT_PRIMARY)
        val secondary = DataScreenStyler.color(com.weatherwidget.shared.graph.DataScreenStyle.TEXT_SECONDARY)
        val dayHeader = getString(R.string.upcoming_rainfall_col_day)
        val medianHeader = getString(R.string.upcoming_rainfall_col_median)
        val rangeHeader = getString(R.string.upcoming_rainfall_col_range)
        val sourcesHeader = getString(R.string.upcoming_rainfall_col_sources)
        val density = resources.displayMetrics.density
        val tableWidthPx = sourceCompareTableWidthPx().toFloat()
        val layout = com.weatherwidget.shared.graph.UpcomingRainfallTable.layout(
            tableWidth = tableWidthPx,
            dayHeader = dayHeader,
            medianHeader = medianHeader,
            rangeHeader = rangeHeader,
            sourcesHeader = sourcesHeader,
            cells = cells,
            minGap = com.weatherwidget.shared.graph.UpcomingRainfallTable.MIN_GAP_DP * density,
            minBarWidth = com.weatherwidget.shared.graph.UpcomingRainfallTable.MIN_BAR_WIDTH_DP * density,
            maxBarWidth = com.weatherwidget.shared.graph.UpcomingRainfallTable.MAX_BAR_WIDTH_DP * density,
            measure = comparisonTextMeasurer(com.weatherwidget.shared.graph.UpcomingRainfallTable.TABLE_FONT_SP),
        )
        table.addView(
            upcomingRainfallHeaderRow(dayHeader, medianHeader, rangeHeader, sourcesHeader, layout, secondary),
        )
        cells.forEach { cell ->
            table.addView(
                upcomingRainfallDataRow(cell, layout, primary).apply {
                    tag = upcomingRainfallRowTag(cell.date)
                },
            )
        }
    }

    /**
     * Repositions `upcoming_rainfall_card` and `rain_graph_card` inside `comparison_content_container`
     * according to the shared [com.weatherwidget.shared.graph.UpcomingRainfallPlacement] rule.
     */
    private fun positionRainCards() {
        val container = findViewById<android.widget.LinearLayout>(R.id.comparison_content_container) ?: return
        val upcomingCard = findViewById<View>(R.id.upcoming_rainfall_card) ?: return
        val rainCard = findViewById<View>(R.id.rain_graph_card) ?: return
        val decision = com.weatherwidget.shared.graph.UpcomingRainfallPlacement.decide(
            upcomingRainfallSummary,
            LocalDate.now(),
        )
        container.removeView(upcomingCard)
        container.removeView(rainCard)

        val anchorAfterId = when (decision.slot) {
            com.weatherwidget.shared.graph.UpcomingRainfallPlacement.Slot.BELOW_ALL_SOURCES -> R.id.source_comparison_card
            com.weatherwidget.shared.graph.UpcomingRainfallPlacement.Slot.BELOW_TEMP_EVOLUTION -> R.id.low_graph_card
            com.weatherwidget.shared.graph.UpcomingRainfallPlacement.Slot.ABOVE_ACCURACY -> R.id.actuals_legend_card
            com.weatherwidget.shared.graph.UpcomingRainfallPlacement.Slot.AT_BOTTOM -> R.id.accuracy_card
        }
        val anchorIndex = container.indexOfChild(findViewById(anchorAfterId))
        val insertAt = if (anchorIndex >= 0) anchorIndex + 1 else container.childCount
        if (decision.rainEvolutionBelowUpcoming) {
            container.addView(upcomingCard, insertAt)
            container.addView(rainCard, insertAt + 1)
        } else {
            container.addView(rainCard, insertAt)
            container.addView(upcomingCard, insertAt + 1)
        }
    }

    private fun renderUpcomingRainfallSelector(selected: com.weatherwidget.shared.graph.UpcomingRainfall.Period) {
        val container = findViewById<android.widget.LinearLayout>(R.id.upcoming_rainfall_period_selector)
        container.removeAllViews()
        val density = resources.displayMetrics.density
        val radiusPx = com.weatherwidget.shared.graph.UpcomingRainfallTable.SELECTOR_RADIUS_DP * density
        container.background = android.graphics.drawable.GradientDrawable().apply {
            setColor(DataScreenStyler.color(com.weatherwidget.shared.graph.DataScreenStyle.CARD_FILL))
            setStroke(dpToPx(1), DataScreenStyler.color(com.weatherwidget.shared.graph.DataScreenStyle.CARD_BORDER))
            cornerRadius = radiusPx
        }
        val pad = dpToPx(2)
        container.setPadding(pad, pad, pad, pad)

        val accentColor = DataScreenStyler.color(com.weatherwidget.shared.graph.DataScreenStyle.ACCENT)
        val secondaryColor = DataScreenStyler.color(com.weatherwidget.shared.graph.DataScreenStyle.TEXT_SECONDARY)
        val selectedFill = DataScreenStyler.color(com.weatherwidget.shared.graph.DataScreenStyle.SOURCE_BUTTON_FILL)
        val pillRadiusPx = (com.weatherwidget.shared.graph.UpcomingRainfallTable.SELECTOR_RADIUS_DP - 2f) * density

        com.weatherwidget.shared.graph.UpcomingRainfallTable.SELECTOR_OPTIONS.forEach { option ->
            val isSelected = option == selected
            val labelRes = when (option) {
                com.weatherwidget.shared.graph.UpcomingRainfall.Period.DAY -> R.string.upcoming_rainfall_period_day
                com.weatherwidget.shared.graph.UpcomingRainfall.Period.NIGHT -> R.string.upcoming_rainfall_period_night
                com.weatherwidget.shared.graph.UpcomingRainfall.Period.ALL -> R.string.upcoming_rainfall_period_all
            }
            val btn = TextView(this).apply {
                tag = upcomingRainfallPeriodTag(option)
                text = getString(labelRes)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, com.weatherwidget.shared.graph.UpcomingRainfallTable.SELECTOR_FONT_SP)
                setTextColor(if (isSelected) accentColor else secondaryColor)
                setTypeface(typeface, if (isSelected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                maxLines = 1
                setPadding(dpToPx(9), dpToPx(4), dpToPx(9), dpToPx(4))
                if (isSelected) {
                    background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(selectedFill)
                        cornerRadius = pillRadiusPx
                    }
                }
                setOnClickListener {
                    if (!isSelected) {
                        widgetStateManager.setUpcomingRainfallPeriod(option.encode())
                        com.weatherwidget.shared.graph.UpcomingRainfall.logPeriodChange(option)
                        renderUpcomingRainfall()
                    }
                }
            }
            container.addView(btn)
        }
    }

    private fun upcomingRainfallHeaderRow(
        dayHeader: String,
        medianHeader: String,
        rangeHeader: String,
        sourcesHeader: String,
        layout: com.weatherwidget.shared.graph.UpcomingRainfallTable.Layout,
        color: Int,
    ): View {
        val row = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dpToPx(2), 0, dpToPx(3))
        }
        val gapPx = layout.gap.toInt()
        row.addView(upcomingCell(dayHeader, layout.dayWidth.toInt(), color, bold = false, startAligned = true))
        row.addView(upcomingCell(medianHeader, (layout.medianWidth + layout.gap).toInt(), color, bold = false, startAligned = false))
        row.addView(upcomingCell(rangeHeader, (layout.rangeWidth + layout.gap).toInt(), color, bold = false, startAligned = false))
        if (layout.showBar) {
            row.addView(
                View(this),
                android.widget.LinearLayout.LayoutParams(layout.barWidth.toInt(), 1).apply { marginStart = gapPx },
            )
        }
        row.addView(
            upcomingCell(sourcesHeader, 0, color, bold = false, startAligned = false, fillRemaining = true),
        )
        return row
    }

    private fun upcomingRainfallDataRow(
        cell: com.weatherwidget.shared.graph.UpcomingRainfallTable.Cells,
        layout: com.weatherwidget.shared.graph.UpcomingRainfallTable.Layout,
        primaryColor: Int,
    ): View {
        val bold = cell.isWettest || cell.isSelected
        val row = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dpToPx(4), 0, dpToPx(4))
            if (cell.isSelected) {
                setBackgroundColor(com.weatherwidget.shared.graph.UpcomingRainfallTable.SELECTED_ROW_BG_ARGB)
            } else {
                val ripple = TypedValue()
                context.theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
                setBackgroundResource(ripple.resourceId)
            }
            setOnClickListener {
                navigateToDay(cell.date)
                val scrollView = this@ForecastComparisonActivity
                    .findViewById<android.widget.ScrollView>(R.id.history_scroll_view)
                scrollView.post { scrollView.smoothScrollTo(0, 0) }
            }
        }
        val gapPx = layout.gap.toInt()
        row.addView(upcomingCell(cell.day, layout.dayWidth.toInt(), primaryColor, bold = bold, startAligned = true))
        row.addView(upcomingCell(cell.median, (layout.medianWidth + layout.gap).toInt(), primaryColor, bold = bold, startAligned = false))
        row.addView(upcomingCell(cell.range, (layout.rangeWidth + layout.gap).toInt(), primaryColor, bold = cell.isSelected, startAligned = false))
        if (layout.showBar) {
            val barH = (com.weatherwidget.shared.graph.UpcomingRainfallTable.BAR_HEIGHT_DP * resources.displayMetrics.density).toInt()
            row.addView(
                UpcomingRainfallBarView(this, cell),
                android.widget.LinearLayout.LayoutParams(layout.barWidth.toInt(), barH).apply { marginStart = gapPx },
            )
        }
        row.addView(
            upcomingCell(cell.sources, 0, primaryColor, bold = cell.isSelected, startAligned = false, fillRemaining = true),
        )
        return row
    }

    private fun upcomingCell(
        text: String,
        widthPx: Int,
        color: Int,
        bold: Boolean,
        startAligned: Boolean,
        fillRemaining: Boolean = false,
    ): TextView = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, com.weatherwidget.shared.graph.UpcomingRainfallTable.TABLE_FONT_SP)
        setTextColor(color)
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        gravity = if (startAligned) android.view.Gravity.START else android.view.Gravity.END
        isSingleLine = true
        layoutParams = if (fillRemaining) {
            android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        } else {
            android.widget.LinearLayout.LayoutParams(widthPx, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    private class UpcomingRainfallBarView(
        context: android.content.Context,
        private val cell: com.weatherwidget.shared.graph.UpcomingRainfallTable.Cells,
    ) : View(context) {
        private val trackPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = com.weatherwidget.shared.graph.UpcomingRainfallTable.BAR_TRACK_ARGB
        }
        private val rangePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = com.weatherwidget.shared.graph.UpcomingRainfallTable.BAR_RANGE_ARGB
        }
        private val medianPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = if (cell.isWettest) {
                com.weatherwidget.shared.graph.UpcomingRainfallTable.BAR_WETTEST_ARGB
            } else {
                com.weatherwidget.shared.graph.UpcomingRainfallTable.BAR_MEDIAN_ARGB
            }
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val radius = h / 2f
            canvas.drawRoundRect(0f, 0f, w, h, radius, radius, trackPaint)
            val rangeStart = (cell.minBarFraction * w).coerceIn(0f, w)
            val rangeEnd = (cell.maxBarFraction * w).coerceIn(rangeStart, w)
            if (rangeEnd > rangeStart) {
                canvas.drawRoundRect(rangeStart, 0f, rangeEnd, h, radius, radius, rangePaint)
            }
            val medEnd = (cell.barFraction * w).coerceIn(0f, w)
            if (medEnd > 0f) {
                canvas.drawRoundRect(0f, 0f, medEnd.coerceAtLeast(h * 0.4f), h, radius, radius, medianPaint)
            }
        }
    }

    /** The Current Observations look, from the palette desktop shares ([DataScreenStyler]). */
    private fun applyDataScreenStyle() {
        DataScreenStyler.background(findViewById(R.id.history_root))
        listOf(
            R.id.summary_card,
            R.id.no_data_text,
            R.id.high_graph_card,
            R.id.low_graph_card,
            R.id.actuals_legend_card,
            R.id.source_comparison_card,
            R.id.accuracy_card,
            R.id.upcoming_rainfall_card,
            R.id.freshness_card,
        ).forEach { DataScreenStyler.card(findViewById(it)) }
        listOf(
            R.id.api_source_button,
            R.id.graph_mode_button,
            R.id.source_comparison_apply_order_button,
        ).forEach { DataScreenStyler.pillButton(findViewById(it)) }
    }

    /**
     * Refetches the viewed source's forecast only (user, 2026-10-09), through the same single-source
     * path a day tap uses, then reloads the graphs and repaints the widget that opened this screen.
     */
    private fun refreshViewedSource() {
        val source = cachedRequestedSource
        val tapContext = "source=${source?.id} date=$targetLocalDate lat=$targetLat lon=$targetLon"
        if (source == null || refreshInFlight) {
            val outcome = if (source == null) "ignored_no_source" else "ignored_in_flight"
            lifecycleScope.launch {
                appLogDao.log("HISTORY_REFRESH_TAP", "outcome=$outcome $tapContext", "INFO")
                if (refreshInFlight) {
                    com.weatherwidget.widget.RefreshToast.show(this@ForecastComparisonActivity, "history_refresh", com.weatherwidget.shared.util.RefreshNotice.NotQueued(com.weatherwidget.shared.util.RefreshNotice.Reason.IN_PROGRESS))
                }
            }
            return
        }
        // Free, non-blocking radar check (2-min throttle) even when forecasts are rate-limited.
        com.weatherwidget.widget.AndroidUserRadarRefresh.trigger(this, reason = "user_refresh:history")
        val nowMs = System.currentTimeMillis()
        val stampKey = com.weatherwidget.widget.SettingsRefreshPartitionLoader.userRefreshKey(source.id, targetLat to targetLon)
        val lastRefresh = FetchMetadata.getLastUserRefreshTime(this, stampKey)
        val lastFetch = com.weatherwidget.widget.SettingsRefreshPartitionLoader.lastFetchMs(
            this, WidgetStateManager(this), source.id, targetLat to targetLon,
        )
        when (val decision = UserRefreshThrottle.check(lastRefresh, nowMs, lastFetch)) {
            is UserRefreshThrottle.Decision.Throttled -> {
                val notice = com.weatherwidget.shared.util.RefreshNotice.NotQueued(
                    com.weatherwidget.shared.util.RefreshNotice.Reason.RATE_LIMITED,
                    sourceName = source.name,
                    elapsedMinutes = decision.elapsedMinutes,
                    remainingMinutes = decision.remainingMinutes,
                )
                lifecycleScope.launch {
                    appLogDao.log("HISTORY_REFRESH_TAP", "outcome=throttled elapsedMin=${decision.elapsedMinutes} waitMin=${decision.remainingMinutes} $tapContext", "INFO")
                    com.weatherwidget.widget.RefreshToast.show(this@ForecastComparisonActivity, "history_refresh", notice)
                }
                return
            }
            is UserRefreshThrottle.Decision.Allowed -> {
                FetchMetadata.setLastUserRefreshTime(this, nowMs, stampKey)
            }
        }
        lifecycleScope.launch {
            appLogDao.log("HISTORY_REFRESH_TAP", "outcome=fetch_started $tapContext", "INFO")
            fetchViewedSource(source, "history_refresh", userRefresh = true)
        }
    }

    /** The viewed source's fetch, from the Refresh button or the check on open; says how it went and reloads. */
    private suspend fun fetchViewedSource(source: WeatherSource, origin: String, userRefresh: Boolean) {
        val tapContext = "source=${source.id} date=$targetLocalDate lat=$targetLat lon=$targetLon"
        refreshInFlight = true
        val refreshButton = findViewById<View>(R.id.refresh_button)
        // Stays enabled (dimmed) so a second tap reaches the listener and is logged as ignored.
        refreshButton.alpha = 0.5f
        com.weatherwidget.widget.RefreshToast.show(this@ForecastComparisonActivity, origin, com.weatherwidget.shared.util.RefreshNotice.Queued(com.weatherwidget.shared.util.RefreshNotice.Kind.FORECAST, source.shortDisplayName))
        val startMs = android.os.SystemClock.elapsedRealtime()
        val startedAtMs = System.currentTimeMillis()
        val lat = targetLat
        val lon = targetLon
        val repository = weatherRepository
        val appContext = applicationContext
        val widgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        val ok = try {
            // App scope, not lifecycleScope: leaving History mid-fetch must not discard it (the
            // fetch is billed whether or not the result is kept).
            userRefreshRunner.start(
                origin,
                afterDetached = { fetched -> if (fetched) sendUiOnlyWidgetRefresh(appContext, widgetId) },
            ) {
                repository.fetchSourceOnDemand(
                    lat,
                    lon,
                    source,
                    request = null,
                    userRefresh = userRefresh,
                )
            }.await()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "History refresh failed for ${source.id}", e)
            false
        }
        refreshInFlight = false
        refreshButton.alpha = 1.0f
        val outcome = com.weatherwidget.widget.SyncDoneNotice.outcome(widgetStateManager, source, ok, startedAtMs)
        appLogDao.log(
            RefreshOutcome.DONE_TAG,
            RefreshOutcome.doneLine(ok, tapContext, android.os.SystemClock.elapsedRealtime() - startMs, outcome),
            RefreshOutcome.doneLevel(ok),
        )
        com.weatherwidget.widget.RefreshToast.showOutcome(
            this@ForecastComparisonActivity,
            origin,
            outcome,
            refreshOutcomeText(this@ForecastComparisonActivity, outcome, source.shortDisplayName),
        )
        if (!ok) return
        loadData(targetDate, targetLat, targetLon, targetLocalDate, source)
        sendUiOnlyWidgetRefresh(appContext, widgetId)
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        val handled = AndroidKeyShortcuts.dispatch(
            event = event,
            currentFocus = currentFocus,
            resolveAction = { key, hasModifier ->
                com.weatherwidget.shared.util.WidgetKeyShortcuts.resolveSourceWindow(
                    key = key,
                    allowHorizontal = true,
                    hasModifier = hasModifier,
                )
            },
            allowRepeat = { true },
            onAction = { action ->
                when (action) {
                    com.weatherwidget.shared.util.WidgetKeyShortcuts.SourceWindowAction.Close -> {
                        finish()
                        true
                    }
                    is com.weatherwidget.shared.util.WidgetKeyShortcuts.SourceWindowAction.CycleSource -> {
                        cycleApiSource(forward = action.forward)
                        true
                    }
                    is com.weatherwidget.shared.util.WidgetKeyShortcuts.SourceWindowAction.StepHorizontal -> {
                        val deltaDays = if (action.left) -1L else 1L
                        navigateToDay(targetLocalDate.plusDays(deltaDays))
                        true
                    }
                }
            },
        )
        return if (handled) true else super.dispatchKeyEvent(event)
    }

    private fun cycleApiSource(forward: Boolean = true) {
        val visibleSources = effectiveVisibleSources()
        if (visibleSources.isEmpty()) {
            return
        }

        val currentSource = cachedRequestedSource
        val currentIndex = visibleSources.indexOf(currentSource)
        val nextSource =
            if (currentIndex == -1) {
                visibleSources.first()
            } else {
                val nextIndex = com.weatherwidget.shared.util.WidgetKeyShortcuts.nextSourceIndex(
                    currentIndex = currentIndex,
                    size = visibleSources.size,
                    forward = forward,
                ) ?: return
                visibleSources[nextIndex]
            }
        switchToSource(nextSource)
    }

    /** Makes [nextSource] the current source: the pill's cycle and an "All sources" row tap both land here. */
    private fun switchToSource(nextSource: WeatherSource) {
        cachedRequestedSource = nextSource
        updateApiSourceButton()
        renderAccuracySummary()

        // The widget's source follows: the API button's switch (persist, paint, count, stale refresh),
        // through the shared runner like desktop's window. plans/261119-sync-data-screen-sources-with-main.md
        val appWidgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        DataScreenSourceSwitch.launch(
            applicationContext, applicationIoScope, appWidgetId, weatherRepository,
            com.weatherwidget.widget.handlers.WidgetIntentActionHandler.SwitchKind.COMPARISON, nextSource,
        )

        loadData(
            targetDate = targetDate,
            lat = targetLat,
            lon = targetLon,
            date = targetLocalDate,
            requestedSource = nextSource,
        )
    }

    private fun updateApiSourceButton() {
        val source = cachedRequestedSource ?: firstVisibleSource() ?: WeatherSource.NWS
        findViewById<TextView>(R.id.api_source_button).text = source.shortDisplayName
    }

    private fun firstVisibleSource(): WeatherSource? {
        return effectiveVisibleSources().firstOrNull()
    }

    private fun effectiveVisibleSources(): List<WeatherSource> {
        return widgetStateManager.getVisibleSourcesOrder()
    }

    private fun updateFreshnessCard() {
        val forecastFetchView = findViewById<TextView>(R.id.freshness_forecast_fetch)
        val displayedDataView = findViewById<TextView>(R.id.freshness_displayed_data)

        val nowMs = System.currentTimeMillis()
        val source = cachedRequestedSource ?: firstVisibleSource() ?: WeatherSource.NWS
        val sourceSuccessMs = FetchMetadata.getLastForecastSourceSuccessTime(this, source.id, targetLat, targetLon)
        val lastFetchMs = resolveForecastFetchTime(sourceSuccessMs, FetchMetadata.getLastFullFetchTime(this))

        // Last forecast fetch
        forecastFetchView.text = if (lastFetchMs > 0L) {
            getString(R.string.freshness_forecast_fetch_ago, formatFetchAge(nowMs - lastFetchMs))
        } else {
            getString(R.string.freshness_forecast_fetch_never)
        }

        // Displayed data fetch age (from the actual weather entity being shown)
        val displayedFetchedAt = cachedApiActualRow?.updatedAt
        if (displayedFetchedAt != null && displayedFetchedAt > 0L) {
            val sourceName = cachedRequestedSource?.shortDisplayName
                ?: cachedApiActualRow?.source
                ?: getString(R.string.freshness_unknown_source)
            displayedDataView.text = getString(
                R.string.freshness_displayed_data,
                sourceName,
                formatFetchAge(nowMs - displayedFetchedAt),
            )
            displayedDataView.visibility = View.VISIBLE
        } else {
            displayedDataView.visibility = View.GONE
        }
    }

    /** Same compact duration as desktop's Forecast Comparison ("15m", "1h 20m"). */
    private fun formatFetchAge(durationMs: Long): String =
        com.weatherwidget.shared.util.AgeFormatter.formatDuration(durationMs, getString(R.string.freshness_just_now))
}
