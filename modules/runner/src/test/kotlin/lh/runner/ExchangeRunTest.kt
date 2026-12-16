package lh.runner

import kotlinx.coroutines.runBlocking
import lh.exec.ExecEvent
import lh.exec.Exchange
import lh.http.HttpEngineConfig
import lh.model.AuthSpec
import lh.model.Body
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.storage.CollectionConfig
import org.junit.jupiter.api.io.TempDir
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExchangeRunTest {
    @TempDir lateinit var tmp: Path
    private val secret = "tok-0123456789-secret"

    /** Raw 127.0.0.1 server: records the head bytes of every request; answers with [respond]. */
    private class Raw(val respond: (Int, String) -> String) : AutoCloseable {
        val heads = CopyOnWriteArrayList<String>()
        private val server = ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"))
        val base get() = "http://127.0.0.1:${server.localPort}"
        init {
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val s = try { server.accept() } catch (e: Exception) { break }
                    thread(isDaemon = true) {
                        s.use {
                            val inp = s.getInputStream()
                            try {
                                while (true) {
                                    val b = StringBuilder()
                                    while (!b.endsWith("\r\n\r\n")) { val c = inp.read(); if (c < 0) return@use; b.append(c.toChar()) }
                                    val head = b.toString().removeSuffix("\r\n\r\n")
                                    val len = Regex("(?i)content-length: (\\d+)").find(head)?.groupValues?.get(1)?.toInt() ?: 0
                                    val body = ByteArray(len).also { var o = 0; while (o < len) o += inp.read(it, o, len - o) }
                                    heads += head + "\r\n\r\n" + String(body)
                                    s.getOutputStream().apply { write(respond(heads.size - 1, head).toByteArray()); flush() }
                                }
                            } catch (_: Exception) {}
                        }
                    }
                }
            }
        }
        override fun close() { server.close() }
    }

    private fun resp(status: String, body: String = "", vararg h: String) = "HTTP/1.1 $status\r\n" + h.joinToString("") { "$it\r\n" } + "Content-Length: ${body.length}\r\n\r\n$body"

    private fun runIt(base: String, auth: AuthSpec, req: lh.model.Request, keep: Boolean, events: MutableList<ExecEvent>): lh.report.RunReport {
        val col = buildCollection(tmp.resolve("c${System.nanoTime()}"), CollectionConfig(name = "c", baseUrl = base, auth = auth, vars = listOf(KeyValue("tok", secret, true, true))), root = listOf(req))
        return runBlocking {
            Runner(Engines.default(HttpEngineConfig(cookieStore = null))).run(Planner.plan(col), null, RunOptions(keepUnmaskedExchanges = keep)) { e -> if (e is RunEvent.Exec) events += e.event }
        }
    }

    private fun postReq() = get("01", "/p", http = HttpSpec("POST", "/p", headers = listOf(KeyValue("X-Mine", "1")), body = Body.Text("application/json", """{"k":"{{tok}}","n":1}""")))

    @Test fun exchangesAreMaskedByDefaultAndNeverCarryTheOriginals() {
        Raw { _, _ -> resp("200 OK", "ok", "Set-Cookie: sid=zzz") }.use { srv ->
            val events = mutableListOf<ExecEvent>()
            val report = runIt(srv.base, AuthSpec.Bearer("{{tok}}"), postReq(), false, events)
            assertTrue(report.passed)
            val ex = events.filterIsInstance<ExecEvent.Response>().single().response.exchanges.single()
            assertTrue(srv.heads.single().contains("Bearer $secret"), "the server really got the secret")
            assertEquals("****", ex.request.headers.first { it.first == "Authorization" }.second)
            assertFalse(String(ex.request.body).contains(secret)); assertContains(String(ex.request.body), "****")
            assertNull(ex.unmasked)
            assertEquals("****", ex.response!!.headers.first { it.first.equals("Set-Cookie", true) }.second)
            assertEquals("****", report.items.single().exchanges.single().request.headers.first { it.first == "Authorization" }.second)
            assertFalse(events.toString().contains(secret), "no event mentions the secret")
        }
    }

    @Test fun revealKeepsTheUnmaskedTwinOnlyWhenAskedAndReportsStripIt() {
        Raw { _, _ -> resp("200 OK", "ok") }.use { srv ->
            val events = mutableListOf<ExecEvent>()
            val report = runIt(srv.base, AuthSpec.Bearer("{{tok}}"), postReq(), true, events)
            val ex = events.filterIsInstance<ExecEvent.Response>().single().response.exchanges.single()
            assertEquals("Bearer $secret", ex.unmasked!!.request.headers.first { it.first == "Authorization" }.second)
            assertContains(String(ex.unmasked!!.request.body), secret)
            assertEquals("****", ex.request.headers.first { it.first == "Authorization" }.second)
            assertNull(report.items.single().exchanges.single().unmasked)
        }
    }

    @Test fun digestChallengeRoundsAreBothRecordedAndTheAnswerIsMasked() {
        Raw { i, _ -> if (i == 0) resp("401 Unauthorized", "", "WWW-Authenticate: Digest realm=\"r\", nonce=\"abc123\", qop=\"auth\"") else resp("200 OK", "in") }.use { srv ->
            val events = mutableListOf<ExecEvent>()
            val report = runIt(srv.base, AuthSpec.Digest("bob", "{{tok}}"), get("01", "/d"), true, events)
            assertTrue(report.passed, report.items.mapNotNull { it.error }.toString())
            val xs: List<Exchange> = events.filterIsInstance<ExecEvent.Response>().single().response.exchanges
            assertEquals(listOf(401, 200), xs.map { it.response!!.status })
            assertEquals(listOf(1, 2), xs.map { it.index })
            assertNull(xs[0].request.headers.firstOrNull { it.first == "Authorization" })
            assertEquals("****", xs[1].request.headers.first { it.first == "Authorization" }.second)
            // what the raw server received for the answer equals the unmasked sent headers
            val rawHead = srv.heads[1].substringBefore("\r\n\r\n").split("\r\n").drop(1)
            assertEquals(rawHead, xs[1].unmasked!!.request.headers.map { "${it.first}: ${it.second}" })
            assertContains(xs[1].unmasked!!.request.headers.first { it.first == "Authorization" }.second, "Digest username=\"bob\"")
        }
    }

    @Test fun failedAfterSendKeepsTheExchangesAndNeverSentHasNone() {
        // server closes the connection without answering
        val dead = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) { runCatching { dead.accept().use { it.getInputStream().read(ByteArray(64)) } } }
        try {
            val events = mutableListOf<ExecEvent>()
            runIt("http://127.0.0.1:${dead.localPort}", AuthSpec.Bearer("{{tok}}"), postReq(), false, events)
            val f = events.filterIsInstance<ExecEvent.Failed>().single()
            val ex = f.exchanges.single()
            assertNull(ex.response); assertNotNull(ex.error)
            assertEquals("****", ex.request.headers.first { it.first == "Authorization" }.second)
        } finally { dead.close() }
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val events = mutableListOf<ExecEvent>()
        runIt("http://127.0.0.1:$port", AuthSpec.NoAuth, get("01", "/x"), false, events)
        assertTrue(events.filterIsInstance<ExecEvent.Failed>().single().exchanges.isEmpty())
    }

    @Test fun postResponseScriptsSeeTheSentHeadersOfTheFinalHopMasked() {
        Raw { _, _ -> resp("200 OK", "ok") }.use { srv ->
            val hooks = FakeHooks { ScriptOutcome.EMPTY }
            val col = buildCollection(
                tmp.resolve("sc"), CollectionConfig(name = "c", baseUrl = srv.base, auth = AuthSpec.Bearer("{{tok}}"), vars = listOf(KeyValue("tok", secret, true, true))),
                root = listOf(get("01", "/p", scripts = lh.model.Scripts(post = "x"))),
            )
            runBlocking { Runner(Engines.default(HttpEngineConfig(cookieStore = null)), hooks).run(Planner.plan(col), null, RunOptions(scriptsTrusted = true)) }
            val call = hooks.calls.last { it.phase == ScriptPhase.POST_RESPONSE }
            val sent = assertNotNull(call.request.sent)
            assertEquals("HTTP/1.1", sent.httpVersion)
            assertEquals("****", sent.headers.first { it.first == "Authorization" }.second)
            assertTrue(sent.headers.any { it.first == "Host" })
            assertFalse(sent.toString().contains(secret))
        }
    }
}
