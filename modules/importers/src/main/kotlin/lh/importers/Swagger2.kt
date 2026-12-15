package lh.importers

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Swagger / OpenAPI 2.0 to the OpenAPI 3 shape that the OpenAPI reader understands: host/basePath/schemes become `servers`,
 * `definitions` become `components.schemas`, body and formData parameters become `requestBody`, responses get `content`,
 * `securityDefinitions` become `components.securitySchemes`. Local `$ref`s are rewritten; parameter and response refs are inlined.
 */
internal object Swagger2 {
    private val methods = listOf("get", "put", "post", "delete", "options", "head", "patch")
    private val schemaKeys = listOf("type", "format", "items", "enum", "default", "minimum", "maximum", "minLength", "maxLength", "pattern", "minItems", "maxItems", "exclusiveMinimum", "exclusiveMaximum", "multipleOf", "uniqueItems")

    fun toOpenApi3(root: JsonObject, d: Diagnostics, source: String): JsonObject {
        val out = LinkedHashMap<String, JsonElement>()
        out["openapi"] = JsonPrimitive("3.0.3")
        root["info"]?.let { out["info"] = it }
        // servers
        val host = root["host"].str().orEmpty(); val basePath = root["basePath"].str().orEmpty().trimEnd('/')
        val schemes = root["schemes"].arr()?.mapNotNull { it.str() }.orEmpty().ifEmpty { listOf("https") }
        if (host.isNotEmpty()) out["servers"] = JsonArray(schemes.map { JsonObject(mapOf("url" to JsonPrimitive("$it://$host$basePath"))) })
        else if (basePath.isNotEmpty()) out["servers"] = JsonArray(listOf(JsonObject(mapOf("url" to JsonPrimitive(basePath)))))
        root["tags"]?.let { out["tags"] = it }
        root["security"]?.let { out["security"] = it }
        val consumes = root["consumes"].arr()?.mapNotNull { it.str() }.orEmpty()
        val produces = root["produces"].arr()?.mapNotNull { it.str() }.orEmpty()

        fun localRef(ref: String): JsonElement? {
            if (!ref.startsWith("#/")) return null
            var cur: JsonElement? = root
            for (seg in ref.removePrefix("#/").split('/')) {
                val key = seg.replace("~1", "/").replace("~0", "~")
                cur = when (cur) { is JsonObject -> cur[key]; is JsonArray -> key.toIntOrNull()?.let { cur.getOrNull(it) }; else -> null }
            }
            return cur
        }
        fun inlined(el: JsonElement?, depth: Int = 0): JsonObject? {
            val o = el.obj() ?: return null
            val ref = o["\$ref"].str() ?: return o
            if (depth > 16) return null
            // only parameter/response refs are inlined; schema refs stay refs
            if (ref.startsWith("#/parameters/") || ref.startsWith("#/responses/") || ref.startsWith("#/x-lh-external/")) return inlined(localRef(ref), depth + 1) ?: o
            return o
        }

        fun schemaRefs(el: JsonElement): JsonElement = when (el) {
            is JsonObject -> JsonObject(el.mapValues { (k, v) ->
                if (k == "\$ref" && v.str()?.startsWith("#/definitions/") == true) JsonPrimitive("#/components/schemas/" + v.str()!!.removePrefix("#/definitions/"))
                else if (k == "x-nullable") v else schemaRefs(v)
            }.let { m -> if (el["x-nullable"].bool() == true) m + ("nullable" to JsonPrimitive(true)) else m })
            is JsonArray -> JsonArray(el.map(::schemaRefs))
            else -> el
        }

        fun paramSchema(p: JsonObject): JsonObject {
            val s = LinkedHashMap<String, JsonElement>()
            for (k in schemaKeys) p[k]?.let { s[k] = schemaRefs(it) }
            return JsonObject(s)
        }

        fun parameter(p: JsonObject): JsonObject {
            val o = LinkedHashMap<String, JsonElement>()
            for (k in listOf("name", "in", "description", "required")) p[k]?.let { o[k] = it }
            o["schema"] = paramSchema(p)
            (p["x-example"] ?: p["example"])?.let { o["example"] = it }
            return JsonObject(o)
        }

        fun responses(r: JsonObject?, opProduces: List<String>): JsonElement? {
            r ?: return null
            val out2 = LinkedHashMap<String, JsonElement>()
            for ((code, rEl) in r) {
                val resp = inlined(rEl) ?: continue
                val o = LinkedHashMap<String, JsonElement>()
                resp["description"]?.let { o["description"] = it }
                val schema = resp["schema"]?.let(::schemaRefs)
                val examples = resp["examples"].obj()
                val types = (examples?.keys?.toList().orEmpty() + opProduces).distinct().ifEmpty { if (schema != null) listOf("application/json") else emptyList() }
                if (types.isNotEmpty()) o["content"] = JsonObject(types.associateWith { t ->
                    JsonObject(buildMap {
                        schema?.let { put("schema", it) }
                        examples?.get(t)?.let { put("example", it) }
                    })
                })
                resp["headers"].obj()?.let { hs -> o["headers"] = JsonObject(hs.mapValues { (_, h) -> h.obj()?.let { ho -> JsonObject(mapOf("schema" to paramSchema(ho)) + (ho["description"]?.let { mapOf("description" to it) } ?: emptyMap())) } ?: h }) }
                out2[code] = JsonObject(o)
            }
            return JsonObject(out2)
        }

        fun operation(pathParams: List<JsonObject>, op: JsonObject, where: String): JsonObject {
            val o = LinkedHashMap<String, JsonElement>()
            for ((k, v) in op) if (k !in setOf("parameters", "consumes", "produces", "responses", "schemes")) o[k] = v
            val params = (pathParams + op["parameters"].arr().orEmpty().mapNotNull { inlined(it) })
                .associateBy { "${it["in"].str()}:${it["name"].str()}" }.values.toList() // operation parameters override path-level ones
            val opConsumes = op["consumes"].arr()?.mapNotNull { it.str() }?.ifEmpty { null } ?: consumes
            val opProduces = op["produces"].arr()?.mapNotNull { it.str() }?.ifEmpty { null } ?: produces
            val plain = ArrayList<JsonElement>()
            var body: JsonObject? = null
            val form = params.filter { it["in"].str() == "formData" }
            for (p in params) when (p["in"].str()) {
                "body" -> body = p
                "formData" -> {}
                else -> plain += parameter(p)
            }
            if (plain.isNotEmpty()) o["parameters"] = JsonArray(plain)
            if (body != null) {
                val types = opConsumes.ifEmpty { listOf("application/json") }
                o["requestBody"] = JsonObject(buildMap {
                    put("required", JsonPrimitive(body["required"].bool() == true))
                    body["description"]?.let { put("description", it) }
                    put("content", JsonObject(types.associateWith { JsonObject(buildMap {
                        body["schema"]?.let { put("schema", schemaRefs(it)) }
                        body["x-example"]?.let { put("example", it) }
                    }) }))
                })
            } else if (form.isNotEmpty()) {
                val hasFile = form.any { it["type"].str() == "file" }
                val type = if (hasFile || opConsumes.any { it.startsWith("multipart/") } && opConsumes.none { it == "application/x-www-form-urlencoded" }) "multipart/form-data" else "application/x-www-form-urlencoded"
                val props = LinkedHashMap<String, JsonElement>()
                form.forEach { p ->
                    val s = LinkedHashMap(paramSchema(p))
                    if (p["type"].str() == "file") { s["type"] = JsonPrimitive("string"); s["format"] = JsonPrimitive("binary") }
                    (p["x-example"] ?: p["example"] ?: p["default"])?.let { s["example"] = it }
                    props[p["name"].str().orEmpty()] = JsonObject(s)
                }
                o["requestBody"] = JsonObject(mapOf("content" to JsonObject(mapOf(type to JsonObject(mapOf("schema" to JsonObject(mapOf("type" to JsonPrimitive("object"), "properties" to JsonObject(props)))))))))
            }
            responses(op["responses"].obj(), opProduces)?.let { o["responses"] = it }
            if (op["schemes"] != null) d.info(where, "per-operation 'schemes' are ignored; the first server is used")
            return JsonObject(o)
        }

        val paths = LinkedHashMap<String, JsonElement>()
        root["paths"].obj()?.forEach { (path, piEl) ->
            val pi = inlined(piEl) ?: return@forEach
            val item = LinkedHashMap<String, JsonElement>()
            val shared = pi["parameters"].arr().orEmpty().mapNotNull { inlined(it) }
            for (m in methods) pi[m].obj()?.let { item[m] = operation(shared, it, "${m.uppercase()} $path") }
            pi["summary"]?.let { item["summary"] = it }
            paths[path] = JsonObject(item)
        }
        out["paths"] = JsonObject(paths)

        val components = LinkedHashMap<String, JsonElement>()
        root["definitions"].obj()?.let { defs -> components["schemas"] = JsonObject(defs.mapValues { (_, v) -> schemaRefs(v) }) }
        root["securityDefinitions"].obj()?.let { defs ->
            components["securitySchemes"] = JsonObject(defs.mapValues { (name, v) ->
                val s = v.obj() ?: return@mapValues v
                when (s["type"].str()) {
                    "basic" -> JsonObject(mapOf("type" to JsonPrimitive("http"), "scheme" to JsonPrimitive("basic")))
                    "apiKey" -> s
                    "oauth2" -> {
                        val flow = LinkedHashMap<String, JsonElement>()
                        s["authorizationUrl"]?.let { flow["authorizationUrl"] = it }
                        s["tokenUrl"]?.let { flow["tokenUrl"] = it }
                        flow["scopes"] = s["scopes"] ?: JsonObject(emptyMap())
                        val key = when (s["flow"].str()) { "implicit" -> "implicit"; "password" -> "password"; "application" -> "clientCredentials"; else -> "authorizationCode" }
                        JsonObject(mapOf("type" to JsonPrimitive("oauth2"), "flows" to JsonObject(mapOf(key to JsonObject(flow)))))
                    }
                    else -> { d.warn(source, "security definition '$name' has unknown type '${s["type"].str()}'"); s }
                }
            })
        }
        if (components.isNotEmpty()) out["components"] = JsonObject(components)
        root["x-lh-external"]?.let { out["x-lh-external"] = it }
        d.info(source, "Swagger 2.0 document converted to OpenAPI 3 before import")
        return JsonObject(out)
    }
}
