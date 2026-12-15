package lh.idp

import lh.auth.Form
import lh.mock.WireReply
import lh.mock.WireRequest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** A parsed request: [path] has the issuer's path prefix removed. */
internal class Req(val wire: WireRequest, val path: String, val query: Map<String, String>, val form: Map<String, String>, val formList: List<Pair<String, String>>) {
    val method: String get() = wire.method.uppercase()
    fun header(name: String): String? = wire.headers.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second

    /** Query and form parameters (form wins), as authorization requests may arrive either way. */
    val params: Map<String, String> get() = query + form

    /** Cookie value by name. Tolerates RFC 2965 style `$Version`/`$Path` pairs and quoted values (the JDK HttpClient sends those). */
    fun cookie(name: String): String? = header("cookie")?.split(';')?.map { it.trim() }
        ?.firstOrNull { it.startsWith("$name=") }?.substringAfter('=')?.trim('"')

    fun bearer(): String? = header("authorization")?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substring(7)?.trim()

    companion object {
        fun parse(wire: WireRequest, prefix: String): Req {
            val target = wire.target
            val rawPath = target.substringBefore('?')
            val rawQuery = target.substringAfter('?', "")
            val path = if (prefix.isNotEmpty() && rawPath.startsWith(prefix)) rawPath.removePrefix(prefix).ifEmpty { "/" } else rawPath
            val ct = wire.headers.firstOrNull { it.first.equals("content-type", true) }?.second.orEmpty()
            val formList = if (wire.body.isNotEmpty() && ct.startsWith("application/x-www-form-urlencoded", true)) Form.decode(wire.body.decodeToString()) else emptyList()
            return Req(wire, path, Form.decode(rawQuery).toMap(), formList.toMap(), formList)
        }
    }
}

internal object Resp {
    private val noStore = listOf("Cache-Control" to "no-store", "Pragma" to "no-cache")

    fun json(status: Int, body: JsonObject, extra: List<Pair<String, String>> = emptyList()) =
        WireReply.Response(status, listOf("Content-Type" to "application/json; charset=utf-8") + noStore + extra, body.toString().toByteArray())

    fun html(status: Int, body: String, extra: List<Pair<String, String>> = emptyList()) =
        WireReply.Response(status, listOf("Content-Type" to "text/html; charset=utf-8", "Cache-Control" to "no-store") + extra, body.toByteArray())

    fun redirect(location: String, extra: List<Pair<String, String>> = emptyList()) =
        WireReply.Response(302, listOf("Location" to location, "Cache-Control" to "no-store") + extra, ByteArray(0))

    fun error(e: IdpError): WireReply.Response = json(
        e.status,
        buildJsonObject { put("error", e.error); e.description?.let { put("error_description", it) } },
        listOfNotNull(e.wwwAuthenticate?.let { "WWW-Authenticate" to it }),
    )

    fun bearerError(status: Int, error: String, desc: String? = null) = json(
        status, buildJsonObject { put("error", error); desc?.let { put("error_description", it) } },
        listOf("WWW-Authenticate" to "Bearer error=\"$error\"" + (desc?.let { ", error_description=\"$it\"" } ?: "")),
    )

    fun withQuery(base: String, params: List<Pair<String, String>>): String =
        base + (if (base.contains('?')) "&" else "?") + Form.encode(params)
}

internal fun esc(s: String?): String = (s ?: "").replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")
