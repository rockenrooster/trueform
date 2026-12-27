package dev.trueform.player.ui

import android.content.ActivityNotFoundException
import androidx.activity.compose.PredictiveBackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.layout.Spacer
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.media3.common.util.UnstableApi
import dev.trueform.player.AppGraph
import dev.trueform.player.library.Playlist
import dev.trueform.player.library.SmartList
import dev.trueform.player.library.Track
import dev.trueform.player.playback.QueueSource
import dev.trueform.player.settings.Category
import dev.trueform.player.settings.Density
import dev.trueform.player.settings.S
import dev.trueform.player.system.Documents
import dev.trueform.player.ui.components.LocalGraph
import dev.trueform.player.ui.components.LocalRowHeight
import dev.trueform.player.ui.eq.EqScreen
import dev.trueform.player.ui.library.DetailScreen
import dev.trueform.player.ui.library.LibraryScreen
import dev.trueform.player.ui.onboarding.FolderPicker
import dev.trueform.player.ui.player.MiniPlayer
import dev.trueform.player.ui.player.NowPlaying
import dev.trueform.player.ui.player.PlayerUi
import dev.trueform.player.ui.search.SearchScreen
import dev.trueform.player.ui.settings.SettingsScreen
import dev.trueform.player.ui.sheets.SheetHost
import dev.trueform.player.ui.sheets.SheetKind
import dev.trueform.player.ui.theme.LocalHaptics
import dev.trueform.player.ui.theme.Tf
import dev.trueform.player.ui.theme.TrueformTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** Navigation destinations (docs/plan/04-ui-ux.md section 3). Each folder level is its own entry. */
sealed interface Dest {
    data object Library : Dest
    data class Folder(val id: Long) : Dest
    data class Album(val key: String) : Dest
    data class Artist(val name: String) : Dest
    data class Playlist(val id: Long) : Dest
    data class Smart(val list: SmartList) : Dest
    data object Search : Dest
    data class Settings(val category: Category? = null) : Dest
    data object Equalizer : Dest
    data object Folders : Dest
    /** Music sync with the PC (docs/plan/12-sync.md): status or pairing, folders to sync, changes to review. */
    data object Sync : Dest
    data object SyncFolders : Dest
    data object SyncReview : Dest
}

/** A page as a string, for [Nav.Saver]; [destOf] reads it. */
fun Dest.saved(): String = when (this) {
    Dest.Library -> "library"
    is Dest.Folder -> "folder:$id"
    is Dest.Album -> "album:$key"
    is Dest.Artist -> "artist:$name"
    is Dest.Playlist -> "playlist:$id"
    is Dest.Smart -> "smart:${list.name}"
    Dest.Search -> "search"
    is Dest.Settings -> "settings:${category?.name.orEmpty()}"
    Dest.Equalizer -> "equalizer"
    Dest.Folders -> "folders"
    Dest.Sync -> "sync"
    Dest.SyncFolders -> "syncfolders"
    Dest.SyncReview -> "syncreview"
}

/** Null for what this version does not know: Android may hand it a page an earlier one saved. */
fun destOf(saved: String): Dest? {
    val what = saved.substringAfter(':', "")
    return when (saved.substringBefore(':')) {
        "library" -> Dest.Library
        "folder" -> what.toLongOrNull()?.let { Dest.Folder(it) }
        "album" -> Dest.Album(what)
        "artist" -> Dest.Artist(what)
        "playlist" -> what.toLongOrNull()?.let { Dest.Playlist(it) }
        "smart" -> SmartList.entries.firstOrNull { it.name == what }?.let { Dest.Smart(it) }
        "search" -> Dest.Search
        "settings" -> Dest.Settings(Category.entries.firstOrNull { it.name == what })
        "equalizer" -> Dest.Equalizer
        "folders" -> Dest.Folders
        "sync" -> Dest.Sync
        "syncfolders" -> Dest.SyncFolders
        "syncreview" -> Dest.SyncReview
        else -> null
    }
}

