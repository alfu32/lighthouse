package lh.app.ui

import lh.app.vm.VarInfo
import lh.app.vm.VarOrigin
import lh.app.vm.VarTarget
import lh.app.vm.VarWrite
import lh.app.vm.VariableInspector
import lh.editor.VariableState
import java.awt.AWTEvent
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.Font
import java.awt.GraphicsEnvironment
import java.awt.MouseInfo
import java.awt.Point
import java.awt.Rectangle
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.awt.event.AWTEventListener
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JPasswordField
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.JToggleButton
import javax.swing.JWindow
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.UIManager
import javax.swing.text.JTextComponent

/**
 * The `{{variable}}` value reader/editor (as in Postman and Bruno): name, resolved value (and the expression when it differs),
 * where it comes from and what it shadows, with a reveal toggle and Copy for secrets; edit in place and Save to the scope that
 * defines it (or define it in another scope); for an undefined name, "Add to…". One window shared by the whole app, shown by
 * [VariableUi] on hover, Ctrl/Cmd+click or the keyboard shortcut.
 *
 * The window never takes focus by itself (it is focusable but does not auto-request focus, so typing in the editor goes on); a click
 * in a field gives it the focus. A hover popover closes when the pointer leaves it, but never while a popup of its own (the scope
 * drop-down, a menu, a tooltip) is showing or under the pointer; once the user has changed the scope, typed, revealed a secret or
 * focused a field it is pinned until Save/Add, Escape or a press genuinely elsewhere, and an unsaved draft (scope and value) is
 * restored when the same name is opened again in the same editor.
 */
class VariablePopover {
    private var win: JWindow? = null
    private var inspector: VariableInspector? = null
    private var name: String = ""
    private var anchor: Rectangle = Rectangle()
    private var pinned = false
    private var reveal = false
    private var status: String? = null
    private var statusError = false
    private val hideTimer = Timer(300) { if (!pointerInside() && !pinned && !ownPopupShowing()) hide() }.apply { isRepeats = false }

    /** The user changed the scope, typed, revealed a secret or focused a field: the popover stays until Save/Add, Escape or a press elsewhere. */
    private var interacted = false
    private var captureDraft: (() -> Draft)? = null
    private var restoring: Draft? = null
    private var owner: Component? = null
    /** Unsaved input of popovers that were closed (one per name, for the editor it was typed in): restored when reopened there. */
    private val drafts = HashMap<String, Draft>()

    private class Draft(val owner: java.lang.ref.WeakReference<Component?>, val scope: VarTarget?, val value: String, val secret: Boolean)

    /** The window while it is showing (tests look components up in it). */
    val window: JWindow? get() = win?.takeIf { it.isShowing }
    val showingName: String? get() = window?.let { name }
    val isShowing: Boolean get() = window != null

    private val globalListener = AWTEventListener { e -> onGlobal(e) }

    /**
     * Opens the popover for [name] below [anchorOnScreen] (the reference's box in screen coordinates). [pinned] (Ctrl+click or the
     * shortcut) keeps it open when the pointer leaves; a hover does not.
     */
    fun show(inspector: VariableInspector, name: String, anchorOnScreen: Rectangle, owner: Component?, pinned: Boolean) {
        if (isShowing && this.name == name && this.anchor == anchorOnScreen) { this.pinned = this.pinned || pinned; hideTimer.stop(); return }
        if (isShowing && this.pinned && !pinned && this.name == name) return
        hideNow()
        this.inspector = inspector
        this.owner = owner
        this.restoring = drafts[name]?.takeIf { it.owner.get() === owner }
        this.interacted = false
        this.captureDraft = null
        this.name = name
        this.anchor = anchorOnScreen
        this.pinned = pinned
        this.reveal = false
        this.status = null
        val w = JWindow(owner?.let { SwingUtilities.getWindowAncestor(it) })
        w.name = "var-popover"
        w.isAutoRequestFocus = false // focusable, but it only takes the focus when a field in it is clicked or by keyboard
        w.focusableWindowState = true
        win = w
        render()
        Toolkit.getDefaultToolkit().addAWTEventListener(globalListener, AWTEvent.MOUSE_EVENT_MASK or AWTEvent.KEY_EVENT_MASK)
        w.isVisible = true
        if (restoring != null) interacted = true
        restoring = null
    }

    /** The pointer left the reference it rested on: close unless the pointer went into the popover or it is pinned. */
    fun leaveReference() { if (isShowing && !pinned) hideTimer.restart() }

