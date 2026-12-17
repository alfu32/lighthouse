package lh.app.proto

import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import lh.app.newController
import lh.app.tempDir
import lh.app.vm.AppController
import lh.app.vm.RequestTabModel
import lh.app.vm.ResponseState
import lh.exec.Direction
import lh.grpc.GrpcSchemaService
import lh.model.Assertion
import lh.model.AuthSpec
import lh.model.Environment
import lh.model.KeyValue
import lh.model.NetAssertion
import lh.model.Request
import lh.model.WsMessage
import lh.sse.SseState
import lh.storage.CollectionRepository
import lh.ws.WsState
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * View-model tests of the protocol editors against real in-process servers on 127.0.0.1, with the real engines (ServiceLoader)
 * and the real runner path. Every test method returns Unit (JUnit skips value-returning methods).
 */
class ProtoVmTest {
    private class Fixture(vars: Map<String, String>) : AutoCloseable {
        val home: Path = tempDir()
        val root: Path = tempDir("proto-col-")
        val controller: AppController = newController(home, lh.http.HttpEngine())

        init {
            controller.workspace.createCollection(root, "Protocols")
            // collection level: a header every request inherits, bearer auth and a variable used by them
            CollectionRepository().saveConfig(root, controller.workspace.collection(root)!!.loaded.config.copy(
                headers = listOf(KeyValue("X-Collection", "{{colName}}")), auth = AuthSpec.Bearer("{{token}}"), vars = listOf(KeyValue("colName", "protocols")),
            ))
            controller.workspace.envRepo.save(root, Environment("dev", (vars + ("token" to "s3cr3t") + ("stage" to "e2e")).map { KeyValue(it.key, it.value) }))
            controller.workspace.reload(root)
            controller.workspace.refreshEnvironments(root)
            controller.workspace.setActiveEnvironment(root, "dev")
        }

        /** Creates the request file, edits it into shape and opens it in a tab (as the tree's "New request of type" does). */
        fun open(protocol: String, name: String, edit: (Request) -> Request): RequestTabModel {
            val item = ProtoFiles.create(controller, root, "", name, protocol)
            controller.workspace.saveRequest(root, item.path, edit(item.request))
            return controller.openRequest(root, item.path, preview = false)!!
        }

        fun send(tab: RequestTabModel): ResponseState = runBlocking { withTimeout(30_000) { controller.send(tab).join() }; tab.response.value }
        fun resolve(tab: RequestTabModel) = runBlocking { ProtoRuns.resolve(controller, tab) }

        override fun close() { controller.close() }
    }

    private fun <T> StateFlow<T>.await(what: String, timeoutMs: Long = 15_000, pred: (T) -> Boolean): T = runBlocking {
        try { withTimeout(timeoutMs) { first(pred) } } catch (e: kotlinx.coroutines.TimeoutCancellationException) { throw AssertionError("timed out waiting for $what; last value: $value") }
    }

    private fun done(s: ResponseState): ResponseState.Done = assertIs<ResponseState.Done>(s, (s as? ResponseState.Failed)?.message ?: s.toString())

    // ---- creating and saving ------------------------------------------------------------------------------------------------