@Stable
class Nav(pages: List<Dest> = emptyList(), tab: String = "", fromPlayer: Collection<Dest> = emptyList()) {
    /** The library is always at the bottom. */
    val stack = mutableStateListOf<Dest>(Dest.Library).apply { addAll(pages.filter { it != Dest.Library }) }
    /** The library tab at the top, by name ("albums"); none or a hidden one: the first tab. Folder pages show folders. */
    var tab by mutableStateOf(tab)
    var forward by mutableStateOf(true)
    /** Android's back gesture is moving between pages: the page lifts off over the one below instead of fading. */
    var gesture by mutableStateOf(false)
    /** Entries opened from the expanded player: popping them opens the player again. */
    val fromPlayer = HashSet(fromPlayer)
    val top get() = stack.last()
    /** Also opened while a gesture's page settles. The page shown already ("Go to album" on the album) is not opened twice. */
    fun push(d: Dest) { if (d == top) return; forward = true; gesture = false; stack.add(d) }
    fun pop(): Boolean {
        if (stack.size <= 1) return false
        forward = false
        stack.removeAt(stack.lastIndex)
        return true
    }
    fun popToRoot() { forward = false; while (stack.size > 1) stack.removeAt(stack.lastIndex) }
    fun replaceFolderPath(ids: List<Long>) {
        forward = false
        tab = "folders"   // a folder path ends at the top of the folder browser, whatever tab was shown
        while (stack.size > 1) stack.removeAt(stack.lastIndex)
        ids.forEach { stack.add(Dest.Folder(it)) }
    }

    companion object {
        /**
         * The pages and the tab, for when Android ends the app in the background and it is opened again: it came back at the
         * library's first tab. First the tab, then the pages from the bottom, "+" before one opened from the player.
         */
        val Saver = listSaver<Nav, String>(
            save = { n -> listOf(n.tab) + n.stack.map { (if (it in n.fromPlayer) "+" else "-") + it.saved() } },
            restore = { l ->
                val pages = l.drop(1).mapNotNull { s -> destOf(s.drop(1))?.let { it to s.startsWith("+") } }
                Nav(pages.map { it.first }, l.first(), pages.filter { it.second }.map { it.first })
            })
    }
}

@UnstableApi
@Composable
fun AppRoot(g: AppGraph, needsSetup: Boolean, onSetupDone: () -> Unit, access: dev.trueform.player.ui.onboarding.Access, requestPermission: () -> Unit) {
    val theme by g.settings.flow(S.theme).collectAsState(g.settings[S.theme])
    val haptics by g.settings.flow(S.haptics).collectAsState(g.settings[S.haptics])
    val density by g.settings.flow(S.density).collectAsState(g.settings[S.density])
    val fileNames by g.settings.flow(S.showFileNames).collectAsState(g.settings[S.showFileNames])
    val swipeToQueue by g.settings.flow(S.swipeToQueue).collectAsState(g.settings[S.swipeToQueue])
    TrueformTheme(theme) {
        val dark = Tf.colors.isDark
        val view = androidx.compose.ui.platform.LocalView.current
        androidx.compose.runtime.SideEffect {
            val window = (view.context as android.app.Activity).window
            androidx.core.view.WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = !dark
                isAppearanceLightNavigationBars = !dark
            }
        }
        CompositionLocalProvider(LocalGraph provides g, LocalHaptics provides haptics,
            LocalRowHeight provides if (density == Density.COMPACT) 48.dp else 60.dp,
            dev.trueform.player.ui.components.LocalShowFileNames provides fileNames,
            dev.trueform.player.ui.components.LocalSwipeToQueue provides swipeToQueue) {
            Box(Modifier.fillMaxSize().background(Tf.colors.bg)) {
                if (needsSetup) dev.trueform.player.ui.onboarding.Onboarding(access, requestPermission, onSetupDone)
                else Main(g)
            }
        }
    }
}

