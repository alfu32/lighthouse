package lh.app.ui

import lh.app.vm.AppController
import lh.app.vm.OAuthStatus
import lh.app.vm.OAuthTabModel
import lh.app.vm.OAuthUiState
import lh.app.vm.RequestTabModel
import lh.model.AuthSpec
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JPasswordField
import javax.swing.JScrollPane
import javax.swing.JTabbedPane
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.text.JTextComponent

/** The OAuth 2.0 / OIDC settings form of a request (FR-OAUTH-01..04). Edits write straight into the request's [AuthSpec.OAuth2]. */
class OAuthForm(private val read: () -> AuthSpec, private val write: (AuthSpec) -> Unit) : JPanel(GridBagLayout()), javax.swing.Scrollable {
    /** The form of a request tab. */
    constructor(tab: RequestTabModel) : this({ tab.draft.auth }, { a -> tab.update { it.copy(auth = a) } })

    private class Row(val key: String, val label: JLabel, val comp: Component, val grants: Set<String>?)

    private val grantBox = JComboBox(GRANTS.toTypedArray())
    private val rows = mutableListOf<Row>()
    private val fields = mutableMapOf<String, JTextComponent>()
    private val combos = mutableMapOf<String, JComboBox<String>>()
    private var updating = false
    private var current: Map<String, String> = emptyMap()

    init {
        var y = 0
        fun add(label: String, comp: Component, key: String?, grants: Set<String>?) {
            val l = JLabel(label)
            add(l, GridBagConstraints().apply { gridx = 0; gridy = y; anchor = GridBagConstraints.WEST; insets = Insets(2, 6, 2, 8) })
            add(comp, GridBagConstraints().apply { gridx = 1; gridy = y; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL; insets = Insets(2, 0, 2, 6) })
            if (key != null) rows += Row(key, l, comp, grants)
            y++
        }
        fun text(key: String, label: String, grants: Set<String>?, hint: String? = null, secret: Boolean = false) {
            val f: JTextComponent = if (secret) JPasswordField() else JTextField()
            hint?.let { f.putClientProperty("JTextField.placeholderText", it) }
            fields[key] = f
            val comp: Component = if (secret) JPanel(BorderLayout(4, 0)).apply {
                add(f, BorderLayout.CENTER)
                add(JCheckBox("show").apply { addActionListener { (f as JPasswordField).echoChar = if (isSelected) 0.toChar() else '•' } }, BorderLayout.EAST)
            } else f
            add(label, comp, key, grants)
            f.document.addDocumentListener(object : javax.swing.event.DocumentListener {
                override fun insertUpdate(e: javax.swing.event.DocumentEvent) = push()
                override fun removeUpdate(e: javax.swing.event.DocumentEvent) = push()
                override fun changedUpdate(e: javax.swing.event.DocumentEvent) = Unit
            })
        }
        fun combo(key: String, label: String, items: List<String>, grants: Set<String>?) {
            val c = JComboBox(items.toTypedArray()); combos[key] = c
            add(label, c, key, grants)
            c.addActionListener { push() }
        }
        add("Grant type", grantBox, null, null)
        grantBox.addActionListener { applyVisibility(); push() }
        text("issuer", "Issuer (OIDC discovery)", setOf("authorization_code", "client_credentials", "password", "device_code"), "https://id.example.com/realms/main — fills the endpoints below")
        text("authorization_url", "Authorization URL", setOf("authorization_code"))
        text("device_authorization_url", "Device authorization URL", setOf("device_code"))
        text("access_token_url", "Token URL", null)
        text("client_id", "Client ID", null)
        text("client_secret", "Client secret", null, "empty for public clients; may be {{kp:…}}", secret = true)
        text("scope", "Scope", setOf("authorization_code", "client_credentials", "password", "device_code"), "openid profile offline_access")
        text("audience", "Audience", setOf("authorization_code", "client_credentials", "password"))
        text("redirect_uri", "Redirect URI", setOf("authorization_code"), "http://127.0.0.1:8765/callback — empty = random loopback port")
        combo("pkce", "PKCE", listOf("S256", "plain", "false"), setOf("authorization_code"))
        text("username", "Username", setOf("password"))
        text("password", "Password", setOf("password"), secret = true)
        text("refresh_token", "Refresh token", setOf("refresh_token"))
        text("assertion", "JWT assertion", setOf("jwt_bearer"))
        combo("client_auth_method", "Client authentication", listOf("(automatic)", "client_secret_basic", "client_secret_post", "client_secret_jwt", "private_key_jwt", "none"), null)
        text("private_key", "Signing key (private_key_jwt)", null, "PKCS#8 PEM or private JWK; best kept in a secret variable: {{kp:…}} or {{clientKey}}", secret = true)
        text("client_assertion_kid", "Assertion key ID (kid)", null, "optional; for private_key_jwt / client_secret_jwt")
        combo("token_placement", "Send token in", listOf("header", "query"), null)
        add(Box(), GridBagConstraints().apply { gridy = y; weighty = 1.0 })
        applyVisibility()
    }

