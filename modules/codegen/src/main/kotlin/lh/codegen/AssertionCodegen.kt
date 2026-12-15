package lh.codegen

import lh.model.Assertion

/**
 * Turns the declarative assertions of a request (`status`, `header`, `jsonpath`, `body-contains`, `body`, `response-time`,
 * `schema`; same vocabulary as `AssertionEngine`) into the assertions of a test framework.
 *
 * Every dialect either translates an assertion or emits a comment line (`TODO: assertion not translated: ...`) that names
 * it, so nothing is silently dropped. A request without assertions gets one default check: the status is below 400.
 */
internal object AssertionCodegen {
    enum class Dialect(val id: String, val comment: String) {
        PYTEST("pytest", "#"), JUNIT("junit", "//"), PLAYWRIGHT("playwright", "//"), GATLING("gatling", "//"), JMETER("jmeter", "xml"),
    }

    fun lines(d: Dialect, assertions: List<Assertion>): List<String> {
        if (assertions.isEmpty()) return listOf(default(d))
        return assertions.flatMap { a ->
            try { render(d, a) ?: listOf(todo(d, a, null)) } catch (e: Unsupported) { listOf(todo(d, a, e.message)) }
        }
    }

    /** True for the comment line that stands in for an assertion that could not be translated. */
    fun isTodo(line: String) = "TODO: assertion not translated" in line

    private class Unsupported(why: String) : RuntimeException(why)

    private fun default(d: Dialect) = when (d) {
        Dialect.PYTEST -> "assert r.status_code < 400"
        Dialect.JUNIT -> "assertTrue(r.statusCode() < 400);"
        Dialect.PLAYWRIGHT -> "expect(response.status()).toBeLessThan(400);"
        Dialect.GATLING -> "status().lt(400)"
        Dialect.JMETER -> responseAssertion("status below 400", "Assertion.response_code", 2, "^[123]\\d\\d$")
    }

    internal fun describe(a: Assertion) = buildString {
        append(a.type)
        a.path?.let { append(" ").append(it) }
        append(" ").append(a.op)
        a.value?.let { append(" ").append(it) }
    }.replace('\n', ' ').replace('\r', ' ').take(160)

    private fun todo(d: Dialect, a: Assertion, why: String?): String {
        val text = "TODO: assertion not translated: ${describe(a)}" + (why?.let { " ($it)" } ?: "")
        return if (d == Dialect.JMETER) "<!-- " + text.replace("--", "- -") + " -->" else d.comment + " " + text
    }

    // ---- helpers -------------------------------------------------------------------------------------------------

    private fun norm(type: String) = type.lowercase().replace("-", "").replace("_", "")
    private fun num(v: String?): Double? = v?.trim()?.toDoubleOrNull()
    private fun numLit(v: String): String = v.trim().let { t -> if (t.toDoubleOrNull() != null && '.' !in t && 'e' !in t.lowercase() && t.length < 10) t else t.toDouble().toString() }
    private fun str(v: String?) = "\"" + Escapers.dq(v.orEmpty()) + "\""
    private val classRe = Regex("""^([1-5])xx$""", RegexOption.IGNORE_CASE)

    /** `$.a.b[0]['c d']` as path segments, or null when it uses anything but names and indexes (filters, wildcards, `..`, slices). */
    internal fun segments(path: String): List<Any>? {
        var p = path.trim()
        if (!p.startsWith("$")) return null
        p = p.drop(1)
        val out = ArrayList<Any>()
        var i = 0
        while (i < p.length) {
            when {
                p[i] == '.' && i + 1 < p.length && p[i + 1] != '.' -> {
                    var j = i + 1
                    while (j < p.length && (p[j].isLetterOrDigit() || p[j] == '_' || p[j] == '-')) j++
                    if (j == i + 1) return null
                    out += p.substring(i + 1, j); i = j
                }
                p[i] == '[' -> {
                    val close = p.indexOf(']', i)
                    if (close < 0) return null
                    val inner = p.substring(i + 1, close)
                    when {
                        inner.matches(Regex("""\d+""")) -> out += inner.toInt()
                        inner.length >= 2 && (inner[0] == '\'' || inner[0] == '"') && inner.last() == inner[0] && inner.substring(1, inner.length - 1).none { it == '\'' || it == '"' || it == '\\' } -> out += inner.substring(1, inner.length - 1)
                        else -> return null
                    }
                    i = close + 1
                }
                else -> return null
            }
        }
        return out
    }

