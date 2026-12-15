package lh.importers

import com.sun.net.httpserver.HttpServer
import lh.model.Body
import lh.model.HttpSpec
import org.junit.jupiter.api.io.TempDir
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class OpenApiRefsTest {
    @TempDir lateinit var tmp: Path

    private fun requests(r: ImportResult): List<ImportedRequest> {
        fun walk(items: List<ImportedItem>): List<ImportedRequest> = items.flatMap { if (it is ImportedFolder) walk(it.items) else listOf(it as ImportedRequest) }
        return walk(assertNotNull(r.collection).root.items)
    }
    private fun folders(r: ImportResult) = assertNotNull(r.collection).root.items.filterIsInstance<ImportedFolder>()
    private fun body(r: ImportedRequest) = ((r.request.http as HttpSpec).body as Body.Text).content

    // ---- numeric scalars ---------------------------------------------------------------------------------

    @Test fun `quoted numeric yaml scalars stay strings and plain ones stay numbers`() {
        val yaml = """
            openapi: 3.0.0
            info: { title: T, version: '1' }
            paths:
              /a:
                post:
                  requestBody:
                    content:
                      application/json:
                        schema:
                          type: object
                          properties:
                            code: { type: string, example: "12345" }
                            count: { type: integer, example: 12345 }
                            flag: { type: string, example: "true" }
                            ratio: { type: number, example: 1.5 }
                            zip: { type: string, example: '00501' }
        """.trimIndent()
        val b = body(requests(OpenApiImporter.importText(yaml)).single())
        assertTrue("\"code\": \"12345\"" in b, b); assertTrue("\"count\": 12345" in b, b)
        assertTrue("\"flag\": \"true\"" in b, b); assertTrue("\"ratio\": 1.5" in b, b); assertTrue("\"zip\": \"00501\"" in b, b)
    }

    // ---- external refs -----------------------------------------------------------------------------------

    @Test fun `relative file refs and refs between files are resolved, same-document refs inside them too`() {
        Files.createDirectories(tmp.resolve("schemas"))
        Files.writeString(tmp.resolve("schemas/pet.yaml"), """
            Pet:
              type: object
              properties:
                name: { type: string, example: Rex }
                owner: { ${'$'}ref: 'person.yaml#/Person' }
                tag: { ${'$'}ref: '#/Tag' }
            Tag: { type: string, example: good }
        """.trimIndent())
        Files.writeString(tmp.resolve("schemas/person.yaml"), "Person:\n  type: object\n  properties:\n    id: { type: integer, example: 7 }\n    pets: { type: array, items: { ${'$'}ref: 'pet.yaml#/Pet' } }\n")
        Files.writeString(tmp.resolve("paths.yaml"), "get:\n  summary: List\n  responses:\n    '200': { description: ok }\n")
        val spec = tmp.resolve("api.yaml")
        Files.writeString(spec, """
            openapi: 3.0.0
            info: { title: T, version: '1' }
            paths:
              /pets:
                ${'$'}ref: 'paths.yaml'
              /pets2:
                post:
                  summary: Create
                  requestBody:
                    content:
                      application/json:
                        schema: { ${'$'}ref: 'schemas/pet.yaml#/Pet' }
        """.trimIndent())
        val r = OpenApiImporter.import(spec)
        assertFalse(r.hasErrors, r.diagnostics.toString())
        assertTrue(r.diagnostics.none { it.severity == Severity.WARNING }, r.diagnostics.toString())
        val reqs = requests(r)
        assertEquals(setOf("List", "Create"), reqs.map { it.request.name }.toSet())
        val b = body(reqs.single { it.request.name == "Create" })
        assertTrue("\"name\": \"Rex\"" in b && "\"tag\": \"good\"" in b && "\"id\": 7" in b, b) // person.yaml and the same-document #/Tag resolved
    }

    /** macOS temp directories sit behind a symlink (/var -> /private/var): a missing file there is "cannot read", not "outside". */
    @Test fun `a missing file under a symlinked spec directory is reported as unreadable, not as outside`() {
        val real = java.nio.file.Files.createDirectory(tmp.resolve("real-dir"))
        val link = runCatching { java.nio.file.Files.createSymbolicLink(tmp.resolve("link-dir"), real) }.getOrNull() ?: return   // no symlink rights (Windows)
        val text = "openapi: 3.0.3\ninfo: { title: T, version: '1' }\npaths:\n  /b:\n    post:\n      requestBody:\n        content:\n          application/json:\n            schema: { \$ref: 'nope.yaml#/X' }\n      responses: { '200': { description: ok } }\n"
        val r = OpenApiImporter.importText(text, "api.yaml", OpenApiOptions(baseDir = link))
        assertTrue(r.diagnostics.none { "outside the spec" in it.message }, r.diagnostics.toString())
        assertTrue(r.diagnostics.any { "nope.yaml" in it.message && "cannot read" in it.message }, r.diagnostics.toString())
    }

    @Test fun `missing and remote refs are reported, remote ones are not fetched by default`() {
        val hits = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).apply {
            createContext("/") { ex -> hits += ex.requestURI.path; val b = "Remote:\n  type: string\n  example: from-remote\n".toByteArray(); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) } }
            start()
        }
        try {
            val url = "http://127.0.0.1:${server.address.port}/schemas.yaml"
            val text = "openapi: 3.0.0\ninfo: { title: T, version: '1' }\npaths:\n  /a:\n    post:\n      requestBody:\n        content:\n          application/json:\n            schema: { \$ref: '$url#/Remote' }\n  /b:\n    post:\n      requestBody:\n        content:\n          application/json:\n            schema: { \$ref: 'nope.yaml#/X' }\n"
            val off = OpenApiImporter.importText(text, "api.yaml", OpenApiOptions(baseDir = tmp))
            assertTrue(off.diagnostics.any { "--allow-remote-refs" in it.message }, off.diagnostics.toString())
            assertTrue(off.diagnostics.any { "nope.yaml" in it.message && "cannot read" in it.message }, off.diagnostics.toString())
            assertEquals(emptyList(), hits.toList(), "nothing may be fetched without the flag")
            val on = OpenApiImporter.importText(text, "api.yaml", OpenApiOptions(baseDir = tmp, allowRemoteRefs = true))
            assertEquals(listOf("/schemas.yaml"), hits.toList())
            assertTrue("from-remote" in body(requests(on).first()), body(requests(on).first()))
        } finally { server.stop(0) }
    }

    @Test fun `circular external refs terminate`() {
        Files.writeString(tmp.resolve("a.yaml"), "A:\n  type: object\n  properties:\n    b: { \$ref: 'b.yaml#/B' }\n    n: { type: integer, example: 1 }\n")
        Files.writeString(tmp.resolve("b.yaml"), "B:\n  type: object\n  properties:\n    a: { \$ref: 'a.yaml#/A' }\n")
        val spec = tmp.resolve("api.yaml")
        Files.writeString(spec, "openapi: 3.0.0\ninfo: { title: T, version: '1' }\npaths:\n  /x:\n    post:\n      requestBody:\n        content:\n          application/json:\n            schema: { \$ref: 'a.yaml#/A' }\n")
        val r = OpenApiImporter.import(spec)
        assertTrue("\"n\": 1" in body(requests(r).single()))
    }

    // ---- Swagger 2.0 -------------------------------------------------------------------------------------

    @Test fun `swagger 2 documents import with servers, body, form, security and responses`() {
        val json = """
        {"swagger":"2.0","info":{"title":"Pets","version":"1"},"host":"api.example.com","basePath":"/v2","schemes":["https"],
         "consumes":["application/json"],"produces":["application/json"],
         "securityDefinitions":{"key":{"type":"apiKey","name":"X-Key","in":"header"},"basic":{"type":"basic"},
           "oa":{"type":"oauth2","flow":"application","tokenUrl":"https://auth.example.com/token","scopes":{"read":"r"}}},
         "security":[{"key":[]}],
         "paths":{
           "/pets":{"get":{"tags":["pets"],"summary":"List","parameters":[{"name":"limit","in":"query","type":"integer","default":10,"required":true},{"${'$'}ref":"#/parameters/Trace"}],
                     "responses":{"200":{"description":"ok","schema":{"type":"array","items":{"${'$'}ref":"#/definitions/Pet"}},"examples":{"application/json":[{"name":"Rex"}]}}}},
                   "post":{"tags":["pets"],"summary":"Add","parameters":[{"in":"body","name":"body","required":true,"schema":{"${'$'}ref":"#/definitions/Pet"}}],"responses":{"201":{"description":"made"}}}},
           "/pets/{id}/photo":{"post":{"tags":["pets"],"summary":"Photo","consumes":["multipart/form-data"],"parameters":[{"name":"id","in":"path","type":"string","required":true},{"name":"caption","in":"formData","type":"string","default":"hi"},{"name":"file","in":"formData","type":"file"}],"responses":{"200":{"description":"ok"}}}},
           "/login":{"post":{"summary":"Login","consumes":["application/x-www-form-urlencoded"],"security":[{"basic":[]}],"parameters":[{"name":"user","in":"formData","type":"string","default":"ada"}],"responses":{"200":{"description":"ok"}}}}
         },
         "parameters":{"Trace":{"name":"X-Trace","in":"header","type":"string","default":"abc"}},
         "definitions":{"Pet":{"type":"object","required":["name"],"properties":{"name":{"type":"string","example":"Rex"},"age":{"type":"integer","example":3}}}}}
        """.trimIndent()
        val r = OpenApiImporter.importText(json)
        assertFalse(r.hasErrors, r.diagnostics.toString())
        assertEquals("Pets", r.collection!!.name)
        val rootVars = r.collection!!.root.vars
        assertEquals("https://api.example.com/v2", rootVars.single { it.key == "baseUrl" }.value)
        assertIs<lh.model.AuthSpec.ApiKey>(r.collection!!.root.auth)
        val byName = requests(r).associateBy { it.request.name }
        val list = byName.getValue("List").request.http!!
        assertEquals(listOf("limit"), list.query.map { it.key }); assertEquals("10", list.query.single().value)
        assertTrue(list.headers.any { it.key == "X-Trace" && it.value == "abc" }, list.headers.toString())
        assertEquals(1, byName.getValue("List").examples.size); assertTrue("Rex" in byName.getValue("List").examples.single().body.orEmpty())
        val add = byName.getValue("Add").request
        assertTrue("\"name\": \"Rex\"" in ((add.http!!.body as Body.Text).content), add.http.toString())
        val photo = byName.getValue("Photo").request.http!!
        assertIs<Body.Multipart>(photo.body)
        assertEquals(setOf("caption", "file"), (photo.body as Body.Multipart).parts.map { it.name }.toSet())
        assertTrue((photo.body as Body.Multipart).parts.single { it.name == "file" }.filePath != null)
        val login = byName.getValue("Login").request
        assertIs<Body.Form>(login.http!!.body); assertIs<lh.model.AuthSpec.Basic>(login.auth)
        assertTrue(r.diagnostics.any { "Swagger 2.0 document converted" in it.message })
    }

    // ---- callbacks, webhooks, cookies --------------------------------------------------------------------

    @Test fun `callbacks and webhooks become folders and cookie parameters one Cookie header`() {
        val yaml = """
            openapi: 3.1.0
            info: { title: Hooks, version: '1' }
            paths:
              /subscribe:
                post:
                  summary: Subscribe
                  parameters:
                    - { name: session, in: cookie, required: true, schema: { type: string, example: abc } }
                    - { name: theme, in: cookie, schema: { type: string, example: dark } }
                  callbacks:
                    onEvent:
                      '{${'$'}request.body#/callbackUrl}':
                        post:
                          requestBody:
                            content:
                              application/json:
                                schema: { type: object, properties: { event: { type: string, example: created } } }
                          responses: { '200': { description: ok } }
            webhooks:
              newPet:
                post:
                  summary: Pet created
                  requestBody:
                    content:
                      application/json:
                        schema: { type: object, properties: { id: { type: integer, example: 5 } } }
                  responses: { '200': { description: ok } }
        """.trimIndent()
        val r = OpenApiImporter.importText(yaml)
        assertFalse(r.hasErrors, r.diagnostics.toString())
        val sub = requests(r).first { it.request.name == "Subscribe" }.request.http!!
        val cookie = sub.headers.single { it.key == "Cookie" }
        assertEquals("session=abc; theme=dark", cookie.value); assertTrue(cookie.enabled)
        val cbFolder = folders(r).single { it.name == "Subscribe callbacks" }
        val cb = (cbFolder.items.single() as ImportedRequest).request
        assertEquals("{{callbackUrl}}", cb.http!!.url); assertTrue("{\$request.body#/callbackUrl}" in cb.docs.orEmpty(), cb.docs.toString())
        assertTrue("\"event\": \"created\"" in (cb.http!!.body as Body.Text).content)
        val hooks = folders(r).single { it.name == "Webhooks" }
        val hook = (hooks.items.single() as ImportedRequest).request
        assertEquals("Pet created", hook.name); assertEquals("{{webhookUrl}}", hook.http!!.url)
        assertEquals(setOf("callbackUrl", "webhookUrl"), r.collection!!.root.vars.map { it.key }.toSet() - "baseUrl")
        assertTrue(r.diagnostics.none { "not imported" in it.message }, r.diagnostics.toString())
    }

    // ---- confinement -------------------------------------------------------------------------------------

    private fun escapeSpec(dir: Path, ref: String): Path {
        val spec = dir.resolve("api.yaml")
        Files.writeString(spec, "openapi: 3.0.0\ninfo: { title: T, version: '1' }\npaths:\n  /a:\n    post:\n      requestBody:\n        content:\n          application/json:\n            schema: { \$ref: '$ref' }\n")
        return spec
    }

    @Test fun `refs outside the spec directory are refused unless allowed`() {
        val outer = Files.createDirectories(tmp.resolve("outer"))
        Files.writeString(outer.resolve("secret.yaml"), "type: object\nproperties:\n  leaked: { type: string, example: LEAKED }\n")
        val inner = Files.createDirectories(outer.resolve("inner"))
        for (ref in listOf("../secret.yaml", outer.resolve("secret.yaml").toString(), outer.resolve("secret.yaml").toUri().toString())) {
            val r = OpenApiImporter.import(escapeSpec(inner, ref))
            assertFalse(requests(r).any { "LEAKED" in body(it) }, ref)
            assertTrue(r.diagnostics.any { ref in it.message && "outside" in it.message }, "$ref ${r.diagnostics}")
        }
        val allowed = OpenApiImporter.import(escapeSpec(inner, "../secret.yaml"), OpenApiOptions(allowRefsOutside = true))
        assertTrue(requests(allowed).any { "LEAKED" in body(it) })
    }

    @Test fun `a symlink that leaves the spec directory is refused`() {
        val outer = Files.createDirectories(tmp.resolve("o2"))
        Files.writeString(outer.resolve("secret.yaml"), "type: object\nproperties:\n  leaked: { type: string, example: LEAKED }\n")
        val inner = Files.createDirectories(outer.resolve("in"))
        try { Files.createSymbolicLink(inner.resolve("link.yaml"), outer.resolve("secret.yaml")) } catch (e: Exception) { return }
        val r = OpenApiImporter.import(escapeSpec(inner, "link.yaml"))
        assertFalse(requests(r).any { "LEAKED" in body(it) })
        assertTrue(r.diagnostics.any { "outside" in it.message }, r.diagnostics.toString())
    }
}
