package lh.runner

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import lh.model.Assertion
import lh.script.api.AssertionEngine
import lh.script.api.AssertionTarget
import lh.script.api.JsonPath

/**
 * Assertions on the normalized view of an `ai` request (FR-AI), which the engine delivers as JSON in the `lh-ai` response
 * header: `{text, toolCalls[], stopReason, usage{inputTokens,outputTokens,totalTokens,...}, turns, allToolCalls[],
 * totalUsage, latencyMs, timeToFirstTokenMs, model, provider, error?}`.
 *
 * Write the field in the type (`type: ai.text`, `type: ai.toolCalls[0].name`, `type: ai.usage.outputTokens`) or as
 * `type: ai` + `path: usage.outputTokens`. Operators are the ones of `jsonpath` assertions (eq ne gt gte lt lte contains
 * notContains matches startsWith endsWith in type length empty exists notExists), plus `regex` (= matches) and
 * `json-schema`: the field (text is parsed as JSON first) must satisfy the JSON Schema in `value`.
 */
internal object AiAssertions {
    const val HEADER = "lh-ai"

    fun handles(a: Assertion): Boolean = a.type.equals("ai", true) || a.type.startsWith("ai.", true)

    fun evaluate(a: Assertion, label: String, response: ScriptResponseView): ScriptTest {
        val normalized = response.headers.firstOrNull { it.first.equals(HEADER, true) }?.second
            ?: return ScriptTest(label, false, "ai assertions need an `ai` request: the response has no normalized view")
        val field = (if (a.type.length > 3) a.type.substring(3) else a.path.orEmpty()).trim().removePrefix("$").removePrefix(".")
        if (field.isEmpty()) return ScriptTest(label, false, "ai assertion needs a field, e.g. `ai.text` or `ai.usage.outputTokens`")
        val path = "$.$field"
        val op = when (a.op.lowercase().replace("-", "").replace("_", "")) { "regex" -> "matches"; "jsonschema", "schema" -> "schema"; else -> a.op }
        val r = if (op == "schema") {
            val hit: JsonElement = try { JsonPath.query(Json.parseToJsonElement(normalized), path).firstOrNull() } catch (e: Exception) { return ScriptTest(label, false, e.message) }
                ?: return ScriptTest(label, false, "ai.$field does not exist")
            val doc = if (hit is JsonPrimitive && hit.isString) hit.content else hit.toString()
            if (hit is JsonNull) return ScriptTest(label, false, "ai.$field is null")
            if (runCatching { Json.parseToJsonElement(doc) }.isFailure) return ScriptTest(label, false, "ai.$field is not JSON: ${doc.take(80)}")
            AssertionEngine.evaluate(Assertion(type = "schema", value = a.value), AssertionTarget(response.status, response.headers, doc, response.timeMs))
        } else AssertionEngine.evaluate(Assertion(type = "jsonpath", path = path, op = op, value = a.value), AssertionTarget(response.status, response.headers, normalized, response.timeMs))
        return ScriptTest(label, r.passed, if (r.passed) null else r.message.replace(path, "ai.$field"))
    }

}
