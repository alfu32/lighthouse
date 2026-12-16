package lh.app.ui

import lh.app.vm.AppController
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.Window
import javax.swing.BorderFactory
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JSpinner
import javax.swing.JTextArea
import javax.swing.SpinnerNumberModel
import javax.swing.SwingUtilities

/**
 * Application settings for the code font: family (the bundled JetBrains Mono first, then installed monospaced families) and size, with a
 * live preview. Every change is applied at once to all open editors and text areas and saved in the settings file.
 */
class EditorFontPanel(private val controller: AppController) : JPanel(GridBagLayout()) {
    val family = JComboBox<String>().apply { name = "font-family-combo"; prototypeDisplayValue = "Bitstream Vera Sans Mono  " }
    val size = JSpinner(SpinnerNumberModel(Themes.fontSize, 9, 28, 1)).apply { name = "font-size-spinner" }
    val preview = JTextArea(
        "{ \"name\": \"Lighthouse\", \"url\": \"https://api.example.com/v1/orders?limit=100\" }\n" +
            "illegal1lI0O  mmmmWWWWiiii  (){}[]<>;:,.!?@#\$%^&*",
    ).apply { name = "font-preview"; isEditable = false; rows = 2; columns = 56; border = BorderFactory.createEmptyBorder(6, 8, 6, 8) }
    private var loading = false

    init {
        border = BorderFactory.createEmptyBorder(12, 12, 12, 12)
        val c = GridBagConstraints().apply { insets = Insets(4, 4, 4, 4); anchor = GridBagConstraints.WEST }
        fun row(y: Int, label: String, comp: java.awt.Component, fill: Boolean = false) {
            c.gridx = 0; c.gridy = y; c.gridwidth = 1; c.weightx = 0.0; c.fill = GridBagConstraints.NONE; add(JLabel(label), c)
            c.gridx = 1; c.weightx = 1.0; c.fill = if (fill) GridBagConstraints.HORIZONTAL else GridBagConstraints.NONE; add(comp, c)
        }
        row(0, "Code font", family, true)
        row(1, "Size", size)
        c.gridx = 0; c.gridy = 2; c.gridwidth = 2; c.weightx = 1.0; c.fill = GridBagConstraints.HORIZONTAL
        add(preview, c)

        val current = CodeFonts.family
        family.model = DefaultComboBoxModel(arrayOf(current))
        family.selectedItem = current
        refreshPreview()
        // Scanning every installed family can take a while: do it off the EDT and fill the list when ready.
        Thread({
            val families = CodeFonts.selectableFamilies()
            SwingUtilities.invokeLater {
                loading = true
                val selected = CodeFonts.family
                family.model = DefaultComboBoxModel(families.toTypedArray())
                family.selectedItem = if (selected in families) selected else CodeFonts.BUNDLED
                loading = false
                family.putClientProperty("families-loaded", true)
            }
        }, "font-scan").apply { isDaemon = true }.start()

        family.addActionListener { if (!loading) (family.selectedItem as? String)?.let(::chooseFamily) }
        size.addChangeListener { chooseSize((size.value as Number).toInt()) }
    }

    /** Applies [name] to the whole application and stores it. */
    fun chooseFamily(name: String) {
        Themes.setFontFamily(name)
        controller.updateSettings { it.copy(editorFontFamily = name) }
        refreshPreview()
    }

    fun chooseSize(px: Int) {
        Themes.setFontSize(px)
        controller.updateSettings { it.copy(editorFontSize = Themes.fontSize) }
        refreshPreview()
    }

    private fun refreshPreview() {
        preview.font = CodeFonts.font(Themes.fontSize)
        revalidate(); repaint()
    }

    companion object {
        /** Opens the (modeless) dialog; the entry point for a menu item. */
        fun show(owner: Window?, controller: AppController) {
            val dialog = JDialog(owner, "Editor font", java.awt.Dialog.ModalityType.MODELESS)
            dialog.name = "editor-font-dialog"
            dialog.contentPane.add(EditorFontPanel(controller), BorderLayout.CENTER)
            dialog.contentPane.add(JPanel(FlowLayout(FlowLayout.RIGHT)).apply { add(JButton("Close").apply { addActionListener { dialog.dispose() } }) }, BorderLayout.SOUTH)
            dialog.pack()
            dialog.minimumSize = Dimension(480, dialog.height)
            dialog.setLocationRelativeTo(owner)
            dialog.isVisible = true
        }
    }
}
