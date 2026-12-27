package dev.trueform.player.library

import dev.trueform.player.settings.AlbumSort
import dev.trueform.player.settings.FolderSort
import dev.trueform.player.settings.ReplayGainMode
import dev.trueform.player.settings.S
import dev.trueform.player.settings.Setting
import dev.trueform.player.settings.Settings
import dev.trueform.player.settings.SongSort
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import java.lang.ref.SoftReference
import kotlin.math.pow

/** Queries over the library (docs/plan/03-library-scanner.md T4). Flows re-run when their tables change. */
class LibraryRepo(val db: Db, private val settings: Settings) {

    private fun <T> watch(vararg groups: Db.Group, sort: Setting<*> = S.folderSort, query: () -> T): Flow<T> {
        // How its list is sorted is the one setting a query reads: every other write (a search, a pause, a toggle) re-ran
        // every open list's query
        val flows = groups.map { db.changes(it) } + settings.flow(sort).map { 0L }
        return combine(flows) { it.sum() }.map { query() }.flowOn(Dispatchers.IO)
    }

    // --- tracks ----------------------------------------------------------------------------------------------------

    fun track(id: Long): Track? =
        db.query("SELECT ${Db.TRACK_COLUMNS} FROM tracks WHERE id = ?", id, map = Db::track).firstOrNull()

    fun tracks(ids: Collection<Long>): Map<Long, Track> {
        if (ids.isEmpty()) return emptyMap()
        val out = HashMap<Long, Track>(ids.size)
        for (chunk in ids.distinct().chunked(500)) {
            db.query("SELECT ${Db.TRACK_COLUMNS} FROM tracks WHERE id IN (${chunk.joinToString(",")})", map = Db::track)
                .forEach { out[it.id] = it }
        }
        return out
    }

    /** What the queue shows of a song. */
    class Line(val title: String, val artist: String, val durationMs: Long)

    /** Title, artist and length of songs, in one light query: for a queue of any length. */
    fun lines(ids: Set<Long>): Map<Long, Line> {
        val out = HashMap<Long, Line>(ids.size * 2)
        val some = if (ids.size > 500) "" else " WHERE id IN (${ids.joinToString(",")})"
        db.query("SELECT id, title, file_name, artist, album_artist, duration_ms FROM tracks$some") { c ->
            val id = c.getLong(0)
            if (id in ids) out[id] = Line(c.getString(1).ifBlank { c.getString(2).substringBeforeLast('.') }, c.getString(3).ifBlank { c.getString(4) }, c.getLong(5))
        }
        return out
    }

    /** Which of [ids] the library has. */
    fun existing(ids: Set<Long>): Set<Long> =
        if (ids.size > 500) db.query("SELECT id FROM tracks") { it.getLong(0) }.filterTo(HashSet()) { it in ids }
        else db.query("SELECT id FROM tracks WHERE id IN (${ids.joinToString(",")})") { it.getLong(0) }.toSet()

    fun trackByPath(path: String): Track? =
        db.query("SELECT ${Db.TRACK_COLUMNS} FROM tracks WHERE path = ?", path, map = Db::track).firstOrNull()

    fun trackFlow(id: Long): Flow<Track?> = watch(Db.Group.TRACKS) { track(id) }

    fun folderTrackSort(tracks: List<Track>): List<Track> = when (settings[S.folderSort]) {
        FolderSort.FILE_NAME -> tracks.sortedWith { a, b -> NaturalOrder.compare(a.fileName, b.fileName) }
        FolderSort.TRACK_NUMBER -> tracks.sortedWith(compareBy<Track>({ it.discNo }, { it.trackNo }).thenComparator { a, b -> NaturalOrder.compare(a.fileName, b.fileName) })
        FolderSort.TITLE -> tracks.sortedWith { a, b -> NaturalOrder.compare(a.displayTitle, b.displayTitle) }
    }

    // --- folders ---------------------------------------------------------------------------------------------------

    fun folder(id: Long): Folder? =
        db.query("SELECT ${Db.FOLDER_COLUMNS} FROM folders WHERE id = ?", id, map = Db::folder).firstOrNull()