    private fun segList(segs: List<Any>) = segs.joinToString(", ") { if (it is Int) it.toString() else str(it as String) }

    /** REST Assured / GPath: `a.b[0].c` (names that are not identifiers are quoted with `'`). */
    private fun gpath(segs: List<Any>): String {
        val sb = StringBuilder()
        for (s in segs) when {
            s is Int -> sb.append('[').append(s).append(']')
            (s as String).matches(Regex("[A-Za-z_][A-Za-z0-9_]*")) -> { if (sb.isNotEmpty()) sb.append('.'); sb.append(s) }
            else -> { if (sb.isNotEmpty()) sb.append('.'); sb.append("'").append(s).append("'") }
        }
        return sb.toString()
    }

    // ---- dispatch ------------------------------------------------------------------------------------------------

    private fun render(d: Dialect, a: Assertion): List<String>? {
        val type = norm(a.type)
        return when (d) {
            Dialect.PYTEST -> pytest(type, a)
            Dialect.JUNIT -> junit(type, a)
            Dialect.PLAYWRIGHT -> playwright(type, a)
            Dialect.GATLING -> gatling(type, a)
            Dialect.JMETER -> jmeter(type, a)
        }
    }

    private fun need(cond: Boolean, why: String) { if (!cond) throw Unsupported(why) }

    // ---- pytest + httpx -------------------------------------------------------------------------------------------

    private fun pytest(type: String, a: Assertion): List<String>? {
        val op = a.op; val v = a.value
        fun cmp(actual: String, numericActual: String = actual): String {
            val n = num(v)
            return when (op) {
                "eq" -> if (n != null) "$numericActual == ${numLit(v!!)}" else "$actual == ${str(v)}"
                "ne" -> if (n != null) "$numericActual != ${numLit(v!!)}" else "$actual != ${str(v)}"
                "gt", "gte", "lt", "lte" -> { need(n != null, "numeric comparison needs a number"); "float($numericActual) ${mapOf("gt" to ">", "gte" to ">=", "lt" to "<", "lte" to "<=")[op]} ${numLit(v!!)}" }
                "contains" -> "${str(v)} in $actual"
                "notContains" -> "${str(v)} not in $actual"
                "startsWith" -> "str($actual).startswith(${str(v)})"
                "endsWith" -> "str($actual).endswith(${str(v)})"
                "matches" -> "re.search(${str(v)}, str($actual)) is not None"
                "in" -> "str($actual) in [${v.orEmpty().split(',').joinToString(", ") { str(it.trim()) }}]"
                "length" -> "len($actual) == ${v?.trim()?.toIntOrNull() ?: throw Unsupported("length needs an integer")}"
                "empty" -> "not $actual"
                else -> throw Unsupported("operator '$op'")
            }
        }
        return when (type) {
            "status" -> {
                val c = classRe.find(v.orEmpty().trim())
                if (c != null) listOf("assert r.status_code // 100 ${if (op == "ne") "!=" else "=="} ${c.groupValues[1]}") else listOf("assert " + cmp("r.status_code"))
            }
            "header" -> {
                val name = a.path ?: throw Unsupported("no header name")
                val h = "r.headers.get(${str(name)})"
                when (op) { "exists" -> listOf("assert $h is not None"); "notExists" -> listOf("assert $h is None"); else -> listOf("assert " + cmp(h)) }
            }
            "jsonpath" -> {
                val segs = segments(a.path ?: throw Unsupported("no path")) ?: throw Unsupported("JSONPath uses filters, wildcards or recursion")
                val at = "_at(r.json(), [${segList(segs)}])"
                when (op) { "exists" -> listOf("assert $at is not _MISSING"); "notExists" -> listOf("assert $at is _MISSING"); else -> listOf("assert " + cmp(at)) }
            }
            "bodycontains" -> listOf("assert ${str(v)} ${if (op == "notContains" || op == "ne") "not in" else "in"} r.text")
            "body" -> listOf("assert " + cmp("r.text"))
            "responsetime" -> { need(op in setOf("lt", "lte", "gt", "gte") && num(v) != null, "response time needs lt, lte, gt or gte and a number"); listOf("assert r.elapsed.total_seconds() * 1000 ${mapOf("gt" to ">", "gte" to ">=", "lt" to "<", "lte" to "<=")[op]} ${numLit(v!!)}") }
            else -> throw Unsupported("assertion type '${a.type}'")
        }
    }