    @Test
    fun everyProtocolIsCreatedAndSavedInTheShapeTheRunnerReads() {
        Fixture(emptyMap()).use { f ->
            for (p in Protocols.all) {
                val item = ProtoFiles.create(f.controller, f.root, "", "new ${p.id}", p.id)
                val text = Files.readString(f.root.resolve(item.path))
                val loaded = f.controller.workspace.request(f.root, item.path)!!.request
                assertEquals(p.id, loaded.protocol)
                if (p.id != "http") assertTrue("protocol: ${p.id}" in text && Regex("(?m)^${p.id}:").containsMatchIn(text), text)
                assertTrue(lh.storage.ProtocolInheritance.hasSpec(loaded), "${p.id} has its block")
                // edits made in a tab are saved through the repository and read back identically
                val tab = f.controller.openRequest(f.root, item.path, preview = false)!!
                tab.update { it.copy(name = "renamed ${p.id}", vars = listOf(KeyValue("k", "v"))) }
                assertTrue(tab.state.value.dirty)
                f.controller.save(tab)
                assertFalse(tab.state.value.dirty)
                assertEquals(tab.draft, f.controller.workspace.request(f.root, tab.path!!)!!.request)
            }
            assertEquals(listOf("GET", "GQL", "gRPC", "WS", "SSE", "TCP", "NEG", "MCP", "AI", "SIO", "SOAP", "MQTT", "SQL"), Protocols.all.map { Protocols.badge(Protocols.blank(it.id)) })
            assertEquals("UDP", Protocols.badge(Protocols.blank("net").let { it.copy(net = it.net!!.copy(transport = "udp")) }))
            // an unsaved tab of any protocol
            val t = f.controller.newRequest(request = Protocols.blank("grpc"))
            assertEquals("grpc", t.draft.protocol)
            assertFalse(Protocols.hasContent(t.draft))
        }
    }

    // ---- GraphQL -------------------------------------------------------------------------------------------------------------

    @Test
    fun graphQlSchemaAssistanceAndQueryThroughTheRunner() {
        GraphQlHttpServer().use { server ->
            Fixture(mapOf("gqlUrl" to server.url)).use { f ->
                val tab = f.open("graphql", "Hello") { r -> r.copy(graphql = r.graphql!!.copy(url = "{{gqlUrl}}", query = "query Q(\$name: String) { hello(name: \$name) auth }", variables = """{"name":"Ada"}""")) }
                val model = GraphQlModel(tab, f.controller.scope, { ProtoRuns.resolve(f.controller, tab) })
                assertEquals(emptySet(), f.controller.prepare(tab).unresolved)

                runBlocking { withTimeout(20_000) { model.introspect().join() } }
                val ready = assertIs<GraphQlModel.SchemaState.Ready>(model.schema.value, model.schema.value.toString())
                assertTrue(ready.typeCount >= 4)
                // introspection used the resolved request: variable URL, inherited header, inherited bearer auth
                val seen = server.seen.first()
                assertEquals("Bearer s3cr3t", seen.headers["authorization"])
                assertEquals("protocols", seen.headers["x-collection"])

                val q = "{ he"
                assertTrue(model.complete(q, q.length).any { it.label == "hello" }, model.complete(q, q.length).toString())
                val full = "{ hello(name: \"x\") }"
                assertNotNull(model.describe(full, full.indexOf("hello") + 2), "hover describes the field")
                runBlocking { withTimeout(10_000) { model.validate("{ nope }", 0).join() } }
                assertTrue(model.diagnostics.value.any { "nope" in it.message }, model.diagnostics.value.toString())
                runBlocking { withTimeout(10_000) { model.validate("{ hello }", 0).join() } }
                assertEquals(emptyList(), model.diagnostics.value)

                assertEquals(listOf("query A", "mutation B", "subscription (anonymous)"), model.operations("query A { hello } mutation B { rename(id: 1, name: \"x\") { id } } subscription { tick }").map { it.label })
                assertTrue(model.isSubscription("subscription S { tick }", null))
                assertFalse(model.isSubscription())
                val types = model.explorer()
                assertEquals("Query", types.first().name)
                assertEquals(listOf("User"), model.explorer("role").filter { it.kind == "type" }.map { it.name })
                val user = types.first().fields.first { it.name == "user" }
                assertEquals("user(id: ) {\n  \n}", model.insertion(user))

                val d = done(f.send(tab))
                assertEquals(200, d.view.status)
                assertTrue("hello Ada" in d.view.raw, d.view.raw)
                assertTrue("Bearer s3cr3t" in d.view.raw, "auth reached the server: ${d.view.raw}")

                // SDL file instead of introspection
                val sdl = f.root.resolve("schema.graphql").also { Files.writeString(it, TEST_SDL) }
                runBlocking { withTimeout(10_000) { model.loadFile(sdl).join() } }
                assertIs<GraphQlModel.SchemaState.Ready>(model.schema.value)
                assertEquals(sdl.toString(), tab.draft.graphql!!.schema)
                runBlocking { withTimeout(10_000) { model.loadFile(f.root.resolve("missing.graphql"), remember = false).join() } }
                val failed = assertIs<GraphQlModel.SchemaState.Failed>(model.schema.value)
                assertFalse('\n' in failed.message)
                model.close()
            }
        }
    }

