package lh.grpc

import com.google.protobuf.Descriptors.Descriptor
import com.google.protobuf.Descriptors.FieldDescriptor
import com.google.protobuf.Descriptors.FileDescriptor
import com.google.protobuf.Descriptors.MethodDescriptor as ProtoMethod
import com.google.protobuf.Descriptors.ServiceDescriptor
import com.google.protobuf.DynamicMessage
import com.google.protobuf.util.JsonFormat
import io.grpc.MethodDescriptor
import io.grpc.protobuf.ProtoUtils

class GrpcSchemaException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** Summary of one RPC, for pickers and docs. */
data class GrpcMethodInfo(
    val service: String,
    val method: String,
    val inputType: String,
    val outputType: String,
    val clientStreaming: Boolean,
    val serverStreaming: Boolean,
) {
    val fullName get() = "$service/$method"
    val kind get() = when {
        clientStreaming && serverStreaming -> CallKind.BIDI
        clientStreaming -> CallKind.CLIENT_STREAMING
        serverStreaming -> CallKind.SERVER_STREAMING
        else -> CallKind.UNARY
    }
}

enum class CallKind { UNARY, SERVER_STREAMING, CLIENT_STREAMING, BIDI }

/** A resolved set of protobuf descriptors (from `.proto` files or server reflection). */
class GrpcSchema(val files: List<FileDescriptor>) {
    val services: List<ServiceDescriptor> = files.flatMap { it.services }.distinctBy { it.fullName }

    fun service(name: String): ServiceDescriptor? = services.firstOrNull { it.fullName == name || it.name == name }

    fun method(service: String, method: String): ProtoMethod {
        val s = service(service) ?: throw GrpcSchemaException(
            "Service '$service' not found; known: ${services.joinToString { it.fullName }.ifEmpty { "(none)" }}")
        return s.findMethodByName(method) ?: throw GrpcSchemaException(
            "Method '$method' not found in $service; known: ${s.methods.joinToString { it.name }}")
    }

    fun methods(): List<GrpcMethodInfo> = services.flatMap { s -> s.methods.map { it.info() } }

    internal val typeRegistry: JsonFormat.TypeRegistry by lazy {
        val b = JsonFormat.TypeRegistry.newBuilder()
        val seen = HashSet<String>()
        fun add(d: Descriptor) { if (seen.add(d.fullName)) { b.add(d); d.nestedTypes.forEach(::add) } }
        allFiles().forEach { f -> f.messageTypes.forEach(::add) }
        b.build()
    }

    private fun allFiles(): List<FileDescriptor> {
        val out = LinkedHashMap<String, FileDescriptor>()
        fun visit(f: FileDescriptor) { if (out.putIfAbsent(f.name, f) == null) f.dependencies.forEach(::visit) }
        files.forEach(::visit)
        return out.values.toList()
    }
}

internal fun ProtoMethod.info() = GrpcMethodInfo(
    service.fullName, name, inputType.fullName, outputType.fullName, isClientStreaming, isServerStreaming)

/** JSON <-> protobuf `DynamicMessage` (proto3 JSON mapping, `Any` resolved through the schema's types). */
class ProtoJson(schema: GrpcSchema) {
    private val parser = JsonFormat.parser().usingTypeRegistry(schema.typeRegistry)
    private val compact = JsonFormat.printer().usingTypeRegistry(schema.typeRegistry)
        .omittingInsignificantWhitespace().preservingProtoFieldNames()
    private val pretty = JsonFormat.printer().usingTypeRegistry(schema.typeRegistry).preservingProtoFieldNames()
        .includingDefaultValueFields()

    fun parse(type: Descriptor, json: String): DynamicMessage {
        val b = DynamicMessage.newBuilder(type)
        try {
            parser.merge(json.ifBlank { "{}" }, b)
        } catch (e: com.google.protobuf.InvalidProtocolBufferException) {
            throw GrpcSchemaException("Invalid JSON for ${type.fullName}: ${e.message?.lineSequence()?.first()}", e)
        }
        return b.build()
    }

