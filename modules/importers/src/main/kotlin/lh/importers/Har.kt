package lh.importers

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromStream
import lh.model.AuthSpec
import lh.model.Body
import lh.model.Environment
import lh.model.GraphQlSpec
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.MultipartPart
import lh.model.Request
import lh.model.SseSpec
import lh.model.WebSocketSpec
import lh.model.WsMessage
import java.io.PushbackInputStream
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64

/**
 * What to keep from a HAR capture (FR-WS-10). Defaults: browser noise headers dropped, cookies dropped, static assets
 * skipped, responses stored as examples, folders by page (or host and first path segment).
 */
data class HarOptions(
    /** Keep the headers a browser adds (Host, Content-Length, Connection, Accept-Encoding, sec-*). Pseudo-headers are always dropped. */
    val keepAllHeaders: Boolean = false,
    /** Keep `Cookie` headers (their values become secret variables). */
    val keepCookies: Boolean = false,
    /** Keep only XHR / fetch / WebSocket / EventSource entries (`_resourceType`, with a MIME heuristic when it is absent). */
    val onlyXhr: Boolean = false,
    /** Keep entries whose response MIME type matches one of these globs (for example `application/json` or `text/<star>`). */
    val mimeTypes: List<String> = emptyList(),
    /** Keep entries whose URL matches this regular expression (find, not full match). */
    val urlPattern: String? = null,
    /** Keep entries for these hosts (`api.example.test`, `<star>.example.test`, optional `:port`). */
    val hosts: List<String> = emptyList(),
    /** Keep entries with these response statuses (`200`, `2xx`, `404`). */
    val statuses: List<String> = emptyList(),
    /** Keep images, fonts, stylesheets and scripts (skipped by default and counted). */
    val includeStatic: Boolean = false,
    /** Merge identical requests (same method, URL, headers and body); their responses become extra examples. */
    val dedupe: Boolean = false,
    /** One flat list in capture order instead of folders. */
    val flat: Boolean = false,
    /** Store each response as a saved example. */
    val includeResponses: Boolean = true,
    /** Largest example body stored, in bytes of UTF-8; larger bodies are truncated with a diagnostic. */
    val maxExampleBytes: Int = 1 shl 20,
)

/** HAR 1.2 (`.har` JSON) importer: Chrome, Firefox, Safari, Charles, Fiddler and Proxyman variants. Never logs header or body values. */
object HarImporter : TextImporter {
    override val id = "har"
    override val displayName = "HAR (HTTP Archive)"

    private val HEAD = Regex("""^\s*\{\s*"log"\s*:\s*\{""")

    private fun strip(text: String) = text.removePrefix("﻿")

    override fun supportsText(text: String): Boolean {
        val t = strip(text)
        return HEAD.containsMatchIn(t.take(4096)) && t.contains("\"entries\"")
    }

    override fun supports(path: Path): Boolean {
        if (!Files.isRegularFile(path)) return false
        val head = Files.newInputStream(path).use { it.readNBytes(64 * 1024) }.toString(Charsets.UTF_8)
        val t = strip(head)
        if (path.fileName.toString().endsWith(".har", ignoreCase = true)) return t.isNotBlank() && t.trimStart().startsWith("{")
        return HEAD.containsMatchIn(t) && (t.contains("\"entries\"") || t.contains("\"creator\"") || t.contains("\"pages\"") || t.contains("\"version\""))
    }

    override fun import(path: Path): ImportResult = import(path, HarOptions())

    @OptIn(ExperimentalSerializationApi::class)
    fun import(path: Path, options: HarOptions): ImportResult {
        val root: JsonElement = try {
            PushbackInputStream(Files.newInputStream(path), 3).use { input ->
                val bom = ByteArray(3)
                val n = input.readNBytes(bom, 0, 3)
                if (!(n == 3 && bom[0] == 0xEF.toByte() && bom[1] == 0xBB.toByte() && bom[2] == 0xBF.toByte())) input.unread(bom, 0, n)
                parser.decodeFromStream<JsonElement>(input)
            }
        } catch (e: Exception) {
            return ImportResult(id, diagnostics = listOf(Diagnostic(Severity.ERROR, path.fileName.toString(), "not a readable HAR file (${e.javaClass.simpleName})")))
        }
        return convert(root, path.fileName.toString(), options)
    }

