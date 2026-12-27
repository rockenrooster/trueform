package dev.trueform.player

import dev.trueform.player.library.Scanner
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The scanner's pure rules (docs/plan/03-library-scanner.md T3); the walk itself is checked on a device (ScannerWalkTest). */
class ScannerTest {

    /** File.lastModified() gave whole seconds on some Android versions, milliseconds on others: one file, one date. */
    @Test
    fun datesOfTwoAndroidVersionsAgree() {
        assertTrue(Scanner.sameTime(1_700_000_123_456, 1_700_000_123_456))
        assertTrue(Scanner.sameTime(1_700_000_123_000, 1_700_000_123_456))
        assertTrue(Scanner.sameTime(1_700_000_123_456, 1_700_000_123_000))
        assertFalse(Scanner.sameTime(1_700_000_123_456, 1_700_000_123_457))   // both have milliseconds: another date
        assertFalse(Scanner.sameTime(1_700_000_123_000, 1_700_000_124_000))
        assertFalse(Scanner.sameTime(1_700_000_123_999, 1_700_000_124_000))
        // before 1970 the second still starts at its earlier end
        assertTrue(Scanner.sameTime(-1000, -500))
        assertFalse(Scanner.sameTime(0, -500))
        assertTrue(Scanner.sameTime(0, 500))
    }

    @Test
    fun whatLiesBelowAPlaceThatCouldNotBeListed() {
        val places = setOf("/s/Music/Locked", "/s/Music/a.mp3")
        assertTrue(Scanner.under("/s/Music/Locked", places))
        assertTrue(Scanner.under("/s/Music/Locked/x/y.flac", places))
        assertTrue(Scanner.under("/s/Music/a.mp3", places))
        assertFalse(Scanner.under("/s/Music/Locked2/x.flac", places))
        assertFalse(Scanner.under("/s/Music", places))
        assertFalse(Scanner.under("/s/Music/b.mp3", places))
        assertFalse(Scanner.under("", places))
        assertFalse(Scanner.under("/s/Music/Locked/x.flac", emptySet()))
    }
}