    private fun Box() = javax.swing.Box.createVerticalGlue()

    // fill the scroll pane's width instead of growing a horizontal scroll bar
    override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
    override fun getScrollableUnitIncrement(r: java.awt.Rectangle, o: Int, d: Int) = 16
    override fun getScrollableBlockIncrement(r: java.awt.Rectangle, o: Int, d: Int) = 64
    override fun getScrollableTracksViewportWidth() = true
    override fun getScrollableTracksViewportHeight() = false

    private fun applyVisibility() {
        val g = GRANT_KEYS[grantBox.selectedIndex.coerceAtLeast(0)]
        rows.forEach { r -> val v = r.grants == null || g in r.grants; r.label.isVisible = v; r.comp.isVisible = v }
        revalidate(); repaint()
    }

    /** Fills the form from [config] without writing back. */
    fun load(config: Map<String, String>) {
        if (config == current) return
        current = config
        updating = true
        try {
            val g = normalizedGrant(config)
            grantBox.selectedIndex = GRAND_INDEX(g)
            fields.forEach { (k, f) -> val v = config[k].orEmpty(); if (f.text != v) f.text = v }
            combos.forEach { (k, c) ->
                val v = config[k]
                c.selectedItem = when { k == "client_auth_method" -> v ?: "(automatic)"; k == "pkce" -> v ?: "S256"; else -> v ?: c.getItemAt(0) }
            }
            applyVisibility()
        } finally { updating = false }
    }

    private fun normalizedGrant(c: Map<String, String>): String = when (val g = c["grant_type"]?.lowercase()) {
        null, "" -> if (!c["authorization_url"].isNullOrEmpty()) "authorization_code" else "client_credentials"
        "authorization_code_with_pkce", "code" -> "authorization_code"
        "password_credentials" -> "password"
        "device", "device_authorization" -> "device_code"
        "jwt-bearer" -> "jwt_bearer"
        else -> g
    }

    private fun GRAND_INDEX(g: String) = GRANT_KEYS.indexOf(g).coerceAtLeast(0)

    private fun push() {
        if (updating) return
        val old = (read() as? AuthSpec.OAuth2)?.config.orEmpty()
        val m = LinkedHashMap(old)
        m["grant_type"] = GRANT_KEYS[grantBox.selectedIndex]
        fields.forEach { (k, f) -> val v = if (f is JPasswordField) String(f.password) else f.text; if (v.isBlank()) m.remove(k) else m[k] = v.trim().let { t -> if (k == "client_secret" || k == "password") v else t } }
        combos.forEach { (k, c) ->
            val v = c.selectedItem as? String ?: return@forEach
            when {
                k == "client_auth_method" -> if (v.startsWith("(")) m.remove(k) else m[k] = v
                k == "pkce" -> if (v == "S256") m.remove(k) else m[k] = v
                k == "token_placement" -> if (v == "header") m.remove(k) else m[k] = v
            }
        }
        if (m != old) { current = m; write(AuthSpec.OAuth2(m)) }
    }

    companion object {
        private val GRANT_KEYS = listOf("authorization_code", "client_credentials", "password", "device_code", "refresh_token", "jwt_bearer")
        val GRANTS = listOf("Authorization code (+PKCE)", "Client credentials", "Password", "Device code", "Refresh token", "JWT bearer")
    }
}

