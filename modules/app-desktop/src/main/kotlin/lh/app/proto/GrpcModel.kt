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
import lh.model.GrpcSpec

/** gRPC editor state (no Swing): the loaded service schema (proto files or server reflection), pickers and sample messages. */
class GrpcModel(
    private val tab: RequestTabModel,
    private val scope: CoroutineScope,
    /** The request as the runner would send it: target interpolated, proto paths absolute, metadata with auth. */
    private val resolve: suspend () -> ResolvedRequest,
    private val service: GrpcSchemaService = GrpcSchemaService(),
) {
    sealed interface SchemaState {
        data object None : SchemaState
        data class Loading(val source: String) : SchemaState
        class Ready(val schema: GrpcSchema, val methods: List<GrpcMethodInfo>, val source: String) : SchemaState
        data class Failed(val message: String) : SchemaState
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
            _schema.value = try {
                val resolved = resolve()
                val g = resolved.request.grpc ?: throw ResolveException("the request has no grpc section")
                if (g.useReflection && g.target.isBlank()) throw ResolveException("enter the target (host:port) first")
                if (!g.useReflection && g.protoFiles.isEmpty()) throw ResolveException("add a .proto file, or switch to 'Use reflection'")
                val s = service.load(g, resolved.tls)
                val methods = service.listMethods(s)
                SchemaState.Ready(s, methods, if (g.useReflection) "reflection on ${g.target}" else "${g.protoFiles.size} proto file(s)").also { adoptDefaults(methods) }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) { SchemaState.Failed(ProtoRuns.oneLine(e.message ?: e.toString())) }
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

    fun close() { loadJob?.cancel() }
}
