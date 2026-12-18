package com.lofipod.app.player

import android.content.ComponentName
import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.MoreExecutors
import com.lofipod.app.LofiPodApp
import com.lofipod.app.data.db.EpisodeNoteEntryEntity
import com.lofipod.app.data.db.EpisodeStateDao
import com.lofipod.app.data.db.EpisodeStateEntity
import com.lofipod.app.data.db.FeedVisitEntity
import com.lofipod.app.data.db.PlaybackCheckpointDao
import com.lofipod.app.data.db.PlaybackCheckpointEntity
import com.lofipod.app.data.db.QueueEntryDao
import com.lofipod.app.data.db.QueueEntryEntity
import com.lofipod.app.data.model.Episode
import com.lofipod.app.data.model.Podcast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Single point of access to the [MediaController].
 *
 * Lifetime: one process-scoped instance hangs off [LofiPodApp]; every
 * MainActivity incarnation borrows it and calls [connect] again, which
 * tolerates the repetition (see the reconnection contract there). The
 * scope matters because playback bookkeeping lives in coroutines on
 * [scope]: the STATE_ENDED autoplay advance, the confirmation countdown,
 * the sleep timer. All of that must keep running when the ACTIVITY dies
 * while PlaybackService plays on — swipe-from-recents mid-episode is the
 * everyday case — so an activity-scoped controller (released in
 * onDestroy) silently beheaded autoplay exactly when the listener wasn't
 * looking at the screen. Process death is the effective teardown;
 * [release] exists for any scope that genuinely ends but has no caller
 * on the happy path.
 */
class PlayerController(private val context: Context) {

    private var controller: MediaController? = null

    /**
     * In-flight [MediaController.Builder.buildAsync] handle. [connect]
     * consults it so a connect that lands while a build is still
     * resolving doesn't start a second one — both futures would
     * complete, and the losing controller would leak fully bound with
     * [listener] attached, doubling every player callback (a doubled
     * STATE_ENDED advance skips an episode).
     */
    private var controllerFuture:
        com.google.common.util.concurrent.ListenableFuture<MediaController>? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    // ---- Smart resume (v0.11) ----
    // On resume, step back proportionally to how long the listener was
    // away so the thread of the sermon is re-established without manual
    // rewinding: nothing under 15s, ~3s after a minute, up to ~45s after
    // a day. In-session pauses are tracked via onIsPlayingChanged (covers
    // UI, notification, BT and focus-loss pauses alike); cross-session
    // resumes derive the gap from episode_state.lastPlayedMillis in
    // [playEpisode]. Toggleable in Settings (default on).
    private var pausedAtWallClockMs = 0L
    private var pausedGuid: String? = null
    @Volatile private var smartResumeEnabled = true

    /**
     * This process's most recently started play (guid + the feed it was
     * started from), set synchronously by [playEpisode] and persisted to
     * [com.lofipod.app.data.Settings.lastPlayFeed] by the one collector in
     * init — one writer, so two quick plays can't land out of order. Read
     * through [lastPlayFeedRecord], which prefers this over the store.
     */
    private val lastPlayFeed =
        kotlinx.coroutines.flow.MutableStateFlow<com.lofipod.app.data.PreacherFilter.PlayedFrom?>(null)

    init {
        scope.launch {
            com.lofipod.app.data.Settings(context.applicationContext)
                .smartResumeEnabled.collect { smartResumeEnabled = it }
        }
        scope.launch(Dispatchers.IO) {
            val settings = com.lofipod.app.data.Settings(context.applicationContext)
            lastPlayFeed.collect { p ->
                if (p == null) return@collect
                try {
                    settings.setLastPlayFeed(p.guid, p.feedUrl)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Best effort: a lost write only costs the restore its
                    // played-from context (it falls back to the state row).
                }
            }
        }
        // Chapters arrive from the service side whenever tracks change;
        // re-push so late-arriving chapters refresh PlayerState.
        scope.launch {
            ChapterBridge.chapters.collect { pushState() }
        }
        // One-time furthest-reached backfill from the replay heatmap
        // (v23). Here rather than in Application.onCreate: this
        // process-scoped controller is created once per process, early,
        // and the pass is IO-only and self-guarding (a DataStore flag), so
        // a later call is a cheap no-op.
        scope.launch {
            try {
                com.lofipod.app.data.ProgressBackfill.runOnce(
                    context.applicationContext,
                    (context.applicationContext as LofiPodApp).db,
                )
            } catch (t: Throwable) {
                android.util.Log.w("LofiPodPlayer", "progress backfill failed: ${t.message}")
            }
        }
    }

    private val dao: EpisodeStateDao
        get() = (context.applicationContext as LofiPodApp).db.episodeStateDao()
    private val checkpointDao: PlaybackCheckpointDao
        get() = (context.applicationContext as LofiPodApp).db.playbackCheckpointDao()
    private val autoDownloadDao: com.lofipod.app.data.db.AutoDownloadDao
        get() = (context.applicationContext as LofiPodApp).db.autoDownloadDao()
    private val queueDao: QueueEntryDao
        get() = (context.applicationContext as LofiPodApp).db.queueEntryDao()
    private val podcastStateDao: com.lofipod.app.data.db.PodcastStateDao
        get() = (context.applicationContext as LofiPodApp).db.podcastStateDao()

    private val _state = MutableStateFlow(PlayerState())
    val state: StateFlow<PlayerState> = _state.asStateFlow()

    /**
     * Set briefly after a jump (note or history) so the PlayerScreen can offer a
     * "Return to <position>" chip. Cleared on next jump or [release].
     */
    private val _pendingReturn = MutableStateFlow<PendingReturn?>(null)
    val pendingReturn: StateFlow<PendingReturn?> = _pendingReturn.asStateFlow()

    /**
     * Captured args of a [playEpisode] call that arrived while [controller]
     * was still null (the MediaController is built async; until the future
     * fires we have nothing to forward commands to). Drained in [connect]'s
     * listener once the controller is live. Last-wins: a second tap before
     * connect overwrites the first, which is the right UX (whatever the user
     * most recently asked for is what plays).
     *
     * Without this queue, a fast-tap-on-fresh-install lost the race against
     * the cold service bind and the play was silently dropped — which is
     * what produced the "tap Play, nothing happens, then toggling skip
     * silence makes it work" symptom. Skip silence wasn't the fix; the
     * 2–5 seconds of detour just gave the controller time to connect.
     */
    @Volatile private var pendingPlay: PendingPlay? = null

    /**
     * Flips to true inside [advanceToNextInQueue] right before each
     * [playEpisode] call so the receiving [playEpisode] knows the play was
     * autoplay-induced (vs. a manual user tap). Consumed + cleared at the
     * top of every [playEpisode] invocation, so a stale flag from a long-
     * since-bypassed autoplay can't latch onto a later manual play.
     */
    @Volatile private var lastPlayWasAutoplay = false

    /**
     * State of the autoplay-confirmation window started inside [playEpisode]
     * when a play is autoplay-induced (see [lastPlayWasAutoplay] +
     * [maybeStartAutoplayTimer]). Non-null while the timer is counting; the
     * UI (PlayerScreen / MiniPlayer) reads this to morph the play button into
     * a countdown after the first beep. Cleared on confirmation, expiry,
     * episode change, or release.
     */
    private val _autoplayTimer = MutableStateFlow<AutoplayTimerState?>(null)
    val autoplayTimer: StateFlow<AutoplayTimerState?> = _autoplayTimer.asStateFlow()
    private var autoplayTimerJob: kotlinx.coroutines.Job? = null

    /**
     * Sleep timer (v0.11). Minutes mode counts wall-clock from arming;
     * EndOfEpisode recomputes remaining media time each tick (so seeks
     * self-correct and episode transitions re-anchor). The final
     * [SLEEP_FADE_MS] fade steps [EqAudioProcessor.setSleepFade] along a
     * half-cosine every [SLEEP_FADE_TICK_MS]. Manual pause cancels the
     * timer and restores full volume (an explicit pause means the user
     * is awake; a hidden timer firing later would surprise).
     *
     * The job lives in the controller scope, which is process-lifetime:
     * it rides out activity recreation and a swipe-from-recents while
     * the service keeps playing. Process death still takes it — but
     * process death takes the audio too, leaving the timer nothing to
     * silence.
     */
    private val _sleepTimer = MutableStateFlow<SleepTimerState?>(null)
    val sleepTimer: StateFlow<SleepTimerState?> = _sleepTimer.asStateFlow()
    private var sleepTimerJob: kotlinx.coroutines.Job? = null

    /**
     * One-shot transient messages from the player layer that the UI
     * surfaces as snackbars. Used so the play button never feels like a
     * silent no-op: when the user taps play and the player is
     * mid-buffering / not yet bound / has no media item, we emit a short
     * message so they get explicit confirmation that their tap registered.
     *
     * Buffer capacity 4 so a quick burst of taps doesn't drop messages,
     * but we don't replay old messages to fresh subscribers.
     */
    private val _transientMessages = MutableSharedFlow<String>(replay = 0, extraBufferCapacity = 4)
    val transientMessages: SharedFlow<String> = _transientMessages.asSharedFlow()

    /**
     * Stall watchdog. While the player wants to play
     * (`playWhenReady`), poll [Player.currentPosition] every
     * [STALL_POLL_INTERVAL_MS] and flag a stall under either condition:
     *   1. The player reports `isPlaying=true` (state=READY) but the
     *      running max position hasn't advanced for [STALL_THRESHOLD_MS]
     *      — the cycling-position underrun loop where the renderer
     *      replays its last decoded ~5 s of buffer indefinitely.
     *   2. The player has been stuck in `STATE_BUFFERING` (isPlaying=false
     *      but playWhenReady=true) for [BUFFERING_STALL_THRESHOLD_MS] —
     *      "trying to play but the source/decoder/renderer can't deliver".
     *      For local files this should be near-instant; multi-second
     *      buffering on disk content means the chain is wedged.
     *
     * On stall, force a recovery via `seekTo(currentPosition - 100 ms)`.
     * The negative offset is deliberate: a same-position seek can be
     * deduplicated by Media3 / the audio sink and produce no flush, while
     * a 100 ms backward seek always triggers a full audio-sink + decoder
     * flush AND gives the user a brief replay of the audio they likely
     * missed during the stall.
     *
     * The cycling-position bug at high playback speeds (user-reported in
     * v0.6.x: 2x → position cycled `43:31..43:36` for ~7 min until a
     * manual flush) is the renderer underrunning. The DSP chain (linear-
     * phase EQ in particular) can't feed Sonic fast enough at 2x source
     * consumption rate, the audio sink underruns, and ExoPlayer recovers
     * by replaying the last decoded ~5s of buffer indefinitely. The
     * user's natural recovery — wait for a manual flush — sometimes
     * never came. This watchdog forces it.
     *
     * Also logs each stall to [AppDiagnostics] so we can see how often
     * this fires across builds. If it fires regularly, the underlying
     * DSP perf is the real issue and the watchdog is a band-aid.
     */
    private var stallWatchdogJob: kotlinx.coroutines.Job? = null
    private var lastForwardProgressPosMs: Long = 0L
    private var lastForwardProgressAtMs: Long = 0L
    /** Wall-clock when the player most recently entered STATE_BUFFERING with
     *  playWhenReady=true. Used by the watchdog to detect chronic buffering
     *  stalls (the renderer is wedged trying to deliver audio). 0 when not
     *  currently in a buffering window. */
    private var bufferingStartedAtMs: Long = 0L
    /** Wall-clock of the most recent stall snackbar. Used to throttle so a
     *  cycling-stall doesn't spam the user with a snackbar every recovery. */
    private var lastStallMessageAtMs: Long = 0L

    /**
     * Arm C — sticky oscillation detector. Ring buffer of
     * (wallclockMs, currentPositionMs) sampled every [STALL_POLL_INTERVAL_MS]
     * while `playWhenReady=true`, REGARDLESS of `isPlaying` or playback
     * state. Both arms A and B reset their baselines on isPlaying / state
     * transitions, so a player that oscillates between BUFFERING and READY
     * every 3-5 seconds (the screen-off-autoplay DSP-underrun pattern
     * reported across multiple versions) trips neither arm even though the
     * user hears 3-5 seconds of repeating audio for minutes on end.
     *
     * Arm C survives those transitions because the ring buffer keeps
     * accumulating samples — only [stopStallWatchdog] / [pause] clear it.
     * On each tick, after at least [STALL_STICKY_MIN_SAMPLES] seconds of
     * samples, compare actual position advance over the window to the
     * speed-adjusted wall-clock advance. If the actual is less than
     * [STALL_STICKY_MIN_ADVANCE_RATIO] of expected, the player is
     * effectively stuck and we trigger the same recovery as arms A and B.
     */
    private val playbackSamples = ArrayDeque<Pair<Long, Long>>()
    /** Wall-clock of the most recent sticky-stall trigger. Used to throttle
     *  so we don't re-fire on every poll while the ring buffer is still
     *  catching up post-recovery. */
    private var lastStickyStallAtMs: Long = 0L

    /** Guard against re-triggering the same handoff if the user transitions
     *  through the swap state (e.g., a brief race between byId emission and
     *  the new MediaItem propagating). Cleared when the current episode
     *  changes. Set SYNCHRONOUSLY, before the first suspension of a forward
     *  handoff attempt, so it is a real single-flight guard (v0.11.6 — it
     *  used to be set after the suspending completedFile() lookup, letting
     *  two collectors both pass it). Means "a forward handoff for this guid
     *  is registered, pending, or done". */
    private var handoffTriggeredForGuid: String? = null

    /**
     * The one live [observeDownloadCompletion] collector. connect() used to
     * launch a fresh never-cancelled collector into this process-lifetime
     * scope on every controller (re)build, so each rebuild added another
     * copy of the observer — duplicate handoffs, duplicate cue beeps,
     * accumulating the longer the process lived. Cancelled and replaced on
     * every build.
     */
    private var downloadObserverJob: kotlinx.coroutines.Job? = null

    /**
     * A completed local file waiting to replace the live HTTP stream of the
     * same episode at the next natural boundary — see
     * [observeDownloadCompletion] for the deferral rules. Main-thread
     * confined, like everything in this class.
     */
    private class PendingHandoff(
        val guid: String,
        val file: java.io.File,
        val registeredAtMs: Long,
    )
    private var pendingHandoff: PendingHandoff? = null
    /** Delayed swap armed by a pause (see [schedulePausedSwap]). */
    private var pausedSwapJob: kotlinx.coroutines.Job? = null
    /** Re-entrancy guard: true while a source swap's setMediaItem/prepare
     *  runs (Media3 can deliver listener callbacks synchronously inside it). */
    private var swapInFlight = false
    /** Single-flight guard for the reverse-handoff file check (it hops to IO). */
    private var reverseCheckInFlight = false
    /** "guid|entry-state|uri" of the last reverse check that found the file
     *  intact — skips re-statting it on every unrelated byId emission. */
    private var lastIntactReverseKey: String? = null
    /** Guid + wall-clock of the last error-driven source swap; bounds the
     *  error recovery to one swap per guid per [SOURCE_ERROR_SWAP_COOLDOWN_MS]. */
    private var lastErrorSwapGuid: String? = null
    private var lastErrorSwapAtMs: Long = 0L

    /** Most recent position discontinuity seen by the controller (seeks,
     *  item transitions, auto-transitions), for renderer_stall entries. */
    private var lastDiscontinuityAtMs: Long = 0L
    private var lastDiscontinuityReason: Int = -1
    private var lastDiscontinuityFromMs: Long = 0L
    private var lastDiscontinuityToMs: Long = 0L

    /**
     * Pending delayed auto-download for an autoplay-induced episode. Holds
     * the job so a fast skip-next can cancel-and-replace before the delay
     * elapses (otherwise a long playlist of short autoplay episodes would
     * accumulate one orphan coroutine per skipped track). The guid field
     * is the identity check the firing coroutine uses to bail if a new
     * playEpisode replaced the schedule before the timer expired.
     *
     * Single-threaded access (always from scope.launch on Main.immediate)
     * so no @Volatile needed.
     */
    private var pendingAutoDownloadJob: kotlinx.coroutines.Job? = null
    private var pendingAutoDownloadGuid: String? = null

    fun connect(onReady: () -> Unit) {
        // Pin this controller as the autoplay-confirm target for any
        // service-side media-button intercept (BT, vehicle, system-
        // notification play/pause). Re-pinning the same instance on every
        // activity recreation is a harmless overwrite; [release] unpins.
        AutoplayConfirmBridge.bind(this)
        // Reconnection contract for the process-scoped instance: every
        // MainActivity recreation lands here, usually against a controller
        // that is alive and already synced with the session. Building a
        // second MediaController in that state would leave the first one
        // bound with [listener] still attached — every player callback
        // doubled, and a doubled STATE_ENDED advance skips an episode. So a
        // healthy connection short-circuits, and only a genuinely dead
        // controller (the service side released the session) is torn down
        // and rebuilt against the fresh one.
        controller?.let { existing ->
            if (existing.isConnected) {
                onReady()
                return
            }
            // Same defensive wraps as [release]: Media3 routes controller
            // release through unbindService, which throws when the binding
            // is already gone — and a husk this dead isn't worth crashing
            // over.
            try {
                existing.removeListener(listener)
                existing.removeListener(sourceWatchListener)
            } catch (t: Throwable) {
                android.util.Log.w(
                    "LofiPodPlayer", "stale controller removeListener threw: ${t.message}"
                )
            }
            try {
                existing.release()
            } catch (t: Throwable) {
                android.util.Log.w(
                    "LofiPodPlayer", "stale controller release threw: ${t.message}"
                )
            }
            controller = null
        }
        // A build already resolving will publish [controller] and run its
        // own onReady when the future fires; racing it with a second build
        // is the double-listener hazard above. The dropped onReady is fine —
        // the only caller passes a no-op.
        if (controllerFuture?.isDone == false) return
        val tBuildController = System.nanoTime()
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val future = MediaController.Builder(context, token).buildAsync()
        controllerFuture = future
        future.addListener({
            com.lofipod.app.diagnostics.StartupTimings.record(
                "media_controller_connect", tBuildController,
            )
            controller = future.get().also { c ->
                c.addListener(listener)
                // Source-stability hooks (deferred download handoff, error
                // recovery between stream and file, watchdog baselines) live
                // on their own listener so they stay independent of the
                // UI-state listener above.
                c.addListener(sourceWatchListener)
                pushState()
                // Cold launch with audio already playing: addListener doesn't
                // replay state-change callbacks, so onPlayWhenReadyChanged
                // won't fire for the existing playWhenReady=true. Start the
                // watchdog manually if the session is already in play state.
                if (c.playWhenReady) startStallWatchdog()
            }
            onReady()
            // Drain any play attempt the user fired while we were still
            // binding to the service. Posted via scope.launch so the replay
            // lands on Main.immediate (same as everything else here), not on
            // whatever thread the future completed on. Short settle delay
            // first: hammering setMediaItem/prepare/play onto a controller
            // the same beat its future resolved was producing
            // ERROR_CODE_FAILED_RUNTIME_CHECK from inside ExoPlayer on
            // fresh installs (the session-side player needs a moment for
            // its initial state sync before it can accept commands cleanly).
            scope.launch {
                val p = pendingPlay ?: return@launch
                kotlinx.coroutines.delay(150)
                if (controller == null) return@launch
                pendingPlay = null
                // Re-assert the captured autoplay status BEFORE the replay so
                // an autoplay-induced bail still re-arms the confirmation
                // timer on the replayed play. The replayed playEpisode will
                // consume the flag again at its entry.
                if (p.wasAutoplay) lastPlayWasAutoplay = true
                playEpisode(p.ep, p.podcastTitle, p.podcastArt, p.forcedStartMs)
            }
            // Belt-and-suspenders: when the activity is recreated against a
            // still-running service (cold launch with audio playing), the
            // MediaController syncs its state from the session over a few
            // beats AFTER connect returns. The Player.Listener picks up most
            // events but there's a window where we'd be stuck on an empty
            // PlayerState — title null, artwork null, currentEpisodeGuid null —
            // which is what was killing the now-playing icon and the Player
            // header. Re-pushing state at 100/300/800 ms picks up whatever the
            // events miss.
            scope.launch {
                for (delayMs in longArrayOf(100, 300, 800)) {
                    kotlinx.coroutines.delay(delayMs)
                    if (controller == null) return@launch
                    pushState()
                }
            }
            // Mid-playback download-handoff observer. If the currently-
            // playing episode is being streamed over HTTP and its
            // download completes, swap the MediaItem to the local file
            // at the next natural boundary. See [observeDownloadCompletion]
            // for the deferral rules + the audible cue + the snackbar.
            // Exactly one collector: cancel whatever a previous build left.
            downloadObserverJob?.cancel()
            downloadObserverJob = scope.launch { observeDownloadCompletion() }
            // Cold-start restore: if the session has nothing loaded after the
            // sync settles, surface the last-played episode (paused) so the
            // mini-player + Player screen show "where I left off" without
            // making the user re-navigate from the catalog. Delay slightly
            // past the sync window above so we don't fire when the service
            // is still hydrating its own state.
            scope.launch {
                kotlinx.coroutines.delay(900)
                if (controller == null) return@launch
                if (pendingPlay != null) return@launch  // user already wants something specific
                restoreLastEpisodeIfNeeded()
            }
            // Reap auto-downloads whose owning episode finished playing
            // more than the TTL ago. Cheap (one indexed query + at most a
            // handful of deletes) and runs in the background of the
            // connect cycle. Spares the loaded / about-to-be-restored
            // episode (see the sweep's KDoc).
            sweepExpiredAutoDownloads()
            // Pick up any deferred auto-downloads from a prior session
            // where the app was closed before the user transitioned away.
            // Fires the manager add for each so the offline copy gets
            // created in the background while the user uses the app.
            fireDeferredAutoDownloadOrphans()
        }, MoreExecutors.directExecutor())
    }

