package lh.report

/**
 * JUnit XML (Ant/Jenkins/GitHub-compatible). One `<testsuite>` per folder (or the run name), one `<testcase>` per test;
 * a request that errored or has no tests becomes a testcase of its own so it cannot be silently lost.
 */
class JUnitReporter : Reporter {
    override val id = "junit"
    override val fileExtension = "xml"

    override fun render(report: RunReport): String = buildString {
        val suites = report.items.groupBy { it.folder ?: report.name }
        val tests = suites.values.sumOf { s -> s.sumOf { caseCount(it) } }
        val failures = report.failedTests
        val errors = report.erroredItems
        append("""<?xml version="1.0" encoding="UTF-8"?>""").append('\n')
        append("""<testsuites name="${esc(report.name)}" tests="$tests" failures="$failures" errors="$errors" time="${secs(report.durationMs)}">""").append('\n')
        report.tlsWarning?.let { append("  <!-- ").append(esc(it)).append(" -->\n") }
        for ((suite, items) in suites) {
            val sTests = items.sumOf { caseCount(it) }
            val sFail = items.sumOf { it.failedTests }
            val sErr = items.count { it.error != null }
            append("""  <testsuite name="${esc(suite)}" tests="$sTests" failures="$sFail" errors="$sErr" skipped="0" timestamp="${java.time.Instant.ofEpochMilli(report.startedAtEpochMs)}" time="${secs(items.sumOf { it.durationMs })}">""").append('\n')
            report.tlsWarning?.let { w ->
                append("    <properties><property name=\"lighthouse.warning\" value=\"").append(esc(w)).append("\"/>")
                append("<property name=\"lighthouse.tlsVerifyDisabled\" value=\"").append(items.count { it.tlsVerifyDisabled }).append("\"/></properties>\n")
            }
            for (i in items) {
                val cls = esc(listOfNotNull(suite, i.name.takeIf { i.iteration > 1 }?.let { "$it#${i.iteration}" } ?: i.name).joinToString("."))
                if (i.error != null) {
                    append("""    <testcase classname="$cls" name="${esc(i.name)}" time="${secs(i.durationMs)}"><error message="${esc(i.error)}" type="RequestError">${esc(i.error)}</error>${sysout(i)}</testcase>""").append('\n')
                    continue
                }
                if (i.tests.isEmpty()) {
                    append("""    <testcase classname="$cls" name="${esc(i.name)}" time="${secs(i.durationMs)}">${sysout(i)}</testcase>""").append('\n')
                    continue
                }
                i.tests.forEachIndexed { idx, t ->
                    append("""    <testcase classname="$cls" name="${esc(t.name)}" time="${secs(if (idx == 0) i.durationMs else 0)}">""")
                    if (!t.passed) append("""<failure message="${esc(t.message ?: "assertion failed")}" type="AssertionFailure">${esc(t.message ?: "assertion failed")}</failure>""")
                    if (idx == 0) append(sysout(i))
                    append("</testcase>\n")
                }
            }
            append("  </testsuite>\n")
        }
        append("</testsuites>\n")
    }

    private fun caseCount(i: ItemResult) = if (i.error != null || i.tests.isEmpty()) 1 else i.tests.size
    private fun secs(ms: Long) = "%.3f".format(java.util.Locale.ROOT, ms / 1000.0)
    private fun sysout(i: ItemResult): String {
        val lines = i.logs + i.messages.map { m ->
            "[message ${m.direction} +${m.atMs}ms ${m.sizeBytes}B${if (m.encoding == "base64") " base64" else ""}] ${m.data.replace("\r", "").replace("\n", "\\n")}"
        }
        return if (lines.isEmpty()) "" else "<system-out>${esc(lines.joinToString("\n"))}</system-out>"
    }

    companion object {
        /** XML 1.0 escape; strips characters illegal in XML. */
        fun esc(s: String): String = buildString {
            for (ch in s) when {
                ch == '&' -> append("&amp;"); ch == '<' -> append("&lt;"); ch == '>' -> append("&gt;")
                ch == '"' -> append("&quot;"); ch == '\'' -> append("&apos;")
                ch == '\t' || ch == '\n' || ch == '\r' || ch.code >= 0x20 && ch.code != 0xFFFE && ch.code != 0xFFFF -> append(ch)
                else -> {}
            }
        }
    }
}
