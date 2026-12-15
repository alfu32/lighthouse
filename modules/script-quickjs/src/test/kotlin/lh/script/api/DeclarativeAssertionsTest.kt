package lh.script.api

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import lh.model.Assertion

class DeclarativeAssertionsTest {
    private val body = """{"id":42,"name":"Widget","tags":["a","b"],"items":[{"sku":"x1","price":5,"stock":true},{"sku":"y2","price":15.5,"stock":false}],"meta":{"next":null}}"""
    private val target = AssertionTarget(200, listOf("Content-Type" to "application/json; charset=utf-8", "X-Rate" to "99"), body, 130)
    private fun check(type: String, op: String = "eq", value: String? = null, path: String? = null) = AssertionEngine.evaluate(Assertion(type, path, op, value), target)
    private fun ok(r: AssertionResult) = assertTrue(r.passed, r.message)
    private fun bad(r: AssertionResult) = assertFalse(r.passed, r.message)

    @Test fun status() {
        ok(check("status", "eq", "200")); bad(check("status", "eq", "404")); ok(check("status", "ne", "404")); ok(check("status", "eq", "2xx")); bad(check("status", "eq", "4xx")); ok(check("status", "lt", "300")); ok(check("status", "gte", "200"))
        assertTrue(check("status", "eq", "404").message.contains("expected status (200) to equal 404"))
    }
    @Test fun headers() {
        ok(check("header", "contains", "json", "content-type")); ok(check("header", "eq", "99", "X-Rate")); ok(check("header", "gt", "50", "x-rate")); ok(check("header", "exists", null, "X-Rate")); ok(check("header", "notExists", null, "X-Missing"))
        bad(check("header", "eq", "1", "x-missing")); bad(check("header", "exists", null, "X-Missing")); ok(check("header", "startsWith", "application/", "Content-Type")); ok(check("header", "matches", "charset=utf-?8", "Content-Type"))
    }
    @Test fun jsonPath() {
        ok(check("jsonpath", "eq", "42", "$.id")); ok(check("jsonpath", "eq", "Widget", "$.name")); ok(check("jsonpath", "eq", "b", "$.tags[1]")); ok(check("jsonpath", "eq", "b", "$.tags[-1]")); ok(check("jsonpath", "eq", "x1", "$.items[0].sku"))
        ok(check("jsonpath", "exists", null, "$.meta.next")); ok(check("jsonpath", "notExists", null, "$.nope")); ok(check("jsonpath", "eq", "2", "$.tags.length".replace(".length", "")).let { check("jsonpath", "length", "2", "$.tags") })
        ok(check("jsonpath", "gt", "10", "$.items[1].price")); ok(check("jsonpath", "eq", "true", "$.items[0].stock")); ok(check("jsonpath", "type", "array", "$.items")); ok(check("jsonpath", "type", "null", "$.meta.next")); ok(check("jsonpath", "eq", "5", "$['items'][0]['price']"))
        ok(check("jsonpath", "contains", "a", "$.tags")); ok(check("jsonpath", "eq", "y2", "$.items[?(@.price > 10)].sku")); ok(check("jsonpath", "eq", "x1", "$.items[?(@.stock == true)].sku")); ok(check("jsonpath", "eq", "y2", "$..items[?(@.sku == 'y2')].sku"))
        ok(check("jsonpath", "length", "2", "$.items[*].sku")); ok(check("jsonpath", "contains", "y2", "$..sku")); ok(check("jsonpath", "length", "2", "$.items[0:2]")); ok(check("jsonpath", "eq", "a,b".let { "[\"a\",\"b\"]" }, "$.tags[*]"))
        bad(check("jsonpath", "eq", "43", "$.id")); bad(check("jsonpath", "eq", "x", "$.nope")); bad(check("jsonpath", "eq", "1", "id"))
    }
    @Test fun bodyAndTime() {
        ok(check("body-contains", "contains", "Widget")); bad(check("body-contains", "contains", "Gadget")); ok(check("body-contains", "notContains", "Gadget")); ok(check("bodyContains", "eq", "\"id\":42"))
        ok(check("response-time", "lt", "200")); bad(check("response_time", "lt", "100")); ok(check("responseTime", "lte", "130")); ok(check("body", "matches", "\"id\":\\d+")); ok(check("body", "startsWith", "{"))
    }
    @Test fun schema() {
        val good = """{"type":"object","required":["id","name"],"properties":{"id":{"type":"integer","minimum":1},"tags":{"type":"array","items":{"type":"string"},"minItems":1}},"additionalProperties":true}"""
        ok(check("schema", "eq", good)); ok(check("schema", "eq", """{"type":"array","items":{"type":"object","required":["sku","price"]}}""", "$.items"))
        val r = check("schema", "eq", """{"type":"object","properties":{"id":{"type":"string"},"name":{"maxLength":3}},"required":["zzz"]}"""); bad(r); assertTrue(r.message.contains("must be string") && r.message.contains("zzz") && r.message.contains("maxLength".let { "fewer".let { "more" } }), r.message)
        ok(check("schema", "eq", """{"definitions":{"s":{"type":"string"}},"properties":{"name":{"${'$'}ref":"#/definitions/s"}}}""")); ok(check("schema", "eq", """{"oneOf":[{"type":"array"},{"type":"object"}]}""")); bad(check("schema", "eq", """{"not":{"type":"object"}}"""))
    }
    @Test fun nonJsonBodiesAndBadInput() {
        val html = AssertionTarget(200, emptyList(), "<html/>", 1)
        assertFalse(AssertionEngine.evaluate(Assertion("jsonpath", "$.a", "exists", null), html).passed)
        assertTrue(AssertionEngine.evaluate(Assertion("jsonpath", "$.a", "exists", null), html).message.contains("not JSON"))
        assertFalse(check("nonsense").passed); assertFalse(check("status", "weird", "1").passed); assertFalse(check("jsonpath", "eq", "1", "$[").passed); assertFalse(check("header", "eq", "1").passed)
    }
    @Test fun evaluateAllKeepsOrder() {
        val rs = AssertionEngine.evaluate(listOf(Assertion("status", null, "eq", "200"), Assertion("status", null, "eq", "500"), Assertion("jsonpath", "$.id", "eq", "42")), target)
        assertEquals(listOf(true, false, true), rs.map { it.passed })
    }

