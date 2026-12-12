package com.lofipod.app.youtube

import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

/**
 * Turns a video id into a fresh googlevideo audio URL, from memory when it
 * can. Blocking: called on the player's Loader threads and the downloader's
 * IO threads, never on main.
 */
interface YtAudioResolver {
    /** Resolve [videoId], or throw a [YtError] (an IOException). */
    @Throws(IOException::class)
    fun resolveBlocking(videoId: String): ResolvedAudio

    /**
     * Drop the cached URL for [videoId] (googlevideo answered 403/410).
     * With [failedUrl], a cache entry holding a DIFFERENT, just-resolved
     * URL survives: when the player and the downloader hit the same dead
     * URL together, the second invalidation must not throw away the fresh
     * URL the first one already fetched.
     */
    fun invalidate(videoId: String, failedUrl: String? = null)

    /** Drop everything (the default network changed: every URL is signed
     *  over the old IP). */
    fun clear()

    /**
     * googlevideo delivered bytes on a URL this resolver handed out for
     * [videoId] — the counterpart of [invalidate], reported by the player's
     * data source on the first byte after each YouTube open. Called on a
     * Loader thread for every open, so implementations must be cheap and
     * thread-safe. Default: nothing to learn.
     */
    fun reportDelivered(videoId: String) {}
}

/**
 * In-memory [YtAudioResolver] over a blocking [fetcher] (the Innertube
 * client).
 *
 * **Cache.** One entry per video, valid until
 * `min(expiresAt - 15 min, resolvedAt + 5 h)`. Never persisted: the URL is
 * IP-bound and expiring, so the only durable identity is the video id.
 *
 * **Single flight.** Concurrent callers for one id share one fetch. The
 * fetch runs on [executor], not on any caller's thread, and callers wait on
 * a future. That is what makes the wait interruptible per caller: when a
 * seek cancels a Loader mid-resolve, Media3 interrupts that thread and
 * waits for `open()` to return — an OkHttp socket read would ignore the
 * interrupt for up to the read timeout, but a future wait throws at once
 * ([InterruptedIOException], as Media3's own OkHttpDataSource does). The
 * shared fetch keeps going for the other waiters (say, the downloader) and
 * still fills the cache for the re-opened Loader.
 *
 * **Locking.** [lock] guards only map operations and is never held across
 * I/O, so [invalidate], [clear] and the Media3 playback-thread callers
 * never wait on the network.
 *
 * **Generation.** [clear] bumps a counter; a fetch that started before the
 * bump doesn't cache its result (the URL was signed for the old network).
 *
 * **Negative cache.** A terminal failure (anything but the transient
 * [YtError.Network] and [YtError.ServerError]) is remembered for
 * [NEGATIVE_TTL_MS], so the player's error, the inline
 * auto-download and the deferred auto-download for the same play don't
 * each POST again for the same answer.
 */
