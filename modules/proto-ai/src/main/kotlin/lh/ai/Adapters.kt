package lh.ai

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import lh.model.AiMessage
import lh.model.AiPart
import lh.model.AiSpec
import lh.model.AiTool
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64

internal class ToolOutcome(val call: AiToolCall, val text: String, val isError: Boolean = false)

/** Reassembles a streamed answer into the provider's non-streaming response shape. */
internal interface StreamAssembler {
    /** Feeds one SSE event; returns the text delta it carried (or null). @throws AiStreamError on an error event. */
    fun feed(type: String, data: String): String?
    /** True once the provider signalled the end of the message. */
    val done: Boolean
    fun result(): JsonObject
}

internal class AiStreamError(message: String, val body: JsonObject?) : java.io.IOException(message)

/** One provider's wire format. Conversation state is a list of provider-shaped message/input items. */
internal interface Adapter {
    val id: String
    fun url(spec: AiSpec): String
    fun headers(spec: AiSpec): List<Pair<String, String>>
    fun warnings(spec: AiSpec): List<String> = emptyList()
    fun initial(spec: AiSpec): MutableList<JsonElement>
    fun body(spec: AiSpec, conversation: List<JsonElement>): JsonObject
    fun normalize(raw: JsonObject): AiMessageResult
    fun assembler(): StreamAssembler
    /** Appends the model's turn (unchanged, as the providers require) and the tool results to the conversation. */
    fun appendTurn(conversation: MutableList<JsonElement>, raw: JsonObject, results: List<ToolOutcome>)

    companion object {
        fun of(provider: String): Adapter = when (provider.lowercase().trim()) {
            "anthropic", "claude", "" -> AnthropicAdapter
            "openai", "openai-chat", "openai-compatible", "ollama", "vllm", "lmstudio" -> OpenAiChatAdapter
            "openai-responses", "responses" -> OpenAiResponsesAdapter
            "gemini", "google", "gemini-native" -> GeminiAdapter
            "raw" -> RawAdapter
            else -> throw IllegalArgumentException("unknown ai.provider '$provider' (anthropic, openai, openai-responses, gemini, raw)")
        }
    }
}

internal object Wire {
    fun join(base: String, path: String): String = if (path.isEmpty()) base else base.trimEnd('/') + "/" + path.trimStart('/')
    fun has(spec: AiSpec, name: String) = spec.headers.any { it.enabled && it.key.equals(name, true) }
    /** The user's (and inherited) headers. With an `apiKey`, that key is THE credential: other credential headers are dropped. */
    fun userHeaders(spec: AiSpec) = spec.headers.filter { it.enabled && it.key.isNotBlank() }
        .filterNot { spec.apiKey.isNotBlank() && (it.key.equals("authorization", true) || it.key.equals("x-api-key", true)) }.map { it.key to it.value }
    fun json(text: String, what: String): JsonElement = try { aiJson.parseToJsonElement(text) }
    catch (e: Exception) { throw IllegalArgumentException("$what is not valid JSON: ${e.message?.lineSequence()?.firstOrNull()}") }
    fun jsonObject(text: String, what: String): JsonObject = json(text, what) as? JsonObject ?: throw IllegalArgumentException("$what must be a JSON object")
    fun schema(t: AiTool): JsonElement = if (t.schema.isBlank()) buildJsonObject { put("type", "object"); putJsonObject("properties") {} } else json(t.schema, "schema of tool '${t.name}'")

    /** Generated fields, then `extraBody` on top. */
    fun withExtra(spec: AiSpec, base: JsonObject): JsonObject =
        if (spec.extraBody.isBlank()) base else JsonObject(base + jsonObject(spec.extraBody, "ai.extraBody"))
    fun withExtra(tool: AiTool, base: JsonObject): JsonObject = if (tool.extra.isBlank()) base else JsonObject(base + jsonObject(tool.extra, "extra of tool '${tool.name}'"))

