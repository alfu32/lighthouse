package lh.editor

import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.KeyStroke

/** Everything a key can make the editor do. [CodeEditor] dispatches key events through [EditorKeymap]; nothing else binds keys. */
enum class EditorAction {
    MOVE_LEFT, MOVE_RIGHT, MOVE_UP, MOVE_DOWN, WORD_LEFT, WORD_RIGHT, LINE_START, LINE_END, DOC_START, DOC_END,
    PAGE_UP, PAGE_DOWN, SCROLL_UP, SCROLL_DOWN, MATCHING_BRACKET, GO_TO_LINE,
    SELECT_ALL, SELECT_LINE, EXPAND_SELECTION, SHRINK_SELECTION, ADD_CURSOR_ABOVE, ADD_CURSOR_BELOW,
    SELECT_NEXT_OCCURRENCE, SELECT_ALL_OCCURRENCES, ESCAPE,
    DELETE_BACKWARD, DELETE_FORWARD, DELETE_WORD_BACK, DELETE_WORD_FORWARD, DELETE_TO_LINE_START, DELETE_TO_LINE_END, DELETE_LINE,
    JOIN_LINES, INSERT_LINE_BELOW, INSERT_LINE_ABOVE, MOVE_LINE_UP, MOVE_LINE_DOWN, DUPLICATE_LINE_UP, DUPLICATE_LINE_DOWN,
    INDENT_LINES, OUTDENT_LINES, TAB, SHIFT_TAB, NEWLINE,
    TOGGLE_LINE_COMMENT, TOGGLE_BLOCK_COMMENT, TOGGLE_CASE,
    COPY, CUT, PASTE, UNDO, REDO,
    FIND, REPLACE, FIND_NEXT, FIND_PREVIOUS, FIND_SELECTION,
    FOLD, UNFOLD, FOLD_ALL, UNFOLD_ALL,
    COMPLETE, FORMAT, INSPECT_VARIABLE, ZOOM_IN, ZOOM_OUT, ZOOM_RESET, CONTEXT_MENU, TOGGLE_OVERWRITE,
    POPUP_UP, POPUP_DOWN, POPUP_PAGE_UP, POPUP_PAGE_DOWN, POPUP_ACCEPT, POPUP_CLOSE,
}

/** A parsed key combination: `keyCode` plus the exact set of Ctrl/Shift/Alt/Meta modifiers (extended masks). */
data class KeyCombo(val keyCode: Int, val modifiers: Int) {
    val keyStroke: KeyStroke get() = KeyStroke.getKeyStroke(keyCode, modifiers)

    /** Text such as `Ctrl+Shift+K`. */
    fun display(): String = buildList {
        if (modifiers and InputEvent.CTRL_DOWN_MASK != 0) add("Ctrl")
        if (modifiers and InputEvent.ALT_DOWN_MASK != 0) add("Alt")
        if (modifiers and InputEvent.SHIFT_DOWN_MASK != 0) add("Shift")
        if (modifiers and InputEvent.META_DOWN_MASK != 0) add("Cmd")
        add(EditorKeymap.keyName(keyCode))
    }.joinToString("+")
}

enum class KeyContext { EDITOR, POPUP }

class EditorBinding(
    val action: EditorAction,
    val title: String,
    val group: String,
    val win: List<KeyCombo>,
    val mac: List<KeyCombo>,
    /** Selection-extending variant (Shift held) of a movement; the action is the same as the plain movement. */
    val extend: Boolean = false,
    val context: KeyContext = KeyContext.EDITOR,
) {
    fun combos(mac: Boolean): List<KeyCombo> = if (mac) this.mac else win
    val id: String get() = action.name + if (extend) "+SELECT" else ""
}

/** A binding the editor deliberately does not have, with the reason (shown in the generated table). */
class UnboundKey(val title: String, val group: String, val win: String, val mac: String, val reason: String)

