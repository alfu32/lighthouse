package lh.app.proto.mcp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import lh.exec.Direction
import lh.exec.ExecEvent
import lh.exec.ResolvedRequest
import lh.mcp.McpListener
import lh.mcp.McpMessageKind
import lh.mcp.McpPrompt
import lh.mcp.McpResource
import lh.mcp.McpResourceTemplate
import lh.mcp.McpRpcException
import lh.mcp.McpSchemaService
import lh.mcp.McpSession
import lh.mcp.McpTool

/**
 * What the MCP editor knows about the server: a live [McpSession] opened with the request exactly as a run would resolve
 * it (variables, inherited headers and auth, TLS policy), the server's tools, resources and prompts, and the session's
 * traffic for the log. No Swing here; the panel observes [state] and [traffic].
 */
class McpBrowserModel(
    private val scope: CoroutineScope,
    /** Automatic OAuth after a 401 (spec, WWW-Authenticate, TLS policy -> access token); null = report the 401 as is. */
    private val authorize: (suspend (lh.model.McpSpec, String?, lh.model.TlsPolicy?) -> String)? = null,
    private val resolve: suspend () -> ResolvedRequest,
) {
    data class State(
        val connecting: Boolean = false,
        val connected: Boolean = false,
        /** One line for the status label. */
        val status: String = "Not connected",
        val error: String? = null,
        /** Set when the connect failed because the server's certificate is not trusted. */
        val tlsFailure: lh.exec.TlsFailure? = null,
        val tools: List<McpTool> = emptyList(),
        val resources: List<McpResource> = emptyList(),
        val templates: List<McpResourceTemplate> = emptyList(),
        val prompts: List<McpPrompt> = emptyList(),
        val instructions: String? = null,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state
    private val _traffic = MutableStateFlow<List<ExecEvent.Message>>(emptyList())
    /** Every JSON-RPC message of the browsing session, both directions. */
    val traffic: StateFlow<List<ExecEvent.Message>> = _traffic

    private val lock = Mutex()
    private var session: McpSession? = null
    private var t0 = System.nanoTime()

    fun tool(name: String?): McpTool? = _state.value.tools.firstOrNull { it.name == name }
    fun prompt(name: String?): McpPrompt? = _state.value.prompts.firstOrNull { it.name == name }

    /** Connects (closing an earlier session) and loads everything the server lists. */
    fun connect(): Job = scope.launch(Dispatchers.IO) {
        lock.withLock {
            closeQuietly()
            _traffic.value = emptyList(); t0 = System.nanoTime()
            _state.value = State(connecting = true, status = "Connecting…")
            var endpoint: String? = null
            try {
                val resolved = resolve()
                val spec = resolved.request.mcp ?: throw IllegalStateException("not an MCP request")
                endpoint = spec.url
                val listener = object : McpListener {
                    override fun sent(kind: McpMessageKind, json: String) = add(Direction.OUT, json)
                    override fun received(kind: McpMessageKind, json: String) = add(Direction.IN, json)
                }
                var s = McpSession(spec, resolved.tls, listener)
                session = s
                runInterruptible {
                    val info = try { s.connect() } catch (e: lh.mcp.McpHttpException) {
                        // 401: discovery, registration and a token (a browser window for the authorization code grant), then one more attempt
                        val get = authorize
                        if (e.status != 401 || get == null || !spec.oauth.auto || spec.headers.any { it.enabled && it.key.equals("authorization", true) }) throw e
                        _state.value = State(connecting = true, status = "Authorizing…")
                        val token = try { kotlinx.coroutines.runBlocking { get(spec, e.wwwAuthenticate, resolved.tls) } }
                        catch (a: Exception) { throw IllegalStateException("HTTP 401 Unauthorized; automatic OAuth failed: ${a.message}", a) }
                        runCatching { s.close() }
                        s = McpSession(spec.copy(headers = spec.headers + lh.model.KeyValue("Authorization", "Bearer $token")), resolved.tls, listener)
                        session = s
                        s.connect()
                    }
                    val svc = McpSchemaService(s)
                    fun <T> listed(capability: String, load: () -> List<T>): List<T> =
                        if (!svc.supports(capability)) emptyList() else try { load() } catch (e: McpRpcException) { emptyList() }
                    val tools = listed("tools") { svc.tools() }
                    val resources = listed("resources") { svc.resources() }
                    val templates = listed("resources") { svc.resourceTemplates() }
                    val prompts = listed("prompts") { svc.prompts() }
                    _state.value = State(
                        connected = true,
                        status = "${info.name.ifEmpty { "MCP server" }} ${info.version}".trim() + "  ·  protocol ${info.protocolVersion}  ·  ${s.transportKind}" +
                            (s.sessionId?.let { "  ·  session $it" } ?: "") + "  ·  ${tools.size} tool(s), ${resources.size + templates.size} resource(s), ${prompts.size} prompt(s)",
                        tools = tools, resources = resources, templates = templates, prompts = prompts, instructions = info.instructions,
                    )
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                closeQuietly()
                val msg = (e.message ?: e::class.simpleName.orEmpty()).lineSequence().firstOrNull().orEmpty()
                _state.value = State(status = "Not connected", error = msg, tlsFailure = (e as? lh.app.proto.ResolveException)?.tls ?: lh.app.vm.TlsFailureLookup.find(e, endpoint))
            }
        }
    }

    fun disconnect(): Job = scope.launch(Dispatchers.IO) {
        lock.withLock { closeQuietly(); _state.update { State(status = "Disconnected", tools = it.tools, resources = it.resources, templates = it.templates, prompts = it.prompts) } }
    }

    private fun add(direction: Direction, json: String) {
        val m = ExecEvent.Message(direction, json.toByteArray(Charsets.UTF_8), (System.nanoTime() - t0) / 1_000_000)
        _traffic.update { (it + m).takeLast(2000) }
    }

    private fun closeQuietly() { session?.let { s -> runCatching { s.close() } }; session = null }

    /** Call when the editor goes away. */
    fun dispose() { scope.launch(Dispatchers.IO) { lock.withLock { closeQuietly() } } }
}

/**
 * The argument form: one row per top-level property of a JSON Schema, kept in step with the arguments JSON text.
 * Values are typed by the schema (numbers, booleans, nested JSON); an empty cell leaves the property out.
 */
object SchemaForm {
    class Row(val name: String, val type: String, val required: Boolean, val description: String, val value: String)

    private val pretty = Json { prettyPrint = true; prettyPrintIndent = "  " }

    private fun typeOf(p: JsonElement?): String {
        val o = p as? JsonObject ?: return ""
        return when (val t = o["type"]) {
            is JsonPrimitive -> t.content
            is JsonArray -> t.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.filter { it != "null" }.joinToString("|")
            else -> if (o["enum"] != null) "enum" else if (o["properties"] != null) "object" else ""
        }
    }

    /** Rows for [schema] with the current values of [arguments] (JSON object text); properties not in the schema come last. */
    fun rows(schema: JsonObject?, arguments: String): List<Row> {
        val args = runCatching { Json.parseToJsonElement(arguments.ifBlank { "{}" }) as? JsonObject }.getOrNull() ?: JsonObject(emptyMap())
        val props = schema?.get("properties") as? JsonObject ?: JsonObject(emptyMap())
        val required = (schema?.get("required") as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.toSet().orEmpty()
        fun text(e: JsonElement?): String = when (e) { null -> ""; is JsonPrimitive -> if (e is JsonNull) "null" else e.content; else -> e.toString() }
        val known = props.map { (k, p) ->
            val o = p as? JsonObject
            val enum = (o?.get("enum") as? JsonArray)?.joinToString(" | ") { text(it) }
            Row(k, typeOf(p), k in required, listOfNotNull((o?.get("description") as? JsonPrimitive)?.contentOrNull, enum?.let { "one of: $it" }).joinToString("  "), text(args[k]))
        }
        return known + args.filterKeys { it !in props }.map { (k, v) -> Row(k, "", false, "not in the schema", text(v)) }
    }

    /** The arguments JSON for [rows] (pretty-printed); empty values are left out. */
    fun json(rows: List<Row>): String = pretty.encodeToString(JsonObject.serializer(), JsonObject(buildMap {
        for (r in rows) {
            if (r.value.isEmpty()) continue
            put(r.name, typed(r.type, r.value))
        }
    }))

    private fun typed(type: String, v: String): JsonElement {
        val t = v.trim()
        val types = type.split('|')
        fun parsed() = runCatching { Json.parseToJsonElement(t) }.getOrNull()
        if ("string" in types && types.size == 1) return JsonPrimitive(v)
        if (t == "null") return JsonNull
        if (types.any { it == "integer" || it == "number" }) parsed()?.let { p -> if (p is JsonPrimitive && !p.isString && (p.longOrNull != null || p.doubleOrNull != null)) return p }
        if ("boolean" in types) (parsed() as? JsonPrimitive)?.takeIf { !it.isString && it.booleanOrNull != null }?.let { return it }
        if (types.any { it == "object" || it == "array" } || type.isEmpty() || type == "enum") parsed()?.let { p ->
            // untyped: only take structured values and literals as JSON; bare words stay strings
            if (p is JsonObject || p is JsonArray || (p is JsonPrimitive && !p.isString && (t.first().isDigit() || t.first() == '-' || t == "true" || t == "false"))) return p
        }
        return JsonPrimitive(v)
    }
}
