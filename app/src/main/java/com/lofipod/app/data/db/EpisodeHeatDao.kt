package com.lofipod.app.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface EpisodeHeatDao {

    @Query("SELECT * FROM episode_heat WHERE guid = :guid LIMIT 1")
    suspend fun get(guid: String): EpisodeHeatEntity?

    /** Player observes the current episode's row — Room re-emits on each
     *  ticker upsert, so the just-listened bucket brightens live. */
    @Query("SELECT * FROM episode_heat WHERE guid = :guid LIMIT 1")
    fun observe(guid: String): Flow<EpisodeHeatEntity?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: EpisodeHeatEntity)

    /** Every heat row — read once by the v23 furthest-reached backfill
     *  (ProgressBackfill). ~600 bytes per listened episode. */
    @Query("SELECT * FROM episode_heat")
    suspend fun getAll(): List<EpisodeHeatEntity>

    @Query("DELETE FROM episode_heat WHERE guid = :guid")
    suspend fun delete(guid: String)
}
