package lh.codegen

import lh.model.AuthSpec
import lh.model.Body
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import java.net.URLEncoder
import java.nio.file.Path
import java.util.Base64

/**
 * How [Snippets] treats variables and credentials.
 *
 * `{{name}}` placeholders are replaced from [variables]; unknown ones are kept as they are (so the snippet shows what
 * the user still has to provide). Names in [secretNames] and every credential that is typed in literally (basic
 * password, bearer token, API key, `secret: true` key/values) stay hidden unless [includeSecrets] is true.
 */
data class SnippetOptions(
    val variables: Map<String, String> = emptyMap(),
    val secretNames: Set<String> = emptySet(),
    val includeSecrets: Boolean = false,
    /** Collection level auth for requests whose auth is `inherit`. */
    val inheritedAuth: AuthSpec? = null,
)

data class SnippetTarget(val id: String, val title: String, val language: String, val fileName: String)

/**
 * Request code snippets (FR-GEN-S1): cURL, wget, PowerShell, Kotlin, Java, JavaScript, Python, Go, C#, PHP, Ruby, Rust, Swift.
 * Templates live in `templates/snippet/<target>/` and can be overridden from a user `generators/` directory.
 */
class Snippets(userGeneratorsDir: Path? = null) {
    private val generator = Generator(userGeneratorsDir)

    fun targets(): List<SnippetTarget> = generator.targets("snippet").map { id ->
        val name = id.substringAfter('/')
        val spec = generator.spec("snippet", name)
        SnippetTarget(name, spec.title.ifEmpty { name }, spec.language, spec.files.firstOrNull()?.output ?: "snippet.txt")
    }

    fun render(request: Request, target: String, options: SnippetOptions = SnippetOptions()): String {
        val http = request.http ?: throw GenerationException("snippets are only available for HTTP requests")
        val tree = generator.generate("snippet", target, context(request, http, options))
        return tree.files.single().content
    }

    // ---------------------------------------------------------------------------------------------------------------

    private val placeholder = Regex("""\{\{\s*([^{}]+?)\s*}}""")

    private fun resolve(text: String, o: SnippetOptions): String = placeholder.replace(text) { m ->
        val name = m.groupValues[1]
        if (name in o.secretNames && !o.includeSecrets) m.value else o.variables[name] ?: m.value
    }

    private fun hasPlaceholder(s: String) = placeholder.containsMatchIn(s)

    /** Percent-encodes [s] but leaves `{{placeholders}}` alone. */
    private fun enc(s: String): String {
        val sb = StringBuilder()
        var last = 0
        for (m in placeholder.findAll(s)) {
            sb.append(URLEncoder.encode(s.substring(last, m.range.first), Charsets.UTF_8).replace("+", "%20"))
            sb.append(m.value)
            last = m.range.last + 1
        }
        sb.append(URLEncoder.encode(s.substring(last), Charsets.UTF_8).replace("+", "%20"))
        return sb.toString()
    }

    private fun value(kv: KeyValue, o: SnippetOptions): String = if (kv.secret && !o.includeSecrets) "<redacted>" else resolve(kv.value, o)

    /** A credential typed into the request: hidden unless it is only a reference to a variable. */
    private fun credential(raw: String, o: SnippetOptions, hint: String): String {
        val r = resolve(raw, o)
        return if (hasPlaceholder(raw) || o.includeSecrets) r else "<$hint>"
    }

