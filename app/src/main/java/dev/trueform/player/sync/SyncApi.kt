package dev.trueform.player.sync

import android.content.Context
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** What [SyncApi] needs to know to reach the PC ([SyncConf]; a list of its own in the JVM tests). */
interface PcAddresses {
    /** The PC's addresses, the one that answered last first. */
    val urls: List<String>
    val token: String?
    fun preferUrl(u: String)
}

/** Where the PC is and the phone's key to it. The key lives in no-backup storage: a restored phone pairs again. */
class SyncConf(context: Context) : PcAddresses {
    private val prefs = context.getSharedPreferences("sync", Context.MODE_PRIVATE)
    private val tokenFile = File(context.noBackupFilesDir, "sync-token")

    override var urls: List<String>
        get() = prefs.getString("urls", null)?.let { s -> JSONArray(s).let { a -> List(a.length()) { a.getString(it) } } } ?: emptyList()
        set(v) = prefs.edit().putString("urls", JSONArray(v.distinct()).toString()).apply()
    var serverName: String
        get() = prefs.getString("server_name", "") ?: ""
        set(v) = prefs.edit().putString("server_name", v).apply()
    var pairedAt: Long
        get() = prefs.getLong("paired_at", 0)
        set(v) = prefs.edit().putLong("paired_at", v).apply()
    var lastSync: Long
        get() = prefs.getLong("last_sync", 0)
        set(v) = prefs.edit().putLong("last_sync", v).apply()
    override var token: String?
        get() = tokenFile.takeIf { it.exists() }?.readText()?.trim()?.takeIf { it.isNotEmpty() }
        set(v) { if (v == null) tokenFile.delete() else tokenFile.writeText(v) }
    val paired get() = token != null && urls.isNotEmpty()

    override fun preferUrl(u: String) { urls = listOf(u) + urls.filter { it != u } }
    fun forget() { token = null; prefs.edit().clear().apply() }
}

/**
 * Cloudform's music routes (Cloudform docs/api.md, "Music sync for TrueForm") over HttpURLConnection. The paired address
 * first, then the others the PC lists (home network, public HTTPS), as Cloudform's own app does.
 */
class SyncApi(private val conf: PcAddresses, private val userAgent: String) {
    /** The PC answered with an error: [code] is Cloudform's stable code (`exists`, `music_sync_off`, …). */
    class HttpError(val status: Int, val code: String, message: String, val detail: JSONObject?) : IOException(message)

