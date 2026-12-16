package lh.app

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import lh.app.ui.FileDialogs
import lh.app.ui.MainFrame
import lh.app.ui.PreferencesDialog
import lh.app.ui.ScopeSettingsPanel
import lh.app.ui.Themes
import lh.app.ui.TlsBadge
import lh.app.ui.TlsFailureCard
import lh.app.ui.TlsRequestPanel
import lh.app.ui.TlsUi
import lh.app.vm.AppController
import lh.app.vm.HistoryStore
import lh.app.vm.ResponseState
import lh.app.vm.SettingsStore
import lh.app.vm.ThemeMode
import lh.app.vm.TlsFailureCardModel
import lh.app.vm.TlsTarget
import lh.model.HttpSpec
import lh.model.Request
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.awt.Component
import java.awt.Container
import java.awt.GraphicsEnvironment
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JLabel
import javax.swing.JTabbedPane
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Opt-in Swing tests (`./gradlew :app-desktop:guiTest` under xvfb-run) of the TLS screens, against the real trust files in temp folders. */
class TlsGuiTest {
    @kotlin.test.AfterTest fun resetFileDialogs() { FileDialogs.backend = null }

    private fun all(c: Component): Sequence<Component> =
        sequenceOf(c) + ((c as? Container)?.components?.asSequence()?.flatMap { all(it) } ?: emptySequence())

    private fun edt(block: () -> Unit) { SwingUtilities.invokeAndWait(block) }
    private fun gui() = assumeTrue(System.getProperty("lh.gui.test") == "true" && !GraphicsEnvironment.isHeadless(), "needs a display and -Dlh.gui.test=true")

    /** Waits (pumping the event queue, no fixed sleep) until [cond] holds on the EDT. */
    private var debug: (() -> String)? = null
    private fun await(what: String, timeoutMs: Long = 15_000, cond: () -> Boolean) {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (true) {
            var ok = false
            edt { ok = cond() }
            if (ok) return
            if (System.nanoTime() > end) throw AssertionError("timed out waiting for: $what" + (debug?.invoke()?.let { " [$it]" } ?: ""))
            Thread.sleep(25)
        }
    }

    private fun controller(home: Path, engine: lh.exec.ProtocolEngine) = AppController(
        settingsStore = SettingsStore(home.resolve("settings.yaml")), history = HistoryStore(home.resolve("history.json")), engine = engine,
        cipher = null, recentsFile = home.resolve("recent.json"), oauthStore = lh.auth.InMemoryTokenStore(), browser = lh.auth.NoBrowserLauncher,
    )

    private fun withFrame(engine: lh.exec.ProtocolEngine = FakeEngine(), block: (AppController, MainFrame, Path) -> Unit) {
        gui()
        withTlsHome { tlsHome ->
            val home = tempDir(); System.setProperty("lh.home", home.toString())
            val c = controller(home, engine)
            lateinit var frame: MainFrame
            edt { Themes.apply(ThemeMode.LIGHT); frame = MainFrame(c); frame.setSize(1300, 820); frame.isVisible = true }
            try { block(c, frame, tlsHome) } finally { edt { frame.dispose() }; c.close() }
        }
    }

    private fun badge(frame: MainFrame) = all(frame.contentPane).filterIsInstance<TlsBadge>().single()

