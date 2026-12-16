package lh.app.ui

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import lh.editor.TextHints
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.awt.event.ActionEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import javax.swing.AbstractAction
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JMenuItem
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JScrollBar
import javax.swing.JTextField
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.UIManager

/**
 * Read-only hex viewer for a [ByteSource] (a byte array or a file): offset column, bytes in groups of 8, ASCII column.
 *
 * Only the visible rows are read and painted, so a 100 MB body scrolls as fast as a small one. The vertical scrollbar is the view's own
 * (a row index, not a pixel offset), which keeps working past the pixel range Swing's viewport can address. Selection by mouse and keyboard
 * highlights both columns; Ctrl+C copies hex, the context menu offers text, base64 and a C array. Ctrl+G goes to an offset, Ctrl+F finds
 * bytes or text in a background coroutine that can be cancelled.
 */
class HexView(private val withActions: Boolean = true) : JPanel(BorderLayout()) {
    private val canvas = Canvas()
    private val bar = JScrollBar(JScrollBar.VERTICAL).apply { unitIncrement = 1 }
    private val info = JLabel(" ")
    private val inspector = JLabel(" ")
    private val inspector2 = JLabel(" ")
    private val perRow = JComboBox(arrayOf(8, 16, 32)).apply { name = "hex-bytes-per-row"; selectedItem = 16; toolTipText = "Bytes per row" }
    private val findField = JTextField(24).apply { name = "hex-find-field"; toolTipText = "Hex bytes (DE AD BE EF) or text" }
    private val findMode = JComboBox(arrayOf("Hex", "Text (UTF-8)", "Text (Latin-1)")).apply { name = "hex-find-mode" }
    private val findStatus = JLabel(" ")
    private val findCancel = JButton("Cancel").apply { isVisible = false }
    private val findBar = JPanel(FlowLayout(FlowLayout.LEFT, 6, 2))

    private var source: ByteSource? = null
    private var owned = false
    private var grid = HexLayout(16)
    private var anchor = -1L
    private var caret = -1L
    private var asciiActive = false
    private var topRow = 0
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var findJob: Job? = null
    private var lastFont: Font? = null
    private var cell = 8.0
    private var rowH = 16
    private var ascent = 12

    /** Called with a message when a copy was refused or a search failed; defaults to a dialog. Tests replace it. */
    var notify: (String) -> Unit = { JOptionPane.showMessageDialog(this, it, "Hex view", JOptionPane.INFORMATION_MESSAGE) }

