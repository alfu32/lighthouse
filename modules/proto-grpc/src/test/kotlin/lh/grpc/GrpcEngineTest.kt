package lh.grpc

import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.util.ServiceLoader
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import lh.exec.Capability
import lh.exec.Direction
import lh.exec.ExecEvent
import lh.exec.ProtocolEngine
import lh.exec.ResolvedRequest
import lh.model.GrpcSpec
import lh.model.KeyValue
import lh.model.Request
import okhttp3.tls.HeldCertificate
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

private fun blocking(block: suspend () -> Unit) { runBlocking { withTimeout(60_000) { block() } } }

class GrpcEngineTest {
    private lateinit var dir: ProtoDir
    private lateinit var schema: GrpcSchema
    private val closeables = ArrayList<AutoCloseable>()
    private val engine = GrpcEngine()

    @BeforeEach fun setUp() {
        dir = ProtoDir(Files.createTempDirectory("lh-grpc-test"))
        schema = GrpcSchemaService().loadProtos(listOf("echo.proto"), listOf(dir.protoRoot.toString()))
    }

    @AfterEach fun tearDown() { closeables.forEach { runCatching { it.close() } }; dir.root.toFile().deleteRecursively() }

    private fun server(creds: io.grpc.ServerCredentials? = null, v1: Boolean = false, alpha: Boolean = false) =
        TestServer(schema, creds, v1, alpha).also { closeables += it }

    private fun spec(s: TestServer, method: String, vararg messages: String, block: (GrpcSpec) -> GrpcSpec = { it }) = block(
        GrpcSpec(
            target = s.target, service = "lh.test.Echo", method = method,
            protoFiles = listOf("echo.proto"), importPaths = listOf(dir.protoRoot.toString()),
            messages = messages.toList().ifEmpty { listOf("{}") },
        ))

    private suspend fun run(spec: GrpcSpec): List<ExecEvent> =
        engine.execute(ResolvedRequest(Request(name = "t", protocol = "grpc", grpc = spec), emptyMap())).toList()

    private fun List<ExecEvent>.response() = (filterIsInstance<ExecEvent.Response>().singleOrNull() ?: throw AssertionError("no single Response; events=$this")).response
    private fun List<ExecEvent>.msgs(d: Direction) = filterIsInstance<ExecEvent.Message>().filter { it.direction == d }.map { String(it.payload) }
    private fun List<ExecEvent>.logs() = filterIsInstance<ExecEvent.Log>().joinToString("\n") { it.text }

    // ---- schema -----------------------------------------------------------------------------------------------

    @Test fun listsServicesAndMethodsFromProtoFilesWithImports() {
        val methods = GrpcSchemaService().listMethods(schema).associateBy { it.method }
        assertEquals(setOf("Unary", "ServerStream", "ClientStream", "Bidi", "Fail", "Slow"), methods.keys)
        assertEquals(CallKind.UNARY, methods["Unary"]!!.kind)
        assertEquals(CallKind.SERVER_STREAMING, methods["ServerStream"]!!.kind)
        assertEquals(CallKind.CLIENT_STREAMING, methods["ClientStream"]!!.kind)
        assertEquals(CallKind.BIDI, methods["Bidi"]!!.kind)
        assertEquals("lh.test.EchoRequest", methods["Unary"]!!.inputType)
        assertEquals("lh.test.Echo/Unary", methods["Unary"]!!.fullName)
    }

    @Test fun sampleRequestCoversFieldKindsAndParsesBack() {
        val svc = GrpcSchemaService()
        val json = svc.sampleRequestJson(schema, "lh.test.Echo", "Unary")
        for (k in listOf("\"text\"", "\"tags\"", "\"attrs\"", "\"color\"", "\"at\"", "\"inner\"", "\"meta\"", "\"note\"")) {
            assertTrue(json.contains(k), "sample lacks $k:\n$json")
        }
        // The sample must itself be a valid request.
        val m = schema.method("lh.test.Echo", "Unary")
        ProtoJson(schema).parse(m.inputType, json)
    }

    @Test fun unknownMethodAndMissingProtoReportClearErrors() {
        val e = runCatching { schema.method("lh.test.Echo", "Nope") }.exceptionOrNull()
        assertTrue(e is GrpcSchemaException && e.message!!.contains("Unary"), e?.message)
        val e2 = runCatching { GrpcSchemaService().loadProtos(listOf("missing.proto")) }.exceptionOrNull()
        assertTrue(e2 is GrpcSchemaException && e2.message!!.contains("not found"), e2?.message)
    }