    @Test
    fun aTrustFailureShowsTheCardAndTrustingTheCertificateSendsAgain() {
        val engine = TlsFailingEngine()
        withFrame(engine) { c, frame, tlsHome ->
            val oc = c.workspace.createCollection(tempDir("col-").resolve("c"), "Internal API")
            val item = c.workspace.repo.createRequest(oc.root, "", Request(name = "Ping", http = HttpSpec(method = "GET", url = "https://api.internal.acme.test:8443/ping")))
            c.workspace.reload(oc.root)
            lateinit var tab: lh.app.vm.RequestTabModel
            edt { tab = c.openRequest(oc.root, item.path, preview = false)!! }
            c.send(tab)
            runBlocking { withTimeout(15_000) { tab.response.first { it is ResponseState.Failed } } }
            await("the trust card") { all(frame.contentPane).filterIsInstance<TlsFailureCard>().any { it.isShowing } }
            val card = all(frame.contentPane).filterIsInstance<TlsFailureCard>().single()

            edt {
                val labels = all(card).filterIsInstance<JLabel>().map { it.text.orEmpty() }.toList()
                assertTrue(labels.any { it.contains("api.internal.acme.test:8443") && it.contains("not trusted") }, labels.toString())
                assertTrue(labels.any { it.contains("authority this computer does not trust") }, "the reason in plain words")
                assertTrue(card.chainArea.text.contains("Acme Internal CA") && card.chainArea.text.contains(TlsFixtures.leaf.sha256), card.chainArea.text)
                assertEquals("Trust this certificate", card.trustButton.text)
                assertEquals(2, card.whichBox.itemCount, "the server's certificate or its issuing authority")
                assertTrue(card.whichBox.getItemAt(0).contains("api.internal.acme.test") && card.whichBox.getItemAt(1).contains("Acme Internal CA"))
                assertTrue(card.appRadio.isSelected, "'For this app' is the default")
                assertEquals("For this app", card.appRadio.text); assertEquals("For this collection", card.collectionRadio.text)
                assertTrue(card.collectionRadio.isEnabled)
                assertEquals(listOf("Trust everything for this request", "Trust everything for this collection", "Trust everything for this app"),
                    card.allowMenu().components.filterIsInstance<javax.swing.JMenuItem>().map { it.text })
                assertEquals("Add certificate file…", card.addFileButton.text); assertEquals("Cancel", card.cancelButton.text)
                assertFalse(badge(frame).isVisible)
                card.collectionRadio.doClick()
                card.trustButton.doClick()
            }
            runBlocking { withTimeout(15_000) { tab.response.first { it is ResponseState.Done } } }
            debug = { tab.response.value.javaClass.simpleName + " " + generateSequence(card as Component) { it.parent }.take(5).joinToString("/") { it.javaClass.simpleName + ":" + it.isVisible } }
            await("the response replaces the card") { all(frame.contentPane).filterIsInstance<TlsFailureCard>().none { it.isShowing } }
            assertEquals(2, engine.sent.get(), "sent again by itself")
            val listed = c.tls.backend.scopeConfig(TlsTarget.Collection(oc.root)).trustedCerts.single()
            assertTrue(listed.startsWith("certs/"), listed)
            assertTrue(Files.isRegularFile(oc.root.resolve(listed)), "a PEM file inside the collection")
            assertTrue(Files.readString(oc.root.resolve("lighthouse.yaml")).contains(listed))
            assertFalse(Files.exists(tlsHome.resolve("tls.yaml")), "the app settings were not touched")
        }
    }

    @Test
    fun cancelFallsBackToThePlainErrorAndTrustEverythingForTheRequestShowsTheBadge() {
        val engine = TlsFailingEngine(failures = 2)
        withFrame(engine) { c, frame, _ ->
            lateinit var tab: lh.app.vm.RequestTabModel
            edt { tab = c.newRequest(null, Request(name = "Scratch", http = HttpSpec(method = "GET", url = "https://api.internal.acme.test:8443/"))) }
            c.send(tab)
            await("the trust card") { all(frame.contentPane).filterIsInstance<TlsFailureCard>().any { it.isShowing } }
            var card = all(frame.contentPane).filterIsInstance<TlsFailureCard>().single()
            edt {
                assertFalse(card.collectionRadio.isEnabled, "an unsaved request has no collection")
                card.cancelButton.doClick()
            }
            await("the plain error") { all(frame.contentPane).filterIsInstance<TlsFailureCard>().none { it.isShowing } }
            assertTrue(tab.response.value is ResponseState.Failed)

            // sending again fails again and brings the card back; this time skip the checks for this request only
            c.send(tab)
            await("the trust card again") { all(frame.contentPane).filterIsInstance<TlsFailureCard>().any { it.isShowing } }
            card = all(frame.contentPane).filterIsInstance<TlsFailureCard>().single { it.isShowing }
            var asked = ""
            edt { card.confirm = { _, what -> asked = what; true }; card.allowEverything(TlsFailureCardModel.Scope.REQUEST) }
            runBlocking { withTimeout(15_000) { tab.response.first { it is ResponseState.Done } } }
            assertEquals("this request", asked)
            assertEquals(false, tab.draft.http!!.options.tls?.verify)
            await("the status-bar badge") { badge(frame).isVisible }
            edt {
                assertEquals("TLS verification OFF", badge(frame).text)
                val panel = all(frame.contentPane).filterIsInstance<TlsRequestPanel>().single()
                assertTrue(panel.allowAllRadio.isSelected)
                val tabs = panel.parent as JTabbedPane
                assertNotNull(tabs.getIconAt(tabs.indexOfComponent(panel)), "the request's TLS tab carries the open padlock")
                assertTrue(panel.effectiveLabel.text.contains("allow everything") && panel.effectiveLabel.text.contains("from request"), panel.effectiveLabel.text)
                panel.inheritRadio.doClick()
            }
            await("the badge goes away") { !badge(frame).isVisible }
            assertEquals(null, tab.draft.http!!.options.tls)
        }
    }

