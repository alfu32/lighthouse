package lh.report

/**
 * Test Anything Protocol, version 13. One test point per assertion; a request without assertions is one point
 * (ok unless it errored); a request error is its own failing point. YAML diagnostics carry the failure message.
 */
class TapReporter : Reporter {
    override val id = "tap"
    override val fileExtension = "tap"

    override fun render(report: RunReport): String {
        val lines = ArrayList<String>()
        var n = 0
        fun point(ok: Boolean, description: String, message: String? = null) {
            n++
            lines += "${if (ok) "ok" else "not ok"} $n - ${escape(description)}"
            if (!ok && !message.isNullOrBlank()) {
                lines += "  ---"
                lines += "  message: ${yamlString(message)}"
                lines += "  ..."
            }
        }
        for (item in report.items) {
            val prefix = buildString {
                if (report.items.any { it.iteration > 1 }) append("[iteration ${item.iteration}] ")
                item.folder?.takeIf { it.isNotEmpty() }?.let { append(it).append(" / ") }
                append(item.name)
            }
            if (item.error != null) point(false, "$prefix: request", item.error)
            else if (item.tests.isEmpty()) point(true, "$prefix${item.status?.let { " ($it)" } ?: ""}")
            item.tests.forEach { t -> point(t.passed, "$prefix: ${t.name}", t.message) }
        }
        return buildString {
            append("TAP version 13\n")
            append("1..").append(n).append('\n')
            lines.forEach { append(it).append('\n') }
            report.tlsWarning?.let { append("# ").append(it).append('\n') }
            append("# ").append(report.name).append(": ").append(if (report.passed) "passed" else "failed").append('\n')
        }
    }

    // '#' starts a directive in a test line
    private fun escape(s: String) = s.replace("\\", "\\\\").replace("#", "\\#").replace("\r", " ").replace("\n", " ")
    private fun yamlString(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\r", "").replace("\n", "\\n") + "\""
}
