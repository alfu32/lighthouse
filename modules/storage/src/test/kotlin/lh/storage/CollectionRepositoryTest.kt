package lh.storage

import lh.model.*
import java.nio.file.Files
import kotlin.test.*

class CollectionRepositoryTest {
    private val repo = CollectionRepository()

    @Test fun createWritesConfigAndGitignore() {
        val root = tempDir()
        val c = repo.create(root, "Shop")
        assertEquals("Shop", c.config.name)
        assertTrue(Files.isRegularFile(root.resolve("lighthouse.yaml")))
        val ignore = Files.readAllLines(root.resolve(".gitignore"))
        assertTrue("*.secrets" in ignore && ".lighthouse/" in ignore)
        assertFailsWith<IllegalArgumentException> { repo.create(root, "again") }
        GitIgnore.ensure(root); assertEquals(ignore, Files.readAllLines(root.resolve(".gitignore")), "idempotent")
    }

    @Test fun loadFailsWithoutConfig() {
        assertFailsWith<CollectionNotFoundException> { repo.load(tempDir()) }
    }

    @Test fun savedFilesAreDeterministicAndRoundTrip() {
        val root = tempDir(); repo.create(root, "c")
        val req = httpRequest("Create order", method = "POST", body = Body.Text("application/json", "{\n \"a\": 1\n}"))
        repo.saveRequest(root, "create-order.req.yaml", req)
        val first = Files.readString(root.resolve("create-order.req.yaml"))
        repo.saveRequest(root, "create-order.req.yaml", repo.loadRequest(root, "create-order.req.yaml"))
        assertEquals(first, Files.readString(root.resolve("create-order.req.yaml")), "no churn on re-save")
        assertTrue(first.startsWith("format: 1\n"))
        assertEquals(req, repo.loadRequest(root, "create-order.req.yaml"))
        assertFalse(first.contains("\r"))
    }

    @Test fun nestedTreeOrderingAndFolderMeta() {
        val root = tempDir(); repo.create(root, "c")
        repo.createFolder(root, "orders", FolderMeta(name = "Orders"))
        repo.createFolder(root, "orders/admin")
        repo.createRequest(root, "orders", httpRequest("list"))
        repo.createRequest(root, "orders", httpRequest("create"))
        repo.createRequest(root, "orders/admin", httpRequest("purge"))
        repo.createRequest(root, "", httpRequest("ping"))
        val c = repo.load(root)
        assertEquals(listOf("orders", "ping.req.yaml"), c.items.map { it.path })
        val orders = c.items[0] as FolderItem
        assertEquals("Orders", orders.name)
        assertEquals(listOf("orders/admin", "orders/create.req.yaml", "orders/list.req.yaml"), orders.children.map { it.path })
        assertEquals(4, c.requests().count())
        assertEquals("orders/admin/purge.req.yaml", (c.find("orders/admin/purge.req.yaml") as RequestItem).path)
        assertEquals(listOf("orders", "orders/admin"), c.folderChain("orders/admin/purge.req.yaml").map { it.path })
        assertNull(c.find("nope"))
    }

    @Test fun explicitOrderWinsAndMissingEntriesFollow() {
        val root = tempDir(); repo.create(root, "c")
        listOf("alpha", "beta", "gamma", "delta").forEach { repo.createRequest(root, "", httpRequest(it)) }
        repo.reorder(root, "", listOf("gamma.req.yaml", "alpha.req.yaml"))
        // root folder order lives in the root _folder.yaml
        val names = repo.load(root).items.map { it.entryName }
        assertEquals(listOf("gamma.req.yaml", "alpha.req.yaml", "beta.req.yaml", "delta.req.yaml"), names)
        val meta = Files.readString(root.resolve("_folder.yaml"))
        assertTrue(meta.indexOf("alpha.req.yaml") in 0 until meta.indexOf("gamma.req.yaml"), "order entries are key-sorted: one line per entry, merge friendly")
    }

