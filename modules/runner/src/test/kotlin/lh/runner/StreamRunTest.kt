package lh.runner

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import lh.exec.Capability
import lh.exec.Direction
import lh.exec.ExecEvent
import lh.exec.ProtocolEngine
import lh.exec.ResolvedRequest
import lh.model.Assertion
import lh.model.KeyValue
import lh.model.NetSpec
import lh.model.Request
import lh.model.SseSpec
import lh.model.WebSocketSpec
import lh.storage.CollectionConfig
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * How the runner treats engines that stream (WebSocket, SSE, subscriptions, raw sockets): frames become the response
 * body for assertions and scripts, a stream that completes without a summary Response is a success, frames are masked,
 * and file references in a spec resolve inside the collection.
 */
class StreamRunTest {
    @TempDir lateinit var tmp: Path

    /** Emits [frames] as incoming messages and then Completed (no Response), or Failed when [fail] is set. */
    private class StreamEngine(override val id: String, private val frames: List<String>, private val fail: String? = null) : ProtocolEngine {
        override val capabilities: Set<Capability> = setOf(Capability.STREAMING)
        val seen = CopyOnWriteArrayList<ResolvedRequest>()
        override fun execute(request: ResolvedRequest): Flow<ExecEvent> = flow {
            seen += request
            emit(ExecEvent.Started(request.request.name))
            emit(ExecEvent.Message(Direction.OUT, "sent".toByteArray(), 1))
            frames.forEachIndexed { i, f -> emit(ExecEvent.Message(Direction.IN, f.toByteArray(), 2L + i)) }
            if (fail != null) emit(ExecEvent.Failed(fail)) else emit(ExecEvent.Completed)
        }
    }

    private fun sse(name: String, vararg assertions: Assertion) = Request(name = name, protocol = "sse", sse = SseSpec(url = "http://x.test/e"), assertions = assertions.toList())

    private fun run(engine: ProtocolEngine, req: Request, cfg: CollectionConfig = CollectionConfig(name = "c")): lh.report.ItemResult {
        val col = buildCollection(tmp.resolve("c" + System.nanoTime()), cfg, root = listOf(req))
        val report = runBlocking { Runner(mapOf(engine.id to engine)).run(Planner.plan(col), null, RunOptions(secrets = mapOf("apiKey" to "S3CR3T-VALUE"))) }
        return report.items.single()
    }

    @Test fun aStreamThatCompletesWithoutAResponseIsASuccessWithAStatus() {
        val item = run(StreamEngine("sse", listOf("""{"n":1}""", """{"n":2}""")), sse("s"))
        assertTrue(item.passed, item.toString())
        assertEquals(200, item.status); assertEquals("OK (stream)", item.statusText)
        assertEquals(2, item.messagesIn); assertEquals(1, item.messagesOut)
    }

    @Test fun framesBecomeAJsonArrayBodyForAssertionsAndMessageCount() {
        val item = run(
            StreamEngine("sse", listOf("""{"n":1}""", "plain text", "3")),
            sse(
                "s",
                Assertion("jsonpath", path = "$[0].n", op = "eq", value = "1"),
                Assertion("jsonpath", path = "$[1]", op = "eq", value = "plain text"),
                Assertion("jsonpath", path = "$[2]", op = "eq", value = "3"),
                Assertion("message-count", op = "eq", value = "3"),
                Assertion("message-count", op = "gte", value = "2"),
                Assertion("message-count", op = "lt", value = "3"),     // must fail
                Assertion("message-count", op = "eq", value = "many"),  // invalid value must fail, not pass
                Assertion("status", op = "eq", value = "200"),
            ),
        )
        val byLabel = item.tests.associate { it.name to it.passed }
        assertEquals(listOf(true, true, true, true, true, false, false, true), item.tests.map { it.passed }, byLabel.toString())
        assertTrue(item.tests[6].message!!.contains("integer"), item.tests[6].message)
        assertFalse(item.passed)
    }

    @Test fun aFailingEngineStaysAFailure() {
        val item = run(StreamEngine("sse", listOf("a"), fail = "connection reset"), sse("s"))
        assertFalse(item.passed); assertEquals("connection reset", item.error)
    }

    @Test fun framesAreMaskedWhenTheyContainASecret() {
        val item = run(StreamEngine("sse", listOf("token=S3CR3T-VALUE")), sse("s"))
        val frame = item.messages.single { it.incoming }
        assertFalse("S3CR3T-VALUE" in frame.data, frame.data)
        assertTrue(frame.data.startsWith("token="))
    }

