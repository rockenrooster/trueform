package dev.trueform.player

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import dev.trueform.player.audio.PcmEncoding
import dev.trueform.player.dsp.DspChain
import dev.trueform.player.library.LibraryRepo
import dev.trueform.player.playback.LibraryTree
import dev.trueform.player.playback.PlaybackService
import dev.trueform.player.playback.QueueController
import dev.trueform.player.playback.QueueSource
import dev.trueform.player.playback.Repeat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Debug-build automation (docs/plan/02-playback-engine.md T8):
 *   adb shell am broadcast -n dev.trueform.player.debug/dev.trueform.player.DebugReceiver -a tf.CMD --es cmd <name> ...
 * Every command logs one line with tag TFSTATE or TFDEBUG.
 */
@UnstableApi
class DebugReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val g = (context.applicationContext as TrueformApp).graph
        val cmd = intent.getStringExtra("cmd") ?: return
        val pending = goAsync()
        g.main.launch {
            try {
                // also the broadcast's result ("am broadcast" prints it): some phones drop the log lines of an app that
                // is not debuggable, as the staging build is not
                pending.resultData = handle(g, cmd, intent)
            } catch (t: Throwable) {
                Log.e(TAG, "$cmd failed", t)
            } finally {
                pending.finish()
            }
        }
    }

    private suspend fun handle(g: AppGraph, cmd: String, i: Intent): String? {
        val p = g.corePlayer
        when (cmd) {
            "mute" -> p.volume = if (i.getBooleanExtra("on", true)) 0f else 1f
            "vol" -> p.volume = i.getFloatExtra("v", 0f)   // --ef v 0.001: -60 dB, to watch a fade without being heard
            "sleep" -> g.sleepTimer.start(i.getIntExtra("min", 1))
            "focus_grab" -> g.main.launch {   // a phone call's audio focus, simulated: transient focus for ms, then given back
                val am = g.app.getSystemService(android.media.AudioManager::class.java)
                val req = android.media.AudioFocusRequest.Builder(android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setOnAudioFocusChangeListener { }.build()
                Log.i(TAG, "focus_grab: ${am.requestAudioFocus(req)}")
                kotlinx.coroutines.delay(i.getLongExtra("ms", 5000))
                am.abandonAudioFocusRequest(req)
            }
            "roots" -> {
                val paths = (i.getStringExtra("paths") ?: "").split(',').map { it.trim().trimEnd('/') }.filter { it.isNotEmpty() }
                withContext(Dispatchers.IO) { g.library.setScanRoots(paths.map { LibraryRepo.Root(it, true) }) }
                g.scanner.request()
            }
            "scan" -> g.scanner.request(i.getBooleanExtra("full", false), i.getBooleanExtra("asked", false))   // asked: as from Settings
            "track" -> {}   // --es path <file>: its row in the library (trackDump)
            "play_path" -> {
                g.controller()   // binds the service, so the session and the notification exist
                val path = (i.getStringExtra("path") ?: return null).trimEnd('/')
                val (ids, source) = withContext(Dispatchers.IO) {
                    val folder = g.db.long("SELECT id FROM folders WHERE path = ?", path)
                    if (folder != null) g.library.tracksUnder(folder, true) to QueueSource.Folder(folder, true, folder)
                    else listOfNotNull(g.library.trackByPath(path)?.id) to QueueSource.Mixed
                }
                if (ids.isEmpty()) Log.w(TAG, "nothing in the library at $path") else g.queue.play(ids, 0, source)
            }
            // Bluetooth and Android Auto, through a real MediaBrowser: --es id <node> (the root's children when none),
            // --es search <text>, --es play <id> or --es add <id> ("track:<id>@<context>"), --es voice <words> ("play …",
            // as Assistant and Android Auto send it); logs the items and the time
            "browse" -> {
                val token = androidx.media3.session.SessionToken(g.app, android.content.ComponentName(g.app, PlaybackService::class.java))
                val b = androidx.media3.session.MediaBrowser.Builder(g.app, token).buildAsync().await()
                try {
                    val t0 = System.nanoTime()
                    val search = i.getStringExtra("search")
                    val play = i.getStringExtra("play")
                    val add = i.getStringExtra("add")
                    val voice = i.getStringExtra("voice")
                    val items = when {
                        voice != null -> {
                            b.setMediaItem(MediaItem.Builder().setRequestMetadata(
                                MediaItem.RequestMetadata.Builder().setSearchQuery(voice).build()).build())
                            b.prepare(); b.play(); delay(1500); emptyList()
                        }
                        search != null -> { b.search(search, null).await(); b.getSearchResult(search, 0, 500, null).await().value.orEmpty() }
                        play != null -> { b.setMediaItem(MediaItem.Builder().setMediaId(play).build()); delay(1500); emptyList() }
                        add != null -> { b.addMediaItem(MediaItem.Builder().setMediaId(add).build()); delay(1500); emptyList() }
                        else -> b.getChildren(i.getStringExtra("id") ?: LibraryTree.ROOT, 0, 500, null).await().value.orEmpty()
                    }
                    Log.i(TAG, "browse: ${items.size} items in ${(System.nanoTime() - t0) / 1_000_000} ms: " +
                        items.take(12).joinToString { "${it.mediaId} ${it.mediaMetadata.title}" })
                } finally {
                    b.release()
                }
            }
            // a playlist of these songs, in this order: --es name <name> --es ids 3,3,5
            "playlist" -> withContext(Dispatchers.IO) {
                val id = g.library.createPlaylist(i.getStringExtra("name") ?: "Test", (i.getStringExtra("ids") ?: "").split(',').mapNotNull { it.trim().toLongOrNull() })
                Log.i(TAG, "playlist $id: ${g.library.playlistTracks(id).size} songs")
            }
            // --ei n 20000: that many songs that exist only in the database (the next scan drops them), to time the lists
            "fake" -> withContext(Dispatchers.IO) { fakeLibrary(g, i.getIntExtra("n", 20000)) }
            // the lists' queries, median of 5 runs each
            "bench" -> withContext(Dispatchers.IO) {
                fun time(name: String, f: () -> Int): String {
                    var n = 0
                    val ms = List(5) { val t = System.nanoTime(); n = f(); (System.nanoTime() - t) / 1e6 }.sorted()[2]
                    return "$name %.1f ms ($n)".format(ms)
                }
                val q = i.getStringExtra("q") ?: "love"
                Log.i(TAG, "bench: " + listOf(
                    time("songs") { g.library.allTracks().size }, time("by artist") { g.library.allTracks(dev.trueform.player.settings.SongSort.ARTIST).size },
                    time("by album") { g.library.allTracks(dev.trueform.player.settings.SongSort.ALBUM).size }, time("albums") { g.library.albums().size },
                    time("queue lines") { g.library.lines(g.library.libraryOrder().toSet()).size },
                    time("artists") { g.library.artists().size }, time("order") { g.library.libraryOrder().size },
                    time("search '$q'") { g.library.search(q).let { it.tracks.size + it.albums.size + it.artists.size + it.folders.size } },
                ).joinToString(", "))
            }
            // tracksUnder and libraryOrder (one query) against a walk of children(), the way they were made before
            "check_order" -> withContext(Dispatchers.IO) {
                fun walk(id: Long): List<Long> = g.library.children(id).let { c -> c.tracks.map { it.id } + c.folders.flatMap { walk(it.id) } }
                val folders = g.db.query("SELECT id FROM folders") { it.getLong(0) }
                val bad = folders.filter {
                    g.library.tracksUnder(it, true) != walk(it) || g.library.tracksUnder(it, false) != g.library.children(it).tracks.map { t -> t.id }
                }
                val library = g.library.roots().flatMap { walk(it.id) }
                Log.i(TAG, "check_order: ${folders.size} folders, ${bad.size} differ ${bad.take(5)}; library order of ${library.size} " +
                    if (library == g.library.libraryOrder()) "same" else "DIFFERS")
            }
            "play" -> { g.controller(); if (p.playbackState == Player.STATE_IDLE) p.prepare(); p.play() }   // a restored queue starts idle
            "pause" -> p.pause()
            "next" -> p.seekToNext()
            "prev" -> p.seekToPrevious()
            "seek" -> p.seekTo(i.getLongExtra("ms", 0))
            "jump" -> g.queue.jump(i.getIntExtra("index", 0))
            "shuffle" -> g.queue.setShuffle(i.getStringExtra("v") == "on")
            "repeat" -> g.queue.setRepeat(when (i.getStringExtra("v")) { "all" -> Repeat.ALL; "one" -> Repeat.ONE; else -> Repeat.OFF })
            "eq" -> {   // --es bands "4.5,3.5,..." (10 values) --ez on true --es mode GRAPHIC|TONE
                i.getStringExtra("mode")?.let { g.dsp.setMode(dev.trueform.player.dsp.EqMode.valueOf(it)) }
                i.getStringExtra("bands")?.let { s -> g.dsp.setBands(s.split(',').map { it.trim().toFloat() }.toFloatArray()) }
                if (i.hasExtra("on")) g.dsp.setOn(i.getBooleanExtra("on", true))
            }
            // the owner's EQ kept before a measurement and put back exactly after it (no run-as on the staging build)
            "eq_keep" -> keptEq = g.dsp.state.value
            "eq_back" -> keptEq?.let { k -> g.dsp.update { k } }
            "render" -> withContext(Dispatchers.IO) {
                // The local DSP chain over a whole file, written as float WAV (docs/plan/06-dsp-equalizer.md exit check).
                val path = i.getStringExtra("path") ?: return@withContext
                val out = File(g.app.getExternalFilesDir(null), i.getStringExtra("out") ?: "render.wav")
                val chain = DspChain { g.dsp.params }
                g.streams.open(path, PcmEncoding.FLOAT32, 0, 192000, processor = { buf, frames ->
                    chain.apply(buf, frames)
                }).use { s ->
                    chain.configure(s.sampleRate)
                    out.outputStream().buffered().use { o ->
                        val b = ByteArray(65536)
                        while (true) { val n = s.read(b, 0, b.size); if (n < 0) break; o.write(b, 0, n) }
                    }
                }
                Log.i(TAG, "rendered $path -> $out")
            }
            "bigqueue" -> {   // docs/plan/02-playback-engine.md exit check 8: a 20,000-entry queue
                val ids = withContext(Dispatchers.IO) { g.library.libraryOrder() }
                val n = i.getIntExtra("n", 20000)
                val big = List(n) { ids[it % ids.size] }
                g.controller()
                var t = System.nanoTime()
                g.queue.play(big, 0, QueueSource.Mixed)
                Log.i(TAG, "bigqueue: play ${n} in ${(System.nanoTime() - t) / 1_000_000} ms")
                t = System.nanoTime(); g.queue.setShuffle(true)
                Log.i(TAG, "bigqueue: shuffle in ${(System.nanoTime() - t) / 1_000_000} ms")
                var worst = 0L
                repeat(50) {
                    t = System.nanoTime(); p.seekToNext(); g.queue.onMediaItemTransition(p.currentMediaItem, androidx.media3.common.Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)
                    worst = maxOf(worst, System.nanoTime() - t)
                }
                Log.i(TAG, "bigqueue: worst next ${worst / 1_000_000} ms, window ${p.mediaItemCount}")
            }
            "die" -> android.os.Process.killProcess(android.os.Process.myPid())   // process death, as the system does it
            "density" -> MainActivity.debugDensity = i.getStringExtra("v")?.toFloatOrNull()   // this app only; no value: normal
            "font" -> MainActivity.debugFontScale = i.getStringExtra("v")?.toFloatOrNull()    // this app only; no value: normal
            "orient" -> MainActivity.current?.get()?.requestedOrientation = when (i.getStringExtra("v")) {   // this app only
                "land" -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                "port" -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                else -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
            "set" -> {   // --es key <setting key> --es value <value>: any stored setting (a Choice takes the enum name)
                val key = i.getStringExtra("key")
                val v = i.getStringExtra("value") ?: ""
                when (val s = dev.trueform.player.settings.S.all.firstOrNull { it.key == key }) {
                    is dev.trueform.player.settings.Toggle -> g.settings.putRaw(s.key, v.toBoolean())
                    is dev.trueform.player.settings.Number -> g.settings.putRaw(s.key, v.toInt())
                    is dev.trueform.player.settings.Decibels -> g.settings.putRaw(s.key, v.toFloat())
                    is dev.trueform.player.settings.Choice<*>, is dev.trueform.player.settings.Text -> g.settings.putRaw(s!!.key, v)
                    else -> Log.w(TAG, "no stored setting $key")
                }
            }
            "cast_stop" -> g.cast?.stop()
            "cast_blackout" -> g.cast?.server?.blackout(i.getLongExtra("ms", 8000))   // the Wi-Fi blip, simulated

            "cast_log" -> g.cast?.log?.lines()?.takeLast(i.getIntExtra("n", 40))?.forEach { Log.i(TAG, "castlog: $it") }
            "cast_http" -> {   // the cast server without a session, for the PC test of its routes (07-chromecast.md T2)
                val base = g.cast?.startServerForTest()
                val t = withContext(Dispatchers.IO) { g.library.libraryOrder().firstOrNull()?.let { g.library.track(it) } }
                Log.i(TAG, "cast_http: base $base track ${t?.id} ${t?.extension} ${t?.path}")
            }
            "dump" -> {}
            // Music sync (docs/plan/12-sync.md): drive it without the screens; each answers the sync state (TFSYNC).
            "sync_pair" -> g.sync.pair(i.getStringExtra("link") ?: "", "Emulator", BuildConfig.VERSION_NAME, BuildConfig.BUILD_NUMBER.toLong())
            "sync_rules" -> {   // --es json '{"":true,"3/Jazz":false}' --es folder /storage/emulated/0/Music: one library lands
                // in <folder>, several in <folder>/<library name>; a library with a phone folder keeps it
                val o = JSONObject(i.getStringExtra("json") ?: "{}")
                val rules = o.keys().asSequence().associateWith { o.getBoolean(it) }
                val base = i.getStringExtra("folder") ?: "/storage/emulated/0/Music"
                val chosen = g.sync.pcLibraries().filter { dev.trueform.player.sync.SyncPlanner.state(dev.trueform.player.sync.SyncPlanner.key(it.id), rules) != 0 }
                g.sync.saveChoice(rules, chosen.associate { it.id to (it.name to (it.folder ?: if (chosen.size == 1) base else "$base/${it.name}")) })
            }
            "sync_here" -> {   // what Folders to sync shows first after pairing: ticks, phone folders, bytes chosen and to copy
                val libs = g.sync.pcLibraries()
                return withContext(Dispatchers.IO) {
                    val (rules, folders) = g.sync.alreadyHere(libs)
                    val (chosen, toCopy) = g.sync.weigh(rules, libs, folders)
                    JSONObject().put("rules", JSONObject(rules)).put("folders", JSONObject(folders.mapKeys { "${it.key}" }))
                        .put("chosen", chosen).put("toCopy", toCopy).toString()
                }
            }
            "sync_now" -> dev.trueform.player.sync.SyncJob.syncNow(g.app, g.settings)   // the Sync now button (the app on screen)
            "sync_run" -> g.io.launch { g.sync.runSync() }   // poll with sync_state: a broadcast can't wait that long
            "sync_state" -> if (!g.sync.state.value.running) g.sync.refresh()   // a run holds the lock for minutes: answer at once
            "sync_decide" -> {   // --es kind ADDED|DELETED|CHANGED --es action send|keep|putback|keepoff|deletepc|usepc
                val kind = dev.trueform.player.sync.SyncPlanner.Kind.valueOf(i.getStringExtra("kind") ?: "ADDED")
                val ds = g.sync.state.value.decisions.filter { it.kind == kind }
                val err = when (i.getStringExtra("action")) {
                    "send" -> g.sync.sendToPc(ds)
                    "keep" -> g.sync.keepPhoneOnly(ds)
                    "putback" -> g.sync.putBack(ds)
                    "keepoff" -> g.sync.keepOff(ds)
                    "deletepc" -> g.sync.deleteOnPc(ds)
                    "usepc" -> g.sync.usePcCopy(ds)
                    else -> "unknown action"
                }
                if (err != null) Log.w(TAG, "sync_decide: $err")
            }
            "sync_delete" -> g.sync.deleteHere(listOf(i.getStringExtra("path") ?: ""), i.getBooleanExtra("pc", false))?.let { Log.w(TAG, "sync_delete: $it") }
            "sync_approve" -> g.sync.approveRemovals()
            "sync_undo" -> g.sync.lastUndo?.run?.invoke()   // what the snackbar's Undo does
            "sync_unpair" -> g.sync.unpair()
            else -> Log.w(TAG, "unknown command $cmd")
        }
        return when {
            cmd.startsWith("sync") -> syncDump(g)
            cmd == "track" -> trackDump(g, i.getStringExtra("path") ?: "")
            cmd != "render" -> dump(g)
            else -> null
        }
    }

    private suspend fun trackDump(g: AppGraph, path: String): String {
        val t = withContext(Dispatchers.IO) { g.library.trackByPath(path) }
        val o = JSONObject().put("path", path).put("found", t != null).put("title", t?.title ?: "").put("metaState", t?.metaState ?: -1)
        Log.i(TAG, o.toString())
        return o.toString()
    }

    private suspend fun syncDump(g: AppGraph): String {
        val s = g.sync.state.value
        val o = JSONObject().put("paired", s.paired).put("server", s.serverName).put("running", s.running).put("doing", s.doing)
            .put("problem", s.problem?.name ?: "").put("problemText", s.problemText).put("synced", s.synced).put("syncedBytes", s.syncedBytes)
            .put("waiting", s.waiting).put("phoneOnly", s.phoneOnly).put("pcOnly", s.pcOnly).put("libraries", s.libraries)
            .put("askRemove", s.askRemove?.first ?: 0).put("lastSync", s.lastSync).put("offline", JSONArray(s.offline))
            .put("decisions", JSONArray(s.decisions.map { "${it.kind} ${it.libraryName}/${it.path}" }))
            .put("pcDeletable", JSONArray(s.decisions.filter { it.remote?.deletable == true }.map { "${it.kind} ${it.libraryName}/${it.path}" }))
            .put("rules", JSONObject(withContext(Dispatchers.IO) { g.sync.rules() }))
            .put("tracks", withContext(Dispatchers.IO) { g.library.trackCount() })
            .put("log", JSONArray(withContext(Dispatchers.IO) { g.sync.logLines() }.take(12).map { it.second }))
        Log.i("TFSYNC", o.toString())
        return o.toString()
    }

    private suspend fun dump(g: AppGraph): String {
        val p = g.corePlayer
        val q = g.queue.state.value
        val t = g.queue.currentTrack()
        val fmt = g.lastInputFormat
        val scan = g.scanner.progress.value
        val counts = withContext(Dispatchers.IO) { g.library.trackCount() }
        val o = JSONObject()
            .put("state", when (p.playbackState) { Player.STATE_IDLE -> "IDLE"; Player.STATE_BUFFERING -> "BUFFERING"; Player.STATE_READY -> "READY"; else -> "ENDED" })
            .put("playing", p.isPlaying).put("playWhenReady", p.playWhenReady).put("volume", p.volume.toDouble())
            .put("entry", q.current?.id ?: -1).put("track", t?.path ?: "").put("title", t?.displayTitle ?: "")
            .put("position", p.currentPosition).put("duration", p.duration)
            .put("rate", fmt?.sampleRate ?: 0).put("channels", fmt?.channelCount ?: 0).put("encoding", fmt?.pcmEncoding ?: 0)
            .put("queue", q.entries.size).put("index", q.index).put("shuffle", q.shuffle).put("repeat", q.repeat.name)
            .put("window", JSONArray((0 until p.mediaItemCount).map { QueueController.entryIdOf(p.getMediaItemAt(it)) }))
            .put("windowIndex", p.currentMediaItemIndex)
            .put("underruns", g.underruns).put("sinkFrames", g.sink.framesThisStream)
            .put("library", counts).put("scan", "${scan.phase} ${scan.found} ${scan.probed}/${scan.toProbe}")
            .put("scanMs", "${g.scanner.lastTimings.first}/${g.scanner.lastTimings.second}")
            .put("scanLast", g.scanner.last.value?.let { "${if (it.full) "full" else "quick"}: ${it.text()}" } ?: "")
            .put("eqOn", g.dsp.state.value.on).put("preampDb", g.localDsp.preampDb)
            .put("cast", g.cast?.state?.value?.let { "${it.phase} ${it.device ?: ""}".trim() } ?: "unavailable")
            .put("remote", g.cast?.isRemote == true)
            .put("limitDb", (g.localDsp.limiter?.reductionDb ?: 0f).toDouble())
            .put("trackId", t?.id ?: -1).put("suppressed", p.playbackSuppressionReason)
            .put("sleepMin", g.sleepTimer.remainingMin.value ?: -1).put("castBase", g.cast?.server?.baseUrl ?: "")
        Log.i("TFSTATE", o.toString())
        return o.toString()
    }

    private fun fakeLibrary(g: AppGraph, n: Int) {
        val words = ("Love Night Fire River Golden Shadow Dream Électrique Björk Señor Naïve Heart Stone Winter Summer Rain Dance Blue " +
            "Silver Ghost Road Ocean Star Moon Light Dark City Wild Broken Honey Paper Glass Echo Velvet Thunder Quiet").split(' ')
        val r = java.util.Random(1)
        fun name(k: Int) = List(k) { words[r.nextInt(words.size)] }.joinToString(" ")
        g.db.tx {
            for (a in 0 until n / 12) {
                val artist = name(2) + if (a % 3 == 0) " ${a % 40}" else ""
                val album = name(2)
                execSQL("INSERT INTO folders(path, name, depth, tracks_direct, tracks_total, dfs_order) VALUES (?, ?, 0, 12, 12, ?)",
                    arrayOf<Any>("/fake/$a", "$artist - $album", 100_000 + a))
                val folder = compileStatement("SELECT last_insert_rowid()").simpleQueryForLong()
                for (t in 1..12) insert("tracks", null, dev.trueform.player.library.Db.values("path" to "/fake/$a/$t.flac", "folder_id" to folder,
                    "file_name" to "%02d %s.flac".format(t, name(2)), "size" to 1L, "mtime" to 1L, "title" to name(3), "artist" to artist, "album" to album,
                    "track_no" to t, "duration_ms" to 200_000L, "codec" to "flac", "meta_state" to 1, "date_added" to 1L))
            }
        }
        g.db.changed(dev.trueform.player.library.Db.Group.TRACKS, dev.trueform.player.library.Db.Group.FOLDERS)
        Log.i(TAG, "fake: ${g.library.trackCount()} songs")
    }

    private companion object {
        const val TAG = "TFDEBUG"
        var keptEq: dev.trueform.player.dsp.EqState? = null
    }
}
