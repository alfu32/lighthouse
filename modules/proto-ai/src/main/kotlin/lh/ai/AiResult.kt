package lh.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

internal val aiJson = Json { ignoreUnknownKeys = true }

internal fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
internal fun JsonObject.obj(k: String): JsonObject? = this[k] as? JsonObject
internal fun JsonObject.arr(k: String): JsonArray? = this[k] as? JsonArray
internal fun JsonObject.long(k: String): Long? = (this[k] as? JsonPrimitive)?.longOrNull

/** A tool call the model asked for. [arguments] is null when the model produced text that is not valid JSON ([argumentsRaw] has it). */
data class AiToolCall(val id: String, val name: String, val arguments: JsonElement?, val argumentsRaw: String)

data class AiUsage(val inputTokens: Long? = null, val outputTokens: Long? = null, val totalTokens: Long? = null, val cacheReadTokens: Long? = null, val cacheWriteTokens: Long? = null) {
    operator fun plus(o: AiUsage): AiUsage {
        fun add(a: Long?, b: Long?) = if (a == null && b == null) null else (a ?: 0) + (b ?: 0)
        return AiUsage(add(inputTokens, o.inputTokens), add(outputTokens, o.outputTokens), add(totalTokens, o.totalTokens), add(cacheReadTokens, o.cacheReadTokens), add(cacheWriteTokens, o.cacheWriteTokens))
    }
    fun toJson(): JsonObject = buildJsonObject {
        put("inputTokens", inputTokens); put("outputTokens", outputTokens)
        put("totalTokens", totalTokens ?: if (inputTokens != null && outputTokens != null) inputTokens + outputTokens else null)
        put("cacheReadTokens", cacheReadTokens); put("cacheWriteTokens", cacheWriteTokens)
    }
}

/**
 * One model message in provider-neutral form.
 * [stopReason] uses one vocabulary for all providers: `end_turn`, `max_tokens`, `tool_use`, `stop_sequence`, `refusal`,
 * `pause_turn`, `content_filter`, or the provider's own value when there is no counterpart ([rawStopReason] always has it).
 */
data class AiMessageResult(
    val id: String?, val model: String?, val text: String, val thinking: String, val toolCalls: List<AiToolCall>,
    val stopReason: String?, val rawStopReason: String?, val usage: AiUsage,
)

/**
 * The normalized view of a run (FR-AI): the last model message, plus totals over all turns of a conversation.
 * Serialized as JSON into the `lh-ai` response header and the `ai.normalized` log; `ai.*` assertions and `lh.ai` in
 * scripts read it.
 */
data class AiNormalized(
    val provider: String, val last: AiMessageResult, val turns: Int, val allToolCalls: List<AiToolCall>, val totalUsage: AiUsage,
    val latencyMs: Long, val timeToFirstTokenMs: Long?, val streamed: Boolean, val error: JsonObject? = null,
) {
    fun toJson(): JsonObject = buildJsonObject {
        fun calls(l: List<AiToolCall>) = buildJsonArray { l.forEach { c -> add(buildJsonObject { put("id", c.id); put("name", c.name); put("arguments", c.arguments ?: JsonNull); put("argumentsRaw", c.argumentsRaw) }) } }
        put("provider", provider); put("model", last.model); put("id", last.id)
        put("text", last.text)
        if (last.thinking.isNotEmpty()) put("thinking", last.thinking)
        put("toolCalls", calls(last.toolCalls))
        put("stopReason", last.stopReason); put("rawStopReason", last.rawStopReason)
        put("usage", last.usage.toJson())
        put("turns", turns)
        put("allToolCalls", calls(allToolCalls))
        put("totalUsage", totalUsage.toJson())
        put("latencyMs", latencyMs); put("timeToFirstTokenMs", timeToFirstTokenMs); put("streamed", streamed)
        error?.let { put("error", it) }
    }

    companion object {
        /** Name of the synthetic response header that carries the normalized view. */
        const val HEADER = "lh-ai"
        const val LOG_LEVEL = "ai.normalized"
    }
}

internal fun parseArgs(raw: String): JsonElement? = if (raw.isBlank()) JsonObject(emptyMap()) else runCatching { aiJson.parseToJsonElement(raw) }.getOrNull()

