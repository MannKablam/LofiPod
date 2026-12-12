package com.lofipod.app.player

import android.content.Intent
import android.view.KeyEvent
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.session.MediaSession

/**
 * Car / Bluetooth / Android Auto PLAY guard for a finished episode parked
 * at its end ([AutoplayConfirmBridge.parkedFinishedGuid]).
 *
 * The field bug: "finished episode, reconnected upon starting car and
 * replayed the episode." A head unit sends PLAY when it connects; Media3
 * answers PLAY on an ENDED player with Util.handlePlayButtonAction —
 * seekToDefaultPosition() then play() — i.e. a full replay from 0:00.
 *
 * Two interception points, because Media3 reaches the player two ways:
 *
 *  1. **Transport commands** (legacy MediaSessionCompat onPlay from the
 *     Bluetooth AVRCP stack, Android Auto, any Media3 / platform
 *     MediaController) arrive at the session player inside a request
 *     whose caller is exposed as MediaSession.controllerForCurrentRequest.
 *     [FinishedEndGuardPlayer] wraps the ExoPlayer for the session and
 *     swallows play() / setPlayWhenReady(true) / seekToDefaultPosition()
 *     from a NON-own-uid caller while parked, routing the press to
 *     [AutoplayConfirmBridge.handleExternalPlayAtFinishedEnd] instead.
 *
 *     Why here and not in MediaSession.Callback.onPlayerCommandRequest:
 *     that callback only sees COMMAND_PLAY_PAUSE, which Media3 uses for
 *     BOTH play and pause. A car that sends PAUSE as it shuts down (or a
 *     headset pause) would have been read as PLAY and started the next
 *     episode. At the player level the two are distinct calls, and
 *     pause() is never touched.
 *
 *  2. **Media-button key events** (KEYCODE_MEDIA_PLAY / PLAY_PAUSE /
 *     HEADSETHOOK). Media3 hands the raw remote caller to
 *     MediaSession.Callback.onMediaButtonEvent, but if the callback lets
 *     the key through it dispatches the resulting play() as the media
 *     NOTIFICATION controller (own uid) — invisible to (1). So keys are
 *     checked in [interceptMediaButton] while the real caller is still
 *     known. PLAY_PAUSE / HEADSETHOOK only count as play while
 *     playWhenReady is false (otherwise they are pauses).
 *
 * Own-uid callers always pass: the in-app controller (whose deliberate
 * actions already cleared the flag) and the system media notification —
 * on API 33+ its SystemUI controller is resolved by Media3 to the own-uid
 * notification controller; below 33 its buttons are own-process
 * PendingIntents. A notification play on a parked item is therefore a
 * deliberate replay, and the own-uid play clears the flag on the way
 * through.
 */
internal class FinishedEndGuardPlayer(
    player: Player,
    private val session: () -> MediaSession?,
) : ForwardingPlayer(player) {

    override fun play() {
        if (interceptPlay("play")) return
        super.play()
    }

    override fun setPlayWhenReady(playWhenReady: Boolean) {
        if (playWhenReady && interceptPlay("setPlayWhenReady")) return
        super.setPlayWhenReady(playWhenReady)
    }

    /**
     * The rewind half of Media3's play-at-ENDED handling. Swallowed
     * silently for a guarded remote caller — the play() that follows in
     * the same request does the hand-off, so one press = one hook.
     */
    override fun seekToDefaultPosition() {
        if (guardedRemoteCaller() != null) return
        super.seekToDefaultPosition()
    }

    /** True when the call was consumed and handed to the advance hook. */
    private fun interceptPlay(via: String): Boolean {
        val guid = currentMediaItem?.mediaId ?: return false
        if (!AutoplayConfirmBridge.isParkedFinished(guid)) return false
        val caller = session()?.controllerForCurrentRequest ?: return false
        if (caller.uid == android.os.Process.myUid()) {
            // Deliberate replay from our own surfaces (notification play
            // button). Stand the guard down and replay. At ENDED Media3
            // has already rewound (seekToDefaultPosition passed through
            // for this caller); a finished episode parked WITHOUT ENDED
            // (cold-start restore, forced end) gets the same rewind here —
            // otherwise "play" would run its tail and, the flag being gone,
            // count that as a new completion and advance. The parked flag
            // alone decides, NOT position vs duration: every seek away
            // from the end already clears it, and the restore can load a
            // copy longer than the stored duration it parked against
            // (per-request ad stitching, file vs stream), or one whose
            // duration is still unknown while it buffers — both used to
            // skip the rewind. Same rule as PlayerController.togglePlay.
            // (Position > 0 only skips a redundant second seek: from ENDED,
            // Media3's seekToDefaultPosition has already masked the player
            // to 0 and out of ENDED by the time this play() arrives.)
            AutoplayConfirmBridge.clearParkedFinished()
            if (playbackState != Player.STATE_ENDED && currentPosition > 0L) super.seekTo(0L)
            return false
        }
        if (playWhenReady) return false
        AutoplayConfirmBridge.handleExternalPlayAtFinishedEnd(
            guid,
            describe(caller.packageName, caller.uid, via, playbackState, currentPosition, duration),
        )
        return true
    }

    private fun guardedRemoteCaller(): MediaSession.ControllerInfo? {
        val guid = currentMediaItem?.mediaId ?: return null
        if (!AutoplayConfirmBridge.isParkedFinished(guid)) return null
        if (playWhenReady) return null
        val caller = session()?.controllerForCurrentRequest ?: return null
        return caller.takeIf { it.uid != android.os.Process.myUid() }
    }

    companion object {
        /**
         * MediaSession.Callback.onMediaButtonEvent hook. Returns true when
         * the key was a PLAY press from a remote caller on a parked
         * finished item — consumed and handed to the advance hook.
         * Media3 only calls the callback for ACTION_DOWN media-button
         * intents; repeats of a held key are ignored here.
         */
        fun interceptMediaButton(
            session: MediaSession,
            caller: MediaSession.ControllerInfo,
            intent: Intent,
        ): Boolean {
            if (caller.uid == android.os.Process.myUid()) return false
            @Suppress("DEPRECATION")
            val key = intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT) ?: return false
            if (key.action != KeyEvent.ACTION_DOWN || key.repeatCount > 0) return false
            val player = session.player
            val guid = player.currentMediaItem?.mediaId ?: return false
            if (!AutoplayConfirmBridge.isParkedFinished(guid)) return false
            if (player.playWhenReady) return false
            val isPlayPress = when (key.keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY,
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                KeyEvent.KEYCODE_HEADSETHOOK -> true
                else -> false
            }
            if (!isPlayPress) return false
            AutoplayConfirmBridge.handleExternalPlayAtFinishedEnd(
                guid,
                describe(
                    caller.packageName, caller.uid, "key ${KeyEvent.keyCodeToString(key.keyCode)}",
                    player.playbackState, player.currentPosition, player.duration,
                ),
            )
            return true
        }

        private fun describe(
            pkg: String,
            uid: Int,
            via: String,
            state: Int,
            posMs: Long,
            durMs: Long,
        ): String =
            "pkg=$pkg uid=$uid via=$via state=$state " +
                "pos=${posMs / 1000}s dur=${if (durMs > 0) "${durMs / 1000}s" else "?"}"
    }
}
