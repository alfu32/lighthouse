package lh.grpc

import io.grpc.Channel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import lh.model.GrpcSpec

/**
 * Schema discovery for the gRPC UI and engine: load a [GrpcSchema] from `.proto` files (with import paths and
 * well-known types) or from server reflection (v1, falling back to v1alpha), list services/methods, and generate
 * sample request JSON.
 */
class GrpcSchemaService {

    /** Parses `.proto` files offline. Relative paths are resolved against each import path, then the working directory. */
    fun loadProtos(protoFiles: List<String>, importPaths: List<String> = emptyList()): GrpcSchema {
        val imports = importPaths.map { Paths.get(it) }
        val files = protoFiles.map { resolve(it, imports) }
        return WireSchemaLoader.load(files, imports)
    }

    /** Fetches the schema from a running server. Opens (and closes) its own channel. */
    suspend fun loadReflection(spec: GrpcSpec, tls: lh.model.TlsPolicy? = null): GrpcSchema = withContext(Dispatchers.IO) {
        val ch = GrpcChannels.open(spec, tls)
        try {
            Reflection.fetch(ch, GrpcChannels.metadata(spec.metadata), spec.service.takeIf { it.isNotBlank() })
        } finally {
            ch.shutdownNow()
        }
    }

    /** Reflection over an existing channel (the engine reuses its call channel). Blocking. */
    fun loadReflection(channel: Channel, spec: GrpcSpec): GrpcSchema =
        Reflection.fetch(channel, GrpcChannels.metadata(spec.metadata), spec.service.takeIf { it.isNotBlank() })

    /** Picks the source from [spec]: proto files when present and reflection not forced, else reflection. */
    suspend fun load(spec: GrpcSpec, tls: lh.model.TlsPolicy? = null): GrpcSchema =
        if (spec.useReflection || spec.protoFiles.isEmpty()) loadReflection(spec, tls)
        else withContext(Dispatchers.IO) { loadProtos(spec.protoFiles, spec.importPaths) }

    fun listMethods(schema: GrpcSchema): List<GrpcMethodInfo> = schema.methods()

    /** Example request body (pretty JSON, all fields shown) for [service]/[method]. */
    fun sampleRequestJson(schema: GrpcSchema, service: String, method: String): String {
        val m = schema.method(service, method)
        return ProtoJson(schema).printPretty(SampleMessage.build(m.inputType))
    }

    private fun resolve(file: String, importPaths: List<Path>): Path {
        val p = Paths.get(file)
        if (p.isAbsolute) {
            if (!Files.isRegularFile(p)) throw GrpcSchemaException("Proto file not found: $file")
            return p
        }
        val candidates = importPaths.map { it.resolve(p) } + p
        return candidates.firstOrNull { Files.isRegularFile(it) }
            ?: throw GrpcSchemaException("Proto file not found: $file (searched ${(importPaths + Paths.get(".")).joinToString()})")
    }
}
