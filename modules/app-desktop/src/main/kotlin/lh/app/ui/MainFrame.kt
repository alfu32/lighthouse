package lh.app.ui

import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import lh.app.vm.AppController
import lh.app.vm.Command
import lh.app.vm.CommandPaletteModel
import lh.app.vm.RequestTabModel
import lh.app.vm.ResponseState
import lh.app.vm.StatusLine
import lh.app.vm.ScopeSettingsModel
import lh.app.vm.SampleCollection
import lh.app.vm.ThemeMode
import lh.storage.CollectionNotFoundException
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Container
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.KeyboardFocusManager
import java.awt.event.KeyEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.BorderFactory
import javax.swing.ButtonGroup
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JMenu
import javax.swing.JMenuBar
import javax.swing.JMenuItem
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JRadioButtonMenuItem
import javax.swing.JSplitPane
import javax.swing.JTabbedPane
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.UIManager
import javax.swing.Timer
import javax.swing.WindowConstants

/** One tab's content: request editor above (or beside) the response viewer. */
private class Workbench(val model: RequestTabModel, val request: javax.swing.JComponent, val response: javax.swing.JComponent, below: Boolean) : JPanel(BorderLayout()) {
    val split = JSplitPane(if (below) JSplitPane.VERTICAL_SPLIT else JSplitPane.HORIZONTAL_SPLIT, request, response).apply {
        resizeWeight = 0.5; border = null; isOneTouchExpandable = true
    }
    private var placed = false
    init {
        add(split, BorderLayout.CENTER)
        // give the request editor 55% on first show instead of its preferred size
        addHierarchyListener { e ->
            if ((e.changeFlags and java.awt.event.HierarchyEvent.SHOWING_CHANGED.toLong()) != 0L && isShowing && !placed) {
                placed = true
                SwingUtilities.invokeLater { split.setDividerLocation(0.55) }
            }
        }
    }
    fun setBelow(below: Boolean) {
        split.orientation = if (below) JSplitPane.VERTICAL_SPLIT else JSplitPane.HORIZONTAL_SPLIT
        SwingUtilities.invokeLater { split.setDividerLocation(0.55) }
    }
}

class MainFrame(val controller: AppController) : JFrame(prepareWindow(controller)), UiActions {
    private val sidebarTabs = SidebarTabs(controller)
    private val tabPane = JTabbedPane()
    private val center = JPanel(CardLayout())
    private val welcome = JPanel(BorderLayout())
    private val statusLeft = JLabel(" ")
    private val statusRight = JLabel(" ")
    private val envBox = JComboBox<String>()
    private val workbenches = LinkedHashMap<RequestTabModel, Workbench>()
    /** Collection/folder settings tabs, in the same strip as the requests. */
    private val scopePanels = LinkedHashMap<ScopeSettingsModel, ScopeSettingsPanel>()
    private var pendingReveal: ScopeSettingsModel? = null
    /** Script library file tabs. */
    private val scriptPanels = LinkedHashMap<lh.app.vm.ScriptFileModel, ScriptFilePanel>()
    private var pendingScriptReveal: lh.app.vm.ScriptFileModel? = null
    /** Scripts sub-tab to show once a settings / request tab's panel exists (opened from the Scripts tree). */
    private val pendingScopeFocus = HashMap<ScopeSettingsModel, String>()
    private val pendingRequestFocus = HashMap<RequestTabModel, String>()
    /** The Variables tab (built when first opened, closed with its tab). */
    var variablesPanel: VariablesPanel? = null
        private set
    private var syncing = false
    private var statusTimer: Timer? = null
    /** Last run of the active tab, shown when no transient message is up. */
    private var runStatus = " "
    private var activeResponseJob: Job? = null
    private val collectionsPanel = CollectionsPanel(controller, this)
    val variablesTree = VariablesTreePanel(controller, this)
    val scriptsTree = ScriptsTreePanel(controller, this)
    val historyTree = HistoryTreePanel(controller)
    /** The left panel (tab strip and the four trees). */
    val sidebar: SidebarTabs get() = sidebarTabs
    private val mainSplit: JSplitPane
    private val views = JPanel(CardLayout())
    private val viewButtons = LinkedHashMap<String, javax.swing.JToggleButton>()
    private val runnerPanel by lazy { RunnerPanel(controller) }
    private val mockPanel by lazy { MockPanel(controller) }
    private val keePassPanel by lazy { KeePassPanel(controller) }
    private val gitModel = lh.app.git.GitModel()
    private val gitPanel by lazy { lh.app.git.GitPanel(controller, gitModel) }
    private val builtViews = HashSet<String>()

    // ---- title bar: one Action per command, shared by the menu, the title-bar button and the key dispatcher ----
    private fun command(name: String, tip: String, accel: String? = null, run: (java.awt.event.ActionEvent?) -> Unit): javax.swing.AbstractAction =
        object : javax.swing.AbstractAction(name) {
            init {
                accel?.let { putValue(ACCELERATOR_KEY, KeyStroke.getKeyStroke(it)) }
                putValue(SHORT_DESCRIPTION, if (accel == null) tip else "$tip (${shortcutText(accel)})")
            }
            override fun actionPerformed(e: java.awt.event.ActionEvent?) = run(e)
        }
    private val openAction = command("Open collection…", "Open collection", "ctrl O") { openCollectionDialog() }
    private val importAction = command("Import…", "Import", "ctrl shift I") { importDialog() }
    private val exportAction = command("Export…", "Export the collection") { exportCollection() }
    private val saveAction = command("Save", "Save (Shift-click: save all)", "ctrl S") { e -> if (e != null && e.modifiers and java.awt.event.ActionEvent.SHIFT_MASK != 0) saveAll() else saveActive() }
    private val undoAction = command("Undo", "Undo") { undoFocused() }
    private val redoAction = command("Redo", "Redo") { redoFocused() }
    private val settingsAction = command("Preferences…", "Application settings", "ctrl COMMA") { openPreferences() }
    private val paletteAction = command("Command palette…", "Command palette", "ctrl K") { palette() }
    private val coffeeButton = CoffeeButton().apply { addActionListener { CoffeeDialog.show(this@MainFrame) } }
    private val workspaceLabel = WorkspaceLabel().apply { name = "titlebar-workspace" }
    private val versionLabel = javax.swing.JLabel(lh.app.AppVersion.current()).apply { name = "titlebar-version" }
    /** True when the menu and the buttons live in the custom (FlatLaf) title bar; false: a row below the native title bar. */
    val combinedTitleBar: Boolean
    /** The row below a native title bar holding the buttons (null when they are in the title bar). */
    private var titleRow: JPanel? = null
    private val titleButtons = LinkedHashMap<String, javax.swing.JButton>()
    private var removeUndoListener: (() -> Unit)? = null
    private val focusListener = java.beans.PropertyChangeListener { refreshActions() }

