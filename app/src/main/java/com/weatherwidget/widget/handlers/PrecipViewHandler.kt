package com.weatherwidget.widget.handlers

import com.weatherwidget.data.model.ForecastProduct
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import com.weatherwidget.R
import com.weatherwidget.data.local.HourlyForecastEntity
import com.weatherwidget.data.local.toHourlyActual
import com.weatherwidget.data.local.toRow
import com.weatherwidget.data.local.toHourlyForecast
import com.weatherwidget.shared.util.HeaderButtons
import com.weatherwidget.shared.util.HeaderContent
import com.weatherwidget.data.local.ObservationEntity
import com.weatherwidget.data.local.toReading
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.util.WeatherIconMapper
import com.weatherwidget.widget.PrecipitationGraphRenderer
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.local.log
import com.weatherwidget.widget.WidgetActions
import com.weatherwidget.widget.WidgetInteractionReceiver
import com.weatherwidget.widget.WidgetPerfLogger
import com.weatherwidget.widget.WidgetStateManager
import com.weatherwidget.widget.GraphRepaintGate
import com.weatherwidget.widget.ObservationWatermark
import java.time.Instant
import kotlinx.coroutines.Job
import kotlin.coroutines.coroutineContext
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Handler for the precipitation view mode.
 */
object PrecipViewHandler {
    private const val TAG = "PrecipViewHandler"
    private const val CELL_HEIGHT_DP = 90

    /**
     * Update widget with precipitation data.
     */
    suspend fun updateWidget(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        hourlyForecasts: List<HourlyForecastEntity>,
        // The header's hourly around NOW (the graph's window may be panned away from it).
        currentTempHourlyForecasts: List<HourlyForecastEntity> = emptyList(),
        centerTime: LocalDateTime,
        precipProbability: Int? = null,
        lastObservedTemp: Float? = null,
        observedAt: Long? = null,
        repository: com.weatherwidget.data.repository.WeatherRepository? = null,
        startupToken: String? = null,
        uiOnly: Boolean = false,
        // Background (worker-driven) repaints push partially — no launcher re-inflate flash.
        // See WidgetViewHandler.
        partialPush: Boolean = false,
        origin: com.weatherwidget.widget.WidgetPushDispatcher.Origin = com.weatherwidget.widget.WidgetPushDispatcher.Origin.UNSPECIFIED,
        // See CloudCoverViewHandler: a stale source snapshot in the loader, not a real data gap.
        sourceMissingFromLoad: Boolean = false,
        // Newest observation time among the rows this source draws; drives GraphRepaintGate's
        // data-changed check. See ObservationWatermark.
        //
        // Null means "this caller did not measure it" — the interaction path (nav taps, refresh)
        // renders unconditionally and never consults the gate, so it has no watermark to offer.
        // Such a render must PRESERVE the stored value rather than stamp NONE over it: the stored
        // one was measured by the same query the next gated pass will use, and overwriting it with
        // a value from a different query makes the two incomparable.
        dataWatermarkMs: Long? = null,
        // A repaint was skipped outright for screen-off; force a full rebuild. See WidgetPaintCoordinator.
        paintOwed: Boolean = false,
    ) {
        val handlerStartMs = SystemClock.elapsedRealtime()
        val views = RemoteViews(context.packageName, R.layout.widget_weather)
        setupDeadZoneCatchAll(context, views, appWidgetId)
        val dimensions = WidgetSizeCalculator.getWidgetSize(context, appWidgetManager, appWidgetId)
        val numColumns = dimensions.cols
        val numRows = dimensions.rows
        val isIconWidth = dimensions.isIconWidth

        val stateManager = WidgetStateManager(context)
        val appLogDao = WeatherDatabase.getDatabase(context).appLogDao()

        // Gate bitmap rebuilds on real change for opportunistic UI-only repaints.
        if (uiOnly && repaintUnchanged(context, appWidgetId, stateManager, appLogDao, dimensions, dataWatermarkMs, paintOwed)) {
            return
        }

        Log.d(TAG, "updateWidget: widgetId=$appWidgetId, cols=$numColumns, rows=$numRows, hourlyCount=${hourlyForecasts.size}")

        views.setViewVisibility(R.id.header_date_center, View.GONE)
        views.setViewVisibility(R.id.header_date_right, View.GONE)
        // Reset sticky visibility from DailyViewHandler
        DailyViewHandler.bindTransientMessage(views, stateManager, appWidgetId, callerTag = "PRECIPITATION")

        // Hide graph day zones (not used in precipitation mode)
        views.setViewVisibility(R.id.graph_day_zones, View.GONE)
        views.setViewVisibility(R.id.graph_night_rain_zones, View.GONE)

        // Set up zoom tap zones
        val zoom = stateManager.getZoomWindow(appWidgetId)
        val hourlyOffset = stateManager.getHourlyOffset(appWidgetId)
        setupZoomTapZones(context, views, appWidgetId, zoom, hourlyOffset)

        // Setup navigation buttons
        setupNavigationButtons(context, views, appWidgetId, stateManager)

        // Temperature header taps toggle back to DAILY view
        HeaderTapTargetHelper.bindToggleTemperatureHeader(context, views, appWidgetId)
        HeaderTapTargetHelper.bindPrecipitationHeader(context, views, appWidgetId)

        // Get current display source
        val displaySource = stateManager.getCurrentDisplaySource(appWidgetId)
        if (
            ApiSourceWarningHelper.checkAndRenderBlockingWarning(
                context = context,
                views = views,
                appWidgetId = appWidgetId,
                numRows = numRows,
                appLogDao = appLogDao,
                displaySource = displaySource,
                hasSelectedSourceData = hourlyForecasts.any { it.source == displaySource.id },
                callerTag = "PRECIP",
            )
        ) {
            appLogDao.log(WidgetPerfLogger.TAG_WIDGET_PAINT, "widget=$appWidgetId caller=PRECIPITATION origin=${origin.name} state=warning thread=${Thread.currentThread().name}")
            com.weatherwidget.widget.WidgetPushDispatcher.push(
                appWidgetManager = appWidgetManager,
                appWidgetId = appWidgetId,
                views = views,
                partialPush = false,
                caller = "PRECIPITATION_WARNING",
                appLogDao = appLogDao,
                origin = origin,
            )
            return
        }

        val header = bindPrecipHeader(
            context, views, appWidgetId, stateManager, hourlyForecasts, currentTempHourlyForecasts, centerTime,
            displaySource, precipProbability, lastObservedTemp, observedAt, dimensions, zoom,
        )
        val now = header.now
        val lat = header.lat
        val lon = header.lon
        val iconRes = header.iconRes
        val resolveMs = header.resolveMs

        // Use graph mode for 2+ rows, text mode for 1 row
        val rawRows = (dimensions.heightDp + 25).toFloat() / CELL_HEIGHT_DP
        val useGraph = rawRows >= 1.4f

        val graphTimings = if (useGraph) {
            // null: the degenerate no-hours case already pushed its view; nothing more to do.
            bindPrecipGraph(
                context, appWidgetManager, appWidgetId, views, stateManager, appLogDao, hourlyForecasts,
                displaySource, now, centerTime, numColumns, zoom, hourlyOffset, dimensions, lat, lon, iconRes,
                origin, partialPush, sourceMissingFromLoad,
                headerResult = header.headerResult,
                precipTextSizeDp = header.precipTextSizeDp,
            ) ?: return
        } else {
            views.setViewVisibility(R.id.sim_loop_touch_zone, View.GONE)
            views.setViewVisibility(R.id.radar_touch_zone, View.GONE)
            views.setViewVisibility(R.id.radar_strip_touch_zone, View.GONE)
            views.setViewVisibility(R.id.error_pill_touch_zone, View.GONE)
            views.setViewVisibility(R.id.text_container, View.VISIBLE)
            views.setViewVisibility(R.id.graph_view, View.GONE)
            views.setViewVisibility(R.id.graph_bottom_zone, View.GONE)
            views.setViewVisibility(R.id.graph_bottom_hour_zones, View.GONE)
            views.setViewVisibility(R.id.graph_bottom_reserved_space, View.VISIBLE)

            // Text mode: show precip percentages
            updatePrecipTextMode(views, hourlyForecasts, centerTime, numColumns, displaySource)
            PrecipGraphTimings.NONE
        }

        if (isIconWidth) {
            HeaderRemoteViewsBinder.hideIconWidthControls(views)
        }

        finishAndPush(
            appWidgetManager, views, appWidgetId, stateManager, appLogDao, origin, partialPush, dataWatermarkMs,
            handlerStartMs, startupToken, useGraph, resolveMs, graphTimings, hourlyForecasts.size,
        )
    }

