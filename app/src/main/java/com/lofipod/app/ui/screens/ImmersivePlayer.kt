package com.lofipod.app.ui.screens

import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.util.TypedValue
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDown
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.lofipod.app.LofiPodApp
import com.lofipod.app.R
import com.lofipod.app.player.PlayerController
import com.lofipod.app.ui.theme.ImmersiveColors
import com.lofipod.app.ui.theme.ThemedArtwork
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.random.Random

/*
 * Immersive play (v0.11.6) — tap the Player artwork for a dark stage.
 *
 * The user's ask: "more dark space on the screen for the sake of battery;
 * similar to kntx's Mass Share". So this borrows Mass Share's rendering
 * language (kntx docs/mass-share/mass-share-design.md §6.1, §6.5, §6.7, §7,
 * and MassShareLayer.kt), cut down to what a player needs:
 *
 *  - ENTRY (640ms, FastOutSlowInEasing): one pure-black radial wave spreads
 *    from the artwork's center out past the farthest corner — a single
 *    drawBehind circle with a feathered radial-gradient edge, no offscreen
 *    layer, no BlendMode — while the artwork flies from its place in the
 *    Player to center stage. Everything else in the Player is simply
 *    covered. (Mass Share §7.1 wave + D10's "manual FLIP": the copy is laid
 *    out at its stage size and drawn, in the draw phase, transformed back
 *    onto the source rect, interpolating to identity.)
 *  - STAGE AT REST: big artwork, the title, a large thin elapsed / remaining
 *    readout and the -15 / play-pause / +30 transport, all in ghost gray on
 *    true black, transport as 1dp-bordered glyphs with no fills (§6.5's lock
 *    box look), plus a read-only 2dp hairline progress. Nothing animates at
 *    rest except the clock text (D14 — lets the panel idle), with two
 *    required exceptions: the autoplay-confirm countdown ring (the confirm
 *    tap goes through togglePlay, so the user must see it) and the
 *    buffering ring.
 *  - EXIT (tap anywhere that isn't a button, or Back): the entry played
 *    backwards — the black contracts into the artwork as it flies home
 *    (Mass Share D11).
 *  - REDUCED MOTION (animators disabled, incl. Battery Saver): a 200ms
 *    cross-fade instead of the wave and flight (§7.3), timed at scale 1.
 *  - WINDOW: status bar hidden at rest (transient on swipe), navigation bar
 *    kept (§6.7 revision 4: hiding it raises Android's "Viewing full screen"
 *    bubble + scrim); both bars painted black meanwhile. Screen kept awake,
 *    capped at 60 minutes after the last touch; brightness untouched.
 *  - BURN-IN: the whole stage drifts a few dp every ~60 s, slowly.
 *
 * Host contract (PlayerScreen): remember an [ImmersivePlayerState], put
 * [immersiveArtworkSource] on the artwork, wrap the Scaffold in
 * [ImmersivePlayerHost], and gate a BackHandler on
 * [ImmersivePlayerState.isShowing].
 */

/** Entry duration; the exit is the same timeline played backwards. */
private const val ENTRY_MS = 640

/** Reduced-motion cross-fade, run at animator scale 1 (Mass Share §7.3). */
private const val REDUCED_FADE_MS = 200

/** Width of the wave's soft edge: solid black out to r - feather, clear at r (Mass Share's WaveFeather). */
private val WAVE_FEATHER = 72.dp

/**
 * Title / clock / transport fade in over the last 45% of the entry. The
 * FastOutSlowIn wave has front-loaded most of its growth by then: on a
 * typical portrait phone it already covers the title at 0.55 and the
 * transport row by ~0.65, while their alpha is still under a quarter — so
 * they visibly appear on black, not over the Player. The exit, being the
 * reverse, fades them out first.
 */
private const val PIECES_FADE_START = 0.55f

/** Burn-in drift: at most this far from center on each axis… */
private val DRIFT_MAX = 6.dp

/** …stepping once a minute… */
private const val DRIFT_INTERVAL_MS = 60_000L

/** …over a slow ease, so no step ever reads as a jump. */
private const val DRIFT_EASE_MS = 4_000

/** Keep-awake cap, measured from the last touch (Mass Share's MASS_SHARE_KEEP_AWAKE_MS). */
private const val KEEP_AWAKE_CAP_MS = 60L * 60L * 1000L

/** How long a controller transient message stays on the stage. */
private const val MESSAGE_SHOW_MS = 3_000L

/** Clock poll while paused / idle (nothing moves; this only catches seeks from the notification or a car). */
private const val CLOCK_IDLE_POLL_MS = 500L

/**
 * While playing the poll aims just past the next whole second of media
 * time, so the readout ticks evenly once per second (a flat 500ms poll
 * ticks unevenly: sometimes after 0.5 s, sometimes after 1 s).
 */
private const val CLOCK_ALIGN_SLACK_MS = 20L
private const val CLOCK_MIN_POLL_MS = 50L

