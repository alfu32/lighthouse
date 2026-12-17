package lh.app.proto.sql

import kotlinx.coroutines.Job
import lh.app.ui.Themes
import lh.app.ui.collectOnEdt
import lh.app.vm.AwtBrowserLauncher
import lh.app.vm.AppController
import lh.app.vm.DriverDl
import lh.app.vm.DriverDownloadModel
import lh.app.vm.DriverDownloadsProvider
import lh.app.vm.SettingsDriverRegistry
import lh.sql.CatalogEntry
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.datatransfer.StringSelection
import java.awt.Window
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JProgressBar
import javax.swing.JTextArea
import javax.swing.JTextField

const val DRIVER_RUNS_WITH_PRIVILEGES = "The driver is code from its publisher and runs inside Lighthouse with your privileges."

internal fun formatSize(b: Long): String = if (b >= 1L shl 20) "%.1f MiB".format(b / 1048576.0) else "%.0f KiB".format(b / 1024.0)

/**
 * "Download driver…": shows what will be fetched (name and version, size, licence, source address, SHA-256 and the warning that the driver is code that runs
 * with the user's privileges) and nothing happens until [Download] is clicked. Then a progress bar with Cancel; errors stay in the dialog in plain words.
 * [onChanged] runs on the UI thread when a driver was added.
 */
class DriverDownloadDialog(owner: Window?, private val controller: AppController, private val entry: CatalogEntry, private val onChanged: () -> Unit, model: DriverDownloadModel? = null) : JDialog(owner, "Download JDBC driver", ModalityType.APPLICATION_MODAL) {
    val model: DriverDownloadModel = model ?: DriverDownloadModel(DriverDownloadsProvider.get(), SettingsDriverRegistry(controller))
    private val download = JButton("Download").apply { name = "driver-confirm-download" }
    private val cancel = JButton("Cancel").apply { name = "driver-confirm-cancel" }
    private val progress = JProgressBar(0, 1000).apply { name = "driver-progress"; isStringPainted = true; isVisible = false }
    private val status = JLabel(" ").apply { name = "driver-download-status"; foreground = Themes.muted() }
    private val error = JLabel(" ").apply { name = "driver-error"; foreground = Color(0xcf222e); isVisible = false }
    private var job: Job? = null

    private fun area(text: String, name: String, mono: Boolean = false) = JTextArea(text).apply {
        this.name = name; isEditable = false; lineWrap = true; wrapStyleWord = false; isOpaque = false; border = null
        if (mono) font = Themes.monospace(11)
        columns = 86; rows = text.lines().sumOf { ((it.length + 87) / 88).coerceAtLeast(1) }
    }

    init {
        name = "driver-download-dialog"
        val body = JPanel(GridBagLayout()).apply { border = BorderFactory.createEmptyBorder(14, 16, 8, 16) }
        var y = 0
        fun row(label: String, c: java.awt.Component) {
            body.add(JLabel(label).apply { foreground = Themes.muted() }, GridBagConstraints().apply { gridx = 0; gridy = y; anchor = GridBagConstraints.NORTHWEST; insets = Insets(3, 0, 3, 12) })
            body.add(c, GridBagConstraints().apply { gridx = 1; gridy = y; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL; insets = Insets(3, 0, 3, 0) }); y++
        }
        val files = entry.files
        body.add(JLabel("${entry.name} ${entry.version}").apply { name = "driver-title"; font = font.deriveFont(java.awt.Font.BOLD, font.size2D + 2f) },
            GridBagConstraints().apply { gridx = 0; gridy = y++; gridwidth = 2; anchor = GridBagConstraints.WEST; insets = Insets(0, 0, 8, 0) })
        row("Size", JLabel(files.joinToString(" + ") { formatSize(it.sizeBytes) } + if (files.size > 1) " (${files.size} files)" else " (${files.first().sizeBytes} bytes)").apply { name = "driver-size" })
        row("Licence", JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
            add(JLabel(entry.licenceName + "  ").apply { name = "driver-licence" })
            add(JButton("<html><a href=''>${entry.licenceUrl.replace("&", "&amp;")}</a></html>").apply {
                name = "driver-licence-link"; isBorderPainted = false; isContentAreaFilled = false; isFocusPainted = false; margin = Insets(0, 0, 0, 0)
                toolTipText = "Opens ${entry.licenceUrl} in your browser"; cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
                addActionListener { AwtBrowserLauncher.open(entry.licenceUrl) }
            })
        })
        val urls = DriverDownloadsProvider.get().urlsOf(entry)
        row("Source", area(urls.joinToString("\n"), "driver-source-url", mono = true))
        row("SHA-256", area(files.joinToString("\n") { (if (files.size > 1) it.fileName + "\n" else "") + it.sha256 }, "driver-sha256", mono = true))
        row("Note", JLabel("<html><body style='width:560px'>" + (entry.note.takeIf { it.isNotBlank() }?.let { it.replace("<", "&lt;") + "<br>" }.orEmpty()) + "The file is checked against this SHA-256 before it is installed.</body></html>").apply { foreground = Themes.muted(); name = "driver-note" })
        body.add(JLabel("<html><body style='width:560px'><b>$DRIVER_RUNS_WITH_PRIVILEGES</b></body></html>").apply { name = "driver-warning" },
            GridBagConstraints().apply { gridx = 0; gridy = y++; gridwidth = 2; anchor = GridBagConstraints.WEST; insets = Insets(10, 0, 4, 0) })
        body.add(progress, GridBagConstraints().apply { gridx = 0; gridy = y++; gridwidth = 2; fill = GridBagConstraints.HORIZONTAL; insets = Insets(6, 0, 2, 0) })
        body.add(status, GridBagConstraints().apply { gridx = 0; gridy = y++; gridwidth = 2; anchor = GridBagConstraints.WEST })
        body.add(error, GridBagConstraints().apply { gridx = 0; gridy = y++; gridwidth = 2; anchor = GridBagConstraints.WEST; insets = Insets(4, 0, 0, 0) })
        contentPane.add(body, BorderLayout.CENTER)
        contentPane.add(JPanel(FlowLayout(FlowLayout.RIGHT)).apply { add(download); add(cancel) }, BorderLayout.SOUTH)
        rootPane.defaultButton = download
        defaultCloseOperation = DO_NOTHING_ON_CLOSE
        addWindowListener(object : java.awt.event.WindowAdapter() { override fun windowClosing(e: java.awt.event.WindowEvent) = leave() })