/**
 * The editor's keymap: the single source of truth for key dispatch, the context-menu accelerators, the Help dialog and
 * `docs/editor-keys.md`. Reference keymaps: VS Code first, IntelliJ as aliases where they do not collide; macOS columns follow
 * the platform (Alt+arrows by word, Cmd+arrows by line/document).
 */
object EditorKeymap {
    val isMac: Boolean = System.getProperty("os.name", "").lowercase().let { "mac" in it || "darwin" in it }

    private val names = linkedMapOf(
        "left" to KeyEvent.VK_LEFT, "right" to KeyEvent.VK_RIGHT, "up" to KeyEvent.VK_UP, "down" to KeyEvent.VK_DOWN,
        "home" to KeyEvent.VK_HOME, "end" to KeyEvent.VK_END, "pageup" to KeyEvent.VK_PAGE_UP, "pagedown" to KeyEvent.VK_PAGE_DOWN,
        "backspace" to KeyEvent.VK_BACK_SPACE, "delete" to KeyEvent.VK_DELETE, "insert" to KeyEvent.VK_INSERT,
        "enter" to KeyEvent.VK_ENTER, "tab" to KeyEvent.VK_TAB, "escape" to KeyEvent.VK_ESCAPE, "space" to KeyEvent.VK_SPACE,
        "f3" to KeyEvent.VK_F3, "f10" to KeyEvent.VK_F10, "menu" to KeyEvent.VK_CONTEXT_MENU,
        "/" to KeyEvent.VK_SLASH, "\\" to KeyEvent.VK_BACK_SLASH, "[" to KeyEvent.VK_OPEN_BRACKET, "]" to KeyEvent.VK_CLOSE_BRACKET,
        "=" to KeyEvent.VK_EQUALS, "-" to KeyEvent.VK_MINUS, "plus" to KeyEvent.VK_PLUS, "numplus" to KeyEvent.VK_ADD,
        "numminus" to KeyEvent.VK_SUBTRACT, "num0" to KeyEvent.VK_NUMPAD0,
    )
    private val codeToName: Map<Int, String> by lazy {
        names.entries.associate { (k, v) ->
            v to when (k) {
                "pageup" -> "PageUp"; "pagedown" -> "PageDown"; "backspace" -> "Backspace"; "escape" -> "Esc"; "f3" -> "F3"; "f10" -> "F10"
                "menu" -> "Menu"; "numplus" -> "Num+"; "numminus" -> "Num-"; "num0" -> "Num0"; "plus" -> "+"; "=" -> "="
                else -> if (k.length == 1) k else k.replaceFirstChar { it.uppercase() }
            }
        }
    }

    fun keyName(code: Int): String = codeToName[code] ?: KeyEvent.getKeyText(code)

    /** Parses `ctrl+shift+K`, `cmd+alt+[`, `shift+Home` … (modifiers: ctrl, shift, alt, cmd). */
    fun parse(spec: String): KeyCombo {
        val parts = spec.trim().split('+').let { p ->
            // "ctrl++" is not used: the plus key is spelled "plus"
            p.filter { it.isNotEmpty() }
        }
        var mods = 0
        var code = 0
        for (p in parts) when (val t = p.lowercase()) {
            "ctrl" -> mods = mods or InputEvent.CTRL_DOWN_MASK
            "shift" -> mods = mods or InputEvent.SHIFT_DOWN_MASK
            "alt" -> mods = mods or InputEvent.ALT_DOWN_MASK
            "cmd" -> mods = mods or InputEvent.META_DOWN_MASK
            else -> code = names[t] ?: when {
                t.length == 1 && (t[0] in 'a'..'z') -> t[0].uppercaseChar().code
                t.length == 1 && (t[0] in '0'..'9') -> t[0].code
                else -> error("unknown key '$p' in '$spec'")
            }
        }
        require(code != 0) { "no key in '$spec'" }
        return KeyCombo(code, mods)
    }

