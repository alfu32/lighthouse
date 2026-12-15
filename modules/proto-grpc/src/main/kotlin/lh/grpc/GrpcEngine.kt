package lh.grpc

import com.google.protobuf.DynamicMessage
import io.grpc.CallOptions
import io.grpc.ClientCall
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.Status
import java.net.ConnectException
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import lh.exec.Capability
import lh.exec.Direction
import lh.exec.ExecEvent
import lh.exec.HttpResponse
import lh.exec.ProtocolEngine
import lh.exec.ResolvedRequest
import lh.exec.Timings

/**
 * gRPC engine (id `grpc`) executing [lh.model.Request.grpc]. Unary, server-, client-streaming and bidi calls over the
 * pure-Java okhttp transport, schema from `.proto` files or server reflection, dynamic protobuf messages with JSON I/O.
 *
 * ### Event mapping
 * | gRPC                         | [ExecEvent]                                                                              |
 * |------------------------------|------------------------------------------------------------------------------------------|
 * | call begins                  | `Started(requestName)`, then `Log(info, "gRPC <service>/<method> (<KIND>) -> <target>")` |
 * | each request message sent    | `Message(OUT, <JSON, UTF-8>, atMs)`; after the last one `Sent(<serialized protobuf bytes>)` |
 * | response headers             | `Log(info, "response headers\n<name: value>...")` (`-bin` values base64)                 |
 * | each response message        | `Message(IN, <JSON, UTF-8>, atMs)`, `atMs` = ms since the call started                   |
 * | trailers                     | `Log(info, "trailers\n<name: value>...")` (only when non-empty)                          |
 * | final status                 | `Response(HttpResponse)`: `status` = gRPC status code number (0 = OK), `statusText` = code name, `headers` = response headers + trailers + `grpc-status`/`grpc-message` (merged, for reports; `trailers` holds the trailer part alone), `body` = the response JSON (one message) or a JSON array (several), `timings.ttfbMs` = first header/message, `timings.totalMs` = whole call; then `Completed` |
 * | transport failure            | `Failed(error)` (no `Response`): UNAVAILABLE/DEADLINE_EXCEEDED with no response headers, bad input, schema errors |
 *
 * A non-OK status that the *server* returned (NOT_FOUND, INVALID_ARGUMENT, …) is a `Response` with `status != 0`, not
 * a `Failed`, mirroring how HTTP 4xx/5xx are `Response`s. Cancelling the collecting coroutine cancels the call
 * (`ClientCall.cancel`) and shuts the channel down. Request metadata values are never logged.
 */
class GrpcEngine(private val schemas: GrpcSchemaService = GrpcSchemaService()) : ProtocolEngine {
    override val id: String = "grpc"
    override val capabilities: Set<Capability> = setOf(Capability.STREAMING)

    private sealed interface Item {
        data class Headers(val md: Metadata, val atMs: Long) : Item
        data class Msg(val msg: DynamicMessage, val atMs: Long) : Item
        data class Close(val status: Status, val trailers: Metadata, val atMs: Long) : Item
    }

