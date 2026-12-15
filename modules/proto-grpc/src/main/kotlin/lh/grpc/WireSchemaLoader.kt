package lh.grpc

import com.google.protobuf.DescriptorProtos.DescriptorProto
import com.google.protobuf.DescriptorProtos.EnumDescriptorProto
import com.google.protobuf.DescriptorProtos.EnumValueDescriptorProto
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto
import com.google.protobuf.DescriptorProtos.FileDescriptorProto
import com.google.protobuf.DescriptorProtos.MessageOptions
import com.google.protobuf.DescriptorProtos.MethodDescriptorProto
import com.google.protobuf.DescriptorProtos.OneofDescriptorProto
import com.google.protobuf.DescriptorProtos.ServiceDescriptorProto
import com.google.protobuf.Descriptors.FileDescriptor
import com.squareup.wire.Syntax
import com.squareup.wire.schema.EnumType
import com.squareup.wire.schema.Field
import com.squareup.wire.schema.Location
import com.squareup.wire.schema.MessageType
import com.squareup.wire.schema.ProtoFile
import com.squareup.wire.schema.ProtoType
import com.squareup.wire.schema.Schema
import com.squareup.wire.schema.SchemaLoader
import com.squareup.wire.schema.Type
import java.nio.file.FileSystems
import java.nio.file.Path

/**
 * Parses `.proto` source with Square Wire's schema module (Apache-2.0, pure JVM, offline) and converts the linked
 * schema into protobuf-java descriptors. imports of the `google/protobuf` well-known files resolve to protobuf-java's own descriptors
 * so well-known types keep their JSON mapping (Timestamp, Duration, Any, wrappers, Struct, ...).
 */
internal object WireSchemaLoader {

    fun load(protoFiles: List<Path>, importPaths: List<Path>): GrpcSchema {
        require(protoFiles.isNotEmpty()) { "no proto files" }
        val roots = importPaths.map { it.toAbsolutePath().normalize() }
        val extraProtoPath = LinkedHashSet<Path>(roots)
        val sources = protoFiles.map { f ->
            val abs = f.toAbsolutePath().normalize()
            val root = roots.firstOrNull { abs.startsWith(it) } ?: abs.parent.also { extraProtoPath.add(it) }
            Location.get(root.toString(), root.relativize(abs).joinToString("/"))
        }
        val schema = try {
            SchemaLoader(FileSystems.getDefault()).apply {
                loadExhaustively = true
                initRoots(sources, extraProtoPath.map { Location.get(it.toString()) })
            }.loadSchema()
        } catch (e: Exception) {
            throw GrpcSchemaException("Cannot load proto files: ${e.message?.lines()?.take(6)?.joinToString("; ")}", e)
        }
        return convert(schema, sources.map { it.path })
    }

    private fun convert(schema: Schema, sourcePaths: List<String>): GrpcSchema {
        val byPath = schema.protoFiles.associateBy { it.location.path }
        val cache = HashMap<String, FileDescriptor>()
        fun build(path: String): FileDescriptor? = cache[path] ?: (WellKnown.byPath[path] ?: byPath[path]?.let { pf ->
            val deps = (pf.imports + pf.publicImports + pf.weakImports).distinct().mapNotNull { build(it) }
            try {
                FileDescriptor.buildFrom(fileProto(schema, pf, deps), deps.toTypedArray())
            } catch (e: Exception) {
                throw GrpcSchemaException("Cannot build descriptor for ${pf.location.path}: ${e.message}", e)
            }
        })?.also { cache[path] = it }
        val files = sourcePaths.mapNotNull { build(it) }
        return GrpcSchema(files)
    }

    private fun fileProto(schema: Schema, pf: ProtoFile, deps: List<FileDescriptor>): FileDescriptorProto {
        val b = FileDescriptorProto.newBuilder().setName(pf.location.path)
        pf.packageName?.let { b.setPackage(it) }
        if (pf.syntax == Syntax.PROTO_3) b.setSyntax("proto3")
        val depNames = deps.map { it.name }
        depNames.forEach { b.addDependency(it) }
        pf.publicImports.forEach { p -> depNames.indexOf(p).takeIf { it >= 0 }?.let { b.addPublicDependency(it) } }
        val pkg = pf.packageName?.let { ".$it" } ?: ""
        val proto3 = pf.syntax == Syntax.PROTO_3
        for (t in pf.types) when (t) {
            is MessageType -> b.addMessageType(message(schema, t, pkg, proto3))
            is EnumType -> b.addEnumType(enum(t))
            else -> {}
        }
        for (s in pf.services) {
            val sb = ServiceDescriptorProto.newBuilder().setName(s.name)
            for (r in s.rpcs) sb.addMethod(
                MethodDescriptorProto.newBuilder().setName(r.name)
                    .setInputType("." + r.requestType.toString()).setOutputType("." + r.responseType.toString())
                    .setClientStreaming(r.requestStreaming).setServerStreaming(r.responseStreaming))
            b.addService(sb)
        }
        return b.build()
    }

    private fun enum(t: EnumType): EnumDescriptorProto {
        val b = EnumDescriptorProto.newBuilder().setName(t.name)
        t.constants.forEach { b.addValue(EnumValueDescriptorProto.newBuilder().setName(it.name).setNumber(it.tag)) }
        if (t.constants.map { it.tag }.let { it.size != it.toSet().size }) b.optionsBuilder.setAllowAlias(true)
        return b.build()
    }