private val STAGE_MARGIN = 32.dp
private val STAGE_V_MARGIN = 24.dp
private val ART_INFO_GAP = 28.dp
private val LANDSCAPE_GAP = 40.dp
private val MAX_ART = 520.dp
private val MIN_ART = 140.dp
private val MIN_INFO_WIDTH = 280.dp
private val PLAY_BUTTON = 88.dp
private val SEEK_BUTTON = 60.dp
private val HAIRLINE = 2.dp
private val FURTHEST_TICK_HEIGHT = 8.dp
private val FURTHEST_TICK_WIDTH = 1.5.dp

/** The Player artwork's border (PlayerScreen: 3dp outline @ 0.7), echoed on the flying copy as it leaves. */
private val SOURCE_BORDER = 3.dp

/** Readout sizes tried largest-first until the text fits its width (hour-long episodes need the smaller ones). */
private val READOUT_SIZES = listOf(40.sp, 36.sp, 32.sp, 28.sp, 24.sp, 20.sp)

internal enum class ImmersivePhase { Idle, Entering, Rest, Exiting }

/**
 * Immersive-play state, hoisted to PlayerScreen so the artwork (entry
 * trigger + flight source) and the overlay can share it.
 *
 * [progress] is the entry/exit timeline in LINEAR time, 0 = the Player,
 * 1 = the stage; every consumer applies FastOutSlowIn at read time. That is
 * what makes an interrupted entry reverse along the very same curve (an
 * exit animates the same variable back down from wherever it stopped).
 * [fade] is the reduced-motion cross-fade, 1 on the normal path.
 *
 * Both Animatables are read only in draw / graphicsLayer lambdas, never in
 * composition, so the 640ms animation costs redraws but no recompositions.
 */
@Stable
class ImmersivePlayerState internal constructor() {
    /** The overlay is composed: entering, at rest, or exiting. Gate the host's BackHandler on this. */
    var isShowing by mutableStateOf(false)
        private set

    internal var exiting by mutableStateOf(false)
        private set
    internal var phase by mutableStateOf(ImmersivePhase.Idle)

    /**
     * True while the overlay's flying copy stands in for the Player artwork,
     * which then renders at alpha 0 — otherwise the source would show as a
     * duplicate beside the copy until the wave covered it (~200ms in).
     */
    internal var sourceHidden by mutableStateOf(false)

    /** The Player artwork's coordinates (set by [immersiveArtworkSource]); read live at draw time. */
    internal var sourceCoords: LayoutCoordinates? = null

    internal val progress = Animatable(0f)
    internal val fade = Animatable(1f)

    /** Tap on the artwork. No-op while already showing. */
    fun enter() {
        if (isShowing) return
        exiting = false
        isShowing = true
    }

    /** Tap on the stage, Back, or the episode going away. Idempotent. */
    fun exit() {
        if (isShowing) exiting = true
    }

    internal fun finishExit() {
        isShowing = false
        exiting = false
        sourceHidden = false
        phase = ImmersivePhase.Idle
    }
}

@Composable
fun rememberImmersivePlayerState(): ImmersivePlayerState = remember { ImmersivePlayerState() }

/**
 * The Player artwork's side of immersive play: records its coordinates (the
 * wave's origin and the flight's source/home), hides it while the overlay's
 * copy stands in for it, and makes it the entry tap target. Put it BEFORE
 * the artwork's border so the hide covers the border too.
 */
fun Modifier.immersiveArtworkSource(state: ImmersivePlayerState, enabled: Boolean): Modifier =
    this
        .onPlaced { state.sourceCoords = it }
        .graphicsLayer { alpha = if (state.sourceHidden) 0f else 1f }
        .clickable(enabled = enabled, onClickLabel = "Immersive view", role = Role.Button) {
            state.enter()
        }

/** Forces animator scale 1 for the reduced-motion fade (at scale 0 a plain tween would finish on its first frame). */
private object UnitMotionDurationScale : MotionDurationScale {
    override val scaleFactor: Float = 1f
}

/** Live layout references the draw-phase math reads. Plain fields: never state, never read in composition. */
private class StageGeometry {
    var layer: LayoutCoordinates? = null
    var art: LayoutCoordinates? = null

    /** [c]'s bounds in the overlay's own space, or null when either end isn't attached (left composition). */
    fun rectOf(c: LayoutCoordinates?): Rect? {
        val l = layer ?: return null
        if (c == null || !c.isAttached || !l.isAttached) return null
        return l.localBoundingBoxOf(c, clipBounds = false)
    }
}

/** The clock's inputs, polled by the overlay; read only by the readout and the hairline. */
@Stable
private class ImmersiveClock {
    var positionMs by mutableLongStateOf(0L)
    var durationMs by mutableLongStateOf(0L)
}

