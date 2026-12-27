package dev.trueform.player.ui.sheets

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.util.UnstableApi
import dev.trueform.player.library.Folder
import dev.trueform.player.library.LibraryRepo
import dev.trueform.player.library.Playlist
import dev.trueform.player.library.Track
import dev.trueform.player.playback.QueueSource
import dev.trueform.player.playback.Repeat
import dev.trueform.player.settings.Choice
import dev.trueform.player.ui.Dest
import dev.trueform.player.ui.UiActions
import dev.trueform.player.ui.components.ArtImage
import dev.trueform.player.ui.components.ArtKey
import dev.trueform.player.ui.components.Chip
import dev.trueform.player.ui.components.DragHandle
import dev.trueform.player.ui.components.IconBtn
import dev.trueform.player.ui.components.LocalGraph
import dev.trueform.player.ui.components.NameField
import dev.trueform.player.ui.components.PillButton
import dev.trueform.player.ui.components.SettingRow
import dev.trueform.player.ui.components.T
import dev.trueform.player.ui.components.TextBtn
import dev.trueform.player.ui.components.TfIcons
import dev.trueform.player.ui.components.formatDuration
import dev.trueform.player.ui.components.formatTotal
import dev.trueform.player.ui.components.plural
import dev.trueform.player.ui.components.rememberReorder
import dev.trueform.player.ui.library.Swipe
import dev.trueform.player.ui.library.SwipeRow
import dev.trueform.player.ui.player.PlayerUi
import dev.trueform.player.ui.sync.deleteSheet
import dev.trueform.player.ui.theme.Tf
import dev.trueform.player.ui.theme.tfClickable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

sealed interface SheetKind {
    data object Queue : SheetKind
    /** [at]: the song's place in the playlist it was opened from. */
    data class TrackActions(val track: Track, val fromPlayer: Boolean = false, val playlistId: Long? = null, val at: Int = -1) : SheetKind
    data class FolderActions(val folder: Folder) : SheetKind
    data class PlaylistActions(val playlist: Playlist) : SheetKind
    data class Info(val track: Track) : SheetKind
    data class AddToPlaylist(val trackIds: List<Long>) : SheetKind
    data class NewPlaylist(val trackIds: List<Long>) : SheetKind
    data class Rename(val playlist: Playlist) : SheetKind
    data object Timer : SheetKind
    data object Output : SheetKind
    data object Update : SheetKind
    data object OutputProfiles : SheetKind
    /** One setting's options (how a tab is sorted). */
    data class Choose(val setting: Choice<*>) : SheetKind
    /**
     * Delete files or folders of the phone; synced ones may go from the PC too (docs/plan/12-sync.md section 2). Made by
     * `deleteSheet`, which reads [synced] (some have synced copies) and [pcToo] (this account may delete some on the PC).
     */
    data class Delete(val paths: List<String>, val title: String, val sub: String, val folder: Boolean,
                      val synced: Boolean, val pcToo: Boolean) : SheetKind
    /** Text, scrollable when long and selectable, with an optional action button; [copy]: a Copy button (logs). */
    data class Message(val title: String, val body: String, val button: String? = null, val copy: Boolean = false,
                       val onButton: (() -> Unit)? = null) : SheetKind
}

