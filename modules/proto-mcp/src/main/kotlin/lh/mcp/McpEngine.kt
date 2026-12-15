package lh.mcp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import lh.exec.Capability
import lh.exec.Direction
import lh.exec.ExecEvent
import lh.exec.HttpResponse
import lh.exec.ProtocolEngine
import lh.exec.ResolvedRequest
import lh.exec.Timings
import lh.model.McpSpec
import lh.tls.TlsErrors
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.util.concurrent.atomic.AtomicLong

/**
 * `mcp` protocol engine (FR-MCP): an MCP client for testing MCP servers. One run = connect, `initialize`, one operation,
 * optional listening time, session termination.
 *
 * ExecEvent mapping:
 *  - `Started`; `Log("info", ...)` for the connection (server name/version, protocol revision, session id, transport).
 *  - every JSON-RPC message we send: `Sent(bytes)` + `Message(OUT, json)`.
 *  - server notifications (progress, `list_changed`, log messages...) and server requests (`roots/list`,
 *    `sampling/createMessage`, `elicitation/create`): `Message(IN, json)`. Responses to our own requests are not Messages.
 *  - `Response`: status 200 with the JSON-RPC `result` as body (`statusText` "OK (tool error)" when a tool result has
 *    `isError: true`); a JSON-RPC error gives status 400/404/500 with body `{"error":{code,message,data}}`, followed by
 *    `Failed("MCP error <code>: <message>")` unless the spec says `failOnError: false`. Response headers carry
 *    `mcp-protocol-version`, `mcp-session-id`, `mcp-server`, `mcp-transport`.
 *  - `Log("warn", ...)` for argument-schema violations found before `tools/call`.
 *  - terminal: `Completed` or `Failed`.
 */
class McpEngine(private val clientFactory: ((ResolvedRequest) -> OkHttpClient)? = null) : ProtocolEngine {
    constructor() : this(null)

    override val id: String = "mcp"
    override val capabilities: Set<Capability> = setOf(Capability.STREAMING, Capability.INTERACTIVE)

