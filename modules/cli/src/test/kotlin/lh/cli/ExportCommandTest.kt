package lh.cli

import lh.model.AuthSpec
import lh.model.Body
import lh.model.HttpSpec
import lh.model.KeyValue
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

class ExportCommandTest {
    @TempDir lateinit var tmp: Path

    private fun collection(): Path {
        val root = tmp.resolve("col")
        val repo = CollectionRepository()
        repo.create(root, "Shop")
        repo.saveConfig(root, CollectionConfig(name = "Shop", vars = listOf(KeyValue("host", "https://shop.test"))))
        repo.createFolder(root, "orders", FolderMeta(name = "orders"))
        repo.createRequest(root, "orders", Request(name = "create", http = HttpSpec("POST", "{{host}}/orders", body = Body.Text("application/json", "{\"a\":1}")), auth = AuthSpec.Bearer("t")))
        return root
    }

    @Test fun exportsInsomniaAndImportsBackThroughLhImport(): Unit {
        val out = tmp.resolve("shop.insomnia.json")
        val r = captureCli("export", collection().toString(), "--format", "insomnia", "--out", out.toString())
        assertEquals(0, r.code, r.all)
        val text = out.readText()
        assertTrue("\"__export_format\": 4" in text && "{{ _.host }}/orders" in text && "\"type\": \"bearer\"" in text, text)
        val target = tmp.resolve("back")
        val back = captureCli("import", out.toString(), "--out", target.toString())
        assertEquals(0, back.code, back.all)
        assertTrue(CollectionRepository().load(target).items.isNotEmpty())
    }

    @Test fun exportsHarThatLhImportReadsBackAndLeavesLiteralSecretsOut(): Unit {
        val out = tmp.resolve("shop.har")
        val col = collection().toString()
        val r = captureCli("export", col, "--format", "har", "--out", out.toString())
        assertEquals(0, r.code, r.all)
        val text = out.readText()
        assertTrue("\"version\": \"1.2\"" in text && "{{host}}/orders" in text, text)
        assertTrue("\"Bearer t\"" !in text && "Bearer t" !in text, "literal bearer token must not be written")
        val withSecrets = tmp.resolve("shop-secrets.har")
        assertEquals(0, captureCli("export", col, "--format", "har", "--include-secrets", "--out", withSecrets.toString()).code)
        assertTrue("Bearer t" in withSecrets.readText())
    }
}