    private fun combos(spec: String): List<KeyCombo> = if (spec.isBlank()) emptyList() else spec.split('|').map { parse(it) }

    private val list = mutableListOf<EditorBinding>()
    private val unbound = mutableListOf<UnboundKey>()

    private fun bind(
        action: EditorAction, title: String, group: String, win: String, mac: String = win.replace("ctrl", "cmd"),
        extend: Boolean = false, context: KeyContext = KeyContext.EDITOR,
    ) { list += EditorBinding(action, title, group, combos(win), combos(mac), extend, context) }

    /** Plain movement plus its Shift (selection-extending) variant; [win]/[mac] are given without Shift. */
    private fun move(action: EditorAction, title: String, selTitle: String, group: String, win: String, mac: String = win) {
        bind(action, title, group, win, mac)
        fun shifted(s: String) = s.split('|').joinToString("|") { p ->
            val i = p.lastIndexOf('+')
            if (i < 0) "shift+$p" else p.substring(0, i) + "+shift" + p.substring(i)
        }
        bind(action, selTitle, group, shifted(win), shifted(mac), extend = true)
    }

    private fun none(title: String, group: String, win: String, mac: String, reason: String) { unbound += UnboundKey(title, group, win, mac, reason) }

    init {
        val nav = "Caret movement and scrolling"
        move(EditorAction.MOVE_LEFT, "Move caret left", "Extend selection left", nav, "Left")
        move(EditorAction.MOVE_RIGHT, "Move caret right", "Extend selection right", nav, "Right")
        move(EditorAction.MOVE_UP, "Move caret up one row", "Extend selection up", nav, "Up")
        move(EditorAction.MOVE_DOWN, "Move caret down one row", "Extend selection down", nav, "Down")
        move(EditorAction.WORD_LEFT, "Move to previous word", "Extend selection to previous word", nav, "ctrl+Left", "alt+Left")
        move(EditorAction.WORD_RIGHT, "Move to next word", "Extend selection to next word", nav, "ctrl+Right", "alt+Right")
        move(EditorAction.LINE_START, "Line start (first non-blank, then column 0)", "Select to line start", nav, "Home", "cmd+Left|Home")
        move(EditorAction.LINE_END, "Line end", "Select to line end", nav, "End", "cmd+Right|End")
        move(EditorAction.DOC_START, "Document start", "Select to document start", nav, "ctrl+Home", "cmd+Up")
        move(EditorAction.DOC_END, "Document end", "Select to document end", nav, "ctrl+End", "cmd+Down")
        move(EditorAction.PAGE_UP, "Page up", "Select page up", nav, "PageUp")
        move(EditorAction.PAGE_DOWN, "Page down", "Select page down", nav, "PageDown")
        bind(EditorAction.SCROLL_UP, "Scroll up one line (caret stays)", nav, "ctrl+Up", "ctrl+Up")
        bind(EditorAction.SCROLL_DOWN, "Scroll down one line (caret stays)", nav, "ctrl+Down", "ctrl+Down")
        bind(EditorAction.MATCHING_BRACKET, "Go to matching bracket", nav, "ctrl+shift+\\|ctrl+shift+M", "cmd+shift+\\|ctrl+M")
        bind(EditorAction.GO_TO_LINE, "Go to line (line or line:column)", nav, "ctrl+G", "ctrl+G")

        val sel = "Selection and multiple carets"
        bind(EditorAction.SELECT_ALL, "Select all", sel, "ctrl+A")
        bind(EditorAction.SELECT_LINE, "Select line (repeat to extend)", sel, "ctrl+L")
        bind(EditorAction.EXPAND_SELECTION, "Expand selection (word, line, document)", sel, "shift+alt+Right", "ctrl+shift+cmd+Right")
        bind(EditorAction.SHRINK_SELECTION, "Shrink selection", sel, "shift+alt+Left", "ctrl+shift+cmd+Left")
        bind(EditorAction.ADD_CURSOR_ABOVE, "Add caret above", sel, "ctrl+alt+Up|ctrl+shift+alt+Up", "cmd+alt+Up")
        bind(EditorAction.ADD_CURSOR_BELOW, "Add caret below", sel, "ctrl+alt+Down|ctrl+shift+alt+Down", "cmd+alt+Down")
        bind(EditorAction.SELECT_NEXT_OCCURRENCE, "Add next occurrence of the selection (the word when empty)", sel, "ctrl+D|alt+J", "cmd+D")
        bind(EditorAction.SELECT_ALL_OCCURRENCES, "Select all occurrences", sel, "ctrl+shift+L")
        bind(EditorAction.ESCAPE, "Close popup / find bar, then drop extra carets, then the selection", sel, "Escape", "Escape")

        val del = "Deleting"
        bind(EditorAction.DELETE_BACKWARD, "Delete character left", del, "Backspace|shift+Backspace", "Backspace|shift+Backspace")
        bind(EditorAction.DELETE_FORWARD, "Delete character right", del, "Delete", "Delete")
        bind(EditorAction.DELETE_WORD_BACK, "Delete word left", del, "ctrl+Backspace", "alt+Backspace")
        bind(EditorAction.DELETE_WORD_FORWARD, "Delete word right", del, "ctrl+Delete", "alt+Delete")
        bind(EditorAction.DELETE_TO_LINE_START, "Delete to line start", del, "ctrl+shift+Backspace", "cmd+Backspace")
        bind(EditorAction.DELETE_TO_LINE_END, "Delete to line end", del, "ctrl+shift+Delete", "cmd+Delete")
        bind(EditorAction.DELETE_LINE, "Delete line", del, "ctrl+shift+K")

        val lines = "Lines, indentation and comments"
        bind(EditorAction.NEWLINE, "New line (keeps indentation)", lines, "Enter", "Enter")
        bind(EditorAction.INSERT_LINE_BELOW, "Insert line below", lines, "shift+Enter", "shift+Enter")
        bind(EditorAction.INSERT_LINE_ABOVE, "Insert line above", lines, "ctrl+shift+Enter|ctrl+alt+Enter", "cmd+shift+Enter|cmd+alt+Enter")
        bind(EditorAction.MOVE_LINE_UP, "Move line(s) up", lines, "alt+Up", "alt+Up")
        bind(EditorAction.MOVE_LINE_DOWN, "Move line(s) down", lines, "alt+Down", "alt+Down")
        bind(EditorAction.DUPLICATE_LINE_UP, "Copy line(s) up", lines, "shift+alt+Up", "shift+alt+Up")
        bind(EditorAction.DUPLICATE_LINE_DOWN, "Copy line(s) down (duplicate)", lines, "shift+alt+Down|ctrl+shift+D", "shift+alt+Down|cmd+shift+D")
        bind(EditorAction.JOIN_LINES, "Join lines", lines, "ctrl+J|ctrl+shift+J", "ctrl+J|cmd+shift+J")
        bind(EditorAction.TAB, "Indent selection / insert indentation", lines, "Tab", "Tab")
        bind(EditorAction.SHIFT_TAB, "Outdent", lines, "shift+Tab", "shift+Tab")
        bind(EditorAction.INDENT_LINES, "Indent line(s)", lines, "ctrl+]", "cmd+]")
        bind(EditorAction.OUTDENT_LINES, "Outdent line(s)", lines, "ctrl+[", "cmd+[")
        bind(EditorAction.TOGGLE_LINE_COMMENT, "Toggle line comment", lines, "ctrl+/", "cmd+/")
        bind(EditorAction.TOGGLE_BLOCK_COMMENT, "Toggle block comment", lines, "shift+alt+A|ctrl+shift+/", "shift+alt+A|cmd+shift+/")
        bind(EditorAction.TOGGLE_CASE, "Toggle upper / lower case of the selection (word when empty)", lines, "ctrl+shift+U")

        val clip = "Clipboard and history"
        bind(EditorAction.COPY, "Copy (line when nothing is selected)", clip, "ctrl+C|ctrl+Insert")
        bind(EditorAction.CUT, "Cut (line when nothing is selected)", clip, "ctrl+X|shift+Delete")
        bind(EditorAction.PASTE, "Paste", clip, "ctrl+V|shift+Insert")
        bind(EditorAction.UNDO, "Undo", clip, "ctrl+Z")
        bind(EditorAction.REDO, "Redo", clip, "ctrl+Y|ctrl+shift+Z", "cmd+shift+Z|cmd+Y")

        val find = "Find and replace"
        bind(EditorAction.FIND, "Find", find, "ctrl+F")
        bind(EditorAction.REPLACE, "Replace", find, "ctrl+H|ctrl+R", "cmd+alt+F")
        bind(EditorAction.FIND_NEXT, "Find next", find, "F3", "cmd+G|F3")
        bind(EditorAction.FIND_PREVIOUS, "Find previous", find, "shift+F3", "cmd+shift+G|shift+F3")
        bind(EditorAction.FIND_SELECTION, "Use selection (or word) for find", find, "ctrl+E|ctrl+F3")

        val fold = "Folding"
        bind(EditorAction.FOLD, "Fold region at caret", fold, "ctrl+shift+[", "cmd+alt+[")
        bind(EditorAction.UNFOLD, "Unfold region at caret", fold, "ctrl+shift+]", "cmd+alt+]")
        bind(EditorAction.FOLD_ALL, "Fold all", fold, "ctrl+shift+numminus|ctrl+alt+shift+[", "cmd+shift+numminus|cmd+alt+shift+[")
        bind(EditorAction.UNFOLD_ALL, "Unfold all", fold, "ctrl+shift+numplus|ctrl+alt+shift+]", "cmd+shift+numplus|cmd+alt+shift+]")

        val other = "Completion, view and other"
        bind(EditorAction.COMPLETE, "Trigger completion", other, "ctrl+Space|alt+/|ctrl+I", "ctrl+Space|cmd+I|alt+/")
        bind(EditorAction.FORMAT, "Format document (where a formatter exists)", other, "shift+alt+F", "shift+alt+F")
        bind(EditorAction.INSPECT_VARIABLE, "Inspect the {{variable}} at the caret", other, "ctrl+shift+Space|alt+Enter", "cmd+shift+Space|ctrl+shift+Space|alt+Enter")
        bind(EditorAction.ZOOM_IN, "Larger text", other, "ctrl+=|ctrl+plus|ctrl+shift+=|ctrl+numplus", "cmd+=|cmd+plus|cmd+shift+=")
        bind(EditorAction.ZOOM_OUT, "Smaller text", other, "ctrl+-|ctrl+numminus", "cmd+-")
        bind(EditorAction.ZOOM_RESET, "Reset text size", other, "ctrl+0|ctrl+num0", "cmd+0")
        bind(EditorAction.CONTEXT_MENU, "Open the context menu at the caret", other, "menu|shift+F10", "menu|shift+F10")
        bind(EditorAction.TOGGLE_OVERWRITE, "Toggle insert / overwrite", other, "Insert", "Insert")

        val popup = "Completion popup (while it is open)"
        bind(EditorAction.POPUP_UP, "Previous suggestion", popup, "Up", "Up", context = KeyContext.POPUP)
        bind(EditorAction.POPUP_DOWN, "Next suggestion", popup, "Down", "Down", context = KeyContext.POPUP)
        bind(EditorAction.POPUP_PAGE_UP, "Previous page of suggestions", popup, "PageUp", "PageUp", context = KeyContext.POPUP)
        bind(EditorAction.POPUP_PAGE_DOWN, "Next page of suggestions", popup, "PageDown", "PageDown", context = KeyContext.POPUP)
        bind(EditorAction.POPUP_ACCEPT, "Insert the selected suggestion", popup, "Enter|Tab", "Enter|Tab", context = KeyContext.POPUP)
        bind(EditorAction.POPUP_CLOSE, "Close the popup", popup, "Escape", "Escape", context = KeyContext.POPUP)

        val skipped = "Deliberately not bound"
        none("Insert line below (VS Code)", skipped, "Ctrl+Enter", "Cmd+Enter", "sends the request (app shortcut); use Shift+Enter")
        none("Expand selection (IntelliJ)", skipped, "Ctrl+W", "Cmd+W", "closes the tab (app shortcut); use Shift+Alt+Right")
        none("Duplicate line (IntelliJ)", skipped, "Ctrl+D", "Cmd+D", "Ctrl+D adds the next occurrence as in VS Code; use Shift+Alt+Down or Ctrl+Shift+D")
        none("Redo with Ctrl+Shift+Z and delete line with Ctrl+Y (IntelliJ)", skipped, "Ctrl+Y", "Cmd+Y", "Ctrl+Y is redo; delete line is Ctrl+Shift+K")
        none("Chords (VS Code Ctrl+K Ctrl+...)", skipped, "Ctrl+K ...", "Cmd+K ...", "Ctrl+K opens the command palette (app shortcut); fold/unfold all have single-key bindings")
        none("Find in the whole workspace", skipped, "Ctrl+Shift+F", "Cmd+Shift+F", "no workspace search in the editor")
        none("Go to definition / rename symbol / peek", skipped, "F12 / F2 / Alt+F12", "F12 / F2 / Alt+F12", "no language server")
        none("Column (box) selection with the keyboard (left/right)", skipped, "Ctrl+Shift+Alt+Left/Right", "-", "use Shift+Alt+drag, or add carets above/below")
        none("Toggle word wrap", skipped, "Alt+Z", "Alt+Z", "the editor always wraps long lines")
        none("Soft undo of the last caret operation", skipped, "Ctrl+U", "Cmd+U", "not implemented")
        none("Backspace deleting to the previous tab stop", skipped, "Backspace", "Backspace", "Backspace removes one character, also in indentation")
        none("Auto-closing brackets and quotes", skipped, "(typing)", "(typing)", "deliberately not done: the editor never inserts text you did not type")
        none("Save, new request, open, close tab, send, palette, generate code, preferences, import", skipped, "Ctrl+S/N/O/W/Enter/K/Shift+G/,/Shift+I", "same with Ctrl", "app shortcuts: the editor does not consume them, they work while it has focus")
    }

