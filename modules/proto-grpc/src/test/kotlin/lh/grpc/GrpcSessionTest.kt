package lh.grpc

import java.nio.file.Files
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import lh.exec.Direction
import lh.exec.ExecEvent
import lh.model.GrpcSpec
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** Interactive client-streaming and bidi calls against the real netty test server. */
class GrpcSessionTest {
    private lateinit var dir: ProtoDir
    private lateinit var schema: GrpcSchema
    private val closeables = ArrayList<AutoCloseable>()

    @BeforeEach fun setUp() {
        dir = ProtoDir(Files.createTempDirectory("lh-grpc-session"))
        schema = GrpcSchemaService().loadProtos(listOf("echo.proto"), listOf(dir.protoRoot.toString()))
    }

    @AfterEach fun tearDown() { closeables.forEach { runCatching { it.close() } }; dir.root.toFile().deleteRecursively() }

    private fun session(s: TestServer, method: String) = GrpcSession(GrpcSpec(
        target = s.target, service = "lh.test.Echo", method = method, protoFiles = listOf("echo.proto"), importPaths = listOf(dir.protoRoot.toString()),
    ))

    private fun server() = TestServer(schema).also { closeables += it }
    private fun GrpcSession.messages(d: Direction) = events.replayCache.filterIsInstance<ExecEvent.Message>().filter { it.direction == d }.map { String(it.payload) }
    private suspend fun GrpcSession.awaitMessages(d: Direction, n: Int) = events.first { messages(d).size >= n }

    @Test fun clientStreamingSendsOneMessageAtATimeThenHalfClosesAndGetsTheSummary(): Unit = runBlocking { withTimeout(60_000) {
        val s = session(server(), "ClientStream")
        s.start()
        assertTrue(s.state.value is GrpcState.Open)
        assertEquals(CallKind.CLIENT_STREAMING, (s.state.value as GrpcState.Open).kind)
        assertTrue(s.send("""{"text":"a"}"""))
        assertTrue(s.send("""{"text":"b"}"""))
        assertFalse(s.send("""{"text": nope"""), "invalid JSON is refused, the call stays usable")
        assertTrue(s.send("""{"text":"c"}"""))
        s.halfClose()
        assertEquals(true, (s.state.value as? GrpcState.Open)?.halfClosed ?: true)
        assertFalse(s.send("""{"text":"late"}"""), "no sends after half-close")
        s.awaitEnd()
        val closed = s.state.value as GrpcState.Closed
        assertEquals(0, closed.response.status)
        assertTrue("a,b,c" in String(closed.response.body), String(closed.response.body))
        assertEquals(3, s.messages(Direction.OUT).size)
        // headers and trailers are reported separately; the merged view still has both
        val r = closed.response
        assertTrue(r.headersOnly.any { it.first == "x-header" && it.second == "h1" }, r.headersOnly.toString())
        assertFalse(r.headersOnly.any { it.first == "x-trailer" })
        assertTrue(r.trailers.any { it.first == "x-trailer" && it.second == "t1" }, r.trailers.toString())
        assertTrue(r.trailers.any { it.first == "grpc-status" })
        assertTrue(r.headers.any { it.first == "x-header" } && r.headers.any { it.first == "x-trailer" })
        assertTrue(s.events.replayCache.last() is ExecEvent.Completed)
    } }

    @Test fun bidiExchangesMessagesWhileOpenAndCancelEndsTheCall(): Unit = runBlocking { withTimeout(60_000) {
        val s = session(server(), "Bidi")
        s.start()
        assertTrue(s.send("""{"text":"one"}"""))
        s.awaitMessages(Direction.IN, 1)
        assertTrue(s.send("""{"text":"two"}"""))
        s.awaitMessages(Direction.IN, 2)
        assertEquals(2, s.messages(Direction.IN).count { "re:" in it })
        assertTrue(s.state.value is GrpcState.Open)
        s.cancel()
        s.awaitEnd()
        val closed = s.state.value as GrpcState.Closed
        assertEquals("CANCELLED", closed.response.statusText)
        assertFalse(s.send("""{"text":"after"}"""))
    } }

    @Test fun bidiHalfCloseLetsTheServerFinishNormally(): Unit = runBlocking { withTimeout(60_000) {
        val s = session(server(), "Bidi")
        s.start()
        s.send("""{"text":"x"}"""); s.halfClose()
        s.awaitEnd()
        val r = (s.state.value as GrpcState.Closed).response
        assertEquals(0, r.status)
        assertTrue("re:x" in String(r.body))
    } }

    @Test fun anUnknownMethodFailsTheStartWithAReadableMessage(): Unit = runBlocking { withTimeout(60_000) {
        val s = session(server(), "Nope")
        val e = runCatching { s.start() }.exceptionOrNull()
        assertTrue(e is GrpcSessionException, e.toString())
        assertTrue(s.state.value is GrpcState.Failed)
        assertTrue(s.events.replayCache.any { it is ExecEvent.Failed })
    } }
}
