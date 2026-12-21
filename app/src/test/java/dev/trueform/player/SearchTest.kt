package dev.trueform.player

import dev.trueform.player.library.Album
import dev.trueform.player.library.Artist
import dev.trueform.player.library.SearchIndex
import dev.trueform.player.library.Track
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchTest {
    private var next = 1L
    private fun track(title: String, artist: String, album: String = "", plays: Int = 0, up: Boolean = false, file: String = "$title.flac") =
        Track(next++, "/m/$file", 1, file, title, artist, album, "", "", 0, 0, 0, 200_000, 44100, 16, 2, "flac", "flac", 0, null,
            null, null, null, null, null, 1, true, 0, plays, 0, up)

    private val tracks = listOf(
        track("Radio Ga Ga", "Queen", "The Works"), track("Bohemian Rhapsody", "Queen", "A Night at the Opera"),
        track("Jóga", "Björk", "Homogenic"), track("Don't Stop", "Fleetwood Mac", "Rumours"), track("Thunderstruck", "AC/DC"),
        track("My Love Is Your Love", "Whitney Houston"), track("Love", "Lana Del Rey"), track("Lovely Day", "Bill Withers"),
        track("Glove", "Nobody"), track("Love Me Do", "The Beatles", plays = 9), track("Love Me Tender", "Elvis Presley"),
        track("", "", file = "07 Plain Wave.wma"), track("Sorgens Kammer", "Dimmu Borgir", "Stormblåst"), track("Røyksopp Forever", "Röyksopp"),
    )
    private val index = SearchIndex(tracks, listOf(Album("k", "Homogenic", "Björk", 1997, 1, 0, 3)), listOf(Artist("Björk", 1, 1, 3), Artist("Queen", 2, 2, 1)), emptyList())
    private fun titles(q: String) = index.search(q).tracks.map { it.displayTitle }

    @Test fun wordsInAnyOrderAcrossFields() {
        assertEquals(listOf("Bohemian Rhapsody"), titles("queen bohemian"))
        assertEquals(listOf("Bohemian Rhapsody"), titles("rhap opera"))
        assertEquals(setOf("Radio Ga Ga", "Bohemian Rhapsody"), titles("QUEEN").toSet())
        assertEquals(emptyList<String>(), titles("queen thunder"))
    }

    @Test fun accentsAndPunctuationDoNotMatter() {
        assertEquals(listOf("Jóga"), titles("bjork joga"))
        assertEquals(listOf("Jóga"), titles("Björk"))
        assertEquals("Björk", index.search("bjork").artists.single().name)
        assertEquals("Homogenic", index.search("bjork").albums.single().title)
        assertEquals(listOf("Don't Stop"), titles("dont stop"))
        assertEquals(listOf("Don't Stop"), titles("don’t stop"))
        assertEquals(listOf("Thunderstruck"), titles("ac/dc"))
        assertEquals(listOf("Thunderstruck"), titles("acdc"))
        assertEquals(listOf("Sorgens Kammer"), titles("stormblast"))
        assertEquals(listOf("Røyksopp Forever"), titles("royksopp"))
        assertEquals(listOf("07 Plain Wave"), titles("plain wave"))
    }

    @Test fun theClosestTitleFirst() {
        // itself; then titles starting so, the most played first; then a word starting so; then inside a word
        assertEquals(listOf("Love", "Love Me Do", "Love Me Tender", "Lovely Day", "My Love Is Your Love", "Glove"), titles("love"))
        assertEquals(1, index.search("love", 1).tracks.size)
    }

    @Test fun nothingTyped() {
        assertTrue(index.search("  ").isEmpty)
        assertTrue(index.search("?").isEmpty)
    }
}
