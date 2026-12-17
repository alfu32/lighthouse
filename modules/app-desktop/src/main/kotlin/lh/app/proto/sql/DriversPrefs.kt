package lh.app.proto.sql

import lh.app.ui.FileDialogs
import lh.app.ui.FilePurpose
import lh.app.ui.FileTypeFilter
import lh.app.ui.Themes
import lh.app.vm.AppController
import lh.sql.SqlDrivers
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
    private val remove = JButton("Remove").apply { name = "pref-driver-remove" }

    init {
        border = BorderFactory.createEmptyBorder(12, 14, 12, 14)
        add(JLabel("<html>Bundled drivers: PostgreSQL, SQLite, H2 and SQL Server. For any other database add its JDBC driver JAR here.<br>" +
            "A driver JAR runs inside Lighthouse with your privileges: add only JARs you trust. Lighthouse never downloads drivers, and a collection cannot load one.</html>").apply { foreground = Themes.muted() }, BorderLayout.NORTH)
        add(JScrollPane(list), BorderLayout.CENTER)
        add(JPanel(BorderLayout()).apply {
            add(JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply { add(add@ this@DriversPrefsPanel.add); add(remove) }, BorderLayout.NORTH)
            add(details, BorderLayout.SOUTH)
        }, BorderLayout.SOUTH)
        add.addActionListener {
            val jar = FileDialogs.openFile(this, FilePurpose.JDBC_DRIVER, "JDBC driver JAR", listOf(FileTypeFilter("JAR files", "jar"))) ?: return@addActionListener
            if (!JdbcUrlDialog.confirmTrust(this, jar)) return@addActionListener
            try { SqlDrivers.addUserJar(jar) } catch (e: Exception) { details.text = e.message.orEmpty().lineSequence().first(); return@addActionListener }
            controller.updateSettings { s -> if (jar.toString() in s.driverJars) s else s.copy(driverJars = s.driverJars + jar.toString()) }
            reload()
        }
        remove.addActionListener {
            val v = list.selectedValue?.substringBefore("   ") ?: return@addActionListener
            runCatching { SqlDrivers.removeUserJar(Path.of(v)) }
            controller.updateSettings { s -> s.copy(driverJars = s.driverJars - v) }
            reload()
        }
        reload()
    }

    fun reload() {
        model.clear()
        val errors = SqlDrivers.lastErrors()
        val loaded = SqlDrivers.userJars().associateBy { it.path.toString() }
        controller.settings.value.driverJars.forEach { p ->
            val j = loaded[p]
            model.addElement(p + "   " + (j?.let { if (it.classNames.isEmpty()) "no driver found in this JAR" else it.classNames.joinToString(", ") } ?: (errors[p] ?: "not loaded")))
        }
        details.text = if (model.isEmpty) "No extra drivers added" else " "
    }
}
