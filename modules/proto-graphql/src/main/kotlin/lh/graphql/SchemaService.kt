package lh.graphql

import graphql.language.AstPrinter
import graphql.language.SourceLocation
import graphql.introspection.IntrospectionQuery
import graphql.introspection.IntrospectionResultToSchema
import graphql.parser.Parser
import graphql.schema.GraphQLArgument
import graphql.schema.GraphQLDirective
import graphql.schema.GraphQLEnumType
import graphql.schema.GraphQLFieldDefinition
import graphql.schema.GraphQLFieldsContainer
import graphql.schema.GraphQLInputObjectType
import graphql.schema.GraphQLInterfaceType
import graphql.schema.GraphQLNamedType
import graphql.schema.GraphQLObjectType
import graphql.schema.GraphQLScalarType
import graphql.schema.GraphQLSchema
import graphql.schema.GraphQLType
import graphql.schema.GraphQLTypeUtil
import graphql.schema.GraphQLUnionType
import graphql.schema.idl.SchemaParser
import graphql.schema.idl.UnExecutableSchemaGenerator
import graphql.validation.Validator
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import lh.exec.ExecEvent
import lh.exec.ResolvedRequest
import lh.http.HttpEngine
import lh.model.GraphQlSpec
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Body
import lh.model.Request
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Schema loading, validation and editor assistance (FR-GQL-03..06). Thread-safe; introspected schemas are cached per URL
 * (call [invalidate] or pass `refresh = true` to refetch).
 */
class GraphQlSchemaService(private val http: HttpEngine = HttpEngine()) {
    private val cache = ConcurrentHashMap<String, GraphQLSchema>()

    fun invalidate(url: String? = null) { if (url == null) cache.clear() else cache.remove(url) }

    // ---- loading -----------------------------------------------------------------------------------------------

    fun fromSdl(sdl: String): GraphQLSchema {
        val registry = try { SchemaParser().parse(sdl) } catch (e: Exception) { throw GraphQlException("invalid SDL: ${e.message}", e) }
        return try { UnExecutableSchemaGenerator.makeUnExecutableSchema(registry) } catch (e: Exception) { throw GraphQlException("invalid schema: ${e.message}", e) }
    }

    /** Accepts either the full response (`{"data":{"__schema":…}}`) or just `{"__schema":…}`. */
    fun fromIntrospection(json: String): GraphQLSchema {
        val root = try { gqlJson.parseToJsonElement(json).jsonObject } catch (e: Exception) { throw GraphQlException("introspection result is not a JSON object", e) }
        val data = (root["data"] as? JsonObject) ?: root
        if (data["__schema"] == null) {
            val errors = root["errors"]?.toString()
            throw GraphQlException("introspection result has no __schema" + (errors?.let { ": $it" } ?: ""))
        }
        @Suppress("UNCHECKED_CAST")
        val document = IntrospectionResultToSchema().createSchemaDefinition(data.toAny() as Map<String, Any?>)
        return fromSdl(AstPrinter.printAst(document))
    }

    fun fromFile(path: Path): GraphQLSchema {
        val text = try { Files.readString(path) } catch (e: Exception) { throw GraphQlException("cannot read schema file $path: ${e.message}", e) }
        return if (path.fileName.toString().endsWith(".json", true)) fromIntrospection(text) else fromSdl(text)
    }

    /** POSTs the standard introspection query. [headers] already resolved (auth included). Blocking. */
    fun introspect(url: String, headers: List<KeyValue> = emptyList(), tls: lh.model.TlsPolicy? = null): GraphQLSchema {
        val payload = buildJsonObject { put("query", IntrospectionQuery.INTROSPECTION_QUERY) }.toString()
        val spec = HttpSpec(
            method = "POST", url = url,
            headers = listOf(KeyValue("Content-Type", "application/json"), KeyValue("Accept", "application/json")) + headers.filter { it.enabled },
            body = Body.Text("application/json", payload),
        )
        var body: ByteArray? = null
        var status = 0
        var failure: String? = null
        runBlocking {
            http.execute(ResolvedRequest(Request(name = "introspection", http = spec), emptyMap(), tls)).collect { e ->
                when (e) {
                    is ExecEvent.Response -> { body = e.response.body; status = e.response.status }
                    is ExecEvent.Failed -> failure = e.error
                    else -> {}
                }
            }
        }
        failure?.let { throw GraphQlException("introspection failed: $it") }
        val b = body ?: throw GraphQlException("introspection returned no response")
        if (status !in 200..299) throw GraphQlException("introspection failed: HTTP $status")
        return fromIntrospection(b.toString(Charsets.UTF_8))
    }

