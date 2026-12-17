package lh.app.ui

import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import lh.app.vm.AppController
import lh.app.vm.EffectiveTls
import lh.app.vm.RequestTabModel
import lh.app.vm.SecurityPrefsModel
import lh.app.vm.TlsEdits
import lh.app.vm.TlsLayer
import lh.app.vm.TlsMode
import lh.exec.TlsFailure
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.Frame
import java.nio.file.Path
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.ButtonGroup
import javax.swing.JButton
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JRadioButton
import javax.swing.JScrollPane
import javax.swing.JTabbedPane
import javax.swing.JTable
import javax.swing.table.DefaultTableModel

/** Preferences window. Its first page is Security (certificate handling for the whole app). */
class PreferencesDialog(owner: Frame?, private val controller: AppController) : JDialog(owner, "Preferences", false) {
    val tabs = JTabbedPane().apply { name = "preferences-tabs" }
    val security = SecurityPrefsPanel(SecurityPrefsModel(controller.tls.backend) { controller.tls.changed() }, controller.scope)

    init {
        tabs.addTab("Security", security)
        tabs.addTab("Editor font", EditorFontPanel(controller))
        tabs.addTab("Proxy", ProxyPrefsPanel(controller))
        tabs.addTab("Variables", VariablesPrefsPanel(controller))
        tabs.addTab("Database drivers", lh.app.proto.sql.DriversPrefsPanel(controller))
        tabs.addTab("Window", WindowPrefsPanel(controller))
        contentPane.add(tabs, BorderLayout.CENTER)
        contentPane.add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.RIGHT)).apply { add(JButton("Close").apply { addActionListener { dispose() } }) }, BorderLayout.SOUTH)
        defaultCloseOperation = DISPOSE_ON_CLOSE
        size = Dimension(860, 560)
        setLocationRelativeTo(owner)
    }

    companion object {
        /** Opens the preferences on the Security page (also the target of the status-bar badge). */
        fun open(owner: Frame?, controller: AppController, page: String? = null): PreferencesDialog = PreferencesDialog(owner, controller).also { d ->
            page?.let { p -> (0 until d.tabs.tabCount).firstOrNull { d.tabs.getTitleAt(it) == p }?.let { d.tabs.selectedIndex = it } }
            d.isVisible = true
        }
    }
}

/** Preferences > Variables: the globals file and whether scripts may change it. */
class VariablesPrefsPanel(controller: AppController) : JPanel(BorderLayout()) {
    val scriptsChange = javax.swing.JCheckBox("Scripts may change saved globals", controller.settings.value.scriptsChangeGlobals).apply {
        name = "pref-scripts-change-globals"
        toolTipText = "On: lh.globals.set, pm.globals.set and bru.setGlobalEnvVar update the saved globals file (Postman behaviour). Off: such changes stay in memory until the app closes."
        addActionListener { controller.updateSettings { it.copy(scriptsChangeGlobals = isSelected) } }
    }
    init {
        border = BorderFactory.createEmptyBorder(12, 14, 12, 14)
        add(Box.createVerticalBox().apply {
            add(scriptsChange.apply { alignmentX = Component.LEFT_ALIGNMENT })
            add(JLabel("When off, a script's global changes behave like runtime values: visible to later requests, gone when the app closes.").apply {
                alignmentX = Component.LEFT_ALIGNMENT; foreground = Themes.muted(); border = BorderFactory.createEmptyBorder(4, 24, 8, 0)
            })
            add(JLabel("Globals file: " + (controller.globals.file?.toString() ?: "-")).apply { name = "pref-globals-path"; alignmentX = Component.LEFT_ALIGNMENT })
            add(JLabel("Globals are saved there for every collection. `lh run` does not read this file; pass --globals FILE to use one.").apply {
                alignmentX = Component.LEFT_ALIGNMENT; foreground = Themes.muted()
            })
            add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 6, 0)).apply {
                alignmentX = Component.LEFT_ALIGNMENT; border = BorderFactory.createEmptyBorder(14, 0, 0, 0)
                add(JLabel("History: keep at most"))
                add(javax.swing.JSpinner(javax.swing.SpinnerNumberModel(controller.settings.value.maxHistory, 10, 10000, 50)).apply {
                    name = "pref-max-history"; toolTipText = "Entries kept per collection (and for requests without a collection); older ones are dropped"
                    addChangeListener { controller.updateSettings { s -> s.copy(maxHistory = (value as Int)) } }
                })
                add(JLabel("entries per collection"))
            })
        }, BorderLayout.NORTH)
    }
}

