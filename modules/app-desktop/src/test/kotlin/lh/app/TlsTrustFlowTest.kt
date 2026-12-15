package lh.app

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import lh.app.proto.GraphQlModel
import lh.app.proto.GrpcModel
import lh.app.proto.ProtoRuns
import lh.app.proto.Protocols
import lh.app.proto.SseModel
import lh.app.proto.WsModel
import lh.app.proto.mcp.McpBrowserModel
import lh.app.vm.OAuthTabModel
import lh.app.vm.RequestTabModel
import lh.app.vm.ResponseState
import lh.app.vm.ScopeSettingsModel
import lh.app.vm.TlsEdits
import lh.app.vm.TlsLayer
import lh.app.vm.TlsMode
import lh.app.vm.TlsTarget
import lh.exec.TlsFailure
import lh.exec.TlsFailureReason
import lh.mock.MockTls
import lh.mock.RawHttpServer
import lh.mock.WireHandler
import lh.mock.WireReply
import lh.model.AuthSpec
import lh.model.GraphQlSpec
import lh.model.GrpcSpec
import lh.model.HttpSpec
import lh.model.LhYaml
import lh.model.McpSpec
import lh.model.Request
import lh.model.SseSpec
import lh.model.TlsConfig
import lh.model.WebSocketSpec
import lh.sse.SseState
import lh.storage.FolderMeta
import lh.ws.WsState
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Certificate trust across the desktop (FR-TLS): the structured failure of interactive sessions and schema/discovery loads, the
 * per-request TLS layer of every protocol, token calls with the request's full policy, and certificate files of the settings tab
 * being copied on Save only. Real in-process HTTPS server (self-signed), real engines.
 */
class TlsTrustFlowTest {
    /** An HTTPS server whose certificate nobody trusts; answers 404 to everything once a handshake succeeds. */
    private class SelfSignedServer : AutoCloseable {
        val material = MockTls.selfSigned(listOf("127.0.0.1", "localhost"))
        private val server = RawHttpServer("127.0.0.1", 0, WireHandler { WireReply.Response(404, emptyList(), ByteArray(0)) }, tls = material.context).also { it.start() }
        val port: Int get() = server.port
        val host get() = "127.0.0.1:$port"
        override fun close() = server.close()
    }

    private fun <T> within(block: suspend () -> T): T = runBlocking { withTimeout(30_000) { block() } }

    private fun assertTrust(f: TlsFailure?, what: String): TlsFailure {
        assertNotNull(f, "$what: no structured TLS failure")
        assertEquals(TlsFailureReason.SELF_SIGNED, f.reason, what)
        assertEquals("127.0.0.1", f.host)
        return f
    }

    @Test
    fun webSocketAndSseSessionsCarryTheTrustFailureAndConnectAfterTrusting(): Unit = withTlsHome { _ ->
        SelfSignedServer().use { srv ->
            newController(tempDir(), lh.http.HttpEngine()).use { c ->
                val oc = c.workspace.createCollection(tempDir("lh-tls-col-").resolve("c"), "Demo")
                val ws = c.newRequest(oc.root, Protocols.blank("websocket").copy(websocket = WebSocketSpec(url = "wss://${srv.host}/")))
                val wsModel = WsModel(ws, c.scope, { ProtoRuns.resolve(c, ws) })
                within { wsModel.connect().join() }
                assertTrue(wsModel.state.value is WsState.Failed, wsModel.state.value.toString())
                val failure = assertTrust(wsModel.tlsFailure.value, "websocket")
                assertEquals((wsModel.state.value as WsState.Failed).tls, failure)

                val sse = c.newRequest(oc.root, Protocols.blank("sse").copy(sse = SseSpec(url = "https://${srv.host}/events", autoReconnect = false)))
                val sseModel = SseModel(sse, c.scope, { ProtoRuns.resolve(c, sse) })
                within { sseModel.connect().join() }
                assertTrue(sseModel.state.value is SseState.Failed, sseModel.state.value.toString())
                assertTrust(sseModel.tlsFailure.value, "sse")

                // what the card's "Trust this certificate" does, then connect again: no trust failure any more (the 404 is a plain error)
                c.tls.backend.addCertificate(failure.leaf!!, TlsTarget.App)
                within { wsModel.connect().join() }
                assertNull(wsModel.tlsFailure.value)
                assertTrue(wsModel.state.value is WsState.Failed && wsModel.error.value!!.isNotBlank(), wsModel.state.value.toString())
                within { sseModel.connect().join() }
                assertNull(sseModel.tlsFailure.value)
            }
        }
    }