    @Test
    fun graphQlSubscriptionStreamsEventsLive() {
        GraphQlWsServer().use { server ->
            server.arm()
            Fixture(mapOf("gqlUrl" to server.url)).use { f ->
                val tab = f.open("graphql", "Ticks") { r -> r.copy(graphql = r.graphql!!.copy(url = "{{gqlUrl}}", query = "subscription { tick }"), assertions = listOf(Assertion("message-count", op = "eq", value = "3"))) }
                val state = f.send(tab)
                val events = tab.live.value.filter { it.direction == Direction.IN }.map { String(it.payload) }
                assertEquals(3, events.size, "$state $events")
                assertTrue("\"tick\":1" in events.first().replace(" ", ""), events.first())
                val d = done(state)
                assertTrue(d.tests.all { it.passed }, d.tests.toString())
                assertNotNull(server.expect())
            }
        }
    }

    // ---- gRPC ----------------------------------------------------------------------------------------------------------------

    @Test
    fun grpcLoadsServicesGeneratesSamplesAndCallsThroughTheRunner() {
        val protos = tempDir("protos-")
        Files.createDirectories(protos.resolve("common"))
        Files.writeString(protos.resolve("hello.proto"), HELLO_PROTO)
        Files.writeString(protos.resolve("common/common.proto"), COMMON_PROTO)
        val schema = GrpcSchemaService().loadProtos(listOf(protos.resolve("hello.proto").toString()), listOf(protos.toString()))
        GrpcGreeterServer(schema).use { server ->
            Fixture(mapOf("grpcTarget" to server.target)).use { f ->
                // the collection ships the proto files; the request names them relative to the collection
                Files.createDirectories(f.root.resolve("protos/common"))
                Files.copy(protos.resolve("hello.proto"), f.root.resolve("protos/hello.proto"))
                Files.copy(protos.resolve("common/common.proto"), f.root.resolve("protos/common/common.proto"))
                val tab = f.open("grpc", "Greet") { r -> r.copy(grpc = r.grpc!!.copy(target = "{{grpcTarget}}", protoFiles = listOf("protos/hello.proto"), importPaths = listOf("protos"))) }
                val model = GrpcModel(tab, f.controller.scope, { ProtoRuns.resolve(f.controller, tab) })

                runBlocking { withTimeout(30_000) { model.load().join() } }
                assertIs<GrpcModel.SchemaState.Ready>(model.schema.value, model.schema.value.toString())
                assertEquals(listOf("lh.e2e.Greeter"), model.services())
                assertEquals(listOf("SayHello", "Countdown", "Fail", "Collect", "Chat"), model.methods("lh.e2e.Greeter").map { it.method })
                // loading fills in the first service and method
                assertEquals("lh.e2e.Greeter", tab.draft.grpc!!.service)
                assertEquals("SayHello", tab.draft.grpc!!.method)
                assertFalse(model.clientStreaming())
                assertTrue(model.generateSample())
                assertTrue("\"name\"" in tab.draft.grpc!!.messages.single(), tab.draft.grpc!!.messages.single())

                tab.update { r -> r.copy(grpc = r.grpc!!.copy(messages = listOf("""{"name":"Ada"}"""), metadata = listOf(KeyValue("x-trace", "{{stage}}")))) }
                val d = done(f.send(tab))
                assertEquals(0, d.view.status); assertEquals("OK", d.view.statusText)
                val frames = tab.live.value
                assertEquals(listOf(Direction.OUT, Direction.IN), frames.map { it.direction })
                assertTrue("hello Ada" in String(frames.last().payload))
                // inherited header and auth travel as metadata
                assertTrue("\"collection\":\"protocols\"" in String(frames.last().payload), String(frames.last().payload))
                val md = assertNotNull(server.lastMetadata)
                fun md(k: String) = md.get(io.grpc.Metadata.Key.of(k, io.grpc.Metadata.ASCII_STRING_MARSHALLER))
                assertEquals("Bearer s3cr3t", md("authorization")); assertEquals("e2e", md("x-trace"))
                // the runner masks secret values in streamed frames before the GUI shows them
                assertFalse("s3cr3t" in String(frames.last().payload))

                // server streaming: messages arrive as live frames
                tab.update { r -> r.copy(grpc = r.grpc!!.copy(method = "Countdown", messages = listOf("""{"name":"x","count":3}"""))) }
                done(f.send(tab))
                assertEquals(3, tab.live.value.count { it.direction == Direction.IN })

                // a failing call reports the status code and name
                tab.update { r -> r.copy(grpc = r.grpc!!.copy(method = "Fail", messages = listOf("{}"))) }
                val failed = done(f.send(tab))
                assertEquals(5, failed.view.status); assertEquals("NOT_FOUND", failed.view.statusText)
                assertEquals("nope", failed.view.headers.first { it.first == "grpc-message" }.second)

                // reflection instead of proto files
                tab.update { r -> r.copy(grpc = r.grpc!!.copy(useReflection = true, protoFiles = emptyList(), importPaths = emptyList(), method = "SayHello", messages = listOf("""{"name":"Bob"}"""))) }
                runBlocking { withTimeout(30_000) { model.load().join() } }
                val viaReflection = assertIs<GrpcModel.SchemaState.Ready>(model.schema.value, model.schema.value.toString())
                assertTrue("reflection" in viaReflection.source)
                assertTrue("lh.e2e.Greeter" in model.services())
                done(f.send(tab))
                assertTrue("hello Bob" in String(tab.live.value.last().payload))

                // an unusable definition is a one-line message
                tab.update { r -> r.copy(grpc = r.grpc!!.copy(useReflection = false)) }
                runBlocking { withTimeout(30_000) { model.load().join() } }
                assertFalse('\n' in assertIs<GrpcModel.SchemaState.Failed>(model.schema.value).message)
            }
        }
    }

