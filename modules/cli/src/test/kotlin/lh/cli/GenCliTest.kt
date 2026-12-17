package lh.cli

import lh.model.AuthSpec
import lh.model.Body
import lh.model.Environment
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import lh.storage.CollectionConfig
import lh.storage.CollectionRepository
import lh.storage.EnvironmentRepository
import lh.storage.FolderMeta
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `lh gen ...` through the real CLI entry (argument parsing + exit codes), in-process. */
class GenCliTest {
    @TempDir lateinit var tmp: Path

    private val secret = "s3cr3t-do-not-leak"

    private fun collection(): Path {
        val root = tmp.resolve("col")
        val repo = CollectionRepository()
        repo.create(root, "Orders")
        repo.saveConfig(root, CollectionConfig(
            name = "Orders", baseUrl = "{{host}}/v1",
            headers = listOf(KeyValue("X-Team", "{{team}}")),
            vars = listOf(KeyValue("team", "blue"), KeyValue("host", "https://api.orders.test"), KeyValue("apiPassword", secret, secret = true)),
            auth = AuthSpec.OAuth2(mapOf(
                "grant_type" to "client_credentials", "token_url" to "https://id.orders.test/oauth/token",
                "client_id" to "orders-cli", "client_secret" to secret, "scope" to "orders:read orders:write",
            )),
        ))
        repo.createFolder(root, "orders", FolderMeta(name = "orders", headers = listOf(KeyValue("X-Folder", "yes"))))
        repo.createRequest(root, "orders", Request(name = "Create order", http = HttpSpec(
            "POST", "/orders", query = listOf(KeyValue("dry", "{{dry}}")),
            body = Body.Text("application/json", """{"sku":"A-1","qty":2}"""),
        ), auth = AuthSpec.Basic("svc", "{{apiPassword}}")))
        repo.createRequest(root, "orders", Request(name = "List orders", http = HttpSpec("GET", "/orders")))
        repo.createRequest(root, "orders", Request(name = "Get order", http = HttpSpec("GET", "/orders/:id")))
        repo.createRequest(root, "", Request(name = "Health", http = HttpSpec("GET", "/health"), auth = AuthSpec.NoAuth))
        EnvironmentRepository().save(root, Environment("dev", listOf(KeyValue("host", "http://127.0.0.1:9"), KeyValue("dry", "true"))))
        return root
    }

    @Test fun targetsListsSnippetClientServerAndIdpTargets() {
        val r = captureCli("gen", "targets")
        assertEquals(0, r.code, r.all)
        for (t in listOf("snippet:", "curl", "python-requests", "client:", "kotlin-okhttp", "typescript", "server:", "spring-boot-kotlin", "fastapi", "idp:", "keycloak", "infra:", "openapi", "k6", "grpcurl", "go-chi", "flask", "wscat", "nestjs", "auth0-terraform", "jmeter"))
            assertTrue(t in r.out, "missing $t in\n${r.out}")
    }

    @Test fun snippetAppliesInheritanceAndVariablesAndHidesSecrets() {
        val col = collection()
        val r = captureCli("gen", "snippet", col.toString(), "--request", "orders/Create order", "--target", "curl")
        assertEquals(0, r.code, r.all)
        assertTrue("https://api.orders.test/v1/orders" in r.out, r.out)
        assertTrue("X-Team: blue" in r.out && "X-Folder: yes" in r.out, r.out)
        assertTrue("""{"sku":"A-1","qty":2}""" in r.out, r.out)
        assertFalse(secret in r.out, "secret leaked:\n${r.out}")
        // unknown variable stays visible as a placeholder
        assertTrue("{{dry}}" in r.out || "%7B%7Bdry%7D%7D" in r.out, r.out)

        val dev = captureCli("gen", "snippet", col.toString(), "--request", "Create order", "--target", "curl", "--env", "dev")
        assertEquals(0, dev.code, dev.all)
        assertTrue("http://127.0.0.1:9/v1/orders?dry=true" in dev.out, dev.out)
        assertFalse(secret in dev.out)

        val open = captureCli("gen", "snippet", col.toString(), "--request", "Create order", "--target", "curl", "--include-secrets")
        assertEquals(0, open.code, open.all)
        val basic = java.util.Base64.getEncoder().encodeToString("svc:$secret".toByteArray())
        assertTrue(secret in open.out || basic in open.out, "--include-secrets must inline the value:\n${open.out}")
        assertFalse(basic in r.out, "the basic credentials leaked without --include-secrets:\n${r.out}")
    }

