package dev.trueform.player.library

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.abs

/**
 * What the owner did with the library, which no scan can bring back: playlists, thumbs up and play counts
 * (docs/plan/03-library-scanner.md T8). The scanner leaves it here when a song's file goes ([drop]) and hands it back when
 * the song returns ([giveBack]). A copy of all of it is one small file that Android's backup takes to a new phone ([save],
 * [restoreIfNew]); Settings' Export and Import carry the same by hand.
 */
class UserData(private val library: LibraryRepo, private val file: File) {
    private val db = library.db

    /** A song as a copy knows it: its file, what its tags say, and what the owner did with it. */
    data class Song(val path: String, val size: Long, val title: String, val artist: String, val durationMs: Long,
                    val plays: Int = 0, val lastPlayed: Long = 0, val thumbsUpAt: Long = 0, val id: Long = 0)
    data class Playlist(val name: String, val createdAt: Long, val paths: List<String>)

    private fun song(c: Cursor) = Song(c.getString(0), c.getLong(1), c.getString(2), c.getString(3), c.getLong(4),
        c.getInt(5), c.getLong(6), c.getLong(7), c.getLong(8))

    private fun kept(): List<Song> = db.query("SELECT $COLUMNS, rowid FROM kept_songs", map = ::song)

    /** Songs new in the library ([paths]; null: any song) get what was kept for them. Answers how many did. */
    fun giveBack(paths: Set<String>? = null): Int {
        if (paths?.isEmpty() == true) return 0
        val kept = kept()
        if (kept.isEmpty()) return 0
        val songs = db.query("SELECT $COLUMNS, id FROM tracks", map = ::song).filter { paths == null || it.path in paths }
        val found = match(kept, songs)
        if (found.isEmpty()) return 0
        db.tx {
            for ((k, t) in found) {
                execSQL("""UPDATE tracks SET play_count = MAX(play_count, ?), last_played = MAX(last_played, ?),
                    thumbs_up_at = CASE WHEN thumbs_up_at > 0 THEN thumbs_up_at ELSE ? END WHERE id = ?""",
                    arrayOf<Any>(k.plays, k.lastPlayed, k.thumbsUpAt, t.id))
                execSQL("""UPDATE playlist_entries SET track_id = ?, path = ? WHERE path = ?
                    AND (track_id IS NULL OR track_id NOT IN (SELECT id FROM tracks))""", arrayOf<Any>(t.id, t.path, k.path))
                execSQL("DELETE FROM kept_songs WHERE rowid = ?", arrayOf<Any>(k.id))
            }
        }
        db.changed(Db.Group.TRACKS, Db.Group.PLAYLISTS)
        Log.i(TAG, "given back to ${found.size} songs")
        return found.size
    }

    // --- the copy ----------------------------------------------------------------------------------------------------

    fun export(): JSONObject {
        val songs = db.query("SELECT $COLUMNS, id FROM tracks WHERE $USED", map = ::song) + kept()
        val paths = db.query("SELECT playlist_id, path FROM playlist_entries ORDER BY playlist_id, position") { it.getLong(0) to it.getString(1) }
            .groupBy({ it.first }, { it.second })
        val lists = db.query("SELECT id, name, created_at FROM playlists ORDER BY id") {
            Playlist(it.getString(1), it.getLong(2), paths[it.getLong(0)].orEmpty())
        }
        return toJson(songs, lists)
    }

    /**
     * Adds a copy to what is here, taking nothing away: a playlist of the same name gets the songs it lacks, a song keeps
     * the higher play count. Songs that are not on the phone wait until they are. Answers how many playlists, and how many
     * songs with a thumbs up or plays.
     */
    fun import(o: JSONObject): Pair<Int, Int> {
        val (songs, lists) = fromJson(o)
        db.tx {
            for (s in songs) insertWithOnConflict("kept_songs", null, Db.values("path" to s.path, "size" to s.size, "title" to s.title,
                "artist" to s.artist, "duration_ms" to s.durationMs, "play_count" to s.plays, "last_played" to s.lastPlayed,
                "thumbs_up_at" to s.thumbsUpAt), SQLiteDatabase.CONFLICT_REPLACE)
            for (p in lists) {
                val old = db.long("SELECT id FROM playlists WHERE name = ?", p.name)
                val id = old ?: insert("playlists", null, Db.values("name" to p.name, "created_at" to p.createdAt))
                val there = if (old == null) emptySet() else
                    db.query("SELECT path FROM playlist_entries WHERE playlist_id = ?", id) { it.getString(0) }.toSet()
                var at = (db.long("SELECT MAX(position) FROM playlist_entries WHERE playlist_id = ?", id) ?: -1L) + 1
                for (path in p.paths) if (path !in there)
                    insert("playlist_entries", null, Db.values("playlist_id" to id, "position" to at++, "track_id" to null, "path" to path))
            }
        }
        library.relinkPlaylists()
        giveBack()
        db.changed(Db.Group.PLAYLISTS)
        return lists.size to songs.count { it.plays > 0 || it.thumbsUpAt > 0 }
    }