    // ---- JUnit 5 + REST Assured ----------------------------------------------------------------------------------

    private fun junit(type: String, a: Assertion): List<String>? {
        val op = a.op; val v = a.value
        fun check(actual: String): String {
            val n = num(v)
            return when (op) {
                "eq" -> if (n != null) "assertEquals(${numLit(v!!)}, num($actual), 1e-9);" else "assertEquals(${str(v)}, String.valueOf($actual));"
                "ne" -> if (n != null) "assertNotEquals(${numLit(v!!)}, num($actual), 1e-9);" else "assertNotEquals(${str(v)}, String.valueOf($actual));"
                "gt", "gte", "lt", "lte" -> { need(n != null, "numeric comparison needs a number"); "assertTrue(num($actual) ${mapOf("gt" to ">", "gte" to ">=", "lt" to "<", "lte" to "<=")[op]} ${numLit(v!!)});" }
                "contains" -> "assertTrue(String.valueOf($actual).contains(${str(v)}));"
                "notContains" -> "assertFalse(String.valueOf($actual).contains(${str(v)}));"
                "startsWith" -> "assertTrue(String.valueOf($actual).startsWith(${str(v)}));"
                "endsWith" -> "assertTrue(String.valueOf($actual).endsWith(${str(v)}));"
                "matches" -> "assertTrue(java.util.regex.Pattern.compile(${str(v)}).matcher(String.valueOf($actual)).find());"
                "in" -> "assertTrue(java.util.List.of(${v.orEmpty().split(',').joinToString(", ") { str(it.trim()) }}).contains(String.valueOf($actual)));"
                "empty" -> "assertTrue(String.valueOf($actual).isEmpty() || \"[]\".equals(String.valueOf($actual)));"
                else -> throw Unsupported("operator '$op'")
            }
        }
        return when (type) {
            "status" -> {
                val c = classRe.find(v.orEmpty().trim())
                if (c != null) listOf((if (op == "ne") "assertNotEquals" else "assertEquals") + "(${c.groupValues[1]}, r.statusCode() / 100);") else listOf(check("r.statusCode()"))
            }
            "header" -> {
                val name = a.path ?: throw Unsupported("no header name")
                val h = "r.header(${str(name)})"
                when (op) { "exists" -> listOf("assertNotNull($h);"); "notExists" -> listOf("assertNull($h);"); else -> listOf(check(h)) }
            }
            "jsonpath" -> {
                val segs = segments(a.path ?: throw Unsupported("no path")) ?: throw Unsupported("JSONPath uses filters, wildcards or recursion")
                val at = "r.jsonPath().get(${str(gpath(segs))})"
                when (op) { "exists" -> listOf("assertNotNull($at);"); "notExists" -> listOf("assertNull($at);"); else -> listOf(check(at)) }
            }
            "bodycontains" -> listOf((if (op == "notContains" || op == "ne") "assertFalse" else "assertTrue") + "(r.asString().contains(${str(v)}));")
            "body" -> listOf(check("r.asString()"))
            "responsetime" -> { need(op in setOf("lt", "lte", "gt", "gte") && num(v) != null, "response time needs lt, lte, gt or gte and a number"); listOf("assertTrue(r.time() ${mapOf("gt" to ">", "gte" to ">=", "lt" to "<", "lte" to "<=")[op]} ${numLit(v!!)});") }
            else -> throw Unsupported("assertion type '${a.type}'")
        }
    }

