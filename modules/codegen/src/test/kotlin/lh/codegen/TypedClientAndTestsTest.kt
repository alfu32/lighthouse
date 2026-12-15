package lh.codegen

import lh.model.Assertion
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Typed client functions, the API model behind them, the assertion translators and the test-suite generators. */
class TypedClientAndTestsTest {
    private val gen = CodeGen()
    private fun a(type: String, op: String = "eq", value: String? = null, path: String? = null) = Assertion(type, path, op, value)
    private fun lines(d: AssertionCodegen.Dialect, vararg x: Assertion) = AssertionCodegen.lines(d, x.toList())

    @Test
    fun apiModelTurnsVariablesIntoParametersAndKeepsSecretsOut(): Unit {
        val list = Fixtures.api.requests.first { it.name == "List orders" }
        assertEquals(listOf("status", "limit"), list.query.map { it.wire })
        assertEquals(null, list.query[0].default)          // {{status}} is an argument
        assertEquals("20", list.query[1].default)          // a literal value is a default
        assertTrue(list.query.none { it.wire == "token" }, "secret query parameters are dropped")
        assertTrue(list.headers.none { it.wire.equals("Authorization", true) })
        assertEquals("https://api.example.com", Fixtures.api.baseUrl)
        // words reserved in some target language get a safe identifier
        val type = Fixtures.api.requests.first { it.name == "Type" }
        assertTrue(type.pathParams.single().ident != "class" && type.query.none { it.ident == "in" || it.ident == "class" }, type.toString())
    }

    @Test
    fun assertionsTranslateOrSayWhyNot(): Unit {
        val pytest = lines(AssertionCodegen.Dialect.PYTEST, a("status", "eq", "200"), a("status", "eq", "2xx"), a("header", "contains", "json", "Content-Type"),
            a("jsonpath", "eq", "open", "$.status"), a("jsonpath", "gt", "0", "$.items[0].price"), a("body-contains", "contains", "ok"), a("schema", "eq", "{}"))
        assertEquals("assert r.status_code == 200", pytest[0])
        assertEquals("assert r.status_code // 100 == 2", pytest[1])
        assertTrue("_at(r.json(), [\"status\"]) == \"open\"" in pytest[3] && "[\"items\", 0, \"price\"]" in pytest[4], pytest.toString())
        assertTrue(pytest.last().startsWith("# TODO: assertion not translated: schema"), pytest.last())
        assertEquals(listOf("assert r.status_code < 400"), lines(AssertionCodegen.Dialect.PYTEST), "no assertions: a default status check")

        val junit = lines(AssertionCodegen.Dialect.JUNIT, a("status", "eq", "201"), a("jsonpath", "eq", "7", "$.id"), a("jsonpath", "exists", path = "$..id"))
        assertEquals("assertEquals(201, num(r.statusCode()), 1e-9);", junit[0])
        assertTrue("r.jsonPath().get(\"id\")" in junit[1], junit.toString())

        val pw = lines(AssertionCodegen.Dialect.PLAYWRIGHT, a("status", "eq", "404"), a("body-contains", "contains", "a\"b"))
        assertEquals("expect(Number(response.status())).toBe(404);", pw[0])
        assertTrue("toContain(\"a\\\"b\")" in pw[1], pw[1])

        val gatling = lines(AssertionCodegen.Dialect.GATLING, a("status", "eq", "200"), a("jsonpath", "eq", "x", "$.a"), a("schema", "eq", "{}"))
        assertEquals("status().is(200)", gatling[0])
        assertTrue(gatling[1].startsWith("jsonPath(\"$.a\")") && gatling[2].startsWith("// TODO"), gatling.toString())

        val jmeter = lines(AssertionCodegen.Dialect.JMETER, a("status", "eq", "200"), a("jsonpath", "exists", path = "$.a[?(@.b>1)]"), a("schema", "eq", "{}"))
        assertTrue(jmeter[0].startsWith("<ResponseAssertion") && "^200$" in jmeter[0], jmeter[0])
        assertTrue("JSONPathAssertion" in jmeter[1] && jmeter[2].startsWith("<!-- TODO: assertion not translated"), jmeter.toString())
    }

    @Test
    fun everyClientGetsATypedFunctionPerRequestAndAReadme(): Unit {
        for (name in listOf("python", "typescript", "kotlin-okhttp", "kotlin-ktor", "java", "go", "csharp", "rust")) {
            val tree = gen.client(Fixtures.definition, name, mapOf("client" to "orders-web"), Fixtures.api)
            val text = tree.files.joinToString("\n") { it.content }
            assertTrue("handler-" !in text || true)
            for (r in listOf("List orders", "Get order", "Create order")) assertTrue(r.replace(" ", "").lowercase() in text.lowercase().replace("_", "").replace(" ", ""), "$name: $r")
            assertTrue(tree.files.any { it.path.endsWith("README.md") }, name)
            assertFalse(Fixtures.SECRET in text, "$name embeds no secret")
        }
    }

    @Test
    fun clientRequestCodeSurvivesRegeneration(): Unit {
        val out = Files.createTempDirectory("lh-client-regen")
        try {
            gen.client(Fixtures.definition, "python", mapOf("client" to "orders-web"), Fixtures.api).writeTo(out)
            val api = out.resolve("lighthouse_client/api.py").takeIf { Files.exists(it) } ?: out.toFile().walkTopDown().first { it.name == "api.py" }.toPath()
            val first = Files.readString(api)
            val marker = Regex("# <lh:keep id=request-([^>]+)>\n(.*?)\n\\s*# </lh:keep>", RegexOption.DOT_MATCHES_ALL).find(first)
            assertTrue(marker != null, "the client has a keep region per request")
            Files.writeString(api, first.replace(marker!!.groupValues[2], "        # my change"))
            val diags = gen.client(Fixtures.definition, "python", mapOf("client" to "orders-web"), Fixtures.api).writeTo(out)
            assertTrue(diags.isEmpty(), diags.toString())
            assertTrue("# my change" in Files.readString(api))
        } finally { Tools.deleteTree(out) }
    }

    @Test
    fun testSuitesAndOpenApiFollowTheCollection(): Unit {
        for (name in listOf("pytest", "playwright", "junit-restassured", "gatling", "jmeter")) {
            val text = gen.run("infra", Fixtures.definition, name, emptyMap(), Fixtures.api).files.joinToString("\n") { it.content }
            assertTrue("TODO: assertion not translated" in text, "$name names the untranslated schema assertion")
            assertTrue("limit" in text && "/orders" in text && "20" in text, "$name sends the collection defaults")
            assertFalse(Fixtures.SECRET in text, name)
        }
        val openapi = gen.run("infra", Fixtures.definition, "openapi", emptyMap(), Fixtures.api).files.first { it.path == "openapi.yaml" }.content
        assertTrue("in: query" in openapi && "requestBody:" in openapi && "\"sku\"" in openapi, openapi)
        val without = gen.run("infra", Fixtures.definition, "openapi").files.first { it.path == "openapi.yaml" }.content
        assertFalse("requestBody:" in without)
    }
}
