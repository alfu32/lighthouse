package lh.app

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import lh.app.vm.AppController
import lh.app.vm.CoreTlsBackend
import lh.app.vm.HistoryStore
import lh.app.vm.ResponseState
import lh.app.vm.ScopeSettingsModel
import lh.app.vm.SecurityPrefsModel
import lh.app.vm.SettingsStore
import lh.app.vm.TlsCertLists
import lh.app.vm.TlsEdits
import lh.app.vm.TlsFailureCardModel
import lh.app.vm.TlsLayer
import lh.app.vm.TlsLayering
import lh.app.vm.TlsMode
import lh.app.vm.TlsTarget
import lh.app.vm.TriState
import lh.exec.TlsFailureReason
import lh.model.HttpOptions
import lh.model.HttpSpec
import lh.model.Request
import lh.model.TlsConfig
import lh.storage.FolderMeta
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Headless tests of the TLS view models: layering, tri-state mapping, lists, preferences, the failure card and the real backend. */
class TlsVmTest {
    private fun controller(home: Path, engine: lh.exec.ProtocolEngine = FakeEngine(), backend: lh.app.vm.TlsBackend? = FakeTlsBackend()) = AppController(
        settingsStore = SettingsStore(home.resolve("settings.yaml")), history = HistoryStore(home.resolve("history.json")), engine = engine,
        cipher = null, recentsFile = home.resolve("recent.json"), oauthStore = lh.auth.InMemoryTokenStore(), browser = lh.auth.NoBrowserLauncher, tlsBackend = backend,
    )

    @Test
    fun layersResolveInnermostFirstAndCertificateListsAccumulate() {
        val e = TlsLayering.effective(
            app = TlsConfig(useSystemStore = false, trustedCerts = listOf("/home/me/ca.pem")),
            collection = TlsConfig(verify = false, trustedCerts = listOf("certs/a.pem")),
            folders = listOf("orders" to TlsConfig(trustedCerts = listOf("certs/b.pem", "certs/a.pem")), "orders/admin" to null),
            request = TlsConfig(verify = true),
        )
        assertTrue(e.verify); assertEquals(TlsLayer.REQUEST, e.verifyFrom.layer)
        assertFalse(e.useSystemStore); assertEquals(TlsLayer.APP, e.systemStoreFrom.layer)
        assertEquals(listOf("/home/me/ca.pem", "certs/a.pem", "certs/b.pem"), e.certs.map { it.first })
        assertEquals(listOf(TlsLayer.APP, TlsLayer.COLLECTION, TlsLayer.FOLDER), e.certs.map { it.second.layer })
        assertEquals("Effective: verify certificates · OS store off · 3 extra certificates — from request", e.describe())

        val off = TlsLayering.effective(collection = TlsConfig(verify = false))
        assertTrue(off.insecure)
        assertEquals("Effective: allow everything, certificates are not checked — from collection", off.describe())
        val default = TlsLayering.effective()
        assertFalse(default.insecure); assertEquals(TlsLayer.DEFAULT, default.verifyFrom.layer)
        assertEquals("Effective: verify certificates · OS store on · no extra certificates", default.describe())
    }

