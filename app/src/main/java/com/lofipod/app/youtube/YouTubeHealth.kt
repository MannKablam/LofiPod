package com.lofipod.app.youtube

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-wide bookkeeping of how YouTube resolves are going: the circuit
 * breaker, the per-video "last failure" side channel the UI reads, and the
 * auto-download back-off.
 *
 * **Circuit breaker.** When [YtFailureKind.EXTRACTION_BROKEN] hits at least
 * [BREAKER_DISTINCT_VIDEOS] distinct videos within [BREAKER_WINDOW_MS], the
 * client contract has almost certainly changed under us (YouTube retired a
 * client or started demanding tokens) — every further automatic attempt is
 * just more POSTs to the same wall. [degraded] flips on, YouTube
 * auto-download retries stop, and one diagnostics entry says so. A user tap
 * still tries (that is how the breaker learns it can close): the first
 * successful resolve clears it.
 *
 * **Last-failure side channel.** The player's error reaches PlayerController
 * through the MediaSession, which flattens the exception chain to class
 * names and messages — `cause is YtError` can't be relied on there. So the
 * resolver writes the failure here, in-process, and the controller reads it
 * back by video id to show the right snackbar.
 *
 * Clock and diagnostics sink are injected so the breaker math is a plain
 * JVM unit test; the app wires the sink to `AppDiagnostics.recordYouTube`.
 */
