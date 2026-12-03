package com.weatherwidget.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import com.weatherwidget.R
import com.weatherwidget.WeatherWidgetApp
import com.weatherwidget.data.local.ForecastEntity
import com.weatherwidget.data.local.HourlyForecastEntity
import com.weatherwidget.data.local.LocationMatch
import com.weatherwidget.data.local.ObservationEntity
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.local.log
import com.weatherwidget.data.repository.WeatherRepository
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.ui.ConfigActivity
import com.weatherwidget.widget.handlers.WidgetRequestCodes
import com.weatherwidget.widget.handlers.CurrentTempResolver
import com.weatherwidget.widget.handlers.GraphDataLoader
import com.weatherwidget.widget.handlers.CloudCoverViewHandler
import com.weatherwidget.widget.handlers.DailyViewHandler
import com.weatherwidget.widget.handlers.ObservationData
import com.weatherwidget.widget.handlers.PrecipViewHandler
import com.weatherwidget.widget.handlers.TemperatureViewHandler
import com.weatherwidget.widget.handlers.WeatherData
import com.weatherwidget.widget.handlers.WidgetSizeCalculator
import com.weatherwidget.widget.handlers.setupSettingsShortcut
import com.weatherwidget.shared.util.HourLabelFormatter
import java.time.LocalDate
import java.time.LocalDateTime

object WidgetRenderer {

    private const val TAG = "WidgetRenderer"

    /**
     * For each widget with a full DAILY graph paint in the *current process*, the local date that
     * paint was drawn for. The DAILY view skips the expensive rebuild on opportunistic UI-only
     * repaints (see [shouldSkipDailyUiOnlyRepaint]); that skip is only safe while a real graph for
     * TODAY is on screen. After a force-stop / fresh process / app update the widget shows the
     * "Loading…" placeholder and the first update is often UI-only. Skipping then would strand it on
     * "Loading…". Cleared implicitly when the process dies.
     */
    private val dailyPaintedForDate: MutableMap<Int, LocalDate> =
        java.util.concurrent.ConcurrentHashMap()

    /**
     * The rain-now icon ([rainNowKey]: level and drop count, or `off`) each widget's last DAILY paint
     * drew. A UI-only repaint that would skip still paints when the one resolved now differs: the dots
     * otherwise outlived a radar sample that aged out (Fold 4, 2026-11-30 20:58/21:00 ticks
     * `skipped_ui_only`; plans/261130-rain-now-stale-frame-outranks-dry.md).
     */
    private val dailyPaintedRainNow: MutableMap<Int, String> =
        java.util.concurrent.ConcurrentHashMap()

    /** Force the next UI-only DAILY repaint to rebuild rather than skipping on same-day cache. */
    internal fun invalidateDailyPaintCache() {
        dailyPaintedForDate.clear()
        dailyPaintedRainNow.clear()
    }

    /**
     * Whether a UI-only DAILY repaint may skip the rebuild: only when the graph on screen was painted
     * this process for [today]. No entry: the widget may be on "Loading…". An older date: the window
     * has rolled over, and this repaint (the midnight one `UIUpdateIntervalStrategy` schedules) is
     * the one that shifts the dates. Keying on the date rather than the alarm also rolls the window
     * on the first UI tick after a screen-off midnight. Before this, the midnight repaint was skipped
     * like any other and the dates stayed put until the next fetch
     * (plans/261005-android-daily-view-skips-midnight-rollover-repaint.md). Pure so it is
     * unit-testable without a Context/AppWidgetManager.
     */
    @androidx.annotation.VisibleForTesting
    internal fun shouldSkipDailyUiOnlyRepaint(
        uiOnly: Boolean,
        paintedForDate: LocalDate?,
        today: LocalDate,
        rainNowChanged: Boolean = false,
    ): Boolean = uiOnly && paintedForDate == today && !rainNowChanged

    /** The [dailyPaintedRainNow] key: `LIGHT/4`, so a new drop count repaints too (plans/261203-radar-gradient-drop-count.md). */
    internal fun rainNowKey(now: com.weatherwidget.shared.observations.RainNow.Now?): String =
        now?.let { "${it.level.name}/${it.drops}" } ?: "off"