    class Image(val url: String?, val mediaType: String, val base64: String) {
        val dataUrl: String get() = url ?: "data:$mediaType;base64,$base64"
    }

    fun image(p: AiPart): Image {
        if (p.url.isNotBlank()) return Image(p.url, p.mediaType, "")
        val type = p.mediaType.ifBlank {
            when (p.file.substringAfterLast('.', "").lowercase()) { "jpg", "jpeg" -> "image/jpeg"; "gif" -> "image/gif"; "webp" -> "image/webp"; else -> "image/png" }
        }
        if (p.data.isNotBlank()) return Image(null, type, p.data.filterNot { it.isWhitespace() })
        if (p.file.isBlank()) throw IllegalArgumentException("an image part needs url, data or file")
        val f = Path.of(p.file)
        if (!Files.isRegularFile(f)) throw IllegalArgumentException("image file not found: ${p.file}")
        return Image(null, type, Base64.getEncoder().encodeToString(Files.readAllBytes(f)))
    }
}

/** Anthropic Messages API (`POST /v1/messages`), shapes per the Claude API reference for `anthropic-version: 2026-10-21`. */
internal object AnthropicAdapter : Adapter {
    const val DEFAULT_VERSION = "2026-10-21"
    override val id = "anthropic"

    override fun url(spec: AiSpec): String {
        val base = spec.baseUrl.ifBlank { "https://api.anthropic.com" }
        return Wire.join(base, spec.path.ifBlank { if (base.trimEnd('/').endsWith("/v1")) "/messages" else "/v1/messages" })
    }

    override fun headers(spec: AiSpec): List<Pair<String, String>> = buildList {
        if (spec.apiKey.isNotBlank()) add("x-api-key" to spec.apiKey)
        if (!Wire.has(spec, "anthropic-version")) add("anthropic-version" to spec.apiVersion.ifBlank { DEFAULT_VERSION })
        addAll(Wire.userHeaders(spec))
    }

    override fun warnings(spec: AiSpec): List<String> = buildList {
        val p = spec.params
        val version = spec.headers.firstOrNull { it.enabled && it.key.equals("anthropic-version", true) }?.value ?: spec.apiVersion.ifBlank { DEFAULT_VERSION }
        if ((p.temperature != null || p.topP != null || p.topK != null) && version >= "2026-10-21")
            add("anthropic-version $version rejects temperature, top_p and top_k (HTTP 400); they are sent as configured")
    }

    private fun content(m: AiMessage): JsonElement {
        if (m.parts.isEmpty()) return JsonPrimitive(m.content)
        return buildJsonArray {
            if (m.content.isNotEmpty()) add(buildJsonObject { put("type", "text"); put("text", m.content) })
            m.parts.forEach { p ->
                add(when (p.type.lowercase()) {
                    "text" -> buildJsonObject { put("type", "text"); put("text", p.text) }
                    "image" -> Wire.image(p).let { img -> buildJsonObject {
                        put("type", "image")
                        putJsonObject("source") { if (img.url != null) { put("type", "url"); put("url", img.url) } else { put("type", "base64"); put("media_type", img.mediaType); put("data", img.base64) } }
                    } }
                    "tool_use" -> buildJsonObject { put("type", "tool_use"); put("id", p.id); put("name", p.name); put("input", if (p.input.isBlank()) JsonObject(emptyMap()) else Wire.json(p.input, "tool_use input")) }
                    "tool_result" -> buildJsonObject { put("type", "tool_result"); put("tool_use_id", p.toolUseId); put("content", p.text); if (p.isError) put("is_error", true) }
                    else -> throw IllegalArgumentException("unknown message part type '${p.type}' (text, image, tool_use, tool_result)")
                })
            }
        }
    }

    override fun initial(spec: AiSpec): MutableList<JsonElement> =
        spec.messages.mapTo(ArrayList()) { m -> buildJsonObject { put("role", m.role); put("content", content(m)) } }