    @Test
    fun securityPreferencesTurnChecksOffOnlyAfterConfirmationAndManageTheList() {
        withFrame { c, frame, tlsHome ->
            lateinit var tab: lh.app.vm.RequestTabModel
            edt { tab = c.newRequest(null, Request(name = "Scratch", http = HttpSpec(method = "GET", url = "https://x.test/"))) }
            lateinit var dialog: PreferencesDialog
            edt { dialog = frame.openPreferences() }
            try {
                val p = dialog.security
                await("preferences") { p.isShowing }
                edt {
                    assertEquals("Security", dialog.tabs.getTitleAt(0))
                    assertTrue(all(p).filterIsInstance<JLabel>().any { it.text == "Certificate handling" })
                    assertTrue(all(p).filterIsInstance<JLabel>().any { it.text == "Trusted certificates" })
                    assertEquals("Use the certificate store + my trusted certificates", p.verifyRadio.text)
                    assertEquals("Trust everything (not recommended)", p.allowAllRadio.text)
                    assertTrue(p.verifyRadio.isSelected); assertTrue(p.systemStoreCheck.isSelected && p.systemStoreCheck.isEnabled)
                    var asked = 0
                    p.confirm = { asked++; false }
                    p.allowAllRadio.doClick()
                    assertEquals(1, asked)
                    assertTrue(p.verifyRadio.isSelected, "declined: the choice snaps back")
                }
                assertFalse(Files.exists(tlsHome.resolve("tls.yaml")))
                edt { p.confirm = { true }; p.allowAllRadio.doClick() }
                assertTrue(Files.readString(tlsHome.resolve("tls.yaml")).contains("verify: false"))
                await("the badge") { badge(frame).isVisible && !p.systemStoreCheck.isEnabled }
                assertTrue(c.tls.effective(tab).insecure)
                edt { p.verifyRadio.doClick() }
                await("the badge goes away") { !badge(frame).isVisible }
                edt { p.systemStoreCheck.doClick() }
                assertTrue(Files.readString(tlsHome.resolve("tls.yaml")).contains("useSystemStore: false"))

                // the one list: add a file, look at it, remove it
                val pem = tempDir("certs-").resolve("acme-ca.pem").also { Files.writeString(it, TlsFixtures.CA_PEM) }
                edt { FileDialogs.backend = StubFileDialogs { listOf(pem) }; p.certs.addButton.doClick() }
                await("the certificate row") { p.certs.table.rowCount == 1 }
                edt {
                    val t = p.certs.table
                    assertEquals(listOf("Subject", "Issuer", "Valid", "SHA-256", "Location"), (0 until t.columnCount).map { t.getColumnName(it) })
                    assertTrue(t.getValueAt(0, 0).toString().contains("Acme Internal CA"))
                    assertEquals("(self-signed)", t.getValueAt(0, 1))
                    assertEquals(TlsFixtures.ca.sha256, t.getValueAt(0, 3))
                    assertTrue(t.getValueAt(0, 4).toString().startsWith("certs/"))
                    assertFalse(p.certs.removeButton.isEnabled, "nothing selected yet")
                    t.setRowSelectionInterval(0, 0)
                    assertTrue(p.certs.removeButton.isEnabled && p.certs.detailsButton.isEnabled)
                    assertTrue(TlsUi.details(p.certs.selected()!!).contains(TlsFixtures.ca.sha256))
                }
                val stored = tlsHome.resolve(c.tls.backend.appConfig().trustedCerts.single())
                assertTrue(Files.isRegularFile(stored))
                edt { p.certs.removeButton.doClick() }
                await("the list is empty again") { p.certs.table.rowCount == 0 }
                assertTrue(c.tls.backend.appConfig().trustedCerts.isEmpty()); assertFalse(Files.exists(stored))
            } finally { edt { dialog.dispose() } }
        }
    }