    /** Something answered at [url], but not Cloudform (a hotspot's sign-in page, another server): the PC is not there. [seen] is for the log. */
    class NotThePc(url: String, seen: String) : IOException(
        "Something other than Cloudform answers at ${url.substringAfter("://").substringBefore('/')}. Is the phone on the PC's network?", IOException(seen))

    data class Paired(val token: String, val serverName: String, val altUrls: List<String>)
    data class Library(val id: Long, val name: String, val online: Boolean, val writable: Boolean, val files: Long, val bytes: Long, val indexing: Long)
    data class Libraries(val serverName: String, val cacheId: String, val altUrls: List<String>, val libraries: List<Library>)
    data class Folder(val dir: String, val files: Long, val bytes: Long)
    data class Entry(val path: String, val size: Long, val mtime: Long, val sha: String, val deleted: Boolean, val deletable: Boolean)
    data class Changes(val cacheId: String, val reset: Boolean, val cursor: Long, val more: Boolean, val entries: List<Entry>)
    data class Upload(val id: String, val offset: Long, val chunk: Long)
    data class Deleted(val trashed: List<Pair<String, Long>>, val refused: List<Pair<String, String>>)

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    private fun open(base: String, path: String, method: String, token: String?, readTimeout: Int = 30_000) =
        (URL(base.trimEnd('/') + "/api/v1" + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 10_000
            this.readTimeout = readTimeout
            instanceFollowRedirects = false
            setRequestProperty("User-Agent", userAgent)
            setRequestProperty("Accept", "application/json")
            setRequestProperty("X-Cloudform", "1")   // Cloudform's CSRF guard, needed while pairing (no token yet)
            if (token != null) setRequestProperty("Authorization", "Bearer $token")
        }

    /** Cloudform's errors always carry a code; an answer without one is not its own (a proxy whose PC is off, a hotspot). */
    private fun error(c: HttpURLConnection, status: Int): IOException {
        val text = runCatching { c.errorStream?.use { it.readBytes().decodeToString() } }.getOrNull().orEmpty()
        val j = runCatching { JSONObject(text) }.getOrNull()
        val code = j?.optString("error").orEmpty()
        if (j == null || code.isEmpty()) return NotThePc("${c.url}", "status $status: ${text.trim().take(80)}")
        return HttpError(status, code, j.optString("message").takeIf { it.isNotBlank() } ?: "The PC answered $status.", j.optJSONObject("detail"))
    }

    /** An answer that is not the JSON expected closed the app (every start checks: on such a network it did not open again). */
    private fun <T> read(url: String, text: String, parse: (String) -> T): T =
        try { parse(text) } catch (e: JSONException) { throw NotThePc(url, text.trim().take(80)) }

    private fun send(base: String, method: String, path: String, body: Any?, token: String?): String {
        val c = open(base, path, method, token)
        try {
            when (body) {
                is JSONObject -> {
                    c.doOutput = true
                    c.setRequestProperty("Content-Type", "application/json")
                    c.outputStream.use { it.write(body.toString().toByteArray()) }
                }
                is ByteArray -> {
                    c.doOutput = true
                    c.setRequestProperty("Content-Type", "application/octet-stream")
                    c.setFixedLengthStreamingMode(body.size)
                    c.outputStream.use { it.write(body) }
                }
            }
            val status = c.responseCode
            if (status !in 200..299) throw error(c, status)
            return if (status == 204) "" else c.inputStream.use { it.readBytes().decodeToString() }
        } finally {
            c.disconnect()
        }
    }

    /** Each address in turn while the PC isn't found there; an answer of its own, even an error, ends the search. */
    private fun <T> anyAddress(block: (String) -> T): T {
        val urls = conf.urls
        if (urls.isEmpty()) throw IOException("Not paired with a PC.")
        var last: IOException? = null
        for (u in urls) {
            try {
                return block(u).also { if (u != urls.first()) conf.preferUrl(u) }
            } catch (e: HttpError) {
                throw e
            } catch (e: IOException) {
                last = e
            }
        }
        throw last!!
    }

    private fun <T> call(method: String, path: String, body: Any? = null, parse: (String) -> T): T =
        anyAddress { read(it, send(it, method, path, body, conf.token), parse) }

    /** For requests answered with nothing (204), or with JSON nobody needs. */
    private val nothing: (String) -> Unit = { if (it.isNotBlank() && it.trimStart()[0] !in "{[") throw JSONException("not JSON") }

    // --- pairing -------------------------------------------------------------------------------------------------------

    /** Pairs with the code from Cloudform's "Pair a phone → TrueForm" (a `trueform://pair` link). */
    fun pair(server: String, code: String, name: String, version: String, versionCode: Long): Paired {
        val info = read(server, send(server, "GET", "/info", null, null), ::JSONObject)
        if (!info.optBoolean("music_sync")) throw HttpError(404, "music_sync_off",
            "Music sync is turned off on ${info.optString("name", "the PC")}. Turn it on in Cloudform: Settings → Music sync.", null)
        val device = JSONObject().put("name", name).put("platform", "android").put("app_version", version).put("app_version_code", versionCode)
        return read(server, send(server, "POST", "/pair", JSONObject().put("code", code).put("device", device), null)) {
            val r = JSONObject(it)
            Paired(r.getString("token"), r.optString("server_name"), r.optJSONArray("alt_urls").strings())
        }
    }

    private fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else List(length()) { getString(it) }

    // --- reading -------------------------------------------------------------------------------------------------------

    fun libraries(): Libraries = call("GET", "/music/libraries") { text ->
        val j = JSONObject(text)
        val a = j.getJSONArray("libraries")
        Libraries(j.optString("server_name"), j.getString("cache_id"), j.optJSONArray("alt_urls").strings(), List(a.length()) {
            val l = a.getJSONObject(it)
            Library(l.getLong("id"), l.getString("name"), l.getBoolean("online"), l.getBoolean("writable"), l.getLong("files"),
                l.getLong("bytes"), l.getLong("indexing"))
        })
    }

    fun folders(lib: Long): List<Folder> = call("GET", "/music/folders?library=$lib") { text ->
        val a = JSONArray(text)
        List(a.length()) { a.getJSONObject(it).let { f -> Folder(f.getString("dir"), f.getLong("files"), f.getLong("bytes")) } }
    }

    fun changes(lib: Long, cacheId: String, since: Long): Changes = call("GET", "/music/changes?library=$lib&cache_id=${enc(cacheId)}&since=$since") { text ->
        val j = JSONObject(text)
        val a = j.getJSONArray("entries")
        Changes(j.getString("cache_id"), j.getBoolean("reset"), j.getLong("cursor"), j.getBoolean("more"), List(a.length()) {
            val e = a.getJSONObject(it)
            Entry(e.getString("path"), e.getLong("size"), e.getLong("mtime"), e.getString("sha256"), e.getBoolean("deleted"), e.optBoolean("deletable"))
        })
    }

    /**
     * Downloads a file into [tmp], resuming from what [tmp] already holds; [progress] gets the bytes written in this call.
     * The caller checks the checksum: a file that changed on the PC meanwhile doesn't match and is fetched again.
     */
    fun download(lib: Long, path: String, tmp: File, progress: (Long) -> Unit) = anyAddress { base ->
        val have = if (tmp.exists()) tmp.length() else 0L
        val c = open(base, "/music/file?library=$lib&path=${enc(path)}", "GET", conf.token, readTimeout = 60_000)
        try {
            if (have > 0) c.setRequestProperty("Range", "bytes=$have-")
            val status = c.responseCode
            if (status == 416) return@anyAddress   // already whole
            if (status != 200 && status != 206) throw error(c, status)
            if (c.contentType.orEmpty().startsWith("text/html")) throw NotThePc(base, "a page, not the file")
            tmp.parentFile?.mkdirs()
            java.io.FileOutputStream(tmp, status == 206 && have > 0).use { out ->
                c.inputStream.use { inp ->
                    val buf = ByteArray(256 * 1024)
                    var done = 0L
                    while (true) {
                        if (Thread.currentThread().isInterrupted) throw IOException("stopped")
                        val n = inp.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        progress(done)
                    }
                }
            }
        } finally {
            c.disconnect()
        }
    }

    // --- writing -------------------------------------------------------------------------------------------------------

    fun uploadStart(lib: Long, path: String, size: Long, sha: String, replaces: String?): Upload {
        val body = JSONObject().put("library", lib).put("path", path).put("size", size).put("sha256", sha)
        if (replaces != null) body.put("replaces", replaces)
        return call("POST", "/music/uploads", body) { JSONObject(it).let { j -> Upload(j.getString("upload_id"), j.getLong("offset"), j.getLong("chunk_size")) } }
    }

    /** Sends one chunk; answers the PC's new offset. */
    fun uploadChunk(id: String, offset: Long, bytes: ByteArray): Long =
        call("PUT", "/music/uploads/$id?offset=$offset", bytes) { JSONObject(it).getLong("offset") }

    fun uploadCommit(id: String) = call("POST", "/music/uploads/$id/commit", parse = nothing)

    /**
     * Deletes [items] (path, checksum) on the PC, [MAX_DELETE] at a time as it takes no more in one request. [settle] gets each
     * answer before the next request goes out: what the PC took is done with, even when a later request fails.
     */
    fun delete(lib: Long, items: List<Pair<String, String>>, settle: (Deleted) -> Unit) {
        for (some in items.chunked(MAX_DELETE)) {
            val a = JSONArray()
            for ((p, sha) in some) a.put(JSONObject().put("path", p).put("sha256", sha))
            settle(call("POST", "/music/delete", JSONObject().put("library", lib).put("items", a).put("dry_run", false)) { text ->
                val j = JSONObject(text)
                val t = j.getJSONArray("trashed")
                val r = j.getJSONArray("refused")
                Deleted(List(t.length()) { t.getJSONObject(it).let { x -> x.getString("path") to x.getLong("trash_id") } },
                    List(r.length()) { r.getJSONObject(it).let { x -> x.getString("path") to x.getString("reason") } })
            })
        }
    }

    /** Undo of a delete: the file goes back where it was on the PC. */
    fun restore(trashId: Long) = call("POST", "/trash/$trashId/restore", parse = nothing)

    fun status(files: Long, bytes: Long, waiting: Long, decisions: Long, lastSync: Long) =
        call("PUT", "/music/status", JSONObject().put("files", files).put("bytes", bytes).put("waiting", waiting)
            .put("decisions", decisions).put("last_sync", lastSync), nothing)

    companion object {
        /** Cloudform's limit for one delete request (its docs/api.md). */
        const val MAX_DELETE = 200
    }
}
