package lh.app.ui

import lh.app.vm.AppController
import lh.app.vm.ScopeSettingsModel
import lh.net.ProxyOverride
import java.awt.BorderLayout
import java.awt.Component
import java.awt.FlowLayout
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

/**
 * The "Proxy" tab of a collection's settings (FR-PROXY-07): inherit the app setting, or choose none / system / manual / PAC for this
 * collection. Credentials are variable references only. The setting takes effect only when the collection is trusted.
 */
class ProxyScopeEditor(controller: AppController, private val model: ScopeSettingsModel) : JPanel(BorderLayout()) {
    private val modes = listOf("inherit", "none", "system", "manual", "pac")
    private val mode = JComboBox(arrayOf("Inherit the app setting", "No proxy", "System", "Manual proxy", "PAC script")).apply { name = "scope-proxy-mode" }
    private val type = JComboBox(arrayOf("http", "socks5", "socks4")).apply { name = "scope-proxy-type" }
    private val host = JTextField(20).apply { name = "scope-proxy-host" }
    private val port = JTextField(5).apply { name = "scope-proxy-port" }
    private val user = JTextField(16).apply { name = "scope-proxy-user"; toolTipText = "A variable reference such as {{proxyUser}}; literal credentials are not stored in collection files" }
    private val password = JTextField(16).apply { name = "scope-proxy-password"; toolTipText = "A variable reference such as {{proxyPassword}} (use a secret variable)" }
    private val noProxy = JTextArea(3, 28).apply { name = "scope-proxy-no-proxy" }
    private val pac = JTextField(28).apply { name = "scope-proxy-pac"; toolTipText = "http(s) URL, or a file inside the collection folder" }
    private val note = JLabel(" ").apply { foreground = Themes.muted() }
    private var filling = false

    init {
        border = BorderFactory.createEmptyBorder(10, 12, 10, 12)
        val box = Box.createVerticalBox()
        fun row(vararg c: Component) = JPanel(FlowLayout(FlowLayout.LEFT, 6, 2)).apply { alignmentX = Component.LEFT_ALIGNMENT; c.forEach { add(it) } }
        box.add(row(JLabel("Proxy for this collection"), mode))
        box.add(row(JLabel("Type"), type, JLabel("Host"), host, JLabel("Port"), port))
        box.add(row(JLabel("User"), user, JLabel("Password"), password))
        box.add(row(JLabel("PAC"), pac))
        box.add(row(JLabel("No proxy for"), JScrollPane(noProxy)))
        box.add(row(JLabel("Takes effect only when the collection is trusted (the same trust as scripts and SQL). Otherwise the app setting in Preferences > Proxy is used.").apply { foreground = Themes.muted() }))
        box.add(row(JLabel("Collection files never hold credentials: user and password may only be {{variables}}. A PAC file must be inside the collection folder.").apply { foreground = Themes.muted() }))
        box.add(row(note))
        add(box, BorderLayout.NORTH)
        fill(model.draft.proxy)
        val push = { if (!filling) model.update { it.copy(proxy = build()) } }
        mode.addActionListener { push(); refreshEnabled() }
        type.addActionListener { push() }
        listOf(host, port, user, password, pac).forEach { f -> f.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = push(); override fun removeUpdate(e: DocumentEvent) = push(); override fun changedUpdate(e: DocumentEvent) = push()
        }) }
        noProxy.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = push(); override fun removeUpdate(e: DocumentEvent) = push(); override fun changedUpdate(e: DocumentEvent) = push()
        })
        model.state.collectOnEdt(controller.scope) { s -> if (s.draft.proxy != build()) fill(s.draft.proxy) }
        refreshEnabled()
    }

    private fun build(): ProxyOverride? {
        val m = modes[mode.selectedIndex.coerceAtLeast(0)]
        if (m == "inherit") return null
        return ProxyOverride(
            mode = m, type = type.selectedItem as String, host = host.text.trim(), port = port.text.trim().toIntOrNull() ?: 0,
            user = user.text.trim().ifEmpty { null }, password = password.text.trim().ifEmpty { null },
            noProxy = noProxy.text.split('\n', ',', ';').map { it.trim() }.filter { it.isNotEmpty() }, pac = pac.text.trim().ifEmpty { null },
        )
    }

    private fun fill(p: ProxyOverride?) {
        filling = true
        try {
            mode.selectedIndex = modes.indexOf(p?.mode?.lowercase() ?: "inherit").coerceAtLeast(0)
            type.selectedItem = p?.type ?: "http"; host.text = p?.host.orEmpty(); port.text = p?.port?.takeIf { it > 0 }?.toString().orEmpty()
            user.text = p?.user.orEmpty(); password.text = p?.password.orEmpty(); noProxy.text = p?.noProxy.orEmpty().joinToString("\n"); pac.text = p?.pac.orEmpty()
        } finally { filling = false }
        refreshEnabled()
    }

    private fun refreshEnabled() {
        val m = modes[mode.selectedIndex.coerceAtLeast(0)]
        listOf<Component>(type, host, port).forEach { it.isEnabled = m == "manual" }
        pac.isEnabled = m == "pac"
        listOf<Component>(user, password).forEach { it.isEnabled = m == "manual" || m == "pac" }
        noProxy.isEnabled = m != "inherit" && m != "none"
    }
}
