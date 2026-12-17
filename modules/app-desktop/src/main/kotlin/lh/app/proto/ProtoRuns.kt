package lh.app.proto

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import lh.app.vm.AppController
import lh.app.vm.Prepared
import lh.app.vm.RequestTabModel
import lh.exec.Capability
import lh.exec.Direction
import lh.exec.ExecEvent
import lh.exec.ProtocolEngine
import lh.exec.ResolvedRequest
import lh.model.Body
import lh.model.GraphQlSpec
import lh.model.GrpcSpec
import lh.model.HttpSpec
import lh.model.LhYaml
import lh.model.NetSpec
import lh.model.Request
import lh.model.Scripts
import lh.model.SseSpec
import lh.model.WebSocketSpec
import lh.runner.AuthApplier
import lh.runner.NoScriptHooks
import lh.runner.ScriptCall
import lh.runner.ScriptHooks
import lh.runner.ScriptOutcome
import lh.runner.ScriptPhase
import lh.runner.Plan
import lh.runner.RunEvent
import lh.runner.RunOptions
import lh.runner.Runner

/** The protocols a request can speak, in the order the "New request" menu offers them. */
object Protocols {
    data class Info(val id: String, val label: String, val badge: String)

    val all: List<Info> = listOf(
        Info("http", "HTTP", "HTTP"),
        Info("graphql", "GraphQL", "GQL"),
        Info("grpc", "gRPC", "gRPC"),
        Info("websocket", "WebSocket", "WS"),
        Info("sse", "Server-Sent Events (SSE)", "SSE"),
        Info("net", "TCP / UDP", "TCP"),
        Info("session", "Negotiation session (TCP / TLS / UDP)", "NEG"),
        Info("mcp", "MCP server", "MCP"),
        Info("ai", "LLM request", "AI"),
        Info("socketio", "Socket.IO", "SIO"),
        Info("soap", "SOAP", "SOAP"),
        Info("mqtt", "MQTT", "MQTT"),
        Info("sql", "SQL (JDBC)", "SQL"),
    )

    fun info(id: String): Info = all.firstOrNull { it.id == id } ?: Info(id, id, id.uppercase().take(5))

    /** Short label shown in the tab strip and the tree: the HTTP method, or the protocol (TCP/TLS/UDP for sockets). */
    fun badge(r: Request): String = when (r.protocol) {
        "http" -> r.http?.method.orEmpty()
        "net" -> r.net?.transport?.uppercase() ?: "TCP"
        else -> info(r.protocol).badge
    }

    /** An empty request of [protocol] in the YAML shape the runner reads (`protocol:` plus the matching block). */
    fun blank(protocol: String, name: String = "New request"): Request = when (protocol) {
        "graphql" -> Request(name = name, protocol = "graphql", graphql = GraphQlSpec(url = "", query = "query {\n  \n}\n"))
        "grpc" -> Request(name = name, protocol = "grpc", grpc = GrpcSpec(target = ""))
        "websocket" -> Request(name = name, protocol = "websocket", websocket = WebSocketSpec(url = ""))
        "sse" -> Request(name = name, protocol = "sse", sse = SseSpec(url = ""))
        "net" -> Request(name = name, protocol = "net", net = NetSpec(host = "", port = 0))
        "session" -> Request(name = name, protocol = "session", session = lh.model.SessionSpec(states = listOf(lh.model.SessionState("start"))))
        "mcp" -> Request(name = name, protocol = "mcp", mcp = lh.model.McpSpec())
        "ai" -> Request(name = name, protocol = "ai", ai = lh.model.AiSpec(messages = listOf(lh.model.AiMessage("user", ""))))
        "socketio" -> Request(name = name, protocol = "socketio", socketio = lh.model.SocketIoSpec(url = ""))
        "soap" -> Request(name = name, protocol = "soap", soap = lh.model.SoapSpec(url = ""))
        "mqtt" -> Request(name = name, protocol = "mqtt", mqtt = lh.model.MqttSpec(url = ""))
        "sql" -> Request(name = name, protocol = "sql", sql = lh.model.SqlSpec())
        else -> Request(name = name, http = HttpSpec(method = "GET", url = ""))
    }

