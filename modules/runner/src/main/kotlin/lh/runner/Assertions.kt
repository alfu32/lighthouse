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
            // The importers emit `time`; the engine's name for it is `response-time`.
            val r = AssertionEngine.evaluate(if (a.type.equals("time", true)) a.copy(type = "response-time") else a, target)
            ScriptTest(label, r.passed, if (r.passed) null else r.message)
        }
    }
}
