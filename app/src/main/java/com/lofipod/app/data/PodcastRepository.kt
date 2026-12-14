package com.lofipod.app.data

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import com.lofipod.app.data.model.Episode
import com.lofipod.app.data.model.Podcast
import com.lofipod.app.diagnostics.AppDiagnostics
import com.lofipod.app.diagnostics.StartupTimings
import com.lofipod.app.parser.FeedFetcher
import com.lofipod.app.parser.RssParser
import com.lofipod.app.parser.SourceEntry
import com.lofipod.app.parser.SourcesFileParser
import com.lofipod.app.parser.SquarespaceBlogFetcher
import com.lofipod.app.parser.YouTubeSermonMapper
import com.lofipod.app.parser.YouTubeSupplement
import com.lofipod.app.parser.YouTubeSupplementFetcher
import com.lofipod.app.youtube.YtUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The app's single source of truth for podcast feeds: fetches every source,
 * merges each fetch into the feed's remembered history, persists it, and
 * publishes it through [podcasts] the moment that ONE feed is done.
 *
 * v0.11.6 reshaped this from "a cache the catalog snapshots at the end of a
 * refresh" into an observable store, because every staleness bug traced to
 * readers holding private snapshots: the catalog only took fresh data after
 * the slowest of 21 sources finished, an open Episodes screen never saw a
 * refresh land, and a per-feed refresh updated the card but not the list the
 * card opened. Now [fetchOne] — whoever calls it: the full refresh, a
 * long-press, a deep link, [FeedRefreshWorker] — publishes atomically per
 * feed, and every screen collects [podcasts] / [podcastFlow].
 *
 * Refresh triggers are deduplicated here ([refreshAll] is single-flight), so
 * the catalog's pull, the app-foreground check and the periodic worker share
 * one in-flight refresh instead of stacking 21-feed refreshes on top of each
 * other. Expensive follow-up work (scripture tagging) runs on this
 * repository's own scope after the network permit is released, and only for
 * episodes a fetch actually added or changed.
 */