@OptIn(ExperimentalMaterial3Api::class)
@UnstableApi
@Composable
fun SheetHost(kind: SheetKind, ui: PlayerUi, actions: UiActions) {
    val c = Tf.colors
    val g = LocalGraph.current
    // open at full height: half-open, a menu's last rows (Track info, Delete…) sat under the gesture bar
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = { actions.closeSheet() }, sheetState = state, containerColor = c.surface1,
        contentColor = c.text, scrimColor = c.bg.copy(alpha = 0.6f), shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)) {
        // a menu giving way to a shorter or taller sheet (Delete…, Add to playlist) resizes smoothly, not in one frame
        Column(Modifier.animateContentSize().navigationBarsPadding()) {
            when (kind) {
                SheetKind.Queue -> QueueSheet(ui, actions)
                is SheetKind.TrackActions -> TrackActionsSheet(kind, actions)
                is SheetKind.FolderActions -> FolderActionsSheet(kind.folder, actions)
                is SheetKind.PlaylistActions -> PlaylistActionsSheet(kind.playlist, actions)
                is SheetKind.Info -> TrackInfoSheet(kind.track)
                is SheetKind.AddToPlaylist -> AddToPlaylistSheet(kind.trackIds, actions)
                is SheetKind.NewPlaylist -> NameSheet("New playlist", "", "Create") { name ->
                    g.io.launch {
                        g.library.createPlaylist(name, kind.trackIds)
                        if (kind.trackIds.isNotEmpty()) actions.snack("${plural(kind.trackIds.size, "song")} added to \"$name\"")
                    }
                    actions.closeSheet()
                }
                is SheetKind.Rename -> NameSheet("Rename playlist", kind.playlist.name, "Rename") { name ->
                    g.io.launch { g.library.renamePlaylist(kind.playlist.id, name) }; actions.closeSheet()
                }
                SheetKind.Timer -> TimerSheet(actions)
                SheetKind.Output -> OutputSheet(actions)
                SheetKind.Update -> UpdateSheet(actions)
                SheetKind.OutputProfiles -> OutputProfilesSheet(actions)
                is SheetKind.Choose -> {
                    T(kind.setting.title, Tf.type.title, modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
                    dev.trueform.player.ui.settings.ChoiceRows(kind.setting) { actions.closeSheet() }
                }
                is SheetKind.Delete -> dev.trueform.player.ui.sync.DeleteSheet(kind, actions)
                is SheetKind.Message -> Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    // Copy beside the title: a long log fills the half-open sheet, and a button under it would be hidden
                    val context = androidx.compose.ui.platform.LocalContext.current
                    var copied by remember(kind) { mutableStateOf(false) }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        T(kind.title, Tf.type.title, modifier = Modifier.weight(1f))
                        if (kind.copy) PillButton(if (copied) "Copied" else "Copy", if (copied) TfIcons.Check else null, primary = !copied) {
                            context.getSystemService(android.content.ClipboardManager::class.java)
                                .setPrimaryClip(android.content.ClipData.newPlainText(kind.title, kind.body))
                            copied = true
                        }
                    }
                    Box(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState())) {
                        // a long press selects part of it
                        androidx.compose.foundation.text.selection.SelectionContainer {
                            T(kind.body, Tf.type.body, c.textSecondary, maxLines = Int.MAX_VALUE)
                        }
                    }
                    if (kind.button != null) PillButton(kind.button, null, primary = true) { kind.onButton?.invoke(); actions.closeSheet() }
                }
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
private fun ActionRow(icon: ImageVector, text: String, tint: androidx.compose.ui.graphics.Color = Tf.colors.text, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().height(52.dp).tfClickable(onClick = onClick).padding(horizontal = 20.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Icon(icon, null, Modifier.size(22.dp), tint = tint)
        T(text, Tf.type.rowTitle.copy(fontSize = 15.sp), tint)
    }
}

@Composable
private fun SheetTitle(title: String, sub: String? = null, art: (@Composable () -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        art?.invoke()
        Column(Modifier.weight(1f)) {
            T(title, Tf.type.rowTitle.copy(fontWeight = FontWeight.SemiBold))
            if (!sub.isNullOrEmpty()) T(sub, Tf.type.caption, Tf.colors.textSecondary)
        }
    }
}

// --- track, folder, playlist actions ------------------------------------------------------------------------------

@UnstableApi
@Composable
private fun TrackActionsSheet(k: SheetKind.TrackActions, actions: UiActions) {
    val g = LocalGraph.current
    val t = k.track
    val scope = rememberCoroutineScope()
    SheetTitle(t.displayTitle, listOf(t.displayArtist, t.album).filter { it.isNotBlank() }.joinToString(" · ")) {
        ArtImage(ArtKey.Track(t.id), t.album, Modifier.size(48.dp))
    }
    if (!k.fromPlayer) {
        ActionRow(TfIcons.Play, "Play") { g.controller(); g.queue.play(listOf(t.id), 0, QueueSource.Mixed); actions.closeSheet() }
        ActionRow(TfIcons.PlayNext, "Play next") { g.queue.insertNext(listOf(t.id)); actions.closeSheet() }
        ActionRow(TfIcons.PlaylistAdd, "Add to queue") { g.queue.append(listOf(t.id)); actions.closeSheet() }
    }
    ActionRow(TfIcons.Add, "Add to playlist") { actions.sheet(SheetKind.AddToPlaylist(listOf(t.id))) }
    if (k.playlistId != null) ActionRow(TfIcons.Delete, "Remove from this playlist") {
        g.io.launch {   // not the sheet's scope: it ends with the sheet
            val before = g.library.playlistTracks(k.playlistId).map { it.id }
            // the one the menu was opened on: a playlist may hold a song twice
            g.library.setPlaylistTracks(k.playlistId, if (before.getOrNull(k.at) == t.id) before.filterIndexed { i, _ -> i != k.at } else before - t.id)
            actions.undo("Removed from the playlist") { withContext(Dispatchers.IO) { g.library.setPlaylistTracks(k.playlistId, before) } }
        }
        actions.closeSheet()
    }
    fun go(d: Dest) { actions.closeSheet(); if (k.fromPlayer) actions.openFromPlayer(d) else actions.open(d) }
    if (t.album.isNotBlank()) ActionRow(TfIcons.Album, "Go to album") { go(Dest.Album(g.library.albumKey(t))) }
    if (t.pageArtist.isNotBlank()) ActionRow(TfIcons.Artist, "Go to artist") { go(Dest.Artist(t.pageArtist)) }
    ActionRow(TfIcons.Folder, "Go to folder") { actions.closeSheet(); actions.goToFolderOf(t) }
    ActionRow(TfIcons.Info, "Track info") { actions.sheet(SheetKind.Info(t)) }
    ActionRow(TfIcons.Delete, "Delete…", Tf.colors.danger) {
        scope.launch { actions.sheet(deleteSheet(g, listOf(t.path), t.displayTitle, listOf(t.displayArtist, t.album).filter { it.isNotBlank() }.joinToString(" · "), folder = false)) }
    }
}

@UnstableApi
@Composable
private fun FolderActionsSheet(f: Folder, actions: UiActions) {
    val g = LocalGraph.current
    val scope = rememberCoroutineScope()
    SheetTitle(f.name, "${dev.trueform.player.ui.components.plural(f.tracksTotal, "song")} · ${formatTotal(f.durationTotalMs)}") {
        ArtImage(ArtKey.Folder(f.id), f.name, Modifier.size(48.dp), fallbackIcon = TfIcons.Folder)
    }
    fun withIds(block: (List<Long>) -> Unit) = scope.launch {
        val ids = withContext(Dispatchers.IO) { g.library.tracksUnder(f.id, true) }
        block(ids); actions.closeSheet()
    }
    ActionRow(TfIcons.Play, "Play") { withIds { g.controller(); g.queue.play(it, 0, QueueSource.Folder(f.id, true, f.id), shuffle = false) } }
    ActionRow(TfIcons.Shuffle, "Shuffle") { withIds { g.controller(); g.queue.play(it, 0, QueueSource.Folder(f.id, true, f.id), shuffle = true) } }
    ActionRow(TfIcons.PlayNext, "Play next") { withIds { g.queue.insertNext(it) } }
    ActionRow(TfIcons.PlaylistAdd, "Add to queue") { withIds { g.queue.append(it) } }
    ActionRow(TfIcons.Add, "Add to playlist") {
        scope.launch { val ids = withContext(Dispatchers.IO) { g.library.tracksUnder(f.id, true) }; actions.sheet(SheetKind.AddToPlaylist(ids)) }
    }
    ActionRow(TfIcons.Delete, "Delete…", Tf.colors.danger) {
        scope.launch { actions.sheet(deleteSheet(g, listOf(f.path), f.name, "${dev.trueform.player.ui.components.plural(f.tracksTotal, "song")} · ${formatTotal(f.durationTotalMs)}", folder = true)) }
    }
    ActionRow(TfIcons.Close, "Exclude from library", Tf.colors.danger) {
        scope.launch(Dispatchers.IO) {
            val roots = g.library.scanRoots().filter { it.path != f.path } + LibraryRepo.Root(f.path, false)
            g.library.setScanRoots(roots)
            g.scanner.request()
        }
        actions.closeSheet()
    }
}

@Composable
private fun PlaylistActionsSheet(p: Playlist, actions: UiActions) {
    val g = LocalGraph.current
    SheetTitle(p.name, dev.trueform.player.ui.components.plural(p.trackCount, "song"))
    ActionRow(TfIcons.Edit, "Rename") { actions.sheet(SheetKind.Rename(p)) }
    ActionRow(TfIcons.Share, "Export as M3U") { actions.closeSheet(); actions.export(p) }
    ActionRow(TfIcons.Delete, "Delete playlist", Tf.colors.danger) {
        g.io.launch {   // not the sheet's scope: it ends with the sheet
            val putBack = g.library.deletePlaylist(p.id)
            actions.undo("Deleted \"${p.name}\"") { withContext(Dispatchers.IO) { putBack() } }
        }
        actions.closeSheet(); actions.leave(Dest.Playlist(p.id))
    }
}

@Composable
private fun AddToPlaylistSheet(ids: List<Long>, actions: UiActions) {
    val g = LocalGraph.current
    val scope = rememberCoroutineScope()
    val lists by remember { g.library.playlistsFlow() }.collectAsState(emptyList())
    SheetTitle("Add ${ids.size} song${if (ids.size == 1) "" else "s"} to…")
    ActionRow(TfIcons.Add, "New playlist", Tf.colors.accent) { actions.sheet(SheetKind.NewPlaylist(ids)) }
    Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) {
        for (p in lists) ActionRow(TfIcons.PlaylistPlay, "${p.name}  ·  ${p.trackCount}") {
            g.io.launch {   // not the sheet's scope: it ends with the sheet
                val n = g.library.addToPlaylist(p.id, ids)
                actions.snack(when {
                    n == 0 -> "Already in \"${p.name}\""
                    ids.size == 1 -> "Added to \"${p.name}\""
                    else -> "${plural(n, "song")} added to \"${p.name}\"" + if (n < ids.size) ", ${ids.size - n} already there" else ""
                })
            }
            actions.closeSheet()
        }
    }
}

