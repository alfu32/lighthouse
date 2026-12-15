package lh.report

import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import lh.exec.ExecEvent
import lh.exec.HttpResponse
import lh.exec.Timings
import org.w3c.dom.Element
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReportersTest {
    private val report = RunReport(
        name = "Shop API", startedAtEpochMs = 1_700_000_000_000, environment = "staging",
        items = listOf(
            ItemResult("List <orders>", "orders", 1, 200, "OK", 120, 512, listOf(TestCase("status is 200", true), TestCase("has \"items\" & total", false, "expected 3 got 2")), logs = listOf("hello")),
            ItemResult("Create order", "orders", 1, 201, "Created", 80, 10, listOf(TestCase("created", true))),
            ItemResult("Ping", null, 2, null, null, 5, null, error = "Connection refused"),
            ItemResult("No tests", "misc", 1, 204, "No Content", 3),
        ),
    )

    @Test fun `exit code follows pass fail`() {
        assertEquals(1, report.exitCode)
        assertEquals(0, RunReport("ok", 0, listOf(ItemResult("a", tests = listOf(TestCase("t", true))))).exitCode)
        assertEquals(0, RunReport("empty", 0, emptyList()).exitCode)
    }

    @Test fun `console golden output`() {
        val expected = """
            Shop API  (env: staging)

            orders
              ✗ List <orders> [#1]  (200 OK, 120 ms)
                  ✓ status is 200
                  ✗ has "items" & total — expected 3 got 2
                  > hello
              ✓ Create order [#1]  (201 Created, 80 ms)
                  ✓ created
              ✗ Ping [#2]  (no response, 5 ms)
                  error: Connection refused

            misc
              ✓ No tests [#1]  (204 No Content, 3 ms)

            Requests: 4  Tests: 3  failed: 1  Errors: 1  Time: 208 ms
            FAIL
        """.trimIndent() + "\n"
        assertEquals(expected, ConsoleReporter().render(report))
    }

    @Test fun `console omits iteration marker when single iteration`() {
        val r = RunReport("r", 0, listOf(ItemResult("a", status = 200, statusText = "OK", durationMs = 1, tests = listOf(TestCase("t", true)))))
        assertEquals("r\n  ✓ a  (200 OK, 1 ms)\n      ✓ t\n\nRequests: 1  Tests: 1  failed: 0  Errors: 0  Time: 1 ms\nPASS\n", ConsoleReporter().render(r))
    }

    @Test fun `console ansi only when requested`() {
        assertFalse(ConsoleReporter(false).render(report).contains('\u001b'))
        assertTrue(ConsoleReporter(true).render(report).contains('\u001b'))
    }

    @Test fun `json report conforms to bundled schema and numbers match`() {
        val schemaText = javaClass.getResourceAsStream("/lh/report/report.schema.json")!!.readBytes().decodeToString()
        val schema = Json.parseToJsonElement(schemaText).jsonObject
        val doc = Json.parseToJsonElement(JsonReporter().render(report)).jsonObject
        validate(doc, schema)
        assertEquals(1, doc["schemaVersion"]!!.jsonPrimitive.int)
        assertEquals(false, doc["passed"]!!.jsonPrimitive.boolean)
        val summary = doc["summary"]!!.jsonObject
        assertEquals(4, summary["requests"]!!.jsonPrimitive.int)
        assertEquals(3, summary["tests"]!!.jsonPrimitive.int)
        assertEquals(1, summary["failedTests"]!!.jsonPrimitive.int)
        assertEquals(1, summary["erroredRequests"]!!.jsonPrimitive.int)
        assertEquals(4, doc["items"]!!.jsonArray.size)
    }

    /** Minimal JSON-schema subset check: required, type, const, nested properties/items. */
    private fun validate(value: kotlinx.serialization.json.JsonElement, schema: JsonObject, path: String = "$") {
        schema["const"]?.let { assertEquals(it, value, "$path const") }
        schema["type"]?.let { t ->
            val types = if (t is JsonArray) t.map { it.jsonPrimitive.content } else listOf(t.jsonPrimitive.content)
            val actual = when {
                value is kotlinx.serialization.json.JsonNull -> "null"
                value is JsonObject -> "object"
                value is JsonArray -> "array"
                value.jsonPrimitive.isString -> "string"
                value.jsonPrimitive.content in setOf("true", "false") -> "boolean"
                value.jsonPrimitive.content.toLongOrNull() != null -> "integer"
                else -> "number"
            }
            assertTrue(actual in types || (actual == "integer" && "number" in types), "$path expected $types got $actual")
        }
        if (value is JsonObject) {
            (schema["required"] as? JsonArray)?.forEach { assertTrue(it.jsonPrimitive.content in value, "$path missing ${it.jsonPrimitive.content}") }
            (schema["properties"] as? JsonObject)?.forEach { (k, s) -> value[k]?.let { validate(it, s.jsonObject, "$path.$k") } }
        }
        if (value is JsonArray) schema["items"]?.let { s -> value.forEachIndexed { i, v -> validate(v, s.jsonObject, "$path[$i]") } }
    }

    private fun parseXml(xml: String): Element {
        val f = DocumentBuilderFactory.newInstance()
        f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        return f.newDocumentBuilder().parse(xml.byteInputStream()).documentElement
    }

    @Test fun `junit xml is well formed with correct counts`() {
        val root = parseXml(JUnitReporter().render(report))
        assertEquals("testsuites", root.tagName)
        // cases: List(2 tests) + Create(1) + Ping(error=1) + NoTests(1) = 5
        assertEquals("5", root.getAttribute("tests"))
        assertEquals("1", root.getAttribute("failures"))
        assertEquals("1", root.getAttribute("errors"))
        val suites = root.getElementsByTagName("testsuite")
        assertEquals(3, suites.length) // orders, Shop API (folderless Ping), misc
        val cases = root.getElementsByTagName("testcase")
        assertEquals(5, cases.length)
        assertEquals(1, root.getElementsByTagName("failure").length)
        assertEquals("expected 3 got 2", (root.getElementsByTagName("failure").item(0) as Element).getAttribute("message"))
        assertEquals(1, root.getElementsByTagName("error").length)
        assertEquals(1, root.getElementsByTagName("system-out").length)
    }

    @Test fun `junit escapes and strips illegal characters`() {
        assertEquals("a&amp;b&lt;c&gt;&quot;d&quot;&apos;", JUnitReporter.esc("a&b<c>\"d\"'"))
        assertEquals("ab", JUnitReporter.esc("a\u0000b"))
        val r = RunReport("x", 0, listOf(ItemResult("n\u0001ame <&>", tests = listOf(TestCase("t\"", false, "m\u0002<>")))))
        parseXml(JUnitReporter().render(r)) // must not throw
    }

    @Test fun `html is self contained and escapes everything`() {
        val evil = RunReport("<script>alert(1)</script>", 0, listOf(ItemResult("<img src=x onerror=alert(1)>", "f\"older", tests = listOf(TestCase("</td><script>", false, "'><b>")), logs = listOf("<script>x</script>"))), environment = "<e>")
        val html = HtmlReporter().render(evil)
        assertFalse(html.contains("<script>"), "no raw script tags")
        assertFalse(html.contains("<img"), "no raw img")
        assertTrue(html.contains("&lt;script&gt;alert(1)&lt;/script&gt;"))
        assertFalse(Regex("(src|href)=\"https?:").containsMatchIn(html), "no external references")
        assertTrue(html.contains("Content-Security-Policy"))
        assertTrue(html.startsWith("<!doctype html>"))
    }

    @Test fun `collector folds an event stream`() = runBlocking {
        val events = flowOf(
            ExecEvent.Started("Get"),
            ExecEvent.Log("info", "hi"),
            ExecEvent.Response(HttpResponse(200, "OK", emptyList(), ByteArray(7), Timings(totalMs = 42))),
            ExecEvent.TestResult("a", true), ExecEvent.TestResult("b", false, "nope"),
            ExecEvent.Completed,
        )
        val item = ReportCollector.collect("Get", events, "folder", 3)
        assertEquals(200, item.status); assertEquals(42, item.durationMs); assertEquals(7L, item.sizeBytes)
        assertEquals(listOf(TestCase("a", true), TestCase("b", false, "nope")), item.tests)
        assertEquals(listOf("[info] hi"), item.logs)
        assertFalse(item.passed)
        assertEquals(3, item.iteration)
        val failed = ReportCollector.collect("X", flowOf(ExecEvent.Started("X"), ExecEvent.Failed("boom")))
        assertEquals("boom", failed.error)
        val thrown = ReportCollector.collect("Y", kotlinx.coroutines.flow.flow { throw IllegalStateException("flow broke") })
        assertEquals("flow broke", thrown.error)
    }
}
