package lh.app.ui

import lh.model.AuthSpec
import java.awt.Component
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import javax.swing.Box
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.text.JTextComponent

/**
 * Editors for Digest, AWS Signature v4, OAuth 1.0a, NTLM and Hawk (FR-AUTH-02). One instance serves one auth editor: the
 * request editor and the collection/folder settings editor both append [LABELS] to their type picker and [addCards] to their
 * card panel, so the schemes look and behave the same at every level. Every value accepts `{{variables}}`.
 */
class AuthSchemeForms(private val onEdit: (AuthSpec) -> Unit) {
    private var loading = false
    private val getTokenButton = javax.swing.JButton("Get access token").apply { name = "auth.oauth1.getToken"; isEnabled = false; toolTipText = "Runs the request token / authorize / access token steps in the system browser" }
    private val getTokenStatus = JLabel(" ").apply { name = "auth.oauth1.status" }
    /**
     * Runs the OAuth 1.0 three-legged flow for the current (not yet interpolated) settings and reports progress through the
     * callback. Set by hosts that can reach the token store (the request editor); the button stays disabled while it is null.
     */
    var onGetToken: ((AuthSpec.OAuth1, (String) -> Unit) -> Unit)? = null
        set(v) { field = v; getTokenButton.isEnabled = v != null }
    private var current: AuthSpec.OAuth1? = null
    private val forms = LinkedHashMap<String, Form>()

    private sealed interface Field { val key: String; val label: String }
    private class Text(override val key: String, override val label: String, val tip: String? = null) : Field
    private class Multi(override val key: String, override val label: String, val tip: String? = null) : Field
    private class Choice(override val key: String, override val label: String, val options: List<String>) : Field
    private class Check(override val key: String, override val label: String) : Field

    private inner class Form(val fields: List<Field>, val note: String, val build: (Map<String, String>) -> AuthSpec, val read: (AuthSpec) -> Map<String, String>?, val extraRow: Component? = null) {
        val widgets = LinkedHashMap<String, Component>()
        val panel = JPanel(GridBagLayout())

        init {
            val listener = object : DocumentListener {
                override fun insertUpdate(e: DocumentEvent) = push()
                override fun removeUpdate(e: DocumentEvent) = push()
                override fun changedUpdate(e: DocumentEvent) = push()
            }
            fields.forEachIndexed { i, f ->
                val w: Component = when (f) {
                    is Text -> JTextField().apply { toolTipText = f.tip; document.addDocumentListener(listener) }
                    is Multi -> JTextArea(4, 30).apply { toolTipText = f.tip; lineWrap = false; document.addDocumentListener(listener) }
                    is Choice -> JComboBox(f.options.toTypedArray()).apply { addActionListener { push() } }
                    is Check -> JCheckBox().apply { addActionListener { push() } }
                }
                w.name = "auth.${f.key}"
                widgets[f.key] = w
                panel.add(JLabel(f.label), GridBagConstraints().apply { gridx = 0; gridy = i; anchor = GridBagConstraints.NORTHWEST; insets = Insets(4, 6, 4, 6) })
                panel.add(if (w is JTextArea) JScrollPane(w) else w, GridBagConstraints().apply {
                    gridx = 1; gridy = i; weightx = 1.0; fill = if (w is JCheckBox) GridBagConstraints.NONE else GridBagConstraints.HORIZONTAL
                    anchor = GridBagConstraints.WEST; insets = Insets(4, 6, 4, 6)
                })
            }
            val extra = if (extraRow != null) 1 else 0
            extraRow?.let { panel.add(it, GridBagConstraints().apply { gridx = 0; gridy = fields.size; gridwidth = 2; anchor = GridBagConstraints.WEST; insets = Insets(6, 6, 2, 6) }) }
            panel.add(JLabel("<html><i>$note</i></html>"), GridBagConstraints().apply {
                gridx = 0; gridy = fields.size + extra; gridwidth = 2; anchor = GridBagConstraints.WEST; fill = GridBagConstraints.HORIZONTAL; insets = Insets(8, 6, 4, 6)
            })
            panel.add(Box.createVerticalGlue(), GridBagConstraints().apply { gridy = fields.size + extra + 1; weighty = 1.0 })
        }

        fun values(): Map<String, String> = fields.associate { f ->
            f.key to when (val w = widgets.getValue(f.key)) {
                is JTextComponent -> w.text
                is JComboBox<*> -> w.selectedItem as String
                is JCheckBox -> w.isSelected.toString()
                else -> ""
            }
        }

        fun push() { if (!loading) onEdit(build(values())) }

        fun load(v: Map<String, String>) = fields.forEach { f ->
            val value = v[f.key].orEmpty()
            when (val w = widgets.getValue(f.key)) {
                is JTextComponent -> if (w.text != value) w.text = value
                is JComboBox<*> -> {
                    // keep values written by hand or imported that are not in the list (e.g. a `{{variable}}`)
                    @Suppress("UNCHECKED_CAST") val box = w as JComboBox<String>
                    if ((0 until box.itemCount).none { box.getItemAt(it) == value } && value.isNotEmpty()) box.addItem(value)
                    if (box.selectedItem != value && value.isNotEmpty()) box.selectedItem = value
                }
                is JCheckBox -> w.isSelected = value == "true"
                else -> {}
            }
        }
    }

