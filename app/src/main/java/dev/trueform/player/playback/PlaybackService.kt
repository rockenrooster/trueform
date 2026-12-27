package dev.trueform.player.playback

import android.app.PendingIntent
import android.content.Intent
import android.os.Bundle
import android.util.Base64
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import dev.trueform.player.AppGraph
import dev.trueform.player.MainActivity
import dev.trueform.player.R
import dev.trueform.player.TrueformApp
import dev.trueform.player.library.LibraryRepo
import dev.trueform.player.library.SearchIndex
import dev.trueform.player.library.SmartList
import dev.trueform.player.library.Track
import dev.trueform.player.settings.NotificationButtons
import dev.trueform.player.settings.S
import dev.trueform.player.ui.components.plural
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The media session and its library tree (docs/plan/02-playback-engine.md T6, 08-bluetooth-system.md T1-T2). The
 * players live in [AppGraph]; this service owns only the session, so it can come and go around them.
 */
@UnstableApi
class PlaybackService : MediaLibraryService() {
    private var session: MediaLibrarySession? = null
    private lateinit var g: AppGraph
    /** Follows shuffle and repeat for the notification's buttons; ends with this service (the scope is the app's). */
    private var buttonsJob: kotlinx.coroutines.Job? = null

    override fun onCreate() {
        super.onCreate()
        g = (application as TrueformApp).graph
        val provider = DefaultMediaNotificationProvider.Builder(this).build()
        provider.setSmallIcon(R.drawable.ic_stat_trueform)
        setMediaNotificationProvider(provider)
        val activity = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        session = MediaLibrarySession.Builder(this, g.sessionPlayer, Callback())
            .setSessionActivity(activity)
            .build()
        buttonsJob = g.main.launch {
            combine(g.queue.state, g.settings.flow(S.notificationButtons), g.library.thumbsUpIdsFlow()) { s, b, up ->
                buttonsFor(s.shuffle, s.repeat, b, s.current?.trackId in up)
            }.distinctUntilChanged().collect { session?.setMediaButtonPreferences(it) }
        }
        Log.i(TAG, "service created")
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session

    /**
     * No automatic restart after the process dies: the restarted service would have nothing playing, miss its
     * foreground deadline and end in an ANR (seen on the Moto). A media button or the app starts it again.
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val p = session?.player ?: return
        val stop = !p.playWhenReady || p.mediaItemCount == 0 || g.settings[S.stopOnSwipe]
        if (stop) p.pause()
        g.queue.saveNow()   // Android may end the process as soon as this returns
        if (stop) stopSelf()
    }

    override fun onDestroy() {
        buttonsJob?.cancel()
        g.queue.saveNow()
        session?.release()
        session = null
        Log.i(TAG, "service destroyed")
        super.onDestroy()
    }

    private fun buttonsFor(shuffle: Boolean, repeat: Repeat, buttons: NotificationButtons, thumbsUp: Boolean): List<CommandButton> {
        if (buttons == NotificationButtons.NONE) return emptyList()
        val shuffleButton = CommandButton.Builder(if (shuffle) CommandButton.ICON_SHUFFLE_ON else CommandButton.ICON_SHUFFLE_OFF)
            .setDisplayName(if (shuffle) "Shuffle on" else "Shuffle off")
            .setSessionCommand(SessionCommand(CMD_SHUFFLE, Bundle.EMPTY))
            .setSlots(CommandButton.SLOT_BACK_SECONDARY, CommandButton.SLOT_OVERFLOW)
            .build()
        if (buttons == NotificationButtons.SHUFFLE_THUMBS_UP) return listOf(shuffleButton,
            CommandButton.Builder(if (thumbsUp) CommandButton.ICON_THUMB_UP_FILLED else CommandButton.ICON_THUMB_UP_UNFILLED)
                .setDisplayName(if (thumbsUp) "Remove thumbs up" else "Thumbs up")
                .setSessionCommand(SessionCommand(CMD_THUMBS_UP, Bundle.EMPTY))
                .setSlots(CommandButton.SLOT_FORWARD_SECONDARY, CommandButton.SLOT_OVERFLOW)
                .build())
        val repeatButton = CommandButton.Builder(when (repeat) {
            Repeat.OFF -> CommandButton.ICON_REPEAT_OFF; Repeat.ALL -> CommandButton.ICON_REPEAT_ALL; Repeat.ONE -> CommandButton.ICON_REPEAT_ONE
        })
            .setDisplayName(when (repeat) { Repeat.OFF -> "Repeat off"; Repeat.ALL -> "Repeat all"; Repeat.ONE -> "Repeat one" })
            .setSessionCommand(SessionCommand(CMD_REPEAT, Bundle.EMPTY))
            .setSlots(CommandButton.SLOT_FORWARD_SECONDARY, CommandButton.SLOT_OVERFLOW)
            .build()
        return listOf(shuffleButton, repeatButton)
    }

    private inner class Callback : MediaLibrarySession.Callback {

        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
            val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS.buildUpon()
                .add(SessionCommand(CMD_SHUFFLE, Bundle.EMPTY))
                .add(SessionCommand(CMD_REPEAT, Bundle.EMPTY))
                .add(SessionCommand(CMD_THUMBS_UP, Bundle.EMPTY))
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(commands)
                .build()
        }

        override fun onCustomCommand(session: MediaSession, controller: MediaSession.ControllerInfo,
                                     customCommand: SessionCommand, args: Bundle): ListenableFuture<SessionResult> {
            when (customCommand.customAction) {
                CMD_SHUFFLE -> g.queue.setShuffle(!g.queue.state.value.shuffle)
                CMD_REPEAT -> g.queue.cycleRepeat()
                CMD_THUMBS_UP -> g.queue.state.value.current?.let { e -> g.io.launch { g.library.toggleThumbsUp(e.trackId) } }
                else -> return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_NOT_SUPPORTED))
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        // The library is read on g.io (or with withContext where the queue, main thread only, follows): Android Auto and
        // Bluetooth browsing read it on the main thread, Albums and Artists made from the whole library each time.

        override fun onPlaybackResumption(mediaSession: MediaSession, controller: MediaSession.ControllerInfo,
                                          isForPlayback: Boolean): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = g.main.future {
            val p = g.corePlayer
            if (p.mediaItemCount == 0) {
                val saved = withContext(Dispatchers.IO) { g.queue.readSaved() }
                if (p.mediaItemCount == 0) g.queue.restore(saved)   // unless something started meanwhile
            }
            if (p.mediaItemCount == 0) throw UnsupportedOperationException("nothing to resume")
            MediaSession.MediaItemsWithStartPosition((0 until p.mediaItemCount).map { p.getMediaItemAt(it) }, p.currentMediaItemIndex, p.currentPosition)
        }

        override fun onSetMediaItems(mediaSession: MediaSession, controller: MediaSession.ControllerInfo,
                                     mediaItems: MutableList<MediaItem>, startIndex: Int, startPositionMs: Long):
            ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val first = mediaItems.getOrNull(if (startIndex >= 0) startIndex else 0)
            val words = first?.requestMetadata?.searchQuery   // "play …" said to Assistant or a car
            // What is not found fails the request, and the queue stays. (Words, and anything else unknown, were answered with
            // an empty list before, which took every song out of the player.)
            return g.main.future {
                val p = g.corePlayer
                var at = 0L
                if (words != null) {
                    require(g.playWords(words, playWhenReady = false)) { "nothing matches: $words" }
                    at = p.currentPosition
                } else {
                    val (ids, index, source) = first?.let { withContext(Dispatchers.IO) { tree.resolvePlay(it.mediaId) } }
                        ?: throw IllegalArgumentException("unknown: ${first?.mediaId}")
                    g.queue.play(ids, index, source, playWhenReady = false)
                }
                MediaSession.MediaItemsWithStartPosition((0 until p.mediaItemCount).map { p.getMediaItemAt(it) }, p.currentMediaItemIndex, at)
            }
        }

        override fun onAddMediaItems(mediaSession: MediaSession, controller: MediaSession.ControllerInfo,
                                     mediaItems: MutableList<MediaItem>): ListenableFuture<MutableList<MediaItem>> = g.main.future {
            val ids = mediaItems.mapNotNull { LibraryTree.trackIdOf(it.mediaId) }
            if (ids.isNotEmpty()) {
                val known = withContext(Dispatchers.IO) { g.library.tracks(ids) }
                ids.filter { it in known }.let { if (it.isNotEmpty()) g.queue.append(it) }
            }
            mutableListOf<MediaItem>()
        }

        override fun onGetLibraryRoot(session: MediaLibrarySession, browser: MediaSession.ControllerInfo,
                                      params: LibraryParams?): ListenableFuture<LibraryResult<MediaItem>> =
            Futures.immediateFuture(LibraryResult.ofItem(tree.node(LibraryTree.ROOT, "TrueForm"), params))

        override fun onGetItem(session: MediaLibrarySession, browser: MediaSession.ControllerInfo,
                               mediaId: String): ListenableFuture<LibraryResult<MediaItem>> = g.io.future {
            tree.item(mediaId)?.let { LibraryResult.ofItem(it, null) } ?: LibraryResult.ofError(SessionResult.RESULT_ERROR_BAD_VALUE)
        }

        override fun onGetChildren(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, parentId: String,
                                   page: Int, pageSize: Int, params: LibraryParams?):
            ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = g.io.future {
            LibraryResult.ofItemList(tree.children(parentId).page(page, pageSize), params)
        }

        override fun onSearch(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String,
                              params: LibraryParams?): ListenableFuture<LibraryResult<Void>> = g.main.future {
            val n = withContext(Dispatchers.IO) { g.library.search(query).tracks.size }
            session.notifySearchResultChanged(browser, query, n, params)
            LibraryResult.ofVoid()
        }

        override fun onGetSearchResult(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String,
                                       page: Int, pageSize: Int, params: LibraryParams?):
            ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = g.io.future {
            val tracks = g.library.search(query).tracks
            tree.rememberSearch(query, tracks.map { it.id })
            LibraryResult.ofItemList(tracks.map { tree.trackItem(it, "search:" + LibraryTree.enc(query)) }.page(page, pageSize), params)
        }
    }

    /** One page of a list; Long arithmetic, as a page size may be Int.MAX_VALUE ("all of it"). */
    private fun <T> List<T>.page(page: Int, pageSize: Int): List<T> {
        val from = (page.toLong() * pageSize).coerceIn(0, size.toLong()).toInt()
        return subList(from, (from.toLong() + pageSize).coerceIn(from.toLong(), size.toLong()).toInt())
    }

    private val tree by lazy { LibraryTree(this, g.library) }

    companion object {
        private const val TAG = "TFSVC"
        const val CMD_SHUFFLE = "tf.shuffle"
        const val CMD_REPEAT = "tf.repeat"
        const val CMD_THUMBS_UP = "tf.thumbs_up"
    }
}

/**
 * The browse tree for Bluetooth browsing and Android Auto (docs/plan/08-bluetooth-system.md T2). Track ids carry
 * their context ("track:<id>@folder:<fid>") so "play this" means "play this list from here".
 */
class LibraryTree(private val context: android.content.Context, private val library: LibraryRepo) {
    private val searches = java.util.concurrent.ConcurrentHashMap<String, List<Long>>()   // written and read on g.io

