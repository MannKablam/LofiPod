package com.lofipod.app.diagnostics

import com.lofipod.app.LofiPodApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * App-wide bug telemetry. Captures failures across the various
 * subsystems (feed loading, downloads, scripture tagging, etc.) so the
 * user can surface concrete data when something breaks instead of
 * "it didn't work."
 *
 * Sister to [StartupTimings]: that one is timing, this one is errors +
 * notable events. Both are read by the diagnostics screen.
 *
 * Design choices:
 *   - **Bounded ring buffers per category.** A misbehaving subsystem
 *     can't explode memory by spamming entries; the most-recent N are
 *     kept and older ones drop off.
 *   - **Single object, every subsystem reports here.** Avoids spreading
 *     bug-reporting plumbing across the codebase. Each subsystem has
 *     a `recordX(...)` for its category.
 *   - **No PII.** Feed URLs and episode guids are app-internal
 *     identifiers, not personal data. Error messages may include
 *     paths but are generally safe to share in a bug report.
 *   - **Survives process death (v0.11.6).** The log used to live only in
 *     memory, so the evidence for an audio glitch was gone by the time
 *     the user opened the diagnostics screen after the OS had killed the
 *     backgrounded process — exactly the "it happened in the car" case.
 *     Entries are now mirrored to a small JSON file
 *     (`filesDir/diagnostics/app_diagnostics.json`) on a dedicated serial
 *     IO dispatcher: writes are debounced ([PERSIST_DEBOUNCE_MS]) so an
 *     underrun storm costs one write per window, never one per entry, and
 *     never touch the calling thread (some callers are the playback
 *     thread). The file is bounded by the same per-category cap as memory
 *     (plus a per-detail length cap), so it stays in the low hundreds of
 *     KB worst case. Entries restored from an earlier process are flagged
 *     [Entry.fromPreviousProcess] so the screen can say so.
 */
object AppDiagnostics {

    /** A single failure or notable event. */
    data class Entry(
        val timestampMs: Long,
        val category: Category,
        val identifier: String,    // feed URL, guid, etc.
        val detail: String,        // human-readable error / explanation
        /** True when this entry was recorded by an EARLIER app process and
         *  restored from the on-disk log (never set for live entries). */
        val fromPreviousProcess: Boolean = false,
    )

    enum class Category(val label: String) {
        FEED_FAILURE("Feed failure"),
        FEED_RESCUE("Feed rescued"),
        DOWNLOAD_FAILURE("Download failure"),
        SCRIPTURE_TAG_SKIP("Scripture tag skipped"),
        /**
         * High-signal playback transitions that aren't errors but matter for
         * back-end triage: track changes (manual vs autoplay), download
         * handoffs in either direction, deferred auto-downloads, wake-lock
         * oscillation, feed-aware back-nav targets, etc. Kept separate from
         * OTHER so the diagnostics screen can render a dedicated "what
         * happened during playback" timeline without having to fish events
         * out of a generic bucket.
         */
        PLAYBACK("Playback event"),
        /**
         * Audio-pipeline lifecycle breadcrumbs (v0.11.6): decoder input
         * formats, AudioTrack inits (deduped by config + item — Media3
         * 1.5.1 rebuilds the track on every seek, so same-config rebuilds
         * are folded into a count on the next distinct init), mid-file
         * format switches, watchdog trips held back by a gate. They get
         * their own cap instead of churning PLAYBACK's — an end_wedge or
         * handoff entry must survive a dozen track changes.
         */
        AUDIO("Audio pipeline"),
        /**
         * YouTube resolves (v0.11.8): `yt_resolve_ok` / `yt_resolve_fail`
         * per Innertube fetch, `yt_reresolve_403` when googlevideo refused a
         * cached URL, `yt_degraded_on/off` for the circuit breaker, and
         * auto-download skips. Its own cap so a bad YouTube day can't push
         * playback or download evidence out. Entries carry the video id,
         * client and itag only — never a googlevideo URL, which embeds the
         * device IP.
         */
        YOUTUBE("YouTube"),
        /**
         * Where the audio goes and who interrupts it (v0.11.12): output
         * devices connected and removed (Bluetooth, wired, speaker), the
         * route media is playing to, playback suppressed by another app's
         * audio focus, pauses forced by focus loss or a disconnected
         * headset, other apps' sounds that start while LofiPod plays
         * (notifications, navigation voice, the assistant), and play/pause
         * or seek commands from outside the app (earbuds, a car, a watch).
         * Its own cap so a chatty headset can't push the dropout evidence
         * in PLAYBACK out, and the other way round.
         */
        OUTPUT("Audio output and interruptions"),
        OTHER("Other"),
    }