    override fun execute(request: ResolvedRequest): Flow<ExecEvent> = flow {
        emit(ExecEvent.Started(request.request.name))
        val spec = request.request.grpc
        if (spec == null) { emit(ExecEvent.Failed("request has no gRPC specification")); return@flow }
        if (spec.service.isBlank() || spec.method.isBlank()) {
            emit(ExecEvent.Failed("gRPC service and method are required")); return@flow
        }
        val t0 = System.nanoTime()
        fun elapsed() = (System.nanoTime() - t0) / 1_000_000

        var channel: ManagedChannel? = null
        var call: ClientCall<DynamicMessage, DynamicMessage>? = null
        var finished = false
        try {
            channel = try { GrpcChannels.open(spec, request.tls) } catch (e: Exception) {
                emit(ExecEvent.Failed("Invalid gRPC request: ${e.message}", e)); return@flow
            }
            // the runner logs this itself when it resolved the policy
            if (request.tls == null && spec.insecureSkipVerify && GrpcChannels.endpoint(spec).tls) {
                emit(ExecEvent.Log("warn", lh.model.TlsPolicy.VERIFY_DISABLED_WARNING))
            }
            val ch = channel
            val schema = try {
                withContext(Dispatchers.IO) {
                    if (spec.useReflection || spec.protoFiles.isEmpty()) schemas.loadReflection(ch, spec)
                    else schemas.loadProtos(spec.protoFiles, spec.importPaths)
                }
            } catch (e: GrpcSchemaException) { emit(ExecEvent.Failed(e.message ?: "schema error", e)); return@flow }
            val pm = try { schema.method(spec.service, spec.method) } catch (e: GrpcSchemaException) {
                emit(ExecEvent.Failed(e.message ?: "unknown method", e)); return@flow
            }
            val json = ProtoJson(schema)
            val clientStreaming = pm.isClientStreaming
            val texts = spec.messages.ifEmpty { listOf("{}") }
            val outgoing = try { texts.map { json.parse(pm.inputType, it) } } catch (e: GrpcSchemaException) {
                emit(ExecEvent.Failed(e.message ?: "invalid request message", e)); return@flow
            }
            val toSend = if (clientStreaming) outgoing else outgoing.take(1)
            val kind = pm.info().kind
            emit(ExecEvent.Log("info", "gRPC ${pm.service.fullName}/${pm.name} ($kind) -> ${spec.target}"))
            if (!clientStreaming && outgoing.size > 1) {
                emit(ExecEvent.Log("warn", "${outgoing.size} request messages given but $kind sends one; using the first"))
            }

            val inbox = Channel<Item>(Channel.UNLIMITED)
            var opts = CallOptions.DEFAULT
            spec.deadlineMs?.let { opts = opts.withDeadlineAfter(it, TimeUnit.MILLISECONDS) }
            val c = ch.newCall(dynamicMethod(pm), opts)
            call = c
            c.start(object : ClientCall.Listener<DynamicMessage>() {
                override fun onHeaders(headers: Metadata) { inbox.trySend(Item.Headers(headers, elapsed())) }
                override fun onMessage(message: DynamicMessage) { inbox.trySend(Item.Msg(message, elapsed())); c.request(1) }
                override fun onClose(status: Status, trailers: Metadata) {
                    inbox.trySend(Item.Close(status, trailers, elapsed())); inbox.close()
                }
            }, GrpcChannels.metadata(spec.metadata))
            c.request(1)

            var sentBytes = 0L
            for (m in toSend) {
                c.sendMessage(m)
                sentBytes += m.serializedSize
                emit(ExecEvent.Message(Direction.OUT, json.print(m).toByteArray(Charsets.UTF_8), elapsed()))
            }
            c.halfClose()
            emit(ExecEvent.Sent(sentBytes))

            val received = ArrayList<ByteArray>()
            var receivedBytes = 0L
            var headers: Metadata? = null
            var firstAt = -1L
            for (item in inbox) {
                when (item) {
                    is Item.Headers -> {
                        headers = item.md
                        if (firstAt < 0) firstAt = item.atMs
                        emit(ExecEvent.Log("info", "response headers\n" + render(item.md)))
                    }
                    is Item.Msg -> {
                        if (firstAt < 0) firstAt = item.atMs
                        val bytes = json.print(item.msg).toByteArray(Charsets.UTF_8)
                        received += bytes
                        receivedBytes += item.msg.serializedSize
                        emit(ExecEvent.Message(Direction.IN, bytes, item.atMs))
                    }
                    is Item.Close -> {
                        finished = true
                        val s = item.status
                        val transportFailure = headers == null && received.isEmpty() &&
                            (s.code == Status.Code.UNAVAILABLE || s.code == Status.Code.DEADLINE_EXCEEDED)
                        if (transportFailure) {
                            val (host, port) = GrpcChannels.peer(spec)
                            emit(lh.tls.TlsErrors.failedEvent(s.asRuntimeException(), host, port, describe(s)).let { f -> if (f.tls != null) f.copy(cause = s.cause) else ExecEvent.Failed(describe(s), s.cause) })
                            return@flow
                        }
                        if (item.trailers.keys().isNotEmpty()) emit(ExecEvent.Log("info", "trailers\n" + render(item.trailers)))
                        val hdrs = ArrayList<Pair<String, String>>()
                        headers?.let { hdrs += pairs(it) }
                        val trl = ArrayList(pairs(item.trailers))
                        if ((hdrs + trl).none { it.first == "grpc-status" }) trl += "grpc-status" to s.code.value().toString()
                        if (s.description != null && (hdrs + trl).none { it.first == "grpc-message" }) trl += "grpc-message" to s.description!!
                        hdrs += trl
                        val body = when (received.size) {
                            0 -> ByteArray(0)
                            1 -> received[0]
                            else -> received.joinToString(",", "[", "]") { String(it, Charsets.UTF_8) }.toByteArray(Charsets.UTF_8)
                        }
                        val ttfb = if (firstAt < 0) item.atMs else firstAt
                        emit(ExecEvent.Response(HttpResponse(
                            status = s.code.value(), statusText = s.code.name, headers = hdrs, body = body,
                            timings = Timings(ttfbMs = ttfb, totalMs = item.atMs), sizeBytes = receivedBytes, trailers = trl,
                        )))
                        emit(ExecEvent.Completed)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val (host, port) = runCatching { GrpcChannels.peer(spec) }.getOrDefault("" to -1)
            emit(lh.tls.TlsErrors.failedEvent(e, host.ifEmpty { null }, port, describe(e)))
        } finally {
            if (!finished) call?.cancel("cancelled by client", null)
            channel?.shutdownNow()
        }
    }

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
            c is SSLException || c?.cause is SSLException -> "TLS error: ${(c as? SSLException ?: c.cause)!!.message}"
            c is ConnectException || c?.cause is ConnectException -> "Connection failed: ${c.message ?: c.cause?.message}"
            else -> "gRPC ${s.code.name}" + (detail?.let { ": $it" } ?: "") + (c?.message?.let { " ($it)" } ?: "")
        }
    }

    private fun describe(e: Throwable): String = when (e) {
        is SSLException -> "TLS error: ${e.message}"
        is ConnectException -> "Connection failed: ${e.message}"
        else -> "gRPC error: ${e.message ?: e::class.simpleName}"
    }
}