    @Test
    fun grpcInteractiveCallCarriesTheTrustFailureAndOpensAfterTrusting(): Unit = withTlsHome { _ ->
        SelfSignedServer().use { srv ->
            newController(tempDir(), lh.http.HttpEngine()).use { c ->
                val oc = c.workspace.createCollection(tempDir("lh-tls-col-").resolve("c"), "Demo")
                val tab = c.newRequest(oc.root, Protocols.blank("grpc").copy(grpc = GrpcSpec(target = "grpcs://${srv.host}", useReflection = true, service = "demo.Svc", method = "Chat")))
                val model = GrpcModel(tab, c.scope, { ProtoRuns.resolve(c, tab) })
                within { model.openCall().join() }
                val failure = assertTrust(model.callTlsFailure.value, "grpc interactive call")
                assertTrue(model.call.value is lh.grpc.GrpcState.Failed, model.call.value.toString())
                assertEquals(failure, (tab.response.value as ResponseState.Failed).tls)
                c.tls.backend.addCertificate(failure.leaf!!, TlsTarget.App)
                within { model.openCall().join() }
                assertNull(model.callTlsFailure.value, "after trusting, the failure is no longer a trust problem: ${model.callError.value}")
            }
        }
    }

    @Test
    fun graphQlGrpcAndMcpLoadsCarryTheTrustFailure(): Unit = withTlsHome { _ ->
        SelfSignedServer().use { srv ->
            newController(tempDir(), lh.http.HttpEngine()).use { c ->
                val oc = c.workspace.createCollection(tempDir("lh-tls-col-").resolve("c"), "Demo")
                val gql = c.newRequest(oc.root, Protocols.blank("graphql").copy(graphql = GraphQlSpec(url = "https://${srv.host}/graphql", query = "{ a }")))
                val gqlModel = GraphQlModel(gql, c.scope, { ProtoRuns.resolve(c, gql) })
                within { gqlModel.introspect().join() }
                val g = gqlModel.schema.value as GraphQlModel.SchemaState.Failed
                assertTrust(g.tls, "graphql introspection")

                val grpc = c.newRequest(oc.root, Protocols.blank("grpc").copy(grpc = GrpcSpec(target = "grpcs://${srv.host}", useReflection = true)))
                val grpcModel = GrpcModel(grpc, c.scope, { ProtoRuns.resolve(c, grpc) })
                within { grpcModel.load().join() }
                assertTrust((grpcModel.schema.value as GrpcModel.SchemaState.Failed).tls, "grpc reflection")

                val mcp = c.newRequest(oc.root, Protocols.blank("mcp").copy(mcp = McpSpec(url = "https://${srv.host}/mcp")))
                val browser = McpBrowserModel(c.scope) { ProtoRuns.resolve(c, mcp) }
                within { browser.connect().join() }
                assertTrust(browser.state.value.tlsFailure, "mcp connect")
            }
        }
    }