    /**
     * Schema for [spec] (already variable-resolved): SDL/JSON file relative to [baseDir], or introspection (cached by URL).
     * [headers] are the effective request headers (used for introspection only).
     */
    fun load(spec: GraphQlSpec, baseDir: Path? = null, headers: List<KeyValue> = spec.headers, refresh: Boolean = false): GraphQLSchema {
        if (spec.schema.isNotBlank() && spec.schema != "introspection") {
            val p = Path.of(spec.schema)
            return fromFile(if (p.isAbsolute || baseDir == null) p else baseDir.resolve(p))
        }
        if (refresh) cache.remove(spec.url)
        cache[spec.url]?.let { return it }
        return introspect(spec.url, headers).also { cache[spec.url] = it }
    }

    // ---- validation --------------------------------------------------------------------------------------------

    /** Syntax errors only (no schema needed). */
    fun checkSyntax(query: String): List<GqlDiagnostic> = try {
        Parser().parseDocument(query); emptyList()
    } catch (e: graphql.parser.InvalidSyntaxException) {
        listOf(diag(query, e.message ?: "syntax error", e.location))
    } catch (e: Exception) {
        listOf(GqlDiagnostic(e.message ?: "syntax error", 1, 1, 0))
    }

    /** Syntax and, when [schema] is given, schema validation (unknown fields, argument types, unused variables, ...). */
    fun validate(query: String, schema: GraphQLSchema?): List<GqlDiagnostic> {
        val doc = try { Parser().parseDocument(query) } catch (e: graphql.parser.InvalidSyntaxException) {
            return listOf(diag(query, e.message ?: "syntax error", e.location))
        } catch (e: Exception) {
            return listOf(GqlDiagnostic(e.message ?: "syntax error", 1, 1, 0))
        }
        if (schema == null) return emptyList()
        return Validator().validateDocument(schema, doc, Locale.ENGLISH).map {
            diag(query, it.message ?: it.validationErrorType.toString(), it.locations?.firstOrNull())
        }
    }

    private fun diag(src: String, message: String, loc: SourceLocation?): GqlDiagnostic {
        val line = loc?.line ?: 1
        val col = loc?.column ?: 1
        return GqlDiagnostic(message.lineSequence().first(), line, col, offsetOf(src, line, col))
    }

    private fun offsetOf(src: String, line: Int, col: Int): Int {
        var ln = 1; var i = 0
        while (ln < line && i < src.length) { if (src[i] == '\n') ln++; i++ }
        return (i + col - 1).coerceIn(0, src.length)
    }

    // ---- completion --------------------------------------------------------------------------------------------

    /** Completions at [cursorOffset] (0..query.length) of a possibly incomplete [query]. Never throws. */
    fun complete(schema: GraphQLSchema, query: String, cursorOffset: Int): List<Completion> = try {
        doComplete(schema, query, cursorOffset.coerceIn(0, query.length))
    } catch (e: Exception) { emptyList() }

    private fun doComplete(schema: GraphQLSchema, query: String, cursor: Int): List<Completion> {
        val lexed = Lexer.lex(query)
        if (lexed.comments.any { cursor > it.first && cursor <= it.last + 1 }) return emptyList()
        // a string token containing the cursor => no completions
        val inString = lexed.tokens.any { it.type == TokType.STRING && cursor > it.start && (cursor < it.end || (cursor == it.end && !it.text.endsWith("\"")) ) }
        if (inString) return emptyList()
        val word = lexed.tokens.firstOrNull { it.type == TokType.NAME && cursor > it.start && cursor <= it.end }
        val prefix = word?.let { query.substring(it.start, cursor) } ?: ""
        val from = word?.start ?: cursor
        val before = lexed.tokens.filter { it.end <= (word?.start ?: cursor) }
        // a number/other token touching the cursor: nothing sensible to offer
        if (lexed.tokens.any { it.type == TokType.NUMBER && cursor > it.start && cursor <= it.end }) return emptyList()
        val a = Analyzer.analyze(schema, before)
        val pos = Analyzer.classify(schema, a)
        val items = candidates(schema, pos, lexed.tokens)
        return items
            .filter { prefix.isEmpty() || it.label.startsWith(prefix, ignoreCase = true) }
            .map { it.copy(replaceFrom = from, replaceTo = cursor) }
            .sortedWith(compareBy({ !it.label.startsWith(prefix) }, { it.detail?.startsWith("deprecated") == true }, { it.label.startsWith("__") }, { it.label.lowercase() }))
    }

