package lh.app.vm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import lh.auth.BrowserLauncher
import lh.auth.TokenStore
import lh.exec.ExecEvent
import lh.exec.HttpResponse
import lh.exec.ProtocolEngine
import lh.http.HttpEngine
import lh.importers.Importers
import lh.model.Environment
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import lh.report.TestCase
import lh.runner.AuthApplier
import lh.runner.Plan
import lh.runner.RunEvent
import lh.runner.RunOptions
import lh.runner.Runner
import lh.script.ScriptEngine
import lh.storage.FolderItem
import lh.storage.Item
import lh.storage.LoadedCollection
import lh.storage.RequestItem
import lh.storage.CollectionConfig
import lh.storage.Inheritance
import lh.storage.RecentWorkspaces
import lh.storage.EffectiveRequest
import lh.vars.EnvFile
import lh.vars.EnvKeyProvider
import lh.vars.ExternalVariableSource
import lh.vars.MapSource
import lh.vars.ResolvedVariables
import lh.vars.VariableContext
import lh.vars.VariableStack
import lh.vars.KeystoreKeyProvider
import lh.vars.ProcessEnvSource
import lh.vars.SecretCipher
import java.nio.file.Files
import java.nio.file.Path
import java.util.ServiceLoader
import java.util.concurrent.atomic.AtomicLong

/**
 * Application brain shared by all windows: workspace, tabs, sending, history, settings, session.
 * Plain Kotlin: no Swing. Views observe the StateFlows and call the methods.
 */