    override fun execute(request: ResolvedRequest): Flow<ExecEvent> = channelFlow {
        send(ExecEvent.Started(request.request.name))
        val spec = request.request.mcp
        if (spec == null) { send(ExecEvent.Failed("Request '${request.request.name}' has no mcp section")); return@channelFlow }
        val t0 = System.nanoTime()
        fun ms() = (System.nanoTime() - t0) / 1_000_000
        val out = this
        val sentBytes = AtomicLong()
        val listener = object : McpListener {
            override fun sent(kind: McpMessageKind, json: String) {
                val bytes = json.toByteArray(Charsets.UTF_8)
                sentBytes.addAndGet(bytes.size.toLong())
                out.trySend(ExecEvent.Sent(bytes.size.toLong())); out.trySend(ExecEvent.Message(Direction.OUT, bytes, ms()))
            }
            override fun received(kind: McpMessageKind, json: String) {
                if (kind == McpMessageKind.NOTIFICATION || kind == McpMessageKind.SERVER_REQUEST) out.trySend(ExecEvent.Message(Direction.IN, json.toByteArray(Charsets.UTF_8), ms()))
            }
            override fun log(level: String, text: String) { out.trySend(ExecEvent.Log(level, text)) }
        }
        val session = try { McpSession(spec, request.tls, listener, clientFactory?.invoke(request)) }
        catch (e: Exception) { send(ExecEvent.Failed("mcp: ${e.message ?: e::class.simpleName}", e)); return@channelFlow }
        val canceller = launch { try { awaitCancellation() } finally { session.close() } }
        // The terminal event goes out last, after the session is closed (its termination is part of the run's log).
        val terminal: ExecEvent = try {
            runInterruptible(Dispatchers.IO) { run(spec, session, request, out, ::ms) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            failure(spec, request, e)
        } finally {
            canceller.cancel()
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { session.close() }
        }
        send(terminal)
    }.buffer(kotlinx.coroutines.channels.Channel.UNLIMITED)

    private fun failure(spec: McpSpec, request: ResolvedRequest, e: Throwable): ExecEvent.Failed {
        if (e is McpHttpException && e.status == 401) {
            val hint = try {
                val info = McpAuthDiscovery(request.tls).discover(spec.url, e.wwwAuthenticate)
                "The server requires OAuth authorization: ${info.describe()}. Configure `auth: {type: oauth2, config: {grant_type: authorization_code, " +
                    "authorization_url, access_token_url, client_id, client_auth_method: none, resource}}` on the request, its folder or the collection."
            } catch (d: Exception) { "The server requires authorization; OAuth discovery found nothing usable (${d.message}). Add an Authorization header or an `auth` block." }
            return ExecEvent.Failed("mcp: HTTP 401 Unauthorized. $hint", e)
        }
        if (e is IllegalArgumentException) return ExecEvent.Failed("mcp: ${e.message}", e)
        val u = spec.url.toHttpUrlOrNull()
        return TlsErrors.failedEvent(e, u?.host, u?.port ?: -1, "mcp: ${McpHttp.describe(e)}")
    }

    private fun run(spec: McpSpec, session: McpSession, request: ResolvedRequest, out: ProducerScope<ExecEvent>, ms: () -> Long): ExecEvent {
        val server = session.connect()
        val connectMs = ms()
        out.trySend(ExecEvent.Log("info", "connected to ${server.name.ifEmpty { "MCP server" }} ${server.version}".trim() +
            " (protocol ${server.protocolVersion}, transport ${session.transportKind}${session.sessionId?.let { ", session $it" } ?: ""})"))
        if (spec.listenMs > 0) session.listen()
        val headers = buildList {
            add("content-type" to "application/json")
            add("mcp-protocol-version" to server.protocolVersion)
            session.sessionId?.let { add("mcp-session-id" to it) }
            add("mcp-server" to "${server.name}/${server.version}")
            add("mcp-transport" to session.transportKind)
        }
        fun response(status: Int, text: String, body: String) =
            ExecEvent.Response(HttpResponse(status, text, headers, body.toByteArray(Charsets.UTF_8), Timings(connectMs = connectMs, ttfbMs = ms(), totalMs = ms())))

        val op = spec.operation.trim()
        val result: JsonElement = try {
            if (op == "initialize") server.raw else {
                val params = params(spec, session, out)
                session.request(op, params)
            }
        } catch (e: McpRpcException) {
            val status = when (e.code) { -32601, -32002 -> 404; -32700, -32600, -32602 -> 400; else -> 500 }
            out.trySend(response(status, "MCP error ${e.code}", buildJsonObject { put("error", e.errorObject) }.toString()))
            if (spec.listenMs > 0) session.pump(spec.listenMs)
            return if (spec.failOnError) ExecEvent.Failed(e.message!!) else ExecEvent.Completed
        }
        val toolError = ((result as? JsonObject)?.get("isError") as? JsonPrimitive)?.booleanOrNull == true
        if (toolError) out.trySend(ExecEvent.Log("warn", "the tool reported an error (isError: true)"))
        if (spec.listenMs > 0) session.pump(spec.listenMs)
        out.trySend(response(200, if (toolError) "OK (tool error)" else "OK", result.toString()))
        return ExecEvent.Completed
    }

    /** JSON-RPC params for the operation; `tools/call` first validates the arguments against the tool's input schema (warnings only). */
    private fun params(spec: McpSpec, session: McpSession, out: ProducerScope<ExecEvent>): JsonObject? {
        spec.params?.takeIf { it.isNotBlank() }?.let { return obj(it, "mcp.params") }
        fun need(v: String?, what: String) = v?.takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("${spec.operation} needs mcp.$what")
        return when (spec.operation.trim()) {
            "ping" -> null
            "tools/list", "resources/list", "resources/templates/list", "prompts/list" -> spec.cursor?.takeIf { it.isNotEmpty() }?.let { buildJsonObject { put("cursor", it) } }
            "tools/call" -> {
                val name = need(spec.name, "name")
                val args = spec.arguments?.takeIf { it.isNotBlank() }?.let { obj(it, "mcp.arguments") } ?: JsonObject(emptyMap())
                if (spec.validateArguments) validate(session, name, args, out)
                buildJsonObject { put("name", name); put("arguments", args); putJsonObject("_meta") { put("progressToken", "lh-${System.nanoTime().toString(36)}") } }
            }
            "resources/read", "resources/subscribe", "resources/unsubscribe" -> buildJsonObject { put("uri", need(spec.uri, "uri")) }
            "prompts/get" -> buildJsonObject {
                put("name", need(spec.name, "name"))
                spec.arguments?.takeIf { it.isNotBlank() }?.let { put("arguments", obj(it, "mcp.arguments")) }
            }
            "completion/complete" -> buildJsonObject {
                putJsonObject("ref") {
                    if (!spec.name.isNullOrBlank()) { put("type", "ref/prompt"); put("name", spec.name) }
                    else { put("type", "ref/resource"); put("uri", need(spec.uri, "name or mcp.uri")) }
                }
                putJsonObject("argument") { put("name", need(spec.argumentName, "argumentName")); put("value", spec.argumentValue.orEmpty()) }
            }
            "logging/setLevel" -> buildJsonObject { put("level", need(spec.level, "level")) }
            "" -> throw IllegalArgumentException("mcp.operation is empty")
            else -> null
        }
    }

    private fun validate(session: McpSession, name: String, args: JsonObject, out: ProducerScope<ExecEvent>) {
        val tool = try { McpSchemaService(session).tools().firstOrNull { it.name == name } }
        catch (e: McpRpcException) { out.trySend(ExecEvent.Log("warn", "arguments not validated: tools/list failed (${e.message})")); return }
        if (tool == null) { out.trySend(ExecEvent.Log("warn", "the server does not list a tool named '$name'; calling it anyway")); return }
        McpSchemaService.validate(tool, args).forEach { out.trySend(ExecEvent.Log("warn", "arguments do not match the input schema of '$name': $it")) }
    }

    private fun obj(text: String, what: String): JsonObject = try {
        mcpJson.parseToJsonElement(text) as? JsonObject ?: throw IllegalArgumentException("$what must be a JSON object")
    } catch (e: kotlinx.serialization.SerializationException) { throw IllegalArgumentException("$what is not valid JSON: ${e.message?.lineSequence()?.firstOrNull()}") }
}