    @Test fun fileReferencesInASpecResolveInsideTheCollectionNotTheWorkingDirectory() {
        // Absolute paths are platform specific ("/abs" has no drive on Windows), so build them from the temp dir.
        val absInc = tmp.resolve("elsewhere/inc").toAbsolutePath().toString()
        val absCert = tmp.resolve("elsewhere/c.pem").toAbsolutePath().toString()
        val absCa = tmp.resolve("elsewhere/other.pem").toAbsolutePath().toString()
        val col = buildCollection(tmp.resolve("col"), CollectionConfig(name = "c"), root = listOf(
            Request(name = "g", protocol = "grpc", grpc = lh.model.GrpcSpec(
                target = "h:1", service = "S", method = "M", protoFiles = listOf("protos/x.proto"), importPaths = listOf("protos", absInc),
                caCertFile = "certs/ca.pem", clientCertFile = absCert,
            )),
            Request(name = "n", protocol = "net", net = NetSpec(host = "h", port = 1, tls = lh.model.NetTls(caCertPem = listOf("certs/ca.pem", absCa)))),
        ))
        val engines = listOf("grpc", "net").associateWith { StreamEngine(it, emptyList()) }
        runBlocking { Runner(engines).run(Planner.plan(col), null) }
        val root = col.root
        val g = engines.getValue("grpc").seen.single().request.grpc!!
        assertEquals(listOf("protos/x.proto"), g.protoFiles, "proto files are looked up through the import paths, which end with the collection root")
        assertEquals(listOf(root.resolve("protos").normalize().toString(), absInc, root.toString()), g.importPaths)
        assertEquals(root.resolve("certs/ca.pem").normalize().toString(), g.caCertFile)
        assertEquals(absCert, g.clientCertFile)
        assertEquals(listOf(root.resolve("certs/ca.pem").normalize().toString(), absCa), engines.getValue("net").seen.single().request.net!!.tls.caCertPem)
    }

    @Test fun grpcWithoutProtoFilesDoesNotGainImportPaths() {
        val col = buildCollection(tmp.resolve("col2"), CollectionConfig(name = "c"), root = listOf(
            Request(name = "g", protocol = "grpc", grpc = lh.model.GrpcSpec(target = "h:1", service = "S", method = "M", useReflection = true)),
        ))
        val e = StreamEngine("grpc", emptyList())
        runBlocking { Runner(mapOf("grpc" to e)).run(Planner.plan(col), null) }
        assertTrue(e.seen.single().request.grpc!!.importPaths.isEmpty())
    }

    @Test fun websocketAndNetStreamsUseTheSameRules() {
        val ws = StreamEngine("websocket", listOf("welcome", "echo:hi"))
        val item = run(ws, Request(name = "w", protocol = "websocket", websocket = WebSocketSpec(url = "ws://x.test"), assertions = listOf(Assertion("bodycontains", value = "echo:hi"), Assertion("message-count", op = "eq", value = "2"))))
        assertTrue(item.passed, item.toString())
        assertEquals(listOf("welcome", "echo:hi"), item.messages.filter { it.incoming }.map { it.data })
    }

    /** Sends [out] and receives [inn]: what an echoing server does. */
    private class EchoEngine(override val id: String, private val out: String, private val inn: String) : ProtocolEngine {
        override val capabilities: Set<Capability> = setOf(Capability.STREAMING)
        override fun execute(request: ResolvedRequest): Flow<ExecEvent> = flow {
            emit(ExecEvent.Message(Direction.OUT, out.toByteArray(), 1))
            emit(ExecEvent.Message(Direction.IN, inn.toByteArray(), 2))
            emit(ExecEvent.Completed)
        }
    }

    /**
     * Masking rule for frames: what the client sends is masked like logs and errors (secret variables AND resolved auth secrets); what the
     * server sends is shown as received (like an HTTP body), with only secret variables masked, so an echo of a credential stays readable.
     */
    @Test fun resolvedAuthSecretsAreMaskedInOutgoingFramesButAServerEchoStaysReadable() {
        val token = "AUTH-TOKEN-4711"
        val req = Request(name = "s", protocol = "sse", sse = SseSpec(url = "http://x.test/e"), auth = lh.model.AuthSpec.Bearer("{{tok}}"), vars = listOf(KeyValue("tok", token)))
        val item = run(EchoEngine("sse", out = "login $token", inn = "echo $token and S3CR3T-VALUE"), req)
        val out = item.messages.single { !it.incoming }
        val inn = item.messages.single { it.incoming }
        assertFalse(token in out.data, out.data); assertTrue(out.data.startsWith("login "))
        assertTrue("echo $token" in inn.data, "a server echo of an auth credential is shown as received: ${inn.data}")
        assertFalse("S3CR3T-VALUE" in inn.data, "secret variables stay masked in received frames")
    }
}