    /** Where Copy puts text; tests replace it when the platform has no clipboard. */
    var clipboard: (String) -> Unit = { Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(it), null) }

    val totalSize: Long get() = source?.size ?: 0
    val selectionStart: Long get() = if (anchor < 0) -1 else minOf(anchor, caret)
    val selectionLength: Long get() = if (anchor < 0) 0 else Math.abs(caret - anchor) + 1
    val bytesPerRow: Int get() = grid.bytesPerRow
    val infoText: String get() = info.text
    val inspectorText: String get() = inspector.text + "\n" + inspector2.text

    init {
        name = "hex-view"
        canvas.name = "hex-canvas"
        add(buildToolbar(), BorderLayout.NORTH)
        add(canvas, BorderLayout.CENTER)
        add(bar, BorderLayout.EAST)
        add(JPanel(BorderLayout()).apply {
            add(findBar.also { it.isVisible = false }, BorderLayout.NORTH)
            add(JPanel(BorderLayout()).apply {
                border = javax.swing.BorderFactory.createEmptyBorder(2, 6, 2, 6)
                info.font = Themes.monospace(11); inspector.font = Themes.monospace(11); inspector2.font = Themes.monospace(11)
                info.name = "hex-info"; inspector.name = "hex-inspector"; inspector2.name = "hex-inspector-2"
                add(info, BorderLayout.NORTH)
                add(JPanel(BorderLayout()).apply { add(inspector, BorderLayout.NORTH); add(inspector2, BorderLayout.SOUTH) }, BorderLayout.CENTER)
            }, BorderLayout.CENTER)
        }, BorderLayout.SOUTH)
        bar.addAdjustmentListener { topRow = it.value; canvas.repaint() }
        perRow.addActionListener { grid = HexLayout(perRow.selectedItem as Int); relayout() }
        buildFindBar()
        installInput()
    }

    // ---- content ----------------------------------------------------------------------------

    /** Shows [bytes]. */
    fun show(bytes: ByteArray) = show(ArrayByteSource(bytes), owned = true)

    /** Shows [src]; with [owned] the view closes it when something else is shown or the view is disposed. */
    fun show(src: ByteSource, owned: Boolean = false) {
        release()
        source = src; this.owned = owned
        anchor = -1; caret = -1; topRow = 0
        findStatus.text = " "
        relayout()
        updateInfo()
    }

    /** Stops any running search and closes the source if the view owns it. Call when the view is discarded or a new body replaces this one. */
    fun release() {
        findJob?.cancel(); findJob = null
        if (owned) source?.close()
        source = null; owned = false
    }

    override fun removeNotify() { super.removeNotify() }

    private fun relayout() {
        canvas.revalidate(); updateScrollbar(); canvas.repaint()
    }

    private fun totalRows(): Int = source?.let { ((it.size + grid.bytesPerRow - 1) / grid.bytesPerRow).coerceAtMost(Int.MAX_VALUE.toLong()).toInt() } ?: 0

    private fun visibleRows(): Int = maxOf(1, canvas.height / rowH)

    private fun updateScrollbar() {
        val total = totalRows()
        val vis = visibleRows()
        topRow = topRow.coerceIn(0, maxOf(0, total - vis))
        bar.setValues(topRow, vis, 0, maxOf(total, vis))
        bar.blockIncrement = maxOf(1, vis - 1)
        bar.isVisible = total > vis
    }

    private fun scrollTo(row: Int) { topRow = row.coerceIn(0, maxOf(0, totalRows() - visibleRows())); bar.value = topRow; canvas.repaint() }

    private fun ensureVisible(offset: Long) {
        val row = (offset / grid.bytesPerRow).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val vis = visibleRows()
        when {
            row < topRow -> scrollTo(row)
            row >= topRow + vis -> scrollTo(row - vis + 1)
        }
    }

    /** Selects [from]..[to] (inclusive) and scrolls it into view. */
    fun select(from: Long, to: Long = from) {
        val n = totalSize
        if (n == 0L) return
        anchor = from.coerceIn(0, n - 1); caret = to.coerceIn(0, n - 1)
        ensureVisible(caret)
        updateInfo(); canvas.repaint()
    }

    fun selectAll() { if (totalSize > 0) select(0, totalSize - 1) }

    /** Selected bytes, or null when nothing is selected or the selection is larger than [HexCopy.MAX_BYTES]. */
    fun selectedBytes(): ByteArray? {
        val s = source ?: return null
        if (anchor < 0) return null
        if (selectionLength > HexCopy.MAX_BYTES) return null
        return s.readRange(selectionStart, selectionLength.toInt())
    }

    /** The text Copy would put on the clipboard in [how]; null (after telling the user why) when there is nothing or too much selected. */
    fun copyText(how: CopyFormat = CopyFormat.HEX): String? {
        if (anchor < 0) { notify("Select some bytes first."); return null }
        if (selectionLength > HexCopy.MAX_BYTES) {
            notify("The selection is ${ResponseSize.of(selectionLength)}; copying is limited to ${ResponseSize.of(HexCopy.MAX_BYTES)}. Select less, or save the body to a file.")
            return null
        }
        return HexCopy.format(selectedBytes() ?: return null, how)
    }

    fun copy(how: CopyFormat = CopyFormat.HEX) { copyText(how)?.let { clipboard(it) } }

    fun goToOffset(text: String): Boolean {
        val off = HexFind.parseOffset(text)
        if (off == null || off >= totalSize) { notify("Not an offset inside the body (0 to ${maxOf(0, totalSize - 1)}): $text"); return false }
        select(off); return true
    }

    private fun updateInfo() {
        val s = source
        if (s == null) { info.text = " "; inspector.text = " "; inspector2.text = " "; return }
        val size = "${ResponseSize.of(s.size)} (${s.size} bytes)"
        if (anchor < 0) { info.text = "Size $size"; inspector.text = " "; inspector2.text = " "; return }
        val a = selectionStart
        val len = selectionLength
        info.text = "Size $size   Selection ${HexLayout.offsetText(a)} - ${HexLayout.offsetText(a + len - 1)}   $len byte${if (len == 1L) "" else "s"}"
        HexInspector.describe(s, a, len).let { inspector.text = it[0]; inspector2.text = it[1] }
    }

    // ---- toolbar, find, go to ----------------------------------------------------------------

    private fun buildToolbar(): JComponent = JPanel(FlowLayout(FlowLayout.LEFT, 6, 2)).apply {
        add(JLabel("Bytes per row")); add(perRow)
        add(JButton("Go to…").apply { name = "hex-goto"; toolTipText = "Go to offset (Ctrl+G)"; addActionListener { promptGoTo() } })
        if (withActions) {
            add(JButton("Find").apply { name = "hex-find"; toolTipText = "Find bytes or text (Ctrl+F)"; addActionListener { openFind() } })
            add(JButton("Copy hex").apply { name = "hex-copy"; toolTipText = "Copy the selection as hex (Ctrl+C)"; addActionListener { copy() } })
        }
    }

    private fun buildFindBar() {
        findBar.add(JLabel("Find"))
        findBar.add(findField); findBar.add(findMode)
        findBar.add(JButton("Next").apply { name = "hex-find-next"; addActionListener { runFind(true) } })
        findBar.add(JButton("Previous").apply { name = "hex-find-prev"; addActionListener { runFind(false) } })
        findBar.add(findCancel.apply { addActionListener { findJob?.cancel() } })
        findBar.add(JButton("✕").apply { toolTipText = "Close"; addActionListener { findBar.isVisible = false; canvas.requestFocusInWindow() } })
        findBar.add(findStatus)
        findField.addActionListener { runFind(true) }
        findField.addKeyListener(object : java.awt.event.KeyAdapter() {
            override fun keyPressed(e: KeyEvent) { if (e.keyCode == KeyEvent.VK_ESCAPE) { findBar.isVisible = false; canvas.requestFocusInWindow() } }
        })
    }

    fun openFind() { findBar.isVisible = true; revalidate(); findField.requestFocusInWindow(); findField.selectAll() }

    private fun promptGoTo() {
        val s = JOptionPane.showInputDialog(this, "Offset (decimal, or hex like 0x1F40):", "Go to offset", JOptionPane.PLAIN_MESSAGE) ?: return
        goToOffset(s)
    }

    /** The pattern the Find field means in its current mode, or null when it is not valid. */
    fun findPattern(): ByteArray? {
        val t = findField.text
        return when (findMode.selectedIndex) {
            0 -> HexFind.parseHex(t)
            1 -> t.toByteArray(Charsets.UTF_8).takeIf { it.isNotEmpty() }
            else -> t.toByteArray(Charsets.ISO_8859_1).takeIf { it.isNotEmpty() }
        }
    }

    /** Sets the Find field (used by tests) : mode 0 hex, 1 UTF-8, 2 Latin-1. */
    fun setFind(text: String, mode: Int = 0) { findField.text = text; findMode.selectedIndex = mode }

    /** Searches from the caret in the background; the result selects the match. Wraps around once. */
    fun runFind(forward: Boolean) {
        val src = source ?: return
        val pattern = findPattern()
        if (pattern == null) { findStatus.text = if (findMode.selectedIndex == 0) "Not a hex pattern" else "Nothing to find"; return }
        findJob?.cancel()
        val start = if (anchor < 0) (if (forward) 0L else src.size) else if (forward) selectionStart + 1 else selectionStart - 1
        findStatus.text = "Searching…"; findCancel.isVisible = true
        val job = scope.launch {
            var wrapped = false
            var at = HexFind.find(src, pattern, start, forward) { !isActive }
            if (at < 0 && isActive) { wrapped = true; at = HexFind.find(src, pattern, if (forward) 0 else src.size, forward) { !isActive } }
            val cancelled = !isActive
            SwingUtilities.invokeLater {
                findCancel.isVisible = false
                when {
                    cancelled -> findStatus.text = "Cancelled"
                    at < 0 -> findStatus.text = "Not found"
                    else -> { select(at, at + pattern.size - 1); findStatus.text = if (wrapped) "Found (wrapped)" else "Found at ${HexLayout.offsetText(at)}" }
                }
            }
        }
        findJob = job
    }

    val findStatusText: String get() = findStatus.text

    // ---- input ------------------------------------------------------------------------------

    private fun installInput() {
        canvas.isFocusable = true
        fun key(code: Int, mods: Int = 0, action: (ActionEvent) -> Unit) {
            val id = "hex-$code-$mods"
            canvas.inputMap.put(KeyStroke.getKeyStroke(code, mods), id)
            canvas.actionMap.put(id, object : AbstractAction() { override fun actionPerformed(e: ActionEvent) = action(e) })
        }
        val ctrl = runCatching { Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx }.getOrDefault(java.awt.event.InputEvent.CTRL_DOWN_MASK)
        fun move(delta: Long, extend: Boolean) {
            val n = totalSize; if (n == 0L) return
            val base = if (caret < 0) 0L else caret
            val next = (base + delta).coerceIn(0, n - 1)
            if (extend && anchor >= 0) { caret = next } else { anchor = next; caret = next }
            ensureVisible(caret); updateInfo(); canvas.repaint()
        }
        val bpr = { grid.bytesPerRow.toLong() }
        for (ext in listOf(false, true)) {
            val m = if (ext) InputEvent.SHIFT_DOWN_MASK else 0
            key(KeyEvent.VK_RIGHT, m) { move(1, ext) }; key(KeyEvent.VK_LEFT, m) { move(-1, ext) }
            key(KeyEvent.VK_DOWN, m) { move(bpr(), ext) }; key(KeyEvent.VK_UP, m) { move(-bpr(), ext) }
            key(KeyEvent.VK_PAGE_DOWN, m) { move(bpr() * (visibleRows() - 1), ext) }; key(KeyEvent.VK_PAGE_UP, m) { move(-bpr() * (visibleRows() - 1), ext) }
            key(KeyEvent.VK_HOME, m) { move(-(if (caret < 0) 0 else caret % bpr()), ext) }
            key(KeyEvent.VK_END, m) { move(bpr() - 1 - (if (caret < 0) 0 else caret % bpr()), ext) }
            key(KeyEvent.VK_HOME, m or ctrl) { move(-totalSize, ext) }; key(KeyEvent.VK_END, m or ctrl) { move(totalSize, ext) }
        }
        key(KeyEvent.VK_A, ctrl) { selectAll() }
        key(KeyEvent.VK_C, ctrl) { copy() }
        key(KeyEvent.VK_G, ctrl) { promptGoTo() }
        key(KeyEvent.VK_F, ctrl) { openFind() }
        key(KeyEvent.VK_F3) { runFind(true) }
        key(KeyEvent.VK_F3, InputEvent.SHIFT_DOWN_MASK) { runFind(false) }

        val mouse = object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                canvas.requestFocusInWindow()
                if (e.isPopupTrigger) { popup(e); return }
                if (e.button != MouseEvent.BUTTON1) return
                val hit = canvas.byteAt(e.x, e.y) ?: return
                asciiActive = hit.second
                if (e.isShiftDown && anchor >= 0) caret = hit.first else { anchor = hit.first; caret = hit.first }
                updateInfo(); canvas.repaint()
            }
            override fun mouseDragged(e: MouseEvent) {
                if (!SwingUtilities.isLeftMouseButton(e) || anchor < 0) return
                val hit = canvas.byteAt(e.x, e.y, clamp = true) ?: return
                caret = hit.first
                ensureVisible(caret); updateInfo(); canvas.repaint()
            }
            override fun mouseReleased(e: MouseEvent) { if (e.isPopupTrigger) popup(e) }
            override fun mouseWheelMoved(e: MouseWheelEvent) {
                if (e.scrollType == MouseWheelEvent.WHEEL_UNIT_SCROLL) scrollTo(topRow + (e.preciseWheelRotation * 3).let { if (it > 0) Math.ceil(it).toInt() else Math.floor(it).toInt() })
            }
        }
        canvas.addMouseListener(mouse); canvas.addMouseMotionListener(mouse); canvas.addMouseWheelListener(mouse)
        // a double click on a byte selects its row; it survives a little hand movement like every click in the app
        canvas.onClick(target = { e -> canvas.byteAt(e.x, e.y)?.first }) { _, count, byte ->
            if (count == 2) { val r = (byte as Long) / grid.bytesPerRow; select(r * grid.bytesPerRow, minOf(totalSize, (r + 1) * grid.bytesPerRow) - 1) }
        }
        bar.addMouseWheelListener(mouse)
    }

    private fun popup(e: MouseEvent) {
        val m = JPopupMenu()
        for (f in CopyFormat.entries) m.add(JMenuItem(f.label).apply { isEnabled = anchor >= 0; addActionListener { copy(f) } })
        m.addSeparator()
        m.add(JMenuItem("Select all").apply { addActionListener { selectAll() } })
        m.add(JMenuItem("Go to offset…").apply { addActionListener { promptGoTo() } })
        m.add(JMenuItem("Find…").apply { addActionListener { openFind() } })
        m.show(canvas, e.x, e.y)
    }

    // ---- painting ---------------------------------------------------------------------------

    /** Pixel x of character column [col] (relative to the canvas). */
    private fun colX(col: Int) = PAD + TextHints.columnX(col, cell)

    /** The canvas, exposed for tests that need real pointer positions. */
    val surface: JComponent get() = canvas

    /** Screen-independent position (in canvas coordinates) of the centre of byte [offset]'s hex digits, or null when not visible. */
    fun hexPointOf(offset: Long): java.awt.Point? {
        val row = (offset / grid.bytesPerRow).toInt() - topRow
        if (row < 0 || row >= visibleRows()) return null
        val i = (offset % grid.bytesPerRow).toInt()
        return java.awt.Point(colX(grid.hexCol(i)) + (cell).toInt(), row * rowH + rowH / 2)
    }

    fun asciiPointOf(offset: Long): java.awt.Point? {
        val row = (offset / grid.bytesPerRow).toInt() - topRow
        if (row < 0 || row >= visibleRows()) return null
        val i = (offset % grid.bytesPerRow).toInt()
        return java.awt.Point(colX(grid.asciiCol(i)) + (cell / 2).toInt(), row * rowH + rowH / 2)
    }

    private fun measure() {
        val f = Themes.monospace(Themes.fontSize)
        if (f == lastFont) return
        lastFont = f
        cell = TextHints.cellWidth(f)
        val fm = TextHints.metricsFor(f)
        rowH = fm.height + 2
        ascent = fm.ascent + 1
        canvas.revalidate()
        updateScrollbar()
    }

    private inner class Canvas : JComponent() {
        init { isOpaque = true; TextHints.watch(this) }

        override fun getPreferredSize(): Dimension { measure(); return Dimension(colX(grid.columns) + PAD, rowH * 12) }

        override fun doLayout() { super.doLayout() }

        override fun setBounds(x: Int, y: Int, w: Int, h: Int) { super.setBounds(x, y, w, h); updateScrollbar() }

        /** The byte under the pointer and whether it is in the ASCII column; null over nothing. [clamp] keeps a drag inside the data. */
        fun byteAt(x: Int, y: Int, clamp: Boolean = false): Pair<Long, Boolean>? {
            val s = source ?: return null
            if (s.size == 0L) return null
            var row = Math.floorDiv(y, rowH) + topRow
            val maxRow = (s.size - 1) / grid.bytesPerRow
            if (clamp) row = row.coerceIn(0, maxRow.toInt()) else if (row < 0 || row > maxRow) return null
            val col = TextHints.columnAt(x - PAD, cell)
            val ascii = if (clamp && anchor >= 0 && asciiActive) true else col >= grid.asciiStart - 1
            val i = if (ascii) (col - grid.asciiStart).coerceIn(0, grid.bytesPerRow - 1) else {
                val h = grid.hexByteAt(col)
                if (h < 0) { if (!clamp) return null else if (col < grid.hexStart) 0 else grid.bytesPerRow - 1 } else h
            }
            val off = row.toLong() * grid.bytesPerRow + i
            return (if (off >= s.size) (if (clamp) s.size - 1 else return null) else off) to ascii
        }

        override fun paintComponent(g: Graphics) {
            measure()
            val g2 = g.create() as Graphics2D
            try {
                TextHints.apply(g2)
                val bg = UIManager.getColor("TextArea.background") ?: UIManager.getColor("Panel.background") ?: Color.WHITE
                val fg = UIManager.getColor("TextArea.foreground") ?: foreground ?: Color.BLACK
                g2.color = bg; g2.fillRect(0, 0, width, height)
                g2.font = lastFont ?: Themes.monospace(Themes.fontSize)
                val src = source ?: return
                if (src.size == 0L) { g2.color = Themes.muted(); g2.drawString("(empty body)", PAD, ascent + 2); return }
                val selBg = UIManager.getColor("TextArea.selectionBackground") ?: UIManager.getColor("List.selectionBackground") ?: Color(0x3875d7)
                val selSoft = Color(selBg.red, selBg.green, selBg.blue, 90)
                val muted = Themes.muted()
                val bpr = grid.bytesPerRow
                val rows = minOf(visibleRows() + 1, totalRows() - topRow)
                val buf = ByteArray(bpr)
                val selA = if (anchor < 0) -1L else selectionStart
                val selB = if (anchor < 0) -2L else selA + selectionLength - 1
                // zebra bands between the offset and the two data columns keep rows apart without grid lines
                g2.color = Color(muted.red, muted.green, muted.blue, 70)
                val sepX1 = colX(grid.hexStart - 1)
                val sepX2 = colX(grid.asciiStart - 1)
                g2.drawLine(sepX1, 0, sepX1, height); g2.drawLine(sepX2, 0, sepX2, height)
                for (r in 0 until rows) {
                    val rowIndex = topRow + r
                    val off = rowIndex.toLong() * bpr
                    val n = src.read(off, buf, 0, bpr)
                    val y = r * rowH
                    if (selB >= off && selA < off + n) {
                        val a = maxOf(selA, off) - off
                        val b = minOf(selB, off + n - 1) - off
                        val hexX = colX(grid.hexCol(a.toInt())); val hexW = colX(grid.hexCol(b.toInt()) + 2) - hexX
                        val asX = colX(grid.asciiCol(a.toInt())); val asW = colX(grid.asciiCol(b.toInt()) + 1) - asX
                        g2.color = if (asciiActive) selSoft else selBg; g2.fillRect(hexX, y, hexW, rowH)
                        g2.color = if (asciiActive) selBg else selSoft; g2.fillRect(asX, y, asW, rowH)
                    }
                    val line = grid.format(off, buf, n)
                    val ty = y + ascent
                    g2.color = muted
                    g2.drawString(line.substring(0, grid.offsetDigits), colX(0), ty)
                    g2.color = fg
                    g2.drawString(line.substring(grid.hexStart, grid.asciiStart - 2), colX(grid.hexStart), ty)
                    g2.drawString(line.substring(grid.asciiStart), colX(grid.asciiStart), ty)
                }
            } finally { g2.dispose() }
        }
    }

    companion object { private const val PAD = 8 }
}

/** Short size text shared by the viewers. */
object ResponseSize {
    fun of(bytes: Long): String = lh.app.vm.ResponseViews.formatSize(bytes)
}
