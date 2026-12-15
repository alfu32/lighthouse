package lh.grpc

import com.google.protobuf.DynamicMessage
import io.grpc.CallOptions
import io.grpc.ClientCall
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.Status
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import lh.exec.Direction
import lh.exec.ExecEvent
import lh.exec.HttpResponse
import lh.exec.Timings
import lh.model.GrpcSpec
import lh.model.TlsPolicy

/** Lifecycle of a [GrpcSession]. */
sealed interface GrpcState {
    data object Idle : GrpcState
    data object Connecting : GrpcState
    /** The call is running; [halfClosed] once the client announced it will send no more messages. */
    data class Open(val kind: CallKind, val halfClosed: Boolean) : GrpcState
    /** The server finished the call (any status, OK or not); [response] holds status, headers and trailers. */
    data class Closed(val response: HttpResponse) : GrpcState
    /** Could not run the call at all (schema, transport, TLS) or the client cancelled it. */
    data class Failed(val error: String) : GrpcState
}

class GrpcSessionException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * One interactive gRPC call, for client-streaming and bidirectional methods whose messages are sent one at a time:
 * [start] opens the call, [send] writes a request message (JSON), [halfClose] says no more are coming, [cancel] aborts.
 * It is to [GrpcEngine] what `WebSocketSession` is to the WebSocket engine and publishes the same [ExecEvent]s on [events],
 * in the same shape (Log, Message OUT/IN with `atMs` since [start], then `Response` and `Completed` when the server closes the
 * call, or `Failed`). The final [HttpResponse] keeps response headers and trailers apart in `trailers` (see [HttpResponse.trailers]).
 *
 * Schema: proto files or reflection, as in the engine. Messages are validated against the method's input type when sent.
 */
