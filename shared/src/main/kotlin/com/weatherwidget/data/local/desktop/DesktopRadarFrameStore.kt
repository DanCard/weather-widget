package com.weatherwidget.data.local.desktop

import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.shared.observations.RadarNowSampler
import com.weatherwidget.shared.radar.RadarFrameRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Desktop's [RadarNowSampler.FrameStore]: `radar_frames` and `observations` through [DesktopWeatherDao]. */
class DesktopRadarFrameStore(private val dao: DesktopWeatherDao) : RadarNowSampler.FrameStore {
    override suspend fun newestFrameMs(latitude: Double, longitude: Double): Long? =
        withContext(Dispatchers.IO) { dao.newestRadarFrameMs(latitude, longitude) }

    override suspend fun insertFrames(rows: List<RadarFrameRow>) =
        withContext(Dispatchers.IO) { dao.insertRadarFrames(rows) }

    override suspend fun wetFramesInRange(latitude: Double, longitude: Double, startMs: Long, endMs: Long): List<RadarFrameRow> =
        withContext(Dispatchers.IO) { dao.getWetRadarFrames(latitude, longitude, startMs, endMs) }

    override suspend fun stationReadings(latitude: Double, longitude: Double, startMs: Long, endMs: Long): List<ObservationReading> =
        withContext(Dispatchers.IO) { dao.getObservationsInRange(startMs, endMs, latitude, longitude).map { it.toReading() } }

    override suspend fun markStationRain(latitude: Double, longitude: Double, frameTimesMs: List<Long>) =
        withContext(Dispatchers.IO) { dao.markRadarStationRain(latitude, longitude, frameTimesMs) }
}
