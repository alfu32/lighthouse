package lh.codegen

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GenerationTest {
    private val gen = CodeGen()

    private class Variant(val id: String, val def: OAuthDefinition, val options: Map<String, String>, val api: ApiModel? = null)

    private val variants = listOf(
        Variant("orders", Fixtures.definition, mapOf("client" to "orders-web"), Fixtures.api),
        Variant("m2m", Fixtures.m2m, mapOf("client" to "svc")),
        Variant("device", Fixtures.m2m, mapOf("client" to "cli")),
    )

    private fun kinds() = gen.targets().filterNot { it.startsWith("snippet/") }

    @Test
    fun theExpectedTargetsAreRegistered(): Unit {
        assertEquals(
            listOf(
                "client/csharp", "client/go", "client/java", "client/kotlin-ktor", "client/kotlin-okhttp", "client/python", "client/rust", "client/typescript",
                "idp/auth0-terraform", "idp/keycloak", "idp/registration",
                "infra/docker-compose", "infra/envoy", "infra/gatling", "infra/github-actions", "infra/gitlab-ci", "infra/jmeter", "infra/junit-restassured", "infra/k6", "infra/nginx", "infra/openapi", "infra/playwright", "infra/pytest",
                "server/aspnet-minimal", "server/axum", "server/express", "server/fastapi", "server/fastify", "server/flask", "server/go-chi", "server/ktor", "server/micronaut", "server/nestjs", "server/quarkus", "server/spring-boot-java", "server/spring-boot-kotlin",
            ),
            kinds().sorted(),
        )
    }

    @Test
    fun everyTargetMatchesItsGoldenFiles(): Unit {
        for (v in variants) for (t in kinds()) {
            val (kind, name) = t.split('/')
            val tree = gen.run(kind, v.def, name, if (kind == "idp" && v.id == "device") emptyMap() else v.options, v.api)
            Golden.check("$kind/$name.${v.id}.txt", Golden.snapshot(tree))
        }
    }

    @Test
    fun outputIsDeterministicAndNormalized(): Unit {
        for (v in variants) for (t in kinds()) {
            val (kind, name) = t.split('/')
            val a = gen.run(kind, v.def, name, v.options, v.api)
            val b = gen.run(kind, v.def, name, v.options, v.api)
            assertEquals(a.files, b.files, t)
            for (f in a.files) {
                assertFalse('\r' in f.content, "${f.path} has CR")
                assertTrue(f.content.endsWith("\n") && !f.content.endsWith("\n\n"), "${f.path} must end with exactly one newline")
                assertFalse(f.content.lines().any { it != it.trimEnd() }, "${f.path} has trailing whitespace")
                assertFalse("{{" in f.content && !f.path.endsWith(".md") && f.path != "oauth.definition.yaml" && "\${{" !in f.content && "{{token}}" !in f.content, "${f.path} has an unrendered tag")
            }
        }
    }

    @Test
    fun noSecretEverReachesGeneratedFiles(): Unit {
        val secret = Fixtures.SECRET
        for (v in variants) for (t in kinds()) {
            val (kind, name) = t.split('/')
            for (f in gen.run(kind, v.def, name, v.options, v.api).files) assertFalse(secret in f.content, "$t/${f.path} contains the client secret")
        }
        // the secret placeholders are environment variable names, never values
        val py = gen.client(Fixtures.definition, "python", mapOf("client" to "orders-web")).get("oauth_client.py")!!.content
        assertTrue("OAUTH_CLIENT_SECRET" in py)
    }

    @Test
    fun everyClientAndServerHasTestsAndAReadme(): Unit {
        for (t in kinds().filter { it.startsWith("client/") || it.startsWith("server/") }) {
            val (kind, name) = t.split('/')
            val paths = gen.run(kind, Fixtures.definition, name, mapOf("client" to "orders-web")).paths
            assertTrue(paths.any { "README" in it }, "$t has no README")
            assertTrue(paths.any { it.contains("test", ignoreCase = true) }, "$t has no tests")
            assertTrue(OAuthDefinition.FILE_NAME in paths, "$t does not carry the definition")
        }
    }

    @Test
    fun grantSpecificCodeFollowsTheDefinition(): Unit {
        val web = gen.client(Fixtures.definition, "python", mapOf("client" to "orders-web")).get("oauth_client.py")!!.content
        assertTrue("def authorization_url" in web && "def client_credentials" !in web && "def device_login" !in web)
        val m2m = gen.client(Fixtures.m2m, "python", mapOf("client" to "svc")).get("oauth_client.py")!!.content
        assertTrue("def client_credentials" in m2m && "def authorization_url" !in m2m)
        assertTrue("client_secret_post" in m2m && "access_token" in m2m)
        val device = gen.client(Fixtures.m2m, "typescript", mapOf("client" to "cli")).get("src/oauth-client.ts")!!.content
        assertTrue("deviceLogin" in device && "clientCredentials()" !in device)
        assertFailsWith<GenerationException> { gen.client(Fixtures.definition, "python", mapOf("client" to "nope")) }
    }

    @Test
    fun serverGuardsComeFromTheDefinition(): Unit {
        val express = gen.server(Fixtures.definition, "express").get("src/app.ts")!!.content
        assertTrue("requireAccess([\"orders.write\"], [])" in express)
        assertTrue("app.get('/orders/:id'" in express && "app.post('/jobs'" in express)
        assertTrue("app.get('/orders/:id', authn, requireAccess([\"orders.read\"], []), (req" in express)
        assertTrue("app.get('/health', (_req" in express, "the health route is public")
        val withRole = Fixtures.definition.copy(operations = Fixtures.definition.operations.map { if (it.path == "/jobs") it.copy(roles = listOf("batch-admin")) else it })
        assertTrue("listOf(\"batch-admin\")" in gen.server(withRole, "spring-boot-kotlin").get("src/main/kotlin/com/example/api/SecurityConfig.kt")!!.content)
        // GET /health is generated by the server itself, not twice
        assertEquals(1, Regex("/health").findAll(gen.server(Fixtures.definition, "express").get("src/app.ts")!!.content).count())
    }

    @Test
    fun protectedRegionsSurviveRegeneration(): Unit {
        val out = Files.createTempDirectory("lh-regen")
        try {
            gen.server(Fixtures.definition, "fastapi").writeTo(out)
            val main = out.resolve("app/main.py")
            val edited = Files.readString(main).replace("return {\"operation\": \"postOrders\"}", "return {\"mine\": True}  # my code")
            assertTrue(edited != Files.readString(main))
            Files.writeString(main, edited)
            // regenerate after the collection gained an operation: user code stays, the new handler appears
            val more = Fixtures.definition.copy(operations = Fixtures.definition.operations + OperationSecurity("GET", "/reports", scopes = listOf("orders.read")))
            val diags = gen.server(more, "fastapi").writeTo(out)
            assertTrue(diags.isEmpty(), diags.toString())
            val after = Files.readString(main)
            assertTrue("my code" in after && "return {\"operation\": \"postOrders\"}" !in after)
            assertTrue("def get_reports" in after)
            // idempotent: a second run changes nothing
            val before = out.toFile().walkTopDown().filter { it.isFile }.associate { it.relativeTo(out.toFile()).path to it.readText() }
            gen.server(more, "fastapi").writeTo(out)
            assertEquals(before, out.toFile().walkTopDown().filter { it.isFile }.associate { it.relativeTo(out.toFile()).path to it.readText() })
            // an operation that disappears keeps the user's code at the end of the file and says so
            val diags2 = gen.server(Fixtures.definition, "fastapi").writeTo(out)
            assertTrue(diags2.any { "handler-get_reports" in it }, diags2.toString())
            assertTrue("def get_reports" !in Files.readString(main).substringBefore("# <lh:keep id=handler-get_reports>"))
        } finally { Tools.deleteTree(out) }
    }

    @Test
    fun regionMergeRules(): Unit {
        val template = "a\n  // <lh:keep id=x>\n  default\n  // </lh:keep>\nb\n"
        val existing = "a\n  // <lh:keep id=x>\n  mine 1\n  mine 2\n  // </lh:keep>\nb changed\n// <lh:keep id=gone>\nold\n// </lh:keep>\n"
        val merged = ProtectedRegions.merge(template, existing)
        assertEquals(listOf("gone"), merged.orphans)
        assertTrue(merged.text.startsWith("a\n  // <lh:keep id=x>\n  mine 1\n  mine 2\n  // </lh:keep>\nb\n"))
        assertTrue("b changed" !in merged.text && "old" in merged.text)
        // merging the result again is stable
        assertEquals(merged.text, ProtectedRegions.merge(template, merged.text).text)
        // a file without regions is simply replaced
        assertEquals(template, ProtectedRegions.merge(template, "whatever").text)
    }

    @Test
    fun outputPathsCannotEscape(): Unit {
        assertFailsWith<IllegalArgumentException> { FileTree().add(GenFile("../evil", "x")) }
        assertFailsWith<IllegalArgumentException> { FileTree().add(GenFile("/abs", "x")) }
        assertFailsWith<IllegalArgumentException> { FileTree(listOf(GenFile("a", "1"), GenFile("a", "2"))) }
    }

    @Test
    fun userGeneratorsExtendAndOverrideBuiltIns(): Unit {
        val dir = Files.createTempDirectory("lh-userdir")
        try {
            val t = dir.resolve("client/mine"); Files.createDirectories(t)
            Files.writeString(t.resolve("target.yaml"), "name: mine\nkind: client\nextends: client/python\nfiles:\n  - template: README.md.mustache\n    output: README.md\n  - template: extra.txt.mustache\n    output: extra.txt\n")
            Files.writeString(t.resolve("README.md.mustache"), "# custom for {{name}}, module {{module}}\n")
            Files.writeString(t.resolve("extra.txt.mustache"), "client id env: {{client.envId}}\n")
            val custom = CodeGen(dir)
            assertTrue("client/mine" in custom.targets("client"))
            val tree = custom.client(Fixtures.definition, "mine", mapOf("client" to "orders-web"))
            assertEquals("# custom for orders, module oauth_client\n", tree.get("README.md")!!.content)
            assertEquals("client id env: OAUTH_CLIENT_ID\n", tree.get("extra.txt")!!.content)
            assertTrue(tree.get("oauth_client.py") != null, "inherited files come from the base target")
            // a user dir does not change the built-in targets of a plain CodeGen
            assertFalse("client/mine" in gen.targets("client"))
        } finally { Tools.deleteTree(dir) }
    }

    @Test
    fun targetNamesCannotTraverse(): Unit {
        for (bad in listOf("../python", "..", "a/b", "", ".hidden")) assertFailsWith<GenerationException>(bad) { gen.client(Fixtures.definition, bad) }
    }

    @Test
    fun unknownTargetListsTheAvailableOnes(): Unit {
        val e = assertFailsWith<GenerationException> { gen.client(Fixtures.definition, "cobol") }
        assertTrue("python" in e.message!! && "typescript" in e.message!!)
    }
}
