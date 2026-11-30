package com.weatherwidget.data.local

/**
 * `radar_frames`, the radar pixel over a site every 10 min ([com.weatherwidget.shared.radar.RadarFrameRow]).
 * One DDL for Room's migration and desktop's SQLite (`plans/261129-radar-observed-rain-history.md`).
 * Keyed by the [LocationMatch.quantize]d site; kept [RetentionPolicy.RADAR_FRAMES_DAYS].
 */
object RadarFrameSql {
    const val TABLE = "radar_frames"

    const val DDL =
        "CREATE TABLE IF NOT EXISTS `radar_frames` (`locationLat` REAL NOT NULL, `locationLon` REAL NOT NULL, " +
            "`frameTimeMs` INTEGER NOT NULL, `red` INTEGER NOT NULL, `green` INTEGER NOT NULL, " +
            "`blue` INTEGER NOT NULL, `alpha` INTEGER NOT NULL, `stationRain` INTEGER NOT NULL DEFAULT 0, " +
            "`fetchedAt` INTEGER NOT NULL, PRIMARY KEY(`locationLat`, `locationLon`, `frameTimeMs`))"
}