    fun rememberSearch(q: String, ids: List<Long>) { searches[enc(q)] = ids }

    fun node(id: String, title: String, subtitle: String? = null, artUri: android.net.Uri? = null,
             type: Int = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED): MediaItem =
        MediaItem.Builder().setMediaId(id).setMediaMetadata(
            MediaMetadata.Builder().setTitle(title).setSubtitle(subtitle).setArtworkUri(artUri)
                .setIsBrowsable(true).setIsPlayable(false).setMediaType(type).build()).build()

    fun trackItem(t: Track, ctx: String): MediaItem = QueueController.mediaItem(context, t, "track:${t.id}@$ctx")

    fun item(id: String): MediaItem? = when {
        id == ROOT -> node(ROOT, "TrueForm")
        id.startsWith("track:") -> trackIdOf(id)?.let { library.track(it) }?.let { trackItem(it, id.substringAfter("@", "")) }
        else -> children(ROOT).firstOrNull { it.mediaId == id } ?: node(id, id)
    }

    fun children(parent: String): List<MediaItem> = when {
        parent == ROOT -> listOf(
            node(FOLDERS, "Folders"), node(ALBUMS, "Albums", type = MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS),
            node(ARTISTS, "Artists", type = MediaMetadata.MEDIA_TYPE_FOLDER_ARTISTS),
            node(PLAYLISTS, "Playlists", type = MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS), node(RECENT, "Recently added"))
        parent == FOLDERS -> library.roots().map { folderNode(it) }
        parent.startsWith("folder:") -> {
            val id = parent.removePrefix("folder:").toLongOrNull() ?: return emptyList()
            val c = library.children(id)
            c.folders.map { folderNode(it) } + c.tracks.map { trackItem(it, parent) }
        }
        parent == ALBUMS -> library.albums().map {
            node("album:" + enc(it.key), it.title, it.artist, dev.trueform.player.library.Artwork.trackUri(context, it.coverTrackId, 256),
                MediaMetadata.MEDIA_TYPE_ALBUM)
        }
        parent.startsWith("album:") -> library.albumTracks(dec(parent.removePrefix("album:"))).map { trackItem(it, parent) }
        parent == ARTISTS -> library.artists().map {
            node("artist:" + enc(it.name), it.name, plural(it.trackCount, "song"),
                dev.trueform.player.library.Artwork.trackUri(context, it.coverTrackId, 256), MediaMetadata.MEDIA_TYPE_ARTIST)
        }
        parent.startsWith("artist:") -> library.artistTracks(dec(parent.removePrefix("artist:"))).map { trackItem(it, parent) }
        parent == PLAYLISTS -> SmartList.entries.map { node("smart:${it.name}", it.title, type = MediaMetadata.MEDIA_TYPE_PLAYLIST) } +
            library.playlists().map { node("playlist:${it.id}", it.name, plural(it.trackCount, "song"), type = MediaMetadata.MEDIA_TYPE_PLAYLIST) }
        parent.startsWith("smart:") -> runCatching { SmartList.valueOf(parent.removePrefix("smart:")) }.getOrNull()
            ?.let { l -> library.smart(l).map { trackItem(it, parent) } } ?: emptyList()
        parent.startsWith("playlist:") -> parent.removePrefix("playlist:").toLongOrNull()
            ?.let { id -> library.playlistTracks(id).map { trackItem(it, parent) } } ?: emptyList()
        parent == RECENT -> library.smart(SmartList.RECENTLY_ADDED, 50).map { trackItem(it, "smart:RECENTLY_ADDED") }
        else -> emptyList()
    }

