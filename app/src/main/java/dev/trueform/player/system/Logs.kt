package dev.trueform.player.system

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.content.FileProvider
import androidx.media3.common.util.UnstableApi
import dev.trueform.player.AppGraph
import dev.trueform.player.settings.S
import kotlinx.coroutines.launch
import java.io.File
import java.util.Date

/**
 * Crash capture and "Export logs" (docs/plan/11-testing-hardening.md, Hardening 1): the last crash's stack trace and
 * state go to filesDir/last-crash.txt; the export shares it with the cast log and Android's own record of why the app last
 * stopped (native crashes and kills leave no other trace). No network, no analytics.
 */
object Logs {
    fun crashFile(context: Context) = File(context.filesDir, "last-crash.txt")

    fun install(context: Context, state: () -> String) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            runCatching {
                crashFile(context).writeText("TrueForm crashed on thread ${thread.name} at ${java.util.Date()}\n\n" +
                    android.util.Log.getStackTraceString(e) + "\n\nState: " + runCatching(state).getOrDefault("?"))
            }
            previous?.uncaughtException(thread, e)
        }
    }

    /** The last times Android saw the app's process end, the latest first (Android 11 and later). */
    private fun stops(context: Context): List<ApplicationExitInfo> = if (Build.VERSION.SDK_INT < 30) emptyList() else runCatching {
        context.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(null, 0, 8)
    }.getOrDefault(emptyList())

    /**
     * When the app last closed through a fault of its own: its crash file, or a native crash or an ANR in Android's record; 0
     * for never. The record goes back weeks: only what happened to the version installed now counts, not a fault long gone.
     */
    fun lastFault(context: Context): Long {
        val ofFile = crashFile(context).lastModified()
        if (Build.VERSION.SDK_INT < 30) return ofFile
        val installed = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        return maxOf(ofFile, stops(context).filter {
            (it.reason == ApplicationExitInfo.REASON_CRASH_NATIVE || it.reason == ApplicationExitInfo.REASON_ANR) && it.timestamp > installed
        }.maxOfOrNull { it.timestamp } ?: 0L)
    }

    /** [ApplicationExitInfo]'s reasons in words; by number, as the later ones have no name on every Android version. */
    fun inWords(reason: Int, status: Int): String = when (reason) {
        1 -> "it ended by itself"
        2 -> "ended by signal $status"
        3 -> "the phone needed the memory"
        4 -> "a crash"
        5 -> "a crash in native code (signal $status)"
        6 -> "it did not respond"
        7 -> "it could not start"
        8 -> "a permission changed"
        9 -> "it used too much of the phone"
        10 -> "closed by the phone's user"
        11 -> "the phone's user was signed out"
        12 -> "a part of Android it needs ended"
        13 -> "ended by Android"
        14 -> "ended while asleep in the background"
        15 -> "it was turned off or changed"
        16 -> "it was updated"
        else -> "reason $reason"
    }

    @UnstableApi
    fun runAction(g: AppGraph, key: String, context: Context): Boolean {
        if (key != S.exportLogs.key) return false
        g.io.launch { runCatching { export(context) }.onFailure { Log.w("TFLOGS", "not exported", it) } }
        return true
    }

    private fun export(context: Context) {
        val dir = File(context.cacheDir, "logs").apply { mkdirs() }
        val out = File(dir, "trueform-logs.txt")
        out.bufferedWriter().use { w ->
            w.write("TrueForm logs\n\n")
            crashFile(context).takeIf { it.exists() }?.let { w.write(it.readText()); w.write("\n\n") }
            if (Build.VERSION.SDK_INT >= 30) stops(context).takeIf { it.isNotEmpty() }?.let { all ->
                w.write("Why TrueForm last stopped:\n")
                for (s in all) w.write("${Date(s.timestamp)}: ${inWords(s.reason, s.status)}${s.description?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""}\n")
                w.write("\n")
            }
            File(context.filesDir, "cast.log").takeIf { it.exists() }?.let { w.write("Cast log:\n"); w.write(it.readText()) }
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", out)
        context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share logs")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
