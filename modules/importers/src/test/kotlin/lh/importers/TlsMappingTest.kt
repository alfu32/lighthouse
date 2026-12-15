package lh.importers

import lh.model.HttpOptions
import lh.model.HttpSpec
import lh.model.Request
import lh.model.TlsConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** FR-TLS: curl's `-k` and `--cacert` map onto the request's TLS settings, both ways. */
class TlsMappingTest {
    private fun options(result: ImportResult): HttpOptions {
        fun walk(f: ImportedFolder): List<Request> = f.items.flatMap { when (it) { is ImportedRequest -> listOf(it.request); is ImportedFolder -> walk(it) } }
        return walk(result.collection!!.root).single().http!!.options
    }

    @Test fun `curl insecure and cacert import and export`() {
        val imported = options(CurlImporter.importText("curl -k --cacert certs/corp.pem https://x.test/a", "c.txt"))
        assertEquals(false, imported.verifyTls)
        assertEquals(TlsConfig(trustedCerts = listOf("certs/corp.pem")), imported.tls)
        val text = CurlExporter.export(Request(name = "r", http = HttpSpec("GET", "https://x.test/a", options = HttpOptions(tls = TlsConfig(verify = false, trustedCerts = listOf("certs/corp.pem")))))).text
        assertTrue(text.contains("-k") && text.contains("--cacert 'certs/corp.pem'"), text)
        val back = options(CurlImporter.importText(text, "re.txt"))
        assertEquals(false, back.verifyTls)
        assertEquals(listOf("certs/corp.pem"), back.tls?.trustedCerts)
    }
}
