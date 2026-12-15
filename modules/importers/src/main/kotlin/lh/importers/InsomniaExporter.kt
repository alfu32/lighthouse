package lh.importers

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import lh.model.AuthSpec
import lh.model.Body
import lh.model.Environment
import lh.model.KeyValue
import lh.model.Request

/**
 * Insomnia export format v4 (JSON, flat `resources`): one workspace, a base environment holding the collection variables,
 * sub-environments, folders as `request_group` and requests as `request`. Identifiers are sequential (`wrk_1`, `fld_1`, `req_1`)
 * so the output is reproducible. Request-level features Insomnia cannot express (EdgeGrid auth, assertions, protocols other than
 * HTTP) are reported, never silently dropped.
 */
object InsomniaExporter {
    private val pretty = kotlinx.serialization.json.Json { prettyPrint = true; prettyPrintIndent = "  " }

    /** `{{name}}` becomes Insomnia's `{{ _.name }}`; other template syntax is left alone. */
    private fun v(s: String): String = Regex("""\{\{\s*([^{}\s]+)\s*}}""").replace(s) { m ->
        val n = m.groupValues[1]
        if (n.startsWith("_.") || n.startsWith("$") || n.contains(':')) m.value else "{{ _.$n }}"
    }

    fun export(collection: ImportedCollection, environments: List<Environment> = emptyList(), exportDate: String = "1970-01-01T00:00:00.000Z"): Exported {
        val d = Diagnostics()
        val resources = ArrayList<JsonElement>()
        var wrk = 0; var fld = 0; var req = 0; var env = 0
        val wsId = "wrk_${++wrk}"
        val sortKey = java.util.concurrent.atomic.AtomicLong(-1_000_000)
        resources += buildJsonObject {
            put("_id", wsId); put("_type", "workspace"); put("parentId", JsonNull); put("name", collection.name)
            put("description", collection.root.description.orEmpty()); put("scope", "collection")
        }
        val baseEnvId = "env_${++env}"
        resources += buildJsonObject {
            put("_id", baseEnvId); put("_type", "environment"); put("parentId", wsId); put("name", "Base Environment")
            put("data", envData(collection.root.vars)); put("dataPropertyOrder", JsonNull); put("isPrivate", false); put("metaSortKey", 1)
        }
        environments.forEach { e ->
            resources += buildJsonObject {
                put("_id", "env_${++env}"); put("_type", "environment"); put("parentId", baseEnvId); put("name", e.name)
                put("data", envData(e.vars)); put("dataPropertyOrder", JsonNull); put("isPrivate", false); put("metaSortKey", env)
            }
        }
        if (collection.root.headers.isNotEmpty() || collection.root.auth != AuthSpec.Inherit) d.warn(collection.name, "collection-level headers and auth cannot be stored on an Insomnia workspace and were not exported (set them on folders or requests)")

        fun items(list: List<ImportedItem>, parent: String, path: String) {
            for (item in list) when (item) {
                is ImportedFolder -> {
                    val id = "fld_${++fld}"
                    resources += buildJsonObject {
                        put("_id", id); put("_type", "request_group"); put("parentId", parent); put("name", item.name)
                        put("description", item.description.orEmpty()); put("environment", envData(item.vars)); put("environmentPropertyOrder", JsonNull)
                        put("metaSortKey", sortKey.incrementAndGet())
                        if (item.headers.isNotEmpty()) put("headers", pairs(item.headers))
                        if (item.auth != AuthSpec.Inherit) authJson(item.auth, "$path/${item.name}", d)?.let { put("authentication", it) }
                        if (item.scripts.pre != null || item.scripts.post != null) d.warn("$path/${item.name}", "folder scripts have no Insomnia v4 equivalent and were not exported")
                    }
                    items(item.items, id, "$path/${item.name}")
                }
                is ImportedRequest -> resources += request(item.request, "req_${++req}", parent, sortKey.incrementAndGet(), "$path/${item.request.name}", d)
            }
        }
        items(collection.root.items, wsId, collection.name)
        val root = buildJsonObject {
            put("_type", "export"); put("__export_format", 4); put("__export_date", exportDate); put("__export_source", "lighthouse")
            put("resources", JsonArray(resources))
        }
        return Exported(pretty.encodeToString(JsonElement.serializer(), root) + "\n", d.toList())
    }

    private fun envData(vars: List<KeyValue>): JsonObject = JsonObject(vars.filter { it.enabled }.associate { it.key to JsonPrimitive(v(it.value)) })