    /** UI-only repaint gate: true (logged) when nothing changed, so no bitmap rebuild is due. */
    private suspend fun repaintUnchanged(
        context: Context,
        appWidgetId: Int,
        stateManager: WidgetStateManager,
        appLogDao: com.weatherwidget.data.local.AppLogDao,
        dimensions: WidgetDimensions,
        dataWatermarkMs: Long?,
        paintOwed: Boolean,
    ): Boolean {
        val zoom = stateManager.getZoomWindow(appWidgetId)
        val lastRender = stateManager.getLastGraphRender(appWidgetId)
        val bitmapDims = WidgetSizeCalculator.computeBitmapDimensions(context, dimensions.widthDp, dimensions.heightDp)
        val windowSpanMinutes = zoom.totalSpanHours * 60
        val gateDecision = GraphRepaintGate.shouldRebuildBitmap(
            displayedTemp = null,
            currentDisplayedTemp = null,
            lastRenderMs = lastRender?.renderMs ?: 0L,
            nowMs = SystemClock.elapsedRealtime(),
            windowSpanMinutes = windowSpanMinutes,
            bitmapWidthPx = bitmapDims.widthPx,
            lastWatermarkMs = lastRender?.dataWatermarkMs,
            currentWatermarkMs = dataWatermarkMs ?: ObservationWatermark.NONE,
            paintOwed = paintOwed,
        )
        if (!gateDecision.shouldRebuild) {
            appLogDao.log(
                WidgetPerfLogger.TAG_WIDGET_PAINT,
                "widget=$appWidgetId caller=PRECIPITATION state=skipped reason=${gateDecision.reason} thread=${Thread.currentThread().name}",
            )
            return true
        }
        return false
    }

    private class PrecipHeader(
        val now: LocalDateTime,
        val lat: Double,
        val lon: Double,
        val iconRes: Int,
        val resolveMs: Long,
        val headerResult: HourlyHeaderBinder.HeaderResult,
        val precipTextSizeDp: Float?,
    )

