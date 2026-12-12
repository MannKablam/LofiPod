package com.lofipod.app.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos

/**
 * Silence-skipping audio processor with runtime-tunable aggressiveness.
 *
 * Why custom (not Media3's `SilenceSkippingAudioProcessor`): Media3's processor
 * takes its parameters at construction time and offers no setter, so changing
 * aggressiveness at runtime would mean rebuilding the audio sink — and the
 * EQ/preset UX language calls for staged levels (off / L1 / L2 / L3) the user
 * can flip between like an EQ preset.
 *
 * Algorithm:
 *   - Scan 16-bit PCM frames; per frame, compute peak abs amplitude across
 *     channels.
 *   - When peak stays below the level's threshold for at least
 *     `paddingFrames + minSilenceFrames` consecutive frames, start dropping
 *     subsequent silent frames. This means the FIRST `paddingFrames` of every
 *     pause always plays through (so transitions don't sound abrupt) and
 *     pauses shorter than `minSilenceFrames` aren't compressed at all.
 *   - On the first loud frame, reset state and emit normally.
 *
 * Runs after the EQ in the audio chain — silence-detect against the
 * EQ-treated signal so a heavy bass cut doesn't accidentally hide low-end
 * room rumble that we'd otherwise classify as silence.
 *
 * **Splice ramps (v0.11.6).** Dropping frames joins two points of the
 * waveform that were never adjacent. The padding we keep is below the
 * threshold (~3–6% of full scale) but not zero, and the first loud frame
 * after the gap is above it, so a hard cut steps the waveform by up to
 * about twice the threshold — a tick at every splice, and on episodes with
 * a quiet music bed or room tone near the threshold, a train of them. Each
 * splice is now faded: the last [RAMP_MS] of the kept padding ramps down
 * to silence right before dropping starts (we know in advance where the
 * padding window ends, so no look-ahead buffer is needed), and the audio
 * after the gap ramps back up over [RAMP_MS]. Raised-cosine shapes with
 * zero slope at both ends. A short pause that ends inside the fade-out
 * zone (before anything was dropped) simply fades back in from wherever
 * the gain got to — a few milliseconds' dip in an already-quiet stretch.
 *
 * **Configure/flush contract.** Like every BaseAudioProcessor, a format
 * from [onConfigure] only becomes active at the next flush (Media3 drains
 * the old-format audio through the chain first); the frame geometry and
 * level params switch in [onFlush], never mid-stream.
 */
class SilenceSkippingProcessor : BaseAudioProcessor() {

    /** 0 = off (passthrough), 1..3 = stages from gentle to aggressive.
     *  Written from the UI thread; the audio thread notices the change
     *  (vs [appliedLevel]) at its next buffer and re-derives params there. */
    @Volatile private var level: Int = 0

    // ---- audio-thread state ----
    private var sampleRate = 0
    private var channelCount = 0
    private var bytesPerFrame = 0
    private var appliedLevel = -1

    private data class Params(
        val minSilenceFrames: Int,
        val paddingFrames: Int,
        val threshold: Int,
    )

    private var params = Params(0, 0, 0)
    private var silentFrameCount = 0

    /** Splice ramp length in frames at the active rate. */
    private var rampFrames = 0
    /** Current splice gain, 0..1. 1 = untouched audio. */
    private var gain = 1.0
    /** Frames into the fade-in after a splice; -1 = no fade-in running. */
    private var fadeInPos = -1
    /** Gain the running fade-in started from (a fade-out may have stopped
     *  part-way when a short pause ended inside the fade zone). */
    private var fadeInFrom = 0.0
    /** Reused frame scratch so a ramped frame is read once. */
    private var frameScratch = ShortArray(0)

    fun setLevel(l: Int) {
        level = l.coerceIn(0, 3)
    }

