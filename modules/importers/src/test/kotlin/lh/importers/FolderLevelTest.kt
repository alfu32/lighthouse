package lh.importers

import lh.model.AuthSpec
import lh.model.Body
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Collection- and folder-level headers/auth/vars/scripts survive import, export and re-import (FR-WS-05, FR-WS-09). */
class FolderLevelTest {
    private val postman = """
        {"info":{"name":"P","schema":"https://schema.getpostman.com/json/collection/v2.1.0/collection.json"},
         "auth":{"type":"bearer","bearer":[{"key":"token","value":"{{tok}}","type":"string"}]},
         "event":[{"listen":"prerequest","script":{"type":"text/javascript","exec":["console.log('c-pre')"]}},
                  {"listen":"test","script":{"type":"text/javascript","exec":["pm.test('c', ()=>{})"]}}],
         "variable":[{"key":"tok","value":"T"}],
         "item":[{"name":"F","protocolProfileBehavior":{"x":1},
                  "auth":{"type":"basic","basic":[{"key":"username","value":"u"},{"key":"password","value":"p"}]},
                  "event":[{"listen":"prerequest","script":{"exec":["console.log('f-pre')"]}}],
                  "variable":[{"key":"who","value":"folder"}],
                  "item":[{"name":"G","auth":{"type":"noauth"},"item":[
                      {"name":"r","request":{"method":"GET","url":"http://x/{{who}}"}}]}]}]}
    """.trimIndent()

    @Test fun postmanCollectionAndFolderLevelsAreMapped() {
        val r = PostmanCollectionImporter.importText(postman, "p.json")
        val root = r.collection!!.root
        assertEquals(AuthSpec.Bearer("{{tok}}"), root.auth)
        assertEquals("console.log('c-pre')", root.scripts.pre); assertEquals("pm.test('c', ()=>{})", root.scripts.tests)
        assertEquals(listOf(KeyValue("tok", "T")), root.vars)
        val f = root.items.single() as ImportedFolder
        assertEquals(AuthSpec.Basic("u", "p"), f.auth); assertEquals("console.log('f-pre')", f.scripts.pre)
        assertEquals(listOf(KeyValue("who", "folder")), f.vars)
        val g = f.items.single() as ImportedFolder
        assertEquals(AuthSpec.NoAuth, g.auth, "noauth in a folder stops inheritance")
        assertTrue(r.diagnostics.any { it.message.contains("protocolProfileBehavior") && it.where.endsWith("/F") }, "unmapped folder property is reported: ${r.diagnostics}")
    }

    @Test fun postmanRoundTripKeepsFolderLevels() {
        val first = PostmanCollectionImporter.importText(postman, "p.json").collection!!
        val second = PostmanCollectionImporter.importText(PostmanExporter.export(first).text, "re.json").collection!!
        assertEquals(first, second)
    }

    @Test fun brunoCollectionAndFolderFilesAreMappedAndUnsupportedBlocksReported() {
        val dir = Files.createTempDirectory("lh-bru-folder")
        try {
            Files.writeString(dir.resolve("bruno.json"), """{"version":"1","name":"B","type":"collection"}""")
            Files.writeString(dir.resolve("collection.bru"), """
                headers {
                  X-Coll: 1
                }

                auth {
                  mode: bearer
                }

                auth:bearer {
                  token: {{tok}}
                }

                vars:pre-request {
                  who: root
                }

                script:pre-request {
                  bru.setVar("a", 1);
                }

                body:json {
                  {"x":1}
                }
            """.trimIndent() + "\n")
            Files.createDirectories(dir.resolve("f"))
            Files.writeString(dir.resolve("f/folder.bru"), """
                meta {
                  name: f
                  seq: 1
                }

                headers {
                  X-Folder: 2
                  ~X-Off: no
                }

                tests {
                  test("t", function() {});
                }
            """.trimIndent() + "\n")
            Files.writeString(dir.resolve("f/r.bru"), "meta {\n  name: r\n  type: http\n  seq: 1\n}\n\nget {\n  url: http://x\n  body: none\n  auth: inherit\n}\n")
            val r = BrunoImporter.import(dir)
            val root = r.collection!!.root
            assertEquals(listOf(KeyValue("X-Coll", "1")), root.headers)
            assertEquals(AuthSpec.Bearer("{{tok}}"), root.auth)
            assertEquals(listOf(KeyValue("who", "root")), root.vars)
            assertEquals("""bru.setVar("a", 1);""", root.scripts.pre)
            val f = root.items.filterIsInstance<ImportedFolder>().single()
            assertEquals(listOf(KeyValue("X-Folder", "2"), KeyValue("X-Off", "no", enabled = false)), f.headers)
            assertNotNull(f.scripts.tests)
            assertTrue(r.diagnostics.any { "body:json" in it.message && "collection level" in it.message }, "unsupported collection-level block is reported: ${r.diagnostics}")
            // and the Bruno writer keeps folder-level settings for another round trip
            val out = Files.createTempDirectory("lh-bru-out")
            BrunoExporter.write(r.collection!!, r.environments, out)
            val again = BrunoImporter.import(out).collection!!.root
            assertEquals(root.headers, again.headers); assertEquals(root.auth, again.auth); assertEquals(root.scripts, again.scripts)
            assertEquals(f.headers, (again.items.filterIsInstance<ImportedFolder>().single()).headers)
            out.toFile().deleteRecursively()
        } finally { dir.toFile().deleteRecursively() }
    }

