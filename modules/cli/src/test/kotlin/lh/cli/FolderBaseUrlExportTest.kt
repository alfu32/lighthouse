package lh.cli

import lh.model.HttpSpec
import lh.model.Request
import lh.storage.CollectionConfig
import lh.storage.CollectionRepository
import lh.storage.FolderMeta
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Exports and `lh gen` see the URL a request is called with, folder fragments included. */
class FolderBaseUrlExportTest {
    @TempDir lateinit var tmp: Path

    private var n = 0
    private fun collection(): Path {
        val root = tmp.resolve("col${n++}")
        val repo = CollectionRepository()
        repo.create(root, "Shop")
        repo.saveConfig(root, CollectionConfig(name = "Shop", baseUrl = "https://shop.test/api"))
        repo.createFolder(root, "orders", FolderMeta(baseUrl = "/v2/orders"))
        repo.createFolder(root, "orders/eu", FolderMeta(baseUrl = "eu"))
        repo.createRequest(root, "orders/eu", Request(name = "list", http = HttpSpec("GET", "items")))
        return root
    }

    @Test fun harAndInsomniaExportsCarryTheFullUrl() {
        for (format in listOf("har", "insomnia", "postman")) {
            val out = tmp.resolve("out.$format.json")
            val r = captureCli("export", collection().toString(), "--format", format, "--out", out.toString())
            assertEquals(0, r.code, r.all)
            assertTrue("https://shop.test/api/v2/orders/eu/items" in out.readText().replace("\\/", "/"), "$format: ${out.readText()}")
        }
    }

    @Test fun mocksFromExamplesServeTheComposedPath() {
        val root = collection()
        CollectionRepository().saveExamples(root, "orders/eu/list.req.yaml", listOf(lh.storage.Example("ok", 200, body = "[]")))
        val def = lh.mock.ExampleCollections.fromSource(root).def
        assertTrue(def.routes.any { it.match.path == "/api/v2/orders/eu/items" }, def.routes.toString())
    }

    @Test fun curlSnippetUsesTheComposedUrl() {
        val r = captureCli("gen", "snippet", collection().toString(), "--request", "orders/eu/list", "--target", "curl")
        assertTrue("https://shop.test/api/v2/orders/eu/items" in r.all, r.all)
    }
}
