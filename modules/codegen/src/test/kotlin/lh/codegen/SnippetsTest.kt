package lh.codegen

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SnippetsTest {
    private val snippets = Snippets()

    /** Request targets: they render every HTTP scenario (protocol targets are tested in ProtocolSnippetsTest). */
    private fun httpTargets() = snippets.targets().filter { it.protocol == "http" }

    @Test
    fun theOriginalSeventeenTargetsAreStillRegistered(): Unit {
        val ids = snippets.targets().map { it.id }
        assertTrue(
            ids.containsAll(
                listOf(
                    "csharp", "curl", "go", "java-httpclient", "javascript-axios", "javascript-fetch", "javascript-node", "kotlin-ktor", "kotlin-okhttp",
                    "php", "powershell", "python-httpx", "python-requests", "ruby", "rust-reqwest", "swift", "wget",
                ),
            ),
        )
    }

    @Test
    fun theExtendedTargetsAreRegistered(): Unit {
        val ids = snippets.targets().map { it.id }.toSet()
        for (id in EXTENDED) assertTrue(id in ids, "missing snippet target $id")
        assertEquals(setOf("grpc", "websocket", "mqtt", "sql"), snippets.targets().map { it.protocol }.toSet() - "http")
    }

    @Test
    fun everyTargetMatchesItsGoldenFile(): Unit {
        val scenarios = SnippetScenarios.all()
        val targets = httpTargets()
        assertTrue(targets.size >= 17 + EXTENDED.size - 4)
        for (t in targets) {
            val text = scenarios.joinToString("\n") { s ->
                "##### ${s.id}\n" + snippets.render(s.request, t.id, s.options)
            }
            Golden.check("snippet/${t.id}.txt", text)
        }
    }

    @Test
    fun outputIsDeterministic(): Unit {
        val s = SnippetScenarios.all().first { it.id == "post-json-bearer" }
        for (t in httpTargets()) assertEquals(snippets.render(s.request, t.id, s.options), snippets.render(s.request, t.id, s.options), t.id)
    }

    @Test
    fun secretsAreHiddenUnlessRequested(): Unit {
        val s = SnippetScenarios.all().first { it.id == "secrets-hidden" }
        for (t in httpTargets()) {
            val out = snippets.render(s.request, t.id, s.options)
            assertFalse("literal-secret-token" in out, "${t.id} leaks the literal token")
            assertFalse("shh" in out, "${t.id} leaks a secret key/value")
            assertFalse("tok-123" in out, "${t.id} resolved a secret variable")
            assertTrue("{{token}}" in out || "`{{token}}`" in out, "${t.id} should keep the secret variable as a placeholder")
        }
        val oauth = SnippetScenarios.all().first { it.id == "oauth2" }
        for (t in httpTargets()) assertFalse("never-shown" in snippets.render(oauth.request, t.id, oauth.options), t.id)
        // the explicit opt in shows them
        val shown = snippets.render(s.request, "curl", s.options.copy(includeSecrets = true))
        assertTrue("literal-secret-token" in shown && "shh" in shown && "tok-123" in shown)
    }

    @Test
    fun unresolvedVariablesStayVisible(): Unit {
        val s = SnippetScenarios.all().first { it.id == "unresolved" }
        val out = snippets.render(s.request, "curl", s.options)
        assertTrue("{{id}}" in out && "{{env}}" in out)
        assertTrue("https://api.example.com" in out)
    }

    @Test
    fun inheritedAuthIsUsed(): Unit {
        val r = lh.model.Request(name = "x", http = lh.model.HttpSpec(method = "GET", url = "https://a.test/x"), auth = lh.model.AuthSpec.Inherit)
        val out = snippets.render(r, "curl", SnippetOptions(inheritedAuth = lh.model.AuthSpec.Bearer("{{t}}")))
        assertTrue("Authorization: Bearer {{t}}" in out)
        assertFalse("Authorization" in snippets.render(r, "curl"))
    }

    @Test
    fun onlyHttpRequestsHaveSnippets(): Unit {
        assertFailsWith<GenerationException> { snippets.render(lh.model.Request(name = "ws"), "curl") }
    }

    @Test
    fun userTemplateOverridesTheBuiltInOne(): Unit {
        val dir = java.nio.file.Files.createTempDirectory("lh-gen-user")
        try {
            val t = dir.resolve("snippet/curl"); java.nio.file.Files.createDirectories(t)
            java.nio.file.Files.writeString(t.resolve("snippet.mustache"), "MY {{method}} {{url}}\n")
            val out = Snippets(dir).render(SnippetScenarios.all().first().request, "curl", SnippetScenarios.all().first().options)
            assertEquals("MY GET https://api.example.com/ping\n", out)
            // other targets still come from the built-in templates
            assertTrue("requests.request" in Snippets(dir).render(SnippetScenarios.all().first().request, "python-requests", SnippetScenarios.all().first().options))
        } finally { Tools.deleteTree(dir) }
    }

    companion object {
        /** Targets added after the first seventeen. */
        val EXTENDED = listOf(
            "python-aiohttp", "python-http-client", "javascript-got", "javascript-undici", "typescript-fetch", "java-okhttp", "java-apache-httpclient5",
            "java-spring-restclient", "java-spring-webclient", "kotlin-httpclient", "csharp-restsharp", "go-resty", "rust-ureq", "php-guzzle", "ruby-faraday",
            "dart-http", "dart-dio", "c-libcurl", "cpp-cpr", "elixir-req", "elixir-httpoison", "scala-sttp", "r-httr2", "perl-lwp", "lua",
            "powershell-webrequest", "httpie", "raw-http", "grpcurl", "websocat", "wscat", "mosquitto",
        )
    }
}
