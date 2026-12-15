package lh.app.proto

import lh.app.ui.Themes
import lh.model.NetFramer
import lh.model.NetTermination
import java.awt.BorderLayout
import java.awt.Color
import javax.swing.BorderFactory
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTextField
import javax.swing.BoxLayout

/**
 * Visual editor of the structured `framer` and `termination` blocks of a socket request. Each block has an on/off switch (off =
 * the shorthand pickers above apply), a type picker, and only the fields that type reads. Changes are reported through
 * [onFramer] / [onTermination]; [show] pushes the request's values in without echoing them back.
 */
class NetStructuredPanel(private val idleMs: () -> Long = { 300 }) : JPanel(BorderLayout()) {
    var onFramer: (NetFramer?) -> Unit = {}
    var onTermination: (NetTermination?) -> Unit = {}

    private var framer: NetFramer? = null
    private var termination: NetTermination? = null
    private var quiet = false

    val framerOn = JCheckBox("Structured framer (replaces the shorthand above)").apply { name = "net-struct-framer-on" }
    val framerType = JComboBox(NetStructured.framerTypes.toTypedArray()).apply { name = "net-struct-framer-type" }
    val termOn = JCheckBox("Structured termination rule (replaces the shorthand above)").apply { name = "net-struct-term-on" }
    val termType = JComboBox(NetStructured.terminationTypes.toTypedArray()).apply { name = "net-struct-term-type" }
    private val framerStatus = JLabel(" ").apply { name = "net-struct-framer-status" }
    private val termStatus = JLabel(" ").apply { name = "net-struct-term-status" }

    private class Field(val id: String, val label: String, val comp: JComponent, val row: JPanel)

    private fun field(id: String, label: String, comp: JComponent): Field =
        Field(id, label, comp, row(JLabel(label).apply { preferredSize = java.awt.Dimension(150, preferredSize.height) }, comp))

    private fun text(name: String, cols: Int = 14) = JTextField(cols).apply { this.name = name }
    private fun check(name: String, label: String = "") = JCheckBox(label).apply { this.name = name }

    private val delimiter = text("net-struct-delimiter", 18)
    private val delimiterEncoding = JComboBox(NetStructured.encodings.toTypedArray()).apply { name = "net-struct-delimiter-encoding" }
    private val keepDelimiter = check("net-struct-keep-delimiter", "keep the delimiter in the frame")
    private val fixedLength = text("net-struct-length", 8)
    private val lengthOffset = text("net-struct-length-offset", 8)
    private val lengthSize = text("net-struct-length-size", 8)
    private val byteOrder = JComboBox(NetStructured.byteOrders.toTypedArray()).apply { name = "net-struct-byte-order" }
    private val lengthAdjust = text("net-struct-length-adjust", 8)
    private val tagSize = text("net-struct-tag-size", 8)
    private val stx = text("net-struct-stx", 8)
    private val etx = text("net-struct-etx", 8)
    private val lrc = check("net-struct-lrc", "an LRC (XOR) byte follows ETX")
    private val maxFrame = text("net-struct-max-frame", 10)

    private val framerFields = listOf(
        field("delimiter", "Delimiter", delimiter), field("delimiterEncoding", "Delimiter encoding", delimiterEncoding),
        field("keepDelimiter", "Delimiter", keepDelimiter), field("length", "Frame size (bytes)", fixedLength),
        field("lengthOffset", "Length field offset", lengthOffset), field("lengthSize", "Length field size", lengthSize),
        field("byteOrder", "Byte order", byteOrder), field("lengthAdjust", "Length adjust", lengthAdjust),
        field("tagSize", "Tag size", tagSize), field("stx", "STX byte", stx), field("etx", "ETX byte", etx),
        field("lrc", "Checksum", lrc), field("maxFrameBytes", "Max frame bytes", maxFrame),
    )

    private val tValue = text("net-struct-term-value", 22)
    private val tEncoding = JComboBox(NetStructured.encodings.toTypedArray()).apply { name = "net-struct-term-encoding" }
    private val tCount = text("net-struct-term-count", 8)
    private val termFields = listOf(
        field("value", "Value", tValue), field("encoding", "Value encoding", tEncoding), field("count", "Count", tCount),
    )