/** Provider response → [AiMessageResult]. `raw` bodies are recognized by shape. */
internal object Normalizer {
    fun anthropic(m: JsonObject): AiMessageResult {
        val blocks = m.arr("content").orEmpty().filterIsInstance<JsonObject>()
        val u = m.obj("usage")
        return AiMessageResult(
            m.str("id"), m.str("model"),
            blocks.filter { it.str("type") == "text" }.joinToString("") { it.str("text").orEmpty() },
            blocks.filter { it.str("type") == "thinking" }.joinToString("") { it.str("thinking").orEmpty() },
            blocks.filter { it.str("type") == "tool_use" }.map { AiToolCall(it.str("id").orEmpty(), it.str("name").orEmpty(), it["input"], it["input"]?.toString().orEmpty()) },
            m.str("stop_reason"), m.str("stop_reason"),
            AiUsage(u?.long("input_tokens"), u?.long("output_tokens"), null, u?.long("cache_read_input_tokens"), u?.long("cache_creation_input_tokens")),
        )
    }

    fun openAiChat(r: JsonObject): AiMessageResult {
        val choice = r.arr("choices")?.firstOrNull() as? JsonObject
        val msg = choice?.obj("message")
        val text = when (val c = msg?.get("content")) {
            is JsonPrimitive -> if (c is JsonNull) "" else c.content
            is JsonArray -> c.filterIsInstance<JsonObject>().joinToString("") { it.str("text").orEmpty() }
            else -> ""
        }
        val calls = msg?.arr("tool_calls").orEmpty().filterIsInstance<JsonObject>().map { c ->
            val f = c.obj("function"); val raw = f?.str("arguments") ?: f?.get("arguments")?.toString().orEmpty()
            AiToolCall(c.str("id").orEmpty(), f?.str("name").orEmpty(), parseArgs(raw), raw)
        }
        val finish = choice?.str("finish_reason")
        val u = r.obj("usage")
        return AiMessageResult(
            r.str("id"), r.str("model"), text, msg?.str("reasoning_content") ?: msg?.str("reasoning") ?: "", calls,
            when {
                msg?.str("refusal") != null -> "refusal"
                finish == "stop" -> "end_turn"; finish == "length" -> "max_tokens"; finish == "tool_calls" || finish == "function_call" -> "tool_use"
                else -> finish
            }, finish,
            AiUsage(u?.long("prompt_tokens"), u?.long("completion_tokens"), u?.long("total_tokens"), u?.obj("prompt_tokens_details")?.long("cached_tokens")),
        )
    }

    fun openAiResponses(r: JsonObject): AiMessageResult {
        val items = r.arr("output").orEmpty().filterIsInstance<JsonObject>()
        val parts = items.filter { it.str("type") == "message" }.flatMap { it.arr("content").orEmpty().filterIsInstance<JsonObject>() }
        val calls = items.filter { it.str("type") == "function_call" }.map { AiToolCall(it.str("call_id") ?: it.str("id").orEmpty(), it.str("name").orEmpty(), parseArgs(it.str("arguments").orEmpty()), it.str("arguments").orEmpty()) }
        val status = r.str("status")
        val incomplete = r.obj("incomplete_details")?.str("reason")
        val u = r.obj("usage")
        return AiMessageResult(
            r.str("id"), r.str("model"), parts.filter { it.str("type") == "output_text" }.joinToString("") { it.str("text").orEmpty() }, "", calls,
            when {
                parts.any { it.str("type") == "refusal" } -> "refusal"
                incomplete == "max_output_tokens" -> "max_tokens"
                incomplete != null -> incomplete
                calls.isNotEmpty() -> "tool_use"
                status == "completed" -> "end_turn"
                else -> status
            }, incomplete ?: status,
            AiUsage(u?.long("input_tokens"), u?.long("output_tokens"), u?.long("total_tokens"), u?.obj("input_tokens_details")?.long("cached_tokens")),
        )
    }

    fun byShape(text: String): AiMessageResult {
        val o = runCatching { aiJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
        return when {
            o == null -> AiMessageResult(null, null, text, "", emptyList(), null, null, AiUsage())
            o["candidates"] is JsonArray -> gemini(o)
            o["choices"] is JsonArray -> openAiChat(o)
            o["output"] is JsonArray -> openAiResponses(o)
            o["content"] is JsonArray -> anthropic(o)
            else -> AiMessageResult(o.str("id"), o.str("model"), o.str("response") ?: o.str("text") ?: text, "", emptyList(), null, null, AiUsage())
        }
    }
}