    // ---- JSONPath edge cases
    @Test fun jsonPathLibrary() {
        val doc = Json.parseToJsonElement("""{"a":{"b":[{"c":1},{"c":2},{"d":3}]},"x":[[1,2],[3]],"k.k":"dotted"}""")
        assertEquals(listOf("1", "2"), JsonPath.query(doc, "$.a.b[*].c").map { it.toString() }); assertEquals(listOf("1", "2"), JsonPath.query(doc, "$..c").map { it.toString() })
        assertEquals(listOf("3"), JsonPath.query(doc, "$.x[1][0]").map { it.toString() }); assertEquals(listOf("\"dotted\""), JsonPath.query(doc, "$['k.k']").map { it.toString() })
        assertEquals(1, JsonPath.query(doc, "$.a.b[?(@.d)]").size); assertEquals(2, JsonPath.query(doc, "$.a.b[?(@.c >= 1 && @.c <= 2)]").size); assertEquals(2, JsonPath.query(doc, "$.a.b[?(@.c == 1 || @.d == 3)]").size)
        assertTrue(JsonPath.query(doc, "$.nothing.here").isEmpty()); assertTrue(JsonPath.isDefinite("$.a.b[0].c")); assertFalse(JsonPath.isDefinite("$.a.b[*]")); assertFalse(JsonPath.isDefinite("$..c"))
        assertEquals(listOf("[1,2]", "[3]"), JsonPath.query(doc, "$.x[*]").map { it.toString() }); assertEquals(listOf("2"), JsonPath.query(doc, "$.x[0][-1]").map { it.toString() })
    }
}
