package com.weatherwidget.notify

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.data.local.ObservationEntity
import com.weatherwidget.data.repository.AndroidRadarNowStore
import com.weatherwidget.shared.contract.RainStartWatchHostContract
import com.weatherwidget.shared.notify.RainStartWatchRunner
import com.weatherwidget.test.category.LongDuration
import com.weatherwidget.testutil.TestDatabase
import com.weatherwidget.widget.WidgetStateManager
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(LongDuration::class)
class AndroidRainStartWatchHostContractTest : RainStartWatchHostContract() {

    override fun open(nowMs: Long): Harness {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = TestDatabase.create()
        val stateManager = WidgetStateManager(context)
        val radarStore = AndroidRadarNowStore(context)
        val notifications = mutableListOf<Pair<String, String>>()

        val host = RainStartNotifier.host(
            context = context,
            stateManager = stateManager,
            appLogDao = db.appLogDao(),
            observationDao = db.observationDao(),
            radarStore = radarStore,
            notifyOverride = { title, body ->
                notifications += title to body
                "posted=true"
            },
        )
        return Harness(
            host = host,
            seedObservation = { r ->
                db.observationDao().insertAll(
                    listOf(
                        ObservationEntity(
                            stationId = r.stationId,
                            stationName = r.stationName,
                            timestamp = r.timestamp,
                            temperature = r.temperature,
                            condition = r.condition,
                            locationLat = r.locationLat,
                            locationLon = r.locationLon,
                            distanceKm = r.distanceKm,
                            stationType = r.stationType,
                            fetchedAt = nowMs,
                            api = r.api,
                            precipAmountMm = r.precipAmountMm,
                            rawMetar = r.rawMetar,
                        ),
                    ),
                )
            },
            seedRadar = { sample -> radarStore.write(sample) },
            notifications = notifications,
            readLogs = { db.appLogDao().getLogsByTag(RainStartWatchRunner.LOG_TAG, 50).map { it.message } },
            close = { db.close() },
        )
    }
}