    private const val PER_CATEGORY_CAP = 50

    /** Write coalescing window. Long enough that a burst of entries (a
     *  track change logs three or four) lands in one write; short enough
     *  that an entry recorded seconds before the process is killed is
     *  almost always on disk. */
    private const val PERSIST_DEBOUNCE_MS = 1_500L

    /** Per-entry detail cap in the persisted file. Health-stamped entries
     *  run ~300 chars; this only clips pathological exception messages. */
    private const val PERSISTED_DETAIL_CAP = 2_000

    private const val LOG_DIR = "diagnostics"
    private const val LOG_FILE = "app_diagnostics.json"

    private val _entries = MutableStateFlow<List<Entry>>(emptyList())
    private val publicEntries: StateFlow<List<Entry>> = _entries.asStateFlow()

    /**
     * Newest-first entries. Reading this property also kicks off the
     * one-time restore of the previous process's log (asynchronously; the
     * flow re-emits when it lands), so a diagnostics screen opened before
     * anything was recorded in this process still shows the old entries.
     * Always the same instance — `collectAsState` keys on it.
     */
    val entries: StateFlow<List<Entry>>
        get() {
            ensureLoaded()
            return publicEntries
        }

    /** Serial IO lane: load and every write run one at a time, in order,
     *  so a write can never interleave with (or precede) the restore. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val persistScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val loadStarted = AtomicBoolean(false)
    @Volatile private var loaded = false
    private val persistScheduled = AtomicBoolean(false)

    private fun record(category: Category, identifier: String, detail: String) {
        val entry = Entry(
            timestampMs = System.currentTimeMillis(),
            category = category,
            identifier = identifier,
            detail = detail,
        )
        _entries.update { current -> capPerCategory(current + entry) }
        ensureLoaded()
        schedulePersist()
    }

    /** Cap per-category so a noisy category can't push out signal from
     *  quieter ones. Keeps the newest within each; newest-first overall. */
    private fun capPerCategory(all: List<Entry>): List<Entry> {
        val perCat = HashMap<Category, MutableList<Entry>>()
        for (e in all.sortedByDescending { it.timestampMs }) {
            val list = perCat.getOrPut(e.category) { mutableListOf() }
            if (list.size < PER_CATEGORY_CAP) list.add(e)
        }
        return perCat.values.flatten().sortedByDescending { it.timestampMs }
    }

    /** A feed couldn't be fetched or parsed. */
    fun recordFeedFailure(feedUrl: String, error: String) {
        record(Category.FEED_FAILURE, feedUrl, error)
    }

    /** A feed parsed only after the tolerant retry pass. */
    fun recordFeedRescue(feedUrl: String, reason: String) {
        record(Category.FEED_RESCUE, feedUrl, reason)
    }

    /** DownloadManager.addDownload / removeDownload threw, or a state
     *  change came through with STATE_FAILED. */
    fun recordDownloadFailure(guid: String, error: String) {
        record(Category.DOWNLOAD_FAILURE, guid, error)
    }

    /** A scripture-tag attempt was skipped (book not in canon, low
     *  confidence, etc.) — informational, not an error. */
    fun recordScriptureTagSkip(guid: String, reason: String) {
        record(Category.SCRIPTURE_TAG_SKIP, guid, reason)
    }

    /** Generic catch-all for events that don't fit the named categories. */
    fun recordOther(identifier: String, detail: String) {
        record(Category.OTHER, identifier, detail)
    }

    /**
     * High-signal playback transition. [identifier] is a short stable key
     * (e.g. "track_change", "handoff_forward", "wake_lock_oscillation");
     * [detail] is the human-readable per-event payload. Surfaced on the
     * Audio Diagnostics screen under a "Playback events" section.
     */
    fun recordPlayback(identifier: String, detail: String) {
        record(Category.PLAYBACK, identifier, detail)
    }