    init {
        JFrame.setDefaultLookAndFeelDecorated(false)   // only the frame being created above asked for it
        combinedTitleBar = isUndecorated && rootPane.windowDecorationStyle == javax.swing.JRootPane.FRAME
        defaultCloseOperation = WindowConstants.DO_NOTHING_ON_CLOSE
        val s = controller.settings.value
        size = Dimension(s.windowWidth, s.windowHeight)
        setLocationRelativeTo(null)
        AppIcon.applyTo(this); AppIcon.applyToTaskbar()

        sidebarTabs.addTab("collections", "Collections", "Collections, folders and requests", collectionsPanel)
        sidebarTabs.addTab("variables", "Variables", "Variables and environments: global, per collection and folder", variablesTree)
        sidebarTabs.addTab("scripts", "Scripts", "Script libraries and scripts: global, per collection and folder", scriptsTree)
        sidebarTabs.addTab("history", "History", "Sent requests, per collection", historyTree)
        sidebarTabs.select(controller.settings.value.sidebarTab)

        buildWelcome()
        center.add(welcome, "welcome")
        center.add(tabPane, "tabs")
        tabPane.tabLayoutPolicy = JTabbedPane.SCROLL_TAB_LAYOUT
        tabPane.name = "editor-tabs"
        tabPane.putClientProperty("JTabbedPane.tabClosable", false)
        // FlatLaf stretches the trailing component over the free space of the strip: a transparent panel keeps the button small
        tabPane.putClientProperty("JTabbedPane.trailingComponent", JPanel(FlowLayout(FlowLayout.RIGHT, 2, 0)).apply {
            isOpaque = false
            add(JButton(GearIcon()).apply {
                name = "open-collection-settings"
                putClientProperty("JButton.buttonType", "toolBar"); isFocusable = false
                toolTipText = "Collection settings (headers, body, auth, scripts and variables for every request)"
                addActionListener { openCollectionSettings() }
            })
        })
        lh.app.vm.KeyValueEditorPrefs.install(controller)

        mainSplit = JSplitPane(JSplitPane.HORIZONTAL_SPLIT, sidebarTabs, center).apply { dividerLocation = s.sidebarWidth; border = null }
        val north = JPanel(BorderLayout())
        jMenuBar = buildMenu()
        if (combinedTitleBar) installCombinedTitleBar(jMenuBar) else north.add(buildTitleRow().also { titleRow = it }, BorderLayout.NORTH)
        north.add(topBar(), BorderLayout.CENTER)
        contentPane.add(north, BorderLayout.NORTH)
        minimumSize = Dimension(if (combinedTitleBar) 880 else 760, 480)
        views.add(mainSplit, "requests")
        contentPane.add(views, BorderLayout.CENTER)
        contentPane.add(JPanel(BorderLayout()).apply {
            border = BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(1, 0, 0, 0, Themes.muted()), BorderFactory.createEmptyBorder(3, 8, 3, 8))
            add(statusLeft, BorderLayout.WEST)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, 14, 0)).apply { add(TlsBadge(controller) { openPreferences() }); add(lh.app.git.GitStatusLabel(controller, gitModel)); add(statusRight) }, BorderLayout.EAST)
        }, BorderLayout.SOUTH)

        tabPane.addChangeListener {
            refreshActions()
            if (syncing) return@addChangeListener
            when (val c = tabPane.selectedComponent) {
                is Workbench -> controller.activate(c.model)
                is ScopeSettingsPanel -> controller.workspace.setActive(c.model.root)
            }
        }
        controller.scopeTabs.tabs.collectOnEdt(controller.scope) { syncScopeTabs(it) }
        controller.scopeTabs.reveal.collectOnEdt(controller.scope) { m -> scopePanels[m]?.let { selectTab(it) } ?: run { pendingReveal = m } }
        controller.scriptFiles.tabs.collectOnEdt(controller.scope) { syncScriptTabs(it) }
        controller.scriptFiles.reveal.collectOnEdt(controller.scope) { m -> scriptPanels[m]?.let { selectTab(it) } ?: run { pendingScriptReveal = m } }
        controller.tabs.collectOnEdt(controller.scope) { syncTabs(it) }
        controller.activeTab.collectOnEdt(controller.scope) { onActiveChanged(it) }
        controller.workspace.activeRoot.collectOnEdt(controller.scope) { refreshEnvBox(); refreshStatusRight(); gitModel.setRoot(it) }
        gitModel.startPolling()
        controller.workspace.collections.collectOnEdt(controller.scope) { refreshEnvBox(); refreshStatusRight() }
        controller.workspace.activeEnvironments.collectOnEdt(controller.scope) { refreshEnvBox(); refreshStatusRight() }
        envBox.addActionListener {
            if (syncing) return@addActionListener
            val root = controller.workspace.activeRoot.value ?: return@addActionListener
            val sel = envBox.selectedItem as? String
            controller.workspace.setActiveEnvironment(root, if (sel == null || envBox.selectedIndex == 0) null else sel)
            controller.persistSession()
        }

        VariableUi.showAllScopes = { n -> openVariables(n) }
        controller.globals.warning.collectOnEdt(controller.scope) { w -> if (w != null) status(w) }
        controller.clipboardGuard.port = AwtClipboard()
        controller.trustPrompt = { root, name ->
            kotlinx.coroutines.withContext(Edt) {
                JOptionPane.showConfirmDialog(
                    this@MainFrame,
                    "Scripts and database features that can run code or open files in ${name.ifBlank { root.fileName.toString() }} want to run.\n\nScripts can read your variables and send network requests; SQL requests can ask a database driver to run code or open files on this computer. Only trust collections you got from a source you trust.\n\nTrust this collection and let it do that?",
                    "Trust this collection?", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE,
                ) == JOptionPane.YES_OPTION
            }
        }
        controller.scope.launch(Edt) {
            controller.events.collect { ev ->
                if (ev is AppController.UiEvent.UnlockRequired) {
                    val session = controller.secrets.session(ev.root) ?: return@collect
                    if (UnlockDialog.ask(this@MainFrame, controller, session)) ev.resend?.let { controller.send(it) }
                }
                // a request was opened or clicked again while a settings tab was in front: bring its tab forward
                // (a reveal that is stale by now is dropped: selecting it would re-activate it and ping-pong with the newer one)
                if (ev is AppController.UiEvent.RevealTab && ev.tab === controller.activeTab.value) workbenches[ev.tab]?.let { selectTab(it) }
            }
        }
        addWindowListener(object : WindowAdapter() { override fun windowClosing(e: WindowEvent) { exit() } })
        KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher { e -> handleKey(e) }
        TextFieldMenus.install()
        removeUndoListener = TextFieldMenus.onUndoStateChanged { refreshActions() }
        KeyboardFocusManager.getCurrentKeyboardFocusManager().addPropertyChangeListener("permanentFocusOwner", focusListener)
        refreshActions()
        Themes.zoomHandler = { delta -> zoom(delta) }
    }

    companion object {
        /**
         * Asks Swing for custom (FlatLaf) window decorations for the frame being created, when the setting is on and the platform can do it:
         * not macOS (native title bar and menu conventions stay), not a headless run, not the experimental Wayland toolkit (no client-side
         * decorations there), and only with FlatLaf installed. Returns the window title.
         */
        private fun prepareWindow(controller: AppController): String {
            JFrame.setDefaultLookAndFeelDecorated(controller.settings.value.combinedTitleBar && customDecorationsAvailable())
            return lh.app.AppVersion.windowTitle()
        }

        fun customDecorationsAvailable(): Boolean =
            !java.awt.GraphicsEnvironment.isHeadless() &&
                !com.formdev.flatlaf.util.SystemInfo.isMacOS &&
                UIManager.getLookAndFeel() is com.formdev.flatlaf.FlatLaf && UIManager.getLookAndFeel().supportsWindowDecorations &&
                !java.awt.Toolkit.getDefaultToolkit().javaClass.name.contains("WLToolkit")

        /** "ctrl shift I" -> "Ctrl+Shift+I" (Cmd on macOS is not mapped: the app's accelerators use Ctrl everywhere). */
        fun shortcutText(accel: String): String = accel.split(' ').joinToString("+") { t ->
            when (t.lowercase()) { "comma" -> ","; "enter" -> "Enter"; else -> t.replaceFirstChar { it.uppercase() } }
        }
    }

    // ---- layout pieces --------------------------------------------------------------------

    private fun topBar() = JPanel(BorderLayout()).apply {
        border = BorderFactory.createEmptyBorder(4, 8, 4, 8)
        add(JPanel(FlowLayout(FlowLayout.LEFT, 10, 0)).apply {
            val group = ButtonGroup()
            listOf("requests" to "Requests", "runner" to "Runner", "mocks" to "Mocks", "git" to "Git", "keepass" to "KeePass").forEach { (id, label) ->
                val b = javax.swing.JToggleButton(label, id == "requests").apply {
                    putClientProperty("JButton.buttonType", "toolBar"); isFocusable = false
                    name = "view-$id"
                    addActionListener { showView(id) }
                }
                group.add(b); viewButtons[id] = b; add(b)
            }
        }, BorderLayout.WEST)
        add(JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply {
            add(JLabel("Environment:"))
            envBox.prototypeDisplayValue = "a long environment name"
            add(envBox)
            add(JButton("Manage…").apply { addActionListener { manageEnvironments() } })
            add(JButton("Variables…").apply { name = "topbar-variables"; toolTipText = "All variable scopes: what is defined where and what wins"; addActionListener { openVariables() } })
        }, BorderLayout.EAST)
    }

    private fun titleButton(id: String, action: javax.swing.Action, icon: javax.swing.Icon) = javax.swing.JButton(action).apply {
        hideActionText = true; text = null; this.icon = icon
        name = "titlebar-$id"
        accessibleContext.accessibleName = (action.getValue(javax.swing.Action.NAME) as String).removeSuffix("…")
        putClientProperty("JButton.buttonType", "borderless"); isFocusable = false
        margin = java.awt.Insets(3, 3, 3, 3)
        titleButtons[id] = this
    }

    private fun separator() = javax.swing.JSeparator(javax.swing.SwingConstants.VERTICAL).apply {
        val d = Dimension(8, 18); preferredSize = d; maximumSize = d; minimumSize = d
    }

    /** Buttons, collection and version: the same content in the custom title bar and in the row under a native one. */
    private fun populateTitleContent(into: java.awt.Container) {
        into.add(titleButton("open", openAction, TitleBarIcons.open()))
        into.add(titleButton("import", importAction, TitleBarIcons.importIcon()))
        into.add(titleButton("export", exportAction, TitleBarIcons.export()))
        into.add(titleButton("save", saveAction, TitleBarIcons.save()))
        into.add(separator())
        into.add(titleButton("undo", undoAction, TitleBarIcons.undo()))
        into.add(titleButton("redo", redoAction, TitleBarIcons.redo()))
        into.add(titleButton("settings", settingsAction, TitleBarIcons.settings()))
        into.add(javax.swing.Box.createHorizontalStrut(10))
        workspaceLabel.onClick { _, _, _ -> openCollectionDialog() }
        into.add(workspaceLabel)
        into.add(javax.swing.Box.createHorizontalGlue())
        versionLabel.apply {
            foreground = Themes.muted(); font = font.deriveFont(font.size2D - 1f)
            cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
            toolTipText = "Lighthouse ${lh.app.AppVersion.current()} · Java ${Runtime.version().feature()} · ${System.getProperty("os.name")} (click for About)"
            accessibleContext.accessibleName = "Version ${lh.app.AppVersion.current()}"
            border = BorderFactory.createEmptyBorder(0, 6, 0, 6)
            onClick { _, _, _ -> showAbout() }
        }
        into.add(versionLabel)
        into.add(titleButton("palette", paletteAction, TitleBarIcons.palette()))
        into.add(javax.swing.Box.createHorizontalStrut(6))
        into.add(coffeeButton)   // last: right before the window buttons of the custom title bar
        refreshStatusRight(); refreshActions()
    }

    /** Custom window decorations: the icon, "Lighthouse", the menus and the buttons live in the title bar; the window buttons follow on the right. */
    private fun installCombinedTitleBar(bar: JMenuBar) {
        bar.add(JLabel("Lighthouse").apply {
            name = "titlebar-title"; font = font.deriveFont(Font.BOLD)
            border = BorderFactory.createEmptyBorder(0, 2, 0, 12)
            putClientProperty(com.formdev.flatlaf.FlatClientProperties.COMPONENT_TITLE_BAR_CAPTION, true)
        }, 0)
        bar.add(javax.swing.Box.createHorizontalStrut(6))
        bar.add(separator())
        populateTitleContent(bar)
    }

    /** Native title bar (or macOS): the same controls in one row at the top of the content. */
    private fun buildTitleRow(): JPanel = JPanel().apply {
        name = "titlebar-row"
        layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.X_AXIS)
        border = BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(0, 0, 1, 0, UIManager.getColor("Component.borderColor") ?: Themes.muted()), BorderFactory.createEmptyBorder(2, 6, 2, 6))
        populateTitleContent(this)
    }

    private fun buildWelcome() {
        val box = JPanel().apply {
            layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS)
            border = BorderFactory.createEmptyBorder(40, 60, 40, 60)
            add(JLabel("Lighthouse", AppIcon.icon(48), JLabel.LEADING).apply { font = font.deriveFont(Font.BOLD, 28f); alignmentX = 0f; iconTextGap = 12 })
            add(JLabel("API client for files and Git. Open a folder of requests, import from Postman, Insomnia or Bruno, or start with a sample.").apply { alignmentX = 0f; foreground = Themes.muted(); border = BorderFactory.createEmptyBorder(6, 0, 18, 0) })
            fun btn(text: String, f: () -> Unit) = JButton(text).apply { alignmentX = 0f; addActionListener { f() } }
            add(JPanel(FlowLayout(FlowLayout.LEFT, 8, 0)).apply {
                alignmentX = 0f
                add(btn("Open collection…") { openCollectionDialog() }); add(btn("New collection…") { newCollectionDialog() })
                add(btn("Import…") { importDialog() }); add(btn("Create sample collection") { createSample() })
            })
            add(JLabel("Recent").apply { font = font.deriveFont(Font.BOLD); alignmentX = 0f; border = BorderFactory.createEmptyBorder(24, 0, 6, 0) })
            val recents = JPanel().apply { layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS); alignmentX = 0f }
            add(recents)
            val refresh = {
                recents.removeAll()
                controller.recents.existing().take(8).forEach { e ->
                    recents.add(JButton(e.path).apply {
                        putClientProperty("JButton.buttonType", "borderless"); horizontalAlignment = JButton.LEFT
                        addActionListener { openCollection(Path.of(e.path)) }
                    })
                }
                if (recents.componentCount == 0) recents.add(JLabel("No recent collections.").apply { foreground = Themes.muted() })
                recents.revalidate(); recents.repaint()
            }
            refresh()
            controller.workspace.collections.collectOnEdt(controller.scope) { refresh() }
        }
        welcome.add(box, BorderLayout.NORTH)
    }

    /** The title bar's own widgets sit in the menu bar too; `menuCount` / `getMenu(i)` keep meaning "the i-th menu". */
    private class MenusOnlyBar : JMenuBar() {
        private fun menus() = components.filterIsInstance<JMenu>()
        override fun getMenuCount() = menus().size
        override fun getMenu(i: Int): JMenu? = menus().getOrNull(i)
    }

    private fun buildMenu(): JMenuBar = MenusOnlyBar().apply {
        fun item(text: String, key: String? = null, f: () -> Unit) = JMenuItem(text).apply {
            key?.let { accelerator = KeyStroke.getKeyStroke(it) }
            addActionListener { f() }
        }
        add(JMenu("File").apply {
            add(item("New request", "ctrl N") { newRequest() })
            add(JMenu("New request of type").apply { lh.app.proto.Protocols.all.forEach { p -> add(item(p.label) { newRequest(p.id) }) } })
            add(item("New collection…") { newCollectionDialog() })
            add(JMenuItem(openAction))
            add(JMenu("Open recent").apply {
                addMenuListener(object : javax.swing.event.MenuListener {
                    override fun menuSelected(e: javax.swing.event.MenuEvent) {
                        removeAll()
                        controller.recents.existing().take(10).forEach { r -> add(item(r.path) { openCollection(Path.of(r.path)) }) }
                        if (itemCount == 0) add(JMenuItem("(none)").apply { isEnabled = false })
                    }
                    override fun menuDeselected(e: javax.swing.event.MenuEvent) {}
                    override fun menuCanceled(e: javax.swing.event.MenuEvent) {}
                })
            })
            add(JMenuItem(importAction))
            add(JMenuItem(exportAction))
            add(JMenuItem(settingsAction))
            addSeparator()
            add(JMenuItem(saveAction))
            add(item("Close tab", "ctrl W") { closeSelected() })
            addSeparator()
            add(item("Exit") { exit() })
        })
        add(JMenu("Edit").apply { add(JMenuItem(undoAction)); add(JMenuItem(redoAction)) })
        add(JMenu("Request").apply {
            add(item("Send", "ctrl ENTER") { sendActive() })
            add(item("Generate code…", "ctrl shift G") { generateCode() })
            add(item("Manage environments…") { manageEnvironments() })
            add(item("Variables…") { openVariables() })
            add(item("Collection settings…") { openCollectionSettings() })
        })
        add(JMenu("View").apply {
            add(JMenu("Theme").apply {
                val g = ButtonGroup()
                ThemeMode.entries.forEach { m ->
                    add(JRadioButtonMenuItem(m.label, controller.theme() == m).apply { g.add(this); addActionListener { setTheme(m) } })
                }
            })
            add(JMenu("Response position").apply {
                val g = ButtonGroup()
                add(JRadioButtonMenuItem("Below the request", controller.settings.value.responseBelow).apply { g.add(this); addActionListener { setResponseBelow(true) } })
                add(JRadioButtonMenuItem("Beside the request", !controller.settings.value.responseBelow).apply { g.add(this); addActionListener { setResponseBelow(false) } })
            })
            add(item("Larger editor text") { zoom(1) }); add(item("Smaller editor text") { zoom(-1) })
            add(item("Editor font…") { openPreferences("Editor font") })
            add(item("Variables", "ctrl alt V") { openVariables() })
            addSeparator()
            add(item("Requests", "ctrl alt 1") { showView("requests") })
            add(item("Collection runner", "ctrl alt 2") { showView("runner") })
            add(item("Mock servers", "ctrl alt 3") { showView("mocks") })
            add(item("Git", "ctrl alt 5") { showView("git") })
            add(item("KeePass", "ctrl alt 4") { showView("keepass") })
            addSeparator()
            add(JMenuItem(paletteAction))
        })
        add(JMenu("Help").apply {
            add(item("Keyboard shortcuts") { KeyboardShortcutsDialog.show(this@MainFrame) })
            add(item("Buy me a coffee…") { CoffeeDialog.show(this@MainFrame) })
            add(item("About Lighthouse") { showAbout() })
        })
    }

    // ---- tab synchronisation --------------------------------------------------------------

    private fun syncTabs(list: List<RequestTabModel>) {
        syncing = true
        try {
            // a closed or replaced (preview) request tab leaves its slot: the replacement takes that slot, other new tabs go last
            var freedSlot = -1
            for (i in tabPane.tabCount - 1 downTo 0) {
                val wb = tabPane.getComponentAt(i) as? Workbench ?: continue
                if (wb.model !in list) { tabPane.removeTabAt(i); workbenches.remove(wb.model); freedSlot = i }
            }
            var added = false
            list.forEach { m ->
                if (workbenches[m] != null) return@forEach
                // HTTP keeps its editor; every other protocol gets its own editor and response views (lh.app.proto)
                val wb = if (lh.app.proto.ProtoPanels.supports(m.draft.protocol)) lh.app.proto.ProtoPanels.create(controller, m) { saveTab(m) }.let { Workbench(m, it.editor, it.response, controller.settings.value.responseBelow) }
                else Workbench(m, RequestPanel(controller, m) { saveTab(m) }, ResponsePanel(controller, m), controller.settings.value.responseBelow)
                workbenches[m] = wb
                pendingRequestFocus.remove(m)?.let { ph -> SwingUtilities.invokeLater { focusScripts(wb, ph) } }
                val at = if (freedSlot in 0..tabPane.tabCount) freedSlot.also { freedSlot = -1 } else tabPane.tabCount
                tabPane.insertTab(m.state.value.title, null, wb, null, at)
                tabPane.setTabComponentAt(tabPane.indexOfComponent(wb), TabHeader(m))
                added = true
            }
            refreshCard()
            // keep a settings tab in front unless a request tab was just opened; otherwise show the active request
            if (added || (tabPane.selectedComponent !is ScopeSettingsPanel && tabPane.selectedComponent !is VariablesPanel)) controller.activeTab.value?.let { a -> workbenches[a]?.let { tabPane.selectedComponent = it } }
        } finally { syncing = false }
        refreshStatusRight()
    }

    private fun syncScriptTabs(list: List<lh.app.vm.ScriptFileModel>) {
        syncing = true
        try {
            for (i in tabPane.tabCount - 1 downTo 0) {
                val p = tabPane.getComponentAt(i) as? ScriptFilePanel ?: continue
                if (p.model !in list) { tabPane.removeTabAt(i); scriptPanels.remove(p.model) }
            }
            list.forEach { m ->
                if (scriptPanels[m] != null) return@forEach
                val panel = ScriptFilePanel(controller, m, this)
                scriptPanels[m] = panel
                tabPane.addTab("Script: ${m.title}", panel)
                tabPane.setTabComponentAt(tabPane.indexOfComponent(panel), ScriptTabHeader(m))
                tabPane.setToolTipTextAt(tabPane.indexOfComponent(panel), m.file.toString())
                if (pendingScriptReveal == m) { pendingScriptReveal = null; tabPane.selectedComponent = panel }
            }
            refreshCard()
        } finally { syncing = false }
        (tabPane.selectedComponent as? Workbench)?.let { controller.activate(it.model) }
        refreshStatusRight()
    }

    /** Header of a script library tab: "Script: auth.js", a dot while unsaved, and a close button. */
    private inner class ScriptTabHeader(private val m: lh.app.vm.ScriptFileModel) : JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)) {
        private val label = JLabel(" ")
        init {
            isOpaque = false
            name = "script-tab-header"
            add(label)
            add(JButton("×").apply {
                putClientProperty("JButton.buttonType", "borderless"); isFocusable = false; toolTipText = "Close (Ctrl+W)"
                margin = java.awt.Insets(0, 2, 0, 2)
                addActionListener { closeScriptTab(m) }
            })
            m.state.collectOnEdt(controller.scope) { s -> label.text = "<html><i>Script:</i> " + m.title.replace("<", "&lt;") + (if (s.dirty) " ●" else "") + "</html>"; refreshActions() }
            addMouseListener(object : java.awt.event.MouseAdapter() { override fun mousePressed(e: java.awt.event.MouseEvent) { scriptPanels[m]?.let(::selectTab) } })
        }
    }

    private fun closeScriptTab(m: lh.app.vm.ScriptFileModel) {
        if (m.dirty) {
            val choice = JOptionPane.showOptionDialog(this, "Save changes to ${m.title}?", "Unsaved changes", JOptionPane.YES_NO_CANCEL_OPTION,
                JOptionPane.WARNING_MESSAGE, null, arrayOf("Save", "Discard", "Cancel"), "Save")
            when (choice) { 0 -> if (!m.save()) { showError("Save failed", m.state.value.error ?: "unknown error"); return }; 1 -> Unit; else -> return }
        }
        controller.scriptFiles.close(m)
        controller.persistSession()
    }

    override fun openScriptFile(file: Path, root: Path?) {
        controller.scriptFiles.open(file, root)
        controller.persistSession()
    }

    /** Selects the Scripts sub-tab (and the [phase] inside it) of a settings or request panel. */
    private fun focusScripts(c: Container, phase: String) {
        fun tabbed(n: Container): Sequence<JTabbedPane> = (if (n is JTabbedPane) sequenceOf(n) else emptySequence()) + n.components.asSequence().filterIsInstance<Container>().flatMap { tabbed(it) }
        val panes = tabbed(c).toList()
        val outer = panes.firstOrNull { p -> (0 until p.tabCount).any { p.getTitleAt(it).startsWith("Scripts") } } ?: return
        val idx = (0 until outer.tabCount).first { outer.getTitleAt(it).startsWith("Scripts") }
        outer.selectedIndex = idx
        val inner = outer.getComponentAt(idx) as? JTabbedPane ?: return
        val title = when (phase) { "pre" -> "Pre-request"; "post" -> "Post-response"; else -> "Tests" }
        (0 until inner.tabCount).firstOrNull { inner.getTitleAt(it).startsWith(title) }?.let { inner.selectedIndex = it }
    }

    override fun openScopeScripts(root: Path, folder: String, phase: String) {
        val m = controller.scopeTabs.open(root, folder)
        val p = scopePanels[m]
        if (p != null) { SwingUtilities.invokeLater { focusScripts(p, phase) } } else pendingScopeFocus[m] = phase
    }

    override fun openRequestScripts(root: Path, requestPath: String, phase: String) {
        val t = controller.openRequest(root, requestPath, preview = false) ?: return
        val wb = workbenches[t]
        if (wb != null) SwingUtilities.invokeLater { focusScripts(wb, phase) } else pendingRequestFocus[t] = phase
    }

    override fun openVariablesScope(root: Path?, scopeId: String) {
        if (controller.workspace.activeRoot.value == null && controller.tabs.value.isEmpty() && root == null && scopeId != "global") { status("Open a collection first"); return }
        val panel = variablesPanel ?: VariablesPanel(controller).also { p ->
            variablesPanel = p
            syncing = true
            try {
                tabPane.addTab("Variables", p)
                tabPane.setTabComponentAt(tabPane.indexOfComponent(p), VariablesTabHeader())
                tabPane.setToolTipTextAt(tabPane.indexOfComponent(p), "Variables: what is defined where, and what wins")
            } finally { syncing = false }
            refreshCard()
        }
        panel.focusScope(root ?: panel.manager.root ?: controller.workspace.activeRoot.value, scopeId)
        selectTab(panel)
    }

    private fun syncScopeTabs(list: List<ScopeSettingsModel>) {
        syncing = true
        try {
            for (i in tabPane.tabCount - 1 downTo 0) {
                val p = tabPane.getComponentAt(i) as? ScopeSettingsPanel ?: continue
                if (p.model !in list) { tabPane.removeTabAt(i); scopePanels.remove(p.model) }
            }
            list.forEach { m ->
                if (scopePanels[m] != null) return@forEach
                val panel = ScopeSettingsPanel(controller, m)
                scopePanels[m] = panel
                tabPane.addTab("Settings: ${m.title}", panel)
                tabPane.setTabComponentAt(tabPane.indexOfComponent(panel), ScopeTabHeader(m))
                if (pendingReveal == m) { pendingReveal = null; tabPane.selectedComponent = panel }
                pendingScopeFocus.remove(m)?.let { ph -> SwingUtilities.invokeLater { focusScripts(panel, ph) } }
            }
            refreshCard()
        } finally { syncing = false }
        // closing the selected settings tab hands the selection to a neighbour: keep the controller's active request in step
        (tabPane.selectedComponent as? Workbench)?.let { controller.activate(it.model) }
        refreshStatusRight()
    }

    private fun refreshCard() { (center.layout as CardLayout).show(center, if (tabPane.tabCount == 0) "welcome" else "tabs") }

    private fun selectTab(c: Component) { if (tabPane.indexOfComponent(c) >= 0) tabPane.selectedComponent = c }

    private fun onActiveChanged(tab: RequestTabModel?) {
        syncing = true
        try { tab?.let { workbenches[it] }?.let { tabPane.selectedComponent = it } } finally { syncing = false }
        activeResponseJob?.cancel()
        // the status bar shows the ACTIVE tab's last run: switching tabs shows that tab's result (or nothing if it never ran),
        // and a run finishing in another tab does not touch it
        runStatus = StatusLine.of(tab?.response?.value)
        statusTimer?.stop(); statusLeft.text = runStatus
        activeResponseJob = tab?.response?.collectOnEdt(controller.scope) { r ->
            runStatus = StatusLine.of(r)
            statusTimer?.stop(); statusLeft.text = runStatus
        }
        refreshStatusRight()
    }

    /** Tab title with a dirty marker; italic while the tab is still a preview. */
    private inner class TabHeader(private val tabModel: RequestTabModel) : JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)) {
        private val label = JLabel(" ")
        init {
            isOpaque = false
            add(label)
            add(JButton("×").apply {
                putClientProperty("JButton.buttonType", "borderless"); isFocusable = false; toolTipText = "Close (Ctrl+W)"
                margin = java.awt.Insets(0, 2, 0, 2)
                addActionListener { closeTab(tabModel) }
            })
            tabModel.state.collectOnEdt(controller.scope) { s ->
                val method = lh.app.proto.Protocols.badge(s.draft)
                label.text = "<html><b style='color:${lh.app.proto.ProtoBadge.hex(lh.app.proto.ProtoBadge.color(s.draft))}'>${method.take(4)}</b> " +
                    (if (s.preview) "<i>" else "") + s.title.replace("<", "&lt;") + (if (s.preview) "</i>" else "") + (if (s.dirty) " ●" else "") + "</html>"
                val i = tabPane.indexOfComponent(workbenches[tabModel])
                if (i >= 0) tabPane.setToolTipTextAt(i, s.path ?: "unsaved")
                refreshActions()
            }
            addMouseListener(object : java.awt.event.MouseAdapter() {
                override fun mousePressed(e: java.awt.event.MouseEvent) {
                    val i = tabPane.indexOfComponent(workbenches[tabModel]); if (i >= 0) tabPane.selectedIndex = i
                }
            })
            onClick { _, count, _ -> if (count == 2) tabModel.pin() }   // counted by the helper: survives a few pixels of hand movement
        }
    }

    /** Header of a settings tab: gear icon, "Settings: name", a dot while unsaved, and a close button. */
    private inner class ScopeTabHeader(private val m: ScopeSettingsModel) : JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)) {
        private val label = JLabel(" ", GearIcon(), JLabel.LEADING).apply { iconTextGap = 5 }
        private var shownPath: String? = null
        private var title = m.title
        init {
            isOpaque = false
            name = "scope-tab-header"
            add(label)
            add(JButton("×").apply {
                putClientProperty("JButton.buttonType", "borderless"); isFocusable = false; toolTipText = "Close (Ctrl+W)"
                margin = java.awt.Insets(0, 2, 0, 2)
                addActionListener { closeScopeTab(m) }
            })
            m.state.collectOnEdt(controller.scope) { s ->
                if (shownPath != m.folderPath) { shownPath = m.folderPath; title = m.title }   // reads the folder file: only when the path changed
                label.text = "<html><i>Settings:</i> " + title.replace("<", "&lt;") + (if (s.dirty) " ●" else "") + "</html>"
                val i = tabPane.indexOfComponent(scopePanels[m])
                refreshActions()
                if (i >= 0) tabPane.setToolTipTextAt(i, (if (m.isCollection) "lighthouse.yaml" else m.folderPath + "/_folder.yaml") + " · " + m.root)
            }
            addMouseListener(object : java.awt.event.MouseAdapter() {
                override fun mousePressed(e: java.awt.event.MouseEvent) { scopePanels[m]?.let(::selectTab) }
            })
        }
    }

    // ---- actions --------------------------------------------------------------------------

    /** Opens the settings tab of the active collection. */
    private fun openCollectionSettings() {
        val root = controller.workspace.activeRoot.value
        if (root == null) { status("Open a collection first"); return }
        controller.scopeTabs.open(root)
    }

    /** Ctrl+W: closes whichever tab is in front, a request or a settings tab. */
    private fun closeSelected() {
        when (val c = tabPane.selectedComponent) {
            is ScopeSettingsPanel -> closeScopeTab(c.model)
            is VariablesPanel -> closeVariables()
            is ScriptFilePanel -> closeScriptTab(c.model)
            else -> controller.activeTab.value?.let(::closeTab)
        }
    }

    /** Opens (or brings forward) the Variables tab for the active collection and the request that is active now; with [name] on that name's resolution. */
    override fun openVariables(name: String?) {
        if (controller.workspace.activeRoot.value == null && controller.tabs.value.isEmpty()) { status("Open a collection first"); return }
        val panel = variablesPanel ?: VariablesPanel(controller).also { p ->
            variablesPanel = p
            syncing = true
            try {
                tabPane.addTab("Variables", p)
                tabPane.setTabComponentAt(tabPane.indexOfComponent(p), VariablesTabHeader())
                tabPane.setToolTipTextAt(tabPane.indexOfComponent(p), "Variables: what is defined where, and what wins")
            } finally { syncing = false }
            refreshCard()
        }.also { it.manager.focusActive() }
        selectTab(panel)
        panel.refresh()
        if (name != null) panel.showResolved(name)
    }

    private fun closeVariables() {
        val p = variablesPanel ?: return
        tabPane.remove(p)
        variablesPanel = null
        refreshCard()
        (tabPane.selectedComponent as? Workbench)?.let { controller.activate(it.model) }
    }

    private inner class VariablesTabHeader : JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)) {
        init {
            isOpaque = false
            name = "variables-tab-header"
            add(JLabel("Variables"))
            add(JButton("×").apply {
                putClientProperty("JButton.buttonType", "borderless"); isFocusable = false; toolTipText = "Close (Ctrl+W)"
                margin = java.awt.Insets(0, 2, 0, 2)
                addActionListener { closeVariables() }
            })
            addMouseListener(object : java.awt.event.MouseAdapter() {
                override fun mousePressed(e: java.awt.event.MouseEvent) { variablesPanel?.let(::selectTab) }
            })
        }
    }

    private fun saveScope(m: ScopeSettingsModel): Boolean {
        if (m.save()) { status("Saved settings of ${m.title}"); return true }
        showError("Save failed", m.state.value.error ?: "unknown error")
        return false
    }

    private fun closeScopeTab(m: ScopeSettingsModel) {
        if (m.dirty) {
            val choice = JOptionPane.showOptionDialog(this, "Save changes to the settings of ${m.title}?", "Unsaved changes", JOptionPane.YES_NO_CANCEL_OPTION,
                JOptionPane.WARNING_MESSAGE, null, arrayOf("Save", "Discard", "Cancel"), "Save")
            when (choice) { 0 -> if (!saveScope(m)) return; 1 -> Unit; else -> return }
        }
        controller.scopeTabs.close(m)
        controller.persistSession()
    }

    /** Switches the main area between the request workbench and the tool views (built on first use). */
    fun showView(id: String) {
        if (builtViews.add(id)) when (id) {
            "runner" -> views.add(runnerPanel, id)
            "mocks" -> views.add(mockPanel, id)
            "git" -> views.add(gitPanel, id)
            "keepass" -> views.add(keePassPanel, id)
        }
        (views.layout as CardLayout).show(views, id)
        viewButtons[id]?.isSelected = true
    }

    private fun handleKey(e: KeyEvent): Boolean {
        if (e.id != KeyEvent.KEY_PRESSED || !e.isControlDown && !e.isMetaDown) return false
        if (KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow !== this) return false
        when (e.keyCode) {
            // the editor's own Ctrl+Shift+K (delete line), Shift/Ctrl+Shift/Ctrl+Alt+Enter (new line) are not app shortcuts
            KeyEvent.VK_K -> if (e.isShiftDown || e.isAltDown) return false else palette()
            KeyEvent.VK_ENTER -> if (e.isShiftDown || e.isAltDown) return false else sendActive()
            KeyEvent.VK_S -> saveActive()
            KeyEvent.VK_N -> newRequest()
            KeyEvent.VK_W -> closeSelected()
            KeyEvent.VK_O -> openCollectionDialog()
            KeyEvent.VK_I -> if (e.isShiftDown) importDialog() else return false
            else -> return false
        }
        e.consume()
        return true
    }

    /** Preferences (Security: certificate handling and trusted certificates for the whole app). */
    fun openPreferences(page: String? = null): PreferencesDialog = PreferencesDialog.open(this, controller, page)

    override fun status(message: String) {
        statusLeft.text = message
        statusTimer?.stop()
        statusTimer = Timer(8000) { statusLeft.text = runStatus }.apply { isRepeats = false; start() }
    }

    override fun showError(title: String, message: String) { JOptionPane.showMessageDialog(this, message, title, JOptionPane.ERROR_MESSAGE) }

    private fun showAbout() {
        JOptionPane.showMessageDialog(this, "Lighthouse ${lh.app.AppVersion.current()}\nAPI client IDE: files, Git, scripts, mocks.\nDesktop shell (preview).", "About", JOptionPane.INFORMATION_MESSAGE, AppIcon.icon(64))
    }

    private fun exportCollection() {
        ExportCollection.run(this, controller, controller.workspace.activeRoot.value)?.let { status(it) }
    }

    /** Shift-click on Save: every tab with unsaved changes that already has a file (new unsaved requests ask where to go, so they stay). */
    private fun saveAll() {
        controller.tabs.value.filter { it.state.value.dirty && it.path != null }.forEach { saveTab(it) }
        controller.scopeTabs.dirtyTabs().forEach { saveScope(it) }
        controller.scriptFiles.dirty().forEach { it.save() }
    }

    /** The editor or text field the keyboard is in, if it belongs to this window. */
    private fun focusTarget(): Component? {
        val o = KeyboardFocusManager.getCurrentKeyboardFocusManager().permanentFocusOwner ?: return null
        return o.takeIf { SwingUtilities.getWindowAncestor(it) === this }
    }

    private fun editorOf(c: Component?): lh.editor.CodeEditor? = c as? lh.editor.CodeEditor ?: c?.let { SwingUtilities.getAncestorOfClass(lh.editor.CodeEditor::class.java, it) as? lh.editor.CodeEditor }

    private fun undoFocused() {
        val t = focusTarget()
        editorOf(t)?.let { it.commandUndo(); refreshActions(); return }
        (t as? javax.swing.text.JTextComponent)?.let { TextFieldMenus.undo(it) }
    }

    private fun redoFocused() {
        val t = focusTarget()
        editorOf(t)?.let { it.commandRedo(); refreshActions(); return }
        (t as? javax.swing.text.JTextComponent)?.let { TextFieldMenus.redo(it) }
    }

    private fun activeDirty(): Boolean = when (val c = tabPane.selectedComponent) {
        is ScopeSettingsPanel -> c.model.dirty
        is ScriptFilePanel -> c.model.dirty
        is Workbench -> c.model.state.value.dirty
        else -> false
    }

    /** Enabled state of Save, Undo and Redo: follows the selected tab and the focused editor. */
    private fun refreshActions() {
        saveAction.isEnabled = activeDirty()
        val t = focusTarget()
        val ed = editorOf(t)
        val tc = t as? javax.swing.text.JTextComponent
        undoAction.isEnabled = ed?.isEditable == true || (tc != null && TextFieldMenus.canUndo(tc))
        redoAction.isEnabled = ed?.isEditable == true || (tc != null && TextFieldMenus.canRedo(tc))
    }

    /**
     * FlatLaf gives the embedded menu bar its preferred width, so a long collection path would push the version and the palette button under the
     * window buttons. The label is told how much room is left (window width minus the window buttons minus everything else) and offers no more.
     */
    private fun fitTitleBar() { fitPasses = 0; applyBudget() }

    private fun applyBudget() {
        if (!combinedTitleBar) return
        val bar = jMenuBar ?: return
        val close = findWindowButtons(rootPane) ?: return
        val barX = SwingUtilities.convertPoint(bar, 0, 0, rootPane).x
        val buttonsX = SwingUtilities.convertPoint(close.parent, 0, 0, rootPane).x
        if (buttonsX <= barX) return
        fun others() = bar.components.filter { it !== workspaceLabel && it.isVisible }.sumOf { it.preferredSize.width }
        // the coffee button's label gives way only when the bar overflows even without the collection path
        coffeeButton.compact = false
        if (buttonsX - barX - others() - glueReserve < 0) coffeeButton.compact = true
        workspaceLabel.setBudget(buttonsX - barX - others() - glueReserve)
        relayoutTitleBar()
    }

    private var glueReserve = 14
    private var fitPasses = 0

    /**
     * FlatLaf keeps a gap of its own around the glue, so the first estimate is corrected by looking at the result: if the last component sticks
     * out past the bar, the reserve was too small; it grows by that much (and stays, for later resizes) and the label is fitted again.
     */
    private fun checkTitleBarFit() {
        val bar = jMenuBar ?: return
        val last = bar.components.lastOrNull { it.isVisible } ?: return
        val over = last.x + last.width - bar.width
        if (over > 0 && fitPasses++ < 4) { glueReserve += over; applyBudget() }
    }

    private fun relayoutTitleBar() {
        var p: Component? = jMenuBar
        while (p != null && p !== rootPane) { p.invalidate(); p = p.parent }
        rootPane.layeredPane.components.forEach { it.invalidate() }
        rootPane.validate()
        Timer(60) { checkTitleBarFit() }.apply { isRepeats = false; start() }
    }

    private fun findWindowButtons(c: Component): javax.swing.JButton? {
        if (c is javax.swing.JButton && c.accessibleContext?.accessibleName == "Close") return c
        (c as? java.awt.Container)?.components?.forEach { findWindowButtons(it)?.let { f -> return f } }
        return null
    }

    /** FlatLaf's title pane reads its client properties only once it knows its window, which is the case from here on. */
    override fun addNotify() {
        super.addNotify()
        if (combinedTitleBar) {
            addComponentListener(object : java.awt.event.ComponentAdapter() { override fun componentResized(e: java.awt.event.ComponentEvent) { SwingUtilities.invokeLater { fitTitleBar() } } })
            SwingUtilities.invokeLater { fitTitleBar() }
            rootPane.putClientProperty(com.formdev.flatlaf.FlatClientProperties.TITLE_BAR_SHOW_ICON, true)
            rootPane.putClientProperty(com.formdev.flatlaf.FlatClientProperties.TITLE_BAR_SHOW_TITLE, false)
            rootPane.putClientProperty(com.formdev.flatlaf.FlatClientProperties.MENU_BAR_EMBEDDED, true)
        }
    }

    override fun dispose() {
        KeyboardFocusManager.getCurrentKeyboardFocusManager().removePropertyChangeListener("permanentFocusOwner", focusListener)
        removeUndoListener?.invoke(); removeUndoListener = null
        super.dispose()
    }

    private fun sendActive() {
        if (tabPane.selectedComponent is ScopeSettingsPanel) { status("Select a request to send it"); return }
        controller.activeTab.value?.let { t -> workbenches[t]?.request?.let { e -> (e as? RequestPanel)?.sendOrCancel() ?: (e as? lh.app.proto.ProtoEditor)?.sendOrCancel() } }
    }

    override fun saveActive() {
        when (val c = tabPane.selectedComponent) {
            is ScopeSettingsPanel -> saveScope(c.model)
            is ScriptFilePanel -> { if (c.model.save()) { status("Saved ${c.model.title}"); controller.persistSession() } else showError("Save failed", c.model.state.value.error ?: "unknown error") }
            else -> controller.activeTab.value?.let(::saveTab)
        }
    }

    private fun saveTab(tab: RequestTabModel): Boolean {
        try {
            if (tab.path != null) { controller.save(tab); status("Saved ${tab.state.value.title}"); return true }
            val cols = controller.workspace.collections.value
            if (cols.isEmpty()) { showError("No collection", "Open or create a collection before saving this request."); return false }
            val preferred = tab.collectionRoot ?: controller.workspace.activeRoot.value ?: cols.first().root
            val colBox = JComboBox(cols.map { it.name }.toTypedArray()).apply { selectedIndex = cols.indexOfFirst { it.root == preferred }.coerceAtLeast(0) }
            val folderBox = JComboBox<String>()
            fun fill() {
                folderBox.removeAllItems(); folderBox.addItem("(collection root)")
                controller.workspace.folders(cols[colBox.selectedIndex].root).forEach(folderBox::addItem)
            }
            fill(); colBox.addActionListener { fill() }
            val panel = JPanel(java.awt.GridLayout(0, 1, 0, 4)).apply { add(JLabel("Collection:")); add(colBox); add(JLabel("Folder:")); add(folderBox) }
            if (JOptionPane.showConfirmDialog(this, panel, "Save request", JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return false
            val folder = if (folderBox.selectedIndex <= 0) "" else folderBox.selectedItem as String
            controller.save(tab, cols[colBox.selectedIndex].root, folder)
            status("Saved ${tab.state.value.title}")
            controller.persistSession()
            return true
        } catch (e: Exception) { showError("Save failed", e.message ?: e.toString()); return false }
    }

    private fun closeTab(tab: RequestTabModel) {
        if (tab.state.value.dirty && (tab.path != null || hasContent(tab))) {
            val choice = JOptionPane.showOptionDialog(this, "'${tab.state.value.title}' has unsaved changes.", "Unsaved changes", JOptionPane.YES_NO_CANCEL_OPTION,
                JOptionPane.WARNING_MESSAGE, null, arrayOf("Save", "Discard", "Cancel"), "Save")
            when (choice) { 0 -> if (!saveTab(tab)) return; 1 -> Unit; else -> return }
        }
        controller.closeTab(tab)
        controller.persistSession()
    }

    private fun hasContent(tab: RequestTabModel) = lh.app.proto.Protocols.hasContent(tab.draft)

    private fun newRequest(protocol: String = "http") {
        controller.newRequest(request = if (protocol == "http") null else lh.app.proto.Protocols.blank(protocol)).also { t ->
            workbenches[t]?.request?.let { e -> (e as? RequestPanel)?.focusUrl() ?: (e as? lh.app.proto.ProtoEditor)?.focusUrl() }
        }
    }

    override fun openCollectionDialog() {
        FileDialogs.chooseFolder(this, FilePurpose.OPEN_COLLECTION, "Open collection folder")?.let { openCollection(it) }
    }

    private fun openCollection(dir: Path) {
        try {
            controller.workspace.open(dir)
            controller.persistSession()
            status("Opened ${dir.fileName}")
        } catch (e: CollectionNotFoundException) {
            if (JOptionPane.showConfirmDialog(this, "'$dir' is not a Lighthouse collection.\nCreate one here?", "Open collection", JOptionPane.YES_NO_OPTION) == JOptionPane.YES_OPTION) {
                createCollectionAt(dir, dir.fileName?.toString() ?: "Collection")
            }
        } catch (e: Exception) { showError("Cannot open collection", e.message ?: e.toString()) }
    }

    override fun newCollectionDialog() {
        val dir = FileDialogs.chooseFolder(this, FilePurpose.NEW_COLLECTION, "Choose or create a folder for the collection") ?: return
        val name = (JOptionPane.showInputDialog(this, "Collection name:", dir.fileName?.toString() ?: "My collection") as? String)?.trim() ?: return
        if (name.isNotEmpty()) createCollectionAt(dir, name)
    }

    private fun createCollectionAt(dir: Path, name: String) {
        try {
            controller.workspace.createCollection(dir, name); controller.persistSession(); status("Created collection $name")
        } catch (e: Exception) { showError("Cannot create collection", e.message ?: e.toString()) }
    }

    private fun createSample() {
        try {
            val dir = lh.app.vm.AppDirs.home.resolve("samples").resolve("getting-started")
            if (Files.exists(dir.resolve("lighthouse.yaml"))) { openCollection(dir); return }
            SampleCollection.create(controller, dir)
            controller.persistSession()
            controller.workspace.request(dir, "ping.req.yaml")?.let { controller.openRequest(dir, it.path, preview = false) }
        } catch (e: Exception) { showError("Cannot create the sample", e.message ?: e.toString()) }
    }

    override fun importDialog(targetRoot: Path?) { ImportDialog(this, controller, targetRoot).isVisible = true }

    override fun manageEnvironments(root: Path?) {
        val r = root ?: controller.workspace.activeRoot.value
        if (r == null) { showError("No collection", "Open a collection first."); return }
        EnvironmentsDialog(this, controller, r).isVisible = true
    }

    /** "Generate code…": snippet of the given (or active) request, and client/server projects of its collection. */
    override fun generateCode(root: Path?, requestPath: String?) {
        val tab = if (root != null && requestPath != null) controller.openRequest(root, requestPath, preview = false) else if (root == null) controller.activeTab.value else null
        val r = root ?: tab?.collectionRoot ?: controller.workspace.activeRoot.value
        if (tab == null && r == null) { showError("Generate code", "Open a request or a collection first."); return }
        lh.app.gen.GenerateCodeDialog(this, controller, tab, r).isVisible = true
    }

    private fun palette() {
        val model = CommandPaletteModel { commands() }
        CommandPaletteDialog(this, model).isVisible = true
    }

    private fun commands(): List<Command> = buildList {
        add(Command("send", "Send request", "Request", "Ctrl+Enter") { sendActive() })
        add(Command("save", "Save request", "File", "Ctrl+S") { saveActive() })
        add(Command("gen-code", "Generate code…", "Request", "Ctrl+Shift+G") { generateCode() })
        add(Command("new", "New request", "File", "Ctrl+N") { newRequest() })
        lh.app.proto.Protocols.all.drop(1).forEach { p -> add(Command("new-${p.id}", "New ${p.label} request", "File") { newRequest(p.id) }) }
        add(Command("new-db-connection", "New database connection…", "Request") { lh.app.proto.sql.JdbcUrlDialog.open(this@MainFrame, controller, (controller.activeTab.value)?.takeIf { it.draft.protocol == "sql" }) })
        add(Command("close", "Close tab", "File", "Ctrl+W") { closeSelected() })
        controller.workspace.activeRoot.value?.let { r ->
            add(Command("settings-col", "Open collection settings", "Settings") { controller.scopeTabs.open(r) })
        }
        controller.activeTab.value?.let { t ->
            val folder = t.path?.substringBeforeLast('/', "").orEmpty()
            val root = t.collectionRoot
            if (folder.isNotEmpty() && root != null) add(Command("settings-folder", "Open settings of folder $folder", "Settings") { controller.scopeTabs.open(root, folder) })
        }
        add(Command("open", "Open collection…", "File", "Ctrl+O") { openCollectionDialog() })
        add(Command("newcol", "New collection…", "File") { newCollectionDialog() })
        add(Command("import", "Import…", "File", "Ctrl+Shift+I") { importDialog() })
        add(Command("sample", "Create sample collection", "File") { createSample() })
        add(Command("envs", "Manage environments…", "Environment") { manageEnvironments() })
        add(Command("variables", "Variables: show all scopes", "Environment", "Ctrl+Alt+V") { openVariables() })
        ThemeMode.entries.forEach { m -> add(Command("theme-${m.id}", "Theme: ${m.label}", "View") { setTheme(m) }) }
        add(Command("below", "Response below the request", "View") { setResponseBelow(true) })
        add(Command("beside", "Response beside the request", "View") { setResponseBelow(false) })
        add(Command("view-requests", "Go to: Requests", "View") { showView("requests") })
        add(Command("view-runner", "Go to: Collection runner", "View") { showView("runner") })
        add(Command("view-mocks", "Go to: Mock servers", "View") { showView("mocks") })
        add(Command("view-git", "Go to: Git", "View") { showView("git") })
        add(Command("view-keepass", "Go to: KeePass", "View") { showView("keepass") })
        controller.workspace.activeRoot.value?.let { r -> controller.secrets.session(r)?.let { kp ->
            add(Command("kp-lock", "KeePass: lock now", "KeePass") { kp.lock() })
            if (kp.isLocked) add(Command("kp-unlock", "KeePass: unlock…", "KeePass") { UnlockDialog.ask(this@MainFrame, controller, kp) })
        } }
        add(Command("zoom+", "Larger editor text", "View") { zoom(1) })
        add(Command("zoom-", "Smaller editor text", "View") { zoom(-1) })
        controller.workspace.activeRoot.value?.let { root ->
            controller.workspace.collection(root)?.environments?.forEach { env ->
                add(Command("env-$env", "Use environment: $env", "Environment") { controller.workspace.setActiveEnvironment(root, env); controller.persistSession() })
            }
            add(Command("env-none", "Use no environment", "Environment") { controller.workspace.setActiveEnvironment(root, null); controller.persistSession() })
        }
        controller.workspace.collections.value.forEach { oc ->
            oc.loaded.requests().forEach { r ->
                add(Command("req-${oc.root}-${r.path}", "${r.request.http?.method.orEmpty()} ${r.name}", "Open request") { controller.openRequest(oc.root, r.path, preview = false) })
            }
        }
    }

    private fun setTheme(m: ThemeMode) {
        controller.updateSettings { it.copy(theme = m.id) }
        Themes.apply(m)
    }

    private fun setResponseBelow(below: Boolean) {
        controller.updateSettings { it.copy(responseBelow = below) }
        workbenches.values.forEach { it.setBelow(below) }
    }

    private fun zoom(delta: Int) {
        Themes.setFontSize(Themes.fontSize + delta)
        controller.updateSettings { it.copy(editorFontSize = Themes.fontSize) }
    }

    private fun refreshEnvBox() {
        syncing = true
        try {
            val root = controller.workspace.activeRoot.value
            val oc = root?.let(controller.workspace::collection)
            envBox.removeAllItems()
            envBox.addItem("No environment")
            oc?.environments?.forEach(envBox::addItem)
            val active = root?.let(controller.workspace::activeEnvironmentName)
            envBox.selectedItem = active ?: "No environment"
            envBox.isEnabled = oc != null
        } finally { syncing = false }
    }

    private fun refreshStatusRight() {
        val root = controller.workspace.activeRoot.value
        val oc = root?.let(controller.workspace::collection)
        val env = root?.let(controller.workspace::activeEnvironmentName)
        workspaceLabel.setWorkspace(oc?.name ?: "No collection open", if (oc == null) "" else root.toString())
        if (combinedTitleBar) SwingUtilities.invokeLater { fitTitleBar() }
        statusRight.text = if (oc == null) "No collection open" else "${oc.name}  ·  env: ${env ?: "none"}  ·  ${controller.tabs.value.size + controller.scopeTabs.tabs.value.size} tab(s)"
    }

    private fun exit() {
        val dirty = controller.tabs.value.filter { it.state.value.dirty && (it.path != null || hasContent(it)) } + controller.scopeTabs.dirtyTabs() + controller.scriptFiles.dirty()
        if (dirty.isNotEmpty() && JOptionPane.showConfirmDialog(this, "${dirty.size} tab(s) have unsaved changes. Quit and discard them?", "Quit", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return
        val dirtyKp = controller.workspace.collections.value.mapNotNull { controller.secrets.session(it.root) }.filter { it.state.value.dirty }
        if (dirtyKp.isNotEmpty()) {
            val c = JOptionPane.showOptionDialog(this, "The KeePass database has unsaved changes.", "KeePass", JOptionPane.DEFAULT_OPTION, JOptionPane.WARNING_MESSAGE, null, arrayOf("Save", "Discard", "Cancel"), "Save")
            if (c == 2 || c == JOptionPane.CLOSED_OPTION) return
            if (c == 0) dirtyKp.forEach { s -> if (s.save() != lh.app.vm.KpSaveResult.Saved) { showError("KeePass", "Could not save ${s.database.fileName}; open the KeePass view to resolve it."); return } }
        }
        controller.updateSettings { it.copy(windowWidth = width, windowHeight = height, sidebarWidth = mainSplit.dividerLocation) }
        if (builtViews.contains("mocks")) mockPanel.dispose()
        gitModel.close()
        controller.close()
        dispose()
        System.exit(0)
    }
}
