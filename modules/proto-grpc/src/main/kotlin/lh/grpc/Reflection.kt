package lh.grpc

import com.google.protobuf.ByteString
import com.google.protobuf.DescriptorProtos.FileDescriptorProto
import com.google.protobuf.Descriptors.FileDescriptor
import io.grpc.Channel
import io.grpc.ClientInterceptors
import io.grpc.Metadata
import io.grpc.Status
import io.grpc.stub.MetadataUtils
import io.grpc.stub.StreamObserver
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** gRPC server reflection client: tries `grpc.reflection.v1`, falls back to `v1alpha` on UNIMPLEMENTED. */
internal object Reflection {
    private const val TIMEOUT_S = 15L

    private sealed interface Reply {
        data class Services(val names: List<String>) : Reply
        data class Files(val protos: List<ByteString>) : Reply
        data class Error(val code: Int, val message: String) : Reply
        data class Closed(val status: Status) : Reply
    }

    private abstract class Session : AutoCloseable {
        val replies = LinkedBlockingQueue<Reply>()
        abstract fun send(kind: Int, arg: String)
        override fun close() {}

        fun ask(kind: Int, arg: String): Reply {
            send(kind, arg)
            return replies.poll(TIMEOUT_S, TimeUnit.SECONDS)
                ?: throw GrpcSchemaException("Reflection timed out after ${TIMEOUT_S}s")
        }
    }

    private const val LIST = 0
    private const val BY_SYMBOL = 1
    private const val BY_NAME = 2

    private fun v1(ch: Channel): Session = object : Session() {
        private val out = io.grpc.reflection.v1.ServerReflectionGrpc.newStub(ch)
            .serverReflectionInfo(object : StreamObserver<io.grpc.reflection.v1.ServerReflectionResponse> {
                override fun onNext(r: io.grpc.reflection.v1.ServerReflectionResponse) {
                    replies.add(when (r.messageResponseCase) {
                        io.grpc.reflection.v1.ServerReflectionResponse.MessageResponseCase.LIST_SERVICES_RESPONSE ->
                            Reply.Services(r.listServicesResponse.serviceList.map { it.name })
                        io.grpc.reflection.v1.ServerReflectionResponse.MessageResponseCase.FILE_DESCRIPTOR_RESPONSE ->
                            Reply.Files(r.fileDescriptorResponse.fileDescriptorProtoList)
                        io.grpc.reflection.v1.ServerReflectionResponse.MessageResponseCase.ERROR_RESPONSE ->
                            Reply.Error(r.errorResponse.errorCode, r.errorResponse.errorMessage)
                        else -> Reply.Error(-1, "unsupported reflection response")
                    })
                }
                override fun onError(t: Throwable) { replies.add(Reply.Closed(Status.fromThrowable(t))) }
                override fun onCompleted() { replies.add(Reply.Closed(Status.OK)) }
            })
        override fun send(kind: Int, arg: String) {
            val b = io.grpc.reflection.v1.ServerReflectionRequest.newBuilder()
            when (kind) { LIST -> b.setListServices(arg); BY_SYMBOL -> b.setFileContainingSymbol(arg); else -> b.setFileByFilename(arg) }
            out.onNext(b.build())
        }
        override fun close() { runCatching { out.onCompleted() } }
    }

    private fun v1alpha(ch: Channel): Session = object : Session() {
        private val out = io.grpc.reflection.v1alpha.ServerReflectionGrpc.newStub(ch)
            .serverReflectionInfo(object : StreamObserver<io.grpc.reflection.v1alpha.ServerReflectionResponse> {
                override fun onNext(r: io.grpc.reflection.v1alpha.ServerReflectionResponse) {
                    replies.add(when (r.messageResponseCase) {
                        io.grpc.reflection.v1alpha.ServerReflectionResponse.MessageResponseCase.LIST_SERVICES_RESPONSE ->
                            Reply.Services(r.listServicesResponse.serviceList.map { it.name })
                        io.grpc.reflection.v1alpha.ServerReflectionResponse.MessageResponseCase.FILE_DESCRIPTOR_RESPONSE ->
                            Reply.Files(r.fileDescriptorResponse.fileDescriptorProtoList)
                        io.grpc.reflection.v1alpha.ServerReflectionResponse.MessageResponseCase.ERROR_RESPONSE ->
                            Reply.Error(r.errorResponse.errorCode, r.errorResponse.errorMessage)
                        else -> Reply.Error(-1, "unsupported reflection response")
                    })
                }
                override fun onError(t: Throwable) { replies.add(Reply.Closed(Status.fromThrowable(t))) }
                override fun onCompleted() { replies.add(Reply.Closed(Status.OK)) }
            })
        override fun send(kind: Int, arg: String) {
            val b = io.grpc.reflection.v1alpha.ServerReflectionRequest.newBuilder()
            when (kind) { LIST -> b.setListServices(arg); BY_SYMBOL -> b.setFileContainingSymbol(arg); else -> b.setFileByFilename(arg) }
            out.onNext(b.build())
        }
        override fun close() { runCatching { out.onCompleted() } }
    }

