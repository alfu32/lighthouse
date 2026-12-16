package lh.app.ui

import kotlinx.coroutines.CoroutineScope
import lh.app.vm.EffectiveTls
import lh.app.vm.SecurityPrefsModel
import lh.app.vm.TlsCertLists
import lh.app.vm.TlsEdits
import lh.app.vm.TlsFailureCardModel
import lh.app.vm.TlsMode
import lh.app.vm.TlsTarget
import lh.app.vm.TlsWords
import lh.app.vm.TriState
import lh.app.vm.TrustedCert
import lh.exec.CertInfo
import lh.model.TlsConfig
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.nio.file.Path
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.ButtonGroup
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JMenuItem
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JRadioButton
import javax.swing.JScrollPane
import javax.swing.JTable
import javax.swing.JTextArea
import javax.swing.ListSelectionModel
import javax.swing.table.DefaultTableModel

/** Words and colours shared by the TLS screens, so every level reads the same. */
object TlsUi {
    const val HEADING = "Certificate handling"
    const val VERIFY = "Use the certificate store + my trusted certificates"
    const val ALLOW_ALL = "Trust everything (not recommended)"
    const val INHERIT = "Inherit"
    const val OS_STORE = "Also use the operating system's certificate store"
    const val LIST_TITLE = "Trusted certificates"
    const val BADGE = "TLS verification OFF"

    /** A distinguished name with its common name in front (`CN=api.test,O=Acme`), so narrow columns show the part people recognise. */
    fun nameFirst(dn: String): String {
        val parts = dn.split(Regex("(?<!\\\\),\\s*"))
        val cn = parts.firstOrNull { it.startsWith("CN=", ignoreCase = true) } ?: return dn
        return (listOf(cn) + (parts - cn)).joinToString(",")
    }

    fun amber(): Color = if (Themes.dark) Color(0xe3b341) else Color(0x9a6700)

    fun heading(text: String): JLabel = JLabel(text).apply { font = font.deriveFont(Font.BOLD); alignmentX = Component.LEFT_ALIGNMENT }

    fun note(text: String): JLabel = JLabel(text).apply { foreground = Themes.muted(); alignmentX = Component.LEFT_ALIGNMENT }

    /** Everything about one certificate, for "View details". */
    fun details(c: TrustedCert): String = c.info?.let { details(it) + "\n\nListed as: ${c.ref}" } ?: "Listed as: ${c.ref}\n\nCannot be read: ${c.problem ?: "unknown problem"}"

    fun details(i: CertInfo): String = buildString {
        append("Subject:      ").append(i.subject).append('\n')
        append("Issuer:       ").append(i.issuer).append('\n')
        append("Valid from:   ").append(TlsWords.date(i.notBefore)).append('\n')
        append("Valid until:  ").append(TlsWords.date(i.notAfter)).append('\n')
        append("SHA-256:      ").append(i.sha256).append('\n')
        append("Names:        ").append(if (i.sans.isEmpty()) "(none)" else i.sans.joinToString(", ")).append('\n')
        append("Self-signed:  ").append(if (i.selfSigned) "yes" else "no")
        if (i.pem.isNotBlank()) append("\n\n").append(i.pem.trim())
    }

    fun showDetails(parent: Component?, title: String, text: String) {
        val area = JTextArea(text, 18, 76).apply { isEditable = false; font = Themes.monospace(12); caretPosition = 0 }
        JOptionPane.showMessageDialog(parent, JScrollPane(area), title, JOptionPane.PLAIN_MESSAGE)
    }

    /** The one-time question before certificate checks are switched off for everything. */
    fun confirmAllowEverything(parent: Component?, what: String = "every request of this app"): Boolean = JOptionPane.showConfirmDialog(
        parent,
        "<html><b>Trust everything for $what?</b><br><br>Certificates will not be checked at all: anyone on the network path can read<br>" +
            "and change what you send, including passwords and tokens.<br><br>Adding the server's certificate to your trusted certificates is the safer fix.</html>",
        "Turn certificate checks off", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE,
    ) == JOptionPane.OK_OPTION

    private val CERT_FILTER = FileTypeFilter("Certificates (PEM, CRT, CER, DER, P7B, P12, PFX, JKS)", "pem", "crt", "cer", "der", "p7b", "p7c", "p12", "pfx", "jks")