    init {
        fun g(m: Map<String, String>, k: String) = m[k].orEmpty()
        forms["digest"] = Form(
            listOf(Text("username", "Username"), Text("password", "Password")),
            "The server's 401 challenge is answered automatically (MD5 and SHA-256, qop auth and auth-int); the nonce is reused for later requests of a run.",
            { AuthSpec.Digest(g(it, "username"), g(it, "password")) },
            { (it as? AuthSpec.Digest)?.let { a -> mapOf("username" to a.username, "password" to a.password) } },
        )
        forms["awsv4"] = Form(
            listOf(
                Text("accessKey", "Access key"), Text("secretKey", "Secret key"), Text("sessionToken", "Session token", "Only for temporary credentials"),
                Text("region", "Region"), Text("service", "Service", "e.g. s3, execute-api; guessed from *.amazonaws.com hosts when empty"),
                Choice("placement", "Add to", listOf("header", "query")), Text("expiresSeconds", "Expires (s)", "Lifetime of a presigned URL (query placement)"),
                Check("unsignedPayload", "Unsigned payload"),
                Choice("algorithm", "Algorithm", listOf("AWS4-HMAC-SHA256", "AWS4-ECDSA-P256-SHA256")),
                Text("regionSet", "Region set", "SigV4A only: comma separated regions or *, sent as X-Amz-Region-Set"),
                Check("signAllHeaders", "Sign all headers"),
            ),
            "Signature Version 4. “query” produces a presigned URL. AWS4-ECDSA-P256-SHA256 is SigV4A (multi-region).",
            {
                AuthSpec.AwsV4(g(it, "accessKey"), g(it, "secretKey"), g(it, "sessionToken"), g(it, "region"), g(it, "service"), g(it, "placement").ifEmpty { "header" },
                    g(it, "expiresSeconds").trim().toIntOrNull() ?: 900, g(it, "unsignedPayload") == "true",
                    g(it, "algorithm").ifEmpty { "AWS4-HMAC-SHA256" }, g(it, "regionSet"), g(it, "signAllHeaders") == "true")
            },
            {
                (it as? AuthSpec.AwsV4)?.let { a ->
                    mapOf("accessKey" to a.accessKey, "secretKey" to a.secretKey, "sessionToken" to a.sessionToken, "region" to a.region, "service" to a.service,
                        "placement" to a.placement, "expiresSeconds" to a.expiresSeconds.toString(), "unsignedPayload" to a.unsignedPayload.toString(),
                        "algorithm" to a.algorithm, "regionSet" to a.regionSet, "signAllHeaders" to a.signAllHeaders.toString())
                }
            },
        )
        forms["oauth1"] = Form(
            listOf(
                Choice("signatureMethod", "Signature method", listOf("HMAC-SHA1", "HMAC-SHA256", "RSA-SHA1", "PLAINTEXT")),
                Text("consumerKey", "Consumer key"), Text("consumerSecret", "Consumer secret"), Text("token", "Token"), Text("tokenSecret", "Token secret"),
                Multi("privateKey", "Private key", "RSA-SHA1 only: PKCS#8 PEM (-----BEGIN PRIVATE KEY-----)"),
                Choice("placement", "Add to", listOf("header", "query", "body")),
                Text("realm", "Realm"), Text("callback", "Callback URL"), Text("verifier", "Verifier"),
                Text("timestamp", "Timestamp", "Generated when empty"), Text("nonce", "Nonce", "Generated when empty"), Text("version", "Version"),
                Check("includeBodyHash", "Include body hash"),
                Text("requestTokenUrl", "Request token URL", "Three-legged flow: leave Token empty and press Get access token"),
                Text("authorizeUrl", "Authorize URL"), Text("accessTokenUrl", "Access token URL"),
            ),
            "RFC 5849. “body” needs a form-urlencoded body. With the three URLs set and Token empty, the stored access token is used; Callback `oob` pastes the verifier.",
            {
                AuthSpec.OAuth1(g(it, "consumerKey"), g(it, "consumerSecret"), g(it, "token"), g(it, "tokenSecret"), g(it, "signatureMethod").ifEmpty { "HMAC-SHA1" },
                    g(it, "privateKey"), g(it, "placement").ifEmpty { "header" }, g(it, "realm"), g(it, "callback"), g(it, "verifier"), g(it, "timestamp"), g(it, "nonce"),
                    g(it, "version"), g(it, "includeBodyHash") == "true", g(it, "requestTokenUrl"), g(it, "authorizeUrl"), g(it, "accessTokenUrl"))
                    .also { a -> current = a }
            },
            {
                (it as? AuthSpec.OAuth1)?.let { a ->
                    mapOf("consumerKey" to a.consumerKey, "consumerSecret" to a.consumerSecret, "token" to a.token, "tokenSecret" to a.tokenSecret,
                        "signatureMethod" to a.signatureMethod, "privateKey" to a.privateKey, "placement" to a.placement, "realm" to a.realm, "callback" to a.callback,
                        "verifier" to a.verifier, "timestamp" to a.timestamp, "nonce" to a.nonce, "version" to a.version, "includeBodyHash" to a.includeBodyHash.toString(),
                        "requestTokenUrl" to a.requestTokenUrl, "authorizeUrl" to a.authorizeUrl, "accessTokenUrl" to a.accessTokenUrl)
                        .also { current = a }
                }
            },
            extraRow = JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 0, 0)).apply { add(getTokenButton); add(Box.createHorizontalStrut(8)); add(getTokenStatus) },
        )
        getTokenButton.addActionListener {
            val spec = current ?: return@addActionListener
            getTokenStatus.text = "Starting…"
            onGetToken?.invoke(spec) { msg -> javax.swing.SwingUtilities.invokeLater { getTokenStatus.text = msg } }
        }
        // EdgeGrid and ASAP
        forms["edgegrid"] = Form(
            listOf(
                Text("clientToken", "Client token"), Text("clientSecret", "Client secret"), Text("accessToken", "Access token"),
                Text("headersToSign", "Headers to sign", "Comma separated header names"), Text("maxBody", "Max body (bytes)", "Default 131072"),
                Text("timestamp", "Timestamp", "Generated when empty"), Text("nonce", "Nonce", "Generated when empty"),
            ),
            "Akamai EdgeGrid (EG1-HMAC-SHA256). The request's own host and path are signed.",
            { AuthSpec.EdgeGrid(g(it, "clientToken"), g(it, "clientSecret"), g(it, "accessToken"), g(it, "headersToSign"), g(it, "maxBody").trim().toIntOrNull() ?: 131072, g(it, "timestamp"), g(it, "nonce")) },
            { (it as? AuthSpec.EdgeGrid)?.let { a -> mapOf("clientToken" to a.clientToken, "clientSecret" to a.clientSecret, "accessToken" to a.accessToken, "headersToSign" to a.headersToSign,
                "maxBody" to a.maxBody.toString(), "timestamp" to a.timestamp, "nonce" to a.nonce) } },
        )
        forms["asap"] = Form(
            listOf(
                Text("issuer", "Issuer"), Text("audience", "Audience"), Text("keyId", "Key id (kid)"), Text("subject", "Subject", "Defaults to the issuer"),
                Choice("algorithm", "Algorithm", listOf("RS256", "ES256", "PS256", "RS384", "RS512", "ES384", "ES512", "PS384", "PS512")),
                Multi("privateKey", "Private key", "PKCS#8 PEM or private JWK"), Text("lifetimeSeconds", "Lifetime (s)"),
            ),
            "Atlassian ASAP: a signed JWT sent as a bearer token.",
            { AuthSpec.Asap(g(it, "issuer"), g(it, "audience"), g(it, "keyId"), g(it, "privateKey"), g(it, "algorithm").ifEmpty { "RS256" }, g(it, "subject"), g(it, "lifetimeSeconds").trim().toIntOrNull() ?: 3600) },
            { (it as? AuthSpec.Asap)?.let { a -> mapOf("issuer" to a.issuer, "audience" to a.audience, "keyId" to a.keyId, "subject" to a.subject, "algorithm" to a.algorithm,
                "privateKey" to a.privateKey, "lifetimeSeconds" to a.lifetimeSeconds.toString()) } },
        )
        forms["ntlm"] = Form(
            listOf(Text("username", "Username", "user, DOMAIN\\user"), Text("password", "Password"), Text("domain", "Domain"), Text("workstation", "Workstation")),
            "NTLMv2. The handshake runs on one kept-alive connection when the request is sent (HTTP requests only).",
            { AuthSpec.Ntlm(g(it, "username"), g(it, "password"), g(it, "domain"), g(it, "workstation")) },
            { (it as? AuthSpec.Ntlm)?.let { a -> mapOf("username" to a.username, "password" to a.password, "domain" to a.domain, "workstation" to a.workstation) } },
        )
        forms["hawk"] = Form(
            listOf(
                Text("id", "Hawk auth ID"), Text("key", "Hawk auth key"), Choice("algorithm", "Algorithm", listOf("sha256", "sha1")),
                Text("ext", "Extra data (ext)"), Text("app", "App ID"), Text("dlg", "Delegated by (dlg)"),
                Text("nonce", "Nonce", "Generated when empty"), Text("timestamp", "Timestamp", "Generated when empty"), Check("includePayloadHash", "Include payload hash"),
            ),
            "Hawk header authentication.",
            {
                AuthSpec.Hawk(g(it, "id"), g(it, "key"), g(it, "algorithm").ifEmpty { "sha256" }, g(it, "ext"), g(it, "app"), g(it, "dlg"), g(it, "nonce"), g(it, "timestamp"),
                    g(it, "includePayloadHash") == "true")
            },
            {
                (it as? AuthSpec.Hawk)?.let { a ->
                    mapOf("id" to a.id, "key" to a.key, "algorithm" to a.algorithm, "ext" to a.ext, "app" to a.app, "dlg" to a.dlg, "nonce" to a.nonce,
                        "timestamp" to a.timestamp, "includePayloadHash" to a.includePayloadHash.toString())
                }
            },
        )
    }

    /** Registers one card per scheme under its id ([IDS]). */
    fun addCards(cards: JPanel) = forms.forEach { (id, f) -> cards.add(JScrollPane(f.panel).apply { border = null }, id) }

    /** Position of [auth] in [IDS], or -1 when it is not one of these schemes. */
    fun indexOf(auth: AuthSpec): Int = when (auth) {
        is AuthSpec.Digest -> 0; is AuthSpec.AwsV4 -> 1; is AuthSpec.OAuth1 -> 2; is AuthSpec.Ntlm -> 3; is AuthSpec.Hawk -> 4
        is AuthSpec.EdgeGrid -> 5; is AuthSpec.Asap -> 6
        else -> -1
    }

    /** The value to switch to when the user picks scheme [index]: [old] when it already is that scheme, else an empty one. */
    fun forIndex(index: Int, old: AuthSpec): AuthSpec = (if (indexOf(old) == index) old else when (index) {
        0 -> AuthSpec.Digest("", "")
        1 -> AuthSpec.AwsV4("", "")
        2 -> AuthSpec.OAuth1("")
        3 -> AuthSpec.Ntlm("", "")
        5 -> AuthSpec.EdgeGrid("", "", "")
        6 -> AuthSpec.Asap("", "", "", "")
        else -> AuthSpec.Hawk("", "")
    }).also { load(it) } // the form shows the defaults (region, version, ...) it will write back

    /** Shows [auth] in its form without firing [onEdit]; returns false when [auth] is not one of these schemes. */
    fun load(auth: AuthSpec): Boolean {
        val i = indexOf(auth)
        if (i < 0) return false
        loading = true
        try { forms.getValue(IDS[i]).let { f -> f.load(f.read(auth).orEmpty()) } } finally { loading = false }
        return true
    }

    /** For tests and accessibility tooling: the widget editing [field] of scheme [id]. */
    fun widget(id: String, field: String): Component? = forms[id]?.widgets?.get(field)

    companion object {
        val IDS = listOf("digest", "awsv4", "oauth1", "ntlm", "hawk", "edgegrid", "asap")
        val LABELS = listOf("Digest", "AWS Signature", "OAuth 1.0", "NTLM", "Hawk", "Akamai EdgeGrid", "Atlassian ASAP")
    }
}