    fun roots(): List<Folder> =
        db.query("SELECT ${Db.FOLDER_COLUMNS} FROM folders WHERE parent_id IS NULL AND tracks_total > 0", map = Db::folder)
            .sortedWith { a, b -> NaturalOrder.compare(a.name, b.name) }

    fun rootsFlow(): Flow<List<Folder>> = watch(Db.Group.FOLDERS) { roots() }

    fun children(folderId: Long?): FolderChildren {
        if (folderId == null) return FolderChildren(null, roots(), emptyList())
        val f = folder(folderId)
        val subs = db.query("SELECT ${Db.FOLDER_COLUMNS} FROM folders WHERE parent_id = ? AND tracks_total > 0", folderId, map = Db::folder)
            .sortedWith { a, b -> NaturalOrder.compare(a.name, b.name) }
        val tracks = folderTrackSort(db.query("SELECT ${Db.TRACK_COLUMNS} FROM tracks WHERE folder_id = ?", folderId, map = Db::track))
        return FolderChildren(f, subs, tracks)
    }

    fun childrenFlow(folderId: Long?): Flow<FolderChildren> = watch(Db.Group.FOLDERS, Db.Group.TRACKS) { children(folderId) }

    /** The folder and its ancestors, root first (breadcrumbs). */
    fun ancestry(folderId: Long): List<Folder> {
        val out = ArrayList<Folder>()
        var f = folder(folderId)
        while (f != null) {
            out += f
            f = f.parentId?.let { folder(it) }
        }
        return out.reversed()
    }

    /** Track ids in library order: the folder's own tracks, then its subfolders depth-first. */
    fun tracksUnder(folderId: Long, recursive: Boolean): List<Long> {
        if (!recursive) return folderTrackSort(db.query("SELECT ${Db.TRACK_COLUMNS} FROM tracks WHERE folder_id = ?", folderId, map = Db::track)).map { it.id }
        val f = folder(folderId) ?: return emptyList()
        return inLibraryOrder(f.dfsOrder.toLong(), subtreeEnd(f) ?: Long.MAX_VALUE)
    }

    /** Where [f]'s subtree ends in library order: the next folder no deeper than it; null at the end of the library. */
    private fun subtreeEnd(f: Folder): Long? =
        db.long("SELECT MIN(dfs_order) FROM folders WHERE dfs_order > ? AND depth <= ?", f.dfsOrder, f.depth)

    /**
     * The tracks of the folders from library position [from] until [until], in library order: one query, where a folder
     * at a time took three per folder (a whole music folder, recursively, is thousands of folders).
     */
    private fun inLibraryOrder(from: Long, until: Long): List<Long> =
        db.query("SELECT $TRACK_COLUMNS_T, f.dfs_order FROM tracks t JOIN folders f ON f.id = t.folder_id " +
            "WHERE f.dfs_order >= ? AND f.dfs_order < ? ORDER BY f.dfs_order", from, until) { Db.track(it) to it.getLong(it.columnCount - 1) }
            .groupBy({ it.second }, { it.first }).values.flatMap { folderTrackSort(it) }.map { it.id }

    /**
     * The next folder in library order that has tracks of its own, after [folder] (after its whole subtree when the
     * queue took it [recursive]ly), or null at the end of the library.
     */
    fun nextFolderAfter(folder: Folder, recursive: Boolean): Folder? {
        val from = if (recursive) subtreeEnd(folder) ?: return null else folder.dfsOrder + 1L
        return db.query("SELECT ${Db.FOLDER_COLUMNS} FROM folders WHERE dfs_order >= ? AND tracks_direct > 0 ORDER BY dfs_order LIMIT 1",
            from, map = Db::folder).firstOrNull()
    }

    /** Every track in library order (folders depth-first, each folder's tracks in the folder sort). */
    fun libraryOrder(): List<Long> = inLibraryOrder(0, Long.MAX_VALUE)

    // --- albums, artists, songs ------------------------------------------------------------------------------------

    private val albumKeySql = "album || char(31) || CASE WHEN album_artist != '' THEN album_artist ELSE 'f:' || folder_id END"