    override fun body(spec: AiSpec, conversation: List<JsonElement>): JsonObject = Wire.withExtra(spec, buildJsonObject {
        put("model", spec.model)
        // max_tokens is required by the API; streaming allows the larger default without hitting HTTP timeouts.
        put("max_tokens", spec.params.maxTokens ?: if (spec.stream) 64_000 else 16_000)
        if (spec.system.isNotEmpty()) put("system", spec.system)
        put("messages", JsonArray(conversation))
        spec.params.temperature?.let { put("temperature", it) }
        spec.params.topP?.let { put("top_p", it) }
        spec.params.topK?.let { put("top_k", it) }
        if (spec.params.stop.isNotEmpty()) putJsonArray("stop_sequences") { spec.params.stop.forEach { add(JsonPrimitive(it)) } }
        spec.params.effort?.takeIf { it.isNotBlank() }?.let { e -> putJsonObject("output_config") { put("effort", e) } }
        if (spec.tools.isNotEmpty()) putJsonArray("tools") {
            spec.tools.forEach { t -> add(Wire.withExtra(t, buildJsonObject {
                put("name", t.name); if (t.description.isNotEmpty()) put("description", t.description); put("input_schema", Wire.schema(t)); t.strict?.let { put("strict", it) }
            })) }
        }
        if (spec.toolChoice.isNotBlank()) putJsonObject("tool_choice") {
            when (spec.toolChoice.lowercase()) { "auto" -> put("type", "auto"); "none" -> put("type", "none"); "any", "required" -> put("type", "any"); else -> { put("type", "tool"); put("name", spec.toolChoice) } }
        }
        if (spec.stream) put("stream", true)
    })

    override fun normalize(raw: JsonObject) = Normalizer.anthropic(raw)

    override fun appendTurn(conversation: MutableList<JsonElement>, raw: JsonObject, results: List<ToolOutcome>) {
        // The assistant content goes back unchanged (thinking blocks and their signatures included); all results in ONE user message.
        conversation += buildJsonObject { put("role", "assistant"); put("content", raw["content"] ?: JsonArray(emptyList())) }
        conversation += buildJsonObject {
            put("role", "user")
            putJsonArray("content") { results.forEach { r -> add(buildJsonObject { put("type", "tool_result"); put("tool_use_id", r.call.id); put("content", r.text); if (r.isError) put("is_error", true) }) } }
        }
    }