    /**
     * The header of [updateWidget]: current temp, icon, rain %, buttons and shortcuts. Split out
     * (2026-11-19; plans/261119-split-oversized-android-suspend-functions.md).
     */
    private suspend fun bindPrecipHeader(
        context: Context,
        views: RemoteViews,
        appWidgetId: Int,
        stateManager: WidgetStateManager,
        hourlyForecasts: List<HourlyForecastEntity>,
        currentTempHourlyForecasts: List<HourlyForecastEntity>,
        centerTime: LocalDateTime,
        displaySource: WeatherSource,
        precipProbability: Int?,
        lastObservedTemp: Float?,
        observedAt: Long?,
        dimensions: WidgetDimensions,
        zoom: com.weatherwidget.widget.ZoomWindow,
    ): PrecipHeader {
        val numColumns = dimensions.cols
        val numRows = dimensions.rows
        val isIconWidth = dimensions.isIconWidth
        // Set weather icon
        val now = LocalDateTime.now()
        // NaN, never a hardcoded coordinate: this is derived from the rows about to be drawn, so it
        // only fires when there are none. NaN degrades honestly downstream (sun shading falls back to
        // UNKNOWN_LOCATION, IDW distance weights drop out) instead of silently rendering Google HQ.
        val lat = hourlyForecasts.firstOrNull()?.locationLat ?: Double.NaN
        val lon = hourlyForecasts.firstOrNull()?.locationLon ?: Double.NaN

        views.setViewVisibility(R.id.current_temp_delta, View.GONE)
        views.setViewVisibility(R.id.current_temp_delta_label, View.GONE)

        val (currentTempResolution, resolveMs) =
            CurrentTempResolutionHelper.resolveTimed(
                now = now,
                displaySource = displaySource,
                hourlyForecasts = currentTempHourlyForecasts.ifEmpty { hourlyForecasts },
                lastObservedTemp = lastObservedTemp,
                observedAt = observedAt,
            )
        val currentTemp = currentTempResolution.displayTemp
        val headerFog = com.weatherwidget.widget.AndroidActiveFogLift.resolveHeaderState(
            context, lat, lon, displaySource,
            hourly = (currentTempHourlyForecasts + hourlyForecasts).map(HourlyForecastEntity::toHourlyForecast),
        )
        // Icon, temp and rain %: the shared header rule (desktop draws the same content).
        val content = HeaderContent.build(
            view = HeaderContent.View.PRECIPITATION,
            hourly = hourlyForecasts.map(HourlyForecastEntity::toHourlyForecast),
            displaySourceId = displaySource.id,
            dailyFallback = null,
            fallbackDailyPrecip = precipProbability,
            currentTemp = currentTemp,
            isStaleEstimate = currentTempResolution.isStaleEstimate,
            numColumns = numColumns,
            deltaFromYesterday = null,
            now = now,
            centerTime = centerTime,
            lat = lat,
            lon = lon,
            useCelsius = stateManager.useCelsius(),
            widthDp = dimensions.widthDp,
            rainNow = com.weatherwidget.widget.AndroidRainNow.level(context, lat, lon, displaySource, where = "precip"),
            rainLookaheadHours = stateManager.getHeaderRainLookaheadHours(),
            // From now, not the panned hour: the daily view's value (HeaderContent.nowRowsWindowMs).
            precipHourly = currentTempHourlyForecasts.map(HourlyForecastEntity::toHourlyForecast),
            activeFogLift = headerFog.lift,
            fogWord = context.getString(R.string.header_fog_word),
            fogStartWord = context.getString(R.string.source_compare_col_fog),
            observedDenseFog = headerFog.observedDenseActive,
            observedCloudCover = headerFog.observedCloudCover,
        )
        // Same line as the daily header and desktop's, so every view's header is checkable from logcat.
        Log.d(HeaderContent.LOG_TAG, "widget=$appWidgetId " + HeaderContent.logLine(displaySource.id, HeaderContent.View.PRECIPITATION, content))
        val iconRes = content.iconName?.let(WeatherIconMapper::fromIconName) ?: 0
        HeaderTapTargetHelper.bindWeatherIconHeader(
            context = context,
            views = views,
            appWidgetId = appWidgetId,
            isRainingNow = content.isRainingNow,
        )
        val sourceIndicator = content.sourceLabel
        val formattedTemp = content.tempText
        val headerPrecipProbability = content.precipProbability
        val isPrecipVisible = headerPrecipProbability != null
        val precipTextSizeDp = content.precipFontScale?.let { HeaderConstants.PRECIP_TEXT_BASE_SIZE_DP * it }

        // Current observations only while the graph shows some of today (:shared HeaderButtons).
        val headerButtons = HeaderButtons.hourly(
            observationsInView = HeaderButtons.hourlyObservationsInView(
                centre = centerTime,
                backHours = zoom.backHours,
                forwardHours = zoom.forwardHours,
                today = LocalDateTime.now().toLocalDate(),
            ),
            fullscreen = !isIconWidth,
        )

        val headerResult = HourlyHeaderBinder.bindHourlyHeader(
            context = context,
            views = views,
            appWidgetId = appWidgetId,
            view = "precip",
            iconRes = iconRes,
            formattedTemp = formattedTemp,
            isPrecipVisible = isPrecipVisible,
            headerPrecipProbability = headerPrecipProbability,
            precipTextSizeDp = precipTextSizeDp,
            widthDp = dimensions.widthDp,
            numRows = numRows,
            sourceIndicator = sourceIndicator,
            buttons = headerButtons,
            allApiSourceLabels = stateManager.getVisibleSourcesOrder().map {
                HeaderContent.sourceLabel(it.id)
            },
            dateText = content.dateText,
            fogLiftText = content.fogLiftText,
        )
        val headerScale = headerResult.headerScale
        val fit = headerResult.fit
        // Width only, never the source shown: a source tap must not resize the buttons.
        val buttonScale = HeaderWidthChecker.buttonScale(dimensions.widthDp, fit, context.resources.displayMetrics.density)

        setupHomeShortcut(context, views, appWidgetId, scale = buttonScale)
        if (!isIconWidth) {
            setupSettingsShortcut(context, views, appWidgetId)
        }
        setupComparisonShortcut(context, views, appWidgetId, centerTime, hourlyForecasts, displaySource, scale = buttonScale)
        setupCurrentObservationsShortcut(context, views, appWidgetId, scale = buttonScale)

        setupGraphSelectorShortcut(
            context = context,
            views = views,
            appWidgetId = appWidgetId,
            currentViewMode = com.weatherwidget.widget.ViewMode.PRECIPITATION,
            scale = buttonScale,
        )
        if (fit.fullscreenShown) {
            setupFullscreenShortcut(
                context = context,
                views = views,
                appWidgetId = appWidgetId,
                viewMode = com.weatherwidget.widget.ViewMode.PRECIPITATION,
                displaySource = displaySource,
                hourlyOffset = stateManager.getHourlyOffset(appWidgetId),
                zoomStage = zoom.stage,
                scale = buttonScale,
            )
        }

        // Setup API toggle (skipped at 1 icon wide — target is hidden)
        if (!isIconWidth) {
            setupApiToggle(context, views, appWidgetId, numRows, scale = headerScale)
        }

        positionCenterIcons(views, dimensions.widthDp, context.resources.displayMetrics.density, headerResult.measured, fit, headerResult.shown)
        return PrecipHeader(now, lat, lon, iconRes, resolveMs, headerResult, precipTextSizeDp)
    }