    /** Audio-pipeline lifecycle breadcrumb — see [Category.AUDIO]. */
    fun recordAudio(identifier: String, detail: String) {
        record(Category.AUDIO, identifier, detail)
    }

    /** Audio output / interruption event — see [Category.OUTPUT]. */
    fun recordOutput(identifier: String, detail: String) {
        record(Category.OUTPUT, identifier, detail)
    }

    /** YouTube resolve / breaker event — see [Category.YOUTUBE]. Called
     *  from loader and resolver threads; [record] is thread-safe and
     *  persists off-thread. */
    fun recordYouTube(identifier: String, detail: String) {
        record(Category.YOUTUBE, identifier, detail)
    }

    /** UI-side reset. Clears memory and the on-disk log. */
    fun clear() {
        _entries.value = emptyList()
        persistScope.launch {
            logFile()?.let { runCatching { it.delete() } }
        }
    }

    // ---- Persistence -------------------------------------------------

    /** The log file, or null while the Application isn't up yet (no
     *  filesDir to resolve against — only possible for a record() fired
     *  from a static initializer before Application.onCreate). */
    private fun logFile(): File? {
        val app = runCatching { LofiPodApp.instance }.getOrNull() ?: return null
        return File(File(app.filesDir, LOG_DIR), LOG_FILE)
    }

    /**
     * One-time restore of the previous process's entries, merged UNDER
     * whatever this process has already recorded (the per-category cap
     * keeps the newest, so restored entries age out naturally). Retried on
     * a later touch if the Application wasn't available yet.
     */
    private fun ensureLoaded() {
        if (loaded || !loadStarted.compareAndSet(false, true)) return
        persistScope.launch {
            val file = logFile()
            if (file == null) {
                loadStarted.set(false)
                return@launch
            }
            val restored = runCatching { if (file.exists()) parse(file.readText()) else emptyList() }
                .getOrElse { emptyList() }
            if (restored.isNotEmpty()) {
                _entries.update { current -> capPerCategory(current + restored) }
            }
            loaded = true
            // Anything recorded while the load was in flight was held back
            // from disk (a write then would have replaced the old log with
            // only the new entries); flush it now.
            schedulePersist()
        }
    }

    private fun schedulePersist() {
        if (!loaded) return  // the load's completion persists for us
        if (!persistScheduled.compareAndSet(false, true)) return
        persistScope.launch {
            delay(PERSIST_DEBOUNCE_MS)
            // Clear BEFORE snapshotting: an entry recorded after this point
            // schedules a fresh write instead of being lost between the
            // snapshot and the flag reset.
            persistScheduled.set(false)
            val file = logFile() ?: return@launch
            runCatching { write(file, _entries.value) }
        }
    }

    private fun write(file: File, entries: List<Entry>) {
        val arr = JSONArray()
        for (e in entries) {
            arr.put(
                JSONObject()
                    .put("t", e.timestampMs)
                    .put("c", e.category.name)
                    .put("i", e.identifier)
                    .put("d", e.detail.take(PERSISTED_DETAIL_CAP))
            )
        }
        file.parentFile?.mkdirs()
        // Temp + rename: a kill mid-write leaves the previous complete log
        // in place instead of a truncated file that parses as nothing.
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(arr.toString())
        if (!tmp.renameTo(file)) {
            file.delete()
            tmp.renameTo(file)
        }
    }

    private fun parse(text: String): List<Entry> {
        if (text.isBlank()) return emptyList()
        val arr = JSONArray(text)
        val out = ArrayList<Entry>(arr.length())
        for (k in 0 until arr.length()) {
            val o = arr.optJSONObject(k) ?: continue
            val cat = runCatching { Category.valueOf(o.optString("c")) }.getOrNull() ?: continue
            out.add(
                Entry(
                    timestampMs = o.optLong("t"),
                    category = cat,
                    identifier = o.optString("i"),
                    detail = o.optString("d"),
                    fromPreviousProcess = true,
                )
            )
        }
        return out
    }
}
