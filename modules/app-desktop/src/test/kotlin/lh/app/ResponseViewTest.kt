package lh.app

import lh.app.vm.KeyValueRows
import lh.app.vm.ResponseViews
import lh.exec.HttpResponse
import lh.exec.Timings
import lh.model.KeyValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ResponseViewTest {
    private fun response(body: ByteArray, ct: String?, extra: List<Pair<String, String>> = emptyList(), status: Int = 200) =
        HttpResponse(status, "OK", listOfNotNull(ct?.let { "Content-Type" to it }) + extra, body, Timings(totalMs = 1500))

    @Test
    fun prettyPrintsJsonAndKeepsRaw() {
        val v = ResponseViews.from(response("""{"a":1,"b":[true,null]}""".toByteArray(), "application/json; charset=utf-8"))
        assertEquals("json", v.language)
        assertTrue(v.pretty.contains("\n  \"a\": 1"))
        assertEquals("""{"a":1,"b":[true,null]}""", v.raw)
        assertEquals("1.50 s", v.durationLabel)
    }

    @Test
    fun invalidJsonFallsBackToRawText() {
        val v = ResponseViews.from(response("{oops".toByteArray(), "application/json"))
        assertEquals("{oops", v.pretty)
    }

    @Test
    fun prettyPrintsXml() {
        val v = ResponseViews.from(response("<a><b>1</b></a>".toByteArray(), "application/xml"))
        assertEquals("xml", v.language)
        assertTrue(v.pretty.lines().size > 1, v.pretty)
    }

    @Test
    fun sniffsJsonWithoutContentType() {
        assertEquals("json", ResponseViews.from(response("[1,2]".toByteArray(), null)).language)
    }

    @Test
    fun decodesUsingTheDeclaredCharset() {
        val v = ResponseViews.from(response("café".toByteArray(Charsets.ISO_8859_1), "text/plain; charset=ISO-8859-1"))
        assertEquals("café", v.raw)
    }

    @Test
    fun binaryBodiesAreMarkedBinaryKeepTheirBytesAndPreferTheHexViewer() {
        val bytes = byteArrayOf(0, 1, 2, 3, 0x7f, 0)
        val v = ResponseViews.from(response(bytes, "application/octet-stream"))
        assertTrue(v.binary)
        assertEquals(lh.content.Viewer.HEX, v.kind.preferred)
        assertTrue(bytes.contentEquals(v.bodyBytes))
        assertEquals("plain", v.language)
    }

    @Test
    fun octetStreamJsonIsText() {
        val v = ResponseViews.from(response("""{"a":1}""".toByteArray(), "application/octet-stream"))
        assertTrue(!v.binary)
        assertEquals("json", v.language)
    }

    @Test
    fun parsesSetCookieHeaders() {
        val v = ResponseViews.from(response("x".toByteArray(), "text/plain", listOf("Set-Cookie" to "sid=abc; Path=/; HttpOnly")))
        assertEquals("sid", v.cookies.single().name)
        assertEquals("abc", v.cookies.single().value)
        assertEquals("Path=/; HttpOnly", v.cookies.single().attributes)
    }

    @Test
    fun formatsSizesAndStatusClasses() {
        assertEquals("12 B", ResponseViews.formatSize(12))
        assertEquals("1.5 KB", ResponseViews.formatSize(1536))
        assertEquals("2.0 MB", ResponseViews.formatSize(2L shl 20))
        assertEquals("success", ResponseViews.statusClass(204))
        assertEquals("client-error", ResponseViews.statusClass(404))
        assertEquals("server-error", ResponseViews.statusClass(503))
    }

    @Test
    fun spilledBodiesAreMarkedTruncated() {
        val r = HttpResponse(200, "OK", listOf("Content-Type" to "text/plain"), "preview".toByteArray(), Timings(), sizeBytes = 50_000_000, bodyFile = "/tmp/x")
        val v = ResponseViews.from(r)
        assertTrue(v.truncated)
        assertEquals("/tmp/x", v.bodyFile)
        assertEquals("47.7 MB", v.sizeLabel)
    }

    @Test
    fun keyValueRowsHelpers() {
        assertEquals(listOf(KeyValue("a", "1"), KeyValue("", "")), KeyValueRows.withTrailingBlank(listOf(KeyValue("a", "1"))))
        assertEquals(listOf(KeyValue("a", "1")), KeyValueRows.persisted(listOf(KeyValue("a", "1"), KeyValue("", ""))))
        assertEquals(listOf(KeyValue("a", "1"), KeyValue("b", "")), KeyValueRows.parseQuery("http://x/p?a=1&b#frag"))
        assertEquals(listOf("id", "n"), KeyValueRows.pathParamNames("http://h:80/a/:id/b/:n?x=:z"))
        assertFalse(KeyValueRows.pathParamNames("http://h:80/a").isNotEmpty())
        assertNotNull(KeyValueRows.withTrailingBlank(emptyList()))
    }

    @Test
    fun hugeJsonBodiesUseTheLinearFormatterInsteadOfATree() {
        val big = buildString { append("[\n"); repeat(30_000) { append("{\"id\":$it,\"name\":\"item-$it\",\"tags\":[\"a\",\"b\"],\"ok\":true},") }; append("{}]") }
        assertTrue(big.length > ResponseViews.STRICT_PRETTY_MAX_CHARS)
        val v = ResponseViews.from(lh.exec.HttpResponse(200, "OK", listOf("Content-Type" to "application/json"), big.toByteArray(), lh.exec.Timings(totalMs = 1)))
        assertFalse(v.truncated)
        assertTrue(v.pretty.lines().size > 100_000, "pretty-printed into many lines: ${v.pretty.lines().size}")
        assertEquals(big.length, v.raw.length)
    }
}
