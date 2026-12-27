package dev.trueform.player.ui.library

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.util.UnstableApi
import dev.trueform.player.AppGraph
import dev.trueform.player.library.Folder
import dev.trueform.player.library.FolderChildren
import dev.trueform.player.library.LibraryRepo
import dev.trueform.player.library.Scanner
import dev.trueform.player.library.SmartList
import dev.trueform.player.library.Track
import dev.trueform.player.playback.QueueSource
import dev.trueform.player.settings.AlbumSort
import dev.trueform.player.settings.Choice
import dev.trueform.player.settings.S
import dev.trueform.player.settings.SongSort
import dev.trueform.player.settings.TapPlays
import dev.trueform.player.ui.Dest
import dev.trueform.player.ui.Nav
import dev.trueform.player.ui.UiActions
import dev.trueform.player.ui.components.ArtImage
import dev.trueform.player.ui.components.ArtKey
import dev.trueform.player.ui.components.Breadcrumbs
import dev.trueform.player.ui.components.ContentPadding
import dev.trueform.player.ui.components.DragHandle
import dev.trueform.player.ui.components.EmptyState
import dev.trueform.player.ui.components.FastScrollBox
import dev.trueform.player.ui.components.FormatPill
import dev.trueform.player.ui.components.IconBtn
import dev.trueform.player.ui.components.ListRow
import dev.trueform.player.ui.components.LocalGraph
import dev.trueform.player.ui.components.PillButton
import dev.trueform.player.ui.components.PlayingBars
import dev.trueform.player.ui.components.SectionTitle
import dev.trueform.player.ui.components.T
import dev.trueform.player.ui.components.Tabs
import dev.trueform.player.ui.components.TextBtn
import dev.trueform.player.ui.components.TfIcons
import dev.trueform.player.ui.components.formatDuration
import dev.trueform.player.ui.components.formatTotal
import dev.trueform.player.ui.components.initial
import dev.trueform.player.ui.components.plural
import dev.trueform.player.ui.components.rememberReorder
import dev.trueform.player.ui.launch
import dev.trueform.player.ui.player.PlayerUi
import dev.trueform.player.ui.sheets.CastButton
import dev.trueform.player.ui.sheets.SheetKind
import dev.trueform.player.ui.sheets.UpdatePill
import dev.trueform.player.ui.theme.LocalHaptics
import dev.trueform.player.ui.theme.Tf
import dev.trueform.player.ui.theme.tfClickable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

private val TAB_LABELS = mapOf("folders" to "Folders", "albums" to "Albums", "artists" to "Artists", "songs" to "Songs", "playlists" to "Playlists")

