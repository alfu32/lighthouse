package lh.app

import kotlinx.coroutines.runBlocking
import lh.model.Environment
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import lh.storage.FolderMeta
import kotlin.test.Test
import kotlin.test.assertEquals

/** The URL the editor previews is the URL a send uses, with folder fragments composed in. */
class FolderBaseUrlPreviewTest {
    @Test
    fun previewEqualsSendForARequestTwoFoldersDeep(): Unit {
        val engine = FakeEngine()
        val c = newController(tempDir(), engine)
        val root = tempDir("col-")
        val ws = c.workspace
        val oc = ws.createCollection(root, "C")
        ws.repo.saveConfig(oc.root, oc.loaded.config.copy(baseUrl = "http://127.0.0.1:9/api/", vars = listOf(KeyValue("ver", "v2"))))
        ws.reload(oc.root)
        ws.repo.createFolder(oc.root, "orders", FolderMeta(baseUrl = "/{{ver}}/orders/"))
        ws.repo.createFolder(oc.root, "orders/eu", FolderMeta(baseUrl = "eu"))
        ws.reload(oc.root)
        val item = ws.repo.createRequest(oc.root, "orders/eu", Request(name = "list", http = HttpSpec("GET", "items/7")))
        ws.reload(oc.root)
        val tab = c.openRequest(oc.root, item.path, preview = false)!!
        val expected = "http://127.0.0.1:9/api/v2/orders/eu/items/7"

        assertEquals(expected, c.prepare(tab).url)
        runBlocking { c.send(tab).join() }
        assertEquals(expected, engine.sent.last().request.http!!.url)

        // the scope editor's effective-base preview composes the same way
        assertEquals("http://127.0.0.1:9/api/{{ver}}/orders/eu", c.effectiveScopeBase(oc.root, "orders/eu", "eu"))
        assertEquals("http://127.0.0.1:9/api/{{ver}}/orders/eu/x", c.effectiveScopeBase(oc.root, "orders/eu", "eu/x"))
        assertEquals("http://127.0.0.1:9/api", c.effectiveScopeBase(oc.root, "", "http://127.0.0.1:9/api/").orEmpty().trimEnd('/'))
    }
}