    override fun assembler(): StreamAssembler = object : StreamAssembler {
        private var message = LinkedHashMap<String, JsonElement>()
        private val blocks = java.util.TreeMap<Int, LinkedHashMap<String, JsonElement>>()
        private val partial = HashMap<Int, StringBuilder>()
        private var usage = LinkedHashMap<String, JsonElement>()
        override var done = false

        private fun append(b: MutableMap<String, JsonElement>, key: String, more: String) { b[key] = JsonPrimitive(((b[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content.orEmpty()) + more) }

        override fun feed(type: String, data: String): String? {
            val e = runCatching { aiJson.parseToJsonElement(data) as? JsonObject }.getOrNull() ?: return null
            when (e.str("type") ?: type) {
                "message_start" -> e.obj("message")?.let { m -> message = LinkedHashMap(m); m.obj("usage")?.let { usage.putAll(it) } }
                "content_block_start" -> {
                    val i = e.long("index")?.toInt() ?: return null
                    blocks[i] = LinkedHashMap(e.obj("content_block") ?: JsonObject(emptyMap()))
                }
                "content_block_delta" -> {
                    val i = e.long("index")?.toInt() ?: return null
                    val b = blocks.getOrPut(i) { LinkedHashMap() }
                    val d = e.obj("delta") ?: return null
                    when (d.str("type")) {
                        "text_delta" -> { val t = d.str("text").orEmpty(); append(b, "text", t); return t }
                        "input_json_delta" -> partial.getOrPut(i) { StringBuilder() }.append(d.str("partial_json").orEmpty())
                        "thinking_delta" -> append(b, "thinking", d.str("thinking").orEmpty())
                        "signature_delta" -> b["signature"] = JsonPrimitive(d.str("signature").orEmpty())
                        "citations_delta" -> d["citation"]?.let { c -> b["citations"] = JsonArray((b["citations"] as? JsonArray).orEmpty() + c) }
                    }
                }
                "content_block_stop" -> {
                    val i = e.long("index")?.toInt() ?: return null
                    partial.remove(i)?.let { p -> blocks[i]?.let { b -> b["input"] = parseArgs(p.toString()) ?: buildJsonObject { put("_invalid_json", p.toString()) } } }
                }
                "message_delta" -> {
                    e.obj("delta")?.let { message.putAll(it) }
                    e.obj("usage")?.let { usage.putAll(it) }
                }
                "message_stop" -> done = true
                "error" -> throw AiStreamError("the provider reported an error in the stream: ${e.obj("error")?.str("type").orEmpty()} ${e.obj("error")?.str("message").orEmpty()}".trim(), e)
            }
            return null
        }

        override fun result(): JsonObject {
            partial.forEach { (i, p) -> blocks[i]?.let { b -> b["input"] = parseArgs(p.toString()) ?: buildJsonObject { put("_invalid_json", p.toString()) } } }
            message["content"] = JsonArray(blocks.values.map { JsonObject(it) })
            message["usage"] = JsonObject(usage)
            return JsonObject(message)
        }
    }
}

/** OpenAI Chat Completions and the many servers that copy it (Ollama, vLLM, LM Studio, llama.cpp...). */
internal object OpenAiChatAdapter : Adapter {
    override val id = "openai"
    private fun base(spec: AiSpec) = spec.baseUrl.ifBlank { "https://api.openai.com/v1" }
    override fun url(spec: AiSpec): String = Wire.join(base(spec), spec.path.ifBlank { "/chat/completions" })

    override fun headers(spec: AiSpec): List<Pair<String, String>> = buildList {
        if (spec.apiKey.isNotBlank()) add("Authorization" to "Bearer ${spec.apiKey}")
        addAll(Wire.userHeaders(spec))
    }

    override fun initial(spec: AiSpec): MutableList<JsonElement> {
        val out = ArrayList<JsonElement>()
        if (spec.system.isNotEmpty()) out += buildJsonObject { put("role", "system"); put("content", spec.system) }
        for (m in spec.messages) {
            val calls = m.parts.filter { it.type.equals("tool_use", true) }
            val results = m.parts.filter { it.type.equals("tool_result", true) }
            val rest = m.parts.filter { it.type.lowercase() in setOf("text", "image") }
            m.parts.firstOrNull { it.type.lowercase() !in setOf("text", "image", "tool_use", "tool_result") }?.let { throw IllegalArgumentException("unknown message part type '${it.type}' (text, image, tool_use, tool_result)") }
            if (m.content.isNotEmpty() || rest.isNotEmpty() || calls.isNotEmpty() || results.isEmpty()) out += buildJsonObject {
                put("role", m.role)
                if (rest.isEmpty()) put("content", if (m.content.isEmpty() && calls.isNotEmpty()) JsonNull else JsonPrimitive(m.content))
                else putJsonArray("content") {
                    if (m.content.isNotEmpty()) add(buildJsonObject { put("type", "text"); put("text", m.content) })
                    rest.forEach { p ->
                        add(if (p.type.equals("text", true)) buildJsonObject { put("type", "text"); put("text", p.text) }
                        else buildJsonObject { put("type", "image_url"); putJsonObject("image_url") { put("url", Wire.image(p).dataUrl) } })
                    }
                }
                if (calls.isNotEmpty()) putJsonArray("tool_calls") {
                    calls.forEach { c -> add(buildJsonObject { put("id", c.id); put("type", "function"); putJsonObject("function") { put("name", c.name); put("arguments", c.input.ifBlank { "{}" }) } }) }
                }
            }
            results.forEach { r -> out += buildJsonObject { put("role", "tool"); put("tool_call_id", r.toolUseId); put("content", r.text) } }
        }
        return out
    }

    override fun body(spec: AiSpec, conversation: List<JsonElement>): JsonObject = Wire.withExtra(spec, buildJsonObject {
        put("model", spec.model)
        put("messages", JsonArray(conversation))
        // api.openai.com wants max_completion_tokens on current models; most compatible servers only know max_tokens.
        spec.params.maxTokens?.let { put(if (base(spec).contains("api.openai.com")) "max_completion_tokens" else "max_tokens", it) }
        spec.params.temperature?.let { put("temperature", it) }
        spec.params.topP?.let { put("top_p", it) }
        spec.params.topK?.let { put("top_k", it) }
        if (spec.params.stop.isNotEmpty()) putJsonArray("stop") { spec.params.stop.forEach { add(JsonPrimitive(it)) } }
        spec.params.seed?.let { put("seed", it) }
        spec.params.effort?.takeIf { it.isNotBlank() }?.let { put("reasoning_effort", it) }
        if (spec.tools.isNotEmpty()) putJsonArray("tools") {
            spec.tools.forEach { t -> add(buildJsonObject {
                put("type", "function")
                put("function", Wire.withExtra(t, buildJsonObject { put("name", t.name); if (t.description.isNotEmpty()) put("description", t.description); put("parameters", Wire.schema(t)); t.strict?.let { put("strict", it) } }))
            }) }
        }
        if (spec.toolChoice.isNotBlank()) when (spec.toolChoice.lowercase()) {
            "auto", "none", "required" -> put("tool_choice", spec.toolChoice.lowercase())
            "any" -> put("tool_choice", "required")
            else -> putJsonObject("tool_choice") { put("type", "function"); putJsonObject("function") { put("name", spec.toolChoice) } }
        }
        if (spec.stream) { put("stream", true); putJsonObject("stream_options") { put("include_usage", true) } }
    })

    override fun normalize(raw: JsonObject) = Normalizer.openAiChat(raw)

    override fun appendTurn(conversation: MutableList<JsonElement>, raw: JsonObject, results: List<ToolOutcome>) {
        conversation += ((raw.arr("choices")?.firstOrNull() as? JsonObject)?.obj("message") ?: buildJsonObject { put("role", "assistant"); put("content", JsonNull) })
        results.forEach { r -> conversation += buildJsonObject { put("role", "tool"); put("tool_call_id", r.call.id); put("content", r.text) } }
    }

    override fun assembler(): StreamAssembler = object : StreamAssembler {
        private var id: String? = null; private var model: String? = null; private var finish: String? = null
        private val text = StringBuilder(); private val reasoning = StringBuilder()
        private var usage: JsonObject? = null
        private val calls = java.util.TreeMap<Int, ChatCall>()
        override var done = false

        override fun feed(type: String, data: String): String? {
            if (data.trim() == "[DONE]") { done = true; return null }
            val e = runCatching { aiJson.parseToJsonElement(data) as? JsonObject }.getOrNull() ?: return null
            e.obj("error")?.let { throw AiStreamError("the provider reported an error in the stream: ${it.str("message") ?: it.toString()}", e) }
            e.str("id")?.let { id = it }; e.str("model")?.let { model = it }
            e.obj("usage")?.let { usage = it }
            val choice = e.arr("choices")?.firstOrNull() as? JsonObject ?: return null
            choice.str("finish_reason")?.let { finish = it }
            val d = choice.obj("delta") ?: return null
            (d.str("reasoning_content") ?: d.str("reasoning"))?.let { reasoning.append(it) }
            d.arr("tool_calls")?.filterIsInstance<JsonObject>()?.forEachIndexed { n, c ->
                val call = calls.getOrPut(c.long("index")?.toInt() ?: n) { ChatCall() }
                c.str("id")?.let { call.id = it }
                c.obj("function")?.let { f -> f.str("name")?.let { call.name += it }; f.str("arguments")?.let { call.args.append(it) } }
            }
            return d.str("content")?.takeIf { it.isNotEmpty() }?.also { text.append(it) }
        }

        override fun result(): JsonObject = buildJsonObject {
            put("id", id); put("object", "chat.completion"); put("model", model)
            putJsonArray("choices") { add(buildJsonObject {
                put("index", 0)
                putJsonObject("message") {
                    put("role", "assistant")
                    put("content", if (text.isEmpty() && calls.isNotEmpty()) JsonNull else JsonPrimitive(text.toString()))
                    if (reasoning.isNotEmpty()) put("reasoning_content", reasoning.toString())
                    if (calls.isNotEmpty()) putJsonArray("tool_calls") {
                        calls.values.forEach { c -> add(buildJsonObject { put("id", c.id); put("type", "function"); putJsonObject("function") { put("name", c.name); put("arguments", c.args.toString()) } }) }
                    }
                }
                put("finish_reason", finish)
            }) }
            usage?.let { put("usage", it) }
        }
    }
}

/** OpenAI Responses-style endpoint (`POST /responses`): `instructions` + `input` items, `output` items back. */
internal object OpenAiResponsesAdapter : Adapter {
    override val id = "openai-responses"
    override fun url(spec: AiSpec): String = Wire.join(spec.baseUrl.ifBlank { "https://api.openai.com/v1" }, spec.path.ifBlank { "/responses" })
    override fun headers(spec: AiSpec) = OpenAiChatAdapter.headers(spec)

    override fun initial(spec: AiSpec): MutableList<JsonElement> {
        val out = ArrayList<JsonElement>()
        for (m in spec.messages) {
            val assistant = m.role.equals("assistant", true)
            val content = buildJsonArray {
                fun text(t: String) = add(buildJsonObject { put("type", if (assistant) "output_text" else "input_text"); put("text", t) })
                if (m.content.isNotEmpty()) text(m.content)
                m.parts.forEach { p ->
                    when (p.type.lowercase()) {
                        "text" -> text(p.text)
                        "image" -> add(buildJsonObject { put("type", "input_image"); put("image_url", Wire.image(p).dataUrl) })
                        "tool_use", "tool_result" -> {}
                        else -> throw IllegalArgumentException("unknown message part type '${p.type}' (text, image, tool_use, tool_result)")
                    }
                }
            }
            if (content.isNotEmpty()) out += buildJsonObject { put("role", m.role); put("content", content) }
            m.parts.forEach { p ->
                when (p.type.lowercase()) {
                    "tool_use" -> out += buildJsonObject { put("type", "function_call"); put("call_id", p.id); put("name", p.name); put("arguments", p.input.ifBlank { "{}" }) }
                    "tool_result" -> out += buildJsonObject { put("type", "function_call_output"); put("call_id", p.toolUseId); put("output", p.text) }
                }
            }
        }
        return out
    }

    override fun body(spec: AiSpec, conversation: List<JsonElement>): JsonObject = Wire.withExtra(spec, buildJsonObject {
        put("model", spec.model)
        if (spec.system.isNotEmpty()) put("instructions", spec.system)
        put("input", JsonArray(conversation))
        spec.params.maxTokens?.let { put("max_output_tokens", it) }
        spec.params.temperature?.let { put("temperature", it) }
        spec.params.topP?.let { put("top_p", it) }
        spec.params.effort?.takeIf { it.isNotBlank() }?.let { e -> putJsonObject("reasoning") { put("effort", e) } }
        if (spec.tools.isNotEmpty()) putJsonArray("tools") {
            spec.tools.forEach { t -> add(Wire.withExtra(t, buildJsonObject {
                put("type", "function"); put("name", t.name); if (t.description.isNotEmpty()) put("description", t.description); put("parameters", Wire.schema(t)); t.strict?.let { put("strict", it) }
            })) }
        }
        if (spec.toolChoice.isNotBlank()) when (spec.toolChoice.lowercase()) {
            "auto", "none", "required" -> put("tool_choice", spec.toolChoice.lowercase())
            "any" -> put("tool_choice", "required")
            else -> putJsonObject("tool_choice") { put("type", "function"); put("name", spec.toolChoice) }
        }
        if (spec.stream) put("stream", true)
    })

    override fun normalize(raw: JsonObject) = Normalizer.openAiResponses(raw)

    override fun appendTurn(conversation: MutableList<JsonElement>, raw: JsonObject, results: List<ToolOutcome>) {
        raw.arr("output")?.let { conversation.addAll(it) }
        results.forEach { r -> conversation += buildJsonObject { put("type", "function_call_output"); put("call_id", r.call.id); put("output", r.text) } }
    }

    override fun assembler(): StreamAssembler = object : StreamAssembler {
        private var final: JsonObject? = null
        private val text = StringBuilder()
        override var done = false
        override fun feed(type: String, data: String): String? {
            if (data.trim() == "[DONE]") { done = true; return null }
            val e = runCatching { aiJson.parseToJsonElement(data) as? JsonObject }.getOrNull() ?: return null
            when (e.str("type") ?: type) {
                "response.output_text.delta" -> return e.str("delta")?.also { text.append(it) }
                "response.completed", "response.incomplete" -> { final = e.obj("response"); done = true }
                "response.failed" -> throw AiStreamError("the response failed: ${e.obj("response")?.obj("error")?.str("message") ?: "unknown error"}", e)
                "error" -> throw AiStreamError("the provider reported an error in the stream: ${e.str("message") ?: e.obj("error")?.str("message") ?: e.toString()}", e)
            }
            return null
        }
        override fun result(): JsonObject = final ?: buildJsonObject {
            put("status", "incomplete")
            putJsonArray("output") { add(buildJsonObject { put("type", "message"); put("role", "assistant"); putJsonArray("content") { add(buildJsonObject { put("type", "output_text"); put("text", text.toString()) }) } }) }
        }
    }
}

/** `raw`: the body is yours; the answer is normalized by its shape. A streamed answer is assembled with the matching provider's rules. */
internal object RawAdapter : Adapter {
    override val id = "raw"
    override fun url(spec: AiSpec): String = Wire.join(spec.baseUrl.ifBlank { throw IllegalArgumentException("ai.baseUrl is required for the raw provider") }, spec.path)
    override fun headers(spec: AiSpec): List<Pair<String, String>> = buildList {
        if (spec.apiKey.isNotBlank()) add("Authorization" to "Bearer ${spec.apiKey}")
        addAll(Wire.userHeaders(spec))
    }
    override fun initial(spec: AiSpec): MutableList<JsonElement> = ArrayList()
    override fun body(spec: AiSpec, conversation: List<JsonElement>): JsonObject = Wire.withExtra(spec, Wire.jsonObject(spec.body.ifBlank { "{}" }, "ai.body"))
    override fun normalize(raw: JsonObject) = Normalizer.byShape(raw.toString())
    override fun appendTurn(conversation: MutableList<JsonElement>, raw: JsonObject, results: List<ToolOutcome>) {}

    /** Decides by the first events which provider's stream this is. */
    override fun assembler(): StreamAssembler = object : StreamAssembler {
        private var inner: StreamAssembler? = null
        override val done: Boolean get() = inner?.done == true
        override fun feed(type: String, data: String): String? {
            val a = inner ?: when {
                type == "message_start" || data.contains("\"message_start\"") || type == "ping" -> AnthropicAdapter.assembler()
                data.contains("\"candidates\"") -> GeminiAdapter.assembler()
                type.startsWith("response.") || data.contains("\"type\":\"response.") -> OpenAiResponsesAdapter.assembler()
                else -> OpenAiChatAdapter.assembler()
            }.also { inner = it }
            return a.feed(type, data)
        }
        override fun result(): JsonObject = inner?.result() ?: JsonObject(emptyMap())
    }
}

private class ChatCall(var id: String = "", var name: String = "", val args: StringBuilder = StringBuilder())