    /** Blocking; call off the UI/main thread. [only] restricts the schema to one service (plus dependencies). */
    fun fetch(channel: Channel, metadata: Metadata, only: String? = null): GrpcSchema {
        val ch = if (metadata.keys().isEmpty()) channel
        else ClientInterceptors.intercept(channel, MetadataUtils.newAttachHeadersInterceptor(metadata))
        return try {
            run(v1(ch), only)
        } catch (e: UnimplementedReflection) {
            run(v1alpha(ch), only)
        }
    }

    private class UnimplementedReflection : RuntimeException()

    private fun failure(r: Reply.Closed): Nothing {
        val s = r.status
        if (s.code == Status.Code.UNIMPLEMENTED) throw UnimplementedReflection()
        throw GrpcSchemaException("Reflection failed: ${s.code}${s.description?.let { ": $it" } ?: ""}" +
            (s.cause?.let { " (${it.message})" } ?: ""), s.cause)
    }

    private fun expectServices(r: Reply): List<String> = when (r) {
        is Reply.Services -> r.names
        is Reply.Closed -> failure(r)
        is Reply.Error -> throw GrpcSchemaException("Reflection error ${r.code}: ${r.message}")
        else -> throw GrpcSchemaException("Unexpected reflection reply")
    }

    private fun expectFiles(r: Reply): List<ByteString> = when (r) {
        is Reply.Files -> r.protos
        is Reply.Closed -> failure(r)
        is Reply.Error -> throw GrpcSchemaException("Reflection error ${r.code}: ${r.message}")
        else -> throw GrpcSchemaException("Unexpected reflection reply")
    }

    private fun run(s: Session, only: String?): GrpcSchema = s.use {
        val protos = LinkedHashMap<String, FileDescriptorProto>()
        fun absorb(bytes: List<ByteString>) = bytes.forEach {
            val p = FileDescriptorProto.parseFrom(it); protos.putIfAbsent(p.name, p)
        }
        val services = expectServices(s.ask(LIST, "*"))
            .filterNot { it.startsWith("grpc.reflection.") }
            .let { all -> if (only != null) all.filter { it == only } else all }
        if (only != null && services.isEmpty()) {
            // The server may still know the symbol even if it didn't list it.
            absorb(expectFiles(s.ask(BY_SYMBOL, only)))
        }
        val roots = ArrayList<String>()
        for (svc in services) {
            val before = protos.keys.toSet()
            absorb(expectFiles(s.ask(BY_SYMBOL, svc)))
            roots += protos.keys.filter { it !in before }
        }
        // Fetch dependencies the server did not include.
        var guard = 0
        while (guard++ < 512) {
            val missing = protos.values.flatMap { it.dependencyList }.firstOrNull {
                it !in protos && it !in WellKnown.byPath
            } ?: break
            absorb(expectFiles(s.ask(BY_NAME, missing)))
        }
        val cache = HashMap<String, FileDescriptor>()
        fun build(name: String): FileDescriptor = cache.getOrPut(name) {
            WellKnown.byPath[name] ?: run {
                val p = protos[name] ?: throw GrpcSchemaException("Reflection: missing file $name")
                try {
                    FileDescriptor.buildFrom(p, p.dependencyList.map(::build).toTypedArray())
                } catch (e: Exception) {
                    throw GrpcSchemaException("Reflection: cannot build $name: ${e.message}", e)
                }
            }
        }
        GrpcSchema(protos.keys.map(::build).filter { it.services.isNotEmpty() })
    }

}
