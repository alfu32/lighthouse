package lh.app

import lh.app.ui.CodeFonts
import lh.app.ui.EditorFontPanel
import lh.app.ui.Themes
import lh.app.vm.ThemeMode
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.awt.GraphicsEnvironment
import javax.swing.JFrame
import javax.swing.JPanel
import javax.swing.JTextArea
import javax.swing.SwingUtilities
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Opt-in Swing test (`xvfb-run ./gradlew :app-desktop:guiTest`): the font settings change open editors and text areas live. */
class EditorFontGuiTest {
    private fun edt(block: () -> Unit) { SwingUtilities.invokeAndWait(block) }
    private fun gui() = assumeTrue(System.getProperty("lh.gui.test") == "true" && !GraphicsEnvironment.isHeadless(), "needs a display and -Dlh.gui.test=true")
    private fun <T> eventually(what: String, probe: () -> T?): T {
        val end = System.nanoTime() + 20_000_000_000L
        while (System.nanoTime() < end) { var v: T? = null; edt { v = probe() }; if (v != null) return v!!; Thread.sleep(25) }
        error("timed out waiting for $what")
    }

    @AfterTest fun reset() { edt { Themes.setFontFamily(null); Themes.setFontSize(Themes.DEFAULT_FONT_SIZE) } }

    @Test
    fun changingFamilyAndSizeInSettingsUpdatesOpenEditorsAndTextAreasWithoutRestart() {
        gui()
        val home = tempDir(); System.setProperty("lh.home", home.toString())
        val controller = newController(home)
        lateinit var editor: lh.editor.CodeEditor
        lateinit var area: JTextArea
        lateinit var panel: EditorFontPanel
        lateinit var frame: JFrame
        edt {
            Themes.apply(ThemeMode.LIGHT)
            editor = Themes.newEditor("json"); editor.setText("{ \"a\": 1 }")
            area = JTextArea("log line").apply { font = Themes.monospace(12) }
            panel = EditorFontPanel(controller)
            frame = JFrame().apply { contentPane = JPanel(java.awt.BorderLayout()).also { it.add(editor, java.awt.BorderLayout.CENTER); it.add(area, java.awt.BorderLayout.SOUTH); it.add(panel, java.awt.BorderLayout.NORTH) }; setSize(900, 500); isVisible = true }
        }
        try {
            assertEquals("JetBrains Mono", editor.codeFont.family)
            assertEquals("JetBrains Mono", area.font.family)
            val families = eventually("the installed monospaced families") {
                if (panel.family.getClientProperty("families-loaded") == true) (0 until panel.family.itemCount).map { panel.family.getItemAt(it) } else null
            }
            assertEquals("JetBrains Mono", families.first(), "the bundled font comes first")
            val other = families.firstOrNull { it != "JetBrains Mono" }
            assumeTrue(other != null, "no other monospaced family installed on this machine")

            edt { panel.family.selectedItem = other }
            eventually("the editor to switch to $other") { editor.codeFont.family.takeIf { it == other } }
            assertEquals(other, area.font.family, "text areas follow too")
            assertEquals(12, area.font.size, "a text area keeps its own size")
            assertEquals(other, panel.preview.font.family)
            assertEquals(other, controller.settings.value.editorFontFamily, "saved in the settings")

            edt { panel.size.value = 18 }
            eventually("the editor to switch to size 18") { editor.codeFont.takeIf { it.size == 18 } }
            assertEquals(other, editor.codeFont.family)
            assertEquals(18, controller.settings.value.editorFontSize)

            edt { panel.family.selectedItem = "JetBrains Mono" }
            eventually("the editor back on the bundled font") { editor.codeFont.family.takeIf { it == "JetBrains Mono" } }
            assertEquals("JetBrains Mono", area.font.family)

            // zoom keeps working on top of the chosen family
            edt { editor.onZoomRequested?.invoke(1) }
            eventually("zoom to 19") { editor.codeFont.takeIf { it.size == 19 } }
            assertTrue(CodeFonts.family == "JetBrains Mono")
        } finally {
            edt { frame.dispose() }
        }
    }
}