@Composable
private fun NameSheet(title: String, initial: String, confirm: String, onDone: (String) -> Unit) {
    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        T(title, Tf.type.title)
        NameField(initial, confirm, onDone)
    }
}

// --- info --------------------------------------------------------------------------------------------------------

@Composable
private fun TrackInfoSheet(t: Track) {
    val g = LocalGraph.current
    val c = Tf.colors
    val wave by produceState(false, t.id) { value = withContext(Dispatchers.IO) { g.db.long("SELECT COUNT(*) FROM waveforms WHERE track_id = ?", t.id) ?: 0 } > 0 }
    val rows = listOf(
        "Title" to t.displayTitle, "Artist" to t.artist, "Album" to t.album, "Album artist" to t.albumArtist,
        "Genre" to t.genre, "Year" to (t.year.takeIf { it > 0 }?.toString() ?: ""), "Track" to (t.trackNo.takeIf { it > 0 }?.toString() ?: ""),
        "Disc" to (t.discNo.takeIf { it > 0 }?.toString() ?: ""), "Length" to formatDuration(t.durationMs),
        "Format" to t.formatLabel, "Codec" to "${t.codec} in ${t.container}",
        "Sample rate" to "${t.sampleRate} Hz", "Bit depth" to if (t.bits > 0) "${t.bits} bits" else "lossy",
        "Channels" to t.channels.toString(), "Bitrate" to if (t.bitrate > 0) "${t.bitrate / 1000} kbps" else "",
        "ReplayGain" to listOfNotNull(t.rgTrackGain?.let { "track %+.2f dB".format(it) }, t.rgAlbumGain?.let { "album %+.2f dB".format(it) }).joinToString(", ").ifEmpty { "none" },
        "Waveform" to if (wave) "analysed" else "not yet", "Exact length" to (t.exactFrames?.let { "$it frames" } ?: "from the file header"),
        "Played" to plural(t.playCount, "time"), "File" to t.path,
    ).filter { it.second.isNotBlank() }
    Column(Modifier.heightIn(max = 560.dp).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
        T("Track info", Tf.type.title, modifier = Modifier.padding(vertical = 8.dp))
        // with large text the name stands above its value: beside it neither had room
        val stacked = androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.3f
        for ((k, v) in rows) {
            if (stacked) Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                T(k, Tf.type.label, c.textSecondary)
                T(v, Tf.type.body, c.text, maxLines = 8)
            } else Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                T(k, Tf.type.label, c.textSecondary, Modifier.width(110.dp))
                T(v, Tf.type.body, c.text, Modifier.weight(1f), maxLines = 4)
            }
        }
    }
}

