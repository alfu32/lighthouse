package lh.app

import lh.app.ui.InheritedHeadersPanel
import lh.app.ui.InheritedScriptsPanel
import lh.app.ui.InheritedVarsPanel
import lh.app.ui.RequestPanel
import lh.app.ui.KeyValueEditor
import lh.app.ui.MainFrame
import lh.app.ui.ScopeSettingsPanel
import lh.app.ui.Themes
import lh.app.vm.ThemeMode
import lh.model.KeyValue
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.awt.Component
import java.awt.Container
import java.awt.GraphicsEnvironment
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JTabbedPane
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Opt-in Swing test (`./gradlew :app-desktop:guiTest` under xvfb-run): the settings window and the inherited view in the request editor. */
class SettingsGuiTest {
    private fun all(c: Component): Sequence<Component> =
        sequenceOf(c) + ((c as? Container)?.components?.asSequence()?.flatMap { all(it) } ?: emptySequence())

    private fun edt(block: () -> Unit) { SwingUtilities.invokeAndWait(block) }
    private fun settle() { Thread.sleep(300); edt { } }
    private fun gui() = assumeTrue(System.getProperty("lh.gui.test") == "true" && !GraphicsEnvironment.isHeadless(), "needs a display and -Dlh.gui.test=true")

    private fun strip(frame: MainFrame) = all(frame.contentPane).filterIsInstance<JTabbedPane>().first { it.name == "editor-tabs" }
    private fun headerText(strip: JTabbedPane, i: Int) = all(strip.getTabComponentAt(i)).filterIsInstance<JLabel>().joinToString(" ") { it.text.orEmpty() }

    @Test
    fun settingsOpenAsATabNextToTheRequests() {
        gui()
        val home = tempDir(); System.setProperty("lh.home", home.toString())
        val controller = newController(home)
        val (root, requestPath) = buildInheritanceDemo(controller, tempDir("col-").resolve("c"))
        lateinit var frame: MainFrame
        edt { Themes.apply(ThemeMode.LIGHT); frame = MainFrame(controller); frame.setSize(1300, 800); frame.isVisible = true }
        try {
            settle()
            val strip = strip(frame)
            assertEquals(0, strip.tabCount)

            edt { controller.scopeTabs.open(root, "orders") }
            settle()
            assertEquals(1, strip.tabCount, "the folder settings are a tab, not a window")
            val panel = strip.selectedComponent as ScopeSettingsPanel
            assertEquals("orders", panel.model.folderPath)
            assertTrue(headerText(strip, 0).contains("Settings:") && headerText(strip, 0).contains("Orders"), headerText(strip, 0))
            assertTrue(all(strip.getTabComponentAt(0)).filterIsInstance<JLabel>().any { it.icon != null }, "a gear icon tells it from a request tab")

            edt { controller.scopeTabs.open(root, "orders") }
            settle()
            assertEquals(1, strip.tabCount, "asking again re-focuses the open tab")

            // a request tab joins the strip and takes focus; the settings tab comes back when asked, and clicking the request again brings it forward
            edt { controller.openRequest(root, requestPath, preview = false) }
            settle()
            assertEquals(2, strip.tabCount)
            assertTrue(strip.selectedComponent !is ScopeSettingsPanel)
            edt { controller.scopeTabs.open(root, "orders") }
            settle()
            assertTrue(strip.selectedComponent is ScopeSettingsPanel)
            edt { controller.openRequest(root, requestPath, preview = false) }
            settle()
            assertTrue(strip.selectedComponent !is ScopeSettingsPanel, "re-selecting the already-active request leaves the settings tab")

            // dirty marker, Ctrl+S (saveActive) and tabs titled by what they define
            edt { controller.scopeTabs.open(root, "orders") }
            settle()
            assertFalse(panel.model.dirty)
            panel.model.update { it.copy(headers = it.headers + KeyValue("X-New", "1")) }
            settle()
            val settingsIndex = (0 until strip.tabCount).first { strip.getComponentAt(it) === panel }
            assertTrue(headerText(strip, settingsIndex).contains("●"), "the tab shows it has unsaved changes")
            edt { frame.saveActive() }
            settle()
            assertFalse(panel.model.dirty)
            assertFalse(headerText(strip, settingsIndex).contains("●"))
            assertTrue(controller.workspace.repo.loadFolderMeta(root, "orders").headers.any { it.key == "X-New" })

            // the strip's own settings button opens the collection's tab
            val gear = all(strip.getClientProperty("JTabbedPane.trailingComponent") as Component).filterIsInstance<JButton>().first { it.name == "open-collection-settings" }
            edt { controller.workspace.setActive(root); gear.doClick() }
            settle()
            assertEquals(3, strip.tabCount)
            assertTrue((strip.selectedComponent as ScopeSettingsPanel).model.isCollection)

            // closing a clean settings tab through its × button
            val before = controller.scopeTabs.tabs.value.size
            val close = all(strip.getTabComponentAt(strip.selectedIndex)).filterIsInstance<JButton>().first { it.text == "×" }
            edt { close.doClick() }
            settle()
            assertEquals(before - 1, controller.scopeTabs.tabs.value.size)
            assertEquals(2, strip.tabCount)
        } finally { edt { frame.dispose() } }
    }