        download.addActionListener { error.isVisible = false; this.model.confirm() }
        cancel.addActionListener { leave() }
        job = this.model.state.collectOnEdt(controller.scope) { render(it) }
        this.model.open(entry)
        pack(); minimumSize = Dimension(560, height); setLocationRelativeTo(owner)
    }

    private fun leave() { if (model.state.value is DriverDl.Downloading) model.cancel() else { model.dismiss(); close() } }
    private fun close() { job?.cancel(); dispose() }

    private fun render(s: DriverDl) {
        when (s) {
            is DriverDl.Idle -> { if (!isVisible) return; if (progress.isVisible) { progress.isVisible = false; status.text = "Cancelled: nothing was installed"; download.isEnabled = true; download.text = "Download"; cancel.text = "Close" } }
            is DriverDl.Confirming -> { progress.isVisible = false; download.isEnabled = true; download.text = "Download"; cancel.text = "Cancel" }
            is DriverDl.Downloading -> {
                progress.isVisible = true; download.isEnabled = false; cancel.text = "Cancel"; error.isVisible = false
                progress.value = if (s.total > 0) (s.done * 1000 / s.total).toInt() else 0
                progress.string = if (s.total > 0) "${s.done * 100 / s.total}%" else ""
                status.text = "Downloading ${s.fileName}: ${formatSize(s.done)} of ${formatSize(s.total)}"
            }
            is DriverDl.Added -> { onChanged(); close() }
            is DriverDl.Failed -> {
                progress.isVisible = false; download.isEnabled = true; download.text = "Try again"; cancel.text = "Close"
                status.text = " "
                error.text = "<html><body style='width:560px'>${s.message.replace("&", "&amp;").replace("<", "&lt;")}</body></html>"; error.isVisible = true
                pack()
            }
        }
    }

    companion object {
        fun show(owner: Window?, controller: AppController, entry: CatalogEntry, onChanged: () -> Unit) { DriverDownloadDialog(owner, controller, entry, onChanged).isVisible = true }
    }
}

/** "Get the driver…" for a driver that is not on Maven Central: the vendor page to copy, and Add driver JAR… */
class ManualDriverDialog(owner: Window?, entry: CatalogEntry, onAdd: () -> Unit) : JDialog(owner, "Get the ${entry.name} driver", ModalityType.APPLICATION_MODAL) {
    init {
        name = "driver-manual-dialog"
        val body = JPanel(BorderLayout(0, 8)).apply { border = BorderFactory.createEmptyBorder(14, 16, 8, 16) }
        body.add(JLabel("<html><body style='width:420px'>${entry.name} is not on Maven Central, so Lighthouse cannot download it. Get the JAR from the vendor's page, then add it here.</body></html>"), BorderLayout.NORTH)
        val url = JTextField(entry.manualUrl.orEmpty(), 44).apply { name = "driver-manual-url"; isEditable = false }
        body.add(JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
            add(url)
            add(JButton("Copy").apply { name = "driver-manual-copy"; addActionListener { runCatching { java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(url.text), null) } } })
        }, BorderLayout.CENTER)
        contentPane.add(body, BorderLayout.CENTER)
        contentPane.add(JPanel(FlowLayout(FlowLayout.RIGHT)).apply {
            add(JButton("Add driver JAR…").apply { name = "driver-manual-add"; addActionListener { dispose(); onAdd() } })
            add(JButton("Close").apply { name = "driver-manual-close"; addActionListener { dispose() } })
        }, BorderLayout.SOUTH)
        pack(); setLocationRelativeTo(owner)
    }
}
