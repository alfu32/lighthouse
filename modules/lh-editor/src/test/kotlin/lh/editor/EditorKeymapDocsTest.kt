package lh.editor

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Keeps `docs/editor-keys.md` in sync with the keymap: regenerate with `./gradlew :lh-editor:generateEditorKeysDocs`. */
class EditorKeymapDocsTest {
    @Test fun keyReferenceIsUpToDate() {
        val file = Path.of(System.getProperty("lh.docs.editorKeys") ?: error("lh.docs.editorKeys not set"))
        assertTrue(Files.isRegularFile(file), "$file is missing; run ./gradlew :lh-editor:generateEditorKeysDocs")
        assertEquals(Files.readString(file).replace("\r\n", "\n"), EditorKeymap.renderMarkdown(), "docs/editor-keys.md is stale; run ./gradlew :lh-editor:generateEditorKeysDocs")
    }

    @Test fun noKeyIsBoundTwiceAndAppShortcutsStayFree() {
        EditorKeymap.bindings.size // the registry builds its index lazily and fails on a duplicate
        val e = newEditor("x")
        for (mac in listOf(false, true)) {
            e.macKeys = mac
            val ctrl = if (mac) "cmd" else "ctrl"
            // app-wide shortcuts must not be consumed by the editor so they keep working while it has focus
            val keys = listOf("$ctrl+S", "$ctrl+N", "$ctrl+O", "$ctrl+W", "$ctrl+K", "$ctrl+Enter", "$ctrl+shift+I", "ctrl+shift+G", "ctrl+alt+1", "ctrl+alt+2", "ctrl+alt+3", "ctrl+alt+4", "ctrl+alt+5")
            for (k in keys) assertTrue(!press(e, k), "$k (mac=$mac) must stay with the app")
        }
    }

    @Test fun everyBindingHasATest() {
        val tested = EditorKeymapTest.caseIds()
        val missing = EditorKeymap.bindings.map { it.id }.filter { it !in tested }
        assertTrue(missing.isEmpty(), "bindings without a behaviour test: $missing")
    }

    @Test fun contextMenuAcceleratorsComeFromTheKeymap() {
        val e = newEditor("a")
        val undo = e.buildContextMenu().components.filterIsInstance<javax.swing.JMenuItem>().first { it.text == "Undo" }
        assertEquals(EditorKeymap.accelerator(EditorAction.UNDO, e.macKeys), undo.accelerator)
    }
}