    private fun context(request: Request, http: HttpSpec, o: SnippetOptions): Map<String, Any?> {
        val ctx = LinkedHashMap<String, Any?>()
        val method = http.method.uppercase()
        // URL: path parameters, then query
        var url = resolve(http.url, o)
        for (p in http.pathParams.filter { it.enabled }) {
            val v = enc(value(p, o))
            url = url.replace(":${p.key}", v).replace("{${p.key}}", v)
        }
        val query = ArrayList<Pair<String, String>>()
        http.query.filter { it.enabled }.forEach { query += enc(resolve(it.key, o)) to enc(value(it, o)) }

        // auth
        val auth = if (request.auth == AuthSpec.Inherit) (o.inheritedAuth ?: AuthSpec.NoAuth) else request.auth
        val headers = ArrayList<Pair<String, String>>()
        http.headers.filter { it.enabled }.forEach { headers += resolve(it.key, o) to value(it, o) }
        fun hasHeader(n: String) = headers.any { it.first.equals(n, true) }
        when (auth) {
            is AuthSpec.Basic -> {
                val u = resolve(auth.username, o); val p = resolve(auth.password, o)
                val literal = !hasPlaceholder(auth.password) && !hasPlaceholder(auth.username)
                headers += "Authorization" to if ((o.includeSecrets || !literal) && !hasPlaceholder(u) && !hasPlaceholder(p)) "Basic " + Base64.getEncoder().encodeToString("$u:$p".toByteArray())
                else "Basic <base64(username:password)>"
            }
            is AuthSpec.Bearer -> headers += "Authorization" to "Bearer " + credential(auth.token, o, "token")
            is AuthSpec.ApiKey -> {
                val v = credential(auth.value, o, "api-key")
                if (auth.location.equals("query", true)) query += enc(auth.name) to enc(v) else headers += auth.name to v
            }
            is AuthSpec.OAuth2 -> {
                val tok = auth.config["access_token"]?.let { credential(it, o, "access_token") } ?: "<access_token>"
                if (auth.config["token_placement"]?.equals("query", true) == true) query += enc(auth.config["token_query_param"] ?: "access_token") to enc(tok)
                else headers += "Authorization" to "${auth.config["token_header_prefix"] ?: "Bearer"} $tok"
            }
            else -> {}
        }
        if (query.isNotEmpty()) url += (if ('?' in url) "&" else "?") + query.joinToString("&") { (k, v) -> "$k=$v" }

        // body
        var bodyText: String? = null; var bodyType: String? = null
        var form: List<Pair<String, String>> = emptyList()
        var parts: List<Map<String, Any?>> = emptyList()
        var filePath: String? = null
        when (val b = http.body) {
            is Body.None -> {}
            is Body.Text -> { bodyText = resolve(b.content, o); bodyType = resolve(b.contentType, o) }
            is Body.Form -> {
                form = b.fields.filter { it.enabled }.map { resolve(it.key, o) to value(it, o) }
                bodyType = "application/x-www-form-urlencoded"
                bodyText = form.joinToString("&") { (k, v) -> enc(k) + "=" + enc(v) }
            }
            is Body.Multipart -> parts = b.parts.filter { it.enabled }.map { p ->
                linkedMapOf(
                    "name" to resolve(p.name, o), "isFile" to (p.filePath != null), "value" to resolve(p.value.orEmpty(), o),
                    "filePath" to p.filePath?.let { resolve(it, o) }, "fileName" to p.filePath?.let { java.io.File(resolve(it, o)).name },
                    "hasContentType" to (p.contentType != null), "contentType" to p.contentType,
                )
            }
            is Body.File -> { filePath = resolve(b.path, o); bodyType = "application/octet-stream" }
        }
        if (bodyType != null && !hasHeader("Content-Type")) headers += "Content-Type" to bodyType

        ctx["method"] = method
        ctx["methodLower"] = method.lowercase()
        ctx["methodPascal"] = method.lowercase().replaceFirstChar(Char::uppercase)
        ctx["hasBodyMethod"] = method in setOf("POST", "PUT", "PATCH", "DELETE")
        ctx["url"] = url
        // Content-Type is exposed on its own (libraries set it with the body); for multipart the boundary makes a fixed value wrong.
        val contentType = headers.firstOrNull { it.first.equals("Content-Type", true) }?.second?.takeIf { http.body !is Body.Multipart }
        val otherHeaders = headers.filterNot { it.first.equals("Content-Type", true) }
        ctx["contentType"] = contentType
        ctx["headers"] = otherHeaders.map { (k, v) -> mapOf("name" to k, "value" to v) }
        ctx["hasHeaders"] = otherHeaders.isNotEmpty()
        ctx["hasBody"] = bodyText != null || parts.isNotEmpty() || filePath != null
        ctx["isText"] = http.body is Body.Text
        ctx["isForm"] = http.body is Body.Form
        ctx["isMultipart"] = http.body is Body.Multipart
        ctx["isFile"] = http.body is Body.File
        ctx["isTextual"] = http.body is Body.Text || http.body is Body.Form
        ctx["body"] = bodyText
        ctx["bodyType"] = bodyType
        ctx["isJson"] = bodyType?.contains("json", true) == true
        ctx["form"] = form.map { (k, v) -> mapOf("name" to k, "value" to v) }
        ctx["parts"] = parts
        ctx["filePath"] = filePath
        ctx["insecure"] = http.options.verifyTls == false
        ctx["noRedirects"] = http.options.followRedirects == false
        ctx["hasTimeout"] = http.options.timeoutMs != null
        ctx["timeoutMs"] = http.options.timeoutMs
        ctx["hasClientOptions"] = http.options.verifyTls == false || http.options.followRedirects == false || http.options.timeoutMs != null
        ctx["timeoutSec"] = http.options.timeoutMs?.let { (it + 999) / 1000 }
        ctx["name"] = request.name

        // string escapers: {{#dq}}text{{/dq}}
        ctx["dq"] = lambda(::dq)                 // "..." for Java, Go, C#, Rust, Swift, JS, Python
        ctx["kt"] = lambda { dq(it).replace("$", "\\$") }
        ctx["sq"] = lambda { it.replace("\\", "\\\\").replace("'", "\\'").replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") }   // JS/Python/Ruby '...'
        ctx["php"] = lambda { it.replace("\\", "\\\\").replace("'", "\\'") }   // PHP '...' keeps real newlines
        ctx["sh"] = lambda { it.replace("'", "'\\''") }                         // POSIX '...'
        ctx["ps"] = lambda { it.replace("'", "''") }                            // PowerShell '...'
        ctx["raw"] = lambda { it.replace("`", "` + \"`\" + `") }                // JS/Go `...`
        return ctx
    }

    private fun dq(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t")
}