    /** Certificate files (several unless [multiple] is false). */
    fun chooseCertificates(parent: Component?, multiple: Boolean = true): List<Path> =
        if (multiple) FileDialogs.openFiles(parent, FilePurpose.CERTIFICATE, "Add certificate", listOf(CERT_FILTER)).orEmpty()
        else listOfNotNull(FileDialogs.openFile(parent, FilePurpose.CERTIFICATE, "Add certificate", listOf(CERT_FILTER)))

    /** A folder of certificates (a native dialog cannot pick a file or a folder in one go, so this is its own button). */
    fun chooseCertificateFolder(parent: Component?): List<Path> =
        listOfNotNull(FileDialogs.chooseFolder(parent, FilePurpose.CERTIFICATE, "Add a folder of certificates"))
}

/** A small padlock: closed when certificates are checked, open and amber when they are not. Drawn, so it needs no icon font. */
class LockIcon(private val open: Boolean, private val color: Color, private val size: Int = 14) : Icon {
    override fun getIconWidth() = size
    override fun getIconHeight() = size
    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g.create() as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2.color = color
        val bodyY = y + size * 6 / 14
        g2.fillRoundRect(x + 2, bodyY, size - 4, size - (bodyY - y) - 1, 3, 3)
        g2.stroke = java.awt.BasicStroke(1.6f)
        val w = size - 8
        if (open) g2.drawArc(x + 4 + w / 2, y + 1, w, (bodyY - y) * 2 - 2, 0, 180) else g2.drawArc(x + 4, y + 1, w, (bodyY - y) * 2 - 2, 0, 180)
        g2.dispose()
    }
}

/**
 * The ONE "Trusted certificates" list, used at app level and in collection/folder settings: subject, issuer, validity, SHA-256,
 * location, with Add, View details and Remove.
 */
class TrustedCertsPanel(
    private val onAdd: (List<Path>) -> Unit,
    private val onRemove: (TrustedCert) -> Unit,
) : JPanel(BorderLayout(0, 4)) {
    private val model = object : DefaultTableModel(COLUMNS, 0) { override fun isCellEditable(row: Int, column: Int) = false }
    val table = JTable(model).apply {
        name = "tls-certs"; rowHeight = 22; setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        preferredScrollableViewportSize = Dimension(640, 130); fillsViewportHeight = true
    }
    val addButton = JButton("Add certificate…").apply { name = "tls-add" }
    val addFolderButton = JButton("Add folder…").apply { name = "tls-add-folder"; toolTipText = "Trust every certificate file in a folder" }
    val detailsButton = JButton("View details").apply { name = "tls-details" }
    val removeButton = JButton("Remove").apply { name = "tls-remove" }
    private val empty = TlsUi.note("No certificates added here.")
    private var certs: List<TrustedCert> = emptyList()

    init {
        add(JScrollPane(table), BorderLayout.CENTER)
        add(JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply { add(addButton); add(addFolderButton); add(detailsButton); add(removeButton); add(empty) }, BorderLayout.SOUTH)
        addButton.addActionListener { TlsUi.chooseCertificates(this).takeIf { it.isNotEmpty() }?.let(onAdd) }
        addFolderButton.addActionListener { TlsUi.chooseCertificateFolder(this).takeIf { it.isNotEmpty() }?.let(onAdd) }
        detailsButton.addActionListener { selected()?.let { TlsUi.showDetails(this, "Certificate", TlsUi.details(it)) } }
        removeButton.addActionListener { selected()?.let(onRemove) }
        table.selectionModel.addListSelectionListener { buttons() }
        buttons()
    }

    fun selected(): TrustedCert? = certs.getOrNull(table.selectedRow)

    fun certificates(): List<TrustedCert> = certs

    /** Shows [list]; [location] says where an entry lives (a path, or "certs/x.pem — in the collection"). */
    fun setCerts(list: List<TrustedCert>, location: (TrustedCert) -> String = { it.ref }) {
        if (list == certs && model.rowCount == list.size) return
        val keep = selected()?.ref
        certs = list
        model.setDataVector(list.map { c ->
            val i = c.info
            if (i == null) arrayOf<Any>("(cannot be read)", c.problem.orEmpty(), "", "", location(c))
            else arrayOf<Any>(TlsUi.nameFirst(i.subject), if (i.selfSigned) "(self-signed)" else TlsUi.nameFirst(i.issuer), "${TlsWords.date(i.notBefore)} to ${TlsWords.date(i.notAfter)}", i.sha256, location(c))
        }.toTypedArray(), COLUMNS)
        table.columnModel.getColumn(2).preferredWidth = 170
        list.indexOfFirst { it.ref == keep }.takeIf { it >= 0 }?.let { table.setRowSelectionInterval(it, it) }
        empty.isVisible = list.isEmpty()
        buttons()
    }

    override fun setEnabled(enabled: Boolean) { super.setEnabled(enabled); addButton.isEnabled = enabled; buttons() }

    private fun buttons() {
        val sel = selected() != null
        detailsButton.isEnabled = sel
        removeButton.isEnabled = sel && isEnabled
    }

    private companion object { val COLUMNS = arrayOf<Any>("Subject", "Issuer", "Valid", "SHA-256", "Location") }
}

