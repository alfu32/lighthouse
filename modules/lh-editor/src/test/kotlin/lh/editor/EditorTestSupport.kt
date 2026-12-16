package lh.editor

import java.awt.Point
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent

/** Headless driver: real key and mouse events through the editor's own listeners. */
internal class FakeClipboard(var text: String? = null) : EditorClipboard {
    override fun readText() = text
    override fun writeText(text: String) { this.text = text }
    override fun hasText() = text != null
}

internal fun newEditor(text: String, lang: String = "plain", mac: Boolean = false, w: Int = 900, h: Int = 400): CodeEditor =
    CodeEditor().apply {
        setLanguage(lang)
        setSize(w, h)
        setText(text)
        macKeys = mac
        clipboard = FakeClipboard()
    }

/** Presses a key such as `ctrl+shift+Right` (parsed by the keymap); returns whether the editor consumed it. */
internal fun press(e: CodeEditor, spec: String): Boolean {
    val c = EditorKeymap.parse(spec)
    val ev = KeyEvent(e, KeyEvent.KEY_PRESSED, System.nanoTime(), c.modifiers, c.keyCode, KeyEvent.CHAR_UNDEFINED)
    e.keyListeners.forEach { it.keyPressed(ev) }
    return ev.isConsumed
}

/** Presses the first key bound to [action] for the editor's platform. */
internal fun pressAction(e: CodeEditor, action: EditorAction, extend: Boolean = false): Boolean {
    val b = EditorKeymap.bindings.first { it.action == action && it.extend == extend && it.context == (if (action.name.startsWith("POPUP")) KeyContext.POPUP else KeyContext.EDITOR) }
    val c = b.combos(e.macKeys).first()
    val ev = KeyEvent(e, KeyEvent.KEY_PRESSED, System.nanoTime(), c.modifiers, c.keyCode, KeyEvent.CHAR_UNDEFINED)
    e.keyListeners.forEach { it.keyPressed(ev) }
    return ev.isConsumed
}

internal fun pressCombo(e: CodeEditor, c: KeyCombo): Boolean {
    val ev = KeyEvent(e, KeyEvent.KEY_PRESSED, System.nanoTime(), c.modifiers, c.keyCode, KeyEvent.CHAR_UNDEFINED)
    e.keyListeners.forEach { it.keyPressed(ev) }
    return ev.isConsumed
}

internal fun typeChar(e: CodeEditor, c: Char) {
    val ev = KeyEvent(e, KeyEvent.KEY_TYPED, System.nanoTime(), 0, KeyEvent.VK_UNDEFINED, c)
    e.keyListeners.forEach { it.keyTyped(ev) }
}

internal fun at(e: CodeEditor, line: Int, col: Int) = e.setCaret(line, col)

internal fun caretOf(e: CodeEditor): Pair<Int, Int> = e.carets().first().let { it.line to it.column }

internal fun mouse(e: CodeEditor, id: Int, p: Point, button: Int = MouseEvent.BUTTON1, clicks: Int = 1, mods: Int = 0) {
    val popup = id != MouseEvent.MOUSE_DRAGGED && button == MouseEvent.BUTTON3 && id == MouseEvent.MOUSE_PRESSED
    val ev = MouseEvent(e, id, System.nanoTime(), mods or (if (id == MouseEvent.MOUSE_DRAGGED) java.awt.event.InputEvent.BUTTON1_DOWN_MASK else 0), p.x, p.y, clicks, popup, button)
    when (id) {
        MouseEvent.MOUSE_PRESSED -> e.mouseListeners.forEach { it.mousePressed(ev) }
        MouseEvent.MOUSE_RELEASED -> e.mouseListeners.forEach { it.mouseReleased(ev) }
        MouseEvent.MOUSE_DRAGGED -> e.mouseMotionListeners.forEach { it.mouseDragged(ev) }
    }
}

/** Pixel position of (line, column) for an editor showing no pinned header, unscrolled, default font. */
internal fun pointOf(e: CodeEditor, line: Int, col: Int, size: Float = 14f): Point {
    val font = EditorFonts.code(size)
    val fm = TextHints.metricsFor(font)
    val cw = TextHints.cellWidth(font)
    val gutter = TextHints.columnX((e.lineCount + 1).toString().length + 4, cw)
    return Point(gutter + TextHints.columnX(col, cw) + 1, line * fm.height + fm.height / 2)
}

internal fun click(e: CodeEditor, line: Int, col: Int, clicks: Int = 1, mods: Int = 0, button: Int = MouseEvent.BUTTON1) {
    val p = pointOf(e, line, col)
    mouse(e, MouseEvent.MOUSE_PRESSED, p, button, clicks, mods)
    mouse(e, MouseEvent.MOUSE_RELEASED, p, button, clicks, mods)
}