    private fun pairs(list: List<KeyValue>): JsonArray = buildJsonArray {
        list.forEach { kv -> add(buildJsonObject { put("name", v(kv.key)); put("value", v(kv.value)); if (!kv.enabled) put("disabled", true) }) }
    }

    private fun request(r: Request, id: String, parent: String, sort: Long, where: String, d: Diagnostics): JsonObject {
        val http = r.http
        if (http == null) d.warn(where, "'${r.protocol}' requests have no Insomnia v4 equivalent in this exporter; exported as an empty GET request")
        if (r.assertions.isNotEmpty()) d.warn(where, "assertions are not part of the Insomnia format and were not exported")
        if (r.scripts.pre != null || r.scripts.post != null || r.scripts.tests != null) d.info(where, "scripts are exported as Insomnia pre-request / after-response scripts only in the v5 format; omitted here")
        var url = http?.url.orEmpty()
        // path parameters of the :name form are substituted: Insomnia v4 has no pathParameters
        http?.pathParams?.filter { it.enabled && it.value.isNotEmpty() }?.forEach { url = url.replace(":${it.key}", it.value) }
        val headers = http?.headers.orEmpty()
        return buildJsonObject {
            put("_id", id); put("_type", "request"); put("parentId", parent); put("name", r.name)
            put("description", r.docs.orEmpty()); put("method", http?.method ?: "GET"); put("url", v(url))
            put("body", bodyJson(http?.body ?: Body.None, where, d))
            put("parameters", pairs(http?.query.orEmpty())); put("headers", pairs(headers))
            put("authentication", authJson(r.auth, where, d) ?: JsonObject(emptyMap()))
            put("metaSortKey", sort)
            http?.options?.followRedirects?.let { put("settingFollowRedirects", if (it) "on" else "off") }
        }
    }

    private fun bodyJson(b: Body, where: String, d: Diagnostics): JsonObject = when (b) {
        Body.None -> JsonObject(emptyMap())
        is Body.Text -> buildJsonObject { put("mimeType", b.contentType); put("text", v(b.content)) }
        is Body.Form -> buildJsonObject { put("mimeType", URLENCODED); put("params", pairs(b.fields)) }
        is Body.Multipart -> buildJsonObject {
            put("mimeType", MULTIPART)
            put("params", buildJsonArray { b.parts.forEach { p -> add(buildJsonObject {
                put("name", v(p.name))
                if (p.filePath != null) { put("type", "file"); put("fileName", p.filePath); put("value", "") } else put("value", v(p.value.orEmpty()))
                if (!p.enabled) put("disabled", true)
            }) } })
        }
        is Body.File -> buildJsonObject { put("mimeType", "application/octet-stream"); put("fileName", b.path) }
    }

    private fun authJson(a: AuthSpec, where: String, d: Diagnostics): JsonObject? = when (a) {
        AuthSpec.Inherit -> null
        AuthSpec.NoAuth -> buildJsonObject { put("type", "none") }
        is AuthSpec.Basic -> buildJsonObject { put("type", "basic"); put("username", v(a.username)); put("password", v(a.password)); put("disabled", false) }
        is AuthSpec.Bearer -> buildJsonObject { put("type", "bearer"); put("token", v(a.token)); put("prefix", ""); put("disabled", false) }
        is AuthSpec.ApiKey -> if (a.location.equals("cookie", true)) { d.warn(where, "API key in a cookie has no Insomnia equivalent; exported without auth"); null }
            else buildJsonObject { put("type", "apikey"); put("key", v(a.name)); put("value", v(a.value)); put("addTo", if (a.location.equals("query", true)) "queryParams" else "header"); put("disabled", false) }
        is AuthSpec.OAuth2 -> buildJsonObject {
            put("type", "oauth2")
            val back = mapOf("grant_type" to "grantType", "access_token_url" to "accessTokenUrl", "token_url" to "accessTokenUrl", "authorization_url" to "authorizationUrl",
                "client_id" to "clientId", "client_secret" to "clientSecret", "redirect_uri" to "redirectUrl", "access_token" to "accessToken", "pkce" to "usePkce",
                "refresh_token_url" to "refreshTokenUrl", "credentials_placement" to "credentialsPlacement")
            a.config.forEach { (k, value) -> put(back[k] ?: k, v(value)) }
        }
        else -> AuthMapping.toInsomnia(a, where, d)
    }
}