    fun albums(sort: AlbumSort = AlbumSort.TITLE): List<Album> {
        class Part(val album: Album, val owner: String)
        // a row for each artist on an album: who it is by is counted where no album artist tag says it
        val parts = db.query(
            """SELECT $albumKeySql AS k, album, artist, MAX(year), COUNT(*), SUM(duration_ms), MIN(tracks.id), MIN(folders.name),
               MAX(date_added), album_artist
               FROM tracks LEFT JOIN folders ON folders.id = tracks.folder_id WHERE album != '' GROUP BY k, artist""") {
            Part(Album(it.getString(0), it.getString(1), it.getString(2), it.getInt(3), it.getInt(4), it.getLong(5), it.getLong(6),
                it.getString(7) ?: "", it.getLong(8)), it.getString(9))
        }
        return parts.groupBy { it.album.key }.values.map { same ->
            val all = same.map { it.album }
            all.first().copy(artist = same.first().owner.ifEmpty { albumArtist(all.map { it.artist to it.trackCount }) },
                year = all.maxOf { it.year }, trackCount = all.sumOf { it.trackCount }, durationMs = all.sumOf { it.durationMs },
                coverTrackId = all.minOf { it.coverTrackId }, folder = all.map { it.folder }.filter { it.isNotEmpty() }.minOrNull() ?: "",
                addedAt = all.maxOf { it.addedAt })
        }.sortedWith(albumOrder(sort))
    }

    fun albumsFlow(): Flow<List<Album>> = watch(Db.Group.TRACKS, sort = S.albumSort) { albums(settings[S.albumSort]) }

    fun albumTracks(key: String): List<Track> =   // the album's name first: it has an index, the key has none
        db.query("SELECT ${Db.TRACK_COLUMNS} FROM tracks WHERE album = ? AND $albumKeySql = ?", key.substringBefore('\u001f'), key, map = Db::track)
            .sortedWith(compareBy<Track>({ it.discNo }, { it.trackNo }).thenComparator { a, b -> NaturalOrder.compare(a.fileName, b.fileName) })

    fun albumTracksFlow(key: String): Flow<List<Track>> = watch(Db.Group.TRACKS) { albumTracks(key) }

    /** The key of a song's album, as [albumKeySql] makes it. */
    fun albumKey(t: Track): String = t.album + '\u001f' + t.albumArtist.ifEmpty { "f:${t.folderId}" }

    fun artists(): List<Artist> = db.query(
        """SELECT CASE WHEN album_artist != '' THEN album_artist ELSE artist END AS a, COUNT(DISTINCT album), COUNT(*), MIN(id)
           FROM tracks WHERE a != '' GROUP BY a""") {
        Artist(it.getString(0), it.getInt(1), it.getInt(2), it.getLong(3))
    }.sortedWith { a, b -> NaturalOrder.compare(a.name, b.name) }

    fun artistsFlow(): Flow<List<Artist>> = watch(Db.Group.TRACKS) { artists() }

    fun artistTracks(name: String): List<Track> =
        db.query("SELECT ${Db.TRACK_COLUMNS} FROM tracks WHERE (CASE WHEN album_artist != '' THEN album_artist ELSE artist END) = ?",
            name, map = Db::track)
            .sortedWith(compareBy<Track>({ it.album.lowercase() }, { it.discNo }, { it.trackNo }).thenComparator { a, b -> NaturalOrder.compare(a.fileName, b.fileName) })

    fun artistTracksFlow(name: String): Flow<List<Track>> = watch(Db.Group.TRACKS) { artistTracks(name) }

    fun allTracks(sort: SongSort = SongSort.TITLE): List<Track> =
        db.query("SELECT ${Db.TRACK_COLUMNS} FROM tracks", map = Db::track).sortedWith(songOrder(sort))

    fun allTracksFlow(): Flow<List<Track>> = watch(Db.Group.TRACKS, sort = S.songSort) { allTracks(settings[S.songSort]) }

    fun trackCount(): Int = db.long("SELECT COUNT(*) FROM tracks")?.toInt() ?: 0

