package lh.app.ui

import lh.editor.CodeEditor
import lh.editor.Completion
import lh.editor.VariableActivation
import lh.editor.VariableCompletionRequest
import lh.editor.VariableHook
import lh.editor.VariableState
import lh.editor.VariableTrigger
import java.awt.AWTEvent
import java.awt.Color
import java.awt.Component
import java.awt.Container
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Point
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.Toolkit
import java.awt.event.ActionEvent
import java.awt.event.HierarchyEvent
import java.awt.event.InputEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseMotionAdapter
import java.util.Collections
import java.util.WeakHashMap
import javax.swing.AbstractAction
import javax.swing.DefaultListCellRenderer
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPasswordField
import javax.swing.JTable
import javax.swing.JWindow
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.table.TableCellRenderer
import javax.swing.text.DefaultHighlighter
import javax.swing.text.JTextComponent

/** A `{{name}}` in a string: [start] is the `{{`, [end] is just past the `}}`. */
data class VariableSpan(val start: Int, val end: Int, val name: String)

/**
 * `{{variable}}` highlighting, hover value popover and `{{` completion for every place that takes interpolated text, as ONE
 * component: single-line fields (JTextField...), key/value table cells, and the code editors.
 *
 * A container is [attach]ed once with the [VariableSupport] of what it edits (a request tab, a collection/folder settings tab);
 * every text component, table and [CodeEditor] below it, now or added later (cards, lazily built forms), is found and wired by
 * itself. Components look the support up when they use it, so replacing it (the KeePass binding changed) needs no re-install.
 */
object VariableUi {
    /** Opens the Variables tab on a name ("Show all scopes" in the popover); set by the main window. */
    @Volatile var showAllScopes: ((String) -> Unit)? = null

    private const val SUPPORT_KEY = "lh.var.support"
    private const val INSTALLED_KEY = "lh.var.installed"
    /** Client property that opts a component (and nothing below it) out of variable handling. */
    const val OFF_KEY = "lh.var.off"

    /** The one popover of the app. */
    val popover = VariablePopover()

    private val installed: MutableSet<Component> = Collections.newSetFromMap(WeakHashMap())
    private var listening = false

    // ---- discovery ------------------------------------------------------------------------------------------

    /** Makes [support] the variable source of [root] and everything below it, replacing an earlier one. */
    fun attach(root: JComponent, support: VariableSupport) {
        root.putClientProperty(SUPPORT_KEY, support)
        listenForNewComponents()
        walk(root) { ensureInstalled(it) }
        refreshAll()
    }

    fun supportFor(c: Component?): VariableSupport? {
        var p: Component? = c
        while (p != null) {
            (p as? JComponent)?.getClientProperty(SUPPORT_KEY)?.let { return it as? VariableSupport }
            p = p.parent
        }
        return null
    }

    private fun walk(c: Component, f: (Component) -> Unit) {
        f(c)
        if (c is Container) c.components.forEach { walk(it, f) }
    }

    private fun listenForNewComponents() {
        if (listening) return
        listening = true
        Toolkit.getDefaultToolkit().addAWTEventListener({ e ->
            if (e is HierarchyEvent && e.id == HierarchyEvent.HIERARCHY_CHANGED &&
                (e.changeFlags and (HierarchyEvent.DISPLAYABILITY_CHANGED or HierarchyEvent.PARENT_CHANGED).toLong()) != 0L
            ) ensureInstalled(e.component)
        }, AWTEvent.HIERARCHY_EVENT_MASK)
    }

    private fun optedOut(c: Component): Boolean {
        var p: Component? = c
        while (p != null) { if ((p as? JComponent)?.getClientProperty(OFF_KEY) == true) return true; p = p.parent }
        return false
    }

    private fun ensureInstalled(c: Component) {
        if (c !is JComponent || c.getClientProperty(INSTALLED_KEY) != null) return
        when (c) {
            is JPasswordField -> return
            is JTextComponent -> if (c is javax.swing.JEditorPane) return
            is JTable, is CodeEditor -> Unit
            else -> return
        }
        val support = supportFor(c) ?: return
        if (optedOut(c)) return
        when (c) {
            is JTextComponent -> install(c)
            is JTable -> install(c)
            is CodeEditor -> install(c, support)
        }
    }