/**
 * The stage's anchor: the overlay height first seen at the current width.
 * Hiding the status bar grows the window content at the TOP only (the
 * navigation bar stays), so a stage centered in the live height would jump
 * up by half the status-bar height the moment the bar hides, and back down
 * when it returns. Centering on this anchored height and measuring from the
 * BOTTOM edge — which never moves — keeps the stage still on screen through
 * both. A new width (rotation) re-anchors.
 */
private class StageAnchor {
    var width = -1
    var height = 0
}

private fun piecesAlpha(t: Float): Float =
    ((t - PIECES_FADE_START) / (1f - PIECES_FADE_START)).coerceIn(0f, 1f)

private fun remainingMs(totalMs: Int, fraction: Float): Int =
    (totalMs * fraction.coerceIn(0f, 1f)).roundToInt().coerceAtLeast(1)

/**
 * Hosts the Player's Scaffold ([content]) with the immersive overlay drawn
 * over it as the last sibling — an overlay rather than an if/else swap, so
 * the Player's tab selection and scroll, its waveform state and its polls
 * all survive underneath and are exactly as left on exit.
 *
 * While the overlay is up the Player is also taken out of the accessibility
 * tree (TalkBack must not walk controls hidden under black), and while the
 * stage is fully opaque at rest the Player is not drawn at all: it keeps
 * recomposing under the stage (its 500ms position poll, the scrubber), and
 * nothing of that can be seen, so it shouldn't cost GPU fill either — that
 * is the battery case this whole feature exists for.
 *
 * No furthest-mark parameter on purpose: the stage observes the mark for
 * the PLAYING guid itself (see [ImmersivePlayer]). The host's natural
 * source, PlayerScreen's marks, follows its displayed guid — which reverts
 * to a previewed episode once autoplay advances past it, so the stage
 * would show Y's title and clock with X's tick (or none at all).
 */
@Composable
fun ImmersivePlayerHost(
    state: ImmersivePlayerState,
    controller: PlayerController,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Box(modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxSize()
                .then(if (state.isShowing) Modifier.clearAndSetSemantics { } else Modifier)
                .drawWithContent {
                    // Read in the draw phase: the exit's first frame (phase
                    // -> Exiting) re-enables drawing before any black recedes.
                    val opaque = state.phase == ImmersivePhase.Rest &&
                        state.progress.value >= 1f && state.fade.value >= 1f
                    if (!opaque) drawContent()
                },
        ) {
            content()
        }
        ImmersivePlayer(state = state, controller = controller)
    }
}

/**
 * The immersive overlay. Composes nothing until [ImmersivePlayerState.enter].
 *
 * Self-sufficient on purpose: it reads the controller's state, autoplay
 * timer and position itself rather than taking PlayerScreen's values,
 * because PlayerScreen's position poll follows ITS displayed episode — which
 * becomes a static preview when autoplay advances away from a previewed
 * guid — while the stage must keep showing what is actually playing. The
 * same goes for the hairline's furthest-reached tick.
 */