    fun smart(list: SmartList, limit: Int = 200): List<Track> = when (list) {
        // all of them, newest first: each one was given by hand
        SmartList.THUMBS_UP -> db.query("SELECT ${Db.TRACK_COLUMNS} FROM tracks WHERE thumbs_up_at > 0 ORDER BY thumbs_up_at DESC", map = Db::track)
        SmartList.RECENTLY_ADDED -> db.query("SELECT ${Db.TRACK_COLUMNS} FROM tracks ORDER BY date_added DESC, id DESC LIMIT ?", limit, map = Db::track)
        SmartList.MOST_PLAYED -> db.query("SELECT ${Db.TRACK_COLUMNS} FROM tracks WHERE play_count > 0 ORDER BY play_count DESC, last_played DESC LIMIT ?", limit, map = Db::track)
        SmartList.RECENTLY_PLAYED -> db.query("SELECT ${Db.TRACK_COLUMNS} FROM tracks WHERE last_played > 0 ORDER BY last_played DESC LIMIT ?", limit, map = Db::track)
    }

    /**
     * A smart list for its page, following the library. Most played and Recently played keep their order while the page is open
     * (every song played would move the rows under the finger): their songs are read again, and those gone leave.
     */
    fun smartFlow(list: SmartList): Flow<List<Track>> {
        if (list == SmartList.THUMBS_UP || list == SmartList.RECENTLY_ADDED) return watch(Db.Group.TRACKS) { smart(list) }
        var shown = emptyList<Long>()
        return watch(Db.Group.TRACKS) {
            if (shown.isEmpty()) smart(list).also { s -> shown = s.map { it.id } } else tracks(shown).let { now -> shown.mapNotNull { now[it] } }
        }
    }

    // --- search ----------------------------------------------------------------------------------------------------

    data class SearchResult(val tracks: List<Track>, val albums: List<Album>, val artists: List<Artist>, val folders: List<Folder>) {
        val isEmpty get() = tracks.isEmpty() && albums.isEmpty() && artists.isEmpty() && folders.isEmpty()
    }

    /** [search] again when the library changes: a song deleted from the results leaves them. */
    fun searchFlow(text: String): Flow<SearchResult> = watch(Db.Group.TRACKS, Db.Group.FOLDERS) { search(text) }

    fun search(text: String): SearchResult = searchIndex().search(text)

    /** The last index and the state of the library it was made from; let go when memory runs short. */
    private var searched: Pair<Long, SoftReference<SearchIndex>>? = null

    /** Made once per state of the library, not at every letter typed. */
    @Synchronized
    private fun searchIndex(): SearchIndex {
        val state = db.changes(Db.Group.TRACKS).value + db.changes(Db.Group.FOLDERS).value
        searched?.let { (made, ref) -> if (made == state) ref.get()?.let { return it } }
        val index = SearchIndex(db.query("SELECT ${Db.TRACK_COLUMNS} FROM tracks", map = Db::track), albums(), artists(),
            db.query("SELECT ${Db.FOLDER_COLUMNS} FROM folders WHERE tracks_total > 0", map = Db::folder))
        searched = state to SoftReference(index)
        return index
    }

    // --- playback info ---------------------------------------------------------------------------------------------

    /** Known length and ReplayGain gain for the data source; called off the main thread (M6 T7). */
    fun playInfo(path: String): TrackPlayInfo = playInfo(trackByPath(path))

    fun playInfo(t: Track?) = TrackPlayInfo(t?.id, t?.exactFrames, t?.sampleRate ?: 0, gainFor(t))

    fun gainFor(t: Track?): Float {
        val mode = settings[S.replayGain]
        if (mode == ReplayGainMode.OFF) return 1f
        val (gain, peak) = when {
            t == null -> null to null
            mode == ReplayGainMode.ALBUM && t.rgAlbumGain != null -> t.rgAlbumGain to t.rgAlbumPeak
            t.rgTrackGain != null -> t.rgTrackGain to t.rgTrackPeak
            else -> null to null
        }
        var lin = if (gain == null) 10.0.pow(settings[S.untaggedPreamp] / 20.0)
        else 10.0.pow((gain + settings[S.replayGainPreamp]) / 20.0)
        if (gain != null && peak != null && peak > 0f && settings[S.replayGainNoClip]) lin = minOf(lin, 1.0 / peak)
        return lin.toFloat()
    }

