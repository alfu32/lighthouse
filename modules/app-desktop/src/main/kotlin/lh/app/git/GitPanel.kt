package lh.app.git

import lh.app.ui.Themes
import lh.app.ui.collectOnEdt
import lh.app.vm.AppController
import lh.git.ChangeKind
import lh.git.ChangeType
import lh.git.CommitInfo
import lh.git.FieldChange
import lh.git.FieldConflict
import lh.git.FileChange
import lh.git.RequestDiff
import lh.git.Side
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Color
import java.awt.Component
import java.awt.FlowLayout
import java.awt.Font
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.DefaultComboBoxModel
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.JTabbedPane
import javax.swing.JTable
import javax.swing.JTextArea
import javax.swing.JTextPane
import javax.swing.ListSelectionModel
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer
import javax.swing.text.SimpleAttributeSet
import javax.swing.text.StyleConstants

internal fun kindColor(k: ChangeKind): Color = when (k) {
    ChangeKind.ADDED, ChangeKind.UNTRACKED -> Color(0x2E, 0x9E, 0x5B)
    ChangeKind.MODIFIED, ChangeKind.RENAMED -> Color(0xD9, 0x8E, 0x1F)
    ChangeKind.DELETED -> Color(0xD0, 0x3B, 0x3B)
    ChangeKind.CONFLICTED -> Color(0xA8, 0x4B, 0xD0)
}

internal fun kindLetter(k: ChangeKind): String = when (k) {
    ChangeKind.ADDED -> "A"; ChangeKind.UNTRACKED -> "U"; ChangeKind.MODIFIED -> "M"; ChangeKind.RENAMED -> "R"; ChangeKind.DELETED -> "D"; ChangeKind.CONFLICTED -> "!"
}

/** The Git view (FR-GIT-01..03): changed files in staged/unstaged groups, field-level and text diff, commit box, branches and sync. */
class GitPanel(private val controller: AppController, private val git: GitModel) : JPanel(BorderLayout()) {
    private val cards = CardLayout()
    private val body = JPanel(cards)

    // toolbar
    private val branchBox = JComboBox<String>()
    private val newBranchBtn = JButton("New branch…")
    private val mergeBtn = JButton("Merge…")
    private val fetchBtn = JButton("Fetch")
    private val pullBtn = JButton("Pull")
    private val pushBtn = JButton("Push")
    private val stashBtn = JButton("Stash")
    private val popBtn = JButton("Pop")
    private val refreshBtn = JButton("Refresh")
    private val syncLabel = JLabel(" ").apply { foreground = Themes.muted() }

    // lists
    private val conflictModel = DefaultListModel<FileChange>()
    private val stagedModel = DefaultListModel<FileChange>()
    private val changesModel = DefaultListModel<FileChange>()
    private val conflictList: JList<FileChange> = fileList(conflictModel, staged = false, conflict = true)
    private val stagedList: JList<FileChange> = fileList(stagedModel, staged = true)
    private val changesList: JList<FileChange> = fileList(changesModel, staged = false)
    private val conflictBox = JPanel(BorderLayout())
    private val stagedTitle = JLabel("Staged changes").apply { font = font.deriveFont(Font.BOLD) }
    private val changesTitle = JLabel("Changes").apply { font = font.deriveFont(Font.BOLD) }
    private val unstageAllBtn = JButton("Unstage all")
    private val stageAllBtn = JButton("Stage all")
    private val discardBtn = JButton("Discard")

    // commit
    private val messageArea = JTextArea(3, 20).apply { lineWrap = true; wrapStyleWord = true; font = Themes.monospace(12) }
    private val amendBox = JCheckBox("Amend last commit")
    private val commitBtn = JButton("Commit").apply { putClientProperty("JButton.buttonType", "default") }

    // right side
    private val fieldsModel = FieldsTableModel()
    private val fieldsTable = JTable(fieldsModel).apply { rowHeight = 22; setShowGrid(false) }
    private val conflictsModel = ConflictTableModel()
    private val conflictsTable = JTable(conflictsModel).apply { rowHeight = 22 }
    private val fieldsCards = CardLayout()
    private val fieldsHolder = JPanel(fieldsCards)
    private val fieldsNote = JLabel(" ").apply { foreground = Themes.muted(); border = BorderFactory.createEmptyBorder(2, 4, 2, 4) }
    private val diffPane = JTextPane().apply { isEditable = false; font = Themes.monospace(12) }
    private val fileHistory = DefaultListModel<CommitInfo>()
    private val branchLog = DefaultListModel<CommitInfo>()
    private val resolveBar = JPanel(FlowLayout(FlowLayout.LEFT, 6, 2))
    private val oursBtn = JButton("Take ours")
    private val theirsBtn = JButton("Take theirs")
    private val mergeFieldsBtn = JButton("Merge fields")
    private val abortBtn = JButton("Abort merge")

