package dev.trueform.player.library

import android.content.Context
import android.os.Environment
import android.os.storage.StorageManager
import android.util.Log
import dev.trueform.player.audio.TrackProbe
import dev.trueform.player.settings.S
import dev.trueform.player.settings.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** A storage volume the user can pick folders on. */
data class Volume(val path: String, val label: String, val primary: Boolean, val mounted: Boolean)

object StorageRoots {
    fun volumes(context: Context): List<Volume> {
        val sm = context.getSystemService(StorageManager::class.java)
        val out = ArrayList<Volume>()
        for (v in sm.storageVolumes) {
            val dir = if (android.os.Build.VERSION.SDK_INT >= 30) v.directory else null
            val path = dir?.absolutePath ?: guessPath(context, v.isPrimary, v.uuid) ?: continue
            out += Volume(path, v.getDescription(context), v.isPrimary, v.state == Environment.MEDIA_MOUNTED)
        }
        return out
    }

    /** API 29: a volume's root from the app's external files dirs (cut at /Android/). */
    private fun guessPath(context: Context, primary: Boolean, uuid: String?): String? {
        if (primary) return Environment.getExternalStorageDirectory().absolutePath
        return context.getExternalFilesDirs(null).filterNotNull().map { it.absolutePath.substringBefore("/Android/") }
            .firstOrNull { uuid != null && it.endsWith(uuid) }
    }

    fun defaultRoot(): String {
        val music = File(Environment.getExternalStorageDirectory(), Environment.DIRECTORY_MUSIC)
        return if (music.isDirectory) music.absolutePath else Environment.getExternalStorageDirectory().absolutePath
    }
}

/**
 * Finds audio files under the chosen folders and keeps the database in step (docs/plan/03-library-scanner.md T3).
 * Phase A walks the folders and makes the library browsable; phase B reads tags with three probes in parallel.
 * Requests are debounced and run one at a time; one asked for in Settings starts at once and reports what it found.
 */
