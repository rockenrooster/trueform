package dev.trueform.player.ui.player

import android.os.SystemClock
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.util.UnstableApi
import dev.trueform.player.library.Lyrics
import dev.trueform.player.ui.components.T
import dev.trueform.player.ui.theme.Tf
import dev.trueform.player.ui.theme.Type
import dev.trueform.player.ui.theme.tfClickable
import kotlinx.coroutines.delay

/** How early a synced line lights: its colour takes 300 ms to come up, so it is bright as the singing starts. */
private const val LEAD_MS = 200L
/** How long a scroll by hand holds the following of the singing. */
private const val HOLD_MS = 3000L
private val SYNCED = Type.display.copy(lineHeight = 30.sp)
private val PLAIN = Type.rowTitle.copy(fontSize = 17.sp, lineHeight = 26.sp)

/**
 * Lyrics in the artwork's place on Now Playing (docs/plan/04-ui-ux.md "Lyrics"). Synced lyrics light the line being
 * sung in the accent colour and keep it a third of the way down, gliding on to the next; a tap on a line plays from
 * there; a scroll by hand holds the following for [HOLD_MS]. Plain lyrics scroll by hand only.
 */
@UnstableApi
@Composable
fun LyricsPanel(lyrics: Lyrics, ui: PlayerUi, accent: Color, modifier: Modifier = Modifier) {
    val c = Tf.colors
    val synced = lyrics.synced
    var current by remember(lyrics) { mutableIntStateOf(lyrics.lineAt(ui.position() + LEAD_MS)) }
    val list = remember(lyrics) { LazyListState(current.coerceAtLeast(0)) }
    val heldUntil = remember(lyrics) { longArrayOf(0L) }   // uptime ms; only the effects read it
    var follow by remember(lyrics) { mutableIntStateOf(0) }   // bumped to glide back to the current line
    if (synced) {
        LaunchedEffect(lyrics) {
            list.interactionSource.interactions.collect { if (it is DragInteraction) heldUntil[0] = SystemClock.uptimeMillis() + HOLD_MS }
        }
        LaunchedEffect(lyrics) {
            var held = false
            while (true) {
                current = lyrics.lineAt(ui.position() + LEAD_MS)   // a change of line recomposes; the same line does not
                val now = SystemClock.uptimeMillis() < heldUntil[0]
                if (held && !now) follow++   // the hold is over: back to the singing
                held = now
                delay(100)
                withFrameMillis { }   // parks while the app is not visible
            }
        }
        LaunchedEffect(lyrics, current, follow) {
            if (SystemClock.uptimeMillis() < heldUntil[0]) return@LaunchedEffect
            val target = current.coerceAtLeast(0)
            // item offsets count from the end of the top padding, which is where the current line sits
            val item = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == target }
            if (item != null) list.animateScrollBy(item.offset.toFloat(), tween(550, easing = FastOutSlowInEasing))
            else list.animateScrollToItem(target)
        }
    }
    BoxWithConstraints(modifier.fadingEdges()) {
        val pad = if (synced) PaddingValues(top = maxHeight * 0.3f, bottom = maxHeight * 0.6f) else PaddingValues(vertical = 28.dp)
        LazyColumn(Modifier.fillMaxSize(), list, pad) {
            itemsIndexed(lyrics.lines) { i, line ->
                val color by animateColorAsState(when { !synced -> c.text; i == current -> accent; else -> c.textSecondary },
                    tween(300), label = "line")
                T(if (synced && line.text.isEmpty()) "♪" else line.text, if (synced) SYNCED else PLAIN, color, Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .then(if (synced) Modifier.tfClickable(label = "Play from here") {
                        heldUntil[0] = 0; current = i; follow++; ui.seek(line.timeMs)
                    } else Modifier)
                    .padding(horizontal = 10.dp, vertical = if (synced) 7.dp else 0.dp), maxLines = 12)
            }
        }
    }
}

/** The lines fade out at the top and bottom edges (in a layer of their own, so only the text fades). */
private fun Modifier.fadingEdges(): Modifier = graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
    .drawWithContent {
        drawContent()
        drawRect(Brush.verticalGradient(0f to Color.Transparent, 0.1f to Color.Black, 0.85f to Color.Black, 1f to Color.Transparent),
            blendMode = BlendMode.DstIn)
    }
