package lh.app.proto.sql

import lh.app.ui.FileDialogs
import lh.app.ui.FilePurpose
import lh.app.ui.FileTypeFilter
import lh.app.ui.Themes
import lh.app.vm.AppController
import lh.sql.DriverCatalog
import lh.sql.SqlDrivers
import lh.app.vm.DriverDownloadModel
import lh.app.vm.DriverDownloadsProvider
import lh.app.vm.SettingsDriverRegistry
import javax.swing.JMenuItem
import javax.swing.JPopupMenu
import javax.swing.SwingUtilities
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.nio.file.Path
import javax.swing.BorderFactory
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JScrollPane

/** Applies the JARs saved in the settings (called once at start-up and after changes). A JAR that cannot be loaded is reported, never fatal. */
object DriverSettings {
    fun apply(controller: AppController): Map<String, String> {
        val paths = controller.settings.value.driverJars.map { Path.of(it) }
        runCatching { SqlDrivers.setUserJars(paths) }
        return SqlDrivers.lastErrors()
    }
}

/** Preferences > Database drivers. */
class DriversPrefsPanel(private val controller: AppController) : JPanel(BorderLayout(0, 8)) {
    private val model = DefaultListModel<String>()
    val list = JList(model).apply { name = "pref-driver-list" }
    private val details = JLabel(" ").apply { name = "pref-driver-details"; foreground = Themes.muted() }
    private val add = JButton("Add JAR…").apply { name = "pref-driver-add" }
    private val download = JButton("Download…").apply { name = "pref-driver-download"; toolTipText = "Drivers Lighthouse knows how to fetch from Maven Central (asks before downloading)" }
    private val remove = JButton("Remove").apply { name = "pref-driver-remove" }

    init {
        border = BorderFactory.createEmptyBorder(12, 14, 12, 14)
        add(JLabel("<html>Bundled drivers: PostgreSQL, SQLite, H2 and SQL Server. For any other database add its JDBC driver JAR here.<br>" +
            "A driver JAR runs inside Lighthouse with your privileges: add only JARs you trust. Lighthouse downloads a driver only when you click Download… and confirm; a collection cannot load one.</html>").apply { foreground = Themes.muted() }, BorderLayout.NORTH)
        add(JScrollPane(list), BorderLayout.CENTER)
        add(JPanel(BorderLayout()).apply {
            add(JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply { add(add@ this@DriversPrefsPanel.add); add(download); add(remove) }, BorderLayout.NORTH)
            add(details, BorderLayout.SOUTH)
        }, BorderLayout.SOUTH)
        add.addActionListener { addJar() }
        download.addActionListener { showCatalog() }
        remove.addActionListener {
            val v = list.selectedValue?.substringBefore("   ") ?: return@addActionListener
            val downloads = DriverDownloadsProvider.get()
            val entry = DriverCatalog.entries.firstOrNull { e -> downloads.mainFile(e)?.toAbsolutePath()?.normalize() == Path.of(v).toAbsolutePath().normalize() }
            if (entry != null) {
                // A driver Lighthouse downloaded: the loader is closed, the files deleted and the setting dropped.
                details.text = DriverDownloadModel(downloads, SettingsDriverRegistry(controller)).remove(entry)?.let { "Cannot remove: $it" } ?: " "
            } else {
                runCatching { SqlDrivers.removeUserJar(Path.of(v)) }
                controller.updateSettings { s -> s.copy(driverJars = s.driverJars - v) }
            }
            val msg = details.text
            reload(); if (msg.isNotBlank()) details.text = msg
        }
        reload()
    }

    /** The drop-down of catalog drivers with their state; picking one opens the confirmation (the only way a download starts). */
    private fun showCatalog() {
        val downloads = DriverDownloadsProvider.get()
        val menu = JPopupMenu().apply { name = "pref-driver-catalog" }
        for (e in DriverCatalog.entries) {
            val state = when { !e.downloadable -> "from the vendor"; downloads.isInstalled(e) -> "installed"; else -> "not installed" }
            val label = e.name + (if (e.downloadable) " ${e.version}" else "") + "  ·  " + state + (if (e.downloadable && state != "installed") "  ·  " + formatSize(e.totalBytes) else "")
            menu.add(JMenuItem(label).apply {
                name = "pref-driver-dl-${e.dialect}"
                isEnabled = state != "installed"
                addActionListener {
                    val w = SwingUtilities.getWindowAncestor(this@DriversPrefsPanel)
                    if (e.downloadable) DriverDownloadDialog.show(w, controller, e) { reload() }
                    else ManualDriverDialog(w, e) { addJar() }.isVisible = true
                }
            })
        }
        menu.show(download, 0, download.height)
    }

    private fun addJar() {
        val jar = FileDialogs.openFile(this, FilePurpose.JDBC_DRIVER, "JDBC driver JAR", listOf(FileTypeFilter("JAR files", "jar"))) ?: return
        if (!JdbcUrlDialog.confirmTrust(this, jar)) return
        try { SqlDrivers.addUserJar(jar) } catch (e: Exception) { details.text = e.message.orEmpty().lineSequence().first(); return }
        controller.updateSettings { s -> if (jar.toString() in s.driverJars) s else s.copy(driverJars = s.driverJars + jar.toString()) }
        reload()
    }

    fun reload() {
        model.clear()
        val errors = SqlDrivers.lastErrors()
        val loaded = SqlDrivers.userJars().associateBy { it.path.toString() }
        controller.settings.value.driverJars.forEach { p ->
            val j = loaded[p]
            val downloaded = DriverCatalog.entries.any { e -> e.main?.fileName == Path.of(p).fileName?.toString() && Path.of(p).parent?.fileName?.toString() == "drivers" }
            model.addElement(p + "   " + (if (downloaded) "(downloaded) " else "") + (j?.let { if (it.classNames.isEmpty()) "no driver found in this JAR" else it.classNames.joinToString(", ") } ?: (errors[p] ?: "not loaded")))
        }
        details.text = if (model.isEmpty) "No extra drivers added" else " "
    }
}
