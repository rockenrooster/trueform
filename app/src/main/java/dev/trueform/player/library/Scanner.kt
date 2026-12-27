package dev.trueform.player.library

import android.content.Context
import android.os.Environment
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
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
    private val userData: UserData,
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
    /** These songs' tags were read: what is held in memory of their files may be out of date (AppGraph passes it on). */
    @Volatile var onReread: ((Collection<Long>) -> Unit)? = null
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
            db.tx { UserData.drop(this, gone.map { it.id }) }
            rebuildFolders(repo.scanRoots().filter { it.included && !File(it.path).let { f -> f.isDirectory && f.canRead() } }.map { it.path })
            repo.relinkPlaylists()
            db.changed(Db.Group.TRACKS, Db.Group.CONTENT, Db.Group.FOLDERS, Db.Group.PLAYLISTS)
        }
        return gone.map { it.id } to rows.size - gone.size
    }

    // --- the scan --------------------------------------------------------------------------------------------------

    private data class Found(val path: String, val name: String, val dir: String, val size: Long, val mtime: Long)
    private data class Known(val id: Long, val path: String, val name: String, val size: Long, val mtime: Long, val folderId: Long,
                             val available: Boolean)

    /** Tells the screens what changed, and only that: a scan that finds nothing new leaves every open list alone. */
    private fun announce(songs: Boolean, folders: Boolean, playlists: Boolean) {
        if (songs) db.changed(Db.Group.TRACKS, Db.Group.CONTENT)
        if (folders) db.changed(Db.Group.FOLDERS)
        if (playlists) db.changed(Db.Group.PLAYLISTS)
    }

    private suspend fun run(full: Boolean): Summary {
        val roots = repo.scanRoots()
        val t0 = System.currentTimeMillis()
        if (roots.isEmpty()) return Summary(full, t0, problem = "No music folders yet: choose them under Music folders.")

        fun there(path: String) = File(path).let { it.isDirectory && it.canRead() }
        val included = roots.filter { it.included }.map { it.path }
        val walked = included.filter(::there)

        // Phase A: walk
        val walk = Walk(roots)
        for (root in walked) {
            val real = runCatching { File(root).canonicalPath }.getOrNull()
            if (real == null || !walk(root, real, walk)) walk.unlisted += root
        }
        // A music folder that went while it was walked (an SD card taken out) counts as one that was not there.
        val readable = walked.filter(::there)
        val unreadable = included - readable.toSet()
        val found = walk.found
        if (readable.size < walked.size) found.keys.removeAll { under(it, unreadable.toSet()) }
        val unlisted = walk.unlisted
        if (unlisted.isNotEmpty()) Log.w(TAG, "could not look into ${unlisted.size} places, their songs stay: ${unlisted.take(3)}")
        _progress.value = Progress(Phase.WALKING, found = found.size, full = full)

        val known = HashMap<String, Known>()
        db.query("SELECT id, path, file_name, size, mtime, folder_id, available FROM tracks") {
            Known(it.getLong(0), it.getString(1), it.getString(2), it.getLong(3), it.getLong(4), it.getLong(5), it.getInt(6) != 0)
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
            if (f != null && f.size == s.size && sameTime(f.mtime, s.mtime) && s.durationMs < minMs) found.remove(s.path)
            else if (!underUnreadable(s.path) && !under(s.path, unlisted)) stale += s.path
        }
        if (stale.isNotEmpty()) db.tx { for (p in stale) delete("short_files", "path = ?", arrayOf(p)) }

        val added = found.values.filter { it.path !in known }
        val changed = found.values.filter { f -> known[f.path]?.let { it.size != f.size || !sameTime(it.mtime, f.mtime) } == true }
        val gone = known.values.filter {
            it.path !in found && !underUnreadable(it.path) && !under(it.path, unlisted) && (underReadable(it.path) || !repo.isIncluded(it.path, roots))
        }

        // Moves: same name, size and time at a new path keep their row (play counts, playlists, waveform).
        fun seconds(mtime: Long) = Math.floorDiv(mtime, 1000L)
        val goneByKey = gone.groupByTo(HashMap()) { Triple(it.name, it.size, seconds(it.mtime)) }
        val moves = ArrayList<Pair<Known, Found>>()
        val reallyAdded = ArrayList<Found>()
        for (a in added) {
            val like = goneByKey[Triple(a.name, a.size, seconds(a.mtime))]
            val m = like?.let { l -> l.firstOrNull { it.mtime == a.mtime } ?: l.firstOrNull { sameTime(it.mtime, a.mtime) } }
            if (m != null) { like.remove(m); moves += m to a } else reallyAdded += a
        }
        val movedIds = moves.map { it.first.id }.toSet()
        val reallyGone = gone.filter { it.id !in movedIds }

        // Folders: every directory with a file, and its ancestors up to its top folder.
        val folderIds = upsertFolders(found.values.map { it.dir }.toSet(), roots)
        // Rows whose path was changed for them (music sync renames a file and its row together) join their new folder.
        val misplaced = found.values.mapNotNull { f -> known[f.path]?.takeIf { it.folderId != folderIds.getValue(f.dir) }?.let { it.id to folderIds.getValue(f.dir) } }
        // Volumes that are missing keep their rows, marked unavailable; present ones are available again.
        val switched = known.values.filter { it.available == (it.path !in found && underUnreadable(it.path)) }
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
            UserData.drop(this, reallyGone.map { it.id })
            for ((was, songs) in switched.groupBy { it.available }) for (some in songs.chunked(500))
                execSQL("UPDATE tracks SET available = ${if (was) 0 else 1} WHERE id IN (${some.joinToString(",") { "${it.id}" }})")
        }
        announce(listOf(reallyAdded, changed, misplaced, moves, reallyGone, switched).any { it.isNotEmpty() },
            rebuildFolders(unreadable), repo.relinkPlaylists())
        val t1 = System.currentTimeMillis()
        Log.i(TAG, "walk: ${found.size} files, +${reallyAdded.size} ~${changed.size} >${moves.size} -${reallyGone.size} in ${t1 - t0} ms")

        // Phase B: tags
        val pending = db.query(if (full) "SELECT id, path FROM tracks WHERE available = 1" else
            "SELECT id, path FROM tracks WHERE meta_state = 0 AND available = 1") { it.getLong(0) to it.getString(1) }
            .filter { !under(it.second, unlisted) }   // not broken: read when their folder can be looked into again
        // A full rescan looks every picture up again too (an edited cover keeps the file's size and date as often as an
        // edited tag); pictures that did not change find their cache files again by their checksum.
        if (full) db.writableDatabase.execSQL("UPDATE tracks SET art_hash = NULL WHERE available = 1")
        val unreadableFiles = if (pending.isNotEmpty()) probeAll(pending) else 0
        val addedPaths = reallyAdded.mapTo(HashSet()) { it.path }
        userData.giveBack(addedPaths)   // songs that came back (or came in from a copy): their thumbs up, plays and playlists
        // too short: out of the library and onto the list the walk skips (not counted as new when first seen either)
        val short = if (minMs <= 0) emptyList() else
            db.query("SELECT id, path FROM tracks WHERE meta_state = 1 AND duration_ms < ?", minMs) { it.getLong(0) to it.getString(1) }
        val newShort = short.count { it.second in addedPaths }
        if (short.isNotEmpty()) db.tx {
            execSQL("""INSERT OR REPLACE INTO short_files(path, size, mtime, duration_ms)
                SELECT path, size, mtime, duration_ms FROM tracks WHERE meta_state = 1 AND duration_ms < ?""", arrayOf(minMs))
            UserData.drop(this, short.map { it.first })
        }
        if (pending.isNotEmpty() || short.isNotEmpty())   // else phase A left everything as it is
            announce(songs = true, rebuildFolders(unreadable), short.isNotEmpty() && repo.relinkPlaylists())
        if (pending.isNotEmpty()) onReread?.invoke(pending.map { it.first })
        val t2 = System.currentTimeMillis()
        lastTimings = (t1 - t0) to (t2 - t1)
        Log.i(TAG, "tags: ${pending.size} files in ${t2 - t1} ms")
        return Summary(full, t2, reallyAdded.size - newShort, changed.size, moves.size, reallyGone.size, pending.size, unreadableFiles, unreadable.size)
    }

    /** What the walk found, and the places it could not look into: nothing at or below those counts as deleted (see run). */
    private class Walk(val roots: List<LibraryRepo.Root>) {
        val found = HashMap<String, Found>()
        val unlisted = HashSet<String>()
        val visited = HashSet<String>()
    }

    /**
     * [dir], whose path without links is [real], and everything below it; false when it could not be listed. One lstat an
     * entry gives its type, size and date (Android's storage answers each file-system call through another process); only a
     * link needs its real path worked out.
     */
    private fun walk(dir: String, real: String, w: Walk): Boolean {
        if (!w.visited.add(real)) return true   // no symlink loops, and a music folder inside another once
        val names = File(dir).list() ?: return false
        for (name in names) {
            val audio = name.substringAfterLast('.', "").lowercase() in EXTENSIONS
            if (!audio && (name.startsWith(".") || name == "Android")) continue
            val path = "$dir/$name"
            try {
                val entry = Os.lstat(path)
                val link = OsConstants.S_ISLNK(entry.st_mode)
                val st = if (link) Os.stat(path) else entry
                if (OsConstants.S_ISDIR(st.st_mode)) {
                    if (name.startsWith(".")) continue
                    if (!repo.isIncluded(path, w.roots) && w.roots.none { it.included && it.path.startsWith("$path/") }) continue
                    // a folder deleted since its parent was listed is gone like any other; one that is still there stays
                    if (!walk(path, if (link) File(path).canonicalPath else "$real/$name", w)) { Os.lstat(path); w.unlisted += path }
                } else if (audio && repo.isIncluded(path, w.roots)) {
                    w.found[path] = Found(path, name, dir, st.st_size, st.st_mtim.tv_sec * 1000 + st.st_mtim.tv_nsec / 1_000_000)
                }
            } catch (e: ErrnoException) {
                if (e.errno != OsConstants.ENOENT) w.unlisted += path   // it is there, and can't be looked at now
            } catch (e: java.io.IOException) {
                w.unlisted += path   // a link whose real path can't be worked out
            }
        }
        _progress.value = _progress.value.copy(found = w.found.size)
        return true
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

    /**
     * Parents, depth, counts, durations, cover track and library (depth-first, natural) order of every folder. Writes the rows
     * that differ; false when none did.
     */
    private fun rebuildFolders(unreadableRoots: List<String>): Boolean {
        val folders = db.query("SELECT ${Db.FOLDER_COLUMNS} FROM folders", map = Db::folder)
        val idByPath = folders.associate { it.path to it.id }
        val roots = repo.scanRoots()
        val tops = roots.filter { it.included }.map { it.path }.toSet()
        val parentOf = HashMap<Long, Long?>()
        for (f in folders) {
            val parentPath = if (f.path in tops) null else File(f.path).parent
            parentOf[f.id] = parentPath?.let { idByPath[it] }
        }
        data class T(val id: Long, val folder: Long, val name: String, val dur: Long, val available: Boolean)
        val tracks = db.query("SELECT id, folder_id, file_name, duration_ms, available FROM tracks") {
            T(it.getLong(0), it.getLong(1), it.getString(2), it.getLong(3), it.getInt(4) != 0)
        }
        val direct = tracks.groupBy { it.folder }
        val children = HashMap<Long?, MutableList<Folder>>()
        for (f in folders) children.getOrPut(parentOf[f.id]) { ArrayList() } += f
        children.values.forEach { l -> l.sortWith { a, b -> NaturalOrder.compare(a.name, b.name) } }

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
                val (cn, cd) = visit(child.id, d + 1)
                n += cn; dur += cd
                if (c == null && cn > 0) c = cover[child.id]
            }
            totals[id] = n to dur
            cover[id] = c
            return n to dur
        }
        for (top in children[null].orEmpty()) visit(top.id, 0)

        val gone = ArrayList<Folder>()
        val differ = ArrayList<Folder>()
        for (f in folders) {
            val (n, dur) = totals[f.id] ?: (0 to 0L)
            val unavailable = unreadableRoots.any { f.path == it || f.path.startsWith("$it/") }
            if (n == 0 && !unavailable) { gone += f; continue }
            val now = f.copy(parentId = parentOf[f.id], depth = depth[f.id] ?: 0, tracksDirect = direct[f.id]?.size ?: 0, tracksTotal = n,
                durationTotalMs = dur, dfsOrder = order[f.id] ?: 0, coverTrackId = cover[f.id],
                subfolderCount = children[f.id]?.count { (totals[it.id]?.first ?: 0) > 0 } ?: 0, available = !unavailable)
            if (now != f) differ += now
        }
        if (gone.isEmpty() && differ.isEmpty()) return false
        db.tx {
            for (f in gone) delete("folders", "id = ?", arrayOf(f.id.toString()))
            val upd = compileStatement("""UPDATE folders SET parent_id = ?, depth = ?, tracks_direct = ?, tracks_total = ?,
                duration_total = ?, dfs_order = ?, cover_track = ?, subfolders = ?, available = ? WHERE id = ?""")
            for (f in differ) {
                upd.clearBindings()
                f.parentId?.let { upd.bindLong(1, it) } ?: upd.bindNull(1)
                upd.bindLong(2, f.depth.toLong())
                upd.bindLong(3, f.tracksDirect.toLong())
                upd.bindLong(4, f.tracksTotal.toLong())
                upd.bindLong(5, f.durationTotalMs)
                upd.bindLong(6, f.dfsOrder.toLong())
                f.coverTrackId?.let { upd.bindLong(7, it) } ?: upd.bindNull(7)
                upd.bindLong(8, f.subfolderCount.toLong())
                upd.bindLong(9, if (f.available) 1 else 0)
                upd.bindLong(10, f.id)
                upd.executeUpdateDelete()
            }
        }
        return true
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
                    db.changed(Db.Group.TRACKS, Db.Group.CONTENT)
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
        userData.giveBack(setOf(path))
        db.changed(Db.Group.TRACKS, Db.Group.CONTENT)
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

        /**
         * Whether two of a file's dates are the same: File.lastModified() gave whole seconds on some Android versions and
         * milliseconds on others, so one that has no milliseconds agrees with any in its second. (Told apart, an update of
         * Android or of TrueForm would read every tag again and drop every waveform.)
         */
        fun sameTime(a: Long, b: Long): Boolean =
            a == b || (Math.floorDiv(a, 1000L) == Math.floorDiv(b, 1000L) && (Math.floorMod(a, 1000L) == 0L || Math.floorMod(b, 1000L) == 0L))

        /** Whether [path] is one of [places] or below one. */
        fun under(path: String, places: Set<String>): Boolean {
            if (places.isEmpty()) return false
            var p = path
            while (p !in places) {
                val up = p.lastIndexOf('/')
                if (up <= 0) return false
                p = p.substring(0, up)
            }
            return true
        }

        val EXTENSIONS = setOf("mp3", "flac", "m4a", "m4b", "aac", "ogg", "oga", "opus", "wma", "wav", "aif", "aiff",
            "ape", "wv", "mpc", "tta", "dsf", "dff", "mka", "ac3", "dts", "amr", "mp2", "caf", "w64")
    }
}
