package com.weatherwidget.widget

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.data.local.AppLogDao
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.repository.FetchMetadata
import com.weatherwidget.shared.contract.ViewingActualsHostContract
import com.weatherwidget.test.category.LongDuration
import io.mockk.mockk
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Prefs half of [ViewingActualsHostContract]; the desktop half is `DesktopViewingActualsHostContractTest` (`:desktop`). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(LongDuration::class)
class PrefsViewingActualsHostContractTest : ViewingActualsHostContract() {
    private val context: Context = ApplicationProvider.getApplicationContext()

    override fun open(isCharging: Boolean, batteryLevel: Int): Fixture {
        context.getSharedPreferences("weather_fetch_metadata", Context.MODE_PRIVATE).edit().clear().commit()
        val manager = WidgetStateManager(context)
        manager.setVisibleSourcesOrder(listOf(WeatherSource.NWS, WeatherSource.OPEN_METEO))
        context.getSharedPreferences(WidgetStateManager.getPrefsNameForTesting(), Context.MODE_PRIVATE)
            .edit().clear().commit()
        manager.setVisibleSourcesOrder(listOf(WeatherSource.NWS, WeatherSource.OPEN_METEO))
        lateinit var fixture: Fixture
        fun makeHost(source: WeatherSource) = ViewingActualsRefresher.AndroidHost(
            stateManager = manager,
            viewedSource = source,
            isCharging = isCharging,
            batteryLevel = batteryLevel,
            lat = LAT,
            lon = LON,
            nowMs = T0,
            lastFeedSuccessMs = { FetchMetadata.getLastCurrentTempFeedSuccessTime(context, it, LAT, LON) },
            appLogDao = mockk<AppLogDao>(relaxed = true),
            fetchSource = { fixture.fetches += it },
        )
        fixture = object : Fixture(makeHost(WeatherSource.NWS)) {
            override fun recordFeedFetch(feedId: String, atMs: Long) =
                FetchMetadata.setLastCurrentTempFeedSuccessTime(context, feedId, LAT, LON, atMs)

            override fun hostForSource(sourceId: String) = makeHost(WeatherSource.fromId(sourceId))
        }
        return fixture
    }
}