    @Test fun snippetIsDeterministicForEveryTargetAndWritesToAFile() {
        val col = collection()
        val targets = GenService.snippetTargets().filter { it.protocol == "http" }.map { it.id }
        assertTrue(targets.size >= 15, targets.toString())
        for (t in targets) {
            val a = captureCli("gen", "snippet", col.toString(), "--request", "Create order", "-t", t)
            val b = captureCli("gen", "snippet", col.toString(), "--request", "Create order", "-t", t)
            assertEquals(0, a.code, "$t: ${a.all}")
            assertEquals(a.out, b.out, "$t is not deterministic")
            assertTrue(a.out.isNotBlank(), t)
            assertFalse(secret in a.out, "$t leaked the secret")
        }
        val out = tmp.resolve("snips/create.py")
        val w = captureCli("gen", "snippet", col.toString(), "--request", "Create order", "-t", "python-requests", "-o", out.toString())
        assertEquals(0, w.code, w.all)
        assertTrue("requests" in out.readText())
        assertEquals("", w.out, "the snippet goes to the file, not stdout")
    }

    @Test fun snippetErrorsAreConfigErrors() {
        val col = collection()
        val unknownTarget = captureCli("gen", "snippet", col.toString(), "--request", "Health", "--target", "cobol")
        assertEquals(ExitCodes.CONFIG, unknownTarget.code, unknownTarget.all)
        assertTrue("unknown snippet target 'cobol'" in unknownTarget.err && "curl" in unknownTarget.err, unknownTarget.err)
        val unknownRequest = captureCli("gen", "snippet", col.toString(), "--request", "Nope", "--target", "curl")
        assertEquals(ExitCodes.CONFIG, unknownRequest.code, unknownRequest.all)
        assertTrue("no request 'Nope'" in unknownRequest.err, unknownRequest.err)
        val unknownEnv = captureCli("gen", "snippet", col.toString(), "--request", "Health", "--target", "curl", "--env", "prod")
        assertEquals(ExitCodes.CONFIG, unknownEnv.code, unknownEnv.all)
        assertTrue("unknown environment 'prod'" in unknownEnv.err && "dev" in unknownEnv.err, unknownEnv.err)
        val notACollection = captureCli("gen", "snippet", tmp.resolve("missing").toString(), "--request", "Health", "--target", "curl")
        assertEquals(ExitCodes.RUNTIME_OR_USAGE, notACollection.code, notACollection.all)
        val missingOption = captureCli("gen", "snippet", col.toString(), "--target", "curl")
        assertEquals(ExitCodes.RUNTIME_OR_USAGE, missingOption.code, missingOption.all)
    }

    @Test fun oauthDefinitionIsExtractedWithoutSecrets() {
        val col = collection()
        val r = captureCli("gen", "oauth-definition", col.toString())
        assertEquals(0, r.code, r.all)
        assertTrue("https://id.orders.test/oauth/token" in r.out, r.out)
        assertTrue("orders:read" in r.out && "orders-cli" in r.out, r.out)
        assertFalse(secret in r.out, "secret leaked into the definition:\n${r.out}")
        assertEquals(r.out, captureCli("gen", "oauth-definition", col.toString()).out, "must be deterministic")

        val file = tmp.resolve("def/oauth.definition.yaml")
        val w = captureCli("gen", "oauth-definition", col.toString(), "-o", file.toString())
        assertEquals(0, w.code, w.all)
        assertEquals(r.out.trim(), file.readText().trim())
    }

    @Test fun oauthDefinitionMergesAnOpenApiDocument() {
        val col = collection()
        val api = tmp.resolve("api.yaml")
        Files.writeString(api, """
            openapi: 3.0.3
            info: { title: Orders, version: "1" }
            paths:
              /orders:
                get:
                  operationId: listOrders
                  security: [ { oauth: [ "orders:read" ] } ]
                  responses: { "200": { description: ok } }
            components:
              securitySchemes:
                oauth:
                  type: oauth2
                  flows:
                    clientCredentials:
                      tokenUrl: https://id.orders.test/oauth/token
                      scopes: { "orders:read": read, "orders:audit": audit }
        """.trimIndent())
        val r = captureCli("gen", "oauth-definition", col.toString(), "--openapi", api.toString())
        assertEquals(0, r.code, r.all)
        assertTrue("orders:audit" in r.out || "listOrders" in r.out || "/orders" in r.out, "OpenAPI content must show up in the definition:\n${r.out}")
        assertFalse(secret in r.out)
    }

