package dev.trueform.player.ui.sync

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import android.os.Build
import android.os.Environment
import android.os.StatFs
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.util.UnstableApi
import dev.trueform.player.AppGraph
import dev.trueform.player.BuildConfig
import dev.trueform.player.library.NaturalOrder
import dev.trueform.player.settings.Category
import dev.trueform.player.sync.SyncEngine
import dev.trueform.player.sync.SyncEngine.Decision
import dev.trueform.player.sync.SyncEngine.Problem
import dev.trueform.player.sync.SyncJob
import dev.trueform.player.sync.SyncPlanner
import dev.trueform.player.sync.SyncPlanner.Kind
import dev.trueform.player.ui.Dest
import dev.trueform.player.ui.UiActions
import dev.trueform.player.ui.components.ContentPadding
import dev.trueform.player.ui.components.IconBtn
import dev.trueform.player.ui.components.LocalGraph
import dev.trueform.player.ui.components.PillButton
import dev.trueform.player.ui.components.T
import dev.trueform.player.ui.components.TextBtn
import dev.trueform.player.ui.components.TfIcons
import dev.trueform.player.ui.components.plural
import dev.trueform.player.ui.sheets.SheetKind
import dev.trueform.player.ui.theme.Tf
import dev.trueform.player.ui.theme.tfClickable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Music sync screens (docs/plan/12-sync.md section 7, docs/design/sync-mockup.html). */

private fun human(b: Long) = SyncEngine.human(b)

private fun songs(n: Int) = "$n ${if (n == 1) "file" else "files"}"

/** "just now", "4 min ago", "yesterday at 21:14" … */
private fun ago(ms: Long): String {
    if (ms <= 0) return "never"
    val d = (System.currentTimeMillis() - ms) / 60_000
    return when {
        d < 1 -> "just now"
        d < 60 -> "$d min ago"
        d < 24 * 60 -> "${d / 60} h ago"
        d < 48 * 60 -> "yesterday at " + java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(ms)
        else -> "${d / (24 * 60)} days ago"
    }
}

/** "Internal storage › Music" for a phone folder; [short]: without the phone's own storage ("Music", "SD card › Music"). */
@Composable
private fun pretty(path: String, short: Boolean = false): String {
    val ctx = LocalContext.current
    val vol = remember(path) { dev.trueform.player.library.StorageRoots.volumes(ctx).filter { path == it.path || path.startsWith(it.path + "/") }.maxByOrNull { it.path.length } }
    if (vol == null) return path
    val parts = path.removePrefix(vol.path).trim('/').split('/').filter { it.isNotEmpty() }
    return (if (short && vol.primary && parts.isNotEmpty()) parts else listOf(vol.label) + parts).joinToString(" › ")
}

private enum class Tone { GOOD, BUSY, WAIT, BAD }

@Composable
private fun Hero(tone: Tone, icon: ImageVector, title: String, detail: String, progress: Float? = null, extra: String? = null,
                 buttons: (@Composable RowScope.() -> Unit)? = null) {
    val c = Tf.colors
    val col = when (tone) { Tone.GOOD -> c.positive; Tone.BUSY -> c.accent; Tone.WAIT -> c.textSecondary; Tone.BAD -> c.danger }
    val shape = RoundedCornerShape(14.dp)
    Column(Modifier.fillMaxWidth().clip(shape).background(if (tone == Tone.WAIT) c.surface1 else col.copy(alpha = 0.09f))
        .border(1.dp, if (tone == Tone.WAIT) c.outline else col.copy(alpha = 0.32f), shape).padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(icon, null, Modifier.size(26.dp), tint = col)
            T(title, Tf.type.title.copy(fontSize = 18.sp), maxLines = 2)
        }
        T(detail, Tf.type.body.copy(fontSize = 13.sp, lineHeight = 18.sp), c.textSecondary, maxLines = 5)
        if (progress != null) Bar(progress)
        if (extra != null) T(extra, Tf.type.caption, c.textSecondary, maxLines = 2)
        if (buttons != null) Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), content = buttons)
    }
}

@Composable
private fun Bar(fraction: Float, color: Color = Tf.colors.accent) {
    Box(Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)).background(Tf.colors.surface3)) {
        Box(Modifier.fillMaxWidth(fraction.coerceIn(0.02f, 1f)).fillMaxHeight().background(color))
    }
}

@Composable
private fun Card(content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(14.dp)
    Column(Modifier.fillMaxWidth().clip(shape).background(Tf.colors.surface1).border(1.dp, Tf.colors.outline, shape), content = content)
}

