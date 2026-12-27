package dev.trueform.player

import dev.trueform.player.library.Album
import dev.trueform.player.library.LibraryRepo
import dev.trueform.player.library.Track
import dev.trueform.player.settings.AlbumSort
import dev.trueform.player.settings.SongSort
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.random.Random

/** How the Songs and Albums tabs are sorted, and who an album is by. */
class LibraryOrderTest {
    private var next = 1L
    private fun track(title: String, artist: String = "", album: String = "", no: Int = 0, disc: Int = 0, added: Long = 0, owner: String = "", folder: Long = 1) =
        Track(next++, "/m/$title.flac", folder, "$title.flac", title, artist, album, owner, "", 0, no, disc, 200_000, 44100, 16, 2, "flac", "flac", 0, null,
            null, null, null, null, null, 1, true, added, 0, 0, false)

    /** The order must not depend on the one the database gives: sorted from several shuffles. */
    private fun titles(by: SongSort, songs: List<Track>): List<String> =
        (0..9).map { songs.shuffled(Random(it)).sortedWith(LibraryRepo.songOrder(by)).map { t -> t.title } }.distinct().single()

    private val songs = listOf(
        track("Two of us", "Björk", "Vespertine", no = 10), track("One of us", "Björk", "Vespertine", no = 2),
        track("Second disc", "Björk", "Vespertine", no = 1, disc = 2), track("Early", "Björk", "Debut", no = 5),
        track("Untagged 10"), track("Untagged 9"), track("Alone", "Adele"), track("By nobody", "", "Debut", no = 1),
        track("Guest", "", "Album 2", owner = "Zebra"), track("Later", "Zebra", "Album 10"),
    )

    @Test fun songsByArtist() = assertEquals(
        listOf("Alone", "Early", "One of us", "Two of us", "Second disc", "Guest", "Later", "By nobody", "Untagged 9", "Untagged 10"),
        titles(SongSort.ARTIST, songs))   // an artist's songs as on the records; those without an artist last

    @Test fun songsByAlbum() {
        assertEquals(listOf("Guest", "Later", "By nobody", "Early", "One of us", "Two of us", "Second disc", "Alone", "Untagged 9", "Untagged 10"),
            titles(SongSort.ALBUM, songs))
        // two albums of one name in two folders are not mixed
        val twins = listOf(track("a1", "X", "Greatest Hits", no = 1, folder = 7), track("b1", "Y", "Greatest Hits", no = 1, folder = 8),
            track("a2", "X", "Greatest Hits", no = 2, folder = 7), track("b2", "Y", "Greatest Hits", no = 2, folder = 8))
        assertEquals(listOf("a1", "a2", "b1", "b2"), titles(SongSort.ALBUM, twins))
        // an album in a folder per disc stays in the order of the discs, whatever numbers the folders got
        val discs = listOf(track("d2", "X", "Set", no = 1, disc = 2, owner = "X", folder = 3), track("d1", "X", "Set", no = 1, disc = 1, owner = "X", folder = 9),
            track("d1b", "Y", "Set", no = 2, disc = 1, owner = "X", folder = 9))
        assertEquals(listOf("d1", "d1b", "d2"), titles(SongSort.ALBUM, discs))
    }

    @Test fun songsByTitleAndByDate() {
        assertEquals(listOf("Alone", "By nobody", "Early", "Guest", "Later", "One of us", "Second disc", "Two of us", "Untagged 9", "Untagged 10"),
            titles(SongSort.TITLE, songs))
        assertEquals(listOf("new", "same day, later", "same day", "old"),
            titles(SongSort.ADDED, listOf(track("old", added = 1), track("same day", added = 5), track("same day, later", added = 5), track("new", added = 9))))
    }