    @Test
    fun everyProtocolHasItsOwnTlsLayerThatReachesTheRunnerAndTheEffectiveLine(): Unit = withTlsHome { _ ->
        newController(tempDir(), lh.http.HttpEngine()).use { c ->
            val oc = c.workspace.createCollection(tempDir("lh-tls-col-").resolve("c"), "Demo")
            for (p in Protocols.all) {
                val tab = c.newRequest(oc.root, Protocols.blank(p.id))
                assertFalse(c.tls.effective(tab).insecure, p.id)
                tab.update { r -> TlsEdits.withOwnMode(r, TlsMode.ALLOW_ALL) }
                assertEquals(TlsMode.ALLOW_ALL, TlsEdits.mode(TlsEdits.ownLayer(tab.draft)), p.id)
                val eff = c.tls.effective(tab)
                assertTrue(eff.insecure, "${p.id}: the request's own choice counts"); assertEquals(TlsLayer.REQUEST, eff.verifyFrom.layer, p.id)
                // and it round-trips through the request file
                val back = LhYaml.decodeRequest(LhYaml.encodeRequest(tab.draft))
                assertEquals(TlsMode.ALLOW_ALL, TlsEdits.mode(TlsEdits.ownLayer(back)), "${p.id} survives save and load")
                tab.update { r -> TlsEdits.withOwnMode(r, TlsMode.INHERIT) }
                assertFalse(c.tls.effective(tab).insecure, "${p.id} back to inherit")
                assertTrue(TlsEdits.ownLayer(tab.draft) == null || TlsEdits.ownLayer(tab.draft)!!.isEmpty(), p.id)
            }
            // the runner hands the policy to the engine (websocket as the example of a non-HTTP protocol)
            val ws = c.newRequest(oc.root, Protocols.blank("websocket").copy(websocket = WebSocketSpec(url = "wss://x.test/")))
            ws.update { r -> TlsEdits.withOwnMode(r, TlsMode.ALLOW_ALL) }
            assertEquals(false, within { ProtoRuns.resolve(c, ws) }.tls?.verify)
        }
    }

    private fun folderCollection(c: lh.app.vm.AppController, folderTls: TlsConfig, request: Request): Pair<Path, RequestTabModel> {
        val oc = c.workspace.createCollection(tempDir("lh-tls-col-").resolve("c"), "Demo")
        c.workspace.repo.createFolder(oc.root, "orders", FolderMeta(name = "Orders", tls = folderTls))
        c.workspace.reload(oc.root)
        val item = c.workspace.repo.createRequest(oc.root, "orders", request)
        c.workspace.reload(oc.root)
        return oc.root to c.openRequest(oc.root, item.path, preview = false)!!
    }

    @Test
    fun getTokenAndTheRunnerUseTheFullPolicyOfTheRequest(): Unit = withTlsHome { _ ->
        val engine = OAuthFakeEngine()
        newController(tempDir(), engine).use { c ->
            val oauth = AuthSpec.OAuth2(mapOf("grant_type" to "client_credentials", "access_token_url" to "https://id.acme.test/token", "client_id" to "cid", "client_secret" to "csec"))
            val (_, tab) = folderCollection(c, TlsConfig(verify = false), Request(name = "o", http = HttpSpec(method = "GET", url = "https://api.acme.test/"), auth = oauth))
            assertFalse(c.tls.requestPolicy(tab).verify, "app + collection + folder + request")
            // "Get token" in the auth tab
            val model = OAuthTabModel(c, tab)
            within { model.getToken().join() }
            assertEquals(false, engine.tokenCalls.last().tls?.verify, "the folder's setting reaches the token call of the auth tab")
            // and a run of the request
            within { c.oauth.forget(c.oauthKey(tab.collectionRoot), model.rawConfig()!!, c.tls.requestPolicy(tab)) }
            engine.tokenCalls.clear()
            within { c.send(tab).join() }
            assertEquals(false, engine.tokenCalls.last().tls?.verify, "and the run's token call")
        }
    }

    @Test
    fun scriptRequestsUseTheTlsPolicyOfTheRequestBeingRun(): Unit = withTlsHome { _ ->
        val engine = FakeEngine()
        newController(tempDir(), engine).use { c ->
            val (root, tab) = folderCollection(c, TlsConfig(verify = false), Request(name = "s", http = HttpSpec(method = "GET", url = "https://api.acme.test/"),
                scripts = lh.model.Scripts(pre = "await lh.sendRequest('https://other.acme.test/ping');")))
            c.trust(root)
            within { c.send(tab).join() }
            val ping = engine.sent.firstOrNull { it.request.http?.url?.contains("other.acme.test") == true }
            assertNotNull(ping, "the script's request reached the engine: ${tab.response.value}")
            assertEquals(false, ping.tls?.verify, "the folder's TLS override applies to lh.sendRequest")
            val main = engine.sent.first { it.request.http?.url == "https://api.acme.test/" }
            assertEquals(false, main.tls?.verify)
        }
    }