    override fun importText(text: String, sourceName: String): ImportResult = importText(text, sourceName, HarOptions())

    fun importText(text: String, sourceName: String, options: HarOptions): ImportResult {
        val root = try { parser.parseToJsonElement(strip(text)) } catch (e: Exception) {
            return ImportResult(id, diagnostics = listOf(Diagnostic(Severity.ERROR, sourceName, "not valid JSON (${e.javaClass.simpleName})")))
        }
        return convert(root, sourceName, options)
    }

    // ---------------------------------------------------------------------------------------------

    private val STATIC_TYPES = setOf("image", "font", "stylesheet", "script", "media", "texttrack", "manifest", "css", "js")
    private val STATIC_EXT = setOf("png", "jpg", "jpeg", "gif", "svg", "webp", "avif", "ico", "bmp", "woff", "woff2", "ttf", "otf", "eot", "css", "js", "mjs", "map", "mp3", "mp4", "webm")
    private val XHR_TYPES = setOf("xhr", "fetch", "websocket", "eventsource", "ping")
    private val NOISE = setOf("host", "content-length", "connection", "accept-encoding")
    private val SENSITIVE_HEADER = Regex("""(?i)(api[-_]?key|secret|token|passw|credential|x-auth|session[-_]?id|authorization)""")
    private val SENSITIVE_QUERY = Regex("""(?i)^(api[-_]?key|apikey|key|access[-_]?token|token|auth[-_]?token|secret|client[-_]?secret|password|passwd)$""")
    private val URL_RE = Regex("""^([a-zA-Z][a-zA-Z0-9+.-]*)://([^/?#]*)([^?#]*)(\?[^#]*)?(#.*)?$""")

    private class Cand(
        val index: Int, val entry: JsonObject, val method: String, val url: String, val scheme: String, val authority: String,
        val host: String, val path: String, val rawQuery: String?, val page: String?, val status: Int, val mime: String?,
    )

    private class Secrets {
        val vars = linkedMapOf<String, String>()          // name -> value
        private val byValue = HashMap<String, String>()   // kind|value -> name
        fun ref(kind: String, value: String): String {
            val key = "$kind|$value"
            byValue[key]?.let { return "{{$it}}" }
            var name = kind; var n = 2
            while (name in vars) name = "${kind}_${n++}"
            vars[name] = value; byValue[key] = name
            return "{{$name}}"
        }
    }

    private fun decode(s: String) = try { URLDecoder.decode(s, Charsets.UTF_8) } catch (_: Exception) { s }

    private fun globMatch(glob: String, s: String): Boolean =
        Regex(glob.trim().split('*').joinToString(".*") { Regex.escape(it) }, RegexOption.IGNORE_CASE).matches(s)

    private fun statusMatch(pattern: String, status: Int): Boolean {
        val p = pattern.trim().lowercase()
        return if (p.length == 3 && p.endsWith("xx")) status / 100 == p[0] - '0' else p.toIntOrNull() == status
    }

    private fun hostMatch(pattern: String, authority: String): Boolean {
        val p = pattern.trim().lowercase(); val a = authority.lowercase(); val h = a.substringBefore(':')
        return when {
            p.startsWith("*.") -> h.endsWith(p.substring(1))
            p.contains(':') -> a == p
            else -> h == p
        }
    }

    private fun headerList(el: JsonElement?): List<Pair<String, String>> =
        el.arr().orEmpty().mapNotNull { h -> h.obj()?.let { o -> o["name"].str()?.let { n -> n to (o["value"].text() ?: "") } } }

    private fun isUtf8(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: Exception) { null }

    private fun b64(text: String): ByteArray? = try { Base64.getMimeDecoder().decode(text) } catch (_: Exception) { null }