    @Test fun albums() {
        fun album(title: String, artist: String, year: Int, added: Long) = Album("$title/$artist", title, artist, year, 1, 0, 1, addedAt = added)
        val all = listOf(album("Vespertine", "Björk", 2001, 3), album("Debut", "Björk", 1993, 9), album("21", "Adele", 2011, 1),
            album("Yearless", "Zebra", 0, 5), album("Nameless", "", 1970, 7))   // no spaces: Java's collator skips them, Android's does not
        fun by(s: AlbumSort) = all.sortedWith(LibraryRepo.albumOrder(s)).map { it.title }
        assertEquals(listOf("21", "Debut", "Nameless", "Vespertine", "Yearless"), by(AlbumSort.TITLE))
        assertEquals(listOf("21", "Debut", "Vespertine", "Yearless", "Nameless"), by(AlbumSort.ARTIST))
        assertEquals(listOf("21", "Vespertine", "Debut", "Nameless", "Yearless"), by(AlbumSort.YEAR))
        assertEquals(listOf("Debut", "Nameless", "Yearless", "Vespertine", "21"), by(AlbumSort.ADDED))
    }

    @Test fun whoAnAlbumIsBy() {
        fun by(vararg songs: Pair<String, Int>) = LibraryRepo.albumArtist(songs.toList())
        assertEquals("Queen", by("Queen" to 7, "Queen feat. Bowie" to 5))
        assertEquals(LibraryRepo.VARIOUS, by("Queen" to 6, "Bowie" to 6))          // half is not more than half
        assertEquals(LibraryRepo.VARIOUS, by("Artist 1" to 1, "Artist 2" to 1, "Artist 7" to 1))
        assertEquals("Queen", by("" to 9, "Queen" to 1))                            // songs that name nobody don't count
        assertEquals("AC/DC", by("Ac/Dc" to 1, "AC/DC" to 3, "Guest" to 3))         // one artist in two spellings
        assertEquals("", by("" to 9)); assertEquals("", by())
        // the album's page agrees with the grid; an album artist tag says it
        assertEquals("Queen", LibraryRepo.artistOf(listOf(track("a", "Queen"), track("b", "Queen"), track("c", "Bowie"))))
        assertEquals("Sampler", LibraryRepo.artistOf(listOf(track("a", "Queen", owner = "Sampler"), track("b", "Bowie", owner = "Sampler"))))
    }

    /** A playlist's new order; null stands for a song whose file is missing. */
    @Test fun aPlaylistPutInOrder() {
        fun put(now: List<Long?>, wanted: List<Long>) = LibraryRepo.reordered(now, wanted).map { now[it] }
        assertEquals(listOf<Long?>(3, 1, 2), put(listOf(1, 2, 3), listOf(3, 1, 2)))
        assertEquals(listOf<Long?>(3, null, 1, 2, null), put(listOf(1, null, 2, 3, null), listOf(3, 1, 2)))   // the missing ones keep their places
        assertEquals(listOf(2, 0, 1), LibraryRepo.reordered(listOf(5L, 5L, 6L), listOf(6, 5, 5)))             // a song that is there twice
        assertEquals(listOf<Long?>(9, 2, 1), put(listOf(9, 1, 2), listOf(2, 1)))                              // 9 came in meanwhile: it stays
        assertEquals(listOf<Long?>(3, 1), put(listOf(1, 3), listOf(3, 7, 1)))                                 // 7 went meanwhile
        assertEquals(emptyList<Long?>(), put(emptyList(), listOf(1)))
        // whatever the order: nothing is lost, nothing is there twice
        val rnd = Random(7)
        repeat(300) {
            val now = List(rnd.nextInt(12)) { if (rnd.nextInt(4) == 0) null else rnd.nextLong(1, 6) }
            val order = LibraryRepo.reordered(now, now.filterNotNull().shuffled(rnd).drop(rnd.nextInt(2)))
            assertEquals(now.indices.toList(), order.sorted())
            now.forEachIndexed { i, id -> if (id == null) assertEquals(i, order[i]) }
        }
    }
}
