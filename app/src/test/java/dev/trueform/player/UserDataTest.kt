package dev.trueform.player

import dev.trueform.player.library.UserData
import dev.trueform.player.library.UserData.Song
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class UserDataTest {
    private fun match(kept: List<Song>, songs: List<Song>) = UserData.match(kept, songs).associate { (k, t) -> k.path to t.path }

    @Test fun findsTheSongAgain() {
        val here = listOf(
            Song("/m/Queen/01 One.flac", 100, "One", "Queen", 200_000),
            Song("/m/New/02 Two.flac", 222, "Two", "Queen", 180_000),            // moved: same name and size
            Song("/m/Opus/Three.opus", 30, "Tréé", "Queen", 151_500),            // converted: same tags, 1.5 s longer
            Song("/m/Live/Four.flac", 44, "Four", "Queen", 400_000),             // another take: 100 s longer
            Song("/m/untagged.mp3", 5, "", "", 60_000),
        )
        val kept = listOf(
            Song("/m/Queen/01 One.flac", 999, "Something else", "", 1),          // the path decides
            Song("/m/Old/02 Two.flac", 222, "", "", 0),
            Song("/m/Three.flac", 300, "Tree", "queen", 150_000),
            Song("/m/Four.flac", 440, "Four", "Queen", 300_000),
            Song("/m/other.mp3", 6, "", "", 60_000),
        )
        assertEquals(mapOf("/m/Queen/01 One.flac" to "/m/Queen/01 One.flac", "/m/Old/02 Two.flac" to "/m/New/02 Two.flac",
            "/m/Three.flac" to "/m/Opus/Three.opus"), match(kept, here))
    }

    @Test fun aSongIsGivenOnce() {
        val here = listOf(Song("/m/b/x.flac", 7, "X", "Y", 100_000))
        val kept = listOf(Song("/m/a/x.flac", 7, "X", "Y", 100_000), Song("/m/b/x.flac", 1, "", "", 0))
        assertEquals(mapOf("/m/b/x.flac" to "/m/b/x.flac"), match(kept, here))   // the exact one, though it comes second
    }

    @Test fun theCopyReadsBack() {
        val songs = listOf(Song("/m/Jóga \"1\".flac", 5_000_000_000, "Jóga", "Björk", 305_000, 7, 1_700_000_000_000, 1_700_000_000_001))
        val lists = listOf(UserData.Playlist("Ünïcode / list", 5, listOf("/m/a", "/m/a", "/m/b")), UserData.Playlist("Empty", 6, emptyList()))
        assertEquals(songs to lists, UserData.fromJson(JSONObject(UserData.toJson(songs, lists).toString())))
        assertEquals(emptyList<Song>() to emptyList<UserData.Playlist>(), UserData.fromJson(JSONObject()))
    }
}
