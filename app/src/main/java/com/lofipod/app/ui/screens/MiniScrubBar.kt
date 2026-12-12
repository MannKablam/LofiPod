package com.lofipod.app.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp

/**
 * The mini player's position bar — DRAG-ONLY.
 *
 * It replaced a Material3 Slider, whose tap-to-seek made the mini player
 * a hazard: the bar spans the full width of a control that is grabbed,
 * brushed and pocket-pressed constantly, and one stray touch anywhere on
 * it jumped the episode — often to near the end, which (before durable
 * progress) silently "finished" it. The full Player keeps tap-to-seek on
 * its StructuredScrubber, where seeking is the point of the screen.
 *
 * Gesture: a deliberate HORIZONTAL drag past touch slop scrubs — the
 * thumb and the host's time readout ([onDragFractionChange]) preview the
 * target live, and the single seek fires on release (per-move seeks storm
 * Media3's pipeline). A tap — or a mostly-vertical swipe — does nothing.
 * The down event is consumed so a tap on the bar also doesn't fall
 * through to the card's open-the-player click: the bar is a dead zone for
 * taps, by request.
 *
 * Also draws the furthest-reached tick (episode_state.furthestMs) when the
 * playhead is well behind it; hosts pass 0 for a finished episode.
 */
@Composable
fun MiniScrubBar(
    positionMs: Long,
    durationMs: Long,
    furthestMs: Long,
    /** Hoisted drag preview fraction (0..1), null when not scrubbing. */
    dragFraction: Float?,
    onDragFractionChange: (Float?) -> Unit,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    var isDragging by remember { mutableStateOf(false) }
    val currentOnDrag by rememberUpdatedState(onDragFractionChange)
    val currentOnSeek by rememberUpdatedState(onSeek)

    // Hold the released drag fraction until the position poll reports the
    // seek, so the thumb doesn't snap back to the pre-seek playhead for a
    // poll cycle. Gated on !isDragging: playback keeps running during a
    // drag, and clearing mid-drag would yank the thumb from the finger.
    LaunchedEffect(positionMs) {
        if (!isDragging && dragFraction != null) currentOnDrag(null)
    }

    // Same palette as the Material3 (1.3) Slider it replaced.
    val inactiveColor = MaterialTheme.colorScheme.secondaryContainer
    val activeColor = MaterialTheme.colorScheme.primary
    val furthestColor = MaterialTheme.colorScheme.secondary

    Canvas(
        modifier
            .fillMaxWidth()
            .height(48.dp)
            .pointerInput(durationMs) {
                // A key change (duration known after a track transition)
                // restarts this block and cancels an in-flight gesture at
                // its suspension point, skipping the release path below —
                // reset the shared drag state so the restarted handler
                // starts clean.
                if (isDragging) {
                    isDragging = false
                    currentOnDrag(null)
                }
                awaitEachGesture {
                    val down = awaitFirstDown()
                    // Taps are dead on this bar (see KDoc): claim the down
                    // so the parent card's click doesn't fire either.
                    down.consume()
                    if (durationMs <= 0) return@awaitEachGesture
                    val w = size.width.toFloat().coerceAtLeast(1f)
                    val slopChange = awaitHorizontalTouchSlopOrCancellation(down.id) { change, _ ->
                        change.consume()
                        isDragging = true
                        currentOnDrag((change.position.x / w).coerceIn(0f, 1f))
                    }
                    if (slopChange != null && isDragging) {
                        var last = (slopChange.position.x / w).coerceIn(0f, 1f)
                        val completed = horizontalDrag(slopChange.id) { change ->
                            change.consume()
                            last = (change.position.x / w).coerceIn(0f, 1f)
                            currentOnDrag(last)
                        }
                        isDragging = false
                        if (completed) {
                            currentOnSeek((last * durationMs).toLong())
                        } else {
                            // Gesture cancelled mid-drag: no seek, thumb
                            // re-follows playback.
                            currentOnDrag(null)
                        }
                    } else if (isDragging) {
                        // Slop crossed but the gesture was cancelled: drop
                        // the preview, no seek.
                        isDragging = false
                        currentOnDrag(null)
                    }
                }
            }
    ) {
        // Geometry mirrors the Material3 1.3 Slider tokens (16dp track,
        // 4 x 44dp handle with a 6dp gap either side, 2dp handle while
        // pressed, stop dot at the end) so the swap keeps the mini
        // player's visual weight.
        val w = size.width
        val trackH = 16.dp.toPx()
        val trackTop = (size.height - trackH) / 2f
        val radius = CornerRadius(trackH / 2f, trackH / 2f)
        val gap = 6.dp.toPx()
        val live = if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
        val frac = dragFraction ?: live
        val thumbW = if (dragFraction != null) 2.dp.toPx() else 4.dp.toPx()
        val thumbX = (frac * w).coerceIn(thumbW / 2f, (w - thumbW / 2f).coerceAtLeast(thumbW / 2f))

        val activeEnd = thumbX - thumbW / 2f - gap
        if (activeEnd > 0f) {
            drawRoundRect(
                color = activeColor,
                topLeft = Offset(0f, trackTop),
                size = Size(activeEnd, trackH),
                cornerRadius = radius,
            )
        }
        val inactiveStart = thumbX + thumbW / 2f + gap
        if (inactiveStart < w) {
            drawRoundRect(
                color = inactiveColor,
                topLeft = Offset(inactiveStart, trackTop),
                size = Size(w - inactiveStart, trackH),
                cornerRadius = radius,
            )
            // Stop indicator.
            drawCircle(
                color = activeColor,
                radius = 2.dp.toPx(),
                center = Offset(w - trackH / 2f, trackTop + trackH / 2f),
            )
        }
        // Furthest-reached tick, overshooting above the track only (same
        // vocabulary as the full Player's scrubber notch).
        if (durationMs > 0 && furthestMs > positionMs + MINI_FURTHEST_SLACK_MS) {
            val x = (furthestMs.toFloat() / durationMs).coerceIn(0f, 1f) * w
            drawLine(
                color = furthestColor.copy(alpha = 0.9f),
                start = Offset(x, trackTop - 6.dp.toPx()),
                end = Offset(x, trackTop + trackH),
                strokeWidth = 2.dp.toPx(),
            )
        }
        // Handle.
        val thumbH = 44.dp.toPx().coerceAtMost(size.height)
        drawRoundRect(
            color = activeColor,
            topLeft = Offset(thumbX - thumbW / 2f, (size.height - thumbH) / 2f),
            size = Size(thumbW, thumbH),
            cornerRadius = CornerRadius(thumbW / 2f, thumbW / 2f),
        )
    }
}

/** Furthest tick hides while the playhead is within this of it. */
private const val MINI_FURTHEST_SLACK_MS = 15_000L
