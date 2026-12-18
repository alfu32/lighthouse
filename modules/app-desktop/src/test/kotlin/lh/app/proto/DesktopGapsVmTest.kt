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
import lh.grpc.GrpcState
import lh.model.AuthSpec
import lh.model.Environment
import lh.model.KeyValue
import lh.model.Request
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

/** View-model tests for the editor gaps (interactive gRPC, socket ports and framers, session scripts, protocol badges, ...). */
class DesktopGapsVmTest {
    internal class Fixture(vars: Map<String, String> = emptyMap()) : AutoCloseable {
        val home: Path = tempDir()
        val root: Path = tempDir("gaps-col-")
        val controller: AppController = newController(home, lh.http.HttpEngine())

        init {
            controller.workspace.createCollection(root, "Gaps")
            CollectionRepository().saveConfig(root, controller.workspace.collection(root)!!.loaded.config.copy(
                headers = listOf(KeyValue("X-Collection", "{{colName}}")), auth = AuthSpec.Bearer("{{token}}"), vars = listOf(KeyValue("colName", "gaps")),
            ))
            controller.workspace.envRepo.save(root, Environment("dev", (vars + ("token" to "s3cr3t") + ("stage" to "e2e")).map { KeyValue(it.key, it.value) }))
            controller.workspace.reload(root)
            controller.workspace.refreshEnvironments(root)
            controller.workspace.setActiveEnvironment(root, "dev")
        }

        fun open(protocol: String, name: String, edit: (Request) -> Request): RequestTabModel {
            val item = ProtoFiles.create(controller, root, "", name, protocol)
            controller.workspace.saveRequest(root, item.path, edit(item.request))
            return controller.openRequest(root, item.path, preview = false)!!
        }

        fun send(tab: RequestTabModel): ResponseState = runBlocking { withTimeout(30_000) { controller.send(tab).join() }; tab.response.value }
        override fun close() { controller.close() }
    }

    internal companion object {
        fun <T> StateFlow<T>.await(what: String, timeoutMs: Long = 20_000, pred: (T) -> Boolean): T = runBlocking {
            try { withTimeout(timeoutMs) { first(pred) } } catch (e: kotlinx.coroutines.TimeoutCancellationException) { throw AssertionError("timed out waiting for $what; last value: $value") }
        }
    }

    // ---- 1. interactive gRPC -------------------------------------------------------------------------------------------------

