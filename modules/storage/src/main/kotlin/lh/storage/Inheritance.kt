package lh.storage

import lh.model.AuthSpec
import lh.model.Body
import lh.model.Environment
import lh.model.KeyValue
import lh.model.Request
import lh.vars.DynamicVariables
import lh.vars.ExternalVariableSource
import lh.vars.Scope
import lh.vars.VariableContext
import lh.vars.VariableStack

/** A script together with where it was declared (for error messages and console prefixes). */
data class ScriptSource(val origin: String, val code: String)

/** A value together with the level that defined it: "request", a folder path, "collection" or "none". */
data class Sourced<T>(val value: T, val origin: String)

/**
 * A request with collection and folder settings applied (FR-WS-05).
 *
 * Execution order contract (02 FR-JS-01): [preScripts] run outer→inner (collection, folders, request);
 * [postScripts] and [testScripts] run inner→outer (request, folders, collection).
 */
data class EffectiveRequest(
    val path: String,
    val request: Request,
    /** The effective base for relative URLs: the collection `baseUrl` followed by the folder fragments, composed by [BaseUrls.compose]. */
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
    /**
     * Effective HTTP body: the request's own body, or, when it has none and [lh.model.HttpSpec.inheritBody] is set,
     * the nearest folder/collection default ([defaultBody]). [Body.None] otherwise.
     */
    val body: Body = Body.None,
    /** Where [body] came from: "request", a folder path, "collection" or "none". */
    val bodyOrigin: String = "none",
    /** The nearest default body a request could inherit (explicit [Body.None] stops the walk), or null when no level defines one. */
    val defaultBody: Body? = null,
    val defaultBodyOrigin: String? = null,
    /** Query parameters inherited from collection and folders only. */
    val inheritedQuery: List<KeyValue> = emptyList(),
    /** Effective HTTP query: inherited defaults not overridden by the request, then the request's own entries (enabled and disabled). */
    val query: List<KeyValue> = emptyList(),
    /** Effective [headers] with the level that defined each (UI "inherited from ..." badges). */
    val sourcedHeaders: List<Sourced<KeyValue>> = emptyList(),
    /** Enabled variables after precedence request > inner folder > outer folder > collection, one entry per name, with origin. */
    val sourcedVars: List<Sourced<KeyValue>> = emptyList(),
    /** Enabled effective [query] entries with origin. */
    val sourcedQuery: List<Sourced<KeyValue>> = emptyList(),
    /**
     * SQL requests only: the connection and options with the collection and folder defaults applied, and where each value came from
     * (null for other protocols). [request] already carries this merged spec, so everything that sends the request uses it.
     */
    val sql: EffectiveSql? = null,
) {
    /** URL with [baseUrl] prepended when the request URL is relative. Variables are left for the interpolator. */
    val url: String
        get() {
            val u = ProtocolInheritance.url(request) ?: return ""
            val base = baseUrl
            return if (base == null || !ProtocolInheritance.usesBaseUrl(request.protocol) || BaseUrls.isAbsolute(u)) u
            else BaseUrls.join(base, u)
        }

    /**
     * Builds the variable stack for this request (FR-ENV-01) through the shared [VariableStack] builder: the same code the
     * runner uses. [collectionOverride] replaces the collection scope when scripts changed it during a run.
     */
    fun variableContext(
        environment: Environment? = null,
        globals: Map<String, String> = emptyMap(),
        external: List<ExternalVariableSource> = emptyList(),
        dynamic: DynamicVariables = DynamicVariables(),
        runtime: Map<String, String> = emptyMap(),
        iterationData: Map<String, String> = emptyMap(),
        collectionOverride: List<KeyValue>? = null,
        secretNames: Set<String> = emptySet(),
    ): VariableContext = VariableStack.build(
        globals = globals,
        collection = collectionOverride ?: collectionVars,
        environment = environment?.vars.orEmpty(),
        folder = folderVars,
        request = requestVars,
        runtime = runtime,
        iterationData = iterationData,
        secretNames = secretNames,
        external = external,
        dynamic = dynamic,
    )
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

        val levels: List<Pair<String, Level>> =
            listOf("collection" to Level(config.headers, config.query, config.vars, config.body)) +
                folders.map { (p, m) -> p to Level(m.headers, m.query, m.vars, m.body) }

        val inherited = mergeHeaders(levels.map { it.second.headers })
        val own = ProtocolInheritance.ownHeaders(request)
        val headers = mergeHeaders(listOf(inherited, own))
        val sourcedHeaders = mergeSourced(levels.map { (o, l) -> o to l.headers } + ("request" to own)) { it.lowercase() }

        // body: only meaningful for HTTP requests that opt in with inheritBody
        val default = levels.asReversed().firstOrNull { it.second.body != null }
        val spec = request.http
        val (body, bodyOrigin) = when {
            spec == null -> Body.None to "none"
            spec.body !is Body.None -> spec.body to "request"
            spec.inheritBody && default != null -> default.second.body!! to default.first
            else -> Body.None to "none"
        }

        // query: inherited defaults (outer→inner by name) minus names the request itself defines, then the request's own
        val inheritedQuery = mergeKeyed(levels.map { it.second.query }) { it }
        val ownQuery = spec?.query.orEmpty()
        val ownNames = ownQuery.mapTo(HashSet()) { it.key }
        val query = inheritedQuery.filterNot { it.key in ownNames } + ownQuery
        val sourcedQuery = mergeSourced(levels.map { (o, l) -> o to l.query } + ("request" to ownQuery), appendOwn = true) { it }

        // vars: request > inner folder > outer folder > collection (disabled entries are ignored, as at run time)
        val sourcedVars = LinkedHashMap<String, Sourced<KeyValue>>()
        (levels.map { (o, l) -> o to l.vars } + ("request" to request.vars)).forEach { (o, vars) ->
            vars.filter { it.enabled }.forEach { sourcedVars[it.key] = Sourced(it, o) }
        }

        fun scripts(pick: (lh.model.Scripts) -> String?): List<ScriptSource> = buildList {
            pick(config.scripts)?.let { add(ScriptSource("collection", it)) }
            folders.forEach { (p, m) -> pick(m.scripts)?.let { add(ScriptSource(p, it)) } }
            pick(request.scripts)?.let { add(ScriptSource("request", it)) }
        }

        val sqlEffective = if (request.protocol == "sql" && request.sql != null) SqlInheritance.effective(request, config, folders) else null

        return EffectiveRequest(
            path = path,
            request = if (sqlEffective != null) request.copy(sql = sqlEffective.spec) else request,
            baseUrl = BaseUrls.compose(listOf(config.baseUrl) + folders.map { it.second.baseUrl }),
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
            body = body,
            bodyOrigin = bodyOrigin,
            defaultBody = default?.second?.body,
            defaultBodyOrigin = default?.first,
            inheritedQuery = inheritedQuery,
            query = query,
            sourcedHeaders = sourcedHeaders,
            sourcedVars = sourcedVars.values.toList(),
            sourcedQuery = sourcedQuery,
            sql = sqlEffective,
        )
    }

    private data class Level(val headers: List<KeyValue>, val query: List<KeyValue>, val vars: List<KeyValue>, val body: Body?)

    /** Later lists win per normalised key; a disabled entry removes the key. Order of first appearance is kept. */
    private fun mergeKeyed(lists: List<List<KeyValue>>, norm: (String) -> String): List<KeyValue> {
        val out = LinkedHashMap<String, KeyValue>()
        for (list in lists) for (kv in list) {
            val k = norm(kv.key)
            if (kv.enabled) out[k] = kv else out.remove(k)
        }
        return out.values.toList()
    }

    /**
     * [mergeKeyed] that remembers the defining level. With [appendOwn] the last level (the request) keeps every enabled entry,
     * so repeated query names survive; inherited entries it names are dropped.
     */
    private fun mergeSourced(levels: List<Pair<String, List<KeyValue>>>, appendOwn: Boolean = false, norm: (String) -> String): List<Sourced<KeyValue>> {
        val out = LinkedHashMap<String, Sourced<KeyValue>>()
        val inherited = if (appendOwn) levels.dropLast(1) else levels
        for ((origin, list) in inherited) for (kv in list) {
            val k = norm(kv.key)
            if (kv.enabled) out[k] = Sourced(kv, origin) else out.remove(k)
        }
        if (!appendOwn) return out.values.toList()
        val (ownOrigin, own) = levels.last()
        val names = own.mapTo(HashSet()) { norm(it.key) }
        return out.filterKeys { it !in names }.values.toList() + own.filter { it.enabled }.map { Sourced(it, ownOrigin) }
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
