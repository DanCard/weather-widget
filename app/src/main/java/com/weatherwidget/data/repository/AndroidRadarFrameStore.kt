package com.weatherwidget.data.repository

import com.weatherwidget.data.local.ObservationDao
import com.weatherwidget.data.local.RadarFrameDao
import com.weatherwidget.data.local.toEntity
import com.weatherwidget.data.local.toReading
import com.weatherwidget.data.local.toRow
import com.weatherwidget.data.model.ObservationReading
import com.weatherwidget.shared.observations.RadarNowSampler
import com.weatherwidget.shared.radar.RadarFrameRow

/** Android's [RadarNowSampler.FrameStore]: `radar_frames` and `observations` in Room. */
class AndroidRadarFrameStore(
    private val radarFrameDao: RadarFrameDao,
    private val observationDao: ObservationDao,
) : RadarNowSampler.FrameStore {
    override suspend fun newestFrameMs(latitude: Double, longitude: Double): Long? =
        radarFrameDao.newestFrameMs(latitude, longitude)

    override suspend fun insertFrames(rows: List<RadarFrameRow>) =
        radarFrameDao.insertAll(rows.map { it.toEntity() })

    override suspend fun wetFramesInRange(latitude: Double, longitude: Double, startMs: Long, endMs: Long): List<RadarFrameRow> =
        radarFrameDao.getWetInRange(latitude, longitude, startMs, endMs).map { it.toRow() }

    // Every api: RadarRain.stationReportsRain keeps NWS station rows only.
    override suspend fun stationReadings(latitude: Double, longitude: Double, startMs: Long, endMs: Long): List<ObservationReading> =
        observationDao.getObservationsInRange(startMs, endMs, latitude, longitude, apis = null).map { it.toReading() }

    override suspend fun markStationRain(latitude: Double, longitude: Double, frameTimesMs: List<Long>) =
        radarFrameDao.markStationRain(latitude, longitude, frameTimesMs)
}
