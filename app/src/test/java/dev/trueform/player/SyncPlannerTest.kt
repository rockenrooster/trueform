package dev.trueform.player

import dev.trueform.player.sync.SyncPlanner
import dev.trueform.player.sync.SyncPlanner.Disk
import dev.trueform.player.sync.SyncPlanner.Kind
import dev.trueform.player.sync.SyncPlanner.Local
import dev.trueform.player.sync.SyncPlanner.Remote
import dev.trueform.player.sync.SyncPlanner.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** docs/plan/12-sync.md section 2, one test per row, plus adoption, moves and the chosen-folder rules. */
class SyncPlannerTest {
    private fun r(p: String, sha: String = "s-$p", size: Long = 10) = Remote(p, size, 1, sha)
    private fun l(p: String, sha: String = "s-$p", size: Long = 10, mtime: Long = 5, phoneOnly: Boolean = false) =
        Local(p, size, mtime, sha, phoneOnly)
    private fun d(p: String, size: Long = 10, mtime: Long = 5) = Disk(p, size, mtime)

    private fun plan(remote: List<Remote> = emptyList(), local: List<Local> = emptyList(), disk: List<Disk> = emptyList(),
                     chosen: (String) -> Boolean = { true }) =
        SyncPlanner.plan(remote.associateBy { it.path }, local.associateBy { it.path }, disk.associateBy { it.path }, chosen)

    @Test
    fun pcAddsAndChangesArriveByThemselves() {
        assertEquals(listOf(Step.Download(r("a.flac"), replace = false)), plan(remote = listOf(r("a.flac"))))
        val newer = r("a.flac", sha = "v2")
        assertEquals(listOf(Step.Download(newer, replace = true)),
            plan(remote = listOf(newer), local = listOf(l("a.flac", sha = "v1")), disk = listOf(d("a.flac"))))
        // in step: nothing
        assertEquals(emptyList<Step>(), plan(listOf(r("a.flac")), listOf(l("a.flac")), listOf(d("a.flac"))))
    }

    @Test
    fun pcDeletesRemoveUnchangedCopies() {
        assertEquals(listOf(Step.Remove(l("a.flac"), fromPc = true)), plan(local = listOf(l("a.flac")), disk = listOf(d("a.flac"))))
        // gone on both sides: forgotten
        assertEquals(listOf(Step.Forget("a.flac")), plan(local = listOf(l("a.flac"))))
    }

    @Test
    fun pcMovesAreRenamesHere() {
        val steps = plan(remote = listOf(r("New/a.flac", sha = "x")), local = listOf(l("Old/a.flac", sha = "x")), disk = listOf(d("Old/a.flac")))
        assertEquals(listOf(Step.Move(l("Old/a.flac", sha = "x"), r("New/a.flac", sha = "x"))), steps)
        // two identical files moved: each copy moves once, nothing is removed twice
        val two = plan(remote = listOf(r("N/1.flac", sha = "x"), r("N/2.flac", sha = "x")),
            local = listOf(l("O/1.flac", sha = "x"), l("O/2.flac", sha = "x")), disk = listOf(d("O/1.flac"), d("O/2.flac")))
        assertEquals(2, two.count { it is Step.Move })
        assertEquals(0, two.count { it is Step.Remove || it is Step.Download })
    }

    @Test
    fun phoneChangesWaitForADecision() {
        // added here
        assertEquals(listOf(Step.Decide(Kind.ADDED, "new.flac", d("new.flac"), null, null)), plan(disk = listOf(d("new.flac"))))
        // deleted here (even when the PC changed it meanwhile: frozen)
        val del = plan(remote = listOf(r("a.flac", sha = "v2")), local = listOf(l("a.flac", sha = "v1")))
        assertEquals(Kind.DELETED, (del.single() as Step.Decide).kind)
        // changed here (tags edited by another app): no download over it, even if the PC changed too
        val ch = plan(remote = listOf(r("a.flac", sha = "v2")), local = listOf(l("a.flac", sha = "v1")), disk = listOf(d("a.flac", mtime = 99)))
        assertEquals(Kind.CHANGED, (ch.single() as Step.Decide).kind)
        // changed here and deleted on the PC: it only lives here now
        val gone = plan(local = listOf(l("a.flac")), disk = listOf(d("a.flac", size = 11)))
        assertEquals(Kind.ADDED, (gone.single() as Step.Decide).kind)
    }

