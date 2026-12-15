package lh.app

import lh.app.gen.GenerateCodeDialog
import lh.app.ui.MockPanel
import lh.app.ui.Themes
import lh.model.HttpSpec
import lh.model.Request
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.awt.GraphicsEnvironment
import javax.swing.JTabbedPane
import javax.swing.SwingUtilities
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Swing wiring of "Generate code…" and the Mock IdP section. Needs a display: `xvfb-run ./gradlew :app-desktop:guiTest`. */
class GenAndIdpGuiTest {
    private fun gui() = assumeTrue(System.getProperty("lh.gui.test") == "true" && !GraphicsEnvironment.isHeadless(), "needs a display and -Dlh.gui.test=true")
    private fun edt(block: () -> Unit) = SwingUtilities.invokeAndWait(block)

    @Test fun dialogPreviewsSnippetsAndGeneratesAProject() {
        gui()
        val c = newController(tempDir())
        val root = tempDir("gui-gen-")
        c.workspace.createCollection(root, "Gui")
        val item = c.workspace.createRequest(root, "", "Ping", "GET", "https://api.test/ping")
        val tab = c.openRequest(root, item.path, preview = false)!!
        val out = tempDir("gui-out-")
        edt {
            Themes.apply(c.theme())
            val d = GenerateCodeDialog(null, c, tab, root)
            try {
                assertEquals(2, d.tabs.tabCount)
                assertTrue("https://api.test/ping" in d.preview.editor.getText(), d.preview.editor.getText())
                val first = d.preview.editor.getText()
                d.targetBox.selectedIndex = (0 until d.targetBox.itemCount).first { d.targetBox.getItemAt(it).id == "python-requests" }
                assertTrue("requests" in d.preview.editor.getText() && d.preview.editor.getText() != first)
                assertTrue(d.copyButton.isEnabled)

                d.generate()
                assertEquals("Choose an output folder.", d.summary.text)
                d.kindBox.selectedItem = "server"
                d.projectTargetBox.selectedItem = "fastapi"
                d.outField.text = out.toString()
                d.optionsField.text = "broken"
                d.generate()
                assertTrue("not key=value" in d.summary.text, d.summary.text)
                d.optionsField.text = ""
                d.generate()
                assertTrue("server/fastapi" in d.summary.text && "file(s) written" in d.summary.text, d.summary.text)
                assertTrue(out.resolve("app/main.py").readText().isNotEmpty())
                d.definitionButton.doClick()
                assertTrue("name: Gui" in d.summary.text, d.summary.text)
            } finally { d.dispose() }
        }
        c.close()
    }

    @Test fun mocksViewHasAnIdpSectionThatStartsAndStops() {
        gui()
        val c = newController(tempDir())
        edt {
            Themes.apply(c.theme())
            val panel = MockPanel(c)
            try {
                val tabs = panel.components.filterIsInstance<JTabbedPane>().single()
                assertEquals(listOf("Mock servers", "Mock IdP"), (0 until tabs.tabCount).map(tabs::getTitleAt))
                val idp = panel.idpPanel
                assertTrue(idp.startBtn.isEnabled); assertFalse(idp.stopBtn.isEnabled)
                idp.portField.text = "abc"; idp.start()
                assertFalse(idp.model.running)
                idp.portField.text = "0"; idp.start()
                assertTrue(idp.model.running, idp.message.text)
            } finally { panel.dispose() }
            assertFalse(panel.idpPanel.model.running, "disposing the view stops the IdP")
        }
        c.close()
    }
}