    @Test
    fun triStateAndModeMapToTheStoredValues() {
        assertEquals(listOf(null, true, false), TriState.entries.map { it.toBoolean() })
        assertEquals(TriState.entries, listOf(null, true, false).map { TriState.of(it) })
        assertEquals(TlsMode.INHERIT, TlsEdits.mode(null))
        assertEquals(TlsMode.ALLOW_ALL, TlsEdits.mode(TlsConfig(verify = false)))
        assertEquals(TlsConfig(verify = true), TlsEdits.withMode(null, TlsMode.VERIFY))
        assertTrue(TlsEdits.withMode(TlsConfig(verify = false), TlsMode.INHERIT).isEmpty())
        assertEquals(TlsConfig(useSystemStore = false), TlsEdits.withSystemStore(null, TriState.NO))
        assertEquals(listOf("a"), TlsEdits.withCert(TlsEdits.withCert(null, "a"), "a").trustedCerts)
        assertTrue(TlsEdits.withoutCert(TlsConfig(trustedCerts = listOf("a")), "a").isEmpty())

        // the request level: the old verifyTls shorthand reads as the same thing and is folded away on the next edit
        assertEquals(TlsMode.ALLOW_ALL, TlsEdits.mode(TlsEdits.requestLayer(HttpOptions(verifyTls = false))))
        val edited = TlsEdits.withRequestMode(HttpOptions(verifyTls = false, timeoutMs = 5), TlsMode.VERIFY)
        assertNull(edited.verifyTls); assertEquals(TlsConfig(verify = true), edited.tls); assertEquals(5, edited.timeoutMs)
        assertEquals(HttpOptions(), TlsEdits.withRequestMode(HttpOptions(verifyTls = false), TlsMode.INHERIT))
    }

    @Test
    fun securityPreferencesSaveEveryChangeAndAskBeforeTrustingEverything() {
        val backend = FakeTlsBackend()
        var changes = 0
        val m = SecurityPrefsModel(backend) { changes++ }
        assertFalse(m.state.value.allowEverything); assertTrue(m.state.value.useSystemStore)

        var asked = 0
        assertFalse(m.setAllowEverything(true) { asked++; false }, "declined: nothing changes")
        assertEquals(TlsConfig(), backend.app); assertEquals(0, changes)
        assertTrue(m.setAllowEverything(true) { asked++; true })
        assertEquals(2, asked); assertEquals(false, backend.app.verify); assertTrue(m.state.value.allowEverything)
        assertTrue(m.setAllowEverything(false) { asked++; true }, "turning it off never asks")
        assertEquals(2, asked); assertNull(backend.app.verify)

        m.setUseSystemStore(false)
        assertEquals(false, backend.app.useSystemStore); assertFalse(m.state.value.useSystemStore)
        m.setUseSystemStore(true)
        assertNull(backend.app.useSystemStore, "the default is not written")

        val dir = tempDir("lh-tls-files-")
        val good = dir.resolve("corp-ca.crt").also { Files.writeString(it, "CERT corp") }
        val bad = dir.resolve("notes.txt").also { Files.writeString(it, "hello") }
        assertEquals(1, m.addFiles(listOf(good, bad)))
        assertEquals(1, backend.app.trustedCerts.size)
        assertTrue(backend.app.trustedCerts[0].endsWith("corp-ca.pem"), backend.app.trustedCerts[0])
        assertTrue(m.state.value.message!!.contains("notes.txt"), m.state.value.message)
        assertEquals(0, m.addFiles(listOf(good)), "the same file is not listed twice")
        m.remove(backend.app.trustedCerts[0])
        assertTrue(backend.app.trustedCerts.isEmpty()); assertTrue(m.state.value.certs.isEmpty())
        assertTrue(changes >= 6, "every saved change is announced: $changes")
    }

    @Test
    fun collectionListsStoreRelativeReferences() {
        val backend = FakeTlsBackend()
        val lists = TlsCertLists(backend)
        val root = tempDir("lh-tls-col-")
        val file = tempDir("lh-tls-files-").resolve("gateway.cer").also { Files.writeString(it, "CERT gw") }
        val target = TlsTarget.Collection(root)
        val staged = lists.importOnly(target, listOf(file))
        assertEquals(listOf("certs/gateway.pem"), staged.added, "relative to the collection, portable")
        assertTrue(Files.isRegularFile(root.resolve("certs/gateway.pem")))
        assertEquals(TlsConfig(), backend.scopeConfig(target), "importOnly leaves the layer to the settings draft")
        assertTrue(lists.addFiles(target, listOf(file)).ok)
        assertEquals(listOf("certs/gateway.pem"), backend.scopeConfig(target).trustedCerts)
        lists.remove(target, "certs/gateway.pem")
        assertTrue(backend.scopeConfig(target).trustedCerts.isEmpty())
    }