    // ---- Playwright (TypeScript) --------------------------------------------------------------------------------

    private fun playwright(type: String, a: Assertion): List<String>? {
        val op = a.op; val v = a.value
        fun check(actual: String): String {
            val n = num(v)
            return when (op) {
                "eq" -> if (n != null) "expect(Number($actual)).toBe(${numLit(v!!)});" else "expect(String($actual)).toBe(${str(v)});"
                "ne" -> if (n != null) "expect(Number($actual)).not.toBe(${numLit(v!!)});" else "expect(String($actual)).not.toBe(${str(v)});"
                "gt", "gte", "lt", "lte" -> { need(n != null, "numeric comparison needs a number"); "expect(Number($actual)).${mapOf("gt" to "toBeGreaterThan", "gte" to "toBeGreaterThanOrEqual", "lt" to "toBeLessThan", "lte" to "toBeLessThanOrEqual")[op]}(${numLit(v!!)});" }
                "contains" -> "expect(String($actual)).toContain(${str(v)});"
                "notContains" -> "expect(String($actual)).not.toContain(${str(v)});"
                "startsWith" -> "expect(String($actual).startsWith(${str(v)})).toBe(true);"
                "endsWith" -> "expect(String($actual).endsWith(${str(v)})).toBe(true);"
                "matches" -> "expect(String($actual)).toMatch(new RegExp(${str(v)}));"
                "in" -> "expect([${v.orEmpty().split(',').joinToString(", ") { str(it.trim()) }}]).toContain(String($actual));"
                else -> throw Unsupported("operator '$op'")
            }
        }
        return when (type) {
            "status" -> {
                val c = classRe.find(v.orEmpty().trim())
                if (c != null) listOf("expect(Math.floor(response.status() / 100))${if (op == "ne") ".not" else ""}.toBe(${c.groupValues[1]});") else listOf(check("response.status()"))
            }
            "header" -> {
                val name = a.path ?: throw Unsupported("no header name")
                val h = "response.headers()[${str(name.lowercase())}]"
                when (op) { "exists" -> listOf("expect($h).toBeDefined();"); "notExists" -> listOf("expect($h).toBeUndefined();"); else -> listOf(check(h)) }
            }
            "jsonpath" -> {
                val segs = segments(a.path ?: throw Unsupported("no path")) ?: throw Unsupported("JSONPath uses filters, wildcards or recursion")
                val at = "at(await response.json(), [${segList(segs)}])"
                when (op) { "exists" -> listOf("expect($at).not.toBeUndefined();"); "notExists" -> listOf("expect($at).toBeUndefined();"); else -> listOf(check(at)) }
            }
            "bodycontains" -> listOf("expect(await response.text())${if (op == "notContains" || op == "ne") ".not" else ""}.toContain(${str(v)});")
            "body" -> listOf(check("(await response.text())"))
            else -> throw Unsupported("assertion type '${a.type}'")
        }
    }

    // ---- Gatling (Java DSL) ---------------------------------------------------------------------------------------

