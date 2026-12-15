package lh.app

import lh.app.vm.Command
import lh.app.vm.CommandPaletteModel
import lh.app.vm.Fuzzy
import lh.app.vm.ImportTarget
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ImportAndPaletteTest {
    private val postman = """
        {"info":{"name":"Shop","schema":"https://schema.getpostman.com/json/collection/v2.1.0/collection.json"},
         "item":[{"name":"Orders","item":[{"name":"List","request":{"method":"GET","url":"https://api.test/orders"}}]},
                 {"name":"Ping","request":{"method":"GET","url":"https://api.test/ping"}}]}
    """.trimIndent()

    @Test
    fun importsAPostmanCollectionIntoANewCollection() {
        val c = newController(tempDir())
        val src = tempDir().resolve("shop.json").also { Files.writeString(it, postman) }
        assertNotNull(c.detectImport(src))
        val target = tempDir("imp-")
        val out = c.importFrom(src, ImportTarget.NewCollection(target))
        assertEquals(2, out.requests)
        val oc = c.workspace.collection(target)!!
        assertEquals("Shop", oc.name)
        assertEquals(setOf("List", "Ping"), oc.loaded.requests().map { it.name }.toSet())
        assertTrue(oc.loaded.requests().any { it.path.startsWith("orders/") })
    }

    @Test
    fun importsIntoAnExistingCollectionAsASubFolder() {
        val c = newController(tempDir())
        val root = tempDir("col-")
        c.workspace.createCollection(root, "Mine")
        val src = tempDir().resolve("shop.json").also { Files.writeString(it, postman) }
        c.importFrom(src, ImportTarget.IntoExisting(root))
        assertTrue(c.workspace.collection(root)!!.loaded.requests().all { it.path.startsWith("shop/") })
        assertEquals(2, c.workspace.collection(root)!!.loaded.requests().count())
    }

    @Test
    fun importsACurlCommand() {
        val c = newController(tempDir())
        val src = tempDir().resolve("c.sh").also { Files.writeString(it, "curl -X POST https://a.test/x -H 'A: b' -d 'hello'\n") }
        val out = c.importFrom(src, ImportTarget.NewCollection(tempDir("imp-")))
        assertEquals(1, out.requests)
    }

    @Test
    fun importsAHarCaptureWithOptions() {
        val c = newController(tempDir())
        val har = """{"log":{"entries":[
            {"_resourceType":"fetch","request":{"method":"GET","url":"https://a.example.test/api/x","headers":[]},"response":{"status":200,"headers":[],"content":{"mimeType":"application/json","text":"{}"}}},
            {"_resourceType":"image","request":{"method":"GET","url":"https://a.example.test/i.png","headers":[]},"response":{"status":200,"headers":[],"content":{"mimeType":"image/png"}}}]}}"""
        val src = tempDir().resolve("c.har").also { Files.writeString(it, har) }
        assertEquals("HAR (HTTP Archive)", c.detectImport(src))
        assertEquals(1, c.importFrom(src, ImportTarget.NewCollection(tempDir("imp-"))).requests)
        assertEquals(2, c.importFrom(src, ImportTarget.NewCollection(tempDir("imp-")), lh.importers.HarOptions(includeStatic = true)).requests)
    }

    @Test
    fun unknownFormatsAreReportedNotCrashed() {
        val c = newController(tempDir())
        val src = tempDir().resolve("junk.txt").also { Files.writeString(it, "nothing useful") }
        assertNull(c.detectImport(src))
        val out = c.importFrom(src, ImportTarget.NewCollection(tempDir("imp-")))
        assertNull(out.root)
        assertTrue(out.messages.isNotEmpty())
    }

    @Test
    fun fuzzyScoringPrefersPrefixAndWordStarts() {
        assertNull(Fuzzy.score("xyz", "Send request"))
        val a = Fuzzy.score("send", "Send request")!!
        val b = Fuzzy.score("send", "Resend message")!!
        assertTrue(a > b)
        assertTrue(Fuzzy.score("nr", "New request")!! > Fuzzy.score("nr", "Open recent")!! - 100)
    }

    @Test
    fun commandPaletteFiltersAndRanks() {
        val ran = mutableListOf<String>()
        val model = CommandPaletteModel {
            listOf(
                Command("send", "Send request", "Request", "Ctrl+Enter") { ran += "send" },
                Command("new", "New request", "File") { ran += "new" },
                Command("theme", "Theme: Dark", "View") { ran += "theme" },
            )
        }
        assertEquals(3, model.filter("").size)
        assertEquals("send", model.filter("send").first().id)
        assertEquals("theme", model.filter("dark").single().id)
        model.filter("new").first().action()
        assertEquals(listOf("new"), ran)
    }
}
