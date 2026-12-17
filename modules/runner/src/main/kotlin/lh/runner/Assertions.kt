package lh.runner

import lh.model.Assertion
import lh.script.api.AssertionEngine
import lh.script.api.AssertionTarget

/** Evaluates a request's declarative assertions (FR-JS-11) into pass/fail rows. */
fun interface AssertionEvaluator {
    fun evaluate(assertions: List<Assertion>, response: ScriptResponseView): List<ScriptTest>
}

/** Default evaluator: script-quickjs's [AssertionEngine] (status, header, jsonpath, body, time, JSON Schema). Disabled rows are skipped. */
object EngineAssertions : AssertionEvaluator {
    override fun evaluate(assertions: List<Assertion>, response: ScriptResponseView): List<ScriptTest> {
        val target = AssertionTarget(response.status, response.headers, response.body, response.timeMs)
        return assertions.filter { it.enabled }.map { a ->
            val label = listOfNotNull(a.type, a.path, a.op, a.value?.let { v -> if (v.length > 60) v.take(57) + "..." else v }).joinToString(" ")
            if (a.type.equals("message-count", true)) return@map messageCount(a, label, response.messages.size)
            if (a.type.equals("xpath", true)) return@map XPathAssertion.evaluate(a, label, response.body)
            if (SqlAssertions.handles(a)) return@map SqlAssertions.evaluate(a, label, response.body)
            if (AiAssertions.handles(a)) return@map AiAssertions.evaluate(a, label, response)
            // The importers emit `time`; the engine's name for it is `response-time`.
            val r = AssertionEngine.evaluate(if (a.type.equals("time", true)) a.copy(type = "response-time") else a, target)
            ScriptTest(label, r.passed, if (r.passed) null else r.message)
        }
    }

    /** `message-count`: number of frames received on a streaming protocol, compared with [Assertion.op] (eq ne gt gte lt lte) to [Assertion.value]. */
    private fun messageCount(a: lh.model.Assertion, label: String, actual: Int): ScriptTest {
        val expected = a.value?.trim()?.toIntOrNull() ?: return ScriptTest(label, false, "message-count needs an integer value, got '${a.value}'")
        val ok = when (a.op.lowercase()) {
            "eq", "==", "equals" -> actual == expected
            "ne", "!=", "notequals" -> actual != expected
            "gt", ">" -> actual > expected
            "gte", ">=" -> actual >= expected
            "lt", "<" -> actual < expected
            "lte", "<=" -> actual <= expected
            else -> return ScriptTest(label, false, "message-count: unknown operator '${a.op}'")
        }
        return ScriptTest(label, ok, if (ok) null else "expected $actual received message(s) ${a.op} $expected")
    }
}
