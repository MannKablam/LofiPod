package com.lofipod.app.data

import android.content.Context
import com.lofipod.app.data.db.AutoDownloadDao
import com.lofipod.app.data.db.LofiDownloadDao
import com.lofipod.app.data.db.LofiDownloadEntity
import com.lofipod.app.data.model.Episode
import com.lofipod.app.diagnostics.AppDiagnostics
import com.lofipod.app.util.AppVersion
import com.lofipod.app.youtube.ChunkMath
import com.lofipod.app.youtube.ResolvedAudio
import com.lofipod.app.youtube.YouTubeHealth
import com.lofipod.app.youtube.YtAudioResolver
import com.lofipod.app.youtube.YtError
import com.lofipod.app.youtube.YtUri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
import kotlin.coroutines.coroutineContext
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * App-owned podcast downloader. Replaces the entire Media3 offline stack
 * (`DownloadManager`, `DownloadService`, `SimpleCache`,
 * `StandaloneDatabaseProvider`) with a plain OkHttp + coroutines pipeline
 * writing flat MP3 files into [filesDir]/episode_audio/.
 *
 * **Why the rewrite.** Media3's offline framework gave us four straight
 * versions of bugs (resume-paused-by-default, listener that doesn't fire on
 * progress, cache-coordination races between the streaming path and the
 * downloader, and assorted "downloads silently stuck" reports). The user
 * called it: ditch Media3's downloader and use OkHttp directly. Media3 still
 * powers the player itself (ExoPlayer, MediaSession, AudioProcessor chain) —
 * we just swap out the offline-storage piece for something we fully own.
 *
 * **Architecture.**
 *   - One [LofiDownloadEntity] row per episode-download in Room. Persists
 *     across app restarts; the in-memory [byId] StateFlow rehydrates from it
 *     on first access.
 *   - One file per download at `filesDir/episode_audio/<sha256(guid)>.bin`.
 *     SHA-256-of-guid filename so any GUID (including ones with `/`, `:`,
 *     `?`, etc.) yields a filesystem-safe name. Truncated to 32 hex chars
 *     (128 bits) — collision-free for any realistic library size.
 *   - HTTP via OkHttp with the same client config as the rest of the app.
 *     Range-resume on retry: a partial download writes its byte count to the
 *     row; on resume the request adds `Range: bytes=N-` and seeks the
 *     RandomAccessFile to position N.
 *   - Concurrency cap via [Semaphore] (2 simultaneous downloads). Beyond
 *     that, jobs block on the semaphore in QUEUED state.
 *   - Each download runs as a coroutine on [downloadScope] (Dispatchers.IO).
 *     Cancel = coroutine cancel. Remove = cancel + delete file + delete row.
 *
 * **State flow.** [byId] is a `MutableStateFlow<Map<String, LofiDownload>>`.
 * Updated:
 *   1. On [start]: insert a QUEUED entry, kick the worker.
 *   2. Inside the worker, every [PROGRESS_TICK_MS] of byte progress: emit
 *      DOWNLOADING with new bytesDownloaded/contentLength.
 *   3. On completion: emit COMPLETED.
 *   4. On failure: emit FAILED with the exception's message.
 *   5. On [remove]: drop the key from the map.
 *
 * Every mutation goes through [MutableStateFlow.update] (a CAS retry
 * loop), never `value = value.toMutableMap()...`. The writers run on
 * different threads — up to [MAX_PARALLEL_DOWNLOADS] workers on the IO
 * pool, the cleanup scope, and the main thread in [start] — and a plain
 * read-modify-write lets one writer silently discard another's change.
 * The lost write that mattered was a COMPLETED transition clobbered by
 * the OTHER download's progress tick: the finished episode then sat at
 * DOWNLOADING in memory for the rest of the process, so the player never
 * handed off to it and [completedFile] (which trusts the in-memory state
 * once present) kept answering "no file" — the stream/file confusion the
 * user heard as playback "losing which source it should play from".
 *
 * **A completed file is never re-fetched in place.** [start] is a no-op
 * for a guid whose download is COMPLETED with its file intact (checked in
 * memory and, for a not-yet-hydrated map, against the Room row). Before
 * that guard, a stray start() — a deferred auto-download sweep racing
 * cold-start hydration was the realistic trigger — took [runDownload]'s
 * resume path against the finished file: truncate to a 64 KB boundary,
 * Range-request the tail, or delete and refetch from byte 0 when the host
 * ignores Range. That rewrote the very file ExoPlayer might be reading.
 *
 * **What's gone vs Media3.**
 *   - No `Requirements.NETWORK` indirection — we just check the OkHttp call
 *     fails fast on offline. Reasonable.
 *   - No `DownloadService` / foreground notification for the download
 *     itself. The PlaybackService keeps the process alive while the user is
 *     playing audio (mediaPlayback FGS), which is the high-value time
 *     anyway. Background-while-screen-off downloads aren't a feature we
 *     need.
 *   - No Media3 `SimpleCache` — local files live as plain `.bin` files.
 *     ExoPlayer reads them directly via `FileDataSource` when given a
 *     `file://` URI.
 *
 * **YouTube episodes (v0.11.8).** A `lofipod-yt://video/<id>` row is
 * fetched by [runYouTubeDownload]: resolve to a googlevideo URL through the
 * shared [ytResolver] (memory only — the row keeps the lofipod-yt URL), then
 * pull it in [ChunkMath.DOWNLOAD_CHUNK_BYTES] Range requests into the same
 * `.bin` file. Automatic starts for YouTube episodes consult [ytHealth] —
 * when called and again once their job holds a download slot — and stand
 * down while the circuit breaker is open or the network was just refused;
 * a user tap always tries.
 */
