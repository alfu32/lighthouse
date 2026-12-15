package lh.app

import lh.app.vm.RequestPreparer
import lh.model.AuthSpec
import lh.model.Body
import lh.model.Environment
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import lh.storage.CollectionConfig
import lh.storage.FolderMeta
import lh.storage.Inheritance
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RequestPreparerTest {
    private fun eff(req: Request, config: CollectionConfig = CollectionConfig(name = "c"), folders: List<Pair<String, FolderMeta>> = emptyList()) =
        Inheritance.resolve(config, folders, "r.req.yaml", req)

    @Test
    fun interpolatesUrlHeadersQueryAndBodyFromEnvironment() {
        val req = Request(name = "r", http = HttpSpec("POST", "{{host}}/users/:id", headers = listOf(KeyValue("X-Tok", "{{tok}}")),
            query = listOf(KeyValue("q", "{{term}}"), KeyValue("off", "1", enabled = false)),
            pathParams = listOf(KeyValue("id", "{{uid}}")),
            body = Body.Text("application/json", """{"n":"{{term}}"}""")))
        val env = Environment("dev", listOf(KeyValue("host", "http://h"), KeyValue("tok", "T"), KeyValue("term", "kt"), KeyValue("uid", "7")))
        val p = RequestPreparer.prepare(eff(req), env)
        val http = p.resolved.request.http!!
        assertEquals("http://h/users/7", http.url)
        assertEquals(listOf(KeyValue("X-Tok", "T")), http.headers)
        assertEquals(listOf(KeyValue("q", "kt")), http.query)
        assertEquals(Body.Text("application/json", """{"n":"kt"}"""), http.body)
        assertTrue(p.unresolved.isEmpty())
    }

    @Test
    fun reportsUnresolvedVariablesAndKeepsThemVerbatim() {
        val p = RequestPreparer.prepare(eff(Request(name = "r", http = HttpSpec("GET", "{{missing}}/x"))), null)
        assertEquals("{{missing}}/x", p.url)
        assertEquals(setOf("missing"), p.unresolved)
    }

    @Test
    fun appliesCollectionBaseUrlAndInheritedHeaders() {
        val config = CollectionConfig(name = "c", baseUrl = "http://api.test", headers = listOf(KeyValue("Accept", "application/json")))
        val p = RequestPreparer.prepare(eff(Request(name = "r", http = HttpSpec("GET", "/ping")), config), null)
        assertEquals("http://api.test/ping", p.url)
        assertEquals("application/json", p.resolved.request.http!!.headers.single { it.key == "Accept" }.value)
    }

    @Test
    fun appliesBasicBearerAndApiKeyAuthIncludingInheritedAuth() {
        fun header(auth: AuthSpec, config: CollectionConfig = CollectionConfig(name = "c")): String? =
            RequestPreparer.prepare(eff(Request(name = "r", auth = auth, http = HttpSpec("GET", "http://x")), config), null)
                .resolved.request.http!!.headers.firstOrNull { it.key == "Authorization" }?.value
        assertEquals("Basic dTpw", header(AuthSpec.Basic("u", "p")))
        assertEquals("Bearer abc", header(AuthSpec.Bearer("abc")))
        assertEquals("Bearer inherited", header(AuthSpec.Inherit, CollectionConfig(name = "c", auth = AuthSpec.Bearer("inherited"))))
        val q = RequestPreparer.prepare(eff(Request(name = "r", auth = AuthSpec.ApiKey("k", "v", "query"), http = HttpSpec("GET", "http://x"))), null)
        // like the send path, the preview folds query parameters (incl. auth ones) into the URL
        assertEquals("http://x?k=v", q.resolved.request.http!!.url)
        assertEquals(emptyList(), q.resolved.request.http!!.query)
        val h = RequestPreparer.prepare(eff(Request(name = "r", auth = AuthSpec.ApiKey("X-Key", "v"), http = HttpSpec("GET", "http://x"))), null)
        assertEquals("v", h.resolved.request.http!!.headers.single { it.key == "X-Key" }.value)
    }

    @Test
    fun oauth2LeavesTokenAcquisitionToTheRunner() {
        val p = RequestPreparer.prepare(eff(Request(name = "r", auth = AuthSpec.OAuth2(emptyMap()), http = HttpSpec("GET", "http://x"))), null)
        assertTrue(p.warnings.none { it.contains("OAuth") })
        assertTrue(p.resolved.request.http!!.headers.none { it.key.equals("Authorization", true) })
    }

    @Test
    fun secretVariablesAreReportedAsUsed() {
        val env = Environment("e", listOf(KeyValue("pw", "s3cret", secret = true)))
        val p = RequestPreparer.prepare(eff(Request(name = "r", auth = AuthSpec.Bearer("{{pw}}"), http = HttpSpec("GET", "http://x"))), env)
        assertEquals(setOf("pw"), p.secretsUsed)
    }

    @Test
    fun pathParamsOnlyTouchThePathNotThePort() {
        assertEquals("http://h:8080/a/5/b?x=:id", RequestPreparer.applyPathParams("http://h:8080/a/:id/b?x=:id", mapOf("id" to "5")))
        assertContains(RequestPreparer.applyPathParams("http://h:8080/a", mapOf("id" to "5")), ":8080")
    }
}
