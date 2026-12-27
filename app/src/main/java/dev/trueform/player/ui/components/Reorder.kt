package dev.trueform.player.ui.components

import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import dev.trueform.player.ui.theme.LocalHaptics
import dev.trueform.player.ui.theme.Tf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Rows put in another order by their handles (the queue, a playlist): the row in hand follows the finger and changes places
 * with those it passes; held at the top or bottom edge, the list scrolls on under it. The rows are alike in height; the
 * list's item [first] is the first of them (a header may come before).
 */
@Stable
class Reorder(private val list: LazyListState, private val first: Int, private val scope: CoroutineScope, private val fastest: Float) {
    /** The row in hand, by its place among the rows; -1: none. */
    var at by mutableIntStateOf(-1)
        private set
    /** How far it is from its place, in pixels. */
    var offset by mutableFloatStateOf(0f)
        private set
    private var height = 0
    private var scrolling: Job? = null
    /** How many rows there are, and what puts one in another place: set at every composition. */
    internal var count = { 0 }
    internal var move: (Int, Int) -> Unit = { _, _ -> }

    fun take(row: Int) {
        if (row < 0) return   // it went as the finger came down
        height = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == first + row }?.size ?: return
        at = row
        offset = 0f
        scrolling = scope.launch {
            var last = withFrameNanos { it }
            while (true) {
                val now = withFrameNanos { it }
                val by = (over() * 12f).coerceIn(-fastest, fastest) * (now - last) / 1e9f   // the further over the edge, the faster
                last = now
                if (by != 0f) drag(list.scrollBy(by))   // the row stays under the finger while the list moves
            }
        }
    }

    fun drag(by: Float) {
        if (at < 0) return
        offset += by
        while (true) {
            // a little past half: at exactly half two rows would trade places back and forth under a still finger
            val step = if (offset > height * 0.6f) 1 else if (offset < -height * 0.6f) -1 else return
            val to = at + step
            if (to !in 0 until count()) return
            // a list holds on to the row at its top, and would scroll along with it when that one changes places
            val top = list.firstVisibleItemIndex
            if (first + at == top || first + to == top) list.requestScrollToItem(top, list.firstVisibleItemScrollOffset)
            move(at, to)
            at = to
            offset -= step * height
        }
    }

    fun drop() {
        scrolling?.cancel()
        at = -1
        offset = 0f
    }

    /** How far the row in hand is over the list's top (negative) or bottom edge. */
    private fun over(): Float {
        val info = list.layoutInfo
        val top = (info.visibleItemsInfo.firstOrNull { it.index == first + at } ?: return 0f).offset + offset
        val low = top + height - info.viewportEndOffset
        return if (top < info.viewportStartOffset) top - info.viewportStartOffset else if (low > 0) low else 0f
    }

    /** On each row: the one in hand lies over the others, away from its place. */
    fun row(index: Int): Modifier = if (index != at) Modifier else Modifier.zIndex(1f).graphicsLayer { translationY = offset }
}

/** [move] puts a row in another place at once, on every step of a drag. */
@Composable
fun rememberReorder(list: LazyListState, count: () -> Int, first: Int = 0, move: (from: Int, to: Int) -> Unit): Reorder {
    val scope = rememberCoroutineScope()
    val fastest = with(LocalDensity.current) { 900.dp.toPx() }   // fifteen rows a second
    return remember(list) { Reorder(list, first, scope, fastest) }.also { it.count = count; it.move = move }
}

/** A row's handle: held and drawn up or down, the row [key] changes places ([Reorder]). [onDrop]: let go. */
@Composable
fun DragHandle(r: Reorder, key: Any, index: () -> Int, onDrop: () -> Unit = {}) {
    val haptic = LocalHapticFeedback.current
    val hapticsOn by rememberUpdatedState(LocalHaptics.current)
    val row by rememberUpdatedState(index)
    val dropped by rememberUpdatedState(onDrop)
    fun tick() { if (hapticsOn) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove) }
    val held = remember { booleanArrayOf(false) }
    fun drop() { held[0] = false; r.drop(); dropped() }
    DisposableEffect(key) { onDispose { if (held[0]) drop() } }   // the row went while it was in hand (its song was deleted)
    Box(Modifier.size(48.dp).pointerInput(key) {
        detectVerticalDragGestures(
            onDragStart = { held[0] = true; r.take(row()); tick() },
            onDragEnd = { drop(); tick() },
            onDragCancel = { drop() },
        ) { change, by -> change.consume(); r.drag(by) }
    }, contentAlignment = Alignment.Center) { Icon(TfIcons.Drag, "Drag to reorder", tint = Tf.colors.textTertiary) }
}
