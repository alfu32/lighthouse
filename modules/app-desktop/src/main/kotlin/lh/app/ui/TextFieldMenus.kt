package lh.app.ui

import java.awt.AWTEvent
import java.awt.Component
import java.awt.Container
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.HierarchyEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.AbstractAction
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JPasswordField
import javax.swing.JPopupMenu
import javax.swing.KeyStroke
import javax.swing.text.JTextComponent
import javax.swing.undo.CannotRedoException
import javax.swing.undo.CannotUndoException
import javax.swing.undo.CompoundEdit
import javax.swing.undo.UndoManager

/**
 * One installer for every plain Swing text input in the app (URL bar, table cell editors, auth and dialog fields, text areas):
 * a right-click / menu-key context menu (Undo, Redo | Cut, Copy, Paste, Delete | Select All) and undo/redo on Ctrl+Z, Ctrl+Y and
 * Ctrl+Shift+Z (Cmd on macOS). Components are picked up when they become visible, so nothing is wired per field. Password fields only
 * offer Paste and Select All (no copy, cut or undo of secrets); read-only components offer Copy and Select All.
 */
object TextFieldMenus {
    private const val STATE = "lh.textMenu.state"
    private var installed = false
    private val mask = runCatching { Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx }.getOrDefault(InputEvent.CTRL_DOWN_MASK)

    /** Starts watching for text components that become visible; safe to call more than once. */
    fun install() {
        if (installed) return
        installed = true
        Toolkit.getDefaultToolkit().addAWTEventListener({ ev ->
            val e = ev as? HierarchyEvent ?: return@addAWTEventListener
            if (e.changeFlags and (HierarchyEvent.SHOWING_CHANGED.toLong() or HierarchyEvent.DISPLAYABILITY_CHANGED.toLong()) != 0L) {
                (e.component as? JTextComponent)?.let(::attach)
            }
        }, AWTEvent.HIERARCHY_EVENT_MASK)
    }

    /** Wires every text component below [root] now (used for components that are already showing). */
    fun attachAll(root: Component) {
        (root as? JTextComponent)?.let(::attach)
        (root as? Container)?.components?.forEach(::attachAll)
    }

    fun isAttached(c: JTextComponent): Boolean = c.getClientProperty(STATE) != null

    private class State(val undo: UndoManager = UndoManager()) {
        var group: CompoundEdit? = null
        var lastType: Any? = null
        var lastTime = 0L
        var document: javax.swing.text.Document? = null
        var listener: javax.swing.event.UndoableEditListener? = null
    }

