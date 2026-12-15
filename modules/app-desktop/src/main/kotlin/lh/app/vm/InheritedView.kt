package lh.app.vm

import lh.model.AuthSpec
import lh.model.Body
import lh.model.KeyValue
import lh.model.Request
import lh.storage.CollectionConfig
import lh.storage.FolderMeta

/** A header coming from the collection or a folder, with where it came from and what the request does with it. */
data class InheritedHeader(val header: KeyValue, val origin: String, val status: Status) {
    enum class Status { ACTIVE, OVERRIDDEN, DISABLED_BY_REQUEST }
}

/** The default body of the nearest folder/collection that defines one. An explicit [Body.None] means that level turns the default off. */
data class InheritedBody(val body: Body, val origin: String)

/** Query parameters inherited from the collection and folders share the header model: origin plus what the request does with them. */
typealias InheritedQuery = InheritedHeader

data class InheritedAuth(val auth: AuthSpec, val origin: String, val inherited: Boolean)

/** One script in execution order. [own] marks the slot of the request's own script (shown as a placeholder). */
data class InheritedScript(val phase: Phase, val origin: String, val code: String, val own: Boolean = false) {
    enum class Phase(val label: String) { PRE("Pre-request"), POST("Post-response"), TESTS("Tests") }
}

/** A variable from the collection or a folder. Environment variables sit between collection and folder (FR-ENV-01). */
data class InheritedVar(val variable: KeyValue, val origin: String, val status: Status, val shadowedBy: String? = null) {
    enum class Status { WINS, SHADOWED, DISABLED }
}

/**
 * Everything a request inherits from its collection and folders, with origins (FR-WS-05). Pure: no Swing, no I/O.
 * Origins are `collection`, a folder path (`users/admin`) or `request`.
 */