    /** Where the request goes, for titles and "has the user typed anything" checks. */
    fun address(r: Request): String = when (r.protocol) {
        "graphql" -> r.graphql?.url.orEmpty()
        "grpc" -> r.grpc?.target.orEmpty()
        "websocket" -> r.websocket?.url.orEmpty()
        "sse" -> r.sse?.url.orEmpty()
        "net" -> r.net?.let { if (it.host.isBlank()) "" else "${it.host}:${it.port}" }.orEmpty()
        "session" -> r.session?.let { if (it.host.isBlank()) "" else "${it.host}:${it.port}" }.orEmpty()
        "mcp" -> r.mcp?.url.orEmpty()
        "ai" -> r.ai?.let { it.baseUrl.ifBlank { it.model } }.orEmpty()
        "socketio" -> r.socketio?.url.orEmpty()
        "soap" -> r.soap?.url.orEmpty()
        "mqtt" -> r.mqtt?.url.orEmpty()
        "sql" -> r.sql?.connection.orEmpty()
        else -> r.http?.url.orEmpty()
    }

    fun hasContent(r: Request): Boolean = address(r).isNotBlank() || (r.http?.body ?: Body.None) != Body.None
}

/** Creating request files of any protocol in a collection. */
object ProtoFiles {
    /** Creates `<name>.req.yaml` in [folder] holding an empty request of [protocol], in the shape `lh run` reads. */
    fun create(controller: AppController, root: java.nio.file.Path, folder: String, name: String, protocol: String = "http"): lh.storage.RequestItem {
        val item = controller.workspace.createRequest(root, folder, name)
        return if (protocol == "http") item else controller.workspace.saveRequest(root, item.path, Protocols.blank(protocol, name))
    }
}

/** Lets only the pre-request phase through: an interactive session runs the request's pre-request script, then connects. */
internal class PreRequestOnly(private val inner: ScriptHooks) : ScriptHooks {
    override suspend fun run(call: ScriptCall): ScriptOutcome = if (call.phase == ScriptPhase.PRE_REQUEST) inner.run(call) else ScriptOutcome.EMPTY
}

/** A request could not be resolved for an interactive session; [message] is one line. */
class ResolveException(message: String, /** Set when resolving failed on certificate trust (a token or discovery call of the auth setup). */ val tls: lh.exec.TlsFailure? = null) : RuntimeException(message)

/**
 * Bridges the protocol editors to the SAME runner pipeline `lh run` uses. One-shot runs go through [AppController.send]; this
 * object adds what the editors need on top: the unresolved-variable preview and the fully resolved request for an interactive
 * session (WebSocket, SSE), produced by the runner itself so inheritance, variables, secrets and auth cannot drift from a run.
 */
object ProtoRuns {
    /** Preview for the notice line: which `{{variables}}` of the protocol block are not defined. Nothing is sent. */
    fun preview(controller: AppController, tab: RequestTabModel): Prepared {
        // a SQL request also uses the variables of its inherited connection (collection / folder Database settings)
        val draft = if (tab.draft.protocol == "sql") runCatching { controller.effective(tab).request }.getOrDefault(tab.draft) else tab.draft
        val vars = controller.frozenVariables(tab)
        val text = runCatching { LhYaml.encode(Request.serializer(), draft.copy(scripts = Scripts(), docs = null)) }.getOrDefault("")
        val r = vars.interpolate(text)
        val kp = controller.secrets.session(tab.collectionRoot) != null
        val unresolved = (r.unresolved + r.cyclic).filterNot { kp && it.startsWith("kp:", ignoreCase = true) }.toSet()
        return Prepared(ResolvedRequest(draft, emptyMap()), unresolved, r.secretsUsed.toSet(), emptyList())
    }