// --- sleep timer -------------------------------------------------------------------------------------------------

@Composable
private fun TimerSheet(actions: UiActions) {
    val g = LocalGraph.current
    val c = Tf.colors
    val remaining by g.sleepTimer.remainingMin.collectAsState()
    val end by g.sleepTimer.endOfTrack.collectAsState()
    Column(Modifier.padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        T("Sleep timer", Tf.type.title)
        if (remaining != null) {
            T(if (end) "Stops at the end of this track" else "Stops in $remaining min", Tf.type.body, c.accent)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!end) Chip("+10 min") { g.sleepTimer.extend(10) }
                Chip("Cancel") { g.sleepTimer.cancel(); actions.closeSheet() }
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (m in listOf(15, 30, 45, 60, 90)) Chip("$m min") { g.sleepTimer.start(m); actions.closeSheet() }
        }
        Chip("End of this track", end) { g.sleepTimer.startEndOfTrack(); actions.closeSheet() }
        var custom by remember { mutableFloatStateOf(20f) }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            dev.trueform.player.ui.components.TfSlider(custom, { custom = it }, Modifier.weight(1f), range = 5f..180f, steps = 34)
            TextBtn("${custom.roundToInt()} min") { g.sleepTimer.start(custom.roundToInt()); actions.closeSheet() }
        }
    }
}