@UnstableApi
@Composable
fun LibraryScreen(nav: Nav, folderId: Long?, ui: PlayerUi, actions: UiActions) {
    val g = LocalGraph.current
    val tabsSetting by g.settings.flow(S.libraryTabs).collectAsState(g.settings[S.libraryTabs])
    val tabs = tabsSetting.split(',').map { it.trim() }.filter { it in TAB_LABELS }.ifEmpty { TAB_LABELS.keys.toList() }
    // a folder page is the folder browser, also when it was opened (from search) while another tab was shown
    val tab = if (folderId != null) "folders" else nav.tab.takeIf { it in tabs } ?: tabs.first()
    // null until read: a list drawn before then shows other rows, and the scroll position it restores is lost
    val roots by remember { g.library.rootsFlow() }.collectAsState(null)
    // One top folder: open inside it.
    val effectiveFolder = folderId ?: roots?.singleOrNull()?.id
    val ancestry by produceState(emptyList<Folder>(), effectiveFolder) {
        value = if (effectiveFolder == null) emptyList() else withContext(Dispatchers.IO) { g.library.ancestry(effectiveFolder) }
    }
    val title = if (tab == "folders") ancestry.lastOrNull()?.name ?: "Library" else TAB_LABELS[tab] ?: "Library"
    val scan by g.scanner.progress.collectAsState()
    // A quick scan (after a delete, or Android's media index changing) passes without a word: the line, which moves
    // the list down and back up, shows only for a scan still running after a second.
    val scanning = scan.phase != Scanner.Phase.IDLE
    val scanShown by produceState(false, scanning) { value = false; if (scanning) { delay(1000); value = true } }
    val scope = rememberCoroutineScope()
    val swipe = remember { Animatable(0f) }
    val tabStates = rememberSaveableStateHolder()   // each tab keeps its scroll position while another one is shown
    val toTop = remember { MutableSharedFlow<Unit>(extraBufferCapacity = 1) }   // the tab shown, tapped again

    // The page follows a swipe up a folder (swipeUp) in two layers, so the box that measures the swipe stays put: inside
    // the moving page the finger would be measured in a frame that moves with it, and the page would follow at half
    // speed and never reach the third of the width a slow drag needs.
    val follow = Modifier.graphicsLayer { translationX = swipe.value }
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Column(follow) {
            Row(Modifier.fillMaxWidth().height(56.dp).padding(start = if (folderId != null) 4.dp else 16.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (folderId != null) IconBtn(TfIcons.Back, "Up one folder") { actions.back() }
                // the title takes what it needs of the space the icons leave, the pills follow it
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    T(title, Tf.type.title, modifier = Modifier.weight(1f, fill = false).padding(start = if (folderId != null) 4.dp else 0.dp, end = 2.dp))
                    UpdatePill(actions)
                    dev.trueform.player.ui.sync.SyncPill(actions)
                }
                IconBtn(TfIcons.Search, "Search") { actions.open(Dest.Search) }
                CastButton(actions)
                IconBtn(TfIcons.Settings, "Settings") { actions.open(Dest.Settings()) }
            }
            if (tab == "folders" && ancestry.size > 1) {
                Breadcrumbs(ancestry.map { it.name }) { i -> nav.replaceFolderPath(ancestry.take(i + 1).drop(if (folderId == null || roots?.size == 1) 1 else 0).map { it.id }) }
            }
            Tabs(tabs.map { TAB_LABELS.getValue(it) }, tabs.indexOf(tab)) { i ->
                // the tab shown, tapped again at the top: its list goes back to the top (in a folder: to the top folder)
                if (tabs[i] == tab && folderId == null) toTop.tryEmit(Unit) else actions.tab(tabs[i])
            }
            dev.trueform.player.ui.sync.SyncLine()
            if (scanning && scanShown) ScanLine(scan)
        }
        Box(Modifier.weight(1f).then(if (folderId != null && tab == "folders") Modifier.swipeUp(swipe, scope) { actions.back() } else Modifier)) {
            Box(Modifier.fillMaxSize().then(follow)) {
                tabStates.SaveableStateProvider(tab) {
                    when (tab) {
                        "folders" -> roots?.let { FolderContent(effectiveFolder, it, ui, actions, toTop) }
                        "albums" -> AlbumsTab(actions, toTop)
                        "artists" -> ArtistsTab(actions, toTop)
                        "songs" -> SongsTab(ui, actions, toTop)
                        "playlists" -> PlaylistsTab(actions, toTop)
                    }
                }
            }
        }
    }
}

/**
 * In the folder browser, a swipe to the right (anywhere in the list, as in Poweramp; the owner's choice) goes up one
 * folder: the folder follows the finger, then goes past a third of the width or on a fling, else springs back. A
 * rightward drag is claimed before the rows see it, so song rows keep only their swipe left (add to queue; "play
 * next" is in their long-press menu), and a vertical move still scrolls.
 */
private fun Modifier.swipeUp(offset: Animatable<Float, AnimationVector1D>, scope: CoroutineScope, onUp: () -> Unit): Modifier =
    pointerInput(Unit) {
        val slop = viewConfiguration.touchSlop
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val velocity = VelocityTracker()
            var dragging = false
            while (true) {
                val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: break
                if (!change.pressed) break
                val dx = change.position.x - down.position.x
                if (!dragging) {
                    if (abs(change.position.y - down.position.y) > slop && abs(change.position.y - down.position.y) >= abs(dx)) return@awaitEachGesture
                    if (dx < -slop) return@awaitEachGesture   // leftward: the row's own swipe (add to queue)
                    if (dx <= slop) continue
                    dragging = true
                }
                change.consume()
                velocity.addPosition(change.uptimeMillis, change.position)
                scope.launch { offset.snapTo((dx - slop).coerceAtLeast(0f)) }
            }
            if (!dragging) return@awaitEachGesture
            val vx = velocity.calculateVelocity().x   // past a third goes up unless flung back left
            if (vx > 1200f || (offset.value > size.width / 3f && vx > -1200f)) onUp()
            else scope.launch { offset.animateTo(0f, spring(dampingRatio = 0.8f, stiffness = 500f)) }
        }
    }

@Composable
private fun ScanLine(p: Scanner.Progress) {
    val c = Tf.colors
    val frac = if (p.toProbe > 0) p.probed.toFloat() / p.toProbe else 0f
    Column(Modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth().height(2.dp).background(c.surface3)) {
            Box(Modifier.fillMaxWidth(if (p.phase == Scanner.Phase.WALKING) 0.15f else frac.coerceIn(0.02f, 1f)).height(2.dp).background(c.accent))
        }
        T(p.text(), Tf.type.caption, c.textSecondary, Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
    }
}

