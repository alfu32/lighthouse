package lh.storage

import lh.model.AuthSpec
import lh.model.Environment
import lh.model.KeyValue
import lh.model.Request
import lh.vars.DynamicVariables
import lh.vars.ExternalVariableSource
import lh.vars.Scope
import lh.vars.VariableContext

/** A script together with where it was declared (for error messages and console prefixes). */
data class ScriptSource(val origin: String, val code: String)

/**
 * A request with collection and folder settings applied (FR-WS-05).
 *
 * Execution order contract (02 FR-JS-01): [preScripts] run outer→inner (collection, folders, request);
 * [postScripts] and [testScripts] run inner→outer (request, folders, collection).
 */
data class EffectiveRequest(
    val path: String,
    val request: Request,
    val baseUrl: String?,
    /** Nearest explicit auth walking outwards; [AuthSpec.NoAuth] when nothing is configured. */
    val auth: AuthSpec,
    /** Where [auth] was defined: "request", a folder path, "collection" or "none". */
    val authOrigin: String,
    /** Headers inherited from collection and folders only (shown read-only in the editor, FR-HTTP-02). */
    val inheritedHeaders: List<KeyValue>,
    /** Inherited headers overlaid with the request's own; a disabled entry removes an inherited header of the same name. */
    val headers: List<KeyValue>,
    val collectionVars: List<KeyValue>,
    val folderVars: List<KeyValue>,
    val requestVars: List<KeyValue>,
    val preScripts: List<ScriptSource>,
    val postScripts: List<ScriptSource>,
    val testScripts: List<ScriptSource>,
) {
    /** URL with [baseUrl] prepended when the request URL is relative. Variables are left for the interpolator. */
    val url: String
        get() {
            val u = request.http?.url ?: return ""
            val base = baseUrl
            return if (base == null || u.contains("://") || u.startsWith("{{")) u else base.trimEnd('/') + "/" + u.trimStart('/')
        }

    /** Builds the variable stack for this request (FR-ENV-01). */
    fun variableContext(
        environment: Environment? = null,
        globals: Map<String, String> = emptyMap(),
        external: List<ExternalVariableSource> = emptyList(),
        dynamic: DynamicVariables = DynamicVariables(),
    ): VariableContext = VariableContext(external, dynamic).apply {
        setAll(Scope.GLOBAL, globals)
        setAll(Scope.COLLECTION, collectionVars)
        environment?.let { loadEnvironment(it) }
        setAll(Scope.FOLDER, folderVars)
        setAll(Scope.REQUEST, requestVars)
    }
}

object Inheritance {
    fun resolve(collection: LoadedCollection, requestPath: String): EffectiveRequest {
        val item = collection.find(requestPath) as? RequestItem ?: error("no such request: $requestPath")
        return resolve(collection.config, collection.folderChain(requestPath).map { it.path to it.meta }, requestPath, item.request)
    }

    fun resolve(config: CollectionConfig, folders: List<Pair<String, FolderMeta>>, path: String, request: Request): EffectiveRequest {
        // auth: request → folders (inner→outer) → collection
        var auth: AuthSpec = request.auth
        var origin = "request"
        if (auth is AuthSpec.Inherit) {
            val folder = folders.asReversed().firstOrNull { it.second.auth !is AuthSpec.Inherit }
            if (folder != null) { auth = folder.second.auth; origin = folder.first }
            else if (config.auth !is AuthSpec.Inherit) { auth = config.auth; origin = "collection" }
            else { auth = AuthSpec.NoAuth; origin = "none" }
        }

        val inherited = mergeHeaders(listOf(config.headers) + folders.map { it.second.headers })
        val own = request.http?.headers.orEmpty()
        val headers = mergeHeaders(listOf(inherited, own))

        fun scripts(pick: (lh.model.Scripts) -> String?): List<ScriptSource> = buildList {
            pick(config.scripts)?.let { add(ScriptSource("collection", it)) }
            folders.forEach { (p, m) -> pick(m.scripts)?.let { add(ScriptSource(p, it)) } }
            pick(request.scripts)?.let { add(ScriptSource("request", it)) }
        }

        return EffectiveRequest(
            path = path,
            request = request,
            baseUrl = config.baseUrl,
            auth = auth,
            authOrigin = origin,
            inheritedHeaders = inherited,
            headers = headers,
            collectionVars = config.vars,
            folderVars = folders.flatMap { it.second.vars },
            requestVars = request.vars,
            preScripts = scripts { it.pre },
            postScripts = scripts { it.post }.asReversed(),
            testScripts = scripts { it.tests }.asReversed(),
        )
    }

    /** Case-insensitive merge, later lists win; a disabled entry removes the header. Order of first appearance is kept. */
    fun mergeHeaders(lists: List<List<KeyValue>>): List<KeyValue> {
        val out = LinkedHashMap<String, KeyValue>()
        for (list in lists) for (kv in list) {
            val k = kv.key.lowercase()
            if (kv.enabled) out[k] = kv else out.remove(k)
        }
        return out.values.toList()
    }
}