    fun print(m: com.google.protobuf.MessageOrBuilder): String = compact.print(m)
    fun printPretty(m: com.google.protobuf.MessageOrBuilder): String = pretty.print(m)
}

/** Builds the grpc-java [MethodDescriptor] for a dynamic method (used by the client and by test servers). */
fun dynamicMethod(m: ProtoMethod): MethodDescriptor<DynamicMessage, DynamicMessage> {
    val type = when {
        m.isClientStreaming && m.isServerStreaming -> MethodDescriptor.MethodType.BIDI_STREAMING
        m.isClientStreaming -> MethodDescriptor.MethodType.CLIENT_STREAMING
        m.isServerStreaming -> MethodDescriptor.MethodType.SERVER_STREAMING
        else -> MethodDescriptor.MethodType.UNARY
    }
    return MethodDescriptor.newBuilder<DynamicMessage, DynamicMessage>()
        .setType(type)
        .setFullMethodName(MethodDescriptor.generateFullMethodName(m.service.fullName, m.name))
        .setRequestMarshaller(ProtoUtils.marshaller(DynamicMessage.getDefaultInstance(m.inputType)))
        .setResponseMarshaller(ProtoUtils.marshaller(DynamicMessage.getDefaultInstance(m.outputType)))
        .build()
}

/** Generates example request JSON for a message type (all fields shown, one element per repeated/map field). */
internal object SampleMessage {
    private const val MAX_DEPTH = 4

    fun build(type: Descriptor, depth: Int = 0): DynamicMessage {
        val b = DynamicMessage.newBuilder(type)
        if (depth >= MAX_DEPTH) return b.build()
        val seenOneofs = HashSet<Int>()
        for (f in type.fields) {
            val oneof = f.realContainingOneof
            if (oneof != null && !seenOneofs.add(oneof.index)) continue // first member of each oneof only
            if (f.isMapField) {
                val e = DynamicMessage.newBuilder(f.messageType)
                e.setField(f.messageType.findFieldByName("key"), value(f.messageType.findFieldByName("key"), depth + 1))
                e.setField(f.messageType.findFieldByName("value"), value(f.messageType.findFieldByName("value"), depth + 1))
                b.addRepeatedField(f, e.build())
            } else if (f.isRepeated) {
                b.addRepeatedField(f, value(f, depth + 1))
            } else if (f.type != FieldDescriptor.Type.MESSAGE || oneof != null || depth < MAX_DEPTH - 1) {
                b.setField(f, value(f, depth + 1))
            }
        }
        return b.build()
    }

    private fun value(f: FieldDescriptor, depth: Int): Any = when (f.javaType) {
        FieldDescriptor.JavaType.INT -> 0
        FieldDescriptor.JavaType.LONG -> 0L
        FieldDescriptor.JavaType.FLOAT -> 0f
        FieldDescriptor.JavaType.DOUBLE -> 0.0
        FieldDescriptor.JavaType.BOOLEAN -> false
        FieldDescriptor.JavaType.STRING -> ""
        FieldDescriptor.JavaType.BYTE_STRING -> com.google.protobuf.ByteString.EMPTY
        FieldDescriptor.JavaType.ENUM -> f.enumType.values.first()
        FieldDescriptor.JavaType.MESSAGE -> when (f.messageType.fullName) {
            "google.protobuf.Timestamp" -> com.google.protobuf.Timestamp.newBuilder().setSeconds(1_700_000_000L).build()
            "google.protobuf.Duration" -> com.google.protobuf.Duration.newBuilder().setSeconds(1).build()
            "google.protobuf.Any", "google.protobuf.Struct", "google.protobuf.Value", "google.protobuf.ListValue",
            "google.protobuf.FieldMask", "google.protobuf.Empty" -> DynamicMessage.getDefaultInstance(f.messageType)
            else -> build(f.messageType, depth)
        }
    }
}