@UnstableApi
@Composable
private fun FolderContent(folderId: Long?, roots: List<Folder>, ui: PlayerUi, actions: UiActions, toTop: Flow<Unit>) {
    val g = LocalGraph.current
    val c = Tf.colors
    val scope = rememberCoroutineScope()
    val content by remember(folderId) { g.library.childrenFlow(folderId) }.collectAsState(null)
    val q by g.queue.state.collectAsState()
    val currentTrackId = q.current?.trackId
    val ch = content ?: return
    // the folder is gone (its last song deleted): up to the folder above, not an empty page under the old name
    val gone = folderId != null && ch.folder == null
    LaunchedEffect(gone) { if (gone) actions.leave(Dest.Folder(folderId!!)) }
    if (folderId == null && roots.isEmpty()) {
        EmptyState(TfIcons.Library, "No music found", "Choose the folders that hold your music, or wait for the scan to finish.",
            "Choose folders" to { actions.open(Dest.Folders) })
        return
    }
    val listState = rememberTabList(toTop)
    val head = if (ch.folder != null) 1 else 0
    val playing = remember(ch, currentTrackId) { ch.tracks.indexOfFirst { it.id == currentTrackId }.let { if (it < 0) -1 else head + ch.folders.size + it } }
    FastScrollBox(listState, Modifier.fillMaxSize(), label = { i -> ch.folders.getOrNull(i - head)?.let { initial(it.name) } }, playing = playing) {
    LazyColumn(Modifier.fillMaxSize(), listState, contentPadding = ContentPadding) {
        val f = ch.folder
        if (f != null) item("head") {
            Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PillButton("Play", TfIcons.Play, primary = true) { playFolder(g, scope, f, shuffle = false) }
                PillButton("Shuffle", TfIcons.Shuffle, primary = false) { playFolder(g, scope, f, shuffle = true) }
                Spacer(Modifier.weight(1f))
                T("${plural(f.tracksTotal, "song")} · ${formatTotal(f.durationTotalMs)}", Tf.type.caption, c.textSecondary)
            }
        }
        items(ch.folders, key = { "f${it.id}" }, contentType = { "folder" }) { sub ->
            val holds = ui.track?.path?.startsWith(sub.path + "/") == true   // the song playing is in it, or somewhere below
            ListRow(
                title = sub.name,
                subtitle = if (sub.subfolderCount > 0) "${plural(sub.subfolderCount, "folder")} · ${plural(sub.tracksTotal, "song")}" else "${plural(sub.tracksTotal, "song")} · ${formatTotal(sub.durationTotalMs)}",
                art = { ArtImage(ArtKey.Folder(sub.id), sub.name, Modifier.fillMaxSize(), fallbackIcon = TfIcons.Folder) },
                titleColor = if (holds) c.accent else if (sub.available) c.text else c.textTertiary,
                trailing = { if (holds) PlayingBars(ui.isPlaying) },
                onLongClick = { actions.sheet(SheetKind.FolderActions(sub)) },
            ) { actions.open(Dest.Folder(sub.id)) }
        }
        items(ch.tracks, key = { "t${it.id}" }, contentType = { "track" }) { t ->
            // in the folder browser a swipe right goes up a folder (swipeUp): the rows keep only their swipe left
            SwipeRow(onPlayNext = null, onQueue = { g.queue.append(listOf(t.id)) }) {
                TrackRow(t, t.id == currentTrackId, ui, onLongClick = { actions.sheet(SheetKind.TrackActions(t)) }) {
                    playFromFolder(g, scope, ch, t)
                }
            }
        }
    }
    }
}

/** A library tab's list state: tapping the tab shown again brings the list back to the top. */
@Composable
private fun rememberTabList(toTop: Flow<Unit>): LazyListState =
    rememberLazyListState().also { s -> LaunchedEffect(s) { toTop.collect { s.animateScrollToItem(0) } } }

@Composable
private fun rememberTabGrid(toTop: Flow<Unit>): LazyGridState =
    rememberLazyGridState().also { s -> LaunchedEffect(s) { toTop.collect { s.animateScrollToItem(0) } } }