// --- output ------------------------------------------------------------------------------------------------------

@Composable
private fun OutputSheet(actions: UiActions) {
    val g = LocalGraph.current
    val c = Tf.colors
    val label by g.outputs.label.collectAsState()
    val casting = g.cast?.state?.collectAsState()?.value?.phase?.let { it != dev.trueform.player.cast.CastState.Phase.NONE } == true
    Column(Modifier.padding(horizontal = 4.dp)) {
        SheetTitle("Output")
        SettingRow("This phone", if (casting) "Paused while casting" else label ?: "Phone speaker",
            trailing = { if (!casting) Icon(TfIcons.Check, null, tint = c.accent) })
        CastDevices(actions)
    }
}

/** Settings › Output profiles: the EQ each output keeps. */
@Composable
private fun OutputProfilesSheet(actions: UiActions) {
    val g = LocalGraph.current
    val profiles = remember { g.dsp.profiles() }
    SheetTitle("Output profiles", if (profiles.isEmpty()) "No outputs remembered yet" else "The equalizer each output keeps")
    Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState())) {
        for (p in profiles) {
            val sound = if (!p.eq.on) "EQ off" else p.eq.preset ?: if (p.eq.mode == dev.trueform.player.dsp.EqMode.TONE) "Tone" else "Custom"
            SettingRow(p.label, if (p.key == g.dsp.routeKey) "$sound · in use now" else sound, trailing = {
                IconBtn(TfIcons.Delete, "Delete ${p.label}", tint = Tf.colors.textSecondary) {
                    val putBack = g.dsp.deleteProfile(p.key)
                    actions.closeSheet()   // it lies over the snackbar
                    actions.undo("Deleted \"${p.label}\"") { putBack() }
                }
            })
        }
    }
}

// --- queue -------------------------------------------------------------------------------------------------------

