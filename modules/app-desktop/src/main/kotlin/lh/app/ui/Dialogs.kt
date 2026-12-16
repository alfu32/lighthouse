package lh.app.ui

import lh.app.vm.AppController
import lh.app.vm.CommandPaletteModel
import lh.app.vm.ImportTarget
import lh.model.Environment
import lh.model.KeyValue
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.Window
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.nio.file.Path
import javax.swing.BorderFactory
import javax.swing.ButtonGroup
import javax.swing.DefaultListCellRenderer
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JRadioButton
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.ListSelectionModel
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

/** Environment manager (FR-ENV-02/03): list on the left, variables with a secret flag on the right. */
class EnvironmentsDialog(owner: Window?, private val controller: AppController, private val root: Path) : JDialog(owner, "Environments", ModalityType.APPLICATION_MODAL) {
    private val names = DefaultListModel<String>()
    private val list = JList(names).apply { selectionMode = ListSelectionModel.SINGLE_SELECTION }
    private val table = KeyValueEditor(lh.app.vm.KvKind.VARIABLES, showSecret = true, keyHeader = "Variable")
    private val note = JLabel(" ")
    private val pending = LinkedHashMap<String, List<KeyValue>>()
    private var loading = false
    private var selected: String? = null

    init {
        val ws = controller.workspace
        (ws.collection(root)?.environments.orEmpty() + pending.keys).distinct().forEach(names::addElement)
        table.onChange = { rows -> if (!loading) selected?.let { pending[it] = rows } }
        list.addListSelectionListener { if (!it.valueIsAdjusting) select(list.selectedValue) }

        val left = JPanel(BorderLayout()).apply {
            add(JScrollPane(list), BorderLayout.CENTER)
            add(JPanel(FlowLayout(FlowLayout.LEFT, 4, 4)).apply {
                add(JButton("New").apply { addActionListener { create() } })
                add(JButton("Delete").apply { addActionListener { delete() } })
                add(JButton("Import…").apply {
                    name = "env-dialog-import"
                    addActionListener {
                        EnvTransfer.importFiles(this@EnvironmentsDialog, controller, root)
                        names.clear(); (controller.workspace.collection(root)?.environments.orEmpty() + pending.keys).distinct().forEach(names::addElement)
                    }
                })
            }, BorderLayout.SOUTH)
            preferredSize = Dimension(200, 300)
        }
        val right = JPanel(BorderLayout()).apply { add(note, BorderLayout.NORTH); add(table, BorderLayout.CENTER) }
        contentPane.add(JSplitPane(JSplitPane.HORIZONTAL_SPLIT, left, right).apply { dividerLocation = 200 }, BorderLayout.CENTER)
        contentPane.add(JPanel(FlowLayout(FlowLayout.RIGHT)).apply {
            add(JButton("Save").apply { addActionListener { save() } })
            add(JButton("Close").apply { addActionListener { dispose() } })
        }, BorderLayout.SOUTH)
        size = Dimension(820, 460)
        // `{{other}}` references inside variable values: highlighted, hover shows the value, `{{` completes (the collection's scope)
        VariableUi.attach(contentPane as javax.swing.JComponent, VariableSupport.forScope(controller, root, null))
        setLocationRelativeTo(owner)
        val active = controller.workspace.activeEnvironmentName(root)
        if (active != null) list.setSelectedValue(active, true) else if (names.size() > 0) list.selectedIndex = 0
    }

    private fun select(name: String?) {
        selected = name
        loading = true
        try {
            if (name == null) { table.setRows(emptyList()); note.text = " "; return }
            val rows = pending[name] ?: runCatching {
                val loaded = controller.workspace.envRepo.load(root, name)
                note.text = when {
                    loaded.secretsLocked -> "Secret values are locked: no master key available (set LH_MASTER_KEY)."
                    loaded.plaintextSecrets.isNotEmpty() -> "Secrets stored in plain text in the file: ${loaded.plaintextSecrets.joinToString()} (saving moves them to the encrypted file)."
                    else -> " "
                }
                loaded.environment.vars
            }.getOrDefault(emptyList())
            if (pending[name] == null) note.text = note.text.ifBlank { " " }
            table.setRows(rows)
        } finally { loading = false }
    }

    private fun create() {
        val name = (JOptionPane.showInputDialog(this, "Environment name:", "New environment", JOptionPane.PLAIN_MESSAGE) as? String)?.trim().orEmpty()
        if (name.isEmpty() || names.contains(name)) return
        pending[name] = emptyList()
        names.addElement(name)
        list.setSelectedValue(name, true)
    }

