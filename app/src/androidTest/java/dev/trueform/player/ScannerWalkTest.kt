package dev.trueform.player

import android.content.Context
import android.content.ContextWrapper
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.trueform.player.library.Db
import dev.trueform.player.library.LibraryRepo
import dev.trueform.player.library.Scanner
import dev.trueform.player.library.Track
import dev.trueform.player.library.UserData
import dev.trueform.player.settings.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Real scans of small folders in the app's own storage, into a library of their own: the app's stays as it is
 * (docs/plan/03-library-scanner.md T3, Pitfalls).
 */
@RunWith(AndroidJUnit4::class)
class ScannerWalkTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val home = File(inst.targetContext.filesDir, "scanner-test")
    private val music = File(home, "music")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The app's context with its database, files and settings under [home]. */
    private val context = object : ContextWrapper(inst.targetContext) {
        override fun getDatabasePath(name: String) = File(home, name)
        override fun getFilesDir() = File(home, "files").apply { mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences("scanner-test-$name", Context.MODE_PRIVATE)
    }
    private lateinit var db: Db
    private lateinit var library: LibraryRepo
    private lateinit var scanner: Scanner

    @Before
    fun start() {
        wipe()
        db = Db(context)
        val settings = Settings(context)
        library = LibraryRepo(db, settings)
        scanner = Scanner(context, db, library, settings, UserData(library, File(home, "backup.json")), scope)
        song("tone_v2.mp3", "one.mp3")
        song("tone.flac", "sub/two.flac")
        song("tone_v2.mp3", "sub/deep/three.mp3")
        library.setScanRoots(listOf(LibraryRepo.Root(music.path, true)))
    }

    @After
    fun end() {
        scope.cancel()
        db.close()
        wipe()
    }

    private fun wipe() {
        delete(home)
        inst.targetContext.deleteSharedPreferences("scanner-test-settings")
    }

    /** Links are not followed (one of the tests makes a loop), and folders are opened first. */
    private fun delete(f: File) {
        val link = runCatching { OsConstants.S_ISLNK(Os.lstat(f.path).st_mode) }.getOrDefault(false)
        if (!link && f.isDirectory) { Os.chmod(f.path, 448); f.listFiles()?.forEach(::delete) }   // 0700
        f.delete()
    }

    private fun song(asset: String, at: String) {
        val f = File(music, at)
        f.parentFile!!.mkdirs()
        inst.context.assets.open("media/$asset").use { i -> f.outputStream().use { i.copyTo(it) } }
    }

    private fun scan(full: Boolean = false): Scanner.Summary = runBlocking {
        withTimeout(60_000) {
            val done = async(start = CoroutineStart.UNDISPATCHED) { scanner.finished.first() }
            scanner.request(full, asked = true)
            done.await()
        }
    }

    private fun songs(): Map<String, Track> = library.allTracks().associateBy { it.path.removePrefix(music.path + "/") }
    private fun versions() = Db.Group.entries.map { db.changes(it).value }
    private fun waveforms() = db.long("SELECT COUNT(*) FROM waveforms")
    private fun waveformFor(id: Long) = db.writableDatabase.insert("waveforms", null, Db.values("track_id" to id, "version" to 1, "data" to byteArrayOf(1)))

    @Test
    fun aFolderThatCannotBeListedKeepsItsSongs() {
        assertEquals(3, scan().added)
        val before = songs()
        before.values.forEach { waveformFor(it.id) }

        Os.chmod(File(music, "sub").path, 0)   // not listed: neither its songs nor its subfolder's are deleted
        assertEquals("No new, changed or removed files", scan().text())
        assertEquals(before, songs())
        Os.chmod(File(music, "sub").path, 256)   // 0400: listed, but nothing in it can be looked at
        assertEquals("No new, changed or removed files", scan().text())
        assertEquals("Tags read again for 1 file", scan(full = true).text())   // the ones that can't be read are not called broken
        assertEquals(before.mapValues { it.value.metaState }, songs().mapValues { it.value.metaState })
        Os.chmod(File(music, "sub").path, 448)
        assertEquals("No new, changed or removed files", scan().text())
        assertEquals(before, songs())
        assertEquals(3L, waveforms())

        delete(File(music, "sub"))   // really deleted: gone, as ever
        assertEquals(2, scan().removed)
        assertEquals(setOf("one.mp3"), songs().keys)
    }

    @Test
    fun aMusicFolderThatIsNotThereKeepsItsSongs() {
        scan()
        val away = File(home, "away")
        assertTrue(music.renameTo(away))
        assertEquals(1, scan().missingFolders)
        assertEquals(3, songs().size)
        assertTrue(songs().values.none { it.available })
        val still = versions()
        scan()
        assertEquals("nothing changed the second time", still, versions())
        assertTrue(away.renameTo(music))
        assertEquals("No new, changed or removed files", scan().text())
        assertTrue(songs().values.all { it.available })
    }

    @Test
    fun aScanThatFindsNothingNewTellsNobody() {
        scan()
        library.createPlaylist("A song that is not there", songs().values.map { it.id })
        File(music, "one.mp3").delete()
        assertEquals(1, scan().removed)
        val still = versions()
        assertEquals("No new, changed or removed files", scan().text())
        assertEquals(still, versions())
        song("tone.flac", "four.flac")
        assertEquals(1, scan().added)
        val after = versions()
        for (g in listOf(Db.Group.TRACKS, Db.Group.CONTENT, Db.Group.FOLDERS)) assertTrue("$g", after[g.ordinal] > still[g.ordinal])
    }

    /** What an update of Android changes: the library has whole seconds, the files now show milliseconds. */
    @Test
    fun datesWithoutMillisecondsStillMatch() {
        val files = listOf("one.mp3", "sub/two.flac", "sub/deep/three.mp3").map { File(music, it) }
        files.forEachIndexed { i, f -> assertTrue(f.setLastModified(1_700_000_000_123L + i * 1000)) }
        scan()
        db.writableDatabase.execSQL("UPDATE tracks SET mtime = mtime / 1000 * 1000")
        val before = songs()
        before.values.forEach { waveformFor(it.id) }
        assertEquals("No new, changed or removed files", scan().text())
        assertEquals(3L, waveforms())
        assertTrue(File(music, "sub").renameTo(File(music, "renamed")))   // the move key follows the same rule
        assertEquals("2 moved", scan().text())
        assertEquals(before.values.map { it.id }.toSet(), songs().values.map { it.id }.toSet())
        assertEquals(3L, waveforms())
    }

    @Test
    fun linksAndNestedMusicFoldersCountOnce() {
        Os.symlink(music.path, File(music, "sub/back").path)          // a loop
        Os.symlink(File(music, "sub").path, File(music, "also").path)   // the same folder again
        Os.symlink("/nowhere.mp3", File(music, "broken.mp3").path)
        Os.symlink(File(music, "one.mp3").path, File(music, "alias.mp3").path)   // a link to a file is a file
        library.setScanRoots(listOf(LibraryRepo.Root(music.path, true), LibraryRepo.Root(File(music, "sub").path, true)))
        val s = scan()
        val paths = songs().keys
        assertEquals("$paths", 4, s.added)
        assertEquals(setOf("one.mp3", "alias.mp3"), paths.filter { '/' !in it }.toSet())
        assertEquals("No new, changed or removed files", scan().text())
    }
}
