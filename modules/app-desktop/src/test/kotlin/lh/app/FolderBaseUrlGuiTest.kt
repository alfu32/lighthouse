package lh.app

import lh.app.ui.MainFrame
import lh.app.ui.ScopeSettingsPanel
import lh.app.ui.Themes
import lh.app.vm.ThemeMode
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.awt.Component
import java.awt.Container
import java.awt.GraphicsEnvironment
import java.nio.file.Files
import javax.swing.JLabel
import javax.swing.JTabbedPane
import javax.swing.JTextField
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Opt-in Swing test (`xvfb-run ./gradlew :app-desktop:guiTest`): the base URL / URL fragment field in the header of a settings tab. */
class FolderBaseUrlGuiTest {
    private fun all(c: Component): Sequence<Component> =
        sequenceOf(c) + ((c as? Container)?.components?.asSequence()?.flatMap { all(it) } ?: emptySequence())

    private fun edt(block: () -> Unit) { SwingUtilities.invokeAndWait(block) }
    private fun <T> edtGet(block: () -> T): T { var r: Any? = null; SwingUtilities.invokeAndWait { r = block() }; @Suppress("UNCHECKED_CAST") return r as T }

    private fun await(what: String, timeoutMs: Long = 8000, cond: () -> Boolean) {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < end) {
            if (edtGet { runCatching(cond).getOrDefault(false) }) return
            Thread.sleep(20)
        }
        error("timed out waiting for: $what")
    }

    private fun field(p: ScopeSettingsPanel) = all(p).filterIsInstance<JTextField>().first { it.name == "scope-base-url" }
    private fun effective(p: ScopeSettingsPanel) = all(p).filterIsInstance<JLabel>().first { it.name == "scope-effective-base" }

    @Test
    fun folderFragmentIsEditedInTheHeaderAndSavedToFolderYaml() {
        assumeTrue(System.getProperty("lh.gui.test") == "true" && !GraphicsEnvironment.isHeadless(), "needs a display and -Dlh.gui.test=true")
        val home = tempDir(); System.setProperty("lh.home", home.toString())
        val c = newController(home)
        val (root, requestPath) = buildInheritanceDemo(c, tempDir("col-").resolve("c"))
        c.workspace.repo.saveConfig(root, c.workspace.collection(root)!!.loaded.config.copy(baseUrl = "https://api.example.com/v1/"))
        c.workspace.reload(root)
        lateinit var frame: MainFrame
        edt { Themes.apply(ThemeMode.LIGHT); frame = MainFrame(c); frame.setSize(1300, 800); frame.isVisible = true }
        try {
            val strip = all(frame.contentPane).filterIsInstance<JTabbedPane>().first { it.name == "editor-tabs" }
            edt { c.scopeTabs.open(root, "orders") }
            await("folder settings tab") { strip.selectedComponent is ScopeSettingsPanel }
            val folder = edtGet { strip.selectedComponent as ScopeSettingsPanel }

            // always visible: no "General" sub-tab, the field sits in the header
            assertTrue(edtGet { (0 until folder.tabs.tabCount).none { folder.tabs.getTitleAt(it) == "General" } })
            assertTrue(edtGet { field(folder).isShowing }, "the fragment field is visible without opening a sub-tab")
            assertTrue(edtGet { all(folder).filterIsInstance<JLabel>().any { it.text == "URL fragment" } })
            await("effective line shows the collection base") { effective(folder).text == "Effective: https://api.example.com/v1/" }

            edt { field(folder).text = "/v2/orders" }
            await("effective line follows typing") { effective(folder).text == "Effective: https://api.example.com/v1/v2/orders" }
            assertTrue(edtGet { folder.model.dirty && folder.saveButton.isEnabled })

            edt { folder.saveButton.doClick() }
            await("saved") { !folder.model.dirty }
            val yaml = Files.readString(root.resolve("orders/_folder.yaml"))
            assertTrue("baseUrl: /v2/orders" in yaml, yaml)
            assertEquals("/v2/orders", c.workspace.repo.loadFolderMeta(root, "orders").baseUrl)
            // other folder content survived the save
            assertTrue("X-Team" in yaml, yaml)

            // revert drops an unsaved edit
            edt { field(folder).text = "/v3" }
            await("dirty again") { folder.model.dirty }
            edt { folder.revertButton.doClick() }
            await("reverted") { field(folder).text == "/v2/orders" && !folder.model.dirty }

            // the nested folder sees the parent's fragment in its effective base
            edt { c.scopeTabs.open(root, "orders/admin") }
            await("admin tab") { (strip.selectedComponent as? ScopeSettingsPanel)?.model?.folderPath == "orders/admin" }
            val admin = edtGet { strip.selectedComponent as ScopeSettingsPanel }
            edt { field(admin).text = "adm" }
            await("nested effective") { effective(admin).text == "Effective: https://api.example.com/v1/v2/orders/adm" }

            // the collection tab has the same header field, labelled Base URL
            edt { c.scopeTabs.open(root) }
            await("collection tab") { (strip.selectedComponent as? ScopeSettingsPanel)?.model?.isCollection == true }
            val col = edtGet { strip.selectedComponent as ScopeSettingsPanel }
            assertTrue(edtGet { all(col).filterIsInstance<JLabel>().any { it.text == "Base URL" } && field(col).isShowing })
            assertFalse(edtGet { (0 until col.tabs.tabCount).any { col.tabs.getTitleAt(it) == "General" } })
            await("collection effective") { effective(col).text == "Effective: https://api.example.com/v1/" }

            // (the admin fragment above is unsaved) the request editor shows the URL that will be called when the typed one is relative
            edt { c.openRequest(root, requestPath, preview = false) }
            await("request full url") { all(frame.contentPane).filterIsInstance<JLabel>().any { it.name == "request-full-url" && it.isShowing && it.text == "Full URL: https://api.example.com/v1/v2/orders/orders" } }
        } finally { edt { frame.dispose() } }
    }
}
