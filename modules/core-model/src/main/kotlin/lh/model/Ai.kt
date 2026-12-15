package lh.model

import kotlinx.serialization.Serializable

/**
 * LLM chat/completion request (FR-AI). Owned by proto-ai; additive changes only.
 *
 * [provider]: `anthropic` (Messages API), `openai` (Chat Completions and compatible servers: Ollama, vLLM, LM Studio...),
 * `openai-responses` (Responses-style endpoint), `gemini` (native generateContent) or `raw` ([body] is posted as is).
 */
@Serializable
data class AiSpec(
    val provider: String = "anthropic",
    /** API root. Empty = the provider's public endpoint (`https://api.anthropic.com`, `https://api.openai.com/v1`). */
    val baseUrl: String = "",
    /** Endpoint path appended to [baseUrl]; empty = the provider's default (`/v1/messages`, `/chat/completions`, `/responses`). */
    val path: String = "",
    /** Use a variable or a secret reference (`{{apiKey}}`, `{{kp:entry/password}}`); never a literal key. */
    val apiKey: String = "",
    /** Anthropic only: the `anthropic-version` header. */
    val apiVersion: String = "",
    val model: String = "",
    val system: String = "",
    val messages: List<AiMessage> = emptyList(),
    val params: AiParams = AiParams(),
    val tools: List<AiTool> = emptyList(),
    /** `auto`, `none`, `required` (Anthropic: `any`) or a tool name. Empty = not sent. */
    val toolChoice: String = "",
    val stream: Boolean = false,
    /** Extra HTTP headers (e.g. `anthropic-beta`). */
    val headers: List<KeyValue> = emptyList(),
    /** JSON object text merged into the request body last (provider-specific fields; wins over generated fields). */
    val extraBody: String = "",
    /** `raw` provider: the request body. */
    val body: String = "",
    /**
     * Conversation mode: canned tool results by tool name (`*` = any tool). When the model asks for tools that all have a
     * result here, the results are sent back and the conversation continues, up to [maxTurns] model calls.
     */
    val toolResults: Map<String, String> = emptyMap(),
    val maxTurns: Int = 5,
    /** Per HTTP call; streaming: maximum silence between chunks. */
    val timeoutMs: Long = 120_000,
) : ProtocolSpec

/** [content] is plain text; [parts] carries mixed content (text, images, tool calls and tool results). Both may be set: text first. */
@Serializable
data class AiMessage(val role: String = "user", val content: String = "", val parts: List<AiPart> = emptyList())

/**
 * [type] `text` ([text]); `image` ([url], or base64 [data] / a [file] relative to the collection, with [mediaType]);
 * `tool_use` (assistant: [id], [name], [input] JSON text); `tool_result` ([toolUseId], [text], [isError]).
 */
@Serializable
data class AiPart(
    val type: String = "text",
    val text: String = "",
    val url: String = "",
    val data: String = "",
    val file: String = "",
    val mediaType: String = "",
    val id: String = "",
    val name: String = "",
    val input: String = "",
    val toolUseId: String = "",
    val isError: Boolean = false,
)

/** Null = not sent. Providers reject parameters they do not know; nothing is filtered here. */
@Serializable
data class AiParams(
    val maxTokens: Int? = null,
    val temperature: Double? = null,
    val topP: Double? = null,
    val topK: Int? = null,
    val stop: List<String> = emptyList(),
    val seed: Long? = null,
    /** Anthropic `output_config.effort` / OpenAI `reasoning_effort`. */
    val effort: String? = null,
)

/** [schema] is the JSON Schema of the tool input, as JSON text. [extra] is JSON object text merged into the tool definition. */
@Serializable
data class AiTool(val name: String, val description: String = "", val schema: String = "", val strict: Boolean? = null, val extra: String = "")