class YouTubeHealth(
    private val clock: () -> Long = System::currentTimeMillis,
    private val sink: (identifier: String, detail: String) -> Unit = { _, _ -> },
) {
    /** Most recent failure for one video. [userMessage] is snackbar text. */
    data class Failure(
        val videoId: String,
        val kind: YtFailureKind,
        val userMessage: String,
        val atMs: Long,
    )

    private val lock = Any()
    private val _degraded = MutableStateFlow(false)

    /** True while the circuit breaker is open (see the class KDoc). */
    val degraded: StateFlow<Boolean> = _degraded.asStateFlow()

    /** videoId -> last ExtractionBroken time, pruned to the window. */
    private val brokenAt = HashMap<String, Long>()
    private val lastFailures = LinkedHashMap<String, Failure>()
    private var refusedUntilMs = 0L

    /** (videoId|reason) pairs whose auto-download skip was already logged
     *  this process — the orphan sweep re-fires on every connect. */
    private val loggedSkips = HashSet<String>()

    fun recordSuccess(audio: ResolvedAudio, elapsedMs: Long) {
        val wasDegraded: Boolean
        synchronized(lock) {
            lastFailures.remove(audio.videoId)
            brokenAt.clear()
            refusedUntilMs = 0L
            loggedSkips.clear()
            wasDegraded = _degraded.value
            _degraded.value = false
        }
        sink(
            "yt_resolve_ok",
            "id=${audio.videoId} client=${audio.client} itag=${audio.itag} ms=$elapsedMs " +
                "clen=${audio.contentLength}",
        )
        if (wasDegraded) {
            sink("yt_degraded_off", "id=${audio.videoId} resolved via ${audio.client}; breaker closed")
        }
    }

    fun recordFailure(videoId: String, error: YtError, elapsedMs: Long) {
        val now = clock()
        var tripped = false
        var distinct = 0
        synchronized(lock) {
            lastFailures.remove(videoId)
            lastFailures[videoId] = Failure(videoId, error.kind, error.userMessage, now)
            while (lastFailures.size > MAX_TRACKED_FAILURES) {
                lastFailures.remove(lastFailures.keys.first())
            }
            when (error.kind) {
                YtFailureKind.EXTRACTION_BROKEN -> {
                    brokenAt[videoId] = now
                    brokenAt.values.removeAll { now - it > BREAKER_WINDOW_MS }
                    distinct = brokenAt.size
                    if (distinct >= BREAKER_DISTINCT_VIDEOS && !_degraded.value) {
                        _degraded.value = true
                        tripped = true
                    }
                }
                YtFailureKind.REFUSED -> refusedUntilMs = now + REFUSED_COOLDOWN_MS
                else -> Unit
            }
        }
        sink(
            "yt_resolve_fail",
            "id=$videoId kind=${error.kind} client=${error.client ?: "?"} " +
                "http=${error.httpCode ?: "-"} ms=$elapsedMs ${YtError.sanitize(error.message)}",
        )
        if (tripped) {
            sink(
                "yt_degraded_on",
                "ExtractionBroken on $distinct distinct videos within ${BREAKER_WINDOW_MS / 60_000} min; " +
                    "YouTube auto-downloads paused until a resolve succeeds",
            )
        }
    }

    /** A googlevideo 403/410 made the player or downloader drop the cached
     *  URL and resolve again. [where] is "play" or "download". */
    fun recordReresolve(videoId: String, where: String, httpCode: Int, attempt: Int) {
        sink("yt_reresolve_403", "id=$videoId where=$where http=$httpCode attempt=$attempt")
    }

    /**
     * googlevideo kept refusing even freshly resolved URLs (the "403 after
     * some time" class of enforcement). Counts as a broken extraction: the
     * URLs this client gets are no longer usable.
     */
    fun recordStreamRefused(videoId: String, where: String, httpCode: Int) {
        recordFailure(
            videoId,
            YtError.ExtractionBroken("googlevideo HTTP $httpCode persisted after re-resolve (where=$where)", null, httpCode),
            elapsedMs = 0L,
        )
    }

    /** The network under us changed: a Refused verdict was about the old one. */
    fun onNetworkChanged() {
        synchronized(lock) { refusedUntilMs = 0L }
    }

    /** The resolver dropped [dropped] cached URLs (network change). */
    fun recordCacheCleared(reason: String, dropped: Int) {
        if (dropped > 0) sink("yt_cache_cleared", "reason=$reason dropped=$dropped")
    }

    /** Last failure for [videoId] if it happened within [maxAgeMs]. */
    fun lastFailure(videoId: String, maxAgeMs: Long): Failure? = synchronized(lock) {
        lastFailures[videoId]?.takeIf { clock() - it.atMs <= maxAgeMs }
    }

    /**
     * Why an AUTOMATIC download of [videoId] should not start right now,
     * or null when it may. User-tapped downloads never consult this.
     *   - breaker open;
     *   - this network was refused within [REFUSED_COOLDOWN_MS];
     *   - this video recently failed in a way a retry soon won't fix.
     */
    fun autoDownloadBlockReason(videoId: String): String? = synchronized(lock) {
        val now = clock()
        if (_degraded.value) return@synchronized "degraded"
        if (now < refusedUntilMs) return@synchronized "refused_cooldown"
        val f = lastFailures[videoId] ?: return@synchronized null
        val age = now - f.atMs
        when (f.kind) {
            YtFailureKind.UNAVAILABLE, YtFailureKind.AGE_RESTRICTED, YtFailureKind.GEO_BLOCKED ->
                if (age < TERMINAL_COOLDOWN_MS) "recent_${f.kind.name.lowercase()}" else null
            YtFailureKind.NOT_READY ->
                if (age < NOT_READY_COOLDOWN_MS) "recent_not_ready" else null
            else -> null
        }
    }

    /** Log an auto-download skip once per (video, reason) per process. */
    fun noteAutoDownloadSkipped(videoId: String, reason: String) {
        val first = synchronized(lock) { loggedSkips.add("$videoId|$reason") }
        if (first) sink("yt_auto_download_skip", "id=$videoId reason=$reason")
    }

    companion object {
        const val BREAKER_DISTINCT_VIDEOS = 3
        const val BREAKER_WINDOW_MS = 60L * 60 * 1000
        /** Research: a refused IP stays refused for a while; don't hammer. */
        const val REFUSED_COOLDOWN_MS = 60L * 60 * 1000
        const val TERMINAL_COOLDOWN_MS = 12L * 60 * 60 * 1000
        const val NOT_READY_COOLDOWN_MS = 30L * 60 * 1000
        private const val MAX_TRACKED_FAILURES = 200
    }
}
