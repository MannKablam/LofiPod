package com.lofipod.app.player

import com.lofipod.app.data.db.EpisodeStateDao
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * Pure decision logic for the furthest-reached mark — no Android, no DB,
 * no threads. [FurthestTracker] owns one instance and feeds it events in
 * player order; every method returns the position to CREDIT (raise
 * furthestMs to), or null for "nothing to write".
 *
 * Model: a RUN is continuous listening since the last discontinuity.
 *  - [anchorMs] — where the run began (the landing point of the last
 *    seek / item start).
 *  - [lastMs]   — the last position the run was confirmed at (previous
 *    save tick, pause save, or the anchor itself).
 *  - [trusted]  — whether progress in this run may raise the mark. A run
 *    that begins at or behind the mark (+ [TRUST_SLACK_MS]) is trusted:
 *    the listener is re-covering ground they already reached, or picking
 *    up right at the frontier. A run that begins AHEAD of the mark — a
 *    forward seek, an accidental scrubber tap, a +30 s, a >| skip —
 *    starts untrusted and is only promoted after [PROMOTE_AFTER_MS] of
 *    continuous listening at the landing point. So an accidental tap
 *    towards the end never "finishes" the episode, but deliberately
 *    skipping an ad and listening on does advance the mark.
 *
 * Plausibility: an interval only counts as listening when
 * `0 < pos - last <= ceiling`, the same span ceiling the replay heatmap
 * uses (one save interval at the current speed, plus scheduling
 * headroom). A wider or backward span the tracker never saw a
 * discontinuity for (an MP3 timeline resync, a missed event) restarts the
 * run at the new position without credit; a zero span (paused, buffering,
 * a stalled playhead) keeps the run alive unchanged.
 *
 * Backward seeks therefore never lower the mark — the mark only ever
 * moves through [creditIfAhead], which ignores anything at or behind it.
 */
internal class FurthestRun {
    var guid: String? = null
        private set

    /** Best-known furthest mark for [guid] (DB value plus any credit not
     *  yet confirmed by a read-back). */
    var knownFurthestMs: Long = 0L
        private set

    private var anchorMs = 0L
    private var lastMs = -1L
    private var trusted = false

    /** New episode loaded at [startMs] whose stored mark is [furthestMs]. */
    fun start(guid: String, startMs: Long, furthestMs: Long) {
        this.guid = guid
        knownFurthestMs = furthestMs
        restartAt(startMs)
    }

    /** A discontinuity: the in-flight run ends; a new one begins at [ms]. */
    fun restartAt(ms: Long) {
        anchorMs = ms
        lastMs = ms
        trusted = ms <= knownFurthestMs + TRUST_SLACK_MS
    }

    /**
     * The playhead was observed at [posMs] (save tick, pause save, or the
     * pre-seek position of a discontinuity). Returns the position to
     * credit, or null.
     */
    fun observe(posMs: Long, ceilingMs: Long): Long? {
        if (guid == null) return null
        val last = lastMs
        if (last < 0) {
            restartAt(posMs)
            return null
        }
        val span = posMs - last
        if (span == 0L) return null
        if (span < 0 || span > ceilingMs) {
            restartAt(posMs)
            return null
        }
        lastMs = posMs
        if (!trusted && posMs - anchorMs >= PROMOTE_AFTER_MS) trusted = true
        if (!trusted) return null
        return creditIfAhead(posMs)
    }

    /** The authoritative stored mark for [guid] after a write. A value
     *  LOWER than the cache means another writer reset it (Mark as
     *  unplayed) — the cache follows it down. */
    fun adoptStored(guid: String, storedMs: Long) {
        if (guid != this.guid) return
        knownFurthestMs = storedMs
    }

    /** The episode completed: the mark is the duration from here on. */
    fun completed(guid: String, durationMs: Long) {
        if (guid != this.guid) return
        if (durationMs > knownFurthestMs) knownFurthestMs = durationMs
    }

    private fun creditIfAhead(posMs: Long): Long? {
        if (posMs <= knownFurthestMs) return null
        knownFurthestMs = posMs
        return posMs
    }

    companion object {
        /** A run starting within this of the mark counts as "at the
         *  frontier" (smart-resume back-steps, latency-compensated seeks
         *  and resume points land a little either side of it). */
        const val TRUST_SLACK_MS = 2_000L

        /** Continuous listening after a forward jump before it counts. */
        const val PROMOTE_AFTER_MS = 30_000L
    }
}

