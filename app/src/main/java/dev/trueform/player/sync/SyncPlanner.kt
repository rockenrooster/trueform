package dev.trueform.player.sync

/**
 * What one sync run does with one music library (docs/plan/12-sync.md section 6.2): a pure function of the PC's index,
 * what sync placed here (the ledger), what is in the phone folder now and the chosen folders, so every rule of the plan's
 * section 2 has a JVM test (SyncPlannerTest). The PC to phone direction is automatic; every change made on the phone
 * becomes a [Step.Decide] and nothing touches it until its owner decides.
 */
object SyncPlanner {
    /** A file in the PC's index; [deletable]: this account may delete or replace it there (the PC checks again). */
    data class Remote(val path: String, val size: Long, val mtime: Long, val sha: String, val deletable: Boolean = true)

    /** What sync placed or adopted here; [phoneOnly]: its owner keeps it on the phone only. */
    data class Local(val path: String, val size: Long, val mtime: Long, val sha: String, val phoneOnly: Boolean = false)

    /** A syncable file in the phone folder now. */
    data class Disk(val path: String, val size: Long, val mtime: Long)

    enum class Kind { ADDED, DELETED, CHANGED }

    sealed interface Step {
        val path: String

        /** Copy the PC's file here: new, or over an unchanged older copy ([replace]). */
        data class Download(val remote: Remote, val replace: Boolean) : Step { override val path get() = remote.path }

        /** Already here at the PC's path and size (Syncthing's copies): read its checksum; the same → synced, else a decision. */
        data class Adopt(val remote: Remote, val disk: Disk) : Step { override val path get() = remote.path }

        /** The PC moved or renamed a file: rename the copy here (nothing downloads, play counts follow). */
        data class Move(val from: Local, val to: Remote) : Step { override val path get() = to.path }

        /** Unchanged here and gone from the PC ([fromPc]) or no longer chosen: remove the copy. */
        data class Remove(val local: Local, val fromPc: Boolean) : Step { override val path get() = local.path }

        /** Gone here and there: forget it. */
        data class Forget(override val path: String) : Step

        /** A change made on the phone, for its owner to decide. */
        data class Decide(val kind: Kind, override val path: String, val disk: Disk?, val local: Local?, val remote: Remote?) : Step
    }

    private fun same(d: Disk, l: Local) = d.size == l.size && d.mtime == l.mtime

    fun plan(remote: Map<String, Remote>, local: Map<String, Local>, disk: Map<String, Disk>, chosen: (String) -> Boolean): List<Step> {
        val steps = ArrayList<Step>()
        val paths = sortedSetOf<String>().apply { addAll(remote.keys); addAll(local.keys); addAll(disk.keys) }
        for (p in paths) {
            val r = remote[p]
            val l = local[p]
            val d = disk[p]
            val inc = chosen(p)
            when {
                l == null -> when {
                    !inc -> Unit   // never synced and not chosen: none of sync's business
                    r != null && d == null -> steps += Step.Download(r, replace = false)
                    r != null && d != null -> steps += if (d.size == r.size) Step.Adopt(r, d) else Step.Decide(Kind.CHANGED, p, d, null, r)
                    r == null && d != null -> steps += Step.Decide(Kind.ADDED, p, d, null, null)
                }
                l.phoneOnly -> when {
                    d == null -> steps += Step.Forget(p)
                    r != null && inc -> steps += if (d.size == r.size) Step.Adopt(r, d) else Step.Decide(Kind.CHANGED, p, d, l, r)
                    else -> Unit   // kept on the phone only, as its owner chose
                }
                !inc -> when {   // synced before, unticked since: the copy leaves, a change made here doesn't get lost
                    d == null -> steps += Step.Forget(p)
                    same(d, l) -> steps += Step.Remove(l, fromPc = false)
                    else -> steps += Step.Decide(if (r == null) Kind.ADDED else Kind.CHANGED, p, d, l, r)
                }
                d == null -> steps += if (r == null) Step.Forget(p) else Step.Decide(Kind.DELETED, p, null, l, r)
                !same(d, l) -> steps += Step.Decide(if (r == null) Kind.ADDED else Kind.CHANGED, p, d, l, r)
                r == null -> steps += Step.Remove(l, fromPc = true)
                r.sha != l.sha -> steps += Step.Download(r, replace = true)
                else -> Unit   // in step
            }
        }
        // A copy the PC removed whose checksum reappears as a new file is a move: one rename instead of both.
        val gone = steps.filterIsInstance<Step.Remove>().filter { it.fromPc }.groupByTo(HashMap()) { it.local.sha }
        val moved = HashSet<String>()
        val out = steps.map { s ->
            val m = (s as? Step.Download)?.takeIf { !it.replace }?.let { dl -> gone[dl.remote.sha]?.removeFirstOrNull()?.let { Step.Move(it.local, dl.remote) } }
            if (m != null) moved += m.from.path
            m ?: s
        }
        return out.filterNot { it is Step.Remove && it.local.path in moved }
    }

    // --- what syncs --------------------------------------------------------------------------------------------------

    /** TrueForm's scanner list (docs/plan/03-library-scanner.md T3); the PC uses the same one. */
    val AUDIO = setOf("mp3", "flac", "m4a", "m4b", "aac", "ogg", "oga", "opus", "wma", "wav", "aif", "aiff", "ape", "wv",
        "mpc", "tta", "dsf", "dff", "mka", "ac3", "dts", "amr", "mp2", "caf", "w64")
    val ART = setOf("jpg", "jpeg", "png", "webp")

    private fun ext(name: String) = name.substringAfterLast('.', "").lowercase()
    fun isAudio(name: String) = ext(name) in AUDIO
    fun isArt(name: String) = ext(name) in ART
    fun parentOf(path: String) = path.substringBeforeLast('/', "")

    /** Of [paths] (relative, `/`-separated), the ones sync carries: audio, and artwork in a folder that holds audio. */
    fun syncable(paths: Collection<String>): Set<String> {
        val audioDirs = paths.filter { isAudio(it.substringAfterLast('/')) }.mapTo(HashSet()) { parentOf(it) }
        return paths.filterTo(HashSet()) { val n = it.substringAfterLast('/'); isAudio(n) || (isArt(n) && parentOf(it) in audioDirs) }
    }

    // --- chosen folders ----------------------------------------------------------------------------------------------
    // Keys: "" everything on the PC, "<library id>" a library, "<library id>/<path>" a folder or file. The longest
    // matching key decides, as with the music folders (LibraryRepo.included).

    fun key(library: Long, path: String = "") = if (path.isEmpty()) "$library" else "$library/$path"

    private fun under(key: String, rule: String) = rule.isEmpty() || key == rule || key.startsWith("$rule/")

    fun chosen(key: String, rules: Map<String, Boolean>): Boolean {
        var best: String? = null
        for (r in rules.keys) if (under(key, r) && (best == null || r.length > best.length)) best = r
        return best?.let { rules.getValue(it) } ?: false
    }

    /** 0 off, 1 on, 2 partly (something below differs). */
    fun state(key: String, rules: Map<String, Boolean>): Int {
        val on = chosen(key, rules)
        val differs = rules.any { (r, v) -> r != key && under(r, key) && v != on }
        return if (differs) 2 else if (on) 1 else 0
    }

    /** Ticks or unticks [key] and everything below it. */
    fun toggle(key: String, rules: Map<String, Boolean>): Map<String, Boolean> {
        val on = state(key, rules) != 1
        val out = rules.filterKeys { !under(it, key) }.toMutableMap()
        if (chosen(key, out) != on) out[key] = on
        return out
    }
}
