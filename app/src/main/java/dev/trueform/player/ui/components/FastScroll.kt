package dev.trueform.player.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import dev.trueform.player.ui.theme.Tf
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** What the fast scroller reads of a lazy list or grid. */
private class ScrollModel(val first: () -> Int, val visible: () -> Int, val total: () -> Int,
                         val moving: () -> Boolean, val jump: suspend (Int) -> Unit)

/**
 * A long list with a fast scroller (the owner's review, 2026-12-14): a thumb at the end edge shows while the list
 * moves and for a moment after. Held, it widens in the accent and follows the finger through the whole list, with
 * [label] of where it is (the first letter) beside it. Lists under three screens long have none.
 *
 * [playing]: the item of the song playing, -1 for none; out of view, a button goes there.
 */
@Composable
fun FastScrollBox(state: LazyListState, modifier: Modifier = Modifier, label: (Int) -> String? = { null }, playing: Int = -1,
                  content: @Composable () -> Unit) = FastScrollBox(
    remember(state) {
        ScrollModel({ state.firstVisibleItemIndex }, { state.layoutInfo.visibleItemsInfo.size },
            { state.layoutInfo.totalItemsCount }, { state.isScrollInProgress }, { state.scrollToItem(it) })
    }, modifier, label, { held -> JumpToPlaying(state, playing, held) }, content)

@Composable
fun FastScrollBox(state: LazyGridState, modifier: Modifier = Modifier, label: (Int) -> String? = { null },
                  content: @Composable () -> Unit) = FastScrollBox(
    remember(state) {
        ScrollModel({ state.firstVisibleItemIndex }, { state.layoutInfo.visibleItemsInfo.size },
            { state.layoutInfo.totalItemsCount }, { state.isScrollInProgress }, { state.scrollToItem(it) })
    }, modifier, label, {}, content)

/** The song playing is in this list, out of view: a button that brings it in, a third of the way down. */
@Composable
private fun BoxScope.JumpToPlaying(state: LazyListState, item: Int, held: Boolean) {
    val c = Tf.colors
    val scope = rememberCoroutineScope()
    val away by remember(state, item) {
        derivedStateOf { item >= 0 && state.layoutInfo.visibleItemsInfo.let { seen -> seen.isNotEmpty() && seen.none { it.index == item } } }
    }
    // clear of the edge: the scroller's thumb is there, and the marks at the rows' ends
    AnimatedVisibility(away && !held, Modifier.align(Alignment.BottomEnd).padding(end = 44.dp, bottom = 16.dp), enter = fadeIn(tween(150)), exit = fadeOut(tween(150))) {
        IconBtn(TfIcons.MyLocation, "Go to the song playing", Modifier.shadow(8.dp, CircleShape), tint = c.accent, background = c.surface3) {
            scope.launch { state.animateScrollToItem(item, -state.layoutInfo.viewportSize.height / 3) }
        }
    }
}

/** The first letter of [text] for the scroller's label; "#" for a digit or a sign. */
fun initial(text: String): String = text.trim().firstOrNull()?.let { if (it.isLetter()) it.uppercase() else "#" } ?: ""

@Composable
private fun FastScrollBox(m: ScrollModel, modifier: Modifier, label: (Int) -> String?, over: @Composable BoxScope.(held: Boolean) -> Unit,
                          content: @Composable () -> Unit) {
    val c = Tf.colors
    val scope = rememberCoroutineScope()
    val px = with(LocalDensity.current) {
        Px(thumb = 48.dp.toPx(), pad = 8.dp.toPx(), hit = 40.dp.toPx(), slop = 12.dp.toPx(), shift = 4.dp.toPx())
    }
    var height by remember { mutableFloatStateOf(0f) }
    var dragging by remember { mutableStateOf(false) }
    var dragAt by remember { mutableFloatStateOf(0f) }
    val long by remember(m) { derivedStateOf { m.visible() > 0 && m.total() > m.visible() * 3 } }
    val moving by remember(m) { derivedStateOf { m.moving() } }
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(long, moving, dragging) {
        if (long && (moving || dragging)) shown = true else { delay(1200); shown = false }
    }
    // The thumb's place from 0 (top) to 1 (end), and the room it moves in. Read in layout and in the gesture, so the
    // list's scrolling does not recompose this.
    fun at(): Float = if (dragging) dragAt else ((m.first().toFloat() / (m.total() - m.visible()).coerceAtLeast(1))).coerceIn(0f, 1f)
    fun travel(): Float = (height - 2 * px.pad - px.thumb).coerceAtLeast(1f)

    // The gesture is the container's, ahead of the list (Initial pass): only a press on the shown thumb starts it, and
    // it measures the finger in this frame, which stays put while the thumb moves.
    Box(modifier.onSizeChanged { height = it.height.toFloat() }.pointerInput(m) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val top = px.pad + at() * travel()
            if (!shown || down.position.x < size.width - px.hit || down.position.y < top - px.slop ||
                down.position.y > top + px.thumb + px.slop) return@awaitEachGesture
            down.consume()
            dragAt = at()
            dragging = true
            val grab = down.position.y - top
            var last = -1
            try {
                while (true) {
                    val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: break
                    if (!change.pressed) break
                    change.consume()
                    dragAt = ((change.position.y - grab - px.pad) / travel()).coerceIn(0f, 1f)
                    val i = (dragAt * (m.total() - m.visible()).coerceAtLeast(0)).roundToInt()
                    if (i != last) { last = i; scope.launch { m.jump(i) } }
                }
            } finally { dragging = false }
        }
    }) {
        content()
        over(dragging)
        if (long) {
            val alpha by animateFloatAsState(if (shown) 1f else 0f, tween(if (shown) 90 else 300), label = "scroller")
            val y = Modifier.offset { IntOffset(0, (px.pad + at() * travel()).roundToInt()) }
            Box(Modifier.align(Alignment.TopEnd).then(y).graphicsLayer { this.alpha = alpha }
                .then(if (shown) Modifier.systemGestureExclusion() else Modifier)   // not the back gesture at the edge
                .padding(end = 4.dp).size(if (dragging) 10.dp else 6.dp, 48.dp)
                .clip(CircleShape).background(if (dragging) c.accent else c.textTertiary))
            // the label of the row the list now starts with, centred on the thumb
            val text = if (dragging) label((dragAt * (m.total() - m.visible()).coerceAtLeast(0)).roundToInt()) else null
            if (!text.isNullOrEmpty()) {
                Box(Modifier.align(Alignment.TopEnd).offset { IntOffset(0, (px.pad + at() * travel() - px.shift).roundToInt()) }
                    .padding(end = 28.dp).size(56.dp)
                    .clip(RoundedCornerShape(28.dp)).background(c.accent), contentAlignment = Alignment.Center) {
                    T(text, Tf.type.title, c.onAccent)
                }
            }
        }
    }
}

/** Sizes in pixels: the thumb's length, the track's end gaps, the touch strip's width, the grab margin, the label's lift. */
private class Px(val thumb: Float, val pad: Float, val hit: Float, val slop: Float, val shift: Float)