    private fun folderNode(f: dev.trueform.player.library.Folder) =
        node("folder:${f.id}", f.name, if (f.subfolderCount > 0) "${plural(f.subfolderCount, "folder")} · ${plural(f.tracksTotal, "song")}" else plural(f.tracksTotal, "song"),
            android.net.Uri.parse("content://${context.packageName}.art/folder/${f.id}?s=256"))

    /** A track id with context → (the context's track ids, the track's index, the queue source). */
    fun resolvePlay(mediaId: String): Triple<List<Long>, Int, QueueSource?>? {
        val tid = trackIdOf(mediaId) ?: return null
        val ctx = mediaId.substringAfter("@", "")
        val (ids, source) = when {
            ctx.startsWith("folder:") -> {
                val fid = ctx.removePrefix("folder:").toLong()
                library.tracksUnder(fid, recursive = false) to QueueSource.Folder(fid, false, fid)
            }
            ctx.startsWith("album:") -> library.albumTracks(dec(ctx.removePrefix("album:"))).map { it.id } to QueueSource.Album(dec(ctx.removePrefix("album:")))
            ctx.startsWith("artist:") -> library.artistTracks(dec(ctx.removePrefix("artist:"))).map { it.id } to QueueSource.Artist(dec(ctx.removePrefix("artist:")))
            ctx.startsWith("playlist:") -> library.playlistTracks(ctx.removePrefix("playlist:").toLong()).map { it.id } to QueueSource.Playlist(ctx.removePrefix("playlist:").toLong())
            ctx.startsWith("smart:") -> (runCatching { library.smart(SmartList.valueOf(ctx.removePrefix("smart:"))).map { it.id } }.getOrDefault(emptyList())) to QueueSource.Mixed
            ctx.startsWith("search:") -> (searches[ctx.removePrefix("search:")] ?: listOf(tid)) to QueueSource.Mixed
            else -> listOf(tid) to QueueSource.Mixed
        }
        val list = ids.ifEmpty { listOf(tid) }
        return Triple(list, list.indexOf(tid).coerceAtLeast(0), source)
    }

