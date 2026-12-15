package lh.editor

/** Generic editor-facing types. Replaces the Threadwork-specific node/technology types (see README). */

data class EditorCursor(val offset: Int, val line: Int, val column: Int)

/** Opaque host context (e.g. which request/section is being edited). Passed back in requests. */
data class EditorContext(val id: String? = null, val attributes: Map<String, String> = emptyMap())

enum class DiagnosticSeverity { Info, Warning, Error }

/** [line] and [column] are 0-based; null line means "whole document". */
data class Diagnostic(
    val severity: DiagnosticSeverity,
    val message: String,
    val line: Int? = null,
    val column: Int? = null,
    val source: String? = null,
)

data class CodeRange(val start: Int, val end: Int) {
    init { require(start >= 0 && end >= start) }
    operator fun contains(offset: Int): Boolean = offset in start until end
}

enum class CompletionKind { Keyword, Property, Value, Type, Function, Variable, Snippet, Other }

data class Completion(
    val label: String,
    val insertText: String = label,
    val kind: CompletionKind = CompletionKind.Other,
    val detail: String = "",
    val documentation: String = "",
    val replacementRange: CodeRange? = null,
)

data class CompletionRequest(
    val context: EditorContext,
    val languageId: String,
    val cursorOffset: Int,
    val fullText: String,
    val currentLine: String,
    val prefix: String,
)

enum class SymbolKind { Function, Class, Interface, Struct, Union, Enum, TypeAlias, Constant, Variable }

data class DeclarationSymbol(
    val name: String,
    val kind: SymbolKind,
    val header: String = "",
    val startOffset: Int = 0,
    val endOffset: Int = 0,
)

data class HoverRequest(
    val context: EditorContext,
    val languageId: String,
    val symbol: String,
    val cursorOffset: Int,
    val fullText: String,
    /** True when [symbol] is the name inside a `{{variable}}` reference. */
    val isVariable: Boolean = false,
)

data class HoverInfo(val title: String, val body: String)

/**
 * Resolution state of a `{{variable}}` reference, which decides its colour: [Resolved] (defined), [Unresolved] (defined
 * nowhere), [Secret] (defined, value masked), [Dynamic] (`{{$guid}}`, generated per request), [External] (`{{kp:...}}`,
 * `{{process.env.X}}`, `.env`: resolved by the runner), [Unknown] (cannot tell yet, e.g. a locked vault; drawn as resolved).
 */
enum class VariableState { Resolved, Unresolved, Unknown, Secret, Dynamic, External }

/** What the user did to a `{{variable}}`: [Hover] (pointer rests on it), [Click] (Ctrl/Cmd+click), [Key] (shortcut at the caret). */
enum class VariableTrigger { Hover, Click, Key }

/**
 * A `{{variable}}` reference the host should show its value reader/editor for. [anchor] is the reference's bounding box in the
 * editor component's coordinates (show the popover below it); [start]/[end] are its offsets (the `{{` and just past the `}}`).
 */
data class VariableActivation(val name: String, val anchor: java.awt.Rectangle, val trigger: VariableTrigger, val start: Int, val end: Int)

/** Asked while typing inside `{{...`: [prefix] is the partly typed name. Return the matching variables (kind Variable). */
data class VariableCompletionRequest(val prefix: String)

/**
 * Hook for `{{variable}}` references (FR-ENV-05): highlighting by resolution state and hover.
 * [resolver] receives the trimmed variable name.
 */
data class VariableHook(
    val pattern: Regex = DEFAULT_PATTERN,
    val resolver: (String) -> VariableState = { VariableState.Unknown },
) {
    companion object {
        val DEFAULT_PATTERN = Regex("""\{\{\s*([^{}\r\n]+?)\s*}}""")
        val Default = VariableHook()
    }
}

/** Process-wide editor settings; the host app owns persistence. */
object EditorSettings {
    @Volatile var indentSpaces: Int = 4
        set(value) { field = value.coerceAtLeast(1) }
}