    private fun gatling(type: String, a: Assertion): List<String>? {
        val op = a.op; val v = a.value
        fun on(base: String, string: Boolean): String {
            // base is a check builder whose value type is chosen with ofString()/ofDouble() for jsonPath
            val n = num(v)
            val typed = fun(kind: String) = if (base.startsWith("jsonPath")) "$base.$kind()" else base
            return when (op) {
                "eq" -> if (n != null && !string) "${typed("ofDouble")}.is(${n}D)".replace("DD", "D") else "${typed("ofString")}.is(${str(v)})"
                "ne" -> if (n != null && !string) "${typed("ofDouble")}.not(${n}D)" else "${typed("ofString")}.not(${str(v)})"
                "gt", "gte", "lt", "lte" -> { need(n != null, "numeric comparison needs a number"); "${typed("ofDouble")}.$op(${n}D)" }
                "contains" -> "${typed("ofString")}.transform(s -> s.contains(${str(v)})).is(true)"
                "notContains" -> "${typed("ofString")}.transform(s -> s.contains(${str(v)})).is(false)"
                "startsWith" -> "${typed("ofString")}.transform(s -> s.startsWith(${str(v)})).is(true)"
                "endsWith" -> "${typed("ofString")}.transform(s -> s.endsWith(${str(v)})).is(true)"
                "matches" -> "${typed("ofString")}.transform(s -> s.matches(\"(?s).*\" + ${str(v)} + \".*\")).is(true)"
                "exists" -> "$base.exists()"
                "notExists" -> "$base.notExists()"
                else -> throw Unsupported("operator '$op'")
            }
        }
        return when (type) {
            "status" -> {
                val c = classRe.find(v.orEmpty().trim())
                val n = num(v)
                when {
                    c != null -> { val k = c.groupValues[1].toInt(); listOf(if (op == "ne") "status().transform(s -> s / 100).not($k)" else "status().transform(s -> s / 100).is($k)") }
                    op == "eq" && n != null -> listOf("status().is(${n.toInt()})")
                    op == "ne" && n != null -> listOf("status().not(${n.toInt()})")
                    op in setOf("gt", "gte", "lt", "lte") && n != null -> listOf("status().$op(${n.toInt()})")
                    op == "in" -> listOf("status().in(${v.orEmpty().split(',').joinToString(", ") { it.trim().toIntOrNull()?.toString() ?: throw Unsupported("status list needs numbers") }})")
                    else -> throw Unsupported("operator '$op' for a status")
                }
            }
            "header" -> { need(op !in setOf("gt", "gte", "lt", "lte"), "numeric comparison of a header"); listOf(on("header(${str(a.path ?: throw Unsupported("no header name"))})", true)) }
            "jsonpath" -> listOf(on("jsonPath(${str(a.path ?: throw Unsupported("no path"))})", false))
            "bodycontains" -> listOf("substring(${str(v)}).${if (op == "notContains" || op == "ne") "notExists" else "exists"}()")
            else -> throw Unsupported("assertion type '${a.type}'")
        }
    }

    // ---- JMeter (.jmx elements; the template indents them) -------------------------------------------------------------

