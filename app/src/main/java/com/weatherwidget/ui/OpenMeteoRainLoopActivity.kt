package com.weatherwidget.ui

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.res.ColorStateList
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.format.DateFormat
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.weatherwidget.R
import com.weatherwidget.shared.rainmap.RainGridRepository
import com.weatherwidget.shared.rainmap.RainLayer
import com.weatherwidget.shared.rainmap.RainLoopSpeed
import com.weatherwidget.shared.rainmap.RainLoopTime
import com.weatherwidget.shared.rainmap.RainMapFormatting
import com.weatherwidget.shared.rainmap.RainMapSession
import com.weatherwidget.shared.rainmap.RainMapState
import com.weatherwidget.shared.rainmap.RainMapStyle
import com.weatherwidget.util.FriendlyLocationName
import com.weatherwidget.util.SharedPreferencesUtil
import com.weatherwidget.widget.ActiveLocationResolver
import com.weatherwidget.widget.WeatherWidgetProvider
import com.weatherwidget.widget.WidgetStateManager
import dagger.hilt.android.AndroidEntryPoint
import io.ktor.client.HttpClient
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import javax.inject.Inject
import kotlin.math.roundToInt

/**
 * The precipitation pill's global rain map loop: thin Android shell over `:shared` [RainMapSession],
 * [RainMapFormatting], and [RainMapStyle]. Desktop twin: `OpenMeteoRainLoopWindow`.
 */
@AndroidEntryPoint
class OpenMeteoRainLoopActivity : AppCompatActivity() {

    @Inject lateinit var httpClient: HttpClient

    private lateinit var map: RainMapView
    private lateinit var tvLocation: TextView
    private lateinit var tvSource: TextView
    private lateinit var tvTime: TextView
    private lateinit var tvHere: TextView
    private lateinit var progress: ProgressBar
    private lateinit var legend: LinearLayout
    private lateinit var seek: SeekBar
    private lateinit var btnPlay: Button
    private lateinit var btnAmount: Button
    private lateinit var btnChance: Button
    private lateinit var btnTotal: Button
    private lateinit var sbSpeed: SeekBar
    private lateinit var tvSpeed: TextView
    private lateinit var btnZoom: Button

    private lateinit var session: RainMapSession
    private var location: Pair<Double, Double>? = null
    private var lastLegendLayer: RainLayer? = null

    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            session.advanceTick()
            handler.postDelayed(this, RainMapSession.TICK_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_open_meteo_rain_loop)
        map = findViewById(R.id.rain_map)
        tvLocation = findViewById(R.id.tv_location)
        tvSource = findViewById(R.id.tv_source)
        tvTime = findViewById(R.id.tv_time)
        tvHere = findViewById(R.id.tv_here)
        progress = findViewById(R.id.progress_loading)
        legend = findViewById(R.id.legend)
        seek = findViewById(R.id.sb_timeline)
        btnPlay = findViewById(R.id.btn_play_pause)
        btnAmount = findViewById(R.id.btn_layer_amount)
        btnChance = findViewById(R.id.btn_layer_chance)
        btnTotal = findViewById(R.id.btn_layer_total)
        sbSpeed = findViewById(R.id.sb_speed)
        tvSpeed = findViewById(R.id.tv_speed_value)
        btnZoom = findViewById(R.id.btn_zoom)
        btnZoom.backgroundTintList = ColorStateList.valueOf(RainMapStyle.BUTTON_IDLE_ARGB)

        val savedSpeed = SharedPreferencesUtil.getPrefs(this, PREFS)
            .getFloat(KEY_SECONDS_PER_HOUR, RainLoopSpeed.DEFAULT_SECONDS)
        val cache = File(cacheDir, "rain_grid")
        val repo = testRepositoryFactory?.invoke(cache) ?: RainGridRepository(httpClient, cache)
        session = RainMapSession(repo = repo, initialSecondsPerHour = savedSpeed)