class PodcastRepository(
    private val context: Context
) {
    /**
     * Some podcast hosts (e.g. ccmodesto.com fronted by mod_security) reject
     * non-browser-like User-Agents with HTTP 406. A Mozilla-style UA gets through
     * everywhere we've tested without any other change.
     */
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .addInterceptor { chain ->
            val req = chain.request().newBuilder()
                .header("User-Agent", BROWSER_UA)
                .build()
            chain.proceed(req)
        }
        .build()

    /**
     * Process-lifetime scope for work that must outlive whichever caller
     * started it: a refresh begun from the catalog keeps going when the user
     * navigates away (its results publish into [podcasts] for every other
     * screen), and a commit is never torn in half by a cancelled viewModelScope.
     */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Optional Kabod Pack loader. When set, [fetchOne] routes feeds with the
     * `kabod://` scheme through it instead of HTTP. Wired up by [com.lofipod.app.LofiPodApp].
     */
    @Volatile var kabodLoader: KabodAssetLoader? = null

    /**
     * Disk cache for parsed feeds. Wired up by [com.lofipod.app.LofiPodApp].
     * When set, [hydrateFromDisk] populates [podcasts] from disk on first call,
     * and [fetchOne] persists each changed fetch back to disk. Lets the
     * Catalog render instantly on cold start with stale-but-valid data
     * before the network refresh completes.
     */
    @Volatile var diskCache: FeedDiskCache? = null

    /**
     * Optional post-fetch hook, used by
     * [com.lofipod.app.bible.ScriptureIndexer] to auto-tag episode passage
     * references. Keeping it as a hook means `PodcastRepository` doesn't
     * need to know about the indexer.
     *
     * Receives a [Podcast] whose `episodes` are ONLY the ones a fetch
     * added or whose title/description changed (all of them on a feed's
     * first-ever fetch) — re-tagging an unchanged 1,000-episode feed on
     * every refresh was ~1.8 s of regex CPU plus thousands of Room
     * round-trips per full refresh. Runs on [scope], serialized, AFTER the
     * fetch has released its network permit and timeout.
     */
    @Volatile var afterFetchHook: (suspend (Podcast) -> Unit)? = null

    private val _podcasts = MutableStateFlow<Map<String, Podcast>>(emptyMap())

    /**
     * Every loaded podcast, keyed by feedUrl. Updated atomically, per feed,
     * as each fetch commits (and once, in bulk, by disk hydration). A feed
     * whose refresh fails keeps its last good copy here.
     */
    val podcasts: StateFlow<Map<String, Podcast>> = _podcasts.asStateFlow()

    /** One feed's live podcast; emits only when that feed's content changes. */
    fun podcastFlow(feedUrl: String): Flow<Podcast?> =
        _podcasts.map { it[feedUrl] }.distinctUntilChanged()

    /** Per-feed revalidation state; mirrors what's on disk next to each podcast. */
    private val validators = ConcurrentHashMap<String, FeedDiskCache.Validators>()

    /**
     * One lock per feed so two fetches of the SAME feed (a long-press
     * refresh landing during a full refresh) never interleave their
     * read-merge-write — the second simply runs after the first and
     * revalidates against what it committed (usually a cheap 304).
     */
    private val feedLocks = ConcurrentHashMap<String, Mutex>()

    /** Process-lifetime scratch prefs for refresh/tagging bookkeeping. */
    private val prefs: SharedPreferences by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    // ---- Disk hydration -------------------------------------------------

    /**
     * The one disk read, shared by every caller. `lazy` is synchronized, so
     * concurrent first callers can't both start a read (the old
     * check-then-set flag pair could).
     */
    private val hydration: Deferred<Unit> by lazy { scope.async { hydrateOnce() } }

    /**
     * Wait for the disk cache to be loaded into [podcasts]. Idempotent — first
     * call kicks off the read; subsequent calls await the same Deferred.
     * Safe to call before [diskCache] is set; in that case completes
     * immediately without populating. Caller blocks on this before calling
     * [cached] to ensure cold-start reads see disk-cached entries.
     */
    suspend fun hydrateFromDisk() = hydration.await()

    private suspend fun hydrateOnce() {
        val dc = diskCache ?: return
        val t0 = System.nanoTime()
        try {
            // Smallest first, so most cards land in the first moments while
            // the multi-MB feeds are still decoding.
            val files = dc.cacheFiles().sortedBy { it.length() }
            // A few files decode in parallel: the cache is ~one JSON per
            // feed, the big ones several MB, and the refresh that follows
            // needs their validators before it can send conditional GETs.
            // Capped so the transient String + JSON trees of every feed
            // aren't all alive at once.
            //
            // Each feed is published the moment ITS file decodes. Publishing
            // once at the end (awaitAll) held the whole catalog on the
            // full-screen "Loading feeds (0 / N)" list until the slowest
            // multi-MB file finished: 15-20 s on a cold start measured on
            // the emulator, with every card already sitting on disk.
            // [hydrateFromDisk] still completes only when every file is in,
            // so callers that need the full set keep waiting for it.
            val sem = Semaphore(HYDRATE_PARALLELISM)
            coroutineScope {
                for (f in files) {
                    launch {
                        val e = sem.withPermit { dc.readFile(f) } ?: return@launch
                        val url = e.podcast.feedUrl
                        validators.putIfAbsent(url, e.validators)
                        // The canon's channel overrides (e.g. the working
                        // cover for CCM's Sunday feeds, whose own image is
                        // an empty file) apply to the disk copy too, so the
                        // first frame of a cold start already has them.
                        val pod = applySourceOverrides(canonical(SourceEntry(url, null)), e.podcast)
                        // Anything already in memory came from a fetch or a
                        // pack load and is at least as fresh as disk — it wins.
                        _podcasts.update { current ->
                            if (current.containsKey(url)) current else current + (url to pod)
                        }
                    }
                }
            }
        } finally {
            StartupTimings.record("feed_disk_cache_hydrate", t0)
        }
    }

    suspend fun loadSourcesFile(uri: Uri): List<SourceEntry> = withContext(Dispatchers.IO) {
        context.contentResolver.openInputStream(uri)?.use { ins ->
            SourcesFileParser.parse(ins.bufferedReader().readText())
        } ?: emptyList()
    }

    // ---- Refresh state + triggers -----------------------------------------

    enum class FeedStatus { LOADING, OK, FAILED, TIMEOUT }

    /** Last known outcome of one feed's most recent fetch attempt. */
    data class FeedRefreshStatus(
        val status: FeedStatus,
        val errorMessage: String? = null,
    )

    /** Observable refresh bookkeeping for the catalog's spinner, banner and error chips. */
    data class RefreshState(
        /** A full refresh ([refreshAll]) is in flight. Drives pull-to-refresh
         *  and the "Refreshing feeds X / N" banner independently of how much
         *  is already cached (the old `loading` flag went false once every
         *  feed was cached, so manual refreshes showed no feedback at all). */
        val refreshing: Boolean = false,
        /** Sources of the current (or most recent) full refresh — the banner's denominator. */
        val sources: List<SourceEntry> = emptyList(),
        /** Per-feed status of the latest attempt by ANY path (full refresh or long-press). */
        val statuses: Map<String, FeedRefreshStatus> = emptyMap(),
        /** Wall clock of the last full refresh in which at least one network feed succeeded. */
        val lastSuccessAt: Long = 0L,
        /** Full refreshes finished in this process. */
        val completedRuns: Int = 0,
    )

    private val _refreshState = MutableStateFlow(RefreshState())
    val refreshState: StateFlow<RefreshState> = _refreshState.asStateFlow()

    private val refreshLock = Any()
    private var inFlight: Deferred<List<Podcast>>? = null

    /**
     * Refresh every source — single-flight: while a refresh is running,
     * every caller (pull-to-refresh, overflow menu, foreground check,
     * worker) gets the SAME in-flight [Deferred] instead of starting
     * another. Non-suspending; await the result only if you need it.
     *
     * [recordTimings] adds per-feed phases to [StartupTimings]. That list
     * lives for the process and only grows, so timings are recorded for
     * the process's first refresh and for refreshes the user asked for —
     * not for the background foreground/worker refreshes, which would
     * otherwise append ~40 entries every half hour for the life of a
     * long-running (playback-pinned) process.
     */
    fun refreshAll(
        sources: List<SourceEntry> = Sources.ALL,
        recordTimings: Boolean = false,
    ): Deferred<List<Podcast>> {
        synchronized(refreshLock) {
            inFlight?.takeIf { it.isActive }?.let { return it }
            val record = recordTimings || _refreshState.value.completedRuns == 0
            return scope.async { runRefresh(sources, record) }.also { inFlight = it }
        }
    }

    /**
     * Refresh only if the last successful full refresh is older than
     * [maxAgeMs] (or never happened in this process). Called on app
     * foreground: the activity is singleTask and the process stays alive
     * under PlaybackService, so without this the catalog's one launch-time
     * refresh could be days old when the user returns via the notification,
     * recents or the car.
     */
    fun refreshIfStale(maxAgeMs: Long) {
        val last = _refreshState.value.lastSuccessAt
        if (last > 0L && System.currentTimeMillis() - last < maxAgeMs) return
        refreshAll()
    }

    private suspend fun runRefresh(sources: List<SourceEntry>, recordTimings: Boolean): List<Podcast> {
        _refreshState.update { s ->
            s.copy(
                refreshing = true,
                sources = sources,
                statuses = s.statuses + sources.associate {
                    it.feedUrl to FeedRefreshStatus(FeedStatus.LOADING)
                },
            )
        }
        val anyNetworkOk = AtomicBoolean(false)
        // Feeds this run carried to a terminal status (OK / TIMEOUT /
        // FAILED — runOne reports each through onProgress). Written from
        // IO threads, hence the concurrent set.
        val finished = ConcurrentHashMap.newKeySet<String>()
        try {
            hydrateFromDisk()
            return fetchFeeds(sources, recordTimings) { src, status, _ ->
                finished += src.feedUrl
                if (status == FeedStatus.OK && !isLocal(src)) anyNetworkOk.set(true)
            }
        } finally {
            val now = System.currentTimeMillis()
            val urls = sources.mapTo(HashSet()) { it.feedUrl }
            _refreshState.update { s ->
                s.copy(
                    refreshing = false,
                    completedRuns = s.completedRuns + 1,
                    // Kabod-only success (e.g. offline) isn't "fresh feeds".
                    lastSuccessAt = if (anyNetworkOk.get()) now else s.lastSuccessAt,
                    // A refresh that died abnormally mustn't leave spinners
                    // behind — but only for feeds THIS run left unfinished.
                    // A LOADING on a feed the run already finished belongs to
                    // a concurrent long-press refreshOne that is still
                    // running; flipping it to "Refresh interrupted" painted a
                    // false failure chip on that card until it landed.
                    statuses = s.statuses.mapValues { (url, st) ->
                        if (url in urls && url !in finished && st.status == FeedStatus.LOADING) {
                            FeedRefreshStatus(FeedStatus.FAILED, "Refresh interrupted")
                        } else st
                    },
                )
            }
        }
    }

    private fun setStatus(feedUrl: String, status: FeedStatus, error: String?) {
        _refreshState.update { s ->
            s.copy(statuses = s.statuses + (feedUrl to FeedRefreshStatus(status, error)))
        }
    }

    /**
     * Fetch all feeds in parallel. Each feed has a hard timeout (its
     * fetcher's [FeedFetcher.timeoutMs]); feeds that fail or time out are
     * logged and skipped — their last good copy stays in [podcasts]. We
     * keep going so one bad feed doesn't sink the list.
     *
     * [onProgress] is invoked from IO threads each time a feed transitions
     * state (in addition to [refreshState], which is always updated).
     */
    suspend fun fetchFeeds(
        sources: List<SourceEntry>,
        recordTimings: Boolean = true,
        onProgress: (SourceEntry, FeedStatus, errorMessage: String?) -> Unit = { _, _, _ -> }
    ): List<Podcast> = coroutineScope {
        // Cap concurrent in-flight fetches. Without this, 16+ simultaneous
        // TLS handshakes + parses can starve a flaky network or slow CPU
        // (Pixel 7 reports vs Pixel 8). 8 keeps most of the parallel speedup
        // while reducing contention for users on weaker connections.
        val sem = Semaphore(MAX_CONCURRENT_FETCHES)
        sources.map { src ->
            async(Dispatchers.IO) {
                // Bundled packs parse from the APK — no network, so they
                // don't queue behind slow feeds for a permit.
                if (isLocal(src)) runOne(src, recordTimings, onProgress)
                else sem.withPermit { runOne(src, recordTimings, onProgress) }
            }
        }.awaitAll().filterNotNull()
    }

    private suspend fun runOne(
        src: SourceEntry,
        recordTimings: Boolean,
        onProgress: (SourceEntry, FeedStatus, String?) -> Unit,
    ): Podcast? {
        val timeoutMs = src.fetcher.timeoutMs
        return try {
            val pod = withTimeoutOrNull(timeoutMs) { fetchSource(src, recordTimings) }
            if (pod != null) {
                setStatus(src.feedUrl, FeedStatus.OK, null)
                onProgress(src, FeedStatus.OK, null)
            } else {
                val msg = "Timed out after ${timeoutMs / 1000}s"
                setStatus(src.feedUrl, FeedStatus.TIMEOUT, msg)
                onProgress(src, FeedStatus.TIMEOUT, msg)
                AppDiagnostics.recordFeedFailure(src.feedUrl, msg)
            }
            pod
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            System.err.println("Feed failed: ${src.feedUrl} -> ${e.message}")
            val msg = e.message ?: e.javaClass.simpleName
            setStatus(src.feedUrl, FeedStatus.FAILED, msg)
            onProgress(src, FeedStatus.FAILED, msg)
            AppDiagnostics.recordFeedFailure(src.feedUrl, msg)
            null
        }
    }

    /**
     * Refresh ONE source (catalog long-press, group refresh, "Refresh
     * packs"). Same timeout, status and diagnostics handling as a full
     * refresh, and — like every fetch now — the result is published to
     * [podcasts], so the Episodes list, autoplay and search see it too.
     * Runs on the repository scope so leaving the screen can't cancel a
     * commit half-way. Returns null when the fetch failed or timed out.
     */
    suspend fun refreshOne(src: SourceEntry): Podcast? = scope.async {
        setStatus(src.feedUrl, FeedStatus.LOADING, null)
        runOne(src, recordTimings = true) { _, _, _ -> }
    }.await()

    // ---- Fetch ----------------------------------------------------------

    /**
     * Fetch, merge, persist and publish one source. Everything runs on
     * Dispatchers.IO (callers include viewModelScope and a LaunchedEffect —
     * the merge of a 1,000-episode feed used to run on Main for those).
     * Blocking HTTP goes through [runInterruptible], so coroutine
     * cancellation (e.g. from [withTimeoutOrNull]) actually interrupts the
     * worker thread — which OkHttp's [okhttp3.Call.execute] honors.
     *
     * Synthetic `kabod://` URLs short-circuit to the bundled-asset loader (no HTTP).
     */
    suspend fun fetchOne(src: SourceEntry): Podcast = fetchSource(src, recordTimings = true)

    private suspend fun fetchSource(srcIn: SourceEntry, recordTimings: Boolean): Podcast =
        withContext(Dispatchers.IO) {
            val src = canonical(srcIn)
            val lock = feedLocks.getOrPut(src.feedUrl) { Mutex() }
            lock.withLock { fetchLocked(src, recordTimings) }
        }

    private suspend fun fetchLocked(src: SourceEntry, recordTimings: Boolean): Podcast {
        val tStart = System.nanoTime()
        val label = feedPhaseName(src.feedUrl)
        val loader = kabodLoader
        if (loader != null && loader.isKabodFeed(src.feedUrl)) {
            val pod = loader.loadIntoCache(src.feedUrl)
                ?: error("Kabod pack not found for ${src.feedUrl}")
            val out = applySourceOverrides(src, pod)
            publish(out)
            if (recordTimings) StartupTimings.record(label, tStart)
            return out
        }
        // History merge and conditional headers both need the disk copy.
        hydrateFromDisk()
        val out = when (src.fetcher) {
            FeedFetcher.RSS -> fetchRss(src, label, recordTimings)
            FeedFetcher.SQUARESPACE_BLOG -> fetchSquarespace(src)
        }
        if (recordTimings) StartupTimings.record(label, tStart)
        return out
    }

    private sealed class NetResult {
        object NotModified : NetResult()
        class Body(val bytes: ByteArray, val etag: String?, val lastModified: String?) : NetResult()
    }

    /**
     * Conditional GET of one RSS document. Three outcomes, cheapest first:
     *  - 304 Not Modified (13 of the 17 canon feeds send an ETag and/or
     *    Last-Modified; the slow, un-gzipped desiringgod feeds answer a
     *    revalidation with 0 bytes in ~0.7 s instead of 2.4 MB in ~10 s):
     *    return the cached copy, nothing else runs.
     *  - 200 with a body whose SHA-256 equals the last parsed body (servers
     *    that ignore validators): skip parse/merge/disk/tagging likewise.
     *    The fresh validators are kept in memory only — persisting them
     *    would mean rewriting the whole feed file, the very cost this path
     *    exists to avoid; worst case is one extra download per process.
     *  - Changed body: parse, merge, publish, persist, tag the diff.
     */
    private suspend fun fetchRss(src: SourceEntry, label: String, recordTimings: Boolean): Podcast {
        val url = src.feedUrl
        val previous = _podcasts.value[url]
        // Validators only mean something alongside the content they validate,
        // and only for a copy this version's reader made: one an older
        // RssParser.REVISION parsed is fetched and parsed in full, once, so
        // a reader fix reaches a feed that answers 304 or never changes.
        val v = if (previous != null) {
            validators[url]?.takeIf { it.parserRev == RssParser.REVISION }
        } else null
        val tNet = System.nanoTime()
        val net = runInterruptible(Dispatchers.IO) {
            val rb = Request.Builder().url(url)    // UA is set globally by the http interceptor
            v?.etag?.let { rb.header("If-None-Match", it) }
            v?.lastModified?.let { rb.header("If-Modified-Since", it) }
            http.newCall(rb.build()).execute().use { resp ->
                when {
                    resp.code == 304 && previous != null -> NetResult.NotModified
                    !resp.isSuccessful -> error("HTTP ${resp.code} for $url")
                    else -> NetResult.Body(
                        bytes = resp.body?.bytes() ?: error("Empty body"),
                        etag = resp.header("ETag"),
                        lastModified = resp.header("Last-Modified"),
                    )
                }
            }
        }
        if (recordTimings) StartupTimings.record("${label}_net", tNet)
        when (net) {
            is NetResult.NotModified -> return publishOverrides(src, previous!!)
            is NetResult.Body -> {
                val hash = sha256Hex(net.bytes)
                val newV = FeedDiskCache.Validators(
                    etag = net.etag,
                    lastModified = net.lastModified,
                    bodySha256 = hash,
                    parserRev = RssParser.REVISION,
                )
                if (previous != null && v?.bodySha256 == hash) {
                    validators[url] = newV
                    return publishOverrides(src, previous)
                }
                val tParse = System.nanoTime()
                val parsed = RssParser.parse(url, net.bytes)
                if (recordTimings) StartupTimings.record("${label}_parse", tParse)
                return commit(applySourceOverrides(src, parsed), previous, newV, historical = false)
            }
        }
    }

    /**
     * Walk a Squarespace blog collection ([SquarespaceBlogFetcher.walk]),
     * committing page by page: on the first fetch the Agape card appears
     * after one page instead of after twenty, and a walk cut short by the
     * timeout or process death keeps what it read — the resume offset rides
     * along in the persisted validators.
     *
     * A source with a [SourceEntry.youtube] supplement also gets its
     * YouTube-only sermons, in two commits around the walk:
     *  - the bundled backlog BEFORE it (historical; offline-safe, so a
     *    first run without network, or a first walk cut off by the
     *    timeout, still shows them);
     *  - the live Atom feed AFTER it, on every outcome — UNCHANGED (the
     *    steady state: Agape's archive is frozen), UPDATED, or a walk that
     *    threw — because dedupe against the archive needs the walk's
     *    result. Its failure never fails the refresh.
     *
     * Every commit writes the composite fetcherState
     * ([YouTubeSupplementFetcher.encodeState]): the walk's sink carries the
     * YouTube half forward and the YouTube commits carry the walk half and
     * the head fingerprint — dropping either would re-walk the head, or
     * lose the feed's validators, on every refresh.
     */
    private suspend fun fetchSquarespace(src: SourceEntry): Podcast {
        val url = src.feedUrl
        val start = _podcasts.value[url]
        val v0 = if (start != null) validators[url] else null
        val yt = src.youtube
        val ytState0 = yt?.let { YouTubeSupplementFetcher.decodeState(v0?.fetcherState) }
        val backlog = yt?.backlogAsset?.let { youTubeBacklog(url, it) }.orEmpty()
        if (backlog.isNotEmpty()) {
            commit(
                fresh = youTubeFresh(src, _podcasts.value[url], backlog),
                previous = _podcasts.value[url],
                newV = validators[url] ?: FeedDiskCache.Validators(),
                historical = true,
            )
        }
        // "History" means archive posts: YouTube items alone (an earlier
        // first run that was offline) must not make the walk treat its
        // first real read as fresh publications and badge 20 sermons "new".
        val hasArchive = start?.episodes?.any { !YtUri.isYouTube(it.audioUrl) } == true
        val known = HashSet<String>()
        start?.episodes?.forEach { known += it.guid }
        var headFingerprint = v0?.bodySha256
        var walkError: Exception? = null
        val outcome = try {
            SquarespaceBlogFetcher.walk(
                http = http,
                feedUrl = url,
                initialState = SquarespaceBlogFetcher.WalkState.decode(v0?.fetcherState),
                hasHistory = hasArchive,
                previousHeadFingerprint = v0?.bodySha256,
                isKnown = { it in known },
            ) { page, state, historical, fingerprint ->
                if (fingerprint != null) headFingerprint = fingerprint
                val fresh = Podcast(
                    feedUrl = url,
                    title = page.siteTitle ?: url,
                    author = null,
                    description = null,
                    artworkUrl = page.siteLogoUrl,
                    episodes = page.episodes,
                )
                commit(
                    fresh = applySourceOverrides(src, fresh),
                    previous = _podcasts.value[url],
                    newV = FeedDiskCache.Validators(
                        bodySha256 = headFingerprint,
                        fetcherState = if (ytState0 == null) state.encode()
                        else YouTubeSupplementFetcher.encodeState(state, ytState0),
                    ),
                    historical = historical,
                )
                page.episodes.forEach { known += it.guid }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (yt == null) throw e
            walkError = e
            null
        }
        if (yt != null) {
            mergeYouTubeLive(
                src = src,
                supplement = yt,
                backlog = backlog,
                // No archive read yet = this is effectively the feed's first
                // fetch: like any first fetch, nothing is badged "new".
                historical = !hasArchive,
            )
        }
        // The archive's failure is still the refresh's failure (status chip,
        // diagnostics); the backlog and live items are already published.
        walkError?.let { throw it }
        if (outcome == SquarespaceBlogFetcher.WalkOutcome.UNCHANGED && start != null) {
            return publishOverrides(src, _podcasts.value[url] ?: start)
        }
        return _podcasts.value[url] ?: error("No playable posts at $url")
    }

    /**
     * The live step of a YouTube supplement: conditional GETs of the
     * channel's Atom feeds ([YouTubeSupplementFetcher.fetchLive]; own short
     * timeout inside the source's budget), then one commit that adds new
     * live sermons and prunes live ones the archive now carries, or whose
     * long-form upload is listed ([YouTubeSupplementFetcher.planLive]). A
     * feed failure is logged and skipped — pruning still runs against the
     * fresh archive. A primary playlist that answers missing or empty (the
     * channel feed stands in) is logged once per lapse
     * ([YouTubeSupplementFetcher.PrimaryLapses]). Only the outer
     * cancellation (the source's timeout) propagates.
     *
     * Disk writes follow [YouTubeSupplementFetcher.nextState]: a refresh
     * whose listings hash the same as last time keeps any new validators
     * in memory only (the same-hash path of [fetchRss]), so the steady
     * state never rewrites the cache file, whatever YouTube does with its
     * ETags.
     */
    private suspend fun mergeYouTubeLive(
        src: SourceEntry,
        supplement: YouTubeSupplement,
        backlog: List<Episode>,
        historical: Boolean,
    ) {
        val url = src.feedUrl
        val current = _podcasts.value[url]
        // Validators only mean something alongside the content they validate.
        val v = if (current != null) validators[url] else null
        val ytState = YouTubeSupplementFetcher.decodeState(v?.fetcherState)
        val candidates = YouTubeSupplementFetcher.feedUrls(supplement)
        val live: YouTubeSupplementFetcher.LiveResult? = try {
            withTimeoutOrNull(YOUTUBE_FEED_TIMEOUT_MS) {
                YouTubeSupplementFetcher.fetchLive(http, supplement, ytState, conditional = current != null)
            } ?: run {
                AppDiagnostics.recordFeedFailure(
                    candidates.first(),
                    "YouTube feed timed out after ${YOUTUBE_FEED_TIMEOUT_MS / 1000}s",
                )
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            System.err.println("YouTube feed failed for $url -> ${e.message}")
            AppDiagnostics.recordFeedFailure(
                candidates.first(),
                "YouTube feed: ${e.message ?: e.javaClass.simpleName}",
            )
            null
        }
        // One playlist failing while another answered: noted, not fatal.
        live?.failures?.forEach { r ->
            val e = (r.answer as YouTubeSupplementFetcher.Answer.Failed).error
            val msg = e.message ?: e.javaClass.simpleName
            System.err.println("YouTube feed failed: ${r.url} -> $msg")
            AppDiagnostics.recordFeedFailure(r.url, "YouTube feed: $msg")
        }
        // The configured playlist missing or empty, the channel feed standing
        // in: silent otherwise (nextState just forgets the URL), so a lasting
        // loss gets one entry per lapse, not one per refresh.
        live?.let { YouTubeSupplementFetcher.primaryCheck(supplement, it) }?.let { check ->
            if (youTubePrimaryLapses.opens(check)) {
                System.err.println("YouTube playlist answered ${check.gap}: ${check.url}")
                AppDiagnostics.recordFeedFailure(
                    check.url,
                    "YouTube playlist answered ${check.gap}; the channel feed stands in " +
                        "(noted once until the playlist lists again)",
                )
            }
        }
        val nowMs = System.currentTimeMillis()
        val mapped = live?.entries?.map { YouTubeSermonMapper.fromFeedEntry(url, it) }.orEmpty()
        val plan = YouTubeSupplementFetcher.planLive(
            current = current?.episodes.orEmpty(),
            live = mapped,
            backlogIds = backlog.mapNotNullTo(HashSet()) { YtUri.videoIdOf(it.audioUrl) },
            nowMs = nowMs,
            curatedUntilMs = backlog.mapNotNull { it.pubDateMillis }.maxOrNull(),
            longFormIds = live?.let { YouTubeSupplementFetcher.longFormIds(supplement, it) }.orEmpty(),
        )
        val update = live?.let { YouTubeSupplementFetcher.nextState(ytState, it, candidates, nowMs) }
        val base = validators[url] ?: FeedDiskCache.Validators()
        val memV = base.copy(
            fetcherState = YouTubeSupplementFetcher.encodeState(
                SquarespaceBlogFetcher.WalkState.decode(base.fetcherState),
                update?.state ?: ytState,
            ),
        )
        // Same listings, new validators: memory only, unless the commit
        // below rewrites the file anyway for a prune.
        val diskV = if (update?.persist == false && plan.drop.isEmpty()) base else memV
        if (plan.add.isEmpty() && plan.drop.isEmpty()) {
            if (current == null) return
            if (diskV == validators[url]) {
                if (memV != diskV) validators[url] = memV
                return
            }
        }
        commit(
            fresh = youTubeFresh(src, current, plan.add),
            previous = current,
            newV = diskV,
            historical = historical,
            dropGuids = plan.drop,
        )
        if (memV != diskV) validators[url] = memV
    }

    /** Once-per-lapse gate for [mergeYouTubeLive]'s "primary playlist gave
     *  nothing" diagnostics entry (in memory: one entry per process). */
    private val youTubePrimaryLapses = YouTubeSupplementFetcher.PrimaryLapses()

    /**
     * A fresh [Podcast] carrying [episodes] for a YouTube commit. Channel
     * fields come from the published copy: the history merge returns
     * `fresh.copy(episodes = …)`, so a bare Podcast here would replace the
     * site's title and artwork.
     */
    private fun youTubeFresh(src: SourceEntry, current: Podcast?, episodes: List<Episode>): Podcast =
        applySourceOverrides(
            src,
            Podcast(
                feedUrl = src.feedUrl,
                title = current?.title ?: src.displayName ?: src.feedUrl,
                author = current?.author,
                description = current?.description,
                artworkUrl = current?.artworkUrl,
                episodes = episodes,
            ),
        )

    /** Parsed backlog assets, keyed by "feedUrl|asset" — read once per process. */
    private val youTubeBacklogs = ConcurrentHashMap<String, List<Episode>>()

    /**
     * The bundled YouTube backlog [asset] as episodes of [feedUrl]. A
     * missing or broken asset is logged and yields nothing (not cached, so
     * it's retried next refresh) — it must never fail the archive refresh.
     */
    private fun youTubeBacklog(feedUrl: String, asset: String): List<Episode> {
        val key = "$feedUrl|$asset"
        youTubeBacklogs[key]?.let { return it }
        return try {
            val json = context.assets.open(asset).use { it.readBytes().toString(Charsets.UTF_8) }
            YouTubeSermonMapper.parseBacklog(json)
                .map { YouTubeSermonMapper.fromBacklog(feedUrl, it) }
                .also { youTubeBacklogs[key] = it }
        } catch (e: Exception) {
            System.err.println("YouTube backlog $asset unreadable: ${e.message}")
            AppDiagnostics.recordOther("youtube_backlog", "$asset: ${e.message ?: e.javaClass.simpleName}")
            emptyList()
        }
    }

    /**
     * Merge [fresh] into the feed's history, then publish + persist + queue
     * tagging only as far as something actually changed. Deliberately not
     * suspending: once a merge is computed, publish and disk write happen
     * together, never torn apart by a cancellation in between.
     *
     * [dropGuids] are removed from the history before the merge — the one
     * way an episode ever leaves a feed's history (a live YouTube copy of a
     * sermon the archive, or the long-form playlist, now has). The result is
     * still compared against the untouched [previous], so a removal alone
     * counts as a change.
     */
    private fun commit(
        fresh: Podcast,
        previous: Podcast?,
        newV: FeedDiskCache.Validators,
        historical: Boolean,
        dropGuids: Set<String> = emptySet(),
    ): Podcast {
        val url = fresh.feedUrl
        val history = if (dropGuids.isEmpty() || previous == null) previous
        else previous.copy(episodes = previous.episodes.filter { it.guid !in dropGuids })
        val merge = mergeWithCachedHistory(fresh, history, historical, System.currentTimeMillis())
        val merged = merge.podcast
        val contentChanged = merged != previous
        val oldV = validators[url]
        if (contentChanged) publish(merged)
        validators[url] = newV
        // Tagging is queued BEFORE the disk write: enqueueTagging makes the
        // feed's "tag pending" flag durable (a synchronous prefs commit),
        // and that flag must reach disk before the episodes do. The other
        // way round, a death between the cache file's rename and the flag
        // landing left episodes the next fetch sees as known (304, same
        // hash, empty diff) and the startup sweep doesn't know to tag — a
        // permanent hole in the Bible index. The job tags the in-memory
        // subset, so it can run alongside the write; if the write then
        // fails or dies, the next fetch sees the episodes as new and tags
        // them again (idempotent).
        if (merge.changed.isNotEmpty()) enqueueTagging(url, merged.copy(episodes = merge.changed))
        // Rewrite only for new content or new validators — the latter so
        // the next process start can revalidate instead of re-downloading.
        if (contentChanged || newV != oldV) {
            diskCache?.let { dc ->
                try {
                    dc.write(merged, newV)
                } catch (e: Exception) {
                    System.err.println("Feed disk-cache write failed for $url: ${e.message}")
                }
            }
        }
        // Unchanged: hand back the already-published instance, so callers
        // and collectors keep identity (no spurious recomposition).
        return if (contentChanged) merged else previous ?: merged
    }

    /** [publish] [pod] with the source's display overrides applied (they can
     *  change between app versions while the cached content doesn't). */
    private fun publishOverrides(src: SourceEntry, pod: Podcast): Podcast {
        val out = applySourceOverrides(src, pod)
        if (out != pod) publish(out)
        return out
    }

    private fun publish(pod: Podcast) {
        _podcasts.update { it + (pod.feedUrl to pod) }
    }

    /**
     * Apply [SourceEntry.displayName] (title) and [SourceEntry.channel]
     * (author/description/artwork) over a fetched podcast, and drop the
     * episodes the app hides ([HiddenEpisodes]). Returns the same instance
     * when nothing differs.
     *
     * Runs on every fetch, on the 304/same-hash paths and at disk hydrate,
     * so a cached copy loses newly hidden episodes without a re-parse, and
     * a merge never brings them back: its "previous" side is this output.
     */
    private fun applySourceOverrides(src: SourceEntry, pod0: Podcast): Podcast {
        val pod = HiddenEpisodes.filter(pod0)
        val ch = src.channel
        val title = src.displayName ?: pod.title
        val author = ch?.author ?: pod.author
        val description = ch?.description ?: pod.description
        val art = ch?.artworkUrl ?: pod.artworkUrl
        if (title == pod.title && author == pod.author &&
            description == pod.description && art == pod.artworkUrl
        ) return pod
        return pod.copy(title = title, author = author, description = description, artworkUrl = art)
    }

    /**
     * Callers that only know a feed URL (shared-note deep links pass a
     * bare `SourceEntry(url, null)`) get the canon's own entry for it — its
     * fetcher kind, display name and channel metadata — so e.g. a link
     * into the Agape archive isn't fetched as a 20-item RSS page.
     */
    private fun canonical(src: SourceEntry): SourceEntry {
        if (src != SourceEntry(src.feedUrl, null)) return src
        return Sources.ALL.firstOrNull { it.feedUrl == src.feedUrl } ?: src
    }

    private fun isLocal(src: SourceEntry): Boolean = kabodLoader?.isKabodFeed(src.feedUrl) == true

    /** Result of [mergeWithCachedHistory]: the merged feed plus the episodes
     *  that are new or whose taggable text changed. */
    internal class MergeResult(val podcast: Podcast, val changed: List<Episode>)

    /**
     * Merge a freshly-fetched Podcast with the feed's previous copy
     * (memory, which hydration fills from disk). Fresh episodes win on guid
     * collision (so titles, durations, audio URLs update); older episodes
     * not in the fresh fetch are preserved.
     *
     * Why: some feeds (e.g. CCM Sunday Morning / Sunday Evening services)
     * cap their RSS output at the most-recent N items. A naive cache that
     * overwrites on each fetch loses anything older than the current
     * window. Merge-and-keep means once an episode has been seen, it
     * stays in the user's local catalog forever even if the upstream
     * drops it.
     *
     * First-seen stamping (the "N new" badge): a guid [previous] didn't
     * have gets `firstSeenMillis = now` — unless [historical] (archive
     * backfill) or this is the feed's first-ever fetch, where everything
     * is history and stays on pubDate semantics, so a fresh install or a
     * newly added source isn't flooded with "new". Known guids carry their
     * stamp forward; the feed never sets it.
     */
    internal fun mergeWithCachedHistory(
        fresh: Podcast,
        previous: Podcast?,
        historical: Boolean,
        now: Long,
    ): MergeResult {
        if (previous == null || previous.episodes.isEmpty()) {
            return MergeResult(fresh, fresh.episodes)
        }
        val prevByGuid = HashMap<String, Episode>(previous.episodes.size * 2)
        for (ep in previous.episodes) prevByGuid[ep.guid] = ep
        val byGuid = LinkedHashMap<String, Episode>(
            previous.episodes.size + fresh.episodes.size
        )
        // Seed with previous so older episodes survive…
        for (ep in previous.episodes) byGuid[ep.guid] = ep
        // …then layer fresh on top so any updated metadata replaces.
        val changed = ArrayList<Episode>()
        for (ep in fresh.episodes) {
            val old = prevByGuid[ep.guid]
            byGuid[ep.guid] = if (old == null) {
                changed += ep
                if (historical) ep else ep.copy(firstSeenMillis = now)
            } else {
                if (old.title != ep.title || old.description != ep.description) changed += ep
                if (ep.firstSeenMillis == old.firstSeenMillis) ep
                else ep.copy(firstSeenMillis = old.firstSeenMillis)
            }
        }
        // Sort newest-first by pubDate, falling back to insertion order
        // for episodes without a date (rare).
        val sorted = byGuid.values.sortedByDescending { it.pubDateMillis ?: 0L }
        return MergeResult(fresh.copy(episodes = sorted), changed)
    }

    // ---- Scripture tagging queue ------------------------------------------

    /** Serializes tagging jobs: they all funnel into Room's one write thread
     *  anyway, and serial jobs keep the regex CPU to one core. */
    private val tagMutex = Mutex()
    /** Queued-or-running tagging jobs per feed (guarded by itself). */
    private val tagInFlight = HashMap<String, Int>()
    private val tagFailedFeeds = HashSet<String>()

    /**
     * Run [afterFetchHook] for [subset] on the repository scope. The feed
     * is recorded as "tag pending" in prefs until every job for it
     * succeeds, so a process death between the commit (disk already has
     * the new episodes, so the next fetch won't see them as new) and the
     * tagging is repaired by [runStartupTagSweep] on the next launch.
     * That only holds if the flag is on disk first: [commit] calls this
     * before its cache write, and [tagBegin] persists synchronously.
     */
    private fun enqueueTagging(feedUrl: String, subset: Podcast) {
        val hook = afterFetchHook ?: return
        tagBegin(feedUrl)
        scope.launch(Dispatchers.Default) {
            var ok = false
            try {
                tagMutex.withLock { hook(subset) }
                ok = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                System.err.println("afterFetchHook failed for $feedUrl: ${e.message}")
            } finally {
                tagEnd(feedUrl, ok)
            }
        }
    }

    private fun tagBegin(feedUrl: String) = synchronized(tagInFlight) {
        val n = tagInFlight[feedUrl] ?: 0
        tagInFlight[feedUrl] = n + 1
        // Durable: the caller writes the episodes to disk right after this.
        if (n == 0) editPending(durable = true) { it += feedUrl }
    }

    private fun tagEnd(feedUrl: String, ok: Boolean) = synchronized(tagInFlight) {
        if (!ok) tagFailedFeeds += feedUrl
        val n = (tagInFlight[feedUrl] ?: 1) - 1
        if (n > 0) {
            tagInFlight[feedUrl] = n
        } else {
            tagInFlight.remove(feedUrl)
            // A failure keeps the feed pending for the next launch's sweep.
            if (feedUrl !in tagFailedFeeds) editPending { it -= feedUrl }
        }
    }

    /**
     * Read-modify-write the pending set (callers hold `tagInFlight`).
     * [durable] = synchronous `commit()`, for ADDITIONS: apply() queues the
     * disk write ~100 ms out, and an addition lost to a death in that
     * window is a feed whose new episodes are never tagged. Removals keep
     * apply() — losing one only costs a redundant sweep next launch.
     * The one durable caller ([tagBegin], from [commit]) is already on IO.
     */
    private fun editPending(durable: Boolean = false, block: (MutableSet<String>) -> Unit) {
        val set = prefs.getStringSet(KEY_TAG_PENDING, emptySet()).orEmpty().toMutableSet()
        block(set)
        val ed = prefs.edit().putStringSet(KEY_TAG_PENDING, set)
        if (durable) ed.commit() else ed.apply()
    }

    /**
     * Launch-time scripture sweep, replacing the old unconditional
     * re-tag of every cached episode on every launch (the same ~8k-item
     * regex pass a refresh used to pay, doubled at cold start).
     *
     *  - [rulesVersion] differs from the last version swept: re-tag every
     *    cached feed (after [onRulesChanged] — e.g. dropping stale
     *    auto-tags — when a previous version existed), then remember it.
     *  - Otherwise: re-tag only feeds whose last tagging didn't complete.
     */
    suspend fun runStartupTagSweep(rulesVersion: Int, onRulesChanged: suspend () -> Unit = {}) {
        hydrateFromDisk()
        val hook = afterFetchHook ?: return
        val stored = prefs.getInt(KEY_TAGGER_VERSION, 0)
        val rulesChanged = stored != rulesVersion
        val pending = prefs.getStringSet(KEY_TAG_PENDING, emptySet()).orEmpty().toSet()
        // Fetched feeds only: kabod packs get authoritative refs from
        // ScriptureIndexer.backfillFromKabod, and whether a pack happens to
        // be loaded yet at this moment mustn't change what gets tagged.
        val all = _podcasts.value.filterKeys { kabodLoader?.isKabodFeed(it) != true }
        val targets = if (rulesChanged) all.values.toList() else pending.mapNotNull { all[it] }
        if (targets.isEmpty() && !rulesChanged) {
            // Pending feeds that are no longer cached can't be tagged; forget them.
            if (pending.isNotEmpty()) clearPendingIfIdle(pending)
            return
        }
        if (rulesChanged && stored != 0) onRulesChanged()
        var allOk = true
        for (pod in targets) {
            try {
                tagMutex.withLock { hook(pod) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                allOk = false
                System.err.println("Startup scripture sweep failed for ${pod.feedUrl}: ${e.message}")
            }
        }
        if (allOk) {
            if (rulesChanged) prefs.edit().putInt(KEY_TAGGER_VERSION, rulesVersion).apply()
            // Every pending feed was either just re-tagged in full or is no
            // longer cached (nothing left to tag).
            clearPendingIfIdle(pending)
        }
    }

    /** Drop [feeds] from the pending set unless a tagging job for them is
     *  queued right now (that job owns their pending flag). */
    private fun clearPendingIfIdle(feeds: Set<String>) = synchronized(tagInFlight) {
        editPending { set -> set.removeAll { it in feeds && it !in tagInFlight && it !in tagFailedFeeds } }
    }

    // ---- Lookups --------------------------------------------------------

    /**
     * Short, per-feed label for timing entries: host plus the last path
     * segment or query, so the three desiringgod feeds (or the four CCM
     * ones) no longer collapse into one indistinguishable `feed_<host>`.
     */
    private fun feedPhaseName(feedUrl: String): String {
        val label = try {
            val u = URI(feedUrl)
            val host = u.host?.removePrefix("www.")?.replace('.', '_') ?: "unknown"
            val tail = (u.rawPath?.trimEnd('/')?.substringAfterLast('/').orEmpty() +
                (u.rawQuery?.let { "?$it" } ?: ""))
                .replace(Regex("[^A-Za-z0-9?=._-]"), "")
                .takeLast(24)
            if (tail.isEmpty()) host else "${host}_$tail"
        } catch (e: Exception) { null } ?: "unknown"
        return "feed_$label"
    }

    fun cached(feedUrl: String): Podcast? = _podcasts.value[feedUrl]

    /** Snapshot of every currently-cached podcast. Used by EpisodeSearchScreen. */
    fun allCached(): List<Podcast> = _podcasts.value.values.toList()

    /**
     * [cached], resolving cold-start gaps first: awaits disk hydration and,
     * for `kabod://` packs (never disk-cached), loads the bundled asset and
     * publishes it so [podcastFlow] collectors see it too. For screens
     * reached before the catalog populated anything (deep links,
     * process-death restore).
     */
    suspend fun ensureLoaded(feedUrl: String): Podcast? {
        cached(feedUrl)?.let { return it }
        hydrateFromDisk()
        cached(feedUrl)?.let { return it }
        val loader = kabodLoader?.takeIf { it.isKabodFeed(feedUrl) } ?: return null
        val pod = loader.loadIntoCache(feedUrl) ?: return null
        val src = Sources.ALL.firstOrNull { it.feedUrl == feedUrl } ?: SourceEntry(feedUrl, null)
        val out = applySourceOverrides(src, pod)
        // Never clobber a copy a concurrent fetch published meanwhile.
        _podcasts.update { if (it.containsKey(feedUrl)) it else it + (feedUrl to out) }
        return cached(feedUrl)
    }

    companion object {
        /**
         * Standard browser-ish UA. Some podcast hosts (mod_security-fronted ones)
         * 406 anything that doesn't look like a browser. Shared with Coil so artwork
         * URLs from the same hosts also load.
         */
        const val BROWSER_UA =
            "Mozilla/5.0 (Linux; Android 14; LofiPod) AppleWebKit/537.36 (KHTML, like Gecko) Mobile"

        /**
         * How old the last successful refresh may be before bringing the
         * app to the foreground triggers another ([refreshIfStale]). Half
         * an hour: conditional GETs make a no-news refresh a few KB per
         * feed, so this is cheap, but every return to the app shouldn't
         * spin the banner.
         */
        const val FOREGROUND_REFRESH_MAX_AGE_MS = 30L * 60L * 1000L

        /**
         * Cap on simultaneous in-flight feed fetches. 8 is a compromise:
         * full parallelism (16+) was causing reproducible slowness on
         * weaker hardware (Pixel 7 reports), serial (1) leaves throughput
         * on the table. 8 keeps connection-pool reuse healthy without
         * saturating the network or CPU.
         */
        private const val MAX_CONCURRENT_FETCHES = 8

        /** Parallel cache-file decodes during [hydrateFromDisk]. */
        private const val HYDRATE_PARALLELISM = 3

        /**
         * Budget for a YouTube supplement's live Atom feed (all candidate
         * URLs together), inside the source's own fetch budget. The feed
         * is ~20 KB; anything slower is a stalled connection, and the
         * archive refresh it rides on must not wait for it.
         */
        private const val YOUTUBE_FEED_TIMEOUT_MS = 15_000L

        private const val PREFS_NAME = "feed_repository"
        private const val KEY_TAG_PENDING = "scripture_tag_pending_feeds"
        private const val KEY_TAGGER_VERSION = "scripture_tagger_rules_version"

        private fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) }
    }
}
