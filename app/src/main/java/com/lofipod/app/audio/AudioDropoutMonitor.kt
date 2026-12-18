package com.lofipod.app.audio

import android.os.Handler
import android.os.Looper

/**
 * Watches for the gaps a listener hears as "buffering" hiccups, and keeps
 * the last minute of them for the Player Diagnostics tab (v0.11.12).
 *
 * Why it exists: a field report of hiccups every 10-30 s over Bluetooth,
 * on downloaded and streamed copies alike, with the Diagnostics tab
 * showing no flags. The tab had no way to see it: with every enhancement
 * off the audio chain is never timed, underruns only reached the exported
 * log, and short rebuffers on a local file were recorded nowhere.
 *
 * What is counted:
 *  - **Underruns** (main thread): Media3's onAudioUnderrun, the AudioTrack
 *    running dry. Audible, app side.
 *  - **Rebuffers** (main thread): READY to BUFFERING while the user wants
 *    playback, outside the moments right after a seek or item change.
 *    Audible, app side.
 *  - **Feed stalls** (playback thread). While playing, the decoder feeds
 *    the processor chain at the rate the AudioTrack drains: one buffer
 *    every ~10-50 ms. A wall-clock gap of [FEED_GAP_THRESHOLD_MS] or more
 *    between two buffers means the flow stopped on one side:
 *      - the app stopped pushing (scheduling, a blocked read, the codec).
 *        The AudioTrack kept playing from its 1.5-3 s buffer, so the
 *        listener heard nothing unless it ran dry (which is an underrun).
 *        When pushing resumes the thread refills the drained space in a
 *        burst;
 *      - or the output stopped pulling (the AudioTrack stopped draining,
 *        e.g. a stalled route). That is an audible gap, and when the
 *        output resumes the feed goes back to its normal pace with no
 *        burst, because the buffer never emptied.
 *    So after each stall the audio pushed in the next [REFILL_WINDOW_MS]
 *    is measured and reported with it ([stallListener]); the service
 *    compares it with the normal pace at the current speed to tell the
 *    two apart. Only output stalls count toward [Recent.total].
 *
 * Not visible here: a Bluetooth link that drops packets in the radio. The
 * phone keeps playing into the Bluetooth stack and nothing in the app
 * changes.
 *
 * Gaps that span a pause or a rebuffer are on purpose: every isPlaying
 * edge bumps [feedState], and a gap is only measured between two feeds
 * that saw the same state with isPlaying true. The state packs the
 * generation and the flag into one volatile Long so the playback thread
 * can never read a new flag with an old generation.
 */
object AudioDropoutMonitor {

    /** A feed gap this long or longer is a stall. */
    const val FEED_GAP_THRESHOLD_MS = 300L

    /** How long after a stall the pushed audio is measured. */
    const val REFILL_WINDOW_MS = 200L

    /** No stall is measured this soon after playback starts or the chain
     *  is flushed: the AudioTrack is still filling, and a Bluetooth stream
     *  can take a second to start pulling, a pause in the feed that nobody
     *  hears. */
    const val RUN_SETTLE_MS = 1_500L

    /** How far back the Diagnostics counts look. */
    const val RECENT_WINDOW_MS = 60_000L

    /** (isPlaying-edge generation shl 1) or (1 if playing). Written on the
     *  main thread only; read on the playback thread. */
    @Volatile private var feedState = 0L

    // Playback-thread confined (AudioProcessor callbacks all run there).
    private var lastFeedAtMs = 0L
    private var lastFeedState = -1L
    /** When the current playing run (or post-flush stream) began. */
    private var runStartMs = 0L
    /** Open refill measurement after a stall: 0 = none. */
    private var refillStartMs = 0L
    private var refillGapMs = 0L
    private var refillFrames = 0L
    private var refillSampleRate = 0

    // Lazy so a JVM unit test that drives PauseTapProcessor never touches
    // the Android main looper unless a stall is actually reported.
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    /**
     * Receives each feed stall on the main thread: the gap, the media
     * milliseconds pushed in the [REFILL_WINDOW_MS] after it (-1 when the
     * measurement was cut short by a flush or a pause), and the window's
     * actual wall-clock length. Set by the service.
     */
    @Volatile var stallListener: ((gapMs: Long, refilledMediaMs: Long, windowMs: Long) -> Unit)? = null

    /** Monotonic ms. System.nanoTime rather than SystemClock so the feed
     *  path stays plain JVM (unit-testable) and allocation-free. */
    private fun nowMs(): Long = System.nanoTime() / 1_000_000L

    /** Main thread: the player's isPlaying changed. */
    fun onPlayingChanged(isPlaying: Boolean) {
        val gen = (feedState shr 1) + 1
        feedState = (gen shl 1) or (if (isPlaying) 1L else 0L)
    }

