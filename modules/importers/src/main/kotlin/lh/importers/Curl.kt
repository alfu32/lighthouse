package lh.importers

import lh.model.AuthSpec
import lh.model.Body
import lh.model.HttpOptions
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.MultipartPart
import lh.model.Request
import java.net.URLEncoder

/** One shell word after quote processing. [expandedVars] lists `$NAME` references that were mapped to `{{NAME}}`. */
internal data class ShellWord(val text: String)

/** POSIX-ish tokenizer for pasted curl commands: single/double/ANSI-C quotes, escapes, continuations, comments. */
internal object ShellTokenizer {
    class Result(val commands: List<List<ShellWord>>, val varsMapped: Set<String>, val warnings: List<String>)

    fun tokenize(src: String): Result {
        val commands = mutableListOf<MutableList<ShellWord>>()
        var cur = mutableListOf<ShellWord>()
        val vars = linkedSetOf<String>()
        val warns = mutableListOf<String>()
        val s = src.replace("\r\n", "\n").replace('\r', '\n')
        var i = 0
        val sb = StringBuilder()
        var inWord = false
        fun endWord() { if (inWord) { cur += ShellWord(sb.toString()); sb.setLength(0); inWord = false } }
        fun endCommand() { endWord(); if (cur.isNotEmpty()) { commands += cur; cur = mutableListOf() } }

        fun expandVar(allowSubst: Boolean) {
            // at s[i] == '$'
            val m = Regex("""^\$(?:\{([A-Za-z_][A-Za-z0-9_]*)\}|([A-Za-z_][A-Za-z0-9_]*))""").find(s.substring(i))
            if (m != null) {
                val name = m.groupValues[1].ifEmpty { m.groupValues[2] }
                vars += name
                sb.append("{{").append(name).append("}}")
                i += m.value.length
            } else {
                if (allowSubst && s.startsWith("$(", i)) warns += "command substitution '\$(...)' is not evaluated and was kept literally"
                sb.append('$'); i++
            }
        }

        while (i < s.length) {
            val c = s[i]
            when {
                c == '\\' && i + 1 < s.length && s[i + 1] == '\n' -> { i += 2 }                     // line continuation
                c == '^' && i + 1 < s.length && s[i + 1] == '\n' -> { i += 2 }                       // cmd.exe continuation
                c == '\n' -> { endCommand(); i++ }
                c == ' ' || c == '\t' -> { endWord(); i++ }
                c == '#' && !inWord -> { while (i < s.length && s[i] != '\n') i++ }
                c == '\\' -> { inWord = true; if (i + 1 < s.length) sb.append(s[i + 1]); i += 2 }
                c == '\'' -> {
                    inWord = true; i++
                    while (i < s.length && s[i] != '\'') { sb.append(s[i]); i++ }
                    if (i >= s.length) warns += "unterminated single quote"
                    i++
                }
                c == '"' -> {
                    inWord = true; i++
                    while (i < s.length && s[i] != '"') {
                        if (s[i] == '\\' && i + 1 < s.length && s[i + 1] in "\"\\$`\n") {
                            if (s[i + 1] != '\n') sb.append(s[i + 1]); i += 2
                        } else if (s[i] == '$') expandVar(allowSubst = true)
                        else { sb.append(s[i]); i++ }
                    }
                    if (i >= s.length) warns += "unterminated double quote"
                    i++
                }
                c == '$' && i + 1 < s.length && s[i + 1] == '\'' -> {
                    inWord = true; i += 2
                    while (i < s.length && s[i] != '\'') {
                        if (s[i] == '\\' && i + 1 < s.length) {
                            when (val e = s[i + 1]) {
                                'n' -> { sb.append('\n'); i += 2 }
                                't' -> { sb.append('\t'); i += 2 }
                                'r' -> { sb.append('\r'); i += 2 }
                                '\\', '\'', '"' -> { sb.append(e); i += 2 }
                                'x' -> { val h = s.substring(i + 2, minOf(i + 4, s.length)); sb.append(h.toIntOrNull(16)?.toChar() ?: '?'); i += 2 + h.length }
                                'u' -> { val h = s.substring(i + 2, minOf(i + 6, s.length)); sb.append(h.toIntOrNull(16)?.toChar() ?: '?'); i += 2 + h.length }
                                else -> { sb.append('\\').append(e); i += 2 }
                            }
                        } else { sb.append(s[i]); i++ }
                    }
                    i++
                }
                c == '$' -> { inWord = true; expandVar(allowSubst = true) }
                else -> { inWord = true; sb.append(c); i++ }
            }
        }
        endCommand()
        return Result(commands, vars, warns)
    }
}

object CurlImporter : TextImporter {
    override val id = "curl"
    override val displayName = "cURL command(s)"

