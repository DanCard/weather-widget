package com.weatherwidget.data.repository

import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.data.local.ObservationEntity
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.shared.contract.RadarFrameStoreContract
import com.weatherwidget.shared.observations.RadarNowSampler
import com.weatherwidget.test.category.LongDuration
import com.weatherwidget.testutil.TestDatabase
import org.junit.After
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Room half of [RadarFrameStoreContract]; the desktop half is `DesktopRadarFrameStoreContractTest` (`:desktop`). */
@RunWith(RobolectricTestRunner::class)
@Category(LongDuration::class)
class RoomRadarFrameStoreContractTest : RadarFrameStoreContract() {
    private lateinit var db: WeatherDatabase
    private val prefs = ApplicationProvider.getApplicationContext<android.content.Context>()
        .getSharedPreferences("radar_frame_contract", android.content.Context.MODE_PRIVATE)

    override fun open(): RadarNowSampler.FrameStore {
        db = TestDatabase.create()
        return AndroidRadarFrameStore(db.radarFrameDao(), db.observationDao())
    }

    override suspend fun seedObservation(reading: ObservationReading) = db.observationDao().insertAll(
        listOf(
            ObservationEntity(
                stationId = reading.stationId, stationName = reading.stationName, timestamp = reading.timestamp,
                temperature = reading.temperature, condition = reading.condition, locationLat = reading.locationLat,
                locationLon = reading.locationLon, distanceKm = reading.distanceKm, fetchedAt = reading.fetchedAt,
                api = reading.api, precipAmountMm = reading.precipAmountMm, isMetar = true, rawMetar = reading.rawMetar,
            ),
        ),
    )

    override suspend fun pruneRadarFramesOlderThan(cutoffMs: Long) =
        RoomHistoryPruneHost(db, prefs, touchedSinceFetchedAt = 0L, startedAtMs = System.currentTimeMillis())
            .deleteRadarFramesOlderThan(cutoffMs)

    @After
    fun closeDatabase() = db.close()
}