@Composable
private fun Stat(label: String, value: String, first: Boolean = false) {
    val c = Tf.colors
    if (!first) Box(Modifier.fillMaxWidth().height(1.dp).background(c.outline))
    Row(Modifier.fillMaxWidth().heightIn(min = 40.dp).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        T(label, Tf.type.body.copy(fontSize = 13.sp), c.textSecondary, Modifier.weight(1f))
        T(value, Tf.type.label.copy(fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"))
    }
}

@Composable
private fun LinkRow(icon: ImageVector, title: String, value: String, first: Boolean = false, onClick: () -> Unit) {
    val c = Tf.colors
    if (!first) Box(Modifier.fillMaxWidth().height(1.dp).background(c.outline))
    Row(Modifier.fillMaxWidth().heightIn(min = 54.dp).tfClickable(onClick = onClick).padding(start = 14.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(icon, null, Modifier.size(22.dp), tint = c.textSecondary)
        Column(Modifier.weight(1f)) {
            T(title, Tf.type.rowTitle.copy(fontSize = 14.sp))
            T(value, Tf.type.caption, c.textSecondary)
        }
        Icon(TfIcons.ChevronRight, null, Modifier.size(20.dp), tint = c.textTertiary)
    }
}

/** An outlined pill in the danger colour, for the one action that deletes on the PC. */
@Composable
private fun DangerPill(text: String, onClick: () -> Unit) {
    val c = Tf.colors
    Row(Modifier.height(36.dp).clip(RoundedCornerShape(50)).border(1.dp, c.danger.copy(alpha = 0.6f), RoundedCornerShape(50))
        .tfClickable(scale = true, onClick = onClick).padding(start = 10.dp, end = 14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(TfIcons.Delete, null, Modifier.size(20.dp), tint = c.danger)
        T(text, Tf.type.label.copy(fontWeight = FontWeight.SemiBold), c.danger)
    }
}

@Composable
private fun TopRow(title: String, sub: String? = null, onBack: () -> Unit, end: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        IconBtn(TfIcons.Back, "Back", onClick = onBack)
        Column(Modifier.weight(1f).padding(start = 4.dp)) {
            T(title, Tf.type.title)
            if (sub != null) T(sub, Tf.type.caption, Tf.colors.textSecondary)
        }
        end()
    }
}

// --- the library's pill and line -------------------------------------------------------------------------------------

/** Beside the update pill, only when something waits for the owner (decisions, or sync paused). */
@UnstableApi
@Composable
fun SyncPill(actions: UiActions) {
    val g = LocalGraph.current
    val s by g.sync.state.collectAsState()
    if (!s.paired) return
    val groups = remember(s.decisions) { s.decisions.groupBy { Triple(it.kind, it.library, SyncPlanner.parentOf(it.path)) }.size }
    when {
        groups > 0 -> PillButton("$groups to review", TfIcons.Refresh, primary = true) { actions.open(Dest.SyncReview) }
        s.askRemove != null || (s.problem != null && s.problem != Problem.UNREACHABLE) ->
            PillButton("Sync paused", TfIcons.Warning, primary = false) { actions.open(Dest.Sync) }
    }
}

/** Under the tabs while copying, like the scan line. */
@UnstableApi
@Composable
fun SyncLine() {
    val g = LocalGraph.current
    val c = Tf.colors
    val s by g.sync.state.collectAsState()
    val p = s.progress ?: return
    if (!s.running || s.doing != "Copying") return
    Column(Modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth().height(2.dp).background(c.surface3)) {
            val f = if (p.bytesTotal > 0) p.bytesDone.toFloat() / p.bytesTotal else p.done.toFloat() / p.total.coerceAtLeast(1)
            Box(Modifier.fillMaxWidth(f.coerceIn(0.02f, 1f)).height(2.dp).background(c.accent))
        }
        T("Syncing with ${s.serverName.ifBlank { "your PC" }} · ${"%,d".format(p.done + 1)} of ${"%,d".format(p.total)} · ${human(p.bytesDone)} of ${human(p.bytesTotal)}",
            Tf.type.caption, c.textSecondary, Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
    }
}

// --- Sync -------------------------------------------------------------------------------------------------------------

@UnstableApi
@Composable
fun SyncScreen(actions: UiActions) {
    val g = LocalGraph.current
    val c = Tf.colors
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val s by g.sync.state.collectAsState()
    val pending by g.sync.pendingLink.collectAsState()
    LaunchedEffect(Unit) { g.sync.refresh() }
    if (!s.paired || pending != null) {
        PairScreen(actions)
        return
    }
    val server = s.serverName.ifBlank { "your PC" }
    fun syncNow() = SyncJob.syncNow(ctx, g.settings)
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        TopRow("Sync", onBack = { actions.back() }) {
            IconBtn(TfIcons.History, "Sync log") {
                scope.launch {
                    val lines = withContext(Dispatchers.IO) { g.sync.logLines() }
                    val fmt = java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.getDefault())
                    actions.sheet(SheetKind.Message("Sync log", lines.joinToString("\n") { "${fmt.format(it.first)}  ${it.second}" }.ifEmpty { "Nothing yet." },
                        copy = lines.isNotEmpty()))
                }
            }
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val p = s.progress
            val ask = s.askRemove
            when {
                s.running -> Hero(Tone.BUSY, TfIcons.Refresh,
                    if (p != null && s.doing == "Copying") "Syncing ${"%,d".format(p.done + 1)} of ${"%,d".format(p.total)}" else s.doing.ifBlank { "Syncing" },
                    p?.current?.replace("/", " › ") ?: "With $server",
                    progress = p?.let { if (it.bytesTotal > 0) it.bytesDone.toFloat() / it.bytesTotal else it.done.toFloat() / it.total.coerceAtLeast(1) },
                    extra = p?.takeIf { it.bytesTotal > 0 }?.let { "${human(it.bytesDone)} of ${human(it.bytesTotal)}. It keeps going if you leave the app." })
                ask != null -> Hero(Tone.BUSY, TfIcons.Warning, "Your PC removed ${plural(ask.first, "file")}",
                    "Including ${ask.second.joinToString(", ").replace("/", " › ")}. Remove them from this phone too?") {
                    PillButton("Remove from phone", null, primary = true) { g.sync.approveRemovals() }
                    PillButton("Not now", null, primary = false) { actions.back() }
                }
                s.problem == Problem.NO_ACCESS -> Hero(Tone.BAD, TfIcons.Lock, "Allow All files access",
                    "TrueForm needs it to place and update music files, also the copies another app (like Syncthing) made.") {
                    PillButton("Allow", null, primary = true) {
                        runCatching { ctx.startActivity(Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${ctx.packageName}"))) }
                    }
                }
                s.problem == Problem.UNREACHABLE -> Hero(Tone.BAD, TfIcons.Computer, "Can't reach $server",
                    "Last synced ${ago(s.lastSync)}. TrueForm tries again by itself.") { PillButton("Try again", TfIcons.Refresh, primary = false) { syncNow() } }
                s.problem == Problem.OFF -> Hero(Tone.BAD, TfIcons.Computer, "Music sync is off on $server", "${s.problemText} Your music stays on this phone meanwhile.")
                s.problem == Problem.STORAGE -> Hero(Tone.BAD, TfIcons.Warning, "Phone storage nearly full", s.problemText) {
                    PillButton("Folders to sync", TfIcons.Folder, primary = false) { actions.open(Dest.SyncFolders) }
                }
                s.problem != null -> Hero(Tone.BAD, TfIcons.Warning, "Sync stopped", s.problemText) { PillButton("Try again", TfIcons.Refresh, primary = false) { syncNow() } }
                s.libraries == 0 -> Hero(Tone.WAIT, TfIcons.Folder, "Choose what to sync", "Pick the music on $server this phone should keep a copy of.") {
                    PillButton("Folders to sync", TfIcons.Folder, primary = true) { actions.open(Dest.SyncFolders) }
                }
                s.offline.isNotEmpty() -> Hero(Tone.BAD, TfIcons.Warning, "${s.offline.first()} is offline on $server",
                    "Its drive isn't connected. The rest keeps syncing; it waits until the drive is back.")
                s.indexing > 0 -> Hero(Tone.WAIT, TfIcons.Info, "Your PC is still reading your music",
                    "${"%,d".format(s.indexing)} files to go. Copying starts as soon as it's done.")
                s.waiting > 0 -> Hero(Tone.WAIT, TfIcons.Download, "${songs(s.waiting)} to copy",
                    "${human(s.waitingBytes)}. Sync starts by itself on Wi-Fi, or now.") {
                    PillButton("Sync now", TfIcons.Refresh, primary = true) { syncNow() }
                    PillButton("Folders", TfIcons.Folder, primary = false) { actions.open(Dest.SyncFolders) }
                }
                else -> Hero(Tone.GOOD, TfIcons.Check, "Up to date with $server",
                    "${songs(s.synced)} · ${human(s.syncedBytes)} on this phone. Checked ${ago(s.lastSync)}.") {
                    PillButton("Sync now", TfIcons.Refresh, primary = true) { syncNow() }
                    PillButton("Folders", TfIcons.Folder, primary = false) { actions.open(Dest.SyncFolders) }
                }
            }
            val groups = remember(s.decisions) { s.decisions.groupBy { Triple(it.kind, it.library, SyncPlanner.parentOf(it.path)) }.size }
            if (groups > 0) {
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(c.accentDim).tfClickable { actions.open(Dest.SyncReview) }
                    .padding(start = 14.dp, end = 12.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Box(Modifier.size(28.dp).clip(CircleShape).background(c.accent), contentAlignment = Alignment.Center) {
                        T("$groups", Tf.type.label.copy(fontWeight = FontWeight.Bold), c.onAccent)
                    }
                    Column(Modifier.weight(1f)) {
                        T("Changes on this phone need your decision", Tf.type.rowTitle.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold), maxLines = 2)
                        T("Your PC changes only when you choose.", Tf.type.caption, c.textSecondary)
                    }
                    PillButton("Review", null, primary = true) { actions.open(Dest.SyncReview) }
                }
            }
            Card {
                fun n(v: Long) = "%,d".format(v)   // 2,000 rather than 2000
                Stat("On this phone and in sync", "${n(s.synced.toLong())} · ${human(s.syncedBytes)}", first = true)
                Stat("Waiting to copy", if (s.waiting == 0) "0" else "${n(s.waiting.toLong())} · ${human(s.waitingBytes)}")
                Stat("Only on this phone", if (s.phoneOnly == 0) "0" else "${n(s.phoneOnly.toLong())} · ${human(s.phoneOnlyBytes)}")
                Stat("On your PC only", if (s.pcOnly == 0L) "0" else "${n(s.pcOnly)} · ${human(s.pcOnlyBytes)}")
            }
            Card {
                LinkRow(TfIcons.Folder, "Folders to sync", "${s.libraries} of the PC's music libraries", first = true) { actions.open(Dest.SyncFolders) }
                LinkRow(TfIcons.Timer, "When to sync", "Automatic, mobile data, charging, the removal limit") { actions.open(Dest.Settings(Category.SYNC)) }
                LinkRow(TfIcons.Computer, "PC", "$server · paired ${ago(g.sync.conf.pairedAt)}") {
                    actions.sheet(SheetKind.Message("Unpair from $server?",
                        "This phone stops syncing with $server. The music on it stays where it is. To pair again, use a new code from Cloudform (Settings → Music sync → Pair a phone).",
                        "Unpair") {
                        scope.launch {
                            g.sync.unpair()
                            SyncJob.cancelAll(ctx)
                        }
                    })
                }
            }
        }
    }
}

// --- pairing ----------------------------------------------------------------------------------------------------------

@UnstableApi
@Composable
private fun PairScreen(actions: UiActions) {
    val g = LocalGraph.current
    val c = Tf.colors
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val pending by g.sync.pendingLink.collectAsState()
    var link by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    // the PC's QR code, read in the app (Cloudform's app does the same); a code read once is handled once
    var scanning by remember { mutableStateOf(false) }
    var handled by remember { mutableStateOf(false) }
    val askCamera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        scanning = ok
        if (!ok) error = "TrueForm needs the camera to read the code. Or paste the link below."
    }
    fun scan() {
        error = null
        handled = false
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) scanning = true
        else askCamera.launch(Manifest.permission.CAMERA)
    }
    fun pair(l: String) = scope.launch {
        busy = true
        error = null
        try {
            g.sync.pair(l, "${Build.MANUFACTURER} ${Build.MODEL}".trim(), BuildConfig.VERSION_NAME, BuildConfig.BUILD_NUMBER.toLong())
            SyncJob.schedule(ctx, g.settings, true)
            actions.back()
            actions.open(Dest.Sync)
            actions.open(Dest.SyncFolders)
            // plan 6.4: battery managers (OnePlus's above all) stop background sync unless the app is exempt
            if (!ctx.getSystemService(android.os.PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName))
                actions.sheet(SheetKind.Message("Syncing in the background", "So sync can run while the screen is off, let TrueForm run " +
                    "without battery restrictions. On OnePlus and Oppo phones, also allow background activity in the app's battery " +
                    "settings; on Samsung, set the app's battery use to Unrestricted.", "Allow") { dev.trueform.player.cast.CastUi.requestBattery(ctx) })
        } catch (e: Exception) {
            error = e.message ?: "Pairing didn't work."
        } finally {
            busy = false
        }
    }
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        TopRow("Sync", onBack = { g.sync.pendingLink.value = null; actions.back() })
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (!scanning) {   // while the camera is on, it sits at the top
                Box(Modifier.size(72.dp).clip(RoundedCornerShape(22.dp)).background(Brush.linearGradient(listOf(c.waveLow, c.waveMid, c.waveHigh))),
                    contentAlignment = Alignment.Center) { Icon(TfIcons.Refresh, null, Modifier.size(38.dp), tint = c.bg) }
                T("Sync with your PC", Tf.type.display.copy(fontSize = 26.sp, lineHeight = 32.sp), maxLines = 2)
                T("Your PC keeps the master copy of your music. TrueForm copies the folders you choose and keeps them up to date.",
                    Tf.type.body.copy(fontSize = 15.sp, lineHeight = 22.sp), c.textSecondary, maxLines = 5)
                Promise(TfIcons.Computer, "Changes on your PC reach this phone by themselves.")
                Promise(TfIcons.Phone, "Changes on this phone wait for your OK before they touch the PC.")
                Promise(TfIcons.Delete, "Nothing on the PC is deleted without asking, and deleted files wait in Cloudform's Trash for 30 days.")
            }
            val p = pending
            if (p != null) {
                val host = remember(p) { g.sync.parseLink(p)?.first?.let { Uri.parse(it).host } }
                Card {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        T(if (host != null) "Pair with the PC at $host?" else "That pairing link isn't complete.", Tf.type.rowTitle.copy(fontWeight = FontWeight.SemiBold), maxLines = 2)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (host != null) PillButton(if (busy) "Pairing…" else "Pair", null, primary = true) { if (!busy) pair(p) }
                            PillButton("Cancel", null, primary = false) { g.sync.pendingLink.value = null }
                        }
                    }
                }
            } else {
                Card {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Step(1, "On your PC, open Cloudform and choose Settings › Music sync › Pair a phone.")
                        Step(2, "Scan the code it shows with this phone.")
                        if (scanning) {
                            Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(12.dp)).background(Color.Black)) {
                                QrScanner(onCode = { text ->
                                    when {
                                        handled -> Unit
                                        g.sync.parseLink(text) != null -> { handled = true; scanning = false; pair(text) }
                                        text.startsWith("cloudform://") -> error = "That code is for Cloudform's photo app. For TrueForm, choose Settings › Music sync › Pair a phone in Cloudform."
                                        else -> error = "That isn't a TrueForm pairing code."
                                    }
                                }, Modifier.fillMaxSize())
                            }
                            PillButton("Stop scanning", null, primary = false) { scanning = false }
                        } else {
                            PillButton(if (busy) "Pairing…" else "Scan the code", null, primary = true) { if (!busy) scan() }
                        }
                    }
                }
                T("Or paste a pairing link (trueform://pair…), from another scanner app, say:", Tf.type.label, c.textSecondary, maxLines = 2)
                Box(Modifier.fillMaxWidth().height(48.dp).clip(RoundedCornerShape(12.dp)).background(c.surface2).padding(horizontal = 14.dp),
                    contentAlignment = Alignment.CenterStart) {
                    if (link.isEmpty()) T("trueform://pair?…", Tf.type.body, c.textTertiary)
                    BasicTextField(link, { link = it.trim() }, Modifier.fillMaxWidth(), singleLine = true,
                        textStyle = Tf.type.body.copy(color = c.text), cursorBrush = SolidColor(c.accent))
                }
                if (link.isNotEmpty()) PillButton(if (busy) "Pairing…" else "Pair", TfIcons.Computer, primary = true) { if (!busy) pair(link) }
            }
            error?.let { T(it, Tf.type.body, c.danger, maxLines = 4) }
            T("Needs Cloudform on the PC, with Settings › Music sync turned on.", Tf.type.caption, c.textTertiary, maxLines = 2)
        }
    }
}