    @Test
    fun syncthingsCopiesAreAdoptedNotDownloaded() {
        assertEquals(listOf(Step.Adopt(r("a.flac"), d("a.flac"))), plan(remote = listOf(r("a.flac")), disk = listOf(d("a.flac"))))
        // a different size can't be the same file: the owner decides
        val diff = plan(remote = listOf(r("a.flac", size = 12)), disk = listOf(d("a.flac", size = 10)))
        assertEquals(Kind.CHANGED, (diff.single() as Step.Decide).kind)
    }

    @Test
    fun keptOnPhoneOnlyIsLeftAlone() {
        assertEquals(emptyList<Step>(), plan(local = listOf(l("mine.flac", phoneOnly = true)), disk = listOf(d("mine.flac"))))
        assertEquals(listOf(Step.Forget("mine.flac")), plan(local = listOf(l("mine.flac", phoneOnly = true))))
        // the PC gets a file of that name later: the same one is adopted
        assertEquals(listOf(Step.Adopt(r("mine.flac"), d("mine.flac"))),
            plan(remote = listOf(r("mine.flac")), local = listOf(l("mine.flac", phoneOnly = true)), disk = listOf(d("mine.flac"))))
    }

    @Test
    fun untickedFoldersLeaveThePhoneButKeepChanges() {
        val chosen = { p: String -> !p.startsWith("Jazz/") }
        assertEquals(listOf(Step.Remove(l("Jazz/a.flac"), fromPc = false)),
            plan(remote = listOf(r("Jazz/a.flac")), local = listOf(l("Jazz/a.flac")), disk = listOf(d("Jazz/a.flac")), chosen = chosen))
        // never synced and not chosen: not sync's business, in either direction
        assertEquals(emptyList<Step>(), plan(remote = listOf(r("Jazz/b.flac")), disk = listOf(d("Jazz/c.flac")), chosen = chosen))
        // changed here, then unticked: kept for a decision instead of removed
        val ch = plan(remote = listOf(r("Jazz/a.flac")), local = listOf(l("Jazz/a.flac")), disk = listOf(d("Jazz/a.flac", mtime = 9)), chosen = chosen)
        assertEquals(Kind.CHANGED, (ch.single() as Step.Decide).kind)
        // a removal for an unticked folder is not a removal by the PC (no "ask before removing" question)
        assertFalse((plan(local = listOf(l("Jazz/x.flac")), disk = listOf(d("Jazz/x.flac")), chosen = chosen).single() as Step.Remove).fromPc)
    }

    @Test
    fun onlyMusicAndItsArtworkSync() {
        val got = SyncPlanner.syncable(listOf("Rock/A/01.flac", "Rock/A/cover.JPG", "Rock/A/Scans/back.png", "Rock/A/lyrics.lrc",
            "Loose.mp3", "Posters/x.webp"))
        assertEquals(setOf("Rock/A/01.flac", "Rock/A/cover.JPG", "Loose.mp3"), got)
    }

    @Test
    fun chosenFoldersFollowTheLongestRule() {
        fun k(lib: Long, path: String = "") = SyncPlanner.key(lib, path)
        var rules = mapOf<String, Boolean>()
        assertFalse(SyncPlanner.chosen(k(3, "Rock/a.flac"), rules))
        rules = SyncPlanner.toggle("", rules)   // everything on the PC
        assertTrue(SyncPlanner.chosen(k(3, "Rock/a.flac"), rules))
        assertTrue(SyncPlanner.chosen(k(9, ""), rules))   // a library added later
        rules = SyncPlanner.toggle(k(3, "Jazz"), rules)   // untick one folder
        assertFalse(SyncPlanner.chosen(k(3, "Jazz/a.flac"), rules))
        assertFalse(SyncPlanner.chosen(k(3, "Jazz"), rules))
        assertTrue(SyncPlanner.chosen(k(3, "Jazzy/a.flac"), rules))   // a prefix of a name is not the folder
        assertEquals(2, SyncPlanner.state(k(3), rules))   // partly
        assertEquals(2, SyncPlanner.state("", rules))
        rules = SyncPlanner.toggle(k(3), rules)   // partly → everything in it
        assertEquals(1, SyncPlanner.state(k(3), rules))
        assertTrue(SyncPlanner.chosen(k(3, "Jazz/a.flac"), rules))
        rules = SyncPlanner.toggle("", rules)   // everything on → off
        assertEquals(0, SyncPlanner.state("", rules))
        assertEquals(emptyMap<String, Boolean>(), rules.filterValues { it })
    }
}
