package lh.graphql

import graphql.language.OperationDefinition
import graphql.parser.Parser
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put
import lh.exec.Capability
import lh.exec.ExecEvent
import lh.exec.ProtocolEngine
import lh.exec.ResolvedRequest
import lh.http.HttpEngine
import lh.model.Body
import lh.model.GraphQlSpec
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import lh.vars.Scope
import lh.vars.VariableContext
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * `graphql` protocol engine (FR-GQL-01..02). Queries and mutations are one HTTP POST through [HttpEngine] (so TLS, proxy,
 * redirects, timings and cookies behave as for plain HTTP); subscriptions stream over WebSocket (`graphql-transport-ws`,
 * legacy `graphql-ws`) or SSE and emit one [ExecEvent.Message] (IN) per result.
 *
 * Inputs: `request.graphql` (required). If the runner also supplies `request.http`, its headers are merged in (that is
 * where auth-derived headers such as `Authorization` arrive) and its `options` (timeout, TLS, proxy) apply to queries.
 * `{{var}}` placeholders left in the spec are resolved from [ResolvedRequest.variables].
 */
class GraphQlEngine(
    private val config: GraphQlEngineConfig = GraphQlEngineConfig(),
) : ProtocolEngine, AutoCloseable {
    override val id: String = "graphql"
    override val capabilities: Set<Capability> = setOf(Capability.STREAMING, Capability.SCRIPT_HOOKS, Capability.MOCKABLE)

    private val ownsHttp = config.http == null
    private val http: HttpEngine by lazy { config.http ?: HttpEngine() }
    private val subClient: OkHttpClient by lazy {
        config.subscriptionClient ?: OkHttpClient.Builder().also { lh.http.applyResolver(it, lh.net.ProxyContext.resolver) }
            .also { lh.tls.OkHttpTls.apply(it, lh.model.TlsPolicy.DEFAULT) }
            .connectTimeout(config.connectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(30, TimeUnit.SECONDS)
            .build()
    }

    override fun close() { if (ownsHttp) (http as? AutoCloseable)?.close() }

    override fun execute(request: ResolvedRequest): Flow<ExecEvent> = flow {
        emit(ExecEvent.Started(request.request.name))
        val raw = request.request.graphql
        if (raw == null) { emit(ExecEvent.Failed("Request '${request.request.name}' has no graphql section")); return@flow }
        val ctx = VariableContext().setAll(Scope.RUNTIME, request.variables)
        val unresolved = LinkedHashSet<String>()
        fun i(s: String): String { val r = ctx.interpolate(s); unresolved += r.unresolved; return r.text }

        val spec = raw.copy(
            url = i(raw.url), query = i(raw.query), variables = i(raw.variables),
            operationName = raw.operationName?.let { i(it) }?.ifBlank { null },
        )
        if (unresolved.isNotEmpty()) emit(ExecEvent.Log("warn", "unresolved variable(s): ${unresolved.joinToString(", ")}"))
        if (spec.url.isBlank()) { emit(ExecEvent.Failed("GraphQL request has no url")); return@flow }
        if (spec.query.isBlank()) { emit(ExecEvent.Failed("GraphQL request has an empty query")); return@flow }

        val variables: JsonElement = try {
            if (spec.variables.isBlank()) JsonObject(emptyMap()) else gqlJson.parseToJsonElement(spec.variables).also {
                require(it is JsonObject || it is JsonNull) { "variables must be a JSON object" }
            }
        } catch (e: Exception) {
            emit(ExecEvent.Failed("invalid variables JSON: ${e.message?.lineSequence()?.first()}")); return@flow
        }

        val operation = try { selectOperation(spec.query, spec.operationName) } catch (e: GraphQlException) {
            emit(ExecEvent.Failed(e.message ?: "invalid GraphQL document")); return@flow
        }

        val payload = buildJsonObject {
            put("query", spec.query)
            if (variables !is JsonNull) put("variables", variables)
            val opName = spec.operationName ?: operation?.name
            if (!opName.isNullOrBlank() && operationCount(spec.query) > 1) put("operationName", opName)
        }
        val headers: List<KeyValue> = (request.request.http?.headers.orEmpty() + spec.headers.map { it.copy(key = i(it.key), value = i(it.value)) })
            .filter { it.enabled && it.key.isNotBlank() }

        if (operation?.operation == OperationDefinition.Operation.SUBSCRIPTION) {
            emit(ExecEvent.Log("info", "subscription over ${spec.subscriptionTransport}"))
            val params = SubscriptionParams(spec.url, headers.map { it.key to it.value }, payload)
            // subscriptions follow the same trust policy as queries (FR-TLS)
            val subClient = try {
                request.tls?.let { p -> subClient.newBuilder().also { lh.tls.OkHttpTls.apply(it, p) }.build() } ?: subClient
            } catch (e: IllegalArgumentException) { emit(ExecEvent.Failed(e.message ?: "invalid TLS settings")); return@flow }
            val stream = when (spec.subscriptionTransport.lowercase()) {
                "sse", "graphql-sse" -> Transports.sse(subClient, params, config.maxSubscriptionEvents, config.subscriptionTimeoutMs)
                "graphql-ws", "subscriptions-transport-ws" -> Transports.webSocket(subClient, params, true, config.maxSubscriptionEvents, config.subscriptionTimeoutMs)
                "graphql-transport-ws", "ws" -> Transports.webSocket(subClient, params, false, config.maxSubscriptionEvents, config.subscriptionTimeoutMs)
                else -> { emit(ExecEvent.Failed("unknown subscription transport '${spec.subscriptionTransport}'")); return@flow }
            }
            stream.collect { emit(it) }
            return@flow
        }

        val bodyText = payload.toString()
        val httpSpec = (request.request.http ?: HttpSpec(url = spec.url)).copy(
            method = "POST",
            url = spec.url,
            headers = listOf(KeyValue("Content-Type", "application/json"), KeyValue("Accept", "application/graphql-response+json, application/json"))
                .filter { d -> headers.none { it.key.equals(d.key, true) } } + headers,
            query = emptyList(), pathParams = emptyList(),
            body = Body.Text("application/json", bodyText),
        )
        http.execute(ResolvedRequest(Request(name = request.request.name, protocol = "http", http = httpSpec), request.variables, request.tls)).collect { e ->
            when (e) {
                is ExecEvent.Started -> {}
                is ExecEvent.Response -> {
                    emit(e)
                    reportErrors(e.response.body)?.let { emit(ExecEvent.Log("warn", it)) }
                }
                else -> emit(e)
            }
        }
    }

    private fun reportErrors(body: ByteArray): String? {
        val obj = try { gqlJson.parseToJsonElement(body.toString(Charsets.UTF_8)) as? JsonObject } catch (e: Exception) { null } ?: return null
        val errors = obj["errors"] as? JsonArray ?: return null
        if (errors.isEmpty()) return null
        val msgs = errors.mapNotNull { ((it as? JsonObject)?.get("message") as? JsonPrimitive)?.contentOrNull }
        return "GraphQL errors (${errors.size}): " + msgs.joinToString("; ").take(500)
    }

    private fun operationCount(query: String): Int =
        runCatching { Parser().parseDocument(query).definitions.count { it is OperationDefinition } }.getOrDefault(1)

    /** The operation that will run, or null when the document does not parse (the server then reports the syntax error). */
    private fun selectOperation(query: String, name: String?): OperationDefinition? {
        val doc = try { Parser().parseDocument(query) } catch (e: Exception) { return null }
        val ops = doc.definitions.filterIsInstance<OperationDefinition>()
        if (ops.isEmpty()) throw GraphQlException("document contains no operation")
        if (name != null) return ops.firstOrNull { it.name == name } ?: throw GraphQlException("operation '$name' not found; available: ${ops.mapNotNull { it.name }.joinToString(", ")}")
        if (ops.size > 1) throw GraphQlException("document has ${ops.size} operations; set operationName (${ops.mapNotNull { it.name }.joinToString(", ")})")
        return ops.single()
    }
}
