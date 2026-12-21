package dev.trueform.player

import dev.trueform.player.library.M3u
import org.junit.Assert.assertEquals
import org.junit.Test

class M3uTest {
    private val library = listOf("/storage/emulated/0/Music/Queen/A Night/01 One.flac", "/storage/emulated/0/Music/Queen/Live/01 One.flac",
        "/storage/emulated/0/Music/Björk/Jóga.mp3", "/storage/1234-ABCD/Music/Solo.ogg")
    private fun resolve(text: String, base: String = "") = M3u.resolve(text, base, library).map { it?.substringAfter("/Music/") }

    @Test fun aPlaylistFromThePc() = assertEquals(listOf("Queen/Live/01 One.flac", "Queen/A Night/01 One.flac", "Björk/Jóga.mp3", null, "Solo.ogg"),
        resolve("#EXTM3U\r\n#EXTINF:12,Queen - One\r\nD:\\Music\\Music\\Queen\\Live\\01 One.flac\r\nD:\\Music\\Music\\Queen\\A Night\\01 One.flac\r\n\r\n" +
            "E:\\björk\\JÓGA.mp3\r\nD:\\Music\\Gone.flac\r\nC:/Solo.ogg\r\n"))

    @Test fun relativeToItsFolder() = assertEquals(listOf("Queen/A Night/01 One.flac", "Queen/Live/01 One.flac", "Queen/A Night/01 One.flac"),
        resolve("01 One.flac\n../Live/01 One.flac\n./01%20One.flac", "Music/Queen/A Night"))

    @Test fun encodings() {
        assertEquals("Jóga", M3u.decode("\uFEFFJóga".toByteArray()))
        assertEquals("Jóga", M3u.decode("Jóga".toByteArray(charset("windows-1252"))))
    }
}
