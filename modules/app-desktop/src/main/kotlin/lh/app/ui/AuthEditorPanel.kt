package lh.app.ui

import lh.model.AuthSpec
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.FlowLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import javax.swing.Box
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTextField
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

/**
 * Auth type picker with the matching fields (none, basic, bearer, API key, OAuth 2.0). Used by the collection/folder settings
 * editor; the request editor keeps its own copy because it also hosts the token panel bound to the tab (FR-AUTH-01).
 * Programmatic [load] never calls [onChange].
 */
class AuthEditorPanel(inheritLabel: String, private val inheritNote: String, var onChange: (AuthSpec) -> Unit = {}) : JPanel(BorderLayout()) {
    private var updating = false
    private var current: AuthSpec = AuthSpec.Inherit

    private val typeBox = JComboBox(arrayOf(inheritLabel, "No auth", "Basic", "Bearer token", "API key", "OAuth 2.0") + AuthSchemeForms.LABELS)
    private val cards = JPanel(CardLayout())
    private val basicUser = JTextField(); private val basicPass = JTextField()
    private val bearerToken = JTextField()
    private val apiName = JTextField(); private val apiValue = JTextField()
    private val apiLocation = JComboBox(arrayOf("header", "query", "cookie"))
    private val oauthForm = OAuthForm({ current }, { a -> if (!updating) emit(a) })
    /** Digest, AWS Signature, OAuth 1.0, NTLM, Hawk: type indices [EXTRA]..; shared with the request editor. */
    private val schemes = AuthSchemeForms { a -> if (!updating) emit(a) }

    init {
        fun form(vararg rows: Pair<String, java.awt.Component>) = JPanel(GridBagLayout()).apply {
            rows.forEachIndexed { i, (label, c) ->
                add(JLabel(label), GridBagConstraints().apply { gridx = 0; gridy = i; anchor = GridBagConstraints.WEST; insets = Insets(4, 6, 4, 6) })
                add(c, GridBagConstraints().apply { gridx = 1; gridy = i; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL; insets = Insets(4, 6, 4, 6) })
            }
            add(Box.createVerticalGlue(), GridBagConstraints().apply { gridy = rows.size; weighty = 1.0 })
        }
        cards.add(JLabel(inheritNote, JLabel.CENTER), "inherit")
        cards.add(JLabel("No authentication is added.", JLabel.CENTER), "none")
        cards.add(form("Username" to basicUser, "Password" to basicPass), "basic")
        cards.add(form("Token" to bearerToken), "bearer")
        cards.add(form("Key" to apiName, "Value" to apiValue, "Add to" to apiLocation), "apikey")
        cards.add(JScrollPane(oauthForm).apply { border = null }, "oauth2")
        schemes.addCards(cards)
        add(JPanel(FlowLayout(FlowLayout.LEFT)).apply { add(JLabel("Type:")); add(typeBox) }, BorderLayout.NORTH)
        add(cards, BorderLayout.CENTER)

        typeBox.addActionListener { if (!updating) emit(forType(typeBox.selectedIndex)) }
        listOf(basicUser, basicPass, bearerToken, apiName, apiValue).forEach { f ->
            f.document.addDocumentListener(object : DocumentListener {
                override fun insertUpdate(e: DocumentEvent) = push()
                override fun removeUpdate(e: DocumentEvent) = push()
                override fun changedUpdate(e: DocumentEvent) = push()
            })
        }
        apiLocation.addActionListener { push() }
    }

    private fun emit(a: AuthSpec) { current = a; onChange(a) }

    private fun forType(i: Int): AuthSpec = when (i) {
        0 -> AuthSpec.Inherit
        1 -> AuthSpec.NoAuth
        2 -> current as? AuthSpec.Basic ?: AuthSpec.Basic("", "")
        3 -> current as? AuthSpec.Bearer ?: AuthSpec.Bearer("")
        4 -> current as? AuthSpec.ApiKey ?: AuthSpec.ApiKey("", "")
        5 -> current as? AuthSpec.OAuth2 ?: AuthSpec.OAuth2(emptyMap())
        else -> schemes.forIndex(i - EXTRA, current)
    }

    private fun push() {
        if (updating) return
        when (typeBox.selectedIndex) {
            2 -> emit(AuthSpec.Basic(basicUser.text, basicPass.text))
            3 -> emit(AuthSpec.Bearer(bearerToken.text))
            4 -> emit(AuthSpec.ApiKey(apiName.text, apiValue.text, apiLocation.selectedItem as String))
        }
    }

    private fun set(f: JTextField, text: String) { if (f.text != text) f.text = text }

    fun load(auth: AuthSpec) {
        updating = true
        try {
            current = auth
            val i = when (auth) {
                AuthSpec.Inherit -> 0; AuthSpec.NoAuth -> 1; is AuthSpec.Basic -> 2; is AuthSpec.Bearer -> 3; is AuthSpec.ApiKey -> 4; is AuthSpec.OAuth2 -> 5
                else -> EXTRA + schemes.indexOf(auth)
            }
            if (typeBox.selectedIndex != i) typeBox.selectedIndex = i
            (cards.layout as CardLayout).show(cards, (listOf("inherit", "none", "basic", "bearer", "apikey", "oauth2") + AuthSchemeForms.IDS)[i])
            when (auth) {
                is AuthSpec.Basic -> { set(basicUser, auth.username); set(basicPass, auth.password) }
                is AuthSpec.Bearer -> set(bearerToken, auth.token)
                is AuthSpec.ApiKey -> { set(apiName, auth.name); set(apiValue, auth.value); apiLocation.selectedItem = auth.location }
                is AuthSpec.OAuth2 -> oauthForm.load(auth.config)
                else -> schemes.load(auth)
            }
        } finally { updating = false }
    }

    private companion object { const val EXTRA = 6 }
}