    /** The push, the repaint gate's render record, and WIDGET_RENDER_PERF of [updateWidget]. */
    private suspend fun finishAndPush(
        appWidgetManager: AppWidgetManager,
        views: RemoteViews,
        appWidgetId: Int,
        stateManager: WidgetStateManager,
        appLogDao: com.weatherwidget.data.local.AppLogDao,
        origin: com.weatherwidget.widget.WidgetPushDispatcher.Origin,
        partialPush: Boolean,
        dataWatermarkMs: Long?,
        handlerStartMs: Long,
        startupToken: String?,
        useGraph: Boolean,
        resolveMs: Long,
        graphTimings: PrecipGraphTimings,
        hourlyCount: Int,
    ) {
        appLogDao.log(WidgetPerfLogger.TAG_WIDGET_PAINT, "widget=$appWidgetId caller=PRECIPITATION origin=${origin.name} state=data push=${if (partialPush) "partial" else "full"} thread=${Thread.currentThread().name}")
        com.weatherwidget.widget.WidgetPushDispatcher.push(
            appWidgetManager = appWidgetManager,
            appWidgetId = appWidgetId,
            views = views,
            partialPush = partialPush,
            caller = "PRECIPITATION",
            appLogDao = appLogDao,
            origin = origin,
        )

        // Persist render metadata for the GraphRepaintGate on future uiOnly cycles.
        stateManager.setLastGraphRender(
            appWidgetId,
            com.weatherwidget.widget.WidgetStateManager.LastGraphRenderState(
                renderMs = SystemClock.elapsedRealtime(),
                displayedTemp = null,
                dataWatermarkMs = dataWatermarkMs
                    ?: stateManager.getLastGraphRender(appWidgetId)?.dataWatermarkMs,
            ),
        )
        val totalMs = SystemClock.elapsedRealtime() - handlerStartMs
        WidgetPerfLogger.logIfSlow(
            appLogDao = appLogDao,
            thresholdMs = WidgetPerfLogger.WIDGET_RENDER_SLOW_MS,
            totalMs = totalMs,
            appLogTag = WidgetPerfLogger.TAG_WIDGET_RENDER_PERF,
            message = WidgetPerfLogger.kv(
                "token" to startupToken,
                "widget" to appWidgetId,
                "view" to "PRECIPITATION",
                "useGraph" to useGraph,
                "resolveMs" to resolveMs,
                "buildHoursMs" to graphTimings.buildHoursMs,
                "renderMs" to graphTimings.renderMs,
                "hourlyCount" to hourlyCount,
                "graphHours" to graphTimings.graphHoursCount,
                "totalMs" to totalMs,
            ),
            debugTag = TAG,
        )
    }

    /** PRECIP_COVER_GAPS: hours in the window with no row, and the one gap-fill they may start. */
    private suspend fun logCoverGaps(
        context: Context,
        appWidgetId: Int,
        appLogDao: com.weatherwidget.data.local.AppLogDao,
        displaySource: WeatherSource,
        startHour: LocalDateTime,
        endHour: LocalDateTime,
        hourCount: Int,
        sourceMissingFromLoad: Boolean,
    ) {
        val totalWindowHours = java.time.temporal.ChronoUnit.HOURS.between(startHour, endHour).toInt() + 1
        val missingHours = (totalWindowHours - hourCount).coerceAtLeast(0)
        if (missingHours > 0) {
            appLogDao.log(
                "PRECIP_COVER_GAPS",
                "widget=$appWidgetId source=${displaySource.id} missing=$missingHours total=$totalWindowHours " +
                    "sourceMissingFromLoad=$sourceMissingFromLoad",
            )
            // The one gap-fill: only a fetch that can cover a day in view, that source alone.
            if (!sourceMissingFromLoad) {
                com.weatherwidget.widget.WidgetDayClickCoordinator.fillHourlyGaps(context, appWidgetId, "precip_gaps")
            }
        }
    }

    /** Radar and sim-loop pill tap zones over the drawn graph, and where each landed (or why not). */
    private suspend fun bindPillZones(
        context: Context,
        views: RemoteViews,
        appWidgetId: Int,
        appLogDao: com.weatherwidget.data.local.AppLogDao,
        dimensions: WidgetDimensions,
        bitmapDims: WidgetSizeCalculator.BitmapDimensions,
        simLoopLocation: Pair<Double, Double>?,
        pillsAvailability: com.weatherwidget.shared.graph.SimLoopPill.Availability,
        radarPill: android.graphics.RectF?,
        simLoopPill: android.graphics.RectF?,
        simLoopPlotBottom: Float,
    ) {
        val radarZone = SimLoopTouchTarget.apply(
            context = context,
            views = views,
            appWidgetId = appWidgetId,
            pillPx = radarPill,
            plotBottomPx = simLoopPlotBottom,
            bitmapWidthPx = bitmapDims.widthPx,
            bitmapHeightPx = bitmapDims.heightPx,
            widgetWidthDp = dimensions.widthDp,
            widgetHeightDp = dimensions.heightDp,
            location = simLoopLocation,
            target = com.weatherwidget.ui.RadarActivity::class.java,
            zoneId = R.id.radar_touch_zone,
            requestCode = WidgetRequestCodes.radar(appWidgetId),
        )
        val simLoopZone = SimLoopTouchTarget.apply(
            context = context,
            views = views,
            appWidgetId = appWidgetId,
            pillPx = simLoopPill,
            plotBottomPx = simLoopPlotBottom,
            bitmapWidthPx = bitmapDims.widthPx,
            bitmapHeightPx = bitmapDims.heightPx,
            widgetWidthDp = dimensions.widthDp,
            widgetHeightDp = dimensions.heightDp,
            location = simLoopLocation,
            target = com.weatherwidget.ui.OpenMeteoRainLoopActivity::class.java,
            avoidDp = radarZone,
        )
        appLogDao.log(
            "PrecipGraph",
            "RADAR_PILL zoneDp=${radarZone?.let { "${it.left.toInt()},${it.top.toInt()},${it.right.toInt()},${it.bottom.toInt()}" }} " +
                "reason=${when { !SimLoopTouchTarget.supported() -> "api<31"; !pillsAvailability.offerRadar -> "no_location"; radarPill == null -> "no_space"; else -> "placed" }}",
        )
        appLogDao.log(
            "PrecipGraph",
            "SIM_LOOP_PILL zoneDp=${simLoopZone?.let { "${it.left.toInt()},${it.top.toInt()},${it.right.toInt()},${it.bottom.toInt()}" }} " +
                "reason=${when { !SimLoopTouchTarget.supported() -> "api<31"; !pillsAvailability.offerSimLoop -> "no_location"; simLoopPill == null -> "no_space"; else -> "placed" }} map=open_meteo",
        )
    }

