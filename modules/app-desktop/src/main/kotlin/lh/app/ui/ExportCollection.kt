package lh.app.ui

import lh.app.vm.AppController
import lh.importers.BrunoExporter
import lh.importers.CurlExporter
import lh.importers.Exported
import lh.importers.Exports
import lh.importers.HarExporter
import lh.importers.InsomniaExporter
import lh.importers.PostmanExporter
import lh.importers.Severity
import java.awt.Component
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JComboBox
import javax.swing.JFileChooser
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel

/** "Export…": writes the active collection in another tool's format (the same exporters as `lh export`). */
object ExportCollection {
    enum class Format(val label: String, val extension: String?) {
        POSTMAN("Postman collection v2.1 (.json)", "json"),
        INSOMNIA("Insomnia export v4 (.json)", "json"),
        BRUNO("Bruno collection (folder)", null),
        CURL("cURL commands (.sh)", "sh"),
        HAR("HAR 1.2 (.har)", "har"),
    }

    /** Writes [root]'s collection to [target] (a folder for Bruno). Returns the number of warnings. */
    fun write(controller: AppController, root: Path, format: Format, target: Path): Int {
        val loaded = controller.workspace.collection(root)?.loaded ?: throw IllegalStateException("The collection is not open.")
        val imported = Exports.toImported(loaded)
        if (format == Format.BRUNO) {
            return BrunoExporter.write(imported, emptyList(), target).count { it.severity == Severity.WARNING }
        }
        val exported: Exported = when (format) {
            Format.POSTMAN -> PostmanExporter.export(imported)
            Format.INSOMNIA -> InsomniaExporter.export(imported)
            Format.CURL -> CurlExporter.export(imported)
            else -> HarExporter.export(imported)
        }
        if (exported.diagnostics.any { it.severity == Severity.ERROR }) throw IllegalStateException(exported.diagnostics.first { it.severity == Severity.ERROR }.message)
        target.toAbsolutePath().parent?.let { Files.createDirectories(it) }
        Files.writeString(target, exported.text)
        return exported.diagnostics.count { it.severity == Severity.WARNING }
    }

    /** Asks for the format and the target, then writes. Returns a status line, or null when cancelled. */
    fun run(parent: Component, controller: AppController, root: Path?): String? {
        if (root == null) { JOptionPane.showMessageDialog(parent, "Open a collection first.", "Export", JOptionPane.INFORMATION_MESSAGE); return null }
        val name = controller.workspace.collection(root)?.name ?: root.fileName.toString()
        val box = JComboBox(Format.entries.map { it.label }.toTypedArray()).apply { this.name = "export-format" }
        val form = JPanel(java.awt.GridLayout(0, 1, 0, 4)).apply { add(JLabel("Export \"$name\" as:")); add(box) }
        if (JOptionPane.showConfirmDialog(parent, form, "Export collection", JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return null
        val format = Format.entries[box.selectedIndex]
        val fc = JFileChooser().apply {
            dialogTitle = "Export ${format.label}"
            if (format == Format.BRUNO) fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
            else selectedFile = File("${name.replace(Regex("[^A-Za-z0-9._-]+"), "-")}.${format.extension}")
        }
        if (fc.showSaveDialog(parent) != JFileChooser.APPROVE_OPTION) return null
        return try {
            val warnings = write(controller, root, format, fc.selectedFile.toPath())
            "Exported $name to ${fc.selectedFile.name}" + if (warnings > 0) " ($warnings warning(s))" else ""
        } catch (e: Exception) {
            JOptionPane.showMessageDialog(parent, e.message ?: e.toString(), "Export failed", JOptionPane.ERROR_MESSAGE)
            null
        }
    }
}