class LofiPodDownloader(
    private val context: Context,
    private val httpClient: OkHttpClient,
    private val downloadDao: LofiDownloadDao,
    private val autoDownloadDao: AutoDownloadDao,
    private val ytResolver: YtAudioResolver,
    private val ytHealth: YouTubeHealth,
) {

    /**
     * itag of each in-progress YouTube partial, this process only. A resume
     * must continue the SAME encoding: the persisted row holds only the byte
     * count and `clen`, and appending another format's bytes to a partial
     * would yield a file that plays as noise. Across a restart the `clen`
     * match is the (practically sufficient) check — no schema change.
     */
    private val ytPartialItag = ConcurrentHashMap<String, Int>()

    private val downloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val parallelism = Semaphore(MAX_PARALLEL_DOWNLOADS)

    /** How far an in-flight job's automatic/manual question is settled.
     *  Read and written under [activeJobsLock] only. */
    private enum class JobMode {
        /** Automatic YouTube start still waiting for its permit: it re-checks
         *  [YouTubeHealth.autoDownloadBlockReason] before resolving. */
        AUTO_YT,
        /** No re-check: a user tap, any http start, or an automatic
         *  YouTube job a tap upgraded while it waited. */
        MANUAL,
        /** Past the re-check: will run. */
        COMMITTED,
    }

    private class ActiveDownload(var mode: JobMode) {
        lateinit var job: Job
        /** The QUEUED row this job persists before its first byte. */
        lateinit var queuedRow: LofiDownloadEntity
        /** Serializes the QUEUED-row write between the job and a tap that
         *  upgrades it while it waits (see [persistQueuedRow]). */
        val rowLock = Mutex()
        var rowWritten = false
        /** The job has read the prior row (completed-file guard); until then
         *  a tap must not write, or the guard would read our QUEUED row in
         *  place of a COMPLETED one. Guarded by [rowLock]. */
        var guardPassed = false
    }

    /** Write [active]'s QUEUED row once: whoever comes first (the job, or a
     *  tap upgrading a waiting automatic job) writes it, the other skips.
     *  The job writes progress only after its own call here returns, so the
     *  QUEUED row can never land on top of a DOWNLOADING one. */
    private suspend fun persistQueuedRow(active: ActiveDownload, fromTap: Boolean = false) {
        active.rowLock.withLock {
            // Too early for a tap: the job writes it itself once past the guard.
            if (fromTap && !active.guardPassed) return
            if (!active.rowWritten) {
                downloadDao.upsert(active.queuedRow)
                active.rowWritten = true
            }
        }
    }

    /** Per-guid in-flight job, so [remove] can cancel the right coroutine
     *  and a tap can upgrade a waiting automatic one. */
    private val activeJobs = mutableMapOf<String, ActiveDownload>()
    private val activeJobsLock = Any()

    private val _byId = MutableStateFlow<Map<String, LofiDownload>>(emptyMap())
    val byId: StateFlow<Map<String, LofiDownload>> = _byId.asStateFlow()

    /**
     * Downloads directory under app-private files dir. Created lazily on
     * first access. Survives uninstalls of itself (gone with app data) but
     * NOT a system-level "Clear app storage" (intentional — that's the user
     * asking for a fresh start).
     */
    private val downloadsDir: File by lazy {
        File(context.filesDir, DOWNLOAD_DIR_NAME).apply { mkdirs() }
    }

    init {
        // Hydrate from Room synchronously enough to seed the StateFlow before
        // the first UI collect lands. runBlocking on IO is acceptable here —
        // construction happens once at app startup, on a warmup coroutine
        // (LofiPodApp), so we're not stalling the main thread.
        cleanupScope.launch {
            hydrate()
            // After hydrate, sweep the downloads directory for any file
            // whose path doesn't appear in the DAO. Belt-and-braces against
            // a remove() whose file-delete failed mid-cleanup, an app
            // crash between row-delete and file-delete, or any other path
            // that could leak an orphan file. The single-file-per-episode
            // invariant is already enforced by the deterministic SHA256-
            // derived filename + delete-on-remove path; this is the
            // safety net for the rare leak.
            cleanupOrphans()
        }
    }

    /**
     * Walk [downloadsDir] and delete any file whose path doesn't appear in
     * [downloadDao]. Called once at startup after [hydrate]. Single-file-per-
     * episode invariant: each guid maps to one canonical
     * `<sha256(guid)[0..16]>.bin` filename, [start] writes there, [remove]
     * deletes there. With this sweep, even rare leaks (delete failure, app
     * crash mid-remove) get cleaned up at the next launch.
     */
    private suspend fun cleanupOrphans() {
        val knownPaths = withContext(Dispatchers.IO) {
            downloadDao.getAll().map { it.filePath }.toSet()
        }
        val files = downloadsDir.listFiles() ?: return
        for (f in files) {
            if (f.absolutePath !in knownPaths) {
                runCatching { f.delete() }
            }
        }
    }

    private suspend fun hydrate() {
        val rows = downloadDao.getAll()
        val map = mutableMapOf<String, LofiDownload>()
        var revivedCount = 0
        for (row in rows) {
            if (row.state == LofiDownload.State.DOWNLOADING.ordinal ||
                row.state == LofiDownload.State.QUEUED.ordinal
            ) {
                revivedCount++
            }
            map[row.guid] = entryFromRow(row)
        }
        // Merge, never replace: [start] can run before hydration finishes
        // (a cold-start play or deferred auto-download), and its live
        // QUEUED/DOWNLOADING/COMPLETED entry is fresher than the row read
        // above. A wholesale `value = map` used to wipe it — a running
        // download vanished from the UI, or a just-completed one reverted
        // to the stale "Interrupted" FAILED shape read from Room.
        _byId.update { current -> map + current }
        if (revivedCount > 0) {
            // One-shot DB update so the next hydrate matches the StateFlow.
            // Skip guids a live start() already took over — rewriting their
            // row to FAILED would clobber the worker's own QUEUED/DOWNLOADING
            // persistence.
            val live = _byId.value
            for ((guid, dl) in map) {
                if (live[guid] !== dl) continue
                if (dl.state == LofiDownload.State.FAILED && dl.errorMessage?.startsWith("Interrupted") == true) {
                    downloadDao.updateProgress(
                        guid = guid,
                        bytes = dl.bytesDownloaded,
                        total = dl.contentLength,
                        state = LofiDownload.State.FAILED.ordinal,
                        error = dl.errorMessage,
                        now = System.currentTimeMillis(),
                    )
                }
            }
        }
    }

    /**
     * Start (or resume) downloading [ep]'s audio. Idempotent against an
     * already-in-flight download for the same GUID. If a previous attempt
     * left a partial file on disk + bytes count in the row, the new attempt
     * resumes from that offset via HTTP Range.
     *
     * Safe to call from any thread. Returns immediately; the actual fetch
     * runs on [downloadScope].
     *
     * [auto] marks a start the app made on its own (PlayerController's
     * inline, delayed and deferred auto-downloads) rather than a user tap.
     * It only matters for YouTube episodes: an automatic start stands down
     * while [YouTubeHealth.autoDownloadBlockReason] says retrying is
     * pointless, so an outage or a refused network doesn't turn every
     * play and every launch sweep into another round of Innertube POSTs.
     * The flag is explicit because "auto" can't be inferred from the
     * auto_download table — manual call sites delete that row right after
     * calling start(), which would race any check here.
     *
     * **An automatic YouTube start is checked twice**: here, and again in
     * its job once that holds a parallelism permit. The launch orphan sweep
     * queues every orphan within milliseconds, long before the first one
     * can fail, so a breaker that opens on the 3rd refused video used to
     * let every job already waiting behind the permit run into the same
     * wall. A job that stands down there leaves no trace: it hasn't written
     * its QUEUED row yet (an automatic YouTube job persists that only once
     * it commits to running), and it puts the in-memory entry back the way
     * start() found it — the prior FAILED entry with its offset, total and
     * message, which the resume rule reads, or no entry at all. A user tap
     * on a guid whose automatic job is still waiting upgrades that job to
     * manual, so the tap is neither swallowed by the in-flight check nor
     * stood down by the health re-check.
     *
     * The in-flight check and the job's registration share one critical
     * section, so two racing calls can't launch two jobs for one guid.
     *
     * @return true when this call launched a download job; false when it
     *   stood down, found one in flight (upgrading it on a tap), or found
     *   nothing to download.
     */
    fun start(ep: Episode, auto: Boolean = false): Boolean {
        // Only http(s) enclosures and YouTube episodes are downloadable.
        // Device files (content:// via SAF) are already local — every
        // auto-download trigger in PlayerController funnels through here,
        // and without this guard OkHttp's Request.Builder.url() throws on
        // the scheme and pollutes the download table with a spurious
        // FAILED row.
        val ytVideoId = YtUri.videoIdOf(ep.audioUrl)
        if (ytVideoId == null && !ep.audioUrl.startsWith("http", ignoreCase = true)) return false
        if (ytVideoId != null && auto) {
            val blocked = ytHealth.autoDownloadBlockReason(ytVideoId)
            if (blocked != null) {
                ytHealth.noteAutoDownloadSkipped(ytVideoId, blocked)
                return false
            }
        }
        synchronized(activeJobsLock) {
            val running = activeJobs[ep.guid]
            if (running != null && running.job.isActive) {
                // The tap wins over a waiting automatic start: the job then
                // skips its after-permit health check. Persist its QUEUED row
                // now, as any manual start does, so the request survives app
                // death before the job gets a slot. Launched as a child of the
                // job, so remove() (cancel + join + delete) can't leave a
                // ghost row behind.
                if (!auto && running.mode == JobMode.AUTO_YT) {
                    running.mode = JobMode.MANUAL
                    downloadScope.launch(running.job) { persistQueuedRow(running, fromTap = true) }
                }
                return false
            }
            val filePath = fileFor(ep.guid).absolutePath
            val now = System.currentTimeMillis()
            val existing = _byId.value[ep.guid]
            // Already downloaded and the file is still there: nothing to do.
            // See the class KDoc — re-entering runDownload here would truncate
            // or refetch a finished file underneath the player. Two cheap
            // stats on the caller's thread; every caller is a user tap or an
            // already-off-main housekeeping path.
            if (existing?.state == LofiDownload.State.COMPLETED && isIntact(existing)) return false
            // Snapshot a QUEUED entry into _byId immediately so the UI flips
            // state on the same tick. The worker will move it to DOWNLOADING
            // once the semaphore permit is acquired.
            val resumedBytes = if (existing?.state == LofiDownload.State.FAILED) existing.bytesDownloaded else 0L
            val resumedTotal = if (existing?.state == LofiDownload.State.FAILED) existing.contentLength else -1L
            val queuedEntry = LofiDownload(
                guid = ep.guid,
                state = LofiDownload.State.QUEUED,
                bytesDownloaded = resumedBytes,
                contentLength = resumedTotal,
                filePath = filePath,
                errorMessage = null,
            )
            _byId.update { current -> current + (ep.guid to queuedEntry) }
            val autoYouTube = ytVideoId != null && auto
            val active = ActiveDownload(if (autoYouTube) JobMode.AUTO_YT else JobMode.MANUAL)
            active.queuedRow = LofiDownloadEntity(
                guid = ep.guid,
                audioUrl = ep.audioUrl,
                mimeType = ep.audioMimeType,
                filePath = filePath,
                state = LofiDownload.State.QUEUED.ordinal,
                contentLength = resumedTotal,
                bytesDownloaded = resumedBytes,
                errorMessage = null,
                createdAt = now,
                updatedAt = now,
            )
            active.job = downloadScope.launch {
                // Second half of the completed-file guard: the in-memory map may
                // not have hydrated yet (cold start), so the authoritative
                // "already done" answer is the Room row plus the file itself.
                // Re-publish COMPLETED over the provisional QUEUED snapshot and
                // leave the file untouched.
                val priorRow = downloadDao.get(ep.guid)
                if (priorRow != null &&
                    priorRow.state == LofiDownload.State.COMPLETED.ordinal &&
                    priorRow.bytesDownloaded > 0L &&
                    File(priorRow.filePath).length() == priorRow.bytesDownloaded
                ) {
                    _byId.update { current ->
                        current + (
                            ep.guid to LofiDownload(
                                guid = ep.guid,
                                state = LofiDownload.State.COMPLETED,
                                bytesDownloaded = priorRow.bytesDownloaded,
                                contentLength = priorRow.contentLength,
                                filePath = priorRow.filePath,
                                errorMessage = null,
                            )
                        )
                    }
                    synchronized(activeJobsLock) {
                        if (activeJobs[ep.guid] === active) activeJobs.remove(ep.guid)
                    }
                    return@launch
                }
                // Persist the QUEUED row before the network attempt — survives
                // app death between start() and the first byte landing. An
                // automatic YouTube job writes it only once it commits (see
                // the KDoc), so standing down leaves the row as it was.
                active.rowLock.withLock { active.guardPassed = true }
                // A tap that upgraded this job before the guard was passed
                // left the write to us.
                val upgraded = autoYouTube && synchronized(activeJobsLock) { active.mode != JobMode.AUTO_YT }
                if (!autoYouTube || upgraded) persistQueuedRow(active)
                // What a stand-down restores: the entry start() replaced, or
                // (map not hydrated yet) what hydrate makes of the row.
                val restoreTo = existing ?: priorRow?.let { entryFromRow(it) }
                try {
                    parallelism.withPermit {
                        if (autoYouTube) {
                            val blocked = commitOrStandDown(ep.guid, ytVideoId!!, active, queuedEntry, restoreTo)
                            if (blocked != null) {
                                ytHealth.noteAutoDownloadSkipped(ytVideoId, blocked)
                                return@withPermit
                            }
                            persistQueuedRow(active)
                        }
                        if (ytVideoId != null) {
                            runYouTubeDownload(ep, ytVideoId, filePath)
                        } else {
                            runDownload(ep, filePath)
                        }
                    }
                } catch (t: Throwable) {
                    // SupervisorJob cancellation cascades as CancellationException —
                    // don't mark the row failed if the user just cancelled.
                    if (t is kotlinx.coroutines.CancellationException) return@launch
                    val message = when {
                        // The human sentence the row UI shows (no URL inside).
                        t is YtError -> t.userMessage
                        // Foreign messages on a YouTube path may name the
                        // googlevideo URL — never persist that.
                        ytVideoId != null -> "${t.javaClass.simpleName}: ${YtError.sanitize(t.message)}"
                        else -> "${t.javaClass.simpleName}: ${t.message ?: "(no message)"}"
                    }
                    // The diagnostics entry also keeps the technical detail
                    // (kind, client, status) behind a YouTube sentence.
                    val detail = (t as? YtError)?.let { "${it.kind} ${YtError.sanitize(it.message)}" }
                    markFailed(ep.guid, message, detail)
                } finally {
                    // Only our own registration: a job that stood down has
                    // already left, and a newer one may hold the slot.
                    synchronized(activeJobsLock) {
                        if (activeJobs[ep.guid] === active) activeJobs.remove(ep.guid)
                    }
                }
            }
            activeJobs[ep.guid] = active
        }
        return true
    }

    /**
     * After an automatic YouTube job got its permit: run, or stand down?
     * Returns the block reason when it stands down, null when it runs.
     *
     * Decided under [activeJobsLock], the lock start() takes to upgrade a
     * waiting job, so a tap either lands before the decision (the job
     * runs as manual) or finds the job gone (and starts a fresh one). A
     * stand-down puts the in-memory entry back to [restoreTo] (null: no
     * entry) — but only while it is still the [queuedEntry] start()
     * published, so it never overwrites anyone else's state — and leaves
     * [activeJobs] in the same critical section.
     */
    private fun commitOrStandDown(
        guid: String,
        videoId: String,
        active: ActiveDownload,
        queuedEntry: LofiDownload,
        restoreTo: LofiDownload?,
    ): String? {
        // Health has its own lock; read it before taking ours.
        val blocked = ytHealth.autoDownloadBlockReason(videoId)
        synchronized(activeJobsLock) {
            if (active.mode != JobMode.AUTO_YT || blocked == null) {
                active.mode = JobMode.COMMITTED
                return null
            }
            _byId.update { current -> afterStandDown(current, guid, queuedEntry, restoreTo) }
            if (activeJobs[guid] === active) activeJobs.remove(guid)
            return blocked
        }
    }

    private suspend fun runDownload(ep: Episode, filePath: String) {
        val target = File(filePath)
        target.parentFile?.mkdirs()

        // Resume if we have prior bytes AND the file exists at that size or
        // greater. If file size doesn't match the row, it's a corrupt
        // partial — wipe and start over.
        //
        // On resume, truncate to a 64 KB boundary (= BUFFER_SIZE). Rationale:
        // a SIGKILL between `source.read()` and `raf.write()` could leave
        // OkHttp-side bytes that never reached the FS, but the row was last
        // updated at the prior progress tick — so `priorRow.bytesDownloaded`
        // can be ahead of the file's actual durable tail. Worse, on some
        // backends `raf.write()` returns before the page cache commits and
        // a process kill can lose the last unsynced page. Aligning the
        // resume offset to the read-buffer boundary is cheap defense-in-
        // depth: we re-fetch at most BUFFER_SIZE bytes and never resume
        // from the middle of a write. See _LOFIPOD_V1_BRIEF.md §E5.
        val priorRow = downloadDao.get(ep.guid)
        val resumeFrom = if (priorRow != null && priorRow.bytesDownloaded > 0L && target.exists() &&
            target.length() == priorRow.bytesDownloaded
        ) {
            val aligned = priorRow.bytesDownloaded - (priorRow.bytesDownloaded % BUFFER_SIZE)
            if (aligned < priorRow.bytesDownloaded) {
                // Trim the file to the aligned offset so subsequent writes
                // start at a clean boundary.
                RandomAccessFile(target, "rw").use { it.setLength(aligned) }
            }
            aligned
        } else {
            if (target.exists()) target.delete()
            0L
        }

        flipToDownloading(ep.guid, resumeFrom, priorRow?.contentLength ?: -1L)

        // Rows and queue snapshots can hold a URL from before a rewrite rule.
        val reqBuilder = Request.Builder().url(AudioUrlFixups.fix(ep.audioUrl))
        if (resumeFrom > 0L) reqBuilder.header("Range", "bytes=$resumeFrom-")
        // Some podcast hosts reject the OkHttp default UA; mirror the player.
        reqBuilder.header("User-Agent", AppVersion.userAgent(context))

        // Hoisted out of the resp.use scope so the post-download Content-
        // Length verification (after the use block closes) can read them.
        var verifyTotalLen = -1L
        var verifyWasPartial = false
        httpClient.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("HTTP ${resp.code} ${resp.message}")
            }
            // 206 means server accepted Range; 200 means it ignored Range
            // and is sending the full file from byte 0 — in that case we
            // restart the file rather than appending bytes from the wrong
            // offset.
            val isPartial = resp.code == 206
            val effectiveStart = if (isPartial) resumeFrom else 0L
            // Compute total content length. For 206, server's Content-Length
            // is the remaining; total = effectiveStart + that. For 200,
            // total = Content-Length directly. -1 if unknown.
            val responseLen = resp.header("Content-Length")?.toLongOrNull() ?: -1L
            val totalLen = when {
                responseLen < 0L -> -1L
                isPartial -> effectiveStart + responseLen
                else -> responseLen
            }
            verifyTotalLen = totalLen
            verifyWasPartial = isPartial

            // Reset the file if server ignored Range or we never had partial
            // bytes to resume from.
            if (effectiveStart == 0L && target.exists()) target.delete()

            val body = resp.body ?: throw IllegalStateException("Empty response body")
            val source = body.byteStream()
            RandomAccessFile(target, "rw").use { raf ->
                raf.seek(effectiveStart)
                val buf = ByteArray(BUFFER_SIZE)
                var totalWritten = effectiveStart
                var lastTickAt = System.currentTimeMillis()
                while (true) {
                    // Throws CancellationException if the user cancelled
                    // (remove() called) — propagates up to the launch's
                    // try/catch which knows to NOT mark completed/failed
                    // on cancellation. Critical: without this we'd silently
                    // exit the loop on cancel and then markCompleted() on
                    // a partial file. ensureActive() is the correct idiom
                    // here vs. an isActive boolean check that we'd then
                    // have to remember to handle separately.
                    coroutineContext.ensureActive()
                    val n = source.read(buf)
                    if (n < 0) break
                    raf.write(buf, 0, n)
                    totalWritten += n
                    val now = System.currentTimeMillis()
                    if (now - lastTickAt >= PROGRESS_TICK_MS) {
                        emitProgress(ep.guid, totalWritten, totalLen)
                        lastTickAt = now
                    }
                }
                // Final position emit so the UI lands exactly on the
                // completion bytes, regardless of tick alignment.
                emitProgress(ep.guid, totalWritten, totalLen)
                // fsync before close — the DB row about to flip to COMPLETED
                // is the visibility barrier for downstream consumers (player
                // handoff, file URI lookup), so the file contents must be
                // durable BEFORE that DB write lands. Without this, an OS
                // crash between fclose() and SQLite commit can leave the
                // user with a COMPLETED row pointing at zero-length or
                // partial bytes. raf.fd.sync() forces dirty pages out and
                // blocks until the FS acknowledges. Tolerated to fail
                // silently on backends that don't support sync (some FUSE
                // passthroughs); the file is still as durable as a normal
                // write+close there. See _LOFIPOD_V1_BRIEF.md §E4.
                runCatching { raf.fd.sync() }
            }
        }

        // If we got here without throwing, the body fully drained AND was
        // fsync'd. Verify file size matches the authoritative Content-Length
        // before flipping to COMPLETED — a short read on a server that
        // doesn't honor Range, a truncated transfer that didn't surface as
        // an IOException (some intermediaries close the stream cleanly), or
        // a malformed Transfer-Encoding can all leave the body looking
        // "drained" while a byte count short of totalLen. If totalLen is
        // -1 (server omitted Content-Length entirely) skip the check —
        // we have nothing to compare against. See _LOFIPOD_V1_BRIEF.md §E5.
        val finalLen = target.length()
        if (verifyTotalLen >= 0L && finalLen != verifyTotalLen) {
            throw IllegalStateException(
                "Size mismatch: got $finalLen bytes, expected $verifyTotalLen " +
                    "(Content-Length from ${if (verifyWasPartial) "206" else "200"} response)"
            )
        }
        markCompleted(ep.guid, finalLen, filePath)
    }

    /**
     * YouTube branch of [runDownload]: same file, same row, same progress
     * and fsync discipline, different transport.
     *
     *   - Resolve [videoId] through the shared [ytResolver] (the player's
     *     cache, so a download started while streaming costs no extra POST).
     *     The googlevideo URL stays in memory; the row keeps
     *     `lofipod-yt://video/<id>`.
     *   - Fetch in [ChunkMath.DOWNLOAD_CHUNK_BYTES] Range requests with the
     *     resolved client User-Agent. One open-ended request would be paced
     *     to ~32 KiB/s past ~11.8 MB — a 2 h sermon would take an hour.
     *   - googlevideo 403/410 (URL expired, IP changed, or enforcement):
     *     invalidate + re-resolve, then continue from the current offset if
     *     the fresh URL is the same encoding (itag) of the same file (clen);
     *     otherwise truncate and restart from 0. A transient failure of that
     *     re-resolve (network, YouTube 5xx) is retried with the same backoff
     *     as a failed chunk; a terminal one fails at once.
     *   - Giving up ([YtChunkFailures]): three consecutive failures without
     *     progress, of any kind, end the attempt. Only a run in which every
     *     one was a 403/410 on a URL resolved after the failure before it is
     *     googlevideo refusing fresh URLs: that alone is recorded as a stream
     *     refusal and fails as ExtractionBroken. Any other mix (a network
     *     handover: I/O errors, then a 403 on the URL signed for the old IP)
     *     fails with its last transient error, Network or ServerError, and
     *     leaves no stream evidence. A 403 is never the end of an attempt
     *     before one invalidate + re-resolve and one more GET, so the third
     *     failure being such a 403 earns one extra try.
     *   - googlevideo 429: this IP is rate-limited on the media host — fail
     *     at once as Refused and record it in [ytHealth], which holds
     *     automatic starts off.
     *   - googlevideo disagreeing with what we know (a 416 inside a known
     *     size, an answer for another offset, a different total): one
     *     invalidate + re-resolve, then fail as ExtractionBroken — retrying
     *     the same URL would only repeat it, and it isn't the connection.
     *   - Every chunk that makes progress tells [ytHealth] googlevideo
     *     delivered bytes (the only signal that clears stream refusals).
     *   - Resume across attempts from the partial file's own length when
     *     the row's total equals the fresh `clen` (and, this process, the
     *     itag matches) — see [ChunkMath.resumeOffset]. A failure leaves the
     *     real offset in both the row and the in-memory entry.
     *   - Complete only when the file length equals `clen` exactly.
     */
    private suspend fun runYouTubeDownload(ep: Episode, videoId: String, filePath: String) {
        val target = File(filePath)
        target.parentFile?.mkdirs()

        var audio = resolveYouTube(videoId)
        var total = audio.contentLength

        val priorRow = downloadDao.get(ep.guid)
        val priorItag = ytPartialItag[ep.guid]
        val fileLength = target.length() // 0 when missing
        val resumeFrom = if (priorItag != null && priorItag != audio.itag) {
            0L
        } else {
            ChunkMath.resumeOffset(
                rowBytes = priorRow?.bytesDownloaded ?: -1L,
                rowTotal = priorRow?.contentLength ?: -1L,
                fileLength = fileLength,
                freshTotal = total,
                alignment = BUFFER_SIZE.toLong(),
            )
        }
        var position = if (resumeFrom > 0L) {
            // Same 64 KB alignment rule as the http path (see runDownload).
            if (resumeFrom < fileLength) RandomAccessFile(target, "rw").use { it.setLength(resumeFrom) }
            resumeFrom
        } else {
            if (target.exists()) target.delete()
            0L
        }
        ytPartialItag[ep.guid] = audio.itag
        // Row and in-memory entry both start from the real offset.
        flipToDownloading(ep.guid, position, total)

        // Consecutive no-progress failures, and how a give-up is classified.
        val failures = YtChunkFailures(MAX_YT_CHUNK_FAILURES)
        // Set after a 403/410 or a mismatch: the next pass resolves first,
        // retrying the resolve itself (not a GET on the dead URL) when it
        // fails transiently.
        var needsResolve = false
        // A size/offset disagreement gets one fresh resolve, then fails.
        var mismatchReresolved = false
        try {
            RandomAccessFile(target, "rw").use { raf ->
                val buf = ByteArray(BUFFER_SIZE)
                var lastTickAt = System.currentTimeMillis()
                while (total < 0L || position < total) {
                    coroutineContext.ensureActive()
                    if (needsResolve) {
                        val fresh = try {
                            resolveYouTube(videoId)
                        } catch (e: YtError) {
                            // Refused, removed, broken contract: retrying won't change it.
                            if (e.isTerminal) throw e
                            if (failures.onResolveFailed(e) != YtChunkFailures.Verdict.RETRY) {
                                throw failures.giveUpError(audio.client)
                            }
                            delay(YT_CHUNK_RETRY_BACKOFF_MS * failures.count)
                            continue
                        }
                        needsResolve = false
                        // Compared, never logged: the URL embeds the device IP.
                        failures.onResolved(newUrl = fresh.url != audio.url)
                        val sameFile = fresh.itag == audio.itag &&
                            (total < 0L || fresh.contentLength < 0L || fresh.contentLength == total)
                        if (!sameFile) {
                            raf.setLength(0L)
                            position = 0L
                            total = fresh.contentLength
                            ytPartialItag[ep.guid] = fresh.itag
                            flipToDownloading(ep.guid, 0L, total)
                        }
                        audio = fresh
                    }
                    val len = ChunkMath.chunkLength(
                        position,
                        if (total > 0L) total else ChunkMath.UNKNOWN,
                        ChunkMath.DOWNLOAD_CHUNK_BYTES,
                    )
                    val request = Request.Builder()
                        .url(audio.url)
                        .header("User-Agent", audio.userAgent)
                        .header("Range", ChunkMath.rangeHeader(position, len))
                        .build()
                    val chunkStart = position
                    var forbiddenCode = 0
                    var rateLimited = false
                    var endOfFile = false
                    var mismatch: String? = null
                    var badStatus = 0
                    var failure: IOException? = null
                    try {
                        httpClient.newCall(request).execute().use { resp ->
                            val code = resp.code
                            val range = if (code == 206) ChunkMath.parseContentRange(resp.header("Content-Range")) else null
                            val reported = when (code) {
                                206 -> range?.total?.takeIf { it > 0L }
                                200 -> resp.header("Content-Length")?.toLongOrNull()?.takeIf { it > 0L }
                                else -> null
                            }
                            when {
                                code == 403 || code == 410 -> forbiddenCode = code
                                code == 429 -> rateLimited = true
                                // Past the end of a file whose size we never learned.
                                code == 416 && total < 0L -> endOfFile = true
                                // Inside a size we were told: clen and the file disagree.
                                code == 416 -> mismatch = "googlevideo HTTP 416 at $position of $total"
                                code != 206 && !(code == 200 && position == 0L) -> {
                                    badStatus = code
                                    throw IOException("googlevideo HTTP $code")
                                }
                                range != null && range.start != position ->
                                    mismatch = "googlevideo answered offset ${range.start} for $position"
                                reported != null && total >= 0L && reported != total ->
                                    mismatch = "googlevideo size changed ($reported != $total)"
                                else -> {
                                    if (reported != null && total < 0L) total = reported
                                    val body = resp.body ?: throw IOException("googlevideo sent no body")
                                    val source = body.byteStream()
                                    raf.seek(position)
                                    while (true) {
                                        // Cancellation (remove()) propagates as
                                        // CancellationException, not a failure.
                                        coroutineContext.ensureActive()
                                        val n = source.read(buf)
                                        if (n < 0) break
                                        raf.write(buf, 0, n)
                                        position += n
                                        val now = System.currentTimeMillis()
                                        if (now - lastTickAt >= PROGRESS_TICK_MS) {
                                            emitProgress(ep.guid, position, total)
                                            lastTickAt = now
                                        }
                                    }
                                }
                            }
                            Unit
                        }
                    } catch (e: IOException) {
                        coroutineContext.ensureActive()
                        failure = e
                    }

                    val progressed = position > chunkStart
                    if (progressed) {
                        failures.onProgress()
                        // googlevideo served this client's URL: the signal
                        // that clears stream-level refusal evidence.
                        ytHealth.recordBytesDelivered(videoId)
                    }
                    when {
                        endOfFile -> break
                        rateLimited -> {
                            // Retrying into a rate limit only extends it.
                            ytHealth.recordStreamRateLimited(videoId, "download")
                            throw YtError.Refused("googlevideo HTTP 429", audio.client, 429)
                        }
                        forbiddenCode != 0 -> when (failures.onRefused()) {
                            YtChunkFailures.Verdict.GIVE_UP_REFUSED -> {
                                // Every try was a fresh URL, and googlevideo
                                // refused each one: stream-level evidence.
                                ytHealth.recordStreamRefused(videoId, "download", forbiddenCode)
                                throw YtError.ExtractionBroken(
                                    "googlevideo HTTP $forbiddenCode on ${failures.count} consecutive " +
                                        "freshly resolved URLs",
                                    audio.client,
                                    forbiddenCode,
                                )
                            }
                            YtChunkFailures.Verdict.GIVE_UP ->
                                throw failures.giveUpError(audio.client, refusedCode = forbiddenCode)
                            YtChunkFailures.Verdict.RETRY -> {
                                ytHealth.recordReresolve(videoId, "download", forbiddenCode, failures.count)
                                ytResolver.invalidate(videoId, failedUrl = audio.url)
                                needsResolve = true
                            }
                        }
                        mismatch != null -> {
                            if (mismatchReresolved) {
                                throw YtError.ExtractionBroken("$mismatch, again after a fresh resolve", audio.client)
                            }
                            mismatchReresolved = true
                            ytResolver.invalidate(videoId, failedUrl = audio.url)
                            needsResolve = true
                        }
                        failure != null -> {
                            val detail = "googlevideo GET failed: ${failure.javaClass.simpleName}: " +
                                YtError.sanitize(failure.message)
                            // Still 5xx: YouTube's trouble, not the connection's.
                            val error = if (badStatus in 500..599) {
                                YtError.ServerError(detail, audio.client, badStatus)
                            } else {
                                YtError.Network(detail, audio.client, failure)
                            }
                            if (failures.onFailed(error) != YtChunkFailures.Verdict.RETRY) {
                                throw failures.giveUpError(audio.client)
                            }
                            delay(YT_CHUNK_RETRY_BACKOFF_MS * failures.count)
                        }
                        !progressed -> {
                            // A 206 with an empty body: no progress, no error.
                            val error = YtError.ExtractionBroken("googlevideo returned empty ranges", audio.client)
                            if (failures.onFailed(error) != YtChunkFailures.Verdict.RETRY) {
                                throw failures.giveUpError(audio.client)
                            }
                        }
                        else -> Unit
                    }
                }
                emitProgress(ep.guid, position, total)
                // Durable before COMPLETED, as in runDownload.
                runCatching { raf.fd.sync() }
            }
        } catch (t: Throwable) {
            // Leave the real offset in the row AND the in-memory entry
            // (markFailed copies both) so the UI shows what is on disk.
            // Not on cancellation: remove() is about to drop the row.
            if (t !is kotlinx.coroutines.CancellationException) {
                runCatching { emitProgress(ep.guid, position, total) }
            }
            throw t
        }

        val finalLen = target.length()
        if (total <= 0L || finalLen != total) {
            throw IllegalStateException("Size mismatch: got $finalLen bytes, expected $total (clen)")
        }
        ytPartialItag.remove(ep.guid)
        markCompleted(ep.guid, finalLen, filePath)
    }

    /**
     * Resolve through the shared cache without blocking cancellation:
     * runInterruptible interrupts the IO thread when the job is cancelled,
     * and the resolver answers that waiter with an InterruptedIOException
     * (the shared fetch carries on for the player). Report it as the
     * cancellation it is, not as a download failure.
     */
    private suspend fun resolveYouTube(videoId: String): ResolvedAudio = try {
        runInterruptible(Dispatchers.IO) { ytResolver.resolveBlocking(videoId) }
    } catch (e: InterruptedIOException) {
        coroutineContext.ensureActive()
        throw e
    }

    private suspend fun flipToDownloading(guid: String, bytes: Long, total: Long) {
        val now = System.currentTimeMillis()
        downloadDao.updateProgress(
            guid = guid,
            bytes = bytes,
            total = total,
            state = LofiDownload.State.DOWNLOADING.ordinal,
            error = null,
            now = now,
        )
        // A cancelled worker (remove() mid-download) must not resurrect
        // the entry remove() is about to drop.
        coroutineContext.ensureActive()
        _byId.update { current ->
            current + (
                guid to LofiDownload(
                    guid = guid,
                    state = LofiDownload.State.DOWNLOADING,
                    bytesDownloaded = bytes,
                    contentLength = total,
                    filePath = current[guid]?.filePath,
                    errorMessage = null,
                )
            )
        }
    }

    private suspend fun emitProgress(guid: String, bytes: Long, total: Long) {
        val now = System.currentTimeMillis()
        // Only every Nth tick hits the DB to avoid SQLite churn for fast
        // downloads on fast networks. The in-memory StateFlow always emits.
        downloadDao.updateProgress(
            guid = guid,
            bytes = bytes,
            total = total,
            state = LofiDownload.State.DOWNLOADING.ordinal,
            error = null,
            now = now,
        )
        // A cancelled worker (remove() mid-download) must not resurrect
        // the entry remove() is about to drop.
        coroutineContext.ensureActive()
        _byId.update { current ->
            current + (
                guid to LofiDownload(
                    guid = guid,
                    state = LofiDownload.State.DOWNLOADING,
                    bytesDownloaded = bytes,
                    contentLength = total,
                    filePath = current[guid]?.filePath,
                    errorMessage = null,
                )
            )
        }
    }

    private suspend fun markCompleted(guid: String, finalBytes: Long, filePath: String) {
        downloadDao.updateProgress(
            guid = guid,
            bytes = finalBytes,
            total = finalBytes,
            state = LofiDownload.State.COMPLETED.ordinal,
            error = null,
            now = System.currentTimeMillis(),
        )
        _byId.update { current ->
            current + (
                guid to LofiDownload(
                    guid = guid,
                    state = LofiDownload.State.COMPLETED,
                    bytesDownloaded = finalBytes,
                    contentLength = finalBytes,
                    filePath = filePath,
                    errorMessage = null,
                )
            )
        }
    }

    private suspend fun markFailed(guid: String, message: String, diagnosticDetail: String? = null) {
        val priorRow = downloadDao.get(guid)
        downloadDao.updateProgress(
            guid = guid,
            bytes = priorRow?.bytesDownloaded ?: 0L,
            total = priorRow?.contentLength ?: -1L,
            state = LofiDownload.State.FAILED.ordinal,
            error = message,
            now = System.currentTimeMillis(),
        )
        _byId.update { current ->
            val ex = current[guid]
            current + (
                guid to LofiDownload(
                    guid = guid,
                    state = LofiDownload.State.FAILED,
                    bytesDownloaded = ex?.bytesDownloaded ?: 0L,
                    contentLength = ex?.contentLength ?: -1L,
                    filePath = ex?.filePath,
                    errorMessage = message,
                )
            )
        }
        AppDiagnostics.recordDownloadFailure(
            guid,
            if (diagnosticDetail != null) "$message [$diagnosticDetail]" else message,
        )
    }

    /**
     * Cancel any in-flight download for [guid] and delete the file + row.
     * Used by both the manual "delete" button and the auto-archive sweep.
     */
    fun remove(guid: String) {
        val toCancel = synchronized(activeJobsLock) {
            activeJobs.remove(guid)?.job
        }
        toCancel?.cancel()
        cleanupScope.launch {
            // Let the cancelled worker actually stop before deleting: it
            // may be mid-write (or mid progress-publish), and finishing
            // either after the delete would leave a ghost DOWNLOADING
            // entry for a download the user just removed. Bounded, because
            // a worker parked inside a blocking socket read only notices
            // cancellation when the read returns; past the bound we delete
            // anyway and its progress publish is fenced by ensureActive.
            if (toCancel != null) withTimeoutOrNull(REMOVE_JOIN_TIMEOUT_MS) { toCancel.join() }
            val row = downloadDao.get(guid)
            if (row != null) {
                runCatching { File(row.filePath).delete() }
            }
            downloadDao.delete(guid)
            autoDownloadDao.delete(guid)
            _byId.update { current -> current - guid }
        }
    }

    /**
     * Resolve the on-disk file for [guid], or null if no completed download
     * exists. Used by [com.lofipod.app.player.PlayerController] to prefer
     * the local file when constructing a [androidx.media3.common.MediaItem].
     *
     * **Two-tier lookup.** Fast path is the in-memory [byId] StateFlow, but
     * that map is hydrated from Room asynchronously via
     * `init { cleanupScope.launch { hydrate() } }`. If the user taps an
     * episode early in the app lifecycle (before hydrate completes), the
     * fast path returns null even when the file is fully downloaded on
     * disk — ExoPlayer would then lock onto the HTTP URL for the lifetime
     * of the MediaItem and stream the remote source instead of reading
     * the local file. At 2x speed that races the buffer empty within
     * a minute and surfaces the misleading "waiting on network" snackbar.
     *
     * Cold-start fallback: if the in-memory map doesn't know about [guid]
     * yet, query [downloadDao] directly. Single SQLite read, low ms,
     * runs inside the caller's existing IO scope.
     */
    suspend fun completedFile(guid: String): File? {
        val cached = _byId.value[guid]
        if (cached != null) {
            if (cached.state != LofiDownload.State.COMPLETED) return null
            val path = cached.filePath ?: return null
            val f = File(path)
            return if (f.exists() && f.length() > 0L) f else null
        }
        // In-memory state hasn't hydrated yet (cleanupScope.launch is still
        // running). Read the DAO directly so we don't miss a previously-
        // completed download just because the StateFlow is racing us.
        val row = withContext(Dispatchers.IO) { downloadDao.get(guid) }
        if (row != null && row.state == LofiDownload.State.COMPLETED.ordinal) {
            val f = File(row.filePath)
            if (f.exists() && f.length() > 0L) return f
        }
        return null
    }

    /** True when [dl]'s file exists, is non-empty, and (when the entry
     *  knows its size) matches it byte-for-byte. Cheap: two stats. */
    private fun isIntact(dl: LofiDownload): Boolean {
        val path = dl.filePath ?: return false
        val len = File(path).length()  // 0 when missing
        if (len <= 0L) return false
        return dl.bytesDownloaded <= 0L || len == dl.bytesDownloaded
    }

    /** Synchronously read state. Kept for the few callers (orphan sweeps,
     *  archive cleanups) that need a "right now" snapshot off the UI path. */
    fun snapshot(guid: String): LofiDownload? = _byId.value[guid]

    /**
     * Local file path for [guid], regardless of download state. Used by the
     * downloader internally and by callers that need to clean up by path.
     */
    private fun fileFor(guid: String): File {
        val md = MessageDigest.getInstance("SHA-256")
        val bytes = md.digest(guid.toByteArray(Charsets.UTF_8))
        val hex = bytes.joinToString("") { "%02x".format(it) }
        return File(downloadsDir, "${hex.take(32)}.bin")
    }

    companion object {
        private const val DOWNLOAD_DIR_NAME = "episode_audio"
        private const val MAX_PARALLEL_DOWNLOADS = 2
        private const val BUFFER_SIZE = 64 * 1024
        /** Throttle DB writes + StateFlow emits to ~2 per second per
         *  download so a 10 MB/s connection doesn't churn 100+ tiny
         *  emits/sec. The UI's progress arc is human-perceptual; 500 ms
         *  is the sweet spot. */
        private const val PROGRESS_TICK_MS = 500L
        /** Upper bound [remove] waits for a cancelled worker to wind down
         *  before deleting its file + row (see the comment there). */
        private const val REMOVE_JOIN_TIMEOUT_MS = 2_000L
        /** Consecutive no-progress chunk attempts (403/410 re-resolves,
         *  I/O errors) before a YouTube download gives up; see
         *  [YtChunkFailures] for how the give-up is classified. */
        private const val MAX_YT_CHUNK_FAILURES = 3
        private const val YT_CHUNK_RETRY_BACKOFF_MS = 1_500L

        /**
         * The in-memory entry a persisted [row] stands for. A row left
         * DOWNLOADING / QUEUED at app death is effectively paused: it becomes
         * FAILED with an "interrupted" hint so the UI surfaces a retry
         * affordance rather than a frozen spinner. The user retries from the
         * row UI; that fires start() again and resume kicks via Range header
         * from the saved bytesDownloaded.
         */
        internal fun entryFromRow(row: LofiDownloadEntity): LofiDownload {
            val effectiveState = when (row.state) {
                LofiDownload.State.DOWNLOADING.ordinal,
                LofiDownload.State.QUEUED.ordinal -> LofiDownload.State.FAILED
                LofiDownload.State.COMPLETED.ordinal -> LofiDownload.State.COMPLETED
                LofiDownload.State.FAILED.ordinal -> LofiDownload.State.FAILED
                else -> LofiDownload.State.FAILED
            }
            return LofiDownload(
                guid = row.guid,
                state = effectiveState,
                bytesDownloaded = row.bytesDownloaded,
                contentLength = row.contentLength,
                filePath = row.filePath,
                errorMessage = if (effectiveState == LofiDownload.State.FAILED &&
                    row.state != LofiDownload.State.FAILED.ordinal
                ) {
                    "Interrupted on app exit — tap to resume."
                } else row.errorMessage,
            )
        }

        /**
         * The download map once an automatic job for [guid] stands down:
         * [restoreTo] back in place of the [queuedEntry] start() published
         * (null: no entry at all). Anything else in that slot — a newer
         * start, remove() — is someone else's state and stays.
         */
        internal fun afterStandDown(
            current: Map<String, LofiDownload>,
            guid: String,
            queuedEntry: LofiDownload,
            restoreTo: LofiDownload?,
        ): Map<String, LofiDownload> = when {
            current[guid] !== queuedEntry -> current
            restoreTo != null -> current + (guid to restoreTo)
            else -> current - guid
        }
    }
}

