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
import lh.auth.SystemBrowserLauncher
import lh.auth.TokenStore
import lh.exec.ExecEvent
import lh.exec.HttpResponse
import lh.exec.ProtocolEngine
import lh.http.HttpEngine
import lh.importers.Importers
import lh.model.Environment
import lh.model.HttpSpec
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
import lh.vars.EnvKeyProvider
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
    browser: BrowserLauncher = SystemBrowserLauncher,
    clipboard: ClipboardPort = MemoryClipboard(),
) : AutoCloseable {

    val engine: ProtocolEngine = engine
        ?: ServiceLoader.load(ProtocolEngine::class.java).firstOrNull { it.id == "http" }
        ?: HttpEngine()

    val recents = RecentWorkspaces(recentsFile)
    val workspace = WorkspaceModel(envRepo = lh.storage.EnvironmentRepository(cipher = cipher), recents = recents)
    val importService = ImportService(workspace.repo, workspace.envRepo)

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
    }
    private val _events = MutableSharedFlow<UiEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<UiEvent> = _events

    /** Asks the user whether scripts of an untrusted collection may run (03 §10). Null = never trust (headless). */
    @Volatile var trustPrompt: (suspend (root: Path, collectionName: String) -> Boolean)? = null

    val secrets = KeePassManager({ _settings.value }, ::updateSettings)
    val clipboardGuard = ClipboardGuard(clipboard, _settings.value.clipboardClearSeconds * 1000L)
    val sessionVars = SessionVars()
    val scripts = if (scriptFactory != null) ScriptRuntime({ this.engine }, scriptFactory) else ScriptRuntime({ this.engine })
    val oauth = OAuthService(this.engine, oauthStore ?: OAuthService.defaultStore(), browser)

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
            return it
        }
        val item = workspace.request(rootN, path) ?: return null
        val tab = RequestTabModel("t${tabCounter.incrementAndGet()}", rootN, path, item.request, item.request, preview)
        val previewTab = if (preview) _tabs.value.firstOrNull { it.state.value.preview && !it.state.value.dirty } else null
        _tabs.update { list -> if (previewTab != null) list.map { if (it === previewTab) tab else it } else list + tab }
        _activeTab.value = tab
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
        _tabs.value.filter { it.collectionRoot == root.toAbsolutePath().normalize() && (pathPrefix == null || it.path == pathPrefix || it.path?.startsWith("$pathPrefix/") == true) }
            .forEach(::closeTab)
    }

    /** A request file or folder was renamed/moved from [old] to [new]: open tabs follow it. */
    fun onMoved(root: Path, old: String, new: String, newName: String? = null) {
        val r = root.toAbsolutePath().normalize()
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

    fun activeEnvironment(tab: RequestTabModel): Environment? = tab.collectionRoot?.let(workspace::loadActiveEnvironment)

    fun prepare(tab: RequestTabModel): Prepared {
        val eff = effective(tab)
        val allowEnv = tab.collectionRoot?.let(workspace::collection)?.loaded?.config?.allowProcessEnv == true
        val p = RequestPreparer.prepare(eff, sessionVars.overlay(activeEnvironment(tab), tab.collectionRoot?.toString().orEmpty(), tab.collectionRoot?.let(workspace::activeEnvironmentName)),
            globals = sessionVars.globals(), external = if (allowEnv) listOf(ProcessEnvSource()) else emptyList())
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
        val job = scope.launch {
            var response: HttpResponse? = null
            var failure: String? = null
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
                if (hasScripts && !trusted) notes += "Scripts were not run: this collection is not trusted."
                if (hasScripts && trusted && !scripts.available) notes += scripts.unavailableReason ?: "Scripts were not run: no script engine."
                val (collection, item) = draftCollection(tab)
                val environment = sessionVars.overlay(activeEnvironment(tab), rootKey, envName)
                val options = RunOptions(
                    environmentName = envName, vars = sessionVars.runtime(), globals = sessionVars.globals(),
                    scriptsTrusted = trusted && scripts.available, secretProviders = secrets.providers(root),
                )
                val runner = Runner(engines, scripts.hooks { call, outcome -> sessionVars.record(rootKey, envName, call, outcome) }, AuthApplier(oauth.runtime(oauthKey(root))))
                runner.run(Plan(collection, listOf(item)), environment, options) { ev ->
                    when (ev) {
                        is RunEvent.Exec -> when (val x = ev.event) {
                            is ExecEvent.Response -> response = x.response
                            is ExecEvent.Failed -> failure = x.error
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
            }
            val r = response
            val tests = itemTests
            if (r != null) {
                val shownTests = if (failure != null) tests + TestCase("Script or assertion error", false, failure) else tests
                tab.setResponse(ResponseState.Done(ResponseViews.from(r, notes + itemLogs), prepared, shownTests))
                history.record(tab.draft, r.status, r.timings.totalMs, tab.collectionRoot?.toString())
            } else {
                tab.setResponse(ResponseState.Failed(failure ?: "No response", prepared))
                history.record(tab.draft, null, null, tab.collectionRoot?.toString())
            }
        }
        tab.job = job
        return job
    }

    /** The tab's collection with the unsaved draft substituted for (or added next to) its file, so inheritance and scripts see what the user sees. */
    internal fun draftCollection(tab: RequestTabModel): Pair<LoadedCollection, RequestItem> {
        val root = tab.collectionRoot
        val loaded = root?.let(workspace::collection)?.loaded ?: LoadedCollection(root ?: Path.of("."), CollectionConfig(name = ""), emptyList())
        val config = sessionVars.overlay(loaded.config, root?.toString().orEmpty())
        val path = tab.path
        val item = RequestItem(path ?: "__draft__.req.yaml", tab.draft)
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

    // ---- import ---------------------------------------------------------------------------

    fun detectImport(path: Path): String? = Importers.detect(path)?.displayName

    fun importFrom(path: Path, target: ImportTarget): ImportOutcome {
        val result = Importers.import(path)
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
        updateSettings { s.copy(collections = roots, tabs = tabs, activeTab = active, environments = envs) }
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
