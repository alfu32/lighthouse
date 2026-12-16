package lh.app.ui

import lh.editor.EditorKeymap
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Frame
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTable
import javax.swing.table.DefaultTableModel

/** Help > Keyboard shortcuts: the editor keymap table (same source as docs/editor-keys.md and the context-menu accelerators). */
object KeyboardShortcutsDialog {
    fun model(): DefaultTableModel {
        val rows = EditorKeymap.rows()
        return object : DefaultTableModel(arrayOf("Group", "Action", "Windows / Linux", "macOS", "Status"), 0) {
            override fun isCellEditable(row: Int, column: Int) = false
        }.also { m -> rows.forEach { r -> m.addRow(arrayOf(r.group, r.action, r.win, r.mac, r.status)) } }
    }

    fun table(): JTable = JTable(model()).apply {
        name = "shortcuts.table"
        autoCreateRowSorter = true
        rowHeight = 22
        columnModel.getColumn(0).preferredWidth = 160
        columnModel.getColumn(1).preferredWidth = 330
        columnModel.getColumn(2).preferredWidth = 210
        columnModel.getColumn(3).preferredWidth = 210
        columnModel.getColumn(4).preferredWidth = 260
    }

    fun show(owner: Frame?): JDialog = JDialog(owner, "Keyboard shortcuts", false).apply {
        name = "shortcuts.dialog"
        val content = JPanel(BorderLayout(0, 8)).apply { border = BorderFactory.createEmptyBorder(10, 10, 10, 10) }
        content.add(JLabel("Code editor keymap. VS Code bindings with IntelliJ aliases; app-wide shortcuts (Ctrl+S, Ctrl+Enter, Ctrl+K ...) work while an editor has focus."), BorderLayout.NORTH)
        content.add(JScrollPane(table()), BorderLayout.CENTER)
        content.add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.RIGHT)).apply { add(JButton("Close").apply { addActionListener { dispose() } }) }, BorderLayout.SOUTH)
        contentPane = content
        preferredSize = Dimension(1000, 640)
        pack()
        setLocationRelativeTo(owner)
        isVisible = true
    }
}