/** Preferences > Window: file dialogs and title bar layout. */
class WindowPrefsPanel(controller: AppController) : JPanel(BorderLayout()) {
    val combined = javax.swing.JCheckBox("Use combined title bar (menu, buttons and version share the window's title bar)", controller.settings.value.combinedTitleBar).apply {
        name = "pref-combined-title-bar"
        toolTipText = "Off: the system's own title bar, with the same buttons in a row below it. Takes effect the next time Lighthouse starts."
        addActionListener { controller.updateSettings { it.copy(combinedTitleBar = isSelected) } }
    }
    val systemDialogs = javax.swing.JCheckBox("Use system file dialogs", controller.settings.value.useSystemFileDialogs).apply {
        name = "pref-system-file-dialogs"
        toolTipText = "On: open/save dialogs are the operating system's own (Windows, macOS, GTK on Linux). Off: Swing's file chooser. Takes effect immediately."
        addActionListener { controller.updateSettings { it.copy(useSystemFileDialogs = isSelected) } }
    }
    init {
        border = BorderFactory.createEmptyBorder(12, 14, 12, 14)
        add(Box.createVerticalBox().apply {
            add(systemDialogs.apply { alignmentX = Component.LEFT_ALIGNMENT; border = BorderFactory.createEmptyBorder(0, 0, 10, 0) })
            add(combined.apply { alignmentX = Component.LEFT_ALIGNMENT })
            add(JLabel("Applies the next time Lighthouse starts. Not available on macOS, where the native title bar and menu bar are always used.").apply {
                alignmentX = Component.LEFT_ALIGNMENT; foreground = Themes.muted(); border = BorderFactory.createEmptyBorder(4, 24, 0, 0)
            })
        }, BorderLayout.NORTH)
    }
}

/**
 * Status-bar badge: an amber "TLS verification OFF" whenever the ACTIVE request's effective policy trusts everything, wherever that
 * was decided (request, folder, collection or app). Hidden otherwise. A click opens Preferences > Security.
 */
class TlsBadge(private val controller: AppController, private val onClick: (() -> Unit)? = null) : JLabel() {
    private var job: Job? = null

    init {
        name = "tls-badge"
        isVisible = false
        font = font.deriveFont(java.awt.Font.BOLD)
        if (onClick != null) {
            cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
            this.onClick(target = { if (contains(it.point)) Unit else null }) { _, _, _ -> onClick.invoke() }
        }
        controller.activeTab.collectOnEdt(controller.scope) { tab ->
            job?.cancel()
            if (tab == null) show(null)
            else job = combine(tab.state, controller.tls.version, controller.workspace.collections) { _, _, _ -> tab }
                .collectOnEdt(controller.scope) { show(runCatching { controller.tls.effective(it) }.getOrNull()) }
        }
    }

    private fun show(eff: EffectiveTls?) {
        val off = eff?.insecure == true
        isVisible = off
        if (!off) return
        text = TlsUi.BADGE
        icon = LockIcon(true, TlsUi.amber())
        foreground = TlsUi.amber()
        toolTipText = "Certificates are not checked for this request (set by the ${eff!!.verifyFrom.label()})."
    }
}

/**
 * The request editor's "TLS" tab: this request's own choice (Inherit / verify / trust everything), what applies in the end and where
 * it comes from, and the trusted certificates that reach it. The tab title carries an amber open padlock while verification is skipped.
 */
class TlsRequestPanel(private val controller: AppController, private val tab: RequestTabModel) : JPanel(BorderLayout(0, 8)) {
    val inheritRadio = JRadioButton(TlsUi.INHERIT).apply { name = "tls-inherit" }
    val verifyRadio = JRadioButton(TlsUi.VERIFY).apply { name = "tls-verify" }
    val allowAllRadio = JRadioButton(TlsUi.ALLOW_ALL).apply { name = "tls-allow-all" }
    val effectiveLabel = JLabel(" ").apply { name = "tls-effective" }
    val insecureLabel = JLabel("Insecure: the server's certificate is not checked for this request.", LockIcon(true, TlsUi.amber()), JLabel.LEFT).apply { name = "tls-insecure"; foreground = TlsUi.amber(); isVisible = false }
    private val certsModel = object : DefaultTableModel(arrayOf<Any>("Trusted certificate", "From"), 0) { override fun isCellEditable(row: Int, column: Int) = false }
    private var updating = false