    // --- writes from playback and analysis -------------------------------------------------------------------------

    fun setExactFrames(trackId: Long, frames: Long) {
        db.writableDatabase.update("tracks", Db.values("exact_frames" to frames), "id = ?", arrayOf(trackId.toString()))
    }

    fun setArtHash(trackId: Long, hash: String) {
        db.writableDatabase.update("tracks", Db.values("art_hash" to hash), "id = ?", arrayOf(trackId.toString()))
    }

    /**
     * Music sync renames a file (docs/plan/12-sync.md 6.2, move): its row follows first, so play counts, playlists and the
     * waveform stay with it even when the file name changes. The next scan files it under its new folder.
     */
    fun moveTrack(from: String, to: String) {
        val n = db.writableDatabase.update("tracks", Db.values("path" to to, "file_name" to to.substringAfterLast('/')), "path = ?", arrayOf(from))
        if (n > 0) db.changed(Db.Group.TRACKS, Db.Group.CONTENT)
    }

    /**
     * Music sync replaced a file with the PC's newer copy: its tags, artwork and waveform are read again at the next scan.
     * The copy keeps the PC's file date, and an edit made with the date kept often keeps the size too, so the scanner's
     * size-and-date check alone would keep the old tags.
     */
    fun contentChanged(path: String) {
        val n = db.tx {
            delete("waveforms", "track_id IN (SELECT id FROM tracks WHERE path = ?)", arrayOf(path))
            update("tracks", Db.values("meta_state" to 0, "exact_frames" to null, "art_hash" to null), "path = ?", arrayOf(path))
        }
        if (n > 0) db.changed(Db.Group.TRACKS, Db.Group.CONTENT)   // a new file has no row yet: the scan adds it
    }

    /** A folder's picture changed: those held in memory are out of date (AppGraph points it at the artwork). */
    @Volatile var onArtChanged: (() -> Unit)? = null

    /** A folder's picture changed (music sync added or replaced it): its tracks look their artwork up again. */
    fun forgetArt(dir: String) {
        val n = db.writableDatabase.update("tracks", Db.values("art_hash" to null), "path LIKE ? ESCAPE '\\' AND path NOT LIKE ? ESCAPE '\\'",
            arrayOf("${like(dir)}/%", "${like(dir)}/%/%"))
        if (n > 0) { onArtChanged?.invoke(); db.changed(Db.Group.TRACKS) }
    }

    private fun like(s: String) = s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    fun countPlay(trackId: Long) {
        db.writableDatabase.execSQL("UPDATE tracks SET play_count = play_count + 1, last_played = ? WHERE id = ?",
            arrayOf<Any>(System.currentTimeMillis(), trackId))
        db.changed(Db.Group.TRACKS)
    }

    fun thumbsUpFlow(trackId: Long): Flow<Boolean> =
        watch(Db.Group.TRACKS) { (db.long("SELECT thumbs_up_at FROM tracks WHERE id = ?", trackId) ?: 0L) > 0 }

    /** The songs with a thumbs up, for the queue (its tracks are cached; the library lists re-read theirs). */
    fun thumbsUpIdsFlow(): Flow<Set<Long>> =
        watch(Db.Group.TRACKS) { db.query("SELECT id FROM tracks WHERE thumbs_up_at > 0") { it.getLong(0) }.toSet() }

    /** A toggle in SQL: two quick taps cancel out in whatever order their writes run. */
    fun toggleThumbsUp(trackId: Long) {
        db.writableDatabase.execSQL("UPDATE tracks SET thumbs_up_at = CASE WHEN thumbs_up_at > 0 THEN 0 ELSE ? END WHERE id = ?",
            arrayOf<Any>(System.currentTimeMillis(), trackId))
        db.changed(Db.Group.TRACKS, Db.Group.PLAYLISTS)   // PLAYLISTS: an open Thumbs up list follows
    }