@UnstableApi
@Composable
fun TrackRow(t: Track, current: Boolean, ui: PlayerUi, showNumber: Boolean = false, second: String = t.displayArtist,
             handle: (@Composable () -> Unit)? = null, onLongClick: () -> Unit, onClick: () -> Unit) {
    val names = dev.trueform.player.ui.components.LocalShowFileNames.current
    val c = Tf.colors
    ListRow(
        title = if (names) t.baseName else t.displayTitle,
        subtitle = listOf(second.ifBlank { null }, formatDuration(t.durationMs)).filterNotNull().joinToString(" · "),
        art = {
            if (showNumber && t.trackNo > 0) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                T("${t.trackNo}", Tf.type.numeric, if (current) c.accent else c.textSecondary)
            } else ArtImage(ArtKey.Track(t.id), t.album.ifBlank { t.displayTitle }, Modifier.fillMaxSize())
        },
        highlighted = current,
        titleColor = when { current -> c.accent; !t.available || t.metaState == 2 -> c.textTertiary; else -> c.text },
        trailing = {
            if (current) PlayingBars(ui.isPlaying)
            t.rowPill?.let { FormatPill(it) }
            // a mark only, at the row's end so the marks line up (given in the player)
            if (t.thumbsUp) Icon(TfIcons.ThumbUpFilled, "Thumbs up", Modifier.size(16.dp), tint = c.accent)
            handle?.invoke()
        },
        onLongClick = onLongClick,
        onClick = onClick,
    )
}

/** Swipe right: play next (none when [onPlayNext] is null, as in the folder browser); left: add to queue (04-ui-ux.md). */
@Composable
fun SwipeRow(onPlayNext: (() -> Unit)?, onQueue: () -> Unit, content: @Composable () -> Unit) {
    if (!dev.trueform.player.ui.components.LocalSwipeToQueue.current) { content(); return }
    SwipeRow(onPlayNext?.let { Swipe(TfIcons.PlayNext, "Play next", run = it) }, Swipe(TfIcons.PlaylistAdd, "Add to queue", run = onQueue), Tf.colors.bg, content)
}

/** What a swipe on a row does; [removes] the row: in the danger colour. */
class Swipe(val icon: ImageVector, val text: String, val removes: Boolean = false, val run: () -> Unit)

/**
 * A row with an action behind it on either side. Past a quarter of the width the action is armed: it lights up and ticks
 * once, and it happens on release. [over]: the colour the row lies on.
 */
@Composable
fun SwipeRow(right: Swipe?, left: Swipe?, over: Color, content: @Composable () -> Unit) {
    val c = Tf.colors
    val scope = rememberCoroutineScope()
    val offset = remember { Animatable(0f) }
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val hapticsOn = LocalHaptics.current
    var widthPx by remember { mutableStateOf(1f) }
    val armed = abs(offset.value) > widthPx * 0.25f
    LaunchedEffect(armed) {
        if (armed && hapticsOn) haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.GestureThresholdActivate)
    }
    Box(Modifier.fillMaxWidth().onSizeChanged { widthPx = it.width.toFloat().coerceAtLeast(1f) }) {
        (if (offset.value > 0f) right else if (offset.value < 0f) left else null)?.let { a ->
            val fg = if (a.removes) (if (armed) c.bg else c.danger) else if (armed) c.accent else c.textSecondary
            val bg = if (!armed) c.surface2 else if (a.removes) c.danger else c.accentDim
            Row(Modifier.matchParentSize().background(bg).padding(horizontal = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = if (a === right) Arrangement.Start else Arrangement.End) {
                Icon(a.icon, null, tint = fg)
                Spacer(Modifier.size(8.dp))
                T(a.text, Tf.type.label, fg)
            }
        }
        // the row's own background only while it is moved off its place (it covers the action beneath); at rest it
        // would paint a second full-width layer under every row of the list
        Box(Modifier.offset { IntOffset(offset.value.roundToInt(), 0) }.then(if (offset.value != 0f) Modifier.background(over) else Modifier)
            .draggable(rememberDraggableState { d ->
                val far = widthPx * 0.5f
                scope.launch { offset.snapTo((offset.value + d).coerceIn(if (left != null) -far else 0f, if (right != null) far else 0f)) }
            },
                Orientation.Horizontal,
                onDragStopped = {
                    val v = offset.value
                    if (abs(v) > widthPx * 0.25f) (if (v > 0) right else left)?.run?.invoke()   // the snackbar says it
                    offset.animateTo(0f, tween(180))
                })) { content() }
    }
}

// --- play helpers ----------------------------------------------------------------------------------------------------

private fun playFolder(g: AppGraph, scope: kotlinx.coroutines.CoroutineScope, f: Folder, shuffle: Boolean) {
    scope.launch {
        val ids = withContext(Dispatchers.IO) { g.library.tracksUnder(f.id, recursive = true) }
        if (ids.isEmpty()) return@launch
        g.controller()
        g.queue.play(ids, if (shuffle) (ids.indices).random() else 0, QueueSource.Folder(f.id, true, f.id), shuffle = shuffle)
    }
}

