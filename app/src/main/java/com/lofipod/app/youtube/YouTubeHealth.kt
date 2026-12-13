package com.lofipod.app.youtube

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-wide bookkeeping of how YouTube resolves are going: the circuit
 * breaker, the per-video "last failure" side channel the UI reads, and the
 * auto-download back-off.
 *
 * **Two kinds of evidence, two ways to clear them.** The class keeps
 * resolve-level (Innertube) evidence apart from stream-level (googlevideo)
 * evidence, because what disproves one says nothing about the other:
 *   - *Resolve level*: the player POST failing — [YtFailureKind.EXTRACTION_BROKEN]
 *     answers, a 429 or bot wall ([YtFailureKind.REFUSED]). A successful
 *     resolve ([recordSuccess]) disproves it and clears it.
 *   - *Stream level*: googlevideo refusing URLs the POST handed out — a
 *     403/410 that persists through fresh resolves ([recordStreamRefused]),
 *     a video that keeps needing 403 re-resolves even though its URLs had
 *     been working ("403 after some time", counted in [recordReresolve]),
 *     and a googlevideo 429 ([recordStreamRateLimited]). In exactly this
 *     failure mode the POSTs keep succeeding, so a successful resolve must
 *     NOT clear it; only googlevideo delivering bytes does
 *     ([recordBytesDelivered]). The "403 after some time" churn can't even be
 *     disproved by delivered bytes (those URLs deliver for a while before
 *     they are refused), so churn evidence only ages out of the window.
 *
 * **Circuit breaker.** When either kind of breakage hits at least
 * [BREAKER_DISTINCT_VIDEOS] distinct videos within [BREAKER_WINDOW_MS], the
 * client contract has almost certainly changed under us (YouTube retired a
 * client or started demanding tokens) — every further automatic attempt is
 * just more POSTs to the same wall. [degraded] flips on, YouTube
 * auto-download retries stop, and one diagnostics entry says so. A user tap
 * still tries (that is how the breaker learns it can close): a breaker
 * opened by resolve failures closes on the first successful resolve, one
 * opened by stream refusals on the first googlevideo bytes delivered.
 *
 * **Last-failure side channel.** The player's error reaches PlayerController
 * through the MediaSession, which flattens the exception chain to class
 * names and messages — `cause is YtError` can't be relied on there. So the
 * resolver writes the failure here, in-process, and the controller reads it
 * back by video id to show the right snackbar.
 *
 * **Stream-level evidence survives a restart.** The deferred auto-download
 * sweep runs once per cold process start, so evidence that lived only in
 * memory was gone exactly when it mattered: a new process started with the
 * breaker closed and re-fired every refused YouTube download. The
 * stream-level state ([StreamSnapshot]: per-video refusal and churn times,
 * the stream breaker, the googlevideo 429 cooldown) is therefore handed to
 * [persist] whenever it changes, and a new process is [seed]ed from it.
 * The resolve-level evidence stays in memory: a single successful POST
 * clears it, and the first resolve of a new process re-learns it at the
 * cost of one request.
 *
 * **Threading.** Every method may be called from any thread (loader
 * threads, the playback thread, downloader IO threads). One lock guards the
 * maps; it is never held across I/O or the [sink]. [recordBytesDelivered]
 * runs once per googlevideo chunk and returns on a volatile read when no
 * stream evidence is pending, which is the healthy steady state. [persist]
 * runs outside that lock, in change order, and must be cheap (the app does
 * a SharedPreferences `apply()`, whose disk write is asynchronous).
 *
 * Clock, diagnostics sink and persistence are injected so the breaker math
 * is a plain JVM unit test; the app wires the sink to
 * `AppDiagnostics.recordYouTube`.
 */