class CachingYtAudioResolver(
    private val fetcher: (videoId: String) -> ResolvedAudio,
    private val health: YouTubeHealth,
    private val clock: () -> Long = System::currentTimeMillis,
    private val executor: Executor = defaultExecutor(),
) : YtAudioResolver {

    private class Entry(val audio: ResolvedAudio, val validUntilMs: Long)
    private class Negative(val error: YtError, val untilMs: Long)

    private val lock = Any()
    private val cache = HashMap<String, Entry>()
    private val negative = HashMap<String, Negative>()
    private val inFlight = HashMap<String, CompletableFuture<ResolvedAudio>>()
    private var generation = 0L

    override fun resolveBlocking(videoId: String): ResolvedAudio {
        val future: CompletableFuture<ResolvedAudio>
        var startGeneration = -1L
        synchronized(lock) {
            val now = clock()
            cache[videoId]?.let { e ->
                if (now < e.validUntilMs) return e.audio
                cache.remove(videoId)
            }
            negative[videoId]?.let { n ->
                if (now < n.untilMs) throw n.error
                negative.remove(videoId)
            }
            val existing = inFlight[videoId]
            if (existing != null) {
                future = existing
            } else {
                future = CompletableFuture()
                inFlight[videoId] = future
                startGeneration = generation
            }
        }
        if (startGeneration >= 0) {
            val gen = startGeneration
            try {
                executor.execute { runFetch(videoId, future, gen) }
            } catch (t: Throwable) {
                // Executor rejected the task: fail this flight cleanly
                // rather than leave waiters parked forever.
                synchronized(lock) { if (inFlight[videoId] === future) inFlight.remove(videoId) }
                future.completeExceptionally(YtError.ExtractionBroken("resolver executor rejected task", cause = t))
            }
        }
        return await(future)
    }

    private fun runFetch(videoId: String, future: CompletableFuture<ResolvedAudio>, gen: Long) {
        val started = clock()
        val audio: ResolvedAudio
        try {
            audio = fetcher(videoId)
        } catch (t: Throwable) {
            val error = asYtError(t)
            synchronized(lock) {
                if (inFlight[videoId] === future) inFlight.remove(videoId)
                if (error.isTerminal && gen == generation) {
                    negative[videoId] = Negative(error, clock() + NEGATIVE_TTL_MS)
                }
            }
            // Health BEFORE completing: the waiter's failure travels on to
            // PlayerController, which reads the failure back from health.
            runCatching { health.recordFailure(videoId, error, clock() - started) }
            future.completeExceptionally(error)
            return
        }
        synchronized(lock) {
            if (inFlight[videoId] === future) inFlight.remove(videoId)
            val validUntil = validUntil(audio)
            if (gen == generation && validUntil > clock()) {
                cache[videoId] = Entry(audio, validUntil)
            }
            negative.remove(videoId)
        }
        runCatching { health.recordSuccess(audio, clock() - started) }
        future.complete(audio)
    }

    override fun invalidate(videoId: String, failedUrl: String?) {
        synchronized(lock) {
            val e = cache[videoId] ?: return
            val sameUrl = failedUrl == null || e.audio.url == failedUrl
            val justRefreshed = clock() - e.audio.resolvedAtMs < FRESH_GUARD_MS
            if (sameUrl || !justRefreshed) cache.remove(videoId)
        }
    }

    override fun clear() {
        val dropped = synchronized(lock) {
            generation++
            val n = cache.size
            cache.clear()
            negative.clear()
            // Waiters already parked on these keep their futures; new
            // callers start fresh resolves on the new network.
            inFlight.clear()
            n
        }
        health.onNetworkChanged()
        health.recordCacheCleared("network_change", dropped)
    }

    /** Stream-level health only: a delivered byte is what clears a
     *  googlevideo refusal (see [YouTubeHealth.recordBytesDelivered]). */
    override fun reportDelivered(videoId: String) {
        health.recordBytesDelivered(videoId)
    }

    /** Test/diagnostic peek; never used on the hot path. */
    internal fun cachedUrlCount(): Int = synchronized(lock) { cache.size }

    companion object {
        /** Refresh this long before `expire=` so a stream opened just under
         *  the wire doesn't die mid-chunk. */
        const val EXPIRY_MARGIN_MS = 15L * 60 * 1000
        /** Hard cap regardless of `expire=`: URLs also go stale from IP
         *  drift and server-side enforcement long before they expire. */
        const val MAX_AGE_MS = 5L * 60 * 60 * 1000
        const val NEGATIVE_TTL_MS = 60_000L
        /** See [YtAudioResolver.invalidate]. */
        const val FRESH_GUARD_MS = 10_000L

        fun validUntil(audio: ResolvedAudio): Long =
            minOf(audio.expiresAtMs - EXPIRY_MARGIN_MS, audio.resolvedAtMs + MAX_AGE_MS)

        private fun asYtError(t: Throwable): YtError = when (t) {
            is YtError -> t
            is IOException -> YtError.Network("${t.javaClass.simpleName}: ${YtError.sanitize(t.message)}", cause = t)
            else -> YtError.ExtractionBroken(
                "unexpected ${t.javaClass.simpleName}: ${YtError.sanitize(t.message)}",
                cause = t,
            )
        }

        private fun await(future: CompletableFuture<ResolvedAudio>): ResolvedAudio {
            try {
                return future.get()
            } catch (e: InterruptedException) {
                // This waiter only. The shared fetch is not cancelled.
                throw InterruptedIOException("YouTube resolve wait interrupted")
            } catch (e: ExecutionException) {
                val cause = e.cause
                throw if (cause is YtError) cause else asYtError(cause ?: e)
            }
        }

        private fun defaultExecutor(): Executor {
            val n = AtomicInteger()
            val factory = ThreadFactory { r ->
                Thread(r, "lofipod-yt-resolve-${n.incrementAndGet()}").apply { isDaemon = true }
            }
            return Executors.newCachedThreadPool(factory)
        }
    }
}