/** Fetch / refresh / inspect tokens for a request, with the redacted flow trace (FR-OAUTH-05..06, 11). */
class OAuthTokenPanel(private val controller: AppController, val model: OAuthTabModel) : JPanel(BorderLayout(0, 6)) {
    private val status = JLabel(" ")
    private val summary = JLabel("No token yet.").apply { font = font.deriveFont(Font.BOLD) }
    private val prompt = JTextArea(2, 40).apply { isEditable = false; lineWrap = true; wrapStyleWord = true; isVisible = false }
    private val tokens = JTabbedPane()
    private val getBtn = JButton("Get token")
    private val newBtn = JButton("New token")
    private val refreshBtn = JButton("Refresh")
    private val clearBtn = JButton("Clear")
    private val cancelBtn = JButton("Cancel")
    private var lastViews: Any? = null
    private var lastTrace: String? = null
    private val trace = Themes.newEditor(EditorSpot.OAUTH_TRACE, readOnly = true)
    /** Trust card when the token or discovery call failed on the server's certificate. */
    val tlsHost = TlsFailureHost(controller)

    init {
        border = BorderFactory.createEmptyBorder(6, 6, 6, 6)
        add(JPanel(BorderLayout()).apply {
            add(JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply { add(getBtn.apply { putClientProperty("JButton.buttonType", "default") }); add(newBtn); add(refreshBtn); add(clearBtn); add(cancelBtn) }, BorderLayout.NORTH)
            add(JPanel(BorderLayout()).apply { add(summary, BorderLayout.NORTH); add(status, BorderLayout.CENTER); add(prompt, BorderLayout.SOUTH) }, BorderLayout.CENTER)
        }, BorderLayout.NORTH)
        tokens.preferredSize = Dimension(400, 220)
        add(tokens, BorderLayout.CENTER)
        add(tlsHost, BorderLayout.SOUTH)
        getBtn.addActionListener { model.getToken() }
        newBtn.addActionListener { model.newToken() }
        refreshBtn.addActionListener { model.refresh() }
        clearBtn.addActionListener { model.clear() }
        cancelBtn.addActionListener { model.cancel() }
        model.state.collectOnEdt(controller.scope) { render(it) }
        model.load()
    }

    private fun render(s: OAuthUiState) {
        summary.text = s.summary
        when (val st = s.status) {
            OAuthStatus.Idle -> { status.text = " " }
            is OAuthStatus.Working -> { status.text = st.what + "…"; status.foreground = Themes.muted() }
            is OAuthStatus.Ok -> { status.text = st.message; status.foreground = Themes.statusColor(200) }
            is OAuthStatus.Error -> { status.text = "<html>${st.message.replace("<", "&lt;").take(400)}</html>"; status.foreground = Themes.statusColor(500) }
        }
        tlsHost.show((s.status as? OAuthStatus.Error)?.tls, model.requestTab) { model.getToken() }
        prompt.isVisible = s.prompt != null; prompt.text = s.prompt.orEmpty()
        val working = s.status is OAuthStatus.Working
        cancelBtn.isEnabled = working
        getBtn.isEnabled = !working; newBtn.isEnabled = !working; refreshBtn.isEnabled = !working && s.tokens?.refreshToken != null; clearBtn.isEnabled = !working && s.tokens != null
        if (lastViews != s.views || lastTrace != s.trace) {
            lastViews = s.views; lastTrace = s.trace
            val sel = tokens.selectedIndex
            tokens.removeAll()
            s.views.forEach { v ->
                val text = JTextArea().apply { isEditable = false; lineWrap = true; font = Themes.monospace(12); text = buildString {
                    if (v.isJwt) {
                        append("Header\n").append(v.header.orEmpty()).append("\n\nClaims\n").append(v.claims.orEmpty()).append("\n\nTimes\n")
                        v.times.forEach { (n, iso, rel) -> append("  %-4s %s  (%s)\n".format(n, iso, rel)) }
                        append("\nValidity: ${v.timeStatus.name.lowercase().replace('_', ' ')}")
                        append("\nDecoded only; the signature is not verified here.")
                    } else append("Opaque token (not a JWT).")
                    append("\n\nRaw\n").append(v.raw)
                }; caretPosition = 0 }
                tokens.addTab(v.label, JPanel(BorderLayout()).apply {
                    add(JScrollPane(text), BorderLayout.CENTER)
                    add(JPanel(FlowLayout(FlowLayout.LEFT)).apply { add(JButton("Copy token").apply { addActionListener { java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(v.raw), null) } }) }, BorderLayout.SOUTH)
                })
            }
            if (s.trace.isNotEmpty()) { trace.openReadOnly(s.trace, lh.editor.Languages.HTTP); tokens.addTab("Flow trace", trace) }
            if (sel in 0 until tokens.tabCount) tokens.selectedIndex = sel
        }
    }
}
