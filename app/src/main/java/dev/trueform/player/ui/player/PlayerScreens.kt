package dev.trueform.player.ui.player

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.snap
import androidx.compose.runtime.State
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.Dp
import dev.trueform.player.library.Lyrics
import dev.trueform.player.library.Track
import kotlinx.coroutines.CoroutineStart
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.spring
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import dev.trueform.player.ui.theme.LocalHaptics
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.util.UnstableApi
import androidx.palette.graphics.Palette
import dev.trueform.player.dsp.EqMode
import dev.trueform.player.playback.QueueSource
import dev.trueform.player.playback.Repeat
import dev.trueform.player.settings.PlayerBackground
import dev.trueform.player.settings.S
import dev.trueform.player.ui.Dest
import dev.trueform.player.ui.components.ArtImage
import dev.trueform.player.ui.components.ArtKey
import dev.trueform.player.ui.components.IconBtn
import dev.trueform.player.ui.components.InfoPill
import dev.trueform.player.ui.components.LocalGraph
import dev.trueform.player.ui.components.T
import dev.trueform.player.ui.components.TfIcons
import dev.trueform.player.ui.components.formatDuration
import dev.trueform.player.ui.theme.Tf
import dev.trueform.player.ui.theme.tfClickable
import kotlin.math.abs

/** Colours taken from the artwork (docs/plan/04-ui-ux.md "Artwork colour on the player"). */
data class ArtColors(val accent: Color, val backdrop: Color)

@Composable
fun rememberArtColors(trackId: Long?): ArtColors? {
    val g = LocalGraph.current
    val c = Tf.colors
    val enabled by g.settings.flow(S.artworkColors).collectAsState(g.settings[S.artworkColors])
    // kept across a track change until the new artwork's colours are ready (no flash of the theme accent in between)
    var colors by remember(enabled) { mutableStateOf<ArtColors?>(null) }
    LaunchedEffect(trackId, enabled, c.isDark, g.artwork.version) {
        if (!enabled || trackId == null) { colors = null; return@LaunchedEffect }
        val bmp = g.artwork.track(trackId, 256) ?: run { colors = null; return@LaunchedEffect }
        val p = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { Palette.from(bmp).generate() }
        val vib = p.vibrantSwatch ?: p.lightVibrantSwatch ?: p.mutedSwatch
        val dark = p.darkMutedSwatch ?: p.darkVibrantSwatch
        var accent = vib?.let { Color(it.rgb) } ?: c.accent
        val back = dark?.let { Color(it.rgb) } ?: c.bg
        val backdrop = mixColor(back, c.bg, 0.55f)
        // raise the accent's lightness until it reads on the backdrop (4.5:1)
        var tries = 0
        while (dev.trueform.player.ui.theme.contrast(accent, backdrop) < 4.5 && tries++ < 12) accent = mixColor(accent, if (c.isDark) Color.White else Color.Black, 0.12f)
        colors = ArtColors(accent, backdrop)
    }
    return colors
}

fun mixColor(a: Color, b: Color, t: Float) = Color(a.red + (b.red - a.red) * t, a.green + (b.green - a.green) * t, a.blue + (b.blue - a.blue) * t)

/**
 * Swiping between tracks, like a pager: the current track's content follows the finger and its neighbour (the next
 * track from the right, the previous from the left) comes in beside it. Let go past a fifth of the way, or with a
 * flick, and both carry on at the finger's speed until the neighbour sits in the middle; only then does the track
 * change, so the work that brings (the player, the waveform, a new screen) happens while nothing moves, and the
 * change itself shows nothing new (the neighbour is already there). Otherwise they spring back.
 */
private class TrackSwipe(val scope: CoroutineScope) {
    /** Settled within half a pixel: the change follows as soon as nothing visibly moves. */
    val drag = Animatable(0f, 0.5f)
    /** The track the drag belongs to. */
    var owner by mutableStateOf<Long?>(null)
    /** The neighbour beside the current content during this gesture; [side] 1: the next one, on the right. */
    var peek by mutableStateOf<Track?>(null)
    var side by mutableIntStateOf(0)
    /** The track a finished swipe brought to the middle: its change shows at once, it is already on screen. */
    var landed by mutableStateOf<Long?>(null)
    /** How far the neighbour sits from the swiped content: the content's width and the gap ([measure] sets it). */
    var step = 1f