    /** Repaints every highlighted component against the current variables (after a save, an environment switch...). */
    fun refreshAll() {
        installed.toList().forEach { c ->
            when (c) {
                is CodeEditor -> supportFor(c)?.let { c.setVariableHook(it.hook) }
                else -> c.repaint()
            }
        }
    }

    // ---- hover / activation ----------------------------------------------------------------------------------

    fun spans(text: String, pattern: Regex = VariableHook.DEFAULT_PATTERN): List<VariableSpan> {
        if (!text.contains("{{")) return emptyList()
        return pattern.findAll(text).mapNotNull { m ->
            val name = m.groupValues.getOrNull(1)?.trim().orEmpty()
            if (name.isEmpty()) null else VariableSpan(m.range.first, m.range.last + 1, name)
        }.toList()
    }

    private fun activate(c: Component, name: String, boxInC: Rectangle, trigger: VariableTrigger) {
        val inspector = supportFor(c)?.inspector ?: return
        val origin = Point(boxInC.x, boxInC.y)
        SwingUtilities.convertPointToScreen(origin, c)
        popover.show(inspector, name, Rectangle(origin.x, origin.y, boxInC.width, boxInC.height), c, pinned = trigger != VariableTrigger.Hover)
    }

    private fun stateColor(state: VariableState): Color = Themes.palette().syntax.variableColor(state)

    // ---- code editors ----------------------------------------------------------------------------------------

    private fun install(e: CodeEditor, support: VariableSupport) {
        e.putClientProperty(INSTALLED_KEY, true)
        installed += e
        e.setVariableHook(support.hook)
        if (support.inspector == null) return
        e.onVariableActivated = { a: VariableActivation -> activate(e, a.name, a.anchor, a.trigger) }
        e.onVariableHoverEnded = { popover.leaveReference() }
        e.onVariableCompletion = { r: VariableCompletionRequest -> supportFor(e)?.completions(r.prefix).orEmpty() }
    }

    // ---- single-line / text components -----------------------------------------------------------------------

    private class Highlighter(private val c: JTextComponent) : DefaultHighlighter() {
        override fun paint(g: Graphics) {
            val doc = c.document
            if (doc.length in 3..200_000) {
                val text = runCatching { doc.getText(0, doc.length) }.getOrNull().orEmpty()
                val support = supportFor(c)
                if (support != null && text.contains("{{")) {
                    val g2 = g.create() as Graphics2D
                    try {
                        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                        for (s in spans(text)) paintChip(g2, s, support.stateOf(s.name))
                    } finally { g2.dispose() }
                }
            }
            super.paint(g)
        }

        private fun paintChip(g: Graphics2D, s: VariableSpan, state: VariableState) {
            val a = runCatching { c.modelToView2D(s.start) }.getOrNull() ?: return
            val b = runCatching { c.modelToView2D(s.end) }.getOrNull() ?: return
            if (a.y != b.y) return // wrapped across lines: skipped, the text colour still tells
            val col = stateColor(state)
            g.color = Color(col.red, col.green, col.blue, if (Themes.dark) 70 else 55)
            g.fillRoundRect(a.x.toInt(), a.y.toInt() + 1, (b.x - a.x).toInt().coerceAtLeast(2), a.height.toInt() - 2, 5, 5)
            g.color = Color(col.red, col.green, col.blue, 190)
            g.fillRect(a.x.toInt() + 1, (a.y + a.height).toInt() - 2, (b.x - a.x).toInt().coerceAtLeast(2) - 2, 1)
        }
    }

    private fun spanAt(c: JTextComponent, p: Point): VariableSpan? {
        val doc = c.document
        if (doc.length < 4) return null
        val text = runCatching { doc.getText(0, doc.length) }.getOrNull() ?: return null
        val spans = spans(text)
        if (spans.isEmpty()) return null
        return spans.firstOrNull { s ->
            val a = runCatching { c.modelToView2D(s.start) }.getOrNull() ?: return@firstOrNull false
            val b = runCatching { c.modelToView2D(s.end) }.getOrNull() ?: return@firstOrNull false
            p.x >= a.x && p.x < b.x && p.y >= a.y && p.y < a.y + a.height
        }
    }