    @Test fun syntaxErrorsInProtoAreReported() {
        val bad = dir.protoRoot.resolve("bad.proto")
        Files.writeString(bad, "syntax = \"proto3\";\nmessage {")
        val e = runCatching { GrpcSchemaService().loadProtos(listOf(bad.toString())) }.exceptionOrNull()
        assertTrue(e is GrpcSchemaException, e?.toString())
    }

    @Test fun engineIsRegisteredWithServiceLoader() {
        val e = ServiceLoader.load(ProtocolEngine::class.java).firstOrNull { it.id == "grpc" }
        assertNotNull(e)
        assertTrue(Capability.STREAMING in e!!.capabilities)
    }

    // ---- call types -------------------------------------------------------------------------------------------

    @Test fun unaryCallWithMetadataHeadersAndTrailers() = blocking {
        val s = server()
        val ev = run(spec(s, "Unary", """{"text":"world","count":7}""") {
            it.copy(metadata = listOf(KeyValue("x-token", "abc"), KeyValue("x-off", "no", enabled = false)))
        })
        val r = ev.response()
        assertEquals(0, r.status); assertEquals("OK", r.statusText)
        assertTrue(String(r.body).contains("\"text\":\"hello world\""), String(r.body))
        assertTrue(String(r.body).contains("\"n\":7"))
        assertTrue(r.headers.contains("x-header" to "h1"), r.headers.toString())
        assertTrue(r.headers.contains("x-trailer" to "t1"), r.headers.toString())
        assertTrue(r.trailers.contains("x-trailer" to "t1") && !r.headersOnly.any { it.first == "x-trailer" } && r.headersOnly.contains("x-header" to "h1"), "trailers kept apart: ${r.trailers} / ${r.headersOnly}")
        assertTrue(r.headers.contains("grpc-status" to "0"))
        assertEquals("abc", s.lastMetadata!!.get(io.grpc.Metadata.Key.of("x-token", io.grpc.Metadata.ASCII_STRING_MARSHALLER)))
        assertEquals(null, s.lastMetadata!!.get(io.grpc.Metadata.Key.of("x-off", io.grpc.Metadata.ASCII_STRING_MARSHALLER)))
        assertTrue(ev.first() is ExecEvent.Started); assertTrue(ev.last() is ExecEvent.Completed)
        assertEquals(1, ev.msgs(Direction.OUT).size); assertEquals(1, ev.msgs(Direction.IN).size)
        assertTrue(ev.filterIsInstance<ExecEvent.Sent>().single().bytes > 0)
        assertTrue(ev.logs().contains("response headers") && ev.logs().contains("trailers"), ev.logs())
        assertFalse(ev.any { it is ExecEvent.Failed })
    }

    @Test fun serverStreamingEmitsOneMessagePerResponse() = blocking {
        val s = server()
        val ev = run(spec(s, "ServerStream", """{"text":"s","count":3}"""))
        val ins = ev.msgs(Direction.IN)
        assertEquals(3, ins.size)
        assertTrue(ins[0].contains("s#1") && ins[2].contains("s#3"), ins.toString())
        val r = ev.response()
        assertEquals(0, r.status)
        assertTrue(String(r.body).startsWith("[") && String(r.body).endsWith("]"), String(r.body))
        // IN timestamps are monotonic.
        val at = ev.filterIsInstance<ExecEvent.Message>().filter { it.direction == Direction.IN }.map { it.atMs }
        assertEquals(at.sorted(), at)
    }

    @Test fun clientStreamingSendsAllMessages() = blocking {
        val s = server()
        val ev = run(spec(s, "ClientStream", """{"text":"a"}""", """{"text":"b"}""", """{"text":"c"}"""))
        assertEquals(3, ev.msgs(Direction.OUT).size)
        val body = String(ev.response().body)
        assertTrue(body.contains("a,b,c") && body.contains("\"n\":3"), body)
    }

    @Test fun bidiStreamingInterleavesRepliesPerMessage() = blocking {
        val s = server()
        val ev = run(spec(s, "Bidi", """{"text":"x"}""", """{"text":"y"}"""))
        val ins = ev.msgs(Direction.IN)
        assertEquals(2, ins.size)
        assertTrue(ins[0].contains("re:x") && ins[1].contains("re:y"), ins.toString())
        assertEquals(0, ev.response().status)
    }