class Scanner(
    private val context: Context,
    private val db: Db,
    private val repo: LibraryRepo,
    private val settings: Settings,
    scope: CoroutineScope,
) {
    enum class Phase { IDLE, WALKING, READING_TAGS }
    data class Progress(val phase: Phase = Phase.IDLE, val found: Int = 0, val probed: Int = 0, val toProbe: Int = 0,
                        val full: Boolean = false) {
        fun text() = if (phase == Phase.WALKING) "Looking for music · $found ${if (found == 1) "file" else "files"}" else "Reading tags $probed / $toProbe"
    }

    /** What one scan found, for Settings and the snackbar. [problem]: the scan could not run, in plain words. */
    data class Summary(val full: Boolean, val at: Long, val added: Int = 0, val changed: Int = 0, val moved: Int = 0,
                       val removed: Int = 0, val tagsRead: Int = 0, val unreadable: Int = 0, val missingFolders: Int = 0,
                       val problem: String? = null) {
        fun text(): String {
            problem?.let { return it }
            fun n(k: Int, one: String) = "%,d %s".format(k, if (k == 1) one else "${one}s")
            val parts = ArrayList<String>()
            if (added > 0) parts += "%,d new".format(added)
            if (changed > 0) parts += "%,d changed".format(changed)
            if (moved > 0) parts += "%,d moved".format(moved)
            if (removed > 0) parts += "%,d removed".format(removed)
            if (full) parts += "tags read again for ${n(tagsRead, "file")}"
            if (unreadable > 0) parts += "${n(unreadable, "file")} couldn't be read"
            if (missingFolders > 0) parts += "${n(missingFolders, "music folder")} not available"
            return parts.joinToString(", ").ifEmpty { "no new, changed or removed files" }.replaceFirstChar { it.uppercase() }
        }

        /** The snackbar's line when a scan asked for in Settings ends. */
        fun message() = if (problem != null) problem else (if (full) "Full rescan done. " else "Rescan done. ") + text()
    }

    private val _progress = MutableStateFlow(Progress())
    val progress: StateFlow<Progress> = _progress
    private val _queued = MutableStateFlow<Boolean?>(null)
    /** A scan asked for in Settings, waiting for the one running now: true full, false quick, null none. */
    val queued: StateFlow<Boolean?> = _queued
    private val _last = MutableStateFlow<Summary?>(null)
    /** The last finished scan, whoever asked for it. */
    val last: StateFlow<Summary?> = _last
    private val _finished = MutableSharedFlow<Summary>(extraBufferCapacity = 2)
    /** Scans asked for in Settings, when they end. */
    val finished: SharedFlow<Summary> = _finished
    /** Tags were read again: pictures held in memory may be out of date (AppGraph points it at the artwork). */
    @Volatile var onReread: (() -> Unit)? = null
    /** Wall-clock milliseconds of the last finished phases, for PROGRESS.md: walk, tags. */
    @Volatile var lastTimings: Pair<Long, Long> = 0L to 0L

    // What was asked for is kept here and only the wake-up goes through the channel: a conflated channel of flags
    // kept the last one only, so a quick scan asked for behind a full one (sync, Android's media observer) dropped it.
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val wantFull = AtomicBoolean(false)
    private val wantAsked = AtomicBoolean(false)
    private val breadcrumbDir = File(context.filesDir, "probing").apply { mkdirs() }

    init {
        scope.launch(Dispatchers.IO) {
            markCrashedProbes()
            for (w in wake) {
                // A burst of requests (an album copied, a sync) makes one scan; one asked for in Settings starts now.
                val until = System.currentTimeMillis() + DEBOUNCE_MS
                while (!wantAsked.get() && System.currentTimeMillis() < until) delay(100)
                wake.tryReceive()
                _queued.value = null
                val full = wantFull.getAndSet(false)
                val asked = wantAsked.getAndSet(false)
                _progress.value = Progress(Phase.WALKING, full = full)
                val summary = try {
                    run(full)
                } catch (t: Throwable) {
                    Log.e(TAG, "scan failed", t)
                    Summary(full, System.currentTimeMillis(), problem = "The scan stopped: ${t.message ?: t.javaClass.simpleName}")
                } finally {
                    _progress.value = Progress()
                }
                _last.value = summary
                if (asked) _finished.tryEmit(summary)
            }
        }
    }

    /** A scan soon; [full] reads every file's tags again; [asked]: from Settings, so it starts now and reports. */
    fun request(full: Boolean = false, asked: Boolean = false) {
        if (full) wantFull.set(true)
        if (asked) {
            wantAsked.set(true)
            _queued.update { (it ?: false) || full }
        }
        wake.trySend(Unit)
    }

    /**
     * Songs deleted inside TrueForm leave the library at once, not seconds later with the next scan (which still
     * follows): the rows at or under [paths] whose files are gone, their waveforms, and folders left empty. Answers their
     * ids, and how many songs there are still on the phone (not deleted, or on a volume that is not there).
     */
    fun forget(paths: List<String>): Pair<List<Long>, Int> {
        data class Row(val id: Long, val path: String, val available: Boolean)
        val rows = paths.flatMap { p ->
            db.query("SELECT id, path, available FROM tracks WHERE path = ? OR path LIKE ? ESCAPE '\\'", p, "${escape(p)}/%") {
                Row(it.getLong(0), it.getString(1), it.getInt(2) != 0)
            }
        }
        val gone = rows.filter { it.available && !File(it.path).exists() }
        if (gone.isNotEmpty()) {
            db.tx {
                for (r in gone) {
                    delete("tracks", "id = ?", arrayOf(r.id.toString()))
                    delete("waveforms", "track_id = ?", arrayOf(r.id.toString()))
                }
            }
            rebuildFolders(repo.scanRoots().filter { it.included && !File(it.path).let { f -> f.isDirectory && f.canRead() } }.map { it.path })
            repo.relinkPlaylists()
            db.changed(Db.Group.TRACKS, Db.Group.FOLDERS, Db.Group.PLAYLISTS)
        }
        return gone.map { it.id } to rows.size - gone.size
    }

    // --- the scan --------------------------------------------------------------------------------------------------

    private data class Found(val path: String, val name: String, val dir: String, val size: Long, val mtime: Long)
    private data class Known(val id: Long, val path: String, val name: String, val size: Long, val mtime: Long, val folderId: Long)

    private suspend fun run(full: Boolean): Summary {
        val roots = repo.scanRoots()
        val t0 = System.currentTimeMillis()
        if (roots.isEmpty()) return Summary(full, t0, problem = "No music folders yet: choose them under Music folders.")

        val included = roots.filter { it.included }
        val readable = included.filter { File(it.path).let { f -> f.isDirectory && f.canRead() } }.map { it.path }
        val unreadable = included.map { it.path } - readable.toSet()

        // Phase A: walk
        val found = HashMap<String, Found>()
        val visited = HashSet<String>()
        for (root in readable) walk(File(root), roots, found, visited)
        _progress.value = Progress(Phase.WALKING, found = found.size, full = full)

        val known = HashMap<String, Known>()
        db.query("SELECT id, path, file_name, size, mtime, folder_id FROM tracks") {
            Known(it.getLong(0), it.getString(1), it.getString(2), it.getLong(3), it.getLong(4), it.getLong(5))
        }.forEach { known[it.path] = it }

        fun underReadable(path: String) = readable.any { path.startsWith("$it/") }
        fun underUnreadable(path: String) = unreadable.any { path.startsWith("$it/") }

        // Files left out as too short stay out while unchanged and still too short: every scan read them again and
        // called them new. The rest of the list is read again (changed, gone, or long enough since the setting went down).
        val minMs = settings[S.minDurationSec] * 1000L
        data class Short(val path: String, val size: Long, val mtime: Long, val durationMs: Long)
        val shorts = db.query("SELECT path, size, mtime, duration_ms FROM short_files") {
            Short(it.getString(0), it.getLong(1), it.getLong(2), it.getLong(3))
        }
        val stale = ArrayList<String>()
        for (s in shorts) {
            val f = found[s.path]
            if (f != null && f.size == s.size && f.mtime == s.mtime && s.durationMs < minMs) found.remove(s.path)
            else if (!underUnreadable(s.path)) stale += s.path
        }
        if (stale.isNotEmpty()) db.tx { for (p in stale) delete("short_files", "path = ?", arrayOf(p)) }

        val added = found.values.filter { it.path !in known }
        val changed = found.values.filter { f -> known[f.path]?.let { it.size != f.size || it.mtime != f.mtime } == true }
        val gone = known.values.filter { it.path !in found && !underUnreadable(it.path) && (underReadable(it.path) || !repo.isIncluded(it.path, roots)) }

        // Moves: same name, size and time at a new path keep their row (play counts, playlists, waveform).
        val goneByKey = gone.groupBy { Triple(it.name, it.size, it.mtime) }.mapValues { it.value.toMutableList() }
        val moves = ArrayList<Pair<Known, Found>>()
        val reallyAdded = ArrayList<Found>()
        for (a in added) {
            val m = goneByKey[Triple(a.name, a.size, a.mtime)]?.removeFirstOrNull()
            if (m != null) moves += m to a else reallyAdded += a
        }
        val movedIds = moves.map { it.first.id }.toSet()
        val reallyGone = gone.filter { it.id !in movedIds }

        // Folders: every directory with a file, and its ancestors up to its top folder.
        val folderIds = upsertFolders(found.values.map { it.dir }.toSet(), roots)
        // Rows whose path was changed for them (music sync renames a file and its row together) join their new folder.
        val misplaced = found.values.mapNotNull { f -> known[f.path]?.takeIf { it.folderId != folderIds.getValue(f.dir) }?.let { it.id to folderIds.getValue(f.dir) } }
        val now = System.currentTimeMillis()
        val ins = db.writableDatabase.compileStatement(
            "INSERT INTO tracks(path, folder_id, file_name, size, mtime, title, date_added) VALUES (?, ?, ?, ?, ?, '', ?)")
        for (chunk in reallyAdded.chunked(200)) db.tx {
            for (f in chunk) {
                ins.clearBindings()
                ins.bindString(1, f.path); ins.bindLong(2, folderIds.getValue(f.dir)); ins.bindString(3, f.name)
                ins.bindLong(4, f.size); ins.bindLong(5, f.mtime); ins.bindLong(6, now)
                ins.executeInsert()
            }
        }
        db.tx {
            for (f in changed) {
                update("tracks", Db.values("size" to f.size, "mtime" to f.mtime, "meta_state" to 0, "exact_frames" to null, "art_hash" to null),
                    "path = ?", arrayOf(f.path))
                known[f.path]?.let { delete("waveforms", "track_id = ?", arrayOf(it.id.toString())) }
            }
            for ((id, folder) in misplaced) update("tracks", Db.values("folder_id" to folder), "id = ?", arrayOf(id.toString()))
            for ((k, f) in moves) update("tracks", Db.values("path" to f.path, "file_name" to f.name, "folder_id" to folderIds.getValue(f.dir)),
                "id = ?", arrayOf(k.id.toString()))
            for (k in reallyGone) {
                delete("tracks", "id = ?", arrayOf(k.id.toString()))
                delete("waveforms", "track_id = ?", arrayOf(k.id.toString()))
            }
            // Volumes that are missing keep their rows, marked unavailable; present ones are available again.
            for (u in unreadable) execSQL("UPDATE tracks SET available = 0 WHERE path LIKE ? ESCAPE '\\'", arrayOf("${escape(u)}/%"))
            for (r in readable) execSQL("UPDATE tracks SET available = 1 WHERE available = 0 AND path LIKE ? ESCAPE '\\'", arrayOf("${escape(r)}/%"))
        }
        rebuildFolders(unreadable)
        repo.relinkPlaylists()
        db.changed(Db.Group.TRACKS, Db.Group.FOLDERS, Db.Group.PLAYLISTS)
        val t1 = System.currentTimeMillis()
        Log.i(TAG, "walk: ${found.size} files, +${reallyAdded.size} ~${changed.size} >${moves.size} -${reallyGone.size} in ${t1 - t0} ms")

        // Phase B: tags
        val pending = db.query(if (full) "SELECT id, path FROM tracks WHERE available = 1" else
            "SELECT id, path FROM tracks WHERE meta_state = 0 AND available = 1") { it.getLong(0) to it.getString(1) }
        // A full rescan looks every picture up again too (an edited cover keeps the file's size and date as often as an
        // edited tag); pictures that did not change find their cache files again by their checksum.
        if (full) db.writableDatabase.execSQL("UPDATE tracks SET art_hash = NULL WHERE available = 1")
        val unreadableFiles = if (pending.isNotEmpty()) probeAll(pending) else 0
        // too short: out of the library and onto the list the walk skips (not counted as new when first seen either)
        var newShort = 0
        if (minMs > 0) {
            val addedPaths = reallyAdded.mapTo(HashSet()) { it.path }
            newShort = db.query("SELECT path FROM tracks WHERE meta_state = 1 AND duration_ms < ?", minMs) { it.getString(0) }
                .count { it in addedPaths }
            db.tx {
                execSQL("""INSERT OR REPLACE INTO short_files(path, size, mtime, duration_ms)
                    SELECT path, size, mtime, duration_ms FROM tracks WHERE meta_state = 1 AND duration_ms < ?""", arrayOf(minMs))
                delete("tracks", "meta_state = 1 AND duration_ms < ?", arrayOf(minMs.toString()))
            }
        }
        rebuildFolders(unreadable)
        db.changed(Db.Group.TRACKS, Db.Group.FOLDERS)
        if (pending.isNotEmpty() || full) onReread?.invoke()
        val t2 = System.currentTimeMillis()
        lastTimings = (t1 - t0) to (t2 - t1)
        Log.i(TAG, "tags: ${pending.size} files in ${t2 - t1} ms")
        return Summary(full, t2, reallyAdded.size - newShort, changed.size, moves.size, reallyGone.size, pending.size, unreadableFiles, unreadable.size)
    }

    private fun walk(dir: File, roots: List<LibraryRepo.Root>, out: HashMap<String, Found>, visited: HashSet<String>) {
        val canonical = runCatching { dir.canonicalPath }.getOrNull() ?: return
        if (!visited.add(canonical)) return   // no symlink loops
        val entries = dir.listFiles() ?: return   // unreadable: treat as empty, delete nothing below (see run)
        for (f in entries) {
            val name = f.name
            if (f.isDirectory) {
                if (name.startsWith(".") || name == "Android") continue
                if (!repo.isIncluded(f.path, roots) && roots.none { it.included && it.path.startsWith(f.path + "/") }) continue
                walk(f, roots, out, visited)
            } else {
                val ext = name.substringAfterLast('.', "").lowercase()
                if (ext !in EXTENSIONS || !repo.isIncluded(f.path, roots)) continue
                out[f.path] = Found(f.path, name, dir.path, f.length(), f.lastModified())
            }
        }
        _progress.value = _progress.value.copy(found = out.size)
    }

    /** Ids for every needed directory (inserting new ones); top folders are the included roots that hold them. */
    private fun upsertFolders(dirs: Set<String>, roots: List<LibraryRepo.Root>): Map<String, Long> {
        val existing = HashMap<String, Long>()
        db.query("SELECT id, path FROM folders") { it.getString(1) to it.getLong(0) }.forEach { existing[it.first] = it.second }
        val tops = roots.filter { it.included }.map { it.path }.sortedByDescending { it.length }
        val all = HashSet<String>()
        for (d in dirs) {
            val top = tops.firstOrNull { d == it || d.startsWith("$it/") } ?: d
            var p: String? = d
            while (p != null) {
                all += p
                if (p == top) break
                p = File(p).parent
            }
        }
        val ins = db.writableDatabase.compileStatement("INSERT INTO folders(path, name, depth) VALUES (?, ?, 0)")
        db.tx {
            for (p in all.sortedBy { it.length }) {
                if (p in existing) continue
                ins.clearBindings()
                ins.bindString(1, p); ins.bindString(2, File(p).name.ifEmpty { p })
                existing[p] = ins.executeInsert()
            }
        }
        return existing
    }

    /** Parents, depth, counts, durations, cover track and library (depth-first, natural) order of every folder. */
    private fun rebuildFolders(unreadableRoots: List<String>) {
        val folders = db.query("SELECT id, path, name FROM folders") { Triple(it.getLong(0), it.getString(1), it.getString(2)) }
        val idByPath = folders.associate { it.second to it.first }
        val roots = repo.scanRoots()
        val tops = roots.filter { it.included }.map { it.path }.toSet()
        val parentOf = HashMap<Long, Long?>()
        for ((id, path, _) in folders) {
            val parentPath = if (path in tops) null else File(path).parent
            parentOf[id] = parentPath?.let { idByPath[it] }
        }
        data class T(val id: Long, val folder: Long, val name: String, val dur: Long, val available: Boolean)
        val tracks = db.query("SELECT id, folder_id, file_name, duration_ms, available FROM tracks") {
            T(it.getLong(0), it.getLong(1), it.getString(2), it.getLong(3), it.getInt(4) != 0)
        }
        val direct = tracks.groupBy { it.folder }
        val children = HashMap<Long?, MutableList<Triple<Long, String, String>>>()
        for (f in folders) children.getOrPut(parentOf[f.first]) { ArrayList() } += f
        children.values.forEach { l -> l.sortWith { a, b -> NaturalOrder.compare(a.third, b.third) } }

        val totals = HashMap<Long, Pair<Int, Long>>()
        val cover = HashMap<Long, Long?>()
        val order = HashMap<Long, Int>()
        val depth = HashMap<Long, Int>()
        var counter = 0
        fun visit(id: Long, d: Int): Pair<Int, Long> {
            order[id] = counter++
            depth[id] = d
            val own = direct[id].orEmpty()
            var n = own.size
            var dur = own.sumOf { it.dur }
            var c: Long? = own.minWithOrNull { a, b -> NaturalOrder.compare(a.name, b.name) }?.id
            for (child in children[id].orEmpty()) {
                val (cn, cd) = visit(child.first, d + 1)
                n += cn; dur += cd
                if (c == null && cn > 0) c = cover[child.first]
            }
            totals[id] = n to dur
            cover[id] = c
            return n to dur
        }
        for (top in children[null].orEmpty()) visit(top.first, 0)

        db.tx {
            val upd = compileStatement("""UPDATE folders SET parent_id = ?, depth = ?, tracks_direct = ?, tracks_total = ?,
                duration_total = ?, dfs_order = ?, cover_track = ?, subfolders = ?, available = ? WHERE id = ?""")
            for ((id, path, _) in folders) {
                val (n, dur) = totals[id] ?: (0 to 0L)
                val unavailable = unreadableRoots.any { path == it || path.startsWith("$it/") }
                if (n == 0 && !unavailable) { delete("folders", "id = ?", arrayOf(id.toString())); continue }
                upd.clearBindings()
                parentOf[id]?.let { upd.bindLong(1, it) } ?: upd.bindNull(1)
                upd.bindLong(2, (depth[id] ?: 0).toLong())
                upd.bindLong(3, direct[id]?.size?.toLong() ?: 0)
                upd.bindLong(4, n.toLong())
                upd.bindLong(5, dur)
                upd.bindLong(6, (order[id] ?: 0).toLong())
                cover[id]?.let { upd.bindLong(7, it) } ?: upd.bindNull(7)
                upd.bindLong(8, children[id]?.count { (totals[it.first]?.first ?: 0) > 0 }?.toLong() ?: 0)
                upd.bindLong(9, if (unavailable) 0 else 1)
                upd.bindLong(10, id)
                upd.executeUpdateDelete()
            }
        }
    }

    /** Reads the tags of [pending]; answers how many files could not be read. */
    private suspend fun probeAll(pending: List<Pair<Long, String>>): Int = coroutineScope {
        val next = AtomicInteger(0)
        val done = AtomicInteger(0)
        val failed = AtomicInteger(0)
        _progress.value = _progress.value.copy(phase = Phase.READING_TAGS, probed = 0, toProbe = pending.size)
        val workers = (0 until PROBES).map { w ->
            launch(Dispatchers.IO) {
                val crumb = File(breadcrumbDir, "w$w")
                val batch = ArrayList<Pair<Long, android.content.ContentValues>>()
                fun flush() {
                    if (batch.isEmpty()) return
                    db.tx { for ((id, v) in batch) update("tracks", v, "id = ?", arrayOf(id.toString())) }
                    batch.clear()
                    db.changed(Db.Group.TRACKS)
                }
                while (true) {
                    val i = next.getAndIncrement()
                    if (i >= pending.size) break
                    val (id, path) = pending[i]
                    crumb.writeText(path)
                    val v = try {
                        val p = TrackProbe.probe(path)
                        Db.values(
                            "title" to p.title, "artist" to p.artist, "album" to p.album, "album_artist" to p.albumArtist,
                            "genre" to p.genre, "composer" to p.composer, "year" to p.year, "track_no" to p.trackNo,
                            "disc_no" to p.discNo, "duration_ms" to p.durationMs, "sample_rate" to p.sampleRate,
                            "bits" to p.bits, "channels" to p.channels, "codec" to p.codec, "container" to p.container,
                            "bitrate" to p.bitrate, "rg_track_gain" to p.rgTrackGain, "rg_track_peak" to p.rgTrackPeak,
                            "rg_album_gain" to p.rgAlbumGain, "rg_album_peak" to p.rgAlbumPeak, "meta_state" to 1,
                        )
                    } catch (e: Exception) {
                        Log.w(TAG, "probe failed: $path: ${e.message}")
                        failed.incrementAndGet()
                        Db.values("meta_state" to 2)
                    }
                    crumb.delete()
                    batch += id to v
                    if (batch.size >= 50) flush()
                    val d = done.incrementAndGet()
                    if (d % 25 == 0) _progress.value = _progress.value.copy(probed = d)
                }
                flush()
            }
        }
        workers.forEach { it.join() }
        _progress.value = _progress.value.copy(probed = done.get())
        failed.get()
    }

    /** One file outside the library ("open with"): a row without a folder, tags read now. Null when unreadable. */
    fun addSingle(path: String): Track? {
        val f = File(path)
        val p = runCatching { TrackProbe.probe(path) }.getOrNull() ?: return null
        db.writableDatabase.insertWithOnConflict("tracks", null, Db.values(
            "path" to path, "folder_id" to 0L, "file_name" to f.name, "size" to f.length(), "mtime" to f.lastModified(),
            "title" to p.title, "artist" to p.artist, "album" to p.album, "album_artist" to p.albumArtist, "genre" to p.genre,
            "composer" to p.composer, "year" to p.year, "track_no" to p.trackNo, "disc_no" to p.discNo,
            "duration_ms" to p.durationMs, "sample_rate" to p.sampleRate, "bits" to p.bits, "channels" to p.channels,
            "codec" to p.codec, "container" to p.container, "bitrate" to p.bitrate, "rg_track_gain" to p.rgTrackGain,
            "rg_track_peak" to p.rgTrackPeak, "rg_album_gain" to p.rgAlbumGain, "rg_album_peak" to p.rgAlbumPeak,
            "meta_state" to 1, "date_added" to System.currentTimeMillis()), android.database.sqlite.SQLiteDatabase.CONFLICT_IGNORE)
        db.changed(Db.Group.TRACKS)
        return repo.trackByPath(path)
    }

    /** A probe that took the process down left its path behind: never open that file again by itself. */
    private fun markCrashedProbes() {
        breadcrumbDir.listFiles()?.forEach { f ->
            val path = runCatching { f.readText() }.getOrNull()
            if (path != null) {
                Log.w(TAG, "the last probe of $path did not return: marked broken")
                db.writableDatabase.update("tracks", Db.values("meta_state" to 2), "path = ?", arrayOf(path))
            }
            f.delete()
        }
    }

    private fun escape(s: String) = s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    companion object {
        private const val TAG = "TFSCAN"
        private const val DEBOUNCE_MS = 2000L
        private const val PROBES = 3
        val EXTENSIONS = setOf("mp3", "flac", "m4a", "m4b", "aac", "ogg", "oga", "opus", "wma", "wav", "aif", "aiff",
            "ape", "wv", "mpc", "tta", "dsf", "dff", "mka", "ac3", "dts", "amr", "mp2", "caf", "w64")
    }
}
