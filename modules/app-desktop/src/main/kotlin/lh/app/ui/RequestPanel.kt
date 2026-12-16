package lh.app.ui

import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import lh.app.vm.AppController
import lh.app.vm.HeaderOverrides
import lh.app.vm.InheritedView
import lh.app.vm.InheritedViews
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
import javax.swing.JCheckBox
import javax.swing.JComboBox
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
    private var varCtx: lh.vars.ResolvedVariables = VariableContext().freeze()
    private var hookSession: lh.app.vm.KeePassSession? = null
    private var hookJob: Job? = null

    private val methodBox = JComboBox(arrayOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS")).apply { isEditable = true; prototypeDisplayValue = "OPTIONS  " }
    private val urlField = JTextField().apply { putClientProperty("JTextField.placeholderText", "Enter URL, e.g. {{baseUrl}}/users/:id") }
    private val sendButton = JButton("Send").apply { putClientProperty("JButton.buttonType", "roundRect"); toolTipText = "Send (Ctrl+Enter)" }
    private val saveButton = JButton("Save").apply { toolTipText = "Save (Ctrl+S)" }
    private val nameField = JTextField().apply { putClientProperty("JTextField.placeholderText", "Request name") }
    private val noticeLabel = JLabel(" ")
    /** The URL actually called when the typed one is relative (collection base URL and folder fragments applied). */
    private val fullUrlLabel = JLabel(" ").apply { name = "request-full-url" }

    private val queryTable = KeyValueTable(keyHeader = "Query parameter")
    private val pathTable = KeyValueTable(keyHeader = "Path variable (:name)")
    private val headersTable = KeyValueEditor(lh.app.vm.KvKind.HEADERS, keyHeader = "Header")
    private val inheritedHeaders = InheritedHeadersPanel(
        onOverride = { h -> editHttp { it.copy(headers = HeaderOverrides.override(it.headers, h.header.key, h.header.value)) } },
        onDisable = { h -> editHttp { it.copy(headers = HeaderOverrides.disable(it.headers, h.header.key)) } },
        onRestore = { h -> editHttp { it.copy(headers = HeaderOverrides.restore(it.headers, h.header.key)) } },
    )
    private val varsTable = KeyValueEditor(lh.app.vm.KvKind.VARIABLES, keyHeader = "Request variable")
    private val inheritedQuery = InheritedHeadersPanel(
        noun = "query parameter",
        onOverride = { h -> editHttp { it.copy(query = HeaderOverrides.override(it.query, h.header.key, h.header.value, ignoreCase = false)) } },
        onDisable = { h -> editHttp { it.copy(query = HeaderOverrides.disable(it.query, h.header.key, ignoreCase = false)) } },
        onRestore = { h -> editHttp { it.copy(query = HeaderOverrides.restore(it.query, h.header.key, ignoreCase = false)) } },
    )
    private val inheritedVars = InheritedVarsPanel()
    private val inheritedScripts = InheritedScriptsPanel()
    private val scriptTabs = JTabbedPane(JTabbedPane.BOTTOM)
    private val assertions = AssertionTable()

    // body
    private val bodyPanel = BodyEditorPanel()
    private val bodyEditor get() = bodyPanel.editor
    private val inheritBodyCheck = JCheckBox("Inherit from folder/collection").apply { toolTipText = "When this request has no body of its own, send the default body of its folder or collection" }

    // auth
    private val authTypes = arrayOf("Inherit from parent", "No auth", "Basic", "Bearer token", "API key", "OAuth 2.0") + AuthSchemeForms.LABELS
    private val authTypeBox = JComboBox(authTypes)
    private val authCards = JPanel(CardLayout())
    /** Digest, AWS Signature, OAuth 1.0, NTLM, Hawk (type indices 6..): the same forms as the collection/folder settings editor. */
    private val authSchemes = AuthSchemeForms { a -> if (!updating) tab.update { it.copy(auth = a) } }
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
    private val preEditor = Themes.newEditor(EditorSpot.REQUEST_PRE_SCRIPT)
    private val postEditor = Themes.newEditor(EditorSpot.REQUEST_POST_SCRIPT)
    private val testsEditor = Themes.newEditor(EditorSpot.REQUEST_TESTS)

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
        controller.variablesVersion.collectOnEdt(controller.scope) { render(tab.draft); VariableUi.refreshAll() }
        // collection/folder settings saved elsewhere change what this request inherits
        controller.workspace.collections.collectOnEdt(controller.scope) { render(tab.draft) }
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
        p.add(fullUrlLabel.apply { foreground = Themes.muted(); isVisible = false }, gbc(0, 3, 1.0, 4))
        return p
    }

    private fun buildTabs(): JTabbedPane = JTabbedPane().apply {
        addTab("Params", JSplitPane(JSplitPane.VERTICAL_SPLIT,
            JSplitPane(JSplitPane.VERTICAL_SPLIT, queryTable, pathTable).apply { resizeWeight = 0.65; border = null }, inheritedQuery).apply { resizeWeight = 0.7; border = null })
        addTab("Headers", JSplitPane(JSplitPane.VERTICAL_SPLIT, headersTable, inheritedHeaders).apply { resizeWeight = 0.55; border = null })
        addTab("Body", buildBody())
        addTab("Auth", buildAuth())
        addTab("Scripts", scriptTabs.apply {
            addTab("Pre-request", preEditor); addTab("Post-response", postEditor); addTab("Tests", testsEditor)
            addTab("Inherited", inheritedScripts)
        })
        addTab("Assertions", assertions)
        addTab("Variables", JSplitPane(JSplitPane.VERTICAL_SPLIT, varsTable, inheritedVars).apply { resizeWeight = 0.55; border = null })
        addTab("TLS", TlsRequestPanel(controller, tab))
    }

    private fun buildBody(): JPanel {
        bodyPanel.toolbar.add(inheritBodyCheck)
        return bodyPanel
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
        authSchemes.addCards(authCards)
        authSchemes.onGetToken = { spec, report ->
            val ctx = controller.variableContext(tab, withSecrets = true).freeze()
            fun v(x: String) = ctx.interpolate(x).text
            val resolved = spec.copy(
                consumerKey = v(spec.consumerKey), consumerSecret = v(spec.consumerSecret), privateKey = v(spec.privateKey), requestTokenUrl = v(spec.requestTokenUrl),
                authorizeUrl = v(spec.authorizeUrl), accessTokenUrl = v(spec.accessTokenUrl), callback = v(spec.callback), signatureMethod = v(spec.signatureMethod), realm = v(spec.realm),
            )
            report("Waiting for the browser…")
            controller.scope.launch {
                try { controller.oauth.oauth1Authorize(controller.oauthKey(tab.collectionRoot), resolved); report("Access token stored.") }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Throwable) { report("Failed: " + e.message) }
            }
        }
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

        bodyPanel.onChange = { b -> editHttp { it.copy(body = b ?: Body.None) } }
        inheritBodyCheck.addActionListener { editHttp { it.copy(inheritBody = inheritBodyCheck.isSelected) } }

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
        listOf(preEditor, postEditor, testsEditor).forEach { ed -> RequireUi.attach(ed, ::requireSupport, { f -> RequireUi.openFile(controller, f, tab.collectionRoot) }, markProblems = false) }
    }

    /** Where this request's scripts look for libraries: its own folder outwards, the collection, then the global folder. */
    private fun requireSupport() = lh.app.vm.RequireSupport(tab.collectionRoot, "/" + tab.path.orEmpty().substringBeforeLast('/', "").trim('/'), controller.globalScriptsDir)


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
            ed.setDiagnostics(if (ed === bodyEditor || ed.getText().isBlank()) diags else diags + RequireUi.diagnostics(requireSupport(), ed.getText()))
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

    /** (Re)installs `{{variable}}` highlighting and hover (shared with the settings editors); `{{kp:…}}` never shows the value. */
    private fun installHook() {
        val support = VariableSupport({ varCtx }, { hookSession })
        support.inspector = lh.app.vm.VariableInspector(controller, lh.app.vm.VarSite.OfRequest(tab))
        VariableUi.attach(this, support) // highlighting, value popover and `{{` completion in every field, table and editor below
        val hook = support.hook
        val hover = support.hover
        listOf(bodyEditor, preEditor, postEditor, testsEditor).forEach { it.setVariableHook(hook); it.onHoverInfoRequested = hover }
        listOf(headersTable, varsTable).forEach { it.setVariableSupport(hook, hover) }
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

    private fun authForType(index: Int, old: AuthSpec): AuthSpec = when (index) {
        0 -> AuthSpec.Inherit
        1 -> AuthSpec.NoAuth
        2 -> old as? AuthSpec.Basic ?: AuthSpec.Basic("", "")
        3 -> old as? AuthSpec.Bearer ?: AuthSpec.Bearer("")
        4 -> old as? AuthSpec.ApiKey ?: AuthSpec.ApiKey("", "")
        5 -> old as? AuthSpec.OAuth2 ?: AuthSpec.OAuth2(emptyMap())
        else -> authSchemes.forIndex(index - 6, old)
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

            bodyPanel.load(http.body)
            inheritBodyCheck.isSelected = http.inheritBody

            val auth = r.auth
            val authIndex = when (auth) {
                AuthSpec.Inherit -> 0; AuthSpec.NoAuth -> 1; is AuthSpec.Basic -> 2; is AuthSpec.Bearer -> 3; is AuthSpec.ApiKey -> 4; is AuthSpec.OAuth2 -> 5
                else -> 6 + authSchemes.indexOf(auth)
            }
            if (authTypeBox.selectedIndex != authIndex) authTypeBox.selectedIndex = authIndex
            (authCards.layout as CardLayout).show(authCards, (listOf("inherit", "none", "basic", "bearer", "apikey", "oauth2") + AuthSchemeForms.IDS)[authIndex])
            when (auth) {
                is AuthSpec.Basic -> { setIfChanged(basicUser, auth.username); setIfChanged(basicPass, auth.password) }
                is AuthSpec.Bearer -> setIfChanged(bearerToken, auth.token)
                is AuthSpec.ApiKey -> { setIfChanged(apiName, auth.name); setIfChanged(apiValue, auth.value); apiLocation.selectedItem = auth.location }
                is AuthSpec.OAuth2 -> oauthForm.load(auth.config)
                else -> authSchemes.load(auth)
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
        // the shared builder (same inputs as a send), evaluated eagerly: environment, globals, runtime and script overlays included
        varCtx = controller.frozenVariables(tab)
        syncHookSession()
        updateKpDiagnostics()
        val inheritsOauth = eff.auth is AuthSpec.OAuth2 && tab.draft.auth is AuthSpec.Inherit
        inheritedOauthTokens.isVisible = inheritsOauth
        val view = InheritedViews.forTab(controller, tab)
        inheritNote.text = when {
            inheritsOauth -> "Inherited: OAuth 2.0 from ${InheritedView.originLabel(eff.authOrigin)}. Tokens are shared with the folder/collection."
            tab.draft.auth is AuthSpec.Inherit -> "Resolves to: " + InheritedViews.describeAuth(view.auth.auth) + " — from ${InheritedView.originLabel(view.auth.origin)}."
            else -> "Uses the auth defined by the folder or collection."
        }
        refreshInherited(view)
        val typed = lh.storage.ProtocolInheritance.url(tab.draft)
        fullUrlLabel.isVisible = typed != null && eff.url != typed
        if (fullUrlLabel.isVisible) fullUrlLabel.text = "Full URL: " + varCtx.interpolate(eff.url).text
        val prepared = runCatching { controller.prepare(tab) }.getOrNull()
        val notes = buildList {
            prepared?.unresolved?.takeIf { it.isNotEmpty() }?.let { add("Unresolved variables: " + it.joinToString(", ")) }
            prepared?.warnings?.let { addAll(it) }
        }
        noticeLabel.text = if (notes.isEmpty()) " " else notes.joinToString("   ")
        noticeLabel.isVisible = notes.isNotEmpty()
        listOf(bodyEditor, preEditor, postEditor, testsEditor).forEach { it.repaint() }
    }

    /** Read-only presentation of what the collection and folders contribute (FR-WS-05). */
    private fun refreshInherited(view: InheritedView = InheritedViews.forTab(controller, tab)) {
        inheritedHeaders.setData(view.headers)
        inheritedQuery.setData(view.query)
        inheritedVars.setData(view.vars)
        inheritedScripts.setData(view.scripts)
        scriptTabs.setTitleAt(scriptTabs.indexOfComponent(inheritedScripts), if (view.inheritedScriptCount == 0) "Inherited" else "Inherited (${view.inheritedScriptCount})")
        val http = tab.draft.http
        bodyPanel.showInherited(view.body, active = http?.inheritBody == true && (http.body == Body.None))
    }

    private fun chooseFile(): String? {
        return FileDialogs.openFile(this, FilePurpose.BODY_FILE, "Choose file")?.toAbsolutePath()?.toString()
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
