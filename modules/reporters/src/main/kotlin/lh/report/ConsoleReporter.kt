package lh.report

/** Human readable output. [ansi] adds colors (off for CI logs/files). */
class ConsoleReporter(private val ansi: Boolean = false) : Reporter {
    override val id = "console"
    override val fileExtension = "txt"

    private fun c(code: String, s: String) = if (ansi) "\u001b[${code}m$s\u001b[0m" else s

    override fun render(report: RunReport): String = buildString {
        append(c("1", report.name)); report.environment?.let { append("  (env: $it)") }; append('\n')
        var lastFolder: String? = null
        for (i in report.items) {
            if (i.folder != lastFolder && i.folder != null) append("\n").append(c("1", i.folder)).append('\n')
            lastFolder = i.folder
            val mark = if (i.passed) c("32", "✓") else c("31", "✗")
            val iter = if (report.items.any { it.iteration > 1 }) " [#${i.iteration}]" else ""
            val st = i.status?.let { "$it ${i.statusText.orEmpty()}".trim() } ?: "no response"
            append("  $mark ${i.name}$iter  ($st, ${i.durationMs} ms)\n")
            i.error?.let { append("      ").append(c("31", "error: $it")).append('\n') }
            for (t in i.tests) {
                append("      ${if (t.passed) c("32", "✓") else c("31", "✗")} ${t.name}")
                if (!t.passed && t.message != null) append(" — ${t.message}")
                append('\n')
            }
            if (i.messagesIn + i.messagesOut > 0) {
                append("      ${i.messagesIn} message(s) received, ${i.messagesOut} sent\n")
                i.messages.take(CONSOLE_MESSAGES).forEach { m ->
                    val text = if (m.encoding == "text") m.data.replace("\n", "\\n").replace("\r", "") else "<${m.sizeBytes} bytes binary>"
                    append("      ${if (m.incoming) "<-" else "->"} ${if (text.length > 100) text.take(97) + "..." else text}\n")
                }
                if (i.messages.size > CONSOLE_MESSAGES) append("      ... ${i.messages.size - CONSOLE_MESSAGES} more (see the json report)\n")
            }
            // script console output: marked with its level and source, under the request it belongs to (multi-line text stays indented)
            i.logs.forEach { l -> append("      > ${l.removePrefix("[console] ").let { t -> lh.script.ConsoleLine.display(t, "        ") ?: l }}\n") }
        }
        append("\n")
        append("Requests: ${report.items.size}  Tests: ${report.totalTests}  ")
        append(if (report.failedTests == 0) c("32", "failed: 0") else c("31", "failed: ${report.failedTests}"))
        append("  Errors: ${report.erroredItems}  Time: ${report.durationMs} ms\n")
        report.tlsWarning?.let { append(c("33", it)).append('\n') }
        append(if (report.passed) c("32", "PASS") else c("31", "FAIL")).append('\n')
    }

    private companion object { const val CONSOLE_MESSAGES = 10 }
}