    private fun message(schema: Schema, t: MessageType, scope: String, proto3: Boolean): DescriptorProto {
        val full = "$scope.${t.name}"
        val b = DescriptorProto.newBuilder().setName(t.name)
        val oneofs = t.oneOfs
        oneofs.forEach { b.addOneofDecl(OneofDescriptorProto.newBuilder().setName(it.name)) }
        val synthetic = ArrayList<String>()
        fun addField(f: Field, oneofIndex: Int?) {
            val fb = FieldDescriptorProto.newBuilder().setName(f.name).setNumber(f.tag)
            f.jsonName?.let { fb.setJsonName(it) }
            val type = f.type!!
            if (type.isMap) {
                val entryName = f.name.split('_').joinToString("") { it.replaceFirstChar(Char::uppercaseChar) } + "Entry"
                val entry = DescriptorProto.newBuilder().setName(entryName)
                    .setOptions(MessageOptions.newBuilder().setMapEntry(true))
                entry.addField(typed(schema, FieldDescriptorProto.newBuilder().setName("key").setNumber(1)
                    .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL).setJsonName("key"), type.keyType!!))
                entry.addField(typed(schema, FieldDescriptorProto.newBuilder().setName("value").setNumber(2)
                    .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL).setJsonName("value"), type.valueType!!))
                b.addNestedType(entry)
                fb.setLabel(FieldDescriptorProto.Label.LABEL_REPEATED).setType(FieldDescriptorProto.Type.TYPE_MESSAGE)
                    .setTypeName("$full.$entryName")
            } else {
                typed(schema, fb, type)
                fb.setLabel(when {
                    f.isRepeated -> FieldDescriptorProto.Label.LABEL_REPEATED
                    f.isRequired -> FieldDescriptorProto.Label.LABEL_REQUIRED
                    else -> FieldDescriptorProto.Label.LABEL_OPTIONAL
                })
                if (f.isRepeated && f.isPacked && !proto3) fb.optionsBuilder.setPacked(true)
                if (oneofIndex != null) fb.setOneofIndex(oneofIndex)
                else if (proto3 && !f.isRepeated && !f.isRequired &&
                    f.encodeMode == Field.EncodeMode.NULL_IF_ABSENT &&
                    fb.type != FieldDescriptorProto.Type.TYPE_MESSAGE
                ) {
                    synthetic.add("_" + f.name)
                    fb.setProto3Optional(true).setOneofIndex(oneofs.size + synthetic.size - 1)
                }
            }
            b.addField(fb)
        }
        t.declaredFields.forEach { addField(it, null) }
        oneofs.forEachIndexed { i, o -> o.fields.forEach { addField(it, i) } }
        synthetic.forEach { b.addOneofDecl(OneofDescriptorProto.newBuilder().setName(it)) }
        for (n in t.nestedTypes) when (n) {
            is MessageType -> b.addNestedType(message(schema, n, full, proto3))
            is EnumType -> b.addEnumType(enum(n))
            else -> {}
        }
        return b.build()
    }

    private val scalars = mapOf(
        "double" to FieldDescriptorProto.Type.TYPE_DOUBLE, "float" to FieldDescriptorProto.Type.TYPE_FLOAT,
        "int64" to FieldDescriptorProto.Type.TYPE_INT64, "uint64" to FieldDescriptorProto.Type.TYPE_UINT64,
        "int32" to FieldDescriptorProto.Type.TYPE_INT32, "fixed64" to FieldDescriptorProto.Type.TYPE_FIXED64,
        "fixed32" to FieldDescriptorProto.Type.TYPE_FIXED32, "bool" to FieldDescriptorProto.Type.TYPE_BOOL,
        "string" to FieldDescriptorProto.Type.TYPE_STRING, "bytes" to FieldDescriptorProto.Type.TYPE_BYTES,
        "uint32" to FieldDescriptorProto.Type.TYPE_UINT32, "sfixed32" to FieldDescriptorProto.Type.TYPE_SFIXED32,
        "sfixed64" to FieldDescriptorProto.Type.TYPE_SFIXED64, "sint32" to FieldDescriptorProto.Type.TYPE_SINT32,
        "sint64" to FieldDescriptorProto.Type.TYPE_SINT64,
    )

    private fun typed(schema: Schema, fb: FieldDescriptorProto.Builder, type: ProtoType): FieldDescriptorProto.Builder {
        val name = type.toString()
        val scalar = scalars[name]
        if (scalar != null) return fb.setType(scalar)
        val resolved: Type? = schema.getType(type)
        return fb.setType(if (resolved is EnumType) FieldDescriptorProto.Type.TYPE_ENUM else FieldDescriptorProto.Type.TYPE_MESSAGE)
            .setTypeName(".$name")
    }

}

internal object WellKnown {
    val byPath: Map<String, FileDescriptor> = listOf(
        com.google.protobuf.AnyProto.getDescriptor(),
        com.google.protobuf.ApiProto.getDescriptor(),
        com.google.protobuf.DescriptorProtos.getDescriptor(),
        com.google.protobuf.DurationProto.getDescriptor(),
        com.google.protobuf.EmptyProto.getDescriptor(),
        com.google.protobuf.FieldMaskProto.getDescriptor(),
        com.google.protobuf.SourceContextProto.getDescriptor(),
        com.google.protobuf.StructProto.getDescriptor(),
        com.google.protobuf.TimestampProto.getDescriptor(),
        com.google.protobuf.TypeProto.getDescriptor(),
        com.google.protobuf.WrappersProto.getDescriptor(),
    ).associateBy { it.name }
}