@Composable
private fun Promise(icon: ImageVector, text: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(icon, null, Modifier.size(22.dp), tint = Tf.colors.accent)
        T(text, Tf.type.body.copy(fontSize = 14.sp, lineHeight = 20.sp), maxLines = 3)
    }
}

@Composable
private fun Step(n: Int, text: String) {
    val c = Tf.colors
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(22.dp).clip(CircleShape).background(c.surface3), contentAlignment = Alignment.Center) {
            T("$n", Tf.type.caption.copy(fontWeight = FontWeight.Bold))
        }
        T(text, Tf.type.body.copy(fontSize = 14.sp, lineHeight = 20.sp), maxLines = 3)
    }
}

// --- Folders to sync --------------------------------------------------------------------------------------------------

private data class PickItem(val key: String, val name: String, val sub: String?, val depth: Int, val bytes: Long, val expandable: Boolean,
                       val library: SyncEngine.PcLibrary?)

@OptIn(ExperimentalMaterial3Api::class)
@UnstableApi
@Composable
fun SyncFoldersScreen(actions: UiActions) {
    val g = LocalGraph.current
    val c = Tf.colors
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val s by g.sync.state.collectAsState()
    var libs by remember { mutableStateOf<List<SyncEngine.PcLibrary>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var rules by remember { mutableStateOf(mapOf<String, Boolean>()) }
    var folders by remember { mutableStateOf(mapOf<Long, String>()) }
    val expanded = remember { mutableStateListOf<String>() }
    var choosing by remember { mutableStateOf<SyncEngine.PcLibrary?>(null) }
    var confirm by remember { mutableStateOf<Pair<Int, Long>?>(null) }
    var saving by remember { mutableStateOf(false) }

    fun load() = scope.launch {
        error = null
        try {
            val l = g.sync.pcLibraries()
            var r = withContext(Dispatchers.IO) { g.sync.rules() }
            var f = withContext(Dispatchers.IO) { g.sync.localFolders() }
            // just paired: what is already on the phone comes ticked
            if (r.isEmpty() && f.isEmpty()) withContext(Dispatchers.IO) { g.sync.alreadyHere(l) }.let { r = it.first; f = it.second }
            libs = l; rules = r; folders = f
            if (l.size == 1) expanded += SyncPlanner.key(l[0].id)
        } catch (e: Exception) {
            error = "Can't reach ${s.serverName.ifBlank { "your PC" }}. Folders to sync needs the PC."
        }
    }
    LaunchedEffect(Unit) { load() }

    // A library ticked for the first time gets a phone folder: Syncthing's, if one is there, else storage/<name>.
    LaunchedEffect(rules, libs) {
        val missing = libs.orEmpty().filter { SyncPlanner.state(SyncPlanner.key(it.id), rules) != 0 && it.id !in folders }
        if (missing.isNotEmpty()) folders = folders + withContext(Dispatchers.IO) { missing.associate { it.id to g.sync.suggestFolders(it.name).first() } }
    }

    fun save() = scope.launch {
        saving = true
        val chosen = libs.orEmpty().filter { SyncPlanner.state(SyncPlanner.key(it.id), rules) != 0 }
        g.sync.saveChoice(rules, chosen.associate { it.id to (it.name to folders.getValue(it.id)) })
        SyncJob.syncNow(ctx, g.settings)
        saving = false
        actions.back()
    }

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        TopRow("Folders to sync", libs?.let { "${s.serverName.ifBlank { "PC" }} · ${it.size} music ${if (it.size == 1) "library" else "libraries"} · music and artwork" },
            onBack = { actions.back() })
        val l = libs
        when {
            error != null -> Column(Modifier.fillMaxWidth().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                T(error!!, Tf.type.body, c.textSecondary, maxLines = 3)
                PillButton("Try again", TfIcons.Refresh, primary = true) { load() }
            }
            l == null -> T("Reading your PC's music…", Tf.type.body, c.textSecondary, Modifier.padding(16.dp))
            l.isEmpty() -> T("Your PC shares no music with this account yet. In Cloudform: Settings › Music sync › Add music folder.",
                Tf.type.body, c.textSecondary, Modifier.padding(16.dp), maxLines = 4)
            else -> {
                T("Ticked folders and everything in them come to this phone. Untick a subfolder to leave it out.",
                    Tf.type.body.copy(fontSize = 13.sp), c.textSecondary, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), maxLines = 3)
                val trees = remember(l) { l.associate { it.id to tree(it) } }
                val rows = buildList {
                    add(PickItem("", "Everything on ${s.serverName.ifBlank { "the PC" }}", null, 0, trees.values.sumOf { it.sizes[""] ?: 0L }, false, null))
                    for (lib in l) {
                        val k = SyncPlanner.key(lib.id)
                        val t = trees.getValue(lib.id)
                        add(PickItem(k, lib.name, if (!lib.online) "Not connected on the PC" else folders[lib.id]?.let { "→ ${it}" } ?: "Not on this phone",
                            0, t.sizes[""] ?: 0L, t.children[""].orEmpty().isNotEmpty(), lib))
                        fun addDir(dir: String, depth: Int) {
                            for (child in t.children[dir].orEmpty()) {
                                val ck = SyncPlanner.key(lib.id, child)
                                add(PickItem(ck, child.substringAfterLast('/'), null, depth, t.sizes[child] ?: 0L, t.children[child].orEmpty().isNotEmpty(), null))
                                if (ck in expanded) addDir(child, depth + 1)
                            }
                        }
                        if (k in expanded) addDir("", 1)
                    }
                }
                LazyColumn(Modifier.weight(1f)) {
                    items(rows, key = { it.key.ifEmpty { "*" } }) { r -> PickRow(r, rules, r.key in expanded,
                        folderLabel = r.library?.let { lib -> folders[lib.id] }?.let { pretty(it, short = true) },
                        onToggle = { rules = SyncPlanner.toggle(r.key, rules) },
                        onExpand = { if (r.key in expanded) expanded.remove(r.key) else expanded.add(r.key) },
                        onFolder = { r.library?.let { choosing = it } }) }
                }
                // what the choice weighs against the phone's room
                var weight by remember { mutableStateOf(0L to 0L) }
                LaunchedEffect(rules, l, folders) { weight = withContext(Dispatchers.IO) { g.sync.weigh(rules, l, folders) } }
                val (chosenBytes, toCopy) = weight
                val free = remember { runCatching { StatFs(Environment.getExternalStorageDirectory().path).availableBytes }.getOrDefault(0L) }
                val here = (chosenBytes - toCopy).coerceAtLeast(0)   // of the choice, already on the phone
                Column(Modifier.fillMaxWidth().background(c.surface1).navigationBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        T("${human(chosenBytes)} chosen", Tf.type.rowTitle.copy(fontWeight = FontWeight.SemiBold), modifier = Modifier.weight(1f))
                        T("${human(free)} free", Tf.type.caption, c.textSecondary)
                    }
                    val room = (here + free).coerceAtLeast(1)
                    Row(Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)).background(c.surface3)) {
                        if (here > 0) Box(Modifier.weight(here.toFloat() / room).fillMaxHeight().background(c.accent.copy(alpha = 0.5f)))
                        if (toCopy > 0) Box(Modifier.weight(toCopy.coerceAtMost(free).toFloat() / room).fillMaxHeight().background(if (toCopy > free) c.danger else c.accent))
                        val rest = (room - here - toCopy.coerceAtMost(free)).coerceAtLeast(0)
                        if (rest > 0) Spacer(Modifier.weight(rest.toFloat() / room))
                    }
                    T(if (toCopy > free) "That's ${human(toCopy - free)} more than this phone has free. Untick something."
                        else "On the phone ${human(here)} · ${if (toCopy == 0L) "nothing to copy" else "to copy ${human(toCopy)}"} · free after ${human(free - toCopy)}",
                        Tf.type.caption, if (toCopy > free) c.danger else c.textSecondary, maxLines = 2)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        PillButton(if (saving) "Saving…" else "Save", null, primary = true) {
                            if (saving || toCopy > free) return@PillButton
                            scope.launch {
                                val gone = withContext(Dispatchers.IO) { g.sync.wouldRemove(rules) }
                                if (gone.first > 0) confirm = gone else save()
                            }
                        }
                    }
                }
            }
        }
    }

    confirm?.let { (n, b) ->
        ModalBottomSheet(onDismissRequest = { confirm = null }, containerColor = c.surface1, contentColor = c.text) {
            Column(Modifier.navigationBarsPadding().padding(horizontal = 20.dp).padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                T("${songs(n)} leave this phone", Tf.type.title)
                T("${human(b)} you unticked comes off this phone. It stays on your PC, and comes back if you tick it again.",
                    Tf.type.body, c.textSecondary, maxLines = 4)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                    PillButton("Cancel", null, primary = false) { confirm = null }
                    PillButton("Remove and save", null, primary = true) { confirm = null; save() }
                }
            }
        }
    }
    choosing?.let { lib ->
        ModalBottomSheet(onDismissRequest = { choosing = null }, containerColor = c.surface1, contentColor = c.text) {
            FolderChooser(lib.name, folders[lib.id]) { picked -> folders = folders + (lib.id to picked); choosing = null }
        }
    }
}

