package com.weatherwidget.ui

import android.Manifest
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.RectF
import android.os.Bundle
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.doOnLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.weatherwidget.R
import com.weatherwidget.data.local.AppLogDao
import com.weatherwidget.data.local.ForecastEntity
import com.weatherwidget.data.local.HourlyForecastEntity
import com.weatherwidget.data.local.ObservationEntity
import com.weatherwidget.data.local.RetentionPolicy
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.local.log
import com.weatherwidget.data.local.toDailyHistory
import com.weatherwidget.data.local.toEntity
import com.weatherwidget.data.local.toHourlyActual
import com.weatherwidget.data.local.toHourlyForecast
import com.weatherwidget.data.local.toReading
import com.weatherwidget.data.local.toRow
import com.weatherwidget.data.model.DailyHistory
import com.weatherwidget.data.model.ForecastProduct
import com.weatherwidget.data.model.HourlyForecastStitcher
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.remote.HourlyOnDemand
import com.weatherwidget.data.remote.HourlyOnDemandRun
import com.weatherwidget.data.repository.ClimateGapFiller
import com.weatherwidget.data.repository.WeatherRepository
import com.weatherwidget.di.ApplicationIoScope
import com.weatherwidget.shared.actuals.BlendBreakdown
import com.weatherwidget.shared.actuals.DominantBlend
import com.weatherwidget.shared.actuals.TodayColumnOverlayContentResolver
import com.weatherwidget.shared.graph.DailyLayoutConstants
import com.weatherwidget.shared.graph.DominantStationLabel
import com.weatherwidget.shared.graph.FetchDotLabel
import com.weatherwidget.shared.graph.ForecastDeltaLabel
import com.weatherwidget.shared.graph.GraphPopupPositioner
import com.weatherwidget.shared.graph.GraphRect
import com.weatherwidget.shared.graph.HourlyZoomCurve
import com.weatherwidget.shared.graph.LargeTodayOverlayPolicy
import com.weatherwidget.shared.graph.RadarTicks
import com.weatherwidget.shared.graph.RainPeriodSelection
import com.weatherwidget.shared.graph.SimLoopPill
import com.weatherwidget.shared.graph.TemperatureOverlayLogic
import com.weatherwidget.shared.graph.ZoomStage
import com.weatherwidget.shared.months.MonthsDayValue
import com.weatherwidget.shared.months.MonthsGraphInput
import com.weatherwidget.shared.months.MonthsSeriesBuilder
import com.weatherwidget.shared.months.MonthsSourceDepth
import com.weatherwidget.shared.months.MonthsSpan
import com.weatherwidget.shared.months.MonthsViewport
import com.weatherwidget.shared.months.MonthsZoomAction
import com.weatherwidget.shared.months.MonthsZoomController
import com.weatherwidget.shared.months.SourceDepth
import com.weatherwidget.shared.nowcast.NowcastDisplay
import com.weatherwidget.shared.observations.ActualsProviderResolver
import com.weatherwidget.shared.radar.RadarFrameRow
import com.weatherwidget.shared.radar.RadarRain
import com.weatherwidget.shared.ui.InteractiveWeatherController
import com.weatherwidget.shared.ui.InteractiveWeatherState
import com.weatherwidget.shared.ui.PopupNoticeSlot
import com.weatherwidget.shared.util.DayClickResolver
import com.weatherwidget.shared.util.DayTap
import com.weatherwidget.shared.util.FetchScheduleSnapshot
import com.weatherwidget.shared.util.FullscreenHeaderSpacing
import com.weatherwidget.shared.util.GraphSelector
import com.weatherwidget.shared.util.HeaderContent
import com.weatherwidget.shared.util.HeaderTapRouting
import com.weatherwidget.shared.util.NoHourlyChecker
import com.weatherwidget.shared.util.PreferredSourceHome
import com.weatherwidget.shared.util.StoredDataSeen
import com.weatherwidget.shared.util.WeatherTimeUtils
import com.weatherwidget.util.NavigationUtils
import com.weatherwidget.util.StationHistoryUrl
import com.weatherwidget.util.WeatherIconMapper
import com.weatherwidget.widget.ActiveLocationResolver
import com.weatherwidget.widget.ActualsSourceDebug
import com.weatherwidget.widget.AndroidActiveFogLift
import com.weatherwidget.widget.AndroidFetchScheduleReader
import com.weatherwidget.widget.AndroidRainNow
import com.weatherwidget.widget.CloudCoverGraphRenderer
import com.weatherwidget.widget.CurrentTempRun
import com.weatherwidget.widget.DailyForecastGraphRenderer
import com.weatherwidget.widget.DominantStationDebug
import com.weatherwidget.widget.FetchDotDebug
import com.weatherwidget.widget.ForecastDeltaDebug
import com.weatherwidget.widget.GpsResampler
import com.weatherwidget.widget.GraphFailureWatermarkRenderer
import com.weatherwidget.widget.HourlyFogBandRenderer
import com.weatherwidget.widget.HourlyForecastLoader
import com.weatherwidget.widget.PrecipitationGraphRenderer
import com.weatherwidget.widget.RoomHourlyOnDemandHost
import com.weatherwidget.widget.TemperatureGraphRenderer
import com.weatherwidget.widget.ViewMode
import com.weatherwidget.widget.WeatherWidgetProvider
import com.weatherwidget.widget.WidgetDataBundle
import com.weatherwidget.widget.WidgetDataBundleLoader
import com.weatherwidget.widget.WidgetQueryWindows
import com.weatherwidget.widget.WidgetStateManager
import com.weatherwidget.widget.handlers.CloudCoverViewHandler
import com.weatherwidget.widget.handlers.CloudSeriesLoader
import com.weatherwidget.widget.handlers.DailyViewHandler
import com.weatherwidget.widget.handlers.DailyViewLogic
import com.weatherwidget.widget.handlers.DayClickHelper
import com.weatherwidget.widget.handlers.GraphDayRequest
import com.weatherwidget.widget.handlers.PrecipViewHandler
import com.weatherwidget.widget.handlers.TemperatureStateResolver
import com.weatherwidget.widget.handlers.WidgetIntentActionHandler
import com.weatherwidget.widget.handlers.buildHourDataResult
import com.weatherwidget.widget.handlers.computeSmoothedForecasts
import com.weatherwidget.widget.handlers.headerDailyFallback
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.MonthDay
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.inject.Inject
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * Full-screen interactive weather viewer on Android with Desktop interactive parity.
 *
 * Driven by `:shared` [InteractiveWeatherState] / [InteractiveWeatherController] and
 * [HourlyZoomCurve], reusing Android's existing full-resolution graph renderers
 * (`DailyForecastGraphRenderer`, `MonthsGraphRenderer`, `TemperatureGraphRenderer`,
 * `CloudCoverGraphRenderer`, `PrecipitationGraphRenderer`) and `:shared` overlay helpers
 * (`GraphPopupPositioner`, `TemperatureOverlayLogic`, `CloudScrubLogic`, `RadarStripHitTest`).
 */
@AndroidEntryPoint
class FullscreenWidgetActivity : AppCompatActivity(), FullscreenWeatherView.Listener {

    @Inject
    lateinit var weatherRepository: WeatherRepository

    @Inject
    lateinit var appLogDao: AppLogDao

    @Inject
    lateinit var gpsResampler: GpsResampler

    @Inject
    @ApplicationIoScope
    lateinit var applicationIoScope: CoroutineScope

    @Inject
    lateinit var userRefreshRunner: com.weatherwidget.shared.util.UserRefreshRunner

    private lateinit var widgetStateManager: WidgetStateManager
    private lateinit var graphView: FullscreenWeatherView
    private lateinit var graphContainer: ViewGroup
    private lateinit var floatingCard: LinearLayout
    private lateinit var navLeft: ImageButton
    private lateinit var navRight: ImageButton
    private lateinit var bannerView: TextView
    private lateinit var emptyContainer: View
    private lateinit var emptyMessage: TextView
    private lateinit var configureButton: Button
    private lateinit var moreHistoryView: TextView

    // Header views
    private lateinit var fullscreenHeaderView: LinearLayout
    private lateinit var weatherIconView: ImageView
    private lateinit var tempClusterView: View
    private lateinit var currentTempView: TextView
    private lateinit var tempDeltaView: TextView
    private lateinit var tempDeltaLabelView: TextView
    private lateinit var precipProbView: TextView
    private lateinit var fogLiftView: TextView
    private lateinit var headerDateView: TextView
    private lateinit var btnHome: ImageButton
    private lateinit var btnObservations: ImageButton
    private lateinit var btnGraphSelector: TextView
    private lateinit var btnMonths: ImageButton
    private lateinit var btnComparison: ImageButton
    private lateinit var sourcePillView: TextView
    private lateinit var btnSettings: ImageButton
    private lateinit var btnClose: ImageButton

    private var appWidgetId: Int = AppWidgetManager.INVALID_APPWIDGET_ID
    private var presentationSyncDirty: Boolean = false
    internal var state: InteractiveWeatherState = InteractiveWeatherState()
        private set
    internal var displaySource: WeatherSource = WeatherSource.NWS
        private set
    private var isRainingNow: Boolean = false