    @Test
    fun grpcClientStreamingAndBidiStayOpenForSendHalfCloseAndCancel(): Unit {
        val protos = Files.createTempDirectory("protos-")
        Files.createDirectories(protos.resolve("common"))
        Files.writeString(protos.resolve("hello.proto"), HELLO_PROTO)
        Files.writeString(protos.resolve("common/common.proto"), COMMON_PROTO)
        val schema = GrpcSchemaService().loadProtos(listOf(protos.resolve("hello.proto").toString()), listOf(protos.toString()))
        GrpcGreeterServer(schema).use { server ->
            Fixture(mapOf("grpcTarget" to server.target)).use { f ->
                Files.createDirectories(f.root.resolve("protos/common"))
                Files.copy(protos.resolve("hello.proto"), f.root.resolve("protos/hello.proto"))
                Files.copy(protos.resolve("common/common.proto"), f.root.resolve("protos/common/common.proto"))
                val tab = f.open("grpc", "Stream") { r -> r.copy(grpc = r.grpc!!.copy(target = "{{grpcTarget}}", protoFiles = listOf("protos/hello.proto"), importPaths = listOf("protos"), service = "lh.e2e.Greeter", method = "Collect")) }
                val vars = f.controller.frozenVariables(tab)
                val model = GrpcModel(tab, f.controller.scope, { ProtoRuns.resolve(f.controller, tab) }, interpolate = { vars.interpolate(it).text }, prepared = { ProtoRuns.preview(f.controller, tab) })
                runBlocking { withTimeout(30_000) { model.load().join() } }
                assertIs<GrpcModel.SchemaState.Ready>(model.schema.value, model.schema.value.toString())
                assertTrue(model.clientStreaming() && model.canInteract())

                // nothing to send to before the call is open
                assertFalse(model.sendMessage("""{"name":"early"}"""))
                assertNotNull(model.callError.value)

                // client streaming: messages go one by one, the summary arrives after the half-close
                model.openCall()
                model.call.await("open") { it is GrpcState.Open }
                assertTrue(model.sendMessage("""{"name":"a"}"""))
                assertTrue(model.sendMessage("""{"name":"{{stage}}"}"""), "variables are applied to the composer text")
                assertFalse(model.sendMessage("""{"name": broken"""), "invalid JSON is refused and reported")
                assertNotNull(model.callError.value)
                assertTrue(model.sendMessage("""{"name":"z"}"""))
                assertEquals(null, model.callError.value)
                model.halfClose()
                val closed = model.call.await("closed") { it is GrpcState.Closed } as GrpcState.Closed
                assertEquals(0, closed.response.status)
                val done = assertIs<ResponseState.Done>(tab.response.await("response") { it is ResponseState.Done })
                assertEquals(0, done.view.status)
                assertTrue("a,e2e,z" in done.view.raw, done.view.raw)
                // response headers and trailers are shown apart; the merged view keeps both
                assertTrue(done.view.headersOnly.any { it.first == "x-header" }, done.view.headersOnly.toString())
                assertFalse(done.view.headersOnly.any { it.first == "x-trailer" })
                assertTrue(done.view.trailers.any { it.first == "x-trailer" && it.second == "t1" }, done.view.trailers.toString())
                assertTrue(done.view.headers.any { it.first == "x-trailer" } && done.view.headers.any { it.first == "x-header" })
                assertEquals(listOf(Direction.OUT, Direction.OUT, Direction.OUT, Direction.IN), tab.live.value.map { it.direction })

                // bidi: replies interleave with sends; Cancel ends the call with CANCELLED
                tab.update { r -> r.copy(grpc = r.grpc!!.copy(method = "Chat")) }
                model.openCall()
                model.call.await("open again") { it is GrpcState.Open }
                assertEquals(0, tab.live.value.size, "a new call starts with an empty frame list")
                assertTrue(model.sendMessage("""{"name":"one"}"""))
                tab.live.await("first reply") { l -> l.any { it.direction == Direction.IN } }
                assertTrue(model.sendMessage("""{"name":"two"}"""))
                tab.live.await("second reply") { l -> l.count { it.direction == Direction.IN } == 2 }
                model.cancelCall()
                val cancelled = model.call.await("cancelled") { it is GrpcState.Closed } as GrpcState.Closed
                assertEquals("CANCELLED", cancelled.response.statusText)
                assertFalse(model.sendMessage("""{"name":"after"}"""))

                // bidi again, ended the polite way: half-close lets the server finish with OK
                model.openCall(); model.call.await("open 3") { it is GrpcState.Open }
                assertTrue(model.sendMessage("""{"name":"x"}""")); model.halfClose()
                assertEquals(0, (model.call.await("ok") { it is GrpcState.Closed } as GrpcState.Closed).response.status)

                // an unreachable target is a one-line failure, not a hang
                tab.update { r -> r.copy(grpc = r.grpc!!.copy(target = "127.0.0.1:1")) }
                model.openCall()
                model.call.await("failed") { it is GrpcState.Failed || it is GrpcState.Closed }
                assertFalse('\n' in model.callError.value.orEmpty())
            }
        }
    }

    // ---- 2. TCP / UDP: port variables and structured framer / termination ----------------------------------------------------

    @Test
    fun socketPortCanBeAVariableAndStructuredFramerAndTerminationAreUsed(): Unit {
        LineServer().use { tcp ->
            Fixture(mapOf("host" to "127.0.0.1", "tport" to tcp.port.toString())).use { f ->
                val tab = f.open("net", "Ping") { r ->
                    r.copy(net = r.net!!.copy(host = "{{host}}", port = "{{tport}}", payload = "PING {{stage}}\n"))
                }
                assertEquals("{{host}}:{{tport}}", Protocols.address(tab.draft))
                assertEquals(null, NetViews.portProblem(tab.draft.net!!.port), "a {{variable}} is a valid port expression")
                // the unresolved-variable preview sees the port too
                assertTrue(ProtoRuns.preview(f.controller, tab).unresolved.isEmpty())
                // structured blocks win over the shorthand (framing none / idle would deliver a different shape)
                tab.update { r -> r.copy(net = r.net!!.copy(
                    framer = lh.model.NetFramer(type = "delimiter", delimiter = "\\n"),
                    termination = lh.model.NetTermination(type = "frames", count = 1),
                )) }
                val d = assertIs<ResponseState.Done>(f.send(tab), f.send(tab).toString())
                assertEquals(200, d.view.status)
                assertEquals(listOf("PING e2e"), tcp.received.toList().distinct())
                val rows = tab.live.value.map { FrameRow.of(it) }
                assertEquals("PONG e2e\n", String(NetViews.received(rows)))
                assertEquals(1, rows.count { it.direction == Direction.IN })

                // a variable that does not resolve is reported, and a non-numeric port is a readable one-line failure
                tab.update { r -> r.copy(net = r.net!!.copy(port = "{{nope}}")) }
                assertTrue("nope" in ProtoRuns.preview(f.controller, tab).unresolved)
                tab.update { r -> r.copy(net = r.net!!.copy(port = "abc")) }
                val failed = f.send(tab)
                val msg = (failed as? ResponseState.Failed)?.message ?: failed.toString()
                assertTrue("port" in msg, msg)
                assertFalse('\n' in msg)
            }
        }
    }