    @Test
    fun failureCardTrustsLeafOrIssuerWhereAskedAndResends() {
        val backend = FakeTlsBackend()
        val root = tempDir("lh-tls-col-")
        val log = ArrayList<String>()
        val actions = object : TlsFailureCardModel.Actions {
            override fun allowEverythingForRequest() { log += "request" }
            override fun allowEverythingForCollection(root: Path) { log += "collection" }
            override fun allowEverythingForApp() { log += "app" }
            override fun resend() { log += "resend" }
        }
        val leaf = TlsFixtures.fakeCert("api.test"); val ca = TlsFixtures.fakeCert("Corp CA", selfSigned = true)
        val failure = lh.exec.TlsFailure("api.test", 443, TlsFailureReason.UNKNOWN_ISSUER, listOf(leaf, ca), "PKIX")
        val card = TlsFailureCardModel(failure, backend, root, actions)
        assertTrue(card.reasonText.contains("authority this computer does not trust"))
        assertEquals(listOf(TlsTarget.App, TlsTarget.Collection(root)), card.targets, "the app comes first: it is the default")
        assertEquals(ca, card.issuer)

        val r = card.trust(TlsFailureCardModel.Which.LEAF, TlsTarget.App)
        assertTrue(r.ok, r.message); assertEquals(listOf("certs/api.test.pem"), backend.app.trustedCerts); assertEquals(listOf("resend"), log)
        assertTrue(card.trust(TlsFailureCardModel.Which.ISSUER, TlsTarget.Collection(root)).ok)
        assertEquals(listOf("certs/Corp CA.pem"), backend.scopeConfig(TlsTarget.Collection(root)).trustedCerts)
        assertEquals(listOf("resend", "resend"), log)

        log.clear()
        TlsFailureCardModel.Scope.entries.forEach { assertTrue(card.allowEverything(it).ok) }
        assertEquals(listOf("request", "resend", "collection", "resend", "app", "resend"), log)

        // an expired or mismatched server certificate: its CA cannot help, only the certificate itself
        for (reason in listOf(TlsFailureReason.EXPIRED, TlsFailureReason.HOSTNAME_MISMATCH, TlsFailureReason.SELF_SIGNED)) {
            val c = TlsFailureCardModel(failure.copy(reason = reason), backend, null, actions)
            assertNull(c.issuer, "$reason"); assertNotNull(c.leaf)
            assertFalse(c.trust(TlsFailureCardModel.Which.ISSUER, TlsTarget.App).ok)
            assertEquals(listOf<TlsTarget>(TlsTarget.App), c.targets, "no collection: only the app list")
            assertFalse(c.allowEverything(TlsFailureCardModel.Scope.COLLECTION).ok)
        }

        // adding a certificate file from the card
        log.clear()
        val file = tempDir("lh-tls-files-").resolve("corp.crt").also { Files.writeString(it, "CERT x") }
        assertTrue(card.addFile(file, TlsTarget.Collection(root)).ok); assertEquals(listOf("resend"), log)
        assertFalse(card.addFile(file.resolveSibling("junk.txt").also { Files.writeString(it, "junk") }, TlsTarget.App).ok)
        assertEquals(listOf("resend"), log, "nothing is re-sent when the file was not a certificate")
    }

    @Test
    fun aRequestThatFailsOnTrustCarriesTheFailureAndIsResentAfterTrusting() {
        val backend = FakeTlsBackend()
        val engine = TlsFailingEngine()
        controller(tempDir(), engine, backend).use { c ->
            val oc = c.workspace.createCollection(tempDir("lh-tls-col-").resolve("c"), "Demo")
            val tab = c.newRequest(oc.root, Request(name = "Ping", http = HttpSpec(method = "GET", url = "https://api.internal.acme.test:8443/ping")))
            runBlocking { c.send(tab).join() }
            val failed = tab.response.value as ResponseState.Failed
            assertEquals(TlsFailureReason.UNKNOWN_ISSUER, failed.tls?.reason)

            val before = c.tls.version.value
            val card = c.tls.failureCard(failed.tls!!, tab) { c.send(tab) }
            assertTrue(card.trust(TlsFailureCardModel.Which.LEAF, TlsTarget.App).ok)
            runBlocking { withTimeout(10_000) { tab.response.first { it is ResponseState.Done } } }
            assertEquals(2, engine.sent.get())
            assertEquals(1, backend.app.trustedCerts.size)
            assertTrue(c.tls.version.value > before, "the badge and the lists are told")
        }
    }

