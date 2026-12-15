package lh.app.vm

import lh.exec.ResolvedRequest
import lh.model.AuthSpec
import lh.model.Body
import lh.model.Environment
import lh.model.KeyValue
import lh.model.MultipartPart
import lh.storage.EffectiveRequest
import lh.vars.ExternalVariableSource
import java.util.Base64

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
    ): Prepared {
        val http = requireNotNull(effective.request.http) { "request '${effective.request.name}' has no http section" }
        // The same shared builder the runner uses, evaluated eagerly (FR-ENV-13): every variable is expanded once, here, and
        // every field below is interpolated against the same frozen view.
        val ctx = effective.variableContext(environment, globals, external, runtime = runtime, collectionOverride = collectionOverride).freeze()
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

        fun setHeader(name: String, value: String) {
            headers.removeAll { it.key.equals(name, ignoreCase = true) }
            headers += KeyValue(name, value)
        }
        when (val auth = effective.auth) {
            is AuthSpec.Basic -> setHeader("Authorization", "Basic " + Base64.getEncoder().encodeToString("${interp(auth.username)}:${interp(auth.password)}".toByteArray()))
            is AuthSpec.Bearer -> setHeader("Authorization", "Bearer " + interp(auth.token))
            is AuthSpec.ApiKey -> {
                val name = interp(auth.name); val value = interp(auth.value)
                when (auth.location.lowercase()) {
                    "query" -> query += KeyValue(name, value)
                    "cookie" -> setHeader("Cookie", listOfNotNull(headers.firstOrNull { it.key.equals("Cookie", true) }?.value, "$name=$value").joinToString("; "))
                    else -> setHeader(name, value)
                }
            }
            is AuthSpec.OAuth2 -> Unit // the token is acquired by the runner when the request is sent
            else -> Unit
        }
        if (url.isBlank()) warnings += "The request URL is empty."

        val resolvedHttp = http.copy(url = url, headers = headers, query = query, pathParams = emptyList(), body = body)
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