    @Test
    fun collectionSettingsHaveATlsTabThatSavesIntoTheCollection() {
        withFrame { c, frame, _ ->
            val (root, requestPath) = buildInheritanceDemo(c, tempDir("col-").resolve("c"))
            edt { c.openRequest(root, requestPath, preview = false); c.scopeTabs.open(root, "") }
            await("the settings tab") { all(frame.contentPane).filterIsInstance<ScopeSettingsPanel>().any { it.isShowing } }
            val panel = all(frame.contentPane).filterIsInstance<ScopeSettingsPanel>().single()
            val pem = tempDir("certs-").resolve("acme-ca.crt").also { Files.writeString(it, TlsFixtures.CA_PEM) }
            edt {
                val i = (0 until panel.tabs.tabCount).first { panel.tabs.getTitleAt(it).startsWith("TLS") }
                assertEquals("TLS", panel.tabs.getTitleAt(i))
                panel.tabs.selectedIndex = i
                val e = panel.tls
                assertEquals(listOf("Inherit", "Use the certificate store + my trusted certificates", "Trust everything (not recommended)"), listOf(e.inheritRadio, e.verifyRadio, e.allowAllRadio).map { it.text })
                assertTrue(e.inheritRadio.isSelected); assertFalse(e.systemStoreCheck.isEnabled)
                assertEquals("Effective: verify certificates · OS store on · no extra certificates", e.effectiveLabel.text)
                FileDialogs.backend = StubFileDialogs { listOf(pem) }; e.certs.addButton.doClick()
                assertEquals(1, e.certs.table.rowCount)
                assertEquals(pem.toAbsolutePath().normalize().toString(), e.certs.table.getValueAt(0, 4), "listed by its path until Save")
                assertFalse(Files.exists(root.resolve("certs")), "the file is not copied into the collection before Save")
                assertTrue(panel.model.dirty, "part of the tab's draft")
                assertEquals("TLS ●", panel.tabs.getTitleAt(i))
                e.confirm = { true }; e.allowAllRadio.doClick()
                assertEquals("Effective: allow everything, certificates are not checked — from collection", e.effectiveLabel.text)
                e.verifyRadio.doClick()
                assertTrue(e.systemStoreCheck.isEnabled)
                e.systemStoreCheck.doClick()
                assertEquals("Effective: verify certificates · OS store off · 1 extra certificate — from collection", e.effectiveLabel.text)
                assertFalse(Files.readString(root.resolve("lighthouse.yaml")).contains("tls"), "nothing is written before Save")
                assertTrue(panel.save())
            }
            val yaml = Files.readString(root.resolve("lighthouse.yaml"))
            assertTrue(yaml.contains("verify: true") && yaml.contains("useSystemStore: false") && yaml.contains("certs/acme-internal-ca-"), yaml)
            await("saved") { !panel.model.dirty }
            assertTrue(Files.isRegularFile(root.resolve("certs/acme-internal-ca-${TlsFixtures.ca.sha256.replace(":", "").lowercase().take(8)}.pem")), "copied by Save")
            // the request below inherits it: its TLS tab says where the policy comes from
            edt {
                val rp = all(frame.contentPane).filterIsInstance<TlsRequestPanel>().single()
                assertTrue(rp.inheritRadio.isSelected)
                assertEquals("Effective: verify certificates · OS store off · 1 extra certificate — from collection", rp.effectiveLabel.text)
            }
            // revert after an edit restores the saved layer
            edt { panel.tls.inheritRadio.doClick(); assertTrue(panel.model.dirty); panel.revertButton.doClick() }
            await("reverted") { !panel.model.dirty && panel.tls.verifyRadio.isSelected }
        }
    }

    @Test
    fun aWebSocketSessionThatFailsOnTrustShowsTheCardAndTrustingItConnectsAgain() {
        val material = lh.mock.MockTls.selfSigned(listOf("127.0.0.1", "localhost"))
        val server = lh.mock.RawHttpServer("127.0.0.1", 0, lh.mock.WireHandler { lh.mock.WireReply.Response(404, emptyList(), ByteArray(0)) }, tls = material.context).also { it.start() }
        try {
            withFrame(lh.http.HttpEngine()) { c, frame, _ ->
                val oc = c.workspace.createCollection(tempDir("col-").resolve("c"), "Sockets")
                val item = c.workspace.repo.createRequest(oc.root, "", lh.app.proto.Protocols.blank("websocket", "Live").copy(websocket = lh.model.WebSocketSpec(url = "wss://127.0.0.1:${server.port}/")))
                c.workspace.reload(oc.root)
                lateinit var tab: lh.app.vm.RequestTabModel
                edt { tab = c.openRequest(oc.root, item.path, preview = false)!! }
                await("the websocket editor") { all(frame.contentPane).filterIsInstance<lh.app.proto.WsPanel>().any { it.isShowing } }
                val panel = all(frame.contentPane).filterIsInstance<lh.app.proto.WsPanel>().single()
                assertTrue(all(panel).filterIsInstance<TlsRequestPanel>().any(), "the WebSocket editor has the TLS tab")
                edt { panel.model.connect() }
                await("the trust card in the websocket editor") { panel.tlsHost.card?.isShowing == true }
                val card = panel.tlsHost.card!!
                edt {
                    assertTrue(all(card).filterIsInstance<JLabel>().any { it.text.orEmpty().contains("127.0.0.1:${server.port}") && it.text.orEmpty().contains("not trusted") })
                    assertEquals("Trust this certificate", card.trustButton.text)
                    card.trustButton.doClick()   // "for this app", then the editor connects again by itself
                }
                await("the card goes away once the certificate is trusted") { panel.tlsHost.card == null && !panel.tlsHost.isVisible }
                await("a plain (non-trust) outcome of the second connect") { panel.model.tlsFailure.value == null && panel.model.state.value is lh.ws.WsState.Failed }
            }
        } finally { server.close() }
    }
}
