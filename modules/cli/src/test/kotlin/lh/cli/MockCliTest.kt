package lh.cli

import lh.model.Assertion
import lh.model.HttpSpec
import lh.model.Request
import lh.storage.CollectionConfig
import lh.storage.CollectionRepository
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.ConnectException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail

/** Offscreen mock commands: foreground run, background start/status/logs/stop, and `lh run --with-mock`. */
class MockCliTest {
    @TempDir lateinit var tmp: Path

    private val http = HttpClient.newHttpClient()
    private fun get(url: String): HttpResponse<String> = http.send(HttpRequest.newBuilder(URI(url)).build(), HttpResponse.BodyHandlers.ofString())
    private fun stream() = ByteArrayOutputStream().let { it to PrintStream(it, true) }

    private fun mockFile(name: String = "api", body: String = """{"msg":"hi"}"""): Path {
        val f = tmp.resolve("$name.mock.yaml")
        Files.writeString(f, "name: $name\nport: 0\nroutes:\n  - match: { method: GET, path: /hello }\n    response:\n      headers: { Content-Type: application/json }\n      body: '$body'\n")
        return f
    }

    private fun eventually(timeoutMs: Long = 10_000, what: String, cond: () -> Boolean) {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < end) { if (runCatching(cond).getOrDefault(false)) return; Thread.sleep(40) }
        fail("timed out waiting for $what")
    }

    private fun refused(url: String) = try { get(url); false } catch (e: java.io.IOException) { e is ConnectException || e.cause is ConnectException }

    @Test fun mockRunServesInTheForegroundLogsRequestsAndStopsOnSignal() {
        val (outBytes, out) = stream(); val (errBytes, err) = stream()
        val stop = CountDownLatch(1)
        var code = -1
        val t = thread { code = MockService.serve(mockFile(), out, err, stop, watch = false) }
        eventually(what = "banner") { "serving" in errBytes.toString() }
        val url = Regex("at (http://\\S+)").find(errBytes.toString())!!.groupValues[1]
        val r = get("$url/hello")
        assertEquals(200, r.statusCode()); assertEquals("""{"msg":"hi"}""", r.body())
        assertEquals(404, get("$url/nope").statusCode())
        eventually(what = "request log lines") { outBytes.toString().lines().count { "->" in it } >= 2 }
        assertTrue(outBytes.toString().lines().any { "GET /hello -> 200" in it }, outBytes.toString())
        assertTrue(outBytes.toString().lines().any { "GET /nope -> 404" in it && "(no route)" in it }, outBytes.toString())
        stop.countDown(); t.join(10_000)
        assertEquals(0, code)
        assertTrue(refused("$url/hello"), "mock must stop listening after stop")
    }

    @Test fun mockRunReportsBadFilesAndBusyPortsClearly() {
        val bad = tmp.resolve("bad.mock.yaml"); Files.writeString(bad, "name: bad\nroutes:\n  - match: { path: \"/a/{\" }\n    response: { body: x }\n")
        val (_, out) = stream(); val (_, err) = stream()
        val e = assertFailsWith<ConfigError> { MockService.serve(bad, out, err, CountDownLatch(0), watch = false) }
        assertTrue("bad path pattern" in e.message!!, e.message)
        assertEquals(2, captureCli("mock", "run", tmp.resolve("missing.mock.yaml").toString()).code)

        java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { busy ->
            val f = tmp.resolve("busy.mock.yaml"); Files.writeString(f, "name: busy\nport: ${busy.localPort}\nroutes: []\n")
            val e2 = assertFailsWith<ConfigError> { MockService.serve(f, out, err, CountDownLatch(0), watch = false) }
            assertTrue("already in use" in e2.message!!, e2.message)
        }
    }

    @Test fun backgroundMockLifecycleStartStatusLogsStop() {
        val reg = MockRegistry(tmp.resolve("home"))
        val (o, out) = stream()
        MockService.start(mockFile("bg"), out, reg)
        try {
            val entry = reg.get("bg") ?: fail("not registered")
            assertTrue(MockRegistry.isAlive(entry))
            assertEquals("""{"msg":"hi"}""", get("${entry.baseUrl}/hello").body())
            val (s, sOut) = stream(); MockService.status(sOut, reg)
            assertTrue("bg" in s.toString() && entry.baseUrl in s.toString() && entry.pid.toString() in s.toString(), s.toString())
            eventually(what = "log line in file") { Files.readString(Path.of(entry.log)).contains("GET /hello -> 200") }
            val (l, lOut) = stream(); MockService.logs("bg", 20, false, lOut, registry = reg)
            assertTrue("GET /hello -> 200" in l.toString(), l.toString())
            assertFailsWith<ConfigError> { MockService.start(mockFile("bg"), out, reg) }   // same name twice
        } finally {
            val (stopped, sOut) = stream()
            MockService.stop(listOf("bg"), false, sOut, reg)
            assertTrue("stopped mock 'bg'" in stopped.toString())
        }
        val url = o.toString().let { Regex("at (http://\\S+?);").find(it)!!.groupValues[1] }
        eventually(what = "port closed") { refused("$url/hello") }
        assertTrue(reg.list().isEmpty(), reg.list().toString())
        val (n, nOut) = stream(); MockService.status(nOut, reg)
        assertTrue("no mocks running" in n.toString())
        assertFailsWith<CliError> { MockService.stop(listOf("bg"), false, nOut, reg) }
    }

    @Test fun staleRegistryEntriesAreDroppedAndNeverKillUnrelatedProcesses() {
        val reg = MockRegistry(tmp.resolve("home"))
        val me = ProcessHandle.current()
        // A dead pid and a live pid whose start time does not match (a recycled pid) must both be treated as stale.
        reg.put(MockEntry("ghost", 999_999_999L, 1, 1, "127.0.0.1", 1, "http://127.0.0.1:1", "x", "x"))
        reg.put(MockEntry("recycled", me.pid(), 42, 42, "127.0.0.1", 1, "http://127.0.0.1:1", "x", "x"))
        assertTrue(reg.live().isEmpty())
        assertTrue(reg.list().isEmpty())
        assertTrue(me.isAlive)
    }

    @Test fun withMockStartsBeforeTheRunExposesItsUrlAndStopsAfter() {
        val root = tmp.resolve("col")
        val repo = CollectionRepository()
        repo.create(root, "m"); repo.saveConfig(root, CollectionConfig(name = "m", baseUrl = "{{mock.api.url}}"))
        repo.createRequest(root, "", Request(name = "01 hello", http = HttpSpec("GET", "/hello"),
            assertions = listOf(Assertion("status", op = "eq", value = "200"), Assertion("jsonpath", path = "$.msg", op = "eq", value = "hi"))))
        repo.createRequest(root, "", Request(name = "02 via mockUrl", http = HttpSpec("GET", "{{mockUrl}}/hello"), assertions = listOf(Assertion("status", op = "eq", value = "200"))))

        val r = captureCli("run", root.toString(), "--with-mock", mockFile().toString())
        assertEquals(0, r.code, r.all)
        assertTrue("01 hello" in r.out && "02 via mockUrl" in r.out, r.all)
        val url = Regex("started at (http://\\S+)").find(r.err)!!.groupValues[1]
        assertTrue(refused("$url/hello"), "mock must be stopped after the run")
    }

    @Test fun withMockStopsTheMockEvenWhenTheRunFailsAndRejectsBadMockFiles() {
        val root = tmp.resolve("col")
        val repo = CollectionRepository()
        repo.create(root, "m"); repo.saveConfig(root, CollectionConfig(name = "m", baseUrl = "{{mockUrl}}"))
        repo.createRequest(root, "", Request(name = "01 missing", http = HttpSpec("GET", "/missing"), assertions = listOf(Assertion("status", op = "eq", value = "200"))))
        val r = captureCli("run", root.toString(), "--with-mock", mockFile().toString())
        assertEquals(1, r.code, r.all)
        val url = Regex("started at (http://\\S+)").find(r.err)!!.groupValues[1]
        assertTrue(refused("$url/hello"))

        val bad = tmp.resolve("bad.mock.yaml"); Files.writeString(bad, "name: [unterminated\n")
        val b = captureCli("run", root.toString(), "--with-mock", bad.toString())
        assertEquals(3, b.code, b.all)
    }
}