    private fun tree(dir: Path): Map<String, String> =
        Files.walk(dir).use { s -> s.filter { Files.isRegularFile(it) }.toList() }.associate { dir.relativize(it).toString().replace('\\', '/') to it.readText() }.toSortedMap()

    @Test fun infraOutputsAreGeneratedWithoutSecrets() {
        val col = collection()
        for (target in listOf("openapi", "k6", "github-actions", "gitlab-ci", "docker-compose", "envoy", "nginx")) {
            val out = tmp.resolve("infra-$target")
            val r = captureCli("gen", "infra", col.toString(), "--target", target, "-o", out.toString())
            assertEquals(0, r.code, "$target: ${r.all}")
            val files = tree(out)
            assertTrue(files.size >= 2, "$target: ${files.keys}")
            files.forEach { (p, text) -> assertFalse(secret in text, "secret leaked into $p") }
        }
        assertTrue("openapi: 3.1.0" in tree(tmp.resolve("infra-openapi")).getValue("openapi.yaml"))
    }

    @Test fun serverProjectIsGeneratedDeterministicallyWithoutSecretsAndKeepsProtectedRegions() {
        val col = collection()
        val out = tmp.resolve("client")
        val first = captureCli("gen", "server", col.toString(), "--target", "fastapi", "-o", out.toString())
        assertEquals(0, first.code, first.all)
        val files = tree(out)
        assertTrue(files.isNotEmpty(), first.all)
        assertTrue(Regex("""server/fastapi -> .*: ${files.size} file\(s\) written, 0 unchanged, 0 protected region\(s\) kept, 0 orphaned""").containsMatchIn(first.out), first.out)
        files.forEach { (p, text) -> assertFalse(secret in text, "secret leaked into $p") }

        // same input, other directory: byte-identical
        val out2 = tmp.resolve("client2")
        assertEquals(0, captureCli("gen", "server", col.toString(), "--target", "fastapi", "-o", out2.toString()).code)
        assertEquals(files, tree(out2))

        // regeneration without changes writes nothing
        val again = captureCli("gen", "server", col.toString(), "--target", "fastapi", "-o", out.toString())
        assertEquals(0, again.code, again.all)
        assertTrue("0 file(s) written, ${files.size} unchanged" in again.out, again.out)

        // user code inside a protected region survives; code outside does not
        val (path, text) = files.entries.firstOrNull { "<lh:keep id=" in it.value } ?: error("no protected region in the fastapi server: ${files.keys}")
        val lines = text.lines().toMutableList()
        val open = lines.indexOfFirst { "<lh:keep id=" in it }
        lines.add(open + 1, "USER_CODE_THAT_MUST_SURVIVE = 1")
        lines.add(0, "# edit outside any region")
        Files.writeString(out.resolve(path), lines.joinToString("\n"))
        val regen = captureCli("gen", "server", col.toString(), "--target", "fastapi", "-o", out.toString())
        assertEquals(0, regen.code, regen.all)
        val after = out.resolve(path).readText()
        assertTrue("USER_CODE_THAT_MUST_SURVIVE = 1" in after, "protected region was overwritten")
        assertFalse("# edit outside any region" in after, "text outside regions must be regenerated")
        assertTrue(Regex("""[1-9]\d* protected region\(s\) kept""").containsMatchIn(regen.out), regen.out)
        assertTrue("wrote      $path" in regen.out, regen.out)
    }