        findViewById<View>(R.id.btn_back).setOnClickListener { finish() }
        btnPlay.setOnClickListener { session.togglePlay() }
        findViewById<View>(R.id.btn_now).setOnClickListener { session.jumpToNow() }
        btnAmount.setOnClickListener { session.selectLayer(RainLayer.AMOUNT) }
        btnChance.setOnClickListener { session.selectLayer(RainLayer.CHANCE) }
        btnTotal.setOnClickListener { session.selectLayer(RainLayer.TOTAL) }
        btnZoom.setOnClickListener {
            val loc = location ?: return@setOnClickListener
            lifecycleScope.launch { session.toggleZoom(loc.first, loc.second) }
        }

        sbSpeed.progress = (RainLoopSpeed.fractionOf(session.state.value.secondsPerHour) * sbSpeed.max).roundToInt()
        sbSpeed.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) session.setSpeed(RainLoopSpeed.secondsAt(progress / sbSpeed.max.toFloat()))
            }
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {
                SharedPreferencesUtil.getPrefs(this@OpenMeteoRainLoopActivity, PREFS)
                    .edit()
                    .putFloat(KEY_SECONDS_PER_HOUR, session.state.value.secondsPerHour)
                    .apply()
            }
        })

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) session.seekTo(progress / SEEK_STEPS_PER_HOUR.toDouble())
            }
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })

        lifecycleScope.launch {
            session.state.collect { renderState(it) }
        }

        val loc = resolveLocation()
        if (loc == null) {
            progress.visibility = View.GONE
            tvSource.text = getString(R.string.sim_loop_no_location)
            return
        }
        val label = ActiveLocationResolver.chosenLabel(this) ?: FriendlyLocationName.cached(this, loc.first, loc.second)
        val place = label?.split(",")?.firstOrNull()?.trim() ?: getString(R.string.rain_loop_current_location)
        tvLocation.text = "📍 $place"
        map.pinLabel = place
        location = loc
        lifecycleScope.launch { session.load(loc.first, loc.second) }
    }

    override fun onResume() {
        super.onResume()
        handler.post(tick)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(tick)
    }

    private fun resolveLocation(): Pair<Double, Double>? =
        if (intent.hasExtra(EXTRA_LAT) && intent.hasExtra(EXTRA_LON)) {
            intent.getDoubleExtra(EXTRA_LAT, 0.0) to intent.getDoubleExtra(EXTRA_LON, 0.0)
        } else {
            ActiveLocationResolver.current(this) ?: run {
                val ids = AppWidgetManager.getInstance(this).getAppWidgetIds(ComponentName(this, WeatherWidgetProvider::class.java))
                val state = WidgetStateManager(this)
                ids.toList().firstNotNullOfOrNull { state.getStoredWidgetLocation(it) }
            }
        }

    private fun renderState(state: RainMapState) {
        progress.visibility = if (state.loading) View.VISIBLE else View.GONE
        btnPlay.setText(if (state.playing) R.string.rain_loop_pause else R.string.rain_loop_play)
        btnZoom.setText(if (state.detail) R.string.rain_map_zoom_out else R.string.rain_map_zoom_in)
        tvSpeed.text = getString(R.string.rain_map_speed_value, RainLoopSpeed.formatSeconds(state.secondsPerHour))

        val active = ColorStateList.valueOf(RainMapStyle.BUTTON_ACTIVE_ARGB)
        val idle = ColorStateList.valueOf(RainMapStyle.BUTTON_IDLE_ARGB)
        btnAmount.backgroundTintList = if (state.layer == RainLayer.AMOUNT) active else idle
        btnChance.backgroundTintList = if (state.layer == RainLayer.CHANCE) active else idle
        btnTotal.backgroundTintList = if (state.layer == RainLayer.TOTAL) active else idle

        if (lastLegendLayer != state.layer) {
            lastLegendLayer = state.layer
            rebuildLegend(state.layer)
        }

        val err = state.error
        val g = state.grid
        when {
            err != null -> {
                tvSource.text = getString(R.string.sim_loop_error_tap_retry, rainLoopErrorText(this, err))
                tvSource.setTextColor(RainMapStyle.ERROR_TEXT_ARGB)
                tvSource.setOnClickListener {
                    val loc = location ?: return@setOnClickListener
                    lifecycleScope.launch { session.load(loc.first, loc.second) }
                }
            }
            g != null -> {
                tvSource.setOnClickListener(null)
                tvSource.setTextColor(RainMapStyle.MUTED_TEXT_ARGB)
                val fetched = RainLoopTime.formatShortClock(
                    g.fetchedAtMs,
                    locale = Locale.getDefault(),
                    use24HourClock = DateFormat.is24HourFormat(this),
                )
                tvSource.text = getString(R.string.rain_map_source_fetched, fetched)
            }
            state.loading -> {
                tvSource.setOnClickListener(null)
                tvSource.setTextColor(RainMapStyle.MUTED_TEXT_ARGB)
                tvSource.setText(R.string.rain_loop_loading)
            }
        }

        if (g != null) {
            if (map.grid !== g) map.grid = g
            map.layer = state.layer
            map.hourPos = state.pos
            seek.max = (g.times.size - 1).coerceAtLeast(0) * SEEK_STEPS_PER_HOUR
            seek.progress = (state.pos * SEEK_STEPS_PER_HOUR).roundToInt()

            val readout = RainMapFormatting.readout(
                grid = g,
                layer = state.layer,
                pos = state.pos,
                locale = Locale.getDefault(),
                use24HourClock = DateFormat.is24HourFormat(this),
            )
            tvTime.text = getString(R.string.rain_loop_valid, readout.validTimeText)
            val amountWithUnit = "${readout.amountNumber} ${unitText(readout.unit)}"
            tvHere.text = if (readout.isTotal) {
                getString(R.string.rain_map_here_total, amountWithUnit, "${readout.chancePercent}%")
            } else {
                getString(R.string.rain_map_here, amountWithUnit, "${readout.chancePercent}%")
            }
        }
    }

    private fun unitText(unit: RainMapFormatting.UnitKind): String = when (unit) {
        RainMapFormatting.UnitKind.NONE -> ""
        RainMapFormatting.UnitKind.RATE_IN -> getString(R.string.rain_map_unit_in)
        RainMapFormatting.UnitKind.RATE_MM -> getString(R.string.rain_map_unit_mm)
        RainMapFormatting.UnitKind.TOTAL_IN -> getString(R.string.rain_map_unit_total_in)
        RainMapFormatting.UnitKind.TOTAL_MM -> getString(R.string.rain_map_unit_total_mm)
    }

    private fun rebuildLegend(layer: RainLayer) {
        legend.removeAllViews()
        val density = resources.displayMetrics.density
        val model = RainMapFormatting.legend(layer, RainMapFormatting.useInches())
        for (swatch in model.swatches) {
            legend.addView(
                TextView(this).apply {
                    text = " ${swatch.label} "
                    textSize = 11f
                    setTextColor(RainMapStyle.LEGEND_TEXT_ARGB)
                    setBackgroundColor(swatch.argb)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { marginEnd = (4 * density).toInt() }
                },
            )
        }
        val unitLabel = unitText(model.unit)
        if (unitLabel.isNotEmpty()) {
            legend.addView(
                TextView(this).apply {
                    text = unitLabel
                    textSize = 11f
                    setTextColor(RainMapStyle.MUTED_TEXT_ARGB)
                },
            )
        }
    }

    companion object {
        const val EXTRA_LAT = "extra_lat"
        const val EXTRA_LON = "extra_lon"

        internal const val PREFS = "weather_prefs"
        internal const val KEY_SECONDS_PER_HOUR = "rain_map_seconds_per_hour"
        private const val SEEK_STEPS_PER_HOUR = 10

        @VisibleForTesting
        internal var testRepositoryFactory: ((File) -> RainGridRepository)? = null
    }
}