    // ---- WebSocket -----------------------------------------------------------------------------------------------------------

    @Test
    fun webSocketSessionConnectsSendsAndLogsWithTheResolvedRequest() {
        WsEchoServer().use { server ->
            server.arm()
            Fixture(mapOf("wsUrl" to server.url)).use { f ->
                val tab = f.open("websocket", "Echo") { r ->
                    r.copy(websocket = r.websocket!!.copy(url = "{{wsUrl}}", headers = listOf(KeyValue("X-Stage", "{{stage}}")), messages = listOf(WsMessage("ping", "ping {{stage}}"), WsMessage("bytes", "68 69", "hex"))))
                }
                val vars = f.controller.frozenVariables(tab)
                val model = WsModel(tab, f.controller.scope, { ProtoRuns.resolve(f.controller, tab) }, { vars.interpolate(it).text })
                assertFalse(model.send("too early"))
                assertNotNull(model.error.value)

                model.connect()
                model.state.await("open") { it is WsState.Open }
                val upgrade = assertNotNull(server.upgrade())
                assertEquals("e2e", upgrade.headers["X-Stage"])
                assertEquals("protocols", upgrade.headers["X-Collection"])
                assertEquals("Bearer s3cr3t", upgrade.headers["Authorization"])
                model.frames.await("welcome") { l -> l.any { it.direction == Direction.IN && it.text == "welcome" } }

                assertTrue(model.send("hi {{token}}"))
                model.frames.await("echo of composer text") { l -> l.any { it.text == "echo:hi s3cr3t" } }
                assertTrue(model.sendSaved(0))
                model.frames.await("echo of saved message") { l -> l.any { it.text == "echo:ping e2e" } }
                assertTrue(model.sendSaved(1), "hex frame")
                model.frames.await("binary frame logged") { l -> l.any { it.direction == Direction.OUT && it.text == null || it.type == "binary" } }
                assertFalse(model.send("zz", "hex"))
                assertTrue(model.error.value!!.startsWith("Invalid hex payload"), model.error.value)

                val rows = model.frames.value
                assertTrue(rows.all { it.atMs >= 0 && it.size > 0 })
                assertEquals(listOf("echo:ping e2e"), WsModel.filter(rows, "ping", Direction.IN).map { it.text })
                assertTrue(WsModel.filter(rows, "", Direction.OUT).all { it.direction == Direction.OUT })

                model.saveMessage("again", "once more", "text")
                assertEquals(3, tab.draft.websocket!!.messages.size)

                runBlocking { withTimeout(10_000) { model.disconnect().join() } }
                model.state.await("closed") { it is WsState.Closed }
                assertTrue(model.frames.value.size >= rows.size, "the log survives the disconnect")
                model.clear()
                assertEquals(emptyList(), model.frames.value)

                // Run: the scripted request through the runner, mirrored into the same log
                server.arm()
                tab.update { r -> r.copy(websocket = r.websocket!!.copy(messages = listOf(WsMessage("ping", "ping {{stage}}")), idleTimeoutMs = 400), assertions = listOf(Assertion("bodycontains", value = "echo:ping e2e"))) }
                model.followRun()
                val d = done(f.send(tab))
                assertTrue(d.tests.all { it.passed }, d.tests.toString())
                model.frames.await("run frames mirrored") { l -> l.any { it.text == "echo:ping e2e" } }
                model.close()
            }
        }
    }