    val bindings: List<EditorBinding> get() = list
    val unboundKeys: List<UnboundKey> get() = unbound

    private val index: Map<Triple<Boolean, KeyContext, Pair<Int, Int>>, EditorBinding> by lazy {
        val m = HashMap<Triple<Boolean, KeyContext, Pair<Int, Int>>, EditorBinding>()
        for (b in list) for (mac in listOf(false, true)) for (c in b.combos(mac)) {
            val key = Triple(mac, b.context, c.keyCode to c.modifiers)
            check(key !in m) { "key ${c.display()} bound twice (${m[key]?.id} and ${b.id})" }
            m[key] = b
        }
        m
    }

    private const val MOD_MASK = InputEvent.CTRL_DOWN_MASK or InputEvent.SHIFT_DOWN_MASK or InputEvent.ALT_DOWN_MASK or InputEvent.META_DOWN_MASK

    fun match(e: KeyEvent, mac: Boolean, context: KeyContext = KeyContext.EDITOR): EditorBinding? =
        index[Triple(mac, context, e.keyCode to (e.modifiersEx and MOD_MASK))]

    /** First key of [action] (its plain, non-extending binding) for menu accelerators, or null. */
    fun accelerator(action: EditorAction, mac: Boolean = isMac): KeyStroke? =
        list.firstOrNull { it.action == action && !it.extend && it.context == KeyContext.EDITOR }?.combos(mac)?.firstOrNull()?.keyStroke

