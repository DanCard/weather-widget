package com.weatherwidget.ui

import android.Manifest
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.Button
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.location.LocationServices
import com.weatherwidget.R
import com.weatherwidget.data.local.AppLogDao
import com.weatherwidget.data.local.log
import com.weatherwidget.widget.DebugLocationOverride
import com.weatherwidget.widget.GpsResampler
import com.weatherwidget.widget.WeatherWidgetProvider
import com.weatherwidget.widget.WidgetStateManager
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import javax.inject.Inject

import androidx.appcompat.app.AlertDialog

@AndroidEntryPoint
class MainActivity : AppCompatActivity() {

    @Inject
    lateinit var gpsResampler: GpsResampler

    @Inject
    lateinit var appLogDao: AppLogDao

    @Inject
    lateinit var widgetStateManager: WidgetStateManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Diagnostic: MainActivity should normally only open from the launcher icon. On Samsung,
        // tapping a widget "dead zone" (no PendingIntent) sometimes makes One UI Home fall back to
        // launching this LAUNCHER activity. The tap never reaches our widget code, so the only place
        // to observe it is here. Log launch provenance so the next stray launch can be confirmed by
        // correlating MAIN_LAUNCH against the widget CLICK_* rows in app_logs.
        logLaunchProvenance("onCreate", savedInstanceState == null)
        // Open the full-screen interactive weather viewer directly when launched from the app icon.
        startActivity(FullscreenWidgetActivity.intent(this))
        finish()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        logLaunchProvenance("onNewIntent", freshCreate = false)
    }

    private fun logLaunchProvenance(reason: String, freshCreate: Boolean) {
        val launchIntent = intent
        val message = buildString {
            append("reason=$reason")
            append(" referrer=${referrer?.toString()}")
            append(" action=${launchIntent?.action}")
            append(" categories=${launchIntent?.categories}")
            append(" flags=0x${Integer.toHexString(launchIntent?.flags ?: 0)}")
            append(" component=${launchIntent?.component?.flattenToShortString()}")
            append(" extras=${launchIntent?.extras?.keySet()}")
            append(" freshCreate=$freshCreate taskId=$taskId")
            append(" views=${widgetViewModeSnapshot()}")
        }
        lifecycleScope.launch {
            appLogDao.log("MAIN_LAUNCH", message, "INFO")
        }
    }

    /**
     * Each widget's stored [com.weatherwidget.widget.ViewMode] at launch time, as "id:MODE" pairs.
     * A launcher-fallback launch means the tap never reached our code, so this is the only record of
     * what the widget was showing when the touch was hijacked — the mode determines which zones were
     * VISIBLE (graph modes bind the home icon; DAILY hides it via DailyVisibilityManager).
     * Only runs on MainActivity launches, which are rare, so it cannot swamp app_logs.
     */
    private fun widgetViewModeSnapshot(): String =
        try {
            AppWidgetManager.getInstance(this)
                .getAppWidgetIds(ComponentName(this, WeatherWidgetProvider::class.java))
                .joinToString(",") { "$it:${widgetStateManager.getViewMode(it)}" }
                .ifEmpty { "none" }
        } catch (e: Exception) {
            "error=${e.javaClass.simpleName}"
        }

    private fun setupViews() {
        findViewById<Button>(R.id.grant_permission_button).setOnClickListener {
            startPermissionFlow()
        }

        findViewById<Button>(R.id.view_privacy_policy_button).setOnClickListener {
            showPrivacyPolicyDialog()
        }

        findViewById<Button>(R.id.open_settings_button).setOnClickListener {
            startActivity(
                SettingsActivity.createIntent(
                    this,
                    com.weatherwidget.shared.util.BugReportFormat.ORIGIN_MAIN,
                ),
            )
        }

        findViewById<Button>(R.id.open_months_view_button).setOnClickListener {
            startActivity(MonthsViewActivity.intent(this))
        }
    }

    private fun updatePermissionVisibility() {
        val fineLocationGranted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        val backgroundLocationGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContextCompat.checkSelfPermission(
                this, Manifest.permission.ACCESS_BACKGROUND_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

        findViewById<View>(R.id.location_disclosure_card).visibility =
            if (fineLocationGranted && backgroundLocationGranted) View.GONE else View.VISIBLE
    }

    private fun startPermissionFlow() {
        val fineLocationGranted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        if (!fineLocationGranted) {
            requestForegroundLocation()
        } else {
            checkAndRequestBackgroundLocation()
        }
    }

    private fun requestForegroundLocation() {
        val permissions = arrayOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        ActivityCompat.requestPermissions(this, permissions, 1001)
    }

    private fun checkAndRequestBackgroundLocation() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val backgroundLocationGranted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.ACCESS_BACKGROUND_LOCATION
            ) == PackageManager.PERMISSION_GRANTED

            if (!backgroundLocationGranted) {
                showBackgroundLocationDisclosureDialog()
            }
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
                    1002
                )
            }
            .setNegativeButton(R.string.no_thanks, null)
            .show()
    }

    private fun showPrivacyPolicyDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.privacy_policy_title)
            .setMessage(R.string.privacy_policy_body)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        getResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, getResults)
        when (requestCode) {
            1001 -> {
                val fineLocationGranted = getResults.getOrNull(
                    permissions.indexOf(Manifest.permission.ACCESS_FINE_LOCATION)
                ) == PackageManager.PERMISSION_GRANTED

                if (fineLocationGranted) {
                    checkAndRequestBackgroundLocation()
                    maybeFollowDeviceLocation()
                }
                updatePermissionVisibility()
            }
            1002 -> {
                updatePermissionVisibility()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updatePermissionVisibility()
        maybeFollowDeviceLocation()
    }

    /**
     * Follows the device from the cached Fused last-known location — never an active GPS fix, which
     * would trigger Samsung's "app got your precise location" notice. A different site is applied
     * immediately (there is no candidate; see
     * `plans/260828-remove-the-location-handoff-policy.md`). If the cache is empty this no-ops, and
     * [GpsResampler.followDeviceIfMoved] skips when the user pinned a location
     * ([LocationMode.FIXED][com.weatherwidget.util.LocationMode]) so deliberate choices are
     * never overwritten.
     *
     * Reads through [GpsResampler.awaitLastLocation] rather than calling the Fused client here.
     * This used to be its own `getFusedLocationProviderClient(this).lastLocation` call — a second
     * implementation of "read the passive fix" that silently diverged from the one every other path
     * uses, and in particular did not honour [DebugLocationOverride], so the foreground path could
     * not be driven on an emulator while the background path could.
     */
    private fun maybeFollowDeviceLocation() {
        val fineLocationGranted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!fineLocationGranted) return

        lifecycleScope.launch {
            val location = GpsResampler.awaitLastLocation(this@MainActivity) ?: return@launch
            gpsResampler.followDeviceIfMoved(
                this@MainActivity,
                location.latitude,
                location.longitude,
                trigger = "foreground",
            )
        }
    }
}