    @Test
    fun structuredFramingEditorShowsOnlyTheFieldsOfTheChosenTypeAndValidatesLikeTheEngine(): Unit {
        val p = NetStructuredPanel()
        var framer: lh.model.NetFramer? = null
        var term: lh.model.NetTermination? = null
        p.onFramer = { framer = it }; p.onTermination = { term = it }
        assertEquals(null, framer)
        p.show(null, null)
        p.framerOn.doClick()
        assertEquals("none", framer?.type)
        p.framerType.selectedItem = "length"
        assertEquals("length", framer?.type)
        assertEquals(setOf("lengthOffset", "lengthSize", "byteOrder", "lengthAdjust", "maxFrameBytes"), p.visibleFramerFields().toSet())
        p.framerType.selectedItem = "delimiter"
        assertEquals("\\r\\n", framer?.delimiter, "a delimiter type starts with a usable delimiter")
        assertTrue("delimiter" in p.visibleFramerFields() && "length" !in p.visibleFramerFields())
        p.framerType.selectedItem = "fixed"
        assertEquals(16, framer?.length)
        assertEquals(listOf("length"), p.visibleFramerFields())
        p.termOn.doClick()
        p.termType.selectedItem = "bytes"
        assertEquals(1, term?.count); assertEquals(listOf("count"), p.visibleTerminationFields())
        p.termType.selectedItem = "regex"
        assertEquals(listOf("value"), p.visibleTerminationFields())
        p.framerOn.doClick()
        assertEquals(null, framer, "switching the block off removes it from the request")
        // showing a request's blocks does not echo them back as edits
        framer = null
        p.show(lh.model.NetFramer(type = "tlv", tagSize = 2, lengthSize = 2, byteOrder = "little"), lh.model.NetTermination("delimiter", "\\n"))
        assertEquals(null, framer)
        assertTrue(p.framerOn.isSelected && p.termOn.isSelected)
        assertEquals(setOf("tagSize", "lengthSize", "byteOrder", "maxFrameBytes"), p.visibleFramerFields().toSet())
        assertEquals(setOf("value", "encoding"), p.visibleTerminationFields().toSet())
        // validation is the engine's own
        assertEquals(null, NetStructured.problem(lh.model.NetFramer(type = "fixed", length = 4)))
        assertTrue(NetStructured.problem(lh.model.NetFramer(type = "fixed"))!!.contains("length"))
        assertTrue(NetStructured.problem(lh.model.NetFramer(type = "bogus"))!!.contains("unknown framer"))
        assertTrue(NetStructured.problem(lh.model.NetTermination("bytes"))!!.contains("count"))
        assertEquals(null, NetStructured.problem(lh.model.NetTermination("idle")))
        assertEquals(null, NetViews.portProblem("8080")); assertTrue(NetViews.portProblem("70000") != null); assertTrue(NetViews.portProblem("") != null)
    }

    // ---- 3. scripts in interactive WebSocket and SSE sessions ------------------------------------------------------------------

    private val sessionScripts = lh.model.Scripts(
        pre = "lh.request.headers.set('X-From-Script', 'pre'); console.log('pre ran')",
        post = "console.log('msg ' + lh.response.text()); lh.variables.set('last', lh.response.text())",
        tests = "lh.test('non-empty', () => lh.expect(lh.response.text().length).to.be.above(0)); lh.test('not welcome', () => lh.expect(lh.response.text()).to.not.equal('welcome'))",
    )