    @Test
    fun anOAuthTokenCallThatFailsOnTrustReportsTheFailureForTheCard() {
        val engine = TlsFailingEngine(failures = Int.MAX_VALUE)
        controller(tempDir(), engine, FakeTlsBackend()).use { c ->
            val oc = c.workspace.createCollection(tempDir("lh-tls-col-").resolve("c"), "Demo")
            val tab = c.newRequest(oc.root, Request(name = "o", http = HttpSpec(method = "GET", url = "https://api.internal.acme.test:8443/"),
                auth = lh.model.AuthSpec.OAuth2(mapOf("grant_type" to "client_credentials", "access_token_url" to "https://api.internal.acme.test:8443/token", "client_id" to "cid", "client_secret" to "csec"))))
            val m = lh.app.vm.OAuthTabModel(c, tab)
            try {
                runBlocking { withTimeout(15_000) { m.getToken().join() } }
                val status = m.state.value.status
                assertTrue(status is lh.app.vm.OAuthStatus.Error, status.toString())
                assertEquals(TlsFailureReason.UNKNOWN_ISSUER, (status as lh.app.vm.OAuthStatus.Error).tls?.reason, "the token panel can offer the trust card")
                assertEquals(tab, m.requestTab)
                // and sending the request itself (token acquisition inside the run) carries it to the response panel too
                runBlocking { c.send(tab).join() }
                assertNotNull((tab.response.value as ResponseState.Failed).tls)
            } finally { m.close() }
        }
    }

    @Test
    fun appLevelSettingsReachTheEngineForRequestsAndTokenCalls() {
        withTlsHome { _ ->
            val api = FakeEngine()
            val engine = OAuthFakeEngine(inner = api)
            controller(tempDir(), engine, backend = null).use { c ->
                val oc = c.workspace.createCollection(tempDir("lh-tls-col-").resolve("c"), "Demo")
                val tab = c.newRequest(oc.root, Request(name = "o", http = HttpSpec(method = "GET", url = "https://api.internal.acme.test:8443/"),
                    auth = lh.model.AuthSpec.OAuth2(mapOf("grant_type" to "client_credentials", "access_token_url" to "https://id.acme.test/token", "client_id" to "cid", "client_secret" to "csec"))))
                runBlocking { c.send(tab).join() }
                assertEquals(true, api.sent.last().tls?.verify, "checked by default")

                // Preferences > Security: one certificate for the app, then trust everything
                c.tls.backend.addCertificate(TlsFixtures.ca, TlsTarget.App)
                runBlocking { c.send(tab).join() }
                assertEquals(1, api.sent.last().tls?.trustedCerts?.size, "the app's trusted certificates travel with the request")
                c.oauth.store.let { runBlocking { c.oauth.forget(c.oauthKey(oc.root), lh.app.vm.OAuthTabModel(c, tab).rawConfig()!!) } }
                SecurityPrefsModel(c.tls.backend).setAllowEverything(true)
                runBlocking { c.send(tab).join() }
                assertEquals(false, api.sent.last().tls?.verify)
                assertEquals(false, engine.tokenCalls.last().tls?.verify, "token calls follow the same settings")
                assertEquals(1, engine.tokenCalls.last().tls?.trustedCerts?.size)
            }
        }
    }

