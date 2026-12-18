package com.lofipod.app.player

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionResult
import com.lofipod.app.ui.MainActivity
import com.lofipod.app.LofiPodApp
import com.lofipod.app.audio.EqAudioProcessor
import com.lofipod.app.audio.SilenceSkippingProcessor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Background media service. Hosts the ExoPlayer instance + MediaSession.
 *
 * The EQ processor is held as a singleton on this service so the UI can mutate
 * its parameters in real time via the binder.
 *
 * Persists playback position to Room: ticks every 10 seconds while playing,
 * and saves immediately on pause / stop / task removal / destroy.
 */
class PlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var saveTickerJob: Job? = null
    // Replay-heatmap write-side. Lazy: touching the DB in field init would
    // race Room's create path on cold start; first use is a ticker tick.
    private val heatRecorder by lazy {
        com.lofipod.app.data.EpisodeHeatRecorder((application as LofiPodApp).db)
    }
    // Furthest-reached write-side (episode_state.furthestMs). Same lazy
    // rule as the heat recorder; the delegate is kept so onDestroy can
    // close it only if it was ever created.
    private val furthestTrackerLazy = lazy {
        FurthestTracker((application as LofiPodApp).db.episodeStateDao(), persistScope)
    }
    private val furthestTracker by furthestTrackerLazy

    /**
     * Held while the player is actively playing. Acquiring a PARTIAL_WAKE_LOCK
     * here is belt-and-braces alongside the mediaPlayback foreground-service
     * type: the foreground service keeps the process alive across Doze, but
     * the kernel can still downclock CPU aggressively when the screen is off,
     * which starves the DSP path on a 2× playback budget. The wake lock asks
     * the kernel to keep the CPU clocked enough to make scheduling deadlines.
     *
     * Released as soon as playback pauses so we don't keep the CPU hot
     * during idle-pause-mid-listen windows. Released again in onDestroy as a
     * safety net.
     *
     * Permission `android.permission.WAKE_LOCK` is already declared in the
     * manifest (was unused prior to this change — see BUILD_LOG audit notes).
     */
    private var playbackWakeLock: PowerManager.WakeLock? = null

    /**
     * Ring buffer of wake-lock acquire timestamps. Used to detect rapid
     * oscillation — when the player flips between isPlaying=true and false
     * faster than once every 5 seconds, the wake lock is acquired/released
     * on the same cadence. That cadence is a strong signal for DSP-side
     * stalls (BUFFERING↔READY oscillation under thermal / clock pressure)
     * because the user's intent (playWhenReady) hasn't changed but the
     * actual isPlaying flag is bouncing. Surfaced as a single
     * AppDiagnostics event per minute so we have a back-end-readable
     * record of the oscillation pattern alongside the stall watchdog's
     * arm-C trigger.
     */
    private val recentAcquireTimestamps = ArrayDeque<Long>()
    private var lastOscillationLogAtMs: Long = 0L

    /**
     * Throttled AudioTrack-underrun tracking. ExoPlayer's
     * AnalyticsListener.onAudioUnderrun fires once per underrun event from
     * the audio sink's POV; in a chronic-underrun storm (the user-reported
     * 3-5s loop) that can be many per second. Aggregate into 30-second
     * windows and log a single AppDiagnostics entry per window with
     * (count, worst-buffer-drained-by-ms) so the diagnostics ring isn't
     * flooded.
     *
     * The window opens at its first underrun and is closed by a timer
     * ([underrunFlushJob], window length after the first event) or by a
     * real stop — pause, end, error; NOT a rebuffer — whichever comes
     * first. Before v0.11.6 a window was only
     * written when a LATER underrun arrived after it expired, so an
     * isolated burst — the common real-world shape, one glitch and then
     * fine — was never recorded at all. The health snapshot is captured at
     * the first underrun, when the cause (a GC, a thermal clamp, the
     * analyzer) was most likely still in effect. Main-thread confined like
     * every other analytics callback.
     *
     * Since v0.11.12 this is the one DROPOUT window: rebuffers and feed
     * stalls (see [com.lofipod.app.audio.AudioDropoutMonitor]) open and
     * fill the same window and land in the same `audio_dropout_window`
     * entry, so a stutter burst costs PLAYBACK's 50-entry cap one entry per
     * 30 s, as underruns alone did, and the end_wedge / handoff /
     * audio_sink_error evidence survives as long as it did before.
     */
    private var underrunWindowStartMs: Long = 0L
    private var underrunWindowCount: Int = 0
    private var underrunWindowWorstElapsedMs: Long = 0L
    private var underrunWindowBufferMs: Long = 0L
    private var underrunWindowItem: String = ""
    private var underrunWindowHealth: String = ""
    private var underrunFlushJob: Job? = null

    /**
     * AudioTrack breadcrumb dedupe. In Media3 1.5.1 DefaultAudioSink.flush()
     * RELEASES the AudioTrack and the next buffer builds a new one, so every
     * seek — ±15/30 skips, the scrubber, smart-resume back-steps, stall and
     * end-wedge recovery seeks, same-id handoff swaps — produced an
     * audio_track_release + audio_track_init pair. About 25 seeks then
     * evicted every stall_suppressed / analyzer_format_change entry from the
     * AUDIO category's 50-entry cap, the very entries the device checks
     * read. A flush-driven rebuild with an IDENTICAL config on the SAME item
     * is routine and says nothing about the audible gap these breadcrumbs
     * exist to explain; a config change (a mid-file sample-rate seam) or a
     * new item does. So an init is recorded only when [lastTrackSig]
     * (config + item) changes, carrying how many same-config rebuilds were
     * folded since the previous entry ([trackReinitsSinceLogged]); the
     * release entry is dropped (a recorded init already implies the
     * previous track went). Main-thread confined like the other analytics
     * fields.
     */
    private var lastTrackSig: String? = null
    private var trackReinitsSinceLogged = 0

    /** The dropout window's rebuffer and feed-stall share (v0.11.12); see
     *  the underrun window above. [windowStallNotes] keeps the first few
     *  stalls as "gap/refilled ms" with their verdict. */
    private var windowRebuffers = 0
    private var windowWorstRebufferMs = 0L
    private var windowOutputStalls = 0
    private var windowCushionedStalls = 0
    private val windowStallNotes = ArrayList<String>()
    private var windowRoute = ""

    /** elapsedRealtime of the last seek or item change: BUFFERING right
     *  after one is the expected refill, not a dropout. */
    private var lastDiscontinuityAtMs = 0L
    /** elapsedRealtime when a READY to BUFFERING drop began (0 = none). */
    private var rebufferStartedAtMs = 0L
    /** A counted rebuffer brings one AudioTrack underrun of its own (the
     *  write that resumes after the sink ran dry). It can land before or
     *  just after READY, so the rebuffer claims it: true from the drop to
     *  BUFFERING until that underrun arrives, up to [REBUFFER_UNDERRUN_GRACE_MS]
     *  after READY; cleared when the rebuffer is abandoned. */
    private var rebufferOwesUnderrun = false
    private var rebufferEndedAtMs = 0L
    /** elapsedRealtime of the last underrun: a feed stall that ran into one
     *  was the app, not the output. */
    private var lastUnderrunAtMs = 0L
    private var lastPlaybackState = Player.STATE_IDLE

    /** Output devices, route and other apps' sounds; see [AudioOutputWatch]. */
    private var outputWatch: AudioOutputWatch? = null

    companion object {
        // Shared EQ instance — UI can grab it via app-level holder
        val sharedEq = EqAudioProcessor()
        // Shared silence-skipping processor — runtime-tunable level via
        // setLevel(0..3), defaults off. Lives next to sharedEq so the EQ
        // screen can mutate both via PlaybackService.<X>.
        val sharedSkipSilence = SilenceSkippingProcessor()
        // Shared pause tap — records media positions of audible pauses for
        // the "skip back to previous pause" control. Sensitivity is set from
        // the player UI (long-press on the pause-skip button) and persisted
        // via Settings.pauseSkipSensitivity.
        val sharedPauseTap = com.lofipod.app.audio.PauseTapProcessor()
        private const val SAVE_INTERVAL_MS = 10_000L

        /**
         * Process-lifetime IO scope for progress persistence (playhead
         * saves, heat ticks, the furthest tracker). Deliberately NOT the
         * service's [scope]: onDestroy saves the final position and then
         * cancels [scope] — a write launched on it was cancelled before it
         * ever ran, so the destroy-time save (the one that matters most
         * when the system tears the service down) silently never landed.
         * Writes here outlive the service instance; each is a short Room
         * statement, so nothing accumulates.
         */
        private val persistScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /**
         * Volatile snapshot of whether the playback wake lock is currently
         * held. Read by the in-Player diagnostics tab so the user can see at
         * a glance "yes, the kernel is being asked to stay clocked." Set by
         * acquirePlaybackWakeLock / releasePlaybackWakeLock right after the
         * actual acquire/release; read-only from outside.
         *
         * Lives on the companion (not the instance) because diagnostics
         * code reads it without needing a service reference — the audio
         * thread + UI consumers can hit this directly the same way they
         * hit [sharedEq].
         */
        @Volatile var wakeLockHeld: Boolean = false
            internal set

        /** Intent action used by the media-session tap target to ask MainActivity
         *  to navigate straight to the Player screen instead of resuming on Catalog. */
        const val ACTION_OPEN_PLAYER = "com.lofipod.app.OPEN_PLAYER"

        /** Window over which we count wake-lock acquires for oscillation
         *  detection. 30 s aligns with the sticky stall-watchdog arm so
         *  the two signals corroborate cleanly in the diagnostics log. */
        private const val WAKE_LOCK_OSCILLATION_WINDOW_MS = 30_000L

        /** Acquire-count within the window that's considered "thrashing."
         *  5 acquires/30 s = an isPlaying flip every ~6 s, which is right
         *  in the band of the user-reported 3-5 s playback loops. Normal
         *  playback has 1 acquire per actual user play action — well
         *  under threshold even across short pause-and-resume sessions. */
        private const val WAKE_LOCK_OSCILLATION_THRESHOLD = 5

        /** Minimum gap between oscillation log entries. Prevents a
         *  sustained underrun from flooding the diagnostics ring with one
         *  entry per acquire. Same magnitude as the stall-snackbar
         *  throttle in PlayerController. */
        private const val WAKE_LOCK_OSCILLATION_COOLDOWN_MS = 60_000L

        /** Aggregation window for AudioTrack underrun events. Within a
         *  30s window we keep a count + worst-elapsed-feed-gap and emit
         *  ONE diagnostics entry summarising the window. Matches the
         *  arm-C sticky-stall window and the wake-lock oscillation
         *  window — same time base across all three signals so a
         *  reader can correlate by looking at "ago" timestamps. */
        private const val AUDIO_UNDERRUN_WINDOW_MS = 30_000L

        /** BUFFERING within this long of a seek or item change is the
         *  expected refill, not a rebuffer. */
        private const val REBUFFER_SETTLE_MS = 2_000L

        /** How long after READY a rebuffer can still claim its underrun. */
        private const val REBUFFER_UNDERRUN_GRACE_MS = 1_000L

        /** Feed stalls described one by one in a dropout window entry;
         *  the rest are only counted. */
        private const val MAX_STALL_NOTES = 6
    }

    override fun onCreate() {
        val tOnCreate = System.nanoTime()
        super.onCreate()
        // Prepare the playback wake lock once at service creation. Tag uses
        // the documented "app:purpose" convention so it shows up identifiably
        // in `adb shell dumpsys power`. Reference-counted=false because we
        // only acquire/release at the isPlaying-true/false transitions —
        // there's no nested-acquire pattern that would need ref counting.
        playbackWakeLock = (getSystemService(Context.POWER_SERVICE) as? PowerManager)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LofiPod:playback")
            ?.apply { setReferenceCounted(false) }
        // Scheme-aware DataSource factory: file:// URIs (downloaded episodes)
        // route through Media3's FileDataSource, http(s):// URIs go to
        // OkHttpDataSource. v0.6.9 reset dropped the streaming-cache
        // (SimpleCache + CacheDataSource) along with the rest of Media3's
        // offline framework — re-streaming on scrub is a tolerable trade
        // for a downloader we can actually trust.
        val app = application as LofiPodApp
        val dataSourceFactory = app.downloads.dataSourceFactory
        // YouTube-aware load-error policy (v0.11.8): a googlevideo 403/410
        // drops the cached stream URL and retries soon (the retry resolves
        // afresh); terminal YouTube answers (age gate, removed, refused...)
        // stop at once instead of burning the default four attempts.
        // Everything that isn't a YouTube item gets Media3's default policy.
        val mediaSourceFactory = DefaultMediaSourceFactory(this)
            .setDataSourceFactory(dataSourceFactory)
            .setLoadErrorHandlingPolicy(
                com.lofipod.app.youtube.YtLoadErrorHandlingPolicy(
                    resolver = { app.ytResolver },
                    health = { app.ytHealth },
                )
            )

        // Audio buffer sizes. The previous v0.6.x→v0.8.0 config (min=180s,
        // max=600s, prioritize-time=true) was sized to survive ~5 min of
        // wall-clock at 2× without rebuffering, but on local file:// sources
        // the Loader read continuously until the time threshold, pulling up
        // to ~600 s media-time of samples into SampleQueue allocations. See
        // _LOFIPOD_V1_BRIEF.md §E2.
        //
        // What those allocations hold (corrected v0.11.6): SampleQueue
        // buffers the ENCODED, demuxed samples — compressed MP3/AAC frames
        // exactly as they sit in the file — not decoded PCM. Decoding
        // happens downstream, one buffer at a time, into the codec and then
        // the AudioTrack (whose own 1.5–3 s PCM buffer is sized in
        // EqRenderersFactory). So the cost is (back + forward seconds) ×
        // ENCODED bitrate: ~1.4–1.9 MB for 60 s back + 30–60 s forward at
        // 128 kbps, ~3–4 MB at 256 kbps. The old "106 MB of PCM" estimate
        // was wrong by an order of magnitude, but the 600 s config was still
        // worth retiring (it was ~19 MB at 256 kbps and the loader never
        // rested).
        //
        // 30/60 s with prioritize-time disabled re-engages the byte ceiling.
        // 8 MiB only binds above ~745 kbps of encoded audio (forward + the
        // 60 s back buffer below) — i.e. never for podcast audio, which tops
        // out around 320 kbps. The one way to reach it was a video enclosure,
        // whose video track used to be selected and buffered alongside the
        // audio; with video disabled (see trackSelectionParameters after the
        // builder) only the audio track's bytes count, which is what makes
        // the fixed 60 s back buffer bitrate-safe without a custom
        // LoadControl. bufferForPlayback stays at 2 s / 5 s — same
        // fast-start feel as the prior config without the pathological
        // local-file fill.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 30_000,
                /* maxBufferMs = */ 60_000,
                /* bufferForPlaybackMs = */ 2_000,
                /* bufferForPlaybackAfterRebufferMs = */ 5_000
            )
            .setPrioritizeTimeOverSizeThresholds(false)
            .setTargetBufferBytes(8 * 1024 * 1024)
            // Retain the last minute of already-played samples so BACKWARD
            // seeks land inside the buffer. The default (0) discards
            // samples the moment they play, which made every rewind — the
            // 15s button, the previous-break button, a heatmap re-listen
            // hop — a full source re-open: on a streamed episode that's a
            // fresh HTTP range request plus a decoder re-prime before
            // audio resumes (the v0.6.9 no-streaming-cache trade made
            // this the common case). 60s at 256 kbps is ~1.9 MB inside
            // the 8 MB byte target — cheap for "rewind resumes
            // instantly." Keyframe flag is moot for audio (every frame
            // is a sync point). Byte accounting: see the bitrate note
            // above — safe because only the audio track is buffered.
            .setBackBuffer(
                /* backBufferDurationMs = */ 60_000,
                /* retainBackBufferFromKeyframe = */ false
            )
            .build()

        val player = ExoPlayer.Builder(this, EqRenderersFactory(this, sharedEq, sharedSkipSilence, sharedPauseTap))
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadControl)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    // CONTENT_TYPE_MUSIC (not SPEECH) so Android keeps full A2DP
                    // music routing/codec selection on Bluetooth — SPEECH can trip
                    // voice-oriented post-processing on some HALs and produce subtle
                    // BT-only choppiness even though podcasts are nominally voice.
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .setUsage(C.USAGE_MEDIA)
                    .build(),
                /* handleAudioFocus = */ true
            )
            .setHandleAudioBecomingNoisy(true)
            .setSeekBackIncrementMs(15_000)
            .setSeekForwardIncrementMs(30_000)
            .build()

        // Audio-only player: never select a video track. Some feeds ship
        // video enclosures (mp4 with an AAC track); with video selected,
        // ExoPlayer buffered the video samples (multi-Mbps) against the
        // same 8 MiB byte target as the audio — Media3 then let the
        // forward audio buffer drain to <0.5 s before dropping the back
        // buffer, i.e. stream rebuffers and stutter — and decoded frames
        // nobody can see. Disabled here, the video track's samples are
        // skipped at extraction and never enter a SampleQueue.
        player.trackSelectionParameters = player.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
            .build()

        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                // Before anything else: the feed-gap watch must see the
                // edge so the gap across a pause or rebuffer is not counted.
                com.lofipod.app.audio.AudioDropoutMonitor.onPlayingChanged(isPlaying)
                if (isPlaying) {
                    acquirePlaybackWakeLock()
                    startSaveTicker(player)
                    outputWatch?.logRouteIfChanged()
                } else {
                    stopSaveTicker()
                    // At a natural end (READY -> ENDED) isPlaying flips false in
                    // the same event batch as the ENDED transition. Skip the
                    // save here in that case: onPlaybackStateChanged(ENDED) owns
                    // the final write via saveEnded, which pins the position up
                    // to the duration. A raw saveCurrent racing it on the IO
                    // pool could commit last and rewrite the position short of
                    // the end, un-marking a completed episode whose playhead
                    // parks below the declared duration (a VBR file whose header
                    // overstates length). Every non-end pause still saves.
                    if (player.playbackState != Player.STATE_ENDED) {
                        saveCurrent(player, listenDelta = 0L)
                    }
                    releasePlaybackWakeLock()
                }
            }

            // --- PauseTap anchoring -------------------------------------
            // The pause tap reconstructs media positions from PCM frame
            // counts and needs an authoritative position for the first
            // frame after every pipeline flush. Every event below reports
            // the position that the post-flush (or post-restart) stream
            // begins at; the tap adopts the freshest post at its next
            // buffer, so posting generously is safe.
            override fun onMediaItemTransition(
                mediaItem: androidx.media3.common.MediaItem?,
                reason: Int,
            ) {
                lastDiscontinuityAtMs = android.os.SystemClock.elapsedRealtime()
                rebufferStartedAtMs = 0L
                rebufferOwesUnderrun = false
                // New item ⇒ old pauses are meaningless.
                sharedPauseTap.clearPauses()
                sharedPauseTap.postAnchor(player.currentPosition)
                // Never show stale chapters against the wrong episode.
                ChapterBridge.chapters.value = null
                // Replay heatmap: start the new episode's first listen
                // interval at its actual starting position (0, or the
                // restored resume point). Covers starts that fire no
                // discontinuity (setMediaItem + prepare); without it the
                // first ~tick of every episode would never accrue heat.
                val guid = mediaItem?.mediaId
                if (guid != null) {
                    val startMs = player.currentPosition
                    scope.launch(Dispatchers.IO) { heatRecorder.rebase(guid, startMs) }
                    // Furthest tracking: a new run begins where the item
                    // starts (same-id swaps continue the current run).
                    furthestTracker.onItemStart(guid, startMs)
                }
                // A different episode replacing a parked finished one ends
                // the car-PLAY guard; a same-id swap (download handoff, the
                // cold-start restore's own load) keeps it.
                AutoplayConfirmBridge.onMediaItemChanged(guid)
            }

            override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                // ID3 CHAP frames ride the audio track's Format.metadata on
                // progressive MP3. Read them HERE (the real player) — the
                // MediaController side never sees Format.metadata (dropped
                // in binder marshaling). See ChapterBridge.
                val found = mutableListOf<PodChapter>()
                for (group in tracks.groups) {
                    if (group.type != C.TRACK_TYPE_AUDIO) continue
                    for (i in 0 until group.length) {
                        val md = group.getTrackFormat(i).metadata ?: continue
                        for (e in 0 until md.length()) {
                            val entry = md.get(e)
                            if (entry is androidx.media3.extractor.metadata.id3.ChapterFrame) {
                                var title: String? = null
                                for (s in 0 until entry.subFrameCount) {
                                    val sub = entry.getSubFrame(s)
                                    if (sub is androidx.media3.extractor.metadata.id3.TextInformationFrame &&
                                        sub.id == "TIT2"
                                    ) {
                                        title = sub.values.firstOrNull()
                                        break
                                    }
                                }
                                val startMs = entry.startTimeMs.toLong()
                                if (startMs >= 0) found.add(PodChapter(title, startMs))
                            }
                        }
                    }
                }
                // Guard against degenerate single-CHAP encoders: one chapter
                // spanning the whole file is noise, not navigation.
                if (found.size >= 2) {
                    val id = player.currentMediaItem?.mediaId ?: return
                    ChapterBridge.chapters.value =
                        ChapterPayload(id, found.sortedBy { it.startMs })
                }
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                sharedPauseTap.postAnchor(newPosition.positionMs)
                lastDiscontinuityAtMs = android.os.SystemClock.elapsedRealtime()
                rebufferStartedAtMs = 0L
                rebufferOwesUnderrun = false
                // Replay heatmap: a discontinuity ends any continuous-listen
                // interval; the next one starts at the landing position.
                // Without the rebase, the first post-seek tick would read
                // the jump as one interval — a phantom "listened" span for
                // a small forward skip, a discarded real one otherwise.
                val guid = newPosition.mediaItem?.mediaId
                if (guid != null) {
                    val landedMs = newPosition.positionMs
                    scope.launch(Dispatchers.IO) { heatRecorder.rebase(guid, landedMs) }
                }
                // Furthest tracking: credit the listening between the last
                // save tick and the jump (the heatmap drops it), then start
                // a new run at the landing point — trusted only if it lands
                // at or behind the furthest mark.
                furthestTracker.onDiscontinuity(
                    oldGuid = oldPosition.mediaItem?.mediaId,
                    oldPosMs = oldPosition.positionMs,
                    newGuid = guid,
                    newPosMs = newPosition.positionMs,
                    ceilingMs = (SAVE_INTERVAL_MS * player.playbackParameters.speed * 1.6f).toLong(),
                )
                // A seek that moves a parked finished episode away from its
                // end (notification seekbar, a Bluetooth rewind) is a
                // deliberate re-entry: a later PLAY resumes from there
                // instead of being treated as "play at the finished end".
                if (reason == Player.DISCONTINUITY_REASON_SEEK && guid != null &&
                    AutoplayConfirmBridge.isParkedFinished(guid)
                ) {
                    val dur = player.duration
                    if (dur <= 0 || newPosition.positionMs < dur - PlayerController.END_PROXIMITY_MS) {
                        AutoplayConfirmBridge.clearParkedFinished()
                    }
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                trackRebuffer(player, playbackState)
                // Covers flushes with no discontinuity (route changes etc.):
                // after the pipeline refills, position hasn't advanced, so
                // it's a valid anchor for the restarted stream.
                if (playbackState == Player.STATE_READY) {
                    sharedPauseTap.postAnchor(player.currentPosition)
                }
                if (playbackState == Player.STATE_ENDED) {
                    // Natural end of stream. Two service-side duties, both of
                    // which must hold even when no activity (and therefore no
                    // PlayerController) is alive to run the autoplay advance:
                    //
                    // 1. Mark the episode played: latch the durable
                    //    completion (completedAt, furthest = duration) and
                    //    pin the playhead to the end. The isPlaying=false
                    //    save above is skipped at ENDED, and a BUFFERING ->
                    //    ENDED hop fires no save at all, so this is the one
                    //    authoritative end write.
                    saveEnded(player)
                    // 2. Leave the playing state. ExoPlayer parks at ENDED
                    //    with playWhenReady still true — "wants to play, has
                    //    nothing left" — which keeps every intent-to-play
                    //    consumer armed: the controller-side stall watchdog
                    //    keeps polling a position pinned at the duration
                    //    (and would eventually seek the player back OUT of
                    //    ENDED to "recover" it), and onTaskRemoved reads the
                    //    session as active and keeps the service alive after
                    //    a swipe-from-recents. Dropping playWhenReady makes
                    //    end-of-stream an honest pause: the play/pause icon
                    //    flips to "play" everywhere, and when the advance
                    //    picks a next episode it calls play() a beat later,
                    //    exactly as if the user had tapped it.
                    player.pause()
                    // 3. Park it as finished: from here until a deliberate
                    //    action (or a different episode), an EXTERNAL play
                    //    — a car reconnecting, a headset key — advances
                    //    instead of replaying (FinishedEndGuardPlayer). An
                    //    end for an item that was already parked is noted
                    //    as a repeat so the controller doesn't advance twice.
                    player.currentMediaItem?.mediaId?.let { AutoplayConfirmBridge.noteEndOfStream(it) }
                }
            }

            override fun onPlaybackParametersChanged(
                playbackParameters: androidx.media3.common.PlaybackParameters,
            ) {
                // Speed changes can rebuild the sink pipeline without a
                // position discontinuity or READY transition; re-anchor so
                // the pause tap isn't left waiting until the next
                // incidental event.
                sharedPauseTap.postAnchor(player.currentPosition)
            }
        })

        // ExoPlayer AnalyticsListener — surfaces low-level audio events
        // the regular Player.Listener doesn't expose: AudioTrack
        // underruns (the kernel-layer "audio HAL ran dry" event that
        // showed up as "AudioTrack: getTimestamp_l device stall time
        // corrected" in field logs (LofiPod log 7d4b926806be.txt:607,
        // 664, 687, ...)) and audio-format-change / decoder-error
        // breadcrumbs. Throttled in the recordAudioUnderrun helper so
        // a chronic-underrun storm doesn't fill the diagnostics ring.
        //
        // v0.11.6: also the live mirror behind AudioHealth (is audio
        // playing, which item, from which source — read by the analyzer's
        // pacer and stamped into every audio entry), and the decoder-input
        // format + AudioTrack lifecycle breadcrumbs that answer "is it the
        // file or the app?": a mid-episode format change or AudioTrack
        // rebuild is the audible gap, recorded with guid + position (the
        // track rebuild every seek's flush causes is counted, not logged —
        // see [lastTrackSig]).
        // Callbacks arrive on the application (main) thread.
        player.addAnalyticsListener(object : androidx.media3.exoplayer.analytics.AnalyticsListener {
            override fun onAudioUnderrun(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                bufferSize: Int,
                bufferSizeMs: Long,
                elapsedSinceLastFeedMs: Long,
            ) {
                recordAudioUnderrun(bufferSize, bufferSizeMs, elapsedSinceLastFeedMs, player)
                // A counted rebuffer brings exactly one underrun of its own
                // (the resume write), before or just after READY; count the
                // gap once. See [rebufferOwesUnderrun].
                val now = android.os.SystemClock.elapsedRealtime()
                lastUnderrunAtMs = now
                val owned = rebufferOwesUnderrun &&
                    (rebufferStartedAtMs != 0L || now - rebufferEndedAtMs < REBUFFER_UNDERRUN_GRACE_MS)
                if (owned) {
                    rebufferOwesUnderrun = false
                } else {
                    com.lofipod.app.audio.AudioDropoutMonitor.noteUnderrun(elapsedSinceLastFeedMs)
                }
            }

            override fun onAudioSinkError(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                audioSinkError: Exception,
            ) {
                com.lofipod.app.diagnostics.AppDiagnostics.recordPlayback(
                    "audio_sink_error",
                    "${audioSinkError.javaClass.simpleName}: ${audioSinkError.message ?: "(no message)"} " +
                        "${itemTag(player)} | ${com.lofipod.app.diagnostics.AudioHealth.snapshot()}",
                )
            }

            override fun onIsPlayingChanged(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                isPlaying: Boolean,
            ) {
                com.lofipod.app.diagnostics.AudioHealth.livePlaybackActive = isPlaying
                publishLiveItem(player)
                // A REAL stop (pause, end, error) closes any open underrun
                // window now, so an isolated burst right before the user
                // stopped listening is recorded instead of waiting for a
                // later underrun. A rebuffer is NOT a stop: isPlaying also
                // drops in BUFFERING with playWhenReady still true, and a
                // drain-driven rebuffer yields exactly one underrun on the
                // resume write — so flushing on that edge wrote one
                // PLAYBACK entry per BUFFERING<->READY cycle (12-20 a
                // minute in the reported stutter loop), evicting the
                // end_wedge / handoff / remote_play_at_end entries from the
                // category's 50-entry cap within minutes. Rebuffer storms
                // stay aggregated by the 30 s window timer, as designed.
                if (!isPlaying && isRealStop(player)) {
                    flushDropoutWindow()
                }
            }

            override fun onPlayWhenReadyChanged(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                playWhenReady: Boolean,
                reason: Int,
            ) {
                // A pause made while already BUFFERING fires no isPlaying
                // edge (it was false already); the intent drop is the stop.
                if (!playWhenReady) {
                    flushDropoutWindow()
                    // A pause abandons an open rebuffer; resuming must not
                    // count the paused time as a dropout.
                    rebufferStartedAtMs = 0L
                    rebufferOwesUnderrun = false
                }
                // A change the user did not make from a controller: focus
                // loss (another app took the audio), the headset unplugged
                // or disconnected, a remote device, suppressed too long.
                if (reason != Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) {
                    com.lofipod.app.diagnostics.AppDiagnostics.recordOutput(
                        "play_when_ready",
                        "${if (playWhenReady) "play" else "pause"} by ${playWhenReadyReasonName(reason)} | " +
                            "${itemTag(player)} out=${outputWatch?.routeLabel() ?: "?"}",
                    )
                }
            }

            override fun onPlaybackSuppressionReasonChanged(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                playbackSuppressionReason: Int,
            ) {
                // Suppressed = playWhenReady stays true but no sound comes
                // out, e.g. another app holds transient audio focus. The
                // listener hears a gap that resumes on its own.
                com.lofipod.app.diagnostics.AppDiagnostics.recordOutput(
                    if (playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE) {
                        "playback_unsuppressed"
                    } else "playback_suppressed",
                    "${suppressionReasonName(playbackSuppressionReason)} | ${itemTag(player)}",
                )
            }

            override fun onPlaybackStateChanged(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                state: Int,
            ) {
                // Same for an end or an error reached straight from
                // BUFFERING (no isPlaying edge either).
                if (state == Player.STATE_ENDED || state == Player.STATE_IDLE) {
                    flushDropoutWindow()
                }
            }

            override fun onMediaItemTransition(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                mediaItem: androidx.media3.common.MediaItem?,
                reason: Int,
            ) {
                publishLiveItem(player)
            }

            override fun onAudioInputFormatChanged(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                format: androidx.media3.common.Format,
                decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?,
            ) {
                // The ENCODED stream's format as the decoder receives it —
                // fires at every item start and again whenever the stream
                // changes mid-file (a stitched ad at another sample rate).
                val reuse = decoderReuseEvaluation?.let {
                    if (it.result == androidx.media3.exoplayer.DecoderReuseEvaluation.REUSE_RESULT_NO) {
                        " decoder=rebuilt"
                    } else " decoder=reused"
                } ?: ""
                com.lofipod.app.diagnostics.AppDiagnostics.recordAudio(
                    "audio_format",
                    "${format.sampleMimeType ?: "?"} ${format.sampleRate} Hz " +
                        "${format.channelCount} ch" +
                        (if (format.bitrate > 0) " ${format.bitrate / 1000} kbps" else "") +
                        "$reuse ${itemTag(player)}",
                )
            }

            override fun onAudioTrackInitialized(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                audioTrackConfig: androidx.media3.exoplayer.audio.AudioSink.AudioTrackConfig,
            ) {
                // Deduped — see [lastTrackSig]: a seek's flush rebuilds the
                // track with the same config, which is counted, not logged.
                val sig = "${audioTrackConfig.sampleRate}/${audioTrackConfig.encoding}/" +
                    "${audioTrackConfig.channelConfig}/${audioTrackConfig.bufferSize}|" +
                    "${player.currentMediaItem?.mediaId}"
                if (sig == lastTrackSig) {
                    trackReinitsSinceLogged++
                    return
                }
                val folded = trackReinitsSinceLogged
                lastTrackSig = sig
                trackReinitsSinceLogged = 0
                com.lofipod.app.diagnostics.AppDiagnostics.recordAudio(
                    "audio_track_init",
                    "${audioTrackConfig.sampleRate} Hz enc=${audioTrackConfig.encoding} " +
                        "chmask=0x${Integer.toHexString(audioTrackConfig.channelConfig)} " +
                        "buffer=${audioTrackConfig.bufferSize}B ${itemTag(player)}" +
                        (if (folded > 0) " (same-config rebuilds since last entry=$folded)" else ""),
                )
            }

            // onAudioTrackReleased deliberately not recorded: every release
            // is either a seek's flush (followed by an identical init, which
            // the dedupe above folds) or precedes an init that IS recorded
            // because its config or item changed. See [lastTrackSig].

            override fun onAudioCodecError(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                audioCodecError: Exception,
            ) {
                com.lofipod.app.diagnostics.AppDiagnostics.recordPlayback(
                    "audio_codec_error",
                    "${audioCodecError.javaClass.simpleName}: ${audioCodecError.message ?: "(no message)"}",
                )
            }

            override fun onAudioDecoderInitialized(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long,
            ) {
                com.lofipod.app.diagnostics.AppDiagnostics.recordPlayback(
                    "audio_decoder_init",
                    "decoder=$decoderName init_ms=$initializationDurationMs",
                )
            }
        })

        // Rehydrate persisted audio prefs into the shared processors.
        // One-shot reads on service creation — the EQ screen writes through
        // to the same Settings entries (and to the live processors) when
        // the user changes anything, so we don't need ongoing collectors.
        scope.launch {
            val settings = com.lofipod.app.data.Settings(this@PlaybackService)
            sharedSkipSilence.setLevel(settings.skipSilenceLevel.first())
            sharedPauseTap.setSensitivity(settings.pauseSkipSensitivity.first())

            // EQ bands deliberately NOT rehydrated here. Since the v0.6.12
            // reshape there is no global EQ — bands live per-podcast
            // (podcast_state.eqBandsCsvOverride) with optional per-episode
            // branches, and PlayerController.applyEqOverrideFor installs the
            // right curve on every MediaItem transition (including the
            // cold-start restore's setMediaItem). The old code here read the
            // LEGACY global `eq_bands` DataStore key — which nothing writes
            // anymore — so a stale pre-v0.6.12 curve could audibly flash
            // between service start and the first transition. FLAT until the
            // first applyEqOverrideFor is the correct boot state.

            sharedEq.setGainDb(settings.gainDb.first())

            // Tone filters (low-cut / high-cut / tilt) — global corrective
            // stage, same persistence model as the DC blocker below.
            sharedEq.setLowCutHz(settings.toneLowCutHz.first())
            sharedEq.setHighCutHz(settings.toneHighCutHz.first())
            sharedEq.setTiltDb(settings.toneTiltDb.first())
            sharedEq.setLowCutSteep(settings.toneLowCutSteep.first())

            // Voice suite (v0.11) — global staged effects, same persistence
            // model as the tone filters.
            sharedEq.setDeEsserLevel(settings.voiceDeEsserLevel.first())
            sharedEq.setWarmthLevel(settings.voiceWarmthLevel.first())
            sharedEq.setLevelerLevel(settings.voiceLevelerLevel.first())
            sharedEq.setAirLevel(settings.voiceAirLevel.first())

            // Master "Audio enhancement" enable. PlayerController.applyEqOverrideFor
            // re-evaluates this on every track transition and ANDs it with the
            // per-podcast eqDisabled flag, so this initial value matters only
            // for the (rare) window before the first item transition fires.
            sharedEq.setEnabled(settings.audioEnhancementEnabled.first())

            // DC blocker is independent of the master enable — it's a
            // pre-EQ source-conditioning stage that runs even when the EQ
            // chain is otherwise passthrough. Off by default; users with
            // DC-offset-y feeds can flip it on.
            sharedEq.setDcBlockerEnabled(settings.dcBlockerEnabled.first())

            // EQ phase mode (v0.9.3+ enum). The new key reads the explicit
            // `phase_mode` string and falls back to the legacy
            // `phase_mode_linear` Boolean if the new key is absent (first-
            // run-after-upgrade case). v0.9.0–v0.9.2 force-suppressed the
            // saved value to always boot PURE_IIR while the linear chip was
            // hidden; v0.9.3 lifts that suppression now that the 3-chip
            // lineup is back and FIR modes are powered by the rebuilt
            // UPC convolver (FirEq).
            val savedMode = com.lofipod.app.audio.PhaseMode.fromStorageKey(
                settings.phaseMode.first()
            )
            sharedEq.setPhaseMode(savedMode)
        }

        // Notification tap target: route through MainActivity with a custom
        // action so the UI can route the user to the Player screen instead of
        // dropping them on the Catalog. Without this, tapping the system media
        // notification did literally nothing.
        val sessionActivityIntent = Intent(this, MainActivity::class.java).apply {
            action = ACTION_OPEN_PLAYER
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val sessionActivity = PendingIntent.getActivity(
            this,
            0,
            sessionActivityIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        // The session drives the ExoPlayer through FinishedEndGuardPlayer so
        // a remote PLAY on a finished episode parked at its end can be told
        // apart from a PAUSE and routed to the advance chain instead of
        // Media3's replay-from-0 (see FinishedEndGuard.kt). Every other call
        // forwards untouched; the service's own listener stays on the raw
        // ExoPlayer above.
        mediaSession = MediaSession.Builder(this, FinishedEndGuardPlayer(player) { mediaSession })
            .setSessionActivity(sessionActivity)
            .setCallback(AutoplayConfirmCallback)
            .build()

        // Dropout and output watch (v0.11.12): feed gaps from the playback
        // thread, output devices and route, other apps' sounds.
        com.lofipod.app.audio.AudioDropoutMonitor.stallListener = { gapMs, refilledMs, windowMs ->
            onFeedStall(gapMs, refilledMs, windowMs, player)
        }
        outputWatch = AudioOutputWatch(
            context = this,
            playbackTag = { "${itemTag(player)} playing=${player.isPlaying}" },
            wantsToPlay = { player.playWhenReady },
        ).also { it.start() }

        com.lofipod.app.diagnostics.StartupTimings.record(
            "playback_service_oncreate",
            tOnCreate,
        )
    }

    /**
     * Intercepts `Player.COMMAND_PLAY_PAUSE` arriving from REMOTE controllers
     * (BT headphones, vehicle transport, system media notification) while
     * the autoplay-confirmation timer is active. The activity-side
     * [PlayerController] writes the timer state, [AutoplayConfirmBridge]
     * exposes "is timer active" + the confirm callback to this service.
     *
     * If the bridge confirms a hit, return [SessionResult.RESULT_INFO_SKIPPED]
     * — the player ignores the play/pause and audio keeps rolling. The
     * activity-side controller has already been told to clear the timer in
     * the same call, so the next play/pause press goes through normally.
     *
     * **Controller-source filtering (v0.10.13 fix).** Pause/play commands
     * originating from OUR OWN process must NEVER be intercepted. The earlier
     * "togglePlay short-circuits to confirmAutoplayContinuation" comment
     * accounted for the public PlayerController.togglePlay path, but missed
     * [com.lofipod.app.audio.BeepPlayer.duckedBeep] which also calls
     * `player.pause()` directly to silence the podcast under the beep tone.
     * That pause arrived here, the timer was active, the bridge interpreted
     * it as a remote BT press, fired confirmAutoplayContinuation (cancelling
     * the timer + the in-flight beep coroutine), and Media3 then tried to
     * build a SessionResult Bundle from RESULT_INFO_SKIPPED — which fails
     * an internal assertion at SessionResult.java:227, producing the
     * "Ignoring malformed Bundle for SessionResult" warning observed in
     * field logs (LofiPod log 7d4b926806be.txt:619-658).
     *
     * Net effect of the old code: every autoplay-induced episode was
     * silently uninterruptible after T=60s (first beep). Beep #2 / #3 and
     * the T=190s auto-pause never fired because the timer had been
     * inadvertently confirmed by our own pause-for-beep.
     *
     * Fix: gate the intercept on `controller.uid != Process.myUid()`.
     * Same-uid pauses (BeepPlayer, togglePlay, the timer's auto-pause,
     * future code paths we haven't thought of yet) always pass through to
     * default handling. Only true remote controllers hit the intercept.
     */
    private object AutoplayConfirmCallback : MediaSession.Callback {

        private val LOGGED_REMOTE_COMMANDS = setOf(
            Player.COMMAND_PLAY_PAUSE,
            Player.COMMAND_STOP,
            Player.COMMAND_SEEK_BACK,
            Player.COMMAND_SEEK_FORWARD,
            Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
        )

        private fun remoteCommandName(command: Int): String = when (command) {
            Player.COMMAND_PLAY_PAUSE -> "play/pause"
            Player.COMMAND_STOP -> "stop"
            Player.COMMAND_SEEK_BACK -> "seek back"
            Player.COMMAND_SEEK_FORWARD -> "seek forward"
            Player.COMMAND_SEEK_TO_PREVIOUS -> "previous"
            Player.COMMAND_SEEK_TO_NEXT -> "next"
            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM -> "seek"
            else -> "command $command"
        }
        /**
         * Media-button keys (Bluetooth / car / headset). The one place the
         * REAL remote caller of a key is known — if the key passes, Media3
         * re-dispatches it as the own-uid notification controller. A PLAY
         * key on a parked finished episode is consumed here and handed to
         * the advance hook (FinishedEndGuardPlayer.interceptMediaButton).
         * Everything else falls through to Media3's default handling
         * (false), including the autoplay-confirm intercept below.
         */
        override fun onMediaButtonEvent(
            session: MediaSession,
            controllerInfo: MediaSession.ControllerInfo,
            intent: Intent,
        ): Boolean {
            logMediaButton(session, controllerInfo, intent)
            return FinishedEndGuardPlayer.interceptMediaButton(session, controllerInfo, intent)
        }

        /** Headset, car and watch buttons (v0.11.12): which key, from which
         *  package, and what the player was doing. A flaky in-ear sensor
         *  or a car that sends play/pause shows up here. Key-down only. */
        private fun logMediaButton(
            session: MediaSession,
            controllerInfo: MediaSession.ControllerInfo,
            intent: Intent,
        ) {
            runCatching {
                @Suppress("DEPRECATION")
                val key = intent.getParcelableExtra<android.view.KeyEvent>(Intent.EXTRA_KEY_EVENT)
                    ?: return
                if (key.action != android.view.KeyEvent.ACTION_DOWN || key.repeatCount > 0) return
                com.lofipod.app.diagnostics.AppDiagnostics.recordOutput(
                    "media_button",
                    "${android.view.KeyEvent.keyCodeToString(key.keyCode)} from ${controllerInfo.packageName} | " +
                        remotePlayerTag(session.player),
                )
            }
        }

        private fun remotePlayerTag(p: Player): String =
            "guid=${p.currentMediaItem?.mediaId ?: "(none)"} at ${p.currentPosition / 1000}s " +
                "playWhenReady=${p.playWhenReady}"

        // Media3 1.5 deprecated this MediaSession.Callback.onPlayerCommandRequest
        // override in favor of a slightly different signature. The functional
        // behavior of intercepting COMMAND_PLAY_PAUSE while the autoplay-
        // confirmation timer is active still works correctly — Media3 calls
        // both the new and the deprecated signature internally for back-compat.
        // When we revisit MediaSession integration in a future tag we can
        // migrate to the non-deprecated overload; for now @Suppress keeps the
        // build clean.
        @Suppress("DEPRECATION")
        override fun onPlayerCommandRequest(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            playerCommand: Int,
        ): Int {
            // Commands from outside the app (v0.11.12): earbuds, a car, a
            // watch, the system. Our own controllers share our uid.
            if (controller.uid != android.os.Process.myUid() && playerCommand in LOGGED_REMOTE_COMMANDS) {
                com.lofipod.app.diagnostics.AppDiagnostics.recordOutput(
                    "remote_command",
                    "${remoteCommandName(playerCommand)} from ${controller.packageName} | " +
                        remotePlayerTag(session.player),
                )
            }
            if (playerCommand != Player.COMMAND_PLAY_PAUSE) {
                return SessionResult.RESULT_SUCCESS
            }
            // Same-uid = our own MediaController (or anything else in our
            // process). Let it through unconditionally — the public
            // PlayerController.togglePlay / pause paths already handle the
            // autoplay-timer confirmation themselves; internal pauses from
            // BeepPlayer must not be intercepted because the resulting
            // confirm + timer-cancel would self-defeat the beep window.
            val ownUid = android.os.Process.myUid()
            if (controller.uid == ownUid) {
                return SessionResult.RESULT_SUCCESS
            }
            // Remote controller — apply the bridge intercept.
            if (AutoplayConfirmBridge.handleMediaButtonPlayPause()) {
                com.lofipod.app.diagnostics.AppDiagnostics.recordPlayback(
                    "autoplay_confirm_remote",
                    "remote controller pause/play intercepted as autoplay confirm " +
                        "(uid=${controller.uid} pkg=${controller.packageName})",
                )
                return SessionResult.RESULT_INFO_SKIPPED
            }
            return SessionResult.RESULT_SUCCESS
        }
    }

    private fun startSaveTicker(player: Player) {
        stopSaveTicker()
        saveTickerJob = scope.launch {
            while (isActive) {
                delay(SAVE_INTERVAL_MS)
                // The user has just listened for one tick interval — add it to the
                // cumulative total along with the position update.
                saveCurrent(player, listenDelta = SAVE_INTERVAL_MS)
            }
        }
    }

    private fun stopSaveTicker() {
        saveTickerJob?.cancel()
        saveTickerJob = null
    }

    /**
     * Snapshot the current player position on the main thread, then write to Room on IO.
     * Only updates rows that already exist — PlayerController creates the row on first play.
     * [listenDelta] is added to cumulativeListenMs (use SAVE_INTERVAL_MS for the periodic
     * tick, 0 for save-on-pause / save-on-destroy where no real time has elapsed).
     */
    private fun saveCurrent(player: Player, listenDelta: Long) {
        val id = player.currentMediaItem?.mediaId ?: return
        // A finished episode parked at its end has nothing to save: its end
        // was persisted when it finished (or it was restored that way), and
        // its live playhead is not a listening position — the cold-start
        // restore parks it at dur - 1.5 s, and a swipe-away or destroy
        // used to write that (or 0:00 after a car replay) back over the row.
        if (AutoplayConfirmBridge.isParkedFinished(id)) return
        val pos = player.currentPosition
        val dur = player.duration.takeIf { it > 0 } ?: 0L
        val now = System.currentTimeMillis()
        // Ceiling for a plausible continuous-listen interval since the last
        // heat tick, in MEDIA time: one tick interval at the current speed
        // plus scheduling headroom. Snapshotted on the main thread with the
        // rest of the player state.
        val heatMaxSpanMs =
            (SAVE_INTERVAL_MS * player.playbackParameters.speed * 1.6f).toLong()
        // Furthest tracking sees every save (ticks AND pause saves): the
        // span since the previous one is credited when it is plausible
        // continuous listening.
        furthestTracker.onObserve(id, pos, heatMaxSpanMs)
        persistScope.launch {
            val dao = (application as LofiPodApp).db.episodeStateDao()
            val row = dao.get(id)
            if (row != null) {
                // A live duration snapshot can legitimately read TIME_UNSET
                // (mapped to 0 above) around item transitions and degenerate
                // sources. updatePosition overwrites durationMs
                // unconditionally, so writing that zero would silently
                // un-mark a completed episode — the derived "played"
                // predicate requires durationMs > 0. Prefer the last known
                // duration whenever the player can't supply one.
                dao.updatePosition(id, pos, if (dur > 0) dur else row.durationMs, now, listenDelta)
            }
            // Replay heatmap: only real listen ticks accrue heat —
            // listenDelta == 0 is a save-on-pause/destroy snapshot where no
            // time elapsed under this interval. Raw player position on
            // purpose (heat is persistence-domain, like updatePosition).
            if (listenDelta > 0) {
                heatRecorder.tick(id, pos, dur, heatMaxSpanMs)
            }
        }
    }

    /**
     * Final save for a stream that reached STATE_ENDED. Companion to
     * [saveCurrent] with end-of-stream semantics: the durable completion
     * is latched (completedAt + furthest = duration, through the furthest
     * tracker so its cached mark agrees), and the row's playhead is pinned
     * up to the best-known duration so a later resume reads as "at the
     * end" no matter how the last live snapshot landed.
     *
     * Two realities this compensates for:
     *   - isPlaying can already be false when ENDED arrives (a
     *     BUFFERING -> ENDED hop after a near-end underrun, or a
     *     truncated source), so the save-on-pause path never fires and
     *     the freshest row is a ticker write up to 10 s behind the end.
     *   - player.duration can read TIME_UNSET on the same degenerate
     *     sources; the previously persisted durationMs is then the only
     *     usable end mark, so prefer it over zero. When neither side
     *     knows a duration there is nothing to pin against — the plain
     *     position write is still recorded, and the episode simply
     *     can't satisfy a predicate that requires a duration.
     *
     * No listen delta and no heat tick: this is a bookkeeping
     * correction, not elapsed listening — the ticker already accounted
     * for the real time spent.
     */
    private fun saveEnded(player: Player) {
        val id = player.currentMediaItem?.mediaId ?: return
        val pos = player.currentPosition
        val dur = player.duration.takeIf { it > 0 } ?: 0L
        val now = System.currentTimeMillis()
        // dur 0 = unknown live duration: markCompleted then falls back to
        // the stored one for the furthest mark.
        furthestTracker.onCompleted(id, dur)
        persistScope.launch {
            val dao = (application as LofiPodApp).db.episodeStateDao()
            val row = dao.get(id) ?: return@launch
            val endDur = if (dur > 0) dur else row.durationMs
            val endPos = if (endDur > 0) maxOf(pos, endDur) else pos
            dao.updatePosition(id, endPos, endDur, now, 0L)
        }
    }

    /**
     * The last write when the task is swiped away or the service is torn
     * down. Not ENDED: the plain playhead save (which itself skips a
     * parked finished item). At ENDED: re-pin the end with [saveEnded]
     * ONLY while the item is still parked as finished.
     *
     * Every natural ENDED parks the item (noteEndOfStream) right after
     * the ENDED listener has already persisted the end, so a re-pin here
     * is belt-and-braces for that case. ENDED WITHOUT the flag means
     * something deliberately un-parked the finished item in place — in
     * practice Mark as unplayed on the loaded episode (which also rewinds
     * the live player, but a teardown can land first). Re-pinning there
     * ran markCompleted again (completedAt latched, furthest = duration,
     * playhead = duration) and silently undid the user's "unplayed". Nor
     * may it fall back to [saveCurrent]: at ENDED that would write
     * positionMs = duration onto the now-unplayed row, and the next play
     * would resume at the very end. Writing nothing loses nothing — the
     * real end was persisted at the ENDED transition.
     */
    private fun saveFinalOnTeardown(player: Player) {
        if (player.playbackState == Player.STATE_ENDED) {
            if (AutoplayConfirmBridge.isParkedFinished(player.currentMediaItem?.mediaId)) {
                saveEnded(player)
            }
        } else {
            saveCurrent(player, listenDelta = 0L)
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = mediaSession

    override fun onTaskRemoved(rootIntent: android.content.Intent?) {
        val player = mediaSession?.player
        if (player != null) {
            // Parked at ENDED, the final write must stay pinned to the
            // duration (saveEnded), not overwritten with the raw parked
            // position (saveCurrent). A finished episode parked at its end
            // without ENDED (cold-start restore, forced end) writes nothing
            // — saveCurrent skips parked items. See [saveFinalOnTeardown]
            // for why ENDED without the parked flag writes nothing either.
            saveFinalOnTeardown(player)
            if (!player.playWhenReady || player.mediaItemCount == 0) {
                stopSelf()
            }
        }
    }

    override fun onDestroy() {
        mediaSession?.player?.let {
            // Preserve the completion pin at end-of-stream (see onTaskRemoved).
            // Both writes run on persistScope, so the scope.cancel() below
            // no longer cancels them before they commit.
            saveFinalOnTeardown(it)
        }
        // The tracker's consumer drains the events just queued, then ends.
        if (furthestTrackerLazy.isInitialized()) furthestTracker.close()
        stopSaveTicker()
        releasePlaybackWakeLock()
        com.lofipod.app.audio.AudioDropoutMonitor.stallListener = null
        flushDropoutWindow()
        outputWatch?.stop()
        outputWatch = null
        mediaSession?.run {
            player.release()
            release()
            mediaSession = null
        }
        scope.cancel()
        super.onDestroy()
    }

    /**
     * Acquire the playback wake lock. Idempotent — already-held is a no-op
     * (the `isHeld` guard avoids the `WakeLock under-locked` warning we'd
     * otherwise see on a stray double-acquire). Wrapped in try/catch because
     * a hostile SELinux denial on some OEM builds can throw at acquire time;
     * a wake-lock failure must never crash playback.
     */
    private fun acquirePlaybackWakeLock() {
        val wl = playbackWakeLock ?: return
        try {
            if (!wl.isHeld) wl.acquire()
            wakeLockHeld = wl.isHeld
            recordAcquireForOscillationDetection()
        } catch (t: Throwable) {
            Log.w("LofiPodPlayback", "WakeLock acquire failed: ${t.message}")
            wakeLockHeld = false
        }
    }

    /**
     * Throttled aggregator for [AnalyticsListener.onAudioUnderrun]
     * events. The user-reported 3-5s playback loop appears at the audio-
     * HAL layer as repeated AudioTrack underruns; logging each one
     * individually would flood the diagnostics ring. Aggregate in a
     * 30s window and emit one entry per window with the count + worst
     * "elapsed since last feed" measurement so we can see severity at a
     * glance without losing the signal. See the field docs above for the
     * open/close rules.
     */
    private fun recordAudioUnderrun(
        @Suppress("UNUSED_PARAMETER") bufferSize: Int,
        bufferSizeMs: Long,
        elapsedSinceLastFeedMs: Long,
        player: Player,
    ) {
        openDropoutWindow(player)
        underrunWindowCount++
        underrunWindowBufferMs = bufferSizeMs
        if (elapsedSinceLastFeedMs > underrunWindowWorstElapsedMs) {
            underrunWindowWorstElapsedMs = elapsedSinceLastFeedMs
        }
    }

    /**
     * True when the player has genuinely stopped (no intent to play, or
     * ENDED / IDLE) — as opposed to a rebuffer, where isPlaying is false
     * but playWhenReady still holds and playback resumes on its own.
     */
    private fun isRealStop(player: Player): Boolean =
        !player.playWhenReady ||
            player.playbackState == Player.STATE_ENDED ||
            player.playbackState == Player.STATE_IDLE

    /** Open the dropout window if none is open: the first underrun,
     *  rebuffer or feed stall of a burst stamps the item, the health
     *  snapshot and the output route, and arms the 30 s timer. */
    private fun openDropoutWindow(player: Player) {
        if (underrunWindowCount != 0 || windowRebuffers != 0 ||
            windowOutputStalls != 0 || windowCushionedStalls != 0
        ) return
        underrunWindowStartMs = System.currentTimeMillis()
        underrunWindowItem = itemTag(player)
        underrunWindowHealth = com.lofipod.app.diagnostics.AudioHealth.snapshot()
        windowRoute = outputWatch?.routeLabel() ?: "?"
        underrunFlushJob?.cancel()
        underrunFlushJob = scope.launch {
            delay(AUDIO_UNDERRUN_WINDOW_MS)
            flushDropoutWindow()
        }
    }

    /** Write the open dropout window (if any) and reset. Called by the
     *  window timer and whenever playback really stops (pause, end,
     *  error) — never on a rebuffer edge; see [isRealStop]. One
     *  `audio_dropout_window` entry (v0.11.12; `audio_underrun_window`
     *  before) carries underruns, rebuffers and feed stalls. */
    private fun flushDropoutWindow() {
        underrunFlushJob?.cancel()
        underrunFlushJob = null
        if (underrunWindowCount == 0 && windowRebuffers == 0 &&
            windowOutputStalls == 0 && windowCushionedStalls == 0
        ) return
        val spanS = ((System.currentTimeMillis() - underrunWindowStartMs) / 1000L).coerceAtLeast(1L)
        val parts = buildList {
            if (underrunWindowCount > 0) add(
                "$underrunWindowCount underrun(s), worst feed gap ${underrunWindowWorstElapsedMs}ms " +
                    "(buffer sized ${underrunWindowBufferMs}ms)"
            )
            if (windowRebuffers > 0) add(
                "$windowRebuffers rebuffer(s), worst ${windowWorstRebufferMs}ms"
            )
            val stalls = windowOutputStalls + windowCushionedStalls
            if (stalls > 0) add(
                "$stalls feed stall(s): $windowOutputStalls with no refill (output stopped taking audio), " +
                    "$windowCushionedStalls refilled (covered by the buffer) [" +
                    windowStallNotes.joinToString(", ") +
                    (if (stalls > windowStallNotes.size) ", ..." else "") + "]"
            )
        }
        com.lofipod.app.diagnostics.AppDiagnostics.recordPlayback(
            "audio_dropout_window",
            parts.joinToString("; ") + " over ${spanS}s out=$windowRoute " +
                "$underrunWindowItem | $underrunWindowHealth",
        )
        underrunWindowStartMs = 0L
        underrunWindowCount = 0
        underrunWindowWorstElapsedMs = 0L
        underrunWindowBufferMs = 0L
        underrunWindowItem = ""
        underrunWindowHealth = ""
        windowRebuffers = 0
        windowWorstRebufferMs = 0L
        windowOutputStalls = 0
        windowCushionedStalls = 0
        windowStallNotes.clear()
        windowRoute = ""
    }

    /**
     * Rebuffer measurement from the state edges. A drop from READY to
     * BUFFERING while the user wants playback, more than
     * [REBUFFER_SETTLE_MS] after a seek or item change, opens one; READY
     * with playWhenReady still true closes and records it. Anything else
     * (a pause, a seek, an end, an error) abandons it.
     */
    private fun trackRebuffer(player: Player, state: Int) {
        val now = android.os.SystemClock.elapsedRealtime()
        val previous = lastPlaybackState
        lastPlaybackState = state
        when (state) {
            Player.STATE_BUFFERING -> {
                if (previous == Player.STATE_READY && player.playWhenReady &&
                    now - lastDiscontinuityAtMs > REBUFFER_SETTLE_MS
                ) {
                    rebufferStartedAtMs = now
                    rebufferOwesUnderrun = true
                }
            }
            Player.STATE_READY -> {
                val started = rebufferStartedAtMs
                rebufferStartedAtMs = 0L
                if (started == 0L || !player.playWhenReady) rebufferOwesUnderrun = false
                if (started != 0L && player.playWhenReady) {
                    rebufferEndedAtMs = now
                    val lengthMs = now - started
                    com.lofipod.app.audio.AudioDropoutMonitor.noteRebuffer(lengthMs)
                    openDropoutWindow(player)
                    windowRebuffers++
                    if (lengthMs > windowWorstRebufferMs) windowWorstRebufferMs = lengthMs
                }
            }
            else -> {
                rebufferStartedAtMs = 0L
                rebufferOwesUnderrun = false
            }
        }
    }

    /**
     * Main thread: a feed stall reported by the playback thread, with the
     * audio pushed in the [com.lofipod.app.audio.AudioDropoutMonitor.REFILL_WINDOW_MS]
     * after it. At the normal pace the thread pushes windowMs x speed of
     * media; after the app itself stalled it also refills what the
     * AudioTrack drained meanwhile, about gap x speed more. Half of that
     * extra or more = refilled (the buffer covered it); less = the output
     * stopped taking audio, which is what the listener hears as a gap.
     * Unmeasured (cut short by a flush or a pause) counts as refilled.
     * A stall that ran into an underrun counts as the app's, never the
     * output's: the underrun already counts it.
     */
    private fun onFeedStall(gapMs: Long, refilledMs: Long, windowMs: Long, player: Player) {
        val speed = player.playbackParameters.speed.toDouble().coerceAtLeast(0.1)
        // A stall that ran the AudioTrack dry was the app (the underrun is
        // already counted); after one that long the refill is capped by the
        // buffer's size, so the burst test below would misread it.
        val hitUnderrun = lastUnderrunAtMs != 0L &&
            android.os.SystemClock.elapsedRealtime() - lastUnderrunAtMs < gapMs + windowMs + 1_000L
        val outputSide = !hitUnderrun && refilledMs >= 0L &&
            refilledMs - windowMs * speed < 0.5 * gapMs * speed
        com.lofipod.app.audio.AudioDropoutMonitor.noteFeedStall(gapMs, outputSide)
        openDropoutWindow(player)
        if (outputSide) windowOutputStalls++ else windowCushionedStalls++
        if (windowStallNotes.size < MAX_STALL_NOTES) {
            val refill = if (refilledMs >= 0L) "${refilledMs}ms in ${windowMs}ms" else "?"
            windowStallNotes.add("${gapMs}ms gap/$refill ${if (outputSide) "no refill" else "refilled"}")
        }
    }

    private fun playWhenReadyReasonName(reason: Int): String = when (reason) {
        Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST -> "user request"
        Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS -> "audio focus loss (another app took the audio)"
        Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY -> "output disconnected (becoming noisy)"
        Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE -> "remote player"
        Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM -> "end of item"
        Player.PLAY_WHEN_READY_CHANGE_REASON_SUPPRESSED_TOO_LONG -> "suppressed too long"
        else -> "reason $reason"
    }

    private fun suppressionReasonName(reason: Int): String = when (reason) {
        Player.PLAYBACK_SUPPRESSION_REASON_NONE -> "none"
        Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS -> "transient audio focus loss (another app)"
        2 -> "unsuitable audio route"
        3 -> "unsuitable audio output"
        else -> "reason $reason"
    }

    /** "guid=… at 123s src=file" for the player's current item. */
    private fun itemTag(player: Player): String {
        val item = player.currentMediaItem ?: return "guid=(none)"
        val scheme = item.localConfiguration?.uri?.scheme?.lowercase() ?: "?"
        return "guid=${item.mediaId} at ${player.currentPosition / 1000}s src=$scheme"
    }

    /** Mirror the current item into [com.lofipod.app.diagnostics.AudioHealth]. */
    private fun publishLiveItem(player: Player) {
        val item = player.currentMediaItem
        com.lofipod.app.diagnostics.AudioHealth.liveGuid = item?.mediaId
        com.lofipod.app.diagnostics.AudioHealth.liveSourceScheme =
            item?.localConfiguration?.uri?.scheme?.lowercase()
    }

    /**
     * Push the current wall-clock onto [recentAcquireTimestamps], trim
     * anything outside the oscillation window, and if the resulting
     * acquire-count breaches the threshold AND we haven't logged within
     * the last cooldown, drop a single diagnostics breadcrumb. Throttled
     * so a chronic stall doesn't paper the diagnostics ring with one
     * entry per second.
     */
    private fun recordAcquireForOscillationDetection() {
        val now = System.currentTimeMillis()
        recentAcquireTimestamps.addLast(now)
        while (recentAcquireTimestamps.isNotEmpty() &&
            now - recentAcquireTimestamps.first() > WAKE_LOCK_OSCILLATION_WINDOW_MS
        ) {
            recentAcquireTimestamps.removeFirst()
        }
        if (recentAcquireTimestamps.size >= WAKE_LOCK_OSCILLATION_THRESHOLD &&
            now - lastOscillationLogAtMs >= WAKE_LOCK_OSCILLATION_COOLDOWN_MS
        ) {
            lastOscillationLogAtMs = now
            com.lofipod.app.diagnostics.AppDiagnostics.recordPlayback(
                "wake_lock_oscillation",
                "${recentAcquireTimestamps.size} acquires in " +
                    "${WAKE_LOCK_OSCILLATION_WINDOW_MS / 1000}s window — " +
                    "isPlaying is flip-flopping, likely DSP underrun / network rebuffer cycle",
            )
        }
    }

    /** Symmetric release; tolerant of unheld-state via the [isHeld] guard. */
    private fun releasePlaybackWakeLock() {
        val wl = playbackWakeLock ?: return
        try {
            if (wl.isHeld) wl.release()
        } catch (t: Throwable) {
            Log.w("LofiPodPlayback", "WakeLock release failed: ${t.message}")
        } finally {
            wakeLockHeld = wl.isHeld
        }
    }
}