    private val sourcePrefListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when {
                widgetStateManager.isDisplaySourceKey(key, appWidgetId) ->
                    runOnUiThread { syncDisplaySourceFromPrefs(reloadIfChanged = true) }
                widgetStateManager.isTransientMessageKey(key, appWidgetId) ->
                    runOnUiThread { refreshBanner() }
            }
        }

    private enum class ActiveOverlay {
        NONE,
        NOW_DOT_STATIONS,
        FETCH_DOT_AGE,
        FORECAST_DELTA,
        HEADER_SOURCE_SCHEDULE,
    }

    private var activeOverlay: ActiveOverlay = ActiveOverlay.NONE

    private data class AppliedHeaderSpacing(
        val zonePx: Int,
        val heightPx: Int,
        val hPadPx: Int,
        val vPadPx: Int,
        val pillMarginPx: Int,
    )

    private var lastAppliedHeaderSpacing: AppliedHeaderSpacing? = null

    private class LoadedData(
        val lat: Double,
        val lon: Double,
        val source: WeatherSource,
        val today: LocalDate,
        val bundle: WidgetDataBundle,
        val hourlyRows: List<HourlyForecastEntity>,
        val observations: List<ObservationEntity>,
        val archivedHourlyTemps: Map<Long, Float>,
        val actualsByDate: Map<LocalDate, DailyHistory>,
        val weatherByDate: Map<LocalDate, ForecastEntity>,
        val monthsValues: List<MonthsDayValue>,
        val normals: Map<MonthDay, Pair<Float, Float>>,
        val radarFrames: List<RadarFrameRow>,
        val moreHistory: SourceDepth?,
        val schedule: FetchScheduleSnapshot,
        val loadedHistoryBackHours: Int,
    ) {
        val bounds: ClosedRange<LocalDate>? = MonthsSeriesBuilder.bounds(monthsValues)
        val sharedHourly: List<com.weatherwidget.data.model.HourlyForecast> by lazy {
            hourlyRows.map { it.toHourlyForecast() }
        }
        val observationReadings: List<com.weatherwidget.data.model.ObservationReading> by lazy {
            observations.map { it.toReading() }
        }
        val actualPrecipByHour: Map<LocalDateTime, Float> by lazy {
            PrecipViewHandler.buildActualPrecipByHour(observations = observations, displaySource = source)
        }
        val radarByHour: Map<LocalDateTime, RadarRain.Summary> by lazy {
            RadarRain.hourly(radarFrames, ZoneId.systemDefault())
        }
        @Volatile var headerSnapshotAtMs: Long = Long.MIN_VALUE
        @Volatile var cachedCurrentTemp: CurrentTempRun.Result? = null
        @Volatile var cachedRainNow: com.weatherwidget.shared.observations.RainNow.Now? = null
        @Volatile var cachedHeaderFog: com.weatherwidget.shared.fog.ActiveFogLift.HeaderFogState? = null
    }

    private var loaded: LoadedData? = null
    private val dataSeen = StoredDataSeen()
    private var loadJob: Job? = null
    private var renderJob: Job? = null
    private var renderPending: Boolean = false
    private var isDragging: Boolean = false
    private var renderedViewMode: ViewMode? = null
    private var renderedZoomFactor: Float = Float.NaN
    private var renderedHourlyOffset: Int = 0
    private var minuteTickJob: Job? = null
    private var secondTickJob: Job? = null
    private var panSettleJob: Job? = null
    private var bannerDismissJob: Job? = null
    private var widgetNoticeExpiryJob: Job? = null
    private var localBannerMessage: String? = null

    // Geometry captured from the most recent graph render for exact hit-testing
    private var dailyColumns: List<DailyForecastGraphRenderer.DailyColumnHitBox> = emptyList()
    private var dailyCanNavLeft: Boolean = false
    private var dailyCanNavRight: Boolean = false
    private var dailyCanZoomOut: Boolean = false
    private var dailyCanZoomIn: Boolean = false
    private var dailyTodayInView: Boolean = true
    private var dailyObservationsInView: Boolean = true
    private var dailyHomeDateOffset: Int = 0
    private var dailyClampedOffset: Int = 0
    private var dailyClampedExtraHistory: Int = 0
    private var dailyVisibleCount: Int = 5

    private var nowDotTarget: TemperatureOverlayLogic.DotGeometry? = null
    private var fetchDotAgeTarget: TemperatureOverlayLogic.AgeLabelGeometry? = null
    private var forecastDeltaTarget: TemperatureOverlayLogic.DeltaLabelGeometry? = null
    private var dominantStationTarget: TemperatureOverlayLogic.DominantStationLabelGeometry? = null
    @androidx.annotation.VisibleForTesting
    internal var lastTempActualsSourceDebug: ActualsSourceDebug? = null
    @androidx.annotation.VisibleForTesting
    internal var lastCloudActualsSourcePlacement: DominantStationLabel.Placement? = null
    private var forecastDeltaColorArgb: Int? = null
    private var tempCurrent: CurrentTempRun.Result? = null
    private var tempBreakdowns: List<BlendBreakdown> = emptyList()
    private var tempDominant: DominantBlend? = null

    private var precipRadarPill: RectF? = null
    private var precipSimLoopPill: RectF? = null
    private var precipRadarMarks: List<RadarTicks.Tick> = emptyList()
    private var precipPastShowers: List<com.weatherwidget.shared.radar.ObservedRainTimeline.ShowerSpan> = emptyList()
    private var precipGaugeMarkers: List<com.weatherwidget.shared.radar.ObservedRainTimeline.GaugeMarker> = emptyList()
    private var precipFutureBars: com.weatherwidget.shared.radar.ObservedRainTimeline.FutureBars =
        com.weatherwidget.shared.radar.ObservedRainTimeline.FutureBars(emptyList(), emptyList())
    private var precipXAtTime: ((Long) -> Float)? = null
    private var precipPlotTopPx: Float = 0f
    private var precipPlotBottomPx: Float = 0f

    private var errorPillRect: RectF? = null
    private var errorWatermarkProduct: ForecastProduct? = null

    // Drag & pinch accumulators
    private var dragAccumPx: Float = 0f
    private var dailyPinchAccum: Float = 1f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_fullscreen_widget)
        widgetStateManager = WidgetStateManager(this)

        bindViews()
        restoreOrInitState(savedInstanceState)
        if (savedInstanceState == null) {
            val widgetIdOrNull = appWidgetId.takeIf { it != AppWidgetManager.INVALID_APPWIDGET_ID }
            val openMsg = com.weatherwidget.shared.util.BugReportFormat.fullscreenOpenLog(
                widgetId = widgetIdOrNull,
                view = if (state.monthsView) "MONTHS" else state.viewMode.name,
                source = displaySource.name,
            )
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    appLogDao.log(com.weatherwidget.shared.util.BugReportFormat.TAG_FULLSCREEN_OPEN, openMsg, "INFO")
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Could not persist FULLSCREEN_OPEN breadcrumb", e)
                }
            }
        }
        applyHeaderButtonSpacing()
        setupListeners()
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    handleBack()
                }
            },
        )
        graphView.doOnLayout { loadData() }
        watchStoredData()
    }

    override fun onResume() {
        super.onResume()
        widgetStateManager.registerSourceChangeListener(sourcePrefListener)
        val sourceChanged = syncDisplaySourceFromPrefs(reloadIfChanged = false)
        refreshBanner()
        maybeFollowDeviceLocation()
        startMinuteTicker()
        if (activeOverlay == ActiveOverlay.FETCH_DOT_AGE || activeOverlay == ActiveOverlay.HEADER_SOURCE_SCHEDULE) {
            startSecondTicker()
        }
        val hadLoaded = loaded != null
        if ((hadLoaded || sourceChanged) && graphView.width > 0) {
            if (hadLoaded && dataSeen.changedSinceLoad()) {
                val msg = StoredDataSeen.logMessage("fullscreen", StoredDataSeen.Trigger.RESUME)
                lifecycleScope.launch(Dispatchers.IO) {
                    appLogDao.log(StoredDataSeen.LOG_TAG, msg, "INFO")
                }
            }
            loadData()
        }
    }

    /**
     * Reloads while RESUMED whenever a background fetch (observations, forecasts, radar, daily
     * history) writes to SQLite and bumps `StoredDataVersion`. Fold 4 2026-12-09: `charging_loop`
     * ran on time at 07:26:05, 07:36:07, and 07:46:10 while Fullscreen stayed open, but Fullscreen
     * kept rendering its pre-fetch observations and `(due now)` schedule until killed.
     */
    private fun watchStoredData() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                dataSeen.reloads().collect { trigger ->
                    withContext(Dispatchers.IO) {
                        appLogDao.log(
                            StoredDataSeen.LOG_TAG,
                            StoredDataSeen.logMessage("fullscreen", trigger),
                            "INFO",
                        )
                    }
                    loadData()
                }
            }
        }
    }

    override fun onPause() {
        super.onPause()
        widgetStateManager.unregisterSourceChangeListener(sourcePrefListener)
        minuteTickJob?.cancel()
        secondTickJob?.cancel()
        widgetNoticeExpiryJob?.cancel()
        if (!isChangingConfigurations) {
            syncPresentationToWidget(repaint = true)
        }
    }

    /**
     * Keeps [displaySource] in lockstep with `widget_state_prefs` (e.g. when the user changes
     * the API inside Forecast Comparison, Current Observations, Settings, or a home-screen widget).
     */
    private fun syncDisplaySourceFromPrefs(reloadIfChanged: Boolean): Boolean {
        val persisted = widgetStateManager.getCurrentDisplaySource(appWidgetId)
        if (persisted == displaySource) return false
        Log.d(TAG, "syncDisplaySourceFromPrefs: widget=$appWidgetId ${displaySource.id} -> ${persisted.id}")
        displaySource = persisted
        sourcePillView.text = persisted.shortDisplayName
        if (activeOverlay == ActiveOverlay.HEADER_SOURCE_SCHEDULE) {
            dismissOverlay()
        }
        hideBanner()
        if (reloadIfChanged && graphView.width > 0) {
            loadData()
        }
        return true
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_WIDGET_ID, appWidgetId)
        outState.putString(STATE_VIEW_MODE, state.viewMode.name)
        outState.putBoolean(STATE_MONTHS_VIEW, state.monthsView)
        outState.putInt(STATE_MONTHS_SPAN, state.monthsSpan.months)
        state.monthsEnd?.let { outState.putString(STATE_MONTHS_END, it.toString()) }
        outState.putInt(STATE_DATE_OFFSET, state.dateOffset)
        outState.putInt(STATE_DAILY_EXTRA_HISTORY, state.dailyExtraHistory)
        outState.putInt(STATE_HOURLY_OFFSET, state.hourlyOffset)
        outState.putFloat(STATE_ZOOM_FACTOR, state.zoomFactor)
        outState.putString(STATE_SOURCE_ID, displaySource.id)
        outState.putBoolean(STATE_PRESENTATION_SYNC_DIRTY, presentationSyncDirty)
    }

    private fun bindViews() {
        graphView = findViewById(R.id.fullscreen_graph_view)
        graphContainer = findViewById(R.id.fullscreen_graph_container)
        floatingCard = findViewById(R.id.fullscreen_floating_card)
        navLeft = findViewById(R.id.fullscreen_nav_left)
        navRight = findViewById(R.id.fullscreen_nav_right)
        bannerView = findViewById(R.id.fullscreen_banner)
        emptyContainer = findViewById(R.id.fullscreen_empty_container)
        emptyMessage = findViewById(R.id.fullscreen_empty_message)
        configureButton = findViewById(R.id.fullscreen_configure_button)
        moreHistoryView = findViewById(R.id.fullscreen_more_history)

        fullscreenHeaderView = findViewById(R.id.fullscreen_header)
        weatherIconView = findViewById(R.id.fullscreen_weather_icon)
        tempClusterView = findViewById(R.id.fullscreen_temp_cluster)
        currentTempView = findViewById(R.id.fullscreen_current_temp)
        tempDeltaView = findViewById(R.id.fullscreen_temp_delta)
        tempDeltaLabelView = findViewById(R.id.fullscreen_temp_delta_label)
        precipProbView = findViewById(R.id.fullscreen_precip_prob)
        fogLiftView = findViewById(R.id.fullscreen_fog_lift)
        headerDateView = findViewById(R.id.fullscreen_header_date)
        btnHome = findViewById(R.id.fullscreen_btn_home)
        btnObservations = findViewById(R.id.fullscreen_btn_observations)
        btnGraphSelector = findViewById(R.id.fullscreen_btn_graph_selector)
        btnMonths = findViewById(R.id.fullscreen_btn_months)
        btnComparison = findViewById(R.id.fullscreen_btn_comparison)
        sourcePillView = findViewById(R.id.fullscreen_source_pill)
        btnSettings = findViewById(R.id.fullscreen_btn_settings)
        btnClose = findViewById(R.id.fullscreen_btn_close)

        DataScreenStyler.pillButton(sourcePillView)
        fullscreenHeaderView.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            val width = right - left
            if (width > 0 && width != (oldRight - oldLeft)) {
                fullscreenHeaderView.post { applyHeaderButtonSpacing() }
            }
        }
        graphView.listener = this
    }

    private fun restoreOrInitState(saved: Bundle?) {
        if (saved != null) {
            appWidgetId = saved.getInt(STATE_WIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
            val mode = saved.getString(STATE_VIEW_MODE)?.let { runCatching { ViewMode.valueOf(it) }.getOrNull() }
                ?: ViewMode.DAILY
            val monthsEnd = saved.getString(STATE_MONTHS_END)?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            state = InteractiveWeatherState(
                viewMode = mode,
                monthsView = saved.getBoolean(STATE_MONTHS_VIEW, false),
                monthsSpan = MonthsSpan.fromMonths(saved.getInt(STATE_MONTHS_SPAN, MonthsSpan.DEFAULT.months)),
                monthsEnd = monthsEnd,
                dateOffset = saved.getInt(STATE_DATE_OFFSET, 0),
                dailyExtraHistory = saved.getInt(STATE_DAILY_EXTRA_HISTORY, 0),
                hourlyOffset = saved.getInt(STATE_HOURLY_OFFSET, 0),
                zoomFactor = saved.getFloat(STATE_ZOOM_FACTOR, HourlyZoomCurve.DEFAULT_ZOOM_FACTOR),
            )
            displaySource = WeatherSource.fromId(saved.getString(STATE_SOURCE_ID) ?: WeatherSource.NWS.id)
            presentationSyncDirty = saved.getBoolean(STATE_PRESENTATION_SYNC_DIRTY, false)
            return
        }

        val requestedWidgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        appWidgetId = if (requestedWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
            requestedWidgetId
        } else {
            resolveDefaultWidgetId()
        }

        val requestedSource = intent.getStringExtra(EXTRA_SOURCE)?.let { WeatherSource.fromId(it) }
        displaySource = requestedSource ?: widgetStateManager.getCurrentDisplaySource(appWidgetId)

        val requestedMode = intent.getStringExtra(EXTRA_VIEW_MODE)?.let { runCatching { ViewMode.valueOf(it) }.getOrNull() }
            ?: if (requestedWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
                widgetStateManager.getViewMode(requestedWidgetId)
            } else {
                ViewMode.DAILY
            }

        val requestedZoomStage = intent.getStringExtra(EXTRA_ZOOM_STAGE)?.let { runCatching { ZoomStage.valueOf(it) }.getOrNull() }
            ?: if (requestedWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
                widgetStateManager.getZoomStage(requestedWidgetId)
            } else {
                ZoomStage.WIDE
            }

        val initDateOffset = if (intent.hasExtra(EXTRA_DATE_OFFSET)) {
            intent.getIntExtra(EXTRA_DATE_OFFSET, 0)
        } else if (requestedWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
            widgetStateManager.getDateOffset(requestedWidgetId)
        } else {
            0
        }

        val initHourlyOffset = if (intent.hasExtra(EXTRA_HOURLY_OFFSET)) {
            intent.getIntExtra(EXTRA_HOURLY_OFFSET, 0)
        } else if (requestedWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
            widgetStateManager.getHourlyOffset(requestedWidgetId)
        } else {
            0
        }

        state = InteractiveWeatherState(
            viewMode = requestedMode,
            monthsView = intent.getBooleanExtra(EXTRA_MONTHS_VIEW, false),
            dateOffset = initDateOffset,
            hourlyOffset = initHourlyOffset,
            zoomFactor = HourlyZoomCurve.zoomFactorForStage(requestedZoomStage),
        )
    }

    private fun resolveDefaultWidgetId(): Int =
        runCatching {
            AppWidgetManager.getInstance(this)
                .getAppWidgetIds(ComponentName(this, WeatherWidgetProvider::class.java))
                .firstOrNull()
                ?: AppWidgetManager.INVALID_APPWIDGET_ID
        }.getOrDefault(AppWidgetManager.INVALID_APPWIDGET_ID)

    private fun setupListeners() {
        weatherIconView.setOnClickListener {
            dismissOverlay()
            applyState(InteractiveWeatherController.applyHeaderLeftTap(state, HeaderTapRouting.Zone.ICON, isRainingNow))
        }
        tempClusterView.setOnClickListener {
            dismissOverlay()
            applyState(InteractiveWeatherController.applyHeaderLeftTap(state, HeaderTapRouting.Zone.TEMP_AND_DELTA, isRainingNow))
        }
        precipProbView.setOnClickListener {
            dismissOverlay()
            applyState(InteractiveWeatherController.applyHeaderLeftTap(state, HeaderTapRouting.Zone.PRECIP, isRainingNow))
        }
        btnHome.setOnClickListener {
            performHomeAction()
        }
        btnObservations.setOnClickListener {
            dismissOverlay()
            startActivity(
                Intent(this, CurrentObservationsActivity::class.java).apply {
                    putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                },
            )
        }
        btnGraphSelector.setOnClickListener {
            dismissOverlay()
            applyState(InteractiveWeatherController.cycleGraphSelector(state))
        }
        btnMonths.setOnClickListener {
            dismissOverlay()
            applyState(
                state.copy(
                    viewMode = ViewMode.DAILY,
                    monthsView = true,
                    monthsSpan = MonthsSpan.DEFAULT,
                    monthsEnd = null,
                ),
            )
        }
        btnComparison.setOnClickListener {
            dismissOverlay()
            val data = loaded ?: return@setOnClickListener
            val targetDate = if (state.isHourly) {
                LocalDateTime.now().plusHours(state.hourlyOffset.toLong()).toLocalDate()
            } else if (dailyTodayInView) {
                data.today
            } else {
                NavigationUtils.getDisplayCenterDate(
                    data.today,
                    dailyClampedOffset,
                    NavigationUtils.shouldSkipYesterday(dailyColumnsCount()),
                )
            }
            startActivity(
                Intent(this, ForecastComparisonActivity::class.java).apply {
                    putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                    putExtra(ForecastComparisonActivity.EXTRA_TARGET_DATE, targetDate.toString())
                    putExtra(ForecastComparisonActivity.EXTRA_LAT, data.lat)
                    putExtra(ForecastComparisonActivity.EXTRA_LON, data.lon)
                    putExtra(ForecastComparisonActivity.EXTRA_SOURCE, displaySource.id)
                },
            )
        }
        sourcePillView.setOnClickListener {
            dismissOverlay()
            cycleSource()
        }
        sourcePillView.setOnLongClickListener {
            toggleHeaderSourceScheduleOverlay()
            true
        }
        btnSettings.setOnClickListener {
            dismissOverlay()
            startActivity(
                SettingsActivity.createIntent(
                    this,
                    com.weatherwidget.shared.util.BugReportFormat.ORIGIN_FULLSCREEN,
                    appWidgetId,
                ),
            )
        }
        btnClose.setOnClickListener { finish() }
        configureButton.setOnClickListener {
            startActivity(
                SettingsActivity.createIntent(
                    this,
                    com.weatherwidget.shared.util.BugReportFormat.ORIGIN_FULLSCREEN,
                    appWidgetId,
                ),
            )
        }
        navLeft.setOnClickListener {
            dismissOverlay()
            stepNav(left = true)
        }
        navRight.setOnClickListener {
            dismissOverlay()
            stepNav(left = false)
        }
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        val handled = AndroidKeyShortcuts.dispatch(
            event = event,
            currentFocus = currentFocus,
            resolveAction = { key, hasModifier ->
                com.weatherwidget.shared.util.WidgetKeyShortcuts.resolveMain(key, state.viewMode, hasModifier)
            },
            allowRepeat = { it is com.weatherwidget.shared.util.WidgetKeyShortcuts.MainAction.Pan ||
                it is com.weatherwidget.shared.util.WidgetKeyShortcuts.MainAction.CycleSource },
            onAction = { action -> handleKeyAction(action) },
        )
        return if (handled) true else super.dispatchKeyEvent(event)
    }

    internal fun handleKeyAction(action: com.weatherwidget.shared.util.WidgetKeyShortcuts.MainAction): Boolean =
        when (action) {
            com.weatherwidget.shared.util.WidgetKeyShortcuts.MainAction.Close -> {
                if (activeOverlay != ActiveOverlay.NONE) dismissOverlay() else finish()
                true
            }
            is com.weatherwidget.shared.util.WidgetKeyShortcuts.MainAction.Pan -> {
                dismissOverlay()
                stepNav(left = action.left)
                true
            }
            is com.weatherwidget.shared.util.WidgetKeyShortcuts.MainAction.CycleSource -> {
                dismissOverlay()
                cycleSource(forward = action.forward)
                true
            }
            is com.weatherwidget.shared.util.WidgetKeyShortcuts.MainAction.SetView -> {
                dismissOverlay()
                com.weatherwidget.shared.util.WidgetKeyShortcuts.logViewSwitch(TAG, action.keyName, state.viewMode, action.mode)
                if (action.mode != state.viewMode || state.monthsView) {
                    applyState(state.copy(viewMode = action.mode, monthsView = false))
                }
                true
            }
            com.weatherwidget.shared.util.WidgetKeyShortcuts.MainAction.Home -> {
                com.weatherwidget.shared.util.WidgetKeyShortcuts.logHomeKey(TAG, state.viewMode, state.dateOffset, displaySource.id)
                performHomeAction()
                true
            }
        }

    private fun performHomeAction() {
        dismissOverlay()
        val visibleIds = widgetStateManager.getVisibleSourcesOrder().map { it.id }
        val prefAction = PreferredSourceHome.homeAction(displaySource.id, visibleIds, dailyTodayInView)
        val outcome = InteractiveWeatherController.homeAction(
            state = state,
            homeDateOffset = dailyHomeDateOffset,
            preferredSourceAction = prefAction,
            preferredSourceId = PreferredSourceHome.preferredSourceId(visibleIds),
        )
        if (outcome.exitFullscreen) {
            finish()
            return
        }
        outcome.switchToSourceId?.let { switchSource(WeatherSource.fromId(it)) }
        applyState(outcome.state)
    }

    private fun handleBack() {
        if (activeOverlay != ActiveOverlay.NONE) {
            dismissOverlay()
            return
        }
        val next = InteractiveWeatherController.backAction(state)
        if (next != null) {
            applyState(next)
        } else {
            finish()
        }
    }

    private fun stepNav(left: Boolean) {
        val dir = if (left) -1 else 1
        when {
            state.isHourly -> applyState(InteractiveWeatherController.navHourly(state, dir))
            state.isMonths -> {
                val data = loaded ?: return
                val currentEnd = currentMonthsWindow(data).end
                applyState(
                    InteractiveWeatherController.panMonths(
                        state = state,
                        currentWindowEnd = currentEnd,
                        days = dir * InteractiveWeatherController.MONTHS_KEY_PAN_DAYS,
                        bounds = data.bounds,
                    ),
                )
            }
            else -> {
                applyState(
                    InteractiveWeatherController.panDaily(
                        state = state,
                        steps = dir,
                        canNavigateLeft = dailyCanNavLeft,
                        canNavigateRight = dailyCanNavRight,
                        clampedDateOffset = dailyClampedOffset,
                    ),
                )
            }
        }
    }

    private fun cycleSource(forward: Boolean = true) {
        val visible = widgetStateManager.getVisibleSourcesOrder()
        val nextIdx = com.weatherwidget.shared.util.WidgetKeyShortcuts.nextSourceIndex(
            currentIndex = visible.indexOf(displaySource),
            size = visible.size,
            forward = forward,
        ) ?: return
        switchSource(visible[nextIdx])
    }

    private fun switchSource(target: WeatherSource) {
        if (target == displaySource) return
        displaySource = target
        dismissOverlay()
        hideBanner()
        syncPresentationToWidget(repaint = false)
        DataScreenSourceSwitch.launch(
            appContext = applicationContext,
            scope = applicationIoScope,
            appWidgetId = appWidgetId,
            repository = weatherRepository,
            kind = WidgetIntentActionHandler.SwitchKind.FULLSCREEN,
            target = target,
        )
        loadData()
    }

    private fun syncPresentationToWidget(repaint: Boolean) {
        if (!presentationSyncDirty || appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return
        presentationSyncDirty = false
        val targetZoom = HourlyZoomCurve.nearestStage(state.zoomFactor)
        val changed = widgetStateManager.syncPresentation(
            widgetId = appWidgetId,
            viewMode = state.viewMode,
            dateOffset = state.dateOffset,
            hourlyOffset = state.hourlyOffset,
            zoom = targetZoom,
        )
        if (!changed) return
        Log.d(
            TAG,
            "syncPresentationToWidget: widget=$appWidgetId mode=${state.viewMode} " +
                "dateOffset=${state.dateOffset} hourlyOffset=${state.hourlyOffset} zoom=$targetZoom repaint=$repaint",
        )
        if (!repaint) return
        val appCtx = applicationContext
        val widgetId = appWidgetId
        val repo = if (::weatherRepository.isInitialized) weatherRepository else null
        if (::applicationIoScope.isInitialized) {
            applicationIoScope.launch {
                try {
                    WidgetIntentActionHandler.syncPresentationFromFullscreen(appCtx, widgetId, repo)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to repaint widget=$widgetId after fullscreen sync", e)
                }
            }
        }
    }

    private fun applyState(next: InteractiveWeatherState) {
        if (next == state) return
        val wasHourly = state.isHourly
        state = next
        presentationSyncDirty = true
        graphView.clearScrub()
        graphView.clearRadarDetail()
        graphView.scrubEnabled = state.viewMode == ViewMode.CLOUD_COVER || state.viewMode == ViewMode.PRECIPITATION
        if (state.isHourly) {
            val needBack = InteractiveWeatherController.earliestVisibleHoursBack(state)
            val data = loaded
            if (data != null && needBack > data.loadedHistoryBackHours) {
                loadData(requestedHistoryBackHours = needBack + 24)
                return
            }
            schedulePanSettleCheck()
        } else if (wasHourly) {
            panSettleJob?.cancel()
            hideBanner()
        }
        renderCurrentView()
    }

    internal fun loadData(requestedHistoryBackHours: Int? = null) {
        dataSeen.markLoaded() // before any read: a write landing mid-load still triggers a follow-up reload
        loadJob?.cancel()
        loadJob = lifecycleScope.launch {
            val db = WeatherDatabase.getDatabase(this@FullscreenWidgetActivity)
            val resolvedLoc = withContext(Dispatchers.IO) {
                ActiveLocationResolver.resolve(this@FullscreenWidgetActivity, widgetStateManager, db.forecastDao())
            }
            if (resolvedLoc == null) {
                loaded = null
                showUnconfigured()
                return@launch
            }
            val backHours = maxOf(
                requestedHistoryBackHours ?: 0,
                InteractiveWeatherController.earliestVisibleHoursBack(state) + 24,
                WidgetQueryWindows.HOURLY_LOOKBACK_HOURS.toInt() + 72,
            ).coerceIn(72, HourlyZoomCurve.MAX_BACK_HOURS + 48)

            val data = withContext(Dispatchers.IO) {
                loadSnapshot(resolvedLoc.first, resolvedLoc.second, displaySource, backHours)
            }
            loaded = data
            hideEmpty()
            renderCurrentView(cancelInFlight = true)
        }
    }

    private suspend fun loadSnapshot(
        lat: Double,
        lon: Double,
        source: WeatherSource,
        historyBackHours: Int,
    ): LoadedData {
        val db = WeatherDatabase.getDatabase(this)
        val today = LocalDate.now()
        val now = LocalDateTime.now()
        val zone = ZoneId.systemDefault()
        val nowMs = System.currentTimeMillis()

        val loader = WidgetDataBundleLoader(weatherRepository, HourlyForecastLoader(this, widgetStateManager), this)
        val dailyBundle = loader.load(
            latitude = lat,
            longitude = lon,
            networkAllowed = false,
            recomputeActuals = false,
            forceRefresh = false,
            targetSourceId = null,
            fetchContext = null,
            caller = "fullscreen_widget",
        )
        val actualsByDate = loader.fetchDailyActuals(
            lat = lat,
            lon = lon,
            hourlyForecasts = dailyBundle.hourlyForecasts,
            activeSourceList = listOf(source.id),
            recompute = false,
            lookbackDays = RetentionPolicy.DAILY_HISTORY_DAYS,
        )[source.id].orEmpty()

        val startMs = now.minusHours(historyBackHours.toLong()).atZone(zone).toInstant().toEpochMilli()
        val endMs = now.plusHours(HourlyZoomCurve.MAX_FORWARD_HOURS.toLong() + 24).atZone(zone).toInstant().toEpochMilli()
        val rawHistoryRows = db.hourlyForecastHistoryDao().getHistoryInRangeForBucketWindowForSources(
            startDateTime = startMs,
            endDateTime = endMs,
            bucketStart = Long.MIN_VALUE,
            bucketEnd = Long.MAX_VALUE,
            lat = lat,
            lon = lon,
            sources = listOf(source.id, "GENERIC_GAP"),
        )
        val hourlyRows = HourlyForecastStitcher
            .stitchBySource(rawHistoryRows.map { it.toHourlyForecast() }, lat, lon, nowMs)
            .map { it.toEntity(lat, lon) }
            .ifEmpty { dailyBundle.hourlyForecasts }
        val observations = db.observationDao().getObservationsInRange(
            startTs = startMs - 12L * 3_600_000L,
            endTs = nowMs + 3_600_000L,
            lat = lat,
            lon = lon,
            apis = null,
        )
        val archivedHourlyTemps = runCatching {
            db.hourlyActualDao()
                .getInRange(startMs, nowMs, lat, lon, source.id)
                .map { it.toHourlyActual() }
                .mapNotNull { row -> row.temperature?.let { row.hourMs to it } }
                .toMap()
        }.getOrDefault(emptyMap())

        val weatherByDate = DailyViewHandler.buildWeatherByDate(dailyBundle.weatherList, source, today)
        val monthsValues = MonthsSeriesBuilder.values(
            pastActuals = actualsByDate,
            forecasts = weatherByDate
                .filterValues { it.source == source.id && !it.isClimateNormal }
                .mapValues { (_, row) -> row.highTemp to row.lowTemp },
            today = today,
        )
        val normals = ClimateGapFiller(db.climateNormalDao()).cachedNormalsByMonthDay(lat, lon)
        val radarFrames = runCatching {
            db.radarFrameDao().getWetInRange(
                lat = lat,
                lon = lon,
                startMs = startMs,
                endMs = nowMs + 3_600_000L,
            ).map { it.toRow() }
        }.getOrDefault(emptyList())

        val moreHistory = MonthsSourceDepth.suggestion(
            currentId = source.id,
            depths = MonthsViewActivity.readHistoryDepths(db.dailyHistoryDao(), lat, lon, today),
            visibleIds = widgetStateManager.getVisibleSourcesOrder().map { it.id },
        )
        val schedule = AndroidFetchScheduleReader.read(
            context = this,
            repository = weatherRepository,
            widgetStateManager = widgetStateManager,
            latitude = lat,
            longitude = lon,
            nowMs = nowMs,
        )

        return LoadedData(
            lat = lat,
            lon = lon,
            source = source,
            today = today,
            bundle = dailyBundle,
            hourlyRows = hourlyRows,
            observations = observations,
            archivedHourlyTemps = archivedHourlyTemps,
            actualsByDate = actualsByDate,
            weatherByDate = weatherByDate,
            monthsValues = monthsValues,
            normals = normals,
            radarFrames = radarFrames,
            moreHistory = moreHistory,
            schedule = schedule,
            loadedHistoryBackHours = historyBackHours,
        )
    }

    private fun dailyColumnsCount(): Int {
        val density = resources.displayMetrics.density
        val widthDp = ((graphView.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels) / density).roundToInt()
        return DailyLayoutConstants.columnsForWidthDp(widthDp, MAX_FULLSCREEN_DAILY_COLUMNS)
    }

    private fun graphHeightDp(): Int {
        val density = resources.displayMetrics.density
        return ((graphView.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels) / density).roundToInt()
    }

    private fun currentMonthsWindow(data: LoadedData) =
        MonthsViewport.window(
            state.monthsSpan,
            MonthsViewport.clampEnd(
                state.monthsEnd ?: MonthsViewport.defaultEnd(data.today, data.bounds),
                state.monthsSpan,
                data.bounds,
            ),
        )

    private fun renderCurrentView(cancelInFlight: Boolean = !isDragging) {
        val data = loaded ?: return
        val w = graphView.width
        val h = graphView.height
        if (w <= 0 || h <= 0) return

        if (!cancelInFlight && renderJob?.isActive == true) {
            renderPending = true
            return
        }
        renderPending = false
        graphView.scrubEnabled = state.viewMode == ViewMode.CLOUD_COVER || state.viewMode == ViewMode.PRECIPITATION
        val renderState = state
        if (cancelInFlight) renderJob?.cancel()
        var completedNormally = false
        renderJob = lifecycleScope.launch {
            try {
                val now = LocalDateTime.now()
                val nowMs = System.currentTimeMillis()
                val zone = ZoneId.systemDefault()

                val refreshHeaderCache = data.cachedCurrentTemp == null ||
                    kotlin.math.abs(nowMs - data.headerSnapshotAtMs) >= 30_000L
                val current = if (!refreshHeaderCache) {
                    data.cachedCurrentTemp!!
                } else {
                    withContext(Dispatchers.Default) {
                        CurrentTempRun.run(
                            hourly = data.sharedHourly,
                            observations = data.observationReadings,
                            displaySource = data.source,
                            latitude = data.lat,
                            longitude = data.lon,
                            nowMs = nowMs,
                            personalStationWeight = widgetStateManager.getPersonalStationWeight(),
                        )
                    }.also { data.cachedCurrentTemp = it }
                }

                bindHeader(data, renderState, now, nowMs, current, refreshHeaderCache)
                moreHistoryView.visibility = View.GONE

                when {
                    renderState.isMonths -> renderMonthsView(data)
                    renderState.viewMode == ViewMode.DAILY -> renderDailyView(data, renderState, w, h, now, current)
                    renderState.viewMode == ViewMode.TEMPERATURE -> renderTemperatureView(data, renderState, w, h, now, nowMs, zone, current)
                    renderState.viewMode == ViewMode.CLOUD_COVER -> renderCloudCoverView(data, renderState, w, h, now)
                    renderState.viewMode == ViewMode.PRECIPITATION -> renderPrecipitationView(data, renderState, w, h, now, nowMs)
                }

                updateNavArrows(data, renderState)
                if (!isDragging) refreshActiveOverlay(nowMs)
                completedNormally = true
            } finally {
                val self = coroutineContext[Job]
                if (renderJob === self) renderJob = null
                if (completedNormally && renderPending && loaded != null) {
                    renderPending = false
                    renderCurrentView(cancelInFlight = false)
                }
            }
        }
    }

    private fun matchesRenderedViewport(s: InteractiveWeatherState): Boolean =
        state.viewMode == s.viewMode &&
            state.monthsView == s.monthsView &&
            state.zoomFactor == s.zoomFactor

    private fun hourlyPxPerHour(): Float {
        val w = graphView.width.toFloat().coerceAtLeast(1f)
        val spanHours = HourlyZoomCurve.totalSpanHoursFor(state.zoomFactor).coerceAtLeast(1)
        return w / spanHours
    }

    private fun computeHourlyPreviewOffsetPx(): Float {
        if (!state.isHourly || renderedViewMode != state.viewMode || renderedZoomFactor != state.zoomFactor) {
            return if (isDragging) dragAccumPx else 0f
        }
        return com.weatherwidget.shared.graph.HourlyDragPreview.previewOffsetPx(
            dragAccumPx = dragAccumPx,
            stateOffset = state.hourlyOffset,
            renderedOffset = renderedHourlyOffset,
            pxPerStep = hourlyPxPerHour(),
        )
    }

    private fun showHourlyBitmap(bitmap: Bitmap, renderedFor: InteractiveWeatherState) {
        renderedViewMode = renderedFor.viewMode
        renderedZoomFactor = renderedFor.zoomFactor
        renderedHourlyOffset = renderedFor.hourlyOffset
        graphView.showBitmap(bitmap, computeHourlyPreviewOffsetPx())
    }

    private suspend fun bindHeader(
        data: LoadedData,
        s: InteractiveWeatherState,
        now: LocalDateTime,
        nowMs: Long,
        current: CurrentTempRun.Result,
        refreshHeaderCache: Boolean = true,
    ) {
        val centerTime = now.plusHours(s.hourlyOffset.toLong())
        val viewKind = when (s.viewMode) {
            ViewMode.DAILY -> HeaderContent.View.DAILY
            ViewMode.TEMPERATURE -> HeaderContent.View.TEMPERATURE
            ViewMode.CLOUD_COVER -> HeaderContent.View.CLOUD_COVER
            ViewMode.PRECIPITATION -> HeaderContent.View.PRECIPITATION
        }
        val widthDp = (resources.displayMetrics.widthPixels / resources.displayMetrics.density).roundToInt()
        val sharedHourly = data.sharedHourly
        val rainNow = if (!refreshHeaderCache && data.headerSnapshotAtMs != Long.MIN_VALUE) {
            data.cachedRainNow
        } else {
            withContext(Dispatchers.IO) {
                AndroidRainNow.level(this@FullscreenWidgetActivity, data.lat, data.lon, data.source, where = "fullscreen")
            }.also { data.cachedRainNow = it }
        }
        val cachedFog = data.cachedHeaderFog
        val headerFog = if (!refreshHeaderCache && cachedFog != null) {
            cachedFog
        } else {
            withContext(Dispatchers.IO) {
                AndroidActiveFogLift.resolveHeaderState(this@FullscreenWidgetActivity, data.lat, data.lon, data.source, sharedHourly)
            }.also {
                data.cachedHeaderFog = it
                data.headerSnapshotAtMs = nowMs
            }
        }
        val todayRow = data.weatherByDate[data.today]
        val content = HeaderContent.build(
            view = viewKind,
            hourly = sharedHourly,
            displaySourceId = data.source.id,
            dailyFallback = todayRow?.headerDailyFallback(),
            fallbackDailyPrecip = todayRow?.precipProbability,
            currentTemp = current.displayTemp,
            isStaleEstimate = current.observedTemp == null && current.displayTemp != null,
            numColumns = dailyColumnsCount(),
            deltaFromYesterday = current.deltaFromYesterday,
            now = now,
            centerTime = centerTime,
            lat = data.lat,
            lon = data.lon,
            useCelsius = widgetStateManager.useCelsius(),
            widthDp = widthDp,
            rainNow = rainNow,
            rainLookaheadHours = widgetStateManager.getHeaderRainLookaheadHours(),
            precipHourly = sharedHourly,
            activeFogLift = headerFog.lift,
            fogWord = getString(R.string.header_fog_word),
            fogStartWord = getString(R.string.source_compare_col_fog),
            observedDenseFog = headerFog.observedDenseActive,
            observedCloudCover = headerFog.observedCloudCover,
        )
        isRainingNow = content.isRainingNow

        val iconRes = content.iconName?.let(WeatherIconMapper::fromIconName) ?: 0
        if (iconRes != 0) {
            weatherIconView.setImageResource(iconRes)
            weatherIconView.visibility = View.VISIBLE
        } else {
            weatherIconView.visibility = View.GONE
        }

        currentTempView.text = content.tempText ?: "--\u00B0"
        if (!s.isHourly && content.deltaText != null) {
            tempDeltaView.text = content.deltaText
            tempDeltaView.visibility = View.VISIBLE
            tempDeltaLabelView.visibility = if (content.precipProbability == null && content.fogLiftText == null) View.VISIBLE else View.GONE
        } else {
            tempDeltaView.visibility = View.GONE
            tempDeltaLabelView.visibility = View.GONE
        }

        if (content.precipProbability != null) {
            precipProbView.text = "${content.precipProbability}%"
            precipProbView.visibility = View.VISIBLE
        } else {
            precipProbView.visibility = View.GONE
        }

        if (!content.fogLiftText.isNullOrBlank()) {
            fogLiftView.text = content.fogLiftText
            fogLiftView.visibility = View.VISIBLE
        } else {
            fogLiftView.visibility = View.GONE
        }

        sourcePillView.text = data.source.shortDisplayName

        headerDateView.text = when {
            s.isMonths -> {
                val win = currentMonthsWindow(data)
                formatDateRange(win.start, win.end)
            }
            else -> content.dateText
        }

        // Always show Home in Android Fullscreen: steps back to Daily/primary/today, and when
        // already in Daily on the primary API with today in view, exits full-screen mode.
        btnHome.visibility = View.VISIBLE

        val showObs = if (s.isHourly) {
            val z = HourlyZoomCurve.windowFor(s.zoomFactor)
            com.weatherwidget.shared.util.HeaderButtons.hourlyObservationsInView(
                centre = centerTime,
                backHours = z.backHours,
                forwardHours = z.forwardHours,
                today = data.today,
            )
        } else {
            dailyObservationsInView && !s.isMonths
        }
        btnObservations.visibility = if (showObs) View.VISIBLE else View.GONE

        if (s.isHourly) {
            btnGraphSelector.text = GraphSelector.emoji(s.viewMode)
            btnGraphSelector.visibility = View.VISIBLE
            btnMonths.visibility = View.GONE
        } else {
            btnGraphSelector.visibility = View.GONE
            btnMonths.visibility = if (s.isMonths) View.GONE else View.VISIBLE
        }
        applyHeaderButtonSpacing()
    }

    internal fun applyHeaderButtonSpacing(headerWidthPxOverride: Int? = null) {
        val density = resources.displayMetrics.density.coerceAtLeast(0.5f)
        val headerWidthPx = headerWidthPxOverride
            ?: fullscreenHeaderView.width.takeIf { it > 0 }
            ?: resources.displayMetrics.widthPixels
        val headerWidthDp = headerWidthPx / density
        val headerHorizontalPaddingDp =
            (fullscreenHeaderView.paddingStart + fullscreenHeaderView.paddingEnd) / density

        val leftClusterPx = measureLeftClusterWidthPx()
        val dateText = headerDateView.text?.toString().orEmpty()
        val dateWidthPx = if (dateText.isNotBlank()) {
            headerDateView.paint.measureText(dateText) + headerDateView.paddingStart + headerDateView.paddingEnd
        } else {
            0f
        }
        val sourceLabels = (widgetStateManager.getVisibleSourcesOrder().map { it.shortDisplayName } +
            sourcePillView.text?.toString().orEmpty()).filter { it.isNotBlank() }.distinct()
        val pillHorizontalPad = sourcePillView.paddingStart + sourcePillView.paddingEnd
        val minPillPx = sourcePillView.minimumWidth.toFloat()
        val sourcePillWidthPx = sourceLabels.maxOfOrNull { label ->
            maxOf(minPillPx, sourcePillView.paint.measureText(label) + pillHorizontalPad)
        } ?: minPillPx

        val iconButtons = listOf(btnHome, btnObservations, btnMonths, btnComparison, btnSettings, btnClose)
        val visibleIconCount = iconButtons.count { it.visibility == View.VISIBLE } +
            (if (btnGraphSelector.visibility == View.VISIBLE) 1 else 0)

        val spec = FullscreenHeaderSpacing.resolve(
            headerWidthDp = headerWidthDp,
            leftClusterWidthDp = leftClusterPx / density,
            dateWidthDp = dateWidthPx / density,
            sourcePillWidthDp = sourcePillWidthPx / density,
            iconButtonCount = visibleIconCount,
            headerHorizontalPaddingDp = headerHorizontalPaddingDp,
        )

        val applied = AppliedHeaderSpacing(
            zonePx = (spec.buttonZoneWidthDp * density).roundToInt(),
            heightPx = (spec.buttonHeightDp * density).roundToInt(),
            hPadPx = (spec.iconHorizontalPaddingDp * density).roundToInt(),
            vPadPx = (spec.iconVerticalPaddingDp * density).roundToInt(),
            pillMarginPx = (spec.pillHorizontalMarginDp * density).roundToInt(),
        )
        if (applied == lastAppliedHeaderSpacing) return
        lastAppliedHeaderSpacing = applied

        for (btn in iconButtons) {
            val lp = btn.layoutParams
            lp.width = applied.zonePx
            lp.height = applied.heightPx
            btn.layoutParams = lp
            btn.setPadding(applied.hPadPx, applied.vPadPx, applied.hPadPx, applied.vPadPx)
        }
        val selectorLp = btnGraphSelector.layoutParams
        selectorLp.width = applied.zonePx
        selectorLp.height = applied.heightPx
        btnGraphSelector.layoutParams = selectorLp

        val pillLp = sourcePillView.layoutParams as? ViewGroup.MarginLayoutParams
        if (pillLp != null) {
            pillLp.marginStart = applied.pillMarginPx
            pillLp.marginEnd = applied.pillMarginPx
            sourcePillView.layoutParams = pillLp
        }

        Log.d(
            TAG,
            "headerSpacing widthDp=${"%.0f".format(headerWidthDp)} buttons=$visibleIconCount " +
                "zoneDp=${"%.1f".format(spec.buttonZoneWidthDp)} pillMarginDp=${"%.1f".format(spec.pillHorizontalMarginDp)}",
        )
        scheduleHeaderLayoutInspection()
    }

    private var lastHeaderWrapSignature: String? = null

    private fun scheduleHeaderLayoutInspection() {
        fullscreenHeaderView.post {
            if (isDestroyed || isFinishing) return@post
            inspectFullscreenHeaderLayout()
        }
    }

    internal fun inspectFullscreenHeaderLayout(): List<String> {
        val density = resources.displayMetrics.density.coerceAtLeast(0.5f)
        val widthDp = (fullscreenHeaderView.width / density).roundToInt()
        val heightDp = (fullscreenHeaderView.height / density).roundToInt()
        val fontScale = resources.configuration.fontScale
        val issues = mutableListOf<String>()
        val headerViews: List<Pair<TextView, String>> = listOf(
            currentTempView to "current_temp",
            tempDeltaView to "temp_delta",
            tempDeltaLabelView to "temp_delta_label",
            precipProbView to "precip_prob",
            fogLiftView to "fog_lift",
            headerDateView to "header_date",
            sourcePillView to "source_pill",
            btnGraphSelector to "graph_selector",
        )
        for ((tv, name) in headerViews) {
            if (tv.visibility != View.VISIBLE) continue
            val text = tv.text?.toString().orEmpty()
            if (text.isBlank()) continue
            val lines = tv.lineCount
            if (lines > 1) {
                issues.add("wrap($name=${lines}L:\"${text.take(24)}\")")
            } else if (lines == 1 && (tv.layout?.getEllipsisCount(0) ?: 0) > 0) {
                issues.add("ellipsized($name:\"${text.take(24)}\")")
            }
        }
        if (heightDp > 64) {
            issues.add("tallHeader(${heightDp}dp)")
        }
        val viewName = if (state.monthsView) "MONTHS" else state.viewMode.name
        val widgetIdOrNull = appWidgetId.takeIf { it != AppWidgetManager.INVALID_APPWIDGET_ID }
        latestHeaderDiagnostic = "fullscreen widget=${widgetIdOrNull ?: "none"} view=$viewName " +
            "size=${widthDp}x${heightDp}dp fontScale=${"%.2f".format(java.util.Locale.US, fontScale)} " +
            if (issues.isEmpty()) "layout=OK" else "issues=[${issues.joinToString("; ")}]"

        if (issues.isNotEmpty()) {
            val sig = "$widgetIdOrNull/$viewName/$widthDp/${issues.joinToString(";")}"
            if (sig != lastHeaderWrapSignature) {
                lastHeaderWrapSignature = sig
                val msg = com.weatherwidget.shared.util.BugReportFormat.headerWrapLog(
                    surface = com.weatherwidget.shared.util.BugReportFormat.ORIGIN_FULLSCREEN,
                    widgetId = widgetIdOrNull,
                    view = viewName,
                    widthDp = widthDp,
                    fontScale = fontScale,
                    issues = issues,
                )
                if (::appLogDao.isInitialized) {
                    lifecycleScope.launch(Dispatchers.IO) {
                        try {
                            appLogDao.log(com.weatherwidget.shared.util.BugReportFormat.TAG_HEADER_WRAP, msg, "WARN")
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.e(TAG, "Could not persist HEADER_WRAP warning: $msg", e)
                        }
                    }
                }
            }
        }
        return issues
    }

    private fun measureLeftClusterWidthPx(): Float {
        var total = 0f
        if (weatherIconView.visibility == View.VISIBLE) {
            val lp = weatherIconView.layoutParams as? ViewGroup.MarginLayoutParams
            val w = weatherIconView.layoutParams?.width?.takeIf { it > 0 } ?: 0
            total += w + (lp?.marginStart ?: 0) + (lp?.marginEnd ?: 0)
        }
        if (tempClusterView.visibility == View.VISIBLE) {
            total += tempClusterView.paddingStart + tempClusterView.paddingEnd
            val tempText = currentTempView.text?.toString().orEmpty()
            if (currentTempView.visibility == View.VISIBLE && tempText.isNotBlank()) {
                total += currentTempView.paint.measureText(tempText)
            }
            val deltaText = tempDeltaView.text?.toString().orEmpty()
            if (tempDeltaView.visibility == View.VISIBLE && deltaText.isNotBlank()) {
                val lp = tempDeltaView.layoutParams as? ViewGroup.MarginLayoutParams
                total += (lp?.marginStart ?: 0) + tempDeltaView.paint.measureText(deltaText)
            }
            val labelText = tempDeltaLabelView.text?.toString().orEmpty()
            if (tempDeltaLabelView.visibility == View.VISIBLE && labelText.isNotBlank()) {
                val lp = tempDeltaLabelView.layoutParams as? ViewGroup.MarginLayoutParams
                total += (lp?.marginStart ?: 0) + tempDeltaLabelView.paint.measureText(labelText)
            }
        }
        val precipText = precipProbView.text?.toString().orEmpty()
        if (precipProbView.visibility == View.VISIBLE && precipText.isNotBlank()) {
            total += precipProbView.paddingStart + precipProbView.paddingEnd + precipProbView.paint.measureText(precipText)
        }
        val fogText = fogLiftView.text?.toString().orEmpty()
        if (fogLiftView.visibility == View.VISIBLE && fogText.isNotBlank()) {
            total += fogLiftView.paddingStart + fogLiftView.paddingEnd + fogLiftView.paint.measureText(fogText)
        }
        return total
    }

    private fun renderMonthsView(data: LoadedData) {
        val win = currentMonthsWindow(data)
        graphView.showMonths(
            MonthsGraphInput(
                window = win,
                span = state.monthsSpan,
                today = data.today,
                values = data.monthsValues,
                normals = data.normals,
                useCelsius = widgetStateManager.useCelsius(),
            ),
            formatDateRange(win.start, win.end),
            getString(R.string.months_view_empty),
        )
        val depth = data.moreHistory
        if (depth != null) {
            val target = WeatherSource.fromId(depth.sourceId)
            val zone = ZoneId.systemDefault()
            val flags = DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH or
                (if (depth.first.year == data.today.year) DateUtils.FORMAT_NO_YEAR else DateUtils.FORMAT_SHOW_YEAR)
            val date = DateUtils.formatDateTime(this, depth.first.atTime(12, 0).atZone(zone).toInstant().toEpochMilli(), flags)
            moreHistoryView.text = getString(R.string.months_view_more_history, target.shortDisplayName, date)
            moreHistoryView.visibility = View.VISIBLE
            moreHistoryView.setOnClickListener { switchSource(target) }
        }
    }

    private suspend fun renderDailyView(
        data: LoadedData,
        s: InteractiveWeatherState,
        w: Int,
        h: Int,
        now: LocalDateTime,
        current: CurrentTempRun.Result,
    ) {
        val cols = dailyColumnsCount()
        val rows = DailyLayoutConstants.rowsForHeightDp(graphHeightDp())
        val skipYesterday = NavigationUtils.shouldSkipYesterday(cols)
        val candidateRawRange = NavigationUtils.getVisibleDateRange(data.today, s.dateOffset, cols, skipYesterday)
        val candidateRange = candidateRawRange.first.minusDays(s.dailyExtraHistory.toLong()) to candidateRawRange.second
        val overlayDecision = LargeTodayOverlayPolicy.resolve(
            profile = LargeTodayOverlayPolicy.Profile.DESKTOP,
            availableColumns = cols,
            rows = rows,
            useGraph = true,
            todayVisible = data.today in candidateRange.first..candidateRange.second,
        )
        val displayCols = overlayDecision.displayColumns
        val availableDates = (data.weatherByDate.keys + data.actualsByDate.keys).toSet()
        val clampedOffset = clampDailyOffset(s.dateOffset, data.today, displayCols, skipYesterday, availableDates)
        val skipHistory = NavigationUtils.shouldSkipHistory(skipYesterday, clampedOffset)
        val centerDate = NavigationUtils.getDisplayCenterDate(data.today, clampedOffset, skipYesterday)
        val baseOffsets = NavigationUtils.getDayOffsets(displayCols, skipHistory)
        val earliestData = availableDates.minOrNull()
        val maxExtra = if (earliestData == null || baseOffsets.isEmpty()) {
            0
        } else {
            val leftBase = centerDate.plusDays(baseOffsets.first())
            java.time.temporal.ChronoUnit.DAYS.between(earliestData, leftBase)
                .toInt()
                .coerceIn(0, InteractiveWeatherController.DAILY_MAX_EXTRA_HISTORY)
        }
        val extraHistory = s.dailyExtraHistory.coerceIn(0, maxExtra)
        dailyClampedOffset = clampedOffset
        dailyClampedExtraHistory = extraHistory
        dailyVisibleCount = displayCols + extraHistory

        val allDates = ((1..extraHistory).map { baseOffsets.first() - it }.reversed() + baseOffsets)
            .map { centerDate.plusDays(it) }
        val earliest = availableDates.minOrNull()
        val latest = availableDates.maxOrNull()
        dailyCanNavLeft = earliest != null && (allDates.firstOrNull()?.isAfter(earliest) == true)
        dailyCanNavRight = latest != null && (allDates.lastOrNull()?.isBefore(latest) == true)
        dailyCanZoomOut = extraHistory < maxExtra
        dailyCanZoomIn = extraHistory > 0
        dailyTodayInView = data.today in allDates
        dailyObservationsInView = data.today in allDates || data.today.minusDays(1) in allDates
        dailyHomeDateOffset = PreferredSourceHome.homeDateOffset(displayCols)

        val watermark = activeErrorWatermark(data.source)
        val result = withContext(Dispatchers.Default) {
            val radarByDate = RadarRain.dayNightByDate(data.radarFrames, allDates, ZoneId.systemDefault())
            val prepared = DailyViewLogic.prepareGraphDayInputs(
                GraphDayRequest(
                    now = now,
                    centerDate = centerDate,
                    today = data.today,
                    weatherByDate = data.weatherByDate,
                    forecastSnapshots = data.bundle.forecastSnapshots,
                    numColumns = displayCols,
                    displaySource = data.source,
                    skipYesterday = skipYesterday,
                    skipHistory = skipHistory,
                    hourlyForecasts = data.hourlyRows,
                    stateManager = widgetStateManager,
                    appWidgetId = appWidgetId,
                    todayPrecipProbability = data.weatherByDate[data.today]?.precipProbability,
                    dailyActuals = data.actualsByDate,
                    climateNormals = data.normals,
                    currentTemps = data.observations,
                    currentTemp = current.displayTemp,
                    observedAt = current.observedAt,
                    allowTodayRainChanceLabel = true,
                    use24HourClock = DateFormat.is24HourFormat(this@FullscreenWidgetActivity),
                    todayLabel = getString(R.string.today),
                    centerLat = data.lat,
                    centerLon = data.lon,
                    radarByDate = radarByDate,
                    extraHistoryDays = extraHistory,
                ),
            )
            val todayOverlay = if (overlayDecision.enabled && current.observedAt != null) {
                val resolved = TodayColumnOverlayContentResolver.resolveAt(
                    observations = data.observations.map { it.toReading() },
                    hourlyForecasts = data.hourlyRows.map { it.toHourlyForecast() },
                    displaySourceId = data.source.id,
                    userLat = data.lat,
                    userLon = data.lon,
                    nowMs = System.currentTimeMillis(),
                    observedAt = current.observedAt!!,
                    currentObservedTemp = current.observedTemp,
                    personalStationWeight = widgetStateManager.getPersonalStationWeight(),
                    useCelsius = widgetStateManager.useCelsius(),
                    forecastDelta = current.appliedDelta,
                    showForecastDelta = widgetStateManager.showTodayOverlayDelta(),
                    showDominantStationTemp = widgetStateManager.showTodayOverlayDominantTemp(),
                    lookaheadHours = com.weatherwidget.widget.CurrentTemperatureResolver.RESOLUTION_LOOKAHEAD_HOURS,
                )
                resolved?.let {
                    DailyForecastGraphRenderer.TodayOverlayRenderData(
                        deltaValueText = it.deltaValueText,
                        deltaCaptionText = it.deltaCaptionText,
                        deltaColorArgb = current.observedTemp?.let(com.weatherwidget.shared.graph.ForecastDeltaLabel::colorArgb)
                            ?: 0xE6FFFFFF.toInt(),
                        dominantTempText = it.dominantTempText,
                    )
                }
            } else {
                null
            }
            var capturedCols: List<DailyForecastGraphRenderer.DailyColumnHitBox> = emptyList()
            val renderResult = DailyForecastGraphRenderer.renderGraph(
                context = this@FullscreenWidgetActivity,
                days = prepared.map { it.renderDay },
                widthPx = w,
                heightPx = h,
                bitmapScale = 1f,
                numColumns = prepared.size,
                headerData = null,
                showErrorWatermark = watermark != null,
                errorSourceLabel = watermark?.sourceLabel,
                errorCode = watermark?.code,
                errorFailureTimeMs = watermark?.failureTimeMs,
                errorBannerSinceMs = watermark?.bannerSinceMs,
                errorRetryAtMs = watermark?.retryAtMs,
                useLargeTodayOverlay = overlayDecision.enabled && todayOverlay != null,
                todayOverlayData = todayOverlay,
                useCelsius = widgetStateManager.useCelsius(),
                onColumnsPlaced = { capturedCols = it },
            )
            renderResult.bitmap to capturedCols
        }
        if (state != s) return
        dailyColumns = result.second
        errorPillRect = computeErrorPillRect(watermark, w, h)
        graphView.showBitmap(result.first)
    }

    private suspend fun renderTemperatureView(
        data: LoadedData,
        s: InteractiveWeatherState,
        w: Int,
        h: Int,
        now: LocalDateTime,
        nowMs: Long,
        zone: ZoneId,
        current: CurrentTempRun.Result,
    ) {
        val zoom = HourlyZoomCurve.windowFor(s.zoomFactor)
        val centerTime = now.plusHours(s.hourlyOffset.toLong())
        val watermark = activeErrorWatermark(data.source)

        data class TempRenderOut(
            val bitmap: Bitmap,
            val fetchDot: FetchDotDebug?,
            val forecastDelta: ForecastDeltaDebug?,
            val dominantStation: DominantStationDebug?,
            val actualsSource: ActualsSourceDebug?,
            val breakdowns: List<BlendBreakdown>,
            val dominant: DominantBlend?,
        )

        val out = withContext(Dispatchers.Default) {
            val smoothed = computeSmoothedForecasts(data.hourlyRows, data.source)
            val built = buildHourDataResult(
                hourlyForecasts = data.hourlyRows,
                centerTime = centerTime,
                numColumns = dailyColumnsCount(),
                displaySource = data.source,
                zoom = zoom,
                actuals = data.observations,
                smoothedForecasts = smoothed,
                personalStationWeight = widgetStateManager.getPersonalStationWeight(),
                archivedTemps = data.archivedHourlyTemps,
                captureBreakdowns = true,
            )
            val domLabel = built.dominantStation?.contribution?.let {
                DominantStationLabel.formatLabelText(
                    contribution = it,
                    useCelsius = widgetStateManager.useCelsius(),
                    zoneId = zone,
                )
            }
            val actualsSourceLabel = TemperatureStateResolver.resolveActualsSourceLabel(
                context = this@FullscreenWidgetActivity,
                displaySource = data.source,
                drawsActuals = built.hours.any { it.isActual },
            )
            val (tempFogSpans, tempDewPointSeries) = if (built.hours.size >= 2) {
                val sharedHourly = data.hourlyRows.map { it.toHourlyForecast() }
                val windowStartMs = built.hours.first().dateTime.atZone(zone).toInstant().toEpochMilli()
                val windowEndMs = built.hours.last().dateTime.atZone(zone).toInstant().toEpochMilli()
                val overlayObs = HourlyFogBandRenderer.loadObservations(
                    context = this@FullscreenWidgetActivity,
                    lat = data.lat,
                    lon = data.lon,
                    displaySource = data.source,
                    windowStartMs = windowStartMs,
                    windowEndMs = windowEndMs,
                    nowMs = nowMs,
                )
                val spans = com.weatherwidget.shared.fog.HourlyFogBand.spans(
                    hourly = sharedHourly,
                    observations = overlayObs,
                    displaySourceId = data.source.id,
                    windowStartMs = windowStartMs,
                    windowEndMs = windowEndMs,
                    nowMs = nowMs,
                    zone = zone,
                )
                val dew = com.weatherwidget.shared.graph.DewPointSeries.build(
                    hourly = sharedHourly,
                    observations = overlayObs,
                    displaySourceId = data.source.id,
                    nowMs = nowMs,
                    windowStartMs = windowStartMs,
                    windowEndMs = windowEndMs,
                )
                spans to dew
            } else {
                emptyList<com.weatherwidget.shared.fog.HourlyFogBand.Span>() to com.weatherwidget.shared.graph.DewPointSeries.Series.EMPTY
            }
            var dotDebug: FetchDotDebug? = null
            var deltaDebug: ForecastDeltaDebug? = null
            var domDebug: DominantStationDebug? = null
            var actualsSourceDebug: ActualsSourceDebug? = null
            val bmp = TemperatureGraphRenderer.renderGraph(
                context = this@FullscreenWidgetActivity,
                hours = built.hours,
                widthPx = w,
                heightPx = h,
                currentTime = now,
                bitmapScale = 1f,
                appliedDelta = current.appliedDelta,
                observedAt = current.observedAt,
                lastObservedTemp = current.observedTemp ?: current.displayTemp,
                numColumns = dailyColumnsCount(),
                onFetchDotResolved = { dotDebug = it },
                onDominantStationPlaced = { domDebug = it },
                onActualsSourcePlaced = { actualsSourceDebug = it },
                onForecastDeltaPlaced = { deltaDebug = it },
                showErrorWatermark = watermark != null,
                errorSourceLabel = watermark?.sourceLabel,
                errorCode = watermark?.code,
                errorFailureTimeMs = watermark?.failureTimeMs,
                errorRetryAtMs = watermark?.retryAtMs,
                errorBannerSinceMs = watermark?.bannerSinceMs,
                useCelsius = widgetStateManager.useCelsius(),
                dominantStationLabel = domLabel,
                actualsSourceLabel = actualsSourceLabel,
                headerBandBottomPx = 0f,
                hasHeaderOverlay = false,
                fogSpans = tempFogSpans,
                dewPointSeries = tempDewPointSeries,
            )
            TempRenderOut(bmp, dotDebug, deltaDebug, domDebug, actualsSourceDebug, built.breakdowns, built.dominantStation)
        }
        if (!matchesRenderedViewport(s)) return
        tempCurrent = current
        tempBreakdowns = out.breakdowns
        tempDominant = out.dominant
        lastTempActualsSourceDebug = out.actualsSource
        val dbg = out.fetchDot
        nowDotTarget = if (dbg != null && dbg.withinWindow && dbg.fetchDotX != null && dbg.fetchY != null) {
            TemperatureOverlayLogic.DotGeometry(dbg.fetchDotX, dbg.fetchY, dbg.dotRadius ?: (6f * resources.displayMetrics.density))
        } else {
            null
        }
        fetchDotAgeTarget = if (dbg != null && dbg.withinWindow && dbg.stalenessBounds != null) {
            val r = dbg.stalenessBounds
            TemperatureOverlayLogic.AgeLabelGeometry(
                bounds = GraphRect(r.left, r.top, r.right, r.bottom),
                observedAtMs = dbg.observedAt,
            )
        } else {
            null
        }
        val deltaDbg = out.forecastDelta
        forecastDeltaTarget = if (deltaDbg != null && deltaDbg.reason == "drawn" && deltaDbg.box != null) {
            val r = deltaDbg.box
            TemperatureOverlayLogic.DeltaLabelGeometry(
                bounds = GraphRect(r.left, r.top, r.right, r.bottom),
            )
        } else {
            null
        }
        val domDbg = out.dominantStation
        val domHistoryUrl = StationHistoryUrl.forContribution(out.dominant?.contribution)
        dominantStationTarget = if (domDbg != null && domDbg.reason == "drawn" && domDbg.box != null && domHistoryUrl != null) {
            val r = domDbg.box
            TemperatureOverlayLogic.DominantStationLabelGeometry(
                bounds = GraphRect(r.left, r.top, r.right, r.bottom),
                historyUrl = domHistoryUrl,
            )
        } else {
            null
        }
        forecastDeltaColorArgb = deltaDbg?.colorArgb
        errorPillRect = computeErrorPillRect(watermark, w, h)
        showHourlyBitmap(out.bitmap, s)
        updateHourlyEmptyNotice(data, s, now)
    }

    private suspend fun renderCloudCoverView(
        data: LoadedData,
        s: InteractiveWeatherState,
        w: Int,
        h: Int,
        now: LocalDateTime,
    ) {
        val zoom = HourlyZoomCurve.windowFor(s.zoomFactor)
        val centerTime = now.plusHours(s.hourlyOffset.toLong())
        val watermark = activeErrorWatermark(data.source)

        val out = withContext(Dispatchers.Default) {
            val windowHourKeys = CloudCoverViewHandler.buildWindowHourKeys(centerTime, zoom)
            val cloudSeries = CloudSeriesLoader.loadCloudSeries(
                context = this@FullscreenWidgetActivity,
                hourlyForecasts = data.hourlyRows,
                windowHourKeys = windowHourKeys,
                effectiveDisplaySource = data.source,
            )
            val hours = CloudCoverViewHandler.buildCloudHourDataList(
                hourlyForecasts = data.hourlyRows,
                centerTime = centerTime,
                numColumns = dailyColumnsCount(),
                displaySource = data.source,
                zoom = zoom,
                priorDayCloudForecast = cloudSeries.priorCloud,
                retroCloudActual = cloudSeries.retroActual.hours,
                priorDayBandForecast = cloudSeries.priorBands,
                retroCloudBands = cloudSeries.retroActual.bands,
                now = now,
            )
            val actualSeries = com.weatherwidget.shared.graph.CloudActualSeries.pointsUntil(
                values = cloudSeries.retroActual.hours,
                startMs = cloudSeries.windowStart,
                endMs = cloudSeries.windowEnd,
                nowMs = now.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(),
            )
            val cloudFogSpans = if (hours.size >= 2) {
                val fogZone = ZoneId.systemDefault()
                HourlyFogBandRenderer.loadSpans(
                    context = this@FullscreenWidgetActivity,
                    lat = data.lat,
                    lon = data.lon,
                    displaySource = data.source,
                    hourly = data.hourlyRows.map { it.toHourlyForecast() },
                    windowStartMs = hours.first().dateTime.atZone(fogZone).toInstant().toEpochMilli(),
                    windowEndMs = hours.last().dateTime.atZone(fogZone).toInstant().toEpochMilli(),
                    nowMs = now.atZone(fogZone).toInstant().toEpochMilli(),
                    zone = fogZone,
                )
            } else {
                emptyList()
            }
            val cloudActualsSourceLabel = CloudCoverViewHandler.resolveActualsSourceLabel(
                context = this@FullscreenWidgetActivity,
                displaySource = data.source,
                drawsActuals = actualSeries.isNotEmpty(),
            )
            var scrubGeom: CloudCoverGraphRenderer.CloudScrubGeometry? = null
            var cloudActualsPlacement: DominantStationLabel.Placement? = null
            val bmp = CloudCoverGraphRenderer.renderGraph(
                context = this@FullscreenWidgetActivity,
                hours = hours,
                widthPx = w,
                heightPx = h,
                currentTime = now,
                bitmapScale = 1f,
                smoothIterations = zoom.smoothIterations,
                actualSeries = actualSeries,
                numColumns = dailyColumnsCount(),
                showErrorWatermark = watermark != null,
                errorSourceLabel = watermark?.sourceLabel,
                errorCode = watermark?.code,
                errorFailureTimeMs = watermark?.failureTimeMs,
                errorRetryAtMs = watermark?.retryAtMs,
                errorBannerSinceMs = watermark?.bannerSinceMs,
                dominantStationLabel = cloudActualsSourceLabel,
                onDominantStationPlaced = { cloudActualsPlacement = it },
                onScrubGeometryResolved = { scrubGeom = it },
                fogSpans = cloudFogSpans,
            )
            Triple(bmp, scrubGeom, cloudActualsPlacement)
        }
        if (!matchesRenderedViewport(s)) return
        lastCloudActualsSourcePlacement = out.third
        graphView.setCloudScrubGeometry(out.second)
        errorPillRect = computeErrorPillRect(watermark, w, h)
        showHourlyBitmap(out.first, s)
        updateHourlyEmptyNotice(data, s, now)
    }

    private suspend fun renderPrecipitationView(
        data: LoadedData,
        s: InteractiveWeatherState,
        w: Int,
        h: Int,
        now: LocalDateTime,
        nowMs: Long,
    ) {
        val zoom = HourlyZoomCurve.windowFor(s.zoomFactor)
        val centerTime = now.plusHours(s.hourlyOffset.toLong())
        val watermark = activeErrorWatermark(data.source)

        data class PrecipOut(
            val bitmap: Bitmap,
            val radarPill: RectF?,
            val simLoopPill: RectF?,
            val radarMarks: List<RadarTicks.Tick>,
            val pastShowers: List<com.weatherwidget.shared.radar.ObservedRainTimeline.ShowerSpan>,
            val gaugeMarkers: List<com.weatherwidget.shared.radar.ObservedRainTimeline.GaugeMarker>,
            val futureBars: com.weatherwidget.shared.radar.ObservedRainTimeline.FutureBars,
            val xAtTime: ((Long) -> Float)?,
            val plotTopPx: Float,
            val plotBottomPx: Float,
            val scrubGeom: PrecipitationGraphRenderer.PrecipScrubGeometry?,
        )

        val out = withContext(Dispatchers.Default) {
            val hours = PrecipViewHandler.buildPrecipHourDataList(
                hourlyForecasts = data.hourlyRows,
                centerTime = centerTime,
                numColumns = dailyColumnsCount(),
                displaySource = data.source,
                zoom = zoom,
                actualPrecipByHour = data.actualPrecipByHour,
                now = now,
                radarByHour = data.radarByHour,
            )
            val pillAvail = SimLoopPill.availability(hasLocation = true)
            val rainMode = when {
                zoom.totalSpanHours <= 8L -> RainPeriodSelection.Mode.PER_HOUR
                else -> RainPeriodSelection.Mode.DAY_NIGHT
            }
            var radarRect: RectF? = null
            var simRect: RectF? = null
            var marks: List<RadarTicks.Tick> = emptyList()
            var showers: List<com.weatherwidget.shared.radar.ObservedRainTimeline.ShowerSpan> = emptyList()
            var gaugeMarkers: List<com.weatherwidget.shared.radar.ObservedRainTimeline.GaugeMarker> = emptyList()
            var futureBars = com.weatherwidget.shared.radar.ObservedRainTimeline.FutureBars(emptyList(), emptyList())
            var xAtTimeFn: ((Long) -> Float)? = null
            var plotTop = 0f
            var plotBottom = h * 0.78f
            var scrubGeom: PrecipitationGraphRenderer.PrecipScrubGeometry? = null
            val bmp = PrecipitationGraphRenderer.renderGraph(
                context = this@FullscreenWidgetActivity,
                hours = hours,
                widthPx = w,
                heightPx = h,
                currentTime = now,
                bitmapScale = 1f,
                rainLabelMode = rainMode,
                numColumns = dailyColumnsCount(),
                showErrorWatermark = watermark != null,
                errorSourceLabel = watermark?.sourceLabel,
                errorCode = watermark?.code,
                errorFailureTimeMs = watermark?.failureTimeMs,
                errorRetryAtMs = watermark?.retryAtMs,
                errorBannerSinceMs = watermark?.bannerSinceMs,
                simLoopLabel = if (pillAvail.offerSimLoop) getString(R.string.sim_loop_button) else null,
                radarLabel = if (pillAvail.offerRadar) getString(R.string.radar_button) else null,
                onPillsPlaced = { r, sl, pb ->
                    radarRect = r
                    simRect = sl
                    plotBottom = pb
                },
                onRadarMarksPlaced = { m, pb ->
                    marks = m
                    plotBottom = pb
                },
                onPastShowersPlaced = { sh, fn, pt, pb ->
                    showers = sh
                    xAtTimeFn = fn
                    plotTop = pt
                    plotBottom = pb
                },
                onFutureBarsPlaced = { fb -> futureBars = fb },
                onGaugeMarkersPlaced = { gm -> gaugeMarkers = gm },
                onScrubGeometryResolved = { sg -> scrubGeom = sg },
                observations = data.observationReadings,
                radarFrames = data.radarFrames,
                nowcastSlots = NowcastDisplay.bandSlots(null, nowMs),
            )
            PrecipOut(bmp, radarRect, simRect, marks, showers, gaugeMarkers, futureBars, xAtTimeFn, plotTop, plotBottom, scrubGeom)
        }
        if (!matchesRenderedViewport(s)) return
        precipRadarPill = out.radarPill
        precipSimLoopPill = out.simLoopPill
        precipRadarMarks = out.radarMarks
        precipPastShowers = out.pastShowers
        precipGaugeMarkers = out.gaugeMarkers
        precipFutureBars = out.futureBars
        precipXAtTime = out.xAtTime
        precipPlotTopPx = out.plotTopPx
        precipPlotBottomPx = out.plotBottomPx
        graphView.setPrecipScrubGeometry(out.scrubGeom)
        errorPillRect = computeErrorPillRect(watermark, w, h)
        showHourlyBitmap(out.bitmap, s)
        updateHourlyEmptyNotice(data, s, now)
    }

    private fun updateHourlyEmptyNotice(data: LoadedData, s: InteractiveWeatherState, now: LocalDateTime) {
        val zoom = HourlyZoomCurve.windowFor(s.zoomFactor)
        val viewSpan = WeatherTimeUtils.hourWindow(now.plusHours(s.hourlyOffset.toLong()), zoom.backHours, zoom.forwardHours)
        val sharedHourly = data.sharedHourly
        val emptyDay = NoHourlyChecker.emptyViewDay(sharedHourly, viewSpan, setOf(data.source.id), now)
        if (emptyDay != null) {
            val endLabel = NoHourlyChecker.lastHourlyEndLabel(sharedHourly, setOf(data.source.id))
            val msg = if (endLabel != null) {
                getString(R.string.widget_no_hourly_data_ends, NoHourlyChecker.formatDayLabel(emptyDay), endLabel)
            } else {
                getString(R.string.widget_no_hourly_data, NoHourlyChecker.formatDayLabel(emptyDay))
            }
            showBanner(msg, autoDismiss = false)
        } else if (localBannerMessage != null && bannerDismissJob == null) {
            hideBanner()
        }
    }

    private fun updateNavArrows(data: LoadedData, s: InteractiveWeatherState) {
        val leftEnabled: Boolean
        val rightEnabled: Boolean
        when {
            s.isHourly -> {
                leftEnabled = s.hourlyOffset > NavigationUtils.MIN_HOURLY_OFFSET
                rightEnabled = s.hourlyOffset < NavigationUtils.MAX_HOURLY_OFFSET
            }
            s.isMonths -> {
                val win = currentMonthsWindow(data)
                leftEnabled = data.bounds?.let { win.start.isAfter(it.start) } == true
                rightEnabled = data.bounds?.let { win.end.isBefore(it.endInclusive) } == true
            }
            else -> {
                leftEnabled = dailyCanNavLeft
                rightEnabled = dailyCanNavRight
            }
        }
        navLeft.isEnabled = leftEnabled
        navLeft.alpha = if (leftEnabled) 0.78f else 0.18f
        navRight.isEnabled = rightEnabled
        navRight.alpha = if (rightEnabled) 0.78f else 0.18f
    }

    // --- FullscreenWeatherView.Listener ---------------------------------------------------------

    override fun onPinch(scaleFactor: Float, focusX: Float) {
        dismissOverlay()
        val data = loaded ?: return
        val w = graphView.width.toFloat().coerceAtLeast(1f)
        when {
            state.isHourly -> {
                // scaleFactor > 1 (fingers apart) zooms IN (negative deltaZoom); < 1 zooms OUT.
                val deltaZoom = (-ln(scaleFactor.toDouble()) * HOURLY_PINCH_SENSITIVITY).toFloat()
                val anchorOffset = offsetAtX(focusX, w)
                applyState(InteractiveWeatherController.zoomHourly(state, deltaZoom, anchorOffset))
            }
            state.isMonths -> {
                dailyPinchAccum *= scaleFactor
                if (dailyPinchAccum >= PINCH_STEP_THRESHOLD) {
                    dailyPinchAccum = 1f
                    val action = MonthsZoomController.monthsZoomIn(state.monthsSpan, currentMonthsWindow(data))
                    applyMonthsAction(action, data)
                } else if (dailyPinchAccum <= 1f / PINCH_STEP_THRESHOLD) {
                    dailyPinchAccum = 1f
                    val action = MonthsZoomController.monthsZoomOut(state.monthsSpan)
                    applyMonthsAction(action, data)
                }
            }
            else -> {
                dailyPinchAccum *= scaleFactor
                val widthDp = w / resources.displayMetrics.density
                if (dailyPinchAccum <= 1f / PINCH_STEP_THRESHOLD) {
                    dailyPinchAccum = 1f
                    val rightEdge = dailyColumns.lastOrNull()?.date ?: data.today
                    when (
                        val res = InteractiveWeatherController.zoomDaily(
                            state = state,
                            delta = 1,
                            graphWidthDp = widthDp,
                            columns = dailyVisibleCount.coerceAtLeast(1),
                            canZoomOut = dailyCanZoomOut,
                            canZoomIn = dailyCanZoomIn,
                            clampedExtraHistory = dailyClampedExtraHistory,
                            rightEdge = rightEdge,
                        )
                    ) {
                        is InteractiveWeatherController.DailyZoomResult.OpenMonths -> applyMonthsAction(res.action, data)
                        is InteractiveWeatherController.DailyZoomResult.Updated -> applyState(res.state)
                    }
                } else if (dailyPinchAccum >= PINCH_STEP_THRESHOLD) {
                    dailyPinchAccum = 1f
                    val rightEdge = dailyColumns.lastOrNull()?.date ?: data.today
                    when (
                        val res = InteractiveWeatherController.zoomDaily(
                            state = state,
                            delta = -1,
                            graphWidthDp = widthDp,
                            columns = dailyVisibleCount.coerceAtLeast(1),
                            canZoomOut = dailyCanZoomOut,
                            canZoomIn = dailyCanZoomIn,
                            clampedExtraHistory = dailyClampedExtraHistory,
                            rightEdge = rightEdge,
                        )
                    ) {
                        is InteractiveWeatherController.DailyZoomResult.OpenMonths -> applyMonthsAction(res.action, data)
                        is InteractiveWeatherController.DailyZoomResult.Updated -> applyState(res.state)
                    }
                }
            }
        }
    }

    override fun onHorizontalDrag(dxPx: Float) {
        dismissOverlay()
        graphView.clearRadarDetail()
        val data = loaded ?: return
        val w = graphView.width.toFloat().coerceAtLeast(1f)
        isDragging = true
        dragAccumPx += dxPx
        when {
            state.isHourly -> {
                val pxPerHour = hourlyPxPerHour()
                val stepped = com.weatherwidget.shared.graph.HourlyDragPreview.stepDrag(dragAccumPx, pxPerHour)
                if (stepped.stepCount != 0) {
                    dragAccumPx = stepped.remainingAccumPx
                    applyState(InteractiveWeatherController.panHourly(state, stepped.stepCount))
                }
                graphView.setDragPreviewOffset(computeHourlyPreviewOffsetPx())
            }
            state.isMonths -> {
                val win = currentMonthsWindow(data)
                val spanDays = java.time.temporal.ChronoUnit.DAYS.between(win.start, win.end).toFloat().coerceAtLeast(1f)
                val pxPerDay = w / spanDays
                val stepDays = (-dragAccumPx / pxPerDay).toInt()
                if (stepDays != 0) {
                    dragAccumPx += stepDays * pxPerDay
                    applyState(InteractiveWeatherController.panMonths(state, win.end, stepDays, data.bounds))
                }
            }
            else -> {
                val colWidth = w / dailyVisibleCount.coerceAtLeast(1)
                val steps = (-dragAccumPx / colWidth).toInt()
                if (steps != 0) {
                    dragAccumPx += steps * colWidth
                    applyState(
                        InteractiveWeatherController.panDaily(
                            state = state,
                            steps = steps,
                            canNavigateLeft = dailyCanNavLeft,
                            canNavigateRight = dailyCanNavRight,
                            clampedDateOffset = dailyClampedOffset,
                        ),
                    )
                } else {
                    graphView.setDragPreviewOffset(dragAccumPx)
                }
            }
        }
    }

    override fun onDragEnd() {
        isDragging = false
        dragAccumPx = 0f
        if (state.isHourly) {
            graphView.setDragPreviewOffset(computeHourlyPreviewOffsetPx())
            if ((renderedHourlyOffset != state.hourlyOffset || renderPending) && renderJob?.isActive != true) {
                renderPending = false
                renderCurrentView(cancelInFlight = false)
            }
        } else {
            graphView.setDragPreviewOffset(0f)
        }
    }

    override fun onTap(x: Float, y: Float) {
        val data = loaded ?: return

        // 1. Failure watermark pill opens error details
        errorPillRect?.let { rect ->
            if (rect.contains(x, y)) {
                dismissOverlay()
                startActivity(SourceErrorDetailsActivity.intent(this, data.source.id, errorWatermarkProduct))
                return
            }
        }

        // 2. Months view tap jumps to Daily view for the tapped day
        if (state.isMonths) {
            val geom = graphView.lastMonthsGeometry ?: return
            val tappedDate = geom.dateAt(x)
            applyMonthsAction(MonthsZoomController.monthsTap(tappedDate), data)
            return
        }

        // 3. Daily view tap opens that day's hourly view (matching Desktop + Widget routing)
        if (!state.isHourly) {
            if (activeOverlay != ActiveOverlay.NONE) {
                dismissOverlay()
                return
            }
            val col = dailyColumns.firstOrNull { x >= it.leftPx && x <= it.rightPx } ?: return
            val zone = when {
                y >= col.bottomBandTopPx -> DayClickResolver.DayTapZone.BOTTOM_ICON
                y < col.midYPx -> DayClickResolver.DayTapZone.MAIN_COLUMN_UPPER
                else -> DayClickResolver.DayTapZone.MAIN_COLUMN
            }
            handleDayTap(data, col, zone)
            return
        }

        // 4. Hourly view interactive targets:
        if (state.viewMode == ViewMode.TEMPERATURE) {
            val density = resources.displayMetrics.density
            val hit = TemperatureOverlayLogic.resolveTarget(
                dot = nowDotTarget,
                age = fetchDotAgeTarget,
                x = x,
                y = y,
                dotSlopPx = TemperatureOverlayLogic.TOUCH_DOT_SLOP_DP * density,
                ageSlopPx = TemperatureOverlayLogic.TOUCH_AGE_SLOP_DP * density,
                preferNearestOnOverlap = true,
                delta = forecastDeltaTarget,
                deltaSlopPx = TemperatureOverlayLogic.TOUCH_DELTA_SLOP_DP * density,
                dominantStation = dominantStationTarget,
                dominantStationSlopPx = TemperatureOverlayLogic.TOUCH_DOMINANT_STATION_SLOP_DP * density,
            )
            when (hit) {
                TemperatureOverlayLogic.Target.NOW_DOT -> {
                    val next = if (activeOverlay == ActiveOverlay.NOW_DOT_STATIONS) ActiveOverlay.NONE else ActiveOverlay.NOW_DOT_STATIONS
                    setActiveOverlay(next)
                    return
                }
                TemperatureOverlayLogic.Target.FETCH_DOT_AGE -> {
                    val next = if (activeOverlay == ActiveOverlay.FETCH_DOT_AGE) ActiveOverlay.NONE else ActiveOverlay.FETCH_DOT_AGE
                    setActiveOverlay(next)
                    return
                }
                TemperatureOverlayLogic.Target.FORECAST_DELTA -> {
                    val next = if (activeOverlay == ActiveOverlay.FORECAST_DELTA) ActiveOverlay.NONE else ActiveOverlay.FORECAST_DELTA
                    setActiveOverlay(next)
                    return
                }
                TemperatureOverlayLogic.Target.DOMINANT_STATION -> {
                    val url = dominantStationTarget?.historyUrl
                    dismissOverlay()
                    if (url != null) openStationHistory(url)
                    return
                }
                TemperatureOverlayLogic.Target.NONE -> {
                    if (activeOverlay != ActiveOverlay.NONE) {
                        dismissOverlay()
                        return
                    }
                }
            }
        } else if (state.viewMode == ViewMode.PRECIPITATION) {
            if (activeOverlay != ActiveOverlay.NONE) {
                dismissOverlay()
                return
            }
            val padPx = (SimLoopPill.CLEARANCE_DP / 2f) * resources.displayMetrics.density
            precipRadarPill?.let { rect ->
                if (RectF(rect).apply { inset(-padPx, -padPx) }.contains(x, y)) {
                    startActivity(
                        Intent(this, RadarActivity::class.java).apply {
                            putExtra(RadarActivity.EXTRA_LAT, data.lat)
                            putExtra(RadarActivity.EXTRA_LON, data.lon)
                        },
                    )
                    return
                }
            }
            precipSimLoopPill?.let { rect ->
                if (RectF(rect).apply { inset(-padPx, -padPx) }.contains(x, y)) {
                    startActivity(
                        Intent(this, OpenMeteoRainLoopActivity::class.java).apply {
                            putExtra(OpenMeteoRainLoopActivity.EXTRA_LAT, data.lat)
                            putExtra(OpenMeteoRainLoopActivity.EXTRA_LON, data.lon)
                        },
                    )
                    return
                }
            }
            val xAtTimeFn = precipXAtTime
            val plotH = (precipPlotBottomPx - precipPlotTopPx).coerceAtLeast(1f)
            val detailTop = com.weatherwidget.shared.graph.RadarStripHitTest.detailZoneTop(
                graphTop = precipPlotTopPx,
                graphBottom = precipPlotBottomPx,
                graphHeight = plotH,
                pxPerDp = resources.displayMetrics.density,
            )
            val rainDetail = if (xAtTimeFn != null) {
                com.weatherwidget.shared.graph.RadarStripHitTest.detailAtRain(
                    showers = precipPastShowers,
                    future = precipFutureBars,
                    xAtTime = xAtTimeFn,
                    xPx = x,
                    yPx = y,
                    hitTop = detailTop,
                    graphBottom = precipPlotBottomPx,
                    graphHeight = plotH,
                    slopPx = 12f * resources.displayMetrics.density,
                    gaugeMarkers = precipGaugeMarkers,
                )
            } else {
                null
            }
            val stripH = 26f * resources.displayMetrics.density
            val stripTop = (precipPlotBottomPx - stripH).coerceAtLeast(0f)
            if (rainDetail != null) {
                graphView.showRadarDetail(rainDetail.combinedText, x, minOf(y, stripTop), isForecast = rainDetail.isForecast)
                return
            }
            val legacyDetail = com.weatherwidget.shared.graph.RadarStripHitTest.detailAt(
                marks = precipRadarMarks,
                xPx = x,
                yPx = y,
                stripTop = stripTop,
                stripBottom = precipPlotBottomPx + 8f * resources.displayMetrics.density,
                slopPx = 12f * resources.displayMetrics.density,
            )
            if (legacyDetail != null) {
                graphView.showRadarDetail(legacyDetail, x, minOf(y, stripTop), isForecast = false)
                return
            }
            graphView.clearRadarDetail()
        } else if (activeOverlay != ActiveOverlay.NONE) {
            dismissOverlay()
            return
        }

        // 5. Hourly body tap cycles ZoomStage centered on tapped hour
        val tappedOffset = offsetAtX(x, graphView.width.toFloat().coerceAtLeast(1f))
        applyState(
            InteractiveWeatherController.toggleHourlyZoomStage(
                state = state,
                tappedOffsetHours = tappedOffset,
            ),
        )
    }

    override fun onScrub(x: Float, y: Float) {
        dismissOverlay()
        graphView.setScrubPointer(x, y)
    }

    override fun onScrubEnd() {
        graphView.clearScrub()
    }

    private fun handleDayTap(
        data: LoadedData,
        col: DailyForecastGraphRenderer.DailyColumnHitBox,
        zone: DayClickResolver.DayTapZone,
    ) {
        val now = LocalDateTime.now()
        val sharedHourly = data.hourlyRows.map { it.toHourlyForecast() }
        val row = data.weatherByDate[col.date]
        val routingPrecip = DayClickResolver.routingPrecipProbability(
            targetDay = col.date,
            now = now,
            hourly = sharedHourly,
            displaySourceId = data.source.id,
            fallbackSourceId = data.source.id,
            dailyProbability = row?.precipProbability,
        )
        val targetView = when (zone) {
            DayClickResolver.DayTapZone.MAIN_COLUMN_UPPER -> ViewMode.TEMPERATURE
            DayClickResolver.DayTapZone.MAIN_COLUMN ->
                DayClickHelper.resolveDailyTargetViewMode(col.iconRes, routingPrecip.probability)
            DayClickResolver.DayTapZone.BOTTOM_ICON ->
                DayClickHelper.resolveBottomRowTargetViewMode(col.iconRes)
        }
        val newOffset = DayClickResolver.calculateHourlyOffset(now, col.date)
        val visibleIds = setOf(data.source.id)
        val hasHourly = NoHourlyChecker.hasHourlyForDay(
            sharedHourly,
            col.date,
            visibleIds,
            DayClickResolver.dayTapView(now, col.date),
        )
        val onDemandHours = HourlyOnDemand.hoursToCover(
            sourceId = data.source.id,
            date = col.date,
            zoneId = ZoneId.systemDefault(),
            nowMs = System.currentTimeMillis(),
            storedHourly = sharedHourly,
            siteLat = data.lat,
            siteLon = data.lon,
        )
        val outcome = DayTap.outcome(onDemandHours, hasHourly)
        if (outcome != DayTap.Outcome.NoData) {
            applyState(
                InteractiveWeatherController.openDayHourly(
                    state = state,
                    targetView = targetView,
                    hourlyOffset = newOffset,
                    zoomFactor = HourlyZoomCurve.dayViewZoomFactor,
                ),
            )
        }
        when (outcome) {
            is DayTap.Outcome.Fetch -> triggerOnDemandHourlyFetch(data, col.date)
            DayTap.Outcome.NoData -> {
                val endLabel = NoHourlyChecker.lastHourlyEndLabel(sharedHourly, visibleIds)
                val msg = if (endLabel != null) {
                    getString(R.string.widget_no_hourly_data_ends, NoHourlyChecker.formatDayLabel(col.date), endLabel)
                } else {
                    getString(R.string.widget_no_hourly_data, NoHourlyChecker.formatDayLabel(col.date))
                }
                showBanner(msg, autoDismiss = true)
            }
            DayTap.Outcome.Open -> hideBanner()
        }
    }

    private fun triggerOnDemandHourlyFetch(data: LoadedData, targetDate: LocalDate) {
        val dayLabel = NoHourlyChecker.formatDayLabel(targetDate)
        showBanner(getString(R.string.widget_no_hourly_pending, dayLabel), autoDismiss = false)
        lifecycleScope.launch {
            val db = WeatherDatabase.getDatabase(this@FullscreenWidgetActivity)
            val host = RoomHourlyOnDemandHost(
                database = db,
                sourceId = data.source.id,
                lat = data.lat,
                lon = data.lon,
                nowMs = System.currentTimeMillis(),
            ) { req ->
                userRefreshRunner.start("fullscreen_hourly_on_demand") {
                    weatherRepository.fetchSourceOnDemand(data.lat, data.lon, data.source, req, userRefresh = true)
                }.await()
            }
            val result = withContext(Dispatchers.IO) {
                HourlyOnDemandRun.run(host, data.source.id, targetDate, ZoneId.systemDefault(), System.currentTimeMillis())
            }
            if (result.stored) {
                hideBanner()
                loadData()
            } else {
                val endLabel = NoHourlyChecker.lastHourlyEndLabel(data.hourlyRows.map { it.toHourlyForecast() }, setOf(data.source.id))
                val msg = if (endLabel != null) {
                    getString(R.string.widget_no_hourly_data_ends, dayLabel, endLabel)
                } else {
                    getString(R.string.widget_no_hourly_data, dayLabel)
                }
                showBanner(msg, autoDismiss = true)
            }
        }
    }

    private fun schedulePanSettleCheck() {
        panSettleJob?.cancel()
        panSettleJob = lifecycleScope.launch {
            delay(HourlyOnDemand.PAN_SETTLE_MS)
            val data = loaded ?: return@launch
            if (!state.isHourly) return@launch
            val nowMs = System.currentTimeMillis()
            val centerMs = nowMs + state.hourlyOffset * 3_600_000L
            val backH = HourlyZoomCurve.backHoursFor(state.zoomFactor)
            val fwdH = HourlyZoomCurve.forwardHoursFor(state.zoomFactor)
            val startMs = centerMs - backH * 3_600_000L
            val endMs = centerMs + fwdH * 3_600_000L
            val sharedHourly = data.hourlyRows.map { it.toHourlyForecast() }
            val viewSpan = WeatherTimeUtils.hourWindow(
                LocalDateTime.now().plusHours(state.hourlyOffset.toLong()),
                backH.toLong(),
                fwdH.toLong(),
            )
            val action = HourlyOnDemand.panAction(
                sourceId = data.source.id,
                windowStartMs = startMs,
                windowEndMs = endMs,
                zoneId = ZoneId.systemDefault(),
                nowMs = nowMs,
                storedHourly = sharedHourly,
                siteLat = data.lat,
                siteLon = data.lon,
            ) { day -> NoHourlyChecker.hasHourlyForDay(sharedHourly, day, setOf(data.source.id), viewSpan) }
            if (action is HourlyOnDemand.PanAction.Fetch) {
                triggerOnDemandHourlyFetch(data, action.date)
            }
        }
    }

    private fun applyMonthsAction(action: MonthsZoomAction, data: LoadedData) {
        val cols = dailyColumnsCount()
        val skipYesterday = NavigationUtils.shouldSkipYesterday(cols)
        val next = InteractiveWeatherController.applyMonthsAction(
            state = state,
            action = action,
            today = data.today,
            skipYesterday = skipYesterday,
        ) { _, _ -> cols }
        applyState(next)
    }

    private fun offsetAtX(x: Float, widthPx: Float): Int {
        val backH = HourlyZoomCurve.backHoursFor(state.zoomFactor)
        val fwdH = HourlyZoomCurve.forwardHoursFor(state.zoomFactor)
        val fraction = (x / widthPx).coerceIn(0f, 1f)
        val startOffset = state.hourlyOffset - backH
        return (startOffset + fraction * (backH + fwdH)).roundToInt()
            .coerceIn(NavigationUtils.MIN_HOURLY_OFFSET, NavigationUtils.MAX_HOURLY_OFFSET)
    }

    // --- Floating inspection overlays & live ticks ----------------------------------------------

    private fun toggleHeaderSourceScheduleOverlay() {
        val next = if (activeOverlay == ActiveOverlay.HEADER_SOURCE_SCHEDULE) {
            ActiveOverlay.NONE
        } else {
            ActiveOverlay.HEADER_SOURCE_SCHEDULE
        }
        setActiveOverlay(next)
    }

    private fun setActiveOverlay(next: ActiveOverlay) {
        activeOverlay = next
        if (next == ActiveOverlay.NONE) {
            floatingCard.visibility = View.GONE
            secondTickJob?.cancel()
            return
        }
        refreshActiveOverlay(System.currentTimeMillis())
        if (next == ActiveOverlay.FETCH_DOT_AGE || next == ActiveOverlay.HEADER_SOURCE_SCHEDULE) {
            startSecondTicker()
        } else {
            secondTickJob?.cancel()
        }
    }

    private fun dismissOverlay() {
        if (activeOverlay != ActiveOverlay.NONE) {
            setActiveOverlay(ActiveOverlay.NONE)
        }
    }

    @androidx.annotation.VisibleForTesting
    internal fun loadedNewestObservationMs(): Long? =
        loaded?.observations?.maxOfOrNull { it.timestamp }

    @androidx.annotation.VisibleForTesting
    internal fun forecastDeltaBounds(): GraphRect? = forecastDeltaTarget?.bounds

    @androidx.annotation.VisibleForTesting
    internal fun dominantStationTarget(): TemperatureOverlayLogic.DominantStationLabelGeometry? =
        dominantStationTarget

    private fun openStationHistory(url: String) {
        Log.d(TAG, "Opening dominant station history: $url")
        try {
            startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)))
        } catch (e: android.content.ActivityNotFoundException) {
            Log.w(TAG, "No browser to open $url", e)
        }
    }

    @androidx.annotation.VisibleForTesting
    internal fun currentZoomFactor(): Float = state.zoomFactor

    @androidx.annotation.VisibleForTesting
    internal fun refreshActiveOverlay(nowMs: Long) {
        val data = loaded ?: run {
            floatingCard.visibility = View.GONE
            return
        }
        when (activeOverlay) {
            ActiveOverlay.NONE -> floatingCard.visibility = View.GONE
            ActiveOverlay.NOW_DOT_STATIONS -> {
                val dot = nowDotTarget ?: run {
                    dismissOverlay()
                    return
                }
                val selection = TemperatureOverlayLogic.selectNowDotStations(
                    breakdowns = tempBreakdowns,
                    observations = data.observations.map { it.toReading() },
                    source = data.source,
                ) ?: run {
                    dismissOverlay()
                    return
                }
                val r = dot.radius.roundToInt()
                val anchor = GraphPopupPositioner.RectPx(
                    left = dot.centerX.roundToInt() - r,
                    top = dot.centerY.roundToInt() - r,
                    right = dot.centerX.roundToInt() + r,
                    bottom = dot.centerY.roundToInt() + r,
                )
                FullscreenOverlayCardBuilder.showStationCard(
                    context = this,
                    card = floatingCard,
                    container = graphContainer,
                    selection = selection,
                    anchor = anchor,
                    useCelsius = widgetStateManager.useCelsius(),
                    nowMs = nowMs,
                )
            }
            ActiveOverlay.FETCH_DOT_AGE -> {
                val ageTarget = fetchDotAgeTarget ?: run {
                    dismissOverlay()
                    return
                }
                val readings = data.observations.map { it.toReading() }
                val domStation = tempDominant?.contribution
                    ?.takeUnless { it.isSynthetic }
                    ?.takeIf { it.lastReadingMs == ageTarget.observedAtMs }
                    ?.let { listOf(it.stationId) }
                val stations = domStation ?: TemperatureOverlayLogic.newestStationsAt(ageTarget.observedAtMs, readings, data.source)
                val details = FetchDotLabel.ageDetails(
                    observedAtMs = ageTarget.observedAtMs,
                    nowMs = nowMs,
                    newestStations = stations,
                    fetchedAtMs = TemperatureOverlayLogic.lastObservationFetchedAtMs(readings, data.source),
                ) ?: run {
                    dismissOverlay()
                    return
                }
                val anchor = GraphPopupPositioner.RectPx(
                    left = ageTarget.bounds.left.roundToInt(),
                    top = ageTarget.bounds.top.roundToInt(),
                    right = ageTarget.bounds.right.roundToInt(),
                    bottom = ageTarget.bounds.bottom.roundToInt(),
                )
                val liveSchedule = AndroidFetchScheduleReader.refreshLight(this, widgetStateManager, data.schedule, nowMs)
                FullscreenOverlayCardBuilder.showAgeExplanationCard(
                    context = this,
                    card = floatingCard,
                    container = graphContainer,
                    details = details,
                    schedule = liveSchedule,
                    anchor = anchor,
                    nowMs = nowMs,
                )
            }
            ActiveOverlay.FORECAST_DELTA -> {
                val deltaTarget = forecastDeltaTarget ?: run {
                    dismissOverlay()
                    return
                }
                val cur = tempCurrent ?: run {
                    dismissOverlay()
                    return
                }
                val deltaF = cur.appliedDelta ?: run {
                    dismissOverlay()
                    return
                }
                val obsTempF = cur.observedTemp ?: cur.displayTemp ?: run {
                    dismissOverlay()
                    return
                }
                val forecastTempF = cur.forecastTempAtObservation ?: (obsTempF - deltaF)
                val actualsSource = WeatherSource.fromId(ActualsProviderResolver.providerIdFor(data.source))
                val details = ForecastDeltaLabel.deltaDetails(
                    deltaF = deltaF,
                    observedTempF = obsTempF,
                    forecastTempF = forecastTempF,
                    observedAtMs = cur.observedAt,
                    forecastSourceName = data.source.displayName,
                    actualsSourceName = actualsSource.displayName,
                    useCelsius = widgetStateManager.useCelsius(),
                    forecastAnchorTimeMs = cur.forecastAnchorTimeMs ?: cur.observedAt,
                ) ?: run {
                    dismissOverlay()
                    return
                }
                val anchor = GraphPopupPositioner.RectPx(
                    left = deltaTarget.bounds.left.roundToInt(),
                    top = deltaTarget.bounds.top.roundToInt(),
                    right = deltaTarget.bounds.right.roundToInt(),
                    bottom = deltaTarget.bounds.bottom.roundToInt(),
                )
                FullscreenOverlayCardBuilder.showForecastDeltaCard(
                    context = this,
                    card = floatingCard,
                    container = graphContainer,
                    details = details,
                    anchor = anchor,
                    accentColorArgb = forecastDeltaColorArgb,
                )
            }
            ActiveOverlay.HEADER_SOURCE_SCHEDULE -> {
                val readings = data.observations.map { it.toReading() }
                val lastObsMs = TemperatureOverlayLogic.lastObservationFetchedAtMs(readings, data.source)
                val lastForecastMs = maxOf(
                    data.hourlyRows.maxOfOrNull { it.fetchedAt } ?: 0L,
                    data.weatherByDate.values.maxOfOrNull { it.fetchedAt } ?: 0L,
                ).takeIf { it > 0L }
                val liveSchedule = AndroidFetchScheduleReader.refreshLight(this, widgetStateManager, data.schedule, nowMs)
                FullscreenOverlayCardBuilder.showSourceScheduleCard(
                    context = this,
                    card = floatingCard,
                    container = graphContainer,
                    source = data.source,
                    lastObservationFetchedAtMs = lastObsMs,
                    lastForecastFetchedAtMs = lastForecastMs,
                    schedule = liveSchedule,
                    canSwitchSource = widgetStateManager.getVisibleSourcesOrder().size > 1,
                    nowMs = nowMs,
                )
            }
        }
    }

    private fun startMinuteTicker() {
        minuteTickJob?.cancel()
        minuteTickJob = lifecycleScope.launch {
            while (isActive) {
                delay(60_000L)
                if (loaded != null && graphView.width > 0) {
                    renderCurrentView()
                }
            }
        }
    }

    private fun startSecondTicker() {
        secondTickJob?.cancel()
        secondTickJob = lifecycleScope.launch {
            while (isActive && (activeOverlay == ActiveOverlay.FETCH_DOT_AGE || activeOverlay == ActiveOverlay.HEADER_SOURCE_SCHEDULE)) {
                delay(1_000L)
                refreshActiveOverlay(System.currentTimeMillis())
            }
        }
    }

    // --- Watermark / Banners / Unconfigured -----------------------------------------------------

    private data class WatermarkInfo(
        val sourceLabel: String,
        val code: String?,
        val failureTimeMs: Long?,
        val bannerSinceMs: Long?,
        val retryAtMs: Long?,
        val product: ForecastProduct?,
    )

    private fun activeErrorWatermark(source: WeatherSource): WatermarkInfo? {
        val product = if (state.viewMode == ViewMode.DAILY) ForecastProduct.DAILY else ForecastProduct.HOURLY
        val wm = widgetStateManager.viewWatermark(source, product)
        if (!wm.show) return null
        errorWatermarkProduct = product
        return WatermarkInfo(
            sourceLabel = source.shortDisplayName,
            code = wm.errorCode,
            failureTimeMs = wm.failureTimeMs,
            bannerSinceMs = wm.bannerSinceMs,
            retryAtMs = wm.retryAtMs,
            product = product,
        )
    }

    private fun computeErrorPillRect(watermark: WatermarkInfo?, widthPx: Int, heightPx: Int): RectF? {
        if (watermark == null) return null
        val density = resources.displayMetrics.density
        val stage = GraphFailureWatermarkRenderer.stageFor(watermark.bannerSinceMs, System.currentTimeMillis())
        val pillH = (if (stage == com.weatherwidget.shared.util.FailureBannerStage.FULL) 50f else 22f) * density
        val top = (heightPx - pillH) / 2f
        val marginX = 48f * density
        return RectF(marginX, top, (widthPx - marginX).coerceAtLeast(marginX), top + pillH)
    }

    private fun showBanner(message: String, autoDismiss: Boolean) {
        bannerDismissJob?.cancel()
        bannerDismissJob = null
        localBannerMessage = message
        refreshBanner()
        if (autoDismiss) {
            bannerDismissJob = lifecycleScope.launch {
                delay(NoHourlyChecker.MESSAGE_DURATION_MS)
                hideBanner()
            }
        }
    }

    private fun hideBanner() {
        bannerDismissJob?.cancel()
        bannerDismissJob = null
        localBannerMessage = null
        refreshBanner()
    }

    /**
     * Resolves the single bottom-center notice pill from local no-hourly notices and live widget
     * refresh/location notices via `:shared` [PopupNoticeSlot], matching desktop's popup slot.
     */
    internal fun refreshBanner() {
        widgetNoticeExpiryJob?.cancel()
        widgetNoticeExpiryJob = null
        val widgetTransient = if (appWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
            widgetStateManager.getShownTransientMessage(appWidgetId, displaySource.id)
        } else {
            null
        }
        val resolved = PopupNoticeSlot.resolve(
            noHourlyMessage = localBannerMessage,
            transientMessage = null,
            refreshNoticeText = widgetTransient,
        )
        if (resolved == null) {
            bannerView.visibility = View.GONE
            return
        }
        bannerView.text = resolved.text
        bannerView.visibility = View.VISIBLE
        if (resolved.source == PopupNoticeSlot.Source.REFRESH &&
            appWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID
        ) {
            val remainingMs = widgetStateManager.getTransientMessageRemainingMs(appWidgetId)
            if (remainingMs != null && remainingMs > 0L) {
                widgetNoticeExpiryJob = lifecycleScope.launch {
                    delay(remainingMs)
                    refreshBanner()
                }
            }
        }
    }

    private fun showUnconfigured() {
        graphView.showBitmap(null)
        emptyMessage.setText(R.string.widget_no_location)
        configureButton.visibility = View.VISIBLE
        emptyContainer.visibility = View.VISIBLE
        navLeft.visibility = View.GONE
        navRight.visibility = View.GONE
    }

    private fun hideEmpty() {
        emptyContainer.visibility = View.GONE
        navLeft.visibility = View.VISIBLE
        navRight.visibility = View.VISIBLE
    }

    private fun clampDailyOffset(
        requested: Int,
        today: LocalDate,
        columns: Int,
        skipYesterday: Boolean,
        availableDates: Set<LocalDate>,
    ): Int {
        val earliest = availableDates.minOrNull() ?: return 0
        val latest = availableDates.maxOrNull() ?: return 0
        var offset = requested
        val range = NavigationUtils.getVisibleDateRange(today, offset, columns, skipYesterday)
        if (range.second.isBefore(earliest)) {
            offset += java.time.temporal.ChronoUnit.DAYS.between(range.second, earliest).toInt()
        } else if (range.first.isAfter(latest)) {
            offset -= java.time.temporal.ChronoUnit.DAYS.between(latest, range.first).toInt()
        }
        return offset
    }

    private fun formatDateRange(start: LocalDate, end: LocalDate): String {
        val zone = ZoneId.systemDefault()
        val sMs = start.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        val eMs = end.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        val flags = DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH or
            (if (start.year == end.year && end.year == LocalDate.now().year) DateUtils.FORMAT_NO_YEAR else DateUtils.FORMAT_SHOW_YEAR)
        return DateUtils.formatDateRange(this, sMs, eMs, flags)
    }

    private fun maybeFollowDeviceLocation() {
        val fineLocationGranted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        if (!fineLocationGranted) return

        lifecycleScope.launch {
            val location = GpsResampler.awaitLastLocation(this@FullscreenWidgetActivity) ?: return@launch
            gpsResampler.followDeviceIfMoved(
                this@FullscreenWidgetActivity,
                location.latitude,
                location.longitude,
                trigger = "foreground",
            )
        }
    }

    companion object {
        private const val TAG = "FullscreenWidgetActivity"

        /** Latest laid-out fullscreen header line in this process, included in bug report HEADER DETAIL. */
        @Volatile
        internal var latestHeaderDiagnostic: String? = null

        private const val MAX_FULLSCREEN_DAILY_COLUMNS = 9
        private const val HOURLY_PINCH_SENSITIVITY = 0.28f
        private const val PINCH_STEP_THRESHOLD = 1.25f

        const val EXTRA_VIEW_MODE = "extra_view_mode"
        const val EXTRA_SOURCE = "extra_source"
        const val EXTRA_DATE_OFFSET = "extra_date_offset"
        const val EXTRA_HOURLY_OFFSET = "extra_hourly_offset"
        const val EXTRA_ZOOM_STAGE = "extra_zoom_stage"
        const val EXTRA_MONTHS_VIEW = "extra_months_view"

        private const val STATE_WIDGET_ID = "state_widget_id"
        private const val STATE_VIEW_MODE = "state_view_mode"
        private const val STATE_MONTHS_VIEW = "state_months_view"
        private const val STATE_MONTHS_SPAN = "state_months_span"
        private const val STATE_MONTHS_END = "state_months_end"
        private const val STATE_DATE_OFFSET = "state_date_offset"
        private const val STATE_DAILY_EXTRA_HISTORY = "state_daily_extra_history"
        private const val STATE_HOURLY_OFFSET = "state_hourly_offset"
        private const val STATE_ZOOM_FACTOR = "state_zoom_factor"
        private const val STATE_SOURCE_ID = "state_source_id"
        private const val STATE_PRESENTATION_SYNC_DIRTY = "state_presentation_sync_dirty"

        fun intent(
            context: Context,
            appWidgetId: Int = AppWidgetManager.INVALID_APPWIDGET_ID,
            viewMode: ViewMode? = null,
            source: WeatherSource? = null,
            dateOffset: Int? = null,
            hourlyOffset: Int? = null,
            zoomStage: ZoomStage? = null,
            monthsView: Boolean = false,
        ): Intent = Intent(context, FullscreenWidgetActivity::class.java).apply {
            if (appWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
            }
            viewMode?.let { putExtra(EXTRA_VIEW_MODE, it.name) }
            source?.let { putExtra(EXTRA_SOURCE, it.id) }
            dateOffset?.let { putExtra(EXTRA_DATE_OFFSET, it) }
            hourlyOffset?.let { putExtra(EXTRA_HOURLY_OFFSET, it) }
            zoomStage?.let { putExtra(EXTRA_ZOOM_STAGE, it.name) }
            if (monthsView) putExtra(EXTRA_MONTHS_VIEW, true)
        }
    }
}