    private fun candidates(schema: GraphQLSchema, pos: Pos, all: List<Tok>): List<Completion> = when (pos) {
        Pos.Doc -> listOf("query", "mutation", "subscription", "fragment").map { Completion(it, "keyword") }
        Pos.FragmentOn -> listOf(Completion("on", "keyword"))
        Pos.None -> emptyList()
        Pos.Directives -> schema.directives.map { d ->
            Completion(d.name, "directive", d.arguments.joinToString(", ", "(", ")") { "${it.name}: ${typeStr(it.type)}" }.takeIf { d.arguments.isNotEmpty() }, d.description)
        }
        Pos.Variables -> variableNames(all).map { Completion(it, "variable") }
        Pos.InputTypes -> schema.allTypesAsList.filter { isInputType(it) && !it.name.startsWith("__") }.map { Completion(it.name, "type", kindOf(it), descOf(it)) }
        is Pos.CompositeTypes -> schema.allTypesAsList.filter { (it is GraphQLObjectType || it is GraphQLInterfaceType || it is GraphQLUnionType) && !it.name.startsWith("__") }
            .map { Completion(it.name, "type", kindOf(it), descOf(it)) }
        Pos.Spread -> listOf(Completion("on", "keyword", "inline fragment")) + fragmentNames(all).map { Completion(it, "fragment") }
        is Pos.Fields -> fieldCandidates(pos.type)
        is Pos.ArgNames -> pos.args.filter { it.name !in pos.used }.map {
            Completion(it.name, "argument", typeStr(it.type), it.description, insertText = it.name + ": ")
        }
        is Pos.InputFields -> pos.type.fieldDefinitions.filter { it.name !in pos.used }.map {
            Completion(it.name, "field", typeStr(it.type), it.description, insertText = it.name + ": ")
        }
        is Pos.Value -> valueCandidates(pos.expected, all)
    }

    private fun fieldCandidates(type: GraphQLType?): List<Completion> {
        val t = type?.let { GraphQLTypeUtil.unwrapAll(it) } ?: return emptyList()
        val out = ArrayList<Completion>()
        if (t is GraphQLFieldsContainer) {
            t.fieldDefinitions.forEach { f ->
                val detail = typeStr(f.type) + if (f.isDeprecated) "  (deprecated)" else ""
                out += Completion(f.name, "field", if (f.isDeprecated) "deprecated: $detail" else detail, f.description)
            }
        }
        if (t is GraphQLObjectType || t is GraphQLInterfaceType || t is GraphQLUnionType) {
            out += Completion("__typename", "field", "String!", "The name of the object type")
        }
        return out
    }

    private fun valueCandidates(expected: GraphQLType?, all: List<Tok>): List<Completion> {
        val out = ArrayList<Completion>()
        val t = expected?.let { GraphQLTypeUtil.unwrapAll(it) }
        when (t) {
            is GraphQLEnumType -> t.values.forEach { out += Completion(it.name, "enum", t.name, it.description) }
            is GraphQLScalarType -> if (t.name == "Boolean") { out += Completion("true", "value", "Boolean"); out += Completion("false", "value", "Boolean") }
            is GraphQLInputObjectType -> out += Completion("{", "value", t.name, insertText = "{ }")
            else -> {}
        }
        if (expected != null && GraphQLTypeUtil.isNonNull(expected).not()) out += Completion("null", "value")
        variableNames(all).forEach { out += Completion("$$it", "variable", insertText = "$$it") }
        return out
    }

    private fun variableNames(all: List<Tok>): List<String> {
        val out = LinkedHashSet<String>()
        for (i in 0 until all.size - 2) {
            if (all[i].text == "$" && all[i + 1].type == TokType.NAME && all[i + 2].text == ":") out += all[i + 1].text
        }
        return out.toList()
    }

    private fun fragmentNames(all: List<Tok>): List<String> {
        val out = LinkedHashSet<String>()
        for (i in 0 until all.size - 2) {
            if (all[i].text == "fragment" && all[i + 1].type == TokType.NAME && all[i + 2].text == "on") out += all[i + 1].text
        }
        return out.toList()
    }

    // ---- hover / describe --------------------------------------------------------------------------------------

    /** Documentation for the token at [offset], or null. Never throws. */
    fun describeAt(schema: GraphQLSchema, query: String, offset: Int): Description? = try {
        doDescribe(schema, query, offset.coerceIn(0, query.length))
    } catch (e: Exception) { null }

