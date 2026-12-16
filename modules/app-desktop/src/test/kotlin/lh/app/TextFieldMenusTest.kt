package lh.app

import lh.app.ui.KeyboardShortcutsDialog
import lh.app.ui.TextFieldMenus
import lh.editor.EditorKeymap
import javax.swing.JMenuItem
import javax.swing.JPasswordField
import javax.swing.JTextArea
import javax.swing.JTextField
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The shared text-field menu (headless: only the menu model is built) and the Help > Keyboard shortcuts table. */
class TextFieldMenusTest {
    private fun names(c: javax.swing.text.JTextComponent) = TextFieldMenus.menuFor(c).components.filterIsInstance<JMenuItem>().map { it.text }

    @Test fun editableFieldsGetTheFullMenu() {
        assertEquals(listOf("Undo", "Redo", "Cut", "Copy", "Paste", "Delete", "Select All"), names(JTextField("abc")))
        assertEquals(listOf("Undo", "Redo", "Cut", "Copy", "Paste", "Delete", "Select All"), names(JTextArea("abc")))
    }

    @Test fun passwordFieldsOnlyPasteAndSelectAll() {
        assertEquals(listOf("Paste", "Select All"), names(JPasswordField("secret")))
    }

    @Test fun readOnlyComponentsOnlyCopyAndSelectAll() {
        val f = JTextField("abc").apply { isEditable = false }
        assertEquals(listOf("Copy", "Select All"), names(f))
    }

    @Test fun itemsFollowTheSelection() {
        val f = JTextField("abc")
        var m = TextFieldMenus.menuFor(f).components.filterIsInstance<JMenuItem>().associateBy { it.text }
        assertFalse(m.getValue("Cut").isEnabled); assertFalse(m.getValue("Copy").isEnabled); assertTrue(m.getValue("Select All").isEnabled)
        f.select(0, 2)
        m = TextFieldMenus.menuFor(f).components.filterIsInstance<JMenuItem>().associateBy { it.text }
        assertTrue(m.getValue("Cut").isEnabled); assertTrue(m.getValue("Copy").isEnabled); assertTrue(m.getValue("Delete").isEnabled)
        assertFalse(TextFieldMenus.menuFor(JTextField("")).components.filterIsInstance<JMenuItem>().first { it.text == "Select All" }.isEnabled)
    }

    @Test fun shortcutsTableComesFromTheKeymap() {
        val model = KeyboardShortcutsDialog.model()
        assertEquals(EditorKeymap.rows().size, model.rowCount)
        assertTrue((0 until model.rowCount).any { model.getValueAt(it, 1) == "Move to next word" && model.getValueAt(it, 2) == "Ctrl+Right" })
    }
}
