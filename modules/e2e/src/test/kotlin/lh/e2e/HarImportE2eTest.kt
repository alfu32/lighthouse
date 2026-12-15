package lh.e2e

import lh.cli.MockRunOptions
import lh.cli.MockService
import lh.mock.MockStatus
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A HAR capture is imported with `lh import` and replayed by `lh mock ... --from-examples`. */
class HarImportE2eTest {
    @TempDir lateinit var tmp: Path

    private val har = """
        {"log":{"version":"1.2","entries":[
          {"_resourceType":"fetch","request":{"method":"GET","url":"https://shop.example.test/api/items?page=2","headers":[{"name":"Authorization","value":"Bearer e2e-live-token"}],"queryString":[{"name":"page","value":"2"}]},
           "response":{"status":200,"statusText":"OK","headers":[{"name":"Content-Type","value":"application/json"},{"name":"X-From","value":"har"}],"content":{"mimeType":"application/json","text":"{\"items\":[\"a\",\"b\"]}"}}},
          {"_resourceType":"fetch","request":{"method":"POST","url":"https://shop.example.test/api/orders","headers":[{"name":"Content-Type","value":"application/json"}],"queryString":[],"postData":{"mimeType":"application/json","text":"{\"sku\":1}"}},
           "response":{"status":201,"statusText":"Created","headers":[{"name":"Content-Type","value":"application/json"}],"content":{"mimeType":"application/json","text":"eyJpZCI6OX0=","encoding":"base64"}}}
        ]}}
    """.trimIndent()

    @Test fun importedHarIsServedByTheMockFromItsExamples(): Unit {
        val file = tmp.resolve("shop.har").also { Files.writeString(it, har) }
        val col = tmp.resolve("col")
        val imp = lh("import", file.toString(), "-o", col.toString())
        assertEquals(0, imp.code, imp.all)

        val out = ByteArrayOutputStream(); val err = ByteArrayOutputStream()
        val stop = CountDownLatch(1); val up = CountDownLatch(1)
        val st = AtomicReference<MockStatus>(); val failure = AtomicReference<Throwable>()
        var code = -1
        val t = thread {
            try { code = MockService.serve(col, PrintStream(out, true), PrintStream(err, true), stop, watch = false, options = MockRunOptions(fromExamples = true), started = { st.set(it); up.countDown() }) }
            catch (e: Throwable) { failure.set(e); up.countDown() }
        }
        try {
            assertTrue(up.await(30, TimeUnit.SECONDS), "mock did not start: $err")
            failure.get()?.let { throw it }
            val base = st.get().baseUrl!!
            val http = HttpClient.newHttpClient()
            val items = http.send(HttpRequest.newBuilder(URI("$base/api/items?page=2")).build(), HttpResponse.BodyHandlers.ofString())
            assertEquals(200, items.statusCode()); assertEquals("""{"items":["a","b"]}""", items.body())
            assertEquals("har", items.headers().firstValue("x-from").get())
            val order = http.send(HttpRequest.newBuilder(URI("$base/api/orders")).POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString())
            assertEquals(201, order.statusCode()); assertEquals("""{"id":9}""", order.body())
            assertFalse("e2e-live-token" in imp.out + imp.err)
        } finally {
            stop.countDown(); t.join(10_000)
        }
        assertEquals(0, code)
    }
}