@UnstableApi
private fun playFromFolder(g: AppGraph, scope: kotlinx.coroutines.CoroutineScope, ch: FolderChildren, t: Track) {
    val f = ch.folder ?: return
    scope.launch {
        val mode = g.settings[S.tapPlays]
        val (ids, source) = withContext(Dispatchers.IO) {
            when (mode) {
                TapPlays.FOLDER -> ch.tracks.map { it.id } to QueueSource.Folder(f.id, false, f.id)
                TapPlays.FOLDER_RECURSIVE -> g.library.tracksUnder(f.id, recursive = true) to QueueSource.Folder(f.id, true, f.id)
                TapPlays.LIBRARY -> g.library.libraryOrder() to QueueSource.Songs
            }
        }
        g.controller()
        g.queue.play(ids, ids.indexOf(t.id).coerceAtLeast(0), source)
    }
}

// --- other tabs ------------------------------------------------------------------------------------------------------

@Composable
private fun AlbumsTab(actions: UiActions, toTop: Flow<Unit>) {
    val g = LocalGraph.current
    val c = Tf.colors
    val albums by remember { g.library.albumsFlow() }.collectAsState(null)
    val list = albums ?: return
    if (list.isEmpty()) { EmptyState(TfIcons.Album, "No albums", "Albums appear when your files carry album tags."); return }
    val grid = rememberTabGrid(toTop)
    // One name by one artist twice (an album in a folder per disc, without album artist tags): the folder tells them apart.
    val clash = remember(list) { list.groupBy { it.title.lowercase() to it.artist.lowercase() }.values.filter { it.size > 1 }.flatten().mapTo(HashSet()) { it.key } }
    val sort by g.settings.flow(S.albumSort).collectAsState(g.settings[S.albumSort])
    FromTheTop(sort) { grid.scrollToItem(0) }
    FastScrollBox(grid, Modifier.fillMaxSize(), label = { i ->
        list.getOrNull(i - 1)?.let { a -> when (sort) { AlbumSort.TITLE -> initial(a.title); AlbumSort.ARTIST -> initial(a.artist); else -> null } }
    }) {
    LazyVerticalGrid(GridCells.Adaptive(156.dp), Modifier.fillMaxSize(), grid, contentPadding = PaddingValues(12.dp, 4.dp, 12.dp, 96.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item("head", span = { GridItemSpan(maxLineSpan) }, contentType = "head") {
            Row(Modifier.fillMaxWidth().padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                T(plural(list.size, "album"), Tf.type.caption, c.textSecondary, Modifier.weight(1f))
                SortBtn(S.albumSort, actions)
            }
        }
        items(list, key = { it.key }) { a ->
            Column(Modifier.clip(RoundedCornerShape(14.dp)).tfClickable(label = a.title) { actions.open(Dest.Album(a.key)) }.padding(4.dp)) {
                ArtImage(ArtKey.Track(a.coverTrackId), a.title, Modifier.fillMaxWidth().aspectRatio(1f), radius = 14.dp)
                T(a.title, Tf.type.label.copy(fontWeight = FontWeight.SemiBold), modifier = Modifier.padding(top = 8.dp))
                val who = a.artist.ifBlank { plural(a.trackCount, "song") }
                T(if (a.key in clash && a.folder.isNotEmpty()) "$who · ${a.folder}" else who, Tf.type.caption, c.textSecondary)
            }
        }
    }
    }
}

@Composable
private fun ArtistsTab(actions: UiActions, toTop: Flow<Unit>) {
    val g = LocalGraph.current
    val artists by remember { g.library.artistsFlow() }.collectAsState(null)
    val list = artists ?: return
    if (list.isEmpty()) { EmptyState(TfIcons.Artist, "No artists", "Artists appear when your files carry artist tags."); return }
    val state = rememberTabList(toTop)
    FastScrollBox(state, Modifier.fillMaxSize(), label = { i -> list.getOrNull(i)?.let { initial(it.name) } }) {
    LazyColumn(Modifier.fillMaxSize(), state, contentPadding = ContentPadding) {
        items(list, key = { it.name }) { a ->
            ListRow(a.name, "${plural(a.albumCount, "album")} · ${plural(a.trackCount, "song")}",
                art = { ArtImage(ArtKey.Track(a.coverTrackId), a.name, Modifier.fillMaxSize(), radius = 22.dp) }) {
                actions.open(Dest.Artist(a.name))
            }
        }
    }
    }
}

@UnstableApi
@Composable
private fun SongsTab(ui: PlayerUi, actions: UiActions, toTop: Flow<Unit>) {
    val g = LocalGraph.current
    val scope = rememberCoroutineScope()
    val songs by remember { g.library.allTracksFlow() }.collectAsState(null)
    val q by g.queue.state.collectAsState()
    val list = songs ?: return
    if (list.isEmpty()) { EmptyState(TfIcons.Note, "No songs yet", "Songs appear here as the scan finds them."); return }
    val state = rememberTabList(toTop)
    val sort by g.settings.flow(S.songSort).collectAsState(g.settings[S.songSort])
    FromTheTop(sort) { state.scrollToItem(0) }
    val playingId = q.current?.trackId
    val playing = remember(list, playingId) { list.indexOfFirst { it.id == playingId }.let { if (it < 0) -1 else it + 1 } }
    FastScrollBox(state, Modifier.fillMaxSize(), playing = playing, label = { i ->
        list.getOrNull(i - 1)?.let { t ->
            when (sort) { SongSort.TITLE -> initial(t.displayTitle); SongSort.ARTIST -> initial(t.displayArtist); SongSort.ALBUM -> initial(t.album); SongSort.ADDED -> null }
        }
    }) {
    LazyColumn(Modifier.fillMaxSize(), state, contentPadding = ContentPadding) {
        item("head") {
            Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PillButton("Shuffle all", TfIcons.Shuffle, primary = true) {
                    g.controller(); g.queue.play(list.map { it.id }, list.indices.random(), QueueSource.Songs, shuffle = true)
                }
                Spacer(Modifier.weight(1f))
                T(plural(list.size, "song"), Tf.type.caption, Tf.colors.textSecondary)
                SortBtn(S.songSort, actions)
            }
        }
        items(list, key = { it.id }, contentType = { "track" }) { t ->
            SwipeRow(onPlayNext = { g.queue.insertNext(listOf(t.id)) }, onQueue = { g.queue.append(listOf(t.id)) }) {
                // by album: the rows show what they are sorted by
                TrackRow(t, t.id == playingId, ui, second = if (sort == SongSort.ALBUM) t.album.ifBlank { t.displayArtist } else t.displayArtist,
                    onLongClick = { actions.sheet(SheetKind.TrackActions(t)) }) {
                    scope.launch { g.controller(); g.queue.play(list.map { it.id }, list.indexOf(t), QueueSource.Songs) }
                }
            }
        }
    }
    }
}