    @Test
    fun webSocketConnectFailureIsAOneLineError() {
        val port = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }
        Fixture(emptyMap()).use { f ->
            val tab = f.open("websocket", "Dead") { r -> r.copy(websocket = r.websocket!!.copy(url = "ws://127.0.0.1:$port/ws")) }
            val model = WsModel(tab, f.controller.scope, { ProtoRuns.resolve(f.controller, tab) })
            runBlocking { withTimeout(30_000) { model.connect().join() } }
            assertIs<WsState.Failed>(model.state.value)
            val e = assertNotNull(model.error.value)
            assertFalse('\n' in e, e)
            // an unresolvable request never reaches the network
            tab.update { r -> r.copy(websocket = r.websocket!!.copy(url = "")) }
            runBlocking { withTimeout(30_000) { model.connect().join() } }
            assertEquals("enter the WebSocket URL first", model.error.value)
            model.close()
        }
    }

    // ---- SSE -----------------------------------------------------------------------------------------------------------------

    @Test
    fun sseSessionListsEventsFiltersAndStops() {
        SseServer().use { server ->
            Fixture(mapOf("sseUrl" to server.url)).use { f ->
                val tab = f.open("sse", "Ticks") { r -> r.copy(sse = r.sse!!.copy(url = "{{sseUrl}}", autoReconnect = false, lastEventId = "7")) }
                val model = SseModel(tab, f.controller.scope, { ProtoRuns.resolve(f.controller, tab) })
                model.connect()
                model.events.await("three events") { it.size == 3 }
                model.state.await("closed") { it is SseState.Closed || it is SseState.Failed }
                assertIs<SseState.Closed>(model.state.value, model.state.value.toString())
                val seen = server.seen.first()
                assertEquals("protocols", seen.headers["x-collection"])
                assertEquals("Bearer s3cr3t", seen.headers["authorization"])
                assertEquals("7", seen.headers["last-event-id"])

                val events = model.events.value
                assertEquals(listOf("tick", "tick", "tick"), events.map { it.type })
                assertEquals(listOf("1", "2", "3"), events.map { it.id })
                assertTrue("\"col\":\"protocols\"" in events.first().data, events.first().data)
                assertEquals(3, SseModel.filter(events, "type:tick").first.size)
                assertEquals(0, SseModel.filter(events, "type:other").first.size)
                assertEquals(listOf("2"), SseModel.filter(events, "id:2").first.map { it.id })
                assertEquals(listOf("3"), SseModel.filter(events, "/\"n\":3/").first.map { it.id })
                assertEquals(false, SseModel.filter(events, "/(/").second)
                // the info line is published by its own collector, so it can trail the Closed state
                model.info.await("info line") { "attempt 1" in it && "Last-Event-ID 3" in it }

                model.clear()
                assertEquals(emptyList(), model.events.value)

                // Run through the runner: bounded, with assertions; mirrored into the event list
                tab.update { r -> r.copy(sse = r.sse!!.copy(maxEvents = 2), assertions = listOf(Assertion("message-count", op = "eq", value = "2"))) }
                model.followRun()
                val d = done(f.send(tab))
                assertTrue(d.tests.all { it.passed }, d.tests.toString())
                model.events.await("run events mirrored") { it.size == 2 }
                model.close()
            }
        }
    }

    @Test
    fun sseStopEndsALiveStreamAndKeepsTheEvents() {
        // a stream that never ends by itself
        val gate = java.util.concurrent.CountDownLatch(1)
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), 0), 0).apply {
            executor = java.util.concurrent.Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }
            createContext("/events") { ex ->
                ex.responseHeaders.add("Content-Type", "text/event-stream")
                ex.sendResponseHeaders(200, 0)
                runCatching { ex.responseBody.write("retry: 1500\n\ndata: first\n\n".toByteArray()); ex.responseBody.flush(); gate.await(); ex.close() }
            }
            start()
        }
        try {
            Fixture(emptyMap()).use { f ->
                val tab = f.open("sse", "Endless") { r -> r.copy(sse = r.sse!!.copy(url = "http://127.0.0.1:${server.address.port}/events")) }
                val model = SseModel(tab, f.controller.scope, { ProtoRuns.resolve(f.controller, tab) })
                model.connect()
                model.events.await("first event") { it.size == 1 }
                assertTrue(model.active)
                model.info.await("retry reported") { "retry 1500 ms" in it }
                runBlocking { withTimeout(10_000) { model.stop().join() } }
                model.state.await("stopped") { it is SseState.Closed }
                assertFalse(model.active)
                assertEquals(listOf("first"), model.events.value.map { it.data })
                model.close()
            }
        } finally { gate.countDown(); server.stop(0) }
    }

    // ---- TCP / UDP -----------------------------------------------------------------------------------------------------------

    @Test
    fun tcpAndUdpExchangesThroughTheRunnerWithByteAssertionsAndViews() {
        LineServer().use { tcp ->
            UdpServer().use { udp ->
                Fixture(mapOf("host" to "127.0.0.1")).use { f ->
                    val tab = f.open("net", "Ping") { r ->
                        r.copy(net = r.net!!.copy(host = "{{host}}", port = tcp.port.toString(), payload = "PING {{stage}}\n", framing = "line", readUntil = "delimiter:\n",
                            assertions = listOf(NetAssertion("contains", "PONG e2e", name = "pong"), NetAssertion("frame-count", "1"), NetAssertion("equals", "nope", name = "wrong"))))
                    }
                    val d = done(f.send(tab))
                    assertEquals(200, d.view.status)
                    assertEquals(listOf("PING e2e"), tcp.received.toList())
                    val byName = d.tests.associate { it.name to it.passed }
                    assertEquals(true, byName["pong"]); assertEquals(false, byName["wrong"]); assertEquals(3, d.tests.size, d.tests.toString())

                    val rows = tab.live.value.map { FrameRow.of(it) }
                    assertEquals(listOf(Direction.OUT, Direction.IN), rows.map { it.direction })
                    val received = NetViews.received(rows)
                    assertEquals("PONG e2e\n", String(received))
                    assertTrue("50 4f 4e 47" in NetViews.hexdump(received) && "|PONG e2e.|" in NetViews.hexdump(received), NetViews.hexdump(received))
                    assertEquals("PONG e2e\n", NetViews.text(received))
                    val transcript = NetViews.transcript(rows)
                    assertTrue(">> sent" in transcript && "<< received" in transcript && transcript.indexOf(">> sent") < transcript.indexOf("<< received"), transcript)

                    // UDP on the same tab
                    tab.update { r -> r.copy(net = r.net!!.copy(transport = "udp", port = udp.port.toString(), payload = "68 69", payloadEncoding = "hex", framing = "none", readUntil = "frames:1", assertions = emptyList())) }
                    assertEquals("UDP", Protocols.badge(tab.draft))
                    done(f.send(tab))
                    assertEquals("udp:hi", String(NetViews.received(tab.live.value.map { FrameRow.of(it) })))

                    // nothing listening: a one-line failure
                    val dead = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }
                    tab.update { r -> r.copy(net = r.net!!.copy(transport = "tcp", port = dead.toString())) }
                    val failed = assertIs<ResponseState.Failed>(f.send(tab))
                    assertFalse('\n' in ProtoRuns.oneLine(failed.message))
                }
            }
        }
    }

    @Test
    fun netPickersAndPayloadPreviewsArePure() {
        assertEquals("delimiter" to "\\r\\n", NetViews.split("delimiter:\\r\\n"))
        assertEquals("idle" to "", NetViews.split("idle"))
        assertEquals("regex" to "a:b", NetViews.split("regex:a:b"))
        assertEquals("fixed:8", NetViews.join("fixed", "8", NetViews.framings))
        assertEquals("line", NetViews.join("line", "ignored", NetViews.framings))
        assertEquals("frames:2", NetViews.join("frames", "2", NetViews.terminations))
        val spec = Protocols.blank("net").net!!
        assertTrue(NetViews.payloadSummary(spec).startsWith("Nothing is sent"))
        assertEquals("4 byte(s) will be sent:  00 02 41 42", NetViews.payloadSummary(spec.copy(payload = "@{u16be(len(\$next))}AB", payloadEncoding = "template")))
        assertEquals("2 byte(s) will be sent:  68 69", NetViews.payloadSummary(spec.copy(payload = "{{x}}", payloadEncoding = "hex")) { it.replace("{{x}}", "6869") })
        assertTrue(NetViews.payloadSummary(spec.copy(payload = "zz", payloadEncoding = "hex")).startsWith("Invalid payload: "))
        assertEquals("a·b\n", NetViews.text(byteArrayOf(97, 0, 98, 10)))
        assertEquals("(no data)", NetViews.hexdump(ByteArray(0)))
        assertTrue("@{" in NetViews.TEMPLATE_HELP && "crc32" in NetViews.TEMPLATE_HELP)
        assertEquals("first — second", ProtoRuns.oneLine("first\n   second\n"))
        assertEquals(null, FrameRow.textOf(byteArrayOf(0, 1, 2)))
        assertEquals("{\n  \"a\": 1\n}", FrameListView.pretty(FrameRow(Direction.IN, 0, "{\"a\":1}".toByteArray(), "{\"a\":1}")))
    }

    // ---- the resolved request for sessions -----------------------------------------------------------------------------------

    @Test
    fun resolvedRequestMatchesWhatTheRunnerSends() {
        Fixture(mapOf("wsUrl" to "ws://127.0.0.1:1/ws")).use { f ->
            val tab = f.open("websocket", "R") { r -> r.copy(websocket = r.websocket!!.copy(url = "{{wsUrl}}?s={{stage}}", messages = listOf(WsMessage("m", "{{token}}")))) }
            val spec = f.resolve(tab).request.websocket!!
            assertEquals("ws://127.0.0.1:1/ws?s=e2e", spec.url)
            assertEquals("s3cr3t", spec.messages.single().payload)
            assertEquals("protocols", spec.headers.first { it.key == "X-Collection" }.value)
            assertEquals("Bearer s3cr3t", spec.headers.first { it.key.equals("Authorization", true) }.value)
            // the preview names what is missing without sending anything
            tab.update { r -> r.copy(websocket = r.websocket!!.copy(url = "{{missing}}")) }
            assertEquals(setOf("missing"), f.controller.prepare(tab).unresolved)
        }
    }
}