    // --- scan roots ------------------------------------------------------------------------------------------------

    data class Root(val path: String, val included: Boolean)

    fun scanRoots(): List<Root> = db.query("SELECT path, included FROM scan_roots") { Root(it.getString(0), it.getInt(1) != 0) }

    fun setScanRoots(roots: List<Root>) {
        db.tx {
            delete("scan_roots", null, null)
            for (r in roots) insert("scan_roots", null, Db.values("path" to r.path.trimEnd('/'), "included" to r.included))
        }
    }

    fun isIncluded(path: String, roots: List<Root> = scanRoots()): Boolean = included(path, roots)

    companion object {
        /** [Db.TRACK_COLUMNS] for a query joining tracks (as t) with folders, whose columns share some of their names. */
        private val TRACK_COLUMNS_T = Db.TRACK_COLUMNS.split(", ").joinToString { "t.$it" }

        /** By a name in natural order; those without one last. */
        private fun <T> byName(name: (T) -> String): Comparator<T> = Comparator { a, b ->
            val x = name(a)
            val y = name(b)
            if (x == y) 0 else if (x.isBlank() || y.isBlank()) x.isBlank().compareTo(y.isBlank()) else NaturalOrder.compare(x, y)
        }

        /** The Songs tab's order: an artist's songs by album, an album's as on the record. */
        fun songOrder(sort: SongSort): Comparator<Track> {
            val title = byName<Track> { it.displayTitle }
            // two albums of one name apart, as [albumKey] tells them apart; one in a folder per disc stays whole
            val record = byName<Track> { it.album }.thenBy { t -> t.albumArtist.ifEmpty { "f:${t.folderId}" } }.thenBy { it.discNo }.thenBy { it.trackNo }.then(title)
            return when (sort) {
                SongSort.TITLE -> title
                SongSort.ARTIST -> byName<Track> { it.displayArtist }.then(record)
                SongSort.ALBUM -> record
                SongSort.ADDED -> compareByDescending<Track> { it.dateAdded }.thenByDescending { it.id }
            }
        }

        fun albumOrder(sort: AlbumSort): Comparator<Album> {
            val title = byName<Album> { it.title }
            return when (sort) {
                AlbumSort.TITLE -> title
                AlbumSort.ARTIST -> byName<Album> { it.artist }.then(title)
                AlbumSort.YEAR -> compareByDescending<Album> { it.year }.then(title)   // none is 0: last
                AlbumSort.ADDED -> compareByDescending<Album> { it.addedAt }.then(title)
            }
        }

        /**
         * What lies at each place once the songs of [now] (null: its file is missing) are in the order [wanted]: places in [now].
         * The missing ones, and what [wanted] does not name, stay where they are.
         */
        fun reordered(now: List<Long?>, wanted: List<Long>): List<Int> {
            val places = HashMap<Long, ArrayDeque<Int>>()
            now.forEachIndexed { i, id -> if (id != null) places.getOrPut(id) { ArrayDeque() }.addLast(i) }
            val order = wanted.mapNotNull { places[it]?.removeFirstOrNull() }
            val moving = order.toSet()
            val next = order.iterator()
            return now.indices.map { if (it in moving) next.next() else it }
        }

        const val VARIOUS = "Various artists"

        /**
         * Who an album without an album artist tag is by: the artist of more than half of the songs that name one, else
         * several. [songs]: each artist and how many of the songs are theirs. Two spellings of a name are one artist.
         */
        fun albumArtist(songs: List<Pair<String, Int>>): String {
            val named = songs.filter { it.first.isNotBlank() }.groupBy { it.first.lowercase() }.values
            val most = named.maxByOrNull { same -> same.sumOf { it.second } } ?: return ""
            return if (most.sumOf { it.second } * 2 > named.sumOf { same -> same.sumOf { it.second } }) most.maxBy { it.second }.first else VARIOUS
        }

        /** The same for an album's [tracks], as its page shows it. */
        fun artistOf(tracks: List<Track>): String =
            tracks.first().albumArtist.ifEmpty { albumArtist(tracks.groupingBy { it.artist }.eachCount().toList()) }

        /** Longest matching prefix among the roots decides (docs/plan/03-library-scanner.md T1). */
        fun included(path: String, roots: List<Root>): Boolean {
            var best: Root? = null
            for (r in roots) {
                if ((path == r.path || path.startsWith(r.path + "/")) && (best == null || r.path.length > best.path.length)) best = r
            }
            return best?.included == true
        }
    }