    @Test
    fun webSocketSessionRunsThePreRequestScriptThenAScriptPerReceivedMessage(): Unit {
        WsEchoServer().use { server ->
            server.arm()
            Fixture(mapOf("wsUrl" to server.url)).use { f ->
                org.junit.jupiter.api.Assumptions.assumeTrue(f.controller.scripts.available, "script engine not available")
                val tab = f.open("websocket", "Scripted") { r -> r.copy(websocket = r.websocket!!.copy(url = "{{wsUrl}}"), scripts = sessionScripts) }
                val scripts = SessionScriptState(f.controller, tab)
                assertTrue(scripts.enabled, "on by default because the request has scripts")
                val model = WsModel(tab, f.controller.scope, { scripts.resolve { pre, log -> ProtoRuns.resolve(f.controller, tab, pre, log) } }, { it },
                    onReceived = { row, i -> scripts.onMessage(row.text.orEmpty(), row.atMs, i) })

                // an untrusted collection does not run scripts: the log says so and the header is not added
                model.connect()
                model.state.await("open") { it is WsState.Open }
                assertEquals(null, assertNotNull(server.upgrade()).headers["X-From-Script"])
                scripts.log.await("skipped") { l -> l.any { "not trusted" in it } }
                runBlocking { withTimeout(10_000) { model.disconnect().join() } }
                model.state.await("closed") { it is WsState.Closed }

                // trusted: the pre-request script runs before the connect, every message runs post-response and tests
                f.controller.trust(f.root)
                server.arm()
                model.connect()
                model.state.await("open again") { it is WsState.Open }
                assertEquals("pre", assertNotNull(server.upgrade()).headers["X-From-Script"])
                scripts.log.await("welcome handled") { l -> l.any { "#1 console: post-response (request) msg welcome" in it } && l.any { "PASS non-empty" in it } && l.any { "FAIL not welcome" in it } }
                assertTrue(scripts.log.value.any { "pre-request: pre-request (request) pre ran" in it }, scripts.log.value.toString())
                assertTrue(model.send("hello"))
                scripts.log.await("echo handled") { l -> l.any { "#2 console: post-response (request) msg echo:hello" in it } && l.count { "PASS not welcome" in it } == 1 }
                assertEquals("echo:hello", f.controller.sessionVars.runtime()["last"], "variables set by the message script reach the app's runtime scope")

                // switched off: nothing runs
                scripts.enabled = false
                runBlocking { withTimeout(10_000) { model.disconnect().join() } }
                model.state.await("closed again") { it is WsState.Closed }
                server.arm()
                model.connect()
                model.state.await("open 3") { it is WsState.Open }
                assertEquals(null, assertNotNull(server.upgrade()).headers["X-From-Script"])
                model.frames.await("welcome again") { l -> l.any { it.text == "welcome" } }
                assertEquals(emptyList(), scripts.log.value)
                model.close()
            }
        }
    }

    @Test
    fun sseSessionRunsAScriptPerReceivedEvent(): Unit {
        SseServer().use { server ->
            Fixture(mapOf("sseUrl" to server.url)).use { f ->
                org.junit.jupiter.api.Assumptions.assumeTrue(f.controller.scripts.available, "script engine not available")
                f.controller.trust(f.root)
                val tab = f.open("sse", "Ticks") { r -> r.copy(sse = r.sse!!.copy(url = "{{sseUrl}}", autoReconnect = false), scripts = lh.model.Scripts(
                    pre = "lh.request.headers.set('X-Collection', 'from-pre')",
                    post = "console.log('n=' + lh.response.json().n + ' col=' + lh.response.json().col)",
                )) }
                val scripts = SessionScriptState(f.controller, tab)
                val model = SseModel(tab, f.controller.scope, { scripts.resolve { pre, log -> ProtoRuns.resolve(f.controller, tab, pre, log) } },
                    onReceived = { e, i -> scripts.onMessage(e.data, e.atMs, i) })
                model.connect()
                model.events.await("three events") { it.size == 3 }
                scripts.log.await("three script runs") { l -> (1..3).all { n -> l.any { "#$n console: post-response (request) n=$n col=from-pre" in it } } }
                assertEquals("from-pre", server.seen.last().headers["x-collection"])
                model.close()
            }
        }
    }