    fun acceleratorText(action: EditorAction, mac: Boolean = isMac): String? =
        list.firstOrNull { it.action == action && !it.extend && it.context == KeyContext.EDITOR }?.combos(mac)?.firstOrNull()?.display()

    class Row(val group: String, val action: String, val win: String, val mac: String, val status: String)

    /** One row per binding, then one per deliberately unbound key: used by the Help dialog and the generated document. */
    fun rows(): List<Row> =
        list.map { b -> Row(b.group, b.title, b.win.joinToString(", ") { it.display() }, b.mac.joinToString(", ") { it.display() }, "Implemented") } +
            unbound.map { Row(it.group, it.title, it.win, it.mac, "Not bound: ${it.reason}") } +
            mouse.map { Row("Mouse", it.first, it.second, it.third, "Implemented") }

    private val mouse = listOf(
        Triple("Place the caret / drag to select", "Click, drag", "Click, drag"),
        Triple("Select word (drag extends by word)", "Double-click", "Double-click"),
        Triple("Select line (drag extends by line)", "Triple-click", "Triple-click"),
        Triple("Extend the selection", "Shift+click", "Shift+click"),
        Triple("Add or remove a caret", "Alt+click", "Alt+click"),
        Triple("Column (box) selection", "Shift+Alt+drag", "Shift+Alt+drag"),
        Triple("Inspect the {{variable}} under the pointer", "Hover, Ctrl+click", "Hover, Cmd+click"),
        Triple("Zoom text", "Ctrl+wheel", "Cmd+wheel"),
        Triple("Context menu (inside a selection keeps it, outside moves the caret)", "Right-click", "Right-click"),
    )