    /** On the swiped content (not the gesture area, which may be wider): where the neighbour sits and lands. */
    fun Modifier.measure(gap: Dp, density: androidx.compose.ui.unit.Density): Modifier =
        onSizeChanged { step = it.width + with(density) { gap.toPx() } }

    /** Where a track's content sits: the one being swiped (also as it leaves) follows the drag; any other in the middle. */
    fun offset(id: Long?): Float = if (id != null && id == owner) drag.value else 0f

    /** Where the neighbour sits: a [step] beside the swiped content, so it lands exactly in the middle. */
    fun peekOffset(): Float = drag.value + side * step

    /** The swiped track's text fades as it goes; others are opaque. */
    fun fade(id: Long?): Float = if (id != null && id == owner) (1f - abs(drag.value) / step).coerceIn(0f, 1f) else 1f
}

@Composable
private fun rememberTrackSwipe(trackId: Long?): TrackSwipe {
    val scope = rememberCoroutineScope()
    val s = remember { TrackSwipe(scope) }
    LaunchedEffect(trackId) {
        if (s.landed != null && s.landed == trackId) {   // the neighbour is now the track: drop the swipe in one step
            s.drag.snapTo(0f)
            s.peek = null; s.side = 0; s.owner = null; s.landed = null
        } else if (s.landed == null && s.owner != trackId) {   // changed by a button: nothing to keep
            s.drag.snapTo(0f)
            s.peek = null; s.side = 0
        }
    }
    return s
}

/**
 * The gesture for [TrackSwipe] (the content sets the step with [TrackSwipe.measure]). [onCommit] runs when a swipe will
 * change track (for the haptic tick).
 */
private fun Modifier.trackSwipe(s: TrackSwipe, ui: PlayerUi, trackId: Long?, onCommit: () -> Unit): Modifier =
    pointerInput(trackId) {
        fun step() = s.step.coerceAtLeast(1f)
        val velocity = VelocityTracker()
        fun settle(v: Float) = s.scope.launch {
            val d = s.drag.value
            val n = s.peek
            val going = n != null && s.side != 0 && d * s.side < 0 &&
                (abs(d) > step() * 0.2f || (abs(v) > 800f && v * d > 0))
            if (!going) {
                s.drag.animateTo(0f, spring(dampingRatio = 0.85f, stiffness = 500f), v)
                if (s.drag.value == 0f) { s.peek = null; s.side = 0 }
                return@launch
            }
            onCommit()
            val target = -s.side * step()
            // as fast as the finger was, but never past the middle (a critically damped spring overshoots only above this);
            // settles in about 0.3 s
            val k = kotlin.math.sqrt(800f) * abs(target - d)
            s.drag.animateTo(target, spring(dampingRatio = 1f, stiffness = 800f), v.coerceIn(-k, k))
            s.landed = n!!.id
            if (s.side > 0) ui.next() else ui.previousTrack()
            if (n.id == trackId) {   // the same song again (repeating one song, queued twice): no change of track follows
                s.drag.snapTo(0f)
                s.peek = null; s.side = 0; s.landed = null
                return@launch
            }
            kotlinx.coroutines.delay(1000)
            if (s.landed == n.id && ui.track?.id != n.id) {   // the track did not change after all: come back
                s.landed = null
                s.drag.animateTo(0f, spring(dampingRatio = 0.85f, stiffness = 400f))
                s.peek = null; s.side = 0
            }
        }
        detectHorizontalDragGestures(
            onDragStart = {
                s.owner = trackId
                if (s.drag.value == 0f) { s.peek = null; s.side = 0 }   // a fresh swipe (not one caught mid-flight)
                velocity.resetTracking()
            },
            onDragEnd = { settle(velocity.calculateVelocity().x) },
            onDragCancel = { settle(0f) },
            onHorizontalDrag = { change, amount ->
                change.consume()
                velocity.addPosition(change.uptimeMillis, change.position)
                val now = s.drag.value + amount
                val side = if (now < 0) 1 else -1   // the finger going left brings the next track from the right
                if (now != 0f && side != s.side) { s.side = side; s.peek = ui.neighbour(side) }
                val free = s.peek != null && abs(now) <= step()
                // applied at once (not dispatched): the content stays under the finger in this frame
                s.scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    s.drag.snapTo(if (free) now else s.drag.value + amount * 0.3f)
                }
            },
        )
    }