    // ---- 4. mock from examples -----------------------------------------------------------------------------------------------

    @Test
    fun mockFromExamplesWritesTheSameMockAsTheCliFromACollectionAndFromAnOpenApiFile(): Unit {
        Fixture().use { f ->
            val repo = CollectionRepository()
            val get = repo.createRequest(f.root, "", Request(name = "Get pet", http = lh.model.HttpSpec("GET", "/pets/:id")))
            repo.saveExamples(f.root, get.path, listOf(lh.storage.Example("found", 200, listOf(KeyValue("X-Source", "example")), """{"id":7}""", contentType = "application/json")))
            repo.createRequest(f.root, "", Request(name = "No example", http = lh.model.HttpSpec("GET", "/nothing")))
            f.controller.workspace.reload(f.root)
            val model = lh.app.vm.MockModel(f.controller, { lh.mock.MockManager() })
            model.scan(f.root)
            assertNotNull(model.mockFromExamples(null), "collection examples")
            val written = f.root.resolve("mocks").toFile().listFiles()!!.single().toPath()
            assertTrue(written.fileName.toString().endsWith("-examples.mock.yaml"), written.toString())
            assertEquals(Files.readString(written), lh.mock.ExampleMocks.toYaml(lh.mock.ExampleCollections.fromSource(f.root).def), "same output as `lh mock generate`")
            assertTrue("/pets/{id}" in Files.readString(written))
            assertEquals(listOf("mocks/${written.fileName}"), model.rows.value.map { it.relative })
            assertEquals("mocks/${written.fileName}", model.selected.value)
            assertTrue(model.message.value!!.startsWith("Wrote mocks/") && "${lh.mock.ExampleCollections.fromSource(f.root).def.routes.size} route(s)" in model.message.value!!, model.message.value)
            // never overwrites: a second run writes a second file
            model.mockFromExamples(null)
            assertEquals(2, f.root.resolve("mocks").toFile().listFiles()!!.size)

            // an OpenAPI document that documents responses
            val api = f.home.resolve("orders.openapi.yaml")
            Files.writeString(api, """
                openapi: 3.0.3
                info: { title: Orders API, version: "1" }
                servers: [ { url: "https://orders.test/api" } ]
                paths:
                  /orders/{id}:
                    get:
                      summary: Get order
                      parameters: [ { name: id, in: path, required: true, schema: { type: string } } ]
                      responses:
                        "200": { description: ok, content: { application/json: { example: { id: 1 } } } }
            """.trimIndent())
            val out = assertNotNull(model.mockFromExamples(api))
            assertTrue(out.fileName.toString().startsWith("orders.openapi-examples"), out.toString())
            assertTrue("/orders/{id}" in Files.readString(out), Files.readString(out))

            // nothing usable: a message, no file
            val empty = f.home.resolve("empty.txt"); Files.writeString(empty, "not an api")
            val before = f.root.resolve("mocks").toFile().listFiles()!!.size
            assertEquals(null, model.mockFromExamples(empty))
            assertTrue(model.message.value!!.isNotBlank())
            assertEquals(before, f.root.resolve("mocks").toFile().listFiles()!!.size)
            model.close()
        }
    }

    // ---- 5. badges in search results and history; history reopens in the right editor ----------------------------------------