    /** Views that render from `sourceFilteredHourly`, so a missing display source empties them. */
    private val HOURLY_SOURCED_VIEW_MODES =
        setOf(ViewMode.TEMPERATURE, ViewMode.PRECIPITATION, ViewMode.CLOUD_COVER)

    /**
     * Repaints nobody asked for. These may be dropped silently: whatever is on screen stays, and a
     * later paint carries the data forward. The interactive origins are deliberately absent — see
     * [shouldSkipStaleSourcePaint].
     */
    private val BACKGROUND_PAINT_ORIGINS = setOf(
        WidgetPushDispatcher.Origin.WORKER_FETCH,
        WidgetPushDispatcher.Origin.WORKER_CACHE,
        WidgetPushDispatcher.Origin.UI_ONLY,
    )

    /**
     * Whether a repaint carrying zero rows for the display source should be dropped instead of
     * painted.
     *
     * [sourceMissingFromLoad] means the loaded set held rows for OTHER sources but none for this
     * one, which is *proof* the loader never asked for this source — not evidence the API lacks it.
     * Painting it anyway draws "Cloud data unavailable" / a blank curve. On 2026-09-01 that empty
     * frame landed 265ms after the user's own correct one and sat on screen for 40 minutes, because
     * nothing repaints an idle widget.
     *
     * Four conditions, each load-bearing:
     * - [sourceMissingFromLoad]: without it there is nothing wrong with the rows.
     * - [viewMode] in [HOURLY_SOURCED_VIEW_MODES]: DAILY renders from `unifiedHourlyForecasts` and
     *   the forecast list, so the flag says nothing about what it would draw.
     * - [origin] in [BACKGROUND_PAINT_ORIGINS]: a USER_INTERACTION or ACTION_REFRESH paint re-reads
     *   the rows for the source the user just selected, so a miss there is a GENUINE upstream gap
     *   and the message is the correct, honest output. Skipping those would replace a true "no data"
     *   with a silently stale graph.
     * - [hasPaintedBody]: a widget with no real body this process may be sitting on the "Loading…"
     *   placeholder; skipping would strand it there. Same trap [shouldSkipDailyUiOnlyRepaint] guards.
     *
     * Pure so it is unit-testable without a Context/AppWidgetManager.
     */
    @androidx.annotation.VisibleForTesting
    internal fun shouldSkipStaleSourcePaint(
        sourceMissingFromLoad: Boolean,
        viewMode: ViewMode,
        origin: WidgetPushDispatcher.Origin,
        hasPaintedBody: Boolean,
    ): Boolean =
        sourceMissingFromLoad &&
            HOURLY_SOURCED_VIEW_MODES.contains(viewMode) &&
            BACKGROUND_PAINT_ORIGINS.contains(origin) &&
            hasPaintedBody

    /** Test hook: reset the process-scoped paint tracker between cases. */
    @androidx.annotation.VisibleForTesting
    internal fun resetPaintTrackingForTest() = invalidateDailyPaintCache()

    @androidx.annotation.VisibleForTesting
    internal fun dailyPaintedRainNowForTest(appWidgetId: Int): String? = dailyPaintedRainNow[appWidgetId]

    @androidx.annotation.VisibleForTesting
    internal fun markDailyPaintedForTest(appWidgetId: Int, date: LocalDate = LocalDate.now()) {
        dailyPaintedForDate[appWidgetId] = date
    }

    @androidx.annotation.VisibleForTesting
    internal fun hasDailyPaintedForTest(appWidgetId: Int): Boolean =
        dailyPaintedForDate.containsKey(appWidgetId)

    @androidx.annotation.VisibleForTesting
    internal fun dailyPaintedDateForTest(appWidgetId: Int): LocalDate? = dailyPaintedForDate[appWidgetId]

