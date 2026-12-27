package dev.trueform.player

import dev.trueform.player.library.Artwork
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.io.File
import kotlin.random.Random

class ArtworkTest {
    /** Cache files made before keep their names: a folder's picture read in part is called as when it was read whole. */
    @Test
    fun aPicturesNameFromItsBeginning() {
        assertEquals("6bd4d7c29aedc3e14dfbebc45a6df9b7118f7c5c", Artwork.hashOf("hello".toByteArray()))   // as released: SHA-1 of "5hello"
        val file = File.createTempFile("cover", ".jpg")
        try {
            for (size in intArrayOf(0, 1, 5000, 65535, 65536, 65537, 1_000_000)) {
                val bytes = Random(size).nextBytes(size)
                file.writeBytes(bytes)
                assertEquals("$size bytes", Artwork.hashOf(bytes), Artwork.hashOf(file))
            }
            val longer = Random(1).nextBytes(100_000)
            assertNotEquals(Artwork.hashOf(longer), Artwork.hashOf(longer.copyOf(99_999)))   // the length counts
        } finally { file.delete() }
    }
}