    @Test
    fun searchResultsAndHistoryCarryProtocolBadgesAndReopenInTheRightEditor(): Unit {
        WsEchoServer().use { server ->
            Fixture(mapOf("wsUrl" to server.url)).use { f ->
                val ws = f.open("websocket", "Echo feed") { r -> r.copy(websocket = r.websocket!!.copy(url = "ws://127.0.0.1:9/feedpath")) }
                val grpc = f.open("grpc", "Greeter call") { r -> r.copy(grpc = r.grpc!!.copy(target = "greeter.test:443")) }
                f.open("net", "Raw socket") { r -> r.copy(net = r.net!!.copy(host = "sock.test", port = "{{p}}")) }
                f.open("graphql", "Gql thing") { r -> r.copy(graphql = r.graphql!!.copy(url = "https://gql.test/graphql")) }
                f.controller.workspace.reload(f.root)
                // by name: badge is the protocol, not blank (it used to show only HTTP methods)
                fun hit(q: String) = f.controller.workspace.search(q).single()
                assertEquals("WS", hit("Echo feed").method)
                assertEquals("gRPC", hit("Greeter call").method)
                assertEquals("TCP", hit("Raw socket").method)
                assertEquals("GQL", hit("Gql thing").method)
                // by address: non-HTTP urls are searchable now
                assertEquals("Echo feed", hit("feedpath").name)
                assertEquals("Greeter call", hit("greeter.test").name)
                assertEquals("sock.test:{{p}}", hit("sock.test").url)
                assertTrue(lh.app.proto.ProtoBadge.ofBadge("MQTT") != null && lh.app.proto.ProtoBadge.ofBadge("SIO") != null && lh.app.proto.ProtoBadge.ofBadge("GET") == null)

                // history: badge and address from the request, restoring opens the same kind of editor
                val h = lh.app.vm.HistoryStore(f.home.resolve("h2.json"))
                h.record(ws.draft, 200, 12, f.root.toString())
                h.record(grpc.draft, 0, 5, f.root.toString())
                h.record(Request(name = "plain", http = lh.model.HttpSpec("POST", "https://x.test/a")), 201, 3)
                assertEquals(listOf("POST", "gRPC", "WS"), h.entries.value.map { it.badge })
                assertEquals(listOf("https://x.test/a", "greeter.test:443", "ws://127.0.0.1:9/feedpath"), h.entries.value.map { it.address })
                assertEquals(listOf("WS"), h.search("ws").map { it.badge }, "the protocol is searchable")
                assertEquals(listOf("gRPC"), h.search("greeter").map { it.badge })
                // an entry written before protocols were recorded still shows its badge and address
                val old = lh.app.vm.HistoryEntry(1, "", "", 200, 1, ws.draft)
                assertEquals("WS", old.badge); assertEquals("ws://127.0.0.1:9/feedpath", old.address)
                val reopened = f.controller.newRequest(f.root, old.request)
                assertEquals("websocket", reopened.draft.protocol)
                assertTrue(lh.app.proto.ProtoPanels.supports(reopened.draft.protocol))
                val editors = lh.app.proto.ProtoPanels.create(f.controller, reopened) {}
                assertTrue(editors.editor is WsPanel && editors.response is WsResponsePanel, editors.editor.javaClass.name)
            }
        }
    }

    // ---- 6. status line of the active tab ------------------------------------------------------------------------------------

    @Test
    fun statusLineDescribesTheTabsOwnLastRun(): Unit {
        Fixture().use { f ->
            val a = f.open("graphql", "A") { it }
            val b = f.open("graphql", "B") { it }
            assertEquals(" ", lh.app.vm.StatusLine.of(a.response.value))
            a.setResponse(ResponseState.Failed("boom\nsecond line", null))
            assertEquals("Request failed: boom", lh.app.vm.StatusLine.of(a.response.value))
            assertEquals(" ", lh.app.vm.StatusLine.of(b.response.value), "another tab's failure is not B's status")
            a.setResponse(ResponseState.Sending(0))
            assertEquals("Sending…", lh.app.vm.StatusLine.of(a.response.value))
            assertEquals(" ", lh.app.vm.StatusLine.of(null))
        }
    }

    // ---- 7. one variable-context builder -------------------------------------------------------------------------------------

    @Test
    fun scopeVariablesWithADraftUseTheSingleControllerBuilder(): Unit {
        Fixture(mapOf("fromEnv" to "1")).use { f ->
            val repo = CollectionRepository()
            repo.createFolder(f.root, "api", lh.storage.FolderMeta(name = "api", vars = listOf(KeyValue("folderVar", "saved"))))
            f.controller.workspace.reload(f.root)
            fun names(c: lh.vars.VariableContext) = c.freeze().let { fr -> listOf("fromEnv", "colName", "folderVar", "draftVar").filter { fr.lookup(it) != null } }
            // saved view: collection, environment and the folder's own saved variables; no draft
            assertEquals(listOf("fromEnv", "colName", "folderVar"), names(f.controller.scopeVariableContext(f.root, "api")))
            // a draft replaces the saved variables of that scope; outer scopes still apply
            assertEquals(listOf("fromEnv", "colName", "draftVar"), names(f.controller.scopeVariableContext(f.root, "api", listOf(KeyValue("draftVar", "x")))))
            assertEquals(listOf("fromEnv", "draftVar"), names(f.controller.scopeVariableContext(f.root, null, listOf(KeyValue("draftVar", "x")))))
        }
    }
}