    /**
     * Header chrome for every full-push placeholder (Loading, No location, Tap to refresh,
     * Getting weather for…).
     *
     * `widget_weather.xml` ships its header populated — `current_temp="72°"`, `api_source="NWS"`,
     * the gear and the nav arrows all visible — and none of the placeholder painters used to touch
     * it. What showed there was therefore either those XML defaults (a fresh inflate) or whatever
     * the previous render had left (a launcher `reapply()` over the live tree, where untouched views
     * keep their old state): "72° / NWS" over "Tap to refresh", or the hourly view's icons over
     * "Getting weather for Denver…". Neither is true, and the arrows and gear had no PendingIntent,
     * so a tap on them fell through to the root (One UI: to MainActivity).
     *
     * Blank the data views, hide the controls that mean nothing without data, and keep the settings
     * gear — bound for real — so every placeholder offers a way to Settings → Set Location….
     */
    private fun applyPlaceholderChrome(context: Context, views: RemoteViews, appWidgetId: Int) {
        views.setTextViewText(R.id.current_temp, "")
        views.setTextViewText(R.id.api_source, "")
        views.setTextViewText(R.id.text_mode_api_source, "")
        listOf(
            R.id.current_temp_delta, R.id.current_temp_delta_label, R.id.weather_icon, R.id.weather_icon_touch_zone,
            R.id.precip_touch_zone, R.id.hourly_center_header_container, R.id.api_touch_zone,
            R.id.text_mode_api_source_container, R.id.text_mode_api_touch_zone,
            R.id.nav_left, R.id.nav_left_zone, R.id.nav_right, R.id.nav_right_zone,
        ).forEach { views.setViewVisibility(it, View.GONE) }
        views.setViewVisibility(R.id.top_right_header_container, View.VISIBLE)
        views.setViewVisibility(R.id.settings_icon, View.VISIBLE)
        views.setViewVisibility(R.id.settings_touch_zone, View.VISIBLE)
        setupSettingsShortcut(context, views, appWidgetId)
    }

    suspend fun updateWidgetLoading(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        origin: WidgetPushDispatcher.Origin = WidgetPushDispatcher.Origin.LOADING,
    ) {
        val views = RemoteViews(context.packageName, R.layout.widget_weather)
        views.setViewVisibility(R.id.text_container, View.VISIBLE)
        views.setViewVisibility(R.id.graph_view, View.GONE)
        applyPlaceholderChrome(context, views, appWidgetId)
        views.setTextViewText(R.id.day2_label, context.getString(R.string.today))
        views.setTextViewText(R.id.day2_high, "--°")
        views.setTextViewText(R.id.day2_low, context.getString(R.string.widget_loading))
        Log.d(TAG, "WIDGET_PAINT widget=$appWidgetId caller=loading origin=${origin.name} state=loading thread=${Thread.currentThread().name}")
        WidgetPushDispatcher.push(
            appWidgetManager = appWidgetManager,
            appWidgetId = appWidgetId,
            views = views,
            partialPush = false,
            caller = "LOADING",
            appLogDao = WeatherDatabase.getDatabase(context).appLogDao(),
            origin = origin,
        )
    }