/** A list sorted another way starts at its top; left as it was, it followed the row in view to wherever that went. */
@Composable
private fun FromTheTop(sort: Enum<*>, scroll: suspend () -> Unit) {
    var shown by rememberSaveable { mutableStateOf(sort.name) }   // coming back to the tab is no change
    LaunchedEffect(sort) { if (shown != sort.name) { shown = sort.name; scroll() } }
}

/** "Title ⌄" beside a tab's count: how it is sorted; a tap offers the other ways. */
@Composable
private fun SortBtn(s: Choice<*>, actions: UiActions) {
    val g = LocalGraph.current
    val c = Tf.colors
    val v by remember(s) { g.settings.flow(s) }.collectAsState(g.settings[s])
    Row(Modifier.height(40.dp).clip(RoundedCornerShape(10.dp)).tfClickable(label = "Sort by") { actions.sheet(SheetKind.Choose(s)) }.padding(start = 8.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        T(s.labelOf(v), Tf.type.label.copy(fontWeight = FontWeight.SemiBold))
        Icon(TfIcons.ExpandMore, null, Modifier.size(18.dp), tint = c.textSecondary)
    }
}

/** The picked M3U file as a playlist of its name; what came of it, for the snackbar. */
private fun importPlaylist(g: AppGraph, ctx: android.content.Context, uri: android.net.Uri): String = runCatching {
    val file = dev.trueform.player.system.Documents.name(ctx, uri) ?: "Playlist.m3u"
    if (!file.substringAfterLast('.').lowercase().startsWith("m3u")) return "\"$file\" is not an M3U playlist"
    // "primary:Music/Lists/x.m3u8": the folder its relative paths start from
    val base = runCatching { android.provider.DocumentsContract.getDocumentId(uri) }.getOrDefault("").substringAfter(':').substringBeforeLast('/', "")
    val text = dev.trueform.player.library.M3u.decode(ctx.contentResolver.openInputStream(uri)!!.use { it.readBytes() })
    val name = file.substringBeforeLast('.')
    val (songs, missing) = g.library.importM3u(name, text, base)
    if (songs == 0) "None of the songs in \"$name\" are in your library"
    else "\"$name\": ${plural(songs, "song")}" + if (missing > 0) ", $missing not in your library" else ""
}.getOrElse { "That playlist can't be read: ${it.message}" }

@Composable
private fun PlaylistsTab(actions: UiActions, toTop: Flow<Unit>) {
    val g = LocalGraph.current
    val c = Tf.colors
    val playlists by remember { g.library.playlistsFlow() }.collectAsState(null)
    val list = playlists ?: return   // the list waits for them: drawn shorter, it would lose the position it restores
    val state = rememberTabList(toTop)
    val before = SmartList.entries.size + 2   // the two titles and the smart lists
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val pick = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) g.io.launch { actions.snack(importPlaylist(g, ctx, uri)) }
    }
    FastScrollBox(state, Modifier.fillMaxSize(), label = { i -> list.getOrNull(i - before)?.let { initial(it.name) } }) {
    LazyColumn(Modifier.fillMaxSize(), state, contentPadding = ContentPadding) {
        item { SectionTitle("SMART LISTS") }
        items(SmartList.entries) { s ->
            ListRow(s.title, when (s) { SmartList.THUMBS_UP -> "Newest thumbs up first"; SmartList.RECENTLY_ADDED -> "Newest files first"; SmartList.MOST_PLAYED -> "By play count"; SmartList.RECENTLY_PLAYED -> "Last played first" },
                art = { Box(Modifier.fillMaxSize().clip(RoundedCornerShape(10.dp)).background(c.surface2), contentAlignment = Alignment.Center) {
                    Icon(when (s) { SmartList.THUMBS_UP -> TfIcons.ThumbUp; SmartList.RECENTLY_ADDED -> TfIcons.Add; SmartList.MOST_PLAYED -> TfIcons.Star; SmartList.RECENTLY_PLAYED -> TfIcons.History }, null, tint = c.textSecondary)
                } }) { actions.open(Dest.Smart(s)) }
        }
        item { SectionTitle("PLAYLISTS") }
        items(list, key = { it.id }) { p ->
            ListRow(p.name, plural(p.trackCount, "song"),
                art = { Box(Modifier.fillMaxSize().clip(RoundedCornerShape(10.dp)).background(c.surface2), contentAlignment = Alignment.Center) {
                    Icon(TfIcons.PlaylistPlay, null, tint = c.textSecondary)
                } },
                onLongClick = { actions.sheet(SheetKind.PlaylistActions(p)) }) { actions.open(Dest.Playlist(p.id)) }
        }
        item {
            ListRow("New playlist", "", art = { Box(Modifier.fillMaxSize().clip(RoundedCornerShape(10.dp)).background(c.accentDim), contentAlignment = Alignment.Center) {
                Icon(TfIcons.Add, null, tint = c.accent) } }, titleColor = c.accent) { actions.sheet(SheetKind.NewPlaylist(emptyList())) }
        }
        item {
            ListRow("Import a playlist", "An M3U file, also one from your PC", art = { Box(Modifier.fillMaxSize().clip(RoundedCornerShape(10.dp)).background(c.surface2),
                contentAlignment = Alignment.Center) { Icon(TfIcons.Download, null, tint = c.textSecondary) } }) { pick.launch(arrayOf("audio/*", "application/*", "text/*"), actions) }
        }
    }
    }
}

