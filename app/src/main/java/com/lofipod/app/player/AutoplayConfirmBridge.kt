package com.lofipod.app.player

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-wide handoff between the app-side [PlayerController] (which
 * owns the autoplay-confirmation timer and the advance chain) and the
 * service-side [PlaybackService] (which receives BT / vehicle /
 * system-notification media-button events via its MediaSession callback
 * and its session player). Same JVM, single-process app — a singleton
 * with `@Volatile` fields is enough; no IPC needed.
 *
 * Lifecycle:
 *   - PlayerController.connect → [bind] (pins the live controller as the
 *     confirm target; the process-scoped controller re-pins itself on
 *     every activity recreation, a harmless same-instance overwrite).
 *   - PlayerController.release → [unbind] (drops the pin so a released
 *     controller can't be driven by media buttons; unused on the
 *     process-scoped happy path, where the pin lives as long as the JVM).
 *   - PlaybackService.MediaSession.Callback → [handleMediaButtonPlayPause]
 *     on every external play/pause attempt.
 *
 * **Parked-finished state (v0.11.6).** The second job of this bridge: the
 * "the loaded item is a FINISHED episode sitting at its end, and nobody
 * has deliberately asked to play it since" flag ([parkedFinishedGuid]).
 * Media3's default play handling (Util.handlePlayButtonAction) restarts
 * an ENDED item from 0:00 — so a car head unit's PLAY-on-connect, an
 * Android Auto auto-resume or a steering-wheel press used to replay the
 * episode the listener had just finished (and, before durable completion,
 * un-finish it). The service consults this flag on every EXTERNAL play
 * and, while it is set, routes the press to [handleExternalPlayAtFinishedEnd]
 * (play the next episode, or stay quiet) instead.
 *
 *   Set:    PlaybackService at STATE_ENDED; PlayerController.forceEpisodeEnd;
 *           the cold-start restore of a completed row (not one whose
 *           replay was under way); the bulk Undo of a Mark as unplayed
 *           that puts a parked item back at its end.
 *   Cleared: every deliberate in-app action (play/toggle/seek/jump/
 *           playEpisode — the latter again right before its load), Mark
 *           as unplayed on the item, an own-uid play the session lets through (the
 *           notification's play button = deliberate replay), a media-item
 *           transition to a DIFFERENT mediaId, and a seek that lands away
 *           from the end. Same-id swaps (download handoffs, the restore's
 *           own setMediaItem) deliberately keep it.
 *
 * All writers and readers run on the main thread in practice (player
 * callbacks, the session callback, controller entry points); the fields
 * are volatile / a StateFlow anyway so a stray off-thread read is safe.
 */
object AutoplayConfirmBridge {
    @Volatile private var instance: PlayerController? = null

    private val mainHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }

    private val _parkedFinishedGuid = MutableStateFlow<String?>(null)

    /**
     * Guid of the finished episode parked at its end, or null. Observable
     * so the Episodes list can keep showing a parked finished row as
     * finished ("Replay" + check) instead of as the generic current row.
     */
    val parkedFinishedGuid: StateFlow<String?> = _parkedFinishedGuid.asStateFlow()

    /**
     * Set when STATE_ENDED arrives for an item that was ALREADY parked as
     * finished — i.e. not a new completion but the same end delivered
     * again (a download handoff or other same-id re-prepare at the end
     * position, or a restored finished row whose real stream is shorter
     * than its stored duration). The controller consumes it in
     * handleEpisodeEnded and skips the advance, so a re-delivered end can
     * never autoplay a second episode the listener didn't ask for.
     */
    @Volatile private var repeatEndGuid: String? = null

    fun bind(controller: PlayerController) {
        instance = controller
    }

    fun unbind(controller: PlayerController) {
        // Reference-equality guard: if a faster activity recreate has
        // already swapped in a new controller we don't want to null out
        // the new pin from the old controller's release.
        if (instance === controller) instance = null
    }

    /**
     * Called by `PlaybackService.MediaSession.Callback.onPlayerCommandRequest`
     * for every `Player.COMMAND_PLAY_PAUSE` arriving from a remote
     * controller (BT, vehicle, system notification, etc).
     *
     * Returns `true` if the autoplay countdown was PERCEPTIBLY running
     * (post-first-beep, playback live — same
     * [PlayerController.shouldConsumePlayPauseAsAutoplayConfirm] gate as
     * the in-app button) and we ran the confirm — the caller then denies
     * the play/pause command so playback continues uninterrupted. Returns
     * `false` otherwise so the caller lets the command through to default
     * play/pause handling. The gate matters: before the first beep a
     * remote listener has heard nothing — their pause press is a pause
     * press, and consuming it here both ate the command AND cancelled the
     * auto-pause that would have ended the run.
     *
     * Reads the gate directly off the bound controller's state rather
     * than mirroring it on this bridge. That avoids a race where the
     * timer body has cleared its state but a collector-driven mirror
     * hasn't caught up yet, which would let an auto-pause command from
     * within the timer be intercepted as if it were a remote button press.
     */
    fun handleMediaButtonPlayPause(): Boolean {
        val ctrl = instance ?: return false
        if (!ctrl.shouldConsumePlayPauseAsAutoplayConfirm()) return false
        ctrl.confirmAutoplayContinuation()
        return true
    }

    // ---- Parked-finished state ----

    /** Mark [guid] as a finished episode parked at its end. */
    fun parkFinished(guid: String) {
        _parkedFinishedGuid.value = guid
    }

    /**
     * Service-side STATE_ENDED entry point: park [guid], first noting
     * whether it was already parked (a re-delivered end — see
     * [repeatEndGuid]).
     */
    fun noteEndOfStream(guid: String) {
        repeatEndGuid = if (_parkedFinishedGuid.value == guid) guid else null
        _parkedFinishedGuid.value = guid
    }

    /**
     * True exactly once per re-delivered end of [guid]; the controller's
     * end handler skips the advance when it is.
     */
    fun consumeRepeatEnd(guid: String): Boolean {
        if (repeatEndGuid != guid) return false
        repeatEndGuid = null
        return true
    }

    fun isParkedFinished(guid: String?): Boolean =
        guid != null && _parkedFinishedGuid.value == guid

    /** Deliberate action: the parked finished item is no longer "untouched". */
    fun clearParkedFinished() {
        _parkedFinishedGuid.value = null
        repeatEndGuid = null
    }

    /** Clear only when [guid] is the parked one (e.g. it was just marked unplayed). */
    fun clearParkedFinishedIf(guid: String) {
        if (_parkedFinishedGuid.value == guid) clearParkedFinished()
    }

    /**
     * Media-item transition: a DIFFERENT item replaces the parked one →
     * clear. A same-id swap (download handoff, the restore's own
     * setMediaItem) keeps the flag — the finished item is still the one
     * sitting there.
     */
    fun onMediaItemChanged(mediaId: String?) {
        val parked = _parkedFinishedGuid.value ?: return
        if (mediaId != parked) clearParkedFinished()
    }

    /**
     * The service intercepted an EXTERNAL play (car, Bluetooth key,
     * Android Auto) while [guid] sat parked as finished. Hand it to the
     * controller's advance chain — posted, never run inline, because the
     * caller is in the middle of a Media3 session dispatch and the advance
     * issues new session commands of its own. [detail] (package / uid /
     * route / player state) goes into the controller's single
     * `remote_play_at_end` diagnostics entry with the outcome appended.
     */
    fun handleExternalPlayAtFinishedEnd(guid: String, detail: String) {
        val ctrl = instance
        if (ctrl == null) {
            com.lofipod.app.diagnostics.AppDiagnostics.recordPlayback(
                "remote_play_at_end",
                "$detail -> no controller bound, stayed paused",
            )
            return
        }
        mainHandler.post { ctrl.onExternalPlayAtFinishedEnd(guid, detail) }
    }
}