    // --- playlists -------------------------------------------------------------------------------------------------

    // only entries with a song: one whose file was deleted stays (relinked if it comes back) but is not listed or counted
    fun playlists(): List<Playlist> = db.query(
        "SELECT p.id, p.name, (SELECT COUNT(e.track_id) FROM playlist_entries e WHERE e.playlist_id = p.id) FROM playlists p") {
        Playlist(it.getLong(0), it.getString(1), it.getInt(2))
    }.sortedWith { a, b -> NaturalOrder.compare(a.name, b.name) }

    fun playlistsFlow(): Flow<List<Playlist>> = watch(Db.Group.PLAYLISTS, Db.Group.TRACKS) { playlists() }

    /** Null when there is no such playlist (any more). */
    fun playlistName(id: Long): String? = db.query("SELECT name FROM playlists WHERE id = ?", id) { it.getString(0) }.firstOrNull()

    fun playlistNameFlow(id: Long): Flow<String?> = watch(Db.Group.PLAYLISTS) { playlistName(id) }

    private class Entry(val position: Long, val trackId: Long?, val path: String)

    private fun entries(id: Long): List<Entry> =
        db.query("SELECT position, track_id, path FROM playlist_entries WHERE playlist_id = ? ORDER BY position", id) {
            Entry(it.getLong(0), if (it.isNull(1)) null else it.getLong(1), it.getString(2))
        }

    /** The song of each entry; null where its file is missing. */
    private fun songs(entries: List<Entry>): List<Track?> {
        val byId = tracks(entries.mapNotNull { it.trackId })
        return entries.map { e -> e.trackId?.let { byId[it] } ?: trackByPath(e.path) }
    }

    fun playlistTracks(id: Long): List<Track> = songs(entries(id)).filterNotNull()

    fun playlistTracksFlow(id: Long): Flow<List<Track>> = watch(Db.Group.PLAYLISTS, Db.Group.TRACKS) { playlistTracks(id) }

    fun createPlaylist(name: String, trackIds: List<Long> = emptyList()): Long {
        val id = db.writableDatabase.insert("playlists", null, Db.values("name" to name, "created_at" to System.currentTimeMillis()))
        if (trackIds.isNotEmpty()) addToPlaylist(id, trackIds)
        db.changed(Db.Group.PLAYLISTS)
        return id
    }

    fun renamePlaylist(id: Long, name: String) {
        db.writableDatabase.update("playlists", Db.values("name" to name), "id = ?", arrayOf(id.toString()))
        db.changed(Db.Group.PLAYLISTS)
    }

    /** Answers what puts it back as it was (Undo). */
    fun deletePlaylist(id: Long): () -> Unit {
        val row = db.query("SELECT name, created_at FROM playlists WHERE id = ?", id) {
            Db.values("id" to id, "name" to it.getString(0), "created_at" to it.getLong(1))
        }
        val entries = db.query("SELECT position, track_id, path FROM playlist_entries WHERE playlist_id = ?", id) {
            Db.values("playlist_id" to id, "position" to it.getLong(0), "track_id" to if (it.isNull(1)) null else it.getLong(1), "path" to it.getString(2))
        }
        db.tx {
            delete("playlist_entries", "playlist_id = ?", arrayOf(id.toString()))
            delete("playlists", "id = ?", arrayOf(id.toString()))
        }
        db.changed(Db.Group.PLAYLISTS)
        return {
            db.tx {
                for (r in row) insert("playlists", null, r)
                for (e in entries) insert("playlist_entries", null, e)
            }
            db.changed(Db.Group.PLAYLISTS)
        }
    }

