package lh.ai.fake

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * In-process stand-in for LLM providers, on 127.0.0.1 only; no real provider is ever contacted and the only accepted key
 * is the literal [KEY]. Endpoints: `/v1/messages` (Anthropic Messages shapes), `/v1/chat/completions` (OpenAI Chat
 * Completions), `/v1/responses` (Responses-style) and `/raw/generate`.
 *
 * Behaviour, the same for every provider: a request that offers tools gets a `get_weather` tool call; once the
 * conversation contains a tool result, the answer quotes it; otherwise a greeting. `"stream": true` answers as an
 * event stream. Model `refuse` gives a refusal, model `truncate` stops on the token limit. The Anthropic endpoint
 * rejects sampling parameters with 400, as API version 2026-10-21 does.
 */
class FakeAiServer(private val key: String = KEY) : AutoCloseable {
    class Seen(val path: String, val headers: Map<String, String>, val body: JsonObject)

    private val json = Json { ignoreUnknownKeys = true }
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "fake-ai").apply { isDaemon = true } }
    private val http: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
    val seen = CopyOnWriteArrayList<Seen>()
    val base: String get() = "http://127.0.0.1:${http.address.port}"

    init {
        http.executor = pool
        http.createContext("/v1/messages") { x -> guard(x) { anthropic(x) } }
        http.createContext("/v1/chat/completions") { x -> guard(x) { chat(x) } }
        http.createContext("/v1/responses") { x -> guard(x) { responses(x) } }
        http.createContext("/v1beta/models/") { x -> guard(x) { gemini(x) } }
        http.createContext("/raw/generate") { x -> guard(x) { record(x); send(x, 200, """{"response":"raw says hi","done":true}""") } }
        http.start()
    }

    private fun guard(x: HttpExchange, block: () -> Unit) { try { block() } catch (_: Exception) { } finally { runCatching { x.close() } } }

    private fun record(x: HttpExchange): Seen {
        val text = x.requestBody.readBytes().toString(Charsets.UTF_8)
        val body = runCatching { json.parseToJsonElement(text) as JsonObject }.getOrDefault(JsonObject(emptyMap()))
        return Seen(x.requestURI.path, x.requestHeaders.entries.associate { it.key.lowercase() to it.value.joinToString(", ") }, body).also { seen += it }
    }

    private fun send(x: HttpExchange, status: Int, body: String, extra: Map<String, String> = emptyMap()) {
        x.responseHeaders.add("Content-Type", "application/json"); x.responseHeaders.add("request-id", "req_fake_1")
        extra.forEach { (k, v) -> x.responseHeaders.add(k, v) }
        val b = body.toByteArray()
        x.sendResponseHeaders(status, b.size.toLong()); x.responseBody.use { it.write(b) }
    }

    private fun stream(x: HttpExchange, events: List<Pair<String?, String>>) {
        x.responseHeaders.add("Content-Type", "text/event-stream")
        x.sendResponseHeaders(200, 0)
        x.responseBody.use { o ->
            for ((type, data) in events) {
                o.write(((type?.let { "event: $it\n" } ?: "") + "data: $data\n\n").toByteArray()); o.flush()
            }
        }
    }

    private fun q(s: String) = JsonPrimitive(s).toString()
    private fun JsonObject.s(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull

    // ---- Anthropic Messages -------------------------------------------------------------------------------------------

    private fun anthropic(x: HttpExchange) {
        val s = record(x)
        fun err(status: Int, type: String, msg: String) = send(x, status, """{"type":"error","error":{"type":"$type","message":${q(msg)}}}""")
        if (s.headers["x-api-key"] != key) return err(401, "authentication_error", "invalid x-api-key")
        if (s.headers["anthropic-version"].isNullOrBlank()) return err(400, "invalid_request_error", "anthropic-version header is required")
        if (s.body["max_tokens"] == null) return err(400, "invalid_request_error", "max_tokens: Field required")
        listOf("temperature", "top_p", "top_k").firstOrNull { it in s.body }?.let { return err(400, "invalid_request_error", "$it: this parameter is not supported") }
        val model = s.body.s("model").orEmpty()
        val messages = s.body["messages"] as? JsonArray ?: JsonArray(emptyList())
        val toolResult = messages.flatMap { ((it as JsonObject)["content"] as? JsonArray).orEmpty() }.filterIsInstance<JsonObject>().lastOrNull { it.s("type") == "tool_result" }
        val wantsTool = s.body["tools"] != null && toolResult == null
        val streaming = s.body.s("stream") == "true"
        val usage = """{"input_tokens":25,"output_tokens":9,"cache_read_input_tokens":3}"""
        val text = when {
            toolResult != null -> "The weather: ${toolResult.s("content")}${if (toolResult.s("is_error") == "true") " (tool failed)" else ""}."
            else -> "Hello from fake Claude"
        }
        if (!streaming) {
            val (content, stop) = when {
                model == "refuse" -> "[]" to "refusal"
                wantsTool -> """[{"type":"text","text":"Let me check."},{"type":"tool_use","id":"toolu_fake_1","name":"get_weather","input":{"location":"Paris"}}]""" to "tool_use"
                model == "truncate" -> """[{"type":"text","text":"Hello fr"}]""" to "max_tokens"
                else -> """[{"type":"text","text":${q(text)}}]""" to "end_turn"
            }
            return send(x, 200, """{"id":"msg_fake_1","type":"message","role":"assistant","model":${q(model)},"content":$content,"stop_reason":"$stop","stop_sequence":null,"usage":$usage}""")
        }
        val ev = ArrayList<Pair<String?, String>>()
        ev += "message_start" to """{"type":"message_start","message":{"id":"msg_fake_s","type":"message","role":"assistant","model":${q(model)},"content":[],"stop_reason":null,"stop_sequence":null,"usage":{"input_tokens":25,"output_tokens":1}}}"""
        ev += "ping" to """{"type":"ping"}"""
        if (wantsTool) {
            ev += "content_block_start" to """{"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":"","signature":""}}"""
            ev += "content_block_delta" to """{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"need weather"}}"""
            ev += "content_block_delta" to """{"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"sig-abc"}}"""
            ev += "content_block_stop" to """{"type":"content_block_stop","index":0}"""
            ev += "content_block_start" to """{"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"toolu_fake_s","name":"get_weather","input":{}}}"""
            ev += "content_block_delta" to """{"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{\"locat"}}"""
            ev += "content_block_delta" to """{"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"ion\":\"Paris\"}"}}"""
            ev += "content_block_stop" to """{"type":"content_block_stop","index":1}"""
            ev += "message_delta" to """{"type":"message_delta","delta":{"stop_reason":"tool_use","stop_sequence":null},"usage":{"output_tokens":17}}"""
        } else {
            ev += "content_block_start" to """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}"""
            val half = text.length / 2
            ev += "content_block_delta" to """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":${q(text.substring(0, half))}}}"""
            ev += "content_block_delta" to """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":${q(text.substring(half))}}}"""
            ev += "content_block_stop" to """{"type":"content_block_stop","index":0}"""
            ev += "message_delta" to """{"type":"message_delta","delta":{"stop_reason":"end_turn","stop_sequence":null},"usage":{"output_tokens":9}}"""
        }
        if (model == "stream-error") ev += "error" to """{"type":"error","error":{"type":"overloaded_error","message":"Overloaded"}}"""
        else ev += "message_stop" to """{"type":"message_stop"}"""
        stream(x, ev)
    }

    // ---- OpenAI Chat Completions --------------------------------------------------------------------------------------

    private fun chat(x: HttpExchange) {
        val s = record(x)
        if (s.headers["authorization"] != "Bearer $key") return send(x, 401, """{"error":{"message":"Incorrect API key provided","type":"invalid_request_error","code":"invalid_api_key"}}""")
        val model = s.body.s("model").orEmpty()
        val messages = (s.body["messages"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        val toolMsg = messages.lastOrNull { it.s("role") == "tool" }
        val wantsTool = s.body["tools"] != null && toolMsg == null
        val text = if (toolMsg != null) "The weather: ${toolMsg.s("content")}." else "Hello from fake GPT"
        val usage = """{"prompt_tokens":11,"completion_tokens":7,"total_tokens":18,"prompt_tokens_details":{"cached_tokens":2}}"""
        if (s.body.s("stream") != "true") {
            val (msg, finish) = when {
                wantsTool -> """{"role":"assistant","content":null,"tool_calls":[{"id":"call_fake_1","type":"function","function":{"name":"get_weather","arguments":"{\"location\":\"Paris\"}"}}]}""" to "tool_calls"
                model == "truncate" -> """{"role":"assistant","content":"Hello fr"}""" to "length"
                else -> """{"role":"assistant","content":${q(text)}}""" to "stop"
            }
            return send(x, 200, """{"id":"chatcmpl-fake","object":"chat.completion","model":${q(model)},"choices":[{"index":0,"message":$msg,"finish_reason":"$finish"}],"usage":$usage}""")
        }
        fun chunk(delta: String, finish: String? = null) = null to """{"id":"chatcmpl-fake","object":"chat.completion.chunk","model":${q(model)},"choices":[{"index":0,"delta":$delta,"finish_reason":${finish?.let { "\"$it\"" } ?: "null"}}]}"""
        val ev = ArrayList<Pair<String?, String>>()
        ev += chunk("""{"role":"assistant","content":""}""")
        if (wantsTool) {
            ev += chunk("""{"tool_calls":[{"index":0,"id":"call_fake_s","type":"function","function":{"name":"get_weather","arguments":""}}]}""")
            ev += chunk("""{"tool_calls":[{"index":0,"function":{"arguments":"{\"location\":"}}]}""")
            ev += chunk("""{"tool_calls":[{"index":0,"function":{"arguments":"\"Paris\"}"}}]}""")
            ev += chunk("{}", "tool_calls")
        } else {
            ev += chunk("""{"content":${q(text.substring(0, 5))}}"""); ev += chunk("""{"content":${q(text.substring(5))}}"""); ev += chunk("{}", "stop")
        }
        if ((s.body["stream_options"] as? JsonObject)?.s("include_usage") == "true") ev += null to """{"id":"chatcmpl-fake","object":"chat.completion.chunk","model":${q(model)},"choices":[],"usage":$usage}"""
        ev += null to "[DONE]"
        stream(x, ev)
    }

    // ---- Responses-style ----------------------------------------------------------------------------------------------

    private fun responses(x: HttpExchange) {
        val s = record(x)
        if (s.headers["authorization"] != "Bearer $key") return send(x, 401, """{"error":{"message":"Incorrect API key provided","type":"invalid_request_error","code":"invalid_api_key"}}""")
        val model = s.body.s("model").orEmpty()
        val input = (s.body["input"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        val toolOut = input.lastOrNull { it.s("type") == "function_call_output" }
        val wantsTool = s.body["tools"] != null && toolOut == null
        val text = if (toolOut != null) "The weather: ${toolOut.s("output")}." else "Hello from fake Responses"
        val output = if (wantsTool) """[{"type":"function_call","id":"fc_1","call_id":"call_resp_1","name":"get_weather","arguments":"{\"location\":\"Paris\"}","status":"completed"}]"""
        else """[{"type":"message","id":"msg_1","role":"assistant","status":"completed","content":[{"type":"output_text","text":${q(text)},"annotations":[]}]}]"""
        val full = """{"id":"resp_fake","object":"response","status":"completed","model":${q(model)},"output":$output,"usage":{"input_tokens":13,"output_tokens":6,"total_tokens":19,"input_tokens_details":{"cached_tokens":0}}}"""
        if (s.body.s("stream") != "true") return send(x, 200, full)
        val ev = ArrayList<Pair<String?, String>>()
        ev += "response.created" to """{"type":"response.created","response":{"id":"resp_fake","status":"in_progress"}}"""
        if (!wantsTool) {
            ev += "response.output_text.delta" to """{"type":"response.output_text.delta","output_index":0,"content_index":0,"delta":${q(text.substring(0, 6))}}"""
            ev += "response.output_text.delta" to """{"type":"response.output_text.delta","output_index":0,"content_index":0,"delta":${q(text.substring(6))}}"""
        }
        ev += "response.completed" to """{"type":"response.completed","response":$full}"""
        stream(x, ev)
    }

    // ---- Gemini generateContent ---------------------------------------------------------------------------------------

    private fun gemini(x: HttpExchange) {
        val s = record(x)
        val rest = s.path.removePrefix("/v1beta/models/")
        val model = rest.substringBefore(':'); val method = rest.substringAfter(':', "")
        if (s.headers["x-goog-api-key"] != key) return send(x, 403, """{"error":{"code":403,"message":"API key not valid","status":"PERMISSION_DENIED"}}""")
        if (method != "generateContent" && method != "streamGenerateContent") return send(x, 404, """{"error":{"code":404,"message":"unknown method","status":"NOT_FOUND"}}""")
        if (s.body["contents"] == null) return send(x, 400, """{"error":{"code":400,"message":"contents is required","status":"INVALID_ARGUMENT"}}""")
        val streaming = method == "streamGenerateContent"
        val contents = (s.body["contents"] as JsonArray).filterIsInstance<JsonObject>()
        val parts = contents.flatMap { (it["parts"] as? JsonArray).orEmpty() }.filterIsInstance<JsonObject>()
        val fr = parts.lastOrNull { it["functionResponse"] != null }?.get("functionResponse") as? JsonObject
        val wantsTool = s.body["tools"] != null && fr == null
        val frText = (fr?.get("response") as? JsonObject)?.let { it.s("result") ?: it.s("error")?.let { e -> "$e (tool failed)" } }
        val text = if (fr != null) "The weather: $frText." else "Hello from fake Gemini"
        val usage = """{"promptTokenCount":14,"candidatesTokenCount":5,"thoughtsTokenCount":2,"totalTokenCount":21,"cachedContentTokenCount":4}"""
        fun cand(content: String, finish: String?) = """{"candidates":[{"content":{"role":"model","parts":$content},${finish?.let { "\"finishReason\":\"$it\"," } ?: ""}"index":0}],"usageMetadata":$usage,"modelVersion":${q(model)},"responseId":"resp_gem_1"}"""
        val call = """{"functionCall":{"name":"get_weather","args":{"location":"Paris"}},"thoughtSignature":"sig-gem"}"""
        if (!streaming) {
            return send(x, 200, when {
                model == "refuse" -> cand("""[{"text":"I can't."}]""", "SAFETY")
                wantsTool -> cand("""[{"text":"hmm","thought":true},{"text":"Let me check."},$call]""", "STOP")
                model == "truncate" -> cand("""[{"text":"Hello fr"}]""", "MAX_TOKENS")
                else -> cand("""[{"text":${q(text)}}]""", "STOP")
            })
        }
        val ev = ArrayList<Pair<String?, String>>()
        if (wantsTool) {
            ev += null to cand("""[{"text":"hmm","thought":true}]""", null)
            ev += null to cand("""[{"text":"Let me check."}]""", null)
            ev += null to cand("[$call]", "STOP")
        } else {
            ev += null to cand("""[{"text":${q(text.substring(0, 6))}}]""", null)
            ev += null to cand("""[{"text":${q(text.substring(6))}}]""", "STOP")
        }
        if (model == "stream-error") ev += null to """{"error":{"code":503,"message":"Overloaded","status":"UNAVAILABLE"}}"""
        stream(x, ev)
    }

    fun last(): Seen = seen.last()

    override fun close() { http.stop(0); pool.shutdownNow() }

    companion object {
        /** The only key the fake accepts. Not a real credential. */
        const val KEY = "test-key-not-real"
    }
}