    @Test fun invalidFilesAreReportedNotFatal() {
        val root = tempDir(); repo.create(root, "c")
        repo.createRequest(root, "", httpRequest("good"))
        Files.writeString(root.resolve("bad.req.yaml"), "name: [unclosed\n  - {")
        Files.writeString(root.resolve("_folder.yaml"), ":::not yaml")
        val c = repo.load(root)
        assertEquals(listOf("good.req.yaml"), c.requests().map { it.path }.toList())
        assertEquals(setOf("bad.req.yaml", "_folder.yaml"), c.diagnostics.map { it.path }.toSet())
        assertTrue(c.diagnostics.all { it.severity == Diagnostic.Severity.ERROR })
    }

    @Test fun hiddenIgnoredAndEnvironmentFoldersAreNotCollectionItems() {
        val root = tempDir(); repo.create(root, "c")
        for (d in listOf(".git", "node_modules", "environments", "build")) {
            Files.createDirectories(root.resolve(d)); AtomicFileWriter().write(root.resolve("$d/x.req.yaml"), LhYaml.encodeRequest(httpRequest("x")))
        }
        assertEquals(0, repo.load(root).requests().count())
    }

    @Test fun uniqueFileNamesAndRename() {
        val root = tempDir(); repo.create(root, "c")
        assertEquals("get-user.req.yaml", repo.createRequest(root, "", httpRequest("Get user!")).path)
        assertEquals("get-user-2.req.yaml", repo.createRequest(root, "", httpRequest("Get user?")).path)
        repo.saveExamples(root, "get-user.req.yaml", listOf(Example("ok", 200, body = "{}")))
        val renamed = repo.renameRequest(root, "get-user.req.yaml", "Fetch account")
        assertEquals("fetch-account.req.yaml", renamed)
        val c = repo.load(root)
        assertNull(c.find("get-user.req.yaml"))
        assertEquals("Fetch account", (c.find(renamed) as RequestItem).name)
        assertEquals(listOf("ok"), (c.find(renamed) as RequestItem).examples.map { it.name }, "examples follow the rename")
        assertFalse(Files.exists(root.resolve("get-user.examples.yaml")))
    }

    @Test fun examplesRoundTripAndDeleteWithRequest() {
        val root = tempDir(); repo.create(root, "c")
        repo.createRequest(root, "", httpRequest("a"))
        val ex = listOf(Example("created", 201, listOf(KeyValue("Content-Type", "application/json")), "{\"id\":1}"), Example("bad", 400))
        repo.saveExamples(root, "a.req.yaml", ex)
        assertEquals(ex, (repo.load(root).find("a.req.yaml") as RequestItem).examples)
        repo.delete(root, "a.req.yaml")
        assertEquals(emptyList(), root.listNames().filter { it.startsWith("a.") })
    }

    @Test fun moveAndDeleteFolders() {
        val root = tempDir(); repo.create(root, "c")
        repo.createFolder(root, "f"); repo.createRequest(root, "f", httpRequest("one"))
        repo.saveExamples(root, "f/one.req.yaml", listOf(Example("e")))
        repo.move(root, "f/one.req.yaml", "g/one.req.yaml")
        assertEquals(listOf("g/one.req.yaml"), repo.load(root).requests().map { it.path }.toList())
        assertEquals(1, (repo.load(root).find("g/one.req.yaml") as RequestItem).examples.size)
        repo.delete(root, "g")
        assertEquals(0, repo.load(root).requests().count())
        assertFailsWith<IllegalArgumentException> { repo.delete(root, "") }
    }

    @Test fun pathTraversalIsRejected() {
        val root = tempDir(); repo.create(root, "c")
        assertFailsWith<IllegalArgumentException> { repo.saveRequest(root, "../evil.req.yaml", httpRequest("x")) }
        assertFailsWith<IllegalArgumentException> { repo.delete(root, "../../etc") }
        assertFailsWith<IllegalArgumentException> { repo.createFolder(root, "a/../../b") }
    }

    @Test fun largeCollectionLoadsQuickly() {
        val root = tempDir(); repo.create(root, "c")
        repeat(20) { f -> repo.createFolder(root, "f$f"); repeat(50) { r -> repo.createRequest(root, "f$f", httpRequest("r$r")) } }
        val t = System.nanoTime(); val c = repo.load(root); val ms = (System.nanoTime() - t) / 1_000_000
        assertEquals(1000, c.requests().count())
        assertTrue(ms < 5_000, "load of 1000 requests took ${ms}ms")
    }
}
