package lh.app

import lh.app.ui.InheritedHeadersPanel
import lh.app.ui.InheritedScriptsPanel
import lh.app.ui.InheritedVarsPanel
import lh.app.ui.RequestPanel
import lh.app.ui.ScopeSettingsDialog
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
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Opt-in Swing test (`./gradlew :app-desktop:guiTest` under xvfb-run): the settings window and the inherited view in the request editor. */
class SettingsGuiTest {
    private fun all(c: Component): Sequence<Component> =
        sequenceOf(c) + ((c as? Container)?.components?.asSequence()?.flatMap { all(it) } ?: emptySequence())

    private fun edt(block: () -> Unit) { SwingUtilities.invokeAndWait(block) }
    private fun settle() { Thread.sleep(300); edt { } }
    private fun gui() = assumeTrue(System.getProperty("lh.gui.test") == "true" && !GraphicsEnvironment.isHeadless(), "needs a display and -Dlh.gui.test=true")

    @Test
    fun settingsWindowEditsAndSavesAFolder() {
        gui()
        val home = tempDir(); System.setProperty("lh.home", home.toString())
        val controller = newController(home)
        val (root, _) = buildInheritanceDemo(controller, tempDir("col-").resolve("c"))
        edt { Themes.apply(ThemeMode.LIGHT) }
        lateinit var dialog: ScopeSettingsDialog
        edt { dialog = ScopeSettingsDialog.open(null, controller, root, "orders") }
        try {
            settle()
            assertSame(dialog, run { var d: ScopeSettingsDialog? = null; edt { d = ScopeSettingsDialog.open(null, controller, root, "orders") }; d }, "one window per folder")
            val tabs = all(dialog.contentPane).filterIsInstance<JTabbedPane>().first { t -> (0 until t.tabCount).any { t.getTitleAt(it).startsWith("Headers") } }
            assertEquals(listOf("Headers (3)", "Query", "Body", "Auth", "Scripts (1)", "Variables (2)", "Docs"), (0 until tabs.tabCount).map { tabs.getTitleAt(it) })
            val save = all(dialog.contentPane).filterIsInstance<JButton>().first { it.text == "Save" }
            assertFalse(save.isEnabled, "nothing to save yet")

            dialog.panel.model.update { it.copy(headers = it.headers + KeyValue("X-New", "1")) }
            settle()
            assertTrue(save.isEnabled)
            assertTrue(all(dialog.contentPane).filterIsInstance<JLabel>().any { it.text?.contains("unsaved") == true })
            assertEquals("Headers (4)", tabs.getTitleAt(0))
            edt { save.doClick() }
            settle()
            assertFalse(save.isEnabled)
            assertEquals(4, controller.workspace.repo.loadFolderMeta(root, "orders").headers.size)

            // body picker: "not set" (inherit) is distinct from an explicit None that stops inheritance
            val bodyBox = all(dialog.contentPane).filterIsInstance<javax.swing.JComboBox<*>>().first { it.getItemAt(0) == "Not set (inherit)" }
            assertEquals(0, bodyBox.selectedIndex)
            edt { bodyBox.selectedIndex = 1 }
            assertEquals(lh.model.Body.None, dialog.panel.model.draft.body)
            edt { bodyBox.selectedIndex = 2 }
            assertEquals(lh.model.Body.Text("application/json", ""), dialog.panel.model.draft.body)
            edt { bodyBox.selectedIndex = 0 }
            settle()
            assertEquals(null, dialog.panel.model.draft.body)

            val revert = all(dialog.contentPane).filterIsInstance<JButton>().first { it.text == "Revert" }
            dialog.panel.model.update { it.copy(headers = emptyList()) }
            settle()
            edt { revert.doClick() }
            settle()
            assertEquals(4, dialog.panel.model.draft.headers.size)
        } finally { edt { dialog.tryClose() } }
        assertTrue(ScopeSettingsDialog.openWindows().none { it === dialog })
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
