package lh.importers

import lh.model.AuthSpec
import lh.model.Body
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OpenApiTest {
    private fun requests(r: ImportResult): List<ImportedRequest> {
        fun walk(items: List<ImportedItem>): List<ImportedRequest> = items.flatMap { if (it is ImportedFolder) walk(it.items) else listOf(it as ImportedRequest) }
        return walk(assertNotNull(r.collection).root.items)
    }

    @Test fun sniffingAcceptsYamlAndJsonSpecsOnly() {
        assertTrue(OpenApiImporter.supportsText("openapi: 3.0.0\ninfo: { title: t, version: '1' }\npaths: {}\n"))
        assertTrue(OpenApiImporter.supportsText("""{"openapi":"3.1.0","info":{"title":"t","version":"1"},"paths":{}}"""))
        assertTrue(OpenApiImporter.supportsText("swagger: '2.0'\ninfo: { title: t, version: '1' }\npaths: {}\n"), "2.0 is recognized so the user gets a real message")
        assertFalse(OpenApiImporter.supportsText("curl https://example.test/openapi: 3"))
        assertFalse(OpenApiImporter.supportsText("""{"info":{"name":"x","schema":"https://schema.getpostman.com/json/collection/v2.1.0/collection.json"},"item":[]}"""))
        assertFalse(OpenApiImporter.supportsText("name: x\nopenapi: nope: [\n"))
        assertFalse(OpenApiImporter.supportsText(""))
    }

    @Test fun swagger2IsRejectedWithAnExplanation() {
        val r = OpenApiImporter.importText("swagger: '2.0'\ninfo: { title: t, version: '1' }\npaths: {}\n")
        assertNull(r.collection)
        assertTrue(r.hasErrors && "2.0 is not supported" in r.diagnostics.single().message)
    }

    @Test fun brokenDocumentsAreErrorsNotExceptions() {
        assertTrue(OpenApiImporter.importText("openapi: 3.0.0\npaths: [unclosed").hasErrors)
        assertTrue(OpenApiImporter.importText("{\"openapi\": ").hasErrors)
        val empty = OpenApiImporter.importText("openapi: 3.0.0\ninfo: { title: Empty, version: '1' }\npaths: {}\n")
        assertEquals("Empty", empty.collection?.name)
        assertTrue(empty.diagnostics.any { "no operations" in it.message })
    }

    @Test fun yamlScalarsKeepTheirJsonTypesInGeneratedBodies() {
        val r = OpenApiImporter.importText("""
            openapi: 3.0.0
            info: { title: T, version: '1' }
            servers: [ { url: 'https://t.test/' } ]
            paths:
              /things:
                post:
                  requestBody:
                    content:
                      application/json:
                        example: { count: 3, ratio: 0.5, on: true, name: "007", none: null, list: [1, a] }
                  responses: { '204': { description: done } }
        """.trimIndent())
        val req = requests(r).single()
        assertEquals("POST /things", req.name)
        assertEquals("{{baseUrl}}/things", req.request.http!!.url)
        assertEquals("https://t.test", r.collection!!.root.vars.single { it.key == "baseUrl" }.value)
        val body = assertIs<Body.Text>(req.request.http!!.body).content.replace(Regex("\\s"), "")
        assertEquals("""{"count":3,"ratio":0.5,"on":true,"name":"007","none":null,"list":[1,"a"]}""", body)
    }

    @Test fun credentialsAreAlwaysPlaceholders() {
        val r = Importers.import(java.nio.file.Path.of(System.getProperty("lh.conformance.dir"), "openapi", "petstore-yaml", "input.yaml"))
        assertEquals("openapi", r.format)
        val auths = requests(r).map { it.request.auth } + r.collection!!.root.auth
        assertTrue(auths.any { it is AuthSpec.OAuth2 } && auths.any { it is AuthSpec.Basic } && auths.any { it is AuthSpec.ApiKey } && auths.any { it is AuthSpec.Bearer })
        auths.forEach { a ->
            when (a) {
                is AuthSpec.Basic -> { assertEquals("{{username}}", a.username); assertEquals("{{password}}", a.password) }
                is AuthSpec.Bearer -> assertEquals("{{token}}", a.token)
                is AuthSpec.ApiKey -> assertEquals("{{apiKey}}", a.value)
                is AuthSpec.OAuth2 -> { assertEquals("{{client_id}}", a.config["client_id"]); assertEquals("{{client_secret}}", a.config["client_secret"]) }
                else -> Unit
            }
        }
        // every documented response became an example
        assertEquals(listOf(200, 201, 201, 422, 200, 404, 204, 200, 200, 200), requests(r).flatMap { it.examples.map { e -> e.status } })
    }
}