    private fun convert(root: JsonElement, source: String, o: HarOptions): ImportResult {
        val d = Diagnostics()
        val log = root.obj()?.get("log").obj()
        val entries = log?.get("entries").arr()
        if (log == null || entries == null) {
            d.error(source, "not a HAR file: 'log.entries' is missing")
            return ImportResult(id, diagnostics = d.toList())
        }
        val pages = log["pages"].arr().orEmpty().mapNotNull { p ->
            p.obj()?.let { po -> po["id"].str()?.let { pid -> pid to (po["title"].str()?.takeIf { it.isNotBlank() } ?: pid) } }
        }.toMap()
        val urlRegex = o.urlPattern?.let { p -> try { Regex(p) } catch (_: Exception) { d.error(source, "the URL pattern is not a valid regular expression; the filter was ignored"); null } }

        // ---- phase 1: parse + filter ----------------------------------------------------------
        val cands = mutableListOf<Cand>()
        var malformed = 0; var statics = 0; var notXhr = 0; var filtered = 0
        entries.forEachIndexed { i, el ->
            val where = "entry $i"
            try {
                val e = el.obj() ?: run { d.warn(where, "skipped: entry is not an object"); malformed++; return@forEachIndexed }
                val req = e["request"].obj() ?: run { d.warn(where, "skipped: no 'request' object"); malformed++; return@forEachIndexed }
                val url = req["url"].str()?.takeIf { it.isNotBlank() } ?: run { d.warn(where, "skipped: request has no URL"); malformed++; return@forEachIndexed }
                val m = URL_RE.matchEntire(url.trim()) ?: run { d.warn(where, "skipped: request URL is not an absolute URL"); malformed++; return@forEachIndexed }
                val method = (req["method"].str()?.takeIf { it.isNotBlank() } ?: "GET").uppercase()
                val authority = m.groupValues[2].substringAfterLast('@')
                val resp = e["response"].obj()
                val status = resp?.get("status").str()?.toIntOrNull() ?: 0
                val content = resp?.get("content").obj()
                val respHeaders = headerList(resp?.get("headers"))
                val mime = (content?.get("mimeType").str() ?: respHeaders.firstOrNull { it.first.equals("content-type", true) }?.second)
                    ?.let { mediaType(it) }?.takeIf { it.isNotEmpty() }
                val rt = e["_resourceType"].str()?.lowercase()
                val path = m.groupValues[3].ifEmpty { "/" }
                val ext = path.substringAfterLast('/').substringAfterLast('.', "").lowercase()
                val isStatic = rt in STATIC_TYPES || ((rt == null || rt == "other") && (ext in STATIC_EXT ||
                    mime?.let { it.startsWith("image/") || it.startsWith("font/") || it == "text/css" || it.contains("javascript") || it.contains("ecmascript") || it.contains("font-") || it.contains("woff") } == true))
                if (isStatic && !o.includeStatic) { statics++; return@forEachIndexed }
                if (o.onlyXhr) {
                    val reqHeaders = headerList(req["headers"])
                    val xhr = if (rt != null && rt != "other") rt in XHR_TYPES else
                        mime?.let { it.contains("json") || it.contains("xml") && !it.contains("html") || it.contains("event-stream") || it.contains("ndjson") || it.contains("grpc") || it.contains("protobuf") } == true ||
                            reqHeaders.any { it.first.equals("x-requested-with", true) } || method in setOf("POST", "PUT", "PATCH", "DELETE")
                    if (!xhr || m.groupValues[1].equals("data", true)) { notXhr++; return@forEachIndexed }
                }
                if (o.mimeTypes.isNotEmpty() && (mime == null || o.mimeTypes.none { globMatch(it, mime) })) { filtered++; return@forEachIndexed }
                if (urlRegex != null && !urlRegex.containsMatchIn(url)) { filtered++; return@forEachIndexed }
                if (o.hosts.isNotEmpty() && o.hosts.none { hostMatch(it, authority) }) { filtered++; return@forEachIndexed }
                if (o.statuses.isNotEmpty() && o.statuses.none { statusMatch(it, status) }) { filtered++; return@forEachIndexed }
                cands += Cand(i, e, method, url.trim(), m.groupValues[1].lowercase(), m.groupValues[2], authority, path, m.groupValues[4].takeIf { it.isNotEmpty() }?.removePrefix("?"),
                    e["pageref"].str(), status, mime)
            } catch (ex: Exception) {
                d.warn(where, "skipped: could not be read (${ex.javaClass.simpleName})"); malformed++
            }
        }
        if (statics > 0) d.info(source, "skipped $statics static asset entr${if (statics == 1) "y" else "ies"} (images, fonts, stylesheets, scripts); keep them with includeStatic / --include-static")
        if (notXhr > 0) d.info(source, "skipped $notXhr entr${if (notXhr == 1) "y" else "ies"} that are not XHR/fetch/WebSocket/EventSource")
        if (filtered > 0) d.info(source, "skipped $filtered entr${if (filtered == 1) "y" else "ies"} by the MIME, URL, host or status filters")
        if (cands.isEmpty()) {
            if (entries.isEmpty() || malformed == 0 && statics + notXhr + filtered == 0) d.warn(source, "the capture contains no entries")
            else d.warn(source, "no entries left to import")
            return ImportResult(id, ImportedCollection("HAR import", ImportedFolder("HAR import")), diagnostics = d.toList())
        }

        // ---- phase 2: base URL ------------------------------------------------------------------
        fun isWs(c: Cand): Boolean = c.scheme == "ws" || c.scheme == "wss" || c.entry["_resourceType"].str().equals("websocket", true) ||
            c.entry["_webSocketMessages"].arr()?.isNotEmpty() == true
        val httpish = cands.filter { !isWs(it) }
        val origins = httpish.map { it.scheme + "://" + it.authority.substringAfterLast('@') }.toSet()
        val baseUrl = origins.singleOrNull()?.takeIf { httpish.isNotEmpty() }
        val vars = mutableListOf<KeyValue>()
        if (baseUrl != null) {
            vars += KeyValue("baseUrl", baseUrl)
            d.info(source, "every request goes to one host: extracted it as the collection variable 'baseUrl'")
        }

        // ---- phase 3: requests ----------------------------------------------------------------
        val secrets = Secrets()
        val droppedNames = sortedSetOf<String>()
        var cookiesDropped = 0; var setCookieDropped = 0; var secretHeaders = 0; var bodiesSeen = 0
        val usedNames = HashSet<String>()
        class Built(val c: Cand, var item: ImportedRequest, val key: String, val folderKey: List<String>)
        val built = mutableListOf<Built>()
        val byKey = HashMap<String, Built>()
        var deduped = 0

        fun uniqueName(base: String): String {
            if (usedNames.add(base)) return base
            var n = 2
            while (!usedNames.add("$base ($n)")) n++
            return "$base ($n)"
        }

        fun example(c: Cand, name: String): ImportedExample? {
            if (!o.includeResponses) return null
            val where = "entry ${c.index}"
            val resp = c.entry["response"].obj() ?: return null
            if (c.status <= 0) { d.warn(where, "no response recorded (status ${resp["status"].str() ?: "missing"}); no example saved"); return null }
            val headers = headerList(resp["headers"]).filter { (n, _) ->
                val l = n.lowercase()
                if (l == "set-cookie") { setCookieDropped++; false }
                else !(l.startsWith(":") || l == "content-length" || l == "content-encoding" || l == "transfer-encoding" || l == "connection" || l == "keep-alive")
            }.map { KeyValue(it.first, it.second) }.toMutableList()
            val content = resp["content"].obj()
            val text = content?.get("text").str()
            val size = content?.get("size").str()?.toLongOrNull() ?: -1
            var body: String? = null
            if (text == null) {
                if (size > 0) d.warn(where, "response body ($size bytes) is not in the capture; example saved without a body")
            } else if (content?.get("encoding").str().equals("base64", true)) {
                val bytes = b64(text)
                if (bytes == null) d.warn(where, "response body has an invalid base64 encoding; example saved without a body")
                else body = isUtf8(bytes) ?: run { d.warn(where, "binary response body (${bytes.size} bytes) cannot be stored as text; example saved without a body"); null }
            } else {
                body = text
                if (size > 0 && text.toByteArray(Charsets.UTF_8).size < size && text.length < size) d.warn(where, "response body is truncated in the capture (${text.length} of $size bytes)")
            }
            if (body != null && body.length > o.maxExampleBytes / 4) {
                val bytes = body.toByteArray(Charsets.UTF_8)
                if (bytes.size > o.maxExampleBytes) {
                    var cut = o.maxExampleBytes
                    while (cut > 0 && (bytes[cut].toInt() and 0xC0) == 0x80) cut--
                    body = String(bytes, 0, cut, Charsets.UTF_8)
                    d.warn(where, "response body truncated to ${o.maxExampleBytes} bytes (it had ${bytes.size})")
                }
            }
            val mime = content?.get("mimeType").str()?.takeIf { it.isNotBlank() }
            if (mime != null && headers.none { it.key.equals("Content-Type", true) }) headers += KeyValue("Content-Type", mime)
            return ImportedExample(name, c.status, resp["statusText"].str().orEmpty(), headers, body)
        }

        for (c in cands) {
            val where = "entry ${c.index}"
            try {
                val req = c.entry["request"].obj()!!
                val ws = isWs(c)
                val reqHeaders = headerList(req["headers"])
                val reqCt = reqHeaders.firstOrNull { it.first.equals("content-type", true) }?.second

                // userinfo in the URL
                var auth: AuthSpec = AuthSpec.Inherit
                val userinfo = c.authority.substringBeforeLast('@', "").takeIf { it.isNotEmpty() }
                val authIsHttp = !ws

                // headers
                val outHeaders = mutableListOf<KeyValue>()
                var subprotocols = emptyList<String>()
                for ((name, value) in reqHeaders) {
                    val l = name.lowercase()
                    if (l.startsWith(":")) { droppedNames += "(pseudo-headers)"; continue }
                    if (!o.keepAllHeaders && (l in NOISE || l.startsWith("sec-"))) {
                        if (ws && l == "sec-websocket-protocol") subprotocols = value.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                        droppedNames += l.let { if (it.startsWith("sec-")) "sec-*" else it }; continue
                    }
                    if (ws && l.startsWith("sec-websocket")) { if (l == "sec-websocket-protocol") subprotocols = value.split(',').map { it.trim() }.filter { it.isNotEmpty() }; continue }
                    if (ws && (l == "upgrade")) continue
                    if (l == "cookie") {
                        if (!o.keepCookies) { cookiesDropped++; continue }
                        outHeaders += KeyValue(name, secrets.ref("cookie", value)); secretHeaders++; continue
                    }
                    if (l == "authorization") {
                        val scheme = value.substringBefore(' ').lowercase(); val rest = value.substringAfter(' ', "").trim()
                        when {
                            value.contains("{{") -> outHeaders += KeyValue(name, value)
                            authIsHttp && auth == AuthSpec.Inherit && scheme == "bearer" && rest.isNotEmpty() -> { auth = AuthSpec.Bearer(secrets.ref("bearer_token", rest)); secretHeaders++ }
                            authIsHttp && auth == AuthSpec.Inherit && scheme == "basic" && rest.isNotEmpty() && b64(rest)?.let { isUtf8(it) }?.contains(':') == true -> {
                                val cred = isUtf8(b64(rest)!!)!!
                                auth = AuthSpec.Basic(cred.substringBefore(':'), secrets.ref("basic_password", cred.substringAfter(':'))); secretHeaders++
                            }
                            scheme == "bearer" && rest.isNotEmpty() -> { outHeaders += KeyValue(name, "Bearer " + secrets.ref("bearer_token", rest)); secretHeaders++ }
                            else -> { outHeaders += KeyValue(name, secrets.ref("authorization", value)); secretHeaders++ }
                        }
                        continue
                    }
                    if (SENSITIVE_HEADER.containsMatchIn(name) && !value.contains("{{")) {
                        outHeaders += KeyValue(name, secrets.ref(l.replace(Regex("[^a-z0-9]+"), "_").trim('_').ifEmpty { "header_secret" }, value)); secretHeaders++; continue
                    }
                    outHeaders += KeyValue(name, value)
                }
                if (userinfo != null && auth == AuthSpec.Inherit && authIsHttp) {
                    auth = AuthSpec.Basic(decode(userinfo.substringBefore(':')), secrets.ref("basic_password", decode(userinfo.substringAfter(':', ""))))
                    secretHeaders++
                }

                // query
                val qsArr = req["queryString"].arr()
                var query: List<KeyValue> = if (!qsArr.isNullOrEmpty()) qsArr.mapNotNull { q -> q.obj()?.let { qo -> qo["name"].str()?.let { KeyValue(it, qo["value"].text() ?: "") } } }
                else (c.rawQuery ?: "").split('&').filter { it.isNotEmpty() }.map { seg -> KeyValue(decode(seg.substringBefore('=').replace('+', ' ')), decode(seg.substringAfter('=', "").replace('+', ' '))) }
                query = query.map { q -> if (SENSITIVE_QUERY.matches(q.key) && q.value.isNotEmpty() && !q.value.contains("{{")) { secretHeaders++; q.copy(value = secrets.ref(q.key.lowercase().replace(Regex("[^a-z0-9]+"), "_"), q.value)) } else q }

                // body
                var body: Body = Body.None
                val pd = req["postData"].obj()
                if (pd != null) {
                    val mimeRaw = pd["mimeType"].str()?.takeIf { it.isNotBlank() } ?: reqCt
                    val media = mimeRaw?.let { mediaType(it) }.orEmpty()
                    val params = pd["params"].arr().orEmpty().mapNotNull { it.obj() }
                    var text = pd["text"].str()
                    if (text != null && pd["encoding"].str().equals("base64", true)) {
                        val bytes = b64(text)
                        val s = bytes?.let { isUtf8(it) }
                        if (s == null) { d.warn(where, "binary request body (${bytes?.size ?: 0} bytes) cannot be imported as text; sent without a body"); text = null } else text = s
                    }
                    when {
                        media == MULTIPART && params.isNotEmpty() -> body = Body.Multipart(params.map { p ->
                            val n = p["name"].str().orEmpty(); val file = p["fileName"].str()
                            if (file != null) MultipartPart(n, filePath = file, contentType = p["contentType"].str()) else MultipartPart(n, value = p["value"].text() ?: "", contentType = p["contentType"].str())
                        })
                        media == MULTIPART && !text.isNullOrEmpty() -> {
                            val boundary = Regex("""boundary="?([^";]+)"?""", RegexOption.IGNORE_CASE).find(mimeRaw.orEmpty())?.groupValues?.get(1)
                                ?: Regex("""boundary="?([^";]+)"?""", RegexOption.IGNORE_CASE).find(reqCt.orEmpty())?.groupValues?.get(1)
                            val parts = boundary?.let { parseMultipart(text, it) }
                            if (parts != null) body = Body.Multipart(parts)
                            else { body = Body.Text(mimeRaw ?: MULTIPART, text); d.warn(where, "multipart body could not be split into parts; kept as raw text") }
                        }
                        media == URLENCODED && params.isNotEmpty() -> body = Body.Form(params.mapNotNull { p -> p["name"].str()?.let { KeyValue(it, p["value"].text() ?: "") } })
                        media == URLENCODED && !text.isNullOrEmpty() -> body = Body.Form(text.split('&').filter { it.isNotEmpty() }.map { KeyValue(decode(it.substringBefore('=').replace('+', ' ')), decode(it.substringAfter('=', "").replace('+', ' '))) })
                        !text.isNullOrEmpty() -> body = Body.Text(reqCt ?: mimeRaw ?: "text/plain", text)
                        params.isNotEmpty() -> body = Body.Form(params.mapNotNull { p -> p["name"].str()?.let { KeyValue(it, p["value"].text() ?: "") } })
                    }
                }
                if (body != Body.None) bodiesSeen++
                fun withoutCt(h: List<KeyValue>) = h.filterNot { it.key.equals("Content-Type", true) }
                val bodyHeaders = if (body != Body.None) withoutCt(outHeaders) else outHeaders

                val sse = !ws && (c.mime == "text/event-stream" || reqHeaders.any { it.first.equals("accept", true) && it.second.contains("text/event-stream", true) })
                val pathOnly = c.path
                val absUrl = c.scheme + "://" + c.authority.substringAfterLast('@') + pathOnly
                val shownUrl = if (baseUrl != null && !ws) "{{baseUrl}}$pathOnly" else absUrl
                val label = "${c.method} $pathOnly"

                val item: Request
                val key: String
                when {
                    ws -> {
                        val sent = c.entry["_webSocketMessages"].arr().orEmpty().mapNotNull { it.obj() }
                        val out = sent.filter { it["type"].str().equals("send", true) }.mapIndexedNotNull { n, m ->
                            val data = m["data"].str() ?: return@mapIndexedNotNull null
                            val binary = m["opcode"].str()?.toIntOrNull() == 2
                            WsMessage("message ${n + 1}", data, if (binary) "base64" else "text")
                        }
                        val received = sent.count { !it["type"].str().equals("send", true) }
                        if (sent.isEmpty()) d.info(where, "WebSocket entry without recorded frames (_webSocketMessages)")
                        else d.info(where, "WebSocket: ${out.size} sent message(s) saved; $received received frame(s) are not stored")
                        val wsUrl = absUrl.replaceFirst(Regex("^http"), "ws") + (if (c.rawQuery != null && qsArr.isNullOrEmpty()) "?${c.rawQuery}" else if (query.isNotEmpty()) "?" + query.joinToString("&") { "${it.key}=${it.value}" } else "")
                        item = Request(name = label, protocol = "websocket", websocket = WebSocketSpec(url = wsUrl, headers = bodyHeaders + authHeader(auth), subprotocols = subprotocols, messages = out))
                        key = "ws|$wsUrl|${out.map { it.payload }}"
                    }
                    sse -> {
                        item = Request(name = label, protocol = "sse", sse = SseSpec(url = joinUrlQuery(shownUrl, query), method = c.method, headers = bodyHeaders + authHeader(auth), body = body))
                        key = "sse|${c.method}|$shownUrl|$query|$bodyHeaders|$body"
                    }
                    else -> {
                        val gql = graphQlOf(body, c.method)
                        if (gql != null) {
                            val (q, variables, opName) = gql
                            item = Request(name = if (opName != null) "$label ($opName)" else label, protocol = "graphql", graphql = GraphQlSpec(url = joinUrlQuery(shownUrl, query), query = q, variables = variables, operationName = opName, headers = bodyHeaders), auth = auth)
                        } else {
                            item = Request(name = label, http = HttpSpec(c.method, shownUrl, bodyHeaders, query, body = body), auth = auth)
                        }
                        key = "http|${c.method}|$shownUrl|$query|$bodyHeaders|$body|$auth"
                    }
                }

                val prior = if (o.dedupe) byKey[key] else null
                if (prior != null) {
                    deduped++
                    example(c, "HTTP ${c.status}")?.let { ex ->
                        val have = prior.item.examples
                        if (have.none { it.status == ex.status && it.body == ex.body }) {
                            var nm = ex.name; var n = 2
                            while (have.any { it.name == nm }) nm = "${ex.name} ($n)".also { n++ }
                            prior.item = prior.item.copy(examples = have + ex.copy(name = nm))
                        }
                    }
                    continue
                }
                val named = item.copy(name = uniqueName(item.name))
                val ex = if (!ws) example(c, "HTTP ${c.status}") else null
                val b = Built(c, ImportedRequest(named, listOfNotNull(ex)), key, emptyList())
                built += b
                if (o.dedupe) byKey[key] = b
            } catch (ex: Exception) {
                d.warn(where, "skipped: could not be converted (${ex.javaClass.simpleName})")
            }
        }

        if (droppedNames.isNotEmpty()) d.info(source, "dropped browser-added headers on replay: ${droppedNames.joinToString(", ")}; keep them with keepAllHeaders / --keep-headers")
        if (cookiesDropped > 0) d.info(source, "dropped $cookiesDropped Cookie header(s); keep them (as secret variables) with keepCookies / --keep-cookies")
        if (setCookieDropped > 0) d.info(source, "Set-Cookie response headers ($setCookieDropped) were not stored in the examples")
        if (deduped > 0) d.info(source, "merged $deduped duplicate request(s)")
        if (bodiesSeen > 0) d.info(source, "request bodies are imported verbatim; review them for credentials before committing")
        if (o.includeResponses && built.isNotEmpty()) d.info(source, "responses are stored as saved examples verbatim (timings are not stored); review them for credentials before committing")
        val environments = mutableListOf<Environment>()
        if (secrets.vars.isNotEmpty()) {
            environments += Environment("HAR secrets", secrets.vars.map { (k, v) -> KeyValue(k, v, secret = true) })
            d.warn(source, "${secrets.vars.size} secret value(s) (bearer tokens, passwords, cookies, API keys) were moved out of the requests into secret variables of the environment 'HAR secrets': ${secrets.vars.keys.joinToString(", ")}. Select that environment to run the requests; its values are stored encrypted and are never written to request files")
        }

        // ---- phase 4: folders -------------------------------------------------------------------
        val rootItems: List<ImportedItem> = if (o.flat) built.map { it.item } else {
            val singleHost = built.map { it.c.authority.substringAfterLast('@') }.toSet().size == 1
            val anyPage = built.any { it.c.page != null && it.c.page in pages }
            class Node(val name: String) { val items = mutableListOf<Any>(); val children = linkedMapOf<String, Node>() }
            val top = Node("")
            fun node(parent: Node, name: String) = parent.children.getOrPut(name) { Node(name).also { parent.items += it } }
            for (b in built) {
                val c = b.c
                val target: Node = if (anyPage) {
                    val title = pages[c.page]
                    if (title == null) top else node(top, title)
                } else {
                    val host = c.authority.substringAfterLast('@')
                    val seg = c.path.trim('/').substringBefore('/').takeIf { it.isNotEmpty() }
                    val h = if (singleHost) top else node(top, host)
                    if (seg == null) h else node(h, seg)
                }
                target.items += b.item
            }
            fun render(n: Node): List<ImportedItem> = n.items.map { if (it is Node) ImportedFolder(it.name, items = render(it)) else it as ImportedItem }
            render(top)
        }
        val coll = ImportedCollection("HAR import", ImportedFolder("HAR import", vars = vars, items = rootItems))
        return ImportResult(id, coll, environments, d.toList())
    }