    @Test fun unaryUsesOnlyFirstMessageAndWarns() = blocking {
        val s = server()
        val ev = run(spec(s, "Unary", """{"text":"1"}""", """{"text":"2"}"""))
        assertEquals(1, ev.msgs(Direction.OUT).size)
        assertTrue(ev.filterIsInstance<ExecEvent.Log>().any { it.level == "warn" })
    }

    @Test fun dynamicJsonCoversMapOneofOptionalEnumTimestampBytesAndNested() = blocking {
        val s = server()
        val sent = """{"text":"t","tags":["a","b"],"attrs":{"k":3},"color":"BLUE","at":"2024-05-06T07:08:09Z",""" +
            """"b":"42","note":"n","inner":{"flag":true},"meta":{"trace":"tr"},"blob":"AQID"}"""
        val ev = run(spec(s, "Unary", sent))
        val body = String(ev.response().body)
        for (frag in listOf("\"tags\":[\"a\",\"b\"]", "\"attrs\":{\"k\":3}", "\"color\":\"BLUE\"", "2024-05-06T07:08:09Z",
            "\"b\":\"42\"", "\"note\":\"n\"", "\"flag\":true", "\"trace\":\"tr\"", "\"blob\":\"AQID\"")) {
            assertTrue(body.contains(frag), "missing $frag in $body")
        }
    }

    // ---- statuses and failures --------------------------------------------------------------------------------

    @Test fun serverErrorStatusIsAResponseNotAFailure() = blocking {
        val s = server()
        val ev = run(spec(s, "Fail", "{}"))
        val r = ev.response()
        assertEquals(5, r.status); assertEquals("NOT_FOUND", r.statusText)
        assertTrue(r.headers.contains("grpc-message" to "nope"), r.headers.toString())
        assertTrue(ev.last() is ExecEvent.Completed); assertFalse(ev.any { it is ExecEvent.Failed })
    }

    @Test fun connectionRefusedFails() = blocking {
        val port = ServerSocket(0, 0, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val ev = run(GrpcSpec(target = "127.0.0.1:$port", service = "lh.test.Echo", method = "Unary",
            protoFiles = listOf("echo.proto"), importPaths = listOf(dir.protoRoot.toString())))
        val f = ev.filterIsInstance<ExecEvent.Failed>().single()
        assertTrue(f.error.contains("UNAVAILABLE") || f.error.contains("Connection failed"), f.error)
        assertFalse(ev.any { it is ExecEvent.Response || it is ExecEvent.Completed })
    }

    @Test fun deadlineExceededFails() = blocking {
        val s = server()
        val ev = run(spec(s, "Slow", "{}") { it.copy(deadlineMs = 300) })
        val f = ev.filterIsInstance<ExecEvent.Failed>().single()
        assertTrue(f.error.contains("DEADLINE_EXCEEDED"), f.error)
    }

    @Test fun invalidInputsFailBeforeAnyNetworkCall() = blocking {
        val s = server()
        assertTrue(run(spec(s, "Unary", """{"nope":1}""")).filterIsInstance<ExecEvent.Failed>().single().error.contains("Invalid JSON"))
        assertTrue(run(spec(s, "Missing", "{}")).filterIsInstance<ExecEvent.Failed>().single().error.contains("not found"))
        assertTrue(run(spec(s, "", "{}")).filterIsInstance<ExecEvent.Failed>().single().error.contains("required"))
        val noGrpc = engine.execute(ResolvedRequest(Request(name = "t", protocol = "grpc"), emptyMap())).toList()
        assertTrue(noGrpc.filterIsInstance<ExecEvent.Failed>().single().error.contains("no gRPC"))
        assertEquals(null, s.lastMetadata)
    }

    @Test fun cancellingTheCollectorCancelsTheCallOnTheServer() = blocking {
        val s = server()
        val job = kotlinx.coroutines.GlobalScope.launch { run(spec(s, "Slow", "{}")) }
        assertTrue(s.slowCallStarted.await(10, TimeUnit.SECONDS))
        val t0 = System.nanoTime()
        job.cancel()
        assertTrue(s.slowCallCancelled.await(3, TimeUnit.SECONDS), "server did not see cancellation")
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 3000)
    }

