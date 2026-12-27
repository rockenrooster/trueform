package dev.trueform.player.system

import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.system.Os
import android.util.Log
import java.io.File
import java.io.IOException

/** The file behind what another app opens with TrueForm (docs/plan/08-bluetooth-system.md T7). Reads and copies: off the main thread. */
object OpenedFile {
    private const val WEEK_MS = 7 * 24 * 3_600_000L

    /**
     * A path for [uri] that can be read, or null. The file's own wherever it can be told, so it plays with its folder: the media
     * store has it in a column; a document provider (Android's Files) has not, but the descriptor it opens knows it. Content
     * that is no file here (a mail's attachment, a cloud drive) is copied to the cache and played from there.
     */
    fun path(context: Context, uri: Uri): String? = when (uri.scheme) {
        "file" -> uri.path?.takeIf(::readable)
        "content" -> column(context, uri, MediaStore.MediaColumns.DATA)?.takeIf(::readable) ?: described(context, uri) ?: copied(context, uri)
        else -> null
    }

    private fun readable(path: String) = File(path).let { it.isFile && it.canRead() }

    private fun column(context: Context, uri: Uri, name: String): String? = runCatching {
        // by its name: some providers answer with columns of their own
        context.contentResolver.query(uri, arrayOf(name), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(c.getColumnIndexOrThrow(name)) else null }
    }.getOrNull()

    private fun described(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.openFileDescriptor(uri, "r")?.use { fd ->
            onStorage(Os.readlink("/proc/self/fd/${fd.fd}")).takeIf { readable(it) && File(it).length() == fd.statSize }
        }
    }.getOrNull()

    private fun copied(context: Context, uri: Uri): String? {
        val dir = File(context.cacheDir, "opened")
        val now = System.currentTimeMillis()
        dir.listFiles()?.forEach { if (now - it.lastModified() > WEEK_MS) it.deleteRecursively() }
        // a folder for each source: two attachments called "song.mp3" stay apart, one opened twice is one copy
        val file = File(File(dir, Integer.toHexString(uri.toString().hashCode())), safeName(column(context, uri, OpenableColumns.DISPLAY_NAME)))
        val part = File(file.path + ".part")
        return runCatching {
            file.parentFile!!.mkdirs()
            val from = context.contentResolver.openInputStream(uri) ?: throw IOException("nothing to read")
            from.use { i -> part.outputStream().use { i.copyTo(it) } }
            if (!part.renameTo(file)) throw IOException("the copy can't be placed")
            file.path
        }.onFailure { part.delete(); Log.w("TFOPEN", "no copy of $uri", it) }.getOrNull()
    }

    private val MOUNTS = listOf(
        Regex("^/data/media/(\\d+)/") to "/storage/emulated/$1/",
        Regex("^/mnt/expand/[^/]+/media/(\\d+)/") to "/storage/emulated/$1/",
        Regex("^/mnt/(?:user|pass_through|installer|androidwritable)/\\d+/") to "/storage/",
        Regex("^/mnt/(?:runtime/[^/]+|media_rw)/") to "/storage/",
    )

    /** An open file's own path as apps see it: providers open files through other mounts of the same storage. */
    fun onStorage(path: String): String = MOUNTS.firstOrNull { it.first.containsMatchIn(path) }?.let { (mount, to) -> mount.replaceFirst(path, to) } ?: path

    /** A name for the copy out of what the other app calls it: no folders, no odd characters, not too long; the ending stays. */
    fun safeName(name: String?): String {
        val n = name.orEmpty().substringAfterLast('/').substringAfterLast('\\').filter { it >= ' ' && it !in "\"*:<>?|\u007f" }.trim().trimStart('.')
        val dot = n.lastIndexOf('.').takeIf { it > 0 && n.length - it <= 8 } ?: n.length
        var base = n.substring(0, dot)
        while (base.toByteArray().size > 180) base = base.dropLast(1)   // the file system takes 255 bytes
        return base.trimEnd { it.isSurrogate() && !it.isLowSurrogate() }.ifBlank { "Opened file" } + n.substring(dot)
    }
}