    @Test
    fun theHeadersEditorSwitchesBetweenTableAndText() {
        gui()
        val home = tempDir(); System.setProperty("lh.home", home.toString())
        lh.app.vm.KeyValueEditorPrefs.reset()
        val controller = newController(home)
        val (root, _) = buildInheritanceDemo(controller, tempDir("col-").resolve("c"))
        lateinit var frame: MainFrame
        edt { Themes.apply(ThemeMode.LIGHT); frame = MainFrame(controller); frame.setSize(1300, 800); frame.isVisible = true }
        try {
            settle()
            edt { controller.scopeTabs.open(root, "orders") }
            settle()
            val panel = strip(frame).selectedComponent as ScopeSettingsPanel
            val headers = all(panel).filterIsInstance<KeyValueEditor>().first { it.kind == lh.app.vm.KvKind.HEADERS }
            assertFalse(headers.textMode)
            val textButton = all(headers).filterIsInstance<javax.swing.JToggleButton>().first { it.name == "kv-text-button" }
            edt { textButton.doClick() }
            settle()
            assertTrue(headers.textMode)
            assertTrue(controller.settings.value.headersTextMode, "the choice is remembered per user")
            assertTrue(headers.textEditor.getText().contains("X-Team: orders"), headers.textEditor.getText())

            // typing a new line applies it to the model at once
            val typed = headers.textEditor.getText().trimEnd() + "\nX-From-Text: {{tenant}}\n"
            edt { headers.textEditor.setText(typed); headers.textEditor.onTextChanged!!.invoke(typed) }
            settle()
            assertTrue(panel.model.draft.headers.any { it.key == "X-From-Text" && it.value == "{{tenant}}" })
            assertTrue(panel.model.dirty)
        } finally { edt { frame.dispose() }; lh.app.vm.KeyValueEditorPrefs.reset() }
    }

    @Test
    fun requestEditorShowsInheritedHeadersBodyScriptsAndVariables() {
        gui()
        val home = tempDir(); System.setProperty("lh.home", home.toString())
        val controller = newController(home)
        val (root, path) = buildInheritanceDemo(controller, tempDir("col-").resolve("c"))
        edt { Themes.apply(ThemeMode.LIGHT) }
        val tab = controller.openRequest(root, path, preview = false)!!
        lateinit var frame: JFrame
        lateinit var panel: RequestPanel
        edt { panel = RequestPanel(controller, tab) { }; frame = JFrame().apply { contentPane.add(panel); setSize(1000, 800); isVisible = true } }
        try {
            settle()
            val headers = all(panel).filterIsInstance<InheritedHeadersPanel>().single { it.noun == "header" }
            val query = all(panel).filterIsInstance<InheritedHeadersPanel>().single { it.noun == "query parameter" }
            assertEquals(0, query.rowCount, "the demo defines no default query parameters")
            // Accept (collection), X-Team + X-Request-Source (orders); X-Legacy is removed by orders, X-Admin (admin) is removed by the request
            assertEquals(4, headers.rowCount)
            edt { headers.select("X-Team") }
            settle()
            assertEquals(Triple(true, true, false), headers.buttonStates(), "an active inherited header can be overridden or disabled")
            val override = all(headers).filterIsInstance<JButton>().first { it.text == "Override" }
            edt { override.doClick() }
            settle()
            assertTrue(tab.draft.http!!.headers.any { it.key == "X-Team" && it.value == "orders" && it.enabled })
            edt { headers.select("X-Team") }
            assertEquals(Triple(false, true, true), headers.buttonStates(), "an overridden header can be restored")
            edt { all(headers).filterIsInstance<JButton>().first { it.text == "Use inherited" }.doClick() }
            settle()
            assertTrue(tab.draft.http!!.headers.none { it.key == "X-Team" })

            edt { headers.select("X-Request-Source") }
            edt { all(headers).filterIsInstance<JButton>().first { it.text == "Disable" }.doClick() }
            settle()
            assertTrue(tab.draft.http!!.headers.any { it.key == "X-Request-Source" && !it.enabled })

            // body: the request opted in, so the admin folder's default body is shown read-only
            assertTrue(all(panel).filterIsInstance<JCheckBox>().first { it.text.startsWith("Inherit from") }.isSelected)
            edt { all(panel).filterIsInstance<JTabbedPane>().first { t -> (0 until t.tabCount).any { t.getTitleAt(it) == "Body" } }.let { t -> t.selectedIndex = (0 until t.tabCount).first { t.getTitleAt(it) == "Body" } } }
            settle()
            assertTrue(all(panel).filterIsInstance<JLabel>().any { it.isShowing && it.text?.contains("Inherited from folder orders/admin") == true })
            edt { all(panel).filterIsInstance<JCheckBox>().first { it.text.startsWith("Inherit from") }.doClick() }
            settle()
            assertFalse(tab.draft.http!!.inheritBody)
            assertFalse(all(panel).filterIsInstance<JLabel>().any { it.isShowing && it.text?.contains("Inherited from folder orders/admin") == true })

            // scripts and variables
            val scripts = all(panel).filterIsInstance<InheritedScriptsPanel>().single()
            assertEquals(3 + 1 + 2, scripts.entryCount, "pre: collection, orders, admin; post: the request's own slot; tests: admin, collection")
            val scriptTabs = all(panel).filterIsInstance<JTabbedPane>().first { t -> (0 until t.tabCount).any { t.getTitleAt(it).startsWith("Inherited") } }
            assertTrue((0 until scriptTabs.tabCount).any { scriptTabs.getTitleAt(it) == "Inherited (5)" })
            val vars = all(panel).filterIsInstance<InheritedVarsPanel>().single()
            assertEquals(4, vars.rowCount)
        } finally { edt { frame.dispose() } }
    }
}
