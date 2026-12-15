package lh.report

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import lh.exec.ExecEvent

/** One assertion/test outcome. */
data class TestCase(val name: String, val passed: Boolean, val message: String? = null)

/** Result of running one request in one iteration. [error] set when the request itself failed (not a test failure). */
data class ItemResult(
    val name: String,
    val folder: String? = null,
    val iteration: Int = 1,
    val status: Int? = null,
    val statusText: String? = null,
    val durationMs: Long = 0,
    val sizeBytes: Long? = null,
    val tests: List<TestCase> = emptyList(),
    val error: String? = null,
    val logs: List<String> = emptyList(),
) {
    val passed: Boolean get() = error == null && tests.all { it.passed }
    val failedTests: Int get() = tests.count { !it.passed }
}

data class RunReport(
    val name: String,
    val startedAtEpochMs: Long,
    val items: List<ItemResult>,
    val environment: String? = null,
) {
    val totalTests: Int get() = items.sumOf { it.tests.size }
    val failedTests: Int get() = items.sumOf { it.failedTests }
    val erroredItems: Int get() = items.count { it.error != null }
    val durationMs: Long get() = items.sumOf { it.durationMs }
    val passed: Boolean get() = items.all { it.passed }
    /** Exit code contract of FR-RUN-02: 0 pass, 1 test failures or request errors. */
    val exitCode: Int get() = if (passed) 0 else 1
}

/** Folds the [ExecEvent] stream of one request into an [ItemResult]. */
object ReportCollector {
    suspend fun collect(name: String, events: Flow<ExecEvent>, folder: String? = null, iteration: Int = 1): ItemResult {
        var status: Int? = null; var statusText: String? = null; var dur = 0L; var size: Long? = null
        var error: String? = null
        val tests = mutableListOf<TestCase>(); val logs = mutableListOf<String>()
        events.catch { error = error ?: (it.message ?: it::class.simpleName) }.collect { e ->
            when (e) {
                is ExecEvent.Response -> { status = e.response.status; statusText = e.response.statusText; dur = e.response.timings.totalMs; size = e.response.sizeBytes }
                is ExecEvent.TestResult -> tests += TestCase(e.name, e.passed, e.message)
                is ExecEvent.Log -> logs += "[${e.level}] ${e.text}"
                is ExecEvent.Failed -> error = e.error
                else -> {}
            }
        }
        return ItemResult(name, folder, iteration, status, statusText, dur, size, tests, error, logs)
    }
}

interface Reporter {
    val id: String
    val fileExtension: String
    fun render(report: RunReport): String
}