/**
 * Give-up bookkeeping for one YouTube download's chunk loop: one counter of
 * consecutive no-progress failures as the overall bound, plus what that run
 * of failures says when it ends.
 *
 * The verdict matters because a stream refusal is sticky: it holds the
 * video's automatic downloads off for the breaker window, counts toward the
 * stream breaker, and only googlevideo delivering bytes clears it. It must
 * mean "googlevideo refused URLs we had just resolved", so it is reached
 * only when EVERY counted failure since the last progress was a 403/410 on
 * a URL resolved after the failure before it (the first failure of a run
 * has no "before", so its URL counts as fresh). Anything else — an I/O
 * error, a failed re-resolve, an empty range, a 403 on a URL that was
 * already in use when an earlier failure hit — is a transient run: it ends
 * with the last such failure's error and records nothing at stream level.
 *
 * The network handover this exists for: a chunk dies with an I/O error,
 * the retry can't connect, the next retry reaches googlevideo over the new
 * network with the URL signed for the old IP and draws a 403. Three
 * failures, but nothing was ever re-resolved. So a 403 never ends an
 * attempt before one invalidate + re-resolve and one more GET: when the
 * failure that reaches the limit is a 403 drawn by a URL that was not
 * re-resolved after an earlier refusal, it earns one extra try (once per
 * run, so the bound is limit + 1).
 *
 * Pure state machine, no I/O: the downloader feeds it events and acts on
 * the [Verdict].
 */
