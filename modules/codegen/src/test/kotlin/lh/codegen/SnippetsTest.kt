package lh.codegen

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SnippetsTest {
    private val snippets = Snippets()

    @Test
    fun allSeventeenTargetsAreRegistered(): Unit {
        val ids = snippets.targets().map { it.id }
        assertEquals(
            listOf(
                "csharp", "curl", "go", "java-httpclient", "javascript-axios", "javascript-fetch", "javascript-node", "kotlin-ktor", "kotlin-okhttp",
                "php", "powershell", "python-httpx", "python-requests", "ruby", "rust-reqwest", "swift", "wget",
            ),
            ids.sorted(),
        )
    }

    @Test
    fun everyTargetMatchesItsGoldenFile(): Unit {
        val scenarios = SnippetScenarios.all()
        val targets = snippets.targets()
        assertEquals(17, targets.size)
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
        for (t in snippets.targets()) assertEquals(snippets.render(s.request, t.id, s.options), snippets.render(s.request, t.id, s.options), t.id)
    }

    @Test
    fun secretsAreHiddenUnlessRequested(): Unit {
        val s = SnippetScenarios.all().first { it.id == "secrets-hidden" }
        for (t in snippets.targets()) {
            val out = snippets.render(s.request, t.id, s.options)
            assertFalse("literal-secret-token" in out, "${t.id} leaks the literal token")
            assertFalse("shh" in out, "${t.id} leaks a secret key/value")
            assertFalse("tok-123" in out, "${t.id} resolved a secret variable")
            assertTrue("{{token}}" in out || "`{{token}}`" in out, "${t.id} should keep the secret variable as a placeholder")
        }
        val oauth = SnippetScenarios.all().first { it.id == "oauth2" }
        for (t in snippets.targets()) assertFalse("never-shown" in snippets.render(oauth.request, t.id, oauth.options), t.id)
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
}
