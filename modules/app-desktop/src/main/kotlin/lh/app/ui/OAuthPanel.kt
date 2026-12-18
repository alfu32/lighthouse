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
class OAuthForm(
    private val read: () -> AuthSpec,
    private val write: (AuthSpec) -> Unit,
    /** Runs OIDC discovery for an issuer and reports on the EDT; null hides the Discover button (no network access from this editor). */
    private val discover: ((issuer: String, done: (Result<lh.auth.ProviderMetadata>) -> Unit) -> Unit)? = null,
) : JPanel(GridBagLayout()), javax.swing.Scrollable {
    /** The form of a request tab. */
    constructor(tab: RequestTabModel, discover: ((String, (Result<lh.auth.ProviderMetadata>) -> Unit) -> Unit)? = null) : this({ tab.draft.auth }, { a -> tab.update { it.copy(auth = a) } }, discover)

    private class Row(val key: String, val label: JLabel, val comp: Component, val grants: Set<String>?)

    private val grantBox = JComboBox(GRANTS.toTypedArray())
    private val rows = mutableListOf<Row>()
    private val fields = mutableMapOf<String, JTextComponent>()
    private val combos = mutableMapOf<String, JComboBox<String>>()
    private var updating = false
    private var current: Map<String, String> = emptyMap()
    private lateinit var grantHint: JTextArea
    private lateinit var discoverStatus: JTextArea
    private lateinit var redirectShown: JTextField
    private lateinit var redirectCopy: JButton
    private lateinit var redirectFix: JButton
    private lateinit var redirectNote: JTextArea

    init {
        var y = 0
        fun add(label: String, comp: Component, key: String?, grants: Set<String>?) {
            val l = JLabel(label)
            add(l, GridBagConstraints().apply { gridx = 0; gridy = y; anchor = GridBagConstraints.WEST; insets = Insets(2, 6, 2, 8) })
            add(comp, GridBagConstraints().apply { gridx = 1; gridy = y; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL; insets = Insets(2, 0, 2, 6) })
            if (key != null) rows += Row(key, l, comp, grants)
            y++
        }
        /** A wrapped, muted explanation spanning the form; shown for [grants] (all when null). */
        fun note(name: String, grants: Set<String>?): JTextArea {
            val t = JTextArea().apply { this.name = name; isEditable = false; isFocusable = false; lineWrap = true; wrapStyleWord = true; isOpaque = false; foreground = Themes.muted(); font = font.deriveFont(font.size2D - 1f); border = null; (caret as? javax.swing.text.DefaultCaret)?.updatePolicy = javax.swing.text.DefaultCaret.NEVER_UPDATE }
            add(t, GridBagConstraints().apply { gridx = 0; gridy = y; gridwidth = 2; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL; insets = Insets(0, 6, 4, 6) })
            rows += Row("note:$name", JLabel(), t, grants)
            y++
            return t
        }
        fun text(key: String, label: String, grants: Set<String>?, hint: String? = null, secret: Boolean = false, after: JButton? = null) {
            val f: JTextComponent = if (secret) JPasswordField() else JTextField()
            hint?.let { f.putClientProperty("JTextField.placeholderText", it) }
            fields[key] = f
            val comp: Component = if (secret) JPanel(BorderLayout(4, 0)).apply {
                add(f, BorderLayout.CENTER)
                add(JCheckBox("show").apply { addActionListener { (f as JPasswordField).echoChar = if (isSelected) 0.toChar() else '•' } }, BorderLayout.EAST)
            } else if (after != null) JPanel(BorderLayout(4, 0)).apply { add(f, BorderLayout.CENTER); add(after, BorderLayout.EAST) } else f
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
        grantBox.name = "oauth-grant"
        grantBox.addActionListener { applyVisibility(); push() }
        grantHint = note("oauth-grant-hint", null)
        val discoverBtn = JButton("Discover").apply { name = "oauth-discover"; toolTipText = "Fetch the provider's endpoints from <issuer>/.well-known/openid-configuration" }
        text("issuer", "Issuer (OIDC discovery)", setOf("authorization_code", "client_credentials", "password", "device_code"), "https://id.example.com/realms/main", after = if (discover != null) discoverBtn else null)
        discoverStatus = note("oauth-discover-status", setOf("authorization_code", "client_credentials", "password", "device_code"))
        discoverBtn.addActionListener { runDiscover() }
        text("authorization_url", "Authorization URL", setOf("authorization_code"), "empty = from the issuer (discovery)")
        text("device_authorization_url", "Device authorization URL", setOf("device_code"))
        text("access_token_url", "Token URL", null, "empty = from the issuer (discovery)")
        text("client_id", "Client ID", null)
        text("client_secret", "Client secret", null, "empty for public clients; may be {{kp:…}}", secret = true)
        text("scope", "Scope", setOf("authorization_code", "client_credentials", "password", "device_code"), "openid profile offline_access")
        text("audience", "Audience", setOf("authorization_code", "client_credentials", "password"))
        text("redirect_uri", "Redirect URI", setOf("authorization_code"), "empty = a free port on 127.0.0.1 at each login")
        redirectShown = JTextField().apply { name = "oauth-redirect-url"; isEditable = false }
        redirectCopy = JButton("Copy").apply { name = "oauth-redirect-copy"; addActionListener { java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(redirectShown.text), null) } }
        redirectFix = JButton("Use a fixed port").apply { name = "oauth-redirect-fix"; toolTipText = "Writes http://127.0.0.1:$FIXED_PORT/callback into Redirect URI so the address stays the same at every login"; addActionListener { fields["redirect_uri"]?.text = "http://127.0.0.1:$FIXED_PORT/callback" } }
        add("Register this URL", JPanel(BorderLayout(0, 3)).apply { add(redirectShown, BorderLayout.NORTH); add(JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply { add(redirectCopy); add(redirectFix) }, BorderLayout.CENTER) }, "redirect_shown", setOf("authorization_code"))
        redirectNote = note("oauth-redirect-note", setOf("authorization_code"))
        combo("pkce", "PKCE", listOf("S256", "plain", "false"), setOf("authorization_code"))
        text("extra_authorize_params", "Extra login parameters", setOf("authorization_code"), "prompt=login&acr_values=…&login_hint=…&max_age=0")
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
        rows.forEach { r -> val v = (r.grants == null || g in r.grants) && !(r.comp is JTextArea && r.comp.text.isEmpty()); r.label.isVisible = v; r.comp.isVisible = v }
        grantHint.text = GRANT_HINTS[g].orEmpty()
        refreshRedirect()
        revalidate(); repaint()
    }

    private fun status(text: String) { discoverStatus.text = text; applyVisibility() }

    private fun runDiscover() {
        val run = discover ?: return
        val issuer = fields["issuer"]?.text?.trim().orEmpty()
        if (issuer.isEmpty()) { status("Enter the issuer first, for example https://id.example.com/realms/main."); return }
        status("Fetching $issuer/.well-known/openid-configuration …")
        run(issuer) { result ->
            result.onSuccess { m ->
                // blank endpoint fields take the discovered values; anything typed stays
                fun fill(key: String, v: String?) { val f = fields[key]; if (f != null && v != null && f.text.isBlank()) f.text = v }
                fill("authorization_url", m.authorizationEndpoint); fill("access_token_url", m.tokenEndpoint); fill("device_authorization_url", m.deviceAuthorizationEndpoint)
                val found = listOfNotNull(m.authorizationEndpoint?.let { "authorization" }, m.tokenEndpoint?.let { "token" }, m.deviceAuthorizationEndpoint?.let { "device authorization" }, m.userinfoEndpoint?.let { "userinfo" }, m.jwksUri?.let { "JWKS" })
                status("Found: ${found.joinToString(", ")}. Scopes offered: ${m.scopesSupported.take(12).joinToString(" ").ifEmpty { "not listed" }}." +
                    (if (m.codeChallengeMethodsSupported.isNotEmpty()) " PKCE: ${m.codeChallengeMethodsSupported.joinToString(" ")}." else ""))
            }.onFailure { status("Discovery failed: ${it.message}") }
        }
    }

    /** The URL the provider must have registered, from the Redirect URI field (empty or without a port: a free port is picked at each login). */
    private fun refreshRedirect() {
        if (!::redirectShown.isInitialized) return
        val typed = fields["redirect_uri"]?.text?.trim().orEmpty()
        val uri = runCatching { if (typed.isEmpty()) null else java.net.URI(typed) }.getOrNull()
        val host = uri?.host?.lowercase()
        val loopback = typed.isEmpty() || host in setOf("127.0.0.1", "localhost", "[::1]", "::1")
        val randomPort = typed.isEmpty() || (loopback && (uri?.port ?: -1) <= 0)
        redirectShown.text = when {
            typed.isEmpty() -> "http://127.0.0.1:<free port>/callback"
            randomPort -> typed.replace(Regex("^(https?://[^/]+?)(?=/|$)"), "$1:<free port>")
            else -> typed
        }
        redirectCopy.isEnabled = !randomPort
        redirectFix.isVisible = randomPort && loopback
        redirectNote.text = when {
            !loopback -> "Not a loopback address: nothing here listens on it. After login the browser lands on this URL; copy the address from the browser and paste it with \"Paste the redirected URL\" (next to Get token)."
            randomPort -> "A free port is chosen at each login, so the URL differs every time. Most providers (Entra ID, Okta, Auth0, Keycloak, Google) only accept a redirect URL that is registered exactly: press \"Use a fixed port\" and register the URL shown."
            else -> "Register exactly this URL as a redirect URI of the client at the provider. The app listens on it only while a login is waiting."
        }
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

    init {
        fields["redirect_uri"]?.document?.addDocumentListener(object : javax.swing.event.DocumentListener {
            override fun insertUpdate(e: javax.swing.event.DocumentEvent) = refreshRedirect()
            override fun removeUpdate(e: javax.swing.event.DocumentEvent) = refreshRedirect()
            override fun changedUpdate(e: javax.swing.event.DocumentEvent) = Unit
        })
        refreshRedirect()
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
        /** Port of "Use a fixed port"; any free port works, it only has to match what is registered at the provider. */
        const val FIXED_PORT = 8765
        private val GRANT_HINTS = mapOf(
            "authorization_code" to "Opens your browser to log in at the provider, including any second factor, and receives the result on the redirect address below.",
            "client_credentials" to "No user is involved: the app signs in with its own client ID and secret and gets a token for its own access.",
            "password" to "Sends a username and password straight to the token endpoint. Deprecated; use it only for providers that offer nothing else.",
            "device_code" to "Shows a code and a web address. Open the address on any device, enter the code and log in there (second factor included); the app waits for the approval.",
            "refresh_token" to "Exchanges a refresh token you already have for a new access token.",
            "jwt_bearer" to "Exchanges a signed JWT assertion that you supply for an access token (RFC 7523).",
        )
    }
}

/** Fetch / refresh / inspect tokens for a request, with the redacted flow trace (FR-OAUTH-05..06, 11). */
class OAuthTokenPanel(private val controller: AppController, val model: OAuthTabModel) : JPanel(BorderLayout(0, 6)) {
    private val status = JLabel(" ")
    private val summary = JLabel("No token yet.").apply { font = font.deriveFont(Font.BOLD) }
    private val prompt = JTextArea(3, 40).apply { name = "oauth-prompt"; isEditable = false; lineWrap = true; wrapStyleWord = true; isVisible = false }
    /** Type, expiry, scopes, who signed in and what was verified (see [OAuthUiState.details]). */
    private val details = JTextArea().apply { name = "oauth-result"; isEditable = false; isFocusable = false; lineWrap = true; wrapStyleWord = true; isOpaque = false; isVisible = false; border = null; (caret as? javax.swing.text.DefaultCaret)?.updatePolicy = javax.swing.text.DefaultCaret.NEVER_UPDATE }
    private val pasteField = JTextField().apply { name = "oauth-paste-field"; putClientProperty("JTextField.placeholderText", "http://127.0.0.1:8765/callback?code=…&state=…") }
    private val pasteBtn = JButton("Use this URL").apply { name = "oauth-paste-submit" }
    private val pasteRow = JPanel(BorderLayout(6, 0)).apply {
        name = "oauth-paste"; isVisible = false
        add(JLabel("Paste the redirected URL:"), BorderLayout.WEST); add(pasteField, BorderLayout.CENTER); add(pasteBtn, BorderLayout.EAST)
    }
    private val tokens = JTabbedPane()
    private val getBtn = JButton("Get token").apply { name = "oauth-get-token" }
    private val newBtn = JButton("New token").apply { name = "oauth-new-token" }
    private val refreshBtn = JButton("Refresh").apply { name = "oauth-refresh" }
    private val clearBtn = JButton("Clear").apply { name = "oauth-clear" }
    private val cancelBtn = JButton("Cancel").apply { name = "oauth-cancel" }
    private var lastViews: Any? = null
    private var lastTrace: String? = null
    private val trace = Themes.newEditor(EditorSpot.OAUTH_TRACE, readOnly = true)
    /** Trust card when the token or discovery call failed on the server's certificate. */
    val tlsHost = TlsFailureHost(controller)

    init {
        border = BorderFactory.createEmptyBorder(6, 6, 6, 6)
        add(JPanel(BorderLayout()).apply {
            add(JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply { add(getBtn.apply { putClientProperty("JButton.buttonType", "default") }); add(newBtn); add(refreshBtn); add(clearBtn); add(cancelBtn) }, BorderLayout.NORTH)
            add(javax.swing.Box.createVerticalBox().apply {
                listOf<javax.swing.JComponent>(summary, status, details, prompt, pasteRow).forEach { it.alignmentX = Component.LEFT_ALIGNMENT; add(it) }
            }, BorderLayout.CENTER)
        }, BorderLayout.NORTH)
        tokens.preferredSize = Dimension(400, 220)
        add(tokens, BorderLayout.CENTER)
        add(tlsHost, BorderLayout.SOUTH)
        getBtn.addActionListener { model.getToken() }
        newBtn.addActionListener { model.newToken() }
        refreshBtn.addActionListener { model.refresh() }
        clearBtn.addActionListener { model.clear() }
        cancelBtn.addActionListener { model.cancel() }
        val paste = { if (model.pasteRedirect(pasteField.text)) pasteField.text = "" }
        pasteBtn.addActionListener { paste() }
        pasteField.addActionListener { paste() }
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
        pasteRow.isVisible = s.awaitingRedirect && s.status is OAuthStatus.Working
        details.isVisible = s.tokens != null; details.text = s.details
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
                        append("\n" + (v.check?.text?.let { "Signature and claims: $it" } ?: "Signature: not checked."))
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
