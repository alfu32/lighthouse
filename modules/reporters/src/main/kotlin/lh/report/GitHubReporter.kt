package lh.report

/**
 * GitHub Actions workflow commands: one `::error` annotation per failed assertion or request error, a `::notice` summary.
 * Print it to stdout of a workflow step (`lh run ... --reporter github`). Values are escaped as the runner requires.
 */
class GitHubReporter : Reporter {
    override val id = "github"
    override val fileExtension = "txt"

    override fun render(report: RunReport): String = buildString {
        for (item in report.items) {
            val where = listOfNotNull(item.folder?.takeIf { it.isNotEmpty() }, item.name).joinToString(" / ") + if (item.iteration > 1) " [#${item.iteration}]" else ""
            item.error?.let { append("::error title=").append(prop("$where: request failed")).append("::").append(data(it)).append('\n') }
            item.tests.filter { !it.passed }.forEach { t ->
                append("::error title=").append(prop("$where: ${t.name}")).append("::").append(data(t.message ?: "assertion failed")).append('\n')
            }
        }
        report.tlsWarning?.let { append("::warning title=Lighthouse::").append(data(it.removePrefix("WARNING: "))).append('\n') }
        val summary = "${report.name}: ${report.items.size} request(s), ${report.totalTests - report.failedTests}/${report.totalTests} assertion(s) passed, ${report.erroredItems} request error(s), ${report.durationMs} ms"
        append(if (report.passed) "::notice title=Lighthouse::" else "::error title=Lighthouse::").append(data(summary)).append('\n')
    }

    private fun data(s: String) = s.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")
    private fun prop(s: String) = data(s).replace(":", "%3A").replace(",", "%2C")
}
