package dev.trueform.player

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.trueform.player.audio.NativeDecoder
import dev.trueform.player.system.OpenedFile
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** "Open with TrueForm" for content that is no file here ([PipeProvider]): a copy in the cache (08-bluetooth-system.md T7). */
@RunWith(AndroidJUnit4::class)
class OpenedFileDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context = inst.targetContext
    private val copies = File(context.cacheDir, "opened")

    @Before @After fun clear() { copies.deleteRecursively() }

    private fun opened(what: String) = OpenedFile.path(context, Uri.parse("content://dev.trueform.player.test.pipe/$what"))

    @Test
    fun contentThatIsNoFileIsCopied() {
        val path = opened("mail/1")!!
        assertEquals("Sent by mail.mp3", File(path).name)
        assertEquals("inside the cache, whatever its name says", copies.canonicalFile, File(path).canonicalFile.parentFile!!.parentFile)
        assertArrayEquals(inst.context.assets.open("media/tone_v2.mp3").use { it.readBytes() }, File(path).readBytes())
        NativeDecoder.open(path).use { assertTrue(it.read() > 0) }
        assertEquals("opened again: the same copy", path, opened("mail/1"))
        assertNotEquals("another one of the same name", path, opened("mail/2"))
        assertEquals(2, copies.listFiles()!!.size)
    }

    @Test
    fun oldCopiesGo() {
        val old = File(opened("mail/1")!!)
        val recent = File(opened("mail/2")!!)
        assertTrue(old.parentFile!!.setLastModified(System.currentTimeMillis() - 8 * 24 * 3_600_000L))
        opened("mail/3")
        assertFalse(old.exists())
        assertTrue(recent.exists())
    }

    @Test
    fun whatCannotBeReadIsRefused() {
        assertNull(opened("gone"))
        assertTrue(copies.walkTopDown().none { it.isFile })
        assertNull(OpenedFile.path(context, Uri.parse("file:///data/nowhere.mp3")))
        assertNull(OpenedFile.path(context, Uri.parse("https://example.invalid/a.mp3")))
    }
}