    private fun boxOf(c: JTextComponent, s: VariableSpan): Rectangle {
        val a = c.modelToView2D(s.start)
        val b = c.modelToView2D(s.end)
        return Rectangle(a.x.toInt(), a.y.toInt(), (b.x - a.x).toInt().coerceAtLeast(1), a.height.toInt())
    }

    private fun install(c: JTextComponent) {
        c.putClientProperty(INSTALLED_KEY, true)
        installed += c
        c.highlighter = Highlighter(c)

        var hovered: VariableSpan? = null
        val timer = Timer(350) {
            val s = hovered
            if (s != null && c.isShowing && supportFor(c)?.inspector != null) {
                runCatching { activate(c, s.name, boxOf(c, s), VariableTrigger.Hover) }
            }
        }.apply { isRepeats = false }
        var down = false
        c.addMouseMotionListener(object : MouseMotionAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                val s = spanAt(c, e.point)
                if (s == null) { if (hovered != null) { hovered = null; timer.stop(); popover.leaveReference() }; return }
                if (s == hovered) return
                hovered = s
                if (!down) timer.restart()
            }
            override fun mouseDragged(e: MouseEvent) { timer.stop() }
        })
        c.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                down = true; timer.stop()
                val menu = (e.modifiersEx and Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx) != 0
                if (menu && e.button == MouseEvent.BUTTON1) spanAt(c, e.point)?.let { s ->
                    activate(c, s.name, boxOf(c, s), VariableTrigger.Click)
                    e.consume()
                }
            }
            override fun mouseReleased(e: MouseEvent) { down = false }
            override fun mouseExited(e: MouseEvent) { if (hovered != null) { hovered = null; timer.stop(); popover.leaveReference() } }
        })
        // keyboard: Ctrl+Shift+Space or Alt+Enter with the caret inside the reference
        val act = object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent) {
                val caret = c.caretPosition
                val text = c.text
                spans(text).firstOrNull { caret in it.start..it.end }?.let { activate(c, it.name, boxOf(c, it), VariableTrigger.Key) }
            }
        }
        c.actionMap.put("lh.var.show", act)
        c.inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, InputEvent.CTRL_DOWN_MASK or InputEvent.SHIFT_DOWN_MASK), "lh.var.show")
        c.inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, InputEvent.ALT_DOWN_MASK), "lh.var.show")
        TextCompletion(c)
    }

    // ---- completion for text components ----------------------------------------------------------------------

    /** `{{` completion list under the caret of a single-line component (the code editors have their own). */
    private class TextCompletion(private val c: JTextComponent) {
        private val list = JList<Completion>().apply {
            name = "var-completion-list"
            visibleRowCount = 8
            cellRenderer = object : DefaultListCellRenderer() {
                override fun getListCellRendererComponent(l: JList<*>?, v: Any?, i: Int, s: Boolean, f: Boolean): Component {
                    val item = v as Completion
                    return super.getListCellRendererComponent(l, "<html><b>${esc(item.label)}</b> &nbsp;<font color='gray'>${esc(item.detail)}</font></html>", i, s, f)
                }
            }
        }
        private var window: JWindow? = null
        private var nameStart = 0
        private var closed = false
        private var pending = false

        private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;")

        init {
            c.document.addDocumentListener(object : DocumentListener {
                override fun insertUpdate(e: DocumentEvent) { schedule() }
                override fun removeUpdate(e: DocumentEvent) { if (window != null) schedule() }
                override fun changedUpdate(e: DocumentEvent) {}
            })
            c.addKeyListener(object : KeyAdapter() {
                override fun keyPressed(e: KeyEvent) {
                    val w = window
                    if (w == null) {
                        if (lh.editor.EditorKeymap.match(e, lh.editor.EditorKeymap.isMac)?.action == lh.editor.EditorAction.COMPLETE) { update(force = true); e.consume() }
                        return
                    }
                    when (e.keyCode) {
                        KeyEvent.VK_DOWN -> { list.selectedIndex = (list.selectedIndex + 1).coerceAtMost(list.model.size - 1); e.consume() }
                        KeyEvent.VK_UP -> { list.selectedIndex = (list.selectedIndex - 1).coerceAtLeast(0); e.consume() }
                        KeyEvent.VK_ENTER, KeyEvent.VK_TAB -> { apply(list.selectedValue); e.consume() }
                        KeyEvent.VK_ESCAPE -> { hide(); e.consume() }
                    }
                }
            })
            c.addFocusListener(object : java.awt.event.FocusAdapter() { override fun focusLost(e: java.awt.event.FocusEvent) { hide() } })
            list.onClick(allowModifiers = true, target = { list.indexAt(it) }) { _, _, i -> apply(list.model.getElementAt(i as Int)) }
        }

        private fun schedule() {
            if (pending) return
            pending = true
            SwingUtilities.invokeLater { pending = false; update(force = false) }
        }

        /** Inside an unclosed `{{name`: where the name starts, what was typed, whether `}}` follows. */
        private fun context(): Triple<Int, String, Boolean>? {
            val text = c.text
            val caret = c.caretPosition.coerceIn(0, text.length)
            val before = text.substring(0, caret)
            val open = before.lastIndexOf("{{")
            if (open < 0 || before.lastIndexOf("}}") > open) return null
            val typed = before.substring(open + 2)
            if (typed.any { it == '{' || it == '}' || it == '\n' }) return null
            val lead = typed.length - typed.trimStart().length
            return Triple(open + 2 + lead, typed.trimStart(), text.substring(caret).trimStart().startsWith("}}"))
        }

        private fun update(force: Boolean) {
            val support = supportFor(c)
            val ctx = context()
            if (support?.inspector == null || ctx == null || !c.isShowing || (!force && !c.hasFocus())) { hide(); return }
            val items = support.completions(ctx.second)
            if (items.isEmpty()) { hide(); return }
            nameStart = ctx.first; closed = ctx.third
            list.setListData(items.toTypedArray())
            list.selectedIndex = 0
            val w = window ?: JWindow(SwingUtilities.getWindowAncestor(c)).also {
                it.focusableWindowState = false
                it.contentPane.add(javax.swing.JScrollPane(list))
                window = it
            }
            val r = runCatching { c.modelToView2D(c.caretPosition) }.getOrNull() ?: return
            val p = Point(r.x.toInt(), (r.y + r.height).toInt())
            SwingUtilities.convertPointToScreen(p, c)
            w.pack()
            w.setSize(w.width.coerceIn(260, 520), w.height.coerceAtMost(220))
            w.setLocation(p.x, p.y + 2)
            w.isVisible = true
        }

        private fun apply(item: Completion?) {
            item ?: return
            val caret = c.caretPosition
            val insert = item.insertText + if (closed) "" else "}}"
            c.document.remove(nameStart, caret - nameStart)
            c.document.insertString(nameStart, insert, null)
            hide()
        }

        private fun hide() { window?.let { it.isVisible = false; it.dispose() }; window = null }
    }

    // ---- tables ----------------------------------------------------------------------------------------------

    /** Paints `{{variables}}` of a cell in their state colour (a chip behind them, like the single-line fields). */
    private class CellRenderer(private val delegate: TableCellRenderer) : TableCellRenderer {
        private val label = object : JLabel() {
            var spans: List<VariableSpan> = emptyList()
            var support: VariableSupport? = null
            override fun paintComponent(g: Graphics) {
                super.paintComponent(g)
                val sup = support ?: return
                val ins = insets
                val fm = getFontMetrics(font)
                val g2 = g.create() as Graphics2D
                try {
                    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                    for (s in spans) {
                        val x = ins.left + fm.stringWidth(text.substring(0, s.start))
                        val w = fm.stringWidth(text.substring(s.start, s.end))
                        val col = stateColor(sup.stateOf(s.name))
                        g2.color = Color(col.red, col.green, col.blue, if (Themes.dark) 70 else 55)
                        g2.fillRoundRect(x, 2, w, height - 4, 5, 5)
                        g2.color = Color(col.red, col.green, col.blue, 190)
                        g2.fillRect(x + 1, height - 4, (w - 2).coerceAtLeast(1), 1)
                    }
                } finally { g2.dispose() }
            }
        }

        override fun getTableCellRendererComponent(t: JTable, v: Any?, sel: Boolean, foc: Boolean, r: Int, c: Int): Component {
            val comp = delegate.getTableCellRendererComponent(t, v, sel, foc, r, c)
            val src = comp as? JLabel ?: return comp
            val text = src.text.orEmpty()
            val support = supportFor(t)
            if (support == null || !text.contains("{{")) return comp
            label.apply {
                this.text = text; font = src.font; foreground = src.foreground; background = src.background; isOpaque = src.isOpaque
                border = src.border; horizontalAlignment = src.horizontalAlignment
                this.spans = spans(text); this.support = support
            }
            return label
        }
    }

    /** The variable under [p] (table coordinates) in a non-editing text cell, with its box. */
    private fun cellSpanAt(t: JTable, p: Point): Pair<VariableSpan, Rectangle>? {
        val row = t.rowAtPoint(p); val col = t.columnAtPoint(p)
        if (row < 0 || col < 0) return null
        if (t.isEditing && t.editingRow == row && t.editingColumn == col) return null
        val comp = t.prepareRenderer(t.getCellRenderer(row, col), row, col) as? JLabel ?: return null
        val text = comp.text.orEmpty()
        if (!text.contains("{{")) return null
        val rect = t.getCellRect(row, col, false)
        val fm = t.getFontMetrics(comp.font)
        val left = rect.x + comp.insets.left
        for (s in spans(text)) {
            val x0 = left + fm.stringWidth(text.substring(0, s.start))
            val x1 = left + fm.stringWidth(text.substring(0, s.end))
            if (p.x in x0 until x1) return s to Rectangle(x0, rect.y, x1 - x0, rect.height)
        }
        return null
    }

    private fun install(t: JTable) {
        t.putClientProperty(INSTALLED_KEY, true)
        installed += t
        val cols = t.columnModel
        for (i in 0 until cols.columnCount) {
            val col = cols.getColumn(i)
            if (t.getColumnClass(i) == java.lang.Boolean::class.java) continue
            val base = col.cellRenderer ?: t.getDefaultRenderer(t.getColumnClass(i))
            if (base !is CellRenderer) col.cellRenderer = CellRenderer(base)
        }
        var hovered: Pair<VariableSpan, Rectangle>? = null
        var hoveredCell: Pair<Int, Int>? = null
        val timer = Timer(350) {
            val h = hovered
            if (h != null && t.isShowing) activate(t, h.first.name, h.second, VariableTrigger.Hover)
        }.apply { isRepeats = false }
        t.addMouseMotionListener(object : MouseMotionAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                val h = cellSpanAt(t, e.point)
                val cell = h?.let { t.rowAtPoint(e.point) to t.columnAtPoint(e.point) }
                if (h == null) { if (hovered != null) { hovered = null; hoveredCell = null; timer.stop(); popover.leaveReference() }; return }
                if (h.first == hovered?.first && cell == hoveredCell) return
                hovered = h; hoveredCell = cell
                timer.restart()
            }
            override fun mouseDragged(e: MouseEvent) { timer.stop() }
        })
        t.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                timer.stop()
                val menu = (e.modifiersEx and Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx) != 0
                if (menu && e.button == MouseEvent.BUTTON1) cellSpanAt(t, e.point)?.let { (s, box) ->
                    activate(t, s.name, box, VariableTrigger.Click)
                    e.consume()
                }
            }
            override fun mouseExited(e: MouseEvent) { if (hovered != null) { hovered = null; hoveredCell = null; timer.stop(); popover.leaveReference() } }
        })
        // keyboard: the first variable of the selected cell
        val act = object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent) {
                val r = t.selectedRow; val c = t.selectedColumn
                if (r < 0 || c < 0) return
                val comp = t.prepareRenderer(t.getCellRenderer(r, c), r, c) as? JLabel ?: return
                val text = comp.text.orEmpty()
                val s = spans(text).firstOrNull() ?: return
                val rect = t.getCellRect(r, c, false)
                val fm = t.getFontMetrics(comp.font)
                val x0 = rect.x + comp.insets.left + fm.stringWidth(text.substring(0, s.start))
                activate(t, s.name, Rectangle(x0, rect.y, fm.stringWidth(text.substring(s.start, s.end)), rect.height), VariableTrigger.Key)
            }
        }
        t.actionMap.put("lh.var.show", act)
        t.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, InputEvent.CTRL_DOWN_MASK or InputEvent.SHIFT_DOWN_MASK), "lh.var.show")
    }
}