    /** `docs/editor-keys.md`, generated: run `./gradlew :lh-editor:generateEditorKeysDocs`; `EditorKeymapDocsTest` fails when it is stale. */
    fun renderMarkdown(): String = buildString {
        append("# Editor keyboard shortcuts\n\n")
        append("<!-- Generated from the editor keymap by `./gradlew :lh-editor:generateEditorKeysDocs`. Do not edit by hand. -->\n\n")
        append("The code editors (request bodies, scripts, response viewer, settings) share one keymap. VS Code bindings are the reference; ")
        append("IntelliJ ones are added as aliases where they do not collide. The same table is shown in **Help > Keyboard shortcuts** and ")
        append("supplies the accelerators of the right-click menu. Several keys on one row are alternatives. Read-only viewers support movement, ")
        append("selection, copy, find, folding, zoom and the context menu; editing keys do nothing there. App-wide shortcuts (Ctrl+S, Ctrl+Enter, ")
        append("Ctrl+K, Ctrl+W, Ctrl+N, Ctrl+O, Ctrl+Shift+G, Ctrl+Shift+I, Ctrl+,) are not consumed by the editor.\n")
        var group = ""
        for (r in rows()) {
            if (r.group != group) {
                group = r.group
                append("\n## ").append(group).append("\n\n| Action | Windows / Linux | macOS | Status |\n|---|---|---|---|\n")
            }
            append("| ").append(r.action).append(" | ").append(esc(r.win)).append(" | ").append(esc(r.mac)).append(" | ").append(r.status).append(" |\n")
        }
    }

    private fun esc(s: String) = s.replace("|", "\\|")

    @JvmStatic fun main(args: Array<String>) {
        val out = Path.of(args.firstOrNull() ?: "docs/editor-keys.md")
        out.toAbsolutePath().parent?.let(Files::createDirectories)
        Files.writeString(out, renderMarkdown())
        println("wrote $out")
    }
}
