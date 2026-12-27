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
import com.weatherwidget.data.local.toHourlyForecast
import com.weatherwidget.shared.util.HeaderButtons
import com.weatherwidget.shared.util.HeaderContent
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.util.HourLabelFormatter
import com.weatherwidget.util.WeatherIconMapper
import com.weatherwidget.widget.CloudCoverGraphRenderer
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.local.log
import com.weatherwidget.shared.graph.CloudActualSeries
import com.weatherwidget.shared.graph.CloudSeriesBuilder
import com.weatherwidget.shared.graph.DominantStationLabel
import com.weatherwidget.shared.util.ViewingRefreshPolicy
import com.weatherwidget.data.repository.FetchMetadata
import com.weatherwidget.widget.DataFreshness
import com.weatherwidget.widget.WidgetActions
import com.weatherwidget.widget.WidgetInteractionReceiver
import com.weatherwidget.widget.WidgetPerfLogger
import com.weatherwidget.widget.WidgetStateManager
import com.weatherwidget.widget.GraphRepaintGate
import com.weatherwidget.widget.ObservationWatermark
import kotlinx.coroutines.Job
import kotlin.coroutines.coroutineContext
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import com.weatherwidget.shared.observations.ActualsProviderResolver

/**
 * Handler for the cloud cover view mode.
 */
object CloudCoverViewHandler {
    private const val TAG = "CloudCoverViewHandler"
    private const val CELL_HEIGHT_DP = 90

    @androidx.annotation.VisibleForTesting
    internal fun localizedActualsSourceLabel(
        context: Context,
        sourceName: String?,
    ): DominantStationLabel.LabelText? {
        val name = sourceName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return DominantStationLabel.plainLabelText(
            context.getString(R.string.actual_cloud_cover_data_from, name),
        )
    }

    /**
     * Resolves the borrowed-actuals cloud cover annotation for both the home-screen widget and
     * `FullscreenWidgetActivity`, keyed on whether the observed curve is actually drawn.
     */
    internal fun resolveActualsSourceLabel(
        context: Context,
        displaySource: WeatherSource,
        drawsActuals: Boolean,
    ): DominantStationLabel.LabelText? {
        if (!com.weatherwidget.shared.observations.ActualsProviderResolver.showsBorrowedLabel(displaySource, drawsActuals = drawsActuals)) {
            return null
        }
        val actualsProviderId = com.weatherwidget.shared.observations.ActualsProviderResolver.providerIdFor(displaySource)
        val provider = WeatherSource.fromId(actualsProviderId)
        return localizedActualsSourceLabel(context, provider.displayName)
    }

    /**
     * Look up the most likely upstream reason for missing cloud cover data by checking
     * recent app_logs entries written by NwsForecastMapper. Returns a short human phrase
     * suitable for display in the graph diagnostic, or null if no recent matching event.
     */
    private suspend fun resolveMissingDataReason(
        context: Context,
        appLogDao: com.weatherwidget.data.local.AppLogDao,
        lookbackMs: Long = 4 * 60 * 60 * 1000L,
    ): String? {
        val cutoff = System.currentTimeMillis() - lookbackMs
        val gridFail = appLogDao.getLogsByTag("NWS_GRIDPOINTS_FAIL", limit = 1).firstOrNull()
        if (gridFail != null && gridFail.timestamp >= cutoff) {
            return context.getString(R.string.cloud_reason_gridpoints_failed)
        }
        val skyEmpty = appLogDao.getLogsByTag("NWS_SKYCOVER_EMPTY", limit = 1).firstOrNull()
        if (skyEmpty != null && skyEmpty.timestamp >= cutoff) {
            return context.getString(R.string.cloud_reason_skycover_unavailable)
        }
        return null
    }

    /**
     * Build the set of epoch-ms keys for every hour in the visible cloud cover window
     * around [centerTime] given the current [zoom]. Used to count how many hours in the
     * window have cloud cover data, so the renderer can flag missing data honestly
     * without silently switching weather sources.
     */
    @androidx.annotation.VisibleForTesting
    internal fun buildWindowHourKeys(
        centerTime: LocalDateTime,
        zoom: com.weatherwidget.widget.ZoomWindow,
    ): Set<Long> {
        val (startHour, endHour) = com.weatherwidget.shared.util.WeatherTimeUtils.hourWindow(centerTime, zoom.backHours, zoom.forwardHours)
        val zoneId = ZoneId.systemDefault()
        return buildSet {
            var currentHour = startHour
            // End-inclusive, matching the hours buildCloudHourDataList actually draws — otherwise
            // this under-counts the window by one hour and the missing-data flag lies about it.
            while (!currentHour.isAfter(endHour)) {
                add(currentHour.atZone(zoneId).toInstant().toEpochMilli())
                currentHour = currentHour.plusHours(1)
            }
        }
    }

