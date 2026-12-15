package lh.importers

import lh.model.AuthSpec
import lh.model.Body
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HarTest {
    @TempDir lateinit var tmp: Path

    private fun har(vararg entries: String) = """{"log":{"version":"1.2","entries":[${entries.joinToString(",")}]}}"""

    private fun entry(
        url: String = "https://api.example.test/a", method: String = "GET", headers: String = "[]", extra: String = "", status: Int = 200,
        mime: String = "application/json", text: String? = "{}", enc: String? = null, respHeaders: String = "[]", rt: String? = null, page: String? = null,
        size: Int? = null,
    ): String {
        val content = buildString {
            append("""{"mimeType":"$mime"""")
            if (text != null) append(""","text":${kotlinx.serialization.json.JsonPrimitive(text)}""")
            if (enc != null) append(""","encoding":"$enc"""")
            if (size != null) append(""","size":$size""")
            append("}")
        }
        val pre = (rt?.let { """"_resourceType":"$it",""" } ?: "") + (page?.let { """"pageref":"$it",""" } ?: "")
        return """{$pre"request":{"method":"$method","url":"$url","headers":$headers$extra},"response":{"status":$status,"headers":$respHeaders,"content":$content}}"""
    }

    private fun import(text: String, o: HarOptions = HarOptions()) = HarImporter.importText(text, "t.har", o)

    private fun requests(f: ImportedFolder): List<ImportedRequest> = f.items.flatMap { if (it is ImportedFolder) requests(it) else listOf(it as ImportedRequest) }
    private fun ImportResult.reqs() = requests(collection!!.root)
    private fun ImportResult.http(i: Int = 0) = reqs()[i].request.http!!
    private fun ImportResult.msgs() = diagnostics.joinToString("\n") { it.message }

    @Test fun `names are METHOD path with a suffix for duplicates and the query is decoded once`() {
        val r = import(har(
            entry(url = "https://api.example.test/a/b?q=a%20b&x=1", extra = ""","queryString":[{"name":"q","value":"a b"},{"name":"x","value":"1"}]"""),
            entry(url = "https://api.example.test/a/b?q=other"),
        ))
        assertEquals(listOf("GET /a/b", "GET /a/b (2)"), r.reqs().map { it.request.name })
        assertEquals("a b", r.http(0).query[0].value)
        assertEquals("{{baseUrl}}/a/b", r.http(0).url)
        assertEquals("other", r.http(1).query.single().value) // derived from the URL when queryString is absent
    }

    @Test fun `browser headers are dropped by default and kept on request`() {
        val h = """[{"name":":authority","value":"x"},{"name":"Host","value":"h"},{"name":"Content-Length","value":"2"},{"name":"Connection","value":"k"},{"name":"Accept-Encoding","value":"gzip"},{"name":"sec-fetch-mode","value":"cors"},{"name":"Accept","value":"*/*"}]"""
        val r = import(har(entry(headers = h)))
        assertEquals(listOf("Accept"), r.http().headers.map { it.key })
        assertTrue(r.msgs().contains("dropped browser-added headers"))
        val all = import(har(entry(headers = h)), HarOptions(keepAllHeaders = true))
        assertEquals(listOf("Host", "Content-Length", "Connection", "Accept-Encoding", "sec-fetch-mode", "Accept"), all.http().headers.map { it.key })
    }

    @Test fun `cookies are dropped unless kept and then become secret variables`() {
        val h = """[{"name":"Cookie","value":"sid=live-cookie-value"}]"""
        val dropped = import(har(entry(headers = h)))
        assertTrue(dropped.http().headers.isEmpty()); assertTrue(dropped.environments.isEmpty())
        val kept = import(har(entry(headers = h)), HarOptions(keepCookies = true))
        assertEquals("{{cookie}}", kept.http().headers.single().value)
        val env = kept.environments.single()
        assertTrue(env.vars.single().secret); assertEquals("sid=live-cookie-value", env.vars.single().value)
        assertFalse(goldenJson.encodeToString(ImportedCollection.serializer(), kept.collection!!).contains("live-cookie-value"))
    }

    @Test fun `bearer basic and api key secrets leave the requests and are reported`() {
        val r = import(har(
            entry(url = "https://api.example.test/1", headers = """[{"name":"Authorization","value":"Bearer live-token-aaa"},{"name":"X-API-Key","value":"live-key-bbb"}]"""),
            entry(url = "https://api.example.test/2", headers = """[{"name":"Authorization","value":"Basic dXNlcjpsaXZlLXB3"}]"""),
            entry(url = "https://api.example.test/3?api_key=live-key-ccc"),
        ))
        assertEquals(AuthSpec.Bearer("{{bearer_token}}"), r.reqs()[0].request.auth)
        assertEquals(AuthSpec.Basic("user", "{{basic_password}}"), r.reqs()[1].request.auth)
        assertEquals("{{x_api_key}}", r.reqs()[0].request.http!!.headers.single().value)
        assertEquals("{{api_key}}", r.reqs()[2].request.http!!.query.single().value)
        val secrets = r.environments.single().vars
        assertTrue(secrets.all { it.secret })
        assertEquals(setOf("live-token-aaa", "live-key-bbb", "live-pw", "live-key-ccc"), secrets.map { it.value }.toSet())
        val model = goldenJson.encodeToString(ImportedCollection.serializer(), r.collection!!)
        listOf("live-token-aaa", "live-key-bbb", "live-pw", "live-key-ccc", "dXNlcjpsaXZlLXB3").forEach { assertFalse(model.contains(it), it) }
        val report = r.diagnostics.joinToString { it.message + it.where }
        listOf("live-token-aaa", "live-key-bbb", "live-pw", "live-key-ccc").forEach { assertFalse(report.contains(it)) }
        assertTrue(r.diagnostics.any { it.severity == Severity.WARNING && it.message.contains("secret variables") })
    }

    @Test fun `baseUrl is extracted only for a single host`() {
        val one = import(har(entry(url = "https://a.example.test/x"), entry(url = "https://a.example.test/y")))
        assertEquals("https://a.example.test", one.collection!!.root.vars.single { it.key == "baseUrl" }.value)
        val two = import(har(entry(url = "https://a.example.test/x"), entry(url = "https://b.example.test/y")))
        assertTrue(two.collection!!.root.vars.isEmpty())
        assertEquals("https://b.example.test/y", two.http(1).url)
        // two hosts -> folders by host
        assertEquals(listOf("a.example.test", "b.example.test"), two.collection!!.root.items.map { it.name })
    }

    @Test fun `static assets are skipped and counted, XHR filter and other filters work`() {
        val text = har(
            entry(url = "https://a.example.test/app.js", mime = "application/javascript"),
            entry(url = "https://a.example.test/logo.png", mime = "image/png", rt = "image"),
            entry(url = "https://a.example.test/page", mime = "text/html", rt = "document"),
            entry(url = "https://a.example.test/api/x", rt = "xhr"),
            entry(url = "https://a.example.test/api/err", rt = "fetch", status = 500),
        )
        val d = import(text)
        assertEquals(3, d.reqs().size)
        assertTrue(d.msgs().contains("skipped 2 static asset entries"))
        assertEquals(5, import(text, HarOptions(includeStatic = true)).reqs().size)
        assertEquals(listOf("GET /api/x", "GET /api/err"), import(text, HarOptions(onlyXhr = true)).reqs().map { it.request.name })
        assertEquals(listOf("GET /api/err"), import(text, HarOptions(statuses = listOf("5xx"))).reqs().map { it.request.name })
        assertEquals(listOf("GET /page"), import(text, HarOptions(mimeTypes = listOf("text/*"))).reqs().map { it.request.name })
        assertEquals(listOf("GET /api/x"), import(text, HarOptions(urlPattern = "/api/x$")).reqs().map { it.request.name })
        assertEquals(3, import(text, HarOptions(hosts = listOf("*.example.test"))).reqs().size)
        assertEquals(0, import(text, HarOptions(hosts = listOf("other.test"))).reqs().size)
    }

    @Test fun `identical requests are merged and their responses kept as extra examples`() {
        val text = har(entry(url = "https://a.example.test/p", status = 200), entry(url = "https://a.example.test/p", status = 500, text = "{\"e\":1}"))
        assertEquals(2, import(text).reqs().size)
        val m = import(text, HarOptions(dedupe = true))
        assertEquals(1, m.reqs().size)
        assertEquals(listOf(200, 500), m.reqs()[0].examples.map { it.status })
    }

    @Test fun `grouping by page then flat and by host and first segment`() {
        val withPages = """{"log":{"pages":[{"id":"p1","title":"Home"},{"id":"p2","title":"Cart"}],"entries":[
            ${entry(url = "https://a.example.test/x", page = "p1")},${entry(url = "https://a.example.test/y", page = "p2")},${entry(url = "https://a.example.test/z", page = "p1")}]}}"""
        val r = import(withPages)
        assertEquals(listOf("Home", "Cart"), r.collection!!.root.items.map { it.name })
        assertEquals(2, (r.collection!!.root.items[0] as ImportedFolder).items.size)
        assertTrue(import(withPages, HarOptions(flat = true)).collection!!.root.items.all { it is ImportedRequest })
        val seg = import(har(entry(url = "https://a.example.test/users/1"), entry(url = "https://a.example.test/orders/2"), entry(url = "https://a.example.test/users/3")))
        assertEquals(listOf("users", "orders"), seg.collection!!.root.items.map { it.name })
    }

    @Test fun `request bodies json form multipart file parts raw multipart and base64`() {
        fun post(pd: String, ct: String = "") = entry(method = "POST", headers = if (ct.isEmpty()) "[]" else """[{"name":"Content-Type","value":"$ct"}]""", extra = ""","postData":$pd""")
        val json = import(har(post("""{"mimeType":"application/json","text":"{\"a\":1}"}""", "application/json"))).http()
        assertEquals(Body.Text("application/json", """{"a":1}"""), json.body); assertTrue(json.headers.isEmpty())
        val form = import(har(post("""{"mimeType":"application/x-www-form-urlencoded","text":"a=1%202","params":[{"name":"a","value":"1 2"}]}"""))).http().body as Body.Form
        assertEquals("1 2", form.fields.single().value)
        val formText = import(har(post("""{"mimeType":"application/x-www-form-urlencoded","text":"a=1%202&b=x"}"""))).http().body as Body.Form
        assertEquals(listOf("1 2", "x"), formText.fields.map { it.value })
        val mp = import(har(post("""{"mimeType":"multipart/form-data; boundary=BB","params":[{"name":"t","value":"v"},{"name":"f","fileName":"a.png","contentType":"image/png"}]}"""))).http().body as Body.Multipart
        assertEquals("a.png", mp.parts[1].filePath); assertNull(mp.parts[1].value); assertEquals("v", mp.parts[0].value)
        val raw = "--BB\r\nContent-Disposition: form-data; name=\"t\"\r\n\r\nv\r\n--BB\r\nContent-Disposition: form-data; name=\"f\"; filename=\"b.txt\"\r\nContent-Type: text/plain\r\n\r\ndata\r\n--BB--\r\n"
        val rawMp = import(har(post("""{"mimeType":"multipart/form-data; boundary=BB","text":"${raw.replace("\r", "\\r").replace("\n", "\\n").replace("\"", "\\\"")}"}"""))).http().body as Body.Multipart
        assertEquals("b.txt", rawMp.parts[1].filePath); assertEquals("text/plain", rawMp.parts[1].contentType)
        val b64 = import(har(post("""{"mimeType":"text/plain","text":"aGk=","encoding":"base64"}"""))).http().body
        assertEquals(Body.Text("text/plain", "hi"), b64)
        val bin = import(har(post("""{"mimeType":"application/octet-stream","text":"/wA=","encoding":"base64"}""")))
        assertEquals(Body.None, bin.http().body); assertTrue(bin.msgs().contains("binary request body"))
        val both = import(har(post("""{"mimeType":"text/plain","text":"raw","params":[]}"""))).http().body
        assertEquals(Body.Text("text/plain", "raw"), both)
    }

    @Test fun `responses become examples with base64 text and diagnostics for absent, binary and oversized bodies`() {
        val r = import(har(
            entry(url = "https://a.example.test/b64", text = "aGVsbG8=", enc = "base64", mime = "text/plain", respHeaders = """[{"name":"Set-Cookie","value":"s=1"},{"name":"X-A","value":"1"}]"""),
            entry(url = "https://a.example.test/bin", text = "/wA=", enc = "base64", mime = "application/octet-stream"),
            entry(url = "https://a.example.test/none", text = null, size = 50),
            entry(url = "https://a.example.test/big", text = "x".repeat(100)),
        ), HarOptions(maxExampleBytes = 10))
        val ex = r.reqs().map { it.examples.single() }
        assertEquals("hello", ex[0].body); assertEquals(listOf("X-A", "Content-Type"), ex[0].headers.map { it.key })
        assertNull(ex[1].body); assertNull(ex[2].body); assertEquals(10, ex[3].body!!.length)
        val m = r.msgs()
        assertTrue(m.contains("binary response body") && m.contains("not in the capture") && m.contains("truncated to 10 bytes"), m)
        val off = import(har(entry()), HarOptions(includeResponses = false))
        assertTrue(off.reqs().single().examples.isEmpty())
    }

    @Test fun `websocket frames sse and graphql become protocol requests`() {
        val ws = entry(url = "wss://a.example.test/live", rt = "websocket", headers = """[{"name":"Sec-WebSocket-Protocol","value":"chat, v2"},{"name":"Upgrade","value":"websocket"}]""")
            .dropLast(1) + ""","_webSocketMessages":[{"type":"send","opcode":1,"data":"hi"},{"type":"receive","opcode":1,"data":"yo"},{"type":"send","opcode":2,"data":"AAE="}]}"""
        val sse = entry(url = "https://a.example.test/events", mime = "text/event-stream", text = "data: 1\n\n")
        val gql = entry(method = "POST", url = "https://a.example.test/graphql", headers = """[{"name":"Content-Type","value":"application/json"}]""",
            extra = ""","postData":{"mimeType":"application/json","text":"{\"operationName\":\"Q\",\"query\":\"query Q { a }\",\"variables\":{\"x\":1}}"}""")
        val r = import(har(ws, sse, gql))
        val w = r.reqs().single { it.request.protocol == "websocket" }.request.websocket!!
        assertEquals("wss://a.example.test/live", w.url); assertEquals(listOf("chat", "v2"), w.subprotocols)
        assertEquals(listOf("hi" to "text", "AAE=" to "base64"), w.messages.map { it.payload to it.encoding })
        assertEquals("{{baseUrl}}/events", r.reqs().single { it.request.protocol == "sse" }.request.sse!!.url)
        val g = r.reqs().single { it.request.protocol == "graphql" }.request.graphql!!
        assertEquals("query Q { a }", g.query); assertEquals("Q", g.operationName); assertEquals("""{"x":1}""", g.variables)
        assertTrue(g.headers.isEmpty())
    }

    @Test fun `malformed entries are skipped with their index and never crash`() {
        val r = import("""{"log":{"entries":[1,{"request":{}},{"request":{"url":"nope"}},${entry()},null,{"request":{"method":"GET","url":"https://a.example.test/ok","headers":[{"name":5}],"queryString":"x"}}]}}""")
        assertEquals(2, r.reqs().size)
        listOf(0, 1, 2, 4).forEach { i -> assertTrue(r.diagnostics.any { it.where == "entry $i" }, "entry $i") }
        assertTrue(HarImporter.importText("not json", "x").hasErrors)
        assertTrue(HarImporter.importText("""{"log":{}}""", "x").hasErrors)
        assertEquals(0, import("""{"log":{"entries":[]}}""").reqs().size)
    }

    @Test fun `BOM and detection by extension and by content`() {
        val text = "\uFEFF" + har(entry())
        assertTrue(HarImporter.supportsText(text))
        val noExt = tmp.resolve("capture.json").also { Files.writeString(it, text) }
        val har = tmp.resolve("capture.har").also { Files.write(it, byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + har(entry(), entry(url = "https://a.example.test/caf\u00e9")).toByteArray()) }
        assertEquals("har", Importers.detect(noExt)?.id)
        assertEquals("har", Importers.detect(har)?.id)
        assertEquals(2, Importers.import(har).let { requests(it.collection!!.root).size })
        assertEquals(1, Importers.import(har, HarOptions(urlPattern = "caf")).let { requests(it.collection!!.root).size })
        assertNull(Importers.detect(tmp.resolve("missing.json")))
        val notHar = tmp.resolve("other.json").also { Files.writeString(it, """{"foo":1}""") }
        assertTrue(Importers.detect(notHar) !== HarImporter)
    }
}
