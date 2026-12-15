package lh.app.ui

import kotlinx.coroutines.Job
import lh.app.vm.AppController
import lh.app.vm.KeyValueRows
import lh.app.vm.RequestTabModel
import lh.app.vm.ResponseState
import lh.editor.Completion
import lh.editor.CompletionFilter
import lh.editor.CompletionKind
import lh.editor.HoverInfo
import lh.editor.VariableHook
import lh.editor.VariableState
import lh.model.AuthSpec
import lh.model.Body
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.MultipartPart
import lh.model.Request
import lh.model.Scripts
import lh.vars.VariableContext
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Color
import java.awt.FlowLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JFileChooser
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.JTabbedPane
import javax.swing.JTextField
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

/** Request editor for one tab (FR-HTTP-01..03, FR-JS-09, FR-JS-11). Thin: every edit goes through [RequestTabModel.update]. */
class RequestPanel(
    private val controller: AppController,
    private val tab: RequestTabModel,
    private val onSave: () -> Unit,
) : JPanel(BorderLayout()) {

    private var updating = false
    private var varCtx: VariableContext = VariableContext()
    private var hookSession: lh.app.vm.KeePassSession? = null
    private var hookJob: Job? = null

    private val methodBox = JComboBox(arrayOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS")).apply { isEditable = true; prototypeDisplayValue = "OPTIONS  " }
    private val urlField = JTextField().apply { putClientProperty("JTextField.placeholderText", "Enter URL, e.g. {{baseUrl}}/users/:id") }
    private val sendButton = JButton("Send").apply { putClientProperty("JButton.buttonType", "roundRect"); toolTipText = "Send (Ctrl+Enter)" }
    private val saveButton = JButton("Save").apply { toolTipText = "Save (Ctrl+S)" }
    private val nameField = JTextField().apply { putClientProperty("JTextField.placeholderText", "Request name") }
    private val noticeLabel = JLabel(" ")

    private val queryTable = KeyValueTable(keyHeader = "Query parameter")
    private val pathTable = KeyValueTable(keyHeader = "Path variable (:name)")
    private val headersTable = KeyValueTable(keyHeader = "Header")
    private val inheritedLabel = JLabel(" ")
    private val varsTable = KeyValueTable(keyHeader = "Request variable")
    private val assertions = AssertionTable()

    // body
    private val bodyTypes = arrayOf("None", "JSON", "XML", "Text", "Form URL-encoded", "Multipart", "Binary file")
    private val bodyTypeBox = JComboBox(bodyTypes)
    private val bodyCards = JPanel(CardLayout())
    private val bodyEditor = Themes.newEditor("json")
    private val formTable = KeyValueTable(keyHeader = "Field")
    private val multipartTable = KeyValueTable(keyHeader = "Part", valueHeader = "Value  (prefix @ to attach a file path)")
    private val binaryField = JTextField()

    // auth
    private val authTypes = arrayOf("Inherit from parent", "No auth", "Basic", "Bearer token", "API key", "OAuth 2.0")
    private val authTypeBox = JComboBox(authTypes)
    private val authCards = JPanel(CardLayout())
    private val basicUser = JTextField(); private val basicPass = JTextField()
    private val bearerToken = JTextField()
    private val apiName = JTextField(); private val apiValue = JTextField()
    private val apiLocation = JComboBox(arrayOf("header", "query", "cookie"))
    private val oauthModel = lh.app.vm.OAuthTabModel(controller, tab)
    private val oauthForm = OAuthForm(tab)
    private val oauthTokens = OAuthTokenPanel(controller, oauthModel)
    private val inheritedOauthTokens = OAuthTokenPanel(controller, oauthModel)
    private val inheritNote = JLabel("Uses the auth defined by the folder or collection.", JLabel.CENTER)
    private val inheritCard = JPanel(BorderLayout()).apply {
        add(inheritNote.apply { border = BorderFactory.createEmptyBorder(10, 10, 10, 10) }, BorderLayout.NORTH)
        add(inheritedOauthTokens.apply { isVisible = false }, BorderLayout.CENTER)
    }

    // scripts
    private val preEditor = Themes.newEditor("javascript")
    private val postEditor = Themes.newEditor("javascript")
    private val testsEditor = Themes.newEditor("javascript")

    private val job: Job

    init {
        border = BorderFactory.createEmptyBorder(6, 8, 0, 8)
        add(buildTop(), BorderLayout.NORTH)
        add(buildTabs(), BorderLayout.CENTER)
        wire()
        job = tab.state.collectOnEdt(controller.scope) { render(it.draft) }
        tab.response.collectOnEdt(controller.scope) { r ->
            sendButton.text = if (r is ResponseState.Sending) "Cancel" else "Send"
        }
        // keep variable highlighting in sync with environment switches
        controller.workspace.activeEnvironments.collectOnEdt(controller.scope) { render(tab.draft) }
    }

    fun focusUrl() { urlField.requestFocusInWindow() }

    fun sendOrCancel() { if (tab.sending) tab.cancel().also { tab.setResponse(ResponseState.Idle) } else { commitEdits(); controller.send(tab) } }

    private fun commitEdits() { /* tables and editors push edits on every change; nothing buffered */ }

    // ---- layout ---------------------------------------------------------------------------

    private fun buildTop(): JPanel {
        val p = JPanel(GridBagLayout())
        fun gbc(x: Int, y: Int, w: Double = 0.0, span: Int = 1) = GridBagConstraints().apply {
            gridx = x; gridy = y; weightx = w; gridwidth = span; fill = GridBagConstraints.HORIZONTAL; insets = Insets(2, 2, 2, 2)
        }
        p.add(nameField, gbc(0, 0, 1.0, 4))
        p.add(methodBox, gbc(0, 1))
        p.add(urlField, gbc(1, 1, 1.0))
        p.add(sendButton, gbc(2, 1))
        p.add(saveButton, gbc(3, 1))
        p.add(noticeLabel.apply { foreground = Color(0xcf222e); isVisible = false }, gbc(0, 2, 1.0, 4))
        return p
    }

    private fun buildTabs(): JTabbedPane = JTabbedPane().apply {
        addTab("Params", JSplitPane(JSplitPane.VERTICAL_SPLIT, queryTable, pathTable).apply { resizeWeight = 0.65; border = null })
        addTab("Headers", JPanel(BorderLayout()).apply {
            add(headersTable, BorderLayout.CENTER)
            add(inheritedLabel.apply { border = BorderFactory.createEmptyBorder(4, 6, 4, 6); foreground = Themes.muted() }, BorderLayout.SOUTH)
        })
        addTab("Body", buildBody())
        addTab("Auth", buildAuth())
        addTab("Scripts", JTabbedPane(JTabbedPane.BOTTOM).apply {
            addTab("Pre-request", preEditor); addTab("Post-response", postEditor); addTab("Tests", testsEditor)
        })
        addTab("Assertions", assertions)
        addTab("Variables", varsTable)
    }

    private fun buildBody(): JPanel {
        bodyCards.add(JLabel("This request has no body.", JLabel.CENTER), "none")
        bodyCards.add(bodyEditor, "editor")
        bodyCards.add(formTable, "form")
        bodyCards.add(multipartTable, "multipart")
        bodyCards.add(JPanel(FlowLayout(FlowLayout.LEFT)).apply {
            add(JLabel("File:")); binaryField.columns = 40; add(binaryField)
            add(JButton("Browse…").apply { addActionListener { chooseFile()?.let { binaryField.text = it } } })
        }, "file")
        return JPanel(BorderLayout()).apply {
            add(JPanel(FlowLayout(FlowLayout.LEFT)).apply { add(JLabel("Body type:")); add(bodyTypeBox) }, BorderLayout.NORTH)
            add(bodyCards, BorderLayout.CENTER)
        }
    }

    private fun buildAuth(): JPanel {
        fun form(vararg rows: Pair<String, java.awt.Component>) = JPanel(GridBagLayout()).apply {
            rows.forEachIndexed { i, (label, c) ->
                add(JLabel(label), GridBagConstraints().apply { gridx = 0; gridy = i; anchor = GridBagConstraints.WEST; insets = Insets(4, 6, 4, 6) })
                add(c, GridBagConstraints().apply { gridx = 1; gridy = i; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL; insets = Insets(4, 6, 4, 6) })
            }
            add(Box.createVerticalGlue(), GridBagConstraints().apply { gridy = rows.size; weighty = 1.0 })
        }
        authCards.add(inheritCard, "inherit")
        authCards.add(JLabel("No authentication is added.", JLabel.CENTER), "none")
        authCards.add(form("Username" to basicUser, "Password" to basicPass), "basic")
        authCards.add(form("Token" to bearerToken), "bearer")
        authCards.add(form("Key" to apiName, "Value" to apiValue, "Add to" to apiLocation), "apikey")
        authCards.add(javax.swing.JSplitPane(javax.swing.JSplitPane.HORIZONTAL_SPLIT, JScrollPane(oauthForm).apply { border = null; preferredSize = java.awt.Dimension(460, 300) }, oauthTokens).apply { border = null; resizeWeight = 0.45 }, "oauth2")
        return JPanel(BorderLayout()).apply {
            add(JPanel(FlowLayout(FlowLayout.LEFT)).apply { add(JLabel("Type:")); add(authTypeBox) }, BorderLayout.NORTH)
            add(authCards, BorderLayout.CENTER)
        }
    }

    // ---- editing --------------------------------------------------------------------------

    private fun editHttp(f: (HttpSpec) -> HttpSpec) {
        if (updating) return
        tab.update { r -> r.copy(http = f(r.http ?: HttpSpec(url = ""))) }
    }

    private fun onText(field: JTextField, f: (String) -> Unit) {
        field.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = changed()
            override fun removeUpdate(e: DocumentEvent) = changed()
            override fun changedUpdate(e: DocumentEvent) = changed()
            fun changed() { if (!updating) f(field.text) }
        })
    }

    private fun wire() {
        sendButton.addActionListener { sendOrCancel() }
        saveButton.addActionListener { onSave() }
        onText(nameField) { n -> tab.update { it.copy(name = n) } }
        methodBox.addActionListener { editHttp { it.copy(method = (methodBox.selectedItem as? String ?: "GET").trim().uppercase()) } }
        onText(urlField) { url ->
            editHttp { h ->
                // keep one path-variable row per `:name` in the URL, preserving values already typed
                val names = KeyValueRows.pathParamNames(url)
                val existing = h.pathParams.associateBy { it.key }
                h.copy(url = url, pathParams = names.map { existing[it] ?: KeyValue(it, "") })
            }
        }
        queryTable.onChange = { rows -> editHttp { it.copy(query = rows) } }
        pathTable.onChange = { rows -> editHttp { it.copy(pathParams = rows) } }
        headersTable.onChange = { rows -> editHttp { it.copy(headers = rows) } }
        varsTable.onChange = { rows -> if (!updating) tab.update { it.copy(vars = rows) } }
        assertions.onChange = { rows -> if (!updating) tab.update { it.copy(assertions = rows) } }

        bodyTypeBox.addActionListener { if (!updating) editHttp { it.copy(body = bodyForType(bodyTypeBox.selectedIndex, it.body)) } }
        bodyEditor.onTextChanged = { text -> editHttp { h -> (h.body as? Body.Text)?.let { h.copy(body = it.copy(content = text)) } ?: h } }
        formTable.onChange = { rows -> editHttp { it.copy(body = Body.Form(rows)) } }
        multipartTable.onChange = { rows ->
            editHttp { it.copy(body = Body.Multipart(rows.map { r ->
                if (r.value.startsWith("@")) MultipartPart(r.key, filePath = r.value.drop(1), enabled = r.enabled) else MultipartPart(r.key, value = r.value, enabled = r.enabled)
            })) }
        }
        onText(binaryField) { p -> editHttp { it.copy(body = Body.File(p)) } }

        authTypeBox.addActionListener { if (!updating) tab.update { it.copy(auth = authForType(authTypeBox.selectedIndex, it.auth)) } }
        onText(basicUser) { pushAuth() }; onText(basicPass) { pushAuth() }; onText(bearerToken) { pushAuth() }
        onText(apiName) { pushAuth() }; onText(apiValue) { pushAuth() }
        apiLocation.addActionListener { pushAuth() }

        preEditor.onTextChanged = { t -> pushScripts { it.copy(pre = t.ifBlank { null }) } }
        postEditor.onTextChanged = { t -> pushScripts { it.copy(post = t.ifBlank { null }) } }
        testsEditor.onTextChanged = { t -> pushScripts { it.copy(tests = t.ifBlank { null }) } }

        installHook()
        val api = scriptCompletions
        listOf(preEditor, postEditor, testsEditor).forEach { it.onCompletionRequested = { req -> CompletionFilter.filter(api, req.prefix) } }
    }


    /** Gutter markers for `{{kp:…}}` references: warning while the database is locked or unbound, error when the reference matches nothing. */
    private fun updateKpDiagnostics() {
        val s = hookSession
        listOf(bodyEditor, preEditor, postEditor, testsEditor).forEach { ed ->
            val text = ed.getText()
            val diags = if (!text.contains("kp:", ignoreCase = true)) emptyList() else text.lines().flatMapIndexed { i, line ->
                KP_REF.findAll(line).mapNotNull { m ->
                    val ref = m.groupValues[1]
                    when {
                        s == null -> lh.editor.Diagnostic(lh.editor.DiagnosticSeverity.Warning, "No KeePass database is bound to this workspace: $ref", i + 1, m.range.first, "KeePass")
                        else -> when (s.refState(ref)) {
                            lh.app.vm.RefState.RESOLVED -> null
                            lh.app.vm.RefState.LOCKED -> lh.editor.Diagnostic(lh.editor.DiagnosticSeverity.Warning, "KeePass is locked: $ref resolves after you unlock it", i + 1, m.range.first, "KeePass")
                            lh.app.vm.RefState.MISSING -> lh.editor.Diagnostic(lh.editor.DiagnosticSeverity.Error, "Not found in ${s.database.fileName}: $ref", i + 1, m.range.first, "KeePass")
                        }
                    }
                }.toList()
            }
            ed.setDiagnostics(diags)
        }
    }


    /** Follows the workspace's KeePass session (it can be bound or changed while the tab is open). */
    private fun syncHookSession() {
        val s = controller.secrets.session(tab.collectionRoot)
        if (s === hookSession) return
        hookSession = s
        hookJob?.cancel()
        hookJob = s?.version?.collectOnEdt(controller.scope) { installHook() }
        installHook()
    }

    /** (Re)installs `{{variable}}` highlighting and hover; `{{kp:…}}` shows resolved / locked / missing, never the value. */
    private fun installHook() {
        val session = hookSession
        val hook = VariableHook(resolver = { name ->
            if (name.startsWith("kp:", ignoreCase = true)) when (session?.refState(name)) {
                lh.app.vm.RefState.RESOLVED -> VariableState.Resolved
                lh.app.vm.RefState.LOCKED -> VariableState.Unknown
                else -> VariableState.Unresolved
            } else if (varCtx.lookup(name) != null) VariableState.Resolved else VariableState.Unresolved
        })
        val hover: (lh.editor.HoverRequest) -> HoverInfo? = { r ->
            if (!r.isVariable) null
            else if (r.symbol.startsWith("kp:", ignoreCase = true)) {
                val ref = r.symbol.substringAfter(':')
                when (session?.refState(r.symbol)) {
                    null -> HoverInfo(r.symbol, "No KeePass database is bound to this workspace.\nOpen the KeePass view to choose one.")
                    lh.app.vm.RefState.RESOLVED -> HoverInfo(r.symbol, "••••••••  (value hidden)\nKeePass: $ref")
                    lh.app.vm.RefState.LOCKED -> HoverInfo(r.symbol, "KeePass database is locked.\nIt asks for the password when the request is sent.")
                    lh.app.vm.RefState.MISSING -> HoverInfo(r.symbol, "Not found in ${session.database.fileName}\n(missing entry or field, or ambiguous: use uuid:<uuid>)")
                }
            } else varCtx.lookup(r.symbol)?.let { v ->
                HoverInfo(r.symbol, (if (v.secret) "••••••••" else v.value) + "\nscope: ${v.scope.label}")
            } ?: HoverInfo(r.symbol, "Unresolved variable")
        }
        listOf(bodyEditor, preEditor, postEditor, testsEditor).forEach { it.setVariableHook(hook); it.onHoverInfoRequested = hover }
        updateKpDiagnostics()
    }

    private fun pushScripts(f: (Scripts) -> Scripts) { if (!updating) tab.update { it.copy(scripts = f(it.scripts)) } }

    private fun pushAuth() {
        if (updating) return
        val a: AuthSpec = when (authTypeBox.selectedIndex) {
            2 -> AuthSpec.Basic(basicUser.text, basicPass.text)
            3 -> AuthSpec.Bearer(bearerToken.text)
            4 -> AuthSpec.ApiKey(apiName.text, apiValue.text, apiLocation.selectedItem as String)
            else -> return
        }
        tab.update { it.copy(auth = a) }
    }

    private fun bodyForType(index: Int, old: Body): Body {
        val text = (old as? Body.Text)?.content.orEmpty()
        return when (index) {
            0 -> Body.None
            1 -> Body.Text("application/json", text)
            2 -> Body.Text("application/xml", text)
            3 -> Body.Text("text/plain", text)
            4 -> old as? Body.Form ?: Body.Form(emptyList())
            5 -> old as? Body.Multipart ?: Body.Multipart(emptyList())
            else -> old as? Body.File ?: Body.File("")
        }
    }

    private fun authForType(index: Int, old: AuthSpec): AuthSpec = when (index) {
        0 -> AuthSpec.Inherit
        1 -> AuthSpec.NoAuth
        2 -> old as? AuthSpec.Basic ?: AuthSpec.Basic("", "")
        3 -> old as? AuthSpec.Bearer ?: AuthSpec.Bearer("")
        4 -> old as? AuthSpec.ApiKey ?: AuthSpec.ApiKey("", "")
        else -> old as? AuthSpec.OAuth2 ?: AuthSpec.OAuth2(emptyMap())
    }

    // ---- rendering ------------------------------------------------------------------------

    private fun setIfChanged(f: JTextField, text: String) { if (f.text != text) f.text = text }

    private fun render(r: Request) {
        updating = true
        try {
            val http = r.http ?: HttpSpec(url = "")
            setIfChanged(nameField, r.name)
            if (methodBox.selectedItem != http.method) methodBox.selectedItem = http.method
            setIfChanged(urlField, http.url)
            queryTable.setRows(http.query)
            // one row per `:name` in the URL, even for requests loaded from disk or imported without path-variable values
            val existingParams = http.pathParams.associateBy { it.key }
            pathTable.setRows(KeyValueRows.pathParamNames(http.url).map { existingParams[it] ?: KeyValue(it, "") })
            headersTable.setRows(http.headers)
            varsTable.setRows(r.vars)
            assertions.setRows(r.assertions)

            val body = http.body
            val bodyIndex = when (body) {
                Body.None -> 0
                is Body.Text -> if ("json" in body.contentType.lowercase()) 1 else if ("xml" in body.contentType.lowercase()) 2 else 3
                is Body.Form -> 4
                is Body.Multipart -> 5
                is Body.File -> 6
            }
            if (bodyTypeBox.selectedIndex != bodyIndex) bodyTypeBox.selectedIndex = bodyIndex
            (bodyCards.layout as CardLayout).show(bodyCards, when (body) {
                Body.None -> "none"; is Body.Text -> "editor"; is Body.Form -> "form"; is Body.Multipart -> "multipart"; is Body.File -> "file"
            })
            when (body) {
                is Body.Text -> {
                    bodyEditor.setLanguage(when (bodyIndex) { 1 -> "json"; 2 -> "xml"; else -> "plain" })
                    if (bodyEditor.getText() != body.content) bodyEditor.setText(body.content)
                }
                is Body.Form -> formTable.setRows(body.fields)
                is Body.Multipart -> multipartTable.setRows(body.parts.map { KeyValue(it.name, if (it.filePath != null) "@" + it.filePath else it.value.orEmpty(), it.enabled) })
                is Body.File -> setIfChanged(binaryField, body.path)
                Body.None -> Unit
            }

            val auth = r.auth
            val authIndex = when (auth) {
                AuthSpec.Inherit -> 0; AuthSpec.NoAuth -> 1; is AuthSpec.Basic -> 2; is AuthSpec.Bearer -> 3; is AuthSpec.ApiKey -> 4; is AuthSpec.OAuth2 -> 5
            }
            if (authTypeBox.selectedIndex != authIndex) authTypeBox.selectedIndex = authIndex
            (authCards.layout as CardLayout).show(authCards, listOf("inherit", "none", "basic", "bearer", "apikey", "oauth2")[authIndex])
            when (auth) {
                is AuthSpec.Basic -> { setIfChanged(basicUser, auth.username); setIfChanged(basicPass, auth.password) }
                is AuthSpec.Bearer -> setIfChanged(bearerToken, auth.token)
                is AuthSpec.ApiKey -> { setIfChanged(apiName, auth.name); setIfChanged(apiValue, auth.value); apiLocation.selectedItem = auth.location }
                is AuthSpec.OAuth2 -> oauthForm.load(auth.config)
                else -> Unit
            }

            if (preEditor.getText() != r.scripts.pre.orEmpty()) preEditor.setText(r.scripts.pre.orEmpty())
            if (postEditor.getText() != r.scripts.post.orEmpty()) postEditor.setText(r.scripts.post.orEmpty())
            if (testsEditor.getText() != r.scripts.tests.orEmpty()) testsEditor.setText(r.scripts.tests.orEmpty())

            refreshContext()
        } finally { updating = false }
    }

    /** Variable context, inherited headers and unresolved-variable notice for the current draft. */
    private fun refreshContext() {
        val eff = controller.effective(tab)
        varCtx = eff.variableContext(controller.activeEnvironment(tab))
        syncHookSession()
        updateKpDiagnostics()
        val inheritsOauth = eff.auth is AuthSpec.OAuth2 && tab.draft.auth is AuthSpec.Inherit
        inheritedOauthTokens.isVisible = inheritsOauth
        inheritNote.text = if (inheritsOauth) "Inherited: OAuth 2.0 from ${eff.authOrigin}. Tokens are shared with the folder/collection." else "Uses the auth defined by the folder or collection."
        val inherited = eff.inheritedHeaders
        inheritedLabel.text = if (inherited.isEmpty()) " " else "Inherited: " + inherited.joinToString("   ") { "${it.key}: ${it.value}" }
        val prepared = runCatching { controller.prepare(tab) }.getOrNull()
        val notes = buildList {
            prepared?.unresolved?.takeIf { it.isNotEmpty() }?.let { add("Unresolved variables: " + it.joinToString(", ")) }
            prepared?.warnings?.let { addAll(it) }
        }
        noticeLabel.text = if (notes.isEmpty()) " " else notes.joinToString("   ")
        noticeLabel.isVisible = notes.isNotEmpty()
        listOf(bodyEditor, preEditor, postEditor, testsEditor).forEach { it.repaint() }
    }

    private fun chooseFile(): String? {
        val fc = JFileChooser()
        return if (fc.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) fc.selectedFile.absolutePath else null
    }

    companion object {
        private val KP_REF = Regex("""\{\{\s*(kp:[^{}\r\n]+?)\s*}}""", RegexOption.IGNORE_CASE)
        private fun f(label: String, detail: String, kind: CompletionKind = CompletionKind.Function) = Completion(label, kind = kind, detail = detail)
        val scriptCompletions: List<Completion> = listOf(
            f("lh.variables.get", "get a variable"), f("lh.variables.set", "set a variable"),
            f("lh.environment.get", "get an environment variable"), f("lh.environment.set", "set an environment variable"),
            f("lh.collectionVariables.get", "collection variable"), f("lh.globals.get", "global variable"),
            f("lh.request.url", "request URL", CompletionKind.Property), f("lh.request.headers", "request headers", CompletionKind.Property),
            f("lh.response.code", "status code", CompletionKind.Property), f("lh.response.json()", "parsed JSON body"), f("lh.response.text()", "body as text"),
            f("lh.test", "define a test: lh.test(name, fn)"), f("lh.expect", "assertion: lh.expect(value).to.equal(x)"),
            f("lh.sendRequest", "send another request"), f("lh.setNextRequest", "runner flow control"),
            f("pm.environment.get", "Postman-compatible"), f("pm.environment.set", "Postman-compatible"),
            f("pm.variables.get", "Postman-compatible"), f("pm.response.json()", "Postman-compatible"),
            f("pm.test", "Postman-compatible"), f("pm.expect", "Postman-compatible"),
            f("bru.getEnvVar", "Bruno-compatible"), f("bru.setVar", "Bruno-compatible"), f("res.getBody()", "Bruno-compatible"),
            f("console.log", "write to the console"),
        )
    }
}