    /** Playback thread: a buffer of [frames] frames at [sampleRate] Hz
     *  (source rate, before any speed change) entered the chain. */
    fun onFeed(frames: Int, sampleRate: Int) {
        val now = nowMs()
        val state = feedState
        val sameRun = state == lastFeedState && (state and 1L) == 1L

        // Finish a refill measurement opened by an earlier stall.
        if (refillStartMs != 0L) {
            if (!sameRun) {
                endRefill(now, complete = false)
            } else if (now - lastFeedAtMs >= FEED_GAP_THRESHOLD_MS) {
                // Another stall inside the window: the frames counted so
                // far no longer describe a refill. Unmeasured; the new
                // stall is picked up below.
                endRefill(now, complete = false)
            } else if (now - refillStartMs >= REFILL_WINDOW_MS) {
                endRefill(now, complete = true)
            } else {
                refillFrames += frames
            }
        }

        val last = lastFeedAtMs
        if (last == 0L || !sameRun) runStartMs = now
        if (last != 0L && sameRun && refillStartMs == 0L && last - runStartMs >= RUN_SETTLE_MS) {
            val gap = now - last
            if (gap >= FEED_GAP_THRESHOLD_MS) {
                refillStartMs = now
                refillGapMs = gap
                refillFrames = frames.toLong()
                refillSampleRate = sampleRate
            }
        }
        lastFeedAtMs = now
        lastFeedState = state
    }

    /** Playback thread: the chain was flushed (seek, item change, speed
     *  change, sink reset). The next feed starts a new baseline. */
    fun onFlush() {
        if (refillStartMs != 0L) endRefill(nowMs(), complete = false)
        lastFeedAtMs = 0L
    }

    private fun endRefill(now: Long, complete: Boolean) {
        val gap = refillGapMs
        val rate = refillSampleRate
        val refilledMs = if (complete && rate > 0) refillFrames * 1000L / rate else -1L
        val windowMs = now - refillStartMs
        refillStartMs = 0L
        refillGapMs = 0L
        refillFrames = 0L
        val listener = stallListener ?: return
        mainHandler.post {
            // The service may have gone since this was posted.
            if (stallListener === listener) listener(gap, refilledMs, windowMs)
        }
    }

    // ---- Last-minute counts for the Diagnostics tab -------------------

    private class Stamp(val atMs: Long, val lengthMs: Long)

    private val lock = Any()
    private val underruns = ArrayDeque<Stamp>()
    private val rebuffers = ArrayDeque<Stamp>()
    private val outputStalls = ArrayDeque<Stamp>()
    private val cushionedStalls = ArrayDeque<Stamp>()

    /** Counts over the last [RECENT_WINDOW_MS]. Lengths are ms. */
    data class Recent(
        val underruns: Int,
        val rebuffers: Int,
        val worstRebufferMs: Long,
        /** Feed stalls with no refill burst after them: the output stopped
         *  taking audio. Audible. */
        val outputStalls: Int,
        val worstOutputStallMs: Long,
        /** Feed stalls the AudioTrack buffer covered (or that could not be
         *  classified). Not audible on their own; shown for context. */
        val cushionedStalls: Int,
    ) {
        /** Dropouts the listener heard, as far as the app can see. */
        val total: Int get() = underruns + rebuffers + outputStalls
    }

    fun noteUnderrun(elapsedSinceLastFeedMs: Long) = add(underruns, elapsedSinceLastFeedMs)
    fun noteRebuffer(lengthMs: Long) = add(rebuffers, lengthMs)
    fun noteFeedStall(gapMs: Long, outputSide: Boolean) =
        add(if (outputSide) outputStalls else cushionedStalls, gapMs)

    private fun add(ring: ArrayDeque<Stamp>, lengthMs: Long) {
        val now = nowMs()
        synchronized(lock) {
            ring.addLast(Stamp(now, lengthMs))
            prune(ring, now)
        }
    }

    private fun prune(ring: ArrayDeque<Stamp>, now: Long) {
        while (ring.isNotEmpty() && now - ring.first().atMs > RECENT_WINDOW_MS) ring.removeFirst()
        // Bound the memory even if something fires far faster than any
        // real dropout pattern.
        while (ring.size > MAX_STAMPS) ring.removeFirst()
    }

    fun recent(): Recent {
        val now = nowMs()
        synchronized(lock) {
            prune(underruns, now)
            prune(rebuffers, now)
            prune(outputStalls, now)
            prune(cushionedStalls, now)
            return Recent(
                underruns = underruns.size,
                rebuffers = rebuffers.size,
                worstRebufferMs = rebuffers.maxOfOrNull { it.lengthMs } ?: 0L,
                outputStalls = outputStalls.size,
                worstOutputStallMs = outputStalls.maxOfOrNull { it.lengthMs } ?: 0L,
                cushionedStalls = cushionedStalls.size,
            )
        }
    }

    private const val MAX_STAMPS = 256
}