class YouTubeHealth(
    private val clock: () -> Long = System::currentTimeMillis,
    private val sink: (identifier: String, detail: String) -> Unit = { _, _ -> },
    /** Stream-level state the previous process left (see [StreamSnapshot]). */
    seed: StreamSnapshot? = null,
    /** Receives the stream-level state each time it changes. */
    private val persist: (StreamSnapshot) -> Unit = {},
) {
    /** Most recent failure for one video. [userMessage] is snackbar text. */
    data class Failure(
        val videoId: String,
        val kind: YtFailureKind,
        val userMessage: String,
        val atMs: Long,
    )

    /**
     * The stream-level state that has to outlive the process: what a cold
     * start needs so the launch orphan sweep doesn't re-fire downloads the
     * last process already found refused. Video ids and times only — never
     * a URL.
     *   - [refusedAt] / [churnAt]: videoId -> last persistent refusal /
     *     "403 after some time" trip, kept for [BREAKER_WINDOW_MS];
     *   - [breakerOpenedAtMs]: when the stream breaker opened, 0 while it
     *     is closed. Like the in-memory flag it doesn't age out: only
     *     googlevideo delivering bytes closes it;
     *   - [cooldownUntilMs]: end of a googlevideo 429 cooldown, 0 for none.
     */
    data class StreamSnapshot(
        val refusedAt: Map<String, Long> = emptyMap(),
        val churnAt: Map<String, Long> = emptyMap(),
        val breakerOpenedAtMs: Long = 0L,
        val cooldownUntilMs: Long = 0L,
    ) {
        val isEmpty: Boolean
            get() = refusedAt.isEmpty() && churnAt.isEmpty() && breakerOpenedAtMs <= 0L && cooldownUntilMs <= 0L

        /**
         * What is still in force at [now]: evidence inside the window, a
         * cooldown not yet over. A time further ahead of [now] than a
         * small slack means the wall clock was set back since it was
         * written; it is dropped rather than trusted to hold things off
         * for however long the clock moved.
         */
        fun pruned(now: Long): StreamSnapshot {
            fun keep(at: Long) = at - now <= CLOCK_SLACK_MS && now - at <= BREAKER_WINDOW_MS
            fun newest(m: Map<String, Long>) = m.entries
                .filter { YtUri.isValidId(it.key) && keep(it.value) }
                .sortedByDescending { it.value }
                .take(MAX_PERSISTED_VIDEOS)
                .associate { it.key to it.value }
            val cooldown = cooldownUntilMs.takeIf {
                it > now && it - now <= REFUSED_COOLDOWN_MS + CLOCK_SLACK_MS
            } ?: 0L
            return StreamSnapshot(
                refusedAt = newest(refusedAt),
                churnAt = newest(churnAt),
                breakerOpenedAtMs = breakerOpenedAtMs.coerceAtLeast(0L),
                cooldownUntilMs = cooldown,
            )
        }

        /** Line-based text form for one SharedPreferences string. */
        fun encode(): String = buildString {
            append(FORMAT).append('\n')
            if (breakerOpenedAtMs > 0L) append("b ").append(breakerOpenedAtMs).append('\n')
            if (cooldownUntilMs > 0L) append("u ").append(cooldownUntilMs).append('\n')
            for ((id, at) in refusedAt) append("r ").append(id).append(' ').append(at).append('\n')
            for ((id, at) in churnAt) append("c ").append(id).append(' ').append(at).append('\n')
        }

        companion object {
            private const val FORMAT = "yth1"

            /** Inverse of [encode]; null for absent or foreign text. Bad
             *  lines are skipped, never fatal: a corrupt entry must not
             *  stop the app from starting. */
            fun decode(text: String?): StreamSnapshot? {
                if (text.isNullOrBlank()) return null
                val lines = text.lines()
                if (lines.first().trim() != FORMAT) return null
                var breaker = 0L
                var cooldown = 0L
                val refused = HashMap<String, Long>()
                val churn = HashMap<String, Long>()
                for (line in lines.drop(1)) {
                    val parts = line.trim().split(' ')
                    when {
                        parts.size == 2 && parts[0] == "b" -> breaker = parts[1].toLongOrNull() ?: breaker
                        parts.size == 2 && parts[0] == "u" -> cooldown = parts[1].toLongOrNull() ?: cooldown
                        parts.size == 3 && (parts[0] == "r" || parts[0] == "c") && YtUri.isValidId(parts[1]) -> {
                            val at = parts[2].toLongOrNull() ?: continue
                            if (parts[0] == "r") refused[parts[1]] = at else churn[parts[1]] = at
                        }
                    }
                }
                return StreamSnapshot(refused, churn, breaker, cooldown)
            }
        }
    }

    /** Per-video record of googlevideo 403/410 re-resolves, for the
     *  "403 after some time" churn rule (see [recordReresolve]). */
    private class Reresolves(var lastAtMs: Long) {
        /** googlevideo delivered bytes for this video since its last
         *  re-resolve: the URL that just failed had been working. */
        var deliveredSince = false
        /** Times of re-resolves that followed delivered bytes. */
        val churnAt = ArrayDeque<Long>()
    }

    private val lock = Any()
    private val _degraded = MutableStateFlow(false)

    /** True while either circuit breaker is open (see the class KDoc). */
    val degraded: StateFlow<Boolean> = _degraded.asStateFlow()

    // --- resolve-level evidence: a successful resolve clears it ----------

    /** videoId -> last ExtractionBroken resolve time, pruned to the window. */
    private val brokenAt = HashMap<String, Long>()
    private var resolveBreakerOpen = false
    private var refusedUntilMs = 0L

    // --- stream-level evidence: only delivered bytes (or age) clear it ---

    /** videoId -> last time googlevideo refused even freshly resolved URLs. */
    private val streamRefusedAt = HashMap<String, Long>()
    /** videoId -> last time the video tripped the re-resolve churn rule. */
    private val streamChurnAt = HashMap<String, Long>()
    private val reresolves = LinkedHashMap<String, Reresolves>()
    private var streamBreakerOpen = false
    /** When the stream breaker opened (0 while closed); persisted with it. */
    private var streamBreakerOpenedAtMs = 0L
    /** googlevideo answered 429: this IP is rate-limited on the media host. */
    private var streamRefusedUntilMs = 0L

    /** Fast-path gate for [recordBytesDelivered]: false while nothing a
     *  delivered byte could clear or count is pending. Written under
     *  [lock] only. */
    @Volatile private var deliveryMatters = false

    private val lastFailures = LinkedHashMap<String, Failure>()

    /** (videoId|reason) pairs whose auto-download skip was already logged
     *  this process — the orphan sweep re-fires on every connect. */
    private val loggedSkips = HashSet<String>()

    // --- persistence of the stream-level state (see [StreamSnapshot]) ----

    /** A persisted field may have changed since the last [stagePersistLocked]. */
    private var streamDirty = false
    /** The state last handed out for [persist]; a write happens only when
     *  the new state differs from it. */
    private var lastStaged = StreamSnapshot()
    private var stagedVersion = 0L
    /** Orders [persist] calls: a write is dropped when a newer one already
     *  went out (they leave the main lock before writing). */
    private val persistLock = Any()
    private var writtenVersion = 0L

    private class Staged(val version: Long, val snapshot: StreamSnapshot)

    init {
        val restored = seed?.pruned(clock())
        if (restored != null && !restored.isEmpty) {
            synchronized(lock) {
                streamRefusedAt.putAll(restored.refusedAt)
                streamChurnAt.putAll(restored.churnAt)
                streamRefusedUntilMs = restored.cooldownUntilMs
                if (restored.breakerOpenedAtMs > 0L) {
                    streamBreakerOpen = true
                    streamBreakerOpenedAtMs = restored.breakerOpenedAtMs
                }
                lastStaged = restored
                publishLocked()
            }
            val now = clock()
            sink(
                "yt_health_restored",
                "breaker=${if (restored.breakerOpenedAtMs > 0L) "open" else "closed"} " +
                    "refused=${restored.refusedAt.size} churn=${restored.churnAt.size} " +
                    "cooldown_s=${if (restored.cooldownUntilMs > now) (restored.cooldownUntilMs - now) / 1000 else 0}",
            )
        }
    }

    fun recordSuccess(audio: ResolvedAudio, elapsedMs: Long) {
        val closed: Boolean
        synchronized(lock) {
            lastFailures.remove(audio.videoId)
            brokenAt.clear()
            refusedUntilMs = 0L
            loggedSkips.clear()
            val was = _degraded.value
            // Only the resolve-level breaker: a POST that works says nothing
            // about googlevideo accepting the URLs it returns.
            resolveBreakerOpen = false
            publishLocked()
            closed = was && !_degraded.value
        }
        sink(
            "yt_resolve_ok",
            "id=${audio.videoId} client=${audio.client} itag=${audio.itag} ms=$elapsedMs " +
                "clen=${audio.contentLength}",
        )
        if (closed) {
            sink("yt_degraded_off", "id=${audio.videoId} resolved via ${audio.client}; breaker closed")
        }
    }

    fun recordFailure(videoId: String, error: YtError, elapsedMs: Long) {
        val now = clock()
        var tripped = false
        var distinct = 0
        synchronized(lock) {
            putFailureLocked(videoId, error.kind, error.userMessage, now)
            when (error.kind) {
                YtFailureKind.EXTRACTION_BROKEN -> {
                    brokenAt[videoId] = now
                    brokenAt.values.removeAll { now - it > BREAKER_WINDOW_MS }
                    distinct = brokenAt.size
                    if (distinct >= BREAKER_DISTINCT_VIDEOS && !resolveBreakerOpen) {
                        resolveBreakerOpen = true
                        tripped = true
                        publishLocked()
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

    /**
     * A googlevideo 403/410 made the player or downloader drop the cached
     * URL and resolve again. [where] is "play" or "download".
     *
     * Also the "403 after some time" detector. That enforcement lets a
     * fresh URL work for a while and then refuses it, so neither caller's
     * consecutive-failure rule ever fires (both reset on progress) and the
     * POSTs all succeed. What it does leave is a video that keeps needing
     * re-resolves even though its URLs had been delivering: a re-resolve
     * that follows delivered bytes counts, and [RERESOLVE_CHURN_LIMIT] of
     * them for one video within [RERESOLVE_CHURN_WINDOW_MS] record a
     * stream refusal for it. A run of re-resolves with no bytes in between
     * is the hard-refusal pattern instead, which [recordStreamRefused]
     * already counts.
     */
    fun recordReresolve(videoId: String, where: String, httpCode: Int, attempt: Int) {
        val now = clock()
        var churned = 0
        var tripped = 0
        val staged: Staged?
        synchronized(lock) {
            pruneReresolvesLocked(now)
            val r = reresolves.remove(videoId) ?: Reresolves(now)
            if (r.deliveredSince) {
                r.churnAt.addLast(now)
                while (r.churnAt.isNotEmpty() && now - r.churnAt.first() > RERESOLVE_CHURN_WINDOW_MS) {
                    r.churnAt.removeFirst()
                }
                if (r.churnAt.size >= RERESOLVE_CHURN_LIMIT) {
                    churned = r.churnAt.size
                    r.churnAt.clear()
                    streamChurnAt[videoId] = now
                    streamDirty = true
                    tripped = noteStreamEvidenceLocked(now)
                }
            }
            r.deliveredSince = false
            r.lastAtMs = now
            // Re-inserted last: the map's order is least recently re-resolved first.
            reresolves[videoId] = r
            while (reresolves.size > MAX_TRACKED_FAILURES) reresolves.remove(reresolves.keys.first())
            publishLocked()
            staged = stagePersistLocked(now)
        }
        writePersisted(staged)
        sink("yt_reresolve_403", "id=$videoId where=$where http=$httpCode attempt=$attempt")
        if (churned > 0) {
            sink(
                "yt_stream_refused",
                "id=$videoId where=$where kind=churn reresolves=$churned within " +
                    "${RERESOLVE_CHURN_WINDOW_MS / 60_000} min after working URLs",
            )
        }
        if (tripped > 0) sinkStreamTripped(tripped)
    }

    /**
     * googlevideo kept refusing even freshly resolved URLs (403/410 through
     * every re-resolve). Stream-level evidence: counts toward the breaker,
     * and is cleared by delivered bytes, never by a successful resolve.
     * Shows to the user as an ExtractionBroken ("an update may be needed").
     */
    fun recordStreamRefused(videoId: String, where: String, httpCode: Int) {
        val now = clock()
        val error = YtError.ExtractionBroken(
            "googlevideo HTTP $httpCode persisted after re-resolve (where=$where)", null, httpCode,
        )
        val tripped: Int
        val staged: Staged?
        synchronized(lock) {
            putFailureLocked(videoId, error.kind, error.userMessage, now)
            streamRefusedAt[videoId] = now
            streamDirty = true
            tripped = noteStreamEvidenceLocked(now)
            publishLocked()
            staged = stagePersistLocked(now)
        }
        writePersisted(staged)
        sink("yt_stream_refused", "id=$videoId where=$where http=$httpCode kind=persistent")
        if (tripped > 0) sinkStreamTripped(tripped)
    }

    /**
     * googlevideo answered 429: this IP is rate-limited on the media host.
     * Holds automatic downloads off for [REFUSED_COOLDOWN_MS] — not wiped by
     * a successful resolve (the POSTs still work in this mode), only by a
     * network change or googlevideo delivering bytes again.
     */
    fun recordStreamRateLimited(videoId: String, where: String) {
        val now = clock()
        val error = YtError.Refused("googlevideo HTTP 429 (where=$where)", null, 429)
        val entered: Boolean
        val staged: Staged?
        synchronized(lock) {
            putFailureLocked(videoId, error.kind, error.userMessage, now)
            entered = now >= streamRefusedUntilMs
            streamRefusedUntilMs = now + REFUSED_COOLDOWN_MS
            streamDirty = true
            publishLocked()
            // Each retry pushes the deadline; persisting only the start of
            // a cooldown keeps the player's retry ladder from writing
            // prefs on every error (a restart then ends it a bit early).
            staged = if (entered) stagePersistLocked(now) else null
        }
        writePersisted(staged)
        // The player's retries land here once per error; log the start only.
        if (entered) sink("yt_stream_refused", "id=$videoId where=$where http=429 kind=rate_limited")
    }

    /**
     * googlevideo delivered audio bytes for [videoId] (the downloader after
     * a chunk made progress; the player on the first byte read after a
     * YouTube open). The only signal that disproves stream-level refusal:
     * clears persistent-refusal evidence and the googlevideo 429 cooldown,
     * and closes a stream-opened breaker unless churn evidence alone still
     * holds it open. Cheap: one volatile read in the healthy steady state.
     */
    fun recordBytesDelivered(videoId: String) {
        if (!deliveryMatters) return
        val now = clock()
        val closed: Boolean
        val staged: Staged?
        synchronized(lock) {
            val was = _degraded.value
            pruneReresolvesLocked(now)
            reresolves[videoId]?.deliveredSince = true
            if (streamRefusedAt.isNotEmpty() || streamRefusedUntilMs != 0L) {
                streamRefusedAt.clear()
                streamRefusedUntilMs = 0L
                streamDirty = true
                loggedSkips.clear()
                // This video is being served: a refusal recorded for it is
                // stale and must not become the snackbar for a later,
                // unrelated player error. (Stream refusals always open this
                // slow path, which is the case that needs it.)
                lastFailures.remove(videoId)
            }
            if (streamBreakerOpen) {
                pruneStreamLocked(now)
                if (streamDistinctLocked() < BREAKER_DISTINCT_VIDEOS) {
                    streamBreakerOpen = false
                    streamBreakerOpenedAtMs = 0L
                    streamDirty = true
                    loggedSkips.clear()
                }
            }
            publishLocked()
            closed = was && !_degraded.value
            // Null unless something above changed: the per-chunk calls
            // that only mark a re-resolved video as delivering cost nothing.
            staged = stagePersistLocked(now)
        }
        writePersisted(staged)
        if (closed) sink("yt_degraded_off", "id=$videoId googlevideo delivered audio; breaker closed")
    }

    /** The network under us changed: a Refused verdict was about the old one. */
    fun onNetworkChanged() {
        val staged: Staged?
        synchronized(lock) {
            refusedUntilMs = 0L
            if (streamRefusedUntilMs != 0L) {
                streamRefusedUntilMs = 0L
                streamDirty = true
            }
            publishLocked()
            staged = stagePersistLocked(clock())
        }
        writePersisted(staged)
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
     *   - a breaker is open;
     *   - this network was refused (Innertube or googlevideo) within
     *     [REFUSED_COOLDOWN_MS];
     *   - googlevideo refused this video's streams within the breaker
     *     window (kept apart from [lastFailures], which a successful
     *     resolve wipes);
     *   - this video recently failed in a way a retry soon won't fix.
     */
    fun autoDownloadBlockReason(videoId: String): String? = synchronized(lock) {
        val now = clock()
        if (_degraded.value) return@synchronized "degraded"
        if (now < refusedUntilMs) return@synchronized "refused_cooldown"
        if (now < streamRefusedUntilMs) return@synchronized "stream_refused_cooldown"
        val streamAt = maxOf(streamRefusedAt[videoId] ?: Long.MIN_VALUE, streamChurnAt[videoId] ?: Long.MIN_VALUE)
        if (streamAt != Long.MIN_VALUE && now - streamAt <= BREAKER_WINDOW_MS) {
            return@synchronized "recent_stream_refused"
        }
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

    // --- internals (callers hold [lock]) ---------------------------------

    private fun putFailureLocked(videoId: String, kind: YtFailureKind, userMessage: String, now: Long) {
        lastFailures.remove(videoId)
        lastFailures[videoId] = Failure(videoId, kind, userMessage, now)
        while (lastFailures.size > MAX_TRACKED_FAILURES) {
            lastFailures.remove(lastFailures.keys.first())
        }
    }

    /** Publish [degraded] and the delivery fast-path gate. */
    private fun publishLocked() {
        val open = resolveBreakerOpen || streamBreakerOpen
        if (_degraded.value != open) _degraded.value = open
        deliveryMatters = streamBreakerOpen || streamRefusedAt.isNotEmpty() ||
            streamRefusedUntilMs != 0L || reresolves.isNotEmpty()
    }

    private fun pruneStreamLocked(now: Long) {
        val refusedAged = streamRefusedAt.values.removeAll { now - it > BREAKER_WINDOW_MS }
        val churnAged = streamChurnAt.values.removeAll { now - it > BREAKER_WINDOW_MS }
        if (refusedAged || churnAged) streamDirty = true
    }

    private fun streamDistinctLocked(): Int = when {
        streamChurnAt.isEmpty() -> streamRefusedAt.size
        streamRefusedAt.isEmpty() -> streamChurnAt.size
        else -> (streamRefusedAt.keys + streamChurnAt.keys).size
    }

    /** New stream evidence landed: prune, and open the stream breaker when
     *  it now spans enough videos. Returns the distinct count when this
     *  call tripped it, else 0. */
    private fun noteStreamEvidenceLocked(now: Long): Int {
        pruneStreamLocked(now)
        val distinct = streamDistinctLocked()
        if (distinct >= BREAKER_DISTINCT_VIDEOS && !streamBreakerOpen) {
            streamBreakerOpen = true
            streamBreakerOpenedAtMs = now
            streamDirty = true
            return distinct
        }
        return 0
    }

    /** When a persisted field changed, the new [StreamSnapshot] to write
     *  (null when nothing did, or it came out the same). */
    private fun stagePersistLocked(now: Long): Staged? {
        if (!streamDirty) return null
        streamDirty = false
        val snapshot = StreamSnapshot(
            refusedAt = HashMap(streamRefusedAt),
            churnAt = HashMap(streamChurnAt),
            breakerOpenedAtMs = if (streamBreakerOpen) maxOf(streamBreakerOpenedAtMs, 1L) else 0L,
            cooldownUntilMs = streamRefusedUntilMs,
        ).pruned(now)
        if (snapshot == lastStaged) return null
        lastStaged = snapshot
        return Staged(++stagedVersion, snapshot)
    }

    /** Hand [staged] to [persist] unless a newer state already went out.
     *  Called outside [lock]. */
    private fun writePersisted(staged: Staged?) {
        if (staged == null) return
        synchronized(persistLock) {
            if (staged.version <= writtenVersion) return
            writtenVersion = staged.version
            runCatching { persist(staged.snapshot) }
        }
    }

    private fun pruneReresolvesLocked(now: Long) {
        if (reresolves.isEmpty()) return
        reresolves.values.removeAll { now - it.lastAtMs > RERESOLVE_CHURN_WINDOW_MS }
    }

    private fun sinkStreamTripped(distinct: Int) {
        sink(
            "yt_degraded_on",
            "googlevideo refused streams of $distinct distinct videos within ${BREAKER_WINDOW_MS / 60_000} min; " +
                "YouTube auto-downloads paused until googlevideo delivers audio again",
        )
    }

    companion object {
        const val BREAKER_DISTINCT_VIDEOS = 3
        const val BREAKER_WINDOW_MS = 60L * 60 * 1000
        /** Research: a refused IP stays refused for a while; don't hammer. */
        const val REFUSED_COOLDOWN_MS = 60L * 60 * 1000
        const val TERMINAL_COOLDOWN_MS = 12L * 60 * 60 * 1000
        const val NOT_READY_COOLDOWN_MS = 30L * 60 * 1000
        /**
         * Re-resolves after delivered bytes, for one video, that count as a
         * stream refusal. Legitimate causes (URL expiry is hours away, a
         * Wi-Fi/mobile switch costs one) almost never reach this within the
         * window; the "403 after some time" mode re-resolves about once per
         * chunk, i.e. every few minutes while playing.
         */
        const val RERESOLVE_CHURN_LIMIT = 4
        const val RERESOLVE_CHURN_WINDOW_MS = 30L * 60 * 1000
        private const val MAX_TRACKED_FAILURES = 200
        /** Per-map cap on persisted videos (newest kept). */
        const val MAX_PERSISTED_VIDEOS = 64
        /** Persisted times this far past "now" are still believed (clock
         *  jitter); further means the wall clock went back. */
        const val CLOCK_SLACK_MS = 5L * 60 * 1000
    }
}
