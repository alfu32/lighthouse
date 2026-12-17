package lh.app.vm

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import lh.model.AuthSpec
import lh.model.Body
import lh.model.KeyValue
import lh.model.Scripts
import lh.storage.CollectionConfig
import lh.storage.FolderMeta
import java.nio.file.Path

/**
 * The settings every request below a collection or a folder inherits (FR-WS-05): headers, default body, auth, scripts,
 * variables, plus docs. This is the editable part of `lighthouse.yaml` (collection) or `_folder.yaml` (folder).
 */
data class ScopeSettings(
    val headers: List<KeyValue> = emptyList(),
    /** Default query parameters added to every HTTP request below (a request's own parameter of the same name replaces them). */
    val query: List<KeyValue> = emptyList(),
    /** Default body for requests that opt in with `inheritBody`. Null = not set (inherit from the parent level); [Body.None] = explicitly none, which stops inheritance here. */
    val body: Body? = null,
    val auth: AuthSpec = AuthSpec.Inherit,
    val scripts: Scripts = Scripts(),
    val vars: List<KeyValue> = emptyList(),
    /** Collection: base URL. Folder: URL fragment appended to the base of the levels above. */
    val baseUrl: String = "",
    /** Collection description or folder docs (markdown). */
    val docs: String = "",
    /** Certificate handling of this level (FR-TLS); null = nothing set here (inherit). */
    val tls: lh.model.TlsConfig? = null,
    /** Connection and option defaults for the SQL requests below (the "Database" tab); null = nothing set here. */
    val sql: lh.model.SqlDefaults? = null,
    /** Collection only: proxy override (the "Proxy" tab); null = inherit the app setting. */
    val proxy: lh.net.ProxyOverride? = null,
)

/**
 * Editable state for one collection root ([folderPath] empty) or one folder. Plain Kotlin, no Swing: the panel pushes edits through
 * [update] and observes [state]. Saving rewrites only the inheritable fields and keeps everything else in the file, notably a
 * folder's `order` map (FR-WS-04), re-read from disk at save time so concurrent reorders are not lost.
 */
