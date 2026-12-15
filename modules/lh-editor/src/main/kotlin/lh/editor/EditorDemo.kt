package lh.editor

import com.formdev.flatlaf.FlatDarkLaf
import java.awt.BorderLayout
import java.awt.Dimension
import javax.swing.JFrame
import javax.swing.JTextField
import javax.swing.SwingUtilities
import javax.swing.WindowConstants

/** Manual check only (needs a display). Not run in CI. */
fun main() {
    SwingUtilities.invokeLater {
        FlatDarkLaf.setup()
        val editor = CodeEditor()
        editor.setLanguage("json")
        editor.setVariableHook(VariableHook(resolver = { if (it == "baseUrl") VariableState.Resolved else VariableState.Unresolved }))
        editor.setText(
            """
            {
              "url": "{{baseUrl}}/users/{{id}}",
              "tags": ["a", "b"],
              "nested": {
                "ok": true,
                "n": 42
              }
            }
            """.trimIndent(),
        )
        val headers = listOf("Content-Type", "Accept", "Authorization", "Cache-Control").map { Completion(it, kind = CompletionKind.Property) }
        editor.onCompletionRequested = { CompletionFilter.filter(headers, it.prefix) }
        editor.onHoverInfoRequested = { r -> HoverInfo(if (r.isVariable) "variable" else "symbol", r.symbol) }
        val lang = JTextField("json", 10).apply { addActionListener { editor.setLanguage(text) } }
        JFrame("lh-editor demo").apply {
            defaultCloseOperation = WindowConstants.EXIT_ON_CLOSE
            add(lang, BorderLayout.NORTH)
            add(editor, BorderLayout.CENTER)
            preferredSize = Dimension(900, 600)
            pack(); setLocationRelativeTo(null); isVisible = true
        }
    }
}