    fun hide() { hideNow() }

    private fun hideNow() {
        hideTimer.stop()
        if (interacted && win != null) captureDraft?.invoke()?.let { drafts[name] = it }
        interacted = false; captureDraft = null
        Toolkit.getDefaultToolkit().removeAWTEventListener(globalListener)
        win?.let { it.isVisible = false; it.dispose() }
        win = null
    }

    /** Something the user did inside the popover: it is pinned now (moving the pointer away no longer closes it). */
    private fun touched() { interacted = true; pinned = true; hideTimer.stop() }

    private fun pointerInside(): Boolean {
        val w = win ?: return false
        val p = runCatching { MouseInfo.getPointerInfo()?.location }.getOrNull() ?: return false
        val b = Rectangle(w.bounds).apply { grow(4, 4) }
        if (b.contains(p) || Rectangle(anchor).contains(p)) return true
        // the drop-down of a combo box and other windows owned by the popover extend beyond its bounds
        return ownedWindows(w).any { it.isShowing && it.bounds.contains(p) }
    }

    private fun ownedWindows(w: java.awt.Window): List<java.awt.Window> = w.ownedWindows.flatMap { listOf(it) + ownedWindows(it) }

    /** A drop-down, context menu or tooltip of the popover is open: the popover stays whatever the pointer does. */
    private fun ownPopupShowing(): Boolean {
        val w = win ?: return false
        var found = false
        fun walk(c: Component) {
            if (c is JComboBox<*> && c.isPopupVisible) found = true
            if (c is javax.swing.JComponent) c.componentPopupMenu?.takeIf { it.isShowing }?.let { found = true }
            if (c is java.awt.Container) c.components.forEach { walk(it) }
        }
        walk(w.contentPane)
        return found || ownedWindows(w).any { it.isShowing }
    }

    /** Whether [c] belongs to the popover: below its window, or in a popup (drop-down, menu, tooltip) whose invoker does. */
    private fun belongs(c: Component?): Boolean {
        val w = win ?: return false
        var p: Component? = c
        var guard = 0
        while (p != null && guard++ < 200) {
            if (p === w) return true
            p = when {
                p is javax.swing.JPopupMenu -> p.invoker ?: p.parent
                p is javax.swing.JToolTip -> p.component ?: p.parent
                p is java.awt.Window -> p.owner
                else -> p.parent
            }
        }
        return false
    }

    private fun onGlobal(e: AWTEvent) {
        val w = win ?: return
        val src = e.source as? Component ?: return
        val inside = belongs(src)
        when (e.id) {
            MouseEvent.MOUSE_PRESSED -> if (!inside) hide()
            MouseEvent.MOUSE_EXITED -> if (inside && !pinned) hideTimer.restart()
            MouseEvent.MOUSE_ENTERED -> if (inside) hideTimer.stop()
            KeyEvent.KEY_PRESSED -> if ((e as KeyEvent).keyCode == KeyEvent.VK_ESCAPE && !ownPopupShowing()) { interacted = false; drafts.remove(name); hide() }
            KeyEvent.KEY_TYPED -> if (!inside && !(e as KeyEvent).isControlDown && !e.isMetaDown && !e.isAltDown) hide()
        }
    }

    // ---- content ----------------------------------------------------------------------------------------

