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

data class SnippetTarget(val id: String, val title: String, val language: String, val fileName: String) {
    /** `http` for request targets (GraphQL requests render with them too), or `grpc`, `websocket`, `mqtt`, `sql` for protocol specific ones. */
    val protocol: String get() = ProtocolSnippets.protocolOf(id)
}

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

    /** The targets that can render [request]: HTTP and GraphQL requests get every HTTP target, other protocols their own. */
    fun targetsFor(request: Request, options: SnippetOptions = SnippetOptions()): List<SnippetTarget> = targets().filter {
        ProtocolSnippets.appliesTo(it.id, request) && (ProtocolSnippets.protocolOf(it.id) != "sql" || SqlSnippets.offered(generator.options("snippet", it.id), request, options))
    }

    fun render(request: Request, target: String, options: SnippetOptions = SnippetOptions()): String {
        ProtocolSnippets.graphqlAsHttp(request)?.let { return render(it, target, options) }
        if (request.http == null || ProtocolSnippets.protocolOf(target) != "http") {
            if (!ProtocolSnippets.appliesTo(target, request)) {
                val fits = targetsFor(request).joinToString { it.id }.ifEmpty { "none" }
                throw GenerationException(
                    if (ProtocolSnippets.protocolOf(target) == "http") "Snippets for '$target' are only available for HTTP requests (this one is ${request.protocol}); targets for it: $fits"
                    else "the '$target' snippet does not apply to ${request.protocol} requests; targets for it: $fits",
                )
            }
            if (ProtocolSnippets.protocolOf(target) == "sql") {
                val topts = generator.options("snippet", target)
                return generator.generate("snippet", target, SqlSnippets.context(request, options, topts, target)).files.single().content
            }
            return generator.generate("snippet", target, ProtocolSnippets.context(request, options)).files.single().content
        }
        val http = request.http ?: throw GenerationException("snippets are only available for HTTP requests")
        val tree = generator.generate("snippet", target, context(request, http, options, target))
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

    private fun context(request: Request, http: HttpSpec, o: SnippetOptions, target: String = ""): Map<String, Any?> {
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
        val curlAuth = ArrayList<String>()
        var authNote: String? = null
        var curlNote: String? = null
        fun sh(v: String) = v.replace("'", "'\\''")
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
            // Schemes that are computed per request (challenge-response or signatures): curl has options for three of them;
            // every other target gets a comment, never a silently unauthenticated snippet.
            is AuthSpec.Digest -> {
                curlAuth += "--digest --user '${sh(credential(auth.username, o, "username") + ":" + credential(auth.password, o, "password"))}'"
                authNote = "HTTP Digest authentication (user ${resolve(auth.username, o)}): enable your HTTP client's digest support; the header answers a server challenge and cannot be precomputed."
            }
            is AuthSpec.Ntlm -> {
                val user = (if (auth.domain.isEmpty()) "" else resolve(auth.domain, o) + "\\") + credential(auth.username, o, "username")
                curlAuth += "--ntlm --user '${sh(user + ":" + credential(auth.password, o, "password"))}'"
                authNote = "NTLM authentication (user ${resolve(auth.username, o)}): enable your HTTP client's NTLM support; the handshake cannot be precomputed."
            }
            is AuthSpec.AwsV4 -> {
                curlAuth += "--aws-sigv4 '${sh("aws:amz:${resolve(auth.region, o)}:${resolve(auth.service, o)}")}' --user '${sh(credential(auth.accessKey, o, "access-key") + ":" + credential(auth.secretKey, o, "secret-key"))}'"
                if (auth.sessionToken.isNotEmpty()) headers += "X-Amz-Security-Token" to credential(auth.sessionToken, o, "session-token")
                if (auth.unsignedPayload) headers += "X-Amz-Content-Sha256" to "UNSIGNED-PAYLOAD"
                authNote = "AWS Signature v4 (region ${resolve(auth.region, o)}, service ${resolve(auth.service, o)}): sign each request with an AWS SDK signer; the signature depends on the time and the body."
                if (auth.placement.equals("query", true)) curlNote = "AWS Signature v4 query (presigned URL) placement is not available in curl: this signs with headers instead."
            }
            is AuthSpec.OAuth1 -> {
                authNote = "OAuth 1.0a (${resolve(auth.signatureMethod, o)}, consumer key ${resolve(auth.consumerKey, o)}): the signature covers the URL, parameters, a timestamp and a nonce, so it must be computed per request with an OAuth 1.0 library."
                curlNote = authNote
            }
            is AuthSpec.Hawk -> {
                authNote = "Hawk authentication (id ${resolve(auth.id, o)}, ${resolve(auth.algorithm, o)}): the MAC covers the URL, a timestamp and a nonce, so it must be computed per request with a Hawk library."
                curlNote = authNote
            }
            else -> {}
        }
        // Schemes the target's own library implements: the template then emits working code instead of the leading comment.
        val native = NATIVE_AUTH[target.substringAfter('/')].orEmpty()
        fun cred(raw: String, hint: String) = credential(raw, o, hint)
        val nativeDigest = auth is AuthSpec.Digest && "digest" in native
        val nativeNtlm = auth is AuthSpec.Ntlm && "ntlm" in native
        val nativeAws = auth is AuthSpec.AwsV4 && "aws" in native && auth.algorithm.equals("AWS4-HMAC-SHA256", true) && !auth.placement.equals("query", true) && !auth.unsignedPayload
        val nativeOAuth1 = auth is AuthSpec.OAuth1 && "oauth1" in native && auth.signatureMethod.equals("HMAC-SHA1", true) && auth.placement.equals("header", true) && auth.token.isNotEmpty()
        val nativeHawk = auth is AuthSpec.Hawk && "hawk" in native
        if (nativeAws && target.contains("python")) {
            // the library adds X-Amz-Security-Token itself
            headers.removeAll { it.first.equals("X-Amz-Security-Token", true) || it.first.equals("X-Amz-Content-Sha256", true) }
        }
        val handledNatively = nativeDigest || nativeNtlm || nativeAws || nativeOAuth1 || nativeHawk
        ctx["natDigest"] = nativeDigest; ctx["natNtlm"] = nativeNtlm; ctx["natAws"] = nativeAws; ctx["natOAuth1"] = nativeOAuth1; ctx["natHawk"] = nativeHawk
        when (auth) {
            is AuthSpec.Digest -> { ctx["authUser"] = cred(auth.username, "username"); ctx["authPass"] = cred(auth.password, "password") }
            is AuthSpec.Ntlm -> {
                ctx["authUser"] = (if (auth.domain.isEmpty()) "" else resolve(auth.domain, o) + "\\") + cred(auth.username, "username"); ctx["authPass"] = cred(auth.password, "password")
                ctx["ntlmUser"] = cred(auth.username, "username"); ctx["ntlmDomain"] = resolve(auth.domain, o); ctx["hasNtlmDomain"] = auth.domain.isNotEmpty()
            }
            is AuthSpec.AwsV4 -> {
                ctx["awsKey"] = cred(auth.accessKey, "access-key"); ctx["awsSecret"] = cred(auth.secretKey, "secret-key")
                ctx["awsRegion"] = resolve(auth.region, o).ifEmpty { "us-east-1" }; ctx["awsService"] = resolve(auth.service, o).ifEmpty { "<service>" }
                ctx["hasAwsToken"] = auth.sessionToken.isNotEmpty(); ctx["awsToken"] = if (auth.sessionToken.isNotEmpty()) cred(auth.sessionToken, "session-token") else ""
            }
            is AuthSpec.OAuth1 -> {
                ctx["o1ConsumerKey"] = cred(auth.consumerKey, "consumer-key"); ctx["o1ConsumerSecret"] = cred(auth.consumerSecret, "consumer-secret")
                ctx["o1Token"] = cred(auth.token, "token"); ctx["o1TokenSecret"] = cred(auth.tokenSecret, "token-secret")
            }
            is AuthSpec.Hawk -> { ctx["hawkId"] = resolve(auth.id, o); ctx["hawkKey"] = cred(auth.key, "key"); ctx["hawkAlg"] = resolve(auth.algorithm, o).ifEmpty { "sha256" } }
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

        ctx["curlAuth"] = curlAuth.map { mapOf("arg" to it) }
        ctx["hasAuthNote"] = authNote != null && !handledNatively
        ctx["authNote"] = authNote
        ctx["hasCurlNote"] = curlNote != null
        ctx["curlNote"] = curlNote
        ctx["method"] = method
        ctx["methodLower"] = method.lowercase()
        ctx["methodPascal"] = method.lowercase().replaceFirstChar(Char::uppercase)
        ctx["hasBodyMethod"] = method in setOf("POST", "PUT", "PATCH", "DELETE")
        ctx["url"] = url
        Regex("""^[A-Za-z][A-Za-z0-9+.-]*://([^/?#]*)([^?#]*)(\?[^#]*)?""").find(url)?.let { m ->
            ctx["host"] = m.groupValues[1]; ctx["pathAndQuery"] = (m.groupValues[2].ifEmpty { "/" }) + m.groupValues[3]
        } ?: run { ctx["host"] = ""; ctx["pathAndQuery"] = url }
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

        Escapers.install(ctx)
        return ctx
    }

    internal companion object {
        /** Targets whose HTTP library (or a well-known companion package) signs/authenticates these schemes; the others keep the comment. */
        val NATIVE_AUTH: Map<String, Set<String>> = mapOf(
            "python-requests" to setOf("digest", "ntlm", "aws", "oauth1", "hawk"),
            "python-httpx" to setOf("digest"),
            "go-resty" to setOf("digest"),
            "php-guzzle" to setOf("digest", "ntlm"),
            "c-libcurl" to setOf("digest", "ntlm", "aws"),
            "java-apache-httpclient5" to setOf("digest"),
        )
    }

}