/** Preferences > Security: the app-level certificate handling. Every change is saved at once. */
class SecurityPrefsPanel(
    val model: SecurityPrefsModel,
    scope: CoroutineScope,
    /** Asked once each time "Trust everything" is switched on; replaced in tests. */
    var confirm: (Component) -> Boolean = { TlsUi.confirmAllowEverything(it) },
) : JPanel(BorderLayout(0, 8)) {
    val verifyRadio = JRadioButton(TlsUi.VERIFY).apply { name = "tls-verify" }
    val allowAllRadio = JRadioButton(TlsUi.ALLOW_ALL).apply { name = "tls-allow-all" }
    val systemStoreCheck = JCheckBox(TlsUi.OS_STORE).apply { name = "tls-os-store" }
    val certs = TrustedCertsPanel(onAdd = { model.addFiles(it) }, onRemove = { model.remove(it.ref) })
    private val message = JLabel(" ").apply { foreground = Themes.statusColor(500) }
    private val warning = JLabel("Certificates are not checked: connections can be read or changed on the way.", LockIcon(true, TlsUi.amber()), JLabel.LEFT).apply { foreground = TlsUi.amber() }
    private var updating = false

    init {
        border = BorderFactory.createEmptyBorder(12, 14, 12, 14)
        ButtonGroup().apply { add(verifyRadio); add(allowAllRadio) }
        add(Box.createVerticalBox().apply {
            add(TlsUi.heading(TlsUi.HEADING))
            add(TlsUi.note("Applies to every request of this app, unless a collection, folder or request says otherwise."))
            add(Box.createVerticalStrut(6))
            add(verifyRadio.apply { alignmentX = Component.LEFT_ALIGNMENT })
            add(JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { border = BorderFactory.createEmptyBorder(0, 24, 0, 0); add(systemStoreCheck); alignmentX = Component.LEFT_ALIGNMENT })
            add(allowAllRadio.apply { alignmentX = Component.LEFT_ALIGNMENT })
            add(warning.apply { alignmentX = Component.LEFT_ALIGNMENT; border = BorderFactory.createEmptyBorder(2, 24, 0, 0) })
            add(Box.createVerticalStrut(10))
            add(TlsUi.heading(TlsUi.LIST_TITLE))
            add(TlsUi.note("Accepted in addition to the certificate store, for all collections. A server certificate listed here is accepted exactly as it is."))
        }, BorderLayout.NORTH)
        add(certs, BorderLayout.CENTER)
        add(message, BorderLayout.SOUTH)
        verifyRadio.addActionListener { if (!updating) model.setAllowEverything(false) }
        allowAllRadio.addActionListener { if (!updating && !model.setAllowEverything(true) { confirm(this) }) render(model.state.value) }
        systemStoreCheck.addActionListener { if (!updating) model.setUseSystemStore(systemStoreCheck.isSelected) }
        model.state.collectOnEdt(scope) { render(it) }
    }

    private fun render(s: SecurityPrefsModel.State) {
        updating = true
        try {
            verifyRadio.isSelected = !s.allowEverything
            allowAllRadio.isSelected = s.allowEverything
            systemStoreCheck.isSelected = s.useSystemStore
            systemStoreCheck.isEnabled = !s.allowEverything
            warning.isVisible = s.allowEverything
            certs.setCerts(s.certs)
            message.text = s.message?.let { "<html>${it.replace("<", "&lt;").replace("\n", "<br>")}</html>" } ?: " "
        } finally { updating = false }
    }
}