    @Test fun orphanedRegionsAreReportedAndKept() {
        val col = collection()
        val out = tmp.resolve("srv")
        assertEquals(0, captureCli("gen", "server", col.toString(), "--target", "fastapi", "-o", out.toString()).code)
        val (path, text) = tree(out).entries.first { "<lh:keep id=" in it.value }
        val line = text.lines().first { "<lh:keep id=" in it }
        val end = text.lines().first { "</lh:keep" in it }
        val orphanOpen = line.replace(Regex("""id=("?)[^"\s>]+"""), "id=$1user-orphan")
        assertTrue("user-orphan" in orphanOpen, "could not derive a region marker from: $line")
        Files.writeString(out.resolve(path), text.trimEnd('\n') + "\n$orphanOpen\nORPHANED_USER_CODE\n$end\n")
        val regen = captureCli("gen", "server", col.toString(), "--target", "fastapi", "-o", out.toString())
        assertEquals(0, regen.code, regen.all)
        assertTrue("user-orphan" in regen.err && "1 orphaned" in regen.out, regen.all)
        assertTrue("ORPHANED_USER_CODE" in out.resolve(path).readText(), "orphaned user code must not be deleted")
    }

    @Test fun serverAndClientCanBeGeneratedFromADefinitionFileWithOptions() {
        val col = collection()
        val def = tmp.resolve("oauth.definition.yaml")
        assertEquals(0, captureCli("gen", "oauth-definition", col.toString(), "-o", def.toString()).code)
        for ((kind, target) in listOf("client" to "kotlin-okhttp", "client" to "typescript", "server" to "ktor", "server" to "express", "server" to "spring-boot-kotlin", "idp" to "keycloak")) {
            val out = tmp.resolve("$kind-$target")
            val r = captureCli("gen", kind, def.toString(), "-t", target, "-o", out.toString())
            assertEquals(0, r.code, "$kind/$target: ${r.all}")
            val files = tree(out)
            assertTrue(files.isNotEmpty(), "$kind/$target wrote nothing")
            files.forEach { (p, text) -> assertFalse(secret in text, "secret leaked into $kind/$target/$p") }
        }
        val bad = captureCli("gen", "client", def.toString(), "-t", "cobol", "-o", tmp.resolve("x").toString())
        assertEquals(ExitCodes.CONFIG, bad.code, bad.all)
        assertTrue("unknown client target 'cobol'" in bad.err && "python" in bad.err, bad.err)
        val badOpt = captureCli("gen", "client", def.toString(), "-t", "python", "-o", tmp.resolve("y").toString(), "--option", "novalue")
        assertEquals(ExitCodes.RUNTIME_OR_USAGE, badOpt.code, badOpt.all)
        val notDef = tmp.resolve("junk.yaml").also { Files.writeString(it, "- just\n- a list\n") }
        val junk = captureCli("gen", "client", notDef.toString(), "-t", "python", "-o", tmp.resolve("z").toString())
        assertEquals(ExitCodes.CONFIG, junk.code, junk.all)
    }

    @Test fun clientFromACollectionAndFromADefinitionPlusCollectionGetTypedFunctions() {
        val col = collection()
        val direct = tmp.resolve("client-direct")
        val r = captureCli("gen", "client", col.toString(), "-t", "python", "-o", direct.toString())
        assertEquals(0, r.code, r.all)
        val api = tree(direct).entries.first { it.key.endsWith("api.py") }.value
        // the folder becomes a class, path/query parameters become arguments, the JSON body is one argument
        assertTrue("def create_order(" in api && "def get_order(" in api && "id" in api.substringAfter("def get_order("), api)
        assertTrue("dry" in api.substringAfter("def create_order("), "{{dry}} becomes a parameter")
        assertFalse(secret in api)

        // a definition file plus --collection gives the same typed functions
        val def = tmp.resolve("oauth.definition.yaml")
        assertEquals(0, captureCli("gen", "oauth-definition", col.toString(), "-o", def.toString()).code)
        val both = tmp.resolve("client-both")
        val r2 = captureCli("gen", "client", def.toString(), "--collection", col.toString(), "-t", "python", "-o", both.toString())
        assertEquals(0, r2.code, r2.all)
        assertTrue("def create_order(" in tree(both).entries.first { it.key.endsWith("api.py") }.value)

        val missing = captureCli("gen", "client", def.toString(), "--collection", tmp.resolve("nope").toString(), "-t", "python", "-o", tmp.resolve("n").toString())
        assertTrue(missing.code != 0, missing.all)

        val tests = tmp.resolve("infra-pytest")
        assertEquals(0, captureCli("gen", "infra", col.toString(), "-t", "pytest", "-o", tests.toString()).code)
        assertTrue("def test_orders_create_order" in tree(tests).getValue("tests/test_api.py"))
    }
}