    /** What the graph branch reports to WIDGET_RENDER_PERF; zero when the text mode draws instead. */
    private data class PrecipGraphTimings(val buildHoursMs: Long, val renderMs: Long, val graphHoursCount: Int) {
        companion object {
            val NONE = PrecipGraphTimings(0L, 0L, 0)
        }
    }

    /**
     * The graph branch of [updateWidget], split out as [CloudCoverViewHandler.bindCloudGraph] was: a
     * ~490-line suspend function is the shape whose dex ART rejected on 2026-11-19
     * (plans/261119-split-oversized-android-suspend-functions.md). Returns null when the no-hours
     * case pushed its own view, so the caller stops exactly where the inline `return` did.
     */
    private suspend fun bindPrecipGraph(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        views: RemoteViews,
        stateManager: WidgetStateManager,
        appLogDao: com.weatherwidget.data.local.AppLogDao,
        hourlyForecasts: List<HourlyForecastEntity>,
        displaySource: WeatherSource,
        now: LocalDateTime,
        centerTime: LocalDateTime,
        numColumns: Int,
        zoom: com.weatherwidget.widget.ZoomWindow,
        hourlyOffset: Int,
        dimensions: WidgetDimensions,
        lat: Double,
        lon: Double,
        iconRes: Int,
        origin: com.weatherwidget.widget.WidgetPushDispatcher.Origin,
        partialPush: Boolean,
        sourceMissingFromLoad: Boolean,
        headerResult: HourlyHeaderBinder.HeaderResult,
        precipTextSizeDp: Float?,
    ): PrecipGraphTimings? {
        views.setViewVisibility(R.id.text_container, View.GONE)
        views.setViewVisibility(R.id.graph_view, View.VISIBLE)
        views.setViewVisibility(R.id.graph_day_zones, View.GONE)
        views.setViewVisibility(R.id.graph_interaction_container, View.VISIBLE)

        // Build precipitation hour data list (zero extra DB queries: reuse observations & radar frames).
        val buildHoursStartMs = SystemClock.elapsedRealtime()
        val (actualPrecipByHour, windowObservations) = loadActualPrecipAndObservationsForGraph(
            context = context,
            hourlyForecasts = hourlyForecasts,
            centerTime = centerTime,
            zoom = zoom,
            displaySource = displaySource,
        )
        val (radarByHour, windowRadarFrames) = loadRadarByHourAndFramesForGraph(context, lat, lon, centerTime, zoom)
        val hours = buildPrecipHourDataList(
            hourlyForecasts = hourlyForecasts,
            centerTime = centerTime,
            numColumns = numColumns,
            displaySource = displaySource,
            zoom = zoom,
            actualPrecipByHour = actualPrecipByHour,
            radarByHour = radarByHour,
        )
        val buildHoursMs = SystemClock.elapsedRealtime() - buildHoursStartMs
        val graphHoursCount = hours.size

        val (startHour, endHour) = computePrecipGraphWindow(centerTime, zoom)
        logCoverGaps(context, appWidgetId, appLogDao, displaySource, startHour, endHour, hours.size, sourceMissingFromLoad)

        // A view of future hours the source has no data for: say so on the graph rather than
        // keep the previous bitmap below (HourlyEmptyNoticeRenderer).
        val emptyNotice = com.weatherwidget.widget.HourlyEmptyNoticeRenderer.message(
            context, stateManager, appWidgetId, hourlyForecasts, displaySource.id,
            com.weatherwidget.shared.util.HourSpan(startHour, endHour), now, lat, lon,
        )

        if (hours.isEmpty() && hourlyForecasts.isNotEmpty() && emptyNotice == null) {
            Log.w(TAG, "buildPrecipHourDataList returned empty despite ${hourlyForecasts.size} hourly rows — " +
                "centerTime=$centerTime zoom=$zoom offset=$hourlyOffset, skipping bitmap update")
            com.weatherwidget.widget.WidgetPushDispatcher.push(
                appWidgetManager = appWidgetManager,
                appWidgetId = appWidgetId,
                views = views,
                partialPush = partialPush,
                caller = "PRECIPITATION_DEGENERATE",
                appLogDao = appLogDao,
                origin = origin,
            )
            return null
        }

        val bitmapDims = WidgetSizeCalculator.computeBitmapDimensions(context, dimensions.widthDp, dimensions.heightDp)
        val headerBandBottomPx = HourlyHeaderBinder.headerBandBottomPx(
            context = context,
            result = headerResult,
            precipTextSizeDp = precipTextSizeDp,
            bitmapScale = bitmapDims.bitmapScale,
        )

        // Render precipitation graph
        val isNarrow = zoom.stage == com.weatherwidget.widget.ZoomStage.NARROW
        val hourLabelSpacingDp = if (isNarrow) 18f else 28f
        val rainAmountWindowHours = hours.size
        // WIDE: split rain into wettest day (8a-8p) + wettest night (8p-8a) regions with a divider.
        // NARROW: per-hour Pred/Act for the first few hours where rain exists.
        val rainLabelMode = if (isNarrow) {
            com.weatherwidget.shared.graph.RainPeriodSelection.Mode.PER_HOUR
        } else {
            com.weatherwidget.shared.graph.RainPeriodSelection.Mode.DAY_NIGHT
        }
        val renderStartMs = SystemClock.elapsedRealtime()
        val renderLogs = mutableListOf<String>()
        val simLoopLocation = stateManager.getWidgetLocation(appWidgetId)
        val pillsAvailability = com.weatherwidget.shared.graph.SimLoopPill.availability(
            hasLocation = simLoopLocation != null,
            platformSupported = SimLoopTouchTarget.supported(),
        )
        var simLoopPill: android.graphics.RectF? = null
        var radarPill: android.graphics.RectF? = null
        var simLoopPlotBottom = 0f
        var radarMarks: List<com.weatherwidget.shared.graph.RadarTicks.Tick> = emptyList()
        var radarMarksBottom = 0f
        var pastShowers: List<com.weatherwidget.shared.radar.ObservedRainTimeline.ShowerSpan> = emptyList()
        val bitmap = PrecipitationGraphRenderer.renderGraph(
            context = context,
            hours = hours,
            widthPx = bitmapDims.widthPx,
            heightPx = bitmapDims.heightPx,
            currentTime = now,
            bitmapScale = bitmapDims.bitmapScale,
            hourLabelSpacingDp = hourLabelSpacingDp,
            rainAmountWindowHours = rainAmountWindowHours,
            rainLabelMode = rainLabelMode,
            numColumns = numColumns,
            job = coroutineContext[Job],
            onDebugLog = { renderLogs.add(it) },
            showErrorWatermark = stateManager.viewWatermark(displaySource, ForecastProduct.HOURLY).show,
            errorSourceLabel = displaySource.displayName,
            errorCode = stateManager.viewWatermark(displaySource, ForecastProduct.HOURLY).errorCode,
            errorFailureTimeMs = stateManager.viewWatermark(displaySource, ForecastProduct.HOURLY).failureTimeMs,
            errorRetryAtMs = stateManager.viewWatermark(displaySource, ForecastProduct.HOURLY).retryAtMs,
            errorBannerSinceMs = stateManager.viewWatermark(displaySource, ForecastProduct.HOURLY).bannerSinceMs,
            simLoopLabel = context.getString(R.string.sim_loop_button).takeIf { pillsAvailability.offerSimLoop },
            radarLabel = context.getString(R.string.radar_button).takeIf { pillsAvailability.offerRadar },
            onPillsPlaced = { radar, simLoop, plotBottom ->
                radarPill = radar
                simLoopPill = simLoop
                simLoopPlotBottom = plotBottom
            },
            onRadarMarksPlaced = { marks, plotBottom ->
                radarMarks = marks
                radarMarksBottom = plotBottom
            },
            onPastShowersPlaced = { showers, _, _, plotBottom ->
                pastShowers = showers
                radarMarksBottom = plotBottom
            },
            observations = windowObservations,
            radarFrames = windowRadarFrames,
            nowcastSlots = nowcastBandSlots(context, lat, lon, displaySource),
            headerBandBottomPx = headerBandBottomPx,
        )
        emptyNotice?.let {
            com.weatherwidget.widget.HourlyEmptyNoticeRenderer.draw(
                bitmap, it, context.resources.displayMetrics.density * bitmapDims.bitmapScale,
            )
        }
        renderLogs.forEach { appLogDao.log("PrecipGraph", it) }
        val renderMs = SystemClock.elapsedRealtime() - renderStartMs
        views.setImageViewBitmap(R.id.graph_view, bitmap)
        val radarDetail = RadarStripTouchTarget.apply(
            context, views, appWidgetId, radarMarks, radarMarksBottom,
            bitmapDims.widthPx, bitmapDims.heightPx, dimensions.widthDp, dimensions.heightDp,
            showers = pastShowers,
        )
        if (radarDetail != null) Log.v(TAG, "radar strip zone: marks=${radarMarks.size} detail=\"$radarDetail\"")

        // Body zones always zoom; bottom-row zones use icon-dependent routing
        val hourIcons = hours.map { it.iconRes }
        val (drawnAxis, tapNowMs) = com.weatherwidget.shared.graph.DrawnTimeAxis.resolveForCenter(
            first = hours.firstOrNull()?.dateTime,
            last = hours.lastOrNull()?.dateTime,
            centerTime = centerTime,
            hourlyOffset = hourlyOffset,
            zoom = zoom,
        )
        setupZoomTapZones(context, views, appWidgetId, zoom, hourlyOffset, drawnAxis = drawnAxis, nowMs = tapNowMs)
        HourlyBottomZoneHelper.setup(
            context = context,
            views = views,
            appWidgetId = appWidgetId,
            hourIconResources = hourIcons,
            currentViewMode = com.weatherwidget.widget.ViewMode.PRECIPITATION,
            zoom = zoom,
            hourlyOffset = hourlyOffset,
            drawnAxis = drawnAxis,
            nowMs = tapNowMs,
        )
        ErrorPillTouchTargetHelper.setupErrorPillTouchTarget(
            context = context,
            views = views,
            appWidgetId = appWidgetId,
            showErrorWatermark = stateManager.viewWatermark(displaySource, ForecastProduct.HOURLY).show,
            errorCode = stateManager.viewWatermark(displaySource, ForecastProduct.HOURLY).errorCode,
            bannerSinceMs = stateManager.viewWatermark(displaySource, ForecastProduct.HOURLY).bannerSinceMs,
            sourceId = displaySource.id,
            product = ForecastProduct.HOURLY,
        )

        bindPillZones(
            context, views, appWidgetId, appLogDao, dimensions, bitmapDims, simLoopLocation, pillsAvailability,
            radarPill, simLoopPill, simLoopPlotBottom,
        )
        return PrecipGraphTimings(buildHoursMs, renderMs, graphHoursCount)
    }

