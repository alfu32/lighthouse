package lh.app.ui

import lh.app.vm.AppController
import lh.app.vm.Collision
import lh.app.vm.EnvCandidate
import lh.app.vm.EnvImports
import lh.model.Environment
import java.awt.Component
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.nio.file.Path
import javax.swing.JComboBox
import javax.swing.JFileChooser
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.filechooser.FileNameExtensionFilter

/** Import and export of environments and globals from the desktop (file choosers and the review dialog are replaceable for tests). */
object EnvTransfer {
    /** What the review dialog decided for one candidate. */
    data class Plan(val candidate: EnvCandidate, val toGlobals: Boolean, val collision: Collision)

    @Volatile var chooseFiles: (Component) -> List<Path>? = { parent ->
        val fc = JFileChooser().apply { isMultiSelectionEnabled = true; dialogTitle = "Import environments" }
        if (fc.showOpenDialog(parent) == JFileChooser.APPROVE_OPTION) fc.selectedFiles.map { it.toPath() } else null
    }

    @Volatile var chooseSave: (Component, String) -> Path? = { parent, suggested ->
        val fc = JFileChooser().apply {
            dialogTitle = "Export"; selectedFile = java.io.File(suggested)
            addChoosableFileFilter(FileNameExtensionFilter("Postman environment (JSON)", "json")); addChoosableFileFilter(FileNameExtensionFilter("Lighthouse YAML", "yaml"))
        }
        if (fc.showSaveDialog(parent) == JFileChooser.APPROVE_OPTION) fc.selectedFile.toPath() else null
    }

    @Volatile var askSecrets: (Component) -> Boolean = { parent ->
        JOptionPane.showConfirmDialog(parent, "Some variables are secret. Include their values in the file?\n\nNo: the secrets are exported with empty values.", "Secret values", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE) == JOptionPane.YES_OPTION
    }

    @Volatile var review: (Component, List<EnvCandidate>, Boolean) -> List<Plan>? = ::reviewDialog

    /** Asks for files, shows what will be created, applies. [root] null = no collection (globals only). Returns a one-line summary per outcome. */
    fun importFiles(parent: Component, controller: AppController, root: Path?): List<String> {
        val files = chooseFiles(parent) ?: return emptyList()
        val read = EnvImports.read(files)
        val out = read.problems.toMutableList()
        if (read.candidates.isEmpty()) return out
        val plans = review(parent, read.candidates, root != null) ?: return out
        for (p in plans) {
            try {
                if (p.toGlobals || root == null) {
                    val err = EnvImports.importGlobals(controller, p.candidate, p.collision)
                    out += err?.let { "Globals: $it" } ?: "Imported '${p.candidate.env.name}' into the globals (${p.candidate.env.vars.size} variables)"
                } else {
                    val name = EnvImports.importEnvironment(controller, root, p.candidate, p.collision)
                    out += "Imported environment '$name' (${p.candidate.env.vars.size} variables)"
                }
            } catch (e: Exception) { out += "${p.candidate.env.name}: ${e.message}" }
        }
        return out
    }

    /** Export of [env] (an environment, or the globals when [globals]). */
    fun exportEnvironment(parent: Component, env: Environment, globals: Boolean): String? {
        val file = chooseSave(parent, (if (globals) "globals" else env.name.replace(Regex("[^A-Za-z0-9._-]"), "_")) + ".json") ?: return null
        val postman = file.fileName.toString().endsWith(".json", true)
        val secrets = env.vars.any { it.secret && it.value.isNotEmpty() } && askSecrets(parent)
        return try { EnvImports.export(env, file, postman, globals, secrets); "Exported to $file" + if (env.vars.any { it.secret } && !secrets) " (secret values left out)" else "" } catch (e: Exception) { "Export failed: ${e.message}" }
    }

    private fun reviewDialog(parent: Component, cands: List<EnvCandidate>, canEnv: Boolean): List<Plan>? {
        val panel = JPanel(GridBagLayout())
        val rows = ArrayList<Triple<EnvCandidate, JComboBox<String>, JComboBox<Collision>>>()
        cands.forEachIndexed { i, c ->
            val target = JComboBox(if (c.globals && canEnv) arrayOf("Globals", "Environment") else if (!canEnv) arrayOf("Globals") else arrayOf("Environment")).apply { name = "import-target-$i"; isEnabled = itemCount > 1 }
            val collision = JComboBox(Collision.entries.toTypedArray()).apply { name = "import-collision-$i"; selectedItem = Collision.KEEP_BOTH }
            panel.add(JLabel("<html><b>${c.env.name.replace("<", "&lt;")}</b> · ${c.env.vars.size} variables, ${c.secrets} secret · ${c.format} · ${c.file.replace("<", "&lt;")}</html>"),
                GridBagConstraints().apply { gridx = 0; gridy = i; anchor = GridBagConstraints.WEST; weightx = 1.0; insets = Insets(2, 0, 2, 12) })
            panel.add(target, GridBagConstraints().apply { gridx = 1; gridy = i; insets = Insets(2, 0, 2, 6) })
            panel.add(JLabel("if it exists:"), GridBagConstraints().apply { gridx = 2; gridy = i; insets = Insets(2, 0, 2, 4) })
            panel.add(collision, GridBagConstraints().apply { gridx = 3; gridy = i; insets = Insets(2, 0, 2, 0) })
            rows += Triple(c, target, collision)
        }
        val ok = JOptionPane.showConfirmDialog(SwingUtilities.getWindowAncestor(parent) ?: parent, panel, "Import environments", JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE)
        if (ok != JOptionPane.OK_OPTION) return null
        return rows.map { (c, t, col) -> Plan(c, t.selectedItem == "Globals", col.selectedItem as Collision) }
    }
}
