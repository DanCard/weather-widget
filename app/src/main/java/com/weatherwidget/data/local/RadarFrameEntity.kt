package com.weatherwidget.data.local

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.weatherwidget.shared.radar.RadarFrameRow

/** `radar_frames` ([RadarFrameSql], same table as desktop): the radar pixel over the site every 10 min. */
@Entity(
    tableName = RadarFrameSql.TABLE,
    primaryKeys = ["locationLat", "locationLon", "frameTimeMs"],
)
data class RadarFrameEntity(
    val locationLat: Double,
    val locationLon: Double,
    val frameTimeMs: Long,
    val red: Int,
    val green: Int,
    val blue: Int,
    val alpha: Int,
    @ColumnInfo(defaultValue = "0") val stationRain: Boolean = false,
    val fetchedAt: Long,
)

fun RadarFrameEntity.toRow() =
    RadarFrameRow(locationLat, locationLon, frameTimeMs, red, green, blue, alpha, stationRain, fetchedAt)

fun RadarFrameRow.toEntity() =
    RadarFrameEntity(locationLat, locationLon, frameTimeMs, red, green, blue, alpha, stationRain, fetchedAt)

@Dao
interface RadarFrameDao {
    /** A frame is read once: an existing (site, time) is kept. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(rows: List<RadarFrameEntity>)

    @Query("SELECT MAX(frameTimeMs) FROM radar_frames WHERE ${LocationMatch.ROOM_SAME_SITE_WHERE}")
    suspend fun newestFrameMs(lat: Double, lon: Double): Long?

    /** Wet frames only (an echo): every reader needs only these, and dry frames are most of the table. */
    @Query(
        """
        SELECT * FROM radar_frames
        WHERE ${LocationMatch.ROOM_SAME_SITE_WHERE}
        AND frameTimeMs >= :startMs AND frameTimeMs < :endMs
        AND alpha >= ${com.weatherwidget.shared.observations.RadarNowSample.ECHO_MIN_ALPHA}
        ORDER BY frameTimeMs ASC
    """,
    )
    suspend fun getWetInRange(lat: Double, lon: Double, startMs: Long, endMs: Long): List<RadarFrameEntity>

    /** Sets `stationRain` (never clears it). */
    @Query("UPDATE radar_frames SET stationRain = 1 WHERE ${LocationMatch.ROOM_SAME_SITE_WHERE} AND frameTimeMs IN (:frameTimesMs)")
    suspend fun markStationRain(lat: Double, lon: Double, frameTimesMs: List<Long>)

    @Query("DELETE FROM radar_frames WHERE frameTimeMs < :cutoffMs")
    suspend fun deleteOlderThan(cutoffMs: Long)
}