    private fun delete() {
        val name = list.selectedValue ?: return
        if (JOptionPane.showConfirmDialog(this, "Delete environment '$name'?", "Delete", JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return
        runCatching { controller.workspace.envRepo.delete(root, name) }
        pending.remove(name)
        names.removeElement(name)
        controller.workspace.refreshEnvironments(root)
        controller.persistSession()
    }

    private fun save() {
        val errors = mutableListOf<String>()
        for ((name, vars) in pending.toMap()) {
            try {
                controller.workspace.envRepo.save(root, Environment(name, vars))
                pending.remove(name)
            } catch (e: Exception) { errors += "$name: ${e.message}" }
        }
        controller.workspace.refreshEnvironments(root)
        controller.persistSession()
        if (errors.isNotEmpty()) JOptionPane.showMessageDialog(this, errors.joinToString("\n"), "Could not save", JOptionPane.ERROR_MESSAGE)
        else note.text = "Saved."
    }
}

/** Import wizard (FR-WS-09, FR-WS-11): pick a file or folder, choose the target, read the diagnostics. */
class ImportDialog(owner: Window?, private val controller: AppController, defaultRoot: Path?) : JDialog(owner, "Import", ModalityType.APPLICATION_MODAL) {
    private val source = JTextField(46).apply { name = "import-source" }
    private val detected = JLabel(" ")
    private val newRadio = JRadioButton("New collection in folder:", defaultRoot == null)
    private val existingRadio = JRadioButton("Into an open collection:", defaultRoot != null)
    private val newDir = JTextField(36).apply { name = "import-new-dir" }
    private val existing = JComboBox<Path>().apply {
        controller.workspace.collections.value.forEach { addItem(it.root) }
        defaultRoot?.let { selectedItem = it.toAbsolutePath().normalize() }
        renderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(l: JList<*>, v: Any?, i: Int, sel: Boolean, foc: Boolean) =
                super.getListCellRendererComponent(l, (v as? Path)?.let { controller.workspace.collection(it)?.name ?: it.toString() }, i, sel, foc)
        }
    }
    private val report = JTextArea(10, 60).apply { isEditable = false; font = Themes.monospace(12) }
    private val importButton = JButton("Import")

    // HAR options (FR-WS-10); shown only when the chosen file is detected as a HAR capture
    private val harKeepHeaders = javax.swing.JCheckBox("Keep browser headers (Host, Content-Length, sec-*)")
    private val harKeepCookies = javax.swing.JCheckBox("Keep cookies (as secret variables)")
    private val harOnlyXhr = javax.swing.JCheckBox("Only XHR / fetch / WebSocket")
    private val harStatic = javax.swing.JCheckBox("Include images, fonts, CSS and scripts")
    private val harDedupe = javax.swing.JCheckBox("Merge identical requests")
    private val harFlat = javax.swing.JCheckBox("Flat list (no folders)")
    private val harNoResponses = javax.swing.JCheckBox("Do not save responses as examples")
    private val harMime = JTextField(16).apply { toolTipText = "Comma separated MIME globs, e.g. application/json, text/*" }
    private val harUrl = JTextField(16).apply { toolTipText = "Regular expression matched against the URL" }
    private val harHost = JTextField(16).apply { toolTipText = "Comma separated hosts, e.g. api.example.com, *.example.com" }
    private val harStatus = JTextField(8).apply { toolTipText = "Comma separated statuses, e.g. 200, 2xx" }
    private val harPanel = JPanel(GridBagLayout()).apply {
        border = BorderFactory.createTitledBorder("HAR options")
        isVisible = false
        fun cell(c: java.awt.Component, x: Int, y: Int, w: Int = 1) = add(c, GridBagConstraints().apply { gridx = x; gridy = y; gridwidth = w; anchor = GridBagConstraints.WEST; fill = GridBagConstraints.HORIZONTAL; weightx = 1.0; insets = Insets(1, 4, 1, 4) })
        cell(harKeepHeaders, 0, 0); cell(harKeepCookies, 1, 0)
        cell(harOnlyXhr, 0, 1); cell(harStatic, 1, 1)
        cell(harDedupe, 0, 2); cell(harFlat, 1, 2)
        cell(harNoResponses, 0, 3)
        cell(JLabel("MIME types:"), 0, 4); cell(harMime, 1, 4)
        cell(JLabel("URL pattern:"), 0, 5); cell(harUrl, 1, 5)
        cell(JLabel("Hosts:"), 0, 6); cell(harHost, 1, 6)
        cell(JLabel("Statuses:"), 0, 7); cell(harStatus, 1, 7)
    }

    private fun csv(f: JTextField) = f.text.split(',').map { it.trim() }.filter { it.isNotEmpty() }

    private fun harOptions() = lh.importers.HarOptions(
        keepAllHeaders = harKeepHeaders.isSelected, keepCookies = harKeepCookies.isSelected, onlyXhr = harOnlyXhr.isSelected,
        mimeTypes = csv(harMime), urlPattern = harUrl.text.trim().ifEmpty { null }, hosts = csv(harHost), statuses = csv(harStatus),
        includeStatic = harStatic.isSelected, dedupe = harDedupe.isSelected, flat = harFlat.isSelected, includeResponses = !harNoResponses.isSelected,
    )

    init {
        ButtonGroup().also { it.add(newRadio); it.add(existingRadio) }
        val form = JPanel(GridBagLayout()).apply { border = BorderFactory.createEmptyBorder(10, 10, 4, 10) }
        fun row(y: Int, left: java.awt.Component?, mid: java.awt.Component, right: java.awt.Component? = null) {
            left?.let { form.add(it, GridBagConstraints().apply { gridx = 0; gridy = y; anchor = GridBagConstraints.WEST; insets = Insets(3, 3, 3, 8) }) }
            form.add(mid, GridBagConstraints().apply { gridx = 1; gridy = y; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL; insets = Insets(3, 3, 3, 3) })
            right?.let { form.add(it, GridBagConstraints().apply { gridx = 2; gridy = y; insets = Insets(3, 3, 3, 3) }) }
        }
        row(0, JLabel("File or folder:"), source, JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 4, 0)).apply {
            add(JButton("File…").apply { name = "import-browse-file"; addActionListener { browseSource() } })
            add(JButton("Folder…").apply { name = "import-browse-folder"; addActionListener { browseSourceFolder() } })
        })
        row(1, null, detected)
        row(2, newRadio, newDir, JButton("Browse…").apply { addActionListener { browseDir() } })
        row(3, existingRadio, existing)
        row(4, null, harPanel)
        contentPane.add(form, BorderLayout.NORTH)
        contentPane.add(JScrollPane(report).apply { border = BorderFactory.createTitledBorder("Report") }, BorderLayout.CENTER)
        contentPane.add(JPanel(FlowLayout(FlowLayout.RIGHT)).apply {
            add(JLabel("Supports Postman, Insomnia, Bruno, OpenAPI, HAR and cURL.").apply { foreground = Themes.muted() })
            add(importButton.apply { addActionListener { runImport() } })
            add(JButton("Close").apply { addActionListener { dispose() } })
        }, BorderLayout.SOUTH)
        source.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = detect()
            override fun removeUpdate(e: DocumentEvent) = detect()
            override fun changedUpdate(e: DocumentEvent) = detect()
        })
        pack(); setLocationRelativeTo(owner)
    }

    private fun detect() {
        val p = runCatching { Path.of(source.text.trim()) }.getOrNull()
        val name = p?.takeIf { java.nio.file.Files.exists(it) }?.let { controller.detectImport(it) }
        detected.text = if (source.text.isBlank()) " " else name?.let { "Detected: $it" } ?: "Format not recognised"
        harPanel.isVisible = name == lh.importers.HarImporter.displayName
        if (harPanel.isVisible) pack()
        if (name != null && newDir.text.isBlank() && p != null) newDir.text = (p.parent ?: p).resolve(p.fileName.toString().substringBeforeLast('.') + "-lighthouse").toString()
    }

    private fun browseSource() {
        FileDialogs.openFile(this, FilePurpose.IMPORT, "Import file", initial = importStart())?.let { source.text = it.toAbsolutePath().toString() }
    }

    private fun browseSourceFolder() {
        FileDialogs.chooseFolder(this, FilePurpose.IMPORT, "Import folder", initial = importStart())?.let { source.text = it.toAbsolutePath().toString() }
    }

    private fun importStart(): Path? = source.text.trim().takeIf { it.isNotEmpty() }?.let { runCatching { Path.of(it) }.getOrNull() }

    private fun browseDir() {
        FileDialogs.chooseFolder(this, FilePurpose.IMPORT_TARGET, "Folder for the new collection", initial = newDir.text.trim().takeIf { it.isNotEmpty() }?.let { runCatching { Path.of(it) }.getOrNull() })?.let { newDir.text = it.toAbsolutePath().toString() }
    }

    private fun runImport() {
        val src = runCatching { Path.of(source.text.trim()) }.getOrNull()
        if (src == null || !java.nio.file.Files.exists(src)) { report.text = "Choose an existing file or folder."; return }
        val target = if (newRadio.isSelected) {
            if (newDir.text.isBlank()) { report.text = "Choose the folder for the new collection."; return }
            ImportTarget.NewCollection(Path.of(newDir.text.trim()))
        } else {
            val root = existing.selectedItem as? Path ?: run { report.text = "No collection is open."; return }
            ImportTarget.IntoExisting(root)
        }
        val har = if (harPanel.isVisible) harOptions() else null
        importButton.isEnabled = false
        report.text = "Importing…"
        Thread {
            val text = try {
                val out = controller.importFrom(src, target, har)
                buildString {
                    appendLine(if (out.root == null) "Nothing was imported." else "Imported ${out.requests} requests, ${out.folders} folders, ${out.environments} environments into ${out.root}.")
                    out.messages.forEach { appendLine(it) }
                }
            } catch (e: Exception) { "Import failed: ${e.message}" }
            SwingUtilities.invokeLater { report.text = text; report.caretPosition = 0; importButton.isEnabled = true }
        }.apply { isDaemon = true; name = "lh-import" }.start()
    }
}

