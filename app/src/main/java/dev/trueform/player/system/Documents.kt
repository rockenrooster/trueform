package dev.trueform.player.system

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import java.io.IOException

/** Files picked or placed on Android's own file pages. Reads and writes: off the main thread. */
object Documents {
    fun name(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull()

    /** Writes [text] to the file placed at [uri], and says in words how it went. */
    fun export(context: Context, uri: Uri, text: () -> String): String = try {
        val bytes = text().toByteArray()   // before the file is touched
        // "wt": a file that is there already is written anew, not over its start; not every provider knows the mode
        val out = runCatching { context.contentResolver.openOutputStream(uri, "wt") }.getOrNull() ?: context.contentResolver.openOutputStream(uri)
        (out ?: throw IOException("the file can't be opened")).use { it.write(bytes) }
        "Exported \"${name(context, uri) ?: "the file"}\""
    } catch (e: Exception) {
        Log.w("TFEXPORT", "not written: $uri", e)
        "Not exported: ${e.message ?: e.javaClass.simpleName}"
    }
}