@Composable
private fun ImmersivePlayer(
    state: ImmersivePlayerState,
    controller: PlayerController,
    modifier: Modifier = Modifier,
) {
    if (!state.isShowing) return

    val playerState by controller.state.collectAsState()
    val app = LocalContext.current.applicationContext as LofiPodApp
    val geometry = remember { StageGeometry() }
    val clock = remember { ImmersiveClock() }
    val lastTouch = remember { MutableStateFlow(SystemClock.uptimeMillis()) }
    val density = LocalDensity.current
    val driftMaxPx = with(density) { DRIFT_MAX.toPx() }
    val drift = remember { Animatable(Offset.Zero, Offset.VectorConverter) }

    // Timeline driver. Keyed on the exit request only: a new request
    // cancels the running animation where it stands and the next one picks
    // up from that value (see ImmersivePlayerState.progress). The reduced-
    // motion check is re-read at every transition start, as Mass Share
    // does — Battery Saver can flip it mid-session.
    LaunchedEffect(state.exiting) {
        val reduced = !ValueAnimator.areAnimatorsEnabled()
        if (!state.exiting) {
            val fresh = state.phase == ImmersivePhase.Idle
            state.phase = ImmersivePhase.Entering
            if (reduced) {
                // Stage at its rest geometry from the start, faded in over
                // the Player; the Player's own artwork stays visible under
                // the fading black (nothing flies, so nothing duplicates).
                state.sourceHidden = false
                state.progress.snapTo(1f)
                if (fresh) state.fade.snapTo(0f)
                withContext(UnitMotionDurationScale) {
                    state.fade.animateTo(
                        1f,
                        tween(remainingMs(REDUCED_FADE_MS, 1f - state.fade.value), easing = LinearEasing),
                    )
                }
            } else {
                state.fade.snapTo(1f)
                state.sourceHidden = true
                state.progress.animateTo(
                    1f,
                    tween(remainingMs(ENTRY_MS, 1f - state.progress.value), easing = LinearEasing),
                )
            }
            state.phase = ImmersivePhase.Rest
        } else {
            state.phase = ImmersivePhase.Exiting
            if (reduced) {
                // The stage fades out in place; let the real artwork show
                // through the fading black (it may still be hidden from a
                // normal-motion entry).
                state.sourceHidden = false
                withContext(UnitMotionDurationScale) {
                    state.fade.animateTo(
                        0f,
                        tween(remainingMs(REDUCED_FADE_MS, state.fade.value), easing = LinearEasing),
                    )
                }
            } else {
                state.sourceHidden = true
                state.progress.animateTo(
                    0f,
                    tween(remainingMs(ENTRY_MS, state.progress.value), easing = LinearEasing),
                )
            }
            // Back to the canonical hidden values before leaving composition
            // (finishExit removes this overlay, cancelling this coroutine).
            state.progress.snapTo(0f)
            state.fade.snapTo(1f)
            state.finishExit()
        }
    }

    // Nothing playing any more (stopped / cleared): leave, the stage would
    // have nothing truthful to show.
    LaunchedEffect(playerState.currentEpisodeGuid) {
        if (playerState.currentEpisodeGuid == null) state.exit()
    }

    // Furthest-reached tick for the PLAYING episode (see the KDoc), the
    // same rule the Player's scrubber uses: unfinished rows only, a
    // finished episode's furthest is just its end. Explicit state + collect
    // keyed on the guid rather than collectAsState, so an autoplay advance
    // drops the previous episode's tick at once instead of drawing it on
    // the new hairline (scaled by the new duration) until Room re-emits.
    // Writing an equal value is a no-op, so the 10 s position saves that
    // re-emit the row recompose nothing unless the mark moved.
    val liveGuid = playerState.currentEpisodeGuid
    var furthestMs by remember(liveGuid) { mutableStateOf<Long?>(null) }
    LaunchedEffect(liveGuid) {
        val g = liveGuid ?: return@LaunchedEffect
        app.db.episodeStateDao().observe(g).collect { row ->
            furthestMs = row?.takeIf { it.completedAt == 0L && it.furthestMs > 0L }?.furthestMs
        }
    }

    // Own position poll — see the KDoc for why not PlayerScreen's.
    LaunchedEffect(controller) {
        while (true) {
            val pos = controller.currentPositionMs()
            clock.positionMs = pos
            clock.durationMs = controller.durationMs()
            val st = controller.state.value
            val wait = if (st.isPlaying) {
                val speed = st.speed.coerceAtLeast(0.25f)
                (((1000L - pos % 1000L) / speed).toLong() + CLOCK_ALIGN_SLACK_MS)
                    .coerceIn(CLOCK_MIN_POLL_MS, 1000L)
            } else CLOCK_IDLE_POLL_MS
            delay(wait)
        }
    }

    // Burn-in drift, at rest only. A tween under animator scale 0 just
    // snaps, which still moves the pixels — the protection is the point,
    // the ease is courtesy.
    val atRest = state.phase == ImmersivePhase.Rest
    LaunchedEffect(atRest, driftMaxPx) {
        if (!atRest) return@LaunchedEffect
        while (true) {
            delay(DRIFT_INTERVAL_MS)
            val target = Offset(
                (Random.nextFloat() * 2f - 1f) * driftMaxPx,
                (Random.nextFloat() * 2f - 1f) * driftMaxPx,
            )
            drift.animateTo(target, tween(DRIFT_EASE_MS, easing = FastOutSlowInEasing))
        }
    }

    // Controller transient messages ("Player isn't connected yet…"): the
    // Player's snackbar host is under this overlay, so the stage shows its
    // own quiet line instead of letting a dead-feeling tap go unexplained.
    var message by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(controller) {
        controller.transientMessages.collectLatest { msg ->
            message = msg
            delay(MESSAGE_SHOW_MS)
            message = null
        }
    }

    ImmersiveSystemBars(hideStatusBar = atRest)
    ImmersiveKeepAwake(lastTouch)

    val outlineColor = MaterialTheme.colorScheme.outline
    val buffering = playerState.isBuffering || playerState.isStalled

    Box(
        modifier
            .fillMaxSize()
            .onPlaced { geometry.layer = it }
            // Observe (never consume) every touch-down: re-arms keep-awake.
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.changes.any { it.changedToDown() }) {
                            lastTouch.value = SystemClock.uptimeMillis()
                        }
                    }
                }
            }
            // Tap on anything that isn't a button = exit. Also what keeps
            // taps from reaching the Player underneath: as the topmost
            // sibling with pointer input everywhere, this layer wins every
            // hit test, during the entry too. Taps DURING the entry are
            // swallowed rather than treated as an exit: the commonest one
            // is the second half of a double tap on the artwork, which
            // would otherwise undo the entry it just started. Back still
            // interrupts an entry (the exit then reverses from mid-flight).
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClickLabel = "Exit immersive view",
                role = Role.Button,
            ) { if (state.phase != ImmersivePhase.Entering) state.exit() }
            .graphicsLayer { alpha = state.fade.value }
            .drawBehind {
                val e = FastOutSlowInEasing.transform(state.progress.value)
                if (e >= 1f) {
                    drawRect(ImmersiveColors.Black)
                    return@drawBehind
                }
                if (e <= 0f) return@drawBehind
                val origin = geometry.rectOf(state.sourceCoords)?.center
                    ?: geometry.rectOf(geometry.art)?.center
                    ?: center
                val far = maxOf(
                    hypot(origin.x, origin.y),
                    hypot(size.width - origin.x, origin.y),
                    hypot(origin.x, size.height - origin.y),
                    hypot(size.width - origin.x, size.height - origin.y),
                )
                val feather = WAVE_FEATHER.toPx()
                val r = (far + feather) * e
                val inner = ((r - feather) / r).coerceIn(0f, 0.999f)
                drawCircle(
                    brush = Brush.radialGradient(
                        0f to ImmersiveColors.Black,
                        inner to ImmersiveColors.Black,
                        1f to ImmersiveColors.Black.copy(alpha = 0f),
                        center = origin,
                        radius = r,
                    ),
                    radius = r,
                    center = origin,
                )
            }
    ) {
        CompositionLocalProvider(LocalContentColor provides ImmersiveColors.Ghost) {
            StageLayout(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        translationX = drift.value.x
                        translationY = drift.value.y
                    },
                art = {
                    ArtworkCopy(
                        state = state,
                        geometry = geometry,
                        artworkUrl = playerState.currentArtworkUri,
                        borderColor = outlineColor,
                    )
                },
                info = {
                    Column(
                        modifier = Modifier.graphicsLayer { alpha = piecesAlpha(state.progress.value) },
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            playerState.currentTitle ?: "",
                            style = MaterialTheme.typography.titleMedium,
                            color = ImmersiveColors.Title,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(16.dp))
                        TimeReadout(clock, Modifier.fillMaxWidth())
                        Spacer(Modifier.height(12.dp))
                        HairlineProgress(clock, furthestMs, Modifier.fillMaxWidth())
                        Spacer(Modifier.height(32.dp))
                        Transport(
                            controller = controller,
                            isPlaying = playerState.isPlaying,
                            buffering = buffering,
                            // Live only at rest: mid-entry/exit the buttons
                            // are faded (nearly) out, and an invisible
                            // play/pause must not catch a stray tap.
                            interactive = atRest,
                        )
                        // Fixed-height slot so a message appearing never
                        // reflows (and re-centers) the stage.
                        Box(Modifier.fillMaxWidth().height(36.dp), contentAlignment = Alignment.Center) {
                            message?.let {
                                Text(
                                    it,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = ImmersiveColors.Ghost,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    textAlign = TextAlign.Center,
                                )
                            }
                        }
                    }
                },
            )
        }
    }
}