    @androidx.annotation.VisibleForTesting
    internal fun buildPrecipHourDataList(
        hourlyForecasts: List<HourlyForecastEntity>,
        centerTime: LocalDateTime,
        numColumns: Int,
        displaySource: WeatherSource,
        zoom: com.weatherwidget.widget.ZoomWindow = com.weatherwidget.widget.ZoomStage.WIDE.window(),
        actualPrecipByHour: Map<LocalDateTime, Float> = emptyMap(),
        now: LocalDateTime = LocalDateTime.now(),
        /** What radar saw per hour (shared RadarRain.hourly), as desktop's buildRainHours. */
        radarByHour: Map<LocalDateTime, com.weatherwidget.shared.radar.RadarRain.Summary> = emptyMap(),
    ): List<PrecipitationGraphRenderer.PrecipHourData> {
        val hours = mutableListOf<PrecipitationGraphRenderer.PrecipHourData>()
        // NaN, never a hardcoded coordinate: derived from the rows about to be drawn, so it only
        // fires when there are none. Sun shading degrades to UNKNOWN_LOCATION downstream.
        val lat = hourlyForecasts.firstOrNull()?.locationLat ?: Double.NaN
        val lon = hourlyForecasts.firstOrNull()?.locationLon ?: Double.NaN

        val forecastsByTime =
            hourlyForecasts.groupBy { it.dateTime }
                .mapValues { entry ->
                    entry.value.find { it.source == displaySource.id }
                }

        val (startHour, endHour) = computePrecipGraphWindow(centerTime, zoom)

        // Narrow widgets widen the marker cadence to fit the inline footer groups: WIDE 6h vs 4h,
        // and NARROW every other hour once its span is widened past 6h. Wide widgets keep the
        // default at both zooms. Matches the temperature graph.
        val labelInterval = com.weatherwidget.shared.graph.HourlyZoomRules.footerLabelInterval(
            zoom,
            narrowWidget = com.weatherwidget.widget.HourlyFooterRenderer.isNarrowWidget(numColumns),
        )
        val zoneId = ZoneId.systemDefault()

        // End-INCLUSIVE, same as the temperature graph's shared ActualTemperatureSeriesBuilder: an
        // n-hour window spans start..start+n and needs n+1 marks, or the drawn axis is an hour
        // narrower than the Hourly Zoom setting promises.
        val drawnHours = generateSequence(startHour) { it.plusHours(1) }
            .takeWhile { !it.isAfter(endHour) }
            .map { it.atZone(zoneId).toInstant().toEpochMilli() }
            .filter { forecastsByTime[it] != null }
            .toList()
        // Footer labels: `:shared` HourlyFooterLabels over the hours drawn (the window's first hour then
        // every labelInterval hours, anchored at startHour so a missing first forecast shifts nothing;
        // or one date per day on multi-day windows), as the temperature and cloud graphs and desktop.
        val dateMode = com.weatherwidget.shared.graph.HourlyZoomRules.isDateMode(zoom.totalSpanHours)
        val labelledMillis = com.weatherwidget.shared.graph.HourlyFooterLabels.labelledTimes(
            drawnHours, startHour.atZone(zoneId).toInstant().toEpochMilli(), zoom.totalSpanHours, labelInterval, zoneId,
        )

        var currentHour = startHour
        while (!currentHour.isAfter(endHour)) {
            val hourMs = currentHour.atZone(zoneId).toInstant().toEpochMilli()
            val forecast = forecastsByTime[hourMs]

            if (forecast != null) {
                val p = HourlyGraphViewCommon.resolveHourPresentation(
                    currentHour, forecast, now, lat, lon,
                    hourMs = hourMs, dateMode = dateMode, labelledMillis = labelledMillis,
                )
                hours.add(
                    PrecipitationGraphRenderer.PrecipHourData(
                        dateTime = currentHour,
                        precipProbability = forecast.precipProbability ?: 0,
                        label = p.label,
                        iconRes = p.iconRes,
                        isNight = p.isNight,
                        isTwilight = p.isTwilight,
                        isSunBoundary = p.isSunBoundary,
                        isSunny = p.isSunny,
                        isRainy = p.isRainy,
                        isMixed = p.isMixed,
                        isCurrentHour = p.isCurrentHour,
                        showLabel = p.showLabel,
                        isDateLabel = p.isDateLabel,
                        precipAmountMm = forecast.precipAmountMm,
                        actualPrecipAmountMm = com.weatherwidget.shared.actuals.ObservedPrecip.elapsedHourAmount(
                            currentHour, now, actualPrecipByHour,
                        ),
                        radar = radarByHour[currentHour],
                        isStaleForecast = com.weatherwidget.shared.graph.StaleForecastSpans.isStale(
                            // The rain's own fetch: it may predate the row's (plans/261113-rain-no-hindcast-any-prior.md).
                            hourMs, forecast.rainCurrentAt, now.atZone(zoneId).toInstant().toEpochMilli(),
                        ),
                    ),
                )
            }

            currentHour = currentHour.plusHours(1)
        }

        return hours
    }