internal class YtChunkFailures(private val limit: Int) {

    enum class Verdict {
        /** Try again; after a refusal, invalidate and re-resolve first. */
        RETRY,
        /** Give up: googlevideo refused every freshly resolved URL. */
        GIVE_UP_REFUSED,
        /** Give up with [giveUpError]: a transient run, no stream evidence. */
        GIVE_UP,
    }

    /** Consecutive failures since the last progress. */
    var count = 0
        private set

    /** The most recent failure that was not a 403/410 — what a transient
     *  give-up reports. */
    var lastError: YtError? = null
        private set

    /** Every failure counted so far was a refusal of a fresh URL. */
    private var allFreshRefusals = true
    /** The URL in use was resolved after the last counted failure. */
    private var urlFresh = true
    /** A refusal is waiting for its re-resolve + GET. */
    private var refusalPending = false
    /** The URL in use came from a resolve made while [refusalPending]. */
    private var urlAfterRefusal = false
    /** The one extra try past [limit] (a 403 that had no re-resolve yet)
     *  was already spent in this run. */
    private var extraTryUsed = false

    /** A chunk delivered bytes: the run of failures is over. */
    fun onProgress() {
        count = 0
        lastError = null
        allFreshRefusals = true
        urlFresh = true
        refusalPending = false
        urlAfterRefusal = false
        extraTryUsed = false
    }

