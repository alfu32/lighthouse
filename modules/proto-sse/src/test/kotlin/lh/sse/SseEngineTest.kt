package lh.sse

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import lh.exec.Capability
import lh.exec.Direction
import lh.exec.ExecEvent
import lh.exec.ProtocolEngine
import lh.exec.ResolvedRequest
import lh.model.Body
import lh.model.KeyValue
import lh.model.Request
import lh.model.SseSpec
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.ServiceLoader
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SseEngineTest {
    private val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).also {
        it.executor = Executors.newCachedThreadPool()
        it.start()
    }
    private val base get() = "http://127.0.0.1:${server.address.port}"

    @AfterEach fun stop() { server.stop(0); (server.executor as java.util.concurrent.ExecutorService).shutdownNow() }

    private fun route(path: String, h: (HttpExchange) -> Unit) {
        server.createContext(path) { ex -> try { h(ex) } catch (_: java.io.IOException) { /* client went away */ } finally { ex.close() } }
    }

    private fun HttpExchange.sse(status: Int = 200, contentType: String? = "text/event-stream") {
        if (contentType != null) responseHeaders.add("Content-Type", contentType)
        sendResponseHeaders(status, 0)                // chunked
    }

    private fun HttpExchange.emit(s: String, pauseMs: Long = 0) {
        responseBody.write(s.toByteArray(Charsets.UTF_8)); responseBody.flush()
        if (pauseMs > 0) Thread.sleep(pauseMs)
    }

    private fun run(spec: SseSpec, name: String = "t"): List<ExecEvent> = runBlocking {
        withTimeout(30_000) { SseEngine().execute(ResolvedRequest(Request(name = name, protocol = "sse", sse = spec), emptyMap())).toList() }
    }

    private fun spec(path: String, block: SseSpec.() -> SseSpec = { this }) = SseSpec(url = base + path, durationMs = 20_000).block()

    private fun messages(evs: List<ExecEvent>) = evs.filterIsInstance<ExecEvent.Message>().map { it.payload.toString(Charsets.UTF_8) }

    @Test fun serviceLoaderFindsEngine() {
        val e = ServiceLoader.load(ProtocolEngine::class.java).firstOrNull { it.id == "sse" }
        assertNotNull(e)
        assertTrue(Capability.STREAMING in e!!.capabilities)
    }

    @Test fun missingSectionFails() {
        val evs = runBlocking { SseEngine().execute(ResolvedRequest(Request(name = "x", protocol = "sse"), emptyMap())).toList() }
        assertTrue(evs.last() is ExecEvent.Failed)
    }

    @Test fun basicStreamMapsToExecEvents() {
        route("/basic") { ex ->
            ex.sse(); ex.emit(": hello\nevent: tick\nid: 1\ndata: one\n\nid: 2\ndata: two\n\n")
        }
        val evs = run(spec("/basic") { copy(autoReconnect = false) })
        assertEquals("t", (evs.first() as ExecEvent.Started).requestName)
        val resp = evs.filterIsInstance<ExecEvent.Response>().single().response
        assertEquals(200, resp.status)
        assertTrue(resp.headers.any { it.first.equals("Content-Type", true) && it.second.startsWith("text/event-stream") })
        assertEquals(listOf("one", "two"), messages(evs))
        assertTrue(evs.filterIsInstance<ExecEvent.Message>().all { it.direction == Direction.IN })
        // Log precedes each Message
        val idx = evs.indexOfFirst { it is ExecEvent.Message }
        val log = evs[idx - 1] as ExecEvent.Log
        assertEquals("sse.event", log.level)
        assertEquals(SseEventLog.Meta(1, "tick", "1"), SseEventLog.parse(log.text))
        assertTrue(evs.any { it is ExecEvent.Log && it.level == "sse.comment" && it.text == "hello" })
        assertEquals(listOf("tick", "message"), SseEventLog.collect(evs).map { it.type })
        assertEquals(listOf("1", "2"), SseEventLog.collect(evs).map { it.id })
        assertEquals(ExecEvent.Completed, evs.last())
        assertTrue(evs.none { it is ExecEvent.Failed })
    }

    @Test fun handshakeIsReportedAsSentOnTheResponseAndOnAFailedStatus() {
        val got = CopyOnWriteArrayList<String>()
        route("/ex") { ex -> got += ex.requestHeaders.entries.joinToString("|") { "${it.key.lowercase()}=${it.value.first()}" }; ex.sse(); ex.emit("data: x\n\n") }
        route("/nope") { ex -> ex.sendResponseHeaders(403, -1) }
        val ok = run(spec("/ex") { copy(autoReconnect = false, headers = listOf(KeyValue("X-Mine", "1"))) }).filterIsInstance<ExecEvent.Response>().single().response
        val x = ok.exchanges.single()
        assertEquals("GET", x.request.method); assertEquals(200, x.response!!.status)
        assertTrue(x.request.headers.any { it.first == "X-Mine" && it.second == "1" })
        assertTrue(x.request.headers.any { it.first == "Host" }, "engine-added headers are included: ${x.request.headers}")
        assertTrue(x.request.headers.any { it.first.equals("Accept", true) && it.second.contains("text/event-stream") })
        val failed = run(spec("/nope") { copy(autoReconnect = false) }).filterIsInstance<ExecEvent.Failed>().single()
        assertEquals(403, failed.exchanges.single().response!!.status)
    }

    @Test fun chunksSplitMidLineAndMidUtf8() {
        route("/split") { ex ->
            ex.sse()
            val full = "event: u\ndata: héllo 😀 wörld\ndata: line2\n\n".toByteArray(Charsets.UTF_8)
            for (b in full) { ex.responseBody.write(byteArrayOf(b)); ex.responseBody.flush(); Thread.sleep(2) }
            ex.emit("data: tail\r", 30); ex.emit("\n\r\n")
        }
        val evs = run(spec("/split") { copy(autoReconnect = false) })
        assertEquals(listOf("héllo 😀 wörld\nline2", "tail"), messages(evs))
    }

    @Test fun maxEventsStopsAStreamThatNeverEnds() {
        route("/endless") { ex ->
            ex.sse()
            var i = 0
            while (true) { ex.emit("data: ${i++}\n\n", 5) }
        }
        val evs = run(spec("/endless") { copy(maxEvents = 3) })
        assertEquals(listOf("0", "1", "2"), messages(evs))
        assertEquals(ExecEvent.Completed, evs.last())
        assertTrue(evs.any { it is ExecEvent.Log && it.text.contains("MAX_EVENTS") })
    }

    @Test fun durationLimitClosesIdleStream() {
        val hold = CountDownLatch(1)
        route("/idle") { ex -> ex.sse(); ex.emit(": keepalive\n\n"); hold.await(15, TimeUnit.SECONDS) }
        val t0 = System.nanoTime()
        val evs = run(spec("/idle") { copy(durationMs = 400) })
        hold.countDown()
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue(ms < 8_000, "should end by itself, took $ms ms")
        assertTrue(evs.any { it is ExecEvent.Log && it.text.contains("DURATION") })
        assertEquals(ExecEvent.Completed, evs.last())
    }

    @Test fun reconnectSendsLastEventIdAndHonoursRetry() {
        val seen = CopyOnWriteArrayList<String?>()
        val times = CopyOnWriteArrayList<Long>()
        val n = AtomicInteger()
        route("/rc") { ex ->
            seen += ex.requestHeaders.getFirst("Last-Event-ID"); times += System.nanoTime()
            when (n.incrementAndGet()) {
                1 -> { ex.sse(); ex.emit("retry: 300\nid: 1\ndata: a\n\n") }       // then drop
                2 -> { ex.sse(); ex.emit("id: 2\ndata: b\n\n") }                    // then drop
                else -> { ex.sse(); ex.emit("id: 3\ndata: c\n\n") }
            }
        }
        val evs = run(spec("/rc") { copy(maxEvents = 3) })
        assertEquals(listOf("a", "b", "c"), messages(evs))
        assertEquals(listOf<String?>(null, "1", "2"), seen.toList())
        val gap = (times[1] - times[0]) / 1_000_000
        assertTrue(gap >= 280, "retry: 300 should delay the reconnect, gap was $gap ms")
        assertEquals(listOf("1", "2", "3"), SseEventLog.collect(evs).map { it.id })
        assertEquals(listOf(1L, 2L, 3L), SseEventLog.collect(evs).map { it.seq })
        assertTrue(evs.any { it is ExecEvent.Log && it.level == "sse.retry" && it.text == "300" })
        assertTrue(evs.any { it is ExecEvent.Log && it.level == "sse.reconnect" && it.text.contains("Last-Event-ID=1") })
    }

    @Test fun initialLastEventIdFromSpecIsSent() {
        val seen = CopyOnWriteArrayList<String?>()
        route("/init") { ex -> seen += ex.requestHeaders.getFirst("Last-Event-ID"); ex.sse(); ex.emit("data: x\n\n") }
        run(spec("/init") { copy(lastEventId = "resume-42", autoReconnect = false) })
        assertEquals(listOf<String?>("resume-42"), seen.toList())
    }

    @Test fun maxReconnectsGivesUp() {
        val n = AtomicInteger()
        route("/limit") { ex -> n.incrementAndGet(); ex.sse(); ex.emit("retry: 20\ndata: x\n\n") }
        val evs = run(spec("/limit") { copy(maxReconnects = 2) })
        assertEquals(3, n.get())                                                // 1 initial + 2 reconnects
        assertEquals(3, messages(evs).size)
        assertTrue(evs.any { it is ExecEvent.Log && it.text.contains("MAX_RECONNECTS") })
        assertEquals(ExecEvent.Completed, evs.last())
    }

    @Test fun autoReconnectOffEndsWhenServerCloses() {
        val n = AtomicInteger()
        route("/once") { ex -> n.incrementAndGet(); ex.sse(); ex.emit("data: x\n\n") }
        val evs = run(spec("/once") { copy(autoReconnect = false) })
        assertEquals(1, n.get())
        assertTrue(evs.any { it is ExecEvent.Log && it.text.contains("STREAM_ENDED") })
    }

    @Test fun status204StopsWithoutReconnect() {
        val n = AtomicInteger()
        route("/nocontent") { ex -> n.incrementAndGet(); ex.sendResponseHeaders(204, -1) }
        val evs = run(spec("/nocontent"))
        assertEquals(1, n.get())
        assertTrue(evs.any { it is ExecEvent.Log && it.text.contains("NO_CONTENT") })
        assertEquals(ExecEvent.Completed, evs.last())
    }

    @Test fun non200Fails() {
        route("/forbidden") { ex -> ex.sendResponseHeaders(403, -1) }
        val evs = run(spec("/forbidden"))
        assertEquals(403, evs.filterIsInstance<ExecEvent.Response>().single().response.status)
        val f = evs.last() as ExecEvent.Failed
        assertTrue(f.error.contains("403"))
    }

    @Test fun wrongContentTypeWarnsButParses() {
        route("/plain") { ex -> ex.sse(contentType = "text/plain"); ex.emit("data: still works\n\n") }
        val evs = run(spec("/plain") { copy(autoReconnect = false) })
        assertEquals(listOf("still works"), messages(evs))
        assertTrue(evs.any { it is ExecEvent.Log && it.level == "warn" && it.text.contains("text/plain") })
    }

    @Test fun connectionRefusedOnFirstAttemptFailsInsteadOfLooping() {
        val dead = java.net.ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val evs = run(SseSpec(url = "http://127.0.0.1:$dead/x", durationMs = 10_000))
        assertTrue(evs.last() is ExecEvent.Failed, evs.toString())
    }

    @Test fun invalidUrlFails() {
        val evs = run(SseSpec(url = "http://exa mple.com:bad"))
        assertTrue((evs.last() as ExecEvent.Failed).error.contains("Invalid URL"))
    }

    @Test fun postWithBodyAndHeaders() {
        val got = CopyOnWriteArrayList<String>()
        route("/post") { ex ->
            got += ex.requestMethod
            got += ex.requestBody.readBytes().toString(Charsets.UTF_8)
            got += ex.requestHeaders.getFirst("Content-Type").orEmpty()
            got += ex.requestHeaders.getFirst("X-Token").orEmpty()
            got += ex.requestHeaders.getFirst("Accept").orEmpty()
            ex.sse(); ex.emit("data: ok\n\n")
        }
        val evs = run(spec("/post") {
            copy(method = "POST", body = Body.Text("application/json", """{"q":1}"""), autoReconnect = false,
                headers = listOf(KeyValue("X-Token", "abc"), KeyValue("X-Off", "no", enabled = false)))
        })
        assertEquals(listOf("POST", """{"q":1}""", "application/json", "abc", "text/event-stream"), got.toList().mapIndexed { i, v -> if (i == 2) v.substringBefore(";") else v })
        assertEquals(listOf("ok"), messages(evs))
        assertEquals(7L, evs.filterIsInstance<ExecEvent.Sent>().first().bytes)
    }

    @Test fun getWithBodyIgnoredWithWarning() {
        route("/getbody") { ex -> ex.sse(); ex.emit("data: ok\n\n") }
        val evs = run(spec("/getbody") { copy(body = Body.Text("text/plain", "x"), autoReconnect = false) })
        assertTrue(evs.any { it is ExecEvent.Log && it.level == "warn" && it.text.contains("body ignored") })
        assertEquals(listOf("ok"), messages(evs))
    }

    @Test fun userAcceptHeaderWins() {
        val seen = CopyOnWriteArrayList<String>()
        route("/accept") { ex -> seen += ex.requestHeaders.getFirst("Accept").orEmpty(); ex.sse(); ex.emit("data: ok\n\n") }
        run(spec("/accept") { copy(headers = listOf(KeyValue("Accept", "text/event-stream, application/json")), autoReconnect = false) })
        assertEquals(listOf("text/event-stream, application/json"), seen.toList())
    }

    @Test fun cancellingCollectorStopsPromptlyWhileBlockedOnRead() {
        val release = CountDownLatch(1)
        val connected = CountDownLatch(1)
        route("/block") { ex -> ex.sse(); ex.emit(": open\n\n"); connected.countDown(); release.await(20, TimeUnit.SECONDS) }
        val t0 = System.nanoTime()
        runBlocking {
            val job = launch(kotlinx.coroutines.Dispatchers.Default) {
                SseEngine().execute(ResolvedRequest(Request(name = "c", protocol = "sse", sse = spec("/block") { copy(durationMs = null) }), emptyMap()))
                    .collect { }
            }
            assertTrue(connected.await(10, TimeUnit.SECONDS))
            job.cancel()
            withTimeout(5_000) { job.join() }
        }
        release.countDown()
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 10_000)
    }

    @Test fun engineAppliesDefaultDurationOnlyWhenSpecHasNone() {
        route("/dflt") { ex -> ex.sse(); ex.emit(": x\n\n"); Thread.sleep(10_000) }
        val engine = SseEngine(SseEngineConfig(SseLimits(durationMs = 300)))
        val evs = runBlocking {
            withTimeout(20_000) { engine.execute(ResolvedRequest(Request(name = "d", protocol = "sse", sse = SseSpec(url = base + "/dflt")), emptyMap())).toList() }
        }
        assertTrue(evs.any { it is ExecEvent.Log && it.text.contains("DURATION") })
    }

    @Test fun sessionExposesStateAndEventsAndStops() {
        route("/sess") { ex -> ex.sse(); ex.emit("event: a\nid: 1\ndata: x\n\n"); ex.emit("event: b\nid: 2\ndata: y\n\n"); Thread.sleep(15_000) }
        runBlocking {
            val s = SseSession(SseSpec(url = base + "/sess"), this)
            assertEquals(SseState.Idle, s.state.value)
            s.start()
            withTimeout(10_000) { s.events.first { it.size >= 2 } }
            assertTrue(s.state.value is SseState.Open)
            assertEquals(listOf("a", "b"), s.events.value.map { it.type })
            assertEquals(listOf("b"), s.filtered(SseFilter(types = setOf("b"))).first().map { it.type })
            s.stop()
            val st = s.state.value
            assertTrue(st is SseState.Closed && st.reason == CloseReason.CANCELLED, st.toString())
        }
    }

    @Test fun sessionReportsReconnectingAndFailed() {
        val n = AtomicInteger()
        route("/sess2") { ex -> n.incrementAndGet(); ex.sse(); ex.emit("retry: 60000\ndata: x\n\n") }
        runBlocking {
            val s = SseSession(SseSpec(url = base + "/sess2"), this)
            s.start()
            withTimeout(10_000) { s.state.first { it is SseState.Reconnecting } }
            assertFalse(s.state.value is SseState.Failed)
            s.stop()
        }
        runBlocking {
            val s = SseSession(SseSpec(url = base + "/missing-route-404"), this)
            s.start(); s.join()
            assertTrue(s.state.value is SseState.Failed, s.state.value.toString())
        }
    }

    @Test fun lastEventIdNullWhenServerNeverSetsOne() {
        route("/noid") { ex -> ex.sse(); ex.emit("data: x\n\n") }
        val evs = run(spec("/noid") { copy(autoReconnect = false) })
        assertNull(SseEventLog.collect(evs).single().id)
    }
}