/** Ctrl+K palette (FR-UI-02): type to filter, arrows to move, Enter to run, Esc to close. */
class CommandPaletteDialog(owner: Window?, private val model: CommandPaletteModel) : JDialog(owner, "Command palette", ModalityType.APPLICATION_MODAL) {
    private val input = JTextField().apply { putClientProperty("JTextField.placeholderText", "Type a command or request name…") }
    private val items = DefaultListModel<lh.app.vm.Command>()
    private val list = JList(items).apply { selectionMode = ListSelectionModel.SINGLE_SELECTION; visibleRowCount = 10 }

    init {
        isUndecorated = true
        rootPane.border = BorderFactory.createLineBorder(Themes.muted())
        list.cellRenderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(l: JList<*>, v: Any?, i: Int, sel: Boolean, foc: Boolean): java.awt.Component {
                val c = super.getListCellRendererComponent(l, v, i, sel, foc) as JLabel
                (v as? lh.app.vm.Command)?.let { cmd ->
                    val cat = if (cmd.category.isNotEmpty()) "<span style='color:gray'>${cmd.category}: </span>" else ""
                    val key = cmd.shortcut?.let { "&nbsp;&nbsp;<span style='color:gray'>$it</span>" } ?: ""
                    c.text = "<html>$cat${cmd.title.replace("<", "&lt;")}$key</html>"
                }
                c.border = BorderFactory.createEmptyBorder(3, 8, 3, 8)
                return c
            }
        }
        contentPane.add(input.apply { border = BorderFactory.createEmptyBorder(8, 10, 8, 10) }, BorderLayout.NORTH)
        contentPane.add(JScrollPane(list), BorderLayout.CENTER)
        input.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = refresh()
            override fun removeUpdate(e: DocumentEvent) = refresh()
            override fun changedUpdate(e: DocumentEvent) = refresh()
        })
        input.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                when (e.keyCode) {
                    KeyEvent.VK_DOWN -> move(1)
                    KeyEvent.VK_UP -> move(-1)
                    KeyEvent.VK_ENTER -> run()
                    KeyEvent.VK_ESCAPE -> dispose()
                }
            }
        })
        list.onClick(target = { list.indexAt(it) }) { _, _, _ -> run() }
        refresh()
        size = Dimension(620, 340)
        setLocationRelativeTo(owner)
        owner?.let { setLocation(it.x + (it.width - width) / 2, it.y + 80) }
    }

    private fun refresh() {
        items.clear()
        model.filter(input.text).forEach(items::addElement)
        if (items.size() > 0) list.selectedIndex = 0
    }

    private fun move(d: Int) {
        if (items.isEmpty) return
        list.selectedIndex = (list.selectedIndex + d).coerceIn(0, items.size() - 1)
        list.ensureIndexIsVisible(list.selectedIndex)
    }

    private fun run() {
        val c = list.selectedValue ?: return
        dispose()
        SwingUtilities.invokeLater { c.action() }
    }
}