    @androidx.annotation.VisibleForTesting
    internal fun computePrecipGraphWindow(
        centerTime: LocalDateTime,
        zoom: com.weatherwidget.widget.ZoomWindow,
    ): Pair<LocalDateTime, LocalDateTime> {
        val (start, end) = com.weatherwidget.shared.util.WeatherTimeUtils.hourWindow(centerTime, zoom.backHours, zoom.forwardHours)
        return start to end
    }

    /** Open-Meteo's 15-minute nowcast for the band; empty unless Open-Meteo is displayed with native coverage. */
    private fun nowcastBandSlots(
        context: Context,
        lat: Double,
        lon: Double,
        displaySource: WeatherSource,
    ): List<com.weatherwidget.shared.nowcast.NowcastSlot> {
        if (lat.isNaN() || lon.isNaN()) return emptyList()
        val nowMs = System.currentTimeMillis()
        val series = com.weatherwidget.shared.nowcast.NowcastDisplay.series(
            com.weatherwidget.widget.AndroidNowcast.store(context), lat, lon, displaySource.id, nowMs,
        )
        return com.weatherwidget.shared.nowcast.NowcastDisplay.bandSlots(series, nowMs)
    }

    private suspend fun loadActualPrecipAndObservationsForGraph(
        context: Context,
        hourlyForecasts: List<HourlyForecastEntity>,
        centerTime: LocalDateTime,
        zoom: com.weatherwidget.widget.ZoomWindow,
        displaySource: WeatherSource,
    ): Pair<Map<LocalDateTime, Float>, List<com.weatherwidget.data.model.ObservationReading>> {
        if (hourlyForecasts.isEmpty()) return emptyMap<LocalDateTime, Float>() to emptyList()
        val (startHour, endHour) = computePrecipGraphWindow(centerTime, zoom)
        val now = LocalDateTime.now()
        if (!startHour.isBefore(now)) return emptyMap<LocalDateTime, Float>() to emptyList()

        val zoneId = ZoneId.systemDefault()
        val queryStartMs = startHour.atZone(zoneId).toInstant().toEpochMilli()
        val queryEndHour = minOf(endHour.plusHours(1), now.plusHours(1))
        val queryEndMs = queryEndHour.atZone(zoneId).toInstant().toEpochMilli()
        if (queryEndMs <= queryStartMs) return emptyMap<LocalDateTime, Float>() to emptyList()

        val lat = hourlyForecasts.first().locationLat
        val lon = hourlyForecasts.first().locationLon
        val nowPlusOneHourMs = now.plusHours(1).atZone(zoneId).toInstant().toEpochMilli()
        val obsQueryStartMs = queryStartMs - com.weatherwidget.shared.actuals.ObservedPrecip.GAUGE_QC_CONTEXT_MS
        val obsQueryEndMs = minOf(
            queryEndMs + com.weatherwidget.shared.actuals.ObservedPrecip.GAUGE_QC_CONTEXT_MS,
            nowPlusOneHourMs,
        )
        val observations = WeatherDatabase.getDatabase(context).observationDao()
            .getObservationsInRange(obsQueryStartMs, obsQueryEndMs, lat, lon, apis = null)
        val archived = WeatherDatabase.getDatabase(context).hourlyActualDao()
            .getInRange(queryStartMs, queryEndMs, lat, lon, displaySource.id)
            .map { it.toHourlyActual() }
        val actualPrecipByHour = com.weatherwidget.data.model.HourlyActualsHistory.merge(
            buildActualPrecipByHour(observations, displaySource, zoneId),
            com.weatherwidget.data.model.HourlyActualsHistory.rainByHour(archived, zoneId),
        )
        if (actualPrecipByHour.isNotEmpty()) {
            Log.d(
                TAG,
                "loadActualPrecipAndObservationsForGraph: source=${displaySource.id} " +
                    "window=$startHour..$endHour actualHours=${actualPrecipByHour.size}",
            )
        }
        return actualPrecipByHour to observations.map { it.toReading() }
    }

