package lh.app.ui

import lh.app.vm.RequireSupport
import lh.editor.CodeEditor
import lh.editor.CodeRange
import lh.editor.Completion
import lh.editor.CompletionFilter
import lh.editor.CompletionKind
import lh.editor.Diagnostic
import lh.editor.DiagnosticSeverity
import java.nio.file.Path
import javax.swing.Timer

/**
 * `require()` support for script editors: after `require('` the libraries visible from the script (folder, collection, global) and the
 * bundled modules are offered; Ctrl/Cmd+click or F12 on the spec opens the file; a spec that resolves to nothing gets a diagnostic
 * naming the search path.
 */
object RequireUi {
    private val OPEN = Regex("""\brequire\s*\(\s*(["'`])([^"'`\n]*)$""")

    /** Opens [file] (a library or a relative module) in a script tab; a file below the global scripts folder opens as a global library. */
    fun openFile(controller: lh.app.vm.AppController, file: Path, root: Path?) {
        val g = controller.globalScriptsDir.toAbsolutePath().normalize()
        controller.scriptFiles.open(file, if (file.toAbsolutePath().normalize().startsWith(g)) null else root)
    }

    /** The require diagnostics of [text] (line-level markers, the tooltip carries the search path). */
    fun diagnostics(support: RequireSupport, text: String): List<Diagnostic> =
        support.problems(text).map { (line, msg) -> Diagnostic(DiagnosticSeverity.Warning, msg, line, 0, "require") }

    /**
     * Installs completion, navigation and (with [markProblems]) diagnostics on [editor]. [support] is asked every time because a script's place can change
     * (a request moved to another folder); null disables the support for now. [open] receives the file to open for go-to-definition.
     */
    fun attach(editor: CodeEditor, support: () -> RequireSupport?, open: (Path) -> Unit, markProblems: Boolean = true) {
        val previous = editor.onCompletionRequested ?: { req -> ScriptCompletions.complete(req) }
        editor.onCompletionRequested = { req ->
            val sup = support()
            val m = OPEN.find(req.currentLine.take(caretColumn(req.fullText, req.cursorOffset)))
            if (sup != null && m != null) {
                val typed = m.groupValues[2]
                val start = req.cursorOffset - typed.length
                val items = sup.candidates().map { c ->
                    Completion(c.name, c.name, if (c.origin == "bundled") CompletionKind.Value else CompletionKind.Snippet, c.detail, replacementRange = CodeRange(start, req.cursorOffset))
                }
                CompletionFilter.filter(items, typed)
            } else previous(req)
        }
        editor.autoCompleteTrigger = { before -> (support() != null && OPEN.containsMatchIn(before)) || ScriptCompletions.autoTrigger(before) }
        editor.onNavigateRequested = { offset ->
            val sup = support()
            val hit = sup?.specAt(editor.getText(), offset)
            val file = hit?.let { sup.fileFor(it.third) }
            if (file != null) { open(file); true } else false
        }
        if (markProblems) {
            val timer = Timer(350) { support()?.let { editor.setDiagnostics(diagnostics(it, editor.getText())) } }.apply { isRepeats = false }
            val prev = editor.onTextChanged
            editor.onTextChanged = { t -> prev?.invoke(t); timer.restart() }
            timer.restart()
        }
    }

    private fun caretColumn(fullText: String, offset: Int): Int {
        val o = offset.coerceIn(0, fullText.length)
        return o - (fullText.lastIndexOf('\n', o - 1) + 1)
    }
}
