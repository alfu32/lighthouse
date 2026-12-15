package lh.ai

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import lh.model.AiMessage
import lh.model.AiSpec

/**
 * Gemini API, native shapes (`generateContent` / `streamGenerateContent?alt=sse`, v1beta): `contents` of `parts`,
 * `systemInstruction`, `tools[].functionDeclarations`, `toolConfig.functionCallingConfig`, `generationConfig`; answers are
 * `candidates[].content.parts` with `usageMetadata`. The key travels in `x-goog-api-key`.
 */
internal object GeminiAdapter : Adapter {
    override val id = "gemini"

    private fun modelPath(spec: AiSpec) = "models/" + spec.model.removePrefix("models/")

    override fun url(spec: AiSpec): String {
        val base = spec.baseUrl.ifBlank { "https://generativelanguage.googleapis.com" }
        val default = "/v1beta/${modelPath(spec)}:" + if (spec.stream) "streamGenerateContent?alt=sse" else "generateContent"
        return Wire.join(base, spec.path.ifBlank { default })
    }

    override fun headers(spec: AiSpec): List<Pair<String, String>> = buildList {
        if (spec.apiKey.isNotBlank()) add("x-goog-api-key" to spec.apiKey)
        addAll(Wire.userHeaders(spec).filterNot { spec.apiKey.isNotBlank() && it.first.equals("x-goog-api-key", true) })
    }

    private fun parts(m: AiMessage, toolNames: Map<String, String>): JsonArray = buildJsonArray {
        if (m.content.isNotEmpty()) add(buildJsonObject { put("text", m.content) })
        m.parts.forEach { p ->
            add(when (p.type.lowercase()) {
                "text" -> buildJsonObject { put("text", p.text) }
                "image" -> Wire.image(p).let { img ->
                    if (img.url != null) buildJsonObject { putJsonObject("fileData") { put("fileUri", img.url); if (p.mediaType.isNotBlank()) put("mimeType", p.mediaType) } }
                    else buildJsonObject { putJsonObject("inlineData") { put("mimeType", img.mediaType); put("data", img.base64) } }
                }
                "tool_use" -> buildJsonObject { putJsonObject("functionCall") { put("name", p.name); put("args", if (p.input.isBlank()) JsonObject(emptyMap()) else Wire.json(p.input, "tool_use input")) } }
                "tool_result" -> buildJsonObject {
                    putJsonObject("functionResponse") {
                        put("name", p.name.ifBlank { toolNames[p.toolUseId] ?: p.toolUseId })
                        putJsonObject("response") { put(if (p.isError) "error" else "result", p.text) }
                    }
                }
                else -> throw IllegalArgumentException("unknown message part type '${p.type}' (text, image, tool_use, tool_result)")
            })
        }
    }

    override fun initial(spec: AiSpec): MutableList<JsonElement> {
        val toolNames = spec.messages.flatMap { it.parts }.filter { it.type.equals("tool_use", true) }.associate { it.id to it.name }
        return spec.messages.mapTo(ArrayList()) { m ->
            buildJsonObject { put("role", if (m.role.equals("assistant", true) || m.role.equals("model", true)) "model" else "user"); put("parts", parts(m, toolNames)) }
        }
    }

    override fun body(spec: AiSpec, conversation: List<JsonElement>): JsonObject = Wire.withExtra(spec, buildJsonObject {
        put("contents", JsonArray(conversation))
        if (spec.system.isNotEmpty()) putJsonObject("systemInstruction") { putJsonArray("parts") { add(buildJsonObject { put("text", spec.system) }) } }
        val p = spec.params
        if (p.maxTokens != null || p.temperature != null || p.topP != null || p.topK != null || p.stop.isNotEmpty() || p.seed != null || !p.effort.isNullOrBlank())
            putJsonObject("generationConfig") {
                p.maxTokens?.let { put("maxOutputTokens", it) }
                p.temperature?.let { put("temperature", it) }
                p.topP?.let { put("topP", it) }
                p.topK?.let { put("topK", it) }
                if (p.stop.isNotEmpty()) putJsonArray("stopSequences") { p.stop.forEach { add(JsonPrimitive(it)) } }
                p.seed?.let { put("seed", it) }
                p.effort?.takeIf { it.isNotBlank() }?.let { e -> putJsonObject("thinkingConfig") { put("thinkingLevel", e) } }
            }
        if (spec.tools.isNotEmpty()) putJsonArray("tools") {
            add(buildJsonObject {
                putJsonArray("functionDeclarations") {
                    spec.tools.forEach { t -> add(Wire.withExtra(t, buildJsonObject {
                        put("name", t.name); if (t.description.isNotEmpty()) put("description", t.description); put("parametersJsonSchema", Wire.schema(t))
                    })) }
                }
            })
        }
        if (spec.toolChoice.isNotBlank()) putJsonObject("toolConfig") {
            putJsonObject("functionCallingConfig") {
                when (spec.toolChoice.lowercase()) {
                    "auto" -> put("mode", "AUTO"); "none" -> put("mode", "NONE"); "any", "required" -> put("mode", "ANY")
                    else -> { put("mode", "ANY"); putJsonArray("allowedFunctionNames") { add(JsonPrimitive(spec.toolChoice)) } }
                }
            }
        }
    })

    override fun normalize(raw: JsonObject) = Normalizer.gemini(raw)

    private fun contentParts(raw: JsonObject): List<JsonObject> =
        ((raw.arr("candidates")?.firstOrNull() as? JsonObject)?.obj("content")?.arr("parts")).orEmpty().filterIsInstance<JsonObject>()