    /** Wet radar frames over the graph window, both per-hour summaries and raw rows. */
    private suspend fun loadRadarByHourAndFramesForGraph(
        context: Context,
        lat: Double,
        lon: Double,
        centerTime: LocalDateTime,
        zoom: com.weatherwidget.widget.ZoomWindow,
    ): Pair<Map<LocalDateTime, com.weatherwidget.shared.radar.RadarRain.Summary>, List<com.weatherwidget.shared.radar.RadarFrameRow>> {
        if (lat.isNaN() || lon.isNaN()) return emptyMap<LocalDateTime, com.weatherwidget.shared.radar.RadarRain.Summary>() to emptyList()
        val (startHour, endHour) = computePrecipGraphWindow(centerTime, zoom)
        val zoneId = ZoneId.systemDefault()
        val frames = WeatherDatabase.getDatabase(context).radarFrameDao().getWetInRange(
            lat, lon,
            startHour.atZone(zoneId).toInstant().toEpochMilli(),
            endHour.plusHours(1).atZone(zoneId).toInstant().toEpochMilli(),
        ).map { it.toRow() }
        val byHour = com.weatherwidget.shared.radar.RadarRain.hourly(frames, zoneId)
        if (byHour.isNotEmpty()) Log.v(TAG, "loadRadarByHourAndFramesForGraph: window=$startHour..$endHour radarHours=${byHour.size}")
        return byHour to frames
    }

    @androidx.annotation.VisibleForTesting
    internal fun buildActualPrecipByHour(
        observations: List<ObservationEntity>,
        displaySource: WeatherSource,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Map<LocalDateTime, Float> =
        // One amount per hour for the site: stations are combined, not added (ObservedPrecip).
        com.weatherwidget.shared.actuals.ObservedPrecip.byHour(
            // The display source's rain provider, as the daily actual reads it.
            com.weatherwidget.shared.actuals.ObservedPrecip.rowsForActualsOf(
                observations.map { it.toReading() },
                displaySource,
            ),
            zoneId,
        )

    private fun updatePrecipTextMode(
        views: RemoteViews,
        hourlyForecasts: List<HourlyForecastEntity>,
        centerTime: LocalDateTime,
        numColumns: Int,
        displaySource: WeatherSource,
    ) {
        HourlyGraphViewCommon.bindHourlyTextMode(
            views, hourlyForecasts, centerTime, numColumns, displaySource,
        ) { forecast -> if (forecast != null) "${forecast.precipProbability ?: 0}%" else "--%" }
    }
}