class ScopeSettingsModel(
    private val workspace: WorkspaceModel,
    val root: Path,
    folderPath: String = "",
) {
    /** Folder path inside the collection; empty for the collection itself. Follows renames and moves ([relocate]). */
    @Volatile var folderPath: String = folderPath
        private set

    /** The folder was renamed or moved: save to its new location; unsaved edits stay. */
    fun relocate(newPath: String) { folderPath = newPath; _state.update { it.copy(location = newPath) } }

    data class State(val draft: ScopeSettings, val saved: ScopeSettings, val error: String? = null, val location: String = "") {
        val dirty: Boolean get() = draft != saved
    }

    val isCollection: Boolean get() = folderPath.isEmpty()

    /** A section (tab title such as "Database") the window should show when this settings tab is revealed; consumed by the panel. */
    val section = MutableStateFlow<String?>(null)
    fun showSection(name: String) { section.value = name }

    /** Collection name, or the folder's display name. */
    val title: String
        get() = if (isCollection) workspace.collection(root)?.name ?: "Collection"
        else runCatching { workspace.repo.loadFolderMeta(root, folderPath).name }.getOrNull() ?: folderPath.substringAfterLast('/')

    private val _state = MutableStateFlow(loadFromDisk().let { State(it, it, location = this.folderPath) })
    val state: StateFlow<State> = _state

    val draft: ScopeSettings get() = _state.value.draft
    val dirty: Boolean get() = _state.value.dirty

    fun update(edit: (ScopeSettings) -> ScopeSettings) {
        _state.update { s -> val next = edit(s.draft); if (next == s.draft) s else s.copy(draft = next, error = null) }
    }

    /** Discards unsaved edits. */
    fun revert() { _state.update { it.copy(draft = it.saved, error = null) } }

    /** Re-reads the file (e.g. after a git pull); unsaved edits are dropped. */
    fun reload() { loadFromDisk().let { s -> _state.value = State(s, s, location = folderPath) } }

    /** Certificate lists of this scope's TLS tab; set by the settings panel. Without it certificate files are listed as they are. */
    @Volatile var certFiles: TlsCertLists? = null
    private val stagedCerts = java.util.concurrent.CopyOnWriteArraySet<String>()

    /** Certificate files added in the TLS tab (by path): copied into `certs/` by [save], not before. */
    fun stageCerts(refs: List<String>) { stagedCerts += refs }

    private fun certTarget(): TlsTarget = if (isCollection) TlsTarget.Collection(root) else TlsTarget.Folder(root, folderPath)

    /** Writes the draft atomically. Returns false and sets [State.error] on failure; the draft is kept. */
    fun save(): Boolean {
        var d = _state.value.draft
        val before = _state.value.saved.tls?.trustedCerts.orEmpty()
        return try {
            val lists = certFiles
            val staged = d.tls?.trustedCerts.orEmpty().filter { it in stagedCerts }
            if (lists != null && staged.isNotEmpty()) {
                val mapping = lists.materialize(certTarget(), staged)
                d = d.copy(tls = d.tls!!.copy(trustedCerts = d.tls!!.trustedCerts.flatMap { mapping[it] ?: listOf(it) }.distinct()))
            }
            if (isCollection) {
                val current = workspace.collection(root)?.loaded?.config ?: error("collection is not open")
                workspace.repo.saveConfig(root, current.copy(
                    description = d.docs.ifBlank { null }, baseUrl = d.baseUrl.ifBlank { null },
                    auth = d.auth, headers = d.headers, query = d.query, vars = d.vars, scripts = d.scripts, body = d.body,
                    tls = d.tls?.takeUnless { it.isEmpty() },
                    sql = d.sql?.takeUnless { it.isEmpty },
                    proxy = d.proxy?.takeUnless { it.inherits },
                ))
            } else {
                val current = workspace.repo.loadFolderMeta(root, folderPath)
                workspace.repo.saveFolderMeta(root, folderPath, current.copy(
                    docs = d.docs.ifBlank { null }, baseUrl = d.baseUrl.ifBlank { null }, auth = d.auth, headers = d.headers, query = d.query, vars = d.vars, scripts = d.scripts, body = d.body,
                    tls = d.tls?.takeUnless { it.isEmpty() },
                    sql = d.sql?.takeUnless { it.isEmpty },
                ))
            }
            // certificates taken out of the list: their files go when nothing else (another level of this collection) lists them
            val removed = before - d.tls?.trustedCerts.orEmpty().toSet()
            if (removed.isNotEmpty()) lists?.backend?.deleteUnreferenced(removed, certTarget())
            stagedCerts.clear()
            workspace.reload(root)
            _state.update { it.copy(draft = d, saved = d, error = null) }
            true
        } catch (e: Exception) {
            _state.update { it.copy(error = e.message ?: e.toString()) }
            false
        }
    }

    private fun loadFromDisk(): ScopeSettings =
        if (isCollection) {
            val c: CollectionConfig = workspace.collection(root)?.loaded?.config ?: error("collection is not open: $root")
            ScopeSettings(c.headers, c.query, c.body, c.auth, c.scripts, c.vars, c.baseUrl.orEmpty(), c.description.orEmpty(), c.tls, sql = c.sql, proxy = c.proxy)
        } else {
            val m: FolderMeta = workspace.repo.loadFolderMeta(root, folderPath)
            ScopeSettings(m.headers, m.query, m.body, m.auth, m.scripts, m.vars, m.baseUrl.orEmpty(), m.docs.orEmpty(), m.tls, sql = m.sql)
        }

    /** Number of settings defined here, for a summary badge ("3 headers, body, auth, 2 scripts, 1 variable"). */
    fun summary(): String = summarize(draft)

    companion object {
        fun summarize(s: ScopeSettings): String {
            val parts = buildList {
                if (s.headers.isNotEmpty()) add("${s.headers.size} header${if (s.headers.size == 1) "" else "s"}")
                if (s.query.isNotEmpty()) add("${s.query.size} query param${if (s.query.size == 1) "" else "s"}")
                if (s.body != null) add(if (s.body == Body.None) "no default body" else "body")
                if (s.auth !is AuthSpec.Inherit) add("auth")
                val scripts = listOfNotNull(s.scripts.pre, s.scripts.post, s.scripts.tests).count { it.isNotBlank() }
                if (scripts > 0) add("$scripts script${if (scripts == 1) "" else "s"}")
                if (s.vars.isNotEmpty()) add("${s.vars.size} variable${if (s.vars.size == 1) "" else "s"}")
                if (s.tls?.isEmpty() == false) add("TLS")
                if (s.sql?.isEmpty == false) add("database")
            }
            return if (parts.isEmpty()) "nothing defined" else parts.joinToString(", ")
        }
    }
}

/** Body choices shared by the request editor and the settings editor. */
object BodyKinds {
    val labels = listOf("None", "JSON", "XML", "Text", "Form URL-encoded", "Multipart", "Binary file")

    fun index(body: Body?): Int = when (body) {
        null, Body.None -> 0
        is Body.Text -> if ("json" in body.contentType.lowercase()) 1 else if ("xml" in body.contentType.lowercase()) 2 else 3
        is Body.Form -> 4
        is Body.Multipart -> 5
        is Body.File -> 6
    }

    fun forIndex(index: Int, old: Body?): Body {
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
}