    /**
     * Shown when no location is resolvable at all — no canonical active location, no configured widget
     * location, no cached weather. This is a deliberate dead end, not a transient failure: the app
     * previously fetched and labelled Google HQ here, so a user whose GPS never resolved was shown
     * Mountain View's weather as if it were their own.
     *
     * **The tap has to be wired here.** This is a full push of a fresh view tree, so every
     * PendingIntent from the last render is gone — including `setupDeadZoneCatchAll`, without which a
     * Samsung launcher sends an unclaimed tap to MainActivity and every other launcher does nothing.
     * The message says "tap to set", so the tap opens [ConfigActivity]; with the device-following path
     * possibly blocked, it is the user's only way out of this state.
     *
     * Device following keeps running behind it (`GpsResampler`, driven by the periodic full sync), so
     * a FOLLOW_DEVICE widget can also leave on its own once a fix arrives.
     * Kept deliberately simple — it must never itself throw.
     */
    suspend fun updateWidgetNoLocation(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        origin: WidgetPushDispatcher.Origin = WidgetPushDispatcher.Origin.NO_LOCATION,
    ) {
        try {
            val views = RemoteViews(context.packageName, R.layout.widget_weather)
            views.setViewVisibility(R.id.text_container, View.VISIBLE)
            views.setViewVisibility(R.id.graph_view, View.GONE)
        applyPlaceholderChrome(context, views, appWidgetId)
            views.setTextViewText(R.id.day2_label, context.getString(R.string.today))
            views.setTextViewText(R.id.day2_high, "--°")
            views.setTextViewText(R.id.day2_low, context.getString(R.string.widget_no_location))
            views.setOnClickPendingIntent(R.id.widget_root, setLocationIntent(context, appWidgetId))
            Log.d(TAG, "WIDGET_PAINT widget=$appWidgetId caller=no_location origin=${origin.name} state=no_location thread=${Thread.currentThread().name}")
            WidgetPushDispatcher.push(
                appWidgetManager = appWidgetManager,
                appWidgetId = appWidgetId,
                views = views,
                partialPush = false,
                caller = "NO_LOCATION",
                appLogDao = WeatherDatabase.getDatabase(context).appLogDao(),
                origin = origin,
            )
        } catch (e: Exception) {
            Log.e(TAG, "updateWidgetNoLocation failed for widget=$appWidgetId", e)
        }
    }

    /**
     * Minimal fallback shown when a widget update throws unexpectedly. Without this, a crash mid-update
     * leaves the "Loading..." placeholder on the home screen indefinitely (see [updateWidgetLoading]).
     * Kept deliberately simple — it must never itself throw.
     *
     * "Tap to refresh" was the promise; the intent that makes it true is bound below. Like
     * [updateWidgetNoLocation] this is a full push, so it inherits no PendingIntent from the render it
     * replaced, and the recovery path this placeholder exists to offer was doing nothing at all.
     */
    suspend fun updateWidgetError(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        origin: WidgetPushDispatcher.Origin = WidgetPushDispatcher.Origin.ERROR,
    ) {
        try {
            val views = RemoteViews(context.packageName, R.layout.widget_weather)
            views.setViewVisibility(R.id.text_container, View.VISIBLE)
            views.setViewVisibility(R.id.graph_view, View.GONE)
        applyPlaceholderChrome(context, views, appWidgetId)
            views.setTextViewText(R.id.day2_label, context.getString(R.string.today))
            views.setTextViewText(R.id.day2_high, "--°")
            views.setTextViewText(R.id.day2_low, context.getString(R.string.widget_tap_to_refresh))
            views.setOnClickPendingIntent(R.id.widget_root, errorRefreshIntent(context, appWidgetId))
            Log.d(TAG, "WIDGET_PAINT widget=$appWidgetId caller=error origin=${origin.name} state=error thread=${Thread.currentThread().name}")
            WidgetPushDispatcher.push(
                appWidgetManager = appWidgetManager,
                appWidgetId = appWidgetId,
                views = views,
                partialPush = false,
                caller = "ERROR",
                appLogDao = WeatherDatabase.getDatabase(context).appLogDao(),
                origin = origin,
            )
        } catch (e: Exception) {
            Log.e(TAG, "updateWidgetError failed for widget=$appWidgetId", e)
        }
    }

