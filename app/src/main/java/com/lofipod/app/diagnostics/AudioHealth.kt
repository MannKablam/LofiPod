package com.lofipod.app.diagnostics

import android.content.Context
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import com.lofipod.app.LofiPodApp
import com.lofipod.app.audio.AudioChainTelemetry
import com.lofipod.app.player.PlaybackService

/**
 * Process-wide "what else was going on" state for audio triage, plus the
 * one-line health snapshot stamped into every audio-failure diagnostics
 * entry (underrun windows, renderer stalls, sink errors, source handoffs).
 *
 * **Why a snapshot per entry.** The user's report — crackles, dropouts,
 * "worse the longer the app runs", "it seems like a memory issue" — has
 * half a dozen plausible causes that sound identical: heap pressure and
 * blocking GCs, thermal throttling, the background analyzer or ad matcher
 * competing for CPU, a FIR phase mode, skip-silence splices, a stream
 * rebuffering on cellular. An entry that only says "3 underruns in 30 s"
 * cannot tell them apart; the same entry carrying the heap, GC, thermal,
 * load and pipeline settings at that moment usually can, without asking
 * the user what their settings were.
 *
 * **Flags.** [analyzerScanning] / [matcherRunning] are written on the
 * analyzer's scan thread around the decode
 * ([com.lofipod.app.audio.EpisodeAudioAnalyzer]) and around each matcher
 * comparison ([com.lofipod.app.data.EpisodeAnalysisRepository]). [livePlaybackActive] / [liveGuid] / [liveSourceScheme]
 * mirror the real ExoPlayer (written by PlaybackService's analytics
 * listener on the main thread), so non-player code — the analyzer's pacer
 * in particular — can ask "is audio playing right now?" without binding a
 * MediaController. All `@Volatile`: written on one thread, read anywhere.
 */
object AudioHealth {

    /** True while the read-ahead analyzer is decoding an episode. */
    @Volatile var analyzerScanning: Boolean = false

    /** True while the cross-episode ad-span matcher is running. */
    @Volatile var matcherRunning: Boolean = false

    /** True while the service's ExoPlayer reports isPlaying. */
    @Volatile var livePlaybackActive: Boolean = false

    /** mediaId of the service player's current item, null when empty. */
    @Volatile var liveGuid: String? = null

    /** URI scheme of the service player's current item ("file", "http",
     *  "https", "content"), null when empty. */
    @Volatile var liveSourceScheme: String? = null

    private const val MB = 1024L * 1024L

    /**
     * One compact line, e.g.
     * `heap 61/256MB native 38MB gc 412 blocking 3/95ms thermal 1 head 0.42
     *  load avg 0.08 max 0.31 prio -16 analyzer=on matcher=off phase=pure_iir
     *  speed=1.50x skip=L2 voice=0/1/0/0 wake=on src=http`.
     *
     * Cheap enough for the rare entries it decorates (a handful of stat
     * reads and two binder calls for thermal state) but NOT for a hot path
     * — never call it per buffer or per frame. Any individual probe that
     * throws is reported as `?` rather than losing the entry.
     *
     * @param sourceScheme the scheme of the item the entry is about; the
     *   caller usually knows it more precisely than [liveSourceScheme]
     *   (a controller-side entry mid-swap, for instance).
     */
    fun snapshot(sourceScheme: String? = liveSourceScheme, context: Context? = null): String {
        val sb = StringBuilder(220)
        runCatching {
            val rt = Runtime.getRuntime()
            val used = (rt.totalMemory() - rt.freeMemory()) / MB
            sb.append("heap ").append(used).append('/').append(rt.maxMemory() / MB).append("MB")
        }.onFailure { sb.append("heap ?") }
        runCatching {
            sb.append(" native ").append(Debug.getNativeHeapAllocatedSize() / MB).append("MB")
        }
        runCatching {
            val gc = Debug.getRuntimeStat("art.gc.gc-count") ?: "?"
            val bCount = Debug.getRuntimeStat("art.gc.blocking-gc-count") ?: "?"
            val bTime = Debug.getRuntimeStat("art.gc.blocking-gc-time") ?: "?"
            sb.append(" gc ").append(gc).append(" blocking ").append(bCount)
                .append('/').append(bTime).append("ms")
        }
        val ctx = context ?: runCatching { LofiPodApp.instance }.getOrNull()
        val pm = ctx?.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { sb.append(" thermal ").append(pm.currentThermalStatus) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching {
                    val head = pm.getThermalHeadroom(10)
                    if (!head.isNaN()) sb.append(" head ").append("%.2f".format(head))
                }
            }
        }
        runCatching {
            val t = AudioChainTelemetry.computeBufferTimingStats()
            if (t.sampleCount > 0) {
                sb.append(" load avg ").append("%.2f".format(t.avgLoadFactor))
                    .append(" max ").append("%.2f".format(t.maxLoadFactor))
            }
            val prio = AudioChainTelemetry.audioThreadPriority
            if (prio != Int.MIN_VALUE) sb.append(" prio ").append(prio)
            val demotions = AudioChainTelemetry.priorityDemotionCount()
            if (demotions > 0) sb.append(" demoted x").append(demotions)
        }
        sb.append(" analyzer=").append(if (analyzerScanning) "on" else "off")
        sb.append(" matcher=").append(if (matcherRunning) "on" else "off")
        runCatching {
            val eq = PlaybackService.sharedEq
            sb.append(" phase=").append(eq.currentPhaseMode().storageKey)
            sb.append(" speed=").append("%.2fx".format(AudioChainTelemetry.playbackSpeed))
            sb.append(" skip=L").append(PlaybackService.sharedSkipSilence.currentLevel())
            sb.append(" voice=").append(eq.currentDeEsserLevel()).append('/')
                .append(eq.currentWarmthLevel()).append('/')
                .append(eq.currentLevelerLevel()).append('/')
                .append(eq.currentAirLevel())
            sb.append(" rate=").append(AudioChainTelemetry.sampleRate)
                .append('/').append(AudioChainTelemetry.channelCount)
        }
        sb.append(" wake=").append(if (PlaybackService.wakeLockHeld) "on" else "off")
        sb.append(" src=").append(sourceScheme ?: "none")
        return sb.toString()
    }
}
