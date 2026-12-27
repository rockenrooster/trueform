package dev.trueform.player

import dev.trueform.player.sync.PcAddresses
import dev.trueform.player.sync.SyncApi
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** [SyncApi] against servers on this PC: Cloudform's answers, and what else may answer at the PC's address (12-sync.md 6.5). */
class SyncApiTest {
    private val sockets = ArrayList<ServerSocket>()

    private class Pc(override var urls: List<String>) : PcAddresses {
        override val token = "secret"
        override fun preferUrl(u: String) { urls = listOf(u) + urls.filter { it != u } }
    }

    private class Answer(val status: Int, val body: String = "", val type: String = "application/json", val headers: String = "")

    /** A small HTTP server; [answer] gets "METHOD /path" and the request's body. (Android's test classpath has no HttpServer.) */
    private fun server(answer: (String, String) -> Answer): String {
        val s = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).also { sockets += it }
        thread(isDaemon = true) {
            while (true) try {
                s.accept().use { c ->
                    val inp = c.getInputStream().buffered()
                    val request = line(inp).split(' ')
                    var length = 0
                    while (true) { val h = line(inp); if (h.isEmpty()) break; if (h.startsWith("content-length:", true)) length = h.substringAfter(':').trim().toInt() }
                    val body = ByteArray(length).also { b -> var n = 0; while (n < length) { val r = inp.read(b, n, length - n); if (r < 0) break; n += r } }
                    val a = answer("${request[0]} ${request[1].removePrefix("/api/v1")}", String(body))
                    val bytes = a.body.toByteArray()
                    c.getOutputStream().apply {
                        write(("HTTP/1.1 ${a.status} X\r\nContent-Type: ${a.type}\r\nContent-Length: ${bytes.size}\r\n${a.headers}Connection: close\r\n\r\n").toByteArray())
                        write(bytes); flush()
                    }
                }
            } catch (e: IOException) { if (s.isClosed) return@thread }
        }
        return "http://127.0.0.1:${s.localPort}"
    }

    private fun line(inp: InputStream): String {
        val out = ByteArrayOutputStream()
        while (true) { val b = inp.read(); if (b < 0 || b == '\n'.code) break; if (b != '\r'.code) out.write(b) }
        return out.toString()
    }

    @After fun stop() = sockets.forEach { it.close() }

    private val libraries = """{"server_name":"PC","cache_id":"c1","alt_urls":[],"libraries":[
        {"id":3,"name":"Music","online":true,"writable":true,"files":2,"bytes":10,"indexing":0}]}"""
    private val page = Answer(200, "<!DOCTYPE html><html><body>Sign in to the hotel's Wi-Fi</body></html>", "text/html")

    private fun api(vararg urls: String) = Pc(urls.toList()).let { it to SyncApi(it, "test") }

    /** Everything that may stand at the PC's address, without being it: the next address is asked, and remembered. */
    @Test
    fun whatIsNotCloudformIsPassedOver() {
        val pc = server { _, _ -> Answer(200, libraries) }
        for ((what, other) in listOf(
            "a page" to page,
            "a page with an error" to Answer(502, "<html>Bad gateway</html>", "text/html"),
            "nothing" to Answer(200, ""),
            "other JSON" to Answer(200, """{"hello":"world"}"""),
            "a JSON error without a code" to Answer(404, """{"message":"not found"}"""),
            "a redirect" to Answer(302, "", headers = "Location: http://127.0.0.1:1/login\r\n"),
        )) {
            val wrong = server { _, _ -> other }
            val (conf, api) = api(wrong, pc)
            assertEquals(what, "Music", api.libraries().libraries.single().name)
            assertEquals(what, listOf(pc, wrong), conf.urls)
            try {
                api(wrong).second.libraries()
                fail("$what was taken for the PC")
            } catch (e: IOException) {   // the engine's "Can't reach …"
                assertFalse(what, e is SyncApi.HttpError)
            }
        }
    }

    @Test
    fun anErrorOfCloudformsEndsTheSearch() {
        val asked = CopyOnWriteArrayList<String>()
        val off = server { _, _ -> Answer(404, """{"error":"music_sync_off","message":"Music sync is off."}""") }
        val second = server { r, _ -> asked += r; Answer(200, libraries) }
        try {
            api(off, second).second.libraries()
            fail("no error")
        } catch (e: SyncApi.HttpError) {
            assertEquals("music_sync_off", e.code); assertEquals("Music sync is off.", e.message); assertEquals(404, e.status)
        }
        assertTrue("$asked", asked.isEmpty())
    }

    /** Answers nobody reads are looked at too: a page is not a "done". */
    @Test
    fun aRequestAnsweredWithNothing() {
        api(server { _, _ -> Answer(204) }).second.status(1, 2, 3, 4, 5)
        api(server { _, _ -> Answer(200, """{"path":"a.mp3"}""") }).second.uploadCommit("u")
        for (call in listOf<(SyncApi) -> Unit>({ it.restore(7) }, { it.uploadCommit("u") }, { it.status(1, 2, 3, 4, 5) })) {
            try { call(api(server { _, _ -> page }).second); fail("a page was taken for an answer") } catch (e: SyncApi.NotThePc) { }
        }
    }

    @Test
    fun aPageIsNotAFile() {
        val tmp = File.createTempFile("sync", ".part").apply { delete() }
        try {
            val (_, wrong) = api(server { _, _ -> page })
            try { wrong.download(3, "a.mp3", tmp) { }; fail("a page was saved as music") } catch (e: SyncApi.NotThePc) { }
            assertFalse(tmp.exists())
            api(server { r, _ -> Answer(200, "song bytes of $r", "audio/mpeg") }).second.download(3, "x y.mp3", tmp) { }
            assertEquals("song bytes of GET /music/file?library=3&path=x%20y.mp3", tmp.readText())
        } finally { tmp.delete() }
    }

    @Test
    fun aPairingLinkToSomethingElse() {
        val url = server { _, _ -> page }
        try { api().second.pair(url, "code", "phone", "1", 1); fail("paired with a page") } catch (e: SyncApi.NotThePc) {
            // the pairing page shows it as it is
            assertEquals("Something other than Cloudform answers at ${url.removePrefix("http://")}. Is the phone on the PC's network?", e.message)
        }
    }

    /** Cloudform as it is: it refuses more than 200 files at once, and trashes what it is given. */
    private fun trash(log: MutableList<String>, fails: (Int) -> Boolean = { false }): String {
        var requests = 0
        return server { r, body ->
            assertEquals("POST /music/delete", r)
            val items = JSONObject(body).getJSONArray("items")
            log += "asked for ${items.length()}"
            when {
                items.length() !in 1..200 -> Answer(400, """{"error":"bad_request","message":"1 to 200 files"}""")
                fails(requests++) -> Answer(502, "gone", "text/plain")
                else -> Answer(200, JSONObject().put("refused", JSONArray()).put("trashed", JSONArray().also { t ->
                    for (i in 0 until items.length()) t.put(JSONObject().put("path", items.getJSONObject(i).getString("path")).put("trash_id", 1000 + i))
                }).toString())
            }
        }
    }

    private val many = List(450) { "Album/$it.mp3" to "sha$it" }

    @Test
    fun manyFilesAreDeletedInTurnsAndEachIsSettledFirst() {
        val log = CopyOnWriteArrayList<String>()
        val gone = ArrayList<String>()
        api(trash(log)).second.delete(3, many) { d -> gone += d.trashed.map { it.first }; log += "settled ${d.trashed.size}" }
        assertEquals(listOf("asked for 200", "settled 200", "asked for 200", "settled 200", "asked for 50", "settled 50"), log)
        assertEquals(many.map { it.first }, gone)
        log.clear()
        api(trash(log)).second.delete(3, emptyList()) { fail("nothing to settle") }
        assertTrue(log.isEmpty())
    }

    @Test
    fun whatThePcTookIsSettledWhenALaterRequestFails() {
        val gone = ArrayList<String>()
        try {
            api(trash(CopyOnWriteArrayList()) { it == 1 }).second.delete(3, many) { d -> gone += d.trashed.map { it.first } }
            fail("the second request failed")
        } catch (e: IOException) { }
        assertEquals(many.take(200).map { it.first }, gone)
    }
}