/**
 * Lays the stage out — artwork above the info column in portrait, beside
 * it in landscape — sized from what is left after the info column is
 * measured (so a large text scale shrinks the art instead of pushing the
 * transport off screen), and positioned per [StageAnchor].
 */
@Composable
private fun StageLayout(
    art: @Composable () -> Unit,
    info: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    val anchor = remember { StageAnchor() }
    Layout(contents = listOf(art, info), modifier = modifier) { (artMeasurables, infoMeasurables), constraints ->
        val w = constraints.maxWidth
        val h = constraints.maxHeight
        if (anchor.width != w) {
            anchor.width = w
            anchor.height = h
        }
        val anchorH = anchor.height
        val margin = STAGE_MARGIN.roundToPx()
        val vMargin = STAGE_V_MARGIN.roundToPx()
        val minArt = MIN_ART.roundToPx()
        val maxArt = MAX_ART.roundToPx()

        /** Top of a [stageH]-tall stage centered on the anchored height, measured from the bottom edge. */
        fun stageTop(stageH: Int): Int {
            val centered = h - anchorH / 2 - stageH / 2
            return if (stageH >= h) 0 else centered.coerceIn(0, h - stageH)
        }

        if (w < anchorH) {
            // Portrait. The info column wraps at the art's width-limited
            // size (the usual case), never narrower than the transport row.
            val artCap = min(w - 2 * margin, maxArt).coerceAtLeast(minArt)
            val infoW = max(artCap, MIN_INFO_WIDTH.roundToPx()).coerceAtMost(w)
            val infoP = infoMeasurables.first().measure(Constraints(maxWidth = infoW))
            val gap = ART_INFO_GAP.roundToPx()
            val side = min(artCap, anchorH - infoP.height - gap - 2 * vMargin).coerceAtLeast(minArt)
            val artP = artMeasurables.first().measure(Constraints.fixed(side, side))
            val stageH = side + gap + infoP.height
            val top = stageTop(stageH)
            layout(w, h) {
                artP.place((w - side) / 2, top)
                infoP.place((w - infoP.width) / 2, top + side + gap)
            }
        } else {
            // Landscape: art left, info right, vertically centered on each other.
            val gap = LANDSCAPE_GAP.roundToPx()
            val side = min(min(anchorH - 2 * vMargin, (w - 2 * margin - gap) / 2), maxArt)
                .coerceAtLeast(minArt)
            val infoMaxW = (w - 2 * margin - gap - side).coerceAtLeast(0)
            val infoP = infoMeasurables.first().measure(Constraints(maxWidth = infoMaxW))
            val artP = artMeasurables.first().measure(Constraints.fixed(side, side))
            val stageW = side + gap + infoP.width
            val stageH = max(side, infoP.height)
            val left = ((w - stageW) / 2).coerceAtLeast(0)
            val top = stageTop(stageH)
            layout(w, h) {
                artP.place(left, top + (stageH - side) / 2)
                infoP.place(left + side + gap, top + (stageH - infoP.height) / 2)
            }
        }
    }
}