    /**
     * Cold-start restore. If the MediaController has no current item AND
     * episode_state has a most-recently-played row, load that episode at
     * its saved position WITHOUT auto-playing. Result: the mini-player and
     * Player screen both show the last episode in paused state, ready to
     * resume on tap. No-op if the session already has an item (warm
     * reconnect after activity recreate) or if no episode has ever been
     * played on this install.
     *
     * Side-effect-light vs [playEpisode]: skips the autoplay timer, the
     * auto-download trigger, and the feed-visit upsert — those are signals
     * of an active "user started playing this" event, not a passive
     * restore.
     */
    private fun restoreLastEpisodeIfNeeded() {
        val c = controller ?: return
        if (c.currentMediaItem != null) return
        val app = context.applicationContext as LofiPodApp
        scope.launch {
            val state = withContext(Dispatchers.IO) { dao.mostRecentlyPlayed() }
                ?: return@launch
            // An episode the app now hides (its startup cleanup may not
            // have run yet on the first launch after it was hidden).
            if (com.lofipod.app.data.HiddenEpisodes.isHidden(state.feedUrl, state.guid)) return@launch
            if (controller == null) return@launch
            // A play that started while the row was being read owns the
            // player now; restoring over it would also park the wrong item.
            if (c.currentMediaItem != null) return@launch
            // The feed the listener last played this guid FROM (spec A1): a
            // cross-listed sermon's state row keeps whichever feed created
            // it, so restoring with state.feedUrl could flip a pack part
            // into its church feed's context (or back) — wrong autoplay
            // order, wrong back-nav. The last-play record answers when it
            // names this guid; otherwise the row's feed, as before.
            val lastPlay = lastPlayFeedRecord()
            if (controller == null || c.currentMediaItem != null) return@launch
            val playedFrom = com.lofipod.app.data.PreacherFilter.playedFromFeedUrl(
                guid = state.guid,
                liveGuid = null,
                liveFeedUrl = null,
                lastPlay = lastPlay,
                stateFeedUrl = state.feedUrl,
            ) ?: state.feedUrl
            // Reuse the episode_state row to reconstruct the Episode (same
            // pattern as [episodeFromState]). Description / pubDate / mime
            // / duration aren't persisted there but Player only needs the
            // identity + uri + display metadata to render correctly.
            val ep = Episode(
                guid = state.guid,
                feedUrl = playedFrom,
                title = state.title,
                description = null,
                pubDateMillis = null,
                audioUrl = state.audioUrl,
                audioMimeType = null,
                durationSeconds = null,
                episodeArtworkUrl = state.artworkUrl,
            )
            // A FINISHED episode (durable completedAt) restores parked at
            // its end — dur - 1.5 s, paused — and is flagged parked-finished
            // BEFORE the item loads (the flag survives the same-id
            // transition the load fires; set just before setMediaItem
            // below). The old behavior loaded it at 0:00, so the first
            // external PLAY after a cold start — a car head unit
            // reconnecting, a steering-wheel press — silently replayed the
            // whole thing. Parked, that PLAY is routed to the advance chain
            // instead (onExternalPlayAtFinishedEnd), while an in-app play
            // still replays from the top (togglePlay's parked branch).
            // Duration unknown: nothing to park against, start at 0.
            // Unfinished rows — and a finished episode whose REPLAY was
            // under way when the process died ([isReplayInProgress]) —
            // resume at the saved playhead, unparked.
            val finished = state.completedAt > 0 && !isReplayInProgress(state)
            val startPos = when {
                finished && state.durationMs > 0 ->
                    (state.durationMs - RESTORE_FINISHED_BACKOFF_MS).coerceAtLeast(0L)
                finished -> 0L
                else -> state.positionMs
            }
            // Artwork fallback for the cold-start resume. Cache-stored
            // episode_state.artworkUrl was set at first play time and may
            // already be ep.episodeArtworkUrl ?: podcastArt — but if that
            // first play happened before the podcast had a channel image,
            // or if the row is from a feed whose art has since been
            // refreshed, the stored value can be stale or null. Refresh
            // against the live podcast cache (cheap — in-memory lookup,
            // already hydrated by repo.hydrateFromDisk on startup).
            val livePod = app.repo.cached(playedFrom)
            val livePodArt = livePod?.artworkUrl
            val liveEpArt = livePod?.episodes?.find { it.guid == state.guid }?.episodeArtworkUrl
            val art = liveEpArt ?: livePodArt ?: state.artworkUrl
            // Prefer the downloaded copy, exactly as [playEpisode] does.
            // Restoring a downloaded episode as a stream used to leave the
            // source watcher to swap it to the file ~1.5 s after load (with
            // a "now playing from the downloaded file" snackbar on every
            // cold start) — one more source flip the user could hear and
            // see. Load the right source up front instead.
            val restoreFile = withContext(Dispatchers.IO) {
                app.downloadsApi.completedFile(ep.guid)
            }
            if (controller == null || c.currentMediaItem != null) return@launch
            val restoreUri = restoreFile?.let { android.net.Uri.fromFile(it) }
                ?: android.net.Uri.parse(com.lofipod.app.data.AudioUrlFixups.fix(ep.audioUrl))
            val item = MediaItem.Builder()
                .setMediaId(ep.guid)
                .setUri(restoreUri)
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle(ep.title)
                        .setArtist(livePod?.title ?: "")
                        .setArtworkUri(art?.let { android.net.Uri.parse(it) })
                        // Carry feedUrl through MediaMetadata extras so
                        // pushState can populate PlayerState.currentFeedUrl
                        // without a DB lookup on every recomposition.
                        .setExtras(android.os.Bundle().apply {
                            putString(EXTRA_FEED_URL, ep.feedUrl)
                        })
                        .build()
                )
                .build()
            // Park only now — after the last suspension and the final
            // "nothing loaded yet" re-check above, with no suspension
            // before setMediaItem. Parking earlier (before the
            // completedFile hop) let a playEpisode of this same guid that
            // started during the hop be overtaken: its entry-time clear ran
            // first, the park landed after, and the same-id load kept the
            // flag — so the deliberate replay saved no position, and its
            // end was treated as a repeat (no advance).
            if (finished) AutoplayConfirmBridge.parkFinished(state.guid)
            // Same dual-form setMediaItem pattern as [playEpisode] —
            // bundling a non-zero seek into setMediaItem races against
            // prepare on a fresh service start. With startPos 0 we use the
            // single-arg form.
            if (startPos > 0L) {
                c.setMediaItem(item, startPos)
            } else {
                c.setMediaItem(item)
            }
            c.prepare()
            // Explicit: do NOT call play(). The user wants the episode
            // surfaced, not auto-resumed.

            // Re-assert the per-podcast default speed. playEpisode does this
            // on every real play, but the cold-start restore path bypassed
            // it — so resuming via the restored mini-player ran at 1.0× until
            // the user manually re-set the speed.
            val speedOverride = withContext(Dispatchers.IO) {
                podcastStateDao.get(playedFrom)?.defaultSpeed
            }
            applyFeedSpeedOverride(c, speedOverride)
        }
    }

    /**
     * The last-started play's (guid, feed): this process's own record when
     * it has started anything, else the persisted one from an earlier
     * process ([com.lofipod.app.data.Settings.lastPlayFeed]); null if none
     * or unreadable.
     */
    private suspend fun lastPlayFeedRecord(): com.lofipod.app.data.PreacherFilter.PlayedFrom? {
        lastPlayFeed.value?.let { return it }
        return withContext(Dispatchers.IO) {
            try {
                com.lofipod.app.data.Settings(context.applicationContext).lastPlayFeed.first()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
    }

    /**
     * The feed [guid] is being played under for a play path that rebuilds
     * the episode from its state row (retry chip, jumps, "Return to"):
     * [com.lofipod.app.data.PreacherFilter.playedFromFeedUrl] over the live
     * item, the last-play record and [stateFeedUrl]. [liveGuid] /
     * [liveFeedUrl] are the loaded item as the caller saw it when the
     * action was taken.
     */
    private suspend fun playedFromFeedUrlFor(
        guid: String,
        liveGuid: String?,
        liveFeedUrl: String?,
        stateFeedUrl: String,
    ): String = com.lofipod.app.data.PreacherFilter.playedFromFeedUrl(
        guid = guid,
        liveGuid = liveGuid,
        liveFeedUrl = liveFeedUrl,
        lastPlay = if (liveGuid == guid && !liveFeedUrl.isNullOrBlank()) null else lastPlayFeedRecord(),
        stateFeedUrl = stateFeedUrl,
    ) ?: stateFeedUrl

    /**
     * Apply a per-podcast default-speed override to the live player,
     * keeping the AudioChainTelemetry mirror in lockstep with the REAL
     * player speed. playbackParameters are player-level and survive
     * setMediaItem, so "no override" must actively reset a stale speed
     * left by the previous feed — resetting only the mirror (the pre-fix
     * behavior) left audio at the stale speed while PerfHint budgeted
     * wall-clock for 1.0×, a budget 2× too generous at 2× real speed →
     * CPU downclock → AudioTrack underrun stalls at exactly the
     * Kabod↔stream transitions out of a speed-overridden feed. The reset
     * is guarded so a player already at 1.0× skips the renderer-resetting
     * setPlaybackSpeed call entirely.
     */
    private fun applyFeedSpeedOverride(c: Player, override: Float?) {
        if (override != null && kotlin.math.abs(override - 1.0f) > 0.001f) {
            // Mirror speed into AudioChainTelemetry too — see setSpeed
            // for rationale (PerfHint target wall-clock budget scaling).
            com.lofipod.app.audio.AudioChainTelemetry.playbackSpeed = override
            c.setPlaybackSpeed(override)
        } else {
            com.lofipod.app.audio.AudioChainTelemetry.playbackSpeed = 1.0f
            if (kotlin.math.abs(c.playbackParameters.speed - 1.0f) > 0.001f) {
                c.setPlaybackSpeed(1.0f)
            }
        }
    }

    /**
     * Full teardown, the mirror of [connect]. Nothing on the process-
     * scoped happy path calls this — the controller deliberately
     * outlives every activity, and the process's death is the real
     * release — but the sequence below remains the correct disposal for
     * any scope that genuinely ends.
     */
    fun release() {
        // Sleep timer dies with the controller; leave the chain at full
        // volume for whatever plays next session.
        cancelSleepTimer()
        AutoplayConfirmBridge.unbind(this)
        // Both removeListener and release wrapped in try/catch. Media3's
        // MediaControllerImplBase.release internally calls ContextImpl.
        // unbindService, which throws IllegalArgumentException ("Service
        // not registered") if the service binding was already torn down
        // (or never completed) — observed as a FATAL EXCEPTION on activity
        // destroy in field logs (LofiPod log 7d4b926806be.txt:9-25). The
        // framework's accounting is screwed at that point but we're
        // tearing down anyway; swallowing the exception is the right
        // call. removeListener gets the same defensive wrap in case a
        // future Media3 update routes it through a similar
        // service-bound path.
        try {
            controller?.removeListener(listener)
        } catch (t: Throwable) {
            android.util.Log.w("LofiPodPlayer", "controller.removeListener threw: ${t.message}")
        }
        try {
            controller?.release()
        } catch (t: Throwable) {
            android.util.Log.w("LofiPodPlayer", "controller.release threw: ${t.message}")
            com.lofipod.app.diagnostics.AppDiagnostics.recordPlayback(
                "controller_release_failed",
                "${t.javaClass.simpleName}: ${t.message ?: "(no message)"}",
            )
        }
        controller = null
        controllerFuture = null
        _pendingReturn.value = null
        pendingPlay = null
        autoplayTimerJob?.cancel()
        autoplayTimerJob = null
        _autoplayTimer.value = null
        pendingAutoDownloadJob?.cancel()
        pendingAutoDownloadJob = null
        pendingAutoDownloadGuid = null
        scope.cancel()
    }

    /** Sticky error from the last [Player.Listener.onPlayerError] call.
     *  Cleared by [pushState] when the player transitions back to a healthy
     *  state (BUFFERING or READY) — error chips disappear automatically once
     *  the user retries successfully. */
    @Volatile private var lastError: String? = null

    /**
     * Full unclipped error string for the diagnostics panel: code name +
     * message + cause class + cause message, no length cap. Mirrors what we
     * log to logcat under tag "LofiPodPlayer". The chip on PlayerScreen still
     * uses [lastError] (clipped for one-line display); this is what the
     * Settings → Audio diagnostics panel surfaces so the user can copy the
     * full failure when reporting bugs. Reset alongside [lastError]. */
    @Volatile private var lastErrorVerbose: String? = null

    /** Snapshot of [lastErrorVerbose] for UI consumption. Read-only. */
    val lastErrorDetails: String? get() = lastErrorVerbose

    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            pushState()
            // Refresh the forward-progress baseline whenever audio actually
            // resumes — a buffering window before this transition wouldn't
            // have advanced position, so without this refresh the stall
            // detector would see "no forward progress for N seconds" the
            // moment playback resumes and could false-positive. The
            // watchdog's lifecycle is owned by [onPlayWhenReadyChanged] so
            // it can keep running ACROSS buffering windows (arm B
            // explicitly handles "playWhenReady=true but state=BUFFERING").
            if (isPlaying) {
                lastForwardProgressPosMs = controller?.currentPosition ?: 0L
                lastForwardProgressAtMs = System.currentTimeMillis()
            } else {
                // Smart resume: remember when (and for which episode) audio
                // stopped. Listener-level so pauses from the notification,
                // Bluetooth, and audio-focus loss count too — not just the
                // in-app pause button.
                pausedAtWallClockMs = System.currentTimeMillis()
                pausedGuid = controller?.currentMediaItem?.mediaId
            }
        }
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            pushState()
            // Watchdog lifecycle tracks user intent (= playWhenReady), not
            // moment-to-moment isPlaying. Otherwise a transient
            // BUFFERING-during-play (which flips isPlaying to false) would
            // kill the watchdog right as arm B should be running.
            if (playWhenReady) startStallWatchdog() else stopStallWatchdog()
        }
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            pushState()
            // Fresh episode, fresh end-wedge ladder.
            endWedgeGuid = null
            endWedgeAttempts = 0
            // Apply per-episode EQ override on transitions. Looked up from the
            // EpisodeStateEntity row each time so a toggle flips immediately on
            // the next item, and re-asserts every time we come back to it.
            mediaItem?.mediaId?.let { applyEqOverrideFor(it) }
        }
        override fun onPlaybackStateChanged(playbackState: Int) {
            // Healthy transition clears the sticky error so the chip goes
            // away once the player recovers.
            if (playbackState == Player.STATE_BUFFERING ||
                playbackState == Player.STATE_READY) {
                lastError = null
                lastErrorVerbose = null
            }
            pushState()
            if (playbackState == Player.STATE_ENDED) {
                handleEpisodeEnded(controller?.currentMediaItem?.mediaId)
            }
        }
        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
            // Always log the full exception to logcat so the user can grab
            // diagnostics with `adb logcat -s LofiPodPlayer:* *:E` when the
            // chip alone isn't enough to figure out what broke.
            android.util.Log.w(
                "LofiPodPlayer",
                "Player error: code=${error.errorCodeName} msg=${error.message} " +
                    "cause=${error.cause?.javaClass?.simpleName}: ${error.cause?.message}",
                error
            )
            // Surface a short, human-readable message. ExoPlayer's
            // PlaybackException.errorCodeName is stable across versions and
            // prints things like "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED" —
            // that's actionable for the user (network) without dragging in
            // a full stack trace. Append the cause's class name when present
            // so opaque codes like FAILED_RUNTIME_CHECK still hint at the
            // actual underlying exception type, and a clipped cause message
            // when present — IllegalArgumentException's message often names
            // the bad input (e.g. "Invalid Uri scheme:" / "Range start is
            // beyond …"), which the class name alone hides.
            val codeName = error.errorCodeName.removePrefix("ERROR_CODE_")
                .replace('_', ' ')
                .lowercase()
                .replaceFirstChar { it.uppercase() }
            val causeName = error.cause?.javaClass?.simpleName
            val causeMsg = error.cause?.message?.takeIf { it.isNotBlank() }
                ?.let { if (it.length > 80) it.substring(0, 77) + "…" else it }
            val tail = when {
                causeName != null && causeMsg != null -> " ($causeName: $causeMsg)"
                causeName != null -> " ($causeName)"
                else -> ""
            }
            lastError = "$codeName$tail"
            // Verbose form for the Settings → Audio diagnostics panel — full
            // cause message (no 80-char clip) so a user reporting a bug can
            // copy the same string we logged under "LofiPodPlayer".
            val fullCauseMsg = error.cause?.message?.takeIf { it.isNotBlank() }
            val verboseTail = when {
                causeName != null && fullCauseMsg != null -> " ($causeName: $fullCauseMsg)"
                causeName != null -> " ($causeName)"
                else -> ""
            }
            lastErrorVerbose = "${error.errorCodeName}: $codeName$verboseTail"
            // YouTube episode: the chip reads the resolver's reason in words
            // (the snackbar follows from onSourceError once the download
            // fallback has declined — see surfaceYouTubeFailure).
            youTubeFailureFor(controller?.currentMediaItem?.localConfiguration?.uri)?.let { f ->
                lastError = f.userMessage
                lastErrorVerbose = "$lastErrorVerbose [youtube ${f.kind}]"
            }
            pushState()
        }
        override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
            // Mirror the live speed into AudioChainTelemetry so the PerfHint
            // bridge gets a speed-adjusted wall-clock target (audioNs / speed).
            // Without this, at 2× the OS gets a deadline twice as generous
            // as reality and downclocks the CPU. Volatile write; audio thread
            // sees it within one buffer.
            com.lofipod.app.audio.AudioChainTelemetry.playbackSpeed =
                playbackParameters.speed
            pushState()
        }
        // The next two fire as the MediaController syncs its state from a
        // running session — without them, reconnecting to a session that's
        // already mid-playback (cold launch case) leaves PlayerState empty
        // because no transition / state-change happens to wake the listener.
        override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) = pushState()
        override fun onTimelineChanged(timeline: Timeline, reason: Int) = pushState()
    }

    /**
     * Re-evaluate the live EQ for the episode at [guid]. There's no global
     * EQ — each podcast owns its own tuning. An episode normally inherits
     * its podcast's EQ; the per-episode "use a one-off EQ" toggle lets a
     * single episode branch off (e.g. a guest-heavy episode where the
     * usual host tuning doesn't fit).
     *
     * Resolution order: `episode_state.eqBandsCsvOverride` →
     * `podcast_state.eqBandsCsvOverride` → FLAT. The first non-null wins.
     *
     * Enable state is purely the master "Audio enhancement" switch — there
     * are no separate disable flags. "Disabling EQ" is just the override
     * toggle on with all bands at 0 dB. Keeping disable as a separate
     * concept was redundant and confused two layers of "off."
     *
     * Called on item transitions, after the user toggles the per-episode
     * override on the EQ screen, and after the user flips the master
     * toggle — three writer sites, single source of truth here so the
     * processor's enabled flag and band state don't get clobbered by the
     * last-wins of competing writers.
     */
    fun applyEqOverrideFor(guid: String) {
        scope.launch {
            val state = withContext(Dispatchers.IO) { dao.get(guid) }
            val feedUrl = state?.feedUrl
            val episodeOverrideCsv = state?.eqBandsCsvOverride
            val podcastState = if (feedUrl != null) {
                withContext(Dispatchers.IO) { podcastStateDao.get(feedUrl) }
            } else null
            val podcastEqCsv = podcastState?.eqBandsCsvOverride

            val settings = com.lofipod.app.data.Settings(context)
            val masterEnabled = settings.audioEnhancementEnabled.first()
            // setEnabled is volatile-safe; no need to bounce back to main.
            PlaybackService.sharedEq.setEnabled(masterEnabled)

            // Episode override branches off the podcast's EQ. Without an
            // override, the podcast's EQ applies. Without a podcast EQ,
            // the chain runs flat — there's no global EQ to fall back on.
            val targetCsv: String? = episodeOverrideCsv ?: podcastEqCsv
            val targetBands = if (targetCsv != null) {
                parseEqBandsCsv(targetCsv) ?: com.lofipod.app.audio.EqPresets.FLAT
            } else {
                com.lofipod.app.audio.EqPresets.FLAT
            }
            PlaybackService.sharedEq.setBands(targetBands)
        }
    }

    /** Parse a CSV of dB band gains into a band list using the standard ISO
     *  centers + Q. Returns null if the CSV count doesn't match the default
     *  band layout (likely a corrupt or truncated string). */
    private fun parseEqBandsCsv(csv: String): List<com.lofipod.app.audio.EqBand>? {
        if (csv.isBlank()) return null
        val gains = csv.split(',').mapNotNull { it.trim().toFloatOrNull() }
        val template = com.lofipod.app.audio.EqPresets.DEFAULT_BANDS
        if (gains.size != template.size) return null
        return template.mapIndexed { i, band -> band.copy(gainDb = gains[i]) }
    }

    private fun pushState() {
        val c = controller ?: return
        // Preserve isStalled across pushState — it's owned by the watchdog
        // (set/cleared on its own timer), not by Media3's player state.
        // Without preservation a routine onIsPlayingChanged after a stall
        // recovery would silently flip isStalled back to its default.
        val item = c.currentMediaItem
        // Pull feedUrl from the MediaMetadata extras bundle written by
        // playEpisode + restoreLastEpisodeIfNeeded. Null when the MediaItem
        // predates the extras-write (legacy session restored against an
        // older binary) — caller handles the null gracefully.
        val feedUrl = item?.mediaMetadata?.extras?.getString(EXTRA_FEED_URL)
        val scheme = item?.localConfiguration?.uri?.scheme?.lowercase()
        _state.update { prev ->
            PlayerState(
                isPlaying = c.isPlaying,
                isReady = c.playbackState == Player.STATE_READY,
                // Buffering counts only when we WANT to play (playWhenReady). A
                // paused player may also pass through BUFFERING but we shouldn't
                // surface a "Buffering…" indicator to the user in that case.
                isBuffering = c.playbackState == Player.STATE_BUFFERING && c.playWhenReady,
                isStalled = prev.isStalled,
                errorMessage = lastError,
                currentTitle = c.mediaMetadata.title?.toString(),
                currentArtist = c.mediaMetadata.artist?.toString(),
                currentArtworkUri = c.mediaMetadata.artworkUri?.toString(),
                currentEpisodeGuid = item?.mediaId,
                currentFeedUrl = feedUrl,
                currentMediaScheme = scheme,
                speed = c.playbackParameters.speed,
                chapters = ChapterBridge.chapters.value
                    ?.takeIf { it.mediaId == item?.mediaId }
                    ?.chapters
                    ?: emptyList()
            )
        }
    }

    /**
     * Play an episode, resuming from its saved position if any. If [forcedStartMs] is
     * provided, that wins over the saved position (used for jump-to-position).
     *
     * Records two kinds of checkpoints:
     *   - When switching from a different outgoing episode: a session_end checkpoint
     *     for the outgoing position (skipped when [forcedStartMs] is set, since the
     *     caller — typically [jumpToPosition] — already recorded a jump_from).
     *   - When the new episode's existing state was last touched > [SESSION_GAP_MS]
     *     ago: a session_end checkpoint at that previous position.
     */
    fun playEpisode(
        ep: Episode,
        podcastTitle: String,
        podcastArt: String?,
        forcedStartMs: Long? = null
    ) {
        // Consume the autoplay-detection flag UNCONDITIONALLY at entry,
        // before the controller-null check. Otherwise a bailed-to-pendingPlay
        // call would leave the flag set for the next playEpisode invocation,
        // which would then arm the autoplay-confirmation timer for a play the
        // user perceives as manual (the "spurious autoplay-style beep on cold
        // playback start" symptom). The flag travels into PendingPlay so the
        // drain in connect() can restore it for the replayed call.
        val wasAutoplay = lastPlayWasAutoplay
        lastPlayWasAutoplay = false

        val c = controller
        if (c == null) {
            // Controller still building — queue and bail. The drain in
            // [connect]'s listener replays this call once we're live, with
            // the autoplay flag re-asserted from the captured snapshot.
            pendingPlay = PendingPlay(ep, podcastTitle, podcastArt, forcedStartMs, wasAutoplay)
            return
        }
        // Any previous timer is for a different episode and must be torn down:
        // the body uses guid identity to decide whether to pause, but the
        // StateFlow still drives a stale countdown UI until cleared explicitly.
        autoplayTimerJob?.cancel()
        autoplayTimerJob = null
        _autoplayTimer.value = null

        // Housekeeping: prune any auto-downloads from PRIOR episodes whose
        // playback finished and whose 1-hour TTL has elapsed. Runs on every
        // track change so old auto-downloads don't accumulate even in long
        // sessions where connect() doesn't re-fire. Never the episode being
        // started — a replay of a finished episode (or a resume past the
        // idle TTL) used to delete its own file right here.
        sweepExpiredAutoDownloads(protectGuid = ep.guid)

        // Diagnostics breadcrumb. Logged BEFORE the suspending scope below so
        // even if the IO work stalls (e.g., DB busy on a slow device) the
        // event is already in the ring buffer. Outgoing guid is captured
        // synchronously on the main thread for the same reason.
        val outgoingForLog = c.currentMediaItem?.mediaId
        com.lofipod.app.diagnostics.AppDiagnostics.recordPlayback(
            "track_change",
            "from=${outgoingForLog ?: "(none)"} to=${ep.guid} " +
                "auto=$wasAutoplay feed=${ep.feedUrl}",
        )
        // Starting an episode is the most deliberate action there is: the
        // parked-finished guard (car / Bluetooth PLAY at a finished end)
        // stands down. Snapshot first — a parked outgoing item is a
        // finished episode sitting at its end, and its row must not be
        // rewritten on the way out (below).
        val outgoingWasParked = AutoplayConfirmBridge.isParkedFinished(outgoingForLog)
        AutoplayConfirmBridge.clearParkedFinished()
        // Played-from record (spec A1): which feed this guid is being
        // played FROM, for the cold-start restore and the rebuild-from-
        // state play paths. episode_state.feedUrl is left alone on purpose
        // (feed lists, auto-archive and Metrics group on it).
        if (ep.guid.isNotEmpty() && ep.feedUrl.isNotEmpty()) {
            lastPlayFeed.value = com.lofipod.app.data.PreacherFilter.PlayedFrom(ep.guid, ep.feedUrl)
        }
        scope.launch {
            // 1. Outgoing item: persist position + (optionally) record session_end checkpoint.
            val outgoingId = c.currentMediaItem?.mediaId
            if (outgoingId != null && outgoingId != ep.guid) {
                val pos = c.currentPosition
                val dur = c.duration.takeIf { it > 0 } ?: 0L
                withContext(Dispatchers.IO) {
                    // Parked finished outgoing item: its end was already
                    // persisted (service saveEnded / forceEpisodeEnd / the
                    // restore never moved it), and the live playhead of a
                    // parked item is not a listening position — a restored
                    // finished row sits at dur - 1.5 s, and writing that
                    // back would move the resume point and stamp a session
                    // checkpoint for audio nobody heard. Skip both.
                    val outgoing = if (outgoingWasParked) null else dao.get(outgoingId)
                    if (outgoing != null) {
                        // Same duration-preserving rule as the service's
                        // saveCurrent: a TIME_UNSET duration read (mapped to
                        // 0 above) must not clobber a known durationMs — the
                        // derived "played" predicate needs durationMs > 0,
                        // so one zero write would un-mark a completed
                        // episode.
                        dao.updatePosition(
                            outgoingId,
                            pos,
                            if (dur > 0) dur else outgoing.durationMs,
                            System.currentTimeMillis(),
                            0L,
                        )
                    }
                    if (forcedStartMs == null && pos > 0 && !outgoingWasParked) {
                        checkpointDao.insert(
                            PlaybackCheckpointEntity(
                                guid = outgoingId,
                                positionMs = pos,
                                recordedAt = System.currentTimeMillis(),
                                reason = REASON_SESSION_END
                            )
                        )
                        checkpointDao.pruneToCount(CHECKPOINT_CAP)
                    }
                }
                // The user has moved on from `outgoingId`. If it was
                // scheduled for auto-download, fire the actual addDownload
                // now — by this point the SimpleCache has been filling
                // from the streaming session, so DownloadManager's worker
                // sees the cached spans and completes near-instantly
                // without re-fetching from HTTP.
                fireDeferredAutoDownload(outgoingId)
            }

            // 2. New item: ensure row exists, possibly snapshot a stale session, return start pos.
            val savedPos = withContext(Dispatchers.IO) {
                val existing = dao.get(ep.guid)
                if (existing == null) {
                    // INSERT OR IGNORE, not REPLACE: between the get above
                    // and this insert another writer (an Episodes-row heart
                    // or archive tap, a mark-played) may have created the
                    // row; REPLACE would wipe what it just wrote.
                    dao.insertIfAbsent(
                        EpisodeStateEntity(
                            guid = ep.guid,
                            feedUrl = ep.feedUrl,
                            title = ep.title,
                            audioUrl = ep.audioUrl,
                            artworkUrl = ep.episodeArtworkUrl ?: podcastArt
                        )
                    )
                    0L
                } else {
                    val gap = System.currentTimeMillis() - existing.lastPlayedMillis
                    if (forcedStartMs == null && gap > SESSION_GAP_MS && existing.positionMs > 0) {
                        checkpointDao.insert(
                            PlaybackCheckpointEntity(
                                guid = ep.guid,
                                positionMs = existing.positionMs,
                                recordedAt = existing.lastPlayedMillis,
                                reason = REASON_SESSION_END
                            )
                        )
                        checkpointDao.pruneToCount(CHECKPOINT_CAP)
                    }
                    // Finished (durable completedAt) -> a tap on it is a
                    // deliberate replay: start at 0 — unless a replay is
                    // already under way ([isReplayInProgress]: the row was
                    // re-listened past its completion and left mid-way),
                    // which resumes like any unfinished episode instead of
                    // throwing the re-listen position away. Otherwise resume
                    // at the saved playhead. The furthest-reached mark never
                    // moves the playhead by itself — it is offered as the
                    // "Return to" chip instead.
                    val base =
                        if (existing.completedAt > 0 && !isReplayInProgress(existing)) 0L
                        else existing.positionMs
                    // Smart resume across sessions: the same back-step curve
                    // the in-session resume uses, keyed off how long ago the
                    // position was last saved. forcedStartMs jumps (notes,
                    // checkpoints) bypass this via the `?:` below — a jump
                    // target is exact by definition.
                    if (base > 0 && smartResumeEnabled && existing.lastPlayedMillis > 0) {
                        val awayMs = System.currentTimeMillis() - existing.lastPlayedMillis
                        (base - smartResumeBackStepMs(awayMs)).coerceAtLeast(0L)
                    } else base
                }
            }

            val startPos = forcedStartMs ?: savedPos

            val art = ep.episodeArtworkUrl ?: podcastArt
            // Prefer a downloaded local file when one exists. The new
            // OkHttp-based downloader (v0.6.9) writes completed episodes
            // to filesDir/episode_audio/<sha256(guid)>.bin; pointing the
            // MediaItem at file://that path makes ExoPlayer use a
            // FileDataSource, skipping HTTP entirely for offline playback.
            val app = context.applicationContext as LofiPodApp
            val localFile = app.downloadsApi.completedFile(ep.guid)
            val playUri = if (localFile != null) {
                android.net.Uri.fromFile(localFile)
            } else {
                // Saved states and queue snapshots can predate a rewrite rule.
                android.net.Uri.parse(com.lofipod.app.data.AudioUrlFixups.fix(ep.audioUrl))
            }
            val item = MediaItem.Builder()
                .setMediaId(ep.guid)
                .setUri(playUri)
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle(ep.title)
                        .setArtist(podcastTitle)
                        .setArtworkUri(art?.let { android.net.Uri.parse(it) })
                        // Carry feedUrl + scheme through extras so pushState
                        // can populate PlayerState without a per-recomposition
                        // DB lookup. Used by MainActivity's feed-aware back-
                        // from-Player nav (v0.10.12+) and by the diagnostics
                        // surface to render "playing local vs remote."
                        .setExtras(android.os.Bundle().apply {
                            putString(EXTRA_FEED_URL, ep.feedUrl)
                        })
                        .build()
                )
                .build()
            // setMediaItem(item, startPos) bundles a seek into the load,
            // which on Media3 1.4.x can race with prepare on the very first
            // play after a cold service start (FAILED_RUNTIME_CHECK from
            // inside ExoPlayer). When startPos is 0 there's nothing to seek
            // to, so use the no-position overload — it skips the implicit
            // seek entirely. Resume-from-saved-position (startPos > 0) keeps
            // the bundled form, which is the path that's been stable.
            //
            // Stand the parked-finished guard down AGAIN, immediately
            // before the load with no suspension in between. The entry-time
            // clear above can be overtaken while this coroutine sits in its
            // IO hops: the cold-start restore may park this very guid and
            // load it, and a same-id setMediaItem keeps the flag — so this
            // deliberate play would run with parked set (no position saves,
            // its end read as a repeat and never advancing). Clearing here
            // wins in either ordering.
            AutoplayConfirmBridge.clearParkedFinished()
            if (startPos > 0L) {
                c.setMediaItem(item, startPos)
            } else {
                c.setMediaItem(item)
            }
            c.prepare()
            c.play()

            // Per-podcast default speed override (if set) is applied AFTER
            // play() — between prepare() and play(), the suspending DB read
            // was creating a window where audio would briefly start then
            // stop ("Play → Pause → Resume" instantly). Doing the lookup
            // here, post-play, means the user hears at most a fraction of a
            // second of 1.0x audio before Sonic picks up the override at
            // the next buffer boundary. The skip-the-1.0x-fallback path
            // also avoids any unnecessary setPlaybackSpeed call (which
            // resets renderer state in some cases).
            val speedOverride = withContext(Dispatchers.IO) {
                podcastStateDao.get(ep.feedUrl)?.defaultSpeed
            }
            applyFeedSpeedOverride(c, speedOverride)

            // Mark this feed as "seen" — kills the new-episodes badge in Catalog
            // for this feed. A play the USER chose is the strongest signal
            // that they're current with the channel. Autoplay / queue
            // advances (wasAutoplay) don't stamp (v0.11.6): an overnight
            // feed walk would otherwise clear the badge of episodes that
            // arrived while nobody was looking at the list.
            if (!wasAutoplay) {
                withContext(Dispatchers.IO) {
                    val app = context.applicationContext as LofiPodApp
                    app.db.feedVisitDao().upsert(
                        FeedVisitEntity(ep.feedUrl, System.currentTimeMillis())
                    )
                }
            }

            // Auto-download. Fires immediately so the currently-playing
            // episode lands offline regardless of whether the user ever
            // transitions to another track. Backed by the new OkHttp
            // downloader (v0.6.9 rewrite) — no Media3 download manager,
            // no shared SimpleCache, no listener that doesn't fire on
            // progress. Just a plain HTTP fetch into filesDir/episode_audio/.
            // A prior FAILED state is treated as "needs start" so a replay
            // naturally retries the offline copy.
            //
            // Race: the in-memory `byId` map is hydrated asynchronously at
            // app launch (LofiPodDownloader.init { cleanupScope.launch {
            // hydrate() } }). A fast-play on cold start can see
            // `byId.value[guid] == null` even though the DAO row exists and
            // the file is fully downloaded. Re-firing start() in that window
            // wastes work AND emits a COMPLETED transition on byId, which
            // [observeDownloadCompletion] interprets as "download just
            // finished, mid-playback handoff!" — firing the handoff cue
            // beeps and a setMediaItem swap right at the moment audio
            // finally starts. Use completedFile() (DAO-fallback aware) as
            // the authoritative check.
            val existingFile = app.downloadsApi.completedFile(ep.guid)
            val existingDl = app.downloadsApi.byId.value[ep.guid]
            val needsStart = existingFile == null && (
                existingDl == null ||
                    existingDl.state == com.lofipod.app.data.LofiDownload.State.FAILED
                )
            if (needsStart) {
                withContext(Dispatchers.IO) {
                    autoDownloadDao.upsert(
                        com.lofipod.app.data.db.AutoDownloadEntity(
                            guid = ep.guid,
                            createdAt = System.currentTimeMillis(),
                        )
                    )
                }
                // Auto-download scheduling.
                //
                // v0.10.12's first attempt deferred the download entirely
                // when the screen was off + autoplay-induced, on the
                // theory that opening a second HTTP socket to the same CDN
                // while the player's streaming socket was still ramping up
                // was triggering the screen-off 3-5s BUFFERING<->READY
                // oscillation. That logic worked for the oscillation BUT
                // had a worse failure mode: the deferred fire only ran on
                // the next track change or STATE_ENDED, which on a
                // 30-minute episode meant the user finished listening
                // without ever having the episode offline. The point of
                // auto-download (offline if I want to scrub or re-listen)
                // was defeated.
                //
                // v0.10.14 fix: keep the inline start for manual user-tap
                // plays. For autoplay-induced plays, schedule the start
                // for AUTOPLAY_DOWNLOAD_DELAY_MS later — long enough that
                // the player's streaming buffer has filled and the audio
                // chain has settled past the initial-buffer DSP cost
                // spike, short enough that a typical podcast episode
                // completes its download well before the user finishes
                // listening.
                //
                // The schedule is cancel-and-replace per controller —
                // a fast skip-next reassigns pendingAutoDownloadJob to
                // the new episode and cancels the prior. The previous
                // episode's auto_download row still exists and will be
                // picked up by fireDeferredAutoDownload(outgoingId) on
                // the next transition or by fireDeferredAutoDownloadOrphans
                // on next connect.
                if (wasAutoplay) {
                    pendingAutoDownloadJob?.cancel()
                    val targetGuid = ep.guid
                    pendingAutoDownloadGuid = targetGuid
                    pendingAutoDownloadJob = scope.launch {
                        delay(AUTOPLAY_DOWNLOAD_DELAY_MS)
                        // Bail if a newer playEpisode replaced us.
                        if (pendingAutoDownloadGuid != targetGuid) return@launch
                        pendingAutoDownloadGuid = null
                        pendingAutoDownloadJob = null
                        // Re-check at fire time — user may have manually
                        // started or completed the download in the
                        // interim, or removed it.
                        val current = app.downloadsApi.byId.value[targetGuid]
                        val needsStartNow = current == null ||
                            current.state == com.lofipod.app.data.LofiDownload.State.FAILED
                        if (!needsStartNow) {
                            com.lofipod.app.diagnostics.AppDiagnostics.recordPlayback(
                                "auto_download_delayed_skip",
                                "guid=$targetGuid state=${current?.state} (already in flight, no-op)",
                            )
                            return@launch
                        }
                        com.lofipod.app.diagnostics.AppDiagnostics.recordPlayback(
                            "auto_download_delayed_fire",
                            "guid=$targetGuid after ${AUTOPLAY_DOWNLOAD_DELAY_MS / 1000}s settle",
                        )
                        app.downloadsApi.start(ep, auto = true)
                    }
                } else {
                    // Manual user-tap play. No delay — the user explicitly
                    // initiated playback and (if auto-download is the
                    // default for this episode) expects download to start
                    // immediately. The initial-buffer contention isn't
                    // a concern here because the user is interacting
                    // with the device. Still an AUTOMATIC download (the
                    // user tapped play, not download): auto = true lets a
                    // YouTube episode stand down while YouTube is failing.
                    app.downloadsApi.start(ep, auto = true)
                }
            } else {
                // Existing download: only renew the auto clock if it WAS
                // already auto. A manually-downloaded episode (no
                // auto_download row) stays manual; we don't silently
                // convert it to auto-with-expiry on replay.
                withContext(Dispatchers.IO) {
                    if (autoDownloadDao.get(ep.guid) != null) {
                        autoDownloadDao.upsert(
                            com.lofipod.app.data.db.AutoDownloadEntity(
                                guid = ep.guid,
                                createdAt = System.currentTimeMillis(),
                            )
                        )
                    }
                }
            }

            // Autoplay confirmation window: if this play was triggered by
            // advanceToNextInQueue (queue-next or feed-next), arm the 3:10
            // confirmation timer. The user must confirm continuation by
            // tapping the morphed play button or pressing play/pause on a
            // BT/vehicle transport — otherwise we auto-pause to avoid
            // unattended indefinite playback. Suppressed while a sleep
            // timer is armed: beeping "are you awake?" at someone who has
            // deliberately scheduled sleep is redundant and hostile.
            if (wasAutoplay && _sleepTimer.value == null) {
                maybeStartAutoplayTimer(ep.guid)
            }
        }
    }

    /**
     * Start a download for [guid] using the audioUrl + feedUrl persisted in
     * the episode_state row. Intended for the live-mode download button on
     * PlayerScreen — the screen has the guid but not the full Episode,
     * since the live state is driven off the MediaController. No-op if no
     * row exists yet (shouldn't happen for an episode that's currently
     * playing — playEpisode upserts the row before setMediaItem).
     */
    fun startDownloadForCurrent(guid: String) {
        val app = context.applicationContext as LofiPodApp
        scope.launch {
            val ep = episodeFromState(guid) ?: return@launch
            app.downloadsApi.start(ep)
            // Manual trigger — clear any prior auto-download flag so the
            // 1-hour-after-finished sweep won't expire this download.
            withContext(Dispatchers.IO) {
                autoDownloadDao.delete(guid)
            }
        }
    }

    /**
     * Fire the deferred DownloadManager add for [guid] if and only if:
     *   - The episode has an `auto_download` row (= it was scheduled by
     *     a prior playEpisode call but the manager add was deferred).
     *   - There's no existing Download for the episode yet (= we
     *     haven't already promoted it).
     *
     * Called from playEpisode's outgoing-item block (track change) and
     * from the player listener's STATE_ENDED branch (natural end). By
     * then the SimpleCache has been populated by ExoPlayer's
     * CacheDataSource as it streamed, so DownloadManager's worker sees
     * the cached spans and completes near-instantly — no second HTTP
     * fetch competing with the stream.
     *
     * Suspending so it can be called from a coroutine; safe to invoke
     * even when the inputs are stale (no-ops gracefully).
     *
     * **The expiration clock moves only for a fresh start.** Touching
     * `auto_download.createdAt` after every call made a download that
     * keeps failing immortal: the launch orphan sweep re-fires every
     * FAILED auto row, and the 32 h unfinished TTL is measured from
     * max(createdAt, lastPlayed), so a refused YouTube sermon was retried
     * on every launch forever. Now the clock is touched at start only when
     * start() actually launched a job AND there was no earlier attempt (no
     * entry, no row) — the normal deferred path for an episode whose
     * download hadn't started yet. A retry of a FAILED (or interrupted)
     * download touches it only if that retry completes; one that fails
     * again, stands down, or is turned away by the YouTube health check
     * leaves the clock alone, so such rows age out through
     * [sweepExpiredAutoDownloads]. A YouTube start, fresh or not, also
     * touches it only on completion: its job can still stand down once it
     * holds a download slot, and leaves no row to mark it as tried.
     */
    private suspend fun fireDeferredAutoDownload(guid: String) {
        withContext(Dispatchers.IO) { autoDownloadDao.get(guid) } ?: return
        val app = context.applicationContext as LofiPodApp
        // With the v0.6.9 OkHttp downloader, every play fires start() inline.
        // The deferred helpers only fire if no acceptable state already
        // exists — i.e. the row is FAILED or absent. Don't re-trigger a
        // currently-running or completed download.
        val existing = app.downloadsApi.byId.value[guid]
        if (existing != null) {
            val s = existing.state
            if (s == com.lofipod.app.data.LofiDownload.State.QUEUED ||
                s == com.lofipod.app.data.LofiDownload.State.DOWNLOADING ||
                s == com.lofipod.app.data.LofiDownload.State.COMPLETED
            ) return
        }
        val ep = withContext(Dispatchers.IO) { episodeFromState(guid) } ?: return
        // An earlier attempt exists: FAILED in memory, or — the map not
        // hydrated yet — a row hydrate would turn into FAILED.
        val isRetry = existing?.state == com.lofipod.app.data.LofiDownload.State.FAILED ||
            (existing == null && withContext(Dispatchers.IO) {
                app.db.lofiDownloadDao().get(guid)?.state.let { state ->
                    state == com.lofipod.app.data.LofiDownload.State.FAILED.ordinal ||
                        state == com.lofipod.app.data.LofiDownload.State.QUEUED.ordinal ||
                        state == com.lofipod.app.data.LofiDownload.State.DOWNLOADING.ordinal
                }
            })
        val launched = app.downloadsApi.start(ep, auto = true)
        if (!launched) return
        // An automatic YouTube start can still stand down after it gets its
        // download slot (health re-check) and then leaves no row, so the next
        // launch would see it as fresh again: it too moves the clock only by
        // producing the file, letting refused orphans age out.
        if (isRetry || com.lofipod.app.youtube.YtUri.isYouTube(ep.audioUrl)) {
            // A retry moves the clock only by producing the file (an
            // interrupted podcast download finished on the next launch then
            // keeps its full TTL from when it became playable offline). A
            // retry that fails again, or stands down, leaves it alone.
            // Watched off this coroutine: the orphan sweep calls this
            // function in a loop.
            scope.launch {
                val outcome = app.downloadsApi.byId.first { m ->
                    val s = m[guid]?.state
                    s == null ||
                        s == com.lofipod.app.data.LofiDownload.State.COMPLETED ||
                        s == com.lofipod.app.data.LofiDownload.State.FAILED
                }[guid]?.state
                if (outcome != com.lofipod.app.data.LofiDownload.State.COMPLETED) return@launch
                withContext(Dispatchers.IO) {
                    // Only while still an auto-download: a manual tap in the
                    // meantime deleted the row, and must stay without expiry.
                    if (autoDownloadDao.get(guid) != null) {
                        autoDownloadDao.upsert(
                            com.lofipod.app.data.db.AutoDownloadEntity(
                                guid = guid,
                                createdAt = System.currentTimeMillis(),
                            )
                        )
                    }
                }
            }
            return
        }
        // Fresh start: keep the expiration clock fresh, as before.
        withContext(Dispatchers.IO) {
            autoDownloadDao.upsert(
                com.lofipod.app.data.db.AutoDownloadEntity(
                    guid = guid,
                    createdAt = System.currentTimeMillis(),
                )
            )
        }
    }

    /**
     * Sweep `auto_download` rows that don't yet have a corresponding
     * Download object — these are deferred auto-downloads from prior
     * sessions where the user closed the app before transitioning
     * away from the episode. Fires the manager add for each so the
     * user's offline copy gets created in the background.
     *
     * Cheap: a single DAO query + a few `app.downloadsApi.byId.value`
     * lookups. Runs on connect() after the warmup completes.
     *
     * Runs once per cold process start in practice, and queues every
     * orphan at once. For YouTube orphans that is safe only because the
     * downloader re-checks YouTube health when each job gets its download
     * slot (a breaker that trips on the 3rd refused video stops the rest),
     * and because that health is persisted, so a new process starts out
     * already turning away what the last one found refused.
     */
    private fun fireDeferredAutoDownloadOrphans() {
        scope.launch {
            val app = context.applicationContext as LofiPodApp
            val rows = withContext(Dispatchers.IO) {
                // Walk all auto_download rows. "Orphan" = no LofiDownload
                // entry, OR the entry is in FAILED state (e.g. revived
                // from a prior interrupted session — see hydrate()). The
                // finished + unfinished sweeps together cover every row
                // at MAX_VALUE cutoff (mutually exclusive predicates).
                val all = (
                    autoDownloadDao.expiringFinishedGuids(Long.MAX_VALUE) +
                        autoDownloadDao.expiringUnfinishedGuids(Long.MAX_VALUE)
                    ).distinct()
                all.filter { guid ->
                    val existing = app.downloadsApi.byId.value[guid]
                    existing == null ||
                        existing.state == com.lofipod.app.data.LofiDownload.State.FAILED
                }
            }
            for (guid in rows) {
                fireDeferredAutoDownload(guid)
            }
        }
    }

    /**
     * Sweep auto-downloaded episodes that should expire. Two rules:
     *
     *   1. **Finished + idle 1 h**: episode played to completion AND
     *      `lastPlayedMillis` older than 1 hour. The user is done with
     *      it; reclaim the disk.
     *   2. **Unfinished + idle 32 h**: episode wasn't played to
     *      completion AND `max(autoDownloadCreatedAt, lastPlayedMillis)`
     *      older than 32 hours. The user lost interest; reclaim the
     *      disk. Catches both never-started and started-but-abandoned
     *      cases via the max() clock.
     *
     * Called from [connect] (catches stragglers from prior sessions)
     * and from [playEpisode] (housekeeping on every track switch).
     *
     * Intentionally narrow: only auto-downloads (= rows in `auto_download`)
     * are eligible. User-triggered downloads (no row) are kept until the
     * user manually removes them.
     *
     * **Never the episode in play (v0.11.6).** Both TTLs are measured from
     * `lastPlayedMillis`, which is stale at the exact moment an old episode
     * comes back: replaying a finished one (> 1 h ago) or resuming an
     * unfinished one after a day and a half makes it "expired" right as
     * [playEpisode] — which runs this sweep — starts it. The sweep then
     * deleted the file the new MediaItem was built on (or about to be
     * built on), and playback fell back to the stream at start: one of the
     * ways a download "didn't hold". Spared, checked at deletion time
     * (after the IO hop, so the freshest player state counts):
     *   - [protectGuid] — the episode [playEpisode] is starting;
     *   - the controller's current item and any queued [pendingPlay];
     *   - the most-recently-played row — what the cold-start restore is
     *     about to surface when this runs from [connect].
     * A spared row keeps its auto_download row (and TTL clock); it becomes
     * eligible again once the user has moved on to something else.
     */
    private var lastSweepSparedGuid: String? = null

    private fun sweepExpiredAutoDownloads(protectGuid: String? = null) {
        scope.launch {
            val now = System.currentTimeMillis()
            val finishedCutoff = now - AUTO_DOWNLOAD_FINISHED_TTL_MS
            val unfinishedCutoff = now - AUTO_DOWNLOAD_UNFINISHED_TTL_MS
            val (guids, mostRecent) = withContext(Dispatchers.IO) {
                val finished = autoDownloadDao.expiringFinishedGuids(finishedCutoff)
                val unfinished = autoDownloadDao.expiringUnfinishedGuids(unfinishedCutoff)
                // De-dupe in case both queries somehow returned the same
                // guid (shouldn't — finished vs not-finished are mutually
                // exclusive — but cheap insurance).
                val expiring = (finished + unfinished).distinct()
                expiring to (if (expiring.isEmpty()) null else dao.mostRecentlyPlayed()?.guid)
            }
            if (guids.isEmpty()) return@launch
            val spared = buildSet {
                protectGuid?.let { add(it) }
                controller?.currentMediaItem?.mediaId?.let { add(it) }
                pendingPlay?.ep?.guid?.let { add(it) }
                mostRecent?.let { add(it) }
            }
            val app = context.applicationContext as LofiPodApp
            val have = app.downloadsApi.byId.value.keys
            for (g in guids) {
                if (g in spared) {
                    // Once per guid, not once per sweep — the most recent
                    // episode can stay "expired" across many track changes.
                    if (g != lastSweepSparedGuid) {
                        lastSweepSparedGuid = g
                        com.lofipod.app.diagnostics.AppDiagnostics.recordPlayback(
                            "auto_download_sweep_spared",
                            "guid=$g expired but is the current / starting / most recent episode",
                        )
                    }
                    continue
                }
                if (g in have) {
                    app.downloadsApi.remove(g)
                }
                withContext(Dispatchers.IO) {
                    autoDownloadDao.delete(g)
                }
            }
        }
    }

    /**
     * Retry the currently-loaded episode by re-running the full
     * setMediaItem/prepare/play cycle through [playEpisode], reconstructing
     * the Episode from episode_state. Stronger than togglePlay's plain
     * prepare()+play() — any in-memory player state that was confused by
     * the original failure gets reset along with a fresh MediaItem. Used by
     * the error chip's tap-to-retry on PlayerScreen.
     *
     * If the underlying issue is the source URL itself (the feed published
     * a bad URL), the retry will surface the same error — that's correct
     * behavior, the retry isn't a magic wand. The user gets one extra
     * attempt against a transient codec / sink / decoder hiccup.
     */
    fun retryCurrentEpisode() {
        val c = controller ?: return
        val item = c.currentMediaItem ?: return
        val guid = item.mediaId
        // The feed the failing item is being played FROM (its extra), not
        // the state row's: a cross-listed sermon (spec A1) retried from
        // the pack must stay a pack part, and vice versa.
        val liveFeed = item.mediaMetadata.extras?.getString(EXTRA_FEED_URL)
        val liveArtist = item.mediaMetadata.artist?.toString()
        scope.launch {
            val fromState = episodeFromState(guid) ?: return@launch
            val feed = playedFromFeedUrlFor(guid, guid, liveFeed, fromState.feedUrl)
            val ep = if (feed == fromState.feedUrl) fromState else fromState.copy(feedUrl = feed)
            val title = podcastTitleFor(feed).ifEmpty { liveArtist.orEmpty() }
            playEpisode(ep, podcastTitle = title, podcastArt = ep.episodeArtworkUrl)
        }
    }

    /**
     * Best-effort podcast display title for [feedUrl]: live cache first,
     * then the hardcoded sources list. Several reconstruct-from-state play
     * paths (retry chip, note/history jumps, canon advance) used to pass
     * "" here, which blanked the artist line in the player + media
     * notification after those flows. Empty string only when truly unknown.
     */
    private fun podcastTitleFor(feedUrl: String?): String {
        if (feedUrl.isNullOrBlank()) return ""
        val app = context.applicationContext as LofiPodApp
        return app.repo.cached(feedUrl)?.title
            ?: com.lofipod.app.data.Sources.displayNameOf(feedUrl)
            ?: ""
    }

    /**
     * Reconstruct an [Episode] from a persisted [EpisodeStateEntity]. Used
     * by the live-mode download button and the retry chip — both have the
     * guid but not the full Episode (the live MediaController state has the
     * mediaId but not the audioUrl/feedUrl). Returns null if no row yet.
     */
    private suspend fun episodeFromState(guid: String): Episode? {
        val state = withContext(Dispatchers.IO) { dao.get(guid) } ?: return null
        return Episode(
            guid = state.guid,
            feedUrl = state.feedUrl,
            title = state.title,
            description = null,
            pubDateMillis = null,
            audioUrl = state.audioUrl,
            audioMimeType = null,
            durationSeconds = null,
            episodeArtworkUrl = state.artworkUrl
        )
    }

    /**
     * Smart play/pause toggle. Plain `c.play()` is a no-op when the player
     * is in STATE_IDLE (no prepare yet) or STATE_ENDED (cursor parked at
     * end-of-stream) — that's the "tap Play, nothing happens" symptom.
     * Handle those explicitly:
     *   - IDLE   → re-prepare, then play (recovers from a failed initial
     *              prepare or a release-but-don't-clear cycle).
     *   - ENDED  → seek to 0, then play (replays the same episode from
     *              the start; matches what every other media player does
     *              when you tap Play on a finished item).
     *   - else   → standard pause/play toggle.
     *
     * **Snackbar feedback contract**: any path that doesn't actually
     * advance the player's visible state (controller not bound yet, no
     * MediaItem loaded, already buffering) emits a one-shot message via
     * [transientMessages]. The UI surfaces those as snackbars so the play
     * button never feels like a silent no-op. The buffering ring around
     * the play button is the primary "I see your tap" signal; the
     * snackbar is the second signal for cases where the ring isn't
     * obviously connected to the user's action.
     */
    /**
     * Hard-stop playback and unload the session. For when the thing being
     * played is removed out from under the player — a device file taken
     * off the list would otherwise keep playing, because the ExoPlayer
     * source holds its own open descriptor and neither the DataStore list
     * edit nor the released URI grant reaches it. Routes through [pause]
     * first so both timers (sleep + autoplay-confirm) tear down exactly
     * like an explicit pause, then stops and clears the media items so
     * the session reads as empty: currentEpisodeGuid nulls out and the
     * mini-player hides.
     */
    fun stopAndClear() {
        val c = controller ?: return
        pause()
        c.stop()
        c.clearMediaItems()
    }

    fun togglePlay() {
        val c = controller ?: run {
            _transientMessages.tryEmit("Player isn't connected yet — try again in a moment.")
            return
        }
        // Autoplay-confirmation window: a tap while the countdown is
        // VISIBLY running (post-first-beep — the button is morphed into
        // the countdown ring specifically to invite this tap) means
        // "confirm continuation" — cancel the timer, do NOT toggle to
        // pause; pausing then takes a second tap after the morph reverts.
        // Before the first beep the button still looks like a plain pause
        // control, so it must ACT like one — see the gate's doc for the
        // pressing-pause-made-it-play-longer failure this fixes.
        if (shouldConsumePlayPauseAsAutoplayConfirm()) {
            confirmAutoplayContinuation()
            return
        }
        // An in-app play tap is deliberate: a finished episode parked at
        // its end is no longer guarded against external PLAYs (it replays
        // below). A pause tap leaves the guard as it is.
        val wasParkedFinished =
            AutoplayConfirmBridge.isParkedFinished(c.currentMediaItem?.mediaId)
        if (!c.isPlaying) AutoplayConfirmBridge.clearParkedFinished()
        // A FINISHED episode parked at its end — natural ENDED, the
        // end-wedge ladder's forced end (arm E, which leaves the player
        // short of a true ENDED on devices whose pipeline never delivers
        // end-of-stream), or a cold-start restore (dur - 1.5 s): a play tap
        // means "replay from the top", whatever state the player is in.
        // The parked flag ALONE decides: every seek that lands away from
        // the end clears it (in-app wrappers and the service's
        // discontinuity hook alike), so it already means "at the finished
        // end". The old near-end branch also demanded READY and
        // position >= liveDuration - END_PROXIMITY_MS; a restore still
        // BUFFERING / IDLE after an offline prepare failure, or a restored
        // copy longer than the stored duration (per-request ad stitching,
        // the file vs the stream), fell through to a plain play() of the
        // tail — and because the flag was already cleared, that end counted
        // as a NEW completion and autoplayed the next episode instead.
        // Gated on the flag, not on position alone: an UNFINISHED episode
        // paused a breath before its end must play out its last seconds
        // (and complete), not restart from 0.
        if (wasParkedFinished && !c.isPlaying && c.currentMediaItem != null) {
            if (c.playbackState == Player.STATE_IDLE) c.prepare()
            c.seekTo(0)
            c.play()
            return
        }
        when {
            // Route through the pause() wrapper so an explicit pause tears
            // down BOTH timers (autoplay-confirm + sleep). The bare
            // c.pause() this used to be silently left a sleep timer
            // counting wall-clock through the pause — it would then fade
            // and "fire" against a paused chain, and a resume in the final
            // window came back near-silent.
            c.isPlaying -> pause()
            c.playbackState == Player.STATE_IDLE -> {
                if (c.currentMediaItem == null) {
                    _transientMessages.tryEmit("No episode loaded — pick one from the catalog.")
                    return
                }
                c.prepare()
                c.play()
            }
            c.playbackState == Player.STATE_ENDED -> {
                c.seekTo(0)
                c.play()
            }
            // (A parked finished item never gets here — it replays from 0
            // in the branch above the `when`.)
            c.playbackState == Player.STATE_BUFFERING -> {
                // Player is already trying. Tapping play again won't
                // accelerate buffering; surface a message so the user
                // knows we heard them and what's happening.
                _transientMessages.tryEmit(
                    "Buffering — waiting on the network. Far seek + slow connection takes a bit."
                )
                c.play()  // keeps playWhenReady=true; harmless in BUFFERING.
            }
            else -> {
                applySmartResumeBackStep(c)
                c.play()
            }
        }
    }

    /**
     * What [onMarkedUnplayed] did to the live player — enough for the bulk
     * Undo ([undoMarkedUnplayed]) to put it back where it was.
     */
    class UnplayedRewind internal constructor(
        internal val guid: String,
        internal val fromPositionMs: Long,
        internal val wasParked: Boolean,
    )

    /**
     * Mark as unplayed just ran on [guid] (single row or bulk; the caller
     * owns the DB write, clearProgress). Stands the parked-finished guard
     * down and — when [guid] is the LOADED item and nothing is playing it
     * — moves the live player to 0:00, still paused. Returns what was
     * done (null when the player was left alone) so an Undo can reverse it.
     *
     * Clearing only the flag (the old behavior) left the live player where
     * it was, which undid the "unplayed" two ways:
     *   - at a natural STATE_ENDED, a later swipe-away / service teardown
     *     re-pinned the end (saveEnded -> markCompleted), finishing the
     *     episode again; the service now also refuses that re-pin when the
     *     flag is gone, but leaving ENDED is the real fix;
     *   - parked short of a true end (cold-start restore at dur - 1.5 s,
     *     a forced end), the row read "Resume" and a tap played the last
     *     1.5 s, completed it again and autoplayed the next episode.
     * Raw seek, not the latency-compensating wrapper (exact target). The
     * service's SEEK discontinuity also restarts the furthest run at 0
     * (trusted), so the replay earns its mark from scratch.
     *
     * Left alone while playback is intended (playWhenReady): the listener
     * is hearing it, and yanking the playhead to 0 mid-listen would be
     * worse than the next tick re-saving a position on the cleared row.
     */
    fun onMarkedUnplayed(guid: String): UnplayedRewind? {
        val wasParked = AutoplayConfirmBridge.isParkedFinished(guid)
        AutoplayConfirmBridge.clearParkedFinishedIf(guid)
        val c = controller ?: return null
        if (c.currentMediaItem?.mediaId != guid || c.playWhenReady) return null
        val from = c.currentPosition
        c.seekTo(0)
        return UnplayedRewind(guid, from, wasParked)
    }

    /**
     * Undo of a bulk Mark as unplayed: the rows' progress was restored;
     * put the live player back too, if it is still sitting where
     * [onMarkedUnplayed] left it (same item, paused, at the start). A
     * finished item that was parked goes back to its finished end —
     * dur - [RESTORE_FINISHED_BACKOFF_MS], inside [END_PROXIMITY_MS] so the
     * service's seek hook keeps the flag, and short of the end so no fresh
     * STATE_ENDED is manufactured — and is parked again. Without the
     * re-park a car PLAY at that end would pass the guard and Media3's
     * default play-at-end handling would replay the episode from 0.
     */
    fun undoMarkedUnplayed(r: UnplayedRewind) {
        val c = controller ?: return
        if (c.currentMediaItem?.mediaId != r.guid || c.playWhenReady) return
        // Moved since the rewind (the listener played a little, or seeked):
        // their action wins over the Undo.
        if (c.currentPosition > UNDO_REWIND_SLACK_MS) return
        // Never back onto (or past) the end, parked or not: a fresh
        // STATE_ENDED would run the whole end chain again.
        val dur = c.duration.takeIf { it > 0 }
        val target = when {
            // A parked item goes back to the LIVE end's park point, not the
            // stored one: on a restored copy longer than the stored duration
            // (per-request ad stitching) storedDur - 1.5 s sits well short of
            // the live end, the service's seek hook would read that as a seek
            // away from the end and drop the re-park, and the next tap would
            // play the tail and autoplay on.
            r.wasParked && dur != null -> (dur - RESTORE_FINISHED_BACKOFF_MS).coerceAtLeast(0L)
            dur != null -> minOf(r.fromPositionMs, (dur - RESTORE_FINISHED_BACKOFF_MS).coerceAtLeast(0L))
            else -> r.fromPositionMs
        }
        if (r.wasParked) AutoplayConfirmBridge.parkFinished(r.guid)
        c.seekTo(target)
    }

    fun play() {
        val c = controller ?: return
        // Same recovery logic as togglePlay's play branch — a bare
        // `c.play()` is a no-op in IDLE / ENDED.
        //
        // Deliberately NO smart-resume back-step here: play() is the
        // programmatic resume (note-dialog close, internal flows) where
        // the listener never left — rewinding after they just spent 30s
        // typing a note would desync playback from the moment they
        // marked. The back-step belongs to togglePlay, the explicit
        // "I'm back" tap. Consume the pause stamp so a LATER togglePlay
        // doesn't back-step for a pause window the user sat through.
        pausedAtWallClockMs = 0L
        AutoplayConfirmBridge.clearParkedFinished()
        when (c.playbackState) {
            Player.STATE_IDLE -> { c.prepare(); c.play() }
            Player.STATE_ENDED -> { c.seekTo(0); c.play() }
            else -> c.play()
        }
    }

    /**
     * Back-step curve for smart resume: how much lead-in to replay after
     * being away for [elapsedMs]. Tuned for spoken word — enough to
     * re-establish the sentence/argument, never so much it feels like a
     * rewind. Under 15s away costs nothing (quick pauses stay exact).
     */
    private fun smartResumeBackStepMs(elapsedMs: Long): Long = when {
        elapsedMs < 15_000L -> 0L
        elapsedMs < 60_000L -> 3_000L
        elapsedMs < 10 * 60_000L -> 8_000L
        elapsedMs < 60 * 60_000L -> 15_000L
        elapsedMs < 8 * 60 * 60_000L -> 30_000L
        else -> 45_000L
    }

    /**
     * Apply the smart-resume back-step for an in-session resume of the
     * SAME episode that was paused. One-shot: the recorded pause time is
     * consumed so repeated play taps don't stack rewinds.
     */
    private fun applySmartResumeBackStep(c: MediaController) {
        if (!smartResumeEnabled) return
        if (pausedAtWallClockMs <= 0L) return
        val guid = c.currentMediaItem?.mediaId
        val elapsed = System.currentTimeMillis() - pausedAtWallClockMs
        pausedAtWallClockMs = 0L
        if (guid == null || guid != pausedGuid) return
        val step = smartResumeBackStepMs(elapsed)
        if (step <= 0L) return
        c.seekTo((c.currentPosition - step).coerceAtLeast(0L))
    }
    fun pause() {
        // Explicit pause cancels any active autoplay-confirmation window —
        // the user is awake and pausing intentionally, so the auto-pause
        // would be redundant and the countdown indicator should disappear.
        autoplayTimerJob?.cancel()
        autoplayTimerJob = null
        _autoplayTimer.value = null
        // Same reasoning for the sleep timer: an explicit pause means the
        // user is awake. Cancel + restore full volume; re-arming is one tap.
        cancelSleepTimer()
        controller?.pause()
    }

    /**
     * Pause for a UI bracket that will programmatically resume (the
     * pause-while-writing-a-note flow). Cancels the autoplay-confirm
     * window (pre-existing semantics — interacting with notes proves the
     * user is present) but PRESERVES an armed sleep timer: the bracket is
     * not an "I'm done listening" statement, and play() never re-arms a
     * timer, so routing this through [pause] silently disarmed sleep for
     * anyone who jotted a note while falling asleep. The sleep tick loop
     * already holds the fade while paused.
     */
    fun pauseTransient() {
        autoplayTimerJob?.cancel()
        autoplayTimerJob = null
        _autoplayTimer.value = null
        controller?.pause()
    }

    // ---------- Sleep timer ----------

    fun startSleepTimer(mode: SleepTimerMode) {
        // A live autoplay-confirm window is redundant once sleep is
        // scheduled — treat arming as the "I'm here" confirmation.
        if (_autoplayTimer.value != null) confirmAutoplayContinuation()
        sleepTimerJob?.cancel()
        val startedAt = android.os.SystemClock.elapsedRealtime()
        val endAt = (mode as? SleepTimerMode.Minutes)
            ?.let { startedAt + it.minutes * 60_000L }
        _sleepTimer.value = SleepTimerState(
            mode = mode,
            startedAtElapsedMs = startedAt,
            endAtElapsedMs = endAt,
        )
        com.lofipod.app.audio.AudioChainTelemetry.logEvent(
            "sleep_timer",
            when (mode) {
                is SleepTimerMode.Minutes -> "armed ${mode.minutes}m"
                SleepTimerMode.EndOfEpisode -> "armed end-of-episode"
            },
        )
        sleepTimerJob = scope.launch {
            while (true) {
                val st = _sleepTimer.value ?: return@launch
                val wallRemaining = when (val m = st.mode) {
                    is SleepTimerMode.Minutes ->
                        (st.endAtElapsedMs ?: 0L) - android.os.SystemClock.elapsedRealtime()
                    SleepTimerMode.EndOfEpisode -> {
                        val c = controller
                        val dur = durationMs()
                        if (c == null || dur <= 0) {
                            // Duration unknown (pre-READY) — no fade basis
                            // yet; check again next tick.
                            kotlinx.coroutines.delay(SLEEP_FADE_TICK_MS)
                            continue
                        }
                        val speed = c.playbackParameters.speed.toDouble()
                            .coerceAtLeast(0.25)
                        ((dur - c.currentPosition) / speed).toLong()
                    }
                }
                // Pauses that bypass our wrapper (audio-focus loss, BT,
                // notification) leave the timer armed but must not fade or
                // fire against a silent chain. Wall-clock keeps counting;
                // if it expires while paused, stand down quietly — playback
                // is already stopped, which is all the timer promises.
                val playing = controller?.isPlaying == true
                // "Paused" means no intent to play. A player that is merely
                // not sounding right now — rebuffering, a transient focus
                // loss, sitting in BUFFERING at the end after the end-wedge
                // ladder's seek — still has playWhenReady and resumes on
                // its own; standing down there let it play on with no
                // timer at all. Expiry in that state is a fire, without the
                // flush (nothing faded is queued in a drained sink, and the
                // flush's 50 ms back-seek would pull an at-end player off
                // its end).
                val wantsToPlay = playing || controller?.playWhenReady == true
                when {
                    wallRemaining <= SLEEP_FADE_TICK_MS -> {
                        val c = controller
                        val guid = c?.currentMediaItem?.mediaId
                        if (playing) {
                            fireSleepPause()
                        } else if (wantsToPlay && st.mode == SleepTimerMode.EndOfEpisode &&
                            c != null && guid != null && c.playbackState != Player.STATE_ENDED
                        ) {
                            // End-of-episode expiry = the playhead is AT the
                            // end, yet not sounding and no STATE_ENDED: the
                            // wedged end (e.g. BUFFERING after arm E's
                            // seek-to-end) on hardware that never delivers
                            // end-of-stream. A bare sleep pause here would
                            // stop the watchdog before its forced end, so
                            // the episode would never be marked finished.
                            // Finish it the way the ladder would: completion
                            // latched, parked, and handleEpisodeEnded sees
                            // this still-armed timer -> sleep pause, no
                            // advance. (Its cancel of sleepTimerJob is this
                            // coroutine; nothing suspends after it.)
                            forceEpisodeEnd(guid, durationMs())
                        } else if (wantsToPlay) {
                            fireSleepPause(flush = false)
                        } else {
                            _sleepTimer.value = null
                            sleepTimerJob = null
                            PlaybackService.sharedEq.setSleepFade(1.0)
                            com.lofipod.app.audio.AudioChainTelemetry.logEvent(
                                "sleep_timer", "expired while paused — stood down"
                            )
                        }
                        return@launch
                    }
                    !playing -> {
                        if (st.fading) {
                            PlaybackService.sharedEq.setSleepFade(1.0)
                            _sleepTimer.value = st.copy(fading = false)
                        }
                    }
                    wallRemaining <= SLEEP_FADE_MS -> {
                        // Recomputed from remaining each tick (not a
                        // monotonic decrement) so a seek backward out of an
                        // end-of-episode fade window restores gain.
                        val progress = 1.0 - wallRemaining.toDouble() / SLEEP_FADE_MS
                        PlaybackService.sharedEq.setSleepFade(
                            0.5 + 0.5 * kotlin.math.cos(Math.PI * progress)
                        )
                        if (!st.fading) _sleepTimer.value = st.copy(fading = true)
                    }
                    else -> {
                        if (st.fading) {
                            // Seeked back out of the window: full volume.
                            PlaybackService.sharedEq.setSleepFade(1.0)
                            _sleepTimer.value = st.copy(fading = false)
                        }
                    }
                }
                kotlinx.coroutines.delay(SLEEP_FADE_TICK_MS)
            }
        }
    }

    fun cancelSleepTimer() {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        if (_sleepTimer.value != null) {
            _sleepTimer.value = null
            com.lofipod.app.audio.AudioChainTelemetry.logEvent("sleep_timer", "cancelled")
        }
        PlaybackService.sharedEq.setSleepFade(1.0)
    }

    /**
     * The sleep auto-pause. Order matters: pre-clear the state (no
     * intercept path may misread this pause), pause, RESET the fade so a
     * manual resume is full volume, then flush — the enlarged sink buffer
     * holds up to ~3s of already-faded PCM, and without the flush a quick
     * resume replays seconds of near-silence.
     */
    /** elapsedRealtime of the last sleep-pause fire — the STATE_ENDED
     *  handler uses it to suppress an advance racing the fire. */
    @Volatile private var sleepFiredAtElapsedMs = 0L

    private fun fireSleepPause(flush: Boolean = true) {
        sleepFiredAtElapsedMs = android.os.SystemClock.elapsedRealtime()
        _sleepTimer.value = null
        sleepTimerJob = null
        controller?.pause()
        PlaybackService.sharedEq.setSleepFade(1.0)
        // No flush at natural STATE_ENDED: the fade already completed as
        // the stream drained, and flushAudio's tiny backward seek would
        // pull the player OUT of ENDED (breaking next-session semantics).
        if (flush) flushAudio(50)
        com.lofipod.app.audio.AudioChainTelemetry.logEvent("sleep_timer", "fired — paused")
    }

    /**
     * Begin polling [Player.currentPosition] to detect renderer stalls.
     * Started by [Player.Listener.onIsPlayingChanged] when isPlaying flips
     * to true; stopped on the inverse. See the field-level docstring on
     * [stallWatchdogJob] for the why.
     *
     * **Two gates before any arm acts (v0.11.6).** The recovery seek is
     * itself an audible glitch (a flush, a re-prime, a replay), so a false
     * trip is not free — and the field evidence is that most trips were
     * false:
     *   1. *Audio still flowing.* The position the arms watch is an
     *      estimate, and it can freeze while sound plays on: Media3 clamps
     *      it to an understated duration (CBR-estimated VBR / stitched
     *      files), and a mid-file sample-rate seam can hold it while the
     *      new AudioTrack catches up. The arms read that freeze as a stall
     *      and "recovered" it — 6–9 s replays, or arm E force-ending an
     *      episode that was still talking. Every arm now also requires
     *      that decoded audio has effectively stopped passing through the
     *      processor chain ([AudioChainTelemetry.framesProcessedCount]
     *      advancing at under [FRAMES_FLOWING_MIN_RATIO] of real time over
     *      the arm's own window — see [audioFramesFlowing]). A genuine
     *      wedge, an end-of-stream wedge included, has the chain idle.
     *   2. *Plain network rebuffering.* On an http(s) stream that is
     *      starved for data ([isNetworkStarved]), BUFFERING and
     *      BUFFERING↔READY cycling are the network, not the chain — and a
     *      seek throws away the little that was buffered and re-requests
     *      it, making things worse on a weak cellular link. Those trips
     *      are logged (throttled) and left to ExoPlayer. Near the end of
     *      the media there is nothing left to load, so the end-wedge path
     *      is never suppressed by this gate.
     */
    private fun startStallWatchdog() {
        stallWatchdogJob?.cancel()
        // Reset baselines so a freshly-started playback isn't considered
        // stalled if the previous run left timestamps stale.
        lastForwardProgressPosMs = controller?.currentPosition ?: 0L
        lastForwardProgressAtMs = System.currentTimeMillis()
        bufferingStartedAtMs = 0L
        playbackSamples.clear()
        clearFrameFlow()
        lastStickyStallAtMs = 0L
        stallWatchdogJob = scope.launch {
            while (isActive) {
                delay(STALL_POLL_INTERVAL_MS)
                val c = controller ?: continue
                // End-of-stream parks the player with its position pinned at
                // the duration while playWhenReady can linger true (ExoPlayer
                // never lowers it at ENDED; the service-side end-of-stream
                // pause clears it, but this loop must not depend on that
                // propagation winning a race). Every arm reads that pin as a
                // stall — arm C in particular would eventually
                // seekTo(duration - 100 ms), yanking the player back OUT of
                // ENDED, replaying the tail, and re-running the whole
                // STATE_ENDED branch in a loop. Treat ENDED exactly like a
                // pause: reset baselines and sample nothing.
                if (!c.playWhenReady || c.playbackState == Player.STATE_ENDED) {
                    // User paused. Reset both timers so a long pause doesn't
                    // pre-trip either watchdog arm on resume. Also drop the
                    // sticky ring buffer — a paused gap shouldn't count
                    // toward the oscillation window.
                    bufferingStartedAtMs = 0L
                    lastForwardProgressAtMs = System.currentTimeMillis()
                    playbackSamples.clear()
                    clearFrameFlow()
                    continue
                }
                val now = System.currentTimeMillis()
                sampleFrameFlow(now)

                // Arm C — sticky oscillation detector. Runs UNCONDITIONALLY
                // (regardless of isPlaying / playbackState) so a BUFFERING↔
                // READY flip-flop still accumulates samples. See the field-
                // level docstring on [playbackSamples] for the why.
                stickyOscillationCheck(c, now)

                // Arm B — chronic STATE_BUFFERING with playWhenReady=true.
                // Distinct from arm A: when the AudioTrack underruns badly
                // enough, ExoPlayer transitions out of STATE_READY into
                // STATE_BUFFERING with isPlaying=false, so arm A's
                // forward-progress check stops running. Arm B picks up that
                // slack — multi-second buffering on a local file means the
                // renderer chain is wedged, not "waiting for network." On a
                // stream it usually IS the network: see the gates above.
                if (c.playbackState == Player.STATE_BUFFERING) {
                    if (bufferingStartedAtMs == 0L) {
                        bufferingStartedAtMs = now
                    } else if (now - bufferingStartedAtMs >= BUFFERING_STALL_THRESHOLD_MS) {
                        val kind = "buffering_${(now - bufferingStartedAtMs) / 1000}s"
                        when {
                            isNetworkStarved(c) -> noteSuppressedTrip(c, now, kind, "network_rebuffer")
                            audioFramesFlowing(bufferingStartedAtMs, now, c) ->
                                noteSuppressedTrip(c, now, kind, "audio_flowing")
                            // Chronic buffering AT the end of the media is the
                            // end-wedge (arm E), not a renderer stall — the
                            // source has nothing left to deliver.
                            !endWedgeCheck(c) -> triggerStallRecovery(c, now, kind)
                        }
                        bufferingStartedAtMs = now
                        lastForwardProgressPosMs = c.currentPosition
                        lastForwardProgressAtMs = now
                    }
                    continue
                } else {
                    bufferingStartedAtMs = 0L
                }

                // Arm A — cycling-position underrun. State is READY/PLAYING
                // but currentPosition isn't advancing. Track a running max so
                // a position-cycle (43:31→43:36→43:31→...) trips this even
                // though the position is "moving" within a cycle.
                if (!c.isPlaying) continue
                val pos = c.currentPosition
                if (pos > lastForwardProgressPosMs) {
                    lastForwardProgressPosMs = pos
                    lastForwardProgressAtMs = now
                    continue
                }
                if (now - lastForwardProgressAtMs >= STALL_THRESHOLD_MS) {
                    val stalledForMs = now - lastForwardProgressAtMs
                    val kind = "no_progress_${stalledForMs / 1000}s"
                    when {
                        // The position froze but sound is still going
                        // through the chain: an estimate artifact (clamped
                        // to an understated duration, a timestamp seam),
                        // not a stall — and NOT an end wedge either, even
                        // when the frozen value sits at the "duration".
                        audioFramesFlowing(lastForwardProgressAtMs, now, c) ->
                            noteSuppressedTrip(c, now, kind, "audio_flowing")
                        // A position frozen AT the duration is the end-wedge
                        // (arm E): recovering it like a stall seeks backward
                        // and replays the final instant forever.
                        !endWedgeCheck(c) -> triggerStallRecovery(c, now, kind)
                    }
                    // Reset baseline so we don't re-trigger immediately if
                    // the seek itself takes a moment to register a new
                    // currentPosition reading.
                    lastForwardProgressPosMs = c.currentPosition
                    lastForwardProgressAtMs = now
                }
            }
        }
    }

    // ---- Watchdog gates (v0.11.6) — see startStallWatchdog's KDoc ----

    /** One (wall-clock, frames-processed) sample per watchdog tick while
     *  playWhenReady, oldest overwritten first. 40 ticks covers the longest
     *  arm window (arm C, 30 s) with slack. */
    private val frameFlowWallMs = LongArray(FRAME_FLOW_RING)
    private val frameFlowFrames = LongArray(FRAME_FLOW_RING)
    private var frameFlowPos = 0
    private var frameFlowCount = 0
    /** Ratio computed by the most recent gate evaluation, for diagnostics. */
    private var lastFrameFlowRatio: Double? = null
    /** Throttle for suppressed-trip diagnostics entries. */
    private var lastSuppressedTripLogAtMs = 0L

    private fun sampleFrameFlow(now: Long) {
        frameFlowWallMs[frameFlowPos] = now
        frameFlowFrames[frameFlowPos] =
            com.lofipod.app.audio.AudioChainTelemetry.framesProcessedCount()
        frameFlowPos = (frameFlowPos + 1) % FRAME_FLOW_RING
        if (frameFlowCount < FRAME_FLOW_RING) frameFlowCount++
    }

    private fun clearFrameFlow() {
        frameFlowPos = 0
        frameFlowCount = 0
    }

    /**
     * Fraction of the real-time-expected PCM frames (sample rate × speed ×
     * elapsed) that actually entered the processor chain since [sinceMs].
     * Null when the history doesn't reach back at least 2 s (watchdog just
     * started) or no format is configured — callers then fall back to the
     * pre-gate behavior. The counter is process-global and bumped on every
     * buffer in passthrough and DSP alike (it counts decoder output, ahead
     * of Sonic and the silence skipper), so it measures "is audio moving"
     * independently of the position estimate the arms otherwise watch.
     */
    private fun frameFlowRatio(sinceMs: Long, now: Long, speed: Float): Double? {
        if (frameFlowCount == 0) return null
        val rate = com.lofipod.app.audio.AudioChainTelemetry.sampleRate
        if (rate <= 0) return null
        // Oldest retained sample at or after the window start (a sample a
        // breath earlier is fine too — ticks are 1 s apart).
        var base = -1
        for (age in frameFlowCount - 1 downTo 0) {
            val idx = (frameFlowPos - 1 - age + 2 * FRAME_FLOW_RING) % FRAME_FLOW_RING
            if (frameFlowWallMs[idx] >= sinceMs - STALL_POLL_INTERVAL_MS / 2) {
                base = idx
                break
            }
        }
        if (base < 0) return null
        val spanMs = now - frameFlowWallMs[base]
        if (spanMs < 2_000L) return null
        val delta = com.lofipod.app.audio.AudioChainTelemetry.framesProcessedCount() -
            frameFlowFrames[base]
        if (delta < 0L) return null  // counters reset from the diagnostics screen
        val expected = spanMs / 1000.0 * rate * speed.coerceAtLeast(0.25f)
        if (expected <= 0.0) return null
        return delta / expected
    }

    /** Gate 1: true when audio is demonstrably still flowing through the
     *  chain over the arm's window — the arm must not act. */
    private fun audioFramesFlowing(sinceMs: Long, now: Long, c: MediaController): Boolean {
        val ratio = frameFlowRatio(sinceMs, now, c.playbackParameters.speed)
        lastFrameFlowRatio = ratio
        return ratio != null && ratio >= FRAMES_FLOWING_MIN_RATIO
    }

    /** Gate 2: a network stream (http(s), or a YouTube episode resolved to
     *  googlevideo) that is short of buffered data and not at its end —
     *  ExoPlayer is waiting on the network, not wedged. */
    private fun isNetworkStarved(c: MediaController): Boolean {
        val scheme = c.currentMediaItem?.localConfiguration?.uri?.scheme?.lowercase()
        if (!com.lofipod.app.youtube.isRemoteStreamScheme(scheme)) return false
        val dur = c.duration
        val pos = c.currentPosition
        if (dur > 0 && pos >= dur - END_WEDGE_PROXIMITY_MS) return false
        return c.bufferedPosition - pos < HEALTHY_BUFFER_AHEAD_MS
    }

    /** Record (throttled) that an arm WOULD have tripped but a gate held it. */
    private fun noteSuppressedTrip(c: MediaController, now: Long, kind: String, why: String) {
        if (now - lastSuppressedTripLogAtMs < SUPPRESSED_TRIP_LOG_THROTTLE_MS) return
        lastSuppressedTripLogAtMs = now
        val pos = c.currentPosition
        com.lofipod.app.diagnostics.AppDiagnostics.recordAudio(
            "stall_suppressed",
            "$kind held: $why — pos=${pos / 1000}s dur=${c.duration.coerceAtLeast(0L) / 1000}s " +
                "ahead=${(c.bufferedPosition - pos).coerceAtLeast(0L) / 1000}s " +
                "frames=${formatFlowRatio(lastFrameFlowRatio)} state=${c.playbackState} " +
                "src=${c.currentMediaItem?.localConfiguration?.uri?.scheme ?: "?"} " +
                "guid=${c.currentMediaItem?.mediaId ?: "?"}",
        )
    }

    private fun formatFlowRatio(r: Double?): String =
        if (r == null) "n/a" else "${(r * 100).toInt()}%"

    /** "seek 12s ago 1:02:10->0:45:00" for renderer_stall entries. */
    private fun lastDiscontinuityNote(now: Long): String {
        if (lastDiscontinuityAtMs == 0L) return "none"
        val reason = when (lastDiscontinuityReason) {
            Player.DISCONTINUITY_REASON_AUTO_TRANSITION -> "auto_transition"
            Player.DISCONTINUITY_REASON_SEEK -> "seek"
            Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT -> "seek_adjustment"
            Player.DISCONTINUITY_REASON_SKIP -> "skip"
            Player.DISCONTINUITY_REASON_REMOVE -> "remove"
            Player.DISCONTINUITY_REASON_SILENCE_SKIP -> "silence_skip"
            else -> "internal"
        }
        return "$reason ${(now - lastDiscontinuityAtMs) / 1000}s ago " +
            "${lastDiscontinuityFromMs / 1000}s->${lastDiscontinuityToMs / 1000}s"
    }

    /** Media item the end-wedge ladder (arm E) is armed against, and how
     *  many times it has tripped for that item. */
    private var endWedgeGuid: String? = null
    private var endWedgeAttempts = 0

    /**
     * Arm E — wedged end-of-stream. On some devices the pipeline fails
     * to deliver the renderer's end-of-stream at the natural end of an
     * episode: state stays READY with playWhenReady=true, the position
     * pins at (or a breath short of) the duration, and STATE_ENDED never
     * fires — so nothing downstream happens: no mark-played, no autoplay
     * advance, no icon flip. Worse, arms A/B read the frozen position as
     * a mid-stream stall and seek-recover backward, replaying the last
     * instant forever — the field-reported "episodes continue
     * indefinitely / never register as played", persisting through
     * v0.11.3 because the emulator's decoder stack never wedges (the
     * field device's MP3 path runs the legacy OMX software decoder that
     * EqRenderersFactory prefers; the emulator has only c2).
     *
     * Called from arms A/B at their trip points. Returns true when the
     * frozen position sits within [END_WEDGE_PROXIMITY_MS] of a known
     * duration — an end wedge, not a stall — and the escalation ladder
     * ran instead of a stall recovery:
     *   trip 1: seek to the duration. The flush gives the sink a fresh
     *     chance to deliver end-of-stream at EOF; if STATE_ENDED then
     *     arrives, the natural path (mark played, advance, icons) runs
     *     with no further involvement.
     *   trip 2+: stop waiting — [forceEpisodeEnd] manufactures the end.
     * Every trip records an `end_wedge` diagnostics entry with a player
     * snapshot, so field devices finally SHOW the wedge state.
     */
    private fun endWedgeCheck(c: MediaController): Boolean {
        val dur = c.duration.takeIf { it > 0 } ?: return false
        val pos = c.currentPosition
        if (pos < dur - END_WEDGE_PROXIMITY_MS) return false
        val guid = c.currentMediaItem?.mediaId ?: return false
        if (guid != endWedgeGuid) {
            endWedgeGuid = guid
            endWedgeAttempts = 0
        }
        endWedgeAttempts++
        com.lofipod.app.diagnostics.AppDiagnostics.recordPlayback(
            "end_wedge",
            "attempt=$endWedgeAttempts pos=${pos / 1000}s dur=${dur / 1000}s " +
                "state=${c.playbackState} loading=${c.isLoading} " +
                "speed=${c.playbackParameters.speed} " +
                "frames=${formatFlowRatio(lastFrameFlowRatio)}",
        )
        if (endWedgeAttempts == 1) {
            // Raw seek, NOT the latency-compensating wrapper (which aims
            // past the requested position and would overshoot the end).
            c.seekTo(dur)
        } else {
            forceEpisodeEnd(guid, dur)
        }
        return true
    }

    /**
     * Ladder step 2: manufacture the end STATE_ENDED never delivered.
     * Pause (play icon returns on every surface), park the item as
     * finished (an external PLAY now advances instead of replaying, and a
     * late real STATE_ENDED for it is recognized as a repeat), latch the
     * durable completion (completedAt + furthest = duration) and pin the
     * playhead to the end, then run the exact sequence the natural end
     * runs — advance included.
     *
     * The pause is the RAW controller pause, not the [pause] wrapper —
     * exactly what a natural end gets (the service pauses the ExoPlayer
     * directly). The wrapper is the user's "I'm awake" pause and cancels
     * the sleep timer; run first here it nulled the timer before
     * [handleEpisodeEnded] could read it, so on devices where every end is
     * a forced one (STATE_ENDED never fires) an End-of-episode or fading
     * timer was ignored and the next episode autoplayed, and a Minutes
     * timer was silently dropped — the next episode then played on past
     * the time the listener asked for. [handleEpisodeEnded] cancels the
     * autoplay-confirm run itself, synchronously on Main, so nothing runs
     * in between.
     */
    private fun forceEpisodeEnd(guid: String, durationMs: Long) {
        controller?.pause()
        AutoplayConfirmBridge.parkFinished(guid)
        scope.launch(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            dao.markCompleted(guid, now, durationMs)
            dao.updatePosition(guid, durationMs, durationMs, now, 0L)
        }
        handleEpisodeEnded(guid)
    }

    /**
     * Sticky oscillation check (arm C). Maintains a ring buffer of
     * (wallclockMs, positionMs) samples over the last
     * [STALL_STICKY_WINDOW_MS] window. When the ring is full enough,
     * compares actual position advance to speed-adjusted wall-clock advance.
     * Trips when the ratio falls below [STALL_STICKY_MIN_ADVANCE_RATIO].
     *
     * Key invariant vs arms A/B: this method does NOT reset its state on
     * isPlaying / playbackState transitions, so a 30-second window of
     * BUFFERING↔READY oscillation that advances only 5 seconds of audio
     * still trips (5/30 × 1.0× = 16.7% advance, below the 30% threshold).
     */
    private fun stickyOscillationCheck(c: MediaController, now: Long) {
        val pos = c.currentPosition
        // Guard against the position-rewinding case (seek backwards) — drop
        // the buffer and re-arm so the next window evaluates the fresh
        // playback span instead of carrying a discontinuity.
        if (playbackSamples.isNotEmpty() && pos < playbackSamples.last().second - 1_000) {
            playbackSamples.clear()
        }
        playbackSamples.addLast(now to pos)
        // Trim old samples (older than window). Capped at a defensive
        // ceiling so the deque never balloons if the loop runs longer than
        // expected.
        while (playbackSamples.isNotEmpty() &&
            now - playbackSamples.first().first > STALL_STICKY_WINDOW_MS
        ) {
            playbackSamples.removeFirst()
        }
        // Need a full window of samples before evaluating — otherwise a
        // legitimate slow seek + buffer at the start of playback would
        // trip on a 3-sample window.
        if (playbackSamples.size < STALL_STICKY_MIN_SAMPLES) return
        // Throttle: don't re-fire if we already triggered within the last
        // window. Recovery seek itself takes a moment to settle.
        if (now - lastStickyStallAtMs < STALL_STICKY_WINDOW_MS) return

        val (firstAt, firstPos) = playbackSamples.first()
        val wallWindowMs = now - firstAt
        val posAdvanceMs = pos - firstPos
        val speed = c.playbackParameters.speed
        val expectedAdvanceMs = (wallWindowMs.toDouble() * speed).toLong()
        if (expectedAdvanceMs <= 0L) return
        val ratio = posAdvanceMs.toDouble() / expectedAdvanceMs
        if (ratio < STALL_STICKY_MIN_ADVANCE_RATIO) {
            lastStickyStallAtMs = now
            val pct = (ratio * 100.0).coerceAtLeast(0.0).toInt()
            val kind = "sticky_${pct}pct_over_${wallWindowMs / 1000}s"
            // Same two gates as arms A/B (see startStallWatchdog): a stream
            // cycling BUFFERING<->READY on a starved connection is the
            // network, and a position that crawls while the chain keeps
            // consuming audio at real time is an estimate artifact.
            when {
                isNetworkStarved(c) -> noteSuppressedTrip(c, now, kind, "network_rebuffer")
                audioFramesFlowing(firstAt, now, c) -> noteSuppressedTrip(c, now, kind, "audio_flowing")
                else -> triggerStallRecovery(c, now, kind)
            }
            // Drop the buffer so the next evaluation starts fresh against
            // post-recovery samples.
            playbackSamples.clear()
        }
    }

    /**
     * Force-flush the renderer chain after the watchdog detects either a
     * cycling-position stall (arm A) or chronic buffering (arm B). Steps:
     *   1. Mark [PlayerState.isStalled] so the UI shows the buffering ring
     *      around the play button. Auto-cleared after a short linger.
     *   2. Emit a throttled snackbar nudging the user toward a lower speed
     *      or disabling linear-phase EQ — the most common DSP-can't-keep-up
     *      causes for the underrun.
     *   3. Seek to currentPosition − 100 ms. The negative offset is the
     *      important part: a same-position seek can be deduped by Media3 /
     *      the audio sink and produce no flush at all (which is what made
     *      the previous `seekTo(currentPosition)` recovery sometimes silently
     *      fail). 100 ms back guarantees a real flush + a brief replay of
     *      the audio that was likely lost during the stall.
     *   4. Append a breadcrumb to AppDiagnostics so the diagnostics screen
     *      can show how often this fires across builds.
     */
    private fun triggerStallRecovery(c: MediaController, nowMs: Long, kind: String) {
        val recoveryPosMs = c.currentPosition
        val speed = c.playbackParameters.speed

        _state.update { it.copy(isStalled = true) }
        scope.launch {
            delay(STALL_INDICATOR_LINGER_MS)
            _state.update { it.copy(isStalled = false) }
        }

        if (nowMs - lastStallMessageAtMs >= STALL_MESSAGE_THROTTLE_MS) {
            _transientMessages.tryEmit(
                "Audio chain stalled at ${"%.2fx".format(speed)} — recovering. " +
                    "Try a lower speed or disabling linear-phase EQ if this keeps happening."
            )
            lastStallMessageAtMs = nowMs
        }

        // Seek-back-100ms forces a real flush. Same-position seek can be
        // deduped; this can't.
        val flushTarget = (recoveryPosMs - STALL_RECOVERY_REWIND_MS).coerceAtLeast(0L)
        val scheme = c.currentMediaItem?.localConfiguration?.uri?.scheme?.lowercase()
        val aheadS = (c.bufferedPosition - recoveryPosMs).coerceAtLeast(0L) / 1000
        c.seekTo(flushTarget)
        // Enough context to tell a real wedge from a misread one after the
        // fact: the frame flow that let the trip through, the buffered
        // runway, the last discontinuity (a seek or transition seconds
        // earlier points at a timeline artifact), and the health snapshot.
        // The Player Diagnostics tab's "Stalls (60s)" chip and its
        // auto-snapshot read the audio-chain event ring, not AppDiagnostics.
        // Until v0.11.12 nothing wrote stalls there, so the chip sat at 0
        // through every real recovery.
        com.lofipod.app.audio.AudioChainTelemetry.logEvent(
            "renderer_stall",
            "$kind at ${recoveryPosMs / 1000}s speed=${"%.2fx".format(speed)}",
        )
        com.lofipod.app.diagnostics.AppDiagnostics.recordOther(
            identifier = "renderer_stall",
            detail = "Force-flushed at ${recoveryPosMs / 1000}s ($kind, speed=${"%.2fx".format(speed)}). " +
                "frames=${formatFlowRatio(lastFrameFlowRatio)} ahead=${aheadS}s " +
                "state=${c.playbackState} last_disc=${lastDiscontinuityNote(nowMs)} " +
                "guid=${c.currentMediaItem?.mediaId ?: "?"} | " +
                com.lofipod.app.diagnostics.AudioHealth.snapshot(scheme),
        )
    }

    private fun stopStallWatchdog() {
        stallWatchdogJob?.cancel()
        stallWatchdogJob = null
        clearFrameFlow()
    }

    /**
     * Observe [LofiPodDownloader.byId] for the currently-playing episode
     * and keep the live MediaItem's SOURCE (stream vs downloaded file) in
     * line with what is actually on disk. Runs as the single
     * [downloadObserverJob] collector; the same evaluation also runs when
     * an item loads (via [sourceWatchListener]), so an item built on the
     * stream while its download was already complete — the cold-start
     * restore does that — is corrected without waiting for an unrelated
     * download to emit.
     *
     * **Forward (stream -> file) is deferred to a natural boundary
     * (v0.11.6).** Swapping the MediaItem is a full pipeline restart —
     * setMediaItem, re-prepare, decoder and AudioTrack re-prime — and the
     * pre-v0.11.6 code did it the instant a download finished, mid-word,
     * papered over with a double beep. A stream that is playing smoothly
     * gains nothing from moving to the file right now; the file pays off
     * at the next moment the pipeline restarts anyway or the network
     * fails. So a completed download is registered as [pendingHandoff] and
     * the swap happens at the first of:
     *   - the stream BUFFERING while we want to play (network starved —
     *     the file ends the stall), swapped immediately;
     *   - a playback error on the stream, swapped immediately and resumed
     *     (see [onSourceError]);
     *   - a user seek (the pipeline is restarting for it regardless; the
     *     file makes the seek instant instead of an HTTP range re-fetch);
     *   - a pause that lasts [PAUSED_SWAP_SETTLE_MS] (silent: nobody is
     *     listening; the settle skips the beep-duck pauses BeepPlayer makes);
     *   - an item reload, which picks the file in [playEpisode] by itself.
     * If none happens before the episode ends, it simply finished on the
     * stream — and the file is there for every later play. The cue and
     * snackbar fire only when a swap really happens; the cue only when
     * audio was meant to be playing (it exists to mark an audible gap).
     *
     * **Reverse (file -> stream) only when the file is really unusable.**
     * The old trigger was "download entry absent or not COMPLETED", so a
     * refresh/re-download moving the entry to QUEUED/DOWNLOADING flipped a
     * perfectly good file back to streaming. Now: an entry that still says
     * COMPLETED is trusted, and so is QUEUED (the worker has not touched
     * the file yet — and for a finished download it re-publishes COMPLETED
     * without touching it at all, see LofiPodDownloader.start); otherwise
     * the file itself is checked on IO — missing, empty or unreadable
     * means reverse; an entry the downloader is actively (re)writing
     * (DOWNLOADING — it writes to the same path) also means reverse, since
     * that file is no longer stable; a FAILED or absent entry over an
     * intact file means stay put.
     *
     * Every decision is single-flight per guid ([handoffTriggeredForGuid],
     * [swapInFlight], [reverseCheckInFlight]) and recorded with its reason
     * in `handoff_forward` / `handoff_deferred` / `handoff_reverse`
     * diagnostics entries carrying a health snapshot.
     */
    private suspend fun observeDownloadCompletion() {
        val app = context.applicationContext as LofiPodApp
        app.downloadsApi.byId.collect { map ->
            evaluateSourceAgainstDownloads(map)
        }
    }

    /** One evaluation of the live item against the download map. Main thread. */
    private fun evaluateSourceAgainstDownloads(
        map: Map<String, com.lofipod.app.data.LofiDownload>,
    ) {
        if (swapInFlight) return
        val c = controller ?: return
        val currentGuid = c.currentMediaItem?.mediaId ?: return
        val currentUri = c.currentMediaItem?.localConfiguration?.uri ?: return
        val scheme = currentUri.scheme?.lowercase()
        val download = map[currentGuid]

        // Reset the per-guid handoff guard if the episode changed OR if
        // our guid's download is no longer in the map (= it was removed,
        // either via the manual delete-download tap or the auto-archive
        // sweep). The guid-change check stays so a stale guard from a
        // prior episode doesn't block a fresh handoff on the new one.
        if (handoffTriggeredForGuid != null &&
            (handoffTriggeredForGuid != currentGuid || download == null)
        ) {
            handoffTriggeredForGuid = null
        }
        // A pending swap is only valid for the item it was registered on,
        // and only while its download still stands.
        pendingHandoff?.let { p ->
            if (p.guid != currentGuid ||
                download?.state != com.lofipod.app.data.LofiDownload.State.COMPLETED
            ) clearPendingHandoff()
        }

        if (scheme == "file") {
            maybeReverseHandoff(currentGuid, currentUri, download)
            return
        }
        // Device files (content://) and anything that isn't a network
        // stream (http(s) or lofipod-yt) never hand off.
        if (!com.lofipod.app.youtube.isRemoteStreamScheme(scheme)) return

        // Forward: we're streaming and the download just completed.
        if (handoffTriggeredForGuid == currentGuid) return
        if (download == null) return
        if (download.state != com.lofipod.app.data.LofiDownload.State.COMPLETED) return
        // Single-flight: claim the guid BEFORE the suspending lookup.
        handoffTriggeredForGuid = currentGuid
        scope.launch {
            val app = context.applicationContext as LofiPodApp
            // Race-safe (DAO-fallback aware) resolution of the file.
            val localFile = app.downloadsApi.completedFile(currentGuid)
            val c2 = controller
            val stillStreaming = c2 != null &&
                c2.currentMediaItem?.mediaId == currentGuid &&
                com.lofipod.app.youtube.isRemoteStreamScheme(c2.currentMediaItem?.localConfiguration?.uri?.scheme)
            if (localFile == null || !stillStreaming) {
                // Release the claim so a later emission can retry.
                if (handoffTriggeredForGuid == currentGuid) handoffTriggeredForGuid = null
                return@launch
            }
            pendingHandoff = PendingHandoff(currentGuid, localFile, System.currentTimeMillis())
            applyPendingHandoffAtBoundary(c2!!)
        }
    }

    /**
     * A handoff was just registered: swap now if the player is already at
     * a boundary (not playing smoothly), else wait for one.
     */
    private fun applyPendingHandoffAtBoundary(c: MediaController) {
        val p = pendingHandoff ?: return
        when {
            c.playbackState == Player.STATE_ENDED -> Unit  // finished; nothing to gain
            c.playbackState == Player.STATE_IDLE && c.playerError != null ->
                performPendingForwardSwap("stream_error")
            c.playbackState == Player.STATE_BUFFERING && c.playWhenReady ->
                performPendingForwardSwap("buffering")
            !c.playWhenReady -> schedulePausedSwap()
            else -> com.lofipod.app.diagnostics.AppDiagnostics.recordPlayback(
                "handoff_deferred",
                "guid=${p.guid} at ${c.currentPosition / 1000}s — download completed while " +
                    "streaming smoothly; swap deferred to the next pause / seek / rebuffer",
            )
        }
    }

    /** Arm the delayed paused swap. No-op without a pending handoff. */
    private fun schedulePausedSwap() {
        if (pendingHandoff == null) return
        pausedSwapJob?.cancel()
        pausedSwapJob = scope.launch {
            delay(PAUSED_SWAP_SETTLE_MS)
            val c = controller ?: return@launch
            if (c.playWhenReady) return@launch  // resumed: wait for the next boundary
            performPendingForwardSwap("paused")
        }
    }

    private fun clearPendingHandoff() {
        pendingHandoff = null
        pausedSwapJob?.cancel()
        pausedSwapJob = null
    }

    /**
     * Run the pending stream -> file swap if it still applies. [reason] is
     * the boundary that triggered it ("buffering", "stream_error", "seek",
     * "paused").
     */
    private fun performPendingForwardSwap(reason: String) {
        val c = controller ?: return
        val p = pendingHandoff ?: return
        val item = c.currentMediaItem
        val scheme = item?.localConfiguration?.uri?.scheme?.lowercase()
        if (item?.mediaId != p.guid || !com.lofipod.app.youtube.isRemoteStreamScheme(scheme)) {
            clearPendingHandoff()
            return
        }
        // At (or parked within a breath of) the end there is nothing to
        // gain, and reloading there could re-trigger the end handling.
        if (c.playbackState == Player.STATE_ENDED) return
        val dur = c.duration
        if (dur > 0 && c.currentPosition >= dur - HANDOFF_END_MARGIN_MS) return
        // One stat on main — the same check completedFile's fast path makes.
        if (p.file.length() <= 0L) {
            clearPendingHandoff()
            handoffTriggeredForGuid = null
            return
        }
        clearPendingHandoff()
        triggerDownloadHandoff(c, p.guid, p.file, reason, System.currentTimeMillis() - p.registeredAtMs)
    }

    /**
     * Reverse-handoff decision for a file:// item (see the observer KDoc).
     * Cheap and synchronous when the entry still says COMPLETED; otherwise
     * verifies the file on IO before acting.
     */
    private fun maybeReverseHandoff(
        guid: String,
        uri: android.net.Uri,
        download: com.lofipod.app.data.LofiDownload?,
    ) {
        val state = download?.state
        if (state == com.lofipod.app.data.LofiDownload.State.COMPLETED) return
        // QUEUED: provisional — the worker either re-publishes COMPLETED
        // (file already done) or moves to DOWNLOADING before writing.
        if (state == com.lofipod.app.data.LofiDownload.State.QUEUED) return
        val key = "$guid|$state|$uri"
        if (key == lastIntactReverseKey) return
        if (reverseCheckInFlight) return
        reverseCheckInFlight = true
        scope.launch {
            try {
                // DOWNLOADING: the downloader is (re)writing this very
                // path — the bytes under the player are not stable.
                val beingRewritten = state == com.lofipod.app.data.LofiDownload.State.DOWNLOADING
                val readable = !beingRewritten && withContext(Dispatchers.IO) {
                    val f = uri.path?.let { java.io.File(it) }
                    f != null && f.isFile && f.canRead() && f.length() > 0L
                }
                val c = controller ?: return@launch
                if (c.currentMediaItem?.mediaId != guid ||
                    c.currentMediaItem?.localConfiguration?.uri != uri
                ) return@launch
                if (readable) {
                    lastIntactReverseKey = key
                    com.lofipod.app.diagnostics.AppDiagnostics.recordPlayback(
                        "handoff_reverse_skipped",
                        "guid=$guid download entry=${state ?: "absent"} but the file is intact — " +
                            "staying on the downloaded copy",
                    )
                    return@launch
                }
                val ep = withContext(Dispatchers.IO) { episodeFromState(guid) }
                // The Room read above is a second suspension: re-check the
                // live item after it too, so neither this path nor
                // onSourceError's file branch can act on an item that
                // changed (or was already swapped to the stream) during it.
                val cNow = controller ?: return@launch
                if (cNow.currentMediaItem?.mediaId != guid ||
                    cNow.currentMediaItem?.localConfiguration?.uri != uri
                ) return@launch
                if (ep != null && com.lofipod.app.youtube.isRemoteStreamUrl(ep.audioUrl)) {
                    val why = when {
                        download == null -> "download_removed"
                        beingRewritten -> "file_being_rewritten(state=$state)"
                        else -> "file_missing(state=$state)"
                    }
                    triggerReverseDownloadHandoff(cNow, guid, ep.audioUrl, why, resume = false)
                }
            } finally {
                reverseCheckInFlight = false
                // Emissions that arrived while this check ran were dropped
                // by the in-flight guard; if this guid's entry moved on in
                // the meantime (e.g. FAILED -> removed), decide again on
                // the current state instead of waiting for an unrelated
                // download to emit.
                val latest = (context.applicationContext as LofiPodApp).downloadsApi.byId.value
                if (latest[guid]?.state != state) evaluateSourceAgainstDownloads(latest)
            }
        }
    }

    /** (guid|kind) of the last YouTube failure snackbar and when it showed:
     *  one snackbar per failure, not one per re-error of the same item. */
    private var lastYtSnackKey: String? = null
    private var lastYtSnackAtMs: Long = 0L

    /**
     * The live YouTube item failed and no downloaded copy can take over:
     * show the resolver's reason ("This video is unavailable on YouTube",
     * "YouTube is refusing this network…") once as a snackbar and as the
     * error chip, instead of a bare Media3 error code.
     *
     * The reason is read back from [com.lofipod.app.youtube.YouTubeHealth]
     * by video id, not from the exception: the PlaybackException reached
     * this controller through the MediaSession, which keeps only class
     * names and messages of the cause chain, so `cause is YtError` can't be
     * trusted here. Called only after onSourceError's stream -> file rescue
     * declined, so a downloaded sermon just keeps playing from the file.
     */
    private fun surfaceYouTubeFailure(guid: String, uri: android.net.Uri) {
        // Called after a suspension: the user may have moved on already.
        val c = controller ?: return
        if (c.currentMediaItem?.mediaId != guid) return
        val failure = youTubeFailureFor(uri) ?: return
        val key = "$guid|${failure.kind}"
        val now = System.currentTimeMillis()
        // The chip always carries the reason.
        lastError = failure.userMessage
        // The snackbar only for a play somebody asked for (a tap, an
        // autoplay, a car PLAY — Media3 keeps playWhenReady true through
        // the fatal error). The cold-start restore only prepares the last
        // episode, and a passive load failing there is not news. The
        // dedupe stamp moves only when a message actually went out (a
        // player screen is collecting — replay is 0, so with nobody
        // collecting the emit is dropped): stamping a dropped or
        // unrequested one would swallow the snackbar of the user's own
        // failing play of this item for the next [YT_SNACK_REPEAT_MS].
        if (c.playWhenReady &&
            (key != lastYtSnackKey || now - lastYtSnackAtMs > YT_SNACK_REPEAT_MS) &&
            _transientMessages.subscriptionCount.value > 0 &&
            _transientMessages.tryEmit(failure.userMessage)
        ) {
            lastYtSnackKey = key
            lastYtSnackAtMs = now
        }
        pushState()
    }

    /** The resolver's recent failure for a `lofipod-yt` [uri], else null. */
    private fun youTubeFailureFor(uri: android.net.Uri?): com.lofipod.app.youtube.YouTubeHealth.Failure? {
        val videoId = com.lofipod.app.youtube.YtUri.videoIdOf(uri?.toString()) ?: return null
        val app = context.applicationContext as LofiPodApp
        return app.ytHealth.lastFailure(videoId, YT_FAILURE_FRESH_MS)
    }

    /**
     * A playback error on the live item. Two recoveries the source split
     * makes possible, each at most once per guid per
     * [SOURCE_ERROR_SWAP_COOLDOWN_MS] so a source that is broken both
     * ways can't ping-pong:
     *   - a failing STREAM whose download is complete -> play the file;
     *   - a failing FILE (I/O error) that turns out to be gone or
     *     unreadable -> fall back to the stream.
     * Either way playback resumes if it was meant to be playing. A failing
     * YouTube stream with no downloaded copy gets its reason in words
     * ([surfaceYouTubeFailure]).
     */
    private fun onSourceError(error: androidx.media3.common.PlaybackException) {
        val c = controller ?: return
        val item = c.currentMediaItem ?: return
        val guid = item.mediaId
        val uri = item.localConfiguration?.uri ?: return
        val scheme = uri.scheme?.lowercase()
        val now = System.currentTimeMillis()
        if (guid == lastErrorSwapGuid && now - lastErrorSwapAtMs < SOURCE_ERROR_SWAP_COOLDOWN_MS) {
            surfaceYouTubeFailure(guid, uri)
            return
        }
        when {
            com.lofipod.app.youtube.isRemoteStreamScheme(scheme) -> scope.launch {
                kotlinx.coroutines.yield()  // out of the listener callback
                val app = context.applicationContext as LofiPodApp
                val file = pendingHandoff?.takeIf { it.guid == guid }?.file
                    ?: app.downloadsApi.completedFile(guid)
                // No downloaded copy to fall back to: this is the error the
                // user hears. For a YouTube episode, say why in words.
                if (file == null) {
                    surfaceYouTubeFailure(guid, uri)
                    return@launch
                }
                val c2 = controller ?: return@launch
                if (c2.currentMediaItem?.mediaId != guid || c2.playerError == null) return@launch
                lastErrorSwapGuid = guid
                lastErrorSwapAtMs = System.currentTimeMillis()
                handoffTriggeredForGuid = guid
                pendingHandoff = PendingHandoff(guid, file, System.currentTimeMillis())
                performPendingForwardSwap("stream_error(${error.errorCodeName})")
            }
            scheme == "file" -> {
                if (error.errorCode !in IO_ERROR_CODES) return
                scope.launch {
                    val readable = withContext(Dispatchers.IO) {
                        val f = uri.path?.let { java.io.File(it) }
                        f != null && f.isFile && f.canRead() && f.length() > 0L
                    }
                    if (readable) return@launch
                    val ep = withContext(Dispatchers.IO) { episodeFromState(guid) } ?: return@launch
                    if (!com.lofipod.app.youtube.isRemoteStreamUrl(ep.audioUrl)) return@launch
                    // Re-check AFTER the last suspension, and on the URI —
                    // not just the mediaId. maybeReverseHandoff (the
                    // download-removed path) can complete its own same-id
                    // file -> http swap during either IO hop above; the
                    // mediaId is unchanged by that swap, so a mediaId-only
                    // check let this path swap AGAIN — a second audible
                    // restart, a duplicate snackbar / handoff_reverse
                    // entry, and resume = true forcing play over a pause.
                    // Still the same failing file item, still in error, or
                    // nothing to do (same rule as the http branch above).
                    val c2 = controller ?: return@launch
                    val cur = c2.currentMediaItem
                    if (cur?.mediaId != guid || cur.localConfiguration?.uri != uri ||
                        c2.playerError == null
                    ) return@launch
                    lastErrorSwapGuid = guid
                    lastErrorSwapAtMs = System.currentTimeMillis()
                    triggerReverseDownloadHandoff(
                        c2, guid, ep.audioUrl, "file_error(${error.errorCodeName})", resume = true,
                    )
                }
            }
        }
    }

    /**
     * Source-stability hooks on the live controller, kept apart from the
     * UI-state [listener]. Every action that could call setMediaItem is
     * posted (launch + yield) so it never runs re-entrantly inside a
     * Media3 callback.
     */
    private val sourceWatchListener = object : Player.Listener {
        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            val now = System.currentTimeMillis()
            lastDiscontinuityAtMs = now
            lastDiscontinuityReason = reason
            lastDiscontinuityFromMs = oldPosition.positionMs
            lastDiscontinuityToMs = newPosition.positionMs
            // An explicit jump starts a new run for the watchdog: without
            // this, arm A's running-max baseline survives a backward seek
            // that stays READY (inside the back buffer, so isPlaying never
            // toggles to refresh it) and reads the lower positions that
            // follow as "no progress" — a false trip and a flush glitch six
            // seconds after the user's seek; arm C's window would straddle
            // two unrelated stretches of the timeline. INTERNAL
            // discontinuities are deliberately excluded: a renderer that
            // keeps snapping its own position back is exactly the cycling
            // the running max exists to catch.
            if (reason != Player.DISCONTINUITY_REASON_INTERNAL) {
                lastForwardProgressPosMs = newPosition.positionMs
                lastForwardProgressAtMs = now
                playbackSamples.clear()
            }
            // A seek that lands well clear of the end (a replay from 0, a
            // scrub back) starts a fresh end-wedge ladder. The ladder was
            // only reset on item transitions, so replaying the SAME episode
            // on hardware where STATE_ENDED never fires skipped arm E's
            // trip-1 flush-at-EOF and forced the end at the first trip.
            // Arm E's own seek lands AT the duration, so it never resets
            // itself here.
            if (reason == Player.DISCONTINUITY_REASON_SEEK && endWedgeAttempts > 0) {
                val d = controller?.duration ?: 0L
                if (d > 0 && newPosition.positionMs < d - END_WEDGE_PROXIMITY_MS) {
                    endWedgeGuid = null
                    endWedgeAttempts = 0
                }
            }
            if (pendingHandoff != null &&
                (reason == Player.DISCONTINUITY_REASON_SEEK ||
                    reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT)
            ) {
                scope.launch {
                    kotlinx.coroutines.yield()
                    performPendingForwardSwap("seek")
                }
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (playWhenReady) {
                pausedSwapJob?.cancel()
                pausedSwapJob = null
            } else {
                schedulePausedSwap()
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            val c = controller ?: return
            if (playbackState == Player.STATE_BUFFERING && c.playWhenReady && pendingHandoff != null) {
                scope.launch {
                    kotlinx.coroutines.yield()
                    val c2 = controller ?: return@launch
                    if (c2.playbackState == Player.STATE_BUFFERING && c2.playWhenReady) {
                        performPendingForwardSwap("buffering")
                    }
                }
            }
        }

        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
            onSourceError(error)
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (pendingHandoff?.guid != mediaItem?.mediaId) clearPendingHandoff()
            // Re-check the newly loaded item against the download map (see
            // the observer KDoc: the cold-start restore builds on the
            // stream even when the episode is downloaded).
            scope.launch {
                kotlinx.coroutines.yield()
                val app = context.applicationContext as LofiPodApp
                evaluateSourceAgainstDownloads(app.downloadsApi.byId.value)
            }
        }
    }

    /**
     * Symmetric to [triggerDownloadHandoff] — swaps the live MediaItem from
     * a `file://` URI back to the original `http(s)://` URL when the
     * underlying download is gone or unusable (manual delete, auto-archive
     * sweep, a file the downloader is rewriting, an I/O error on read).
     * Preserves position + playWhenReady so the user doesn't notice
     * anything beyond the snackbar telling them what happened; [resume]
     * re-starts playback after an error stopped it. Clears
     * [handoffTriggeredForGuid] so a future re-download of the same
     * episode can hand off forward again.
     */
    private fun triggerReverseDownloadHandoff(
        c: MediaController,
        guid: String,
        httpUrl: String,
        reason: String,
        resume: Boolean,
    ) {
        if (swapInFlight) return
        swapInFlight = true
        try {
            val savedPosMs = c.currentPosition
            val wasPlaying = c.playWhenReady
            // Reuse existing metadata (title / artist / artwork / extras) so
            // the swap doesn't blink the UI. Extras carry feedUrl so back-nav
            // stays correct across the swap.
            val metadata = c.mediaMetadata
            val newItem = MediaItem.Builder()
                .setMediaId(guid)
                .setUri(com.lofipod.app.data.AudioUrlFixups.fix(httpUrl))
                .setMediaMetadata(metadata)
                .build()
            _transientMessages.tryEmit("Download unavailable — resuming from stream.")
            com.lofipod.app.diagnostics.AppDiagnostics.recordPlayback(
                "handoff_reverse",
                "guid=$guid at ${savedPosMs / 1000}s reason=$reason | " +
                    com.lofipod.app.diagnostics.AudioHealth.snapshot("file"),
            )
            clearPendingHandoff()
            lastIntactReverseKey = null
            c.setMediaItem(newItem, savedPosMs)
            c.prepare()
            if (wasPlaying || resume) c.play()
            // Clear the forward-handoff guard so if the user re-downloads the
            // same episode without changing tracks, the forward swap re-arms.
            handoffTriggeredForGuid = null
        } finally {
            swapInFlight = false
        }
    }

    /**
     * The stream -> file swap itself. Only reached through
     * [performPendingForwardSwap], i.e. at a boundary (see the observer
     * KDoc). [deferredMs] is how long the completed download waited for
     * that boundary — recorded so the diagnostics show the deferral working.
     */
    private fun triggerDownloadHandoff(
        c: MediaController,
        guid: String,
        localFile: java.io.File,
        reason: String,
        deferredMs: Long,
    ) {
        if (swapInFlight) return
        swapInFlight = true
        try {
            val savedPosMs = c.currentPosition
            val wasPlaying = c.playWhenReady
            // Reuse the existing MediaMetadata so the title / artist / artwork
            // don't blink during the swap.
            val metadata = c.mediaMetadata
            val newItem = MediaItem.Builder()
                .setMediaId(guid)
                .setUri(android.net.Uri.fromFile(localFile))
                .setMediaMetadata(metadata)
                .build()

            // The audible cue marks an AUDIBLE restart — only when audio was
            // meant to be playing, and not for a seek (the user just asked
            // for a jump; a beep on top would read as an error). The cue
            // uses a fresh BeepPlayer (light — buffers + a transient
            // AudioTrack per beep) and is released in finally. Off unless
            // Settings "Beep when switching to the download" is on
            // (v0.11.10: beeps off by default).
            if (wasPlaying && reason != "seek") {
                scope.launch {
                    if (!com.lofipod.app.data.Settings(context).handoffCueEnabled.first()) {
                        return@launch
                    }
                    val cuePlayer = com.lofipod.app.audio.BeepPlayer(c)
                    try {
                        cuePlayer.playHandoffCue()
                    } finally {
                        cuePlayer.release()
                    }
                }
            }
            _transientMessages.tryEmit("Now playing from the downloaded file.")
            com.lofipod.app.diagnostics.AppDiagnostics.recordPlayback(
                "handoff_forward",
                "guid=$guid at ${savedPosMs / 1000}s reason=$reason " +
                    "deferred=${deferredMs / 1000}s | " +
                    com.lofipod.app.diagnostics.AudioHealth.snapshot("http"),
            )

            // Swap. setMediaItem(item, position) bundles a seek so the player
            // prepares the new source AT savedPosMs rather than 0; saves a
            // separate seekTo call and the latency that comes with it. A
            // player parked in IDLE without an error (loaded, deliberately
            // not prepared) is left unprepared — togglePlay's IDLE branch
            // prepares on the user's play, exactly as before the swap.
            val leaveIdle = c.playbackState == Player.STATE_IDLE && c.playerError == null
            c.setMediaItem(newItem, savedPosMs)
            if (!leaveIdle) c.prepare()
            // Restore play state. ExoPlayer respects playWhenReady across a
            // setMediaItem; explicit play() is belt-and-braces in case the
            // controller's flag was reset by the swap (and the resume after
            // a stream error, where playback had stopped).
            if (wasPlaying) c.play()
        } finally {
            swapInFlight = false
        }
    }

    /**
     * Arm the autoplay-confirmation timer for [guid]. Reads the
     * `autoplayConfirmEnabled` setting first; if disabled, the autoplay
     * episode plays through with no timer (legacy behavior pre-v0.4.5).
     *
     * Schedule, anchored to [SystemClock.elapsedRealtime] at start so the
     * marks don't drift even though each beep sequence takes hundreds of
     * milliseconds:
     *   - T=60s   (first beep)  — 1 ducked beep via [BeepPlayer].
     *   - T=120s  (second beep) — 2 ducked beeps, ~333ms apart.
     *   - T=180s  (third beep)  — 3 ducked beeps.
     *   - T=190s  (auto-pause)  — pause if still on the same episode and
     *                             still playing. Guid identity guards
     *                             against a manual play having swapped the
     *                             loaded episode mid-window; the
     *                             [Player.isPlaying] check is belt-and-
     *                             suspenders, since [pause] /
     *                             [confirmAutoplayContinuation] cancel the
     *                             job before reaching the pause line.
     *
     * Calling this with an existing timer job cancels the prior one — at
     * most one autoplay timer is active at a time.
     */
    private fun maybeStartAutoplayTimer(guid: String) {
        autoplayTimerJob?.cancel()
        autoplayTimerJob = scope.launch {
            val enabled = com.lofipod.app.data.Settings(context)
                .autoplayConfirmEnabled.first()
            if (!enabled) {
                _autoplayTimer.value = null
                return@launch
            }
            val started = android.os.SystemClock.elapsedRealtime()
            val mySnapshot = AutoplayTimerState(
                episodeGuid = guid,
                startedAtElapsedMs = started,
                totalDurationMs = AUTOPLAY_CONFIRM_TOTAL_MS,
            )
            _autoplayTimer.value = mySnapshot
            // Scheduled against absolute elapsed-realtime targets rather than
            // chained relative delays — keeps the strike marks pinned at
            // 60s / 120s / 180s / 190s from autoplay start, even though the
            // beep sequences themselves take ~0.2 / ~0.7 / ~1.3 seconds and
            // would otherwise drift the schedule later in the window.
            val player = controller
            val beepPlayer = player?.let { com.lofipod.app.audio.BeepPlayer(it) }
            try {
                delayUntilElapsed(started + AUTOPLAY_CONFIRM_FIRST_BEEP_MS)
                beepPlayer?.playBeeps(1)
                delayUntilElapsed(started + AUTOPLAY_CONFIRM_SECOND_BEEP_MS)
                beepPlayer?.playBeeps(2)
                delayUntilElapsed(started + AUTOPLAY_CONFIRM_THIRD_BEEP_MS)
                beepPlayer?.playBeeps(3)
                delayUntilElapsed(started + AUTOPLAY_CONFIRM_TOTAL_MS)
                val cc = controller
                if (cc != null && cc.currentMediaItem?.mediaId == guid && cc.isPlaying) {
                    // Pre-clear the timer state BEFORE issuing pause. Otherwise
                    // [PlaybackService]'s MediaSession-callback intercept would
                    // see the timer still active and treat our own auto-pause
                    // command as a remote BT press → confirm + skip → playback
                    // would not actually pause. CAS so we don't clobber a
                    // newer timer's snapshot in the unlikely re-arm race.
                    _autoplayTimer.compareAndSet(mySnapshot, null)
                    android.util.Log.i(
                        "LofiPodPlayer",
                        "Autoplay confirmation timed out for $guid — auto-pausing"
                    )
                    cc.pause()
                }
            } finally {
                beepPlayer?.release()
                // CAS-clear so we only wipe state we still own. A newer timer
                // that superseded us (cancel + relaunch from a fresh
                // [maybeStartAutoplayTimer] / [confirmAutoplayContinuation])
                // has already replaced [mySnapshot] with its own value, and
                // our finally must not clobber that. compareAndSet returns
                // false silently in that case.
                _autoplayTimer.compareAndSet(mySnapshot, null)
            }
        }
    }

    /**
     * Suspend until [SystemClock.elapsedRealtime] reaches [targetElapsedMs],
     * computing the remaining delay each call so the schedule stays anchored
     * to an absolute reference point even if intermediate work (beep playback,
     * volume ducking) takes non-negligible time. No-op if the target is
     * already in the past.
     */
    private suspend fun delayUntilElapsed(targetElapsedMs: Long) {
        val remaining = targetElapsedMs - android.os.SystemClock.elapsedRealtime()
        if (remaining > 0) kotlinx.coroutines.delay(remaining)
    }

    /**
     * Confirm the user wants the autoplay-induced episode to keep playing.
     * Cancels the pending auto-pause and clears the countdown indicator.
     * Idempotent. Called from:
     *   - The play-button tap path during the timer ([togglePlay] above).
     *   - The MediaSession KEYCODE_MEDIA_PLAY_PAUSE intercept when a BT or
     *     vehicle transport press arrives while the timer is active
     *     (wired in PlaybackService — phase 4).
     */
    fun confirmAutoplayContinuation() = cancelAutoplayTimer()

    /** Tear down the autoplay-confirm timer without the "user confirmed"
     *  semantics — same mechanics, honest name for the cleanup call sites
     *  (episode ended, explicit pause). */
    private fun cancelAutoplayTimer() {
        autoplayTimerJob?.cancel()
        autoplayTimerJob = null
        _autoplayTimer.value = null
    }

    /**
     * True while a play/pause press — on ANY surface — should be consumed
     * as "confirm autoplay continuation" instead of acting as a pause:
     * the timer is armed, playback is live, AND the countdown has become
     * PERCEPTIBLE (the first beep has sounded; the in-app button is
     * morphed into the countdown ring). Before that moment the listener
     * has been given no signal that a press means anything special, so a
     * pause press must remain a pause press.
     *
     * The pre-v0.11.3 check (`timer != null && isPlaying`) consumed
     * presses from the moment the timer ARMED — the first 60 s of every
     * autoplay-chained episode silently ate the pause tap on the player
     * screen, the mini-player, the notification, and Bluetooth, and each
     * eaten tap "confirmed" the timer, cancelling the very auto-pause
     * that would have stopped the chain. Pressing pause made playback
     * run LONGER — field-reported as "episodes continue indefinitely and
     * the pause button doesn't work."
     */
    fun shouldConsumePlayPauseAsAutoplayConfirm(): Boolean {
        val t = _autoplayTimer.value ?: return false
        if (controller?.isPlaying != true) return false
        return android.os.SystemClock.elapsedRealtime() - t.startedAtElapsedMs >=
            AUTOPLAY_CONFIRM_FIRST_BEEP_MS
    }

    /**
     * Everything the end of an episode means, in one place: close the
     * autoplay-confirm run, drop the finished episode from the queue,
     * honor sleep-timer suppression, advance (canon → queue → feed-next),
     * and fire the deferred auto-download. Called from the natural
     * STATE_ENDED transition AND from the end-wedge watchdog arm's
     * forced path ([forceEpisodeEnd]) — devices whose pipeline never
     * delivers STATE_ENDED get the identical sequence.
     */
    private fun handleEpisodeEnded(finishedGuid: String?) {
        // The autoplay-confirm timer runs on WALL clock and knows
        // nothing about media time: an autoplay'd episode that ends
        // inside its 3:10 window used to leave the countdown ticking
        // over a dead player — morphed play button, beeps against
        // silence, and every play/pause surface still consuming
        // presses as "confirms" for minutes after playback stopped.
        // An end always closes the run; if the advance below starts
        // the next episode, IT arms a fresh timer.
        cancelAutoplayTimer()
        // Queue hygiene FIRST, regardless of which advance strategy
        // (or sleep suppression) wins below: a played-to-completion
        // episode must never replay from the queue.
        if (finishedGuid != null) {
            scope.launch(Dispatchers.IO) { queueDao.remove(finishedGuid) }
        }
        // A re-delivered end of an item that was ALREADY parked as
        // finished — a same-id re-prepare at the end position (download
        // handoff), a restored finished row whose real stream is shorter
        // than its stored duration, a late natural end after the
        // end-wedge ladder forced one. Nothing new finished: advancing
        // here would start an episode nobody asked for.
        if (finishedGuid != null && AutoplayConfirmBridge.consumeRepeatEnd(finishedGuid)) {
            com.lofipod.app.diagnostics.AppDiagnostics.recordPlayback(
                "repeat_end_ignored",
                "guid=$finishedGuid already parked finished; no advance",
            )
            return
        }
        // Sleep timer wins over every advance strategy: an
        // end-of-episode timer, or ANY timer already mid-fade,
        // means the listener asked playback to stop here — starting
        // the next episode would defeat the entire feature.
        val st = _sleepTimer.value
        if (st != null && (st.mode == SleepTimerMode.EndOfEpisode || st.fading)) {
            sleepTimerJob?.cancel()
            fireSleepPause(flush = false)
            return
        }
        // A Minutes-mode fire can race the episode's natural end:
        // fireSleepPause nulls the state, then this handler sees no
        // timer and would advance right after the sleep pause.
        if (android.os.SystemClock.elapsedRealtime() - sleepFiredAtElapsedMs < 2_000L) {
            return
        }
        // Auto-advance. If canon-order autoplay is enabled and this
        // episode has a detected scripture ref, prefer the next
        // sermon in canon order over the standard queue/feed-next
        // chain.
        scope.launch {
            if (finishedGuid != null && tryAdvanceToNextInCanon(finishedGuid)) {
                // Canon mode handled it; skip the standard advance.
                return@launch
            }
            advanceToNextInQueue(finishedGuid)
        }
        // Fire any deferred auto-download for the just-ended
        // episode. The cache has been populated by streaming;
        // DownloadManager will see the cached spans and complete
        // near-instantly without re-fetching.
        if (finishedGuid != null) {
            scope.launch { fireDeferredAutoDownload(finishedGuid) }
        }
    }

    /** Guards [onExternalPlayAtFinishedEnd] against a second press while
     *  the first press's advance is still resolving. Main thread only. */
    private var externalAdvanceInFlight = false

    /**
     * An EXTERNAL play (car head unit, Bluetooth key, Android Auto — see
     * PlaybackService's FinishedEndGuardPlayer) arrived while [guid], a
     * finished episode, sat parked at its end. Media3's default would
     * restart it from 0:00; the listener finished it, so the press means
     * "keep going", not "again". Run the advance chain (canon -> queue ->
     * kabod part order -> feed-next) and play what comes next as an
     * AUTOPLAY, so the are-you-there confirm countdown arms exactly as
     * for any unattended advance. Unlike [handleEpisodeEnded] there is no
     * sleep-timer suppression: the timer already stopped the previous
     * episode, and this press is a fresh request made after it.
     *
     * Nothing next -> stay paused at the end (no replay). Every outcome
     * lands in one `remote_play_at_end` diagnostics entry with the
     * caller's package / uid / player state from [detail].
     */
    fun onExternalPlayAtFinishedEnd(guid: String, detail: String) {
        val c = controller
        if (c == null || c.currentMediaItem?.mediaId != guid ||
            !AutoplayConfirmBridge.isParkedFinished(guid)
        ) {
            com.lofipod.app.diagnostics.AppDiagnostics.recordPlayback(
                "remote_play_at_end",
                "$detail -> stale (no longer parked on $guid), ignored",
            )
            return
        }
        if (externalAdvanceInFlight) return
        externalAdvanceInFlight = true
        scope.launch {
            val outcome = try {
                val advanced = tryAdvanceToNextInCanon(guid) ||
                    advanceToNextInQueue(guid, announceStop = false)
                if (advanced) "advanced to next (autoplay)" else "nothing next, stayed paused"
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                "advance failed: ${t.javaClass.simpleName}: ${t.message}"
            } finally {
                externalAdvanceInFlight = false
            }
            com.lofipod.app.diagnostics.AppDiagnostics.recordPlayback(
                "remote_play_at_end",
                "$detail -> $outcome",
            )
        }
    }

    /**
     * Jump to an arbitrary (episode, position). Records a jump_from checkpoint for the
     * current position before moving. Updates [pendingReturn] so the UI can offer a
     * one-tap return.
     */
    fun jumpToPosition(targetGuid: String, targetPositionMs: Long) {
        jumpToPosition(targetGuid, targetPositionMs, targetPlayedFrom = null)
    }

    /**
     * [jumpToPosition] with the feed [targetGuid] should play under when
     * the caller knows it ([consumePendingReturn]: the feed the "Return
     * to" episode was playing from when the jump left it). Null resolves
     * it like the other rebuild-from-state paths ([playedFromFeedUrlFor]).
     */
    private fun jumpToPosition(targetGuid: String, targetPositionMs: Long, targetPlayedFrom: String?) {
        val c = controller ?: return
        AutoplayConfirmBridge.clearParkedFinished()
        val currentItem = c.currentMediaItem
        val currentGuid = currentItem?.mediaId
        val currentFeed = currentItem?.mediaMetadata?.extras?.getString(EXTRA_FEED_URL)
        val currentPos = if (currentGuid != null) c.currentPosition else 0L

        if (currentGuid != null && currentPos > 0) {
            scope.launch(Dispatchers.IO) {
                checkpointDao.insert(
                    PlaybackCheckpointEntity(
                        guid = currentGuid,
                        positionMs = currentPos,
                        recordedAt = System.currentTimeMillis(),
                        reason = REASON_JUMP_FROM
                    )
                )
                checkpointDao.pruneToCount(CHECKPOINT_CAP)
            }
            _pendingReturn.value = PendingReturn(
                guid = currentGuid,
                positionMs = currentPos,
                createdAt = System.currentTimeMillis(),
                feedUrl = currentFeed,
            )
        }

        if (currentGuid == targetGuid) {
            c.seekTo(targetPositionMs)
            c.play()
        } else {
            scope.launch {
                val state = withContext(Dispatchers.IO) { dao.get(targetGuid) } ?: return@launch
                val feed = targetPlayedFrom?.takeIf { it.isNotBlank() }
                    ?: playedFromFeedUrlFor(targetGuid, currentGuid, currentFeed, state.feedUrl)
                val art = liveArtFor(feed, state.guid, state.artworkUrl)
                val ep = Episode(
                    guid = state.guid,
                    feedUrl = feed,
                    title = state.title,
                    description = null,
                    pubDateMillis = null,
                    audioUrl = state.audioUrl,
                    audioMimeType = null,
                    durationSeconds = null,
                    episodeArtworkUrl = art
                )
                playEpisode(
                    ep,
                    podcastTitle = podcastTitleFor(feed),
                    podcastArt = art,
                    forcedStartMs = targetPositionMs
                )
            }
        }
    }

    /**
     * Art for an episode rebuilt from its episode_state row: the live feed's
     * per-episode art, else (while the feed still carries the episode) the
     * live podcast art, else the row's snapshot. The snapshot is written
     * once and can be stale: a feed whose own cover was dead (CCM's Sunday
     * feeds, overridden since v0.11.11) kept that dead URL in every row.
     * The cold-start restore applies the same order.
     */
    private fun liveArtFor(feedUrl: String, guid: String, stored: String?): String? {
        val pod = (context.applicationContext as LofiPodApp).repo.cached(feedUrl) ?: return stored
        val ep = pod.episodes.find { it.guid == guid } ?: return stored
        return ep.episodeArtworkUrl ?: pod.artworkUrl ?: stored
    }

    /** Convenience for note-driven jumps. */
    fun jumpToNotePosition(noteEntry: EpisodeNoteEntryEntity) {
        jumpToPosition(noteEntry.guid, noteEntry.playbackPosMs)
    }

    /** Convenience for history-driven jumps. */
    fun jumpToCheckpoint(cp: PlaybackCheckpointEntity) {
        jumpToPosition(cp.guid, cp.positionMs)
    }

    /** Take the user back to where they were before the most recent jump. */
    fun consumePendingReturn() {
        val pr = _pendingReturn.value ?: return
        _pendingReturn.value = null
        // Back under the feed it was playing from when the jump left it
        // (spec A1: a pack part must come back as a pack part).
        jumpToPosition(pr.guid, pr.positionMs, targetPlayedFrom = pr.feedUrl)
    }

    fun dismissPendingReturn() { _pendingReturn.value = null }

    fun seekRelative(deltaMs: Long) {
        val c = controller ?: return
        AutoplayConfirmBridge.clearParkedFinished()
        c.seekTo((c.currentPosition + deltaMs).coerceAtLeast(0))
    }

    /**
     * Seek back by the player's configured seekBackIncrementMs (set on the
     * ExoPlayer in [PlaybackService]). Used by both the on-screen back button
     * and — via MediaSession — Bluetooth headphones / vehicle media controls
     * (KEYCODE_MEDIA_REWIND). Single source of truth so a future "adjustable
     * skip increments" setting only has to flow into the ExoPlayer config.
     */
    fun seekBack() {
        AutoplayConfirmBridge.clearParkedFinished()
        controller?.seekBack()
    }

    /** Forward equivalent of [seekBack]; uses seekForwardIncrementMs. */
    fun seekForward() {
        AutoplayConfirmBridge.clearParkedFinished()
        controller?.seekForward()
    }

    /**
     * Seek back to just before the end of the previous BREAK — the same
     * selected gaps the scrubber draws as cut marks; the caller supplies
     * that list (see [com.lofipod.app.audio.PauseBreaks]: the screen
     * builds it from the analyzer scan when one exists, else the live
     * tap's snapshot, so button and marks always agree). Repeated taps
     * walk back through successive breaks (the guard window excludes the
     * break just landed after). Falls back to the plain 15 s [seekBack]
     * when no break is known behind the playhead — cold start, unscanned
     * episode with an unvisited region, or content with no real gaps.
     *
     * Returns true when a break was found (UI can differentiate feedback).
     */
    fun skipBackToPreviousBreak(
        breaks: List<com.lofipod.app.audio.PauseTapProcessor.PauseSpan>,
    ): Boolean {
        if (controller == null) return false
        val target = com.lofipod.app.audio.PauseBreaks
            .targetBefore(breaks, currentPositionMs())
        return if (target != null) {
            seekTo(target)
            true
        } else {
            seekBack()
            false
        }
    }

    /**
     * ">| skip past sponsor/music section": seek forward to where the
     * audio texture returns to the episode's own speech baseline, as
     * computed by [com.lofipod.app.audio.SectionSkip] over the analyzer's
     * per-second LSTER curve. The caller supplies the episode's completed
     * analysis (the screen already holds it for the scrubber). Falls back
     * to the plain 30 s [seekForward] when no analysis exists yet, the
     * row predates the texture column, or no recovery is found ahead —
     * the button always does something sane and predictable.
     *
     * Returns true when a texture-derived target was used.
     */
    fun skipForwardPastSection(
        analysis: com.lofipod.app.audio.EpisodeAnalysis?,
    ): Boolean {
        if (controller == null) return false
        // No isNotEmpty gate on the curve: the matched-span path inside
        // targetAfter works even when the texture curve is absent (a row
        // whose spans arrived from a sibling match after a pre-v21 scan).
        val target = analysis?.let {
            com.lofipod.app.audio.SectionSkip.targetAfter(
                currentPositionMs(), it.lsterPerSec, it.pauses, it.adSpans
            )
        }
        return if (target != null) {
            seekTo(target)
            true
        } else {
            seekForward()
            false
        }
    }

    fun seekTo(positionMs: Long) {
        // Compensate the requested UI position by the chain's algorithmic
        // delay so the AUDIBLE result lands at the position the user asked
        // for. Without compensation, a tap on "1:00" lands the user's ear
        // ~46 ms before "1:00" in linear-phase mode (~6 ms in min-phase) —
        // sub-perceptible alone, but compounds visibly when seeking
        // repeatedly to a chapter marker or to a saved note position.
        // See _LOFIPOD_V1_BRIEF.md §A4.
        val latUs = PlaybackService.sharedEq.getChainLatencyUs()
        val target = positionMs + latUs / 1000L
        // Any in-app seek is deliberate navigation: a finished episode
        // parked at its end is no longer "untouched".
        AutoplayConfirmBridge.clearParkedFinished()
        controller?.seekTo(target)
    }

    /**
     * Force a Media3 audio-pipeline flush at the current position. Triggers
     * AudioProcessor.flush() on every processor in the chain (clears chain
     * state) AND drains the AudioTrack of any pre-flush PCM that was queued
     * ahead.
     *
     * Used by:
     *   - The EQ screen on phase-mode changes (v0.10.1+) — without this,
     *     the 1.5-3s of pre-switch PCM in the AudioTrack continues to play
     *     through the old mode's settings, and FIR modes can show audible
     *     contamination from the prior mode's chain state.
     *   - The optional flush-valve button in the player screen (v0.10.1+) — a
     *     manual user-triggered flush for cases where the chain seems off
     *     and a forced reset is the fastest fix.
     *
     * Mechanism: seek to currentPosition minus a small offset (default
     * 50 ms). Same-position seeks are sometimes deduped by Media3; the
     * small negative offset guarantees a real flush. Audible cost: ~50 ms
     * of audio replays. Acceptable for a manual / mode-switch action.
     */
    fun flushAudio(rewindMs: Long = 50L) {
        val c = controller ?: return
        val current = c.currentPosition
        val target = (current - rewindMs).coerceAtLeast(0L)
        c.seekTo(target)
        com.lofipod.app.diagnostics.AppDiagnostics.recordOther(
            identifier = "manual_flush",
            detail = "Force-flushed at ${current / 1000}s (rewind=${rewindMs}ms).",
        )
    }

    fun setSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.5f, 3.0f)
        // Mirror speed into AudioChainTelemetry immediately so the PerfHint
        // bridge sees the new wall-clock budget on the very next buffer. The
        // onPlaybackParametersChanged listener also writes it (covers session-
        // side originators), but writing here too closes the window between
        // setPlaybackSpeed and the listener fire.
        com.lofipod.app.audio.AudioChainTelemetry.playbackSpeed = clamped
        controller?.setPlaybackSpeed(clamped)
    }

    /**
     * Latency-compensated position for UI consumers (scrubber, time
     * readout). Subtracts the audio chain's algorithmic delay from
     * `controller.currentPosition` so the reading matches what the user is
     * audibly hearing right now.
     *
     * **Do not use this for the stall watchdog, DB persistence, or
     * checkpoints.** Those should call `controller.currentPosition`
     * directly — the watchdog's forward-progress invariant is about raw
     * frames advancing through the audio sink, and DB persistence is
     * about resuming at the same raw frame on next play (so the chain's
     * delay applies symmetrically on both sides). See
     * _LOFIPOD_V1_BRIEF.md §A4.
     */
    fun currentPositionMs(): Long {
        val raw = controller?.currentPosition ?: 0L
        val latMs = PlaybackService.sharedEq.getChainLatencyUs() / 1000L
        return (raw - latMs).coerceAtLeast(0L)
    }
    fun durationMs(): Long = controller?.duration?.takeIf { it > 0 } ?: 0L

    // ---------- Queue ----------

    /**
     * Append [ep] to the end of the queue. If nothing is currently loaded in the
     * player, optionally start playback immediately.
     */
    fun enqueue(ep: Episode, podcastTitle: String, podcastArt: String?, playIfIdle: Boolean = false) {
        scope.launch {
            withContext(Dispatchers.IO) {
                val maxPos = queueDao.maxPosition() ?: 0L
                queueDao.upsert(
                    QueueEntryEntity(
                        guid = ep.guid,
                        feedUrl = ep.feedUrl,
                        title = ep.title,
                        audioUrl = ep.audioUrl,
                        artworkUrl = ep.episodeArtworkUrl ?: podcastArt,
                        position = maxPos + STEP,
                        addedAt = System.currentTimeMillis()
                    )
                )
            }
            if (playIfIdle && controller?.currentMediaItem == null) {
                playEpisode(ep, podcastTitle, podcastArt)
            }
        }
    }

    /** Insert [ep] at the very front of the queue (next up). */
    fun enqueueNext(ep: Episode, podcastTitle: String, podcastArt: String?) {
        scope.launch {
            withContext(Dispatchers.IO) {
                val all = queueDao.getAll()
                val minPos = all.minOfOrNull { it.position } ?: 0L
                queueDao.upsert(
                    QueueEntryEntity(
                        guid = ep.guid,
                        feedUrl = ep.feedUrl,
                        title = ep.title,
                        audioUrl = ep.audioUrl,
                        artworkUrl = ep.episodeArtworkUrl ?: podcastArt,
                        position = minPos - STEP,
                        addedAt = System.currentTimeMillis()
                    )
                )
            }
        }
    }

    fun removeFromQueue(guid: String) {
        scope.launch(Dispatchers.IO) { queueDao.remove(guid) }
    }

    fun clearQueue() {
        scope.launch(Dispatchers.IO) { queueDao.clear() }
    }

    /**
     * Reorder the queue to match [orderedGuids]. Positions are rewritten dense from
     * STEP, 2*STEP, … so subsequent enqueueNext / enqueue stay well-behaved.
     */
    fun reorderQueue(orderedGuids: List<String>) {
        scope.launch(Dispatchers.IO) {
            val existing = queueDao.getAll().associateBy { it.guid }
            val rewritten = orderedGuids.mapIndexedNotNull { i, guid ->
                existing[guid]?.copy(position = (i + 1) * STEP)
            }
            queueDao.upsertAll(rewritten)
        }
    }

    /**
     * Pull the next entry (excluding [excluding]) and start playing it.
     *
     * Lookup order:
     *  1. The user's queue, lowest position first.
     *  2. If queue is empty AND auto-play-next-in-feed is enabled in settings,
     *     the next published episode in the just-finished episode's feed —
     *     defined as the most-recent (highest pubDate) episode that isn't the
     *     one we just finished and hasn't already been played to completion.
     *
     * Falls through silently when neither lookup yields anything.
     */
    /**
     * If the user has canon-order autoplay enabled AND [finishedGuid]
     * has a detected scripture ref, find the next sermon in canon order
     * and play it. Returns true if a play was issued (caller skips the
     * normal queue advance), false otherwise.
     *
     * "Next in canon" = strictly after the finished episode's start
     * passage, regardless of feed or pubDate. Driven by
     * [com.lofipod.app.data.db.EpisodeScriptureDao.nextInCanon].
     *
     * Excluded feeds (per `Settings.canonBrowseExcludedFeeds`) are NOT
     * applied here — the user explicitly opted into canon-order play
     * for the current episode's book; respecting browse-time exclusions
     * here would silently skip sermons mid-series.
     *
     * Hidden preachers (v0.11.8, `Settings.hiddenSpeakers`) ARE applied: a
     * candidate that is a hidden-preacher item of a multi-preacher pack is
     * passed over for the next one in canon order. Unlike a browse-time
     * source exclusion, hiding a preacher is the listener saying "not this
     * voice in this series", which an unattended advance must honor.
     */
    private suspend fun tryAdvanceToNextInCanon(finishedGuid: String): Boolean {
        val app = context.applicationContext as LofiPodApp
        val settings = com.lofipod.app.data.Settings(app)
        val enabled = withContext(Dispatchers.IO) {
            settings.canonAutoplayEnabled.first()
        }
        if (!enabled) return false
        // Kabod parts follow their pack's explicit part order. Canon-order
        // autoplay must not hijack a numbered series mid-run — nextInCanon
        // is cross-pack/cross-feed, so it would jump to a different
        // preacher's sermon on the adjacent passage instead of part N+1.
        // Yield exactly when part-order will actually advance; at the END
        // of a pack (nextKabodPart == null) canon proceeds, so finishing
        // the last part still continues to the next passage in canon.
        if (nextKabodPart(finishedGuid) != null) return false
        val current = withContext(Dispatchers.IO) {
            app.db.episodeScriptureDao().get(finishedGuid)
        } ?: return false
        // Use the END passage as the "current position" so the next sermon
        // genuinely starts after this one. Fall back to start if endCh is
        // missing.
        val ch = current.endCh ?: current.startCh ?: return false
        val v = current.endV ?: current.startV ?: 0
        val next = nextPlayableInCanon(
            book = current.book,
            ch = ch,
            v = v,
            excludeGuid = finishedGuid,
            settings = settings,
        ) ?: run {
            // End of book reached. Clear the flag so the user isn't
            // stuck in canon mode for the next session and surprised
            // by it on a different episode.
            withContext(Dispatchers.IO) { settings.setCanonAutoplayEnabled(false) }
            return false
        }
        // Canon advance is autoplay-induced — without this flag the play
        // skips the autoplay-confirmation window + the delayed auto-download
        // path, both of which exist precisely for unattended advances.
        lastPlayWasAutoplay = true
        playEpisode(ep = next.episode, podcastTitle = next.podcastTitle, podcastArt = next.podcastArt)
        return true
    }

    /** A canon-order successor, resolved into something [playEpisode] can play. */
    private class CanonNext(val episode: Episode, val podcastTitle: String, val podcastArt: String?)

    /**
     * Canon-order successor of (book, [ch]:[v]) that isn't a hidden-
     * preacher pack item and can actually be played, or null at the end of
     * the book. Walks
     * [com.lofipod.app.data.db.EpisodeScriptureDao.nextInCanonPage] page by
     * page so a run of hidden candidates (a preacher with dozens of
     * sermons hidden) can't be mistaken for the end of the book — which
     * would also switch canon autoplay off. With nothing hidden anywhere
     * the first playable row of the first page wins, i.e. the old
     * nextInCanon result (now with a guid tiebreak between sermons that
     * start on the same verse).
     *
     * Playable ([canonCandidateEpisode]): episode_scripture rows exist for
     * episodes nobody has touched — every kabod pack item, and RSS
     * episodes the scripture tagger indexed — so a candidate often has no
     * episode_state row to rebuild from. It is then built from its pack
     * (by its episode_kabod row) or from the cached feed that lists it.
     * One that can't be built at all is passed over for the next
     * candidate, with a diagnostics breadcrumb; it used to end the canon
     * advance silently and drop the listener into a date walk of the
     * finished episode's feed.
     */
    private suspend fun nextPlayableInCanon(
        book: String,
        ch: Int,
        v: Int,
        excludeGuid: String,
        settings: com.lofipod.app.data.Settings,
    ): CanonNext? {
        val app = context.applicationContext as LofiPodApp
        val scriptureDao = app.db.episodeScriptureDao()
        val stored = withContext(Dispatchers.IO) { settings.hiddenSpeakers.first() }
        val hiddenByPack = HashMap<String, Set<String>>()
        val feedIndex = CanonFeedIndex(app)
        val unplayable = ArrayList<String>()
        var cursorCh = ch
        var cursorV = v
        var afterGuid: String? = null
        repeat(CANON_SCAN_MAX_PAGES) {
            val page = withContext(Dispatchers.IO) {
                scriptureDao.nextInCanonPage(
                    book = book, ch = cursorCh, v = cursorV, afterGuid = afterGuid,
                    excludeGuid = excludeGuid, limit = CANON_SCAN_PAGE,
                )
            }
            if (page.isEmpty()) {
                recordCanonUnplayableEnd(book, unplayable)
                return null
            }
            val guids = page.map { it.guid }
            val (kabodRows, stateRows) = withContext(Dispatchers.IO) {
                app.db.episodeKabodDao().getByGuids(guids).associateBy { it.guid } to
                    dao.getByGuids(guids).associateBy { it.guid }
            }
            // Nobody hidden in any pack -> no pack needs loading for it.
            if (stored.isNotEmpty()) {
                for (packId in kabodRows.values.map { it.packId }.distinct()) {
                    if (packId !in hiddenByPack) {
                        hiddenByPack[packId] = hiddenPreachersForPack(packId, stored)
                    }
                }
            }
            val pick = com.lofipod.app.data.PreacherFilter.firstPlayableCanonCandidate(
                candidates = page.map { s ->
                    val k = kabodRows[s.guid]
                    com.lofipod.app.data.PreacherFilter.CanonCandidate(
                        guid = s.guid,
                        packId = k?.packId,
                        speaker = k?.speaker,
                        playFeedUrl = stateRows[s.guid]?.feedUrl,
                    )
                },
                hiddenForPack = { packId -> hiddenByPack[packId].orEmpty() },
                onUnplayable = { unplayable.add(it.guid) },
            ) { cand ->
                canonCandidateEpisode(cand.guid, stateRows[cand.guid], kabodRows[cand.guid], feedIndex)
            }
            if (pick != null) {
                if (unplayable.isNotEmpty()) {
                    com.lofipod.app.diagnostics.AppDiagnostics.recordPlayback(
                        "canon_skip",
                        "passed over ${unplayable.size} unplayable canon candidate(s) in $book " +
                            "(${unplayable.take(3).joinToString()}) for ${pick.first.guid}",
                    )
                }
                return pick.second
            }
            if (page.size < CANON_SCAN_PAGE) {
                recordCanonUnplayableEnd(book, unplayable)
                return null
            }
            val last = page.last()
            cursorCh = last.startCh ?: return null
            cursorV = last.startV ?: 0
            afterGuid = last.guid
        }
        recordAutoplayStop(
            "canon scan gave up after ${CANON_SCAN_MAX_PAGES * CANON_SCAN_PAGE} " +
                "hidden-preacher or unplayable candidates in $book " +
                "(${unplayable.size} unplayable)"
        )
        return null
    }

    /**
     * The canon scan reached the end of [book] having passed over
     * [unplayable] candidates: leave the dead end readable in diagnostics
     * (the caller then switches canon autoplay off, as at any end of book).
     */
    private fun recordCanonUnplayableEnd(book: String, unplayable: List<String>) {
        if (unplayable.isEmpty()) return
        recordAutoplayStop(
            "canon: no playable episode left in $book; ${unplayable.size} candidate(s) " +
                "had no state row and were in no loaded pack or feed " +
                "(${unplayable.take(3).joinToString()})"
        )
    }

    /**
     * Something to play for canon candidate [guid], or null when there is
     * no way to build one:
     *  1. its episode_state row ([state]) — the feed it was played under
     *     before, exactly as the canon advance always did;
     *  2. else its pack, by its episode_kabod row ([kabod]) — the bundled
     *     pack lists it, and the play runs in pack context (spec A1: a
     *     cross-listed sermon reached this way is the pack's part);
     *  3. else whichever hydrated feed lists the guid ([feedIndex]).
     */
    private suspend fun canonCandidateEpisode(
        guid: String,
        state: EpisodeStateEntity?,
        kabod: com.lofipod.app.data.db.EpisodeKabodEntity?,
        feedIndex: CanonFeedIndex,
    ): CanonNext? {
        if (state != null) {
            val ep = Episode(
                guid = state.guid,
                feedUrl = state.feedUrl,
                title = state.title,
                description = null,
                pubDateMillis = null,
                audioUrl = state.audioUrl,
                audioMimeType = null,
                durationSeconds = null,
                episodeArtworkUrl = liveArtFor(state.feedUrl, state.guid, state.artworkUrl),
            )
            return CanonNext(ep, podcastTitleFor(ep.feedUrl), ep.episodeArtworkUrl)
        }
        val app = context.applicationContext as LofiPodApp
        if (kabod != null) {
            val packFeedUrl = com.lofipod.app.data.PreacherFilter.packFeedUrl(kabod.packId)
            val pack = app.repo.cached(packFeedUrl)
                ?: app.kabodLoader.loadIntoCache(packFeedUrl)
            pack?.episodes?.find { it.guid == guid }?.let {
                return CanonNext(it, pack.title, pack.artworkUrl)
            }
        }
        val (pod, ep) = feedIndex.find(guid) ?: return null
        return CanonNext(ep, pod.title, pod.artworkUrl)
    }

    /**
     * guid -> (podcast, episode) over every cached feed, built once per
     * canon scan and only if a candidate needs it (after disk hydration,
     * so a cold-start advance sees the feeds too). First feed wins for a
     * guid listed twice.
     */
    private class CanonFeedIndex(private val app: LofiPodApp) {
        private var index: Map<String, Pair<Podcast, Episode>>? = null

        suspend fun find(guid: String): Pair<Podcast, Episode>? {
            val idx = index ?: run {
                app.repo.hydrateFromDisk()
                val pods = app.repo.allCached()
                withContext(Dispatchers.Default) {
                    val out = HashMap<String, Pair<Podcast, Episode>>()
                    for (pod in pods) for (ep in pod.episodes) out.putIfAbsent(ep.guid, pod to ep)
                    out
                }
            }.also { index = it }
            return idx[guid]
        }
    }

    /**
     * The hidden preachers that apply to pack [packId] right now — the
     * stored names filtered through [com.lofipod.app.data.PreacherFilter.effectiveHidden]
     * against the pack's current preachers (so a renamed or single-
     * preacher pack never filters). Skips loading the pack entirely when
     * nothing is stored for it, the overwhelmingly common case.
     */
    private suspend fun hiddenPreachersForPack(
        packId: String,
        stored: Map<String, Set<String>>,
    ): Set<String> {
        val feedUrl = com.lofipod.app.data.PreacherFilter.packFeedUrl(packId)
        val storedHere = stored[feedUrl]
        if (storedHere.isNullOrEmpty()) return emptySet()
        val app = context.applicationContext as LofiPodApp
        val pack = app.repo.cached(feedUrl)
            ?: app.kabodLoader.loadIntoCache(feedUrl)
            ?: return emptySet()
        return com.lofipod.app.data.PreacherFilter.effectiveHidden(
            com.lofipod.app.data.PreacherFilter.preachersOf(pack.episodes.map { it.speaker }),
            storedHere,
        )
    }

    /**
     * The feed [guid] is playing (or last played) under: the loaded
     * MediaItem's feed extra when [guid] is the current item — what the
     * listener actually tapped — then the last-started play's record when
     * it names [guid], else its episode_state row. A sermon cross-listed
     * in a church feed and a kabod pack shares one guid (spec amendment
     * A1) and its state row keeps whichever feedUrl created it, so the row
     * alone can't say which context the listener is in.
     */
    private suspend fun playbackFeedUrlOf(guid: String): String? {
        val item = controller?.currentMediaItem
        val liveFeed = item?.mediaMetadata?.extras?.getString(EXTRA_FEED_URL)
        val liveAnswers = item?.mediaId == guid && !liveFeed.isNullOrBlank()
        com.lofipod.app.data.PreacherFilter.playedFromFeedUrl(
            guid = guid,
            liveGuid = item?.mediaId,
            liveFeedUrl = liveFeed,
            lastPlay = if (liveAnswers) null else lastPlayFeedRecord(),
            stateFeedUrl = null,
        )?.let { return it }
        return withContext(Dispatchers.IO) { dao.get(guid)?.feedUrl }
    }

    /**
     * [guid]'s episode_kabod row when it is a NUMBERED part being played
     * from its own pack; null for non-kabod episodes, unnumbered rows, and
     * a cross-listed sermon played from its church feed (A1) — that one
     * follows the feed's own autoplay order, not the pack's part order.
     */
    private suspend fun packPartContext(guid: String): com.lofipod.app.data.db.EpisodeKabodEntity? {
        val app = context.applicationContext as LofiPodApp
        val row = withContext(Dispatchers.IO) { app.db.episodeKabodDao().get(guid) }
            ?: return null
        if (row.partNumber == null) return null
        val playedFrom = playbackFeedUrlOf(guid)
        if (!com.lofipod.app.data.PreacherFilter.isPackContext(playedFrom, row.packId)) return null
        return row
    }

    private class KabodNextPart(val episode: Episode, val pack: Podcast)

    /**
     * Next unplayed part of the same kabod pack, in the pack author's
     * explicit part order — or null when [finishedGuid] isn't a numbered
     * kabod part played from its pack ([packPartContext]), it was the last
     * remaining part, or the pack can't be loaded. Hydrates the repo cache
     * from the bundled asset on a miss (the service can outlive the UI
     * that originally cached the pack). Metadata rows whose guid is
     * missing from the loaded pack (DB vs asset drift after a pack update)
     * are skipped rather than halting the series at the gap, and so are
     * parts by a preacher the listener hid in this pack (v0.11.8) — the
     * series carries on with the next visible preacher's part.
     *
     * Shared by the part-order advance in [advanceToNextInQueue] and by
     * [tryAdvanceToNextInCanon]'s yield check — canon defers to part
     * order exactly when this returns non-null and takes over at the end
     * of the (visible) pack.
     */
    private suspend fun nextKabodPart(finishedGuid: String): KabodNextPart? {
        val app = context.applicationContext as LofiPodApp
        val kabodMeta = packPartContext(finishedGuid) ?: return null
        val finishedPart = kabodMeta.partNumber ?: return null
        val packFeedUrl = com.lofipod.app.data.PreacherFilter.packFeedUrl(kabodMeta.packId)
        val pack = app.repo.cached(packFeedUrl)
            ?: app.kabodLoader.loadIntoCache(packFeedUrl)
            ?: return null
        val packMeta = withContext(Dispatchers.IO) {
            app.db.episodeKabodDao().getForPack(kabodMeta.packId)
        }
        val doneGuids = withContext(Dispatchers.IO) {
            // Durable completion: a part the listener finished and later
            // dipped back into (playhead mid-way) is still done.
            dao.getByGuids(pack.episodes.map { it.guid })
                .filter { it.completedAt > 0 }
                .map { it.guid }
                .toSet()
        }
        val stored = withContext(Dispatchers.IO) {
            com.lofipod.app.data.Settings(app).hiddenSpeakers.first()
        }
        val hidden = com.lofipod.app.data.PreacherFilter.effectiveHidden(
            com.lofipod.app.data.PreacherFilter.preachersOf(pack.episodes.map { it.speaker }),
            stored[packFeedUrl],
        )
        // The first later, unfinished, visible part that exists in the
        // loaded pack wins. Unnumbered rows never qualify (SQLite sorts
        // NULL partNumbers FIRST, so the old "(n ?: MAX) > finished"
        // filter would have let one jump the queue). Speaker from the
        // loaded pack first — the same value the hidden set and the
        // Episodes chips were computed from — then the DB row.
        val speakerByGuid = pack.episodes.associate { it.guid to it.speaker }
        val nextGuid = com.lofipod.app.data.PreacherFilter.nextPartGuid(
            parts = packMeta.map {
                com.lofipod.app.data.PreacherFilter.PartCandidate(
                    guid = it.guid,
                    partNumber = it.partNumber,
                    speaker = speakerByGuid[it.guid] ?: it.speaker,
                )
            },
            finishedGuid = finishedGuid,
            finishedPart = finishedPart,
            doneGuids = doneGuids,
            availableGuids = pack.episodes.mapTo(HashSet()) { it.guid },
            hidden = hidden,
        ) ?: return null
        val ep = pack.episodes.find { it.guid == nextGuid } ?: return null
        return KabodNextPart(ep, pack)
    }

    /**
     * Queue -> kabod part order -> feed-next. Returns true when a next
     * episode was started. [announceStop] = false suppresses the
     * "Autoplay stopped" snackbars (the external-PLAY-at-finished-end path
     * runs this from a car or headset press, possibly with no UI showing;
     * its dead ends are recorded in diagnostics instead).
     */
    private suspend fun advanceToNextInQueue(
        excluding: String?,
        announceStop: Boolean = true,
    ): Boolean {
        val app = context.applicationContext as LofiPodApp

        val queueNext = withContext(Dispatchers.IO) {
            if (excluding != null) queueDao.remove(excluding)
            queueDao.nextAfter(excludingGuids = listOfNotNull(excluding))
        }

        if (queueNext != null) {
            // Same hydrate-then-kabod-fallback lookup the feed-next walk
            // below uses: a bare cached() misses whenever this process
            // hasn't primed the feed yet (the service outlived the UI, a
            // car-triggered advance after a cold start) and kabod packs
            // are never in the RSS cache — the queued episode then played
            // from the stub below with an empty podcast title and no
            // description. The stub stays as the last resort.
            app.repo.hydrateFromDisk()
            val cached = app.repo.cached(queueNext.feedUrl)
                ?: app.kabodLoader.takeIf { it.isKabodFeed(queueNext.feedUrl) }
                    ?.loadIntoCache(queueNext.feedUrl)
            val ep = cached?.episodes?.find { it.guid == queueNext.guid } ?: Episode(
                guid = queueNext.guid,
                feedUrl = queueNext.feedUrl,
                title = queueNext.title,
                description = null,
                pubDateMillis = null,
                audioUrl = queueNext.audioUrl,
                audioMimeType = null,
                durationSeconds = null,
                episodeArtworkUrl = queueNext.artworkUrl
            )
            lastPlayWasAutoplay = true
            playEpisode(ep, cached?.title ?: "", cached?.artworkUrl ?: queueNext.artworkUrl)
            return true
        }

        // Queue empty — fall back to the next episode in the same feed if the
        // user has the setting on.
        val settings = com.lofipod.app.data.Settings(app)
        val enabled = settings.autoPlayNextInFeed.first()
        if (!enabled || excluding == null) {
            if (!enabled) recordAutoplayStop("autoPlayNextInFeed is off")
            return false
        }

        // Kabod packs advance by PART ORDER, not pubDate. An exposition
        // series is authored as parts 1..N (possibly multi-preacher, where
        // pubDates aren't even monotonic with the passage order), so the
        // pubDate walk below — built for reverse-chronological RSS lists —
        // can jump around the series. partNumber is the pack author's
        // explicit "what comes next," so when the finished episode carries
        // one, honor it. The direction toggle deliberately doesn't apply:
        // "next" in a numbered series only ever means the next part.
        // Only when it is playing FROM the pack: the same guid played from
        // its church feed (a cross-listed sermon, spec amendment A1) walks
        // that feed below instead — packPartContext returns null for it.
        val kabodMeta = packPartContext(excluding)
        if (kabodMeta != null) {
            val next = nextKabodPart(excluding)
            if (next != null) {
                lastPlayWasAutoplay = true
                playEpisode(next.episode, next.pack.title, next.pack.artworkUrl)
                return true
            } else {
                recordAutoplayStop(
                    "end of kabod pack ${kabodMeta.packId} " +
                        "(or pack asset unreadable, or every later unfinished part " +
                        "is by a hidden preacher) after part ${kabodMeta.partNumber}"
                )
                if (announceStop) _transientMessages.tryEmit("Autoplay stopped: end of the pack.")
            }
            // End of the pack (or pack asset unreadable): stop rather than
            // falling through — the pubDate walk is never a valid order for
            // a numbered series, and a completed series shouldn't loop back
            // through itself in date order.
            return false
        }

        // The feed the finished episode was PLAYED from (the loaded item's
        // feed extra), falling back to its state row. A cross-listed sermon
        // (A1) can have a state row under the pack while being played from
        // its church feed — walking the row's feed would date-walk the pack.
        val finishedFeedUrl = playbackFeedUrlOf(excluding)
            ?: run {
                recordAutoplayStop("no episode_state row for finished guid $excluding")
                return false
            }
        // The walk needs the feed's episode list. A bare cached() lookup was
        // the original code here, and it left feed-next silently dead in two
        // real cases: the in-memory cache isn't hydrated yet this process
        // (the episode outlived the catalog visit that would have primed
        // it), and kabod:// packs, whose synthetic feeds are NEVER in the
        // RSS disk cache — they hydrate only through KabodAssetLoader.
        // Every other cached() consumer (EpisodesScreen, the note-link
        // resolver in MainActivity) already awaits disk hydration and falls
        // back to the kabod loader; this call site predated those fixes and
        // was the one place the pattern was missing.
        app.repo.hydrateFromDisk()
        val pod = app.repo.cached(finishedFeedUrl)
            ?: app.kabodLoader.takeIf { it.isKabodFeed(finishedFeedUrl) }
                ?.loadIntoCache(finishedFeedUrl)
            ?: run {
                recordAutoplayStop("feed not loaded: $finishedFeedUrl")
                return false
            }

        val playedGuids = withContext(Dispatchers.IO) {
            // Anything previously played to completion gets skipped — keeps the
            // auto-advance from looping the user back through episodes they
            // already finished. Durable completedAt: replaying a finished
            // episode for a minute no longer makes it "unplayed" again.
            dao.getByGuids(pod.episodes.map { it.guid })
                .filter { it.completedAt > 0 }
                .map { it.guid }
                .toSet()
        }

        // Direction-aware "next adjacent" walk. Episode list in the UI is
        // sorted newest-first by pubDate, so:
        //   directionUp = true  → look for the immediately-newer unplayed episode
        //                         (smallest pubDate strictly greater than the
        //                         finished one). If none, autoplay stops.
        //   directionUp = false → look for the immediately-older unplayed episode
        //                         (largest pubDate strictly less than the
        //                         finished one). If none, autoplay stops.
        // This deliberately avoids wrapping around the ends of the list — when
        // the listener reaches a boundary, we let them choose what to do next.
        val directionUp = settings.autoplayDirectionUp.first()
        val finished = pod.episodes.firstOrNull { it.guid == excluding }
        val finishedPub = finished?.pubDateMillis
        val unplayed = pod.episodes.filter { it.guid != excluding && it.guid !in playedGuids }
        // Wrapped in parens so `?: return` binds to the whole when-result;
        // without them, Kotlin parses the elvis as part of the last branch.
        val candidate = (when {
            finishedPub == null -> {
                // Source has no pubDate for the finished episode — fall back
                // to the pre-direction default (absolute newest unplayed) so
                // we don't just refuse to advance on broken metadata.
                unplayed.maxByOrNull { it.pubDateMillis ?: Long.MIN_VALUE }
            }
            directionUp -> unplayed
                .filter { (it.pubDateMillis ?: Long.MIN_VALUE) > finishedPub }
                .minByOrNull { it.pubDateMillis ?: Long.MAX_VALUE }
            else -> unplayed
                .filter { (it.pubDateMillis ?: Long.MAX_VALUE) < finishedPub }
                .maxByOrNull { it.pubDateMillis ?: Long.MIN_VALUE }
        }) ?: run {
            // Boundary of the feed in the configured direction (or every
            // remaining episode is already played). The no-wraparound stop
            // is deliberate — but it must never again be a silent one:
            // leave a breadcrumb and tell the listener why the player is
            // about to go quiet.
            recordAutoplayStop(
                "no ${if (directionUp) "newer" else "older"} unplayed episode " +
                    "after $excluding in $finishedFeedUrl"
            )
            if (announceStop) {
                _transientMessages.tryEmit(
                    "Autoplay stopped: no unplayed episode left in that direction."
                )
            }
            return false
        }

        lastPlayWasAutoplay = true
        playEpisode(candidate, pod.title, pod.artworkUrl)
        return true
    }

    /**
     * Diagnostics breadcrumb for every path that ends an autoplay advance
     * without starting anything. The advance chain has many legitimate dead
     * ends (feed boundaries, settings, missing metadata), and every one of
     * them used to be a bare `return` — indistinguishable, after the fact,
     * from a bug. One line in the playback ring turns "autoplay just stops
     * sometimes" into a readable trail on the diagnostics screen.
     */
    private fun recordAutoplayStop(detail: String) {
        com.lofipod.app.diagnostics.AppDiagnostics.recordPlayback("autoplay_stop", detail)
    }

    /**
     * Record a "promoted to most-excellent" checkpoint for [guid]. Position is
     * the live player position when the promoted episode is the one currently
     * loaded; otherwise the saved position from episode_state (0 if no row
     * exists yet — a tap on the history row will then play from the start,
     * which is fine for promotions made before the episode is ever played).
     *
     * Fired by the heart-cycle UI whenever an episode transitions into tier 2
     * so the global history captures the moment each standout was anointed.
     */
    fun recordMostExcellentPromotion(guid: String) {
        val livePos = controller?.let { c ->
            if (c.currentMediaItem?.mediaId == guid) c.currentPosition else null
        }
        scope.launch(Dispatchers.IO) {
            val pos = livePos ?: (dao.get(guid)?.positionMs ?: 0L)
            checkpointDao.insert(
                PlaybackCheckpointEntity(
                    guid = guid,
                    positionMs = pos,
                    recordedAt = System.currentTimeMillis(),
                    reason = REASON_PROMOTED_TO_MOST_EXCELLENT
                )
            )
            checkpointDao.pruneToCount(CHECKPOINT_CAP)
        }
    }

    companion object {
        /** Key under which [playEpisode] / [restoreLastEpisodeIfNeeded] stash
         *  the current episode's feed URL inside the MediaMetadata extras
         *  bundle, so [pushState] can surface it on [PlayerState.currentFeedUrl]
         *  for feed-aware back-nav in MainActivity. Read-only from outside;
         *  the controller owns both the write and the read. */
        const val EXTRA_FEED_URL = "feed_url"

        const val SESSION_GAP_MS = 30L * 60 * 1000        // 30 min
        const val CHECKPOINT_CAP = 200
        /** Canon autoplay's hidden-preacher scan: candidates per page, and
         *  the page cap (a whole book's worth — John's densest packs are a
         *  few hundred sermons) so a pathological hidden set can't spin. */
        private const val CANON_SCAN_PAGE = 50
        private const val CANON_SCAN_MAX_PAGES = 20
        /**
         * Time after an auto-downloaded episode finishes playing before
         * its download is eligible for removal. User spec — episodes the
         * user didn't manually download should free up disk shortly after
         * they're done with them, but not immediately (so a quick
         * re-listen doesn't have to re-fetch the file).
         */
        const val AUTO_DOWNLOAD_FINISHED_TTL_MS = 60L * 60 * 1000   // 1 hour

        /**
         * Time after an auto-downloaded episode was last touched (whichever
         * is later: the auto-download fire, or the most recent playback
         * tick) before an UNFINISHED episode's auto-download is eligible
         * for removal. Longer than the finished TTL because not finishing
         * is ambiguous — user might come back to it — but bounded so
         * orphaned auto-downloads don't accumulate forever on disk for
         * episodes the user lost interest in.
         */
        const val AUTO_DOWNLOAD_UNFINISHED_TTL_MS = 32L * 60 * 60 * 1000   // 32 hours
        const val REASON_JUMP_FROM = "jump_from"
        const val REASON_SESSION_END = "session_end"
        const val REASON_PROMOTED_TO_MOST_EXCELLENT = "promoted_to_most_excellent"

        /** Stall watchdog poll period. 1 s — twice as frequent as v0.6.16
         *  so the user sees the indicator + snackbar within a second of
         *  the watchdog deciding to act. CPU cost is negligible (one
         *  position read + a few comparisons per second). */
        private const val STALL_POLL_INTERVAL_MS = 1_000L

        /** No-forward-progress duration that counts as a stall. Tightened
         *  from 10 s (v0.6.16) → 6 s after a user report of "almost
         *  immediate" cycling on a downloaded episode at 2x. The cycling
         *  has a ~5 s period; 6 s catches the first complete cycle
         *  without false-positive on legitimate buffering. */
        private const val STALL_THRESHOLD_MS = 6_000L

        /**
         * THE "at the end" tolerance, shared by every end-aware decision:
         * togglePlay's replay-at-end branch, the end-wedge arm E gate, and
         * the service's parked-finished bookkeeping (a seek landing
         * further than this before the end means the listener moved off
         * the finished end). These used to disagree (2 s vs 3 s), so a
         * position 2.5 s short of the end was "at the end" to the
         * watchdog but "mid-episode" to the play button — which resumed
         * the last seconds instead of replaying. Wide enough to catch a
         * sink freezing a breath short of the end; far narrower than any
         * position a genuine mid-episode stall could occupy.
         */
        const val END_PROXIMITY_MS = 3_000L

        /** Arm E gate — an alias of [END_PROXIMITY_MS], kept by name for
         *  the watchdog code that reads it. */
        private const val END_WEDGE_PROXIMITY_MS = END_PROXIMITY_MS

        /**
         * How far before the end a FINISHED episode is parked on a
         * cold-start restore. Inside [END_PROXIMITY_MS] so an in-app play
         * reads it as "at the end" and replays from the top, yet short of
         * the end so the restored player prepares to READY (paused, with
         * a real position to show) instead of racing straight to ENDED.
         */
        private const val RESTORE_FINISHED_BACKOFF_MS = 1_500L

        /** [undoMarkedUnplayed] acts only while the playhead is still
         *  within this of the 0:00 the rewind left it at. */
        private const val UNDO_REWIND_SLACK_MS = 1_000L

        /**
         * A FINISHED episode (durable completedAt) that is being listened
         * to again and is mid-way through that replay: the playhead was
         * saved AFTER the completion (lastPlayed > completedAt) and sits
         * away from the end. Such a row is resumable — a tap continues the
         * re-listen at its saved position and a cold start restores it
         * there, unparked — instead of being treated as "finished, sitting
         * at its end" (start over from 0 / park at the end). Before durable
         * completion a replay that moved the playhead off the end simply
         * stopped counting as played, so both paths resumed it; without
         * this, a 25-minute re-listen of a sermon restarted at 0:00 on the
         * next tap and a mid-replay process death parked it at the end.
         *
         * Deliberately excludes the rows that SHOULD start over or park:
         *   - migrated / naturally finished rows: lastPlayed == completedAt
         *     or the playhead pinned to the duration;
         *   - Mark as played: completedAt is later than the last play;
         *   - a replay that finished again: completedAt keeps the FIRST
         *     completion, but the playhead is pinned to the end;
         *   - forceEpisodeEnd: writes the same `now` to both columns.
         *
         * Shared with the Episodes row (progress line + "Resume" label) so
         * the row always says what a tap will do.
         */
        fun isReplayInProgress(
            completedAt: Long,
            lastPlayedMillis: Long,
            positionMs: Long,
            durationMs: Long,
        ): Boolean =
            completedAt > 0 &&
                lastPlayedMillis > completedAt &&
                positionMs > 0 &&
                // Unknown duration: no way to tell a mid-replay playhead
                // from one re-pinned at a second completion (saveEnded on a
                // duration-less source writes the raw position), so such a
                // row starts over rather than resuming at its tail and
                // autoplaying on.
                durationMs > 0 &&
                positionMs < durationMs - END_PROXIMITY_MS

        /** [isReplayInProgress] for a stored row. */
        internal fun isReplayInProgress(s: EpisodeStateEntity): Boolean =
            isReplayInProgress(s.completedAt, s.lastPlayedMillis, s.positionMs, s.durationMs)

        /** How long [PlayerState.isStalled] stays true after a recovery
         *  seek before it's auto-cleared. Long enough for the user to see
         *  the indicator + read the snackbar; short enough that the ring
         *  doesn't linger past the recovery itself if it succeeded. */
        private const val STALL_INDICATOR_LINGER_MS = 2_000L

        /** Minimum gap between stall snackbars. Stops a chronic-stall
         *  cycle from spamming the user every recovery — first occurrence
         *  fires the message, the next ~30 s of stalls just get the
         *  indicator + diagnostics log. */
        private const val STALL_MESSAGE_THROTTLE_MS = 30_000L

        /** How long the player can sit in `STATE_BUFFERING` with
         *  `playWhenReady=true` before arm B of the watchdog flags it as a
         *  stall. Longer than [STALL_THRESHOLD_MS] because legitimate
         *  buffering on a far scrub or first play of a remote stream can
         *  legitimately take several seconds — but on a downloaded local
         *  file 8 s of buffering means the renderer chain is wedged. */
        private const val BUFFERING_STALL_THRESHOLD_MS = 8_000L

        /** How far back to seek when force-flushing on a stall. A
         *  same-position seek can be deduped by Media3 / the audio sink
         *  and produce no flush at all (which is exactly what made the
         *  previous `seekTo(currentPosition)` recovery silently fail in
         *  some cases). 100 ms guarantees a real flush + a brief replay
         *  of the audio likely missed during the stall. */
        private const val STALL_RECOVERY_REWIND_MS = 100L

        /** Sticky oscillation window (arm C). 30 seconds is long enough
         *  that a couple of BUFFERING↔READY cycles aggregate into a clear
         *  signal but short enough that the user doesn't sit through more
         *  than half a minute of borked playback before recovery fires. */
        private const val STALL_STICKY_WINDOW_MS = 30_000L

        /** Minimum samples in the ring before arm C is allowed to evaluate.
         *  At one sample per [STALL_POLL_INTERVAL_MS] this is ~20 seconds
         *  of accumulated history — enough that initial-buffer / first-
         *  seek windows don't false-positive on slow start. */
        private const val STALL_STICKY_MIN_SAMPLES = 20

        /** Below this ratio of (actual advance / expected advance @ speed),
         *  arm C considers the player stuck. 0.30 = "advanced less than
         *  30% of what playback at the configured speed should have
         *  produced over the window." Picked so steady normal playback
         *  (ratio ~1.0) and even legitimate single-buffer hiccups (~0.85)
         *  stay clear, while the user-reported 3-5s repeat patterns
         *  (ratio typically 0.10-0.20) trip clearly. */
        private const val STALL_STICKY_MIN_ADVANCE_RATIO = 0.30

        /** Watchdog gate 1: audio counts as "still flowing" while at least
         *  this fraction of the real-time-expected PCM frames entered the
         *  chain over an arm's window. Steady playback sits at ~1.0 (more
         *  with skip-silence, which drops frames downstream of the
         *  counter); a wedged chain at ~0. Half is far from both. */
        private const val FRAMES_FLOWING_MIN_RATIO = 0.5

        /** Frame-flow ring length in watchdog ticks (1 s each). */
        private const val FRAME_FLOW_RING = 40

        /** Watchdog gate 2: an http(s) stream with less than this buffered
         *  ahead of the playhead is network-starved. Just above Media3's
         *  5 s bufferForPlaybackAfterRebuffer (PlaybackService), the point
         *  at which ExoPlayer itself would resume — so BUFFERING with more
         *  than this in hand is a wedge, not a wait. */
        private const val HEALTHY_BUFFER_AHEAD_MS = 6_000L

        /** Minimum gap between `stall_suppressed` diagnostics entries. */
        private const val SUPPRESSED_TRIP_LOG_THROTTLE_MS = 60_000L

        /** How long a pause must last before a pending stream -> file swap
         *  runs. Outlasts BeepPlayer's duck-pause (~0.4 s per beep) and a
         *  quick pause/resume, so neither turns into a reload. */
        private const val PAUSED_SWAP_SETTLE_MS = 1_500L

        /** No forward swap this close to the end of the media: nothing is
         *  gained, and a reload at the end risks re-running end handling. */
        private const val HANDOFF_END_MARGIN_MS = 5_000L

        /** One error-driven source swap per guid per this window, so a
         *  source broken both ways can't ping-pong stream <-> file. */
        private const val SOURCE_ERROR_SWAP_COOLDOWN_MS = 60_000L

        /** A YouTube resolve failure older than this isn't taken as the
         *  reason for the current player error. */
        private const val YT_FAILURE_FRESH_MS = 2 * 60_000L

        /** Same item, same failure kind: snackbar again only after this. */
        private const val YT_SNACK_REPEAT_MS = 10 * 60_000L

        /** PlaybackException codes in the I/O family (2000-2999). */
        private val IO_ERROR_CODES = 2000..2999

        /** Delay before firing an autoplay-induced auto-download. Gives
         *  the player's streaming socket time to ramp up and the DSP
         *  chain time to settle past the initial-buffer cost spike
         *  before opening a second HTTP socket to the same CDN. 15 s is
         *  the sweet spot: long enough that the player has stabilized,
         *  short enough that the download still completes well before
         *  most podcast episodes end. Manual user-tap plays bypass this
         *  delay entirely; only autoplay-induced plays are scheduled. */
        const val AUTOPLAY_DOWNLOAD_DELAY_MS = 15_000L

        // Queue position step. Big enough that enqueueNext (minPos - STEP) stays
        // sortable for many operations before we'd need to re-densify.
        private const val STEP = 1024L

        // ---- Autoplay confirmation window ----
        // Total window from autoplay-induced play to auto-pause. User spec:
        // beeps at 1:00 / 2:00 / 3:00, pause 10s after the last beep → 3:10.
        // Visible countdown on the morphed play button starts at the first beep
        // (T=60s) and runs the remaining 130s (2:10) down to zero.
        const val AUTOPLAY_CONFIRM_FIRST_BEEP_MS = 60_000L
        const val AUTOPLAY_CONFIRM_SECOND_BEEP_MS = 120_000L
        const val AUTOPLAY_CONFIRM_THIRD_BEEP_MS = 180_000L
        const val AUTOPLAY_CONFIRM_TOTAL_MS = 190_000L

        /** Sleep-timer fade window + tick. 30s half-cosine at 4Hz steps —
         *  ~0.23 dB max per-step delta mid-fade, inaudible on speech. */
        const val SLEEP_FADE_MS = 30_000L
        const val SLEEP_FADE_TICK_MS = 250L
    }
}

