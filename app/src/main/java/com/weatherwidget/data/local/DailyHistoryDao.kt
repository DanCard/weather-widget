package com.weatherwidget.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RawQuery
import androidx.sqlite.db.SupportSQLiteQuery

@Dao
interface DailyHistoryDao {
    /** Writes rows at the keys given; every caller goes through [insertAll]. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAllAtKeys(extremes: List<DailyHistoryEntity>)

    /**
     * Every row filed under its rounded site (`:shared` DailyHistoryKey), the boundary desktop's
     * `upsertDailyHistory` applies too, so no writer can mint a raw-fix key.
     */
    suspend fun insertAll(extremes: List<DailyHistoryEntity>) =
        insertAllAtKeys(
            extremes.map {
                it.copy(locationLat = LocationMatch.quantize(it.locationLat), locationLon = LocationMatch.quantize(it.locationLon))
            },
        )

    /**
     * Optimistic, field-limited write for the blend recompute. Sets ONLY the columns the blend
     * recompute owns and is conditional on the row's `updatedAt` still matching the value the
     * caller read ([expectedUpdatedAt]) — so a concurrent writer (e.g. the NWS station pull
     * writing `actualsSource`/`apiHighTemp`) can never have its provenance clobbered by a stale
     * recompute snapshot, and a conflicting write returns 0 so the caller can skip the row.
     */
    /**
     * Writes ONLY the settled forecast overlay (see ForecastOverlaySettle). Leaves `updatedAt`
     * alone, so it never trips [updateBlendIfUnchanged]'s optimistic check and never clobbers a
     * blend written concurrently.
     */
    @Query(
        """
        UPDATE daily_history SET
            forecastHighTemp = :forecastHighTemp,
            forecastLowTemp = :forecastLowTemp,
            nativeDailyHighTemp = :nativeDailyHighTemp,
            lastWriter = :lastWriter
        WHERE date = :date
          AND source = :source
          AND locationLat = :locationLat
          AND locationLon = :locationLon
        """,
    )
    suspend fun updateForecastOverlay(
        date: Long,
        source: String,
        locationLat: Double,
        locationLon: Double,
        forecastHighTemp: Float?,
        forecastLowTemp: Float?,
        nativeDailyHighTemp: Float?,
        lastWriter: String?,
    ): Int

    /**
     * Writes ONLY the frozen "yesterday's forecast" (see PriorDayForecast). Leaves `updatedAt`
     * alone for the same reason as [updateForecastOverlay].
     */
    @Query(
        """
        UPDATE daily_history SET
            priorForecastHighTemp = :priorForecastHighTemp,
            priorForecastLowTemp = :priorForecastLowTemp,
            priorNativeDailyHighTemp = :priorNativeDailyHighTemp,
            lastWriter = :lastWriter
        WHERE date = :date
          AND source = :source
          AND locationLat = :locationLat
          AND locationLon = :locationLon
        """,
    )
    suspend fun updatePriorForecast(
        date: Long,
        source: String,
        locationLat: Double,
        locationLon: Double,
        priorForecastHighTemp: Float?,
        priorForecastLowTemp: Float?,
        priorNativeDailyHighTemp: Float?,
        lastWriter: String?,
    ): Int

    @Query(
        """
        UPDATE daily_history SET
            computedHighTemp = :computedHighTemp,
            computedLowTemp = :computedLowTemp,
            computedHighAt = :computedHighAt,
            computedLowAt = :computedLowAt,
            condition = :condition,
            precipAmountMm = :precipAmountMm,
            precipDayMm = :precipDayMm,
            precipNightMm = :precipNightMm,
            lastWriter = :lastWriter,
            updatedAt = :updatedAt,
            observedFogLevel = :observedFogLevel,
            observedFogTopTemp = :observedFogTopTemp,
            observedFogVisibilityMi = :observedFogVisibilityMi,
            observedFogPredawn = :observedFogPredawn,
            observedFogClearedAt = :observedFogClearedAt
        WHERE date = :date
          AND source = :source
          AND locationLat = :locationLat
          AND locationLon = :locationLon
          AND updatedAt = :expectedUpdatedAt
        """,
    )
    suspend fun updateBlendIfUnchanged(
        date: Long,
        source: String,
        locationLat: Double,
        locationLon: Double,
        computedHighTemp: Float?,
        computedLowTemp: Float?,
        computedHighAt: Long?,
        computedLowAt: Long?,
        condition: String,
        precipAmountMm: Float?,
        precipDayMm: Float?,
        precipNightMm: Float?,
        lastWriter: String?,
        updatedAt: Long,
        expectedUpdatedAt: Long,
        observedFogLevel: Int?,
        observedFogTopTemp: Float?,
        observedFogVisibilityMi: Float?,
        observedFogPredawn: Boolean?,
        observedFogClearedAt: Long?,
    ): Int

    @Query(
        """
        SELECT * FROM daily_history
        WHERE date >= :startDate
          AND date <= :endDate
          AND ${LocationMatch.ROOM_WHERE}
        ORDER BY date ASC
        """,
    )
    suspend fun getExtremesInRange(
        startDate: Long,
        endDate: Long,
        lat: Double,
        lon: Double,
    ): List<DailyHistoryEntity>

    /**
     * Measured rows for one day at ANY site. Deliberately not location-scoped: the donor pool for
     * `PreviousSiteHistory`, which shows yesterday's history from where the user was before a move.
     */
    @Query(
        """
        SELECT * FROM daily_history
        WHERE date = :date
          AND computedHighTemp IS NOT NULL
          AND computedLowTemp IS NOT NULL
        """,
    )
    suspend fun getMeasuredExtremesForDateAnySite(date: Long): List<DailyHistoryEntity>

    @Query("DELETE FROM daily_history WHERE updatedAt < :cutoffMs")
    suspend fun deleteOldExtremes(cutoffMs: Long)

    // Generic retired-product cleanup (RetiredProductCleanup); see ObservationDao.rowIdsRaw.
    @RawQuery
    suspend fun rowIdsRaw(query: SupportSQLiteQuery): List<Long>

    @Query("DELETE FROM daily_history WHERE rowid IN (:rowIds)")
    suspend fun deleteByRowIds(rowIds: List<Long>): Int
}