    /**
     * The request exactly as the runner would hand it to the protocol engine: inherited headers/auth/variables applied,
     * `{{...}}` (incl. `{{kp:...}}`) interpolated, file references made absolute, auth headers added, TLS policy attached.
     * Runs the runner with a capturing engine, so nothing touches the network (except an OAuth token fetch, as in a run).
     * Scripts are not run unless [preScripts] (the collection must be trusted, see [AppController.scriptsAllowed]): then only the
     * PRE-REQUEST scripts run, as in a send, and their console output is passed to [onLog]. A session has no single response for the others.
     */
    suspend fun resolve(controller: AppController, tab: RequestTabModel, preScripts: Boolean = false, onLog: (String) -> Unit = {}): ResolvedRequest {
        val root = tab.collectionRoot
        val protocol = tab.draft.protocol
        var captured: ResolvedRequest? = null
        var failure: String? = null
        var trust: lh.exec.TlsFailure? = null
        val capture = object : ProtocolEngine {
            override val id = protocol
            override val capabilities = emptySet<Capability>()
            override fun execute(request: ResolvedRequest): Flow<ExecEvent> = flow { captured = request; emit(ExecEvent.Completed) }
        }
        val rootKey = root?.toString().orEmpty()
        val envName = root?.let(controller.workspace::activeEnvironmentName)
        val (collection, item) = controller.draftCollection(tab)
        val bare = item.copy(request = item.request.copy(assertions = emptyList()))
        val environment = controller.sessionVars.overlay(controller.activeEnvironment(tab), rootKey, envName)
        val options = RunOptions(
            environmentName = envName, vars = controller.sessionVars.runtime(), globals = controller.sessionVars.globals(), secretGlobals = controller.sessionVars.secretGlobalNames(),
            scriptsTrusted = preScripts, secretProviders = controller.secrets.providers(root),
            tlsApp = controller.tls.appLayer(), proxyOverrides = controller.proxy.overrides,   // app-level TLS settings must reach protocol sessions too
        )
        try {
            Runner(mapOf(protocol to capture), if (preScripts) PreRequestOnly(controller.scripts.hooks { call, outcome -> controller.sessionVars.record(rootKey, envName, call, outcome) }) else NoScriptHooks, AuthApplier(controller.oauth.runtime(controller.oauthKey(root))))
                .run(Plan(collection.copy(items = replace(collection.items, bare)), listOf(bare)), environment, options) { ev ->
                    if (ev is RunEvent.Exec && (ev.event as? ExecEvent.Log)?.level == "console") onLog((ev.event as ExecEvent.Log).text)
                    if (ev is RunEvent.Exec) (ev.event as? ExecEvent.Failed)?.let { if (failure == null) { failure = it.error; trust = it.tls } }
                }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e
        } catch (e: Exception) { failure = failure ?: oneLine(e.message ?: e.toString()) }
        return captured ?: throw ResolveException(oneLine(failure ?: "the request could not be resolved"), trust)
    }

    private fun replace(items: List<lh.storage.Item>, item: lh.storage.RequestItem): List<lh.storage.Item> = items.map { i ->
        when {
            i is lh.storage.RequestItem && i.path == item.path -> item
            i is lh.storage.FolderItem -> i.copy(children = replace(i.children, item))
            else -> i
        }
    }

    /** Errors render as one line everywhere in the protocol editors. */
    fun oneLine(s: String): String = s.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" — ").take(400)
}

/** One row of a live frame list (WebSocket frames, SSE events, gRPC messages, socket chunks, subscription events). */
class FrameRow(
    val direction: Direction,
    val atMs: Long,
    val bytes: ByteArray,
    /** Null for binary frames. */
    val text: String?,
    val type: String = "",
    val id: String = "",
) {
    val size: Int get() = bytes.size
    val preview: String get() = (text ?: bytes.take(48).joinToString(" ") { "%02x".format(it) }).replace('\n', ' ').replace('\r', ' ').take(400)
    fun matches(query: String): Boolean = query.isBlank() || preview.contains(query, true) || text?.contains(query, true) == true || type.contains(query, true)

    companion object {
        fun of(m: ExecEvent.Message, type: String = "", id: String = ""): FrameRow = FrameRow(m.direction, m.atMs, m.payload, textOf(m.payload), type, id)

        /** UTF-8 text when the bytes decode cleanly and hold no control characters other than whitespace. */
        fun textOf(b: ByteArray): String? {
            val s = try {
                Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(b)).toString()
            } catch (_: java.nio.charset.CharacterCodingException) { return null }
            return if (s.any { it < ' ' && it != '\n' && it != '\r' && it != '\t' }) null else s
        }
    }
}