    private fun render() {
        val w = win ?: return
        val insp = inspector ?: return
        val info = runCatching { insp.inspect(name) }.getOrElse { VarInfo(name, VariableState.Unresolved, null, note = "Could not read the variable: ${it.message}") }
        val body = JPanel().apply {
            name = "var-popover-body"
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(UIManager.getColor("Component.borderColor") ?: Color.GRAY),
                BorderFactory.createEmptyBorder(8, 10, 8, 10),
            )
            background = UIManager.getColor("Panel.background")
        }
        body.add(header(info))
        when {
            info.deferred -> body.add(deferredSection(info))
            !info.defined && info.value == null -> body.add(addSection(insp, info))
            else -> body.add(valueSection(insp, info))
        }
        if (info.problem != null) body.add(note("⚠ ${info.problem}", warn = true))
        if (info.note != null) body.add(note(info.note))
        if (info.shadows.isNotEmpty()) body.add(shadowSection(info))
        VariableUi.showAllScopes?.takeIf { !info.name.startsWith("kp:", true) }?.let { open ->
            body.add(JButton("Show all scopes").apply {
                name = "var-popover-all-scopes"
                toolTipText = "Open the Variables tab: every scope that defines this name, and which one wins"
                putClientProperty("JButton.buttonType", "borderless"); isFocusable = false
                alignmentX = Component.LEFT_ALIGNMENT
                addActionListener { val n = info.name; hide(); open(n) }
            })
        }
        status?.let { body.add(note(it, warn = statusError).apply { name = "var-popover-status" }) }
        w.contentPane = body
        w.pack()
        val size = w.size
        w.size = Dimension(size.width.coerceIn(300, 460), size.height)
        w.location = placement(w.size)
        w.revalidate()
    }

    private fun placement(size: Dimension): Point {
        val screen = GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds
        var x = anchor.x
        var y = anchor.y + anchor.height + 2
        if (y + size.height > screen.y + screen.height) y = (anchor.y - size.height - 2).coerceAtLeast(screen.y)
        if (x + size.width > screen.x + screen.width) x = (screen.x + screen.width - size.width).coerceAtLeast(screen.x)
        return Point(x, y)
    }

    private fun stateColor(state: VariableState): Color = Themes.palette().syntax.variableColor(state)

    private fun header(info: VarInfo): JComponent = JPanel(BorderLayout(8, 0)).apply {
        isOpaque = false
        alignmentX = Component.LEFT_ALIGNMENT
        add(JLabel(info.name).apply {
            name = "var-popover-name"
            font = CodeFonts.font(font.size, Font.BOLD)
            foreground = stateColor(info.state)
        }, BorderLayout.CENTER)
        val badge = when {
            info.defined -> info.originDetail.ifBlank { info.origin!!.label }
            else -> "not defined"
        }
        add(JLabel(badge).apply { name = "var-popover-scope"; foreground = Themes.muted(); font = font.deriveFont(font.size2D - 1f) }, BorderLayout.EAST)
        border = BorderFactory.createEmptyBorder(0, 0, 6, 0)
        maximumSize = Dimension(Int.MAX_VALUE, preferredSize.height)
    }

    private fun note(text: String, warn: Boolean = false): JComponent = JTextArea(text).apply {
        isEditable = false; isFocusable = false; lineWrap = true; wrapStyleWord = true; isOpaque = false
        font = font.deriveFont(font.size2D - 1f)
        foreground = if (warn) Color(0xcf222e).takeIf { !Themes.dark } ?: Color(0xf48771) else Themes.muted()
        border = BorderFactory.createEmptyBorder(4, 0, 0, 0)
        alignmentX = Component.LEFT_ALIGNMENT
        columns = 30
    }

    private fun row(main: JComponent, vararg trailing: JComponent): JComponent = JPanel(BorderLayout(4, 0)).apply {
        isOpaque = false
        alignmentX = Component.LEFT_ALIGNMENT
        add(main, BorderLayout.CENTER)
        if (trailing.isNotEmpty()) add(Box.createHorizontalBox().apply { trailing.forEach { add(it) } }, BorderLayout.EAST)
        border = BorderFactory.createEmptyBorder(3, 0, 0, 0)
    }

    private fun small(text: String) = JLabel(text).apply { foreground = Themes.muted(); font = font.deriveFont(font.size2D - 1f); alignmentX = Component.LEFT_ALIGNMENT }

    private fun field(secret: Boolean, text: String, editable: Boolean, fieldName: String): JTextField {
        val f: JTextField = if (secret) JPasswordField(text).apply { echoChar = if (reveal) 0.toChar() else '•' } else JTextField(text)
        f.name = fieldName
        f.isEditable = editable
        f.font = Themes.monospace(f.font.size)
        f.columns = 28
        f.caretPosition = 0
        // clicking into the popover makes it focusable: it never takes focus on its own
        f.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                win?.let { w -> if (!w.focusableWindowState) { w.focusableWindowState = true; w.toFront() }; w.requestFocus() }
                f.requestFocusInWindow()
                pinned = true
                touched()
            }
        })
        f.addFocusListener(object : java.awt.event.FocusAdapter() { override fun focusGained(e: java.awt.event.FocusEvent) { if (editable) touched() } })
        return f
    }

    /** What the scope combo needs besides the list: pin and focus the value field after a choice, pin while the drop-down is open. */
    private fun wireCombo(combo: JComboBox<*>, value: JTextField) {
        combo.isFocusable = true
        combo.addPopupMenuListener(object : javax.swing.event.PopupMenuListener {
            override fun popupMenuWillBecomeVisible(e: javax.swing.event.PopupMenuEvent) { touched() }
            override fun popupMenuWillBecomeInvisible(e: javax.swing.event.PopupMenuEvent) { touched() }
            override fun popupMenuCanceled(e: javax.swing.event.PopupMenuEvent) {}
        })
        combo.addActionListener {
            touched()
            // the choice made, the next thing is the value
            win?.let { w -> if (!w.focusableWindowState) { w.focusableWindowState = true; w.toFront() } }
            SwingUtilities.invokeLater { value.requestFocusInWindow() }
        }
        val changed = object : javax.swing.event.DocumentListener {
            override fun insertUpdate(e: javax.swing.event.DocumentEvent) { touched() }
            override fun removeUpdate(e: javax.swing.event.DocumentEvent) { touched() }
            override fun changedUpdate(e: javax.swing.event.DocumentEvent) {}
        }
        value.document.addDocumentListener(changed)
    }

    private fun saved() { drafts.remove(name); interacted = false; captureDraft = null }

    private fun textOf(f: JTextComponent): String = if (f is JPasswordField) String(f.password) else f.text

    private fun revealToggle(onChange: (Boolean) -> Unit): JToggleButton = JToggleButton("👁").apply {
        name = "var-popover-reveal"
        toolTipText = "Show / hide the value"
        isSelected = reveal
        isFocusable = false
        putClientProperty("JButton.buttonType", "toolBar")
        addActionListener { reveal = isSelected; onChange(reveal); touched() }
    }

    private fun copyButton(text: () -> String): JButton = JButton("Copy").apply {
        name = "var-popover-copy"
        isFocusable = false
        addActionListener {
            Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text()), null)
            status("Copied", error = false, rerender = false)
        }
    }

    private fun status(text: String, error: Boolean, rerender: Boolean = true) {
        status = text; statusError = error
        if (rerender) render() else win?.let { w ->
            (w.contentPane.components.firstOrNull { it.name == "var-popover-status" } as? JTextArea)?.text = text
        }
    }

    private fun valueSection(insp: VariableInspector, info: VarInfo): JComponent {
        val box = Box.createVerticalBox().apply { alignmentX = Component.LEFT_ALIGNMENT }
        val editable = info.editTarget != null
        val shown = info.value.orEmpty()
        if (info.raw != null) {
            box.add(small("Resolved value"))
            val resolved = field(info.secret, shown, false, "var-popover-resolved")
            val resolvedEye = revealToggle { r -> (resolved as? JPasswordField)?.echoChar = if (r) 0.toChar() else '•' }
            box.add(row(resolved, *listOfNotNull(resolvedEye.takeIf { info.secret }, copyButton { shown }).toTypedArray()))
            box.add(Box.createVerticalStrut(4))
            box.add(small("Defined as"))
        } else box.add(small(if (editable) "Value" else "Value (read-only)"))
        val edit = field(info.secret, info.raw ?: shown, editable, "var-popover-value")
        val eye = revealToggle { r -> (edit as? JPasswordField)?.echoChar = if (r) 0.toChar() else '•' }
        if (info.raw != null) box.add(row(edit)) else box.add(row(edit, *listOfNotNull(eye.takeIf { info.secret }, copyButton { textOf(edit) }).toTypedArray()))
        if (editable) {
            val targets = insp.targets()
            val current = info.editTarget
            val combo = JComboBox(targets.toTypedArray()).apply {
                name = "var-popover-scope-select"
                renderer = javax.swing.DefaultListCellRenderer().let { base ->
                    javax.swing.ListCellRenderer { l, v, i, s, f -> base.getListCellRendererComponent(l, (v as? VarTarget)?.label.orEmpty(), i, s, f) }
                }
                selectedItem = restoring?.scope?.takeIf { it in targets } ?: targets.firstOrNull { it == current } ?: targets.firstOrNull { it.origin == current?.origin }
            }
            val save = JButton("Save").apply {
                name = "var-popover-save"
                isFocusable = false
                addActionListener {
                    val target = combo.selectedItem as? VarTarget ?: return@addActionListener
                    val result = insp.write(target, info.name, textOf(edit))
                    if (result is VarWrite.Failed) status(result.message, error = true)
                    else { saved(); status("Saved to ${target.label}", error = false) }
                }
            }
            restoring?.let { edit.text = it.value; edit.caretPosition = edit.text.length }
            wireCombo(combo, edit)
            captureDraft = { Draft(java.lang.ref.WeakReference(owner), combo.selectedItem as? VarTarget, textOf(edit), false) }
            box.add(Box.createVerticalStrut(6))
            val saveRow = JPanel(BorderLayout(6, 0)).apply { isOpaque = false; alignmentX = Component.LEFT_ALIGNMENT }
            saveRow.add(JLabel("Save to").apply { foreground = Themes.muted() }, BorderLayout.WEST)
            saveRow.add(combo, BorderLayout.CENTER)
            saveRow.add(save, BorderLayout.EAST)
            box.add(saveRow)
            box.add(small("Another scope defines it there and shadows this one.").apply { border = BorderFactory.createEmptyBorder(2, 0, 0, 0) })
            edit.addActionListener { save.doClick() }
        }
        return box
    }

    private fun deferredSection(info: VarInfo): JComponent {
        val box = Box.createVerticalBox().apply { alignmentX = Component.LEFT_ALIGNMENT }
        val resolved = field(true, "", false, "var-popover-value").apply { isVisible = false }
        val eye = revealToggle { r -> (resolved as? JPasswordField)?.echoChar = if (r) 0.toChar() else '•' }.apply { isVisible = false }
        val copy = copyButton { textOf(resolved) }.apply { isVisible = false }
        val resolve = JButton("Resolve").apply {
            name = "var-popover-resolve"
            isFocusable = false
            toolTipText = "Reads this KeePass entry now (hovering never does)"
            addActionListener {
                val v = inspector?.resolveKeePass(name)
                if (v == null) status("Could not resolve: the database is locked or the entry was not found.", error = true)
                else {
                    resolved.text = v
                    resolved.isVisible = true; eye.isVisible = true; copy.isVisible = true; isVisible = false
                    win?.pack()
                }
            }
        }
        box.add(row(resolved, eye, copy, resolve))
        return box
    }

    private fun addSection(insp: VariableInspector, info: VarInfo): JComponent {
        val box = Box.createVerticalBox().apply { alignmentX = Component.LEFT_ALIGNMENT }
        if (!info.name.startsWith("kp:", true) && !info.name.startsWith("$")) {
            val targets = insp.targets()
            val combo = JComboBox(targets.toTypedArray()).apply {
                name = "var-popover-add-scope"
                renderer = javax.swing.DefaultListCellRenderer().let { base ->
                    javax.swing.ListCellRenderer { l, v, i, s, f -> base.getListCellRendererComponent(l, (v as? VarTarget)?.label.orEmpty(), i, s, f) }
                }
                selectedItem = restoring?.scope?.takeIf { it in targets } ?: insp.defaultAddTarget()
            }
            val value = field(false, "", true, "var-popover-add-value")
            val secret = JCheckBox("Secret").apply { name = "var-popover-add-secret"; isOpaque = false; isFocusable = false }
            val add = JButton("Add").apply {
                name = "var-popover-add"
                isFocusable = false
                addActionListener {
                    val target = combo.selectedItem as? VarTarget ?: return@addActionListener
                    val result = insp.write(target, info.name, textOf(value), secret.isSelected)
                    if (result is VarWrite.Failed) status(result.message, error = true)
                    else { saved(); status("Added to ${target.label}", error = false) }
                }
            }
            restoring?.let { value.text = it.value; value.caretPosition = value.text.length; secret.isSelected = it.secret }
            wireCombo(combo, value)
            secret.addActionListener { touched() }
            captureDraft = { Draft(java.lang.ref.WeakReference(owner), combo.selectedItem as? VarTarget, textOf(value), secret.isSelected) }
            box.add(small("Add to"))
            box.add(row(combo))
            box.add(small("Value").apply { border = BorderFactory.createEmptyBorder(4, 0, 0, 0) })
            box.add(row(value, secret, add))
            value.addActionListener { add.doClick() }
        }
        return box
    }

    private fun shadowSection(info: VarInfo): JComponent {
        val box = Box.createVerticalBox().apply { alignmentX = Component.LEFT_ALIGNMENT; name = "var-popover-shadows" }
        box.add(small("Shadows").apply { border = BorderFactory.createEmptyBorder(6, 0, 0, 0) })
        info.shadows.forEach { s ->
            val v = if (s.secret) VarInfo.MASK else s.value.take(80)
            box.add(JLabel("${s.detail} = $v").apply { font = Themes.monospace(font.size - 1); foreground = Themes.muted(); alignmentX = Component.LEFT_ALIGNMENT })
        }
        return box
    }
}