/**
 * The stage's artwork, which is also the flying copy. Laid out at its stage
 * size and drawn, during the entry/exit, translated + uniformly scaled back
 * onto the Player artwork's live rect — the transform interpolating to
 * identity at rest, so the resting stage is plain layout (and its hit
 * testing is exact). Draw-phase only: the source rect is read after layout
 * in the same frame, so a Player relayout under the overlay (the status bar
 * coming back at exit start) is tracked without a lagging frame.
 *
 * Coil: requested at stage size, with the Player's (smaller) decode as the
 * placeholder via its memory-cache key — the Player's AsyncImage uses no
 * transformations, so its key is the bare URL. The copy therefore never
 * shows blank at t = 0 while the larger decode loads from disk.
 */
@Composable
private fun ArtworkCopy(
    state: ImmersivePlayerState,
    geometry: StageGeometry,
    artworkUrl: String?,
    borderColor: Color,
) {
    val context = LocalContext.current
    Box(
        Modifier
            .fillMaxSize()
            .onPlaced { geometry.art = it }
            // No source to fly from (it left composition): fade in with
            // the other stage pieces instead of popping in over the Player.
            .graphicsLayer {
                alpha = if (geometry.rectOf(state.sourceCoords) == null) {
                    piecesAlpha(state.progress.value)
                } else 1f
            }
            .drawWithContent {
                val e = FastOutSlowInEasing.transform(state.progress.value)
                val src = if (e < 1f) geometry.rectOf(state.sourceCoords) else null
                val dst = if (src != null) geometry.rectOf(geometry.art) else null
                if (src == null || dst == null || dst.width <= 0f) {
                    drawContent()
                    return@drawWithContent
                }
                val k = src.width / dst.width
                val s = k + (1f - k) * e
                withTransform({
                    translate((src.left - dst.left) * (1f - e), (src.top - dst.top) * (1f - e))
                    scale(s, s, pivot = Offset.Zero)
                }) {
                    this@drawWithContent.drawContent()
                    // The Player artwork's outline, fading as the copy leaves
                    // its frame (and returning as it lands), so the hand-off
                    // at either end has no one-frame border pop.
                    val borderAlpha = 1f - e
                    if (borderAlpha > 0f) {
                        val bw = SOURCE_BORDER.toPx() / s
                        drawRect(
                            color = borderColor.copy(alpha = 0.7f * borderAlpha),
                            topLeft = Offset(bw / 2f, bw / 2f),
                            size = Size(size.width - bw, size.height - bw),
                            style = Stroke(bw),
                        )
                    }
                }
            },
    ) {
        if (!artworkUrl.isNullOrBlank()) {
            val request = remember(artworkUrl, context) {
                ImageRequest.Builder(context)
                    .data(artworkUrl)
                    .placeholderMemoryCacheKey(artworkUrl)
                    .build()
            }
            AsyncImage(
                model = request,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            // The theme's placeholder art needs an explicit Dp size.
            BoxWithConstraints(Modifier.fillMaxSize()) {
                ThemedArtwork(artworkUrl = null, size = maxWidth)
            }
        }
    }
}

/**
 * "12:34  /  −45:12" in a large thin face. Recomposes once per displayed
 * second (derivedStateOf on whole seconds), not on every poll. The size is
 * the largest of [READOUT_SIZES] that fits the width, re-fitted only when
 * the text's SHAPE changes (digits all measure alike with tabular figures),
 * so an episode crossing the one-hour mark steps down rather than clipping.
 */
@Composable
private fun TimeReadout(clock: ImmersiveClock, modifier: Modifier = Modifier) {
    val elapsedSec by remember(clock) { derivedStateOf { clock.positionMs / 1000L } }
    val durationSec by remember(clock) { derivedStateOf { clock.durationMs / 1000L } }
    val text = remember(elapsedSec, durationSec) { readoutText(elapsedSec, durationSec) }
    val baseStyle = remember {
        TextStyle(
            fontFamily = FontFamily.SansSerif,
            fontWeight = FontWeight.Thin,
            fontFeatureSettings = "tnum",
            textAlign = TextAlign.Center,
            color = ImmersiveColors.Ghost,
        )
    }
    val measurer = rememberTextMeasurer(cacheSize = 8)
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        val maxW = constraints.maxWidth
        val shape = remember(text) { text.map { if (it.isDigit()) '0' else it }.joinToString("") }
        val style = remember(shape, maxW, measurer) {
            READOUT_SIZES.firstNotNullOfOrNull { size ->
                val candidate = baseStyle.copy(fontSize = size)
                val width = measurer.measure(shape, candidate, softWrap = false, maxLines = 1).size.width
                candidate.takeIf { maxW == Constraints.Infinity || width <= maxW }
            } ?: baseStyle.copy(fontSize = READOUT_SIZES.last())
        }
        Text(text, style = style, maxLines = 1, softWrap = false)
    }
}

