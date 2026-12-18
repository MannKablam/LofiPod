package com.lofipod.app.player

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.lofipod.app.diagnostics.AppDiagnostics

/**
 * Records where the audio goes and what outside the app interrupts it,
 * into [AppDiagnostics.Category.OUTPUT] (v0.11.12).
 *
 * Field report that prompted it: hiccups every 10-30 s over Bluetooth with
 * nothing in the log to say why. None of these were recorded before:
 *  - output devices connecting and dropping (a Bluetooth link that
 *    reconnects, a headset switching to its call profile);
 *  - the device media is actually routed to (Android 13+);
 *  - other apps' sounds starting while LofiPod plays (notification sounds,
 *    navigation voice, the assistant), which can duck or pause it.
 *
 * Main-thread confined: both platform callbacks are delivered on the main
 * looper, and [logRouteIfChanged] is called from the service's listeners.
 * Every platform call is wrapped: a diagnostics hook must never take
 * playback down.
 *
 * @param playbackTag returns "guid=... at 123s src=file playing=true" for
 *  the live item, so each entry says what was playing when it happened.
 * @param wantsToPlay whether the user currently wants playback; other-app
 *  sounds are only logged while it is true.
 */
class AudioOutputWatch(
    context: Context,
    private val playbackTag: () -> String,
    private val wantsToPlay: () -> Boolean,
) {
    private val audioManager =
        context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private var deviceCallback: AudioDeviceCallback? = null
    private var playbackCallback: AudioManager.AudioPlaybackCallback? = null

    /** Ids of the output devices already known, so the replay of the
     *  current devices some platform versions send on registration is not
     *  logged as new connections. */
    private val knownSinkIds = HashSet<Int>()
    private var lastRoute: String? = null
    /** Other apps' sounds playing now, and as of the last entry written. */
    private var liveOtherUsages: Set<Int> = emptySet()
    private var loggedOtherUsages: Set<Int> = emptySet()
    private var lastOtherAudioLogAtMs = 0L
    private var otherAudioChangesHeldBack = 0
    /** Own handler, so stop() can drop a pending trailing entry without
     *  touching anything else on the main looper. */
    private val handler = Handler(Looper.getMainLooper())
    private var otherAudioFlushPending = false

    fun start() {
        val am = audioManager ?: return
        val main = handler
        val sinks = runCatching { am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList() }
            .getOrDefault(emptyList())
        sinks.forEach { knownSinkIds.add(it.id) }
        AppDiagnostics.recordOutput(
            "audio_outputs",
            "connected: " + sinks.joinToString { describe(it) }.ifEmpty { "(none reported)" } +
                (currentRoute()?.let { " | media plays to $it" } ?: ""),
        )
        lastRoute = currentRoute()

        val dcb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                val fresh = addedDevices.filter { it.isSink && knownSinkIds.add(it.id) }
                if (fresh.isEmpty()) return
                AppDiagnostics.recordOutput(
                    "audio_output_added",
                    fresh.joinToString { describe(it) } + " | " + playbackTag(),
                )
                logRouteIfChanged()
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                val gone = removedDevices.filter { it.isSink && knownSinkIds.remove(it.id) }
                if (gone.isEmpty()) return
                AppDiagnostics.recordOutput(
                    "audio_output_removed",
                    gone.joinToString { describe(it) } + " | " + playbackTag(),
                )
                logRouteIfChanged()
            }
        }
        runCatching { am.registerAudioDeviceCallback(dcb, main) }
            .onSuccess { deviceCallback = dcb }

        val pcb = object : AudioManager.AudioPlaybackCallback() {
            override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) {
                onOtherAudio(configs)
            }
        }
        runCatching { am.registerAudioPlaybackCallback(pcb, main) }
            .onSuccess { playbackCallback = pcb }
    }

    fun stop() {
        handler.removeCallbacksAndMessages(null)
        otherAudioFlushPending = false
        val am = audioManager ?: return
        deviceCallback?.let { runCatching { am.unregisterAudioDeviceCallback(it) } }
        playbackCallback?.let { runCatching { am.unregisterAudioPlaybackCallback(it) } }
        deviceCallback = null
        playbackCallback = null
    }

    /** Log the device media is routed to when it differs from the last one
     *  logged. Android 13+ only; earlier versions have no public query. */
    fun logRouteIfChanged() {
        val route = currentRoute() ?: return
        if (route == lastRoute) return
        lastRoute = route
        AppDiagnostics.recordOutput("audio_route", "media plays to $route | " + playbackTag())
    }

    /** Short label of the route, for other diagnostics entries. */
    fun routeLabel(): String = currentRoute() ?: lastRoute ?: "?"

    private fun currentRoute(): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
        val am = audioManager ?: return null
        return runCatching {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            am.getAudioDevicesForAttributes(attrs).joinToString { describe(it) }
        }.getOrNull()?.ifEmpty { null }
    }

    /**
     * Other apps' playback, by usage. Media from other apps is left out
     * (another player is not an interruption here, and LofiPod's own
     * tracks are media too); so are keyboard and touch sounds, which would
     * only churn the log. While the user wants playback, each change is
     * logged as the difference from the last entry written, at most one
     * entry per [OTHER_AUDIO_MIN_INTERVAL_MS]; a change inside that
     * interval is written by one trailing entry at its end, with the count
     * of changes folded in, so a short sound's "stopped" is never lost.
     * Whether a change counts is decided when it happens: one made while
     * the user wanted playback is written even if playback has paused by
     * the time its entry goes out (the entry's tag shows playing=false);
     * while paused with nothing pending, the baseline just follows along.
     */
    private fun onOtherAudio(configs: List<AudioPlaybackConfiguration>) {
        val usages = configs.mapNotNull { runCatching { it.audioAttributes.usage }.getOrNull() }
            .filter { it != AudioAttributes.USAGE_MEDIA && it != AudioAttributes.USAGE_UNKNOWN &&
                it != AudioAttributes.USAGE_ASSISTANCE_SONIFICATION }
            .toSet()
        if (usages == liveOtherUsages) return
        liveOtherUsages = usages
        if (!wantsToPlay() && otherAudioChangesHeldBack == 0) {
            loggedOtherUsages = usages
            return
        }
        otherAudioChangesHeldBack++
        logOtherAudio()
    }

    private fun logOtherAudio() {
        if (otherAudioChangesHeldBack == 0) return
        val now = SystemClock.elapsedRealtime()
        val wait = lastOtherAudioLogAtMs + OTHER_AUDIO_MIN_INTERVAL_MS - now
        if (wait > 0) {
            if (!otherAudioFlushPending) {
                otherAudioFlushPending = true
                handler.postDelayed({
                    otherAudioFlushPending = false
                    logOtherAudio()
                }, wait)
            }
            return
        }
        val started = liveOtherUsages - loggedOtherUsages
        val stopped = loggedOtherUsages - liveOtherUsages
        val changes = otherAudioChangesHeldBack
        loggedOtherUsages = liveOtherUsages
        otherAudioChangesHeldBack = 0
        // Started and stopped again within the interval: nothing net, but
        // it still happened.
        val parts = buildList {
            if (started.isNotEmpty()) add("started: " + started.joinToString { usageName(it) })
            if (stopped.isNotEmpty()) add("stopped: " + stopped.joinToString { usageName(it) })
            if (isEmpty()) add("brief sound(s) started and stopped")
        }
        lastOtherAudioLogAtMs = now
        AppDiagnostics.recordOutput(
            "other_audio",
            parts.joinToString("; ") +
                (if (changes > 1) " ($changes changes)" else "") +
                " | " + playbackTag(),
        )
    }

    companion object {
        private const val OTHER_AUDIO_MIN_INTERVAL_MS = 5_000L

        fun describe(d: AudioDeviceInfo): String {
            val name = d.productName?.toString()?.trim().orEmpty()
            return typeName(d.type) + if (name.isNotEmpty()) " '$name'" else ""
        }

        /** Device types by value; the newer constants are spelled as numbers
         *  so nothing here needs an API guard. */
        fun typeName(type: Int): String = when (type) {
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "earpiece"
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "phone speaker"
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired headset"
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "wired headphones"
            AudioDeviceInfo.TYPE_LINE_ANALOG -> "line out"
            AudioDeviceInfo.TYPE_LINE_DIGITAL -> "digital line out"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth call profile (SCO)"
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth A2DP"
            AudioDeviceInfo.TYPE_HDMI -> "HDMI"
            AudioDeviceInfo.TYPE_USB_DEVICE -> "USB device"
            AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB accessory"
            AudioDeviceInfo.TYPE_DOCK -> "dock"
            AudioDeviceInfo.TYPE_TELEPHONY -> "telephony"
            AudioDeviceInfo.TYPE_AUX_LINE -> "aux line"
            AudioDeviceInfo.TYPE_USB_HEADSET -> "USB headset"
            AudioDeviceInfo.TYPE_HEARING_AID -> "hearing aid"
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> "phone speaker (safe)"
            25 -> "remote submix"
            26 -> "Bluetooth LE headset"
            27 -> "Bluetooth LE speaker"
            29 -> "HDMI eARC"
            30 -> "Bluetooth LE broadcast"
            else -> "device type $type"
        }

        fun usageName(usage: Int): String = when (usage) {
            AudioAttributes.USAGE_VOICE_COMMUNICATION -> "call audio"
            AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING -> "call tones"
            AudioAttributes.USAGE_ALARM -> "alarm"
            AudioAttributes.USAGE_NOTIFICATION -> "notification"
            AudioAttributes.USAGE_NOTIFICATION_RINGTONE -> "ringtone"
            AudioAttributes.USAGE_NOTIFICATION_EVENT -> "event notification"
            AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY -> "accessibility"
            AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE -> "navigation voice"
            AudioAttributes.USAGE_GAME -> "game"
            AudioAttributes.USAGE_ASSISTANT -> "assistant"
            else -> "usage $usage"
        }
    }
}