/**
 * Track changes slide: [dir] 1 = to the next track (the new one comes in from the right), -1 = back. Without [fade]
 * the content fades itself (see [fadeCheaply]).
 */
private fun <T> AnimatedContentTransitionScope<T>.slideTransition(dir: Int, fraction: Float, clip: Boolean = false, fade: Boolean = true): ContentTransform {
    val slideIn = slideInHorizontally(tween(340, easing = FastOutSlowInEasing)) { w -> (w * fraction * dir).toInt() }
    val slideOut = slideOutHorizontally(tween(340, easing = FastOutSlowInEasing)) { w -> (-w * fraction * dir).toInt() }
    return (if (fade) slideIn + fadeIn(tween(240)) else slideIn) togetherWith (if (fade) slideOut + fadeOut(tween(220)) else slideOut) using
        SizeTransform(clip = clip)
}

/**
 * The fade of a track change applied to each drawing (alpha on every draw, no offscreen copy): the transition's own
 * fade draws the large artwork and its shadow into an offscreen buffer every frame, which slow GPUs cannot keep up with.
 */
@Composable
private fun AnimatedVisibilityScope.fadeCheaply(swipe: TrackSwipe): State<Float> =
    // a change a swipe brought is already on screen: no fade in, and the old content goes at once
    transition.animateFloat({ if (swipe.landed != null) snap() else tween(240) }, label = "fade") { if (it == EnterExitState.Visible) 1f else 0f }

/** The 64 dp mini player: art, title, previous, play/pause, next; the track's waveform is its background and progress. */
@UnstableApi
@Composable
fun MiniPlayer(ui: PlayerUi, onExpand: () -> Unit, modifier: Modifier = Modifier) {
    val g = LocalGraph.current
    val c = Tf.colors
    val t = ui.track ?: return
    val wave by remember(t.id) { g.waveforms.observe(t.id) }.collectAsState()
    val swipeOn by g.settings.flow(S.swipeMini).collectAsState(g.settings[S.swipeMini])
    val swipe = rememberTrackSwipe(t.id)
    val dir = remember(t.id) { ui.direction() }
    val haptic = LocalHapticFeedback.current
    val hapticsOn = LocalHaptics.current
    val density = androidx.compose.ui.platform.LocalDensity.current
    @Composable
    fun MiniRow(track: Track, m: Modifier) = Row(m.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        ArtImage(ArtKey.Track(track.id), track.album.ifBlank { track.displayTitle }, Modifier.size(44.dp))
        // a 64 dp bar: its two lines follow large system text up to 130 % (the open player shows them at full size)
        androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides
            androidx.compose.ui.unit.Density(density.density, density.fontScale.coerceAtMost(1.3f))) {
            Column(Modifier.weight(1f)) {
                T(track.displayTitle, Tf.type.rowTitle.copy(fontSize = 15.sp, lineHeight = 20.sp))
                T(track.displayArtist, Tf.type.caption, c.textSecondary)
            }
        }
    }
    Box(
        modifier.fillMaxWidth().height(64.dp).background(c.surface1)
            .then(if (swipeOn) Modifier.trackSwipe(swipe, ui, t.id) {
                if (hapticsOn) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            } else Modifier)
            .tfClickable(label = "Open the player", onClick = onExpand),
    ) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(c.outline))
        key(t.id) {   // per track: never the previous track's bitmaps while the new ones are drawn
            WaveSeekbar(wave, ui.durationMs, ui::position, ui.isPlaying, {}, Modifier.fillMaxSize(), height = 64.dp, compact = true, faint = 0.38f)
        }
        Row(Modifier.fillMaxSize().padding(start = 10.dp, end = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f).clipToBounds().then(with(swipe) { Modifier.measure(16.dp, density) })) {
                AnimatedContent(t, contentKey = { it.id }, label = "mini", transitionSpec = {
                    if (targetState.id == swipe.landed) EnterTransition.None togetherWith fadeOut(snap())   // already in place
                    else slideTransition(dir, 0.6f, clip = true)
                }) { track -> MiniRow(track, Modifier.graphicsLayer { translationX = swipe.offset(track.id) }) }
                swipe.peek?.let { n -> MiniRow(n, Modifier.graphicsLayer { translationX = swipe.peekOffset() }) }
            }
            IconBtn(TfIcons.Prev, "Previous") { ui.previous() }
            IconBtn(if (ui.playWhenReady) TfIcons.Pause else TfIcons.Play, if (ui.playWhenReady) "Pause" else "Play", haptic = true) { ui.playPause() }
            IconBtn(TfIcons.Next, "Next") { ui.next() }
        }
    }
}