/**
 * Service-side recorder of how far each episode has genuinely been heard
 * (episode_state.furthestMs) — the durable "Reached 56:29 of 1:02:50"
 * mark the Episodes list, the scrubber notch, the mini bar and the
 * "Return to" chip show, and that no replay, restore, car reconnect or
 * stray scrub can lower.
 *
 * Lives in [PlaybackService] because that is the only place that sees
 * EVERY position change: notification-shade seeks and Bluetooth
 * rewind/fast-forward go session -> ExoPlayer directly and never pass
 * through PlayerController. The service feeds it from its Player.Listener
 * (item transitions, every discontinuity with its OLD position — the
 * listening between the last tick and a seek is credited, which the
 * heatmap drops) and its save paths (10 s ticks and pause saves); the
 * decisions are [FurthestRun]'s.
 *
 * Threading: callers post events from the main thread in player order;
 * a single consumer coroutine on [scope] (IO, process lifetime) applies
 * them strictly sequentially. That ordering is the point — the heat
 * recorder's separate IO launches can interleave a tick with the rebase
 * of a seek that happened before it; a FIFO channel can't. It also makes
 * the DB loads (the new item's stored mark) and the targeted writes
 * (raiseFurthest / markCompleted, never a REPLACE) race-free without a
 * lock. After each credited write — and on every observation — the
 * stored mark is read back so a concurrent reset from the UI (Mark as
 * unplayed, Undo, a backup import) is adopted within one tick.
 *
 * [scope] is process-lifetime on purpose: the final pause/destroy save
 * of a dying service must still commit (the service's own scope is
 * cancelled in onDestroy). [close] ends the consumer after it drains.
 */
class FurthestTracker(
    private val dao: EpisodeStateDao,
    scope: CoroutineScope,
) {
    private sealed interface Event {
        class ItemStart(val guid: String, val posMs: Long) : Event
        class Discontinuity(
            val oldGuid: String?,
            val oldPosMs: Long,
            val newGuid: String?,
            val newPosMs: Long,
            val ceilingMs: Long,
        ) : Event
        class Observe(val guid: String, val posMs: Long, val ceilingMs: Long) : Event
        class Completed(val guid: String, val durationMs: Long, val atMs: Long) : Event
    }

    private val events = Channel<Event>(Channel.UNLIMITED)
    private val run = FurthestRun()

    init {
        scope.launch {
            for (e in events) {
                try {
                    handle(e)
                } catch (t: Throwable) {
                    // Bookkeeping must never take playback down; a lost
                    // credit is re-earned by the next tick.
                    android.util.Log.w("LofiPodFurthest", "event failed: ${t.message}")
                }
            }
        }
    }

    /** A media item became current at [posMs] (new episode, or a same-id
     *  swap such as a download handoff). */
    fun onItemStart(guid: String, posMs: Long) {
        events.trySend(Event.ItemStart(guid, posMs))
    }

    /** Any position discontinuity, with the position it jumped FROM. */
    fun onDiscontinuity(
        oldGuid: String?,
        oldPosMs: Long,
        newGuid: String?,
        newPosMs: Long,
        ceilingMs: Long,
    ) {
        events.trySend(Event.Discontinuity(oldGuid, oldPosMs, newGuid, newPosMs, ceilingMs))
    }

    /** Save tick or pause save: the playhead is at [posMs]. */
    fun onObserve(guid: String, posMs: Long, ceilingMs: Long) {
        events.trySend(Event.Observe(guid, posMs, ceilingMs))
    }

    /** Natural end of stream: latch completion (furthest = duration). */
    fun onCompleted(guid: String, durationMs: Long) {
        events.trySend(Event.Completed(guid, durationMs, System.currentTimeMillis()))
    }

    /** Stop accepting events; the consumer drains what was queued, then exits. */
    fun close() {
        events.close()
    }

    private suspend fun handle(e: Event) {
        when (e) {
            is Event.ItemStart -> {
                if (e.guid == run.guid) {
                    // Same-id swap at (about) the same position: the audio
                    // continues, so the run does too — close the interval
                    // up to here rather than restarting the 30 s clock.
                    run.observe(e.posMs, SAME_ITEM_SWAP_CEILING_MS)
                        ?.let { credit(e.guid, it) }
                } else {
                    startItem(e.guid, e.posMs)
                }
            }
            is Event.Discontinuity -> {
                if (e.oldGuid != null && e.oldGuid == run.guid) {
                    run.observe(e.oldPosMs, e.ceilingMs)?.let { credit(e.oldGuid, it) }
                }
                val newGuid = e.newGuid ?: return
                if (newGuid == run.guid) run.restartAt(e.newPosMs)
                else startItem(newGuid, e.newPosMs)
            }
            is Event.Observe -> {
                if (e.guid != run.guid) {
                    // Missed the transition (shouldn't happen — the service
                    // observes them all); start cleanly, credit nothing.
                    startItem(e.guid, e.posMs)
                    return
                }
                val c = run.observe(e.posMs, e.ceilingMs)
                if (c != null) credit(e.guid, c) else refreshStored(e.guid)
            }
            is Event.Completed -> {
                dao.markCompleted(e.guid, e.atMs, e.durationMs)
                run.completed(e.guid, e.durationMs)
                refreshStored(e.guid)
            }
        }
    }

    private suspend fun startItem(guid: String, posMs: Long) {
        run.start(guid, posMs, dao.furthestOf(guid) ?: 0L)
    }

    private suspend fun credit(guid: String, ms: Long) {
        dao.raiseFurthest(guid, ms)
        refreshStored(guid)
    }

    private suspend fun refreshStored(guid: String) {
        dao.furthestOf(guid)?.let { run.adoptStored(guid, it) }
    }

    private companion object {
        /** A same-id swap reuses the outgoing position; any span up to a
         *  minute is the same continuous listen bridged by the swap. */
        const val SAME_ITEM_SWAP_CEILING_MS = 60_000L
    }
}
