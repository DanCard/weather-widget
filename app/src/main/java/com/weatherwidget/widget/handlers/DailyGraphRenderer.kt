package com.weatherwidget.widget.handlers

import com.weatherwidget.data.local.toRow

import com.weatherwidget.shared.util.HeaderButtons
import com.weatherwidget.shared.util.HeaderFit
import com.weatherwidget.shared.observations.NwsBlend
import com.weatherwidget.data.model.ForecastProduct
import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import androidx.annotation.VisibleForTesting
import com.weatherwidget.R
import com.weatherwidget.data.local.ObservationEntity
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.local.ForecastEntity
import com.weatherwidget.data.local.log
import com.weatherwidget.data.local.toHourlyForecast
import com.weatherwidget.data.local.toReading
import com.weatherwidget.data.model.DailyHistory
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.actuals.TodayColumnOverlayContentResolver
import com.weatherwidget.shared.graph.AdaptiveBarStrokes
import com.weatherwidget.shared.graph.ForecastDeltaLabel
import com.weatherwidget.shared.graph.TodayColumnOverlayPlanner
import com.weatherwidget.util.WeatherIconMapper
import com.weatherwidget.widget.CurrentTemperatureResolver
import com.weatherwidget.widget.DailyForecastGraphRenderer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal object DailyGraphRenderer {
    private const val TAG = "DailyGraphRenderer"
    internal const val OVERLAY_OBSERVATION_LOOKBACK_MS = 36L * 60L * 60L * 1_000L

    private fun onOff(value: Boolean): String = if (value) "on" else "off"

    internal data class RenderMetrics(
        val prepareMs: Long,
        val renderMs: Long,
    )

    internal suspend fun render(
        ctx: DailyViewHandler.DailyRenderContext,
        headerState: DailyViewHandler.HeaderState,
        headerPrecipPlacement: DailyHeaderBinder.HeaderPrecipPlacement,
        dimensions: WidgetDimensions,
        startupToken: String?,
        resolveMs: Long,
        lat: Double,
        lon: Double,
    ): RenderMetrics {
        val todayStr = ctx.today.format(DateTimeFormatter.ISO_LOCAL_DATE)
        val isIconWidth = dimensions.isIconWidth
        val fit = headerState.fit

        DailyVisibilityManager.setGraphModeViews(ctx.views)

        val prepareStartMs = SystemClock.elapsedRealtime()
        val todayActual = ctx.dailyActuals[ctx.today]
        val sourceCurrentTemps = ctx.currentTemps.filter {
            it.api == ctx.displaySource.id ||
                it.api == WeatherSource.GENERIC_GAP.id
        }
        val currentTempSpan =
            if (sourceCurrentTemps.isEmpty()) {
                "none"
            } else {
                val formatter = DateTimeFormatter.ofPattern("HH:mm:ss")
                val firstTs = sourceCurrentTemps.minOf { it.timestamp }
                val lastTs = sourceCurrentTemps.maxOf { it.timestamp }
                val firstLocal = Instant.ofEpochMilli(firstTs).atZone(ZoneId.systemDefault()).toLocalDateTime().format(formatter)
                val lastLocal = Instant.ofEpochMilli(lastTs).atZone(ZoneId.systemDefault()).toLocalDateTime().format(formatter)
                "$firstLocal..$lastLocal"
            }
        Log.d(
            TAG,
            "dailyTodayInputs: widget=${ctx.appWidgetId} source=${ctx.displaySource.id} date=${ctx.today} " +
                "dailyActual.high=${todayActual?.computedHighTemp} dailyActual.low=${todayActual?.computedLowTemp} " +
                "currentTempResolution=${ctx.currentTemp} observedAt=${ctx.observedAt} " +
                "sourceCurrentRows=${sourceCurrentTemps.size} sourceCurrentSpan=$currentTempSpan " +
                "hourlyRows=${ctx.hourlyForecasts.count { it.source == ctx.displaySource.id || it.source == WeatherSource.GENERIC_GAP.id }}",
        )

        // Radar over the site for the visible days (wet frames only), as desktop's snapshot.
        val zone = ZoneId.systemDefault()
        val radarDates = (-ctx.numColumns..ctx.numColumns).map { ctx.centerDate.plusDays(it.toLong()) }
        val radarFrames = ctx.database.radarFrameDao().getWetInRange(
            lat, lon,
            com.weatherwidget.shared.util.DailyRainLabels.nightWindowMs(radarDates.first(), zone).first,
            radarDates.last().plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli(),
        ).map { it.toRow() }
        val radarByDate = com.weatherwidget.shared.radar.RadarRain.dayNightByDate(radarFrames, radarDates, zone)
        val preparedDays = DailyViewLogic.prepareGraphDayInputs(
            ctx.now, ctx.centerDate, ctx.today, ctx.weatherByDate, ctx.forecastSnapshots,
            ctx.numColumns, ctx.displaySource, ctx.skipYesterday, ctx.skipHistory,
            ctx.hourlyForecasts, ctx.stateManager, ctx.appWidgetId, ctx.precipProb,
            ctx.dailyActuals, ctx.climateNormals, ctx.currentTemps,
            currentTemp = ctx.currentTemp,
            observedAt = ctx.observedAt,
            allowTodayRainChanceLabel = true,
            use24HourClock = android.text.format.DateFormat.is24HourFormat(ctx.context),
            todayLabel = ctx.context.getString(R.string.today),
            centerLat = ctx.centerLat,
            centerLon = ctx.centerLon,
            radarByDate = radarByDate,
            recentObservations = ctx.headerObservations.orEmpty(),
        )
        val days = preparedDays.map(DailyViewLogic.PreparedGraphDay::renderDay)
        val prepareMs = SystemClock.elapsedRealtime() - prepareStartMs

        days.find { it.isToday }?.let { todayDay -> logTodayBar(ctx, todayDay, todayActual, lat, lon) }

        // prepareGraphDays always returns exactly numColumns days, and numColumns is derived from
        // the widget width — identical at every nav offset. Cap defensively against the *live*
        // column count so a navigated view shows the same number of days as the offset-0 ("today")
        // view. This previously capped against a count stored at offset 0, which went stale and
        // trimmed the view whenever the column count grew (e.g. a wider widget gaining a day):
        // a navigated widget stayed pinned to the old count until it returned to today.
        val displayDays = if (days.size > ctx.numColumns) days.take(ctx.numColumns) else days
        Log.d(TAG, "render: Graph mode - prepared ${days.size} days, displaying ${displayDays.size} for ${ctx.numColumns} columns (offset=${ctx.dateOffset}).")

        if (displayDays.isEmpty()) {
            return RenderMetrics(prepareMs, 0L)
        }

        val bitmapDims = WidgetSizeCalculator.computeBitmapDimensions(ctx.context, dimensions.widthDp, dimensions.heightDp)
        val dateText =
            if (displayDays.size >= HeaderConstants.DATE_MIN_COLUMNS && fit.showDate) {
                com.weatherwidget.shared.util.HeaderFormatter.formatHeaderDate(ctx.today)
            } else null

        val graphRefreshDecisions = computeMissingDataRefreshes(
            today = ctx.today,
            displaySource = ctx.displaySource,
            dailyActuals = ctx.dailyActuals,
            actualsProvisional = ctx.actualsProvisional,
            visibleDates = displayDays.map { it.date }.toSet(),
            todayHasSnapshot = displayDays.find { it.isToday }
                ?.let { it.snapshotHigh != null || it.snapshotLow != null } ?: false,
            todayHasForecast = displayDays.find { it.isToday }
                ?.let { it.dashedLineHigh != null && it.dashedLineLow != null } ?: false,
        )
        for (decision in graphRefreshDecisions) {
            DailyViewHandler.requestMissingDataRefresh(
                context = ctx.context,
                appLogDao = ctx.appLogDao,
                stateManager = ctx.stateManager,
                appWidgetId = ctx.appWidgetId,
                displaySource = ctx.displaySource,
                refreshType = decision.refreshType,
                cooldownMs = decision.cooldownMs,
                logTag = decision.logTag,
                forceRefresh = decision.forceRefresh,
                reason = decision.reason,
                message = "widget=${ctx.appWidgetId} source=${ctx.displaySource.id} ${decision.refreshType} refresh, enqueueing worker",
            )
        }

        val displayedMetadata =
            preparedDays
                .take(displayDays.size)
                .associateBy { it.renderDay.date }
        if (displayDays.any { day ->
                day.isToday && displayedMetadata[day.date]?.rainSummary != null
            }) {
            ctx.stateManager.markRainShown(ctx.appWidgetId, todayStr)
        }

        DailyViewHandler.logDailyRenderSummary(
            appLogDao = ctx.appLogDao,
            appWidgetId = ctx.appWidgetId,
            dateOffset = ctx.dateOffset,
            displaySource = ctx.displaySource,
            numColumns = ctx.numColumns,
            numRows = ctx.numRows,
            useGraph = true,
            skipYesterday = ctx.skipYesterday,
            centerDate = ctx.centerDate,
            visibleDates = displayDays.map { it.date },
            cloudDays = displayDays,
            hourlyForecasts = ctx.hourlyForecasts,
            priorDays = displayDays,
            showFuturePriorBar = ctx.stateManager.showFuturePriorForecast(),
        )
        logGraphDayIconDetails(
            context = ctx.context,
            appWidgetId = ctx.appWidgetId,
            displayDays = displayDays,
            metadataByDate = displayedMetadata,
        )

        val headerRenderData = buildHeaderRenderData(ctx, headerState, headerPrecipPlacement, isIconWidth, dateText)

        val todayOverlayData =
            if (ctx.largeTodayOverlayEnabled) {
                buildTodayOverlayData(
                    ctx = ctx,
                    headerState = headerState,
                    lat = lat,
                    lon = lon,
                )
            } else {
                null
            }
        val renderStartMs = SystemClock.elapsedRealtime()
        val renderResult = DailyForecastGraphRenderer.renderGraph(
            ctx.context,
            displayDays,
            bitmapDims.widthPx,
            bitmapDims.heightPx,
            bitmapDims.bitmapScale,
            displayDays.size,
            job = coroutineContext[Job],
            headerData = headerRenderData,
            showErrorWatermark = ctx.stateManager.viewWatermark(ctx.displaySource, ForecastProduct.DAILY).show,
            errorSourceLabel = ctx.displaySource.displayName,
            errorCode = ctx.stateManager.viewWatermark(ctx.displaySource, ForecastProduct.DAILY).errorCode,
            errorFailureTimeMs = ctx.stateManager.viewWatermark(ctx.displaySource, ForecastProduct.DAILY).failureTimeMs,
            errorRetryAtMs = ctx.stateManager.viewWatermark(ctx.displaySource, ForecastProduct.DAILY).retryAtMs,
            errorBannerSinceMs = ctx.stateManager.viewWatermark(ctx.displaySource, ForecastProduct.DAILY).bannerSinceMs,
            useLargeTodayOverlay = ctx.largeTodayOverlayEnabled,
            todayOverlayData = todayOverlayData,
            useCelsius = ctx.stateManager.useCelsius(),
        )
        val bitmap = renderResult.bitmap
        rememberOverlayZones(ctx.appWidgetId, renderResult.todayOverlayPlacements)
        val nightRainLabelDraws =
            renderResult.rainLabelPlacements.filter {
                it.kind == DailyForecastGraphRenderer.RainLabelKind.NIGHT
            }
        val renderMs = SystemClock.elapsedRealtime() - renderStartMs
        ctx.views.setImageViewBitmap(R.id.graph_view, bitmap)

        bindTapTargets(ctx, headerState, dimensions, displayDays, renderResult, nightRainLabelDraws, bitmapDims, lat, lon)

        return RenderMetrics(prepareMs, renderMs)
    }

    /** TODAY_BAR_DEBUG, and at DEBUG the today-high provenance of [render]'s today column. */
    private suspend fun logTodayBar(
        ctx: DailyViewHandler.DailyRenderContext,
        todayDay: DailyForecastGraphRenderer.DayData,
        todayActual: com.weatherwidget.data.model.DailyHistory?,
        lat: Double,
        lon: Double,
    ) {
        val sky = AdaptiveBarStrokes.sky(
            noonCloudRatio = todayDay.cloudCoverRatioOverride,
            fallbackIconName = todayDay.iconRes?.let(WeatherIconMapper::iconResToName),
            dayRainPercent = todayDay.rainData.dailyPrecipProbability,
        )
        val clearPct = Math.round(sky.clear * 100)
        val cloudPct = Math.round(sky.cloud * 100)
        val rainPct = Math.round(sky.rain * 100)
        ctx.appLogDao.log(
            DailyViewHandler.LOG_TAG_TODAY_BAR_DEBUG,
            "widget=${ctx.appWidgetId} mode=GRAPH obsHigh=${todayDay.solidLineHigh} obsLow=${todayDay.solidLineLow} " +
                "fHigh=${todayDay.dashedLineHigh} fLow=${todayDay.dashedLineLow} " +
                "trueHigh=${todayDay.ghostLineHigh} bStackLow=${todayDay.bottomStackLow} " +
                "sHigh=${todayDay.snapshotHigh} sLow=${todayDay.snapshotLow} " +
                "fallback=${todayDay.isTodayForecastFallback} " +
                "cloudRatio=${todayDay.cloudCoverRatioOverride} rainChance=${todayDay.rainData.dailyPrecipProbability} " +
                "sky=[clear=${clearPct}%,grey=${cloudPct}%,rain=${rainPct}%]",
            "VERBOSE"
        )
        withContext(Dispatchers.IO) {
            if (Log.isLoggable(TAG, Log.DEBUG)) {
                val todaySourceObservations = loadTodaySourceObservations(
                    database = ctx.database,
                    today = ctx.today,
                    lat = lat,
                    lon = lon,
                    displaySource = ctx.displaySource,
                )
                ctx.appLogDao.log(
                    DailyViewHandler.LOG_TAG_TODAY_HIGH_PROVENANCE,
                    buildTodayHighProvenanceMessage(
                        appWidgetId = ctx.appWidgetId,
                        today = ctx.today,
                        displaySource = ctx.displaySource,
                        forecastWeather = ctx.weatherByDate[ctx.today],
                        dailyActual = todayActual,
                        todayDay = todayDay,
                        currentTemp = ctx.currentTemp,
                        observedAt = ctx.observedAt,
                        observations = todaySourceObservations,
                    ),
                    "DEBUG",
                )
            }
        }
    }

    /** The header drawn into [render]'s bitmap; null when the fit shows none of it. */
    private fun buildHeaderRenderData(
        ctx: DailyViewHandler.DailyRenderContext,
        headerState: DailyViewHandler.HeaderState,
        headerPrecipPlacement: DailyHeaderBinder.HeaderPrecipPlacement,
        isIconWidth: Boolean,
        dateText: String?,
    ): DailyForecastGraphRenderer.HeaderRenderData? {
        val formattedTemp = headerState.formattedTemp
        val iconRes = headerState.iconRes
        val deltaVisible = headerState.deltaVisible
        // Header-in-bitmap delta shows the YESTERDAY delta, same as the RemoteViews header.
        val delta = headerState.yesterdayDelta
        val isPrecipVisible = headerState.isPrecipVisible
        val apiSourceText = headerState.apiSourceText
        val apiTextSizeDp = HeaderConstants.apiTextSizeDp(ctx.numRows)
        val fit = headerState.fit
        val measured = headerState.measured
        val buttonsSpan = HeaderFit.buttonsSpan(measured, fit)
        val headerScale = headerState.headerScale
        return if (fit.showTemp || fit.showRain || fit.showDelta || fit.showIcon) {
            DailyForecastGraphRenderer.HeaderRenderData(
                iconRes = iconRes,
                currentTempText = formattedTemp.takeIf { fit.showTemp },
                deltaText = if (deltaVisible) {
                    val displayDelta = delta?.let { if (ctx.stateManager.useCelsius()) it / 1.8f else it }
                    displayDelta?.let { String.format("%+.1f", it) }
                } else null,
                // "from yest", when the shared fit kept it (never beside a rain %).
                deltaLabelText = headerState.deltaLabelText,
                precipText = if (isPrecipVisible) headerState.precipText ?: "${ctx.precipProb}%" else null,
                precipTextSizeDp = headerState.precipTextSizeDp
                    ?: HeaderConstants.PRECIP_TEXT_BASE_SIZE_DP,
                fogLiftText = headerState.fogLiftText,
                dateText = dateText,
                apiSourceText = if (isIconWidth) null else apiSourceText,
                apiTextSizeDp = apiTextSizeDp,
                settingsIconRes = if (isIconWidth) 0 else R.drawable.ic_settings_gear,
                showIcon = fit.showIcon,
                showDelta = deltaVisible && fit.showDelta,
                showPrecip = isPrecipVisible && headerPrecipPlacement.showHeaderPrecip,
                showFogLift = !headerState.fogLiftText.isNullOrBlank() && fit.showFogLift,
                headerScale = headerScale,
                centerIconsWidthDp = if (fit.placement == HeaderFit.ButtonPlacement.SHOWN) {
                    buttonsSpan?.let { (l, r) -> (r - l) / ctx.context.resources.displayMetrics.density } ?: 0f
                } else 0f,
                centerIconsLeftFraction = buttonsSpan?.let { it.first / measured.width } ?: 0.5f,
                dateLeftFraction = HeaderFit.dateLeft(measured, fit)?.let { it / measured.width },
            )
        } else null
    }

    /**
     * Everything [render] binds over the drawn bitmap: header slots, buttons and the day tap zones.
     * Split out (2026-11-19; plans/261119-split-oversized-android-suspend-functions.md).
     */
    private suspend fun bindTapTargets(
        ctx: DailyViewHandler.DailyRenderContext,
        headerState: DailyViewHandler.HeaderState,
        dimensions: WidgetDimensions,
        displayDays: List<DailyForecastGraphRenderer.DayData>,
        renderResult: DailyForecastGraphRenderer.DailyGraphRenderResult,
        nightRainLabelDraws: List<DailyForecastGraphRenderer.DailyRainLabelPlacement>,
        bitmapDims: WidgetSizeCalculator.BitmapDimensions,
        lat: Double,
        lon: Double,
    ) {
        val fit = headerState.fit
        val measured = headerState.measured
        // The bitmap draws the header; these views only size the tap zones laid over it. INVISIBLE
        // keeps a view's width, so one the bitmap did not paint must be GONE: an empty delta slot
        // pushed the rain zone off the painted % and tapping it opened the temperature graph.
        val painted = renderResult.paintedHeader
        fun holdSlotIf(viewId: Int, isPainted: Boolean?) =
            ctx.views.setViewVisibility(viewId, if (isPainted == true) View.INVISIBLE else View.GONE)
        holdSlotIf(R.id.current_temp, painted?.temp)
        holdSlotIf(R.id.current_temp_delta, painted?.delta)
        holdSlotIf(R.id.current_temp_delta_label, painted?.deltaLabel)
        holdSlotIf(R.id.precip_probability, painted?.rain)
        holdSlotIf(R.id.weather_icon, painted?.icon)
        ctx.views.setViewVisibility(
            R.id.weather_icon_touch_zone,
            if (painted?.icon == true) View.VISIBLE else View.GONE,
        )
        ctx.views.setViewVisibility(R.id.api_source, View.INVISIBLE)
        ctx.views.setViewVisibility(R.id.settings_icon, View.INVISIBLE)
        ctx.views.setViewVisibility(R.id.header_date_center, View.GONE)
        ctx.views.setViewVisibility(R.id.header_date_right, View.GONE)

        // Daily header buttons. The history target follows what is on screen: today when today is
        // visible, otherwise the centre of the navigated window — so panning back a week and
        // tapping opens that week's forecast history, not today's. `todayInView` was resolved from
        // the shared visible-date-range helper; assert it against the days actually rendered.
        val todayInView = displayDays.any { it.isToday }
        val historyTargetDate = if (todayInView) ctx.today else ctx.centerDate
        // The observations button stays while today OR yesterday is on screen — its station-history
        // affordance is date-independent. Dropped only when both are off.
        val observationsInView = displayDays.any { it.isToday || it.date == ctx.today.minusDays(1) }
        // Width only, never the source shown: a source tap must not resize the buttons.
        val buttonScale = HeaderWidthChecker.buttonScale(dimensions.widthDp, fit, ctx.context.resources.displayMetrics.density)
        setupComparisonShortcutAt(
            context = ctx.context,
            views = ctx.views,
            appWidgetId = ctx.appWidgetId,
            date = historyTargetDate,
            lat = lat,
            lon = lon,
            displaySource = ctx.displaySource,
            scale = buttonScale,
        )
        setupCurrentObservationsShortcut(ctx.context, ctx.views, ctx.appWidgetId, scale = buttonScale)
        // Bound only when shown: leaving the home PendingIntent behind on a header that no longer
        // offers it would arm a no-op tap target under a hidden zone.
        headerState.homeAction?.let { action ->
            setupDailyHomeShortcut(ctx.context, ctx.views, ctx.appWidgetId, action, scale = buttonScale)
        }
        if (fit.monthsShown) {
            setupMonthsViewShortcut(ctx.context, ctx.views, ctx.appWidgetId, ctx.displaySource, lat, lon, scale = buttonScale)
        }
        if (fit.fullscreenShown) {
            setupFullscreenShortcut(
                context = ctx.context,
                views = ctx.views,
                appWidgetId = ctx.appWidgetId,
                viewMode = com.weatherwidget.widget.ViewMode.DAILY,
                displaySource = ctx.displaySource,
                dateOffset = ctx.dateOffset,
                scale = buttonScale,
            )
        }
        positionDailyIcons(
            views = ctx.views,
            measured = measured,
            fit = fit,
            shown = HeaderButtons.shown(
                HeaderButtons.daily(
                    observationsInView = observationsInView,
                    home = headerState.homeAction != null,
                    months = fit.monthsShown,
                    fullscreen = fit.fullscreenShown,
                ),
                fit,
            ),
            widthDp = dimensions.widthDp,
            density = ctx.context.resources.displayMetrics.density,
        )
        if (observationsInView != headerState.observationsInView) {
            Log.w(
                TAG,
                "dailyHeaderIcons: observationsInView disagreement widget=${ctx.appWidgetId} " +
                    "resolver=${headerState.observationsInView} rendered=$observationsInView " +
                    "offset=${ctx.dateOffset} " +
                    "cols=${ctx.numColumns} skipYesterday=${ctx.skipYesterday} — reserved width may be stale",
            )
        }

        val tapSlots =
            DailyClickHandlerFactory.visibleSlotCount(
                displayDays.size,
                ctx.largeTodayOverlayEnabled,
                displayDays.any { it.isToday },
            )
        if (tapSlots > DailyClickHandlerFactory.DAILY_TAP_ZONE_COUNT) {
            // Fewer zones than drawn slots misroutes taps across the whole width, not just the overflow.
            ctx.appLogDao.log(
                DailyClickHandlerFactory.LOG_TAG_TAP_ZONES_SHORT,
                "widget=${ctx.appWidgetId} slots=$tapSlots zones=${DailyClickHandlerFactory.DAILY_TAP_ZONE_COUNT} " +
                    "widthDp=${dimensions.widthDp}",
                "WARN",
            )
        }
        DailyClickHandlerFactory.setupGraphDayClickHandlers(
            ctx.context,
            ctx.views,
            ctx.appWidgetId,
            ctx.now,
            displayDays,
            lat,
            lon,
            ctx.displaySource,
            displayDays.size,
            useLargeTodayOverlay = ctx.largeTodayOverlayEnabled,
            hourlyForecasts = ctx.hourlyForecasts,
        )
        DailyClickHandlerFactory.setupGraphBottomDayClickHandlers(
            ctx.context,
            ctx.views,
            ctx.appWidgetId,
            ctx.now,
            displayDays,
            lat,
            lon,
            ctx.displaySource,
            displayDays.size,
            useLargeTodayOverlay = ctx.largeTodayOverlayEnabled,
            hourlyForecasts = ctx.hourlyForecasts,
        )
        NightRainGridMapper.setupNightRainClickHandlers(
            context = ctx.context,
            views = ctx.views,
            appWidgetId = ctx.appWidgetId,
            now = ctx.now,
            days = displayDays,
            lat = lat,
            lon = lon,
            displaySource = ctx.displaySource,
            bitmapWidthPx = bitmapDims.widthPx,
            bitmapHeightPx = bitmapDims.heightPx,
            nightLabelDraws = nightRainLabelDraws,
            buildClickIntent = { aid, di, d, ir, la, lo, ds, n, tmo, oo, cs ->
                DailyClickHandlerFactory.buildDayClickIntent(ctx.context, aid, di, d, ir, la, lo, ds, n, tmo, oo, cs)
            },
        )
        ErrorPillTouchTargetHelper.setupErrorPillTouchTarget(
            context = ctx.context,
            views = ctx.views,
            appWidgetId = ctx.appWidgetId,
            showErrorWatermark = ctx.stateManager.viewWatermark(ctx.displaySource, ForecastProduct.DAILY).show,
            errorCode = ctx.stateManager.viewWatermark(ctx.displaySource, ForecastProduct.DAILY).errorCode,
            bannerSinceMs = ctx.stateManager.viewWatermark(ctx.displaySource, ForecastProduct.DAILY).bannerSinceMs,
            sourceId = ctx.displaySource.id,
            product = ForecastProduct.DAILY,
        )
    }

    private suspend fun buildTodayOverlayData(
        ctx: DailyViewHandler.DailyRenderContext,
        headerState: DailyViewHandler.HeaderState,
        lat: Double,
        lon: Double,
    ): DailyForecastGraphRenderer.TodayOverlayRenderData? {
        val observedAt = ctx.observedAt ?: return null
        val showDelta = ctx.stateManager.showTodayOverlayDelta()
        val showDominantTemp = ctx.stateManager.showTodayOverlayDominantTemp()
        if (!showDelta && !showDominantTemp) return null
        val nowMs = ctx.now.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        // Prefer the per-render observation load shared with the header yesterday-delta; fall back
        // to a direct query (or the current-temps cache) when it is unavailable.
        val observations =
            ctx.headerObservations
                ?: ctx.repository?.getObservationsInRange(
                    nowMs - OVERLAY_OBSERVATION_LOOKBACK_MS,
                    nowMs,
                    lat,
                    lon,
                    // Same scope as the header load this falls back FROM, and as
                    // CurrentTempResolver: see ActualsReadScope on why these three must agree.
                    ActualsReadScope.apisFor(ctx.displaySource),
                )
                ?: ctx.currentTemps
        // `observedAt` above was derived by WidgetRenderer over the current-temp resolution window.
        // The resolver below re-derives it and keeps the dominant station only on an exact match, so
        // it has to see the SAME rows: the header's load is deliberately 36h wide (the yesterday
        // delta must reach across midnight), and feeding that straight in changed which timestamps
        // the blend emitted — the lone-station rule depends on the whole input set — so the two
        // landed on readings up to an hour apart and the station rows vanished. Narrowing here
        // reuses the single query instead of issuing a second one.
        val resolutionWindow = CurrentTemperatureResolver.resolutionWindowMs(
            com.weatherwidget.shared.util.WeatherTimeUtils.liveEpochMs(ctx.now),
        )
        val sharedObservations =
            observations.filter { it.timestamp in resolutionWindow }.map { it.toReading() }
        val sharedHourlyForecasts =
            ctx.hourlyForecasts
                .filter { it.dateTime in resolutionWindow }
                .map { it.toHourlyForecast() }
        val personalStationWeight = ctx.stateManager.getPersonalStationWeight()

        val content =
            TodayColumnOverlayContentResolver.resolveAt(
                observations = sharedObservations,
                hourlyForecasts = sharedHourlyForecasts,
                displaySourceId = ctx.displaySource.id,
                userLat = lat,
                userLon = lon,
                nowMs = nowMs,
                observedAt = observedAt,
                currentObservedTemp = headerState.observedTemp,
                personalStationWeight = personalStationWeight,
                useCelsius = ctx.stateManager.useCelsius(),
                // The overlay delta row is the FORECAST delta (it swapped places with the header,
                // which now shows the yesterday delta).
                forecastDelta = headerState.appliedDelta,
                showForecastDelta = showDelta,
                showDominantStationTemp = showDominantTemp,
                // Must match the producer of `observedAt` (CurrentTempResolver), or the two blends
                // disagree on which reading is latest and the station rows are dropped.
                lookaheadHours = CurrentTemperatureResolver.RESOLUTION_LOOKAHEAD_HOURS,
            ) ?: return null
        val dominant = content.dominantContribution?.contribution
        ctx.appLogDao.log(
            "TODAY_OVERLAY",
            "widget=${ctx.appWidgetId} observedAt=$observedAt " +
                "delta=${content.deltaValueText} dominantTemp=${content.dominantTempText} " +
                "flags=delta:${onOff(showDelta)},temp:${onOff(showDominantTemp)} " +
                "dominantNullReason=${content.dominantNullReason} obsRows=${sharedObservations.size} " +
                "stationId=${dominant?.stationId} dominantWeight=${dominant?.weightShare} " +
                "rawTemp=${dominant?.rawTemp} resolvedTemp=${dominant?.resolvedTemp}",
            "VERBOSE",
        )
        return DailyForecastGraphRenderer.TodayOverlayRenderData(
            deltaValueText = content.deltaValueText,
            deltaCaptionText = content.deltaCaptionText,
            deltaColorArgb =
                headerState.observedTemp?.let(ForecastDeltaLabel::colorArgb)
                    ?: 0xE6FFFFFF.toInt(),
            dominantTempText = content.dominantTempText,
            previousZones = overlayZonesFor(ctx.appWidgetId),
        )
    }

    /**
     * Last render's overlay zones per widget, feeding the planner's hysteresis.
     *
     * Deliberately in-memory rather than persisted: the flapping this prevents is between
     * consecutive renders in one process, and a stale zone recalled after a restart would be worse
     * than none. A cold start simply gets the unconstrained optimum.
     */
    private val overlayZones =
        java.util.Collections.synchronizedMap(
            mutableMapOf<Int, Map<String, TodayColumnOverlayPlanner.Zone>>(),
        )

    private fun overlayZonesFor(appWidgetId: Int): Map<String, TodayColumnOverlayPlanner.Zone> =
        overlayZones[appWidgetId].orEmpty()

    /** Records the zones the planner chose so the next render can prefer them. */
    fun rememberOverlayZones(
        appWidgetId: Int,
        placements: List<DailyForecastGraphRenderer.TodayOverlayPlacementDebug>,
    ) {
        if (placements.isEmpty()) return
        if (placements.any { it.fromLastResort }) return
        overlayZones[appWidgetId] =
            placements.mapNotNull { placement ->
                runCatching { TodayColumnOverlayPlanner.Zone.valueOf(placement.zone) }
                    .getOrNull()
                    ?.let { placement.key to it }
            }.toMap()
    }

    private fun logGraphDayIconDetails(
        context: Context,
        appWidgetId: Int,
        displayDays: List<DailyForecastGraphRenderer.DayData>,
        metadataByDate: Map<LocalDate, DailyViewLogic.PreparedGraphDay>,
    ) {
        displayDays.forEachIndexed { index, day ->
            // columnIndex is always set by DailyViewLogic; fallback to list position for safety
            val colIndex = day.columnIndex ?: index
            val iconRes = day.iconRes
            val iconName =
                iconRes?.let {
                    runCatching { context.resources.getResourceEntryName(it) }.getOrNull()
                } ?: "null"
            Log.d(
                TAG,
                "graphDay widget=$appWidgetId col=${colIndex + 1} date=${day.date} " +
                    "isToday=${day.isToday} iconRes=$iconRes iconName=$iconName " +
                    "isRainy=${iconRes?.let(WeatherIconMapper::isPrecipitation) ?: false} " +
                    "isCloudEligible=${iconRes?.let(WeatherIconMapper::isCloudForecastEligible) ?: false} " +
                    "hasRainForecast=${metadataByDate[day.date]?.hasRainForecast ?: false}",
            )
        }
    }

    private suspend fun loadTodaySourceObservations(
        database: WeatherDatabase,
        today: LocalDate,
        lat: Double,
        lon: Double,
        displaySource: WeatherSource,
    ): List<ObservationEntity> {
        val zoneId = ZoneId.systemDefault()
        val startMs = today.atStartOfDay(zoneId).toInstant().toEpochMilli()
        val endMs = today.plusDays(1).atStartOfDay(zoneId).toInstant().toEpochMilli()
        return database.observationDao()
            // Scoped to exactly what the filter below keeps. This one is a plain `api` equality
            // rather than ActualsReadScope: the caller wants THIS source's own rows, not the
            // provider it may borrow actuals from, and GENERIC_GAP is a forecast filler with no
            // observation to contribute.
            .getObservationsInRange(startMs, endMs, lat, lon, setOf(displaySource.id))
            .filter { it.api == displaySource.id && it.stationId != NwsBlend.STATION_ID }
    }

    @VisibleForTesting
    internal fun buildTodayHighProvenanceMessage(
        appWidgetId: Int,
        today: LocalDate,
        displaySource: WeatherSource,
        forecastWeather: ForecastEntity?,
        dailyActual: DailyHistory?,
        todayDay: DailyForecastGraphRenderer.DayData,
        currentTemp: Float?,
        observedAt: Long?,
        observations: List<ObservationEntity>,
    ): String = DailyTodayProvenanceReporter.buildTodayHighProvenanceMessage(
        appWidgetId = appWidgetId,
        today = today,
        displaySource = displaySource,
        forecastWeather = forecastWeather,
        dailyActual = dailyActual,
        todayDay = todayDay,
        currentTemp = currentTemp,
        observedAt = observedAt,
        observations = observations,
    )
}