    private fun xml(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
    private fun rx(s: String) = s.replace(Regex("""[.+*?^${'$'}()\[\]{}|\\]""")) { "\\" + it.value }

    private fun responseAssertion(testName: String, field: String, type: Int, pattern: String): String =
        "<ResponseAssertion guiclass=\"AssertionGui\" testclass=\"ResponseAssertion\" testname=\"${xml(testName)}\" enabled=\"true\">" +
            "<collectionProp name=\"Asserion.test_strings\"><stringProp name=\"1\">${xml(pattern)}</stringProp></collectionProp>" +
            "<stringProp name=\"Assertion.custom_message\"></stringProp><stringProp name=\"Assertion.test_field\">$field</stringProp>" +
            "<boolProp name=\"Assertion.assume_success\">false</boolProp><intProp name=\"Assertion.test_type\">$type</intProp></ResponseAssertion><hashTree/>"

    private fun jsonAssertion(testName: String, path: String, expected: String?, validate: Boolean, invert: Boolean, regex: Boolean): String =
        "<JSONPathAssertion guiclass=\"JSONPathAssertionGui\" testclass=\"JSONPathAssertion\" testname=\"${xml(testName)}\" enabled=\"true\">" +
            "<stringProp name=\"JSON_PATH\">${xml(path)}</stringProp><stringProp name=\"EXPECTED_VALUE\">${xml(expected.orEmpty())}</stringProp>" +
            "<boolProp name=\"JSONVALIDATION\">$validate</boolProp><boolProp name=\"EXPECT_NULL\">false</boolProp><boolProp name=\"INVERT\">$invert</boolProp>" +
            "<boolProp name=\"ISREGEX\">$regex</boolProp></JSONPathAssertion><hashTree/>"

    private fun jmeter(type: String, a: Assertion): List<String>? {
        val op = a.op; val v = a.value; val label = describe(a)
        val n = num(v)
        return when (type) {
            "status" -> {
                val c = classRe.find(v.orEmpty().trim())
                when {
                    c != null -> listOf(responseAssertion(label, "Assertion.response_code", if (op == "ne") 6 else 2, "^${c.groupValues[1]}\\d\\d$"))
                    op == "eq" && n != null -> listOf(responseAssertion(label, "Assertion.response_code", 2, "^${n.toInt()}$"))
                    op == "ne" && n != null -> listOf(responseAssertion(label, "Assertion.response_code", 6, "^${n.toInt()}$"))
                    op == "in" -> listOf(responseAssertion(label, "Assertion.response_code", 2, "^(" + v.orEmpty().split(',').joinToString("|") { rx(it.trim()) } + ")$"))
                    else -> throw Unsupported("operator '$op' for a status")
                }
            }
            "header" -> {
                val name = a.path ?: throw Unsupported("no header name")
                when (op) {
                    "exists" -> listOf(responseAssertion(label, "Assertion.response_headers", 2, "(?mi)^${rx(name)}:"))
                    "notExists" -> listOf(responseAssertion(label, "Assertion.response_headers", 6, "(?mi)^${rx(name)}:"))
                    "eq" -> listOf(responseAssertion(label, "Assertion.response_headers", 2, "(?mi)^${rx(name)}:\\s*${rx(v.orEmpty())}\\s*$"))
                    "contains" -> listOf(responseAssertion(label, "Assertion.response_headers", 2, "(?mi)^${rx(name)}:.*${rx(v.orEmpty())}"))
                    "matches" -> listOf(responseAssertion(label, "Assertion.response_headers", 2, "(?mi)^${rx(name)}:.*${v.orEmpty()}"))
                    else -> throw Unsupported("operator '$op' for a header")
                }
            }
            "jsonpath" -> {
                val path = a.path ?: throw Unsupported("no path")
                when (op) {
                    "exists" -> listOf(jsonAssertion(label, path, null, false, false, false))
                    "notExists" -> listOf(jsonAssertion(label, path, null, false, true, false))
                    "eq" -> listOf(jsonAssertion(label, path, v, true, false, false))
                    "ne" -> listOf(jsonAssertion(label, path, v, true, true, false))
                    "matches" -> listOf(jsonAssertion(label, path, v, true, false, true))
                    "contains" -> listOf(jsonAssertion(label, path, ".*" + rx(v.orEmpty()) + ".*", true, false, true))
                    "startsWith" -> listOf(jsonAssertion(label, path, rx(v.orEmpty()) + ".*", true, false, true))
                    "endsWith" -> listOf(jsonAssertion(label, path, ".*" + rx(v.orEmpty()), true, false, true))
                    else -> throw Unsupported("operator '$op' for a JSONPath")
                }
            }
            "bodycontains" -> listOf(responseAssertion(label, "Assertion.response_data", if (op == "notContains" || op == "ne") 20 else 16, v.orEmpty()))
            "body" -> when (op) {
                "eq" -> listOf(responseAssertion(label, "Assertion.response_data", 8, v.orEmpty()))
                "contains" -> listOf(responseAssertion(label, "Assertion.response_data", 16, v.orEmpty()))
                "matches" -> listOf(responseAssertion(label, "Assertion.response_data", 2, v.orEmpty()))
                else -> throw Unsupported("operator '$op' for the body")
            }
            "responsetime" -> {
                need(op == "lt" || op == "lte", "only an upper bound can be a duration assertion")
                listOf("<DurationAssertion guiclass=\"DurationAssertionGui\" testclass=\"DurationAssertion\" testname=\"${xml(label)}\" enabled=\"true\"><stringProp name=\"DurationAssertion.duration\">${n?.toLong() ?: throw Unsupported("needs a number")}</stringProp></DurationAssertion><hashTree/>")
            }
            else -> throw Unsupported("assertion type '${a.type}'")
        }
    }
}