    @Test fun insomniaRequestGroupHeadersAuthAndEnvironmentAreMapped() {
        val json = """
            {"_type":"export","__export_format":4,"resources":[
              {"_id":"wrk_1","_type":"workspace","name":"W","parentId":null},
              {"_id":"fld_1","_type":"request_group","parentId":"wrk_1","name":"Users","metaSortKey":1,
               "headers":[{"name":"X-Group","value":"g"}],
               "authentication":{"type":"bearer","token":"gt"},
               "environment":{"who":"group"}},
              {"_id":"req_1","_type":"request","parentId":"fld_1","name":"r","method":"GET","url":"http://x","metaSortKey":1}
            ]}
        """.trimIndent()
        val f = InsomniaImporter.importText(json, "i.json").collection!!.root.items.single() as ImportedFolder
        assertEquals(listOf(KeyValue("X-Group", "g")), f.headers)
        assertEquals(AuthSpec.Bearer("gt"), f.auth)
        assertEquals(listOf(KeyValue("who", "group")), f.vars)
    }

    @Test fun curlCollectionExportFoldsInheritedSettingsIntoEachCommand() {
        val folder = ImportedFolder(
            "F", headers = listOf(KeyValue("X-Folder", "f"), KeyValue("x-coll", "folder")),
            auth = AuthSpec.Bearer("tok"), query = listOf(KeyValue("v", "2")),
            items = listOf(
                ImportedRequest(Request(name = "a", http = HttpSpec("POST", "http://x/a", inheritBody = true))),
                ImportedRequest(Request(name = "b", auth = AuthSpec.NoAuth, http = HttpSpec("GET", "http://x/b", headers = listOf(KeyValue("X-Folder", "", enabled = false)), query = listOf(KeyValue("v", "9"))))),
            ),
        )
        val root = ImportedFolder("C", headers = listOf(KeyValue("X-Coll", "c")), body = Body.Text("application/json", "{}"), items = listOf(folder))
        val text = CurlExporter.export(ImportedCollection("C", root)).text
        val (a, b) = text.split("\n\n")
        assertTrue("Authorization: Bearer tok" in a && "X-Folder: f" in a && "x-coll: folder" in a && "v=2" in a, a)
        assertTrue("--data-raw '{}'" in a && "Content-Type: application/json" in a, a)
        assertTrue("Authorization" !in b && "X-Folder" !in b && "v=9" in b && "v=2" !in b, b)
    }

    @Test fun exportersReportFolderDefaultsTheyCannotExpress() {
        val folder = ImportedFolder("F", body = Body.Text("text/plain", "x"), query = listOf(KeyValue("a", "1")),
            items = listOf(ImportedRequest(Request(name = "r", http = HttpSpec(url = "http://x")))))
        val c = ImportedCollection("C", ImportedFolder("C", items = listOf(folder)))
        val pm = PostmanExporter.export(c).diagnostics
        assertTrue(pm.any { "default body" in it.message } && pm.any { "query parameters" in it.message }, "$pm")
        val dir = Files.createTempDirectory("lh-bru-diag")
        val bru = BrunoExporter.write(c, emptyList(), dir)
        assertTrue(bru.any { "default body" in it.message } && bru.any { "query parameters" in it.message }, "$bru")
        dir.toFile().deleteRecursively()
    }
}