    private fun doDescribe(schema: GraphQLSchema, query: String, offset: Int): Description? {
        val toks = Lexer.lex(query).tokens
        val idx = toks.indexOfFirst { it.type == TokType.NAME && offset >= it.start && offset <= it.end }
        if (idx < 0) return null
        val t = toks[idx]
        val a = Analyzer.analyze(schema, toks.subList(0, idx))
        val pos = Analyzer.classify(schema, a)
        val next = toks.getOrNull(idx + 1)
        return when (pos) {
            is Pos.Fields -> if (next?.text == ":") null else {
                if (t.text == "__typename") Description("__typename: String!", "The name of the object type")
                else Analyzer.fieldOf(pos.type, t.text)?.let { describeField(pos.type, it) }
            }
            is Pos.ArgNames -> pos.args.firstOrNull { it.name == t.text }?.let { describeArg(it) }
            is Pos.InputFields -> pos.type.getFieldDefinition(t.text)?.let { Description("${t.text}: ${typeStr(it.type)}", it.description.orEmpty()) }
            is Pos.CompositeTypes, Pos.InputTypes -> schema.getType(t.text)?.let { describeType(it) }
            Pos.Directives -> schema.getDirective(t.text)?.let { describeDirective(it) }
            Pos.Variables -> variableType(toks, t.text)?.let { Description("$${t.text}: $it") }
            is Pos.Value -> {
                val e = pos.expected?.let { GraphQLTypeUtil.unwrapAll(it) }
                if (e is GraphQLEnumType) e.values.firstOrNull { it.name == t.text }?.let { Description("${e.name}.${it.name}", it.description.orEmpty()) }
                    ?: describeType(e)
                else e?.let { describeType(it) }
            }
            else -> schema.getType(t.text)?.takeIf { toks.getOrNull(idx - 1)?.text == "on" }?.let { describeType(it) }
        }
    }

    private fun variableType(toks: List<Tok>, name: String): String? {
        for (i in 0 until toks.size - 2) {
            if (toks[i].text == "$" && toks[i + 1].text == name && toks[i + 2].text == ":") {
                val sb = StringBuilder()
                var j = i + 3
                while (j < toks.size && toks[j].text != "=" && toks[j].text != "$" && toks[j].text != ")") { sb.append(toks[j].text); j++ }
                return sb.toString().ifEmpty { null }
            }
        }
        return null
    }

    private fun describeField(parent: GraphQLType?, f: GraphQLFieldDefinition): Description {
        val owner = (parent?.let { GraphQLTypeUtil.unwrapAll(it) } as? GraphQLNamedType)?.name ?: ""
        val args = if (f.arguments.isEmpty()) "" else f.arguments.joinToString(", ", "(", ")") { "${it.name}: ${typeStr(it.type)}" }
        val body = buildString {
            f.description?.let { appendLine(it) }
            if (f.isDeprecated) appendLine("Deprecated: ${f.deprecationReason ?: ""}".trim())
            f.arguments.filter { !it.description.isNullOrBlank() }.forEach { appendLine("- ${it.name}: ${it.description}") }
        }.trim()
        return Description("$owner.${f.name}$args: ${typeStr(f.type)}", body)
    }

    private fun describeArg(a: GraphQLArgument) = Description("${a.name}: ${typeStr(a.type)}", a.description.orEmpty())

    private fun describeDirective(d: GraphQLDirective) = Description(
        "@${d.name}" + if (d.arguments.isEmpty()) "" else d.arguments.joinToString(", ", "(", ")") { "${it.name}: ${typeStr(it.type)}" },
        d.description.orEmpty(),
    )

    private fun describeType(t: GraphQLType): Description {
        val n = GraphQLTypeUtil.unwrapAll(t)
        val name = (n as GraphQLNamedType).name
        val body = buildString {
            descOf(n)?.let { appendLine(it) }
            when (n) {
                is GraphQLEnumType -> appendLine("values: " + n.values.joinToString(", ") { it.name })
                is GraphQLUnionType -> appendLine("possible types: " + n.types.joinToString(", ") { it.name })
                is GraphQLFieldsContainer -> appendLine("fields: " + n.fieldDefinitions.joinToString(", ") { it.name })
                is GraphQLInputObjectType -> appendLine("fields: " + n.fieldDefinitions.joinToString(", ") { "${it.name}: ${typeStr(it.type)}" })
                else -> {}
            }
        }.trim()
        return Description("${kindOf(n)} $name", body)
    }

    private fun descOf(t: GraphQLType): String? = when (t) {
        is GraphQLObjectType -> t.description; is GraphQLInterfaceType -> t.description; is GraphQLUnionType -> t.description
        is GraphQLEnumType -> t.description; is GraphQLInputObjectType -> t.description; is GraphQLScalarType -> t.description
        else -> null
    }

    private fun kindOf(t: GraphQLType): String = when (t) {
        is GraphQLObjectType -> "type"; is GraphQLInterfaceType -> "interface"; is GraphQLUnionType -> "union"
        is GraphQLEnumType -> "enum"; is GraphQLInputObjectType -> "input"; is GraphQLScalarType -> "scalar"
        else -> "type"
    }

    private fun isInputType(t: GraphQLType) = t is GraphQLScalarType || t is GraphQLEnumType || t is GraphQLInputObjectType

    private fun typeStr(t: GraphQLType): String = GraphQLTypeUtil.simplePrint(t)
}
