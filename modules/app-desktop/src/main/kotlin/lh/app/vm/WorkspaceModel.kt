package lh.app.vm

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import lh.model.Environment
import lh.model.HttpSpec
import lh.model.Request
import lh.storage.CollectionRepository
import lh.storage.EnvironmentRepository
import lh.storage.FolderItem
import lh.storage.FolderMeta
import lh.storage.Item
import lh.storage.Layout
import lh.storage.LoadedCollection
import lh.storage.RecentWorkspaces
import lh.storage.RequestItem
import lh.storage.SearchIndex
import java.nio.file.Files
import java.nio.file.Path

data class OpenCollection(val root: Path, val loaded: LoadedCollection, val environments: List<String>) {
    val name: String get() = loaded.config.name
}

/** A request found by search. */
data class RequestRef(val root: Path, val path: String, val name: String, val method: String, val url: String)

/**
 * The open collections of the session, backed by [CollectionRepository] (FR-WS-01..08).
 * Every mutation reloads the affected collection so views observe one consistent snapshot via [collections].
 */
class WorkspaceModel(
    val repo: CollectionRepository = CollectionRepository(),
    val envRepo: EnvironmentRepository = EnvironmentRepository(),
    private val recents: RecentWorkspaces? = null,
) {
    private val _collections = MutableStateFlow<List<OpenCollection>>(emptyList())
    val collections: StateFlow<List<OpenCollection>> = _collections

    private val _active = MutableStateFlow<Path?>(null)
    /** The collection the user is working in (selected tree node or active tab). */
    val activeRoot: StateFlow<Path?> = _active

    private val _activeEnvs = MutableStateFlow<Map<Path, String>>(emptyMap())
    val activeEnvironments: StateFlow<Map<Path, String>> = _activeEnvs

    private val indexes = HashMap<Path, SearchIndex>()

    fun collection(root: Path): OpenCollection? = _collections.value.firstOrNull { it.root == norm(root) }

    fun setActive(root: Path?) { _active.value = root?.let(::norm) }

    // ---- collections ----------------------------------------------------------------------

    /** Opens the collection in [dir]. @throws lh.storage.CollectionNotFoundException when [dir] has no `lighthouse.yaml`. */
    fun open(dir: Path): OpenCollection {
        val root = norm(dir)
        val existing = collection(root)
        if (existing != null) { _active.value = root; return existing }
        val loaded = repo.load(root)
        val oc = OpenCollection(root, loaded, envRepo.list(root))
        _collections.update { it + oc }
        indexes[root] = SearchIndex().also { it.rebuild(loaded) }
        recents?.touch(root)
        if (_active.value == null) _active.value = root
        return oc
    }

    fun createCollection(dir: Path, name: String): OpenCollection {
        repo.create(norm(dir), name)
        return open(dir)
    }

    fun close(root: Path) {
        val r = norm(root)
        _collections.update { list -> list.filter { it.root != r } }
        indexes.remove(r)
        _activeEnvs.update { it - r }
        if (_active.value == r) _active.value = _collections.value.firstOrNull()?.root
    }

    fun reload(root: Path): OpenCollection? {
        val r = norm(root)
        if (collection(r) == null) return null
        val loaded = try { repo.load(r) } catch (e: Exception) { return collection(r) }
        val oc = OpenCollection(r, loaded, envRepo.list(r))
        _collections.update { list -> list.map { if (it.root == r) oc else it } }
        indexes.getOrPut(r) { SearchIndex() }.rebuild(loaded)
        // drop an active environment that no longer exists
        _activeEnvs.value[r]?.let { if (it !in oc.environments) _activeEnvs.update { m -> m - r } }
        return oc
    }

    // ---- items ----------------------------------------------------------------------------

    fun createRequest(root: Path, folder: String, name: String, method: String = "GET", url: String = ""): RequestItem {
        val item = repo.createRequest(norm(root), folder, Request(name = name, http = HttpSpec(method = method, url = url)))
        reload(root)
        return item
    }

    fun saveRequest(root: Path, path: String, request: Request): RequestItem {
        val item = repo.saveRequest(norm(root), path, request)
        reload(root)
        return item
    }

    fun createFolder(root: Path, parent: String, name: String): String {
        val base = Layout.slug(name, "folder")
        var candidate = base
        var n = 2
        fun rel(c: String) = if (parent.isEmpty()) c else "$parent/$c"
        while (Files.exists(Layout.resolveInside(norm(root), rel(candidate)))) candidate = "$base-${n++}"
        repo.createFolder(norm(root), rel(candidate), FolderMeta(name = name))
        reload(root)
        return rel(candidate)
    }

    /** Renames a request (file follows its name) or a folder (directory follows its name). Returns the new path. */
    fun rename(root: Path, path: String, newName: String): String {
        val r = norm(root)
        val newPath = if (path.endsWith(Layout.REQUEST_SUFFIX)) {
            repo.renameRequest(r, path, newName)
        } else {
            val parent = path.substringBeforeLast('/', "")
            val meta = repo.loadFolderMeta(r, path).copy(name = newName)
            repo.saveFolderMeta(r, path, meta)
            val target = (if (parent.isEmpty()) "" else "$parent/") + Layout.slug(newName, "folder")
            if (target != path) {
                require(!Files.exists(Layout.resolveInside(r, target))) { "a folder named '$newName' already exists here" }
                repo.move(r, path, target)
            }
            target
        }
        reload(root)
        return newPath
    }

    fun duplicate(root: Path, path: String): String {
        val r = norm(root)
        require(path.endsWith(Layout.REQUEST_SUFFIX)) { "only requests can be duplicated" }
        val original = repo.loadRequest(r, path)
        val copy = repo.createRequest(r, path.substringBeforeLast('/', ""), original.copy(name = original.name + " copy"))
        val examples = repo.loadExamples(r, path, mutableListOf())
        if (examples.isNotEmpty()) repo.saveExamples(r, copy.path, examples)
        reload(root)
        return copy.path
    }

    fun delete(root: Path, path: String) { repo.delete(norm(root), path); reload(root) }

    /** Moves [path] into [targetFolder] ("" = collection root). Returns the new path. */
    fun move(root: Path, path: String, targetFolder: String): String {
        val r = norm(root)
        val entry = path.substringAfterLast('/')
        require(targetFolder != path && !targetFolder.startsWith("$path/")) { "cannot move a folder into itself" }
        val target = if (targetFolder.isEmpty()) entry else "$targetFolder/$entry"
        if (target == path) return path
        repo.move(r, path, target)
        reload(root)
        return target
    }

    fun folders(root: Path): List<String> {
        val items = collection(root)?.loaded?.items ?: return emptyList()
        val out = mutableListOf<String>()
        fun walk(list: List<Item>): Unit = list.forEach { if (it is FolderItem) { out += it.path; walk(it.children) } }
        walk(items)
        return out
    }

    fun request(root: Path, path: String): RequestItem? = collection(root)?.loaded?.find(path) as? RequestItem

    // ---- search ---------------------------------------------------------------------------

    fun search(query: String, limit: Int = 50): List<RequestRef> {
        if (query.isBlank()) return emptyList()
        val scored = ArrayList<Pair<RequestRef, Int>>()
        for (oc in _collections.value) {
            val hits = indexes[oc.root]?.search(query, limit).orEmpty()
            for (h in hits) {
                // the badge is the HTTP method, or the protocol (GQL, gRPC, WS, SSE, TCP ...), as in the tree
                val req = h.item.request
                scored += RequestRef(oc.root, h.item.path, h.item.name, lh.app.proto.Protocols.badge(req), lh.app.proto.Protocols.address(req)) to h.score
            }
        }
        return scored.sortedByDescending { it.second }.take(limit).map { it.first }
    }

    // ---- environments ---------------------------------------------------------------------

    fun activeEnvironmentName(root: Path): String? = _activeEnvs.value[norm(root)]

    fun setActiveEnvironment(root: Path, name: String?) {
        val r = norm(root)
        _activeEnvs.update { if (name == null) it - r else it + (r to name) }
    }

    fun loadActiveEnvironment(root: Path): Environment? {
        val name = activeEnvironmentName(root) ?: return null
        return runCatching { envRepo.load(norm(root), name).environment }.getOrNull()
    }

    fun loadEnvironment(root: Path, name: String): Environment? = runCatching { envRepo.load(norm(root), name).environment }.getOrNull()

    private fun requireFreeEnvName(root: Path, name: String) {
        require(name.isNotBlank()) { "the environment needs a name" }
        val clash = envRepo.list(norm(root)).any { it.equals(name, true) } || Files.exists(envRepo.envFile(norm(root), name))
        require(!clash) { "an environment named '$name' already exists" }
    }

    /** Creates an empty environment. Returns its name. */
    fun createEnvironment(root: Path, name: String): String {
        val n = name.trim(); requireFreeEnvName(root, n)
        envRepo.save(norm(root), Environment(n))
        refreshEnvironments(root)
        return n
    }

    /** Copies [name] (secret values included when the keystore allows) to [newName]. */
    fun duplicateEnvironment(root: Path, name: String, newName: String = "$name copy"): String {
        val n = newName.trim(); requireFreeEnvName(root, n)
        val src = envRepo.load(norm(root), name)
        envRepo.save(norm(root), src.environment.copy(name = n))
        refreshEnvironments(root)
        return n
    }

    fun renameEnvironment(root: Path, name: String, newName: String) {
        val r = norm(root); val n = newName.trim()
        if (n == name) return
        if (!n.equals(name, true)) requireFreeEnvName(root, n)
        val src = envRepo.load(r, name)
        envRepo.delete(r, name)
        envRepo.save(r, src.environment.copy(name = n))
        val wasActive = activeEnvironmentName(r) == name
        refreshEnvironments(r)
        if (wasActive) setActiveEnvironment(r, n)
    }

    fun deleteEnvironment(root: Path, name: String) {
        envRepo.delete(norm(root), name)
        refreshEnvironments(root)
    }

    fun refreshEnvironments(root: Path) {
        val r = norm(root)
        val names = envRepo.list(r)
        _collections.update { list -> list.map { if (it.root == r) it.copy(environments = names) else it } }
        _activeEnvs.value[r]?.let { if (it !in names) setActiveEnvironment(r, null) }
    }

    private fun norm(p: Path): Path = p.toAbsolutePath().normalize()
}