private fun readoutText(elapsedSec: Long, durationSec: Long): String {
    val elapsed = clockText(elapsedSec)
    if (durationSec <= 0L) return elapsed
    val remaining = (durationSec - elapsedSec).coerceAtLeast(0L)
    // U+2212 (minus sign), not a hyphen: it sits on the digits' midline.
    return "$elapsed  /  −${clockText(remaining)}"
}

private fun clockText(totalSec: Long): String {
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

/**
 * Read-only 2dp hairline: the played portion slightly brighter than the
 * rest, plus the furthest-reached tick when known. No scrubbing on the
 * stage — a pocket or dashboard brush must never seek; a tap here exits
 * like any other non-button tap. Reads the clock in the draw phase only.
 */
@Composable
private fun HairlineProgress(clock: ImmersiveClock, furthestMs: Long?, modifier: Modifier = Modifier) {
    Canvas(modifier.height(FURTHEST_TICK_HEIGHT)) {
        val y = size.height / 2f
        val stroke = HAIRLINE.toPx()
        drawLine(ImmersiveColors.Track, Offset(0f, y), Offset(size.width, y), stroke)
        val dur = clock.durationMs
        if (dur <= 0L) return@Canvas
        val played = (clock.positionMs.toFloat() / dur).coerceIn(0f, 1f)
        if (played > 0f) {
            drawLine(ImmersiveColors.Played, Offset(0f, y), Offset(size.width * played, y), stroke)
        }
        if (furthestMs != null && furthestMs > 0L) {
            val x = size.width * (furthestMs.toFloat() / dur).coerceIn(0f, 1f)
            drawLine(
                ImmersiveColors.Ghost,
                Offset(x, 0f),
                Offset(x, size.height),
                FURTHEST_TICK_WIDTH.toPx(),
            )
        }
    }
}

/**
 * -15 / play-pause / +30 as ghost glyphs in 1dp-bordered circles, no fills.
 * The play button keeps the Player's two overlays: the autoplay-confirm
 * countdown morph (a tap confirms via togglePlay, exactly as on the Player)
 * and the buffering / stall ring.
 */
@Composable
private fun Transport(
    controller: PlayerController,
    isPlaying: Boolean,
    buffering: Boolean,
    interactive: Boolean,
) {
    // Collected HERE rather than in ImmersivePlayer: the countdown ticks
    // every 250ms for its whole ~130 s window, and reading it in this scope
    // keeps those recompositions to the transport row instead of the
    // entire stage.
    val autoplayTimer by controller.autoplayTimer.collectAsState()
    val countdown = rememberAutoplayCountdown(autoplayTimer)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(28.dp),
    ) {
        GhostButton(SEEK_BUTTON, "Back 15 seconds", interactive, onClick = { controller.seekBack() }) {
            Icon(
                painterResource(R.drawable.replay_24),
                contentDescription = "Back 15s",
                tint = ImmersiveColors.Ghost,
                modifier = Modifier.size(30.dp),
            )
        }
        Box(contentAlignment = Alignment.Center) {
            GhostButton(PLAY_BUTTON, "Play or pause", interactive, onClick = { controller.togglePlay() }) {
                if (countdown == null) {
                    Icon(
                        painterResource(if (isPlaying) R.drawable.pause_24 else R.drawable.play_arrow_24),
                        contentDescription = if (isPlaying) "Pause" else "Play",
                        tint = ImmersiveColors.Ghost,
                        modifier = Modifier.size(44.dp),
                    )
                }
            }
            when {
                countdown != null -> AutoplayCountdownContent(
                    info = countdown,
                    ringSize = PLAY_BUTTON,
                    textStyle = MaterialTheme.typography.titleMedium.copy(color = ImmersiveColors.Ghost),
                )
                buffering -> CircularProgressIndicator(
                    modifier = Modifier.size(PLAY_BUTTON),
                    color = ImmersiveColors.Ghost,
                    strokeWidth = 1.5.dp,
                    trackColor = Color.Transparent,
                )
            }
        }
        GhostButton(SEEK_BUTTON, "Forward 30 seconds", interactive, onClick = { controller.seekForward() }) {
            Icon(
                painterResource(R.drawable.forward_30_24),
                contentDescription = "Forward 30s",
                tint = ImmersiveColors.Ghost,
                modifier = Modifier.size(30.dp),
            )
        }
    }
}

