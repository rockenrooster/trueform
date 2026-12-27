package dev.trueform.player

import dev.trueform.player.library.SmartList
import dev.trueform.player.settings.Category
import dev.trueform.player.ui.Dest
import dev.trueform.player.ui.Nav
import dev.trueform.player.ui.destOf
import dev.trueform.player.ui.saved
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The pages as Android keeps them while the app is ended in the background. */
class NavTest {
    @Test fun everyPageComesBack() {
        val pages = listOf(Dest.Library, Dest.Folder(12), Dest.Album("Greatest: Hits\u001ff:7"), Dest.Album("A\u001f"), Dest.Artist("AC/DC: live"), Dest.Artist(""),
            Dest.Playlist(3), Dest.Search, Dest.Settings(), Dest.Equalizer, Dest.Folders, Dest.Sync, Dest.SyncFolders, Dest.SyncReview) +
            SmartList.entries.map { Dest.Smart(it) } + Category.entries.map { Dest.Settings(it) }
        // a new kind of page has to be in this list: Dest.saved() does not compile without it, destOf() does
        assertEquals(Dest::class.java.permittedSubclasses?.size ?: Dest::class.java.declaredClasses.size, pages.map { it.javaClass }.toSet().size)
        for (d in pages) assertEquals(d, destOf(d.saved()))
    }

    @Test fun whatIsNotKnownIsLeftOut() {
        for (s in listOf("", "folder:", "folder:x", "playlist:", "smart:LOUDEST", "carousel", "carousel:3")) assertNull(s, destOf(s))
        assertEquals(Dest.Settings(null), destOf("settings:NO_SUCH"))
    }

    @Test fun theLibraryIsAlwaysAtTheBottom() {
        assertEquals(listOf(Dest.Library), Nav().stack.toList())
        assertEquals(listOf(Dest.Library, Dest.Folder(1), Dest.Folder(2)), Nav(listOf(Dest.Library, Dest.Folder(1), Dest.Folder(2)), "songs").stack.toList())
        assertEquals(listOf(Dest.Library, Dest.Search), Nav(listOf(Dest.Search)).stack.toList())   // the page below was not known
    }
}