/**
 * Snapshot of an active autoplay-confirmation window. Emitted on
 * [PlayerController.autoplayTimer] when an autoplay-induced episode starts and
 * cleared on confirm/expire/episode-change. The UI computes the remaining
 * window itself by subtracting [SystemClock.elapsedRealtime] from
 * [startedAtElapsedMs] — pulling once per frame inside Compose is cheaper than
 * having the controller emit a tick per second.
 */
/** What ends playback: a wall-clock countdown or the current episode. */
sealed interface SleepTimerMode {
    data class Minutes(val minutes: Int) : SleepTimerMode
    data object EndOfEpisode : SleepTimerMode
}

data class SleepTimerState(
    val mode: SleepTimerMode,
    val startedAtElapsedMs: Long,
    /** Absolute elapsedRealtime deadline; null for EndOfEpisode (computed
     *  live from the player each tick). UI derives the countdown from
     *  this — same doctrine as [AutoplayTimerState]. */
    val endAtElapsedMs: Long?,
    val fading: Boolean = false,
)

data class AutoplayTimerState(
    val episodeGuid: String,
    val startedAtElapsedMs: Long,
    val totalDurationMs: Long,
)

data class PlayerState(
    val isPlaying: Boolean = false,
    val isReady: Boolean = false,
    /**
     * True when the player is in STATE_BUFFERING with playWhenReady=true.
     * Lets the UI show a "Buffering…" indicator so the user knows playback
     * is trying rather than silently broken.
     */
    val isBuffering: Boolean = false,
    /**
     * True when the stall watchdog has detected the renderer is stuck
     * (cycling-position underrun). Distinct from [isBuffering] because
     * Media3 keeps the player in STATE_READY during DSP-side stalls — the
     * audio data is loaded, the audio thread just can't keep up. Without
     * this flag the UI would show "playing" while nothing is audible.
     * Cleared automatically a couple of seconds after the watchdog's
     * recovery seek so the indicator doesn't linger longer than the
     * recovery itself takes.
     */
    val isStalled: Boolean = false,
    /**
     * Most recent ExoPlayer error message, if any. Cleared on the next
     * successful state transition (BUFFERING / READY) so a transient failure
     * doesn't stick around forever. Surfaced in the player UI as a chip
     * with a Retry button.
     */
    val errorMessage: String? = null,
    val currentTitle: String? = null,
    val currentArtist: String? = null,
    val currentArtworkUri: String? = null,
    val currentEpisodeGuid: String? = null,
    /** Embedded ID3 chapters of the current item (empty when none). Read
     *  service-side via [ChapterBridge] — see its docstring for why. */
    val chapters: List<PodChapter> = emptyList(),
    /**
     * Feed URL of the currently-loaded episode, when known. Used by the
     * UI's back-from-Player handler to route the user to the matching
     * EpisodesScreen rather than wherever the back stack happens to point
     * (which can be stale across autoplay-across-feed transitions or
     * mini-player-entry-from-catalog sessions). Sourced from the
     * MediaMetadata `extras` bundle written by [playEpisode] /
     * [restoreLastEpisodeIfNeeded] under the key "feed_url"; null when no
     * episode is loaded or when the MediaItem predates this metadata-write
     * (legacy session restoring against an older binary).
     */
    val currentFeedUrl: String? = null,
    /**
     * URI scheme of the currently-loaded MediaItem ("file" for offline,
     * "http"/"https" for streaming, "lofipod-yt" for a streaming YouTube
     * episode, null when nothing is loaded). Lets the
     * diagnostics surface "are we playing local or remote?" at a glance
     * and lets the UI distinguish handoff-pending from handoff-complete
     * without having to pull the URI out of the controller every render.
     */
    val currentMediaScheme: String? = null,
    val speed: Float = 1f
)

data class PendingReturn(
    val guid: String,
    val positionMs: Long,
    val createdAt: Long,
    /** The feed [guid] was playing from when the jump left it (the
     *  MediaItem's feed extra); null for a legacy item without one. */
    val feedUrl: String? = null,
)

private data class PendingPlay(
    val ep: Episode,
    val podcastTitle: String,
    val podcastArt: String?,
    val forcedStartMs: Long?,
    /**
     * Snapshot of [PlayerController.lastPlayWasAutoplay] at the moment this
     * play attempt was queued. Without this field, the autoplay flag would
     * leak across a controller-null bail: advanceToNextInQueue sets the flag
     * true and calls playEpisode, the null-controller branch stores the play
     * in pendingPlay and returns BEFORE consuming the flag, and a subsequent
     * manual playEpisode tap arrives, consumes the stale flag, and arms the
     * autoplay-confirmation timer for a play the user perceives as manual.
     */
    val wasAutoplay: Boolean,
)