    // ---- reflection -------------------------------------------------------------------------------------------

    @Test fun reflectionV1ListsAndCalls() = blocking {
        val s = server(v1 = true)
        val spec = GrpcSpec(target = s.target, service = "lh.test.Echo", method = "Unary", useReflection = true,
            messages = listOf("""{"text":"r"}"""))
        val refl = GrpcSchemaService().load(spec.copy(service = ""))
        assertEquals(setOf("Unary", "ServerStream", "ClientStream", "Bidi", "Fail", "Slow"),
            GrpcSchemaService().listMethods(refl).map { it.method }.toSet())
        assertTrue(refl.services.none { it.fullName.startsWith("grpc.reflection") })
        val r = run(spec).response()
        assertEquals(0, r.status); assertTrue(String(r.body).contains("hello r"), String(r.body))
    }

    @Test fun reflectionFallsBackToV1AlphaAndResolvesDependencies() = blocking {
        val s = server(alpha = true)
        val spec = GrpcSpec(target = s.target, service = "lh.test.Echo", method = "ServerStream", useReflection = true,
            messages = listOf("""{"text":"q","count":2,"meta":{"trace":"x"},"at":"2020-01-01T00:00:00Z"}"""))
        val ev = run(spec)
        assertEquals(2, ev.msgs(Direction.IN).size)
        assertEquals(0, ev.response().status)
    }

    @Test fun reflectionAgainstServerWithoutReflectionFailsClearly() = blocking {
        val s = server()
        val ev = run(GrpcSpec(target = s.target, service = "lh.test.Echo", method = "Unary", useReflection = true))
        val f = ev.filterIsInstance<ExecEvent.Failed>().single()
        assertTrue(f.error.contains("eflection"), f.error)
    }

    // ---- TLS / mTLS -------------------------------------------------------------------------------------------

    private class Pems(val dir: java.nio.file.Path) {
        val server = HeldCertificate.Builder().commonName("server").addSubjectAlternativeName("127.0.0.1").build()
        val client = HeldCertificate.Builder().commonName("client").build()
        val stranger = HeldCertificate.Builder().commonName("stranger").build()
        private fun w(name: String, text: String): File = dir.resolve(name).toFile().also { it.writeText(text) }
        val serverCert = w("server.pem", server.certificatePem()); val serverKey = w("server.key", server.privateKeyPkcs8Pem())
        val clientCert = w("client.pem", client.certificatePem()); val clientKey = w("client.key", client.privateKeyPkcs8Pem())
        val strangerCert = w("stranger.pem", stranger.certificatePem())
    }

    @Test fun tlsWithCustomCaSucceedsAndUntrustedFails() = blocking {
        val p = Pems(dir.root)
        val s = server(serverCreds(p.serverCert, p.serverKey))
        val ok = run(spec(s, "Unary", """{"text":"tls"}""") { it.copy(tls = true, caCertFile = p.serverCert.path) })
        assertEquals(0, ok.response().status)
        // Wrong CA -> TLS error, no response.
        val bad = run(spec(s, "Unary", """{"text":"tls"}""") { it.copy(tls = true, caCertFile = p.strangerCert.path, deadlineMs = 10_000) })
        val f = bad.filterIsInstance<ExecEvent.Failed>().single()
        assertEquals(lh.exec.TlsFailureReason.SELF_SIGNED, f.tls?.reason, f.error)
        assertTrue(f.error.contains("lh tls trust 127.0.0.1:"), f.error)
        // Skip-verify works against an otherwise untrusted cert, and warns.
        val skip = run(spec(s, "Unary", """{"text":"tls"}""") { it.copy(tls = true, insecureSkipVerify = true) })
        assertEquals(0, skip.response().status)
        assertTrue(skip.filterIsInstance<ExecEvent.Log>().any { it.level == "warn" && it.text.contains("verification") })
    }