data class InheritedView(
    val headers: List<InheritedHeader>,
    val query: List<InheritedQuery>,
    val body: InheritedBody?,
    /** True when the request asked to inherit and has no body of its own, so [body] is what will be sent. */
    val bodyActive: Boolean,
    val auth: InheritedAuth,
    val scripts: List<InheritedScript>,
    val vars: List<InheritedVar>,
) {
    fun scripts(phase: InheritedScript.Phase) = scripts.filter { it.phase == phase }
    val inheritedScriptCount: Int get() = scripts.count { !it.own }

    companion object {
        const val COLLECTION = "collection"
        const val REQUEST = "request"

        fun compute(config: CollectionConfig, folders: List<Pair<String, FolderMeta>>, request: Request): InheritedView {
            return InheritedView(
                headers = headers(config, folders, request),
                query = query(config, folders, request),
                body = defaultBody(config, folders),
                bodyActive = request.http?.let { it.inheritBody && it.body == Body.None } == true,
                auth = auth(config, folders, request),
                scripts = scripts(config, folders, request),
                vars = vars(config, folders, request),
            )
        }

        private fun headers(config: CollectionConfig, folders: List<Pair<String, FolderMeta>>, request: Request): List<InheritedHeader> {
            val out = LinkedHashMap<String, Pair<KeyValue, String>>()
            fun apply(origin: String, list: List<KeyValue>) {
                for (kv in list) {
                    val k = kv.key.lowercase()
                    if (kv.key.isBlank()) continue
                    if (kv.enabled) out[k] = kv to origin else out.remove(k)
                }
            }
            apply(COLLECTION, config.headers)
            folders.forEach { (p, m) -> apply(p, m.headers) }
            val own = request.http?.headers.orEmpty().filter { it.key.isNotBlank() }
            val ownEnabled = own.filter { it.enabled }.map { it.key.lowercase() }.toSet()
            val ownDisabled = own.filter { !it.enabled }.map { it.key.lowercase() }.toSet()
            return out.map { (k, v) ->
                val status = when {
                    k in ownDisabled && k !in ownEnabled -> InheritedHeader.Status.DISABLED_BY_REQUEST
                    k in ownEnabled -> InheritedHeader.Status.OVERRIDDEN
                    else -> InheritedHeader.Status.ACTIVE
                }
                InheritedHeader(v.first, v.second, status)
            }
        }

        /** Nearest level with a body; an explicit [Body.None] stops the walk (the same rule the runner applies). */
        private fun defaultBody(config: CollectionConfig, folders: List<Pair<String, FolderMeta>>): InheritedBody? {
            folders.asReversed().forEach { (p, m) -> m.body?.let { return InheritedBody(it, p) } }
            return config.body?.let { InheritedBody(it, COLLECTION) }
        }

        /** Names are case-sensitive; an inner level replaces an outer one, a disabled entry removes it; the request's own names win. */
        private fun query(config: CollectionConfig, folders: List<Pair<String, FolderMeta>>, request: Request): List<InheritedQuery> {
            val out = LinkedHashMap<String, Pair<KeyValue, String>>()
            fun apply(origin: String, list: List<KeyValue>) {
                for (kv in list) {
                    if (kv.key.isBlank()) continue
                    if (kv.enabled) out[kv.key] = kv to origin else out.remove(kv.key)
                }
            }
            apply(COLLECTION, config.query)
            folders.forEach { (p, m) -> apply(p, m.query) }
            val own = request.http?.query.orEmpty().filter { it.key.isNotBlank() }
            val ownEnabled = own.filter { it.enabled }.map { it.key }.toSet()
            val ownDisabled = own.filter { !it.enabled }.map { it.key }.toSet()
            return out.map { (k, v) ->
                val status = when {
                    k in ownEnabled -> InheritedHeader.Status.OVERRIDDEN
                    k in ownDisabled -> InheritedHeader.Status.DISABLED_BY_REQUEST
                    else -> InheritedHeader.Status.ACTIVE
                }
                InheritedHeader(v.first, v.second, status)
            }
        }

        private fun auth(config: CollectionConfig, folders: List<Pair<String, FolderMeta>>, request: Request): InheritedAuth {
            if (request.auth !is AuthSpec.Inherit) return InheritedAuth(request.auth, REQUEST, inherited = false)
            folders.asReversed().firstOrNull { it.second.auth !is AuthSpec.Inherit }?.let { return InheritedAuth(it.second.auth, it.first, true) }
            if (config.auth !is AuthSpec.Inherit) return InheritedAuth(config.auth, COLLECTION, true)
            return InheritedAuth(AuthSpec.NoAuth, "none", true)
        }

        /** Pre-request outer→inner then the request; post-response and tests inner→outer (FR-JS-01). */
        private fun scripts(config: CollectionConfig, folders: List<Pair<String, FolderMeta>>, request: Request): List<InheritedScript> {
            fun phase(phase: InheritedScript.Phase, pick: (lh.model.Scripts) -> String?, outerFirst: Boolean): List<InheritedScript> {
                val chain = buildList {
                    pick(config.scripts)?.takeIf { it.isNotBlank() }?.let { add(InheritedScript(phase, COLLECTION, it)) }
                    folders.forEach { (p, m) -> pick(m.scripts)?.takeIf { it.isNotBlank() }?.let { add(InheritedScript(phase, p, it)) } }
                    pick(request.scripts)?.takeIf { it.isNotBlank() }?.let { add(InheritedScript(phase, REQUEST, it, own = true)) }
                }
                return if (outerFirst) chain else chain.asReversed()
            }
            return phase(InheritedScript.Phase.PRE, { it.pre }, true) +
                phase(InheritedScript.Phase.POST, { it.post }, false) +
                phase(InheritedScript.Phase.TESTS, { it.tests }, false)
        }

        private fun vars(config: CollectionConfig, folders: List<Pair<String, FolderMeta>>, request: Request): List<InheritedVar> {
            data class Entry(val kv: KeyValue, val origin: String)
            val all = buildList {
                config.vars.forEach { add(Entry(it, COLLECTION)) }
                folders.forEach { (p, m) -> m.vars.forEach { add(Entry(it, p)) } }
                request.vars.forEach { add(Entry(it, REQUEST)) }
            }.filter { it.kv.key.isNotBlank() }
            // the last enabled definition of a name wins
            val winner = HashMap<String, Int>()
            all.forEachIndexed { i, e -> if (e.kv.enabled) winner[e.kv.key] = i }
            return all.mapIndexedNotNull { i, e ->
                if (e.origin == REQUEST) return@mapIndexedNotNull null
                val w = winner[e.kv.key]
                when {
                    !e.kv.enabled -> InheritedVar(e.kv, e.origin, InheritedVar.Status.DISABLED)
                    w == i -> InheritedVar(e.kv, e.origin, InheritedVar.Status.WINS)
                    else -> InheritedVar(e.kv, e.origin, InheritedVar.Status.SHADOWED, shadowedBy = all[w!!].origin)
                }
            }
        }

        /** "collection", "folder users/admin" or "this request": how origins read in the UI. */
        fun originLabel(origin: String): String = when (origin) {
            COLLECTION -> "collection"
            REQUEST -> "this request"
            "none" -> "nothing configured"
            else -> "folder $origin"
        }
    }
}

/** Edits a user can make to an inherited header or query parameter from the request editor. Header names ignore case, query names do not. */
object HeaderOverrides {
    /** Adds (or replaces) a request entry with the same name and the given value, so it overrides the inherited one. */
    fun override(own: List<KeyValue>, name: String, value: String, ignoreCase: Boolean = true): List<KeyValue> =
        own.filterNot { it.key.equals(name, ignoreCase) } + KeyValue(name, value, enabled = true)

    /** Adds a disabled request entry with the same name: the inherited one is removed for this request. */
    fun disable(own: List<KeyValue>, name: String, ignoreCase: Boolean = true): List<KeyValue> =
        own.filterNot { it.key.equals(name, ignoreCase) } + KeyValue(name, "", enabled = false)

    /** Drops any request entry of that name, so the inherited one applies again. */
    fun restore(own: List<KeyValue>, name: String, ignoreCase: Boolean = true): List<KeyValue> = own.filterNot { it.key.equals(name, ignoreCase) }
}
