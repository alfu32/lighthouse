package lh.app

import lh.app.gen.GenModel
import lh.app.mock.IdpModel
import lh.model.AuthSpec
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import lh.storage.CollectionConfig
import lh.storage.CollectionRepository
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** "Generate code…" and the Mock IdP section, below the Swing layer. */
class GenAndIdpModelTest {
    private val secret = "s3cr3t-desktop"

    private fun controllerWithCollection(): Pair<lh.app.vm.AppController, java.nio.file.Path> {
        val c = newController(tempDir())
        val root = tempDir("gen-")
        c.workspace.createCollection(root, "Orders")
        CollectionRepository().saveConfig(root, CollectionConfig(
            name = "Orders", baseUrl = "https://api.orders.test/v1", headers = listOf(KeyValue("X-Team", "{{team}}")),
            vars = listOf(KeyValue("team", "blue"), KeyValue("pw", secret, secret = true)),
            auth = AuthSpec.OAuth2(mapOf("grant_type" to "client_credentials", "token_url" to "https://id.orders.test/token", "client_id" to "orders", "client_secret" to secret, "scope" to "orders:read")),
        ))
        val a = c.workspace.createRequest(root, "", "List orders", "GET", "/orders")
        val b = c.workspace.createRequest(root, "", "Login", "POST", "/login")
        c.workspace.saveRequest(root, b.path, b.request.copy(auth = AuthSpec.Basic("svc", "{{pw}}")))
        c.workspace.reload(root)
        assertNotNull(a)
        return c to root
    }

    @Test fun snippetFollowsTheDraftAndHidesSecrets() {
        val (c, root) = controllerWithCollection()
        val m = GenModel(c)
        assertTrue(m.snippetTargets().size >= 15)
        val login = c.workspace.collection(root)!!.loaded.requests().first { it.name == "Login" }
        val tab = assertNotNull(c.openRequest(root, login.path, preview = false))
        val curl = m.snippet(tab, "curl").getOrThrow()
        assertTrue("https://api.orders.test/v1/login" in curl && "X-Team: blue" in curl, curl)
        val basic = java.util.Base64.getEncoder().encodeToString("svc:$secret".toByteArray())
        assertFalse(secret in curl || basic in curl, "secret leaked:\n$curl")
        // unsaved edits show up immediately
        tab.update { r -> r.copy(http = r.http!!.copy(url = "/login/v2")) }
        assertTrue("/v1/login/v2" in m.snippet(tab, "python-requests").getOrThrow())
        val open = m.snippet(tab, "curl", includeSecrets = true).getOrThrow()
        assertTrue(secret in open || basic in open, open)
        assertTrue(m.snippet(tab, "no-such-target").isFailure)
    }

    @Test fun nonHttpRequestsExplainInsteadOfThrowing() {
        val (c, root) = controllerWithCollection()
        val tab = c.newRequest(root, Request(name = "ws", protocol = "websocket"))
        val r = GenModel(c).snippet(tab, "curl")
        assertTrue(r.isFailure && "only available for HTTP" in r.exceptionOrNull()!!.message!!, r.toString())
    }

    @Test fun sqlRequestsGetSqlTargetsWithTheConnectionOfTheirFolderAndNoPassword() {
        val (c, root) = controllerWithCollection()
        val repo = CollectionRepository()
        repo.saveConfig(root, c.workspace.collection(root)!!.loaded.config.copy(sql = lh.model.SqlDefaults(connection = "jdbc:postgresql://db.test:5432/shop?sslmode=require", user = "app", password = "{{pw}}")))
        repo.createFolder(root, "Reports", lh.storage.FolderMeta(name = "Reports", sql = lh.model.SqlDefaults(connection = "jdbc:mysql://rep.test:3306/rep")))
        val item = c.workspace.repo.createRequest(root, "Reports", Request(name = "Daily", protocol = "sql", sql = lh.model.SqlSpec(sql = "select count(*) from sales where day = :day", params = listOf(lh.model.SqlParam("day", "date", "2024-05-17")))))
        c.workspace.reload(root)
        val tab = c.openRequest(root, item.path, preview = false)!!
        val m = GenModel(c)
        val targets = m.snippetTargets(tab).map { it.id }
        assertTrue(targets.isNotEmpty() && targets.all { it.startsWith("sql-") }, targets.toString())
        assertTrue("sql-mysql" in targets && "sql-psql" !in targets && "sql-sqlcmd" !in targets, "the clients follow the folder's database: $targets")
        val java = m.snippet(tab, "sql-java").getOrThrow()
        assertTrue("jdbc:mysql://rep.test:3306/rep" in java && "mysql-connector-j" in java, java)
        assertFalse(secret in java || "db.test" in java, java)
        assertTrue("env(\"PW\")" in java, java)
        // unsaved edits show up
        tab.update { r -> r.copy(sql = r.sql!!.copy(sql = "select 1 as edited")) }
        assertTrue("select 1 as edited" in m.snippet(tab, "sql-python").getOrThrow())
        assertTrue(m.snippet(tab, "curl").isFailure)
        // an HTTP request is not offered the SQL targets
        val http = c.workspace.repo.createRequest(root, "", Request(name = "Ping", http = lh.model.HttpSpec(method = "GET", url = "/ping")))
        c.workspace.reload(root)
        assertTrue(m.snippetTargets(c.openRequest(root, http.path, preview = false)!!).none { it.id.startsWith("sql-") })
    }