    /**
     * "Play …" in words (Assistant, a car, a launcher shortcut): the playlist, artist, song, album or folder whose name comes
     * closest, else the songs a search finds; null for nothing. A song plays with its folder as the queue, as "Open with" does.
     */
    fun resolveWords(words: String): Triple<List<Long>, Int, QueueSource?>? {
        fun all(ids: List<Long>, source: QueueSource) = if (ids.isEmpty()) null else Triple(ids, 0, source)
        val phrase = SearchIndex.fold(words)
        val name = phrase.substringBefore(" by ")   // "hey jude by the beatles"
        fun rank(n: String) = SearchIndex.fold(n).let { f -> minOf(SearchIndex.rank(f, phrase, phrase.split(' ')), SearchIndex.rank(f, name, name.split(' '))) }
        val lists = SmartList.entries.map { it.title to { all(library.smart(it).map { t -> t.id }, QueueSource.Mixed) } } +
            library.playlists().map { p -> p.name to { all(library.playlistTracks(p.id).map { it.id }, QueueSource.Playlist(p.id)) } }
        val found = sequenceOf(words, "$name ${phrase.substringAfter(" by ", "")}", name).map(library::search)
            .firstOrNull { !it.isEmpty } ?: library.search("")
        val best = lists.map { (n, play) -> rank(n) to play } + listOfNotNull(
            found.artists.firstOrNull()?.let { a -> rank(a.name) to { all(library.artistTracks(a.name).map { it.id }, QueueSource.Artist(a.name)) } },
            found.tracks.firstOrNull()?.let { t -> rank(t.displayTitle) to {
                val folder = if (t.folderId > 0) library.tracksUnder(t.folderId, recursive = false) else emptyList()
                if (t.id in folder) Triple(folder, folder.indexOf(t.id), QueueSource.Folder(t.folderId, false, t.folderId)) else all(listOf(t.id), QueueSource.Mixed)
            } },
            found.albums.firstOrNull()?.let { a -> rank(a.title) to { all(library.albumTracks(a.key).map { it.id }, QueueSource.Album(a.key)) } },
            found.folders.firstOrNull()?.let { f -> rank(f.name) to { all(library.tracksUnder(f.id, recursive = true), QueueSource.Folder(f.id, true, f.id)) } },
        )
        return best.filter { it.first < 4 }.sortedBy { it.first }.firstNotNullOfOrNull { it.second() }
            ?: all(found.tracks.map { it.id }, QueueSource.Mixed)
    }

    companion object {
        /** The track of a browse id ("track:<id>@<context>"); null for anything else. */
        fun trackIdOf(mediaId: String): Long? =
            if (mediaId.startsWith("track:")) mediaId.substringAfter("track:").substringBefore("@").toLongOrNull() else null

        const val ROOT = "root"
        const val FOLDERS = "folders"
        const val ALBUMS = "albums"
        const val ARTISTS = "artists"
        const val PLAYLISTS = "playlists"
        const val RECENT = "recent"
        fun enc(s: String): String = Base64.encodeToString(s.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        fun dec(s: String): String = runCatching { String(Base64.decode(s, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)) }.getOrDefault("")
    }
}
