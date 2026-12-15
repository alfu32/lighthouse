package lh.editor

import java.awt.Color

/** Toolkit-neutral contract of the editor component (ported from Threadwork's CodeEditorAdapter). */
interface CodeEditorAdapter {
    fun setText(text: String)
    fun getText(): String
    fun setLanguage(languageId: String)
    fun setContext(context: EditorContext)
    fun setReadOnly(readOnly: Boolean)
    fun setDiagnostics(diagnostics: List<Diagnostic>)
    fun setSemanticIdentifierColors(colors: Map<String, Color>)
    fun setPinnedHeader(text: String?)
    /** `null` disables `{{variable}}` highlighting/hover. */
    fun setVariableHook(hook: VariableHook?)
    fun focus()

    var onTextChanged: ((String) -> Unit)?
    var onCursorChanged: ((EditorCursor) -> Unit)?
    var onCompletionRequested: ((CompletionRequest) -> List<Completion>)?
    var onDeclarationSymbolsRequested: ((CompletionRequest) -> List<DeclarationSymbol>)?
    var onHoverInfoRequested: ((HoverRequest) -> HoverInfo?)?
}

/** Completion filtering helper kept pure for tests: prefix match first, then substring, stable order. */
object CompletionFilter {
    fun filter(items: List<Completion>, prefix: String, limit: Int = 200): List<Completion> {
        if (prefix.isEmpty()) return items.take(limit)
        val p = prefix.lowercase()
        val starts = ArrayList<Completion>()
        val contains = ArrayList<Completion>()
        for (item in items) {
            val l = item.label.lowercase()
            if (l == p && item.insertText == prefix) continue // nothing to complete
            if (l.startsWith(p)) starts += item else if (l.contains(p)) contains += item
        }
        return (starts + contains).take(limit)
    }
}