    fun attach(c: JTextComponent) {
        if (c.getClientProperty(STATE) != null || c.componentPopupMenu != null) return
        val st = State()
        c.putClientProperty(STATE, st)
        val secret = c is JPasswordField
        if (!secret) wireUndo(c, st)
        c.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) { if (e.isPopupTrigger) show(c, st, e.x, e.y) }
            override fun mouseReleased(e: MouseEvent) { if (e.isPopupTrigger) show(c, st, e.x, e.y) }
        })
        bind(c, KeyStroke.getKeyStroke(KeyEvent.VK_CONTEXT_MENU, 0), "lh.menu") {
            val r = runCatching { c.modelToView2D(c.caretPosition) }.getOrNull()
            show(c, st, r?.x?.toInt() ?: 0, (r?.maxY?.toInt() ?: c.height))
        }
        bind(c, KeyStroke.getKeyStroke(KeyEvent.VK_F10, InputEvent.SHIFT_DOWN_MASK), "lh.menu") {
            val r = runCatching { c.modelToView2D(c.caretPosition) }.getOrNull()
            show(c, st, r?.x?.toInt() ?: 0, (r?.maxY?.toInt() ?: c.height))
        }
    }

    private fun bind(c: JTextComponent, key: KeyStroke, name: String, run: () -> Unit) {
        c.getInputMap(JComponent.WHEN_FOCUSED).put(key, name)
        c.actionMap.put(name, object : AbstractAction() { override fun actionPerformed(e: java.awt.event.ActionEvent?) = run() })
    }

    private fun wireUndo(c: JTextComponent, st: State) {
        fun hook() {
            st.document?.let { d -> st.listener?.let(d::removeUndoableEditListener) }
            val listener = javax.swing.event.UndoableEditListener { ev -> record(st, ev.edit) }
            st.listener = listener
            st.document = c.document
            c.document.addUndoableEditListener(listener)
            reset(st)
        }
        hook()
        c.addPropertyChangeListener("document") { hook() }
        // text set by the program before the user focuses the field is not something Ctrl+Z should take back
        c.addFocusListener(object : FocusAdapter() { override fun focusGained(e: FocusEvent) { reset(st) } })
        bind(c, KeyStroke.getKeyStroke(KeyEvent.VK_Z, mask), "lh.undo") { undo(st) }
        bind(c, KeyStroke.getKeyStroke(KeyEvent.VK_Y, mask), "lh.redo") { redo(st) }
        bind(c, KeyStroke.getKeyStroke(KeyEvent.VK_Z, mask or InputEvent.SHIFT_DOWN_MASK), "lh.redo") { redo(st) }
    }

    private fun reset(st: State) { st.group?.end(); st.group = null; st.undo.discardAllEdits(); changed() }

    private val listeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
    private fun changed() { listeners.forEach { it() } }

    /** [l] runs whenever the undo state of any text field changes (typing, undo, redo, a new document). Returns the call that removes it. */
    fun onUndoStateChanged(l: () -> Unit): () -> Unit { listeners += l; return { listeners -= l } }

    private fun stateOf(c: JTextComponent): State? = c.getClientProperty(STATE) as? State
    /** True when [c] is a plain editable text field/area with something to undo (the title bar's Undo button). */
    fun canUndo(c: JTextComponent): Boolean = c.isEditable && c.isEnabled && stateOf(c)?.let { it.group != null || it.undo.canUndo() } == true
    fun canRedo(c: JTextComponent): Boolean = c.isEditable && c.isEnabled && stateOf(c)?.undo?.canRedo() == true
    fun undo(c: JTextComponent) { stateOf(c)?.let { undo(it) } }
    fun redo(c: JTextComponent) { stateOf(c)?.let { redo(it) } }

    private fun record(st: State, edit: javax.swing.undo.UndoableEdit) {
        val now = System.currentTimeMillis()
        val type = (edit as? javax.swing.text.AbstractDocument.DefaultDocumentEvent)?.type
        val g = st.group
        if (g != null && g.isInProgress && type == st.lastType && now - st.lastTime < 900) {
            g.addEdit(edit)
        } else {
            g?.end()
            val n = CompoundEdit()
            n.addEdit(edit)
            st.group = n
            st.undo.addEdit(n)
        }
        st.lastType = type
        st.lastTime = now
        changed()
    }

    private fun undo(st: State) {
        st.group?.end(); st.group = null
        try { if (st.undo.canUndo()) st.undo.undo() } catch (_: CannotUndoException) {}
        changed()
    }

    private fun redo(st: State) {
        st.group?.end(); st.group = null
        try { if (st.undo.canRedo()) st.undo.redo() } catch (_: CannotRedoException) {}
        changed()
    }

    /** The menu for [c] in its current state (also used by tests). */
    fun menuFor(c: JTextComponent): JPopupMenu {
        val st = c.getClientProperty(STATE) as? State ?: State().also { c.putClientProperty(STATE, it) }
        return build(c, st)
    }

    private fun build(c: JTextComponent, st: State): JPopupMenu {
        st.group?.end(); st.group = null // an open typing group cannot be undone until it is closed
        val menu = JPopupMenu()
        val secret = c is JPasswordField
        val editable = c.isEditable && c.isEnabled
        val hasSel = !secret && c.selectionStart != c.selectionEnd
        fun item(text: String, key: KeyStroke?, enabled: Boolean, run: () -> Unit) = JMenuItem(text).apply {
            name = text; isEnabled = enabled; accelerator = key
            addActionListener { run(); c.requestFocusInWindow() }
        }
        val pasteable = editable && runCatching { Toolkit.getDefaultToolkit().systemClipboard.isDataFlavorAvailable(DataFlavor.stringFlavor) }.getOrDefault(false)
        if (!secret && editable) {
            menu.add(item("Undo", KeyStroke.getKeyStroke(KeyEvent.VK_Z, mask), st.undo.canUndo()) { undo(st) })
            menu.add(item("Redo", KeyStroke.getKeyStroke(KeyEvent.VK_Y, mask), st.undo.canRedo()) { redo(st) })
            menu.addSeparator()
            menu.add(item("Cut", KeyStroke.getKeyStroke(KeyEvent.VK_X, mask), hasSel) { c.cut() })
        }
        if (!secret) menu.add(item("Copy", KeyStroke.getKeyStroke(KeyEvent.VK_C, mask), hasSel) { c.copy() })
        if (editable) menu.add(item("Paste", KeyStroke.getKeyStroke(KeyEvent.VK_V, mask), pasteable) { c.paste() })
        if (!secret && editable) menu.add(item("Delete", KeyStroke.getKeyStroke(KeyEvent.VK_DELETE, 0), hasSel) { c.replaceSelection("") })
        menu.addSeparator()
        menu.add(item("Select All", KeyStroke.getKeyStroke(KeyEvent.VK_A, mask), c.document.length > 0) { c.selectAll() })
        return menu
    }

    private fun show(c: JTextComponent, st: State, x: Int, y: Int) {
        if (!c.isEnabled) return
        if (!c.hasFocus()) c.requestFocusInWindow()
        // a right-click outside the selection moves the caret there (like every text editor)
        val pos = c.viewToModel2D(java.awt.Point(x, y))
        val inSelection = !(c is JPasswordField) && c.selectionStart != c.selectionEnd && pos in c.selectionStart..c.selectionEnd
        if (!inSelection) c.caretPosition = pos.coerceIn(0, c.document.length)
        val menu = build(c, st)
        lastMenu = menu
        runCatching { menu.show(c, x, y) }
    }

    /** The menu shown last (for tests). */
    @Volatile var lastMenu: JPopupMenu? = null
        private set
}