private class Tree(val own: Map<String, Long>, val sizes: Map<String, Long>, val children: Map<String, List<String>>)

/** A library's folders from the PC: own bytes, subtree bytes, children in natural order. */
private fun tree(lib: SyncEngine.PcLibrary): Tree {
    val own = HashMap<String, Long>()
    val sizes = HashMap<String, Long>()
    val kids = HashMap<String, MutableSet<String>>()
    for (f in lib.dirs) {
        own[f.dir] = (own[f.dir] ?: 0L) + f.bytes
        var d = f.dir
        while (true) {
            sizes[d] = (sizes[d] ?: 0L) + f.bytes
            if (d.isEmpty()) break
            val parent = SyncPlanner.parentOf(d)
            kids.getOrPut(parent) { HashSet() } += d
            d = parent
        }
    }
    return Tree(own, sizes, kids.mapValues { (_, v) -> v.sortedWith { a, b -> NaturalOrder.compare(a.substringAfterLast('/'), b.substringAfterLast('/')) } })
}

@Composable
private fun PickRow(r: PickItem, rules: Map<String, Boolean>, open: Boolean, folderLabel: String?, onToggle: () -> Unit, onExpand: () -> Unit, onFolder: () -> Unit) {
    val c = Tf.colors
    val st = SyncPlanner.state(r.key, rules)
    val top = r.key.isEmpty()
    Column {
        Row(Modifier.fillMaxWidth().heightIn(min = if (r.library != null) 60.dp else 50.dp).tfClickable(onClick = onToggle)
            .padding(start = (12 + r.depth * 22).dp, end = 2.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.size(22.dp).clip(RoundedCornerShape(6.dp)).background(if (st == 0) Color.Transparent else c.accent)
                .border(2.dp, if (st == 0) c.outlineStrong else c.accent, RoundedCornerShape(6.dp)), contentAlignment = Alignment.Center) {
                if (st == 1) Icon(TfIcons.Check, null, Modifier.size(16.dp), tint = c.onAccent)
                if (st == 2) Box(Modifier.size(10.dp, 2.dp).background(c.onAccent))
            }
            Icon(if (top) TfIcons.Computer else TfIcons.Folder, null, Modifier.size(20.dp), tint = c.textSecondary)
            Column(Modifier.weight(1f)) {
                T(r.name, Tf.type.rowTitle.copy(fontSize = 15.sp, fontWeight = if (top || r.library != null) FontWeight.SemiBold else FontWeight.Medium),
                    if (st == 0 && !top) c.textSecondary else c.text)
                if (r.library != null) T(folderLabel?.let { "Phone folder: $it" } ?: r.sub ?: "", Tf.type.caption, c.textSecondary)
            }
            T(human(r.bytes), Tf.type.caption.copy(fontFeatureSettings = "tnum"), c.textSecondary)
            if (r.library != null && folderLabel != null) IconBtn(TfIcons.Edit, "Phone folder for ${r.name}", size = 40.dp, iconSize = 18.dp,
                tint = c.textSecondary, onClick = onFolder)
            if (r.expandable) IconBtn(if (open) TfIcons.ExpandMore else TfIcons.ChevronRight, if (open) "Collapse" else "Expand", size = 44.dp,
                tint = c.textSecondary, onClick = onExpand)
            else Spacer(Modifier.width(44.dp))   // sizes line up with the rows that open
        }
        if (top) Box(Modifier.fillMaxWidth().height(1.dp).background(c.outline))
    }
}

