package lh.storage

import lh.model.*
import java.nio.file.Files
import kotlin.test.*

class SearchAndRecentTest {
    private fun collection(): LoadedCollection {
        val root = tempDir(); val repo = CollectionRepository(); repo.create(root, "c")
        repo.createFolder(root, "billing")
        repo.createRequest(root, "billing", httpRequest("Create invoice", "https://api/invoices", "POST", Body.Text("application/json", "{\"customer\":\"ACME\"}")))
        repo.createRequest(root, "billing", httpRequest("List invoices", "https://api/invoices?page=1"))
        repo.createRequest(root, "", httpRequest("Health", "https://api/health"))
        repo.saveRequest(root, "form.req.yaml", httpRequest("Login", "https://auth/login", "POST", Body.Form(listOf(KeyValue("username", "alice")))))
        return repo.load(root)
    }

    @Test fun searchRanksNameOverUrlOverBody() {
        val idx = SearchIndex().also { it.rebuild(collection()) }
        assertEquals(4, idx.size)
        val hits = idx.search("invoice")
        assertEquals(setOf("billing/create-invoice.req.yaml", "billing/list-invoices.req.yaml"), hits.map { it.item.path }.toSet())
        assertEquals("billing/create-invoice.req.yaml", idx.search("create").first().item.path)
        assertEquals(listOf("billing/create-invoice.req.yaml"), idx.search("acme").map { it.item.path }, "body text is indexed")
        assertEquals(listOf("form.req.yaml"), idx.search("alice").map { it.item.path }, "form fields are indexed")
        assertTrue("body" in idx.search("acme").first().matched)
    }

    @Test fun allTokensMustMatchAndCaseIsIgnored() {
        val idx = SearchIndex().also { it.rebuild(collection()) }
        assertEquals(listOf("billing/create-invoice.req.yaml"), idx.search("POST INVOICES").map { it.item.path })
        assertEquals(emptyList(), idx.search("invoice nonexistent"))
        assertEquals(emptyList(), idx.search("   "))
        assertEquals(1, idx.search("invoice", limit = 1).size)
    }

    @Test fun incrementalUpdateAndRemove() {
        val c = collection(); val idx = SearchIndex().also { it.rebuild(c) }
        idx.put(RequestItem("zzz.req.yaml", httpRequest("Zebra stripes")))
        assertEquals(listOf("zzz.req.yaml"), idx.search("zebra").map { it.item.path })
        idx.remove("zzz.req.yaml"); assertTrue(idx.search("zebra").isEmpty())
        idx.remove("billing"); assertTrue(idx.search("invoice").isEmpty())
    }

    @Test fun searchLatencyOnFiveThousandRequests() {
        val idx = SearchIndex()
        repeat(5000) { idx.put(RequestItem("f${it % 50}/r$it.req.yaml", httpRequest("Request number $it", "https://svc$it.example.com/v1/items/$it"))) }
        val t = System.nanoTime(); val hits = idx.search("items 4999"); val ms = (System.nanoTime() - t) / 1_000_000
        assertEquals(1, hits.size); assertTrue(ms < 250, "took ${ms}ms")
    }

    @Test fun recentWorkspacesAreMruAndBounded() {
        val dir = tempDir(); var now = 1000L
        val recent = RecentWorkspaces(dir.resolve("state/recent.json"), max = 3, clock = { now++ })
        val a = Files.createDirectories(dir.resolve("a")); val b = Files.createDirectories(dir.resolve("b"))
        val c = Files.createDirectories(dir.resolve("c")); val d = Files.createDirectories(dir.resolve("d"))
        listOf(a, b, c).forEach(recent::touch); recent.touch(a)
        assertEquals(listOf(a, c, b).map { it.toString() }, recent.list().map { it.path })
        recent.touch(d); assertEquals(3, recent.list().size); assertFalse(recent.list().any { it.path == b.toString() })
        recent.remove(c); assertEquals(listOf(d, a).map { it.toString() }, recent.list().map { it.path })
        Files.delete(a); assertEquals(listOf(d.toString()), recent.existing().map { it.path })
    }

    @Test fun corruptRecentFileIsTreatedAsEmpty() {
        val f = tempDir().resolve("recent.json"); Files.writeString(f, "{{{")
        val r = RecentWorkspaces(f); assertEquals(emptyList(), r.list())
        r.touch(tempDir()); assertEquals(1, r.list().size)
    }
}
