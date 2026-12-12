package com.lofipod.app.data

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.lofipod.app.LofiPodApp
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

/**
 * Periodic background feed refresh, so new episodes are already in the
 * catalog (and badged) when the user opens the app — or when the car asks
 * the media session for something to play — instead of only after a
 * manual pull. Before v0.11.6 nothing refreshed feeds except the catalog
 * ViewModel's creation: a process kept alive by PlaybackService could go
 * days without one.
 *
 * Runs [PodcastRepository.refreshAll], which is single-flight: if the
 * app's own foreground refresh is already running, this simply awaits it.
 * With conditional GETs a no-news run costs a few KB per feed and no
 * parsing, which is what makes a background cadence affordable.
 *
 * Result.success() even when individual feeds fail — per-feed failures are
 * already recorded in App diagnostics, and retrying the whole canon with
 * backoff for one dead host would only burn battery. Only an unexpected
 * crash of the refresh itself retries.
 */
class FeedRefreshWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as LofiPodApp
        return try {
            app.repo.refreshAll().await()
            Result.success()
        } catch (e: CancellationException) {
            // WorkManager stopped us (constraints lost). The refresh itself
            // runs on the repository's scope and finishes or fails on its own.
            throw e
        } catch (e: Exception) {
            System.err.println("FeedRefreshWorker failed: ${e.message}")
            Result.retry()
        }
    }

    companion object {
        const val WORK_NAME = "lofipod-feed-refresh"

        /** Every 6 h: often enough that a Sunday sermon posted in the
         *  afternoon is there by evening, rare enough to be invisible in
         *  battery stats. */
        private const val INTERVAL_HOURS = 6L

        /**
         * (Re)arm the periodic refresh. Safe to call on every launch: UPDATE
         * keeps the existing schedule's timing when the spec is unchanged
         * (same as [BackupWorker] / UpdateWorker), and applies a changed
         * interval or constraint set if a future version alters them —
         * which KEEP would silently ignore.
         */
        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<FeedRefreshWorker>(
                INTERVAL_HOURS, TimeUnit.HOURS
            )
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .setRequiresBatteryNotLow(true)
                        .build()
                )
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request
            )
        }
    }
}