    override fun supportsText(text: String): Boolean {
        val first = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.startsWith("#") } ?: return false
        return Regex("""^(\$\s+)?(curl|curl\.exe)(\s|$)""").containsMatchIn(first)
    }

    // options that consume the next argument
    private val SHORT_ARG = setOf('X', 'H', 'd', 'u', 'b', 'A', 'e', 'F', 'o', 'm', 'x', 'T', 'c', 'w', 'K', 'E', 'r', 'y', 'Y', 'z', 'C', 'D', 'U', 'Q')
    private val LONG_ARG = setOf(
        "request", "header", "data", "data-raw", "data-binary", "data-ascii", "data-urlencode", "json", "user", "cookie",
        "user-agent", "referer", "form", "form-string", "output", "max-time", "proxy", "upload-file", "cookie-jar", "write-out", "url",
        "connect-timeout", "cacert", "cert", "key", "capath", "oauth2-bearer", "retry", "retry-delay", "resolve", "limit-rate",
        "proxy-user", "aws-sigv4", "config", "pinnedpubkey", "interface", "local-port", "range", "time-cond", "dump-header",
        "connect-to", "ciphers", "tlsv1.2", "unix-socket", "max-redirs", "expect100-timeout", "retry-max-time", "proto", "trace", "trace-ascii",
    )

    override fun importText(text: String, sourceName: String): ImportResult {
        val d = Diagnostics()
        val tok = ShellTokenizer.tokenize(text)
        tok.warnings.forEach { d.warn(sourceName, it) }
        tok.varsMapped.forEach { d.info(sourceName, "shell variable \$$it mapped to the template variable {{$it}}") }
        val reqs = mutableListOf<ImportedRequest>()
        tok.commands.forEachIndexed { idx, words ->
            val where = if (tok.commands.size == 1) sourceName else "$sourceName#${idx + 1}"
            val args = words.map { it.text }.toMutableList()
            if (args.firstOrNull() == "$") args.removeAt(0)
            val exe = args.firstOrNull()
            if (exe == null || !(exe == "curl" || exe == "curl.exe" || exe.endsWith("/curl"))) {
                d.warn(where, "command does not start with 'curl'; skipped"); return@forEachIndexed
            }
            parseOne(args.drop(1), where, d)?.let { reqs += ImportedRequest(it) }
        }
        if (reqs.isEmpty()) d.error(sourceName, "no curl command found")
        val name = "cURL import"
        return ImportResult(id, ImportedCollection(name, ImportedFolder(name, items = reqs)), diagnostics = d.toList())
    }

    private fun urlEncode(s: String) = URLEncoder.encode(s, Charsets.UTF_8).replace("+", "%20")

    private fun parseOne(args: List<String>, where: String, d: Diagnostics): Request? {
        var method: String? = null
        val headers = mutableListOf<KeyValue>()
        var url: String? = null
        val data = mutableListOf<String>()           // raw -d style segments
        val urlencoded = mutableListOf<KeyValue>()   // --data-urlencode name=content pairs (unencoded)
        class Piece(val raw: String?, val enc: KeyValue?)
        val pieces = mutableListOf<Piece>()          // data options in command-line order
        fun addData(text: String) { data += text; pieces += Piece(text, null) }
        var binaryFile: String? = null
        val forms = mutableListOf<MultipartPart>()
        var user: String? = null
        var getMode = false
        var head = false
        var jsonShortcut = false
        var uploadFile: String? = null
        var authFlavor: String? = null
        var awsSigV4: String? = null
        val ignored = mutableListOf<String>()
        var sawDataFamily = false
        var followRedirects: Boolean? = null
        var maxRedirects: Int? = null
        var verifyTls: Boolean? = null
        var caCert: String? = null
        var timeoutMs: Long? = null
        var proxyUrl: String? = null
        var onlyUrlencode = true

        var i = 0
        fun next(opt: String): String? = if (i + 1 < args.size) args[++i] else { d.warn(where, "option $opt is missing its argument"); null }

        fun handle(opt: String, value: String?) {
            when (opt) {
                "X", "request" -> method = value?.uppercase()
                "H", "header" -> value?.let { h ->
                    val c = h.indexOf(':')
                    if (c > 0) headers += KeyValue(h.substring(0, c).trim(), h.substring(c + 1).trim())
                    else if (h.endsWith(";")) headers += KeyValue(h.dropLast(1).trim(), "")
                    else d.warn(where, "malformed header '$h' skipped")
                }
                "d", "data", "data-ascii" -> value?.let { sawDataFamily = true; onlyUrlencode = false
                    if (it.startsWith("@")) { binaryFile = it.substring(1); d.info(where, "data file '${it.substring(1)}' sent as-is (curl would strip newlines for -d @file)") } else addData(it) }
                "data-raw" -> value?.let { sawDataFamily = true; onlyUrlencode = false; addData(it) }
                "data-binary" -> value?.let { sawDataFamily = true; onlyUrlencode = false; if (it.startsWith("@")) binaryFile = it.substring(1) else addData(it) }
                "data-urlencode" -> value?.let { sawDataFamily = true
                    val eq = it.indexOf('=')
                    when {
                        eq >= 0 -> KeyValue(it.substring(0, eq), it.substring(eq + 1)).also { kv -> urlencoded += kv; pieces += Piece(null, kv) }
                        else -> KeyValue("", it).also { kv -> urlencoded += kv; pieces += Piece(null, kv) }
                    }
                    if (it.contains("@") && eq < 0 || (eq > 0 && it.substring(eq + 1).startsWith("@"))) d.warn(where, "--data-urlencode with a file reference is not expanded") }
                "json" -> value?.let { sawDataFamily = true; onlyUrlencode = false; jsonShortcut = true; addData(it) }
                "F", "form", "form-string" -> value?.let { f ->
                    val eq = f.indexOf('=')
                    if (eq <= 0) { d.warn(where, "malformed form field '$f' skipped"); return@let }
                    val name = f.substring(0, eq)
                    var v = f.substring(eq + 1)
                    var ct: String? = null
                    Regex(""";\s*type=([^;]+)""").find(v)?.let { m -> ct = m.groupValues[1].trim(); v = v.removeRange(m.range) }
                    when {
                        opt != "form-string" && v.startsWith("@") -> forms += MultipartPart(name, filePath = v.substring(1).substringBefore(';'), contentType = ct)
                        opt != "form-string" && v.startsWith("<") -> { d.warn(where, "form field '$name' reads its value from a file ('<'); imported as literal text"); forms += MultipartPart(name, value = v, contentType = ct) }
                        else -> forms += MultipartPart(name, value = v, contentType = ct)
                    }
                }
                "u", "user" -> user = value
                "b", "cookie" -> value?.let { if (it.contains('=')) headers += KeyValue("Cookie", it) else d.warn(where, "cookie file '$it' is not read") }
                "A", "user-agent" -> value?.let { headers += KeyValue("User-Agent", it) }
                "e", "referer" -> value?.let { headers += KeyValue("Referer", it) }
                "url" -> value?.let { if (url == null) url = it else d.warn(where, "additional URL '$it' ignored (one request per command)") }
                "G", "get" -> getMode = true
                "I", "head" -> head = true
                "T", "upload-file" -> uploadFile = value
                "oauth2-bearer" -> value?.let { headers += KeyValue("Authorization", "Bearer $it") }
                "digest", "ntlm", "negotiate", "anyauth" -> authFlavor = opt
                "aws-sigv4" -> awsSigV4 = value
                "L", "location" -> followRedirects = true
                "max-redirs" -> maxRedirects = value?.toIntOrNull()?.takeIf { it >= 0 }
                "k", "insecure" -> verifyTls = false
                "cacert", "capath" -> caCert = value
                "m", "max-time" -> timeoutMs = value?.toDoubleOrNull()?.let { (it * 1000).toLong() }
                "x", "proxy" -> proxyUrl = value
                "compressed" -> ignored += "--compressed (compression is negotiated by the engine)"
                else -> {
                    val shown = (if (opt.length == 1) "-$opt" else "--$opt") + (value?.let { " $it" } ?: "")
                    ignored += shown
                }
            }
        }

        while (i < args.size) {
            val a = args[i]
            when {
                a == "--" -> { i++; while (i < args.size) { if (url == null) url = args[i] else d.warn(where, "additional URL '${args[i]}' ignored"); i++ }; break }
                a.startsWith("--") -> {
                    val body = a.substring(2)
                    val eq = body.indexOf('=')
                    val name = if (eq >= 0) body.substring(0, eq) else body
                    if (name in LONG_ARG) handle(name, if (eq >= 0) body.substring(eq + 1) else next(a)) else handle(name, null)
                }
                a.startsWith("-") && a.length > 1 -> {
                    var j = 1
                    while (j < a.length) {
                        val ch = a[j]
                        if (ch in SHORT_ARG) {
                            val v = if (j + 1 < a.length) a.substring(j + 1) else next("-$ch")
                            handle(ch.toString(), v); break
                        } else handle(ch.toString(), null)
                        j++
                    }
                }
                else -> if (url == null) url = a else d.warn(where, "additional URL '$a' ignored (one request per command)")
            }
            i++
        }
        if (url == null) { d.error(where, "no URL found in curl command"); return null }

        // ---- assemble ----
        var finalHeaders: List<KeyValue> = headers
        var auth: AuthSpec = AuthSpec.Inherit
        val creds = user
        if (creds != null) {
            val u = creds.substringBefore(':'); val pw = creds.substringAfter(':', "")
            val sigv4 = awsSigV4
            auth = when {
                // --aws-sigv4 "provider1[:provider2[:region[:service]]]" with --user "key:secret"
                sigv4 != null -> sigv4.split(':').let { p -> AuthSpec.AwsV4(u, pw, region = p.getOrNull(2)?.takeIf { it.isNotEmpty() } ?: "us-east-1", service = p.getOrNull(3).orEmpty()) }
                authFlavor == "digest" -> AuthSpec.Digest(u, pw)
                authFlavor == "ntlm" -> if (u.contains('\\')) AuthSpec.Ntlm(u.substringAfter('\\'), pw, u.substringBefore('\\')) else AuthSpec.Ntlm(u, pw)
                authFlavor != null -> { d.warn(where, "--$authFlavor authentication is not supported; credentials were not imported"); AuthSpec.Inherit }
                else -> AuthSpec.Basic(u, pw)
            }
        }
        if (jsonShortcut) {
            if (finalHeaders.none { it.key.equals("Content-Type", true) }) finalHeaders = finalHeaders + KeyValue("Content-Type", "application/json")
            if (finalHeaders.none { it.key.equals("Accept", true) }) finalHeaders = finalHeaders + KeyValue("Accept", "application/json")
        }

        val parts = splitUrlQuery(url!!)
        var query = parts.query
        parts.fragment?.let { d.info(where, "URL fragment '#$it' dropped (never sent on the wire)") }

        var body: Body = Body.None
        when {
            forms.isNotEmpty() -> {
                body = Body.Multipart(forms)
                finalHeaders = dropContentTypeIfMedia(finalHeaders, MULTIPART)
            }
            uploadFile != null -> body = Body.File(uploadFile!!)
            binaryFile != null -> body = Body.File(binaryFile!!)
            getMode && sawDataFamily -> {
                // -G turns data into query parameters
                val extra = pieces.flatMap { p ->
                    if (p.raw != null) p.raw.split('&').filter { it.isNotEmpty() }.map { seg ->
                        val eq = seg.indexOf('='); if (eq < 0) KeyValue(seg, "") else KeyValue(seg.substring(0, eq), seg.substring(eq + 1))
                    } else listOf(KeyValue(p.enc!!.key, urlEncode(p.enc.value)))
                }
                query = query + extra
            }
            sawDataFamily && urlencoded.isNotEmpty() && onlyUrlencode && data.isEmpty() && urlencoded.all { it.key.isNotEmpty() } -> {
                val (ct, rest) = takeContentType(finalHeaders)
                if (ct == null || mediaType(ct) == URLENCODED) { body = Body.Form(urlencoded); finalHeaders = rest }
                else { finalHeaders = rest; body = Body.Text(ct, urlencoded.joinToString("&") { "${it.key}=${urlEncode(it.value)}" }) }
            }
            sawDataFamily -> {
                val all = pieces.map { p ->
                    p.raw ?: if (p.enc!!.key.isEmpty()) urlEncode(p.enc.value) else "${p.enc.key}=${urlEncode(p.enc.value)}"
                }.filter { it.isNotEmpty() }.joinToString("&")
                val (ct, rest) = takeContentType(finalHeaders)
                val contentType = ct ?: URLENCODED
                finalHeaders = rest
                val formish = mediaType(contentType) == URLENCODED && all.isNotEmpty() && !all.contains('%') && !all.contains('+') &&
                    all.split('&').all { it.contains('=') && !it.startsWith("=") }
                body = if (formish && ct == null) Body.Form(all.split('&').map { KeyValue(it.substringBefore('='), it.substringAfter('=')) })
                else Body.Text(contentType, all)
            }
        }

        val resolvedMethod = method ?: when {
            head -> "HEAD"
            getMode -> "GET"
            body != Body.None -> if (uploadFile != null) "PUT" else "POST"
            else -> "GET"
        }
        if (ignored.isNotEmpty()) d.info(where, "curl options not modeled as request data: ${ignored.joinToString(", ")}")

        val path = Regex("""^[a-zA-Z][a-zA-Z0-9+.-]*://[^/]*(/[^?#]*)?""").find(parts.base)?.groupValues?.get(1)?.ifEmpty { "/" }
            ?: parts.base.substringAfter('/', "").let { "/$it" }.takeIf { parts.base.contains('/') } ?: parts.base
        return Request(
            name = "$resolvedMethod $path",
            http = HttpSpec(
                method = resolvedMethod, url = parts.base, headers = finalHeaders, query = query, body = body,
                options = HttpOptions(followRedirects, maxRedirects, timeoutMs, verifyTls, proxyUrl, tls = caCert?.takeIf { it.isNotBlank() }?.let { lh.model.TlsConfig(trustedCerts = listOf(it)) }),
            ),
            auth = auth,
        )
    }
}