/** Now Playing (docs/plan/04-ui-ux.md "Now Playing"). */
@UnstableApi
@Composable
fun NowPlaying(
    ui: PlayerUi,
    onCollapse: () -> Unit,
    onQueue: () -> Unit,
    onEq: () -> Unit,
    onTimer: () -> Unit,
    onMore: () -> Unit,
    onOutput: () -> Unit,
    onInfo: () -> Unit,
    onGoToSource: () -> Unit,
    onOpen: (Dest) -> Unit,
    castButton: @Composable () -> Unit,
) {
    val g = LocalGraph.current
    val c = Tf.colors
    val t = ui.track
    val q by g.queue.state.collectAsState()
    val eq by g.dsp.state.collectAsState()
    val art = rememberArtColors(t?.id)
    // The accent changes with the track (no animation: animating it recomposed the whole player every frame while
    // the artwork slid); the backdrop fades, read only when drawing.
    val accent = art?.accent ?: c.accent
    val backdrop = animateColorAsState(art?.backdrop ?: c.bg, tween(500), label = "backdrop")
    val bgMode by g.settings.flow(S.playerBackground).collectAsState(g.settings[S.playerBackground])
    val wave by remember(t?.id) { t?.let { g.waveforms.observe(it.id) } ?: kotlinx.coroutines.flow.MutableStateFlow(null) }.collectAsState()
    val detail by g.settings.flow(S.waveDetail).collectAsState(g.settings[S.waveDetail])
    val shape by g.settings.flow(S.waveShape).collectAsState(g.settings[S.waveShape])
    val colorMode by g.settings.flow(S.waveColor).collectAsState(g.settings[S.waveColor])
    val live by g.settings.flow(S.seekWhileDragging).collectAsState(g.settings[S.seekWhileDragging])
    val centred by g.settings.flow(S.waveCentred).collectAsState(g.settings[S.waveCentred])
    val output by g.outputs.label.collectAsState()
    val limitDb = remember { mutableStateOf(0f) }
    var showRemaining by remember { mutableStateOf(true) }
    val sleep by g.sleepTimer.remainingMin.collectAsState()
    val sleepAtEnd by g.sleepTimer.endOfTrack.collectAsState()
    // the file's lyrics, read when the track changes (the last track's stay until then: no flash of the artwork)
    val lyrics by androidx.compose.runtime.produceState<Lyrics?>(null, t?.id) {
        value = t?.path?.let { p -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { Lyrics.read(p) }.getOrNull() } }
    }
    LaunchedEffect(ui.isPlaying) {
        limitDb.value = 0f
        while (ui.isPlaying) {   // paused, the limiter rests: no frames asked for
            kotlinx.coroutines.delay(250)
            androidx.compose.runtime.withFrameMillis { }   // parks while the app is not visible
            val l = g.localDsp.limiter
            limitDb.value = l?.reductionDb ?: 0f
            l?.clearPeak()
        }
    }
    val wide = LocalConfiguration.current.screenWidthDp >= 600
    val bg = c.bg
    Box(Modifier.fillMaxSize().drawBehind {
        if (bgMode == PlayerBackground.PLAIN) drawRect(bg)
        else backdrop.value.let { b -> drawRect(Brush.verticalGradient(0f to b, 0.36f to mixColor(b, bg, 0.5f), 0.62f to bg)) }
    }) {
        if (bgMode == PlayerBackground.BLUR && t != null && android.os.Build.VERSION.SDK_INT >= 31) {
            ArtImage(ArtKey.Track(t.id), t.album, Modifier.fillMaxSize().blurCompat(), large = false, radius = 0.dp)
            Box(Modifier.fillMaxSize().background(c.bg.copy(alpha = 0.72f)))
        }
        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
            // top bar
            Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconBtn(TfIcons.ExpandMore, "Collapse the player", onClick = onCollapse)
                Column(Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).tfClickable(label = "Go to what is playing", onClick = onGoToSource),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    T("PLAYING FROM", Tf.type.caption.copy(fontSize = 10.sp, letterSpacing = 1.1.sp, fontWeight = FontWeight.SemiBold), c.textSecondary)
                    T(sourceLabel(q.source, t), Tf.type.label.copy(fontWeight = FontWeight.SemiBold))
                }
                // More is in the row of actions below; the cast slot keeps its width, so the title stays centred
                Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) { castButton() }
            }
            val swipe = rememberTrackSwipe(t?.id)
            val dir = remember(t?.id) { ui.direction() }
            val haptic = LocalHapticFeedback.current
            val hapticsOn = LocalHaptics.current
            val density = androidx.compose.ui.platform.LocalDensity.current
            LaunchedEffect(t?.id) {   // the neighbours' artwork in memory before a swipe brings it in
                for (d in intArrayOf(1, -1)) ui.neighbour(d)?.let { g.artwork.track(it.id, dev.trueform.player.library.Artwork.LARGE) }
            }
            @Composable
            fun Art(track: Track?, m: Modifier) = Box(m.fillMaxSize()
                .shadow(20.dp, RoundedCornerShape(22.dp), ambientColor = accent.copy(alpha = 0.22f), spotColor = accent.copy(alpha = 0.35f))) {
                if (track != null) ArtImage(ArtKey.Track(track.id), track.album.ifBlank { track.displayTitle }, Modifier.fillMaxSize(), large = true, radius = 22.dp)
                else Box(Modifier.fillMaxSize().clip(RoundedCornerShape(22.dp)).background(c.surface2))
            }
            val pager: @Composable (Modifier) -> Unit = { m ->
                // swipe the artwork like a pager: the neighbour comes in beside it (see TrackSwipe)
                Box(m.then(with(swipe) { Modifier.measure(24.dp, density) })
                    .trackSwipe(swipe, ui, t?.id) { if (hapticsOn) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove) }) {
                    swipe.peek?.let { n ->
                        Art(n, Modifier.graphicsLayer { val o = swipe.peekOffset(); translationX = o; rotationZ = o / size.width * 5f })
                    }
                    AnimatedContent(t, contentKey = { it?.id }, label = "art", transitionSpec = {
                        if (targetState != null && targetState?.id == swipe.landed) EnterTransition.None togetherWith ExitTransition.None
                        else slideTransition(dir, 1.15f, fade = false)
                    }) { track ->
                        val fade = fadeCheaply(swipe)
                        Art(track, Modifier.graphicsLayer {
                            val o = swipe.offset(track?.id)
                            translationX = o
                            rotationZ = o / size.width * 5f
                            alpha = fade.value
                            compositingStrategy = CompositingStrategy.ModulateAlpha
                        })
                    }
                }
            }
            // the lyrics take the artwork's place while they are on and the track has them (no clipping: the artwork's
            // glow and a swiped neighbour reach past its edges)
            val artwork: @Composable (Modifier) -> Unit = { m ->
                AnimatedContent(if (ui.lyricsOn) lyrics else null, m, contentKey = { it != null }, label = "lyrics",
                    transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(160)) using SizeTransform(clip = false) }) { l ->
                    if (l != null) LyricsPanel(l, ui, accent, Modifier.fillMaxSize()) else pager(Modifier.fillMaxSize())
                }
            }
            // [side]: on a phone on its side, tighter, for about two thirds of the height; [pills] go first where even that is too tall
            val controls: @Composable ColumnScope.(side: Boolean, pills: Boolean) -> Unit = { side, pills ->
                // title: moves with the artwork, a third as far, fading as it goes; the thumbs up beside it stays
                Row(Modifier.fillMaxWidth().padding(top = if (side) 0.dp else 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    AnimatedContent(t, Modifier.weight(1f), contentKey = { it?.id }, label = "title", transitionSpec = {
                        if (targetState != null && targetState?.id == swipe.landed) fadeIn(tween(160)) togetherWith fadeOut(snap())
                        else slideTransition(dir, 0.35f)
                    }) { track ->
                        Column(Modifier.fillMaxWidth().graphicsLayer {
                            translationX = swipe.offset(track?.id) * 0.35f
                            alpha = swipe.fade(track?.id)
                        }) {
                            T(track?.displayTitle ?: "Nothing playing", Tf.type.display)
                            ArtistAndAlbum(track, onOpen)
                        }
                    }
                    if (t != null) ThumbsUp(t.id, accent)
                }
                // pills
                if (pills) Row(Modifier.fillMaxWidth().padding(top = if (side) 8.dp else 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (t != null) InfoPill(t.formatLabel, onClick = onInfo)
                    output?.let { InfoPill("→ $it", onClick = onOutput) }
                    InfoPill(if (eq.on) "EQ · ${eq.preset ?: if (eq.mode == EqMode.TONE) "Tone" else "Custom"}" else "EQ off", on = eq.on, onClick = onEq)
                    if (limitDb.value < -0.05f) Box(Modifier.size(8.dp).clip(CircleShape).background(c.limit).semantics { contentDescription = "Limiter active" })
                }
                // waveform
                Box(Modifier.fillMaxWidth().padding(top = if (side) 10.dp else 18.dp)) {
                    key(t?.id) {
                        WaveSeekbar(wave, ui.durationMs, ui::position, ui.isPlaying, ui::seek, height = if (side) 52.dp else 80.dp, detail = detail, shape = shape,
                            colorMode = colorMode, accent = accent, seekWhileDragging = live, centred = centred)
                    }
                }
                Row(Modifier.fillMaxWidth().padding(top = if (side) 4.dp else 6.dp)) {
                    PositionText(ui, Modifier.weight(1f), remaining = false)
                    Box(Modifier.clip(RoundedCornerShape(6.dp)).tfClickable(label = "Remaining or total time") { showRemaining = !showRemaining }) {
                        PositionText(ui, Modifier, remaining = showRemaining, total = !showRemaining)
                    }
                }
                // transport
                val round = if (side) 56.dp else 72.dp
                val beside = if (side) 48.dp else 56.dp
                Row(Modifier.fillMaxWidth().padding(top = if (side) 4.dp else 14.dp).height(round), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween) {
                    ToggleIcon(TfIcons.Shuffle, if (q.shuffle) "Shuffle, on" else "Shuffle, off", q.shuffle, accent) { g.queue.setShuffle(!q.shuffle) }
                    IconBtn(TfIcons.Prev, "Previous", size = beside, iconSize = 30.dp) { ui.previous() }
                    Box(Modifier.size(round).shadow(14.dp, CircleShape, spotColor = accent).clip(CircleShape).background(accent)
                        .tfClickable(scale = true, haptic = true, label = if (ui.playWhenReady) "Pause" else "Play") { ui.playPause() },
                        contentAlignment = Alignment.Center) {
                        Icon(if (ui.playWhenReady) TfIcons.Pause else TfIcons.Play, null, Modifier.size(if (side) 28.dp else 34.dp), tint = onColor(accent))
                    }
                    IconBtn(TfIcons.Next, "Next", size = beside, iconSize = 30.dp) { ui.next() }
                    ToggleIcon(if (q.repeat == Repeat.ONE) TfIcons.RepeatOne else TfIcons.Repeat,
                        when (q.repeat) { Repeat.OFF -> "Repeat off"; Repeat.ALL -> "Repeat all"; Repeat.ONE -> "Repeat one" },
                        q.repeat != Repeat.OFF, accent) { g.queue.cycleRepeat() }
                }
                Spacer(Modifier.weight(0.3f))
                // actions
                Row(Modifier.fillMaxWidth().padding(bottom = if (side) 0.dp else 8.dp), horizontalArrangement = Arrangement.SpaceAround) {
                    val item = Modifier.weight(1f, fill = false)   // 76 dp each where five fit, narrower where not
                    ActionItem(TfIcons.Eq, if (eq.on) (eq.preset ?: "EQ") else "EQ", eq.on, accent, item, onClick = onEq)
                    ActionItem(TfIcons.Lyrics, "Lyrics", ui.lyricsOn && lyrics != null, accent, item, enabled = lyrics != null,
                        action = when { lyrics == null -> "No lyrics in this file"; ui.lyricsOn -> "Hide lyrics"; else -> "Show lyrics" }) {
                        ui.lyricsOn = !ui.lyricsOn
                    }
                    ActionItem(TfIcons.Queue, "Queue", false, accent, item, onClick = onQueue)
                    ActionItem(TfIcons.Timer, if (sleepAtEnd) "Track end" else sleep?.let { "$it min" } ?: "Timer", sleep != null, accent, item, onClick = onTimer)
                    ActionItem(TfIcons.More, "More", false, accent, item, onClick = onMore)
                }
            }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                if (maxWidth > maxHeight * 1.2f && maxHeight < 520.dp) {
                    // a phone on its side: artwork on the left, everything else on the right
                    val height = maxHeight - 12.dp
                    // the lines of text (title, artist, times, action names) grow with the system's text size, the rest is 165 dp
                    val pills = with(density) { height >= 165.dp + 36.dp + 28.sp.toDp() + 20.sp.toDp() + 16.sp.toDp() * 2 }
                    Row(Modifier.fillMaxSize().padding(start = 24.dp, end = 24.dp, bottom = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(24.dp), verticalAlignment = Alignment.CenterVertically) {
                        artwork(Modifier.fillMaxHeight().aspectRatio(1f))
                        // very large text on a low screen: they scroll; where they fit, a drag here closes the player as elsewhere
                        // (a dp less than the height: rounded up, it left a pixel to scroll)
                        val scroll = rememberScrollState()
                        Column(Modifier.weight(1f).verticalScroll(scroll, enabled = scroll.maxValue > 0).heightIn(min = height - 1.dp)) { controls(true, pills) }
                    }
                } else {
                    // as wide as the column allows, but never taller than what the controls (about 420 dp) leave
                    val side = minOf((minOf(maxWidth, 560.dp) - 48.dp) * (if (wide) 0.7f else 1f), maxHeight - 420.dp)
                        .coerceAtLeast(120.dp)
                    Column(Modifier.fillMaxHeight().widthIn(max = 560.dp).padding(horizontal = 24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Spacer(Modifier.weight(0.4f))
                        artwork(Modifier.size(side))
                        Spacer(Modifier.weight(0.3f))
                        controls(false, true)
                    }
                }
            }
        }
    }
}

