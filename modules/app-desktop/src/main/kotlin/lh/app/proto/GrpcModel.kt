package lh.app.proto

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import lh.app.vm.RequestTabModel
import lh.exec.ResolvedRequest
import lh.grpc.GrpcMethodInfo
import lh.grpc.GrpcSchema
import lh.grpc.GrpcSchemaService
import lh.grpc.GrpcSession
import lh.grpc.GrpcSessionException
import lh.grpc.GrpcState
import lh.model.GrpcSpec

/** gRPC editor state (no Swing): the loaded service schema (proto files or server reflection), pickers and sample messages. */
class GrpcModel(
    private val tab: RequestTabModel,
    private val scope: CoroutineScope,
    /** The request as the runner would send it: target interpolated, proto paths absolute, metadata with auth. */
    private val resolve: suspend () -> ResolvedRequest,
    private val service: GrpcSchemaService = GrpcSchemaService(),
    /** Applies `{{variables}}` to message text typed into the composer. */
    private val interpolate: (String) -> String = { it },
    /** What the response viewer's notes show for a finished interactive call (unresolved variables, warnings). */
    private val prepared: () -> lh.app.vm.Prepared = { lh.app.vm.Prepared(ResolvedRequest(tab.draft, emptyMap()), emptySet(), emptySet(), emptyList()) },
    private val newSession: (GrpcSpec, lh.model.TlsPolicy?) -> GrpcSession = { g, tls -> GrpcSession(g, tls, service) },
) {
    sealed interface SchemaState {
        data object None : SchemaState
        data class Loading(val source: String) : SchemaState
        class Ready(val schema: GrpcSchema, val methods: List<GrpcMethodInfo>, val source: String) : SchemaState
        data class Failed(val message: String, /** Set when the load failed on certificate trust. */ val tls: lh.exec.TlsFailure? = null) : SchemaState
    }

    private val _schema = MutableStateFlow<SchemaState>(SchemaState.None)
    val schema: StateFlow<SchemaState> = _schema
    private var loadJob: Job? = null

    private val spec: GrpcSpec get() = tab.draft.grpc ?: GrpcSpec(target = "")
    private val ready: SchemaState.Ready? get() = _schema.value as? SchemaState.Ready

    /** Loads services from the request's proto files, or from the server by reflection when `useReflection` is set. */
    fun load(): Job {
        loadJob?.cancel()
        val source = if (spec.useReflection) "reflection" else "proto files"
        _schema.value = SchemaState.Loading(source)
        return scope.launch(Dispatchers.IO) {
            var endpoint: String? = null
            _schema.value = try {
                val resolved = resolve()
                val g = resolved.request.grpc ?: throw ResolveException("the request has no grpc section")
                endpoint = g.target
                if (g.useReflection && g.target.isBlank()) throw ResolveException("enter the target (host:port) first")
                if (!g.useReflection && g.protoFiles.isEmpty()) throw ResolveException("add a .proto file, or switch to 'Use reflection'")
                val s = service.load(g, resolved.tls)
                val methods = service.listMethods(s)
                SchemaState.Ready(s, methods, if (g.useReflection) "reflection on ${g.target}" else "${g.protoFiles.size} proto file(s)").also { adoptDefaults(methods) }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) { SchemaState.Failed(ProtoRuns.oneLine(e.message ?: e.toString()), (e as? ResolveException)?.tls ?: lh.app.vm.TlsFailureLookup.find(e, endpoint)) }
        }.also { loadJob = it }
    }

    /** A freshly loaded schema fills in the service/method when the request names none (or one that does not exist). */
    private fun adoptDefaults(methods: List<GrpcMethodInfo>) {
        val user = methods.filterNot { it.service.startsWith("grpc.reflection.") }.ifEmpty { methods }
        val cur = spec
        if (user.isEmpty() || user.any { it.service == cur.service && it.method == cur.method }) return
        val pick = user.firstOrNull { it.service == cur.service } ?: user.first()
        tab.update { r -> r.copy(grpc = r.grpc?.copy(service = pick.service, method = pick.method)) }
    }

    fun services(): List<String> = ready?.methods?.map { it.service }?.distinct().orEmpty()

    fun methods(service: String = spec.service): List<GrpcMethodInfo> = ready?.methods?.filter { it.service == service }.orEmpty()

    fun selected(): GrpcMethodInfo? = ready?.methods?.firstOrNull { it.service == spec.service && it.method == spec.method }

    /** True when the selected method takes a stream of request messages (client or bidi streaming). */
    fun clientStreaming(): Boolean = selected()?.clientStreaming == true

    /** A request message with every field present, as pretty JSON; null without a schema or selected method. */
    fun sample(): String? {
        val s = ready ?: return null
        val m = selected() ?: return null
        return runCatching { service.sampleRequestJson(s.schema, m.service, m.method) }.getOrNull()
    }

    /** Replaces message [index] (or the only one) with a generated sample. Returns false when nothing could be generated. */
    fun generateSample(index: Int = 0): Boolean {
        val json = sample() ?: return false
        tab.update { r ->
            val g = r.grpc ?: return@update r
            val list = g.messages.ifEmpty { listOf("{}") }.toMutableList()
            list[index.coerceIn(0, list.lastIndex)] = json
            r.copy(grpc = g.copy(messages = list))
        }
        return true
    }

    // ---- interactive call (client-streaming and bidi) ---------------------------------------------------------------------

    private val _call = MutableStateFlow<GrpcState>(GrpcState.Idle)
    /** State of the interactive call; [GrpcState.Idle] when none was opened. */
    val call: StateFlow<GrpcState> = _call
    private val _callError = MutableStateFlow<String?>(null)
    /** Last problem of the interactive call as one line (could not open, message refused); null when there is none. */
    val callError: StateFlow<String?> = _callError
    private val _callTlsFailure = MutableStateFlow<lh.exec.TlsFailure?>(null)
    /** Set when opening the call failed on certificate trust (the editor then offers "Trust this certificate" and retries). */
    val callTlsFailure: StateFlow<lh.exec.TlsFailure?> = _callTlsFailure

    @Volatile private var session: GrpcSession? = null
    private var callJob: Job? = null

    /** An interactive call is possible for methods that stream requests; unary and server-streaming methods are sent in one go. */
    fun canInteract(): Boolean = clientStreaming()

    /** True while an interactive call is running (opened and not yet closed by the server or the client). */
    val callOpen: Boolean get() = _call.value.let { it is GrpcState.Open || it is GrpcState.Connecting }

    /**
     * Opens the call: the request is resolved through the runner pipeline (variables, inherited metadata and auth, TLS policy)
     * and a [GrpcSession] is started. Nothing is sent until [sendMessage]. Frames go to the tab's live list (the response panel
     * shows them), the final status, headers and trailers become the tab's response when the call ends.
     */
    fun openCall(): Job {
        callJob?.cancel(); session?.cancel(); session = null
        tab.clearLive(); _callError.value = null; _callTlsFailure.value = null
        _call.value = GrpcState.Connecting
        return scope.launch(Dispatchers.IO) {
            val resolved = try { resolve() } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) { failCall(e.message ?: e.toString()); return@launch }
            val g = resolved.request.grpc
            if (g == null || g.target.isBlank()) { failCall("enter the target (host:port) first"); return@launch }
            val s = newSession(g, resolved.tls)
            session = s
            // Frames reach the live list through an asynchronous collector; `shown` lets the end of the call deliver
            // whatever the collector has not got to yet, so the last message is never lost when the watchers are cancelled.
            val shownLock = Any(); var lastShown: lh.exec.ExecEvent.Message? = null
            fun show(e: lh.exec.ExecEvent.Message) = synchronized(shownLock) { tab.appendLive(e); lastShown = e }
            fun showRest() = synchronized(shownLock) {
                val recent = s.events.replayCache.filterIsInstance<lh.exec.ExecEvent.Message>()
                val from = lastShown?.let { last -> recent.indexOfLast { it === last } + 1 } ?: 0
                for (i in from until recent.size) { tab.appendLive(recent[i]); lastShown = recent[i] }
            }
            val watchers = listOf(
                launch { s.events.collect { e -> if (e is lh.exec.ExecEvent.Message) synchronized(shownLock) { if (lastShown !== e) show(e) } } },
                launch { s.state.collect { if (session === s) _call.value = it } },   // a replaced call must not overwrite its successor's state
            )
            try {
                try { s.start() } catch (e: GrpcSessionException) {
                    if (session !== s) return@launch
                    _callError.value = ProtoRuns.oneLine(e.message ?: "could not open the call")
                    // the state watcher is asynchronous and is cancelled below: settle the state here so it never stays at Connecting
                    _call.value = s.state.value.takeIf { it is GrpcState.Failed } ?: GrpcState.Failed(_callError.value!!)
                    val tls = s.events.replayCache.filterIsInstance<lh.exec.ExecEvent.Failed>().lastOrNull()?.tls ?: lh.app.vm.TlsFailureLookup.find(e, g.target)
                    _callTlsFailure.value = tls
                    tab.setResponse(lh.app.vm.ResponseState.Failed(_callError.value!!, prepared(), tls))
                    return@launch
                }
                s.awaitEnd()
                // the flows are asynchronous: settle on what the session itself finished with
                val end = s.state.value
                if (session !== s) return@launch
                watchers.forEach { it.cancel() }; watchers.forEach { it.join() }
                showRest()
                _call.value = end
                when (end) {
                    is GrpcState.Closed -> tab.setResponse(lh.app.vm.ResponseState.Done(lh.app.vm.ResponseViews.from(end.response, logs(s)), prepared()))
                    is GrpcState.Failed -> {
                        _callError.value = ProtoRuns.oneLine(end.error)
                        val tls = s.events.replayCache.filterIsInstance<lh.exec.ExecEvent.Failed>().lastOrNull()?.tls
                        _callTlsFailure.value = tls
                        tab.setResponse(lh.app.vm.ResponseState.Failed(_callError.value!!, prepared(), tls))
                    }
                    else -> Unit
                }
            } finally {
                watchers.forEach { it.cancel() }
                s.cancel()
            }
        }.also { callJob = it }
    }

    private fun logs(s: GrpcSession): List<String> = s.events.replayCache.filterIsInstance<lh.exec.ExecEvent.Log>().map { it.text }

    private fun failCall(message: String) {
        val m = ProtoRuns.oneLine(message)
        _callError.value = m; _call.value = GrpcState.Failed(m)
        tab.setResponse(lh.app.vm.ResponseState.Failed(m, prepared()))
    }

    /** Sends [json] (with `{{variables}}` applied) as the next request message. False, with [callError] set, when it was refused. */
    fun sendMessage(json: String): Boolean {
        val s = session
        if (s == null || _call.value !is GrpcState.Open) { _callError.value = "No open call: open the call before sending."; return false }
        val ok = s.send(interpolate(json))
        _callError.value = if (ok) null else s.events.replayCache.filterIsInstance<lh.exec.ExecEvent.Log>().lastOrNull { it.level == "warn" }?.text?.let { ProtoRuns.oneLine(it) } ?: "The message was not sent."
        return ok
    }

    /** Sends saved message [index] of the request. */
    fun sendSaved(index: Int): Boolean { val m = spec.messages.getOrNull(index) ?: return false; return sendMessage(m) }

    /** Tells the server no more messages follow. The call ends when the server finishes. */
    fun halfClose() { session?.halfClose() }

    /** Aborts the call; the status shows as CANCELLED. */
    fun cancelCall() { session?.cancel() }

    fun close() { loadJob?.cancel(); callJob?.cancel(); session?.cancel() }
}