    private fun authHeader(a: AuthSpec): List<KeyValue> = when (a) {
        is AuthSpec.Bearer -> listOf(KeyValue("Authorization", "Bearer ${a.token}"))
        is AuthSpec.Basic -> listOf(KeyValue("Authorization", "Basic " + Base64.getEncoder().encodeToString("${a.username}:${a.password}".toByteArray())))
        else -> emptyList()
    }

    private data class Gql(val query: String, val variables: String, val operationName: String?)

    private fun graphQlOf(body: Body, method: String): Gql? {
        if (method != "POST" || body !is Body.Text || !mediaType(body.contentType).let { it == "application/json" || it.endsWith("+json") || it == "application/graphql+json" }) return null
        val o = try { parser.parseToJsonElement(body.content).obj() } catch (_: Exception) { null } ?: return null
        val q = (o["query"] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        if (!Regex("""^\s*(query|mutation|subscription|fragment|\{)""").containsMatchIn(q)) return null
        val v = o["variables"]
        val vars = when {
            v == null || v is kotlinx.serialization.json.JsonNull -> "{}"
            v is kotlinx.serialization.json.JsonPrimitive -> v.content.ifBlank { "{}" }
            else -> v.toString()
        }
        return Gql(q, vars, o["operationName"].str()?.takeIf { it.isNotBlank() })
    }

    private fun parseMultipart(text: String, boundary: String): List<MultipartPart>? {
        val out = mutableListOf<MultipartPart>()
        for (raw in text.split("--$boundary").drop(1)) {
            if (raw.startsWith("--")) break
            val seg = raw.removePrefix("\r\n").removePrefix("\n")
            var cut = seg.indexOf("\r\n\r\n"); var sepLen = 4
            if (cut < 0) { cut = seg.indexOf("\n\n"); sepLen = 2 }
            if (cut < 0) continue
            val head = seg.substring(0, cut)
            val value = seg.substring(cut + sepLen).removeSuffix("\r\n").removeSuffix("\n")
            val disp = head.lineSequence().firstOrNull { it.startsWith("Content-Disposition", true) } ?: continue
            val name = Regex("""\bname="([^"]*)"""").find(disp)?.groupValues?.get(1) ?: continue
            val file = Regex("""filename="([^"]*)"""").find(disp)?.groupValues?.get(1)
            val ct = head.lineSequence().firstOrNull { it.startsWith("Content-Type", true) }?.substringAfter(':')?.trim()
            out += if (file != null) MultipartPart(name, filePath = file, contentType = ct) else MultipartPart(name, value = value, contentType = ct)
        }
        return out.takeIf { it.isNotEmpty() }
    }
}