    fun currentLevel(): Int = level

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            throw UnhandledAudioFormatException(inputAudioFormat)
        }
        return inputAudioFormat
    }

    override fun onFlush() {
        // The configured format is active as of this flush.
        val fmt = inputAudioFormat
        if (fmt.sampleRate > 0 && fmt.channelCount > 0) {
            sampleRate = fmt.sampleRate
            channelCount = fmt.channelCount
            bytesPerFrame = 2 * channelCount
            rampFrames = (sampleRate * RAMP_MS / 1000).coerceAtLeast(1)
            if (frameScratch.size < channelCount) frameScratch = ShortArray(channelCount)
            appliedLevel = -1  // re-derive params for the new rate
        } else {
            sampleRate = 0
            channelCount = 0
            bytesPerFrame = 0
        }
        resetRunState()
    }

    override fun onReset() {
        sampleRate = 0
        channelCount = 0
        bytesPerFrame = 0
        appliedLevel = -1
        resetRunState()
    }

    private fun resetRunState() {
        silentFrameCount = 0
        gain = 1.0
        fadeInPos = -1
        fadeInFrom = 0.0
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val l = level
        // Off → passthrough via per-short writes. Avoids the bulk
        // `out.put(inputBuffer)` transfer which, when stacked on the same
        // chain as another BaseAudioProcessor doing the same thing (the EQ in
        // its FLAT/disabled state), tripped Media3 1.4.1's audio sink into
        // ERROR_CODE_FAILED_RUNTIME_CHECK on the first decoder buffer. The
        // workaround the user discovered before this fix landed was bumping
        // Skip-silence to L1 to push it off the bulk-put path. Both
        // processors now use per-short copies in passthrough so neither path
        // hits the trigger.
        if (l == 0 || channelCount == 0) {
            val src = inputBuffer.order(ByteOrder.nativeOrder())
            val out = replaceOutputBuffer(src.remaining()).order(ByteOrder.nativeOrder())
            while (src.hasRemaining()) {
                out.putShort(src.short)
            }
            out.flip()
            appliedLevel = l
            resetRunState()
            return
        }
        if (l != appliedLevel) {
            // Level changed (or first buffer at this rate): re-derive the
            // framing and start a fresh run, so an in-flight silence run
            // doesn't carry stale framing. Applied here on the audio thread
            // — the old setter mutated these fields from the UI thread
            // while this loop was reading them.
            params = paramsFor(sampleRate, l)
            appliedLevel = l
            resetRunState()
        }

        val totalFrames = inputBuffer.remaining() / bytesPerFrame
        if (totalFrames == 0) return

        val src = inputBuffer.order(ByteOrder.nativeOrder())
        // Worst case = all frames pass through; allocate that.
        val out = replaceOutputBuffer(inputBuffer.remaining()).order(ByteOrder.nativeOrder())

        val emitWhile = params.paddingFrames + params.minSilenceFrames
        val threshold = params.threshold
        // The fade-out occupies the last rampFrames of the emitted window,
        // reaching zero exactly at the last frame before dropping begins.
        val ramp = rampFrames.coerceAtMost(emitWhile.coerceAtLeast(1))
        val fadeOutStart = emitWhile - ramp
        val scratch = frameScratch

        for (frame in 0 until totalFrames) {
            // Read the frame once into scratch, tracking peak abs amplitude.
            var peak = 0
            for (ch in 0 until channelCount) {
                val s = src.short
                scratch[ch] = s
                val a = abs(s.toInt())
                if (a > peak) peak = a
            }

            if (peak < threshold) {
                silentFrameCount++
                if (silentFrameCount > emitWhile) {
                    // Past the head-padding + min-silence window: drop the
                    // frame. The fade-out already brought gain to 0, so
                    // the next emitted frame resumes from silence.
                    gain = 0.0
                    fadeInPos = -1
                    continue
                }
                // Still in the head-padding + min-silence window — emit.
                // Pauses shorter than min-silence pass through entirely;
                // longer ones get truncated only after this window
                // elapses. Inside the last `ramp` frames of the window,
                // fade toward zero so the splice lands on silence.
                if (silentFrameCount > fadeOutStart) {
                    val t = (silentFrameCount - fadeOutStart).toDouble() / ramp
                    val target = 0.5 + 0.5 * cos(PI * t)  // 1 -> 0
                    // Never ramp UP inside a fade-out (a fade-in may still
                    // be finishing from an earlier splice).
                    if (target < gain) gain = target
                    fadeInPos = -1
                } else {
                    advanceFadeIn(ramp)
                }
            } else {
                // Loud frame ends the silent run. If the run had pulled the
                // gain down (a splice, or a fade-out cut short), ramp back
                // up over the next `ramp` frames.
                silentFrameCount = 0
                if (gain < 1.0 && fadeInPos < 0) {
                    fadeInPos = 0
                    fadeInFrom = gain
                }
                advanceFadeIn(ramp)
            }
            writeFrame(out, scratch)
        }

        out.flip()
    }

    /** Step the post-splice fade-in by one frame (no-op when none runs). */
    private fun advanceFadeIn(ramp: Int) {
        if (fadeInPos < 0) return
        fadeInPos++
        if (fadeInPos >= ramp) {
            gain = 1.0
            fadeInPos = -1
        } else {
            val t = fadeInPos.toDouble() / ramp
            gain = fadeInFrom + (1.0 - fadeInFrom) * (0.5 - 0.5 * cos(PI * t))
        }
    }

    private fun writeFrame(out: ByteBuffer, scratch: ShortArray) {
        val g = gain
        if (g >= 1.0) {
            for (ch in 0 until channelCount) out.putShort(scratch[ch])
        } else {
            for (ch in 0 until channelCount) {
                out.putShort((scratch[ch] * g).toInt().toShort())
            }
        }
    }

    companion object {
        /**
         * Per-level params, tuned for podcast voice content.
         * - L1 (gentle):     only catches dead-air pauses; conversational gaps
         *                    pass through.
         * - L2 (standard):   typical pauses get tightened; transitions stay
         *                    natural.
         * - L3 (aggressive): tight conversational gaps, higher amplitude
         *                    threshold so even quiet breaths can count as
         *                    silence.
         *
         * Threshold is in 16-bit signed PCM units — 1024 ≈ 3% of full scale,
         * 2048 ≈ 6%.
         */
        /** Splice fade length. 8 ms: far longer than the ~1 ms it takes a
         *  step to read as a click, far shorter than a syllable onset, so
         *  the softened attack on the first loud frames is inaudible. */
        private const val RAMP_MS = 8

        private fun paramsFor(sampleRate: Int, level: Int): Params {
            val (msMin, msPad, thr) = when (level) {
                1 -> Triple(800, 200, 1024)
                2 -> Triple(400, 100, 1024)
                3 -> Triple(200, 50, 2048)
                else -> Triple(0, 0, 0)
            }
            return Params(
                minSilenceFrames = sampleRate * msMin / 1000,
                paddingFrames = sampleRate * msPad / 1000,
                threshold = thr,
            )
        }
    }
}