    /**
     * Shown after a setup-screen location change while the new site's first fetch is in flight —
     * "Getting weather for {place}…". This is the one placeholder that deliberately replaces good-
     * looking content: the render it covers is the *previous* city's, and the user who just tapped
     * Save is looking at the widget asking whether the choice registered. Naming the place answers
     * that; "Loading…" would not. Never used for a follow-device move (see
     * `LocationChangePaintPolicy`) — nobody is watching there and the battery-gated fetch could
     * leave this up for hours.
     *
     * Full push, so like [updateWidgetNoLocation] it must bind its own tap: the root goes to
     * `ACTION_REFRESH`, which re-attempts the fetch and is the way out if the worker never lands.
     * Kept deliberately simple — it must never itself throw.
     */
    suspend fun updateWidgetFetchingLocation(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        placeName: String,
        origin: WidgetPushDispatcher.Origin = WidgetPushDispatcher.Origin.LOADING,
    ) {
        try {
            val views = RemoteViews(context.packageName, R.layout.widget_weather)
            views.setViewVisibility(R.id.text_container, View.VISIBLE)
            views.setViewVisibility(R.id.graph_view, View.GONE)
        applyPlaceholderChrome(context, views, appWidgetId)
            views.setTextViewText(R.id.day2_label, context.getString(R.string.today))
            views.setTextViewText(R.id.day2_high, "--°")
            views.setTextViewText(R.id.day2_low, context.getString(R.string.widget_fetching_location, placeName))
            views.setOnClickPendingIntent(R.id.widget_root, errorRefreshIntent(context, appWidgetId))
            Log.d(
                TAG,
                "WIDGET_PAINT widget=$appWidgetId caller=fetching_location origin=${origin.name} " +
                    "state=fetching_location place=$placeName thread=${Thread.currentThread().name}",
            )
            WidgetPushDispatcher.push(
                appWidgetManager = appWidgetManager,
                appWidgetId = appWidgetId,
                views = views,
                partialPush = false,
                caller = "FETCHING_LOCATION",
                appLogDao = WeatherDatabase.getDatabase(context).appLogDao(),
                origin = origin,
            )
        } catch (e: Exception) {
            Log.e(TAG, "updateWidgetFetchingLocation failed for widget=$appWidgetId", e)
        }
    }

