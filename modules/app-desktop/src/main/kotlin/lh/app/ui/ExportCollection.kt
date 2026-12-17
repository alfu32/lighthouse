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
import lh.importers.SqlScriptExporter
import java.awt.Component
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JComboBox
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
        SQL("SQL script (.sql): the SQL requests only", "sql"),
    }

    /** Writes [root]'s collection to [target] (a folder for Bruno). Returns the number of warnings. */
    fun write(controller: AppController, root: Path, format: Format, target: Path): Int = writeWithNotes(controller, root, format, target).count { it.severity == Severity.WARNING }

    /** Like [write], returning every finding (the left-out SQL requests and the like) so the caller can show them. */
    fun writeWithNotes(controller: AppController, root: Path, format: Format, target: Path): List<lh.importers.Diagnostic> {
        val loaded = controller.workspace.collection(root)?.loaded ?: throw IllegalStateException("The collection is not open.")
        val (imported, sqlDiags) = if (format == Format.SQL) Exports.toImported(loaded) to emptyList() else Exports.withoutSql(Exports.toImported(loaded), format.name.lowercase().replaceFirstChar { it.uppercase() })
        if (format == Format.BRUNO) {
            return sqlDiags + BrunoExporter.write(imported, emptyList(), target)
        }
        val exported: Exported = when (format) {
            Format.SQL -> SqlScriptExporter.export(loaded)
            Format.POSTMAN -> PostmanExporter.export(imported)
            Format.INSOMNIA -> InsomniaExporter.export(imported)
            Format.CURL -> CurlExporter.export(imported)
            else -> HarExporter.export(imported)
        }
        val diagnostics = sqlDiags + exported.diagnostics
        if (diagnostics.any { it.severity == Severity.ERROR }) throw IllegalStateException(diagnostics.first { it.severity == Severity.ERROR }.message)
        target.toAbsolutePath().parent?.let { Files.createDirectories(it) }
        Files.writeString(target, exported.text)
        return diagnostics
    }

    /** Asks for the format and the target, then writes. Returns a status line, or null when cancelled. */
    fun run(parent: Component, controller: AppController, root: Path?): String? {
        if (root == null) { JOptionPane.showMessageDialog(parent, "Open a collection first.", "Export", JOptionPane.INFORMATION_MESSAGE); return null }
        val name = controller.workspace.collection(root)?.name ?: root.fileName.toString()
        val box = JComboBox(Format.entries.map { it.label }.toTypedArray()).apply { this.name = "export-format" }
        val form = JPanel(java.awt.GridLayout(0, 1, 0, 4)).apply { add(JLabel("Export \"$name\" as:")); add(box) }
        if (JOptionPane.showConfirmDialog(parent, form, "Export collection", JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return null
        val format = Format.entries[box.selectedIndex]
        val target = if (format == Format.BRUNO) FileDialogs.chooseFolder(parent, FilePurpose.EXPORT, "Export ${format.label}")
        else FileDialogs.saveFile(parent, FilePurpose.EXPORT, "Export ${format.label}", "${name.replace(Regex("[^A-Za-z0-9._-]+"), "-")}.${format.extension}",
            listOf(FileTypeFilter(format.label, format.extension!!)))
        if (target == null) return null
        return try {
            val notes = writeWithNotes(controller, root, format, target).filter { it.severity == Severity.WARNING }
            "Exported $name to ${target.fileName}" + if (notes.isNotEmpty()) " (${notes.size} warning(s): ${notes.first().message})" else ""
        } catch (e: Exception) {
            JOptionPane.showMessageDialog(parent, e.message ?: e.toString(), "Export failed", JOptionPane.ERROR_MESSAGE)
            null
        }
    }
}
