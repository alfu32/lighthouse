package lh.app.ui

import lh.app.vm.AppController
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Dimension
import java.awt.GridLayout
import javax.swing.BorderFactory
import javax.swing.ButtonGroup
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JToggleButton

/**
 * The left panel's tab strip: one row of short toggle buttons that always fits the sidebar (a JTabbedPane wrapped to two rows at the
 * default width). The selected tab is remembered with the session.
 */
class SidebarTabs(private val controller: AppController) : JPanel(BorderLayout()) {
    private class Tab(val id: String, val title: String, val tip: String, val content: JComponent)
    private val tabs = ArrayList<Tab>()
    private val cards = JPanel(CardLayout())
    private val strip = JPanel(java.awt.GridBagLayout()).apply { border = BorderFactory.createEmptyBorder(4, 3, 4, 3); name = "sidebar-tab-strip" }
    private val group = ButtonGroup()
    private val buttons = LinkedHashMap<String, JToggleButton>()

    var selectedId: String = "collections"
        private set

    init {
        add(strip, BorderLayout.NORTH)
        add(cards, BorderLayout.CENTER)
        minimumSize = Dimension(232, 100)
    }

    fun addTab(id: String, title: String, tip: String, content: JComponent) {
        tabs += Tab(id, title, tip, content)
        cards.add(content, id)
        val b = JToggleButton(title).apply {
            name = "sidebar-tab-$id"; toolTipText = tip; isFocusable = false
            putClientProperty("JButton.buttonType", "toolBar")
            font = font.deriveFont(font.size2D - 2f)
            margin = java.awt.Insets(3, 1, 3, 1)
            addActionListener { select(id) }
        }
        group.add(b); buttons[id] = b
        // widths follow the labels, so "Collections" is never cut while "Scripts" does not take as much room as it
        strip.add(b, java.awt.GridBagConstraints().apply { gridx = tabs.size - 1; weightx = b.preferredSize.width.toDouble(); fill = java.awt.GridBagConstraints.HORIZONTAL; insets = java.awt.Insets(0, if (tabs.size == 1) 0 else 2, 0, 0) })
    }

    fun select(id: String) {
        if (tabs.none { it.id == id }) return
        selectedId = id
        buttons[id]?.isSelected = true
        (cards.layout as CardLayout).show(cards, id)
        if (controller.settings.value.sidebarTab != id) controller.updateSettings { it.copy(sidebarTab = id) }
    }

    fun content(id: String): JComponent? = tabs.firstOrNull { it.id == id }?.content
}