/**
 * The "TLS" tab of collection/folder settings: Inherit / certificate store + my certificates / trust everything, the OS-store
 * sub-option, this level's trusted certificates and the effective result. Edits go to the settings draft through [onChange]
 * (saved with the rest of the tab); certificate FILES are listed by path while editing and copied into the collection's `certs/` folder
 * only when the tab is saved (see [ScopeSettingsModel.save]), which also deletes the files of removed certificates nothing else lists.
 */
class TlsScopeEditor(
    private val lists: TlsCertLists,
    private val describe: (List<String>) -> List<TrustedCert>,
    private val target: TlsTarget,
    private val effective: (TlsConfig?) -> EffectiveTls,
    private val onChange: (TlsConfig?) -> Unit,
    /** Called with the references of certificate files that were added to the draft but not copied yet (they are copied when the tab is saved). */
    private val onStaged: (List<String>) -> Unit = {},
    /** Asked before "Trust everything" is chosen for this level; replaced in tests. */
    var confirm: (Component) -> Boolean = { TlsUi.confirmAllowEverything(it, if (target is TlsTarget.Folder) "this folder" else "this collection") },
) : JPanel(BorderLayout(0, 8)) {
    val inheritRadio = JRadioButton(TlsUi.INHERIT).apply { name = "tls-inherit" }
    val verifyRadio = JRadioButton(TlsUi.VERIFY).apply { name = "tls-verify" }
    val allowAllRadio = JRadioButton(TlsUi.ALLOW_ALL).apply { name = "tls-allow-all" }
    val systemStoreCheck = JCheckBox(TlsUi.OS_STORE).apply { name = "tls-os-store" }
    val effectiveLabel = JLabel(" ").apply { name = "tls-effective" }
    val certs = TrustedCertsPanel(onAdd = ::addFiles, onRemove = { c -> push(TlsEdits.withoutCert(current, c.ref)) })
    private val message = JLabel(" ").apply { foreground = Themes.statusColor(500) }
    private var current: TlsConfig? = null
    private var updating = false

    init {
        border = BorderFactory.createEmptyBorder(10, 12, 10, 12)
        ButtonGroup().apply { add(inheritRadio); add(verifyRadio); add(allowAllRadio) }
        add(Box.createVerticalBox().apply {
            add(TlsUi.heading(TlsUi.HEADING))
            add(inheritRadio.apply { alignmentX = Component.LEFT_ALIGNMENT })
            add(verifyRadio.apply { alignmentX = Component.LEFT_ALIGNMENT })
            add(JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { border = BorderFactory.createEmptyBorder(0, 24, 0, 0); add(systemStoreCheck); alignmentX = Component.LEFT_ALIGNMENT })
            add(allowAllRadio.apply { alignmentX = Component.LEFT_ALIGNMENT })
            add(Box.createVerticalStrut(6))
            add(effectiveLabel.apply { alignmentX = Component.LEFT_ALIGNMENT })
            add(Box.createVerticalStrut(10))
            add(TlsUi.heading(TlsUi.LIST_TITLE))
            add(TlsUi.note(if (target is TlsTarget.Folder) "Added on top of the app's and the collection's certificates, for requests in this folder."
                else "Added on top of the app's certificates, for this collection. Files live in the collection's certs/ folder and can be committed."))
        }, BorderLayout.NORTH)
        add(certs, BorderLayout.CENTER)
        add(message, BorderLayout.SOUTH)
        inheritRadio.addActionListener { if (!updating) push((current ?: TlsConfig()).copy(verify = null, useSystemStore = null)) }
        verifyRadio.addActionListener { if (!updating) push(TlsEdits.withMode(current, TlsMode.VERIFY)) }
        allowAllRadio.addActionListener {
            if (!updating) { if (confirm(this)) push(TlsEdits.withMode(current, TlsMode.ALLOW_ALL)) else show(current) }
        }
        systemStoreCheck.addActionListener { if (!updating) push(TlsEdits.withSystemStore(current, TriState.of(systemStoreCheck.isSelected))) }
        show(null)
    }

    private fun push(c: TlsConfig) { val next = c.takeUnless { it.isEmpty() }; show(next); onChange(next) }

    private fun addFiles(files: List<Path>) {
        val r = lists.stage(target, files, current?.trustedCerts.orEmpty())
        message.text = if (r.errors.isEmpty()) " " else "<html>" + r.errors.joinToString("<br>") { "Could not add ${it.replace("<", "&lt;")}" } + "</html>"
        if (r.added.isNotEmpty()) { onStaged(r.added); push((current ?: TlsConfig()).let { it.copy(trustedCerts = it.trustedCerts + r.added) }) }
    }

    /** Shows the draft layer [config] (null: nothing set at this level). */
    fun show(config: TlsConfig?) {
        current = config
        updating = true
        try {
            val eff = effective(config)
            when (TlsEdits.mode(config)) {
                TlsMode.INHERIT -> inheritRadio.isSelected = true
                TlsMode.VERIFY -> verifyRadio.isSelected = true
                TlsMode.ALLOW_ALL -> allowAllRadio.isSelected = true
            }
            systemStoreCheck.isSelected = eff.useSystemStore
            systemStoreCheck.isEnabled = TlsEdits.mode(config) == TlsMode.VERIFY
            effectiveLabel.text = eff.describe()
            effectiveLabel.icon = LockIcon(eff.insecure, if (eff.insecure) TlsUi.amber() else Themes.muted())
            effectiveLabel.foreground = if (eff.insecure) TlsUi.amber() else Themes.muted()
            certs.setCerts(describe(config?.trustedCerts.orEmpty()))
        } finally { updating = false }
    }
}

