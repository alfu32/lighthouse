package lh.http

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import lh.exec.ExecEvent
import mockwebserver3.MockResponse
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BehaviourTest {
    private fun cookie(name: String, value: String, extra: String = "") =
        MockResponse.Builder().addHeader("Set-Cookie", "$name=$value; Path=/$extra").body("c").build()

    @Test fun `cookies are stored and replayed, isolated per engine`() = withServer { s ->
        val store = InMemoryCookieStore(); val e = HttpEngine(HttpEngineConfig(cookieStore = store))
        s.enqueue(cookie("sid", "abc")); s.enqueue(ok())
        e.run(req(s.baseUrl("/login"))); s.take()
        e.run(req(s.baseUrl("/next")))
        assertEquals("sid=abc", s.take().headers["Cookie"])
        assertEquals(listOf("sid"), store.all().map { it.name })
        s.enqueue(ok()); HttpEngine().run(req(s.baseUrl("/other")))
        assertNull(s.take().headers["Cookie"])
    }

    @Test fun `expired Set-Cookie deletes and cookies disabled when store is null`() = withServer { s ->
        val e = HttpEngine(HttpEngineConfig(cookieStore = InMemoryCookieStore()))
        s.enqueue(cookie("a", "1")); s.enqueue(cookie("a", "", "; Max-Age=0")); s.enqueue(ok())
        repeat(3) { e.run(req(s.baseUrl())); s.take() }
        s.enqueue(ok()); e.run(req(s.baseUrl()))
        assertNull(s.take().headers["Cookie"])

        val off = HttpEngine(HttpEngineConfig(cookieStore = null))
        s.enqueue(cookie("b", "1")); s.enqueue(ok())
        off.run(req(s.baseUrl())); s.take(); off.run(req(s.baseUrl()))
        assertNull(s.take().headers["Cookie"])
    }

    @Test fun `Cookie header from the user is passed alongside jar cookies`() = withServer { s ->
        s.enqueue(ok()); HttpEngine().run(req(s.baseUrl(), headers = listOf(h("Cookie", "manual=1"))))
        assertEquals("manual=1", s.take().headers["Cookie"])
    }

    @Test fun `read timeout produces a timeout failure`() = withServer { s ->
        s.enqueue(MockResponse.Builder().headersDelay(3, TimeUnit.SECONDS).body("late").build())
        val t0 = System.nanoTime()
        val ev = HttpEngine(HttpEngineConfig(readTimeoutMs = 300)).run(req(s.baseUrl()))
        assertContains(ev.failure!!.error.lowercase(), "timed out")
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 2500)
        assertTrue(ev.none { it is ExecEvent.Completed })
    }

    @Test fun `connection refused reports a clear failure`() {
        val port = java.net.ServerSocket(0).use { it.localPort }
        assertContains(HttpEngine().run(req("http://127.0.0.1:$port/")).failure!!.error, "Connection failed")
    }

    @Test fun `timings reflect server delay`() = withServer { s ->
        s.enqueue(MockResponse.Builder().headersDelay(400, TimeUnit.MILLISECONDS).body("x").build())
        val t = HttpEngine().run(req(s.baseUrl())).response.timings
        assertTrue(t.ttfbMs in 300..2000, "ttfb=${t.ttfbMs}")
        assertTrue(t.totalMs >= t.ttfbMs, "total=${t.totalMs}")
        assertTrue(t.dnsMs >= 0 && t.connectMs >= 0 && t.tlsMs == 0L)
    }

    @Test fun `large bodies spill to disk above the threshold`() = withServer { s ->
        val dir = Files.createTempDirectory("lh-spill")
        val big = "x".repeat(5000)
        s.enqueue(ok(big)); s.enqueue(ok("small"))
        val e = HttpEngine(HttpEngineConfig(spillThresholdBytes = 1000, previewBytes = 100, spillDir = dir))
        val ev = e.run(req(s.baseUrl()))
        val r = ev.response
        assertEquals(5000, r.sizeBytes); assertEquals(100, r.body.size)
        val file = ev.logs().single { it.startsWith("body-file:") }.removePrefix("body-file: ").substringBefore(" size=")
        assertContentEquals(big.toByteArray(), Files.readAllBytes(Path.of(file)))
        val small = e.run(req(s.baseUrl()))
        assertEquals("small", small.response.text); assertTrue(small.logs().none { it.startsWith("body-file") })
    }

    @Test fun `spilling also works for decoded gzip bodies`() = withServer { s ->
        val big = "abcdefghij".repeat(2000).toByteArray()
        val gz = java.io.ByteArrayOutputStream().also { o -> java.util.zip.GZIPOutputStream(o).use { it.write(big) } }.toByteArray()
        s.enqueue(MockResponse.Builder().addHeader("Content-Encoding", "gzip").body(okio.Buffer().write(gz)).build())
        val ev = HttpEngine(HttpEngineConfig(spillThresholdBytes = 1000, spillDir = Files.createTempDirectory("lh-spill"))).run(req(s.baseUrl()))
        assertEquals(20000, ev.response.sizeBytes)
    }

    @Test fun `cancelling the flow aborts a blocked call quickly`() = withServer { s ->
        s.enqueue(MockResponse.Builder().headersDelay(30, TimeUnit.SECONDS).body("never").build())
        val e = HttpEngine()
        val events = mutableListOf<ExecEvent>()
        val elapsed = runBlocking {
            val job = launch(Dispatchers.Default) { e.execute(req(s.baseUrl())).toList(events) }
            delay(500)
            val t0 = System.nanoTime()
            job.cancelAndJoin()
            (System.nanoTime() - t0) / 1_000_000
        }
        assertTrue(elapsed < 3000, "cancel took ${elapsed}ms")
        assertTrue(events.none { it is ExecEvent.Failed || it is ExecEvent.Response || it is ExecEvent.Completed })
    }

    @Test fun `a cancelled engine call does not poison later requests`() = withServer { s ->
        val e = HttpEngine()
        s.enqueue(MockResponse.Builder().headersDelay(30, TimeUnit.SECONDS).body("never").build())
        runBlocking { val j = launch(Dispatchers.Default) { e.execute(req(s.baseUrl())).toList() }; delay(300); j.cancelAndJoin() }
        s.enqueue(ok("fine"))
        assertEquals("fine", e.run(req(s.baseUrl("/again"))).response.text)
    }
}

class KeyParsingTest {
    private fun res(n: String) = KeyParsingTest::class.java.getResource("/keys/$n")!!.readText()

    @Test fun `parses PKCS8 PKCS1 RSA and SEC1 EC keys`() {
        assertEquals("EC", parsePrivateKey(res("ec-pkcs8.pem")).algorithm)
        assertEquals("EC", parsePrivateKey(res("ec-sec1.pem")).algorithm)
        assertEquals("RSA", parsePrivateKey(res("rsa-pkcs1.pem")).algorithm)
    }

    @Test fun `SEC1 and PKCS8 forms of the same EC key agree`() {
        val a = parsePrivateKey(res("ec-pkcs8.pem")) as java.security.interfaces.ECPrivateKey
        val b = parsePrivateKey(res("ec-sec1.pem")) as java.security.interfaces.ECPrivateKey
        assertEquals(a.s, b.s)
    }

    @Test fun `encrypted keys give an actionable error`() {
        val ex = runCatching { parsePrivateKey(res("ec-encrypted.pem")) }.exceptionOrNull()
        assertContains(ex!!.message!!, "PKCS#12")
    }

    @Test fun `non-key input is rejected`() {
        assertTrue(runCatching { parsePrivateKey("hello") }.isFailure)
    }
}