    init {
        border = BorderFactory.createEmptyBorder(10, 12, 10, 12)
        ButtonGroup().apply { add(inheritRadio); add(verifyRadio); add(allowAllRadio) }
        add(Box.createVerticalBox().apply {
            add(TlsUi.heading(TlsUi.HEADING))
            listOf(inheritRadio, verifyRadio, allowAllRadio).forEach { add(it.apply { alignmentX = Component.LEFT_ALIGNMENT }) }
            add(Box.createVerticalStrut(6))
            add(effectiveLabel.apply { alignmentX = Component.LEFT_ALIGNMENT })
            add(insecureLabel.apply { alignmentX = Component.LEFT_ALIGNMENT })
            add(Box.createVerticalStrut(10))
            add(TlsUi.heading(TlsUi.LIST_TITLE))
            add(TlsUi.note("Managed in Preferences > Security and in the TLS tab of the collection and folder settings."))
        }, BorderLayout.NORTH)
        add(JScrollPane(JTable(certsModel).apply { name = "tls-effective-certs"; rowHeight = 22; isEnabled = false; preferredScrollableViewportSize = Dimension(400, 80) }), BorderLayout.CENTER)
        inheritRadio.addActionListener { set(TlsMode.INHERIT) }
        verifyRadio.addActionListener { set(TlsMode.VERIFY) }
        allowAllRadio.addActionListener { set(TlsMode.ALLOW_ALL) }
        combine(tab.state, controller.tls.version, controller.workspace.collections) { _, _, _ -> Unit }.collectOnEdt(controller.scope) { render() }
    }

    private fun set(mode: TlsMode) {
        if (updating) return
        tab.update { r -> TlsEdits.withOwnMode(r, mode) }
    }

    private fun render() {
        updating = true
        try {
            val draft = tab.draft
            val eff = runCatching { controller.tls.effective(tab) }.getOrNull() ?: return
            when (TlsEdits.mode(TlsEdits.ownLayer(draft))) {
                TlsMode.INHERIT -> inheritRadio.isSelected = true
                TlsMode.VERIFY -> verifyRadio.isSelected = true
                TlsMode.ALLOW_ALL -> allowAllRadio.isSelected = true
            }
            listOf(inheritRadio, verifyRadio, allowAllRadio).forEach { it.isEnabled = true }
            val above = if (eff.verifyFrom.layer == TlsLayer.REQUEST) "" else if (eff.verify) " (now: certificates are checked)" else " (now: trust everything)"
            inheritRadio.text = TlsUi.INHERIT + above
            effectiveLabel.text = eff.describe()
            effectiveLabel.icon = LockIcon(eff.insecure, if (eff.insecure) TlsUi.amber() else Themes.muted())
            effectiveLabel.foreground = if (eff.insecure) TlsUi.amber() else Themes.muted()
            insecureLabel.isVisible = eff.insecure
            certsModel.setDataVector(eff.certs.map { arrayOf<Any>(it.first, it.second.label()) }.toTypedArray(), arrayOf<Any>("Trusted certificate", "From"))
            (parent as? JTabbedPane)?.let { p ->
                val i = p.indexOfComponent(this)
                if (i >= 0) { p.setIconAt(i, if (eff.insecure) LockIcon(true, TlsUi.amber(), 12) else null); p.setForegroundAt(i, if (eff.insecure) TlsUi.amber() else null); p.setToolTipTextAt(i, if (eff.insecure) TlsUi.BADGE else null) }
            }
        } finally { updating = false }
    }
}

/**
 * Hosts the trust card wherever a failure can show up (response panel, OAuth token panel, protocol editors): give it the failure
 * and how to try again. Empty and invisible when there is nothing to show.
 */
class TlsFailureHost(private val controller: AppController) : JPanel(BorderLayout()) {
    var card: TlsFailureCard? = null
        private set
    private var shown: TlsFailure? = null

    init { name = "tls-failure-host"; isVisible = false }

    /**
     * Shows the card for [failure] (null hides it). [tab] is the request that failed (for "trust everything for this request"),
     * [collectionRoot] its collection, [retry] sends again, [onCancel] is called when the user dismisses the card.
     */
    fun show(failure: TlsFailure?, tab: RequestTabModel?, collectionRoot: Path? = tab?.collectionRoot, onCancel: () -> Unit = {}, retry: () -> Unit) {
        if (failure == null) { clear(); return }
        if (failure === shown && card != null && isVisible) return
        shown = failure
        removeAll()
        val c = TlsFailureCard(controller.tls.failureCard(failure, tab, collectionRoot, retry), onCancel = { clear(); onCancel() })
        card = c
        add(c, BorderLayout.CENTER)
        isVisible = true
        revalidate(); repaint()
    }

    fun clear() {
        if (card == null && !isVisible) return
        shown = null; card = null
        removeAll(); isVisible = false
        revalidate(); repaint()
    }
}
