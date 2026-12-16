package lh.app.vm

import lh.exec.ResolvedRequest
import lh.model.Body
import lh.model.Environment
import lh.model.KeyValue
import lh.model.MultipartPart
import lh.storage.EffectiveRequest
import lh.vars.ExternalVariableSource

/** A request with variables, inheritance and auth applied, ready for a protocol engine (FR-ENV-01, FR-HTTP-02). */
data class Prepared(
    val resolved: ResolvedRequest,
    val unresolved: Set<String>,
    val secretsUsed: Set<String>,
    val warnings: List<String>,
) {
    val url: String get() = resolved.request.http?.url.orEmpty()
}

object RequestPreparer {

    fun prepare(
        effective: EffectiveRequest,
        environment: Environment?,
        globals: Map<String, String> = emptyMap(),
        external: List<ExternalVariableSource> = emptyList(),
        runtime: Map<String, String> = emptyMap(),
        collectionOverride: List<KeyValue>? = null,
        secretNames: Set<String> = emptySet(),
    ): Prepared {
        val http = requireNotNull(effective.request.http) { "request '${effective.request.name}' has no http section" }
        // The same shared builder the runner uses, evaluated eagerly (FR-ENV-13): every variable is expanded once, here, and
        // every field below is interpolated against the same frozen view.
        val ctx = effective.variableContext(environment, globals, external, runtime = runtime, collectionOverride = collectionOverride, secretNames = secretNames).freeze()
        val unresolved = linkedSetOf<String>()
        val secrets = linkedSetOf<String>()
        val warnings = mutableListOf<String>()

        fun interp(s: String): String {
            val r = ctx.interpolate(s)
            unresolved += r.unresolved
            unresolved += r.cyclic
            secrets += r.secretsUsed
            return r.text
        }
        fun List<KeyValue>.resolved() = filter { it.enabled && it.key.isNotBlank() }.map { KeyValue(interp(it.key), interp(it.value), true, it.secret) }

        val pathParams = http.pathParams.resolved().associate { it.key to it.value }
        val url = applyPathParams(interp(effective.url), pathParams)
        val headers = effective.headers.resolved().toMutableList()
        // like the runner: the request's own query merged over the folder/collection defaults, and the request's own body or
        // (when it opts in) the inherited default one
        val query = effective.query.resolved().toMutableList()

        val body: Body = when (val b = effective.body) {
            Body.None -> Body.None
            is Body.Text -> Body.Text(interp(b.contentType), interp(b.content))
            is Body.Form -> Body.Form(b.fields.resolved())
            is Body.Multipart -> Body.Multipart(b.parts.filter { it.enabled && it.name.isNotBlank() }.map {
                MultipartPart(interp(it.name), it.value?.let(::interp), it.filePath?.let(::interp), it.contentType?.let(::interp))
            })
            is Body.File -> Body.File(interp(b.path))
        }

        // Auth goes through the applier the runner sends with (lh.runner.AuthSchemes), on the full URL, so the preview shows
        // what is sent. Not previewable: OAuth 2.0 tokens (acquired at send time) and the answers to Digest / NTLM challenges.
        val authBody = lh.runner.AuthSchemes.bodyView(effective.auth, body)
        val full = lh.runner.AuthSchemes.fullUrl(url, query.map { it.key to it.value })
        val ar = lh.auth.AuthRequest(http.method, full, headers.map { it.key to it.value }.toMutableList(), authBody.bytes, authBody.contentType)
        var sentBody = authBody.body
        var sentUrl = url
        var sentQuery: List<KeyValue> = query
        var sentHeaders: List<KeyValue> = headers
        if (url.isNotBlank()) {
            try {
                lh.runner.AuthSchemes.apply(effective.auth, ar, ::interp)?.let { warnings += it }
                val secretHeaders = headers.filter { it.secret }.map { it.key.lowercase() }.toSet()
                sentHeaders = ar.headers.map { (k, v) -> KeyValue(k, v, true, k.lowercase() in secretHeaders) }
                // auth that adds to the URL (API key in query, presigned URLs, OAuth 1.0 query placement) folds the query into it, as on send
                if (ar.url != full) { sentUrl = ar.url; sentQuery = emptyList() }
                val signed = ar.body
                val sb = sentBody
                if (signed != null && sb is Body.Text && !signed.contentEquals(authBody.bytes)) sentBody = sb.copy(content = String(signed, Charsets.UTF_8))
            } catch (e: Exception) {
                warnings += "Auth: ${e.message ?: e::class.simpleName}"
            }
        }
        if (url.isBlank()) warnings += "The request URL is empty."

        val resolvedHttp = http.copy(url = sentUrl, headers = sentHeaders, query = sentQuery, pathParams = emptyList(), body = sentBody)
        val resolvedRequest = effective.request.copy(http = resolvedHttp)
        return Prepared(ResolvedRequest(resolvedRequest, ctx.snapshot()), unresolved, secrets, warnings)
    }

    /** Replaces `:name` segments in the path part of [url] (never in scheme, host or port). */
    fun applyPathParams(url: String, params: Map<String, String>): String {
        if (params.isEmpty() || !url.contains(':')) return url
        val authorityEnd = url.indexOf("://").let { i -> if (i < 0) 0 else (url.indexOf('/', i + 3).takeIf { it >= 0 } ?: url.length) }
        val tail = url.substring(authorityEnd)
        val qi = tail.indexOfFirst { it == '?' || it == '#' }.let { if (it < 0) tail.length else it }
        val path = tail.substring(0, qi).replace(Regex("(?<=/):([A-Za-z_][A-Za-z0-9_-]*)")) { m -> params[m.groupValues[1]] ?: m.value }
        return url.substring(0, authorityEnd) + path + tail.substring(qi)
    }
}