/**
 * Shown instead of a raw error when a request failed on certificate trust: why, the chain the server presented, and the way out.
 * The primary action adds the chosen certificate (the server's own, or its issuing CA) to the app's or the collection's trusted
 * certificates and sends again.
 */
class TlsFailureCard(
    val model: TlsFailureCardModel,
    /** Back to the plain error text. */
    private val onCancel: () -> Unit,
    var confirm: (Component, String) -> Boolean = { c, what -> TlsUi.confirmAllowEverything(c, what) },
) : JPanel(BorderLayout(0, 8)) {
    val whichBox = JComboBox<String>().apply { name = "tls-which" }
    val appRadio = JRadioButton("For this app", true).apply { name = "tls-target-app"; toolTipText = "Saved in your Lighthouse settings: applies to all collections on this computer." }
    val collectionRadio = JRadioButton("For this collection").apply { name = "tls-target-collection"; toolTipText = "Saved as a PEM file under the collection's certs/ folder and listed in lighthouse.yaml: teammates get it too." }
    val trustButton = JButton("Trust this certificate").apply { name = "tls-trust"; putClientProperty("JButton.buttonType", "default") }
    val addFileButton = JButton("Add certificate file…").apply { name = "tls-add-file" }
    val allowButton = JButton("Trust everything ▾").apply { name = "tls-allow" }
    val cancelButton = JButton("Cancel").apply { name = "tls-cancel" }
    val resultLabel = JLabel(" ").apply { name = "tls-result" }
    val chainArea = JTextArea().apply { name = "tls-chain"; isEditable = false; font = Themes.monospace(12) }
    private val choices = ArrayList<TlsFailureCardModel.Which>()

    init {
        border = BorderFactory.createEmptyBorder(8, 4, 4, 4)
        val f = model.failure
        add(Box.createVerticalBox().apply {
            add(JLabel("The certificate of ${f.host}${if (f.port > 0) ":${f.port}" else ""} is not trusted", LockIcon(true, TlsUi.amber(), 16), JLabel.LEFT).apply {
                font = font.deriveFont(Font.BOLD, font.size2D + 1f); alignmentX = Component.LEFT_ALIGNMENT
            })
            add(Box.createVerticalStrut(4))
            add(JLabel(model.reasonText).apply { name = "tls-reason"; alignmentX = Component.LEFT_ALIGNMENT })
            add(TlsUi.note("Nothing was sent. You can trust the certificate below, add your own certificate file, or skip the checks."))
        }, BorderLayout.NORTH)

        chainArea.text = chainText()
        chainArea.caretPosition = 0
        add(JScrollPane(chainArea).apply { border = BorderFactory.createTitledBorder("Certificates the server presented"); preferredSize = Dimension(400, 150) }, BorderLayout.CENTER)

        model.leaf?.let { choices += TlsFailureCardModel.Which.LEAF; whichBox.addItem("This server's certificate: ${shortName(it)}") }
        model.issuer?.let { choices += TlsFailureCardModel.Which.ISSUER; whichBox.addItem("Its issuing authority (everything it issued): ${shortName(it)}") }
        ButtonGroup().apply { add(appRadio); add(collectionRadio) }
        collectionRadio.isEnabled = model.collectionRoot != null
        if (model.collectionRoot == null) collectionRadio.toolTipText = "This request is not saved in a collection."
        trustButton.isEnabled = choices.isNotEmpty()
        whichBox.isEnabled = choices.size > 1

        add(Box.createVerticalBox().apply {
            add(row(JLabel("Trust:"), whichBox))
            add(row(JLabel("Where:"), appRadio, collectionRadio))
            add(row(trustButton, addFileButton, allowButton, cancelButton))
            add(row(resultLabel))
        }, BorderLayout.SOUTH)

        trustButton.addActionListener { choices.getOrNull(whichBox.selectedIndex)?.let { report(model.trust(it, target())) } }
        addFileButton.addActionListener { TlsUi.chooseCertificates(this, multiple = false).firstOrNull()?.let { report(model.addFile(it, target())) } }
        allowButton.addActionListener { allowMenu().show(allowButton, 0, allowButton.height) }
        cancelButton.addActionListener { onCancel() }
    }

    private fun row(vararg c: JComponent) = JPanel(FlowLayout(FlowLayout.LEFT, 6, 2)).apply { c.forEach { add(it) }; alignmentX = Component.LEFT_ALIGNMENT }

    private fun shortName(c: CertInfo) = TlsUi.nameFirst(c.subject).take(70)

    fun target(): TlsTarget = model.targets.firstOrNull { it is TlsTarget.Collection }?.takeIf { collectionRadio.isSelected } ?: TlsTarget.App

    /** Skips the checks for [scope] (after the confirmation) and sends again. */
    fun allowEverything(scope: TlsFailureCardModel.Scope) {
        val what = when (scope) {
            TlsFailureCardModel.Scope.REQUEST -> "this request"
            TlsFailureCardModel.Scope.COLLECTION -> "this collection"
            TlsFailureCardModel.Scope.APP -> "every request of this app"
        }
        if (confirm(this, what)) report(model.allowEverything(scope))
    }

    fun allowMenu(): JPopupMenu = JPopupMenu().apply {
        add(JMenuItem("Trust everything for this request").apply { name = "tls-allow-request"; addActionListener { allowEverything(TlsFailureCardModel.Scope.REQUEST) } })
        add(JMenuItem("Trust everything for this collection").apply { name = "tls-allow-collection"; isEnabled = this@TlsFailureCard.model.collectionRoot != null; addActionListener { allowEverything(TlsFailureCardModel.Scope.COLLECTION) } })
        add(JMenuItem("Trust everything for this app").apply { name = "tls-allow-app"; addActionListener { allowEverything(TlsFailureCardModel.Scope.APP) } })
    }

    private fun report(r: TlsFailureCardModel.Result) {
        resultLabel.text = r.message
        resultLabel.foreground = if (r.ok) Themes.statusColor(200) else Themes.statusColor(500)
    }

    private fun chainText(): String {
        val chain = model.failure.chain
        if (chain.isEmpty()) return "The server did not present a certificate that could be read.\n\n${model.failure.message}"
        return chain.withIndex().joinToString("\n\n") { (i, c) ->
            val role = when { i == 0 -> "Server certificate"; i == chain.lastIndex && c.selfSigned -> "Root authority"; else -> "Issuing authority" }
            buildString {
                append(role).append('\n')
                append("  Subject:  ").append(c.subject).append('\n')
                append("  Issuer:   ").append(if (c.selfSigned) "(self-signed)" else c.issuer).append('\n')
                append("  Valid:    ").append(TlsWords.date(c.notBefore)).append(" to ").append(TlsWords.date(c.notAfter)).append('\n')
                if (i == 0 && c.sans.isNotEmpty()) append("  Names:    ").append(c.sans.joinToString(", ")).append('\n')
                append("  SHA-256:  ").append(c.sha256)
            }
        }
    }
}