/** FR-SQL-09: SQL snippets through the CLI, with the connection inherited from the collection and a folder; project generators skip SQL requests with a note. */
class GenSqlCliTest {
    @TempDir lateinit var tmp: Path

    private fun build(): Path {
        val root = tmp.resolve("col"); val repo = CollectionRepository()
        repo.create(root, "Shop")
        repo.saveConfig(root, CollectionConfig(name = "Shop", baseUrl = "https://api.shop.test", vars = listOf(KeyValue("db.password", "folder-pw-do-not-leak", secret = true), KeyValue("db.url", "jdbc:postgresql://db.shop.test:5432/shop?sslmode=require")),
            sql = lh.model.SqlDefaults(connection = "{{db.url}}", user = "app", password = "{{db.password}}")))
        repo.createFolder(root, "Reports", FolderMeta(name = "Reports", sql = lh.model.SqlDefaults(connection = "jdbc:mysql://reports.shop.test:3306/rep")))
        repo.createRequest(root, "", Request(name = "Orders", protocol = "sql", sql = lh.model.SqlSpec(sql = "select * from orders where id = :id", params = listOf(lh.model.SqlParam("id", "int", "5")))))
        repo.createRequest(root, "Reports", Request(name = "Daily", protocol = "sql", sql = lh.model.SqlSpec(sql = "select count(*) from sales where day = :day", params = listOf(lh.model.SqlParam("day", "date", "2024-05-17")))))
        repo.createRequest(root, "", Request(name = "Ping", http = HttpSpec(method = "GET", url = "{{host}}/ping")))
        return root
    }

    @Test fun `targets list the SQL targets and a request inherits its connection from the collection or its folder`() {
        val root = build()
        val list = captureCli("gen", "targets")
        assertEquals(0, list.code, list.all)
        for (t in listOf("sql-java", "sql-python", "sql-psql", "sql-sqlplus")) assertTrue(t in list.out, list.out)
        val py = captureCli("gen", "snippet", root.toString(), "--request", "Orders", "-t", "sql-python")
        assertEquals(0, py.code, py.all)
        assertTrue("host=\"db.shop.test\"" in py.out && "sslmode=\"require\"" in py.out && "DB_PASSWORD" in py.out, py.out)
        assertFalse("folder-pw-do-not-leak" in py.out, py.out)
        val java = captureCli("gen", "snippet", root.toString(), "--request", "Reports/Daily", "-t", "sql-java")
        assertEquals(0, java.code, java.all)
        assertTrue("jdbc:mysql://reports.shop.test:3306/rep" in java.out && "mysql-connector-j" in java.out, java.out)
        assertFalse("db.shop.test" in java.out, "the folder's connection wins:\n${java.out}")
        // the password of the collection default still comes from the environment, not from the file
        assertTrue("DB_PASSWORD" in java.out || "DB_PASS" in java.out, java.out)
        assertFalse("folder-pw-do-not-leak" in java.out, java.out)
        // the clients of another database and the HTTP targets are refused with a message
        val wrongClient = captureCli("gen", "snippet", root.toString(), "--request", "Reports/Daily", "-t", "sql-psql")
        assertTrue(wrongClient.code != 0 && "PostgreSQL" in wrongClient.all, wrongClient.all)
        val http = captureCli("gen", "snippet", root.toString(), "--request", "Orders", "-t", "curl")
        assertTrue(http.code != 0, http.all)
        val right = captureCli("gen", "snippet", root.toString(), "--request", "Reports/Daily", "-t", "sql-mysql")
        assertEquals(0, right.code, right.all)
        assertFalse("folder-pw-do-not-leak" in right.out)
    }

    @Test fun `project generators skip SQL requests and say so`() {
        val root = build()
        val out = tmp.resolve("client")
        val r = captureCli("gen", "client", root.toString(), "-t", "kotlin-ktor", "-o", out.toString())
        assertEquals(0, r.code, r.all)
        assertTrue("not HTTP" in r.err && "Orders" in r.err, r.all)
        val files = Files.walk(out).filter { Files.isRegularFile(it) }.map { Files.readString(it) }.toList().joinToString("\n")
        assertTrue("ping" in files.lowercase(), "the HTTP request is generated")
        assertFalse("select * from orders" in files || "jdbc:" in files, "no SQL leaks into the client")
    }
}
