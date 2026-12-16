package lh.runner

import kotlinx.coroutines.runBlocking
import lh.http.HttpEngineConfig
import lh.model.*
import lh.storage.CollectionConfig
import lh.storage.FolderMeta
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The collection base URL plus the folder fragments is the path that actually goes over the wire. */
class FolderBaseUrlRunTest {
    @TempDir lateinit var tmp: Path

    private fun get(name: String, url: String) = Request(name = name, http = HttpSpec("GET", url))

    @Test fun requestTwoFoldersDeepIsSentToTheComposedPath() {
        TestServer().use { srv ->
            val col = buildCollection(
                tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base + "/api/", vars = listOf(KeyValue("ver", "v2"))),
                root = listOf(get("top", "ping")),
                folders = mapOf(
                    "orders" to (FolderMeta(baseUrl = "/{{ver}}/orders/") to listOf(get("one", "/one"))),
                    "orders/eu" to (FolderMeta(baseUrl = "eu") to listOf(get("deep", "items/7"), get("abs", srv.base + "/absolute"))),
                ),
            )
            val report = runBlocking { Runner(Engines.default(HttpEngineConfig(cookieStore = null)), NoScriptHooks).run(Planner.plan(col), null) }
            assertTrue(report.items.all { it.passed }, report.items.map { it.error }.toString())
            val paths = srv.seen.map { it.path }.toSet()
            assertEquals(setOf("/api/ping", "/api/v2/orders/one", "/api/v2/orders/eu/items/7", "/absolute"), paths)
        }
    }
}