    // no repository / banner
    private val initBtn = JButton("Initialize repository")
    private val ignoreBanner = JPanel(BorderLayout(8, 0))
    private val ignoreLabel = JLabel(" ")
    private val ignoreBtn = JButton("Add to .gitignore")
    private val message = JLabel(" ").apply { foreground = Themes.muted() }
    private val tabs = JTabbedPane()

    private var syncing = false
    private var timer: Timer? = null

    private fun fileList(m: DefaultListModel<FileChange>, staged: Boolean, conflict: Boolean = false): JList<FileChange> = JList(m).apply {
        selectionMode = ListSelectionModel.MULTIPLE_INTERVAL_SELECTION
        fixedCellHeight = 24
        name = if (conflict) "git-conflicts" else if (staged) "git-staged" else "git-changes"
        cellRenderer = object : javax.swing.DefaultListCellRenderer() {
            override fun getListCellRendererComponent(l: JList<*>, v: Any?, i: Int, sel: Boolean, focus: Boolean): Component {
                val c = v as FileChange
                val kind = if (conflict) ChangeKind.CONFLICTED else if (staged) c.staged!! else c.unstaged ?: c.effective
                val label = super.getListCellRendererComponent(l, "", i, sel, focus) as JLabel
                val color = kindColor(kind)
                val hex = String.format("#%02x%02x%02x", color.red, color.green, color.blue)
                val dir = c.path.substringBeforeLast('/', "")
                val file = c.path.substringAfterLast('/')
                label.text = "<html><b style='color:$hex'>${kindLetter(kind)}</b>&nbsp;&nbsp;${esc(file)}" + (if (dir.isNotEmpty()) "&nbsp;&nbsp;<span style='color:gray'>${esc(dir)}</span>" else "") + "</html>"
                label.border = BorderFactory.createEmptyBorder(0, 6, 0, 6)
                label.toolTipText = c.path
                return label
            }
        }
        addListSelectionListener { e ->
            if (e.valueIsAdjusting || syncing) return@addListSelectionListener
            val sel = selectedValue ?: return@addListSelectionListener
            listOf(conflictList, stagedList, changesList).filter { it !== this }.forEach { it.clearSelection() }
            git.select(sel.path, staged)
            updateButtons()
        }
        addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) {
                if (e.clickCount != 2 || conflict) return
                val sel = selectedValuesList.map { it.path }.ifEmpty { return }
                if (staged) git.unstage(sel) else git.stage(sel)
            }
        })
    }

    init {
        border = BorderFactory.createEmptyBorder(8, 10, 8, 10)
        name = "git-panel"
        branchBox.name = "git-branch"; branchBox.isEditable = false; branchBox.prototypeDisplayValue = "feature/a-long-branch"
        for ((b, n) in listOf(newBranchBtn to "git-new-branch", mergeBtn to "git-merge", fetchBtn to "git-fetch", pullBtn to "git-pull", pushBtn to "git-push", stashBtn to "git-stash", popBtn to "git-pop", refreshBtn to "git-refresh", commitBtn to "git-commit", stageAllBtn to "git-stage-all", unstageAllBtn to "git-unstage-all", initBtn to "git-init")) b.name = n
        val toolbar = JPanel(BorderLayout(10, 0)).apply {
            add(JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
                add(JLabel("Branch:")); add(branchBox); add(newBranchBtn); add(mergeBtn); add(Box.createHorizontalStrut(10))
                add(fetchBtn); add(pullBtn); add(pushBtn); add(Box.createHorizontalStrut(10)); add(stashBtn); add(popBtn); add(refreshBtn)
            }, BorderLayout.WEST)
            add(syncLabel, BorderLayout.EAST)
            border = BorderFactory.createEmptyBorder(0, 0, 6, 0)
        }

        ignoreBanner.apply {
            border = BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(Color(0xD9, 0x8E, 0x1F)), BorderFactory.createEmptyBorder(4, 8, 4, 8))
            add(ignoreLabel, BorderLayout.CENTER); add(ignoreBtn, BorderLayout.EAST); isVisible = false
        }
        conflictBox.apply {
            add(JPanel(BorderLayout()).apply { add(JLabel("Merge conflicts").apply { font = font.deriveFont(Font.BOLD); foreground = kindColor(ChangeKind.CONFLICTED) }, BorderLayout.WEST) }, BorderLayout.NORTH)
            add(JScrollPane(conflictList).apply { preferredSize = java.awt.Dimension(300, 70) }, BorderLayout.CENTER)
            isVisible = false
        }
        val staged = JPanel(BorderLayout(0, 2)).apply {
            add(JPanel(BorderLayout()).apply { add(stagedTitle, BorderLayout.WEST); add(unstageAllBtn, BorderLayout.EAST) }, BorderLayout.NORTH)
            add(JScrollPane(stagedList), BorderLayout.CENTER)
        }
        val changes = JPanel(BorderLayout(0, 2)).apply {
            add(JPanel(BorderLayout()).apply { add(changesTitle, BorderLayout.WEST); add(JPanel(FlowLayout(FlowLayout.RIGHT, 4, 0)).apply { add(discardBtn); add(stageAllBtn) }, BorderLayout.EAST) }, BorderLayout.NORTH)
            add(JScrollPane(changesList), BorderLayout.CENTER)
        }
        val commit = JPanel(BorderLayout(0, 4)).apply {
            border = BorderFactory.createEmptyBorder(6, 0, 0, 0)
            add(JScrollPane(messageArea).apply { border = BorderFactory.createTitledBorder("Commit message") }, BorderLayout.CENTER)
            add(JPanel(BorderLayout()).apply { add(amendBox, BorderLayout.WEST); add(commitBtn, BorderLayout.EAST) }, BorderLayout.SOUTH)
        }
        messageArea.name = "git-message"
                val lists = JSplitPane(JSplitPane.VERTICAL_SPLIT, staged, changes).apply { border = null; resizeWeight = 0.4; dividerLocation = 170 }
        val left = JPanel(BorderLayout(0, 6)).apply {
            add(JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS); add(ignoreBanner); add(conflictBox) }, BorderLayout.NORTH)
            add(lists, BorderLayout.CENTER)
            add(commit, BorderLayout.SOUTH)
            preferredSize = java.awt.Dimension(360, 400)
        }

        fieldsHolder.add(JScrollPane(fieldsTable), "fields")
        fieldsHolder.add(JScrollPane(conflictsTable), "conflicts")
        val fieldsTab = JPanel(BorderLayout()).apply {
            add(JPanel(BorderLayout()).apply { add(fieldsNote, BorderLayout.CENTER); add(resolveBar, BorderLayout.EAST) }, BorderLayout.NORTH)
            add(fieldsHolder, BorderLayout.CENTER)
        }
        resolveBar.apply { add(oursBtn); add(theirsBtn); add(mergeFieldsBtn); add(abortBtn); isVisible = false }
        tabs.addTab("Changes by field", fieldsTab)
        tabs.addTab("Text diff", JScrollPane(diffPane))
        tabs.addTab("File history", JScrollPane(historyList(fileHistory)))
        tabs.addTab("Branch log", JScrollPane(historyList(branchLog)))
        tabs.name = "git-tabs"
        val split = JSplitPane(JSplitPane.HORIZONTAL_SPLIT, left, tabs).apply { border = null; dividerLocation = 380 }

        val repoPanel = JPanel(BorderLayout()).apply { add(toolbar, BorderLayout.NORTH); add(split, BorderLayout.CENTER) }
        val noRepo = JPanel(java.awt.GridBagLayout()).apply {
            add(JPanel().apply {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                add(JLabel("This folder is not a Git repository").apply { font = font.deriveFont(Font.BOLD, 15f); alignmentX = 0.5f })
                add(Box.createVerticalStrut(6))
                add(JLabel("<html><div style='text-align:center'>Initialize one to version your requests. Secrets, history and token caches<br>are added to .gitignore so they are never committed.</div></html>").apply { alignmentX = 0.5f; foreground = Themes.muted() })
                add(Box.createVerticalStrut(12))
                add(initBtn.apply { alignmentX = 0.5f })
            })
        }
        body.add(repoPanel, "repo"); body.add(noRepo, "none")
        add(body, BorderLayout.CENTER)
        add(message, BorderLayout.SOUTH)

        fieldsTable.columnModel.getColumn(0).preferredWidth = 180
        fieldsTable.setDefaultRenderer(Any::class.java, object : DefaultTableCellRenderer() {
            override fun getTableCellRendererComponent(t: JTable, v: Any?, sel: Boolean, focus: Boolean, row: Int, col: Int): Component {
                val c = super.getTableCellRendererComponent(t, v, sel, focus, row, col)
                val r = fieldsModel.rows.getOrNull(row)
                foreground = if (sel || r == null) t.selectionForeground.takeIf { sel } ?: t.foreground else when (r.type) {
                    ChangeType.ADDED -> kindColor(ChangeKind.ADDED); ChangeType.REMOVED -> kindColor(ChangeKind.DELETED); ChangeType.CHANGED -> if (col == 1) kindColor(ChangeKind.MODIFIED) else t.foreground
                }
                return c
            }
        })
        conflictsTable.columnModel.getColumn(4).cellEditor = javax.swing.DefaultCellEditor(JComboBox(arrayOf("ours", "theirs")))
        wire()
    }

    private fun historyList(m: DefaultListModel<CommitInfo>): JList<CommitInfo> = JList(m).apply {
        fixedCellHeight = 38
        val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault())
        cellRenderer = object : javax.swing.DefaultListCellRenderer() {
            override fun getListCellRendererComponent(l: JList<*>, v: Any?, i: Int, sel: Boolean, focus: Boolean): Component {
                val c = v as CommitInfo
                val label = super.getListCellRendererComponent(l, "", i, sel, focus) as JLabel
                label.text = "<html><b>${esc(c.summary)}</b><br><span style='color:gray'>${c.shortId} · ${esc(c.author)} · ${fmt.format(c.time)}</span></html>"
                label.border = BorderFactory.createEmptyBorder(2, 8, 2, 8)
                return label
            }
        }
    }

    private fun wire() {
        branchBox.addActionListener { if (!syncing) (branchBox.selectedItem as? String)?.let { sel -> if (sel != git.state.value.status?.branch) git.switchBranch(sel) } }
        newBranchBtn.addActionListener { JOptionPane.showInputDialog(this, "New branch name (created from the current commit):", "New branch", JOptionPane.PLAIN_MESSAGE)?.trim()?.takeIf { it.isNotEmpty() }?.let { git.createBranch(it) } }
        mergeBtn.addActionListener {
            val st = git.state.value
            val options = st.branches.filter { !it.current }.map { it.name }.toTypedArray()
            if (options.isEmpty()) return@addActionListener
            (JOptionPane.showInputDialog(this, "Merge into ${st.status?.branch}:", "Merge", JOptionPane.PLAIN_MESSAGE, null, options, options.first()) as? String)?.let { git.merge(it) }
        }
        fetchBtn.addActionListener { git.fetch() }
        pullBtn.addActionListener { git.pull() }
        pushBtn.addActionListener { git.push() }
        stashBtn.addActionListener { git.stash() }
        popBtn.addActionListener { git.stashPop() }
        refreshBtn.addActionListener { git.refresh() }
        initBtn.addActionListener { git.initRepository() }
        ignoreBtn.addActionListener { git.addGitignoreEntries() }
        stageAllBtn.addActionListener { git.stageAll() }
        unstageAllBtn.addActionListener { git.unstageAll() }
        discardBtn.addActionListener {
            val paths = changesList.selectedValuesList.map { it.path }.ifEmpty { return@addActionListener }
            if (JOptionPane.showConfirmDialog(this, "Discard local changes to ${paths.size} file(s)? This cannot be undone.", "Discard", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) == JOptionPane.OK_OPTION) git.discard(paths)
        }
        commitBtn.addActionListener { git.commit(messageArea.text, amendBox.isSelected); messageArea.text = "" ; amendBox.isSelected = false }
        messageArea.document.addDocumentListener(object : javax.swing.event.DocumentListener {
            override fun insertUpdate(e: javax.swing.event.DocumentEvent?) = updateButtons()
            override fun removeUpdate(e: javax.swing.event.DocumentEvent?) = updateButtons()
            override fun changedUpdate(e: javax.swing.event.DocumentEvent?) = updateButtons()
        })
        amendBox.addActionListener { updateButtons() }
        oursBtn.addActionListener { git.selection.value?.let { git.resolve(it.path, Side.OURS) } }
        theirsBtn.addActionListener { git.selection.value?.let { git.resolve(it.path, Side.THEIRS) } }
        mergeFieldsBtn.addActionListener { git.selection.value?.let { git.mergeFields(it.path, conflictsModel.picks()) } }
        abortBtn.addActionListener { if (JOptionPane.showConfirmDialog(this, "Abort the merge and go back to the last commit?", "Abort merge", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) == JOptionPane.OK_OPTION) git.abortMerge() }

        git.state.collectOnEdt(controller.scope) { render(it) }
        git.selection.collectOnEdt(controller.scope) { renderSelection(it) }
        git.history.collectOnEdt(controller.scope) { h -> branchLog.clear(); h.forEach(branchLog::addElement) }
        controller.workspace.activeRoot.collectOnEdt(controller.scope) { git.setRoot(it) }
        git.setRoot(controller.workspace.activeRoot.value)
        timer = Timer(3000) { if (isShowing) git.refresh() }.also { it.start() }
        updateButtons()
    }

    /** Called by the frame when the view is hidden for good. */
    fun dispose() { timer?.stop() }

    private fun render(s: GitUiState) {
        syncing = true
        try {
            cards.show(body, if (s.hasRepo || s.root == null) "repo" else "none")
            val st = s.status
            val names = s.branches.map { it.name }
            branchBox.model = DefaultComboBoxModel(names.toTypedArray()).also { m -> st?.branch?.let { m.selectedItem = it } }
            branchBox.isEnabled = s.hasRepo && s.busy == null
            replace(conflictModel, st?.conflicts.orEmpty())
            replace(stagedModel, st?.stagedFiles.orEmpty())
            replace(changesModel, st?.unstagedFiles.orEmpty())
            conflictBox.isVisible = conflictModel.size() > 0
            stagedTitle.text = "Staged changes (${stagedModel.size()})"
            changesTitle.text = "Changes (${changesModel.size()})"
            syncLabel.text = if (st == null) " " else buildString {
                st.upstream?.let { append(it) } ?: append("no upstream")
                if (st.ahead > 0) append("  ↑${st.ahead}"); if (st.behind > 0) append("  ↓${st.behind}")
                if (st.merging) append("  · merge in progress")
            }
            pullBtn.text = if (st != null && st.behind > 0) "Pull ↓${st.behind}" else "Pull"
            pushBtn.text = if (st != null && st.ahead > 0) "Push ↑${st.ahead}" else "Push"
            popBtn.isEnabled = s.stashCount > 0
            popBtn.text = if (s.stashCount > 0) "Pop (${s.stashCount})" else "Pop"
            ignoreBanner.isVisible = s.hasRepo && s.gitignoreMissing.isNotEmpty()
            ignoreLabel.text = "<html>.gitignore is missing <b>${esc(s.gitignoreMissing.joinToString(", "))}</b>: secrets, history and token caches could be committed.</html>"
            message.foreground = if (s.error != null) Color(0xD0, 0x3B, 0x3B) else Themes.muted()
            message.text = (s.error ?: s.busy?.let { "$it…" } ?: s.message ?: " ").lines().first()
        } finally { syncing = false }
        updateButtons()
    }

    private fun replace(m: DefaultListModel<FileChange>, items: List<FileChange>) {
        val keep = listOf(conflictList, stagedList, changesList).firstOrNull { it.model === m }?.selectedValuesList?.map { it.path }.orEmpty().toSet()
        m.clear(); items.forEach(m::addElement)
        val list = listOf(conflictList, stagedList, changesList).first { it.model === m }
        val idx = items.indices.filter { items[it].path in keep }
        if (idx.isNotEmpty()) list.selectedIndices = idx.toIntArray()
    }

    private fun renderSelection(sel: GitSelection?) {
        fileHistory.clear()
        if (sel == null) { fieldsModel.set(emptyList()); diffPane.text = ""; fieldsNote.text = " "; resolveBar.isVisible = false; fieldsCards.show(fieldsHolder, "fields"); return }
        sel.history.forEach(fileHistory::addElement)
        resolveBar.isVisible = sel.conflicted
        if (sel.conflicted) {
            val merge = sel.merge
            conflictsModel.set(merge?.conflicts.orEmpty())
            fieldsCards.show(fieldsHolder, "conflicts")
            fieldsNote.text = if (merge == null) "This file cannot be merged by field; take ours, theirs, or edit it by hand." else if (merge.conflicts.isEmpty()) "No field conflicts: Merge fields combines both sides." else "${merge.conflicts.size} field(s) changed on both sides: pick one for each, then Merge fields."
            mergeFieldsBtn.isEnabled = merge != null
        } else {
            fieldsCards.show(fieldsHolder, "fields")
            val f = sel.fields
            fieldsModel.set(f.orEmpty())
            fieldsNote.text = when { f == null -> "Not a request file: see the text diff."; f.isEmpty() -> "No field-level changes."; else -> "${f.size} field(s) changed (${if (sel.staged) "staged" else "working tree"})" }
        }
        setDiffText(sel.text)
    }

    private fun setDiffText(text: String) {
        val doc = diffPane.styledDocument
        doc.remove(0, doc.length)
        fun attr(c: Color?) = SimpleAttributeSet().also { if (c != null) StyleConstants.setForeground(it, c) }
        val add = attr(kindColor(ChangeKind.ADDED)); val del = attr(kindColor(ChangeKind.DELETED)); val hunk = attr(Color(0x4A, 0x7F, 0xD0)); val plain = attr(null)
        text.lineSequence().forEach { l ->
            val a = when { l.startsWith("+++") || l.startsWith("---") || l.startsWith("diff ") || l.startsWith("index ") -> hunk; l.startsWith("@@") -> hunk; l.startsWith("+") -> add; l.startsWith("-") -> del; else -> plain }
            doc.insertString(doc.length, l + "\n", a)
        }
        diffPane.caretPosition = 0
    }

    private fun updateButtons() {
        val s = git.state.value
        val st = s.status
        val idle = s.busy == null && s.hasRepo
        commitBtn.isEnabled = idle && st != null && st.conflicts.isEmpty() && (amendBox.isSelected || st.stagedFiles.isNotEmpty() || st.merging) && (messageArea.text.isNotBlank() || amendBox.isSelected || st.merging)
        for (b in listOf(fetchBtn, pullBtn, pushBtn, stashBtn, refreshBtn, newBranchBtn, mergeBtn)) b.isEnabled = idle
        stageAllBtn.isEnabled = idle && changesModel.size() > 0
        unstageAllBtn.isEnabled = idle && stagedModel.size() > 0
        discardBtn.isEnabled = idle && !changesList.isSelectionEmpty
        popBtn.isEnabled = idle && s.stashCount > 0
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private class FieldsTableModel : AbstractTableModel() {
        var rows: List<FieldChange> = emptyList(); private set
        fun set(r: List<FieldChange>) { rows = r; fireTableDataChanged() }
        override fun getRowCount() = rows.size
        override fun getColumnCount() = 4
        override fun getColumnName(c: Int) = arrayOf("Field", "Change", "Before", "After")[c]
        override fun getValueAt(r: Int, c: Int): Any = rows[r].let { x ->
            when (c) { 0 -> RequestDiff.label(x.path); 1 -> x.type.name.lowercase(); 2 -> x.before ?: "—"; else -> x.after ?: "—" }
        }
    }

    private class ConflictTableModel : AbstractTableModel() {
        var rows: List<FieldConflict> = emptyList(); private set
        private var choice: MutableList<String> = mutableListOf()
        fun set(r: List<FieldConflict>) { rows = r; choice = MutableList(r.size) { "ours" }; fireTableDataChanged() }
        fun picks(): Map<String, Side> = rows.indices.associate { rows[it].path to if (choice[it] == "theirs") Side.THEIRS else Side.OURS }
        override fun getRowCount() = rows.size
        override fun getColumnCount() = 5
        override fun getColumnName(c: Int) = arrayOf("Field", "Base", "Ours", "Theirs", "Use")[c]
        override fun isCellEditable(r: Int, c: Int) = c == 4
        override fun setValueAt(v: Any?, r: Int, c: Int) { if (c == 4) { choice[r] = v as String; fireTableCellUpdated(r, c) } }
        override fun getValueAt(r: Int, c: Int): Any = rows[r].let { x ->
            when (c) { 0 -> RequestDiff.label(x.path); 1 -> x.base ?: "—"; 2 -> x.ours ?: "—"; 3 -> x.theirs ?: "—"; else -> choice[r] }
        }
    }
}

/** Branch and change count for the status bar, kept up to date from [model]. */
class GitStatusLabel(private val controller: AppController, private val model: GitModel) : JLabel(" ") {
    init {
        name = "git-status"
        model.state.collectOnEdt(controller.scope) { s ->
            text = model.statusLine().ifEmpty { " " }
            toolTipText = s.status?.let { "Branch ${it.branch ?: "(detached)"}" + (it.upstream?.let { u -> " tracking $u" } ?: "") }
            foreground = if (s.status?.conflicts?.isNotEmpty() == true) kindColor(ChangeKind.CONFLICTED) else Themes.muted()
        }
    }
}