    /** A (re-)resolve succeeded; [newUrl] when it handed out a different
     *  URL from the one in use (an unchanged one is not fresh). */
    fun onResolved(newUrl: Boolean) {
        if (newUrl) urlFresh = true
        if (refusalPending) urlAfterRefusal = true
    }

    /** A transient (non-terminal) re-resolve failure. */
    fun onResolveFailed(error: YtError): Verdict {
        count++
        allFreshRefusals = false
        urlFresh = false
        lastError = error
        return if (count < limit) Verdict.RETRY else Verdict.GIVE_UP
    }

    /** googlevideo answered 403/410 to a GET. */
    fun onRefused(): Verdict {
        // Was THIS 403 drawn by a URL resolved after an earlier refusal? If
        // not, it hasn't had its own re-resolve + GET yet.
        val onPostRefusalUrl = urlAfterRefusal
        afterGet()
        count++
        if (!urlFresh) allFreshRefusals = false
        urlFresh = false
        refusalPending = true
        return when {
            count < limit -> Verdict.RETRY
            allFreshRefusals -> Verdict.GIVE_UP_REFUSED
            // Never give up on a 403 before its own re-resolve + GET (one
            // extra try per run, so a run still ends by limit + 1).
            count == limit && !onPostRefusalUrl && !extraTryUsed -> {
                extraTryUsed = true
                Verdict.RETRY
            }
            else -> Verdict.GIVE_UP
        }
    }

    /** A GET failed otherwise: I/O error, 5xx, or an empty range. */
    fun onFailed(error: YtError): Verdict {
        afterGet()
        count++
        allFreshRefusals = false
        urlFresh = false
        lastError = error
        return if (count < limit) Verdict.RETRY else Verdict.GIVE_UP
    }

    /** What a [Verdict.GIVE_UP] throws: the last transient error, or (no
     *  such error in the run) a Network error naming the refusal. */
    fun giveUpError(client: String?, refusedCode: Int? = null): YtError {
        val base = lastError ?: YtError.Network(
            "googlevideo HTTP ${refusedCode ?: "403"} on a URL that was not freshly resolved",
            client,
        )
        val last = if (refusedCode != null) "; last answer googlevideo HTTP $refusedCode" else ""
        return base.withDetail("gave up after $count consecutive failures$last")
    }

    private fun afterGet() {
        if (urlAfterRefusal) {
            refusalPending = false
            urlAfterRefusal = false
        }
    }
}
