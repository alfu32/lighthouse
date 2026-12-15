package lh.app.vm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import lh.exec.ExecEvent
import lh.exec.HttpResponse
import lh.exec.ProtocolEngine
import lh.http.HttpEngine
import lh.importers.Importers
import lh.model.Environment
import lh.model.HttpSpec
import lh.model.Request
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
        return RequestPreparer.prepare(eff, activeEnvironment(tab), external = if (allowEnv) listOf(ProcessEnvSource()) else emptyList())
    }

    /** Sends the tab's request on the engine without blocking the caller. A previous in-flight send is cancelled. */
    fun send(tab: RequestTabModel): kotlinx.coroutines.Job {
        tab.cancel()
        val prepared = try { prepare(tab) } catch (e: Exception) {
            tab.setResponse(ResponseState.Failed(e.message ?: e.toString(), null))
            return scope.launch { }
        }
        tab.setResponse(ResponseState.Sending(System.currentTimeMillis()))
        val job = scope.launch {
            val logs = mutableListOf<String>()
            var response: HttpResponse? = null
            var failure: String? = null
            try {
                engine.execute(prepared.resolved).collect { ev ->
                    when (ev) {
                        is ExecEvent.Log -> logs += "[${ev.level}] ${ev.text}"
                        is ExecEvent.Response -> response = ev.response
                        is ExecEvent.Failed -> failure = ev.error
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
            if (failure == null && r != null) {
                tab.setResponse(ResponseState.Done(ResponseViews.from(r, logs), prepared))
                history.record(tab.draft, r.status, r.timings.totalMs, tab.collectionRoot?.toString())
            } else {
                tab.setResponse(ResponseState.Failed(failure ?: "No response", prepared))
                history.record(tab.draft, null, null, tab.collectionRoot?.toString())
            }
        }
        tab.job = job
        return job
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
        (engine as? AutoCloseable)?.close()
    }

    companion object {
        fun defaultCipher(): SecretCipher =
            SecretCipher(listOf(EnvKeyProvider(), KeystoreKeyProvider(LocalFileKeystore())))
    }
}