/** Where a library lands on the phone: suggestions (a Syncthing folder first), or any folder. */
@UnstableApi
@Composable
private fun FolderChooser(name: String, current: String?, onPick: (String) -> Unit) {
    val g = LocalGraph.current
    val c = Tf.colors
    val ctx = LocalContext.current
    val suggestions = remember { g.sync.suggestFolders(name) }
    var browsing by remember { mutableStateOf<File?>(null) }
    Column(Modifier.navigationBarsPadding().padding(bottom = 16.dp)) {
        T("Where $name goes on this phone", Tf.type.title, modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
        val b = browsing
        if (b == null) {
            for (p in (listOfNotNull(current) + suggestions).distinct()) {
                val syncthing = File(p, ".stfolder").exists()
                Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).tfClickable { onPick(p) }.padding(horizontal = 20.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Icon(TfIcons.Folder, null, Modifier.size(22.dp), tint = if (p == current) c.accent else c.textSecondary)
                    Column(Modifier.weight(1f)) {
                        T(pretty(p), Tf.type.rowTitle.copy(fontSize = 15.sp), if (p == current) c.accent else c.text, maxLines = 2)
                        if (syncthing) T("Syncthing's folder: stop Syncthing for it first", Tf.type.caption, c.textSecondary)
                    }
                    if (p == current) Icon(TfIcons.Check, null, tint = c.accent)
                }
            }
            TextBtn("Another folder…", modifier = Modifier.padding(horizontal = 8.dp)) {
                browsing = File(dev.trueform.player.library.StorageRoots.volumes(ctx).firstOrNull { it.primary }?.path ?: Environment.getExternalStorageDirectory().path)
            }
        } else {
            val dirs = remember(b) { b.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") && it.name != "Android" }
                ?.sortedWith { x, y -> NaturalOrder.compare(x.name, y.name) }.orEmpty() }
            T(pretty(b.path), Tf.type.label, c.textSecondary, Modifier.padding(horizontal = 20.dp), maxLines = 2)
            LazyColumn(Modifier.heightIn(max = 360.dp)) {
                b.parentFile?.takeIf { it.canRead() }?.let { up ->
                    item { Row(Modifier.fillMaxWidth().height(48.dp).tfClickable { browsing = up }.padding(horizontal = 20.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        Icon(TfIcons.ArrowUp, null, Modifier.size(22.dp), tint = c.textSecondary); T("Up", Tf.type.rowTitle) } }
                }
                items(dirs) { d ->
                    Row(Modifier.fillMaxWidth().height(48.dp).tfClickable { browsing = d }.padding(horizontal = 20.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        Icon(TfIcons.Folder, null, Modifier.size(22.dp), tint = c.textSecondary)
                        T(d.name, Tf.type.rowTitle.copy(fontSize = 15.sp))
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                PillButton("Back", null, primary = false) { browsing = null }
                PillButton("Use this folder", null, primary = true) { onPick(b.path) }
            }
        }
    }
}

// --- Review changes ---------------------------------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@UnstableApi
@Composable
fun SyncReviewScreen(actions: UiActions) {
    val g = LocalGraph.current
    val c = Tf.colors
    val scope = rememberCoroutineScope()
    val s by g.sync.state.collectAsState()
    var busy by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<List<Decision>?>(null) }
    val open = remember { mutableStateListOf<String>() }
    LaunchedEffect(Unit) { g.sync.refresh() }

    fun act(block: suspend () -> String?) = scope.launch {
        if (busy) return@launch
        busy = true
        val err = block()
        busy = false
        if (err != null) actions.sheet(SheetKind.Message("Not done", err))
    }

    val groups = remember(s.decisions) { s.decisions.groupBy { Triple(it.kind, it.library, SyncPlanner.parentOf(it.path)) } }
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        TopRow("Review changes", "${groups.size} ${if (groups.size == 1) "change" else "changes"} on this phone", onBack = { actions.back() })
        if (groups.isEmpty()) {
            dev.trueform.player.ui.components.EmptyState(TfIcons.Check, "Nothing to review", "Every change on this phone is settled.")
            return@Column
        }
        LazyColumn(Modifier.weight(1f).padding(horizontal = 16.dp), contentPadding = ContentPadding, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item { T("Your PC changes only when you choose. Until then, sync leaves these files as they are.", Tf.type.body.copy(fontSize = 13.sp),
                c.textSecondary, maxLines = 3) }
            for (kind in Kind.entries) {
                val mine = groups.filterKeys { it.first == kind }
                if (mine.isEmpty()) continue
                val all = mine.values.flatten()
                item(key = "h$kind") {
                    Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        T(when (kind) { Kind.ADDED -> "ADDED ON THIS PHONE"; Kind.DELETED -> "DELETED ON THIS PHONE"; Kind.CHANGED -> "CHANGED ON THIS PHONE" },
                            Tf.type.caption.copy(fontWeight = FontWeight.Bold, letterSpacing = 0.9.sp), c.textSecondary, Modifier.weight(1f))
                        if (mine.size > 1 && (kind != Kind.CHANGED || all.all { it.remote?.deletable == true }))
                            TextBtn(when (kind) { Kind.ADDED, Kind.CHANGED -> "All: Send to PC"; Kind.DELETED -> "All: Put back" }) {
                            act { when (kind) { Kind.DELETED -> g.sync.putBack(all); else -> g.sync.sendToPc(all) } }
                        }
                    }
                }
                items(mine.entries.toList(), key = { "${it.key}" }) { (k, ds) ->
                    val id = "$k"
                    Group(k.first, ds, id in open, onOpen = { if (id in open) open.remove(id) else open.add(id) },
                        enabled = !busy && !s.running,
                        send = { act { g.sync.sendToPc(ds) } },
                        keep = { act { g.sync.keepPhoneOnly(ds) } },
                        putBack = { act { g.sync.putBack(ds) } },
                        keepOff = { act { g.sync.keepOff(ds) } },
                        usePc = { act { g.sync.usePcCopy(ds) } },
                        deleteOnPc = { deleting = ds })
                }
            }
        }
    }
    deleting?.let { ds ->
        ArmedSheet("Delete ${songs(ds.size)} on your PC too?",
            "${ds.first().libraryName} › ${SyncPlanner.parentOf(ds.first().path).replace("/", " › ").ifEmpty { "(top folder)" }}. " +
                (if (ds.size == 1) "It's already gone from this phone. On the PC it goes" else "They're already gone from this phone. On the PC they go") +
                " to Cloudform's Trash for 30 days, and you can undo it right after.",
            "Delete on PC", onDismiss = { deleting = null }) {
            deleting = null
            act { g.sync.deleteOnPc(ds) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Group(kind: Kind, ds: List<Decision>, open: Boolean, onOpen: () -> Unit, enabled: Boolean, send: () -> Unit, keep: () -> Unit,
                  putBack: () -> Unit, keepOff: () -> Unit, usePc: () -> Unit, deleteOnPc: () -> Unit) {
    val c = Tf.colors
    val first = ds.first()
    val dir = SyncPlanner.parentOf(first.path)
    val title = if (ds.size == 1) first.path.substringAfterLast('/') else dir.substringAfterLast('/').ifEmpty { first.libraryName }
    val where = (listOf(first.libraryName) + dir.split('/').filter { it.isNotEmpty() }.let { if (ds.size == 1) it else it.dropLast(1) }).joinToString(" › ")
    val size = ds.sumOf { it.size }
    val pcOk = ds.all { it.remote?.deletable == true }
    val shape = RoundedCornerShape(14.dp)
    Column(Modifier.fillMaxWidth().clip(shape).background(c.surface1).border(1.dp, c.outline, shape)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).tfClickable(onClick = onOpen).padding(start = 12.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.size(44.dp).clip(RoundedCornerShape(10.dp)).background(c.surface2), contentAlignment = Alignment.Center) {
                Icon(if (ds.size == 1) TfIcons.Note else TfIcons.Folder, null, tint = c.textSecondary)
            }
            Column(Modifier.weight(1f)) {
                T(title, Tf.type.rowTitle.copy(fontSize = 15.sp))
                T("$where · ${songs(ds.size)} · ${human(size)}" + if (kind == Kind.CHANGED) " · edited here" else "",
                    Tf.type.caption.copy(fontFeatureSettings = "tnum"), c.textSecondary)
            }
            if (ds.size > 1) Icon(if (open) TfIcons.ExpandMore else TfIcons.ChevronRight, null, Modifier.size(20.dp), tint = c.textTertiary)
        }
        if (open && ds.size > 1) Column(Modifier.padding(start = 68.dp, end = 12.dp, bottom = 6.dp)) {
            for (d in ds) T(d.path.substringAfterLast('/'), Tf.type.caption, c.textSecondary)
        }
        FlowRow(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val gate = { f: () -> Unit -> { if (enabled) f() } }
            when (kind) {
                Kind.ADDED -> {
                    PillButton("Send to PC", TfIcons.Upload, primary = true, onClick = gate(send))
                    PillButton("Keep on phone only", null, primary = false, onClick = gate(keep))
                }
                Kind.DELETED -> {
                    PillButton("Put back", TfIcons.Reset, primary = true, onClick = gate(putBack))
                    PillButton("Keep off this phone", null, primary = false, onClick = gate(keepOff))
                    if (pcOk) DangerPill("Delete on PC too", gate(deleteOnPc))
                }
                Kind.CHANGED -> {
                    if (pcOk) PillButton("Send to PC", TfIcons.Upload, primary = true, onClick = gate(send))
                    PillButton("Use the PC's copy", null, primary = !pcOk, onClick = gate(usePc))
                }
            }
        }
        // section 2: where this account may not delete or replace on the PC, TrueForm doesn't offer it
        if (!pcOk && kind != Kind.ADDED) T(if (kind == Kind.DELETED) "Only an admin can delete this on the PC: another account added it."
            else "Only an admin can replace the PC's copy: another account added it.", Tf.type.caption, c.textSecondary,
            Modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp), maxLines = 2)
    }
}

// --- confirmations that delete ---------------------------------------------------------------------------------------

/** Cancel has the focus; the red button works only after a second while its bar fills (no quick tap deletes). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ArmedSheet(title: String, body: String, button: String, onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit = {}, onConfirm: () -> Unit) {
    val c = Tf.colors
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = c.surface1, contentColor = c.text,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)) {
        Column(Modifier.navigationBarsPadding().padding(horizontal = 20.dp).padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            T(title, Tf.type.title, maxLines = 2)
            T(body, Tf.type.body, c.textSecondary, maxLines = 6)
            content()
            ArmedButtons(button, onDismiss, onConfirm)
        }
    }
}

@Composable
fun ArmedButtons(button: String, onCancel: () -> Unit, onConfirm: () -> Unit, armKey: Any = Unit) {
    val c = Tf.colors
    val arm = remember(armKey) { Animatable(0f) }
    LaunchedEffect(armKey) { arm.animateTo(1f, tween(1000, easing = LinearEasing)) }
    val ready by remember(arm) { derivedStateOf { arm.value >= 1f } }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically) {
        PillButton("Cancel", null, primary = false, onClick = onCancel)
        // The bar is drawn across the button's own width. As a child box filling a share of the width, it widened the
        // button towards the whole row during the second (pushing Cancel aside), and the button then snapped back.
        Box(Modifier.height(36.dp).clip(RoundedCornerShape(50))
            .drawBehind {
                drawRect(if (ready) c.danger else c.danger.copy(alpha = 0.14f))
                if (!ready) drawRect(c.danger.copy(alpha = 0.32f), size = size.copy(width = size.width * arm.value))
            }
            .border(1.dp, c.danger.copy(alpha = 0.55f), RoundedCornerShape(50))
            .tfClickable(enabled = ready, label = button, onClick = onConfirm), contentAlignment = Alignment.Center) {
            T(button, Tf.type.label.copy(fontWeight = FontWeight.SemiBold), if (ready) Color(0xFF2A0606) else c.danger,
                Modifier.padding(horizontal = 16.dp))
        }
    }
}

/**
 * The Delete sheet for [paths], from the song and folder menus. The sync ledgers that decide its choices are read here,
 * off the main thread (they hold every synced file), not while the sheet is drawn.
 */
suspend fun deleteSheet(g: AppGraph, paths: List<String>, title: String, sub: String, folder: Boolean): SheetKind.Delete =
    withContext(Dispatchers.IO) {
        val synced = g.sync.state.value.paired && paths.any { g.sync.isSynced(it) }
        SheetKind.Delete(paths, title, sub, folder, synced, synced && paths.any { g.sync.mayDeleteOnPc(it) })
    }

/** The Delete sheet of the song and folder menus (docs/plan/12-sync.md section 2, last-but-one row). */
@UnstableApi
@Composable
fun DeleteSheet(k: SheetKind.Delete, actions: UiActions) {
    val g = LocalGraph.current
    val c = Tf.colors
    val ctx = LocalContext.current
    var alsoPc by remember { mutableStateOf(false) }
    Column(Modifier.padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        T("Delete \"${k.title}\"?", Tf.type.title, maxLines = 2)
        T(k.sub, Tf.type.caption, c.textSecondary)
        if (k.pcToo) {
            Option(!alsoPc, "Remove from this phone", "Stays on your PC. It comes back only if you tick it again in Folders to sync.", danger = false) { alsoPc = false }
            Option(alsoPc, "Delete from phone and PC", "Your PC keeps it in Cloudform's Trash for 30 days, and you can undo it right after.", danger = true) { alsoPc = true }
        } else if (k.synced) {
            T("It leaves this phone and stays on your PC; tick it again in Folders to sync to get it back. Only an admin can delete it on the PC: another account added it.",
                Tf.type.body, c.textSecondary, maxLines = 4)
        } else {
            T(if (k.folder) "The folder and everything in it are deleted from this phone. This can't be undone."
                else "It's deleted from this phone. This can't be undone.", Tf.type.body, c.textSecondary, maxLines = 3)
        }
        ArmedButtons(if (alsoPc) "Delete everywhere" else "Delete", { actions.closeSheet() }, armKey = alsoPc, onConfirm = {
            actions.closeSheet()
            // not the sheet's scope: it ends with the sheet, which cancelled a delete still waiting for a sync run
            // and always dropped its error
            g.main.launch { delete(g, k, alsoPc && k.pcToo, actions, ctx) }
        })
    }
}

/** Deletes; the library, the queue and the screen follow at once (not after the next scan), and it says what happened. */
@UnstableApi
private suspend fun delete(g: AppGraph, k: SheetKind.Delete, alsoPc: Boolean, actions: UiActions, ctx: android.content.Context) {
    val err = g.sync.deleteHere(k.paths, alsoPc)
    val (gone, left) = withContext(Dispatchers.IO) { g.scanner.forget(k.paths) }
    g.queue.dropTracks(gone)   // a deleted song playing gives way to the next; none is left to fail when reached
    if (g.queue.state.value.isEmpty) actions.collapsePlayer()
    val noAccess = Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()
    when {
        err != null -> actions.sheet(SheetKind.Message("Not deleted on the PC", err))
        left > 0 -> actions.sheet(SheetKind.Message("Not deleted",
            (if (k.folder) "${plural(left, "song")} in \"${k.title}\" couldn't be deleted." else "\"${k.title}\" couldn't be deleted.") +
                if (noAccess) " TrueForm needs All files access to delete music: allow it, then delete again." else " The phone didn't allow it.",
            button = if (noAccess) "Allow All files access" else null, onButton = {
                runCatching { ctx.startActivity(Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${ctx.packageName}"))) }
            }))
        !k.synced -> actions.snack("Deleted \"${k.title}\"")   // synced ones: sync's snackbar, with Undo
    }
}

@Composable
private fun Option(selected: Boolean, title: String, body: String, danger: Boolean, onClick: () -> Unit) {
    val c = Tf.colors
    val col = if (danger) c.danger else c.accent
    val shape = RoundedCornerShape(14.dp)
    Row(Modifier.fillMaxWidth().clip(shape).background(if (selected) col.copy(alpha = 0.07f) else Color.Transparent)
        .border(1.dp, if (selected) col.copy(alpha = 0.65f) else c.outline, shape).tfClickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.padding(top = 1.dp).size(20.dp).clip(CircleShape).border(2.dp, if (selected) col else c.outlineStrong, CircleShape),
            contentAlignment = Alignment.Center) {
            if (selected) Box(Modifier.size(10.dp).clip(CircleShape).background(col))
        }
        Column(Modifier.weight(1f)) {
            T(title, Tf.type.rowTitle.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold), if (selected && danger) c.danger else c.text)
            T(body, Tf.type.body.copy(fontSize = 13.sp, lineHeight = 18.sp), c.textSecondary, maxLines = 3)
        }
    }
}