    /** Adds the songs the playlist does not hold yet; answers how many those were. */
    fun addToPlaylist(id: Long, trackIds: List<Long>): Int {
        val byId = tracks(trackIds)
        val there = db.query("SELECT track_id FROM playlist_entries WHERE playlist_id = ?", id) { it.getLong(0) }.toSet()
        val add = trackIds.filter { it !in there }.mapNotNull { byId[it] }
        db.tx {
            var pos = (db.long("SELECT MAX(position) FROM playlist_entries WHERE playlist_id = ?", id) ?: -1L) + 1
            for (t in add) insert("playlist_entries", null, Db.values("playlist_id" to id, "position" to pos++, "track_id" to t.id, "path" to t.path))
        }
        db.changed(Db.Group.PLAYLISTS)
        return add.size
    }

    private fun row(playlist: Long, position: Long, e: Entry) =
        Db.values("playlist_id" to playlist, "position" to position, "track_id" to e.trackId, "path" to e.path)

    /**
     * Puts a playlist's songs in the order [trackIds] (as listed: a song that is in it twice is there twice). Songs whose files are
     * missing are not listed and keep their places, for the day the files come back.
     */
    fun orderPlaylist(id: Long, trackIds: List<Long>) {
        db.tx {
            val now = entries(id)
            val order = reordered(songs(now).map { it?.id }, trackIds)
            delete("playlist_entries", "playlist_id = ?", arrayOf("$id"))   // two can't share a place meanwhile
            now.forEachIndexed { i, e -> insert("playlist_entries", null, row(id, e.position, now[order[i]])) }
        }
        db.changed(Db.Group.PLAYLISTS)
    }

    /** Takes song [trackId] out of a playlist, the one listed at [at] if it is there twice. Answers what puts it back (Undo). */
    fun removeFromPlaylist(id: Long, trackId: Long, at: Int): () -> Unit {
        val now = entries(id)
        val listed = now.zip(songs(now)).filter { it.second != null }
        val e = (listed.getOrNull(at)?.takeIf { it.second?.id == trackId } ?: listed.firstOrNull { it.second?.id == trackId } ?: return {}).first
        db.writableDatabase.delete("playlist_entries", "playlist_id = ? AND position = ?", arrayOf("$id", "${e.position}"))
        db.changed(Db.Group.PLAYLISTS)
        return {
            if (playlistName(id) != null) db.tx {
                val taken = db.long("SELECT position FROM playlist_entries WHERE playlist_id = ? AND position = ?", id, e.position) != null
                val end = (db.long("SELECT MAX(position) FROM playlist_entries WHERE playlist_id = ?", id) ?: -1L) + 1
                insert("playlist_entries", null, row(id, if (taken) end else e.position, e))
            }
            db.changed(Db.Group.PLAYLISTS)
        }
    }

    /** After a scan: entries whose track id vanished are linked again by path. False when none was. */
    fun relinkPlaylists(): Boolean = db.writableDatabase.compileStatement(
        """UPDATE playlist_entries SET track_id = (SELECT id FROM tracks WHERE tracks.path = playlist_entries.path)
            WHERE track_id NOT IN (SELECT id FROM tracks) OR (track_id IS NULL AND path IN (SELECT path FROM tracks))""").use { it.executeUpdateDelete() > 0 }

    /** A playlist from an M3U file ([M3u.resolve]); answers how many songs it got and how many the library lacks. */
    fun importM3u(name: String, text: String, base: String): Pair<Int, Int> {
        val ids = db.query("SELECT path, id FROM tracks") { it.getString(0) to it.getLong(1) }.toMap()
        val found = M3u.resolve(text, base, ids.keys)
        val songs = found.mapNotNull { ids[it] }
        if (songs.isNotEmpty()) createPlaylist(name, songs)
        return songs.size to found.size - songs.size
    }

    /** The playlist as an M3U8 file's text. */
    fun m3u(id: Long): String = playlistTracks(id).joinToString("", "#EXTM3U\n") { t ->
        "#EXTINF:${t.durationMs / 1000},${listOf(t.displayArtist, t.displayTitle).filter { it.isNotBlank() }.joinToString(" - ")}\n${t.path}\n"
    }
}
