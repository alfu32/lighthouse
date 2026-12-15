package lh.mcp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

class McpTool(val name: String, val title: String?, val description: String?, val inputSchema: JsonObject, val outputSchema: JsonObject?, val raw: JsonObject)
class McpResource(val uri: String, val name: String, val description: String?, val mimeType: String?, val raw: JsonObject)
class McpResourceTemplate(val uriTemplate: String, val name: String, val description: String?, val mimeType: String?, val raw: JsonObject)
class McpPromptArgument(val name: String, val description: String?, val required: Boolean)
class McpPrompt(val name: String, val description: String?, val arguments: List<McpPromptArgument>, val raw: JsonObject)

/**
 * What a connected server offers, for the desktop browser and for argument validation: all pages of the list
 * operations, sample arguments built from a tool's JSON Schema, and validation of arguments against it.
 */
class McpSchemaService(private val session: McpSession, private val maxPages: Int = 50) {
    private fun str(o: JsonObject, k: String): String? = (o[k] as? JsonPrimitive)?.contentOrNull

    /** Follows `nextCursor` until the server stops paging (or [maxPages]). */
    fun listAll(method: String, key: String): List<JsonObject> {
        val out = ArrayList<JsonObject>()
        var cursor: String? = null
        repeat(maxPages) {
            val r = session.request(method, cursor?.let { c -> buildJsonObject { put("cursor", c) } }) as? JsonObject ?: return out
            (r[key] as? JsonArray)?.forEach { if (it is JsonObject) out += it }
            cursor = str(r, "nextCursor")?.takeIf { it.isNotEmpty() } ?: return out
        }
        return out
    }

    fun supports(capability: String): Boolean = session.server?.capabilities?.containsKey(capability) == true

    fun tools(): List<McpTool> = listAll("tools/list", "tools").mapNotNull { t ->
        McpTool(str(t, "name") ?: return@mapNotNull null, str(t, "title"), str(t, "description"),
            t["inputSchema"] as? JsonObject ?: JsonObject(emptyMap()), t["outputSchema"] as? JsonObject, t)
    }

    fun resources(): List<McpResource> = listAll("resources/list", "resources").mapNotNull { r ->
        McpResource(str(r, "uri") ?: return@mapNotNull null, str(r, "name").orEmpty(), str(r, "description"), str(r, "mimeType"), r)
    }

    fun resourceTemplates(): List<McpResourceTemplate> = listAll("resources/templates/list", "resourceTemplates").mapNotNull { r ->
        McpResourceTemplate(str(r, "uriTemplate") ?: return@mapNotNull null, str(r, "name").orEmpty(), str(r, "description"), str(r, "mimeType"), r)
    }

    fun prompts(): List<McpPrompt> = listAll("prompts/list", "prompts").mapNotNull { p ->
        McpPrompt(str(p, "name") ?: return@mapNotNull null, str(p, "description"),
            (p["arguments"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().mapNotNull { a ->
                McpPromptArgument(str(a, "name") ?: return@mapNotNull null, str(a, "description"), (a["required"] as? JsonPrimitive)?.booleanOrNull == true)
            }, p)
    }

    companion object {
        /** Arguments that satisfy [tool]'s input schema: required properties, plus optional ones when [includeOptional]. */
        fun sampleArguments(tool: McpTool, includeOptional: Boolean = false): JsonElement = JsonSchemaLite.sample(tool.inputSchema, includeOptional)

        /** Violations of [arguments] against [tool]'s input schema (`path: message`); empty = valid. */
        fun validate(tool: McpTool, arguments: JsonElement): List<String> = JsonSchemaLite.validate(tool.inputSchema, arguments)

        /** `{name: ""}` for every prompt argument (required ones only unless [includeOptional]). */
        fun samplePromptArguments(prompt: McpPrompt, includeOptional: Boolean = true): JsonObject =
            buildJsonObject { prompt.arguments.filter { includeOptional || it.required }.forEach { put(it.name, "") } }
    }
}