    @Test
    fun trustEverythingScopesChangeTheEffectivePolicyOfTheRequest() {
        val backend = FakeTlsBackend()
        controller(tempDir(), FakeEngine(), backend).use { c ->
            val oc = c.workspace.createCollection(tempDir("lh-tls-col-").resolve("c"), "Demo")
            val tab = c.newRequest(oc.root, Request(name = "Ping", http = HttpSpec(method = "GET", url = "https://x.test/")))
            assertFalse(c.tls.effective(tab).insecure)
            val card = c.tls.failureCard(TlsFixtures.failure(), tab) { }

            card.allowEverything(TlsFailureCardModel.Scope.REQUEST, resend = false)
            assertEquals(TlsConfig(verify = false), tab.draft.http!!.options.tls)
            assertTrue(c.tls.effective(tab).insecure); assertEquals(TlsLayer.REQUEST, c.tls.effective(tab).verifyFrom.layer)

            tab.update { it.copy(http = it.http!!.copy(options = HttpOptions())) }
            card.allowEverything(TlsFailureCardModel.Scope.APP, resend = false)
            assertEquals(false, backend.app.verify)
            assertEquals(TlsLayer.APP, c.tls.effective(tab).verifyFrom.layer)
            // the request can still insist on checking
            tab.update { it.copy(http = it.http!!.copy(options = TlsEdits.withRequestMode(it.http!!.options, TlsMode.VERIFY))) }
            assertFalse(c.tls.effective(tab).insecure)
        }
    }

    @Test
    fun settingsTabSavesTheTlsLayerIntoTheCollectionAndFolderFiles() {
        withTlsHome { _ ->
            controller(tempDir(), backend = null).use { c ->
                val oc = c.workspace.createCollection(tempDir("lh-tls-col-").resolve("c"), "Demo")
                c.workspace.repo.createFolder(oc.root, "orders", FolderMeta(name = "Orders"))
                c.workspace.reload(oc.root)
                val item = c.workspace.repo.createRequest(oc.root, "orders", Request(name = "List", http = HttpSpec(method = "GET", url = "https://x.test/")))
                c.workspace.reload(oc.root)

                val col = ScopeSettingsModel(c.workspace, oc.root, "")
                assertNull(col.state.value.draft.tls)
                col.update { it.copy(tls = TlsConfig(verify = false)) }
                assertTrue(col.state.value.dirty)
                assertTrue(c.tls.effectiveScope(oc.root, "", col.state.value.draft.tls).insecure, "the draft already shows in the effective line")
                assertTrue(col.save(), col.state.value.error)
                assertTrue(Files.readString(oc.root.resolve("lighthouse.yaml")).contains("verify: false"))
                assertTrue(ScopeSettingsModel.summarize(col.state.value.draft).contains("TLS"))

                val tab = c.openRequest(oc.root, item.path, preview = false)!!
                assertTrue(c.tls.effective(tab).insecure); assertEquals(TlsLayer.COLLECTION, c.tls.effective(tab).verifyFrom.layer)

                // the folder turns checking back on for its requests
                val folder = ScopeSettingsModel(c.workspace, oc.root, "orders")
                assertTrue(c.tls.effectiveScope(oc.root, "orders", null).insecure)
                folder.update { it.copy(tls = TlsConfig(verify = true)) }
                assertTrue(folder.save(), folder.state.value.error)
                assertTrue(Files.readString(oc.root.resolve("orders/_folder.yaml")).contains("verify: true"))
                val eff = c.tls.effective(tab)
                assertFalse(eff.insecure); assertEquals("folder orders", eff.verifyFrom.label())

                // clearing the layer removes the section again; revert restores a draft
                col.update { it.copy(tls = TlsConfig(verify = true)) }; col.revert()
                assertEquals(TlsConfig(verify = false), col.state.value.draft.tls)
                col.update { it.copy(tls = null) }
                assertTrue(col.save())
                assertFalse(Files.readString(oc.root.resolve("lighthouse.yaml")).contains("tls"))
            }
        }
    }