/** "Artist · Album" under the title: a tap on either opens its page. Where they don't both fit, the longer gives way first. */
@Composable
private fun ArtistAndAlbum(track: Track?, onOpen: (Dest) -> Unit) {
    val g = LocalGraph.current
    val c = Tf.colors
    @Composable
    fun Part(text: String, label: String, onClick: () -> Unit) =
        T(text, Tf.type.body, c.textSecondary, Modifier.clip(RoundedCornerShape(4.dp)).tfClickable(label = label, onClick = onClick))
    val artist = track?.displayArtist.orEmpty()
    val album = track?.album.orEmpty()
    Layout({
        if (track != null && artist.isNotBlank()) Part(artist, "Go to artist") { onOpen(Dest.Artist(track.pageArtist)) }
        if (artist.isBlank() == album.isBlank()) T(if (artist.isBlank()) "" else " · ", Tf.type.body, c.textSecondary, Modifier.clearAndSetSemantics {})
        if (track != null && album.isNotBlank()) Part(album, "Go to album") { onOpen(Dest.Album(g.library.albumKey(track))) }
    }) { parts, constraints ->
        val free = constraints.copy(minWidth = 0, minHeight = 0)
        val placed = if (parts.size < 3) parts.map { it.measure(free) } else {
            val dot = parts[1].measure(free)
            val room = (constraints.maxWidth - dot.width).coerceAtLeast(0)
            val whole = parts[0].maxIntrinsicWidth(constraints.maxHeight)
            val first = minOf(whole, maxOf(room / 2, room - parts[2].maxIntrinsicWidth(constraints.maxHeight)))
            listOf(parts[0].measure(free.copy(maxWidth = first)), dot, parts[2].measure(free.copy(maxWidth = room - first)))
        }
        layout(placed.sumOf { it.width }, placed.maxOf { it.height }) {
            var x = 0
            for (p in placed) { p.placeRelative(x, 0); x += p.width }
        }
    }
}

