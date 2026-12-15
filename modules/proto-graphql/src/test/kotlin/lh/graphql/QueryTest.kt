package lh.graphql

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import lh.exec.ExecEvent
import lh.model.HttpSpec
import lh.model.KeyValue
import java.util.ServiceLoader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QueryTest {
    @Test fun `registered through ServiceLoader`() {
        val ids = ServiceLoader.load(lh.exec.ProtocolEngine::class.java).map { it.id }
        assertTrue("graphql" in ids, "ids=$ids")
    }

    @Test fun `query is one POST with query and variables`() = withServer { s ->
        s.enqueue(json("""{"data":{"user":{"name":"Ada"}}}"""))
        val ev = GraphQlEngine().run(gql(s.url(), "query(\$id: ID!){ user(id:\$id){ name } }", """{"id":"7"}"""))
        val rec = s.take()
        assertEquals("POST", rec.method)
        assertTrue(rec.headers["Content-Type"]!!.startsWith("application/json"))
        val body = gqlJson.parseToJsonElement(rec.body!!.utf8()).jsonObject
        assertEquals("query(\$id: ID!){ user(id:\$id){ name } }", body["query"]!!.jsonPrimitive.content)
        assertEquals("7", body["variables"]!!.jsonObject["id"]!!.jsonPrimitive.content)
        assertNull(body["operationName"])
        val resp = ev.filterIsInstance<ExecEvent.Response>().single().response
        assertEquals(200, resp.status)
        assertTrue(String(resp.body).contains("Ada"))
        assertTrue(ev.last() is ExecEvent.Completed, "last=${ev.last()}")
        assertNull(ev.failed)
    }

    @Test fun `errors array in a 200 response is surfaced as a warning log`() = withServer { s ->
        s.enqueue(json("""{"errors":[{"message":"boom"},{"message":"bang"}],"data":null}"""))
        val ev = GraphQlEngine().run(gql(s.url(), "{ a }"))
        assertTrue(ev.logs.any { it.contains("GraphQL errors (2)") && it.contains("boom") && it.contains("bang") }, "logs=${ev.logs}")
    }

    @Test fun `operationName is sent when the document has several operations`() = withServer { s ->
        s.enqueue(json("""{"data":{}}"""))
        GraphQlEngine().run(gql(s.url(), "query A { a } query B { b }", operationName = "B"))
        val body = gqlJson.parseToJsonElement(s.take().body!!.utf8()).jsonObject
        assertEquals("B", body["operationName"]!!.jsonPrimitive.content)
    }

    @Test fun `several operations without a name fail before sending`() = withServer { s ->
        val ev = GraphQlEngine().run(gql(s.url(), "query A { a } query B { b }"))
        assertNotNull(ev.failed)
        assertTrue(ev.failed!!.error.contains("operationName"))
        assertEquals(0, s.requestCount)
    }

    @Test fun `unknown operationName fails`() = withServer { s ->
        val ev = GraphQlEngine().run(gql(s.url(), "query A { a }", operationName = "Z"))
        assertTrue(ev.failed!!.error.contains("'Z' not found"))
    }

    @Test fun `invalid variables JSON fails`() = withServer { s ->
        val ev = GraphQlEngine().run(gql(s.url(), "{ a }", variables = "{nope"))
        assertTrue(ev.failed!!.error.startsWith("invalid variables JSON"), ev.failed!!.error)
        assertEquals(0, s.requestCount)
    }

    @Test fun `variables that are not an object fail`() = withServer { s ->
        val ev = GraphQlEngine().run(gql(s.url(), "{ a }", variables = "[1]"))
        assertTrue(ev.failed!!.error.startsWith("invalid variables JSON"))
    }

    @Test fun `unparseable query is still sent so the server reports the error`() = withServer { s ->
        s.enqueue(json("""{"errors":[{"message":"Syntax Error"}]}"""))
        val ev = GraphQlEngine().run(gql(s.url(), "{ a "))
        assertEquals(1, s.requestCount)
        assertNull(ev.failed)
    }

    @Test fun `placeholders resolve from request variables`() = withServer { s ->
        s.enqueue(json("""{"data":{}}"""))
        GraphQlEngine().run(gql("http://127.0.0.1:${s.port}/{{path}}", "{ a }", """{"x":"{{val}}"}""",
            headers = listOf(KeyValue("X-Tok", "{{tok}}")), vars = mapOf("path" to "gq", "val" to "42", "tok" to "abc")))
        val rec = s.take()
        assertEquals("/gq", rec.url.encodedPath)
        assertEquals("abc", rec.headers["X-Tok"])
        assertEquals("42", gqlJson.parseToJsonElement(rec.body!!.utf8()).jsonObject["variables"]!!.jsonObject["x"]!!.jsonPrimitive.content)
    }

    @Test fun `unresolved placeholders are reported`() = withServer { s ->
        s.enqueue(json("""{"data":{}}"""))
        val ev = GraphQlEngine().run(gql(s.url(), "{ a }", """{"x":"{{nope}}"}"""))
        assertTrue(ev.logs.any { it.contains("unresolved") && it.contains("nope") }, "logs=${ev.logs}")
    }

    @Test fun `headers from the http section (auth) merge with spec headers`() = withServer { s ->
        s.enqueue(json("""{"data":{}}"""))
        GraphQlEngine().run(gql(s.url(), "{ a }", headers = listOf(KeyValue("X-A", "1"), KeyValue("X-Off", "no", enabled = false)),
            http = HttpSpec(url = s.url(), headers = listOf(KeyValue("Authorization", "Bearer t")))))
        val rec = s.take()
        assertEquals("Bearer t", rec.headers["Authorization"])
        assertEquals("1", rec.headers["X-A"])
        assertNull(rec.headers["X-Off"])
    }

    @Test fun `user content type header wins over the default`() = withServer { s ->
        s.enqueue(json("""{"data":{}}"""))
        GraphQlEngine().run(gql(s.url(), "{ a }", headers = listOf(KeyValue("Content-Type", "application/json; charset=utf-8"))))
        assertEquals(1, s.take().headers.values("Content-Type").size)
    }

    @Test fun `http failure is reported as Failed`() {
        val ev = GraphQlEngine().run(gql("http://127.0.0.1:1/graphql", "{ a }"))
        assertNotNull(ev.failed)
    }

    @Test fun `missing graphql section fails`() {
        val r = lh.exec.ResolvedRequest(lh.model.Request(name = "x", protocol = "graphql"), emptyMap())
        assertTrue(GraphQlEngine().run(r).failed!!.error.contains("no graphql section"))
    }

    @Test fun `empty query fails`() = withServer { s ->
        assertTrue(GraphQlEngine().run(gql(s.url(), "  ")).failed!!.error.contains("empty query"))
    }

    @Test fun `unknown subscription transport fails`() = withServer { s ->
        val ev = GraphQlEngine().run(gql(s.url(), "subscription { ticks }", transport = "carrier-pigeon"))
        assertTrue(ev.failed!!.error.contains("carrier-pigeon"))
    }
}
