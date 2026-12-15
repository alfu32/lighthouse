package lh.codegen

import lh.model.Body
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * One nasty request through every HTTP target: quotes, backslashes, `$`, `#{`, `%s`, a real newline, apostrophes, backticks and
 * non-ASCII text. The golden file shows all of them side by side; the explicit checks pin the literal each language needs.
 */
class SnippetEscapingTest {
    private val snippets = Snippets()

    private val body = "q\"uo\\te'x \$HOME \${v} #{ruby} %s `tick`\nline2 \u00e9 \u2713"
    private val request = Request(
        name = "escaping",
        http = HttpSpec(method = "POST", url = "https://api.example.com/e", headers = listOf(KeyValue("X-Quote", "a\"b'c\$d")), body = Body.Text("text/plain", body)),
    )
    private val opts = SnippetOptions(includeSecrets = true)

    private fun httpTargets() = snippets.targets().filter { it.protocol == "http" }

    @Test
    fun everyTargetMatchesTheEscapingGolden(): Unit {
        val text = httpTargets().joinToString("\n") { "##### ${it.id}\n" + snippets.render(request, it.id, opts) }
        Golden.check("snippet/escaping.txt", text)
    }

    @Test
    fun theLiteralsUseTheEscapesOfTheirLanguage(): Unit {
        // target -> the body literal as it must appear in that language
        val expected = mapOf(
            "python-requests" to "\"q\\\"uo\\\\te'x \$HOME \${v} #{ruby} %s `tick`\\nline2 \u00e9 \u2713\"",
            "python-aiohttp" to "\"q\\\"uo\\\\te'x \$HOME \${v} #{ruby} %s `tick`\\nline2 \u00e9 \u2713\"",
            "python-http-client" to "\"q\\\"uo\\\\te'x \$HOME \${v} #{ruby} %s `tick`\\nline2 \u00e9 \u2713\"",
            "kotlin-httpclient" to "\"q\\\"uo\\\\te'x \\\$HOME \\\${v} #{ruby} %s `tick`\\nline2 \u00e9 \u2713\"",
            "java-okhttp" to "\"q\\\"uo\\\\te'x \$HOME \${v} #{ruby} %s `tick`\\nline2 \u00e9 \u2713\"",
            "javascript-got" to "'q\"uo\\\\te\\'x \$HOME \${v} #{ruby} %s `tick`\\nline2 \u00e9 \u2713'",
            "typescript-fetch" to "'q\"uo\\\\te\\'x \$HOME \${v} #{ruby} %s `tick`\\nline2 \u00e9 \u2713'",
            "dart-http" to "'q\"uo\\\\te\\'x \\\$HOME \\\${v} #{ruby} %s `tick`\\nline2 \u00e9 \u2713'",
            "php-guzzle" to "'q\"uo\\\\te\\'x \$HOME \${v} #{ruby} %s `tick`\nline2 \u00e9 \u2713'",
            "perl-lwp" to "'q\"uo\\\\te\\'x \$HOME \${v} #{ruby} %s `tick`\nline2 \u00e9 \u2713'",
            "ruby-faraday" to "'q\"uo\\\\te\\'x \$HOME \${v} #{ruby} %s `tick`\nline2 \u00e9 \u2713'",
            "elixir-req" to "\"q\\\"uo\\\\te'x \$HOME \${v} \\#{ruby} %s `tick`\\nline2 \u00e9 \u2713\"",
            "lua" to "\"q\\\"uo\\\\te'x \$HOME \${v} #{ruby} %s `tick`\\nline2 \u00e9 \u2713\"",
            "c-libcurl" to "\"q\\\"uo\\\\te'x \$HOME \${v} #{ruby} %s `tick`\\nline2 \u00e9 \u2713\"",
            "cpp-cpr" to "\"q\\\"uo\\\\te'x \$HOME \${v} #{ruby} %s `tick`\\nline2 \u00e9 \u2713\"",
            "scala-sttp" to "\"q\\\"uo\\\\te'x \$HOME \${v} #{ruby} %s `tick`\\nline2 \u00e9 \u2713\"",
            "r-httr2" to "\"q\\\"uo\\\\te'x \$HOME \${v} #{ruby} %s `tick`\\nline2 \u00e9 \u2713\"",
            "go-resty" to "\"q\\\"uo\\\\te'x \$HOME \${v} #{ruby} %s `tick`\\nline2 \u00e9 \u2713\"",
            "rust-ureq" to "\"q\\\"uo\\\\te'x \$HOME \${v} #{ruby} %s `tick`\\nline2 \u00e9 \u2713\"",
            "csharp-restsharp" to "\"q\\\"uo\\\\te'x \$HOME \${v} #{ruby} %s `tick`\\nline2 \u00e9 \u2713\"",
            "powershell-webrequest" to "'q\"uo\\te''x \$HOME \${v} #{ruby} %s `tick`\nline2 \u00e9 \u2713'",
            "httpie" to "--raw 'q\"uo\\te'\\''x \$HOME \${v} #{ruby} %s `tick`\nline2 \u00e9 \u2713'",
        )
        for ((target, literal) in expected) {
            val out = snippets.render(request, target, opts)
            assertTrue(literal in out, "$target must contain <$literal> but was:\n$out")
        }
    }

    @Test
    fun theHeaderValueIsEscapedToo(): Unit {
        assertTrue("'X-Quote:a\"b'\\''c\$d'" in snippets.render(request, "httpie", opts))
        assertTrue("\"a\\\"b'c\\\$d\"" in snippets.render(request, "kotlin-httpclient", opts))
        assertTrue("'a\"b\\'c\\\$d'" in snippets.render(request, "dart-http", opts))
        assertTrue("'a\"b\\'c\$d'" in snippets.render(request, "javascript-undici", opts))
    }
}