private fun Modifier.blurCompat(): Modifier =
    this.graphicsLayer { renderEffect = BlurEffect(60f, 60f, TileMode.Clamp) }

fun onColor(bg: Color): Color = if ((bg.red * 0.299f + bg.green * 0.587f + bg.blue * 0.114f) > 0.55f) Color(0xFF1C1200) else Color.White

@Composable
private fun PositionText(ui: PlayerUi, modifier: Modifier, remaining: Boolean, total: Boolean = false) {
    val frame by androidx.compose.runtime.produceState(0L, ui.isPlaying) {   // parks while the app is not visible
        if (ui.isPlaying) while (true) { kotlinx.coroutines.delay(250); androidx.compose.runtime.withFrameMillis { value++ } }
    }
    @Suppress("UNUSED_EXPRESSION") frame
    val pos = ui.position()
    val txt = when {
        total -> formatDuration(ui.durationMs)
        remaining -> "−" + formatDuration((ui.durationMs - pos).coerceAtLeast(0))
        else -> formatDuration(pos)
    }
    // Not offered to accessibility: the seek bar reads out the position, and text changing every second makes Compose
    // compare the whole screen's accessibility nodes every second whenever any accessibility service is on.
    T(txt, Tf.type.numeric, Tf.colors.textSecondary, modifier.clearAndSetSemantics {})
}

