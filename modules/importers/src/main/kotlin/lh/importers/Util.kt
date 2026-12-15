package lh.importers

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import lh.model.KeyValue

internal val parser = Json { ignoreUnknownKeys = true }

/** Stable, strict JSON used for exports and conformance goldens (defaults are encoded on purpose). */
val goldenJson: Json = Json {
    prettyPrint = true
    prettyPrintIndent = "  "
    encodeDefaults = true
}

internal fun JsonElement?.obj(): JsonObject? = this as? JsonObject
internal fun JsonElement?.arr(): JsonArray? = this as? JsonArray
internal fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.let { if (it is JsonNull) null else it.content }
internal fun JsonElement?.bool(): Boolean? = when (str()?.lowercase()) {
    "true" -> true
    "false" -> false
    else -> null
}
/** Any non-null JSON value as text (objects/arrays are re-serialized). */
internal fun JsonElement?.text(): String? = when (this) {
    null, JsonNull -> null
    is JsonPrimitive -> content
    else -> toString()
}

internal fun description(el: JsonElement?): String? =
    when (el) {
        is JsonPrimitive -> el.str()
        is JsonObject -> el["content"].str()
        else -> null
    }?.takeIf { it.isNotEmpty() }

internal data class UrlParts(val base: String, val query: List<KeyValue>, val fragment: String?)

/** Splits `?query` and `#fragment` off a URL, ignoring `?`/`#` inside `{{variables}}`. */
internal fun splitUrlQuery(url: String): UrlParts {
    var depth = 0
    var q = -1
    var h = -1
    var i = 0
    while (i < url.length) {
        when {
            url.startsWith("{{", i) -> { depth++; i += 2; continue }
            depth > 0 && url.startsWith("}}", i) -> { depth--; i += 2; continue }
            depth == 0 && url[i] == '#' -> { h = i; break }
            depth == 0 && url[i] == '?' && q < 0 -> q = i
        }
        i++
    }
    val fragment = if (h >= 0) url.substring(h + 1) else null
    val noFrag = if (h >= 0) url.substring(0, h) else url
    if (q < 0) return UrlParts(noFrag, emptyList(), fragment)
    val base = noFrag.substring(0, q)
    val qs = noFrag.substring(q + 1)
    val params = qs.split('&').filter { it.isNotEmpty() }.map { seg ->
        val eq = seg.indexOf('=')
        if (eq < 0) KeyValue(seg, "") else KeyValue(seg.substring(0, eq), seg.substring(eq + 1))
    }
    return UrlParts(base, params, fragment)
}

/** Re-attaches enabled query parameters (raw text, no re-encoding). */
internal fun joinUrlQuery(base: String, query: List<KeyValue>): String {
    val enabled = query.filter { it.enabled }
    if (enabled.isEmpty()) return base
    return base + "?" + enabled.joinToString("&") { "${it.key}=${it.value}" }
}

internal fun mediaType(contentType: String): String = contentType.substringBefore(';').trim().lowercase()

/** Removes the first enabled Content-Type header and returns its value (it becomes part of the body model). */
internal fun takeContentType(headers: List<KeyValue>): Pair<String?, List<KeyValue>> {
    val i = headers.indexOfFirst { it.enabled && it.key.equals("Content-Type", true) }
    if (i < 0) return null to headers
    return headers[i].value to headers.filterIndexed { idx, _ -> idx != i }
}

/** Drops an enabled Content-Type header that the body mode (form/multipart) already implies. */
internal fun dropContentTypeIfMedia(headers: List<KeyValue>, media: String): List<KeyValue> =
    headers.filterNot { it.enabled && it.key.equals("Content-Type", true) && mediaType(it.value) == media }

internal const val URLENCODED = "application/x-www-form-urlencoded"
internal const val MULTIPART = "multipart/form-data"

/** Canonical OAuth2 config keys (snake_case, shared by importers so codegen sees one vocabulary). */
internal object OAuthKeys {
    private val aliases = mapOf(
        "grantType" to "grant_type", "authUrl" to "authorization_url", "authorizationUrl" to "authorization_url",
        "accessTokenUrl" to "access_token_url", "refreshTokenUrl" to "refresh_token_url",
        "clientId" to "client_id", "clientSecret" to "client_secret",
        "redirectUrl" to "redirect_uri", "redirect_url" to "redirect_uri", "callback_url" to "redirect_uri",
        "callbackUrl" to "redirect_uri", "accessToken" to "access_token", "addTokenTo" to "token_placement",
        "headerPrefix" to "token_header_prefix", "tokenPrefix" to "token_header_prefix",
        "client_authentication" to "credentials_placement", "credentialsPlacement" to "credentials_placement",
        "usePkce" to "pkce",
    )

    fun normalize(raw: Map<String, String>): Map<String, String> {
        val out = linkedMapOf<String, String>()
        for ((k, v) in raw) {
            if (v.isEmpty()) continue
            var key = aliases[k] ?: k
            var value = v
            when {
                key == "grant_type" && v == "password_credentials" -> value = "password"
                key == "grant_type" && v == "authorization_code_with_pkce" -> { value = "authorization_code"; out["pkce"] = "true" }
                key == "token_placement" && v.equals("queryParams", true) -> value = "query"
                key == "token_placement" && v.equals("header", true) -> value = "header"
                key == "credentials_placement" && v.contains("body", true) -> value = "body"
                key == "credentials_placement" && v.contains("header", true) -> value = "header"
            }
            out[key] = value
        }
        return out
    }
}
