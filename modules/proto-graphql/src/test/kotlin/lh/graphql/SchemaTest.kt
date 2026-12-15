package lh.graphql

import graphql.GraphQL
import graphql.introspection.IntrospectionQuery
import graphql.schema.idl.RuntimeWiring
import graphql.schema.idl.SchemaGenerator
import graphql.schema.idl.SchemaParser
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import lh.model.GraphQlSpec
import lh.model.KeyValue
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SchemaTest {
    private val svc = GraphQlSchemaService()

    /** Real introspection JSON, produced by executing the standard introspection query against [SDL]. */
    private fun introspectionJson(): String {
        val exec = SchemaGenerator().makeExecutableSchema(SchemaParser().parse(SDL), RuntimeWiring.MOCKED_WIRING)
        val result = GraphQL.newGraphQL(exec).build().execute(IntrospectionQuery.INTROSPECTION_QUERY)
        return gqlJson.parseToJsonElement(kotlinx.serialization.json.Json.encodeToString(
            kotlinx.serialization.json.JsonElement.serializer(), toJson(result.toSpecification()))).toString()
    }

    private fun toJson(v: Any?): kotlinx.serialization.json.JsonElement = when (v) {
        null -> kotlinx.serialization.json.JsonNull
        is Map<*, *> -> kotlinx.serialization.json.JsonObject(v.entries.associate { it.key.toString() to toJson(it.value) })
        is List<*> -> kotlinx.serialization.json.JsonArray(v.map { toJson(it) })
        is Boolean -> kotlinx.serialization.json.JsonPrimitive(v)
        is Number -> kotlinx.serialization.json.JsonPrimitive(v)
        else -> kotlinx.serialization.json.JsonPrimitive(v.toString())
    }

    @Test fun `SDL parses to a schema with descriptions`() {
        val s = svc.fromSdl(SDL)
        assertEquals("Query", s.queryType.name)
        assertEquals("Mutation", s.mutationType.name)
        assertEquals("Subscription", s.subscriptionType.name)
        assertEquals("Looks a user up", s.queryType.getFieldDefinition("user").description)
    }

    @Test fun `bad SDL gives a GraphQlException`() {
        assertFailsWith<GraphQlException> { svc.fromSdl("type {") }
        assertFailsWith<GraphQlException> { svc.fromSdl("type Query { a: Missing }") }
    }

    @Test fun `introspection JSON round-trips to an equivalent schema`() {
        val s = svc.fromIntrospection(introspectionJson())
        val ref = svc.fromSdl(SDL)
        val names = { x: graphql.schema.GraphQLSchema -> x.allTypesAsList.map { it.name }.filter { !it.startsWith("__") }.toSortedSet() }
        assertEquals(names(ref), names(s))
        assertNotNull(s.queryType.getFieldDefinition("users"))
        assertEquals("The id", s.queryType.getFieldDefinition("user").getArgument("id").description)
        assertTrue(s.queryType.getFieldDefinition("old").isDeprecated)
    }

    @Test fun `introspection without __schema reports server errors`() {
        val e = assertFailsWith<GraphQlException> { svc.fromIntrospection("""{"errors":[{"message":"introspection disabled"}]}""") }
        assertTrue(e.message!!.contains("introspection disabled"))
        assertFailsWith<GraphQlException> { svc.fromIntrospection("not json") }
    }

    @Test fun `introspect over HTTP posts the introspection query and caches per url`() = withServer { s ->
        val body = introspectionJson()
        s.enqueue(json(body))
        val spec = GraphQlSpec(url = s.url(), headers = listOf(KeyValue("Authorization", "Bearer x")))
        val first = svc.load(spec)
        assertEquals("Bearer x", s.take().headers["Authorization"])
        val second = svc.load(spec)
        assertTrue(first === second)
        assertEquals(1, s.requestCount)
        s.enqueue(json(body))
        svc.load(spec, refresh = true)
        assertEquals(2, s.requestCount)
        svc.invalidate(spec.url)
        s.enqueue(json(body))
        svc.load(spec)
        assertEquals(3, s.requestCount)
    }

    @Test fun `introspection HTTP errors are reported`() = withServer { s ->
        s.enqueue(mockwebserver3.MockResponse.Builder().code(500).body("x").build())
        val e = assertFailsWith<GraphQlException> { svc.load(GraphQlSpec(url = s.url())) }
        assertTrue(e.message!!.contains("500"))
    }

    @Test fun `schema from SDL file relative to the collection dir`() {
        val dir = Files.createTempDirectory("lh-gql")
        Files.writeString(dir.resolve("api.graphql"), SDL)
        val s = svc.load(GraphQlSpec(url = "http://unused.invalid", schema = "api.graphql"), baseDir = dir)
        assertEquals("Query", s.queryType.name)
        Files.writeString(dir.resolve("api.json"), introspectionJson())
        assertEquals("Query", svc.load(GraphQlSpec(url = "x", schema = "api.json"), baseDir = dir).queryType.name)
        assertFailsWith<GraphQlException> { svc.load(GraphQlSpec(url = "x", schema = "missing.graphql"), baseDir = dir) }
    }

    // ---- validation --------------------------------------------------------------------------------------------

    private val schema = svc.fromSdl(SDL)

    @Test fun `valid query has no diagnostics`() {
        assertEquals(emptyList(), svc.validate("query(\$i: ID!) { user(id: \$i) { name friends { id } } }", schema))
        assertEquals(emptyList(), svc.checkSyntax("{ a }"))
    }

    @Test fun `syntax error reports line column and offset`() {
        val q = "{\n  user(id: 1) {\n    name\n  \n"
        val d = svc.validate(q, schema).single()
        assertEquals("error", d.severity)
        assertTrue(d.line >= 3, "line=${d.line}")
        assertTrue(d.offset in 0..q.length)
        assertTrue(svc.checkSyntax("{ a ").isNotEmpty())
    }

    @Test fun `unknown field and missing argument are reported with positions`() {
        val q = "{ user(id: 1) { nope } }"
        val d = svc.validate(q, schema)
        assertTrue(d.any { it.message.contains("nope") }, "d=$d")
        assertEquals(q.indexOf("nope"), d.first { it.message.contains("nope") }.offset)
        assertTrue(svc.validate("{ user { name } }", schema).any { it.message.contains("id") })
    }

    @Test fun `argument type mismatch and undefined variable`() {
        assertTrue(svc.validate("{ user(id: 1, role: NOPE) { name } }", schema).isNotEmpty())
        assertTrue(svc.validate("{ user(id: \$x) { name } }", schema).isNotEmpty())
    }

    @Test fun `validate without schema only checks syntax`() {
        assertEquals(emptyList(), svc.validate("{ whatever }", null))
        assertTrue(svc.validate("{", null).isNotEmpty())
    }
}