    init {
        val framerBox = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = BorderFactory.createTitledBorder("Framer")
            add(row(framerOn, framerType)); framerFields.forEach { add(it.row) }; add(row(framerStatus))
        }
        val termBox = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = BorderFactory.createTitledBorder("Termination")
            add(row(termOn, termType)); termFields.forEach { add(it.row) }; add(row(termStatus))
        }
        add(JPanel(java.awt.GridLayout(1, 2, 8, 0)).apply { add(framerBox); add(termBox) }, BorderLayout.NORTH)

        framerOn.addActionListener { pushFramer() }
        framerType.addActionListener { if (!quiet) { framer = NetStructured.framerOf(framerType.selectedItem as String, framer); fillFramer(); pushFramer() } }
        termOn.addActionListener { pushTermination() }
        termType.addActionListener { if (!quiet) { termination = NetStructured.terminationOf(termType.selectedItem as String, termination); fillTermination(); pushTermination() } }
        for (c in listOf(delimiter, fixedLength, lengthOffset, lengthSize, lengthAdjust, tagSize, stx, etx, maxFrame)) c.onEdit { pushFramer() }
        for (c in listOf(delimiterEncoding, byteOrder)) c.addActionListener { pushFramer() }
        for (c in listOf(keepDelimiter, lrc)) c.addActionListener { pushFramer() }
        for (c in listOf(tValue, tCount)) c.onEdit { pushTermination() }
        tEncoding.addActionListener { pushTermination() }
        refreshVisibility()
    }

    /** Shows the request's blocks (null = off). Does not call [onFramer] / [onTermination]. */
    fun show(f: NetFramer?, t: NetTermination?) {
        if (f == framer && t == termination && (f != null) == framerOn.isSelected && (t != null) == termOn.isSelected) { statuses(); return }
        quiet = true
        try {
            framer = f ?: framer; termination = t ?: termination
            framerOn.isSelected = f != null; termOn.isSelected = t != null
            fillFramer(); fillTermination()
        } finally { quiet = false }
        framer = f; termination = t
        statuses()
    }

    private fun intOr(t: JTextField, d: Int): Int = t.text.trim().toIntOrNull() ?: d

    private fun fillFramer() {
        val f = framer ?: NetStructured.framerOf(framerType.selectedItem as String)
        val was = quiet; quiet = true
        try {
            if (framerType.selectedItem != f.type) { if ((0 until framerType.itemCount).none { framerType.getItemAt(it) == f.type }) framerType.addItem(f.type); framerType.selectedItem = f.type }
            set(delimiter, f.delimiter.orEmpty()); delimiterEncoding.selectedItem = f.delimiterEncoding; keepDelimiter.isSelected = f.keepDelimiter
            set(fixedLength, f.length?.toString().orEmpty()); set(lengthOffset, f.lengthOffset.toString()); set(lengthSize, f.lengthSize.toString())
            byteOrder.selectedItem = f.byteOrder; set(lengthAdjust, f.lengthAdjust.toString()); set(tagSize, f.tagSize.toString())
            set(stx, f.stx.toString()); set(etx, f.etx.toString()); lrc.isSelected = f.lrc; set(maxFrame, f.maxFrameBytes.toString())
        } finally { quiet = was }
        refreshVisibility()
    }

    private fun fillTermination() {
        val t = termination ?: NetStructured.terminationOf(termType.selectedItem as String)
        val was = quiet; quiet = true
        try {
            if (termType.selectedItem != t.type) { if ((0 until termType.itemCount).none { termType.getItemAt(it) == t.type }) termType.addItem(t.type); termType.selectedItem = t.type }
            set(tValue, t.value.orEmpty()); tEncoding.selectedItem = t.encoding; set(tCount, t.count?.toString().orEmpty())
        } finally { quiet = was }
        refreshVisibility()
    }

    private fun set(t: JTextField, v: String) { if (t.text != v) t.text = v }

    private fun readFramer(): NetFramer {
        val type = framerType.selectedItem as String
        val d = NetFramer()
        return NetFramer(
            type = type, delimiter = delimiter.text.ifEmpty { null }, delimiterEncoding = delimiterEncoding.selectedItem as String,
            keepDelimiter = keepDelimiter.isSelected, length = fixedLength.text.trim().toIntOrNull(), lengthOffset = intOr(lengthOffset, d.lengthOffset),
            lengthSize = intOr(lengthSize, d.lengthSize), byteOrder = byteOrder.selectedItem as String, lengthAdjust = intOr(lengthAdjust, 0),
            tagSize = intOr(tagSize, d.tagSize), stx = intOr(stx, d.stx), etx = intOr(etx, d.etx), lrc = lrc.isSelected, maxFrameBytes = intOr(maxFrame, d.maxFrameBytes),
        )
    }

    private fun readTermination(): NetTermination = NetTermination(
        type = termType.selectedItem as String, value = tValue.text.ifEmpty { null }, encoding = tEncoding.selectedItem as String, count = tCount.text.trim().toIntOrNull(),
    )

    private fun pushFramer() {
        if (quiet) return
        refreshVisibility()
        framer = if (framerOn.isSelected) readFramer() else framer
        statuses()
        onFramer(if (framerOn.isSelected) readFramer() else null)
    }

    private fun pushTermination() {
        if (quiet) return
        refreshVisibility()
        termination = if (termOn.isSelected) readTermination() else termination
        statuses()
        onTermination(if (termOn.isSelected) readTermination() else null)
    }

    private fun statuses() {
        fun show(label: JLabel, problem: String?, on: Boolean, offText: String) {
            label.text = when { !on -> offText; problem != null -> problem; else -> "OK"  }
            label.foreground = if (on && problem != null) Color(0xcf222e) else Themes.muted()
        }
        show(framerStatus, if (framerOn.isSelected) NetStructured.problem(readFramer()) else null, framerOn.isSelected, "Off: the shorthand framing above is used")
        show(termStatus, if (termOn.isSelected) NetStructured.problem(readTermination(), idleMs()) else null, termOn.isSelected, "Off: the shorthand rule above is used")
    }

    private fun refreshVisibility() {
        val ff = NetStructured.framerFields(framerType.selectedItem as? String ?: "none")
        framerFields.forEach { it.row.isVisible = it.id in ff }
        framerType.isEnabled = framerOn.isSelected
        val tf = NetStructured.terminationFields(termType.selectedItem as? String ?: "idle")
        termFields.forEach { it.row.isVisible = it.id in tf }
        termType.isEnabled = termOn.isSelected
        revalidate()
    }

    /** The fields currently shown for the framer / the termination rule, by id (for tests). */
    fun visibleFramerFields(): List<String> = framerFields.filter { it.row.isVisible }.map { it.id }
    fun visibleTerminationFields(): List<String> = termFields.filter { it.row.isVisible }.map { it.id }
}
