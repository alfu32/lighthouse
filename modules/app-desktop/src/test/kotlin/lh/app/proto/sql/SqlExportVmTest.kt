package lh.app.proto.sql

import lh.app.newController
import lh.app.tempDir
import lh.app.ui.ExportCollection
import lh.importers.Severity
import lh.model.HttpSpec
import lh.model.Request
import lh.model.SqlDefaults
import lh.model.SqlSpec
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** FR-SQL-08 in the desktop Export dialog's logic. */
class SqlExportVmTest {
    @Test fun `the SQL script format writes the SQL requests and the others report the ones they leave out`() {
        val home = tempDir(); System.setProperty("lh.home", home.toString())
        val c = newController(home)
        val root = tempDir("col-")
        c.workspace.createCollection(root, "Shop")
        c.workspace.repo.saveConfig(root, c.workspace.collection(root)!!.loaded.config.copy(sql = SqlDefaults(connection = "{{shop.url}}", password = "vm-literal-pw-3")))
        c.workspace.repo.createRequest(root, "", Request(name = "Answer", protocol = "sql", sql = SqlSpec(sql = "select 42 as answer")))
        c.workspace.repo.createRequest(root, "", Request(name = "Web", http = HttpSpec(url = "https://example.com")))
        c.workspace.reload(root)

        assertTrue(ExportCollection.Format.entries.any { it.extension == "sql" })
        val out = tempDir("exp-").resolve("shop.sql")
        val notes = ExportCollection.writeWithNotes(c, root, ExportCollection.Format.SQL, out)
        val text = Files.readString(out)
        assertContains(text, "-- Answer\n-- Connection: {{shop.url}}\nselect 42 as answer;\n\n")
        assertFalse("vm-literal-pw-3" in text)
        assertEquals(listOf("1 HTTP request was left out: an SQL script holds only SQL requests"), notes.filter { it.severity == Severity.WARNING }.map { it.message })

        val json = tempDir("exp-").resolve("shop.json")
        val postman = ExportCollection.writeWithNotes(c, root, ExportCollection.Format.POSTMAN, json)
        assertEquals(listOf("1 SQL request was left out: Postman has no SQL request; use the SQL script export (.sql) for them"), postman.map { it.message })
        assertFalse("select 42" in Files.readString(json))
        assertEquals(1, ExportCollection.write(c, root, ExportCollection.Format.CURL, tempDir("exp-").resolve("a.sh")))
    }
}