    @Test
    fun aTrustFailureWhileFetchingATokenStaysStructuredOnTheResponse(): Unit = withTlsHome { _ ->
        val engine = TlsFailingEngine(TlsFixtures.failure(host = "id.acme.test", port = 443))
        newController(tempDir(), engine).use { c ->
            val oc = c.workspace.createCollection(tempDir("lh-tls-col-").resolve("c"), "Demo")
            val tab = c.newRequest(oc.root, Request(name = "o", http = HttpSpec(method = "GET", url = "https://api.acme.test/"),
                auth = AuthSpec.OAuth2(mapOf("grant_type" to "client_credentials", "access_token_url" to "https://id.acme.test/token", "client_id" to "cid", "client_secret" to "csec"))))
            within { c.send(tab).join() }
            val failed = tab.response.value as ResponseState.Failed
            assertTrue(failed.message.startsWith("auth failed"), failed.message)
            assertEquals("id.acme.test", failed.tls?.host, "the runner carried the failure; no side channel needed")
        }
    }

    @Test
    fun certificateFilesAddedInTheSettingsTabAreCopiedOnSaveOnlyAndRemovedWithTheirLastReference(): Unit = withTlsHome { _ ->
        newController(tempDir(), FakeEngine()).use { c ->
            val oc = c.workspace.createCollection(tempDir("lh-tls-col-").resolve("c"), "Demo")
            c.workspace.repo.createFolder(oc.root, "orders", FolderMeta(name = "Orders"))
            c.workspace.reload(oc.root)
            val certs = oc.root.resolve("certs")
            val file = tempDir("lh-tls-files-").resolve("leaf.pem").also { Files.writeString(it, TlsFixtures.LEAF_PEM) }
            val folderTarget = TlsTarget.Folder(oc.root, "orders")

            val folder = ScopeSettingsModel(c.workspace, oc.root, "orders").also { it.certFiles = c.tls.lists }
            val staged = c.tls.lists.stage(folderTarget, listOf(file))
            assertTrue(staged.errors.isEmpty(), staged.errors.toString())
            folder.stageCerts(staged.added); folder.update { it.copy(tls = TlsConfig(trustedCerts = staged.added)) }
            assertFalse(Files.exists(certs), "nothing is copied before Save")
            assertEquals(1, c.tls.lists.stage(folderTarget, listOf(tempDir("lh-tls-files-").resolve("junk.txt").also { Files.writeString(it, "not a certificate") })).errors.size)

            // reverting leaves no file behind either
            folder.revert()
            assertFalse(Files.exists(certs))
            folder.stageCerts(staged.added); folder.update { it.copy(tls = TlsConfig(trustedCerts = staged.added)) }

            assertTrue(folder.save(), folder.state.value.error)
            val listed = folder.state.value.saved.tls!!.trustedCerts.single()
            assertTrue(listed.startsWith("certs/") && listed.endsWith(".pem"), listed)
            assertTrue(Files.isRegularFile(oc.root.resolve(listed)), "copied by Save")
            assertEquals(listOf(listed), c.workspace.repo.loadFolderMeta(oc.root, "orders").tls?.trustedCerts)

            // the collection lists the same stored file too
            val collection = ScopeSettingsModel(c.workspace, oc.root, "").also { it.certFiles = c.tls.lists }
            collection.update { it.copy(tls = TlsConfig(trustedCerts = listOf(listed))) }
            assertTrue(collection.save(), collection.state.value.error)

            // removing it from the folder keeps the file (the collection still lists it) ...
            folder.update { it.copy(tls = null) }
            assertTrue(folder.save(), folder.state.value.error)
            assertTrue(Files.isRegularFile(oc.root.resolve(listed)), "still listed by the collection")
            // ... removing it from the last list deletes the PEM
            collection.update { it.copy(tls = null) }
            assertTrue(collection.save(), collection.state.value.error)
            assertFalse(Files.exists(oc.root.resolve(listed)), "no list refers to it any more")
            // a file the user keeps elsewhere is never deleted
            assertTrue(Files.isRegularFile(file))
        }
    }
}