    /** The copy for Android's backup, written when something changed; never an empty one over one that holds something. */
    @Synchronized
    fun save() {
        val o = export()
        if (o.getJSONArray("songs").length() == 0 && o.getJSONArray("playlists").length() == 0) return
        val text = o.toString()
        if (file.exists() && file.readText() == text) return
        val tmp = File(file.path + ".tmp")
        tmp.writeText(text)
        tmp.renameTo(file)
    }

    /** A new, empty library (the app's first start on this phone, or a damaged database) takes the copy in. */
    fun restoreIfNew() {
        if (!file.exists()) return
        if (db.long("SELECT (SELECT COUNT(*) FROM tracks) + (SELECT COUNT(*) FROM playlists) + (SELECT COUNT(*) FROM kept_songs)") != 0L) return
        runCatching { import(JSONObject(file.readText())) }
            .onSuccess { (lists, songs) -> Log.i(TAG, "restored $lists playlists, $songs songs") }
            .onFailure { Log.w(TAG, "the copy could not be read", it) }
    }

    companion object {
        private const val TAG = "TFKEEP"
        private const val COLUMNS = "path, size, title, artist, duration_ms, play_count, last_played, thumbs_up_at"
        /** Songs with something to keep: played, rated, or in a playlist. */
        private const val USED = "(play_count > 0 OR thumbs_up_at > 0 OR id IN (SELECT track_id FROM playlist_entries))"

        const val TABLE = "CREATE TABLE kept_songs(path TEXT PRIMARY KEY, size INTEGER NOT NULL, title TEXT NOT NULL, " +
            "artist TEXT NOT NULL, duration_ms INTEGER NOT NULL, play_count INTEGER NOT NULL, last_played INTEGER NOT NULL, " +
            "thumbs_up_at INTEGER NOT NULL)"

        /** Songs leave the library (in the caller's transaction): rows and waveforms go, what the owner did with them stays. */
        fun drop(db: SQLiteDatabase, ids: Collection<Long>) {
            for (some in ids.chunked(500)) {
                val which = "id IN (${some.joinToString(",")})"
                db.execSQL("INSERT OR REPLACE INTO kept_songs($COLUMNS) SELECT $COLUMNS FROM tracks WHERE $which AND $USED")
                db.execSQL("DELETE FROM waveforms WHERE track_id IN (${some.joinToString(",")})")
                db.execSQL("DELETE FROM tracks WHERE $which")
            }
        }

        /**
         * Which of [songs] each kept one is now: the same path; else the same file name and size (moved); else the same
         * title and artist within 2 s of the length (renamed, converted). Each song once.
         */
        fun match(kept: List<Song>, songs: List<Song>): List<Pair<Song, Song>> {
            val out = ArrayList<Pair<Song, Song>>()
            val taken = HashSet<String>()
            fun pass(rest: List<Song>, key: (Song) -> Any?, same: (Song, Song) -> Boolean = { _, _ -> true }): List<Song> {
                val by = songs.filter { it.path !in taken }.groupBy(key)
                return rest.filter { k ->
                    val t = key(k)?.let { by[it] }?.firstOrNull { it.path !in taken && same(k, it) } ?: return@filter true
                    taken += t.path
                    out += k to t
                    false
                }
            }
            var rest = pass(kept, { it.path })
            rest = pass(rest, { it.path.substringAfterLast('/') to it.size })
            pass(rest, { if (it.title.isBlank()) null else SearchIndex.fold(it.title) to SearchIndex.fold(it.artist) }) { a, b ->
                abs(a.durationMs - b.durationMs) <= 2000
            }
            return out
        }

        fun toJson(songs: List<Song>, lists: List<Playlist>): JSONObject = JSONObject()
            .put("songs", JSONArray(songs.map { s ->
                JSONObject().put("path", s.path).put("size", s.size).put("title", s.title).put("artist", s.artist).put("ms", s.durationMs)
                    .put("plays", s.plays).put("last", s.lastPlayed).put("up", s.thumbsUpAt)
            }))
            .put("playlists", JSONArray(lists.map { p ->
                JSONObject().put("name", p.name).put("created", p.createdAt).put("songs", JSONArray(p.paths))
            }))

        fun fromJson(o: JSONObject): Pair<List<Song>, List<Playlist>> {
            fun list(key: String) = o.optJSONArray(key)?.let { a -> List(a.length()) { a.getJSONObject(it) } }.orEmpty()
            return list("songs").map { s ->
                Song(s.getString("path"), s.optLong("size"), s.optString("title"), s.optString("artist"), s.optLong("ms"),
                    s.optInt("plays"), s.optLong("last"), s.optLong("up"))
            } to list("playlists").map { p ->
                val a = p.getJSONArray("songs")
                Playlist(p.getString("name"), p.optLong("created"), List(a.length()) { a.getString(it) })
            }
        }
    }
}