@UnstableApi
@Composable
private fun Main(g: AppGraph) {
    val nav = rememberSaveable(saver = Nav.Saver) { Nav() }
    val scope = rememberCoroutineScope()
    val ui = remember { PlayerUi(g, scope) }
    androidx.compose.runtime.DisposableEffect(ui) { onDispose { ui.release() } }
    var leftOpen by rememberSaveable { mutableStateOf(false) }   // the player, when Android ended the app in the background
    val expand = remember { Animatable(if (leftOpen && ui.hasMedia) 1f else 0f) }
    var sheet by remember { mutableStateOf<SheetKind?>(null) }
    val snackbar = remember { SnackbarHostState() }
    val holder = rememberSaveableStateHolder()
    // the newest replaces the one shown: five quick swipes say "Added to queue" once, not for twenty seconds
    LaunchedEffect(Unit) { g.queue.messages.collectLatest { snackbar.showSnackbar(it) } }
    LaunchedEffect(Unit) { g.scanner.finished.collect { snackbar.showSnackbar(it.message()) } }   // Rescan now / Full rescan
    // Music sync: Undo for deletes, and a pairing link the camera opened (docs/plan/12-sync.md 6.3)
    LaunchedEffect(Unit) {
        g.sync.undoOffers.collect { u ->
            if (snackbar.showSnackbar(u.message, actionLabel = "Undo", duration = androidx.compose.material3.SnackbarDuration.Long) ==
                androidx.compose.material3.SnackbarResult.ActionPerformed) u.run()
        }
    }
    LaunchedEffect(Unit) { g.sync.pendingLink.collect { if (it != null && nav.top != Dest.Sync) nav.push(Dest.Sync) } }
    LaunchedEffect(Unit) {   // the launcher's "Search" shortcut
        g.openSearch.collect { if (it) { g.openSearch.value = false; sheet = null; expand.snapTo(0f); if (nav.top != Dest.Search) nav.push(Dest.Search) } }
    }
    val context = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(Unit) {   // a crash last time: offer the report once (docs/plan/11-testing-hardening.md hardening 1)
        val at = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { dev.trueform.player.system.Logs.lastFault(context) }
        if (at > g.settings.privateLong("crash_seen")) {
            g.settings.putPrivateLong("crash_seen", at)
            sheet = SheetKind.Message("TrueForm closed unexpectedly",
                "A report with the error and what was playing is ready. Nothing leaves the phone unless you share it.",
                "Share report") { dev.trueform.player.system.Logs.runAction(g, S.exportLogs.key, context) }
        }
    }

    fun openPlayer() = scope.launch { expand.animateTo(1f, spring(0.85f, 380f)) }
    fun closePlayer() = scope.launch { expand.animateTo(0f, spring(0.85f, 380f)) }
    fun pushFromPlayer(d: Dest) {
        nav.push(d)
        if (expand.value > 0.5f) { nav.fromPlayer += d; closePlayer() }
    }
    /** The page of what is playing: its playlist, album or artist; else, or when that is gone, the song's folder. */
    fun goToSource(actions: UiActions) = scope.launch {
        val source = g.queue.state.value.source
        val page = withContext(Dispatchers.IO) {
            when (source) {
                is QueueSource.Playlist -> Dest.Playlist(source.id).takeIf { g.library.playlistName(source.id) != null }
                is QueueSource.Album -> Dest.Album(source.key).takeIf { g.library.albumTracks(source.key).isNotEmpty() }
                is QueueSource.Artist -> Dest.Artist(source.name).takeIf { g.library.artistTracks(source.name).isNotEmpty() }
                else -> null
            }
        }
        if (page != null) pushFromPlayer(page) else ui.track?.let { actions.goToFolderOf(it) }
    }
    fun back() {
        when {
            sheet != null -> sheet = null
            expand.value > 0.5f -> closePlayer()
            else -> {
                val top = nav.top
                if (nav.pop() && top in nav.fromPlayer) { nav.fromPlayer -= top; openPlayer() }
            }
        }
    }
    // Read the player's position through these (or in layout and drawing): reading expand.value here would recompose
    // the whole app on every frame of opening, closing or dragging the player.
    val playerOpen by remember { derivedStateOf { expand.value > 0.5f } }
    LaunchedEffect(playerOpen) { leftOpen = playerOpen }
    val playerShown by remember { derivedStateOf { expand.value > 0.001f } }
    // Pages change through a seekable transition: opening or closing one animates to it, and Android's back gesture
    // (predictive back, 04-ui-ux.md) brings the page below into view as the finger moves, then settles or goes back.
    val pages = remember { SeekableTransitionState<Dest>(nav.top) }
    LaunchedEffect(nav.top) { pages.animateTo(nav.top); nav.gesture = false }
    PredictiveBackHandler(enabled = sheet != null || playerOpen || nav.stack.size > 1) { events ->
        // only a page has a preview: a sheet closes and the player collapses when the gesture ends
        val below = if (sheet == null && !playerOpen && nav.stack.size > 1) nav.stack[nav.stack.lastIndex - 1] else null
        try {
            events.collect { e -> if (below != null) { nav.forward = false; nav.gesture = true; pages.seekTo(e.progress, below) } }
            back()
        } catch (e: CancellationException) {
            if (below != null) scope.launch { pages.animateTo(nav.top); nav.gesture = false }
        }
    }

    // A playlist's M3U file, placed on Android's "save as" page. Here, not in the playlist's menu: that is gone by the time the
    // answer comes. Which playlist it was is kept, as Android may end the app while the page is open.
    var exporting by rememberSaveable { mutableStateOf(-1L) }
    val placeM3u = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->   // this type keeps the ".m3u8"
        val id = exporting
        if (uri != null) g.io.launch {
            val said = Documents.export(context, uri) { g.library.m3u(id) }
            scope.launch { snackbar.showSnackbar(said) }
        }
    }
    val actions = remember {
        object : UiActions {
            override fun open(d: Dest) = nav.push(d)
            override fun openFromPlayer(d: Dest) = pushFromPlayer(d)
            override fun back() = back()
            override fun leave(d: Dest) { if (nav.top == d) { nav.fromPlayer -= d; nav.pop() } }
            override fun sheet(k: SheetKind) { sheet = k }
            override fun undo(message: String, run: suspend () -> Unit) {
                scope.launch {
                    if (snackbar.showSnackbar(message, actionLabel = "Undo", duration = androidx.compose.material3.SnackbarDuration.Long) ==
                        androidx.compose.material3.SnackbarResult.ActionPerformed) run()
                }
            }
            override fun snack(message: String) { scope.launch { snackbar.showSnackbar(message) } }
            override fun export(p: Playlist) {
                exporting = p.id
                placeM3u.launch(p.name.replace(Regex("[\\\\/:*?\"<>|]"), "_") + ".m3u8", this)
            }
            override fun closeSheet() { sheet = null }
            override fun expandPlayer() { openPlayer() }
            override fun collapsePlayer() { closePlayer() }
            override fun tab(name: String) { nav.tab = name; nav.popToRoot() }
            override fun goToFolderOf(t: Track) {
                scope.launch {
                    val ids = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        // one music folder is the top level itself, not a page of its own (as in the breadcrumbs)
                        g.library.ancestry(t.folderId).map { it.id }.drop(if (g.library.roots().size == 1) 1 else 0)
                    }
                    nav.replaceFolderPath(ids)
                    closePlayer()
                }
            }
        }
    }

    val player: @Composable () -> Unit = {
        NowPlaying(
            ui,
            onCollapse = { closePlayer() },
            onQueue = { sheet = SheetKind.Queue },
            onEq = { pushFromPlayer(Dest.Equalizer) },
            onTimer = { sheet = SheetKind.Timer },
            onMore = { ui.track?.let { sheet = SheetKind.TrackActions(it, fromPlayer = true) } },
            onOutput = { sheet = SheetKind.Output },
            onInfo = { ui.track?.let { sheet = SheetKind.Info(it) } },
            onGoToSource = { goToSource(actions) },
            onOpen = { pushFromPlayer(it) },
            castButton = { dev.trueform.player.ui.sheets.CastButton(actions) },
        )
    }

    // a phone on its side puts the navigation bar (and a camera cutout) at the side: keep content out of it
    BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))) {
        val fullPx = with(LocalDensity.current) { maxHeight.toPx() }
        // Wide screens (tablets, docked or landscape): the library and a player panel that stays open (04-ui-ux.md)
        val panel = minOf(480.dp, maxWidth * 0.42f)
        val wide = maxWidth >= 840.dp && maxHeight >= 600.dp && ui.hasMedia && ui.track != null   // not a phone on its side
        val keepOn by g.settings.flow(S.keepScreenOn).collectAsState(g.settings[S.keepScreenOn])
        val stayOn = keepOn && (playerOpen || wide)
        val view = androidx.compose.ui.platform.LocalView.current
        androidx.compose.runtime.DisposableEffect(stayOn) { view.keepScreenOn = stayOn; onDispose { view.keepScreenOn = false } }
        Row(Modifier.fillMaxSize()) {
        // not drawn while the open player covers it, and not offered to accessibility (TalkBack would reach hidden rows,
        // and any accessibility service, a launcher's gestures included, makes Compose compare these nodes on changes)
        Column(Modifier.weight(1f).fillMaxHeight().graphicsLayer { alpha = if (!wide && expand.value > 0.999f) 0f else 1f }
            .then(if (playerOpen && !wide) Modifier.clearAndSetSemantics {} else Modifier)) {
            Box(Modifier.weight(1f)) {
                CompositionLocalProvider(dev.trueform.player.ui.components.LocalCovered provides (playerOpen && !wide)) {
                rememberTransition(pages, label = "nav").AnimatedContent(
                    transitionSpec = {
                        if (nav.gesture) {
                            // following the finger: the page slides off whole, above the page below, which comes in a
                            // little from the left; two half-faded pages would mix their text for as long as it is held
                            (slideInHorizontally(tween(220, easing = LinearEasing)) { -it / 6 } togetherWith
                                slideOutHorizontally(tween(220, easing = LinearEasing)) { it }).apply { targetContentZIndex = -1f }
                        } else {
                            val dir = if (nav.forward) 1 else -1
                            (slideInHorizontally(tween(220)) { it / 6 * dir } + fadeIn(tween(220))) togetherWith
                                (slideOutHorizontally(tween(220)) { -it / 6 * dir } + fadeOut(tween(160)))
                        }
                    },
                ) { dest ->
                    // opaque only while the gesture moves pages (the one on top hides the one below); a layer more otherwise
                    Box(Modifier.fillMaxSize().then(if (nav.gesture) Modifier.background(Tf.colors.bg) else Modifier)) {
                    holder.SaveableStateProvider(dest.toString()) {
                        when (dest) {
                            Dest.Library -> LibraryScreen(nav, null, ui, actions)
                            is Dest.Folder -> LibraryScreen(nav, dest.id, ui, actions)
                            is Dest.Album, is Dest.Artist, is Dest.Playlist, is Dest.Smart -> DetailScreen(dest, ui, actions)
                            Dest.Search -> SearchScreen(ui, actions)
                            is Dest.Settings -> SettingsScreen(dest.category, actions)
                            Dest.Equalizer -> EqScreen(actions)
                            Dest.Folders -> FolderPicker(onDone = { actions.back() }, onBack = { actions.back() })
                            Dest.Sync -> dev.trueform.player.ui.sync.SyncScreen(actions)
                            Dest.SyncFolders -> dev.trueform.player.ui.sync.SyncFoldersScreen(actions)
                            Dest.SyncReview -> dev.trueform.player.ui.sync.SyncReviewScreen(actions)
                        }
                    }
                    }
                }
                }
            }
            if (ui.hasMedia && ui.track != null && !wide) {
                Box(Modifier.fillMaxWidth().graphicsLayer { alpha = 1f - expand.value }.draggable(
                    rememberDraggableState { d -> scope.launch { expand.snapTo((expand.value - d / fullPx).coerceIn(0f, 1f)) } },
                    Orientation.Vertical,
                    onDragStopped = { v -> if (v < -600f || expand.value > 0.25f) openPlayer() else closePlayer() },
                )) {
                    MiniPlayer(ui, onExpand = { openPlayer() })
                }
            }
            Spacer(Modifier.fillMaxWidth().windowInsetsBottomHeight(WindowInsets.navigationBars).background(Tf.colors.surface1))
        }
        if (wide) Box(Modifier.width(panel).fillMaxHeight().background(Tf.colors.surface1)) { player() }
        }
        if (playerShown && !wide) {
            Box(Modifier.fillMaxSize()
                .offset { IntOffset(0, ((1f - expand.value) * fullPx).roundToInt()) }
                .draggable(
                    rememberDraggableState { d -> scope.launch { expand.snapTo((expand.value - d / fullPx).coerceIn(0f, 1f)) } },
                    Orientation.Vertical,
                    onDragStopped = { v -> if (v > 600f || expand.value < 0.75f) closePlayer() else openPlayer() },
                )) {
                player()
            }
        }
        // the app's colours, not Material's: a raised dark surface, the action (Undo) in the accent. Over the open
        // player it sits on the artwork, below the top bar: at the bottom it hid the play button.
        val overPlayer = playerOpen && !wide
        SnackbarHost(snackbar, if (overPlayer) Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 64.dp)
            else Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 72.dp)) { data ->
            androidx.compose.material3.Snackbar(data, containerColor = Tf.colors.surface3, contentColor = Tf.colors.text,
                actionColor = Tf.colors.accent)
        }
    }
    sheet?.let { SheetHost(it, ui, actions) }
}

/** Opens one of Android's file pages, or says that this phone has none: there the launch alone closed the app. */
fun <I> ActivityResultLauncher<I>.launch(input: I, actions: UiActions) = try { launch(input) } catch (e: ActivityNotFoundException) {
    actions.snack("This phone has no page to choose files on")
}

/** What screens may ask of the shell. */
interface UiActions {
    fun open(d: Dest)
    fun openFromPlayer(d: Dest)
    fun back()
    /** Closes page [d] when it is the one shown, leaving any sheet and the player as they are (its content is gone). */
    fun leave(d: Dest)
    fun sheet(k: SheetKind)
    /** A snackbar saying what was done, with Undo running [run]. */
    fun undo(message: String, run: suspend () -> Unit)
    /** A snackbar saying what was done, when there is nothing to undo. */
    fun snack(message: String)
    /** Asks where to put the playlist's M3U file, and writes it there. */
    fun export(p: Playlist)
    fun closeSheet()
    fun expandPlayer()
    fun collapsePlayer()
    fun tab(name: String)
    fun goToFolderOf(t: Track)
}
