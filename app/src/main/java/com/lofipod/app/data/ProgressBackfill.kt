package com.lofipod.app.data

import androidx.room.withTransaction
import com.lofipod.app.data.db.AppDatabase
import com.lofipod.app.data.db.EpisodeHeatEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * One-time Kotlin half of the v22 -> v23 durable-progress backfill.
 *
 * The SQL migration seeds episode_state.furthestMs from the saved playhead
 * and the playback checkpoints. The replay heatmap (episode_heat) knows
 * more: it only ever accrued CONTINUOUS listening, re-based on every seek,
 * so its highest non-zero bucket is a seek-robust "got at least this far"
 * signal — exactly the evidence the old playhead overwrites destroyed.
 * Decoding the 200-bucket CSV isn't expressible in SQL, hence this pass.
 *
 * Rules:
 *  - highest non-zero bucket b -> (b + 1) * duration / BUCKET_COUNT, capped
 *    at the duration. (b + 1): accrual is half-open per bucket, so a
 *    non-zero bucket b means the listener crossed into bucket b + 1's
 *    start; using the bucket's END is the honest reading, and the cap
 *    keeps the last bucket at the duration.
 *  - applied through raiseFurthest (MAX semantics): never lowers a mark
 *    the migration or live tracking already set.
 *  - NEVER sets completedAt. Heat cannot prove completion (bucket 199 is
 *    unreachable by construction and the final tick before a natural end
 *    never accrues), and a guessed "played" would hide unfinished
 *    episodes and skip them in autoplay.
 *
 * Runs off the main thread, at most once per install (Settings flag set
 * only after the whole pass committed; a crash mid-pass simply re-runs,
 * which MAX semantics make idempotent).
 */
object ProgressBackfill {

    private val mutex = Mutex()

    suspend fun runOnce(context: android.content.Context, db: AppDatabase) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val settings = Settings(context)
                if (settings.heatFurthestBackfillDone.first()) return@withLock
                val heatRows = db.episodeHeatDao().getAll()
                val stateDao = db.episodeStateDao()
                var raised = 0
                db.withTransaction {
                    for (row in heatRows) {
                        val highest = highestListenedBucket(row.bucketsCsv)
                        if (highest < 0) continue
                        val state = stateDao.get(row.guid) ?: continue
                        val dur = state.durationMs
                        if (dur <= 0) continue
                        val reached = furthestFromBucket(highest, dur)
                        if (reached > state.furthestMs) {
                            stateDao.raiseFurthest(row.guid, reached)
                            raised++
                        }
                    }
                }
                settings.setHeatFurthestBackfillDone(true)
                com.lofipod.app.diagnostics.AppDiagnostics.recordOther(
                    identifier = "progress_backfill",
                    detail = "heat pass raised furthest on $raised of ${heatRows.size} episodes",
                )
            }
        }

    /** Index of the highest bucket with a non-zero count, or -1. */
    internal fun highestListenedBucket(csv: String): Int {
        val buckets = EpisodeHeatRecorder.decode(csv)
        for (i in buckets.indices.reversed()) {
            if (buckets[i] > 0) return i
        }
        return -1
    }

    /** End of bucket [bucket] in media ms for a [durationMs] episode. */
    internal fun furthestFromBucket(bucket: Int, durationMs: Long): Long =
        ((bucket + 1).toLong() * durationMs / EpisodeHeatEntity.BUCKET_COUNT)
            .coerceAtMost(durationMs)
}