// --- detail screens --------------------------------------------------------------------------------------------------

@UnstableApi
@Composable
fun DetailScreen(dest: Dest, ui: PlayerUi, actions: UiActions) {
    val g = LocalGraph.current
    val c = Tf.colors
    val scope = rememberCoroutineScope()
    val tracks by remember(dest) {
        when (dest) {
            is Dest.Album -> g.library.albumTracksFlow(dest.key)
            is Dest.Artist -> g.library.artistTracksFlow(dest.name)
            is Dest.Playlist -> g.library.playlistTracksFlow(dest.id)
            is Dest.Smart -> g.library.smartFlow(dest.list)
            else -> flowOf(emptyList())
        }
    }.collectAsState(null)
    // null: there is no such playlist any more
    val playlistName by remember(dest) { if (dest is Dest.Playlist) g.library.playlistNameFlow(dest.id) else flowOf("") }.collectAsState("")
    val q by g.queue.state.collectAsState()
    val list = tracks
    var ordering by remember(dest) { mutableStateOf(false) }   // "Change order": the rows have handles
    val title = when (dest) {
        is Dest.Album -> list?.firstOrNull()?.album ?: ""
        is Dest.Artist -> dest.name
        is Dest.Playlist -> playlistName.orEmpty()
        is Dest.Smart -> dest.list.title
        else -> ""
    }
    val source: QueueSource = when (dest) {
        is Dest.Album -> QueueSource.Album(dest.key)
        is Dest.Artist -> QueueSource.Artist(dest.name)
        is Dest.Playlist -> QueueSource.Playlist(dest.id)
        else -> QueueSource.Mixed
    }
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconBtn(TfIcons.Back, "Back") { actions.back() }
            T(title, Tf.type.title, modifier = Modifier.weight(1f).padding(start = 4.dp))
            if (dest is Dest.Playlist && ordering) TextBtn("Done") { ordering = false }
            else if (dest is Dest.Playlist && list != null && list.size > 1) IconBtn(TfIcons.Reorder, "Change order") { ordering = true }
            if (dest is Dest.Playlist) IconBtn(TfIcons.More, "Playlist options") {
                actions.sheet(SheetKind.PlaylistActions(dev.trueform.player.library.Playlist(dest.id, playlistName.orEmpty(), list?.size ?: 0)))
            }
        }
        // an album or artist whose last song was deleted is gone, and so is a deleted playlist: back, not an empty page
        val gone = playlistName == null || list?.isEmpty() == true && (dest is Dest.Album || dest is Dest.Artist)
        LaunchedEffect(gone) { if (gone) actions.leave(dest) }
        if (list == null || gone) return@Column
        if (list.isEmpty()) {
            EmptyState(TfIcons.Note, "Nothing here yet", when {
                dest is Dest.Playlist -> "Add songs with a long press on any song."
                dest is Dest.Smart && dest.list == SmartList.THUMBS_UP -> "Tap the thumbs up beside a song's title in the player."
                else -> "Play some music first."
            })
            return@Column
        }
        val state = rememberLazyListState()
        // a playlist may hold a song twice: the same key for both closed the app
        val listed = remember(list) { val seen = HashMap<Long, Int>(); list.map { "${it.id}/${seen.merge(it.id, 1, Int::plus)}" to it } }
        // a row dragged changes places here at once; the order is saved when it is let go, and the library's answer takes over
        var rows by remember { mutableStateOf(listed) }
        val order = rememberReorder(state, { rows.size }, first = 1) { from, to -> rows = rows.toMutableList().apply { add(to, removeAt(from)) } }
        LaunchedEffect(listed) { if (order.at < 0) rows = listed }
        val playingId = q.current?.trackId
        val playing = remember(rows, playingId) { rows.indexOfFirst { it.second.id == playingId }.let { if (it < 0) -1 else it + 1 } }
        FastScrollBox(state, Modifier.fillMaxSize(), playing = playing) {   // a long playlist or smart list; an album's order has no letters
        LazyColumn(Modifier.fillMaxSize(), state, contentPadding = ContentPadding) {
            item("header") {
                Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    ArtImage(ArtKey.Track(list.first().id), title, Modifier.size(112.dp), radius = 14.dp)
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        T(title, Tf.type.display, maxLines = 2)
                        val sub = when (dest) {
                            is Dest.Album -> listOfNotNull(LibraryRepo.artistOf(list).ifBlank { null }, list.maxOf { it.year }.takeIf { it > 0 }?.toString()).joinToString(" · ")
                            else -> ""
                        }
                        if (sub.isNotEmpty()) T(sub, Tf.type.body, c.textSecondary)
                        T("${plural(list.size, "song")} · ${formatTotal(list.sumOf { it.durationMs })}", Tf.type.caption, c.textSecondary)
                    }
                }
                Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PillButton("Play", TfIcons.Play, primary = true) { g.controller(); g.queue.play(list.map { it.id }, 0, source, shuffle = false) }
                    PillButton("Shuffle", TfIcons.Shuffle, primary = false) { g.controller(); g.queue.play(list.map { it.id }, list.indices.random(), source, shuffle = true) }
                }
                Spacer(Modifier.height(8.dp))
            }
            itemsIndexed(rows, key = { _, r -> r.first }) { i, (key, t) ->
                val row = @Composable { handle: (@Composable () -> Unit)? ->
                    TrackRow(t, t.id == playingId, ui, showNumber = dest is Dest.Album, handle = handle,
                        onLongClick = { actions.sheet(SheetKind.TrackActions(t, playlistId = (dest as? Dest.Playlist)?.id, at = i)) }) {
                        scope.launch { g.controller(); g.queue.play(rows.map { it.second.id }, i, source) }
                    }
                }
                if (ordering && dest is Dest.Playlist) Box(order.row(i).background(if (i == order.at) c.surface2 else c.bg)) {
                    row { DragHandle(order, key, { rows.indexOfFirst { it.first == key } }) { rows.map { it.second.id }.let { ids -> g.io.launch { g.library.orderPlaylist(dest.id, ids) } } } }
                } else SwipeRow(onPlayNext = { g.queue.insertNext(listOf(t.id)) }, onQueue = { g.queue.append(listOf(t.id)) }) { row(null) }
            }
        }
        }
    }
}