@UnstableApi
@Composable
private fun QueueSheet(ui: PlayerUi, actions: UiActions) {
    val g = LocalGraph.current
    val c = Tf.colors
    val q by g.queue.state.collectAsState()
    val ups by remember { g.library.thumbsUpIdsFlow() }.collectAsState(emptySet())
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = (q.index - 1).coerceAtLeast(0))
    val order = rememberReorder(listState, { g.queue.state.value.entries.size }) { from, to -> g.queue.move(from, to) }
    // The queue holds the songs around the one playing; every row needs a title, and the time left every length. Read again
    // when songs join the queue or change in the library, not when rows change places.
    val ids = remember(q.entries) { q.entries.mapTo(HashSet()) { it.trackId } }
    val changed by g.queue.songs.collectAsState()
    val lines by produceState(emptyMap<Long, LibraryRepo.Line>(), ids, changed) { value = withContext(Dispatchers.IO) { g.library.lines(ids) } }
    val remainingMs = remember(q, lines) {
        if (lines.isEmpty()) null else (q.index.coerceAtLeast(0) until q.entries.size).sumOf { i ->
            q.entries[i].let { e -> lines[e.trackId]?.durationMs ?: g.queue.trackOf(e)?.durationMs ?: 0L }
        }
    }
    val nextFolder by produceState<String?>(null, q.source, q.entries.size) {
        value = if (q.repeat != Repeat.OFF) null else withContext(Dispatchers.IO) { g.queue.nextFolder(q)?.name }
    }
    Column {
        T("Queue", Tf.type.title, modifier = Modifier.padding(horizontal = 20.dp))
        T("Playing from ${dev.trueform.player.ui.player.sourceLabel(q.source, ui.track)} · ${q.index + 1} of ${q.entries.size}" +
            (remainingMs?.let { " · ${formatTotal(it)} left" } ?: ""), Tf.type.caption, c.textSecondary, Modifier.padding(horizontal = 20.dp, vertical = 4.dp))
        LazyColumn(Modifier.heightIn(max = 520.dp), listState) {
            itemsIndexed(q.entries, key = { _, e -> e.id }) { i, e ->
                val t = g.queue.trackOf(e)
                val line = lines[e.trackId]
                QueueRow(
                    title = line?.title ?: t?.displayTitle ?: "…", subtitle = line?.artist ?: t?.displayArtist ?: "", trackId = e.trackId,
                    current = i == q.index, past = i < q.index, thumbsUp = e.trackId in ups,
                    modifier = order.row(i).background(if (i == order.at) c.surface2 else androidx.compose.ui.graphics.Color.Transparent),
                    over = if (i == order.at) c.surface2 else c.surface1, onRemove = { g.queue.remove(e.id) },
                    handle = { DragHandle(order, e.id, { g.queue.state.value.indexOf(e.id) }) },
                ) { g.queue.jump(i) }
            }
            if (nextFolder != null) item {
                T("Then: next folder · $nextFolder", Tf.type.caption, c.textTertiary, Modifier.padding(20.dp))
            }
        }
        FlowRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Chip("Shuffle", q.shuffle) { g.queue.setShuffle(!q.shuffle) }
            Chip(when (q.repeat) { Repeat.OFF -> "Repeat off"; Repeat.ALL -> "Repeat all"; Repeat.ONE -> "Repeat one" }, q.repeat != Repeat.OFF) { g.queue.cycleRepeat() }
            Chip("Save") { actions.sheet(SheetKind.NewPlaylist(q.entries.map { it.trackId })) }
            Chip("Clear") { g.queue.clear(); actions.closeSheet(); actions.collapsePlayer() }
        }
    }
}

@Composable
private fun QueueRow(title: String, subtitle: String, trackId: Long, current: Boolean, past: Boolean, thumbsUp: Boolean, modifier: Modifier,
                     over: androidx.compose.ui.graphics.Color, onRemove: () -> Unit, handle: @Composable () -> Unit, onClick: () -> Unit) {
    val c = Tf.colors
    Box(modifier) {
        SwipeRow(null, Swipe(TfIcons.Delete, "Remove", removes = true, run = onRemove), over) {
        Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).tfClickable(onClick = onClick).padding(start = 16.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ArtImage(ArtKey.Track(trackId), title, Modifier.size(40.dp))
            Column(Modifier.weight(1f)) {
                T(title, Tf.type.rowTitle.copy(fontSize = 15.sp), when { current -> c.accent; past -> c.textTertiary; else -> c.text })
                T(subtitle, Tf.type.caption, c.textSecondary)
            }
            if (thumbsUp) Icon(TfIcons.ThumbUpFilled, "Thumbs up", Modifier.size(16.dp), tint = c.accent)
            handle()
        }
        }
    }
}

// --- cast and update hooks (filled in by M7 and M10) -------------------------------------------------------------

@Composable
fun CastButton(actions: UiActions) = dev.trueform.player.cast.CastUi.Button(actions)

@Composable
fun CastDevices(actions: UiActions) = dev.trueform.player.cast.CastUi.Devices(actions)

@Composable
fun UpdatePill(actions: UiActions) = dev.trueform.player.update.UpdateUi.Pill(actions)

@Composable
private fun UpdateSheet(actions: UiActions) = dev.trueform.player.update.UpdateUi.Sheet(actions)

