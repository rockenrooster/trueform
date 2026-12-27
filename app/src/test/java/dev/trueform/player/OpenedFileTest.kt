package dev.trueform.player

import dev.trueform.player.system.OpenedFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** "Open with TrueForm": the path of a file another app opened, and a name for a copy (08-bluetooth-system.md T7). */
class OpenedFileTest {
    @Test
    fun otherMountsOfTheSameStorage() {
        for ((opened, ours) in listOf(
            "/storage/emulated/0/Music/a b.mp3" to "/storage/emulated/0/Music/a b.mp3",
            "/data/media/0/Music/a.mp3" to "/storage/emulated/0/Music/a.mp3",
            "/data/media/10/Music/a.mp3" to "/storage/emulated/10/Music/a.mp3",
            "/mnt/user/0/emulated/0/Music/a.mp3" to "/storage/emulated/0/Music/a.mp3",
            "/mnt/pass_through/0/emulated/0/a.mp3" to "/storage/emulated/0/a.mp3",
            "/mnt/installer/0/emulated/0/a.mp3" to "/storage/emulated/0/a.mp3",
            "/mnt/androidwritable/0/1A2B-3C4D/a.mp3" to "/storage/1A2B-3C4D/a.mp3",
            "/mnt/media_rw/1A2B-3C4D/Music/a.mp3" to "/storage/1A2B-3C4D/Music/a.mp3",
            "/mnt/runtime/full/emulated/0/a.mp3" to "/storage/emulated/0/a.mp3",
            "/mnt/expand/57f8f4bc-abf4-655f-bf67-946fc0f9f25b/media/0/a.mp3" to "/storage/emulated/0/a.mp3",
            "/data/user/0/com.mail/cache/a.mp3" to "/data/user/0/com.mail/cache/a.mp3",   // another app's own: not readable, so copied
            "/storage/emulated/0/x/data/media/0/a.mp3" to "/storage/emulated/0/x/data/media/0/a.mp3",
            "pipe:[1234]" to "pipe:[1234]",
        )) assertEquals(opened, ours, OpenedFile.onStorage(opened))
    }

    @Test
    fun aCopysName() {
        assertEquals("song.mp3", OpenedFile.safeName("song.mp3"))
        assertEquals("song.mp3", OpenedFile.safeName("../../databases/song.mp3"))
        assertEquals("song.mp3", OpenedFile.safeName("C:\\Music\\song.mp3"))
        assertEquals("AB.flac", OpenedFile.safeName("A\u0000:\nB?.flac"))
        assertEquals("Björk – Jóga.mp3", OpenedFile.safeName("Björk – Jóga.mp3"))
        for (none in listOf(null, "", "..", "/", "...", "  ")) assertEquals("$none", "Opened file", OpenedFile.safeName(none))
        assertEquals("mp3", OpenedFile.safeName(".mp3"))
        for (c in listOf("x", "ö", "\uD83C\uDFB5")) {
            val long = OpenedFile.safeName(c.repeat(300) + ".flac")
            assertTrue(long, long.endsWith(".flac") && (long + ".part").toByteArray().size <= 255 && !long.contains('?'))
            assertEquals("no half a character", long, String(long.toByteArray()))
        }
    }
}
