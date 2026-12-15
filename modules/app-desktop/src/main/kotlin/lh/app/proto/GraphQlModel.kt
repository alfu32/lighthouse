package lh.app.proto

import graphql.language.OperationDefinition
import graphql.parser.Parser
import graphql.schema.GraphQLEnumType
import graphql.schema.GraphQLFieldsContainer
import graphql.schema.GraphQLInputObjectType
import graphql.schema.GraphQLNamedType
import graphql.schema.GraphQLSchema
import graphql.schema.GraphQLTypeUtil
import graphql.schema.GraphQLUnionType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import lh.app.vm.RequestTabModel
import lh.exec.ResolvedRequest
import lh.graphql.Completion
import lh.graphql.Description
import lh.graphql.GqlDiagnostic
import lh.graphql.GraphQlSchemaService
import lh.model.GraphQlSpec
import java.nio.file.Path

/**
 * GraphQL editor state (no Swing): the loaded schema, schema-aware assistance, the operations of the document and the schema
 * explorer. Network and parsing work runs on [scope] off the caller's thread; results arrive through the flows.
 */
class GraphQlModel(
    private val tab: RequestTabModel,
    private val scope: CoroutineScope,
    /** The request as the runner would send it (variables, inherited headers and auth applied). */
    private val resolve: suspend () -> ResolvedRequest,
    private val service: GraphQlSchemaService = GraphQlSchemaService(),
) {
    sealed interface SchemaState {
        data object None : SchemaState
        data class Loading(val source: String) : SchemaState
        class Ready(val schema: GraphQLSchema, val source: String, val typeCount: Int) : SchemaState
        data class Failed(val message: String, /** Set when the load failed on certificate trust. */ val tls: lh.exec.TlsFailure? = null) : SchemaState
    }

    data class Operation(val name: String?, val kind: String) {
        val label: String get() = "$kind ${name ?: "(anonymous)"}"
    }

    data class FieldNode(val owner: String, val name: String, val type: String, val args: String, val description: String, val deprecated: Boolean) {
        val label: String get() = "$name$args: $type"
    }
    data class TypeNode(val name: String, val kind: String, val description: String, val fields: List<FieldNode>)

    private val _schema = MutableStateFlow<SchemaState>(SchemaState.None)
    val schema: StateFlow<SchemaState> = _schema

    private val _diagnostics = MutableStateFlow<List<GqlDiagnostic>>(emptyList())
    val diagnostics: StateFlow<List<GqlDiagnostic>> = _diagnostics

    private var loadJob: Job? = null
    private var validateJob: Job? = null

    private val spec: GraphQlSpec get() = tab.draft.graphql ?: GraphQlSpec(url = "", query = "")
    private val loaded: GraphQLSchema? get() = (_schema.value as? SchemaState.Ready)?.schema

    /** Fetches the schema by introspection from the resolved URL, with the resolved headers (so auth and inherited headers apply). */
    fun introspect(): Job {
        loadJob?.cancel()
        _schema.value = SchemaState.Loading("introspection")
        return scope.launch(Dispatchers.IO) {
            var endpoint: String? = null
            _schema.value = try {
                val resolved = resolve()
                val g = resolved.request.graphql ?: throw ResolveException("the request has no graphql section")
                endpoint = g.url
                if (g.url.isBlank()) throw ResolveException("enter the endpoint URL first")
                service.invalidate(g.url)
                val s = service.introspect(g.url, g.headers, resolved.tls)
                ready(s, "introspection of ${g.url}")
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) { SchemaState.Failed(ProtoRuns.oneLine(e.message ?: e.toString()), (e as? ResolveException)?.tls ?: lh.app.vm.TlsFailureLookup.find(e, endpoint)) }
            revalidate()
        }.also { loadJob = it }
    }

    /** Loads the schema from an SDL (or introspection JSON) file and remembers it in the request (`graphql.schema`). */
    fun loadFile(path: Path, remember: Boolean = true): Job {
        loadJob?.cancel()
        _schema.value = SchemaState.Loading(path.fileName.toString())
        return scope.launch(Dispatchers.IO) {
            _schema.value = try {
                val s = service.fromFile(path)
                if (remember) tab.update { r -> r.copy(graphql = r.graphql?.copy(schema = path.toString())) }
                ready(s, path.fileName.toString())
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) { SchemaState.Failed(ProtoRuns.oneLine(e.message ?: e.toString())) }
            revalidate()
        }.also { loadJob = it }
    }

    private fun ready(s: GraphQLSchema, source: String) = SchemaState.Ready(s, source, s.allTypesAsList.count { !it.name.startsWith("__") })

    fun complete(query: String, offset: Int): List<Completion> = loaded?.let { service.complete(it, query, offset.coerceIn(0, query.length)) }.orEmpty()

    fun describe(query: String, offset: Int): Description? = loaded?.let { service.describeAt(it, query, offset.coerceIn(0, query.length)) }

    /** Validates [query] in the background (syntax always, schema rules when a schema is loaded); the latest call wins. */
    fun validate(query: String, debounceMs: Long = 250): Job {
        validateJob?.cancel()
        return scope.launch(Dispatchers.Default) {
            if (debounceMs > 0) delay(debounceMs)
            val schema = loaded
            _diagnostics.value = if (query.isBlank()) emptyList() else runCatching {
                if (schema != null) service.validate(query, schema) else service.checkSyntax(query)
            }.getOrDefault(emptyList())
        }.also { validateJob = it }
    }

    private fun revalidate() { validate(spec.query, 0) }

    /** Operations defined by [query]; empty when it does not parse. */
    fun operations(query: String = spec.query): List<Operation> = try {
        Parser().parseDocument(query).getDefinitionsOfType(OperationDefinition::class.java).map {
            Operation(it.name?.takeIf(String::isNotBlank), (it.operation ?: OperationDefinition.Operation.QUERY).name.lowercase())
        }
    } catch (_: Exception) { emptyList() }

    /** True when sending would open a subscription (the selected operation, or the only one). */
    fun isSubscription(query: String = spec.query, operationName: String? = spec.operationName): Boolean {
        val ops = operations(query)
        val op = ops.firstOrNull { operationName != null && it.name == operationName } ?: ops.singleOrNull() ?: ops.firstOrNull()
        return op?.kind == "subscription"
    }

    /** Types and their fields for the explorer; root operation types first. [search] matches type or field names. */
    fun explorer(search: String = ""): List<TypeNode> {
        val s = loaded ?: return emptyList()
        val roots = listOfNotNull(s.queryType?.name, s.mutationType?.name, s.subscriptionType?.name)
        val q = search.trim()
        return s.allTypesAsList.asSequence().filter { !it.name.startsWith("__") }.map { t -> node(t) }
            .filter { it.kind != "scalar" || q.isNotEmpty() }
            .mapNotNull { n ->
                when {
                    q.isEmpty() || n.name.contains(q, true) -> n
                    else -> n.fields.filter { it.name.contains(q, true) }.takeIf { it.isNotEmpty() }?.let { n.copy(fields = it) }
                }
            }
            .sortedWith(compareBy<TypeNode> { roots.indexOf(it.name).let { i -> if (i < 0) roots.size else i } }.thenBy { it.name })
            .toList()
    }

    private fun node(t: GraphQLNamedType): TypeNode = when (t) {
        is GraphQLFieldsContainer -> TypeNode(t.name, if (t is graphql.schema.GraphQLInterfaceType) "interface" else "type", t.description.orEmpty(), t.fieldDefinitions.map { f ->
            val args = if (f.arguments.isEmpty()) "" else f.arguments.joinToString(", ", "(", ")") { "${it.name}: ${GraphQLTypeUtil.simplePrint(it.type)}" }
            FieldNode(t.name, f.name, GraphQLTypeUtil.simplePrint(f.type), args, f.description.orEmpty(), f.isDeprecated)
        })
        is GraphQLInputObjectType -> TypeNode(t.name, "input", t.description.orEmpty(), t.fieldDefinitions.map {
            FieldNode(t.name, it.name, GraphQLTypeUtil.simplePrint(it.type), "", it.description.orEmpty(), it.isDeprecated)
        })
        is GraphQLEnumType -> TypeNode(t.name, "enum", t.description.orEmpty(), t.values.map { FieldNode(t.name, it.name, t.name, "", it.description.orEmpty(), it.isDeprecated) })
        is GraphQLUnionType -> TypeNode(t.name, "union", t.description.orEmpty(), t.types.map { FieldNode(t.name, "... on ${it.name}", it.name, "", "", false) })
        else -> TypeNode(t.name, "scalar", (t as? graphql.schema.GraphQLScalarType)?.description.orEmpty(), emptyList())
    }

    /** Text inserted into the query when a field is picked in the explorer: the name, with its required arguments stubbed. */
    fun insertion(f: FieldNode): String {
        val s = loaded ?: return f.name
        val def = (s.getType(f.owner) as? GraphQLFieldsContainer)?.getFieldDefinition(f.name) ?: return f.name
        val required = def.arguments.filter { GraphQLTypeUtil.isNonNull(it.type) && !it.hasSetDefaultValue() }
        val args = if (required.isEmpty()) "" else required.joinToString(", ", "(", ")") { "${it.name}: " }
        val composite = GraphQLTypeUtil.unwrapAll(def.type).let { it is GraphQLFieldsContainer || it is GraphQLUnionType }
        return f.name + args + if (composite) " {\n  \n}" else ""
    }

    fun close() { loadJob?.cancel(); validateJob?.cancel() }
}
