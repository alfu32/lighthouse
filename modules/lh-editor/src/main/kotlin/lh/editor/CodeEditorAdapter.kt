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

/** Several completion sources answering at the same caret, merged into one popup. */
object CompletionMerge {
    /**
     * [sources] in priority order (the most specific first). Items are ranked by how well their label matches [prefix] (starts with it, then
     * contains it, then anything else) and, within the same rank, by source and then by the source's own order; an item offered twice
     * (same inserted text) is listed once, with the richer (more detailed) entry.
     */
    fun merge(prefix: String, vararg sources: List<Completion>, limit: Int = 200): List<Completion> {
        val p = prefix.lowercase()
        class Entry(val item: Completion, val rank: Int, val source: Int, val index: Int)
        val best = LinkedHashMap<String, Entry>()
        sources.forEachIndexed { si, items ->
            items.forEachIndexed { i, item ->
                val l = item.label.lowercase()
                val rank = when { p.isEmpty() || l.startsWith(p) -> 0; l.contains(p) -> 1; else -> 2 }
                val e = Entry(item, rank, si, i)
                val old = best[item.insertText]
                if (old == null || (old.item.detail.isEmpty() && item.detail.isNotEmpty() && rank <= old.rank)) best[item.insertText] = e
            }
        }
        return best.values.sortedWith(compareBy<Entry>({ it.rank }, { it.source }, { it.index })).take(limit).map { it.item }
    }
}
