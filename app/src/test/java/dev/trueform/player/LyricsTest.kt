package dev.trueform.player

import dev.trueform.player.library.Lyrics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Embedded lyrics (library/Lyrics.kt): LRC as taggers write it, and plain text. */
class LyricsTest {
    @Test fun lrc() {
        val l = Lyrics.parse(
            "[ti:Song]\r\n[ar:Someone]\r\n[offset:+250]\r\n[00:12.00]First line\r\n" +
                "[00:15.5][01:02.345]Chorus <00:15.70>with <00:16.10>words\r\n[00:20:50]Third\r\n[00:30.00]\r\n[00:31.00]\r\n[00:40]Last\r\n",
        )!!
        assertTrue(l.synced)
        assertEquals(
            listOf(11_750L to "First line", 15_250L to "Chorus with words", 20_250L to "Third", 29_750L to "",
                39_750L to "Last", 62_095L to "Chorus with words"),
            l.lines.map { it.timeMs to it.text },
        )
        assertEquals(-1, l.lineAt(11_000))
        assertEquals(0, l.lineAt(11_750))
        assertEquals(1, l.lineAt(20_000))
        assertEquals(3, l.lineAt(35_000))
        assertEquals(5, l.lineAt(600_000))
    }

    @Test fun plain() {
        val l = Lyrics.parse("\n[Chorus: Someone]\nOne\n\nTwo [00:01.00] in the middle\n\n")!!
        assertFalse(l.synced)
        assertEquals(listOf("[Chorus: Someone]", "One", "", "Two [00:01.00] in the middle"), l.lines.map { it.text })
        assertEquals(-1, l.lineAt(5_000))
        assertNull(Lyrics.parse(" \n\n"))
        assertNull(Lyrics.parse("[ar:Only a header]"))
    }

    @Test fun pickPrefersSynced() {
        assertTrue(Lyrics.pick(listOf("", "Plain words", "[00:01.00]Timed words"))!!.synced)
        assertEquals("Plain words", Lyrics.pick(listOf("Plain words", "More plain"))!!.lines.single().text)
        assertNull(Lyrics.pick(emptyList()))
    }
}