class AppController(
    val settingsStore: SettingsStore = SettingsStore(),
    val history: HistoryStore = HistoryStore(),
    engine: ProtocolEngine? = null,
    cipher: SecretCipher? = defaultCipher(),
    recentsFile: Path = AppDirs.recentsFile,
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    scriptFactory: (() -> ScriptEngine)? = null,
    oauthStore: TokenStore? = null,
    browser: BrowserLauncher = AwtBrowserLauncher,
    clipboard: ClipboardPort = MemoryClipboard(),
    tlsBackend: TlsBackend? = null,
) : AutoCloseable {

    val engine: ProtocolEngine = engine
        ?: ServiceLoader.load(ProtocolEngine::class.java).firstOrNull { it.id == "http" }
        ?: HttpEngine()

    val recents = RecentWorkspaces(recentsFile)
    val workspace = WorkspaceModel(envRepo = lh.storage.EnvironmentRepository(cipher = cipher), recents = recents)
    val importService = ImportService(workspace.repo, workspace.envRepo)

    /** Certificate handling (FR-TLS): layers, trusted-certificate lists and the trust card of failed requests. */
    val tls = TlsService(tlsBackend ?: CoreTlsBackend(workspace.repo), workspace)

    /** Proxy settings (Preferences > Proxy); installed process-wide so every engine uses them (FR-PROXY). */
    val proxy = ProxyPrefs(cipher)

    /** Collection/folder settings open as editor tabs next to the request tabs. */
    val scopeTabs = ScopeTabs(workspace)

    private val _settings = MutableStateFlow(settingsStore.load())
    val settings: StateFlow<AppSettings> = _settings

    private val _tabs = MutableStateFlow<List<RequestTabModel>>(emptyList())
    val tabs: StateFlow<List<RequestTabModel>> = _tabs

    private val _activeTab = MutableStateFlow<RequestTabModel?>(null)
    val activeTab: StateFlow<RequestTabModel?> = _activeTab

    private val tabCounter = AtomicLong()

    /** Things the main window must react to (ask for the KeePass password, ...). */
    sealed interface UiEvent {
        data class UnlockRequired(val root: Path, val resend: RequestTabModel?) : UiEvent
        /** A request tab was opened or activated: the window selects it even when it already was the active request tab. */
        data class RevealTab(val tab: RequestTabModel) : UiEvent
    }
    private val _events = MutableSharedFlow<UiEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<UiEvent> = _events

    /** Asks the user whether scripts of an untrusted collection may run (03 §10). Null = never trust (headless). */
    @Volatile var trustPrompt: (suspend (root: Path, collectionName: String) -> Boolean)? = null

    val secrets = KeePassManager({ _settings.value }, ::updateSettings)
    val clipboardGuard = ClipboardGuard(clipboard, _settings.value.clipboardClearSeconds * 1000L)
    /** The saved global variables: `globals.yaml` next to the settings file; secrets are encrypted like environment secrets. */
    val globals = Globals(lh.storage.GlobalsStore(settingsStore.file.resolveSibling("globals.yaml"), lh.storage.EnvironmentRepository(cipher = cipher)))
    val sessionVars = SessionVars(globals, persistGlobals = { _settings.value.scriptsChangeGlobals })

    /** Bumped when a variable was written through the value popover or the Variables tab; open editors re-evaluate their `{{variable}}` state. */
    private val _variablesVersion = MutableStateFlow(0L)
    val variablesVersion: StateFlow<Long> = _variablesVersion
    fun variablesChanged() { _variablesVersion.value = _variablesVersion.value + 1 }
    init { sessionVars.onChange = ::variablesChanged }
    /** The user's global script libraries (`require('x')` falls back to them): `scripts/` next to the settings file. Headless runs never read it. */
    val globalScriptsDir: Path = settingsStore.file.resolveSibling("scripts")
    val scripts = if (scriptFactory != null) ScriptRuntime({ this.engine }, scriptFactory, globalScriptsDir) else ScriptRuntime({ this.engine }, globalLibraries = globalScriptsDir)
    /** Open script library files (editor tabs of the Scripts tree). */
    val scriptFiles = ScriptFileTabs(globalScriptsDir)

    init {
        scriptFiles.nameTakenInCollections = { name ->
            workspace.collections.value.any { oc ->
                runCatching { Files.walk(oc.root).use { w -> w.anyMatch { d -> Files.isDirectory(d) && d.fileName?.toString() == lh.storage.Layout.LIBRARIES_DIR && name in lh.script.api.ScriptLibraries.names(d) } } }.getOrDefault(false)
            }
        }
        history.max = _settings.value.maxHistory
        // each open collection's history is attached (read from its own file) while it is open and dropped from memory when it closes
        scope.launch(kotlinx.coroutines.Dispatchers.Unconfined) { workspace.collections.collect { list -> history.sync(list.map { it.root }) } }
    }
    val oauth = OAuthService(this.engine, oauthStore ?: OAuthService.defaultStore(), browser).also { o -> o.tlsPolicy = { key -> tls.collectionPolicy(workspace.collections.value.firstOrNull { oauthKey(it.root) == key }?.root) } }

    /** Engines by protocol id: the injected/default `http` engine plus every other registered engine. */
    val engines: Map<String, ProtocolEngine> by lazy {
        buildMap<String, ProtocolEngine> {
            ServiceLoader.load(ProtocolEngine::class.java).forEach { if (it.id != "http") put(it.id, it) }
            put("http", this@AppController.engine)
        }
    }

    /** Identifies a workspace in the token store; unsaved tabs without a collection share one key. */
    fun oauthKey(root: Path?): String = root?.toAbsolutePath()?.normalize()?.toString() ?: "(no collection)"

    /** Asks the main window to show the KeePass unlock dialog for [root]. */
    fun requestUnlock(root: Path, resend: RequestTabModel? = null) { _events.tryEmit(UiEvent.UnlockRequired(root, resend)) }

    fun isTrusted(root: Path?): Boolean = root != null && root.toAbsolutePath().normalize().toString() in _settings.value.trustedCollections

    fun trust(root: Path) { val k = root.toAbsolutePath().normalize().toString(); updateSettings { s -> if (k in s.trustedCollections) s else s.copy(trustedCollections = s.trustedCollections + k) } }

    fun revokeTrust(root: Path) { val k = root.toAbsolutePath().normalize().toString(); updateSettings { s -> s.copy(trustedCollections = s.trustedCollections - k) } }

    // ---- settings -------------------------------------------------------------------------

    fun updateSettings(edit: (AppSettings) -> AppSettings) {
        _settings.update(edit)
        history.max = _settings.value.maxHistory
        runCatching { settingsStore.save(_settings.value) }
    }

    fun theme(): ThemeMode = ThemeMode.of(_settings.value.theme)

    // ---- tabs -----------------------------------------------------------------------------

    /** Opens a saved request. Single click = preview tab (replaced by the next preview); [preview]=false pins it. */
    fun openRequest(root: Path, path: String, preview: Boolean = true): RequestTabModel? {
        val rootN = root.toAbsolutePath().normalize()
        workspace.setActive(rootN)
        _tabs.value.firstOrNull { it.collectionRoot == rootN && it.path == path }?.let {
            if (!preview) it.pin()
            _activeTab.value = it
            _events.tryEmit(UiEvent.RevealTab(it))
            return it
        }
        val item = workspace.request(rootN, path) ?: return null
        val tab = RequestTabModel("t${tabCounter.incrementAndGet()}", rootN, path, item.request, item.request, preview)
        val previewTab = if (preview) _tabs.value.firstOrNull { it.state.value.preview && !it.state.value.dirty } else null
        _tabs.update { list -> if (previewTab != null) list.map { if (it === previewTab) tab else it } else list + tab }
        _activeTab.value = tab
        _events.tryEmit(UiEvent.RevealTab(tab))
        return tab
    }

    /** New unsaved request, optionally prefilled (e.g. restored from history). */
    fun newRequest(root: Path? = workspace.activeRoot.value, request: Request? = null): RequestTabModel {
        val r = request ?: Request(name = "New request", http = HttpSpec(method = "GET", url = ""))
        val tab = RequestTabModel("t${tabCounter.incrementAndGet()}", root?.toAbsolutePath()?.normalize(), null, null, r)
        _tabs.update { it + tab }
        _activeTab.value = tab
        return tab
    }

    fun activate(tab: RequestTabModel) {
        _activeTab.value = tab
        _events.tryEmit(UiEvent.RevealTab(tab))
        tab.collectionRoot?.let(workspace::setActive)
    }

    fun closeTab(tab: RequestTabModel) {
        tab.cancel()
        val list = _tabs.value
        val idx = list.indexOf(tab)
        if (idx < 0) return
        _tabs.value = list - tab
        if (_activeTab.value === tab) _activeTab.value = _tabs.value.getOrNull((idx - 1).coerceAtLeast(0))
    }

    fun closeTabsFor(root: Path, pathPrefix: String? = null) {
        scopeTabs.closeFor(root, pathPrefix)
        if (pathPrefix == null) scriptFiles.closeFor(root)
        _tabs.value.filter { it.collectionRoot == root.toAbsolutePath().normalize() && (pathPrefix == null || it.path == pathPrefix || it.path?.startsWith("$pathPrefix/") == true) }
            .forEach(::closeTab)
    }

    /** A request file or folder was renamed/moved from [old] to [new]: open tabs follow it. */
    fun onMoved(root: Path, old: String, new: String, newName: String? = null) {
        val r = root.toAbsolutePath().normalize()
        scopeTabs.onMoved(r, old, new)
        _tabs.value.filter { it.collectionRoot == r }.forEach { t ->
            val p = t.path ?: return@forEach
            when {
                p == old -> t.relocate(new, newName)
                p.startsWith("$old/") -> t.relocate(new + p.removePrefix(old))
            }
        }
    }

    /** Saves a tab to its file. A never-saved tab goes to [folder] of [root] (collection root by default). */
    fun save(tab: RequestTabModel, root: Path? = tab.collectionRoot, folder: String = ""): Boolean {
        val r = root ?: return false
        val draft = tab.draft
        val path = tab.path
        val saved = if (path != null) workspace.saveRequest(r, path, draft) else workspace.createRequest(r, folder, draft.name.ifBlank { "Untitled" }).let {
            workspace.saveRequest(r, it.path, draft)
        }
        tab.markSaved(saved.path, saved.request, r.toAbsolutePath().normalize())
        return true
    }

    // ---- request preparation and sending --------------------------------------------------

    /** Collection settings applied to the tab's draft; works for unsaved tabs too. */
    fun effective(tab: RequestTabModel): EffectiveRequest {
        val oc = tab.collectionRoot?.let(workspace::collection)
        val config = oc?.loaded?.config ?: CollectionConfig(name = "")
        val path = tab.path
        val folders = if (oc != null && path != null) oc.loaded.folderChain(path).map { it.path to it.meta } else emptyList()
        return Inheritance.resolve(config, folders, path ?: "", tab.draft)
    }

    /**
     * The base URL (variables unexpanded) requests in a scope are completed with: the collection `baseUrl`, then the fragments of the
     * folders from the outermost down to [folderPath] (empty: the collection itself). [draftBase] replaces the saved value of that
     * scope, so the settings editor can preview what it is typing.
     */
    fun effectiveScopeBase(root: Path, folderPath: String, draftBase: String): String? {
        val oc = workspace.collection(root)
        val collectionBase = if (folderPath.isEmpty()) draftBase else oc?.loaded?.config?.baseUrl
        val fragments = if (folderPath.isEmpty() || oc == null) emptyList() else oc.loaded.folderChain("$folderPath/_").map { if (it.path == folderPath) draftBase else it.meta.baseUrl }
        return lh.storage.BaseUrls.compose(listOf(collectionBase) + fragments)
    }

    fun activeEnvironment(tab: RequestTabModel): Environment? = tab.collectionRoot?.let(workspace::loadActiveEnvironment)

    /** Name of the environment selected for the collection at [root] (null: none). */
    fun activeEnvironmentName(root: Path?): String? = root?.let(workspace::activeEnvironmentName)

    // ---- variable scopes (ONE definition of "which variables exist here", FR-ENV-01/13) ------------------------------

    /**
     * Non-vault external sources of the collection: `{{process.env.X}}` when the collection opts in and a `.env` file when it
     * opts in (same rules as the runner). With [withSecrets] the vault providers are added; previews and editors leave them out
     * because secrets are only resolved when a request is actually sent.
     */
    private fun externalSources(root: Path?, withSecrets: Boolean): List<ExternalVariableSource> = buildList {
        val config = root?.let(workspace::collection)?.loaded?.config
        if (withSecrets) secrets.providers(root)?.let { add(it.asExternalSource()) }
        if (config?.allowProcessEnv == true) add(ProcessEnvSource())
        if (config?.loadDotEnv == true && root != null) {
            val f = root.resolve(".env")
            if (Files.isRegularFile(f)) runCatching { EnvFile.parse(Files.readString(f)) }.getOrNull()?.let { add(MapSource(it)) }
        }
    }

    /**
     * The variable stack of [tab]'s request, built by the same shared builder the runner uses: globals, the collection (with
     * what scripts changed), the ACTIVE ENVIRONMENT (with script overlays), the folder chain, the request, runtime variables.
     * Freeze it (`.freeze()`) to evaluate: [frozenVariables].
     */
    fun variableContext(tab: RequestTabModel, withSecrets: Boolean = false): VariableContext {
        val root = tab.collectionRoot
        val rootKey = root?.toString().orEmpty()
        val config = root?.let(workspace::collection)?.loaded?.config ?: CollectionConfig(name = "")
        return effective(tab).variableContext(
            environment = sessionVars.overlay(activeEnvironment(tab), rootKey, activeEnvironmentName(root)),
            globals = sessionVars.globals(),
            external = externalSources(root, withSecrets),
            runtime = sessionVars.runtime(),
            collectionOverride = sessionVars.overlay(config, rootKey).vars,
            secretNames = sessionVars.secretGlobalNames(),
        )
    }

    /** [variableContext] evaluated eagerly: what the editors highlight against and what the notice line is computed from. */
    fun frozenVariables(tab: RequestTabModel): ResolvedVariables = variableContext(tab).freeze()

    /**
     * The variables visible to a value written at COLLECTION level ([folderPath] null) or at FOLDER level: globals, the
     * collection, the active environment, and the folder chain down to [folderPath] (a folder sees its own and its parents'
     * variables, never those of its requests). The settings editors highlight against this, so an environment variable is
     * "resolved" there too.
     */
    fun scopeVariableContext(root: Path, folderPath: String?, draftVars: List<KeyValue>? = null): VariableContext {
        val rootKey = root.toString()
        val oc = workspace.collection(root)
        val config = oc?.loaded?.config ?: CollectionConfig(name = "")
        // [draftVars] (the scope's unsaved variables, when its settings are being edited) replace the saved ones of that scope
        val folderVars: List<KeyValue> = when {
            oc == null || folderPath.isNullOrEmpty() -> if (folderPath.isNullOrEmpty()) emptyList() else draftVars.orEmpty()
            draftVars == null -> oc.loaded.folderChain("$folderPath/_").flatMap { it.meta.vars }
            else -> oc.loaded.folderChain("$folderPath/_").filter { it.path != folderPath }.flatMap { it.meta.vars } + draftVars
        }
        return VariableStack.build(
            globals = sessionVars.globals(),
            collection = if (folderPath.isNullOrEmpty() && draftVars != null) draftVars else sessionVars.overlay(config, rootKey).vars,
            environment = sessionVars.overlay(workspace.loadActiveEnvironment(root), rootKey, activeEnvironmentName(root))?.vars.orEmpty(),
            folder = folderVars,
            runtime = sessionVars.runtime(),
            external = externalSources(root, withSecrets = false),
            secretNames = sessionVars.secretGlobalNames(),
        )
    }

    fun frozenScopeVariables(root: Path, folderPath: String?): ResolvedVariables = scopeVariableContext(root, folderPath).freeze()

    fun prepare(tab: RequestTabModel): Prepared {
        // Other protocols are resolved by the runner at send time; the preview only reports unresolved variables.
        if (tab.draft.protocol != "http") return lh.app.proto.ProtoRuns.preview(this, tab)
        val eff = effective(tab)
        val root = tab.collectionRoot
        val config = root?.let(workspace::collection)?.loaded?.config ?: CollectionConfig(name = "")
        val rootKey = root?.toString().orEmpty()
        val p = RequestPreparer.prepare(
            eff, sessionVars.overlay(activeEnvironment(tab), rootKey, activeEnvironmentName(root)),
            globals = sessionVars.globals(), external = externalSources(root, withSecrets = false),
            runtime = sessionVars.runtime(), collectionOverride = sessionVars.overlay(config, rootKey).vars,
            secretNames = sessionVars.secretGlobalNames(),
        )
        // `{{kp:...}}` is resolved by the runner at send time and highlighted in the editors; it is not a missing variable.
        return if (secrets.session(tab.collectionRoot) == null) p else p.copy(unresolved = p.unresolved.filterNot { it.startsWith("kp:", ignoreCase = true) }.toSet())
    }

    /** Text of everything a send would interpolate: used to detect `{{kp:...}}` references before sending. */
    private fun referencedText(tab: RequestTabModel): List<String> = buildList {
        add(lh.model.LhYaml.encode(Request.serializer(), tab.draft))
        val oc = tab.collectionRoot?.let(workspace::collection)
        oc?.loaded?.config?.let { add(lh.model.LhYaml.encode(CollectionConfig.serializer(), it)) }
        activeEnvironment(tab)?.vars?.forEach { add(it.value) }
    }

    /**
     * Sends the tab's request through the runner pipeline: inheritance, pre-request scripts, variables (incl. `{{kp:...}}`), auth
     * (incl. OAuth 2.0 token acquisition), the protocol engine, post-response scripts, assertions and tests. A previous in-flight
     * send is cancelled. Results land in [RequestTabModel.response].
     */
    fun send(tab: RequestTabModel): kotlinx.coroutines.Job {
        tab.cancel()
        val transform = tab.takeSendTransform()
        val root = tab.collectionRoot
        val prepared = try { prepare(tab) } catch (e: Exception) {
            tab.setResponse(ResponseState.Failed(e.message ?: e.toString(), null))
            return scope.launch { }
        }
        if (root != null && secrets.needsUnlock(root, referencedText(tab))) {
            tab.setResponse(ResponseState.Failed("The KeePass database is locked. Unlock it to resolve {{kp:…}} references; the request is sent right after.", prepared))
            _events.tryEmit(UiEvent.UnlockRequired(root, tab))
            return scope.launch { }
        }
        tab.setResponse(ResponseState.Sending(System.currentTimeMillis()))
        tab.clearLive()
        val job = scope.launch {
            var response: HttpResponse? = null
            var failure: String? = null
            var tlsFailure: lh.exec.TlsFailure? = null
            var failedExchanges: List<lh.exec.Exchange> = emptyList()
            var itemTests: List<TestCase> = emptyList()
            var itemLogs: List<String> = emptyList()
            val notes = mutableListOf<String>()
            try {
                val eff = effective(tab)
                val rootKey = root?.toString().orEmpty()
                val envName = root?.let(workspace::activeEnvironmentName)
                val hasScripts = (eff.preScripts + eff.postScripts + eff.testScripts).isNotEmpty()
                var trusted = isTrusted(root)
                if (hasScripts && !trusted && scripts.available && root != null) {
                    val ok = trustPrompt?.invoke(root, workspace.collection(root)?.loaded?.config?.name.orEmpty()) ?: false
                    if (ok) { trust(root); trusted = true }
                }
                if (!trusted && root != null && tab.draft.protocol == "sql" && sqlNeedsTrust(tab, root)) {
                    val ok = trustPrompt?.invoke(root, workspace.collection(root)?.loaded?.config?.name.orEmpty()) ?: false
                    if (ok) { trust(root); trusted = true }
                }
                if (hasScripts && !trusted) notes += "Scripts were not run: this collection is not trusted."
                if (hasScripts && trusted && !scripts.available) notes += scripts.unavailableReason ?: "Scripts were not run: no script engine."
                val (collection, item) = draftCollection(tab, transform)
                val environment = sessionVars.overlay(activeEnvironment(tab), rootKey, envName)
                val options = RunOptions(
                    environmentName = envName, vars = sessionVars.runtime(), globals = sessionVars.globals(), secretGlobals = sessionVars.secretGlobalNames(),
                    scriptsTrusted = trusted && scripts.available, sqlTrusted = trusted || root == null, secretProviders = secrets.providers(root),
                    tlsApp = tls.appLayer(), keepUnmaskedExchanges = true, proxyOverrides = proxy.overrides,
                )
                val runner = Runner(engines, scripts.hooks { call, outcome -> sessionVars.record(rootKey, envName, call, outcome) }, AuthApplier(oauth.runtime(oauthKey(root))))
                runner.run(Plan(collection, listOf(item)), environment, options) { ev ->
                    when (ev) {
                        is RunEvent.Exec -> when (val x = ev.event) {
                            is ExecEvent.Response -> { response = x.response; if (tab.draft.protocol == "session") sessionVars.recordSessionExports(x.response.headers) }
                            is ExecEvent.Failed -> { failure = x.error; tlsFailure = x.tls ?: tls.failureOf(x.cause) ?: tlsFailure; failedExchanges = x.exchanges }
                            is ExecEvent.Message -> tab.appendLive(x)
                            else -> Unit
                        }
                        is RunEvent.ItemFinished -> { itemTests = ev.result.tests; itemLogs = ev.result.logs }
                        else -> Unit
                    }
                }
            } catch (e: CancellationException) {
                tab.setResponse(ResponseState.Idle)
                throw e
            } catch (e: Throwable) {
                failure = e.message ?: e.toString()
                tlsFailure = tls.failureOf(e) ?: tlsFailure
            }
            val r = response
            val tests = itemTests
            if (r != null) {
                val shownTests = if (failure != null) tests + TestCase("Script or assertion error", false, failure) else tests
                val via = r.exchanges.lastOrNull()?.request?.url?.let { proxy.routeLabel(it) }
                val viaNote = via?.let { listOf("Connection: $it") }.orEmpty()
                tab.setResponse(ResponseState.Done(ResponseViews.from(r, notes + viaNote + itemLogs + SentRequestView(r.exchanges).consoleLines()), prepared, shownTests, r.exchanges, via))
                history.record(tab.draft, r.status, r.timings.totalMs, tab.collectionRoot?.toString(), historyAddress(tab))
            } else {
                val via = failedExchanges.lastOrNull()?.request?.url?.let { proxy.routeLabel(it) }
                tab.setResponse(ResponseState.Failed(failure ?: "No response", prepared, tlsFailure, failedExchanges, via))
                history.record(tab.draft, null, null, tab.collectionRoot?.toString(), historyAddress(tab))
            }
        }
        tab.job = job
        return job
    }

    /** The address history shows: for a SQL request without a connection of its own, the inherited one (variables unexpanded). */
    private fun historyAddress(tab: RequestTabModel): String? =
        if (tab.draft.protocol == "sql" && tab.draft.sql?.connection.isNullOrBlank()) runCatching { effective(tab).request.sql?.connection?.takeIf { it.isNotBlank() } }.getOrNull() else null

    /** True when the SQL request (resolved the way a send resolves it) uses something [lh.sql.SqlSafety] only allows in a trusted collection: the user is asked first. */
    internal fun sqlNeedsTrust(tab: RequestTabModel, root: Path): Boolean = runCatching {
        val spec = effective(tab).request.sql ?: return false   // inherited connection and properties count: trust is judged on what would be sent
        val vars = frozenVariables(tab)
        fun i(t: String) = vars.interpolate(t).text
        val url = i(spec.connection).ifBlank { vars["sql.url"]?.value.orEmpty() }.trim()
        val flavor = lh.sql.SqlFlavor.ofUrl(url)
        val statements = runCatching { lh.sql.SqlScript.split(i(spec.sql), flavor) }.getOrDefault(emptyList())
        val findings = lh.sql.SqlSafety.findings(url, spec.properties.filter { it.enabled }.associate { it.key to i(it.value) }, statements, root)
        lh.sql.SqlSafety.needsTrust(findings, lh.sql.SqlSafety.Context(false, spec.allowCodeExecution, root))
    }.getOrDefault(false)

    /** The tab's collection with the unsaved draft substituted for (or added next to) its file, so inheritance and scripts see what the user sees. */
    internal fun draftCollection(tab: RequestTabModel, transform: ((Request) -> Request)? = null): Pair<LoadedCollection, RequestItem> {
        val root = tab.collectionRoot
        val loaded = root?.let(workspace::collection)?.loaded ?: LoadedCollection(root ?: Path.of("."), CollectionConfig(name = ""), emptyList())
        val config = sessionVars.overlay(loaded.config, root?.toString().orEmpty())
        val path = tab.path
        val item = RequestItem(path ?: "__draft__.req.yaml", transform?.invoke(tab.draft) ?: tab.draft)
        fun replace(list: List<Item>): List<Item> = list.map { i ->
            when {
                i is RequestItem && i.path == item.path -> item
                i is FolderItem -> i.copy(children = replace(i.children))
                else -> i
            }
        }
        val exists = path != null && loaded.find(path) != null
        return loaded.copy(config = config, items = if (exists) replace(loaded.items) else loaded.items + item) to item
    }

    // ---- scripts in interactive sessions (WebSocket, SSE) ----------------------------------

    /** True when the request has any script (own or inherited) an interactive session could run. */
    fun hasScripts(tab: RequestTabModel): Boolean = effective(tab).let { (it.preScripts + it.postScripts + it.testScripts).isNotEmpty() }

    /** Whether scripts may run for [tab] now: the collection is trusted (asking once through [trustPrompt], like a send) and the engine is there. */
    suspend fun scriptsAllowed(tab: RequestTabModel): Boolean {
        val root = tab.collectionRoot
        if (!scripts.available) return false
        if (isTrusted(root)) return true
        if (root == null) return false
        val ok = trustPrompt?.invoke(root, workspace.collection(root)?.loaded?.config?.name.orEmpty()) ?: false
        if (ok) trust(root)
        return ok
    }

    /** The per-message script hook of an interactive session of [tab] (see [Runner.SessionScripts]); inactive unless [scriptsAllowed]. */
    fun sessionScripts(tab: RequestTabModel, allowed: Boolean): Runner.SessionScripts {
        val root = tab.collectionRoot
        val rootKey = root?.toString().orEmpty()
        val envName = root?.let(workspace::activeEnvironmentName)
        val (collection, item) = draftCollection(tab)
        val options = RunOptions(
            environmentName = envName, vars = sessionVars.runtime(), globals = sessionVars.globals(), secretGlobals = sessionVars.secretGlobalNames(), scriptsTrusted = allowed && scripts.available,
            secretProviders = secrets.providers(root), tlsApp = tls.appLayer(), proxyOverrides = proxy.overrides,
        )
        val runner = Runner(emptyMap(), scripts.hooks { call, outcome -> sessionVars.record(rootKey, envName, call, outcome) }, AuthApplier(oauth.runtime(oauthKey(root))))
        return runner.sessionScripts(Plan(collection, listOf(item)), item, sessionVars.overlay(activeEnvironment(tab), rootKey, envName), options)
    }

    // ---- import ---------------------------------------------------------------------------

    fun detectImport(path: Path): String? = Importers.detect(path)?.displayName

    fun importFrom(path: Path, target: ImportTarget, har: lh.importers.HarOptions? = null): ImportOutcome {
        val result = Importers.import(path, har)
        val outcome = importService.write(result, target)
        outcome.root?.let { root ->
            if (workspace.collection(root) == null) workspace.open(root) else workspace.reload(root)
            persistSession()
        }
        return outcome
    }

    // ---- session --------------------------------------------------------------------------

    fun persistSession() {
        val s = _settings.value
        val roots = workspace.collections.value.map { it.root.toString() }
        val tabs = _tabs.value.mapNotNull { t -> val p = t.path; val r = t.collectionRoot; if (p != null && r != null) SessionTab(r.toString(), p) else null }
        val active = _activeTab.value?.let { a -> tabs.indexOfFirst { it.collection == a.collectionRoot?.toString() && it.path == a.path } } ?: -1
        val envs = workspace.activeEnvironments.value.mapKeys { it.key.toString() }
        val scopes = scopeTabs.toSession()
        val scriptTabs = scriptFiles.toSession()
        updateSettings { s.copy(collections = roots, tabs = tabs, activeTab = active, environments = envs, scopeTabs = scopes, scriptTabs = scriptTabs) }
    }

    /** Re-opens collections, tabs and environments from the last session; missing items are skipped. */
    fun restoreSession() {
        val s = _settings.value
        s.collections.forEach { runCatching { workspace.open(Path.of(it)) } }
        s.environments.forEach { (root, env) ->
            val p = Path.of(root)
            if (workspace.collection(p)?.environments?.contains(env) == true) workspace.setActiveEnvironment(p, env)
        }
        s.tabs.forEach { t -> openRequest(Path.of(t.collection), t.path, preview = false) }
        _tabs.value.getOrNull(s.activeTab)?.let { _activeTab.value = it }
        s.scopeTabs.forEach { t -> runCatching { scopeTabs.open(Path.of(t.collection), t.folder, reveal = false) } }
        s.scriptTabs.forEach { t -> runCatching { val f = Path.of(t.file); if (Files.isRegularFile(f)) scriptFiles.open(f, t.collection.takeIf { it.isNotEmpty() }?.let(Path::of), reveal = false) } }
    }

    override fun close() {
        persistSession()
        _tabs.value.forEach { it.cancel() }
        scope.cancel()
        secrets.close()
        clipboardGuard.close()
        scripts.close()
        (engine as? AutoCloseable)?.close()
    }

    companion object {
        fun defaultCipher(): SecretCipher =
            SecretCipher(listOf(EnvKeyProvider(), KeystoreKeyProvider(LocalFileKeystore())))
    }
}
