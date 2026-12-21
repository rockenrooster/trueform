package dev.trueform.player

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.util.UnstableApi
import dev.trueform.player.playback.QueueSource
import dev.trueform.player.settings.S
import dev.trueform.player.system.Shortcuts
import dev.trueform.player.ui.AppRoot
import dev.trueform.player.ui.onboarding.audioPermission
import dev.trueform.player.ui.onboarding.hasAudioPermission
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@UnstableApi
class MainActivity : ComponentActivity() {
    private val g get() = (application as TrueformApp).graph
    private var needsSetup by mutableStateOf(false)

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) needsSetup = rootsMissing()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Transparent bars without the light scrim of 3-button navigation; AppRoot sets the icon colours per theme.
        enableEdgeToEdge(androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT), androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        super.onCreate(savedInstanceState)
        needsSetup = !hasAudioPermission(this) || rootsMissing()
        setContent {
            val content = @androidx.compose.runtime.Composable {
                AppRoot(g, needsSetup, onSetupDone = { needsSetup = false }, requestPermission = { permission.launch(audioPermission()) })
            }
            // always the same provider, so turning a debug override on or off keeps the app's state (a branch here
            // recreated the whole content: the screen fell back to the library root)
            val dd = debugDensity
            val fs = debugFontScale
            val d = androidx.compose.ui.platform.LocalDensity.current
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides
                if (dd == null && fs == null) d else androidx.compose.ui.unit.Density(dd ?: d.density, fs ?: d.fontScale),
                content = content)
        }
        // Once: a recreated activity (back from Recents after Android ended the process, a language change) still holds
        // the intent that opened it, and playing that file again replaced whatever had been queued since.
        if (savedInstanceState == null) handle(intent)
        // The Cast framework has to exist while this activity starts, or it misses the moment to resume a session the
        // last process left running on a receiver (seen on the Moto: the speaker played on, the app never re-attached).
        // It reads our options from the manifest (TfCastOptionsProvider).
        if (dev.trueform.player.cast.CastManager.available(this)) runCatching {
            com.google.android.gms.cast.framework.CastContext.getSharedInstance(applicationContext,
                java.util.concurrent.Executors.newSingleThreadExecutor())
        }
        lifecycleScope.launch { g.settings.flow(S.watchMusic).collect { g.watchMediaStore(it && hasAudioPermission(this@MainActivity)) } }
        lifecycleScope.launch {   // "Lock to portrait"; off: follow the phone's own rotation setting
            g.settings.flow(S.lockPortrait).collect { lock ->
                requestedOrientation = if (lock) android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        }
        if (hasAudioPermission(this) && !needsSetup && g.settings[S.scanOnStart]) g.scanner.request()
        // Music sync (docs/plan/12-sync.md 6.4): the periodic job follows the settings; a check whenever the app comes to the
        // front is in onStart.
        lifecycleScope.launch {
            g.sync.refresh()
            g.settings.version.collect {
                val p = withContext(Dispatchers.IO) { g.sync.conf.paired }
                dev.trueform.player.sync.SyncJob.schedule(this@MainActivity, g.settings, p)
            }
        }
        if (g.settings[S.playOnOpen]) lifecycleScope.launch { g.controller(); if (g.corePlayer.mediaItemCount > 0) { g.corePlayer.prepare(); g.corePlayer.play() } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    override fun onStart() {
        super.onStart()
        g.controller()   // binds the playback service: the session and its notification exist while we may play
        g.sync.checkOnOpen()   // music sync: back in front, a check (not only when the app starts from scratch)
    }

    override fun onResume() {
        super.onResume()
        current = java.lang.ref.WeakReference(this)
    }

    companion object {
        /** The visible activity, for the debug build's "orient" command (rotates this app only, not the phone). */
        var current: java.lang.ref.WeakReference<MainActivity>? = null

        /** The debug build's "density" command: draws this app at another density, to see the tablet layout on a phone. */
        var debugDensity by mutableStateOf<Float?>(null)

        /** The debug build's "font" command: this app's text at another scale (200 % for the plan's pass), not the phone's. */
        var debugFontScale by mutableStateOf<Float?>(null)
    }

    private fun rootsMissing(): Boolean = g.library.scanRoots().isEmpty()

    private fun handle(intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_VIEW -> openWith(intent.data ?: return)
            android.provider.MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH -> play(intent.getStringExtra(android.app.SearchManager.QUERY).orEmpty())
            Shortcuts.SHUFFLE_ALL -> lifecycleScope.launch {
                val ids = withContext(Dispatchers.IO) { g.library.libraryOrder() }
                if (ids.isNotEmpty()) { g.controller(); g.queue.play(ids, ids.indices.random(), QueueSource.Songs, shuffle = true) }
            }
            Shortcuts.THUMBS_UP -> play(dev.trueform.player.library.SmartList.THUMBS_UP.title)
            Shortcuts.SEARCH -> g.openSearch.value = true
        }
    }

    /** "Play … on TrueForm" (docs/plan/08-bluetooth-system.md T2). */
    private fun play(words: String) = lifecycleScope.launch {
        if (!g.playWords(words)) android.widget.Toast.makeText(this@MainActivity,
            if (words == dev.trueform.player.library.SmartList.THUMBS_UP.title) "No song has a thumbs up yet"
            else "Nothing in your library matches \u201c$words\u201d", android.widget.Toast.LENGTH_LONG).show()
    }

    /** "Open with TrueForm" (docs/plan/08-bluetooth-system.md T7). */
    private fun openWith(uri: android.net.Uri) {
        if (uri.scheme == "trueform") {   // a pairing link from Cloudform's QR code (docs/plan/12-sync.md section 7)
            g.sync.pendingLink.value = uri.toString()
            return
        }
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) { g.openWith(uri) }
            if (!ok) android.widget.Toast.makeText(this@MainActivity, "TrueForm can't open that file", android.widget.Toast.LENGTH_LONG).show()
        }
    }
}
