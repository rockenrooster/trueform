package dev.trueform.player.sync

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.util.Log
import dev.trueform.player.library.LibraryRepo
import dev.trueform.player.library.Scanner
import dev.trueform.player.library.StorageRoots
import dev.trueform.player.settings.S
import dev.trueform.player.settings.Settings
import dev.trueform.player.sync.SyncPlanner.Disk
import dev.trueform.player.sync.SyncPlanner.Kind
import dev.trueform.player.sync.SyncPlanner.Local
import dev.trueform.player.sync.SyncPlanner.Remote
import dev.trueform.player.sync.SyncPlanner.Step
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest

/**
 * Music sync with Cloudform on the PC (docs/plan/12-sync.md): the PC to phone direction by itself, every change made on
 * the phone as a [Decision] its owner settles. One thing at a time ([mutex]): a run, a decision, a delete.
 */
class SyncEngine(
    private val context: Context,
    private val db: SyncDb,
    val conf: SyncConf,
    private val api: SyncApi,
    private val library: LibraryRepo,
    private val scanner: Scanner,
    private val settings: Settings,
    private val scope: CoroutineScope,
) {
    enum class Problem { UNREACHABLE, OFF, STORAGE, NO_ACCESS, FOLDER_MISSING, OTHER }

    data class Decision(val library: Long, val libraryName: String, val kind: Kind, val path: String, val size: Long,
                        val local: Local?, val remote: Remote?, val disk: Disk?)

    data class Progress(val done: Int, val total: Int, val bytesDone: Long, val bytesTotal: Long, val current: String)

    data class State(
        val paired: Boolean = false,
        val serverName: String = "",
        val running: Boolean = false,
        /** What the run does now, in a few words ("Checking for changes", "Copying", "Sending to the PC"). */
        val doing: String = "",
        val progress: Progress? = null,
        val lastSync: Long = 0,
        val problem: Problem? = null,
        val problemText: String = "",
        val synced: Int = 0, val syncedBytes: Long = 0,
        val waiting: Int = 0, val waitingBytes: Long = 0,
        val phoneOnly: Int = 0, val phoneOnlyBytes: Long = 0,
        val pcOnly: Long = 0, val pcOnlyBytes: Long = 0,
        val decisions: List<Decision> = emptyList(),
        /** More removals than the setting allows wait for one question: how many, and some of their folders. */
        val askRemove: Pair<Int, List<String>>? = null,
        /** Music libraries the PC reports offline. */
        val offline: List<String> = emptyList(),
        /** Files the PC is still reading for their checksum. */
        val indexing: Long = 0,
        val libraries: Int = 0,
    )

    /** A done thing that can be taken back for a few seconds (the snackbar's Undo). */
    data class Undo(val message: String, val run: suspend () -> Unit)

    private val mutex = Mutex()
    private val _state = MutableStateFlow(State(paired = conf.paired, serverName = conf.serverName, lastSync = conf.lastSync))
    val state: StateFlow<State> = _state
    private val _undo = MutableSharedFlow<Undo>(extraBufferCapacity = 4)
    val undoOffers: SharedFlow<Undo> = _undo
    /** The last Undo offered (the debug build's sync_undo takes it). */
    @Volatile var lastUndo: Undo? = null
        private set
    /** A `trueform://pair` link the phone's camera or browser opened, waiting for its owner to confirm. */
    val pendingLink = MutableStateFlow<String?>(null)

    @Volatile private var removalsApproved = false
    @Volatile private var lastStart = 0L
    private var pcTotals: Pair<Long, Long> = 0L to 0L
    private val skipped = HashSet<String>()   // names Android can't hold, logged once per process

    private fun log(text: String) {
        Log.i(TAG, text)
        runCatching { db.log(text) }
    }

    // --- pairing -------------------------------------------------------------------------------------------------------

    /** The server and code of a `trueform://pair?server=…&code=…` link, or null. */
    fun parseLink(link: String): Pair<String, String>? {
        val u = runCatching { Uri.parse(link.trim()) }.getOrNull() ?: return null
        if (u.scheme != "trueform" || u.host != "pair") return null
        val server = u.getQueryParameter("server")?.takeIf { it.startsWith("http") } ?: return null
        val code = u.getQueryParameter("code")?.takeIf { it.isNotBlank() } ?: return null
        return server to code
    }

    suspend fun pair(link: String, deviceName: String, version: String, versionCode: Long) = withContext(Dispatchers.IO) {
        val (server, code) = parseLink(link) ?: throw IOException("That isn't a TrueForm pairing link. It starts with trueform://pair")
        val p = api.pair(server, code, deviceName, version, versionCode)
        mutex.withLock {
            db.clearAll()
            conf.token = p.token
            conf.urls = listOf(server) + p.altUrls
            conf.serverName = p.serverName
            conf.pairedAt = System.currentTimeMillis()
            conf.lastSync = 0
            log("Paired with ${p.serverName}")
        }
        pendingLink.value = null
        _state.value = State(paired = true, serverName = p.serverName)
    }

    /** Forgets the PC. The music on the phone stays; Cloudform can revoke the phone under Devices. */
    suspend fun unpair() = withContext(Dispatchers.IO) {
        mutex.withLock {
            conf.forget()
            db.clearAll()
        }
        _state.value = State()
    }

    // --- the PC's folders, for "Folders to sync" -----------------------------------------------------------------------

    data class PcLibrary(val id: Long, val name: String, val online: Boolean, val folder: String?, val dirs: List<SyncApi.Folder>)

    suspend fun pcLibraries(): List<PcLibrary> = withContext(Dispatchers.IO) {
        val known = db.libraries().associateBy { it.id }
        api.libraries().libraries.map { l -> PcLibrary(l.id, l.name, l.online, known[l.id]?.folder, api.folders(l.id)) }
    }

    fun rules(): Map<String, Boolean> = db.rules()
    fun localFolders(): Map<Long, String> = db.libraries().associate { it.id to it.folder }

    /**
     * What a choice weighs: bytes chosen on the PC, and how many of them aren't on the phone yet. Libraries synced before
     * count file by file (their index is here); others by their folders' sizes, less what their phone folder ([folders])
     * already holds there (Syncthing's copies: adopted, not copied).
     */
    fun weigh(rules: Map<String, Boolean>, libs: List<PcLibrary>, folders: Map<Long, String>): Pair<Long, Long> {
        var chosen = 0L
        var toCopy = 0L
        for (lib in libs) {
            val remote = db.remote(lib.id)
            if (remote.isNotEmpty()) {
                val local = db.local(lib.id)
                for (r in remote.values) if (SyncPlanner.chosen(SyncPlanner.key(lib.id, r.path), rules)) {
                    chosen += r.size
                    if (local[r.path]?.sha != r.sha) toCopy += r.size
                }
            } else {
                val folder = folders[lib.id]
                for (f in lib.dirs) if (SyncPlanner.chosen(SyncPlanner.key(lib.id, f.dir), rules)) {
                    chosen += f.bytes
                    val here = folder?.let { File(it, f.dir).listFiles() }.orEmpty()
                        .filter { it.isFile && (SyncPlanner.isAudio(it.name) || SyncPlanner.isArt(it.name)) }.sumOf { it.length() }
                    toCopy += (f.bytes - here).coerceAtLeast(0)
                }
            }
        }
        return chosen to toCopy
    }

    /**
     * The first choice after pairing (plan section 7): the PC's top folders already in a phone folder (Syncthing's
     * copies, say) come ticked, each library with that folder. Nothing of it here: nothing ticked.
     */
    fun alreadyHere(libs: List<PcLibrary>): Pair<Map<String, Boolean>, Map<Long, String>> {
        val rules = HashMap<String, Boolean>()
        val folders = HashMap<Long, String>()
        for (lib in libs) {
            val tops = lib.dirs.map { it.dir.substringBefore('/') }.filter { it.isNotEmpty() }.toSet()
            val folder = suggestFolders(lib.name).firstOrNull { f -> f !in folders.values && tops.any { File(f, it).isDirectory } } ?: continue
            val here = tops.filter { File(folder, it).isDirectory }
            if (here.size == tops.size) rules[SyncPlanner.key(lib.id)] = true
            else for (t in here) rules[SyncPlanner.key(lib.id, t)] = true
            folders[lib.id] = folder
        }
        val all = libs.isNotEmpty() && libs.all { rules[SyncPlanner.key(it.id)] == true }
        return (if (all) mapOf("" to true) else rules) to folders
    }

    /** Files and bytes here that a choice would remove (copies under keys no longer chosen). */
    fun wouldRemove(rules: Map<String, Boolean>): Pair<Int, Long> {
        var n = 0
        var b = 0L
        for (lib in db.libraries()) for (l in db.local(lib.id).values) {
            if (!l.phoneOnly && !SyncPlanner.chosen(SyncPlanner.key(lib.id, l.path), rules)) { n++; b += l.size }
        }
        return n to b
    }

    /** Saves "Folders to sync": the rules, and a phone folder for each library that has something chosen. */
    suspend fun saveChoice(rules: Map<String, Boolean>, folders: Map<Long, Pair<String, String>>) = withContext(Dispatchers.IO) {
        mutex.withLock {
            for ((id, nf) in folders) {
                val (name, folder) = nf
                val old = db.library(id)?.folder
                if (old != null && old != folder) moveFolder(File(old), File(folder))
                db.putLibrary(id, name, folder)
                File(folder).mkdirs()
            }
            db.setRules(rules)
            log("Folders to sync changed")
            recount()
        }
        addScanRoots()
    }

    /** Each phone folder is one of TrueForm's music folders. */
    private fun addScanRoots() {
        val roots = library.scanRoots()
        val add = db.libraries().map { it.folder.trimEnd('/') }.filter { !LibraryRepo.included(it, roots) }
        if (add.isEmpty()) return
        library.setScanRoots(roots.filter { r -> add.none { it == r.path } } + add.map { LibraryRepo.Root(it, true) })
        scanner.request()
    }

    /** A library's phone folder moved: a rename on the same storage; elsewhere its copies are fetched again. */
    private fun moveFolder(from: File, to: File) {
        if (!from.exists() || to.exists()) return
        to.parentFile?.mkdirs()
        if (from.renameTo(to)) log("Moved ${from.path} to ${to.path}") else log("Couldn't move ${from.path}: copying again from the PC")
    }

    /** Suggested phone folders for a library: one Syncthing used first (its `.stfolder` marker), then storage/<name>. */
    fun suggestFolders(name: String): List<String> {
        val vols = StorageRoots.volumes(context).filter { it.mounted }
        fun dirs(d: File) = d.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") && it.name != "Android" }.orEmpty()
        val syncthing = vols.flatMap { v -> dirs(File(v.path)).let { l1 -> l1 + l1.flatMap(::dirs) } }
            .filter { File(it, ".stfolder").exists() }.map { it.path }
        return (syncthing + defaultFolder(name)).distinct()
    }

    /** Where a library lands unless its owner picks a folder: Internal storage/<its name>. */
    private fun defaultFolder(name: String): String {
        val primary = StorageRoots.volumes(context).firstOrNull { it.mounted && it.primary }?.path ?: Environment.getExternalStorageDirectory().path
        return "$primary/" + name.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "Music" }
    }

    /**
     * Libraries new on the PC that the rules cover ("Everything on <PC>" ticked): each syncs to its default folder, unless
     * that folder overlaps another library's (then it waits in Folders to sync, unticked there).
     */
    private fun addNew(pcLibs: List<SyncApi.Library>) {
        val rules = db.rules()
        var added = false
        for (p in pcLibs) {
            if (db.library(p.id) != null || SyncPlanner.state(SyncPlanner.key(p.id), rules) == 0) continue
            val folder = defaultFolder(p.name)
            if (db.libraries().any { overlap(it.folder, folder) }) continue
            db.putLibrary(p.id, p.name, folder)
            File(folder).mkdirs()
            log("${p.name} is new on the PC: it syncs to ${folder.substringAfterLast('/')} on this phone")
            added = true
        }
        if (added) addScanRoots()
    }

    private fun overlap(a: String, b: String): Boolean {
        val x = a.trimEnd('/'); val y = b.trimEnd('/')
        return x.equals(y, true) || x.startsWith("$y/", true) || y.startsWith("$x/", true)
    }

    // --- a run ---------------------------------------------------------------------------------------------------------

    private fun busy(doing: String, progress: Progress? = null) = _state.update { it.copy(running = true, doing = doing, progress = progress) }

    private fun fail(p: Problem, text: String) {
        log(text)
        _state.update { it.copy(problem = p, problemText = text) }
    }

    private fun unreachable() = "Can't reach ${conf.serverName.ifBlank { "the PC" }}."

    /** Whatever nobody foresaw: a problem on the Sync page and a line in the log. It closed the app. */
    private fun trouble(e: Exception): String {
        Log.w(TAG, "sync", e)
        return "Sync stopped: ${e.message ?: e.javaClass.simpleName}".also { fail(Problem.OTHER, it) }
    }

    /** One sync: the PC's changes in, copies placed, decisions listed. [stopped]: the job was told to stop. */
    suspend fun runSync(stopped: () -> Boolean = { false }) = withContext(Dispatchers.IO) {
        if (!conf.paired) return@withContext
        mutex.withLock {
            lastStart = System.currentTimeMillis()
            _state.update { it.copy(running = true, doing = "Checking for changes", progress = null, problem = null, problemText = "") }
            var changedFiles = 0
            val plans = HashMap<Long, List<Step>>()   // of the libraries where nothing had to be done
            try {
                if (android.os.Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
                    fail(Problem.NO_ACCESS, "TrueForm needs All files access to keep your music in step.")
                    return@withLock
                }
                val pc = api.libraries()
                conf.urls = conf.urls + pc.altUrls
                if (pc.serverName.isNotBlank()) conf.serverName = pc.serverName
                pcTotals = pc.libraries.sumOf { it.files } to pc.libraries.sumOf { it.bytes }
                _state.update { s -> s.copy(serverName = conf.serverName, offline = pc.libraries.filter { !it.online }.map { it.name },
                    indexing = pc.libraries.sumOf { it.indexing }) }
                addNew(pc.libraries)
                for (lib in db.libraries()) {
                    if (stopped()) break
                    val p = pc.libraries.firstOrNull { it.id == lib.id }
                    if (p != null && p.name != lib.name) db.rename(lib.id, p.name)
                    if (p == null) { changedFiles += gone(lib); continue }   // removed on the PC, or no longer this account's
                    if (!p.online) continue
                    fetch(lib)
                    changedFiles += apply(db.library(lib.id) ?: continue, stopped, plans)
                }
                if (!stopped() && _state.value.problem == null) {
                    conf.lastSync = System.currentTimeMillis()
                    _state.update { it.copy(lastSync = conf.lastSync) }
                }
            } catch (e: SyncApi.HttpError) {
                if (e.code == "music_sync_off") fail(Problem.OFF, e.message ?: "Music sync is off on the PC.")
                else fail(Problem.OTHER, e.message ?: "The PC refused.")
            } catch (e: IOException) {
                fail(Problem.UNREACHABLE, unreachable())
                Log.i(TAG, "unreachable", e)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                trouble(e)
            } finally {
                recount(plans)
                _state.update { it.copy(running = false, doing = "", progress = null) }
                if (changedFiles > 0) scanner.request()
            }
            report()
        }
    }

    /** Reads the decisions and counts again without the PC (app start, after a decision). */
    suspend fun refresh() = withContext(Dispatchers.IO) {
        if (!conf.paired) return@withContext
        mutex.withLock { recount() }
    }

    private fun fetch(lib: SyncDb.Lib) {
        var cacheId = lib.cacheId
        var cursor = lib.cursor
        var first = true
        while (true) {
            val ch = api.changes(lib.id, cacheId, cursor)
            db.applyChanges(lib.id, ch.reset && first, ch.entries, ch.cacheId, ch.cursor)
            cacheId = ch.cacheId
            cursor = ch.cursor
            first = false
            if (!ch.more) break
        }
    }

    /** The syncable files in a phone folder: audio, and artwork in a folder that holds audio; folders it can't list go to [unlisted]. */
    private fun walk(root: File, unlisted: HashSet<String>): Map<String, Disk> {
        val all = HashMap<String, Disk>()
        fun visit(dir: File, rel: String) {
            for (f in dir.listFiles() ?: run { if (dir.exists()) unlisted += rel; return }) {
                if (f.name.startsWith(".")) continue
                val r = if (rel.isEmpty()) f.name else "$rel/${f.name}"
                if (f.isDirectory) visit(f, r)
                else if (SyncPlanner.isAudio(f.name) || SyncPlanner.isArt(f.name)) all[r] = Disk(r, f.length(), f.lastModified())
            }
        }
        visit(root, "")
        val keep = SyncPlanner.syncable(all.keys)
        return all.filterKeys { it in keep }
    }

    /**
     * The other TrueForm app that syncs this folder, if one does: the release app and the debug build on one phone must
     * never sync the same folder (plan section 10). The folder's `.trueform/owner` names its app; an app no longer
     * installed gives it up.
     */
    private fun foreign(root: File): String? {
        val other = runCatching { File(root, ".trueform/owner").readText().trim() }.getOrNull()
        if (other.isNullOrEmpty() || other == context.packageName) return null
        return other.takeIf { runCatching { context.packageManager.getPackageInfo(it, 0) }.isSuccess }
    }

    private fun planFor(lib: SyncDb.Lib, rules: Map<String, Boolean>): List<Step>? {
        val root = File(lib.folder)
        if (!root.isDirectory || !root.canRead()) return null   // an SD card out, say: nothing here counts as deleted
        if (foreign(root) != null) return null
        val unlisted = HashSet<String>()
        val disk = walk(root, unlisted)
        if ("" in unlisted) return null
        val steps = SyncPlanner.plan(db.remote(lib.id), db.local(lib.id), disk) { SyncPlanner.chosen(SyncPlanner.key(lib.id, it), rules) }
        // nor what is in a folder that can't be listed right now: its files are left as they are
        val places = unlisted.mapTo(HashSet()) { "/$it" }
        return if (places.isEmpty()) steps else steps.filterNot { s ->
            Scanner.under("/${s.path}", places) || (s is Step.Move && Scanner.under("/${s.from.path}", places))
        }
    }

    /** Applies one library's plan; answers how many files changed here. A plan with nothing to do goes to [plans]. */
    private fun apply(lib: SyncDb.Lib, stopped: () -> Boolean, plans: HashMap<Long, List<Step>>): Int {
        val root = File(lib.folder)
        if (!root.isDirectory) root.mkdirs()
        foreign(root)?.let {
            fail(Problem.OTHER, "Another TrueForm app ($it) syncs ${lib.folder}. Choose another phone folder for ${lib.name} in Folders to sync.")
            return 0
        }
        File(root, ".trueform/owner").let { f ->
            if (runCatching { f.readText().trim() }.getOrNull() != context.packageName) runCatching { f.parentFile?.mkdirs(); f.writeText(context.packageName) }
        }
        val steps = planFor(lib, db.rules()) ?: run {
            fail(Problem.FOLDER_MISSING, "The folder for ${lib.name} isn't there (${lib.folder}). Is the SD card in?")
            return 0
        }
        var changed = 0
        for (s in steps.filterIsInstance<Step.Forget>()) db.dropLocal(lib.id, s.path)

        val adopt = steps.filterIsInstance<Step.Adopt>()
        adopt.forEachIndexed { i, s ->
            if (stopped()) return changed
            busy("Checking the music already here", Progress(i, adopt.size, 0, 0, s.path))
            val sha = runCatching { sha256(File(root, s.path)) }.getOrNull() ?: return@forEachIndexed
            // The same: synced. Not the same: remembered as the phone's own version (an mtime no file has), so the
            // planner lists it as changed here instead of reading it again every run.
            db.putLocal(lib.id, Local(s.path, s.disk.size, if (sha == s.remote.sha) s.disk.mtime else -1, sha))
        }
        if (adopt.isNotEmpty()) log("${lib.name}: ${adopt.size} ${if (adopt.size == 1) "file" else "files"} already here checked")

        for (s in steps.filterIsInstance<Step.Move>()) {
            if (stopped()) return changed
            if (move(lib, root, s)) changed++
        }

        val removals = steps.filterIsInstance<Step.Remove>()
        val byPc = removals.count { it.fromPc }
        val limit = settings[S.syncAskOver]
        val holdPc = byPc > limit && !removalsApproved
        if (holdPc) {
            val folders = removals.filter { it.fromPc }.map { SyncPlanner.parentOf(it.path).ifEmpty { lib.name } }.distinct()
            _state.update { it.copy(askRemove = byPc to folders.take(3)) }
            log("${lib.name}: the PC removed $byPc ${if (byPc == 1) "file" else "files"}; waiting for an OK before removing them here")
        } else {
            removalsApproved = false
            _state.update { it.copy(askRemove = null) }
        }
        for (s in removals) {
            if (s.fromPc && holdPc) continue
            val f = File(root, s.path)
            if (!f.exists() || f.delete()) {
                db.dropLocal(lib.id, s.path)
                pruneEmpty(f.parentFile, root)
                changed++
            }
        }
        if (removals.isNotEmpty() && !holdPc) log("${lib.name}: ${removals.size} removed (${byPc} by the PC)")

        val downloads = steps.filterIsInstance<Step.Download>()
        val total = downloads.sumOf { it.remote.size }
        var bytes = 0L
        downloads.forEachIndexed { i, s ->
            if (stopped()) return changed
            val free = StatFs(root.path).availableBytes
            if (free < FLOOR + s.remote.size) {
                fail(Problem.STORAGE, "Phone storage nearly full: ${human(FLOOR + s.remote.size - free)} more is needed. Free some space or sync fewer folders.")
                return changed
            }
            busy("Copying", Progress(i, downloads.size, bytes, total, s.path))
            if (download(lib, root, s.remote, i, downloads.size, bytes, total)) {
                changed++
                if (changed % 200 == 0) scanner.request()
            }
            bytes += s.remote.size
        }
        if (downloads.isNotEmpty()) log("${lib.name}: ${downloads.size} copied from the PC")
        // Every download done: what is left in tmp belongs to files that changed on the PC meanwhile
        File(root, ".trueform/tmp").listFiles()?.forEach { it.delete() }
        if (adopt.isEmpty() && downloads.isEmpty() && steps.none { it is Step.Move } && (removals.isEmpty() || (holdPc && removals.all { it.fromPc }))) plans[lib.id] = steps
        return changed
    }

    /** The PC dropped a library (or this account may no longer sync it): its copies count as removed by the PC. */
    private fun gone(lib: SyncDb.Lib): Int {
        val locals = db.local(lib.id).values.filter { !it.phoneOnly }
        if (locals.size > settings[S.syncAskOver] && !removalsApproved) {
            _state.update { it.copy(askRemove = locals.size to listOf(lib.name)) }
            log("${lib.name} is no longer on the PC; waiting for an OK before removing ${locals.size} ${if (locals.size == 1) "file" else "files"} here")
            return 0
        }
        removalsApproved = false
        val root = File(lib.folder)
        var n = 0
        for (l in locals) {
            val f = File(root, l.path)
            if (f.isFile && f.length() == l.size && f.lastModified() == l.mtime && f.delete()) n++
        }
        db.dropLibrary(lib.id)
        log("${lib.name} is no longer on the PC: $n ${if (n == 1) "copy" else "copies"} removed")
        return n
    }

    private fun move(lib: SyncDb.Lib, root: File, s: Step.Move): Boolean {
        val from = File(root, s.from.path)
        val to = File(root, s.to.path)
        to.parentFile?.mkdirs()
        library.moveTrack(from.path, to.path)
        val ok = if (from.path.equals(to.path, ignoreCase = true)) {
            // Android's storage ignores case: a rename that only changes case goes through another name
            val tmp = File(to.parentFile, ".trueform-move-${System.nanoTime()}")
            from.renameTo(tmp) && tmp.renameTo(to)
        } else from.renameTo(to)
        if (!ok) {
            library.moveTrack(to.path, from.path)
            log("Couldn't move ${s.from.path} to ${s.to.path}")
            return false
        }
        db.dropLocal(lib.id, s.from.path)
        db.putLocal(lib.id, Local(s.to.path, to.length(), to.lastModified(), s.to.sha))
        pruneEmpty(from.parentFile, root)
        if (SyncPlanner.isArt(to.name)) library.forgetArt(to.parent ?: "")
        return true
    }

    /** Copies one file from the PC: into `.trueform/tmp` beside it (same storage), checked, then renamed into place. */
    private fun download(lib: SyncDb.Lib, root: File, r: Remote, i: Int, n: Int, before: Long, total: Long): Boolean {
        val key = "${lib.id}/${r.path}"
        if (key in skipped) return false
        val tmp = File(root, ".trueform/tmp/${r.sha}.part")
        File(root, ".trueform").mkdirs()
        File(root, ".trueform/.nomedia").let { if (!it.exists()) runCatching { it.createNewFile() } }
        try {
            if (tmp.length() > r.size) tmp.delete()
            val had = tmp.length()
            if (had > 0) log("${r.path}: resuming at ${human(had)}")
            api.download(lib.id, r.path, tmp) { got -> _state.update { it.copy(progress = Progress(i, n, before + had + got, total, r.path)) } }
            if (tmp.length() != r.size || sha256(tmp) != r.sha) {
                tmp.delete()
                // Before Cloudform 0cabf9a, a song edited with its date kept stayed listed with its old checksum, and
                // this happened on every run until the PC read it again.
                log("${r.path}: the copy doesn't match the PC's checksum (changed on the PC, or damaged on the way); trying again next time")
                return false
            }
            val target = File(root, r.path)
            target.parentFile?.mkdirs()
            if (!tmp.renameTo(target)) {
                tmp.delete()
                skipped += key
                log("Couldn't place ${r.path}" + if (target.name.toByteArray().size > 255) " (name too long for Android)" else "")
                return false
            }
            runCatching { target.setLastModified(r.mtime) }
            db.putLocal(lib.id, Local(r.path, target.length(), target.lastModified(), r.sha))
            if (SyncPlanner.isArt(target.name)) library.forgetArt(target.parent ?: "")
            else library.contentChanged(target.path)   // a replaced copy: same date, often same size; tags read again
            return true
        } catch (e: SyncApi.HttpError) {
            log("${r.path}: ${e.message}")   // gone from the PC meanwhile: the next run catches up
            return false
        }
    }

    private fun pruneEmpty(dir: File?, root: File) {
        var d = dir
        while (d != null && d != root && d.path.startsWith(root.path)) {
            if (d.list()?.isEmpty() != true || !d.delete()) return
            d = d.parentFile
        }
    }

    /** Counts and decisions from what is known, without the PC. [plans]: made moments ago, so those folders are not walked again. */
    private fun recount(plans: Map<Long, List<Step>> = emptyMap()) = try { count(plans) } catch (e: Exception) { trouble(e); Unit }

    private fun count(plans: Map<Long, List<Step>>) {
        val rules = db.rules()
        val decisions = ArrayList<Decision>()
        var synced = 0; var syncedB = 0L; var waiting = 0; var waitingB = 0L; var phoneOnly = 0; var phoneOnlyB = 0L
        val libs = db.libraries()
        for (lib in libs) {
            val steps = plans[lib.id] ?: planFor(lib, rules) ?: continue
            val locals = db.local(lib.id).values
            val decided = steps.filterIsInstance<Step.Decide>().mapTo(HashSet()) { it.path }   // waiting for a decision: not in sync
            for (l in locals) when {
                l.path in decided -> Unit
                l.phoneOnly -> { phoneOnly++; phoneOnlyB += l.size }
                else -> { synced++; syncedB += l.size }
            }
            for (s in steps) when (s) {
                is Step.Download -> { waiting++; waitingB += s.remote.size }
                is Step.Decide -> decisions += Decision(lib.id, lib.name, s.kind, s.path, s.disk?.size ?: s.local?.size ?: s.remote?.size ?: 0,
                    s.local, s.remote, s.disk)
                else -> Unit
            }
        }
        // Adoptions that turned out different are decisions too
        _state.update {
            it.copy(paired = conf.paired, serverName = conf.serverName, lastSync = conf.lastSync, synced = synced, syncedBytes = syncedB,
                waiting = waiting, waitingBytes = waitingB, phoneOnly = phoneOnly, phoneOnlyBytes = phoneOnlyB,
                pcOnly = (pcTotals.first - synced).coerceAtLeast(0), pcOnlyBytes = (pcTotals.second - syncedB).coerceAtLeast(0),
                decisions = decisions.sortedWith(compareBy({ it.kind }, { it.libraryName }, { it.path })), libraries = libs.size)
        }
    }

    private fun report() {
        val s = _state.value
        runCatching { api.status(s.synced.toLong(), s.syncedBytes, s.waiting.toLong(), s.decisions.size.toLong(), conf.lastSync) }
    }

    // --- decisions (docs/plan/12-sync.md section 2) ----------------------------------------------------------------------

    private fun lib(id: Long) = db.library(id) ?: throw LibraryGone()
    private class LibraryGone : Exception(GONE_LIBRARY)

    /** "Send to PC": the PC gets the phone's file at the same path (a changed one replaces the PC's, which goes to its Trash). */
    suspend fun sendToPc(ds: List<Decision>): String? = withContext(Dispatchers.IO) {
        mutex.withLock {
            var err: String? = null
            ds.forEachIndexed { i, d ->
                if (err != null) return@forEachIndexed
                busy("Sending to the PC", Progress(i, ds.size, 0, 0, d.path))
                try {
                    val lib = db.library(d.library)
                    if (lib == null) { err = GONE_LIBRARY; return@forEachIndexed }
                    val f = File(lib.folder, d.path)
                    val sha = sha256(f)
                    val replaces = d.remote?.sha?.takeIf { d.kind == Kind.CHANGED }
                    val sent = try {
                        upload(lib.id, d.path, f, sha, replaces); true
                    } catch (e: SyncApi.HttpError) {
                        if (e.code == "exists" && e.detail?.optString("sha256") == sha) true else throw e
                    }
                    if (sent) {
                        db.putLocal(lib.id, Local(d.path, f.length(), f.lastModified(), sha))
                        db.putRemote(lib.id, Remote(d.path, f.length(), f.lastModified(), sha))
                        log("Sent ${d.path} to the PC")
                    }
                } catch (e: SyncApi.HttpError) {
                    err = if (e.code == "exists") "${d.path}: a different file is already there on the PC." else e.message
                } catch (e: FileNotFoundException) {
                    err = "${d.path} isn't on this phone any more."
                } catch (e: IOException) {
                    err = unreachable()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    err = trouble(e)
                }
            }
            recount()
            _state.update { it.copy(running = false, doing = "", progress = null) }
            err
        }
    }

    private fun upload(lib: Long, path: String, f: File, sha: String, replaces: String?) {
        val size = f.length()
        val up = api.uploadStart(lib, path, size, sha, replaces)
        var offset = up.offset
        f.inputStream().use { inp ->
            if (offset > 0) inp.skip(offset)
            while (offset < size) {
                val n = minOf(up.chunk, size - offset).toInt()
                val buf = ByteArray(n)
                var read = 0
                while (read < n) { val r = inp.read(buf, read, n - read); if (r < 0) throw IOException("file shrank"); read += r }
                offset = api.uploadChunk(up.id, offset, buf)
            }
        }
        api.uploadCommit(up.id)
    }

    /** "Keep on phone only": never asked about again. */
    suspend fun keepPhoneOnly(ds: List<Decision>) = settle {
        for (d in ds) d.disk?.let { db.putLocal(d.library, Local(d.path, it.size, it.mtime, "", phoneOnly = true)) }
    }

    /** "Put back": the PC's copy comes back on the next run. */
    suspend fun putBack(ds: List<Decision>) = settle { for (d in ds) db.dropLocal(d.library, d.path) }.also { kick() }

    /** "Keep off this phone": stays on the PC, stops syncing here. */
    suspend fun keepOff(ds: List<Decision>) = settle {
        val rules = db.rules().toMutableMap()
        for (d in ds) { rules[SyncPlanner.key(d.library, d.path)] = false; db.dropLocal(d.library, d.path) }
        db.setRules(rules)
    }

    /** "Use the PC's copy": the phone's changed file is replaced by the PC's. */
    suspend fun usePcCopy(ds: List<Decision>) = settle {
        for (d in ds) {
            val r = d.remote ?: continue
            val lib = lib(d.library)
            db.dropLocal(lib.id, d.path)
            download(lib, File(lib.folder), r, 0, 1, 0, r.size)
        }
        scanner.request()
    }

    /** "Delete on PC too" for files deleted here: to the PC's Trash; [Undo] puts them back on the PC. */
    suspend fun deleteOnPc(ds: List<Decision>): String? = withContext(Dispatchers.IO) {
        val trashed = ArrayList<Long>()
        val err = mutex.withLock {
            var err: String? = null
            for ((libId, group) in ds.groupBy { it.library }) {
                val items = group.mapNotNull { d -> (d.local?.sha ?: d.remote?.sha)?.let { d.path to it } }
                val refused = ArrayList<Pair<String, String>>()
                val before = trashed.size
                try {
                    api.delete(libId, items) { r ->
                        for ((p, id) in r.trashed) { trashed += id; db.dropLocal(libId, p); db.dropRemote(libId, p) }
                        refused += r.refused
                    }
                    if (refused.isNotEmpty()) err = refusal(refused)
                } catch (e: SyncApi.HttpError) { err = e.message } catch (e: IOException) { err = unreachable() } catch (e: CancellationException) { throw e
                } catch (e: Exception) { err = trouble(e) }
                (trashed.size - before).let { n -> log("Deleted $n ${if (n == 1) "file" else "files"} on the PC") }
            }
            recount()
            err
        }
        if (trashed.isNotEmpty()) offerUndo("${trashed.size} ${if (trashed.size == 1) "file" else "files"} moved to the PC's Trash", trashed)
        err
    }

    private fun refusal(refused: List<Pair<String, String>>): String {
        val (path, why) = refused.first()
        val more = if (refused.size > 1) " (and ${refused.size - 1} more)" else ""
        return when (why) {
            "not_yours" -> "$path$more: another account added it, so only an admin can delete it on the PC."
            "changed" -> "$path$more changed on the PC since; it wasn't deleted there."
            else -> "$path$more is already gone from the PC."
        }
    }

    private fun offerUndo(message: String, trashIds: List<Long>) {
        offer(Undo(message) {
            withContext(Dispatchers.IO) { for (id in trashIds) runCatching { api.restore(id) } }
            kick()
        })
    }

    private fun offer(u: Undo) {
        lastUndo = u
        _undo.tryEmit(u)
    }

    /** Runs a decision; answers a problem in plain words, or null. */
    private suspend fun settle(block: suspend () -> Unit): String? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val err = try {
                block(); null
            } catch (e: SyncApi.HttpError) {
                e.message
            } catch (e: LibraryGone) {
                e.message
            } catch (e: IOException) {
                unreachable()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                trouble(e)
            }
            recount()
            _state.update { it.copy(progress = null) }
            err
        }
    }

    /** OK for removals beyond the limit, then a run. */
    fun approveRemovals() { removalsApproved = true; kick() }

    /** A run soon, on the app's scope (decisions that need the PC's copies, Undo). */
    fun kick() { scope.launch { runSync() } }

    /**
     * TrueForm came to the front (plan 6.4): a check right away, unless one started in the last two minutes. On mobile
     * data with "Use mobile data" off it waits for Wi-Fi, as a job.
     */
    fun checkOnOpen() = scope.launch(Dispatchers.IO) {
        if (!settings[S.syncAuto] || !conf.paired || _state.value.running || System.currentTimeMillis() - lastStart < 2 * 60_000) return@launch
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
        if (cm.isActiveNetworkMetered && !settings[S.syncMobileData]) SyncJob.soon(context, settings) else runSync()
    }

    // --- deleting from TrueForm's menus ----------------------------------------------------------------------------------

    /** Where a file or folder of the phone sits in sync: its library and relative path, or null outside every sync folder. */
    fun locate(path: String): Pair<SyncDb.Lib, String>? = db.libraries().firstNotNullOfOrNull { l ->
        val root = l.folder.trimEnd('/')
        when {
            path == root -> l to ""
            path.startsWith("$root/") -> l to path.removePrefix("$root/")
            else -> null
        }
    }

    /** Whether a path holds synced copies (the Delete sheet then offers "Remove from this phone"). */
    fun isSynced(path: String): Boolean = locate(path)?.let { (lib, rel) ->
        db.local(lib.id).values.any { !it.phoneOnly && (rel.isEmpty() || it.path == rel || it.path.startsWith("$rel/")) }
    } ?: false

    /** Whether this account may delete some of a path's synced copies on the PC ("Delete from phone and PC"). */
    fun mayDeleteOnPc(path: String): Boolean = locate(path)?.let { (lib, rel) ->
        val remote = db.remote(lib.id)
        db.local(lib.id).values.any { !it.phoneOnly && (rel.isEmpty() || it.path == rel || it.path.startsWith("$rel/")) && remote[it.path]?.deletable == true }
    } ?: false

    /**
     * The Delete sheet: [paths] are files or folders of the phone. [alsoPc]: synced copies go to the PC's Trash first, and
     * only those the PC took leave the phone. Otherwise they leave the phone and stop syncing. Answers a problem, or null.
     */
    suspend fun deleteHere(paths: List<String>, alsoPc: Boolean): String? = withContext(Dispatchers.IO) {
        val trashed = ArrayList<Long>()
        val excluded = ArrayList<String>()
        var count = 0
        val err = mutex.withLock {
            var err: String? = null
            for (p in paths) try {
                val at = locate(p)
                if (at == null) {   // not a synced folder: an ordinary delete
                    count += deleteTree(File(p))
                    continue
                }
                val (lib, rel) = at
                val locals = db.local(lib.id).values.filter { rel.isEmpty() || it.path == rel || it.path.startsWith("$rel/") }
                if (alsoPc) {
                    val synced = locals.filter { !it.phoneOnly }
                    val refused = ArrayList<Pair<String, String>>()
                    val before = trashed.size
                    try {
                        api.delete(lib.id, synced.map { it.path to it.sha }) { r ->
                            for ((rp, id) in r.trashed) {
                                trashed += id
                                if (File(lib.folder, rp).delete()) count++
                                db.dropLocal(lib.id, rp); db.dropRemote(lib.id, rp)
                            }
                            refused += r.refused
                        }
                        if (refused.isNotEmpty()) err = refusal(refused)
                        // what was never synced goes too; what the PC refused stays here (its ledger row says so)
                        val ledger = db.local(lib.id)
                        count += deleteTree(File(lib.folder, rel)) { f -> ledger[relOf(lib, f)]?.phoneOnly != false }
                    } catch (e: SyncApi.HttpError) { err = e.message } catch (e: IOException) {
                        val n = trashed.size - before
                        err = unreachable() + if (n == 0) " Nothing was deleted." else " $n of ${synced.size} files were deleted."
                    }
                } else {
                    // only what has synced copies stops syncing (and offers Undo): a file never synced just goes
                    if (locals.any { !it.phoneOnly }) {
                        val key = SyncPlanner.key(lib.id, rel)
                        val rules = db.rules().toMutableMap()
                        rules[key] = false
                        excluded += key
                        db.setRules(rules)
                    }
                    for (l in locals) db.dropLocal(lib.id, l.path)
                    count += deleteTree(File(lib.folder, rel))
                }
                pruneEmpty(File(lib.folder, rel).parentFile, File(lib.folder))
            } catch (e: CancellationException) { throw e } catch (e: Exception) { err = trouble(e) }
            recount()
            err
        }
        scanner.request()
        if (trashed.isNotEmpty()) offerUndo("Deleted from the phone and the PC", trashed)
        else if (excluded.isNotEmpty()) offer(Undo("Removed from this phone") {
            withContext(Dispatchers.IO) { mutex.withLock { db.setRules(db.rules() - excluded.toSet()) } }
            kick()
        })
        log("Deleted $count ${if (count == 1) "file" else "files"} here" + if (alsoPc) ", ${trashed.size} on the PC" else "")
        err
    }

    private fun relOf(lib: SyncDb.Lib, f: File) = f.path.removePrefix(lib.folder.trimEnd('/') + "/")

    /** Deletes a file, or a folder's files (those [keep] allows) and the folders left empty. */
    private fun deleteTree(f: File, keep: (File) -> Boolean = { true }): Int {
        if (f.isFile) return if (keep(f) && f.delete()) 1 else 0
        var n = 0
        f.listFiles()?.forEach { n += deleteTree(it, keep) }
        if (f.list()?.isEmpty() == true) f.delete()
        return n
    }

    fun logLines(): List<Pair<Long, String>> = runCatching { db.logLines() }.getOrDefault(emptyList())

    companion object {
        private const val TAG = "TFSYNC"
        private const val GONE_LIBRARY = "That library isn't synced any more."
        /** Downloads stop with this much room left on the phone. */
        const val FLOOR = 2_000_000_000L

        fun sha256(f: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            f.inputStream().use { inp ->
                val buf = ByteArray(1 shl 20)
                while (true) { val n = inp.read(buf); if (n < 0) break; md.update(buf, 0, n) }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }

        fun human(b: Long): String = when {
            b >= 1_000_000_000_000 -> "%.1f TB".format(b / 1e12)
            b >= 1_000_000_000 -> "%.1f GB".format(b / 1e9)
            b >= 1_000_000 -> "%.0f MB".format(b / 1e6)
            else -> "%.0f KB".format(b / 1e3)
        }
    }
}