    // FR-TLS: the trust policy carried by the request decides, whatever the spec says.
    @Test fun requestTrustPolicyDecides() = blocking {
        val p = Pems(dir.root)
        val s = server(serverCreds(p.serverCert, p.serverKey))
        suspend fun call(policy: lh.model.TlsPolicy?, block: (GrpcSpec) -> GrpcSpec = { it }) =
            engine.execute(ResolvedRequest(Request(name = "t", protocol = "grpc", grpc = spec(s, "Unary", """{"text":"tls"}""") { block(it.copy(tls = true, deadlineMs = 10_000)) }), emptyMap(), policy)).toList()

        val bad = call(lh.model.TlsPolicy.DEFAULT).filterIsInstance<ExecEvent.Failed>().single()
        assertEquals(lh.exec.TlsFailureReason.SELF_SIGNED, bad.tls?.reason, bad.error)
        assertEquals(lh.tls.CertUtil.sha256(p.server.certificate), bad.tls!!.chain.first().sha256)
        assertTrue(bad.error.contains("lh tls trust 127.0.0.1:") && !bad.error.contains('\n'), bad.error)
        // the spec asks to skip verification, the policy says verify: the policy wins
        assertNotNull(call(lh.model.TlsPolicy.DEFAULT) { it.copy(insecureSkipVerify = true) }.filterIsInstance<ExecEvent.Failed>().single().tls)
        // exact certificate listed in the policy (as `lh tls trust` stores it)
        assertEquals(0, call(lh.model.TlsPolicy(trustedCerts = listOf(p.serverCert.path))).response().status)
        assertNotNull(call(lh.model.TlsPolicy(trustedCerts = listOf(p.strangerCert.path))).filterIsInstance<ExecEvent.Failed>().single().tls)
        assertEquals(0, call(lh.model.TlsPolicy(verify = false)).response().status)
    }

    @Test fun trustPolicyChecksNamesForCaSignedServers() = blocking {
        val ca = HeldCertificate.Builder().certificateAuthority(0).commonName("grpc test ca").build()
        val wrong = HeldCertificate.Builder().commonName("wrong").addSubjectAlternativeName("other.example").signedBy(ca).build()
        fun w(name: String, text: String): File = dir.root.resolve(name).toFile().also { it.writeText(text) }
        val caFile = w("ca.pem", ca.certificatePem())
        val s = server(serverCreds(w("wrong.pem", wrong.certificatePem()), w("wrong.key", wrong.privateKeyPkcs8Pem())))
        suspend fun call(policy: lh.model.TlsPolicy, authority: String? = null) =
            engine.execute(ResolvedRequest(Request(name = "t", protocol = "grpc", grpc = spec(s, "Unary", """{"text":"tls"}""") { it.copy(tls = true, deadlineMs = 10_000, authority = authority) }), emptyMap(), policy)).toList()
        val trustCa = lh.model.TlsPolicy(trustedCerts = listOf(caFile.path))
        val f = call(trustCa).filterIsInstance<ExecEvent.Failed>().single()
        assertEquals(lh.exec.TlsFailureReason.HOSTNAME_MISMATCH, f.tls?.reason, f.error)
        assertEquals(0, call(trustCa, authority = "other.example").response().status)
    }

    @Test fun mutualTlsRequiresClientCertificate() = blocking {
        val p = Pems(dir.root)
        val s = server(serverCreds(p.serverCert, p.serverKey, requireClientCert = p.clientCert))
        val withCert = run(spec(s, "Unary", """{"text":"m"}""") {
            it.copy(tls = true, caCertFile = p.serverCert.path, clientCertFile = p.clientCert.path, clientKeyFile = p.clientKey.path)
        })
        assertEquals(0, withCert.response().status)
        val without = run(spec(s, "Unary", """{"text":"m"}""") { it.copy(tls = true, caCertFile = p.serverCert.path, deadlineMs = 10_000) })
        assertTrue(without.any { it is ExecEvent.Failed }, without.toString())
        val half = run(spec(s, "Unary", "{}") { it.copy(tls = true, clientCertFile = p.clientCert.path) })
        assertTrue(half.filterIsInstance<ExecEvent.Failed>().single().error.contains("mTLS"))
    }

    @Test fun schemeSelectsTls() {
        assertEquals(GrpcChannels.Endpoint("h:1", true), GrpcChannels.endpoint(GrpcSpec(target = "https://h:1/")))
        assertEquals(GrpcChannels.Endpoint("h:1", false), GrpcChannels.endpoint(GrpcSpec(target = "grpc://h:1")))
        assertEquals(GrpcChannels.Endpoint("dns:///h:1", true), GrpcChannels.endpoint(GrpcSpec(target = "dns:///h:1", tls = true)))
    }
}