    suspend fun updateWidget(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        hourlyForecasts: List<HourlyForecastEntity>,
        // The header's hourly around NOW (the graph's window may be panned away from it).
        currentTempHourlyForecasts: List<HourlyForecastEntity> = emptyList(),
        centerTime: LocalDateTime,
        displaySource: WeatherSource,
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
        // True when the caller's row set held data for OTHER sources but none for this one — a stale
        // source snapshot in the loader, not a real data gap (see HOURLY_SOURCE_MISS). The window
        // then reads as 100% missing, so the gap detector must NOT spend an API round-trip on it;
        // the API has nothing we don't already hold and the next paint heals it.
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

        val sourceRows = hourlyForecasts.count { it.source == displaySource.id }
        val sourceRowsWithCloudCover = hourlyForecasts.count { it.source == displaySource.id && it.cloudCover != null }
        Log.d(
            TAG,
            "updateWidget: widgetId=$appWidgetId, cols=$numColumns, rows=$numRows, hourlyCount=${hourlyForecasts.size}, " +
                "source=$displaySource sourceRows=$sourceRows sourceRowsWithCloudCover=$sourceRowsWithCloudCover",
        )

        views.setViewVisibility(R.id.header_date_center, View.GONE)
        views.setViewVisibility(R.id.header_date_right, View.GONE)
        // Reset sticky visibility from DailyViewHandler
        DailyViewHandler.bindTransientMessage(views, stateManager, appWidgetId, callerTag = "CLOUD_COVER")

        views.setViewVisibility(R.id.graph_day_zones, View.GONE)
        views.setViewVisibility(R.id.graph_night_rain_zones, View.GONE)

        val zoom = stateManager.getZoomWindow(appWidgetId)
        val hourlyOffset = stateManager.getHourlyOffset(appWidgetId)
        val windowHourKeys = buildWindowHourKeys(centerTime, zoom)
        val effectiveDisplaySource = displaySource
        setupZoomTapZones(context, views, appWidgetId, zoom, hourlyOffset)

        setupNavigationButtons(context, views, appWidgetId, stateManager)

        // Temperature header taps toggle back to DAILY view
        HeaderTapTargetHelper.bindToggleTemperatureHeader(context, views, appWidgetId)
        HeaderTapTargetHelper.bindPrecipitationHeader(context, views, appWidgetId)

        if (
            ApiSourceWarningHelper.checkAndRenderBlockingWarning(
                context = context,
                views = views,
                appWidgetId = appWidgetId,
                numRows = numRows,
                appLogDao = appLogDao,
                displaySource = displaySource,
                hasSelectedSourceData = hourlyForecasts.any { it.source == displaySource.id },
                callerTag = "CLOUD",
            )
        ) {
            appLogDao.log(WidgetPerfLogger.TAG_WIDGET_PAINT, "widget=$appWidgetId caller=CLOUD_COVER origin=${origin.name} state=warning thread=${Thread.currentThread().name}")
            com.weatherwidget.widget.WidgetPushDispatcher.push(
                appWidgetManager = appWidgetManager,
                appWidgetId = appWidgetId,
                views = views,
                partialPush = false,
                caller = "CLOUD_COVER_WARNING",
                appLogDao = appLogDao,
                origin = origin,
            )
            return
        }


        val header = bindCloudHeader(
            context, views, appWidgetId, stateManager, hourlyForecasts, currentTempHourlyForecasts, centerTime,
            displaySource, precipProbability, lastObservedTemp, observedAt, dimensions, zoom,
        )
        val now = header.now
        val lat = header.lat
        val lon = header.lon
        val resolveMs = header.resolveMs

        val rawRows = (dimensions.heightDp + 25).toFloat() / CELL_HEIGHT_DP
        val useGraph = rawRows >= 1.4f

        val graphTimings = if (useGraph) {
            bindCloudGraph(
                context, views, appWidgetId, stateManager, appLogDao, hourlyForecasts, windowHourKeys,
                effectiveDisplaySource, repository, now, centerTime, numColumns, zoom, hourlyOffset,
                dimensions, lat, lon, sourceMissingFromLoad,
            )
        } else {
            views.setViewVisibility(R.id.error_pill_touch_zone, View.GONE)
            views.setViewVisibility(R.id.text_container, View.VISIBLE)
            views.setViewVisibility(R.id.graph_view, View.GONE)
            views.setViewVisibility(R.id.graph_hour_zones, View.GONE)
            views.setViewVisibility(R.id.graph_body_tap_zone, View.GONE)
            views.setViewVisibility(R.id.graph_bottom_zone, View.GONE)
            views.setViewVisibility(R.id.graph_bottom_hour_zones, View.GONE)
            views.setViewVisibility(R.id.graph_bottom_reserved_space, View.VISIBLE)
            updateCloudTextMode(views, hourlyForecasts, centerTime, numColumns, effectiveDisplaySource)
            CloudGraphTimings.NONE
        }

        if (isIconWidth) {
            HeaderRemoteViewsBinder.hideIconWidthControls(views)
        }

        finishAndPush(
            appWidgetManager, views, appWidgetId, stateManager, appLogDao, origin, partialPush, dataWatermarkMs,
            handlerStartMs, startupToken, useGraph, resolveMs, graphTimings, hourlyForecasts.size, displaySource,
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
                "widget=$appWidgetId caller=CLOUD_COVER state=skipped reason=${gateDecision.reason} thread=${Thread.currentThread().name}",
            )
            return true
        }
        return false
    }

    private class CloudHeader(val now: LocalDateTime, val lat: Double, val lon: Double, val resolveMs: Long)

    /**
     * The header of [updateWidget]: current temp, icon, rain %, buttons and shortcuts. Split out
     * (2026-11-19) after this method's dex was rejected by ART once
     * (plans/261119-split-oversized-android-suspend-functions.md).
     */
    private suspend fun bindCloudHeader(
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
    ): CloudHeader {
        val numColumns = dimensions.cols
        val numRows = dimensions.rows
        val isIconWidth = dimensions.isIconWidth
        val effectiveDisplaySource = displaySource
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
                displaySource = effectiveDisplaySource,
                hourlyForecasts = currentTempHourlyForecasts.ifEmpty { hourlyForecasts },
                lastObservedTemp = lastObservedTemp,
                observedAt = observedAt,
            )
        val currentTemp = currentTempResolution.displayTemp
        val headerFog = com.weatherwidget.widget.AndroidActiveFogLift.resolveHeaderState(
            context, lat, lon, effectiveDisplaySource,
            hourly = (currentTempHourlyForecasts + hourlyForecasts).map(HourlyForecastEntity::toHourlyForecast),
        )
        // Icon, temp and rain %: the shared header rule (desktop draws the same content).
        val content = HeaderContent.build(
            view = HeaderContent.View.CLOUD_COVER,
            hourly = hourlyForecasts.map(HourlyForecastEntity::toHourlyForecast),
            displaySourceId = effectiveDisplaySource.id,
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
            rainNow = com.weatherwidget.widget.AndroidRainNow.level(context, lat, lon, effectiveDisplaySource, where = "cloud"),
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
        Log.d(HeaderContent.LOG_TAG, "widget=$appWidgetId " + HeaderContent.logLine(effectiveDisplaySource.id, HeaderContent.View.CLOUD_COVER, content))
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
            view = "cloud",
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
            currentViewMode = com.weatherwidget.widget.ViewMode.CLOUD_COVER,
            scale = buttonScale,
        )
        if (fit.fullscreenShown) {
            setupFullscreenShortcut(
                context = context,
                views = views,
                appWidgetId = appWidgetId,
                viewMode = com.weatherwidget.widget.ViewMode.CLOUD_COVER,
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
        return CloudHeader(now, lat, lon, resolveMs)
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
        graphTimings: CloudGraphTimings,
        hourlyCount: Int,
        displaySource: WeatherSource,
    ) {
        appLogDao.log(WidgetPerfLogger.TAG_WIDGET_PAINT, "widget=$appWidgetId caller=CLOUD_COVER origin=${origin.name} state=data push=${if (partialPush) "partial" else "full"} thread=${Thread.currentThread().name}")
        com.weatherwidget.widget.WidgetPushDispatcher.push(
            appWidgetManager = appWidgetManager,
            appWidgetId = appWidgetId,
            views = views,
            partialPush = partialPush,
            caller = "CLOUD_COVER",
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
                "view" to "CLOUD_COVER",
                "useGraph" to useGraph,
                "resolveMs" to resolveMs,
                "buildHoursMs" to graphTimings.buildHoursMs,
                "renderMs" to graphTimings.renderMs,
                "hourlyCount" to hourlyCount,
                "source" to displaySource.id,
                "totalMs" to totalMs,
            ),
            debugTag = TAG,
        )
    }

    /** Timings the graph branch reports to WIDGET_RENDER_PERF; zero when the text mode draws instead. */
    private data class CloudGraphTimings(val buildHoursMs: Long, val renderMs: Long) {
        companion object {
            val NONE = CloudGraphTimings(0L, 0L)
        }
    }

    /**
     * The graph branch of [updateWidget]: load the cloud series, run the repair probes, render the
     * bitmap and bind its touch zones. Split out (2026-11-19) because the single ~500-line suspend
     * function produced dex that ART rejects (VerifyError: a `long` spill — then `var buildHoursMs`
     * — read from a register holding a 32-bit zero on one path). Keeping the coroutine state small
     * here keeps the code generator on its well-trodden path. Check with
     * `adb shell cmd package compile -m verify -f com.weatherwidget` (dex2oat logs "Verification error").
     */
    private suspend fun bindCloudGraph(
        context: Context,
        views: RemoteViews,
        appWidgetId: Int,
        stateManager: WidgetStateManager,
        appLogDao: com.weatherwidget.data.local.AppLogDao,
        hourlyForecasts: List<HourlyForecastEntity>,
        windowHourKeys: Set<Long>,
        effectiveDisplaySource: WeatherSource,
        repository: com.weatherwidget.data.repository.WeatherRepository?,
        now: LocalDateTime,
        centerTime: LocalDateTime,
        numColumns: Int,
        zoom: com.weatherwidget.widget.ZoomWindow,
        hourlyOffset: Int,
        dimensions: WidgetDimensions,
        lat: Double,
        lon: Double,
        sourceMissingFromLoad: Boolean,
    ): CloudGraphTimings {
        views.setViewVisibility(R.id.text_container, View.GONE)
        views.setViewVisibility(R.id.graph_view, View.VISIBLE)
        views.setViewVisibility(R.id.graph_day_zones, View.GONE)
        views.setViewVisibility(R.id.graph_interaction_container, View.VISIBLE)

        val buildHoursStartMs = SystemClock.elapsedRealtime()
        val cloudData = CloudSeriesLoader.loadCloudSeries(
            context = context,
            hourlyForecasts = hourlyForecasts,
            windowHourKeys = windowHourKeys,
            effectiveDisplaySource = effectiveDisplaySource,
        )
        val siteLat = cloudData.siteLat
        val siteLon = cloudData.siteLon
        val windowStart = cloudData.windowStart
        val windowEnd = cloudData.windowEnd
        val priorCloud = cloudData.priorCloud
        val priorBands = cloudData.priorBands
        val retroActual = cloudData.retroActual

        // While-viewing watchdog: this view is literally being drawn, so the user is looking.
        // Refreshes the viewed source's current temp/actuals when stale, and its forecast only when
        // due by the normal cadence (ViewingRefreshPolicy). Debounced per widget/source.
        maybeRefreshWhileViewing(
            context = context,
            stateManager = stateManager,
            appWidgetId = appWidgetId,
            displaySource = effectiveDisplaySource,
            repository = repository,
            hourlyForecasts = hourlyForecasts,
            siteLat = siteLat,
            siteLon = siteLon,
        )

        maybeProbeCloudObservationBackfill(
            context = context,
            stateManager = stateManager,
            appWidgetId = appWidgetId,
            effectiveDisplaySource = effectiveDisplaySource,
            repository = repository,
            siteLat = siteLat,
            siteLon = siteLon,
            now = now,
        )

        val hours = buildCloudHourDataList(
            hourlyForecasts, centerTime, numColumns, effectiveDisplaySource, zoom,
            priorDayCloudForecast = priorCloud,
            retroCloudActual = retroActual.hours,
            priorDayBandForecast = priorBands,
            retroCloudBands = retroActual.bands,
        )
        val buildHoursMs = SystemClock.elapsedRealtime() - buildHoursStartMs

        val totalWindowHours = windowHourKeys.size
        val missingHours = (totalWindowHours - hours.size).coerceAtLeast(0)

        val zoneId = ZoneId.systemDefault()
        val presentHourMs = hours.asSequence()
            .map { it.dateTime.atZone(zoneId).toInstant().toEpochMilli() }
            .toSet()
        val missingHourTimes = (windowHourKeys - presentHourMs).asSequence()
            .map { Instant.ofEpochMilli(it).atZone(zoneId).toLocalDateTime() }
            .sorted()
            .toList()
        val missingDescription = HourLabelFormatter.missingHourRanges(missingHourTimes).takeIf { it.isNotEmpty() }
        val missingReason = if (missingHours > 0) resolveMissingDataReason(context, appLogDao) else null

        if (hours.isEmpty() && hourlyForecasts.isNotEmpty()) {
            Log.w(TAG, "buildCloudHourDataList returned empty despite ${hourlyForecasts.size} hourly rows — " +
                "centerTime=$centerTime zoom=$zoom source=$effectiveDisplaySource, rendering diagnostic")
        }
        if (missingHours > 0) {
            appLogDao.log(
                "CLOUD_COVER_GAPS",
                "widget=$appWidgetId source=${effectiveDisplaySource.id} " +
                    "missing=$missingHours total=$totalWindowHours " +
                    "ranges=${missingDescription ?: "-"} reason=${missingReason ?: "-"} " +
                    "sourceMissingFromLoad=$sourceMissingFromLoad",
            )
            // The one gap-fill: only a fetch that can cover a day in view, that source alone.
            if (!sourceMissingFromLoad) {
                com.weatherwidget.widget.WidgetDayClickCoordinator.fillHourlyGaps(context, appWidgetId, "cloud_gaps")
            }
        }

        val bitmapDims = WidgetSizeCalculator.computeBitmapDimensions(context, dimensions.widthDp, dimensions.heightDp)

        // The observed curve, capped at the render's now (it read a second clock here).
        val actualSeries = CloudActualSeries.pointsUntil(
            values = retroActual.hours,
            startMs = windowStart,
            endMs = windowEnd,
            nowMs = now.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(),
        )
        // Named only when the curve is drawn — the hourly vertices' snapped actuals could say
        // otherwise at a window edge (desktop already keyed on the drawn points).
        val dominantStationLabel = resolveActualsSourceLabel(
            context = context,
            displaySource = effectiveDisplaySource,
            drawsActuals = actualSeries.isNotEmpty(),
        )

        // A view of future hours the source has no data for: one notice on the graph
        // (HourlyEmptyNoticeRenderer) in place of the "Cloud data missing" diagnostic.
        val emptyNotice = com.weatherwidget.widget.HourlyEmptyNoticeRenderer.message(
            context, stateManager, appWidgetId, hourlyForecasts, effectiveDisplaySource.id,
            com.weatherwidget.shared.util.WeatherTimeUtils.hourWindow(centerTime, zoom.backHours, zoom.forwardHours),
            now, siteLat ?: lat, siteLon ?: lon,
        )

        val (bitmap, renderMs) = renderCloudGraphBitmap(
            context = context,
            stateManager = stateManager,
            hours = hours,
            hourlyForecasts = hourlyForecasts,
            effectiveDisplaySource = effectiveDisplaySource,
            siteLat = siteLat ?: lat,
            siteLon = siteLon ?: lon,
            now = now,
            zoom = zoom,
            bitmapDims = bitmapDims,
            actualSeries = actualSeries,
            missingHours = missingHours,
            totalWindowHours = totalWindowHours,
            numColumns = numColumns,
            missingDescription = missingDescription,
            missingReason = missingReason,
            dominantStationLabel = dominantStationLabel,
            emptyNotice = emptyNotice,
        )

        views.setImageViewBitmap(R.id.graph_view, bitmap)
        views.setViewVisibility(R.id.sim_loop_touch_zone, View.GONE)
        views.setViewVisibility(R.id.radar_touch_zone, View.GONE)
        views.setViewVisibility(R.id.radar_strip_touch_zone, View.GONE)

        // Cloud-cover body taps always zoom; bottom zones still route by icon.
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
            currentViewMode = com.weatherwidget.widget.ViewMode.CLOUD_COVER,
            zoom = zoom,
            hourlyOffset = hourlyOffset,
            drawnAxis = drawnAxis,
            nowMs = tapNowMs,
        )
        val watermark = stateManager.viewWatermark(effectiveDisplaySource, ForecastProduct.HOURLY)
        ErrorPillTouchTargetHelper.setupErrorPillTouchTarget(
            context = context,
            views = views,
            appWidgetId = appWidgetId,
            showErrorWatermark = watermark.show,
            errorCode = watermark.errorCode,
            bannerSinceMs = watermark.bannerSinceMs,
            sourceId = effectiveDisplaySource.id,
            product = ForecastProduct.HOURLY,
        )
        return CloudGraphTimings(buildHoursMs, renderMs)
    }

    /** Repair probe for the actual cloud series, split from [bindCloudGraph] to stay within the dex budget. */
    private suspend fun maybeProbeCloudObservationBackfill(
        context: Context,
        stateManager: WidgetStateManager,
        appWidgetId: Int,
        effectiveDisplaySource: WeatherSource,
        repository: com.weatherwidget.data.repository.WeatherRepository?,
        siteLat: Double?,
        siteLon: Double?,
        now: LocalDateTime,
    ) {
        if (effectiveDisplaySource != WeatherSource.NWS || repository == null || siteLat == null || siteLon == null ||
            hourlyBackfillCoolingDown(stateManager, appWidgetId, effectiveDisplaySource, siteLat, siteLon)
        ) {
            return
        }
        val backfillStart = now.minusHours(
            com.weatherwidget.widget.WeatherWidgetWorker.DEFAULT_OBSERVATION_BACKFILL_HOURS,
        )
        val observations = repository.getObservationsInRange(
            backfillStart.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(),
            now.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(),
            siteLat,
            siteLon,
            ActualsReadScope.apisFor(effectiveDisplaySource),
        )
        maybeEnqueueHourlyObservationBackfill(
            context = context,
            database = WeatherDatabase.getDatabase(context),
            stateManager = stateManager,
            appWidgetId = appWidgetId,
            displaySource = effectiveDisplaySource,
            graphStart = backfillStart,
            graphEnd = now,
            observations = observations,
            repositoryPresent = true,
            observationsLat = siteLat,
            observationsLon = siteLon,
        )
    }

    /** Loads dense-fog spans and renders the cloud graph bitmap (split from [bindCloudGraph] for dex budget). */
    private suspend fun renderCloudGraphBitmap(
        context: Context,
        stateManager: WidgetStateManager,
        hours: List<CloudCoverGraphRenderer.CloudHourData>,
        hourlyForecasts: List<HourlyForecastEntity>,
        effectiveDisplaySource: WeatherSource,
        siteLat: Double,
        siteLon: Double,
        now: LocalDateTime,
        zoom: com.weatherwidget.widget.ZoomWindow,
        bitmapDims: WidgetSizeCalculator.BitmapDimensions,
        actualSeries: List<com.weatherwidget.shared.graph.TimedCloudCover>,
        missingHours: Int,
        totalWindowHours: Int,
        numColumns: Int,
        missingDescription: String?,
        missingReason: String?,
        dominantStationLabel: DominantStationLabel.LabelText?,
        emptyNotice: String?,
    ): Pair<android.graphics.Bitmap, Long> {
        val hourLabelSpacingDp = if (zoom.stage == com.weatherwidget.widget.ZoomStage.NARROW) 18f else 28f
        val fogZone = ZoneId.systemDefault()
        val fogSpans = if (hours.size >= 2) {
            com.weatherwidget.widget.HourlyFogBandRenderer.loadSpans(
                context = context,
                lat = siteLat,
                lon = siteLon,
                displaySource = effectiveDisplaySource,
                hourly = hourlyForecasts.map { it.toHourlyForecast() },
                windowStartMs = hours.first().dateTime.atZone(fogZone).toInstant().toEpochMilli(),
                windowEndMs = hours.last().dateTime.atZone(fogZone).toInstant().toEpochMilli(),
                nowMs = now.atZone(fogZone).toInstant().toEpochMilli(),
                zone = fogZone,
            )
        } else {
            emptyList()
        }
        val watermark = stateManager.viewWatermark(effectiveDisplaySource, ForecastProduct.HOURLY)
        val renderStartMs = SystemClock.elapsedRealtime()
        val bitmap = CloudCoverGraphRenderer.renderGraph(
            com.weatherwidget.widget.CloudRenderRequest(
                context = context,
                hours = hours,
                widthPx = bitmapDims.widthPx,
                heightPx = bitmapDims.heightPx,
                currentTime = now,
                bitmapScale = bitmapDims.bitmapScale,
                smoothIterations = zoom.smoothIterations,
                actualSeries = actualSeries,
                hourLabelSpacingDp = hourLabelSpacingDp,
                missingHours = if (emptyNotice != null) 0 else missingHours,
                totalHours = if (emptyNotice != null) 0 else totalWindowHours,
                numColumns = numColumns,
                missingDescription = missingDescription,
                missingReason = missingReason,
                job = coroutineContext[Job],
                showErrorWatermark = watermark.show,
                errorSourceLabel = effectiveDisplaySource.displayName,
                errorCode = watermark.errorCode,
                errorFailureTimeMs = watermark.failureTimeMs,
                errorRetryAtMs = watermark.retryAtMs,
                errorBannerSinceMs = watermark.bannerSinceMs,
                dominantStationLabel = dominantStationLabel,
                fogSpans = fogSpans,
            ),
        )
        emptyNotice?.let {
            com.weatherwidget.widget.HourlyEmptyNoticeRenderer.draw(
                bitmap, it, context.resources.displayMetrics.density * bitmapDims.bitmapScale,
            )
        }
        return bitmap to (SystemClock.elapsedRealtime() - renderStartMs)
    }

    /**
     * While-viewing watchdog ([ViewingRefreshPolicy], user's rule 2026-10-08). The CLOUD view is
     * rendering, so the user is looking at it. For the viewed source only:
     * - current temp / actuals older than 15 min → a current-temp refresh (`viewing_actuals`);
     * - forecast due by the normal cadence → a targeted forced refresh, hourly-limited
     *   (`viewing_forecast_due`). Never sooner: the screen being on is not a reason to refetch it.
     * Debounced per widget + source with the store the backfill probe uses.
     *
     * [lastActualsAtMs] / [forecastIntervalMs] default to the device's own state; tests pass them.
     */
    @androidx.annotation.VisibleForTesting
    internal suspend fun maybeRefreshWhileViewing(
        context: Context,
        stateManager: WidgetStateManager,
        appWidgetId: Int,
        displaySource: WeatherSource,
        repository: com.weatherwidget.data.repository.WeatherRepository?,
        hourlyForecasts: List<HourlyForecastEntity>,
        siteLat: Double? = null,
        siteLon: Double? = null,
        nowMs: Long = System.currentTimeMillis(),
        lastActualsAtMs: Long? = null,
        forecastIntervalMs: Long? = null,
        actualsStaleMs: Long? = null,
    ): ViewingRefreshPolicy.Decision? {
        if (repository == null) return null
        val hourlyFetchedAt = hourlyForecasts
            .filter { it.source == displaySource.id }
            .maxOfOrNull { it.fetchedAt }
            ?: return null
        // Android skips rewriting unchanged hourly rows, so the provider's last success is the better
        // "last forecast fetch"; the rows are the fallback when the site is unknown.
        val lastForecastAtMs = if (siteLat != null && siteLon != null) {
            maxOf(
                hourlyFetchedAt,
                FetchMetadata.getLastForecastSourceSuccessTime(context, displaySource.id, siteLat, siteLon),
            )
        } else {
            hourlyFetchedAt
        }
        val actualsAtMs = lastActualsAtMs ?: if (siteLat != null && siteLon != null) {
            FetchMetadata.getLastCurrentTempFetchTime(context, siteLat, siteLon)
        } else {
            FetchMetadata.getLastCurrentTempFetchTime(context)
        }.takeIf { it > 0L }
        val device = if (forecastIntervalMs == null || actualsStaleMs == null) {
            DataFreshness.deviceFetchContext(context, stateManager)
        } else {
            null
        }
        val intervalMs = forecastIntervalMs ?: device!!.let {
            com.weatherwidget.data.remote.ForecastHorizonCadence.intervalMs(
                isCharging = it.isCharging,
                batteryLevel = it.batteryLevel,
                isScreenOn = it.isScreenInteractive,
            )
        }
        val resolvedActualsStaleMs = actualsStaleMs ?: device!!.let {
            com.weatherwidget.shared.util.CurrentTempCadence.loopIntervalMinutes(
                isCharging = it.isCharging,
                screenOn = it.isScreenInteractive,
                batteryLevel = it.batteryLevel,
                watchArmed = false,
            )?.times(60_000L)
        }
        val decision = ViewingRefreshPolicy.decide(actualsAtMs, lastForecastAtMs, intervalMs, nowMs, resolvedActualsStaleMs)
        if (!decision.any) return decision
        if (!stateManager.shouldRefreshMissingData(
                appWidgetId,
                displaySource.id,
                VIEWING_COOLDOWN_KEY,
                ViewingRefreshPolicy.ACTUALS_STALE_WHILE_VIEWING_MS,
            )
        ) {
            return ViewingRefreshPolicy.Decision(refreshActuals = false, refreshForecast = false)
        }
        stateManager.markMissingDataRefreshRequested(appWidgetId, displaySource.id, VIEWING_COOLDOWN_KEY)
        Log.i(
            TAG,
            "VIEWING_REFRESH source=${displaySource.id} actuals=${decision.refreshActuals} " +
                "forecast=${decision.refreshForecast} forecastAgeMin=${(nowMs - lastForecastAtMs) / 60_000L}",
        )
        if (decision.refreshForecast) {
            RefreshScheduler.enqueueForcedRefresh(
                context = context,
                reason = "viewing_forecast_due",
                targetSourceId = displaySource.id,
            )
        }
        if (decision.refreshActuals) {
            com.weatherwidget.widget.CurrentTempUpdateScheduler.enqueueImmediateUpdate(
                context = context,
                reason = "viewing_actuals",
                opportunistic = false,
                targetSourceId = displaySource.id,
            )
        }
        return decision
    }

    private const val VIEWING_COOLDOWN_KEY = "cloud_viewing"

    @androidx.annotation.VisibleForTesting
    internal fun buildCloudHourDataList(
        hourlyForecasts: List<HourlyForecastEntity>,
        centerTime: LocalDateTime,
        numColumns: Int,
        displaySource: WeatherSource,
        zoom: com.weatherwidget.widget.ZoomWindow = com.weatherwidget.widget.ZoomStage.WIDE.window(),
        // Day-ago predictions by top-of-hour epoch ms. Empty for every source without a
        // previous-runs product, which collapses both curves onto the live value.
        priorDayCloudForecast: Map<Long, Int> = emptyMap(),
        // Low-cloud actuals by native provider timestamp. Authoritative — a timestamp draws an
        // actual if and only if it appears here.
        retroCloudActual: Map<Long, Int> = emptyMap(),
        // Day-ago band predictions from our own hourly snapshots — the Previous Runs API has no
        // band data (see PriorDayBandForecast). Empty for every source but Open-Meteo.
        priorDayBandForecast: Map<Long, com.weatherwidget.shared.graph.CloudBands> = emptyMap(),
        // Observed bands by native provider timestamp, PROVIDER_BANDS rows only.
        retroCloudBands: Map<Long, com.weatherwidget.shared.graph.CloudBands> = emptyMap(),
        now: LocalDateTime = LocalDateTime.now(),
    ): List<CloudCoverGraphRenderer.CloudHourData> {
        // NaN, never a hardcoded coordinate: derived from the rows about to be drawn, so it only
        // fires when there are none. Sun shading degrades to UNKNOWN_LOCATION downstream.
        val lat = hourlyForecasts.firstOrNull()?.locationLat ?: Double.NaN
        val lon = hourlyForecasts.firstOrNull()?.locationLon ?: Double.NaN

        // One row per hour for the display source (first matching row per hour, as before), then
        // the SHARED pairing below — Android and desktop must not disagree about which value lands
        // on which curve: forecast = day-ago prediction for past hours where stored (live value
        // otherwise, low layer preferred), actual = filed observations only.
        val entityByTime = hourlyForecasts.groupBy { it.dateTime }
            .mapValues { entry -> entry.value.find { it.source == displaySource.id } }

        val alignedCenter = com.weatherwidget.shared.util.WeatherTimeUtils.alignToNearestHourHalfUp(centerTime)
        val (startHour, endHour) = com.weatherwidget.shared.util.WeatherTimeUtils.hourWindow(centerTime, zoom.backHours, zoom.forwardHours)
        Log.d(
            TAG,
            "buildCloudHourDataList: centerTime=$centerTime alignedCenter=$alignedCenter " +
                "startHour=$startHour endHour=$endHour zoom=$zoom source=$displaySource",
        )

        val zoneId = ZoneId.systemDefault()
        // End-INCLUSIVE window, same as the temperature graph's shared ActualTemperatureSeriesBuilder: an
        // n-hour window spans start..start+n and needs n+1 marks, or the drawn axis is an hour
        // narrower than the Hourly Zoom setting promises.
        val windowStartMs = startHour.atZone(zoneId).toInstant().toEpochMilli()
        val windowEndMs = endHour.atZone(zoneId).toInstant().toEpochMilli()
        val series = CloudSeriesBuilder.build(
            liveHours = entityByTime.values.filterNotNull()
                .filter { it.dateTime in windowStartMs..windowEndMs }
                .map { it.toHourlyForecast() },
            priorForecast = priorDayCloudForecast,
            retroActual = retroCloudActual,
            nowMs = now.atZone(zoneId).toInstant().toEpochMilli(),
            priorBands = priorDayBandForecast,
            retroBands = retroCloudBands,
        )

        // Narrow widgets widen the marker cadence to fit the inline footer groups: WIDE 6h vs 4h,
        // and NARROW every other hour once its span is widened past 6h. Wide widgets keep the
        // default at both zooms. Matches the temperature graph.
        val labelInterval = com.weatherwidget.shared.graph.HourlyZoomRules.footerLabelInterval(
            zoom,
            narrowWidget = com.weatherwidget.widget.HourlyFooterRenderer.isNarrowWidget(numColumns),
        )

        // Footer labels: `:shared` HourlyFooterLabels over the hours drawn (the window's first hour then
        // every labelInterval hours, anchored at windowStartMs so a missing first hour shifts nothing;
        // or one date per day on multi-day windows), as the temperature and precip graphs and desktop.
        val drawn = series.mapNotNull { point ->
            val entity = entityByTime[point.timeMs] ?: return@mapNotNull null
            val cover = point.forecastCover ?: return@mapNotNull null
            Triple(point, entity, cover)
        }
        val dateMode = com.weatherwidget.shared.graph.HourlyZoomRules.isDateMode(zoom.totalSpanHours)
        val labelledMillis = com.weatherwidget.shared.graph.HourlyFooterLabels.labelledTimes(
            drawn.map { it.first.timeMs }, windowStartMs, zoom.totalSpanHours, labelInterval, zoneId,
        )

        val hours = mutableListOf<CloudCoverGraphRenderer.CloudHourData>()
        for ((point, entity, cover) in drawn) {
            val currentHour = Instant.ofEpochMilli(point.timeMs).atZone(zoneId).toLocalDateTime()
            val p = HourlyGraphViewCommon.resolveHourPresentation(
                currentHour, entity, now, lat, lon,
                hourMs = point.timeMs, dateMode = dateMode, labelledMillis = labelledMillis,
            )
            hours.add(
                CloudCoverGraphRenderer.CloudHourData(
                    dateTime = currentHour,
                    cloudCover = cover,
                    actualCloudCover = point.actualCover,
                    isFrozenForecast = point.isFrozen,
                    // Resolved by CloudSeriesBuilder exactly as the low curve is, NOT read off the
                    // live row. For an elapsed hour that row has already been retro-corrected by
                    // later Open-Meteo runs, so reading it here drew observed values in the
                    // forecast's grey.
                    midCover = point.forecastBands.mid,
                    highCover = point.forecastBands.high,
                    actualLowCover = point.actualBands.low,
                    actualMidCover = point.actualBands.mid,
                    actualHighCover = point.actualBands.high,
                    isFrozenBands = point.isFrozenBands,
                    // Not drawn; used only to tell a redundant band glyph from an explanatory one.
                    lowCover = entity.cloudCoverLow,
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
                    // The day-ago prediction is stale by design; only the live pick is judged.
                    isStaleForecast = !point.isFrozen && com.weatherwidget.shared.graph.StaleForecastSpans.isStale(
                        point.timeMs, entity.currentAt, now.atZone(zoneId).toInstant().toEpochMilli(),
                    ),
                ),
            )
        }

        return hours
    }

    private fun updateCloudTextMode(
        views: RemoteViews,
        hourlyForecasts: List<HourlyForecastEntity>,
        centerTime: LocalDateTime,
        numColumns: Int,
        displaySource: WeatherSource,
    ) {
        HourlyGraphViewCommon.bindHourlyTextMode(
            views, hourlyForecasts, centerTime, numColumns, displaySource,
        ) { forecast ->
            forecast?.let {
                com.weatherwidget.shared.util.VisibleCloudCover.of(
                    total = it.cloudCover, low = it.cloudCoverLow,
                    mid = it.cloudCoverMid, high = it.cloudCoverHigh,
                )
            }?.let { "$it%" } ?: "--%"
        }
    }
}