    @Test fun projectGenerationWritesFilesReportsAndNeverContainsSecrets() {
        val (c, root) = controllerWithCollection()
        val m = GenModel(c)
        assertEquals(listOf("csharp", "go", "java", "kotlin-ktor", "kotlin-okhttp", "python", "rust", "typescript"), m.projectTargets("client").sorted())
        assertTrue("fastapi" in m.projectTargets("server") && "keycloak" in m.projectTargets("idp"))
        assertTrue("https://id.orders.test/token" in m.definitionYaml(root))
        assertFalse(secret in m.definitionYaml(root))
        val out = tempDir("out-")
        val first = m.generateProject(root, "client", "python", out).getOrThrow()
        assertTrue(first.written.isNotEmpty() && first.unchanged.isEmpty())
        Files.walk(out).use { s -> s.filter { Files.isRegularFile(it) }.forEach { assertFalse(secret in it.readText(), "secret in $it") } }
        val second = m.generateProject(root, "client", "python", out).getOrThrow()
        assertEquals(first.written, second.unchanged)
        assertTrue(second.written.isEmpty())
        val text = GenModel.describe("client", "python", out, second)
        assertTrue("0 file(s) written, ${second.unchanged.size} unchanged" in text, text)
        assertTrue(m.generateProject(root, "client", "cobol", out).isFailure)
    }

    @Test fun optionsAreParsedFromLinesAndCommas() {
        assertEquals(mapOf("package" to "com.acme", "name" to "Orders API"), GenModel.parseOptions("package=com.acme, name = Orders API\n# comment\n\n"))
        assertEquals(emptyMap(), GenModel.parseOptions("  "))
        assertFailsWith<IllegalArgumentException> { GenModel.parseOptions("novalue") }
    }

    @Test fun idpModelStartsServesApprovesDevicesAndStops() {
        val cfg = tempDir("idp-").resolve("idp.yaml")
        Files.writeString(cfg, "clients:\n  - id: tv\nusers:\n  - username: alice\n    password: pw\n")
        IdpModel().use { m ->
            assertFalse(m.start(cfg.resolveSibling("missing.yaml")))
            assertTrue("Cannot start" in m.state.value.message!!, m.state.value.message)
            assertTrue(m.start(cfg), m.state.value.message)
            assertFalse(m.start(cfg), "a second start must be refused")
            val s = m.state.value
            assertTrue(s.running && s.baseUrl!!.startsWith("http://127.0.0.1:"))
            assertEquals(listOf("tv"), s.clients); assertEquals(listOf("alice"), s.users)
            val urls = s.endpoints.toMap()
            assertEquals(11, urls.size)
            val http = HttpClient.newHttpClient()
            assertEquals(200, http.send(HttpRequest.newBuilder(URI(urls.getValue("Discovery"))).build(), HttpResponse.BodyHandlers.ofString()).statusCode())
            val dev = http.send(
                HttpRequest.newBuilder(URI(urls.getValue("Device authorization"))).header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString("client_id=tv&scope=openid")).build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(200, dev.statusCode(), dev.body())
            m.refresh()
            assertTrue(m.state.value.requests.size >= 2)
            val pending = m.state.value.devices.single()
            assertEquals("pending", pending.status); assertEquals("tv", pending.clientId)
            assertFalse(m.approve("NOPE-NOPE"))
            assertTrue(m.approve(pending.userCode))
            assertEquals("approved", m.state.value.devices.single().status)
            m.stop()
            assertFalse(m.state.value.running)
            assertTrue(m.state.value.endpoints.isEmpty())
        }
    }
}