/** The playing track's thumbs up: an outline, filled in the accent once given (Playlists › Thumbs up lists them). */
@Composable
private fun ThumbsUp(trackId: Long, accent: Color) {
    val g = LocalGraph.current
    // not keyed: the last track's state stays until this one's is read (no flicker between two given ones)
    var on by remember { mutableStateOf(false) }
    LaunchedEffect(trackId) { g.library.thumbsUpFlow(trackId).collect { on = it } }
    IconBtn(if (on) TfIcons.ThumbUpFilled else TfIcons.ThumbUp, "Thumbs up, ${if (on) "on" else "off"}",
        tint = if (on) accent else Tf.colors.textSecondary, haptic = true) {
        on = !on
        g.io.launch { g.library.toggleThumbsUp(trackId) }
    }
}

@Composable
private fun ToggleIcon(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, on: Boolean, accent: Color, onClick: () -> Unit) {
    Box(contentAlignment = Alignment.BottomCenter) {
        IconBtn(icon, label, tint = if (on) accent else Tf.colors.text, haptic = true, onClick = onClick)
        if (on) Box(Modifier.padding(bottom = 4.dp).size(4.dp).clip(CircleShape).background(accent))
    }
}

@Composable
private fun ActionItem(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, on: Boolean, accent: Color,
                       modifier: Modifier = Modifier, enabled: Boolean = true, action: String = label, onClick: () -> Unit) {
    val c = Tf.colors
    val tint = when { on -> accent; enabled -> c.textSecondary; else -> c.textSecondary.copy(alpha = 0.38f) }
    val density = androidx.compose.ui.platform.LocalDensity.current
    Column(modifier.width(76.dp).clip(RoundedCornerShape(12.dp)).tfClickable(enabled = enabled, label = action, onClick = onClick)
        .padding(vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Icon(icon, null, Modifier.size(24.dp), tint = tint)
        // five names in a row: they follow large system text up to 140 %, where "Queue" and "Lyrics" still fit whole
        androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides
            androidx.compose.ui.unit.Density(density.density, density.fontScale.coerceAtMost(1.4f))) {
            T(label, Tf.type.caption.copy(fontSize = 11.sp), tint)
        }
    }
}

/** What the queue is playing from, in words; a playlist's name is read, and follows a rename. */
@Composable
fun sourceLabel(source: QueueSource?, t: Track?): String = when (source) {
    is QueueSource.Folder -> t?.dir?.substringAfterLast('/') ?: "Folder"
    is QueueSource.Album -> t?.album ?: "Album"
    is QueueSource.Artist -> source.name
    is QueueSource.Playlist -> {
        val g = LocalGraph.current
        val name by remember(source.id) { g.library.playlistNameFlow(source.id) }.collectAsState("")
        name ?: "Playlist"
    }
    QueueSource.Songs -> "Songs"
    else -> "Queue"
}