/** Mass Share's lock-box look (§6.5) on a circle: 1dp divider border, no fill, ripple in the ambient ghost gray. */
@Composable
private fun GhostButton(
    size: Dp,
    onClickLabel: String,
    enabled: Boolean,
    onClick: () -> Unit,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .border(1.dp, ImmersiveColors.Divider, CircleShape)
            .clickable(enabled = enabled, onClickLabel = onClickLabel, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
        content = content,
    )
}

/**
 * Status bar hidden while [hideStatusBar] (BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE:
 * a swipe shows it over the stage for a moment), navigation bar kept — see
 * the file header for why. Both bars, and the window background behind any
 * cutout letterbox band, are painted black meanwhile, so the stage stays
 * true black edge to edge. Re-applied on every resume (the system may
 * restore bars while the app is away). Everything is restored when
 * [hideStatusBar] drops (exit start) and when this leaves composition — a
 * route change or the overlay closing can never strand hidden bars.
 */
@Composable
private fun ImmersiveSystemBars(hideStatusBar: Boolean) {
    val view = LocalView.current
    val activity = remember(view) { view.context.findActivity() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // Read so a configuration change (rotation) recomposes this scope and
    // re-runs the SideEffect below — see there.
    LocalConfiguration.current
    DisposableEffect(hideStatusBar, activity, lifecycle) {
        val act = activity
        if (!hideStatusBar || act == null) return@DisposableEffect onDispose { }
        val window = act.window
        val controller = WindowCompat.getInsetsController(window, view)
        val savedBehavior = controller.systemBarsBehavior
        @Suppress("DEPRECATION") val savedStatusColor = window.statusBarColor
        @Suppress("DEPRECATION") val savedNavColor = window.navigationBarColor
        val black = ImmersiveColors.Black.toArgb()
        fun apply() {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.statusBars())
            // targetSdk 34: these setters still apply (see LofiPodTheme).
            @Suppress("DEPRECATION")
            run {
                window.statusBarColor = black
                window.navigationBarColor = black
            }
            window.setBackgroundDrawable(ColorDrawable(black))
        }
        apply()
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) apply()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            controller.show(WindowInsetsCompat.Type.statusBars())
            controller.systemBarsBehavior = savedBehavior
            @Suppress("DEPRECATION")
            run {
                window.statusBarColor = savedStatusColor
                window.navigationBarColor = savedNavColor
            }
            // Back to the THEME's windowBackground rather than a saved
            // decorView.background: on some API levels the decor wraps its
            // background (e.g. an InsetDrawable), and feeding that wrapper
            // back in would wrap it twice.
            window.setBackgroundDrawable(act.themeWindowBackground() ?: ColorDrawable(savedNavColor))
        }
    }
    // LofiPodTheme re-paints both bars from a SideEffect whenever it
    // recomposes (e.g. a density change on rotation). Side effects run in
    // composition order, so re-asserting black from here — deeper in the
    // tree — lands after it.
    if (hideStatusBar && activity != null) {
        SideEffect {
            @Suppress("DEPRECATION")
            run {
                activity.window.statusBarColor = ImmersiveColors.Black.toArgb()
                activity.window.navigationBarColor = ImmersiveColors.Black.toArgb()
            }
        }
    }
}

/**
 * FLAG_KEEP_SCREEN_ON (via the ComposeView's keepScreenOn) while the stage
 * is up and the activity resumed, released [KEEP_AWAKE_CAP_MS] after the
 * last touch — so a phone left on the nightstand still sleeps eventually.
 * Resuming counts as a touch. Always cleared on pause and on dispose.
 * Brightness is left alone.
 */
@Composable
private fun ImmersiveKeepAwake(lastTouch: MutableStateFlow<Long>) {
    val view = LocalView.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(view, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            lastTouch.value = SystemClock.uptimeMillis()
            try {
                lastTouch.collectLatest { touchedAt ->
                    view.keepScreenOn = true
                    val idle = SystemClock.uptimeMillis() - touchedAt
                    delay((KEEP_AWAKE_CAP_MS - idle).coerceAtLeast(0L))
                    view.keepScreenOn = false
                }
            } finally {
                view.keepScreenOn = false
            }
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** The activity theme's android:windowBackground, as a Drawable (a color literal in LofiPod's themes.xml). */
private fun Activity.themeWindowBackground(): Drawable? {
    val tv = TypedValue()
    if (!theme.resolveAttribute(android.R.attr.windowBackground, tv, true)) return null
    return if (tv.type >= TypedValue.TYPE_FIRST_COLOR_INT && tv.type <= TypedValue.TYPE_LAST_COLOR_INT) {
        ColorDrawable(tv.data)
    } else if (tv.resourceId != 0) {
        runCatching { getDrawable(tv.resourceId) }.getOrNull()
    } else null
}