    /**
     * Opens the location setup screen in **global** mode: a location applies to every widget
     * (`applyActiveLocationToAllWidgets`), and global mode plain `finish()`es on save instead of
     * completing a widget-add handshake that nobody started here. The widget id still rides along so
     * the CONFIG breadcrumb attributes the visit.
     */
    @androidx.annotation.VisibleForTesting
    internal fun setLocationIntent(context: Context, appWidgetId: Int): PendingIntent =
        PendingIntent.getActivity(
            context,
            WidgetRequestCodes.setLocation(appWidgetId),
            Intent(context, ConfigActivity::class.java)
                .putExtra(ConfigActivity.EXTRA_GLOBAL_CONFIG, true)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun errorRefreshIntent(context: Context, appWidgetId: Int): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            WidgetRequestCodes.errorRefresh(appWidgetId),
            Intent(context, WidgetActionReceiver::class.java)
                .setAction(WidgetActions.ACTION_REFRESH)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    suspend fun updateWidgetWithData(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        weatherList: List<ForecastEntity>,
        forecastSnapshots: Map<LocalDate, List<ForecastEntity>> = emptyMap(),
        hourlyForecasts: List<HourlyForecastEntity> = emptyList(),
        currentTemps: List<ObservationEntity> = emptyList(),
        dailyActualsBySource: DailyActualsBySource = emptyMap(),
        repository: WeatherRepository? = null,
        startupToken: String? = null,
        /** See [com.weatherwidget.widget.handlers.WeatherData.actualsProvisional]. */
        actualsProvisional: Boolean = false,
        // True for opportunistic UI-only repaints (now-tracking alarm); lets the TEMPERATURE handler
        // skip re-rendering an anchored (static) graph from a narrow now-centered window.
        uiOnly: Boolean = false,
        // True for background (worker-driven) repaints: handlers push via partiallyUpdateAppWidget
        // (in-place patch, no launcher re-inflate flash). See WidgetViewHandler.
        partialPush: Boolean = false,
        origin: WidgetPushDispatcher.Origin = WidgetPushDispatcher.Origin.UNSPECIFIED,
        // A repaint fell due while the screen was off and was skipped outright, so the bitmap on
        // screen may predate any number of fetches. Forces a full rebuild past GraphRepaintGate.
        paintOwed: Boolean = false,
    ) {
        if (!uiOnly) {
            com.weatherwidget.widget.handlers.WidgetInteractionCache.clear()
            com.weatherwidget.data.repository.DailyActualsStore.clearCache()
        }
        val renderStartMs = SystemClock.elapsedRealtime()
        val stateManager = WidgetStateManager(context)
        val viewMode = stateManager.getViewMode(appWidgetId)
        val dimensions = WidgetSizeCalculator.getWidgetSize(context, appWidgetManager, appWidgetId)
        val effectiveViewMode =
            if (dimensions.rows == 1 && viewMode != ViewMode.DAILY) {
                ViewMode.DAILY
            } else {
                viewMode
            }
        Log.d(
            TAG,
            "updateWidgetInternal: widget=$appWidgetId viewMode=$viewMode effectiveViewMode=$effectiveViewMode " +
                "rows=${dimensions.rows} zoom=${stateManager.getZoomWindow(appWidgetId)}",
        )

        val displaySource = stateManager.getCurrentDisplaySource(appWidgetId)
        val zoom = stateManager.getZoomWindow(appWidgetId)
        val now = LocalDateTime.now()
        val hourlyOffset = stateManager.getHourlyOffset(appWidgetId)
        // History views render from a fixed anchor so this automatic refresh doesn't drift them forward;
        // only views that still include the now/fetch-dot point keep tracking live `now`.
        val centerTime = stateManager.resolveHourlyCenterTime(appWidgetId, now, zoom)

        val location = WidgetRenderLocationResolver.resolve(
            stateManager = stateManager,
            appWidgetId = appWidgetId,
            weatherList = weatherList,
            hourlyForecasts = hourlyForecasts,
            currentTemps = currentTemps,
        )
        // Unlike the handler-level fallbacks, this one is not decoration: it is the site every row is
        // unified against. With no configured location and no data carrying one, there is nothing to
        // render, so paint the no-location state instead of unifying against a fabricated coordinate.
        // The worker gates on this too; this is the last line of defence for direct render paths.
        if (location == null) {
            Log.w(TAG, "updateWidgetWithData: no location for widget=$appWidgetId; painting no-location state")
            updateWidgetNoLocation(context, appWidgetManager, appWidgetId)
            return
        }
        val (locationLat, locationLon) = location

        // 1. Pick the coordinate pair in the hourly data closest to our target location, then keep every
        // row at that SAME physical site. We can't use exact float equality: one site accumulates
        // sub-precision fragments across fetches (e.g. 37.4168014 vs 37.4168434, ~tens of metres apart),
        // and exact-matching one fragment silently drops the others — which blanked the forecast line
        // for part of a past day. LocationMatch.sameSite merges those fragments while still excluding a
        // genuinely different marker (e.g. 37.422 vs 37.4168) that would jitter the smoothing.
        val unifiedHourlyForecasts =
            GraphDataLoader.unifyToNearestSite(hourlyForecasts, locationLat, locationLon)

        HourlyUnifyDiagnostic.logIfDiscrepancy(
            context = context,
            appWidgetId = appWidgetId,
            effectiveViewMode = effectiveViewMode,
            origin = origin,
            displaySource = displaySource,
            hourlyForecasts = hourlyForecasts,
            unifiedHourlyForecasts = unifiedHourlyForecasts,
            locationLat = locationLat,
            locationLon = locationLon,
        )

        // The NOW-centred hourly the views resolve their header from, so the current temp is always
        // based on forecasts around NOW, not any scrolled graph window.
        val nowCenteredHourlyForecasts = GraphDataLoader.nowCentred(unifiedHourlyForecasts, now)

        // The rows the render actually draws from, for ObservationWatermark below. When a repository
        // is present (every worker/UI path) `currentTemps` is empty and the observations come from
        // the query below, so the watermark has to follow the same fork — measuring `currentTemps`
        // unconditionally pins it at NONE and the gate never sees new data.
        val observationRows =
            if (repository != null) {
                // Unscoped deliberately: these same rows feed ObservationWatermark, whose gate
                // counts what actually arrived rather than what this source draws. The blend filters
                // by source on its own, so narrowing the read would not change the temperature.
                // From CurrentTempRun.inputWindow (≈ 37.5 h back) for the yesterday delta; the watermark
                // is the newest row, which the earlier start cannot change.
                val inputWindow = com.weatherwidget.widget.CurrentTempRun.inputWindow(now)
                repository.getObservationsInRange(
                    inputWindow.first, inputWindow.last, locationLat, locationLon, apis = null,
                )
            } else {
                currentTemps
            }
        val watermarkRows: List<ObservationEntity> = observationRows
        val graphStyleObs =
            CurrentTempResolver.observeFromRows(
                observations = observationRows,
                hourlyForecasts = unifiedHourlyForecasts,
                displaySource = displaySource,
                lat = locationLat,
                lon = locationLon,
                now = now,
                personalStationWeight = stateManager.getPersonalStationWeight(),
            )
        val observation = graphStyleObs
        // Computed from the same rows the display selects from, so the graph handlers can tell "new
        // reading arrived" from "same data, one minute later" — see ObservationWatermark.
        val dataWatermarkMs = ObservationWatermark.of(watermarkRows, displaySource.id)
        val observationSource =
            when {
                graphStyleObs != null -> "graph_style"
                else -> "none"
            }
        Log.d(
            TAG,
            "currentObservationSelection: widget=$appWidgetId viewMode=$viewMode zoom=$zoom " +
                "source=${displaySource.id} selected=$observationSource " +
                "graphStyleTemp=${graphStyleObs?.temperature} graphStyleObservedAt=${graphStyleObs?.observedAt} graphStyleRowFetchedAt=${graphStyleObs?.rowFetchedAt} " +
                                "finalTemp=${observation?.temperature} finalObservedAt=${observation?.observedAt}",
        )

        // The header rain %'s daily fallback: TODAY's row in every view, as the daily header and the
        // tap path (GraphInteractionRenderer) use — never the panned day's
        // (plans/261119-header-rain-constant-across-views.md).
        val todayDateEpoch = now.toLocalDate().toEpochDay() * WidgetConstants.MS_IN_A_DAY
        val todayPrecip = weatherList
            .find { it.targetDate == todayDateEpoch && it.source == displaySource.id }
            ?.precipProbability

        val sourceFilteredHourly = unifiedHourlyForecasts.filter {
            it.source == displaySource.id || it.source == WeatherSource.GENERIC_GAP.id
        }

        // Carrying hourly rows but NONE for the display source paints an empty graph ("no cloud
        // data", blank curve) and then makes the gap detector burn a forced sync. Two very different
        // causes look identical on screen, so name them here:
        //   * present=<other sources only> → the caller's list was source-scoped to a STALE snapshot.
        //     HourlyForecastLoader.hourlySourceIds() reads every widget's display source BEFORE the
        //     worker fetches; a source toggle during the fetch leaves the list unable to contain the
        //     new source. Self-heals on the next paint. Cross-check HOURLY_SOURCE_SNAPSHOT_STALE.
        //   * present=<display source absent everywhere> with origin=USER_INTERACTION → a genuine
        //     upstream gap; the source really has no rows at this site.
        val sourceMissingFromLoad = sourceFilteredHourly.isEmpty() && unifiedHourlyForecasts.isNotEmpty()
        if (sourceMissingFromLoad) {
            val present = unifiedHourlyForecasts.groupingBy { it.source }.eachCount()
                .entries.sortedByDescending { it.value }
                .joinToString(",") { "${it.key}:${it.value}" }
            WeatherDatabase.getDatabase(context).appLogDao().log(
                "HOURLY_SOURCE_MISS",
                "widget=$appWidgetId view=$effectiveViewMode origin=${origin.name} " +
                    "displaySource=${displaySource.id} unified=${unifiedHourlyForecasts.size} " +
                    "present=$present site=$locationLat,$locationLon",
                "WARN",
            )
        }

        // A background repaint that provably cannot draw this source must not overwrite what is on
        // screen with an empty graph. See shouldSkipStaleSourcePaint.
        if (shouldSkipStaleSourcePaint(
                sourceMissingFromLoad = sourceMissingFromLoad,
                viewMode = effectiveViewMode,
                origin = origin,
                hasPaintedBody = WidgetPushDispatcher.hasFullPushedThisProcess(appWidgetId),
            )
        ) {
            WeatherDatabase.getDatabase(context).appLogDao().log(
                com.weatherwidget.widget.WidgetPerfLogger.TAG_WIDGET_PAINT,
                "widget=$appWidgetId caller=${effectiveViewMode.name} origin=${origin.name} " +
                    "state=skipped_stale_source displaySource=${displaySource.id} " +
                    "unified=${unifiedHourlyForecasts.size} thread=${Thread.currentThread().name}",
            )
            return
        }

        WidgetViewModeDispatcher.dispatch(
            WidgetViewModeDispatcher.DispatchParams(
                context = context,
                appWidgetManager = appWidgetManager,
                appWidgetId = appWidgetId,
                effectiveViewMode = effectiveViewMode,
                stateManager = stateManager,
                sourceFilteredHourly = sourceFilteredHourly,
                nowCenteredHourlyForecasts = nowCenteredHourlyForecasts,
                unifiedHourlyForecasts = unifiedHourlyForecasts,
                weatherList = weatherList,
                forecastSnapshots = forecastSnapshots,
                currentTemps = currentTemps,
                dailyActualsBySource = dailyActualsBySource,
                actualsProvisional = actualsProvisional,
                centerTime = centerTime,
                displaySource = displaySource,
                todayPrecip = todayPrecip,
                observation = observation,
                repository = repository,
                startupToken = startupToken,
                uiOnly = uiOnly,
                partialPush = partialPush,
                origin = origin,
                sourceMissingFromLoad = sourceMissingFromLoad,
                dataWatermarkMs = dataWatermarkMs,
                paintOwed = paintOwed,
                dailyPaintedForDate = dailyPaintedForDate,
                dailyPaintedRainNow = dailyPaintedRainNow,
            )
        )

        val totalMs = SystemClock.elapsedRealtime() - renderStartMs
        val firstPaintAgeMs = WeatherWidgetApp.logFirstPaintOnce(
            appWidgetId = appWidgetId,
            view = effectiveViewMode.toString(),
            path = if (startupToken != null) "startupFastPath" else "full",
        )
        // First paint of this process: persist the cold-start latency to app_logs ONLY when slow, so a
        // future ~20s outlier survives logcat rotation. firstPaintAgeMs is process-age to paint (the
        // 20s symptom), distinct from the per-render totalMs logged below. firstTriggerAgeMs in the
        // message isolates OS-slow-to-deliver vs render-slow.
        if (firstPaintAgeMs >= 0L) {
            WidgetPerfLogger.logIfSlow(
                appLogDao = WeatherDatabase.getDatabase(context).appLogDao(),
                thresholdMs = WidgetPerfLogger.COLD_START_SLOW_MS,
                totalMs = firstPaintAgeMs,
                appLogTag = WidgetPerfLogger.TAG_COLD_START_PERF,
                message = WidgetPerfLogger.kv(
                    "widget" to appWidgetId,
                    "view" to effectiveViewMode,
                    "path" to (if (startupToken != null) "startupFastPath" else "full"),
                    "firstPaintAgeMs" to firstPaintAgeMs,
                    "firstTriggerAgeMs" to WeatherWidgetApp.coldStartTriggerAgeMs(),
                ),
                debugTag = TAG,
            )
        }
        WidgetPerfLogger.logIfSlow(
            appLogDao = WeatherDatabase.getDatabase(context).appLogDao(),
            thresholdMs = WidgetPerfLogger.WIDGET_RENDER_SLOW_MS,
            totalMs = totalMs,
            appLogTag = WidgetPerfLogger.TAG_WIDGET_RENDER_PERF,
            message = WidgetPerfLogger.kv(
                "token" to startupToken,
                "widget" to appWidgetId,
                "view" to effectiveViewMode,
                "storedView" to viewMode,
                "hourlyCount" to unifiedHourlyForecasts.size,
                "forecastCount" to weatherList.size,
                "totalMs" to totalMs,
            ),
            debugTag = TAG,
        )
    }
}