class GrpcSession(
    private val spec: GrpcSpec,
    private val tls: TlsPolicy? = null,
    private val schemas: GrpcSchemaService = GrpcSchemaService(),
) {
    private val lock = Any()
    private val _events = MutableSharedFlow<ExecEvent>(replay = 1000, extraBufferCapacity = 200_000)
    private val _state = MutableStateFlow<GrpcState>(GrpcState.Idle)
    private val ended = CompletableDeferred<Unit>()

    val events: SharedFlow<ExecEvent> = _events.asSharedFlow()
    val state: StateFlow<GrpcState> = _state.asStateFlow()

    @Volatile private var channel: ManagedChannel? = null
    @Volatile private var call: ClientCall<DynamicMessage, DynamicMessage>? = null
    @Volatile private var json: ProtoJson? = null
    @Volatile private var inputType: com.google.protobuf.Descriptors.Descriptor? = null
    @Volatile private var kind: CallKind = CallKind.BIDI
    @Volatile private var halfClosed = false
    @Volatile private var terminal = false
    @Volatile private var headers: Metadata? = null
    @Volatile private var t0 = 0L
    @Volatile private var firstAt = -1L
    @Volatile private var received = 0
    @Volatile private var receivedBytes = 0L
    private val receivedJson = ArrayList<ByteArray>()

    private fun elapsed() = (System.nanoTime() - t0) / 1_000_000
    private fun emit(e: ExecEvent) { _events.tryEmit(e) }

    /** Loads the schema and starts the call. Throws [GrpcSessionException] (after publishing `Failed`) when that is impossible. */
    suspend fun start() {
        synchronized(lock) {
            check(_state.value is GrpcState.Idle) { "session already used: ${_state.value}" }
            _state.value = GrpcState.Connecting
            t0 = System.nanoTime()
        }
        emit(ExecEvent.Started(spec.method))
        try {
            if (spec.service.isBlank() || spec.method.isBlank()) throw GrpcSessionException("gRPC service and method are required")
            val ch = try { GrpcChannels.open(spec, tls) } catch (e: Exception) { throw GrpcSessionException("Invalid gRPC request: ${e.message}", e) }
            channel = ch
            if (tls == null && spec.insecureSkipVerify && GrpcChannels.endpoint(spec).tls) emit(ExecEvent.Log("warn", TlsPolicy.VERIFY_DISABLED_WARNING))
            val schema = try {
                withContext(Dispatchers.IO) {
                    if (spec.useReflection || spec.protoFiles.isEmpty()) schemas.loadReflection(ch, spec)
                    else schemas.loadProtos(spec.protoFiles, spec.importPaths)
                }
            } catch (e: GrpcSchemaException) { throw GrpcSessionException(e.message ?: "schema error", e) }
            val pm = try { schema.method(spec.service, spec.method) } catch (e: GrpcSchemaException) { throw GrpcSessionException(e.message ?: "unknown method", e) }
            json = ProtoJson(schema); inputType = pm.inputType; kind = pm.info().kind
            emit(ExecEvent.Log("info", "gRPC ${pm.service.fullName}/${pm.name} ($kind) -> ${spec.target}"))
            var opts = CallOptions.DEFAULT
            spec.deadlineMs?.let { opts = opts.withDeadlineAfter(it, TimeUnit.MILLISECONDS) }
            val c = ch.newCall(dynamicMethod(pm), opts)
            call = c
            c.start(object : ClientCall.Listener<DynamicMessage>() {
                override fun onHeaders(headers: Metadata) {
                    this@GrpcSession.headers = headers
                    if (firstAt < 0) firstAt = elapsed()
                    emit(ExecEvent.Log("info", "response headers\n" + render(headers)))
                }
                override fun onMessage(message: DynamicMessage) {
                    val at = elapsed()
                    if (firstAt < 0) firstAt = at
                    val bytes = json!!.print(message).toByteArray(Charsets.UTF_8)
                    synchronized(receivedJson) { receivedJson += bytes }
                    received++; receivedBytes += message.serializedSize
                    emit(ExecEvent.Message(Direction.IN, bytes, at))
                    c.request(1)
                }
                override fun onClose(status: Status, trailers: Metadata) = finish(status, trailers)
            }, GrpcChannels.metadata(spec.metadata))
            c.request(1)
            _state.value = GrpcState.Open(kind, halfClosed = false)
        } catch (e: GrpcSessionException) {
            fail(e.message ?: "gRPC error"); throw e
        } catch (e: Exception) {
            val m = "gRPC error: ${e.message ?: e::class.simpleName}"
            fail(m, e); throw GrpcSessionException(m, e)
        }
    }

    /**
     * Sends one request message given as JSON. False (and a warning in the log) when the call is not open, the client already
     * half-closed, or the text is not valid for the method's input type.
     */
    fun send(messageJson: String): Boolean {
        val c = call
        val st = _state.value
        if (c == null || st !is GrpcState.Open || halfClosed) { emit(ExecEvent.Log("warn", "message not sent: the call is not open for sending")); return false }
        val msg = try { json!!.parse(inputType!!, messageJson) } catch (e: GrpcSchemaException) {
            emit(ExecEvent.Log("warn", "message not sent: ${e.message}")); return false
        }
        return try {
            c.sendMessage(msg)
            emit(ExecEvent.Message(Direction.OUT, json!!.print(msg).toByteArray(Charsets.UTF_8), elapsed()))
            true
        } catch (e: IllegalStateException) { emit(ExecEvent.Log("warn", "message not sent: ${e.message}")); false }
    }

    /** Tells the server no more request messages follow; the call ends when the server finishes. */
    fun halfClose() {
        val c = call ?: return
        synchronized(lock) {
            if (halfClosed || terminal) return
            halfClosed = true
            val st = _state.value
            if (st is GrpcState.Open) _state.value = st.copy(halfClosed = true)
        }
        try { c.halfClose() } catch (_: IllegalStateException) { }
        emit(ExecEvent.Log("info", "half-closed: no more request messages"))
    }

    /** Aborts the call (CANCELLED). Safe to call at any time, also after the call ended. */
    fun cancel() {
        if (terminal) { shutdown(); return }
        call?.cancel("cancelled by client", null)
        if (call == null) fail("cancelled")
    }

    suspend fun awaitEnd() = ended.await()

    private fun finish(status: Status, trailers: Metadata) {
        val at = elapsed()
        synchronized(lock) { if (terminal) return; terminal = true }
        val hdr = headers
        val noReply = hdr == null && received == 0 && (status.code == Status.Code.UNAVAILABLE || status.code == Status.Code.DEADLINE_EXCEEDED)
        if (noReply) {
            val (host, port) = runCatching { GrpcChannels.peer(spec) }.getOrDefault("" to -1)
            val f = lh.tls.TlsErrors.failedEvent(status.asRuntimeException(), host, port, describe(status))
            val ev = if (f.tls != null) f.copy(cause = status.cause) else ExecEvent.Failed(describe(status), status.cause)
            _state.value = GrpcState.Failed(ev.error); emit(ev); done(); return
        }
        if (trailers.keys().isNotEmpty()) emit(ExecEvent.Log("info", "trailers\n" + render(trailers)))
        val hdrs = ArrayList<Pair<String, String>>()
        hdr?.let { hdrs += pairs(it) }
        val trl = ArrayList(pairs(trailers))
        if ((hdrs + trl).none { it.first == "grpc-status" }) trl += "grpc-status" to status.code.value().toString()
        if (status.description != null && (hdrs + trl).none { it.first == "grpc-message" }) trl += "grpc-message" to status.description!!
        hdrs += trl
        val parts = synchronized(receivedJson) { receivedJson.toList() }
        val body = when (parts.size) {
            0 -> ByteArray(0)
            1 -> parts[0]
            else -> parts.joinToString(",", "[", "]") { String(it, Charsets.UTF_8) }.toByteArray(Charsets.UTF_8)
        }
        val response = HttpResponse(
            status = status.code.value(), statusText = status.code.name, headers = hdrs, body = body,
            timings = Timings(ttfbMs = if (firstAt < 0) at else firstAt, totalMs = at), sizeBytes = receivedBytes, trailers = trl,
        )
        _state.value = GrpcState.Closed(response)
        emit(ExecEvent.Response(response)); emit(ExecEvent.Completed)
        done()
    }

    private fun fail(error: String, cause: Throwable? = null) {
        synchronized(lock) { if (terminal) return; terminal = true }
        _state.value = GrpcState.Failed(error)
        emit(ExecEvent.Failed(error, cause))
        done()
    }

    private fun done() { shutdown(); ended.complete(Unit) }

    private fun shutdown() { channel?.let { c -> runCatching { c.shutdownNow() } } }

    private fun pairs(md: Metadata): List<Pair<String, String>> = md.keys().flatMap { k ->
        if (k.endsWith("-bin")) {
            val key = Metadata.Key.of(k, Metadata.BINARY_BYTE_MARSHALLER)
            (md.getAll(key) ?: emptyList()).map { k to Base64.getEncoder().encodeToString(it) }
        } else {
            (md.getAll(Metadata.Key.of(k, Metadata.ASCII_STRING_MARSHALLER)) ?: emptyList()).map { k to it }
        }
    }

    private fun render(md: Metadata) = pairs(md).joinToString("\n") { "${it.first}: ${it.second}" }

    private fun describe(s: Status): String {
        val c = s.cause
        val detail = s.description?.takeIf { it.isNotBlank() }
        return when {
            c is javax.net.ssl.SSLException || c?.cause is javax.net.ssl.SSLException -> "TLS error: ${(c as? javax.net.ssl.SSLException ?: c.cause)!!.message}"
            c is java.net.ConnectException || c?.cause is java.net.ConnectException -> "Connection failed: ${c.message ?: c.cause?.message}"
            else -> "gRPC ${s.code.name}" + (detail?.let { ": $it" } ?: "") + (c?.message?.let { " ($it)" } ?: "")
        }
    }
}