    @Test
    fun realBackendStoresCertificatesForTheAppAndInsideTheCollection() {
        withTlsHome { home ->
            controller(tempDir(), backend = null).use { c ->
                val backend = c.tls.backend
                assertTrue(backend is CoreTlsBackend)
                val oc = c.workspace.createCollection(tempDir("lh-tls-col-").resolve("c"), "Demo")
                val tab = c.newRequest(oc.root, Request(name = "Ping", http = HttpSpec(method = "GET", url = "https://api.internal.acme.test:8443/")))
                val card = c.tls.failureCard(TlsFixtures.failure(), tab) { }

                // "For this collection": a PEM under certs/, listed with a relative path in lighthouse.yaml
                val col = TlsTarget.Collection(oc.root)
                assertTrue(card.trust(TlsFailureCardModel.Which.LEAF, col, resend = false).ok)
                val listed = backend.scopeConfig(col).trustedCerts
                assertEquals(1, listed.size); assertTrue(listed[0].startsWith("certs/") && listed[0].endsWith(".pem"), listed[0])
                assertTrue(Files.isRegularFile(oc.root.resolve(listed[0])))
                assertTrue(Files.readString(oc.root.resolve("lighthouse.yaml")).contains(listed[0]))
                assertEquals(TlsFixtures.leaf.sha256, c.tls.lists.describe(col).single().info?.sha256)
                assertEquals(listed, c.workspace.collection(oc.root)!!.loaded.config.tls?.trustedCerts, "the open collection was reloaded")
                assertEquals(listed, c.tls.effective(tab).certs.map { it.first })
                assertTrue(card.trust(TlsFailureCardModel.Which.LEAF, col, resend = false).ok, "trusting twice is harmless")
                assertEquals(1, backend.scopeConfig(col).trustedCerts.size)

                // "For this app": under the user's Lighthouse folder
                assertTrue(card.trust(TlsFailureCardModel.Which.ISSUER, TlsTarget.App, resend = false).ok)
                val appListed = backend.appConfig().trustedCerts.single()
                assertTrue(Files.isRegularFile(home.resolve(appListed)), appListed)
                val prefs = SecurityPrefsModel(backend)
                assertEquals(TlsFixtures.ca.subject, prefs.state.value.certs.single().info?.subject)

                // a certificate file picked by the user (DER here) becomes a PEM in the app's certs folder
                val der = tempDir("lh-tls-files-").resolve("leaf.der").also { Files.write(it, lh.tls.CertUtil.parsePem(TlsFixtures.LEAF_PEM).first().encoded) }
                assertEquals(1, prefs.addFiles(listOf(der)))
                assertEquals(setOf(TlsFixtures.ca.sha256, TlsFixtures.leaf.sha256), prefs.state.value.certs.mapNotNull { it.info?.sha256 }.toSet())
                assertEquals(0, prefs.addFiles(listOf(home.resolve("settings.yaml").also { Files.writeString(it, "theme: dark\n") })))
                assertNotNull(prefs.state.value.message)

                // remove: unlisted, and the stored file is gone
                prefs.remove(appListed)
                assertFalse(Files.exists(home.resolve(appListed)))
                assertEquals(1, backend.appConfig().trustedCerts.size)
                c.tls.lists.remove(col, listed[0])
                assertTrue(backend.scopeConfig(col).trustedCerts.isEmpty())
                assertFalse(Files.exists(oc.root.resolve(listed[0])))

                // trust everything for the collection goes into lighthouse.yaml and reaches the request
                card.allowEverything(TlsFailureCardModel.Scope.COLLECTION, resend = false)
                assertTrue(Files.readString(oc.root.resolve("lighthouse.yaml")).contains("verify: false"))
                assertTrue(c.tls.effective(tab).insecure)
            }
        }
    }
}

/** Points the user's TLS settings (`tls.yaml`, `certs/`) at a temp folder for the duration of [block]. */
internal fun withTlsHome(block: (Path) -> Unit) {
    val home = tempDir("lh-tls-home-")
    val old = System.getProperty("lh.tls.config")
    System.setProperty("lh.tls.config", home.resolve("tls.yaml").toString())
    try { block(home) } finally { if (old == null) System.clearProperty("lh.tls.config") else System.setProperty("lh.tls.config", old) }
}