    override fun appendTurn(conversation: MutableList<JsonElement>, raw: JsonObject, results: List<ToolOutcome>) {
        // The model content goes back unchanged (thought signatures included); all results in ONE user content.
        val modelContent = (raw.arr("candidates")?.firstOrNull() as? JsonObject)?.obj("content")
        conversation += buildJsonObject { put("role", "model"); put("parts", modelContent?.get("parts") ?: JsonArray(emptyList())) }
        val rawCalls = contentParts(raw).mapNotNull { it.obj("functionCall") }
        conversation += buildJsonObject {
            put("role", "user")
            putJsonArray("parts") {
                results.forEachIndexed { i, r ->
                    add(buildJsonObject {
                        putJsonObject("functionResponse") {
                            rawCalls.getOrNull(i)?.str("id")?.let { put("id", it) }
                            put("name", r.call.name)
                            putJsonObject("response") { put(if (r.isError) "error" else "result", r.text) }
                        }
                    })
                }
            }
        }
    }

    override fun assembler(): StreamAssembler = object : StreamAssembler {
        private var responseId: String? = null; private var modelVersion: String? = null
        private var finish: String? = null; private var usage: JsonObject? = null; private var feedback: JsonObject? = null
        private val parts = ArrayList<LinkedHashMap<String, JsonElement>>()
        override var done = false

        override fun feed(type: String, data: String): String? {
            val e = runCatching { aiJson.parseToJsonElement(data) as? JsonObject }.getOrNull() ?: return null
            e.obj("error")?.let { throw AiStreamError("the provider reported an error in the stream: ${it.str("status").orEmpty()} ${it.str("message").orEmpty()}".trim(), e) }
            e.str("responseId")?.let { responseId = it }; e.str("modelVersion")?.let { modelVersion = it }
            e.obj("usageMetadata")?.let { usage = it }
            e.obj("promptFeedback")?.let { feedback = it; if (it.str("blockReason") != null) done = true }
            val cand = e.arr("candidates")?.firstOrNull() as? JsonObject ?: return null
            cand.str("finishReason")?.let { finish = it; done = true }
            var delta: String? = null
            for (p in cand.obj("content")?.arr("parts").orEmpty().filterIsInstance<JsonObject>()) {
                val text = p.str("text")
                val thought = (p["thought"] as? JsonPrimitive)?.content == "true"
                val last = parts.lastOrNull()
                if (text != null && p["functionCall"] == null) {
                    val lastThought = (last?.get("thought") as? JsonPrimitive)?.content == "true"
                    if (last != null && last["text"] != null && lastThought == thought) {
                        last["text"] = JsonPrimitive(last["text"]!!.let { (it as JsonPrimitive).content } + text)
                        p["thoughtSignature"]?.let { last["thoughtSignature"] = it }
                    } else parts += LinkedHashMap(p)
                    if (!thought && text.isNotEmpty()) delta = (delta ?: "") + text
                } else parts += LinkedHashMap(p)
            }
            return delta
        }

        override fun result(): JsonObject = buildJsonObject {
            responseId?.let { put("responseId", it) }; modelVersion?.let { put("modelVersion", it) }
            putJsonArray("candidates") { add(buildJsonObject {
                putJsonObject("content") { put("role", "model"); put("parts", JsonArray(parts.map { JsonObject(it) })) }
                finish?.let { put("finishReason", it) }; put("index", 0)
            }) }
            usage?.let { put("usageMetadata", it) }
            feedback?.let { put("promptFeedback", it) }
        }
    }
}

internal fun Normalizer.gemini(r: JsonObject): AiMessageResult {
    val cand = r.arr("candidates")?.firstOrNull() as? JsonObject
    val parts = cand?.obj("content")?.arr("parts").orEmpty().filterIsInstance<JsonObject>()
    fun thought(p: JsonObject) = (p["thought"] as? JsonPrimitive)?.content == "true"
    val calls = parts.filter { it["functionCall"] is JsonObject }.mapIndexed { i, p ->
        val c = p.obj("functionCall")!!
        val args = c["args"] ?: JsonObject(emptyMap())
        AiToolCall(c.str("id") ?: "call_$i", c.str("name").orEmpty(), args, args.toString())
    }
    val finish = cand?.str("finishReason")
    val block = r.obj("promptFeedback")?.str("blockReason")
    val u = r.obj("usageMetadata")
    val out = u?.long("candidatesTokenCount")?.let { it + (u.long("thoughtsTokenCount") ?: 0) } ?: u?.long("thoughtsTokenCount")
    return AiMessageResult(
        r.str("responseId"), r.str("modelVersion"),
        parts.filter { it.str("text") != null && !thought(it) && it["functionCall"] == null }.joinToString("") { it.str("text").orEmpty() },
        parts.filter { it.str("text") != null && thought(it) }.joinToString("") { it.str("text").orEmpty() },
        calls,
        when {
            block != null -> "content_filter"
            calls.isNotEmpty() && (finish == "STOP" || finish == null) -> "tool_use"
            finish == "STOP" -> "end_turn"
            finish == "MAX_TOKENS" -> "max_tokens"
            finish in setOf("SAFETY", "RECITATION", "BLOCKLIST", "PROHIBITED_CONTENT", "SPII", "IMAGE_SAFETY", "IMAGE_PROHIBITED_CONTENT") -> "content_filter"
            else -> finish
        }, finish ?: block,
        AiUsage(u?.long("promptTokenCount"), out, u?.long("totalTokenCount"), u?.long("cachedContentTokenCount")),
    )
}
