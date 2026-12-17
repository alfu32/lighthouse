package lh.app.vm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import lh.exec.ExecEvent
import lh.report.ConsoleReporter
import lh.report.HtmlReporter
import lh.report.ItemResult
import lh.report.JUnitReporter
import lh.report.JsonReporter
import lh.report.Reporter
import lh.report.RunReport
import lh.report.TestCase
import lh.runner.AuthApplier
import lh.runner.DataFileException
import lh.runner.DataFiles
import lh.runner.Plan
import lh.runner.PlanException
import lh.runner.Planner
import lh.runner.RunEvent
import lh.runner.RunOptions
import lh.runner.Runner
import lh.storage.FolderItem
import lh.storage.Item
import lh.storage.RequestItem
import java.nio.file.Files
import java.nio.file.Path

enum class RunScope(val label: String) { COLLECTION("Whole collection"), FOLDER("Folder"), SELECTED("Selected requests") }

data class RunnerConfig(
    val root: Path? = null,
    val scope: RunScope = RunScope.COLLECTION,
    val folder: String? = null,
    val selected: Set<String> = emptySet(),
    val environment: String? = null,
    /** null = one per data row, or 1 without a data file. */
    val iterations: Int? = null,
    val dataFile: Path? = null,
    val delayMs: Long = 0,
    val bail: Boolean = false,
    val timeoutMs: Long? = null,
)

/** One finished request of a run (one row of the live results table). */
data class RunRow(
    val seq: Int,
    val iteration: Int,
    val name: String,
    val path: String,
    val folder: String?,
    val status: Int?,
    val statusText: String?,
    val durationMs: Long,
    val sizeBytes: Long?,
    val tests: List<TestCase>,
    val error: String?,
    val logs: List<String>,
    val response: ResponseView?,
) {
    val passed: Boolean get() = error == null && tests.all { it.passed }
}

sealed interface RunnerStatus {
    data object Idle : RunnerStatus
    data class Running(val iteration: Int, val iterations: Int, val current: String?, val done: Int, val total: Int = 0) : RunnerStatus
    data class Finished(val report: RunReport) : RunnerStatus
    data object Cancelled : RunnerStatus
    data class Failed(val message: String) : RunnerStatus
}

/** A request the user may tick in the runner panel. */
data class RunnableRequest(val path: String, val name: String, val folder: String, val method: String)

/** Reporter ids the runner panel exports (FR-RUN-05). */
object RunnerExports {
    val reporters: Map<String, Reporter> = linkedMapOf(
        "html" to HtmlReporter(), "json" to JsonReporter(), "junit" to JUnitReporter(), "text" to ConsoleReporter(),
    )
    fun extension(id: String) = reporters.getValue(id).fileExtension
}

/**
 * Drives the collection runner from the desktop app (FR-RUN-01..07). The same [Runner] as the CLI does the work; this class only
 * builds the plan, folds [RunEvent]s into [rows], and exports reports. Plain Kotlin: no Swing.
 */
class RunnerModel(private val controller: AppController) {
    private val _config = MutableStateFlow(RunnerConfig())
    val config: StateFlow<RunnerConfig> = _config
    private val _rows = MutableStateFlow<List<RunRow>>(emptyList())
    val rows: StateFlow<List<RunRow>> = _rows
    private val _status = MutableStateFlow<RunnerStatus>(RunnerStatus.Idle)
    val status: StateFlow<RunnerStatus> = _status
    private val _console = MutableStateFlow<List<String>>(emptyList())
    val console: StateFlow<List<String>> = _console

    @Volatile private var job: Job? = null
    val running: Boolean get() = _status.value is RunnerStatus.Running

    fun update(edit: (RunnerConfig) -> RunnerConfig) { _config.update(edit) }

    /** Points the panel at a collection; resets selections that no longer apply. */
    fun useCollection(root: Path?) {
        _config.update { if (it.root == root) it else RunnerConfig(root = root, environment = root?.let(controller.workspace::activeEnvironmentName)) }
    }

    fun requests(root: Path? = _config.value.root): List<RunnableRequest> {
        val loaded = root?.let(controller.workspace::collection)?.loaded ?: return emptyList()
        fun walk(list: List<Item>, folder: String): List<RunnableRequest> = list.flatMap { i ->
            when (i) {
                is RequestItem -> listOf(RunnableRequest(i.path, i.name, folder, i.request.http?.method ?: i.request.protocol))
                is FolderItem -> walk(i.children, i.path)
            }
        }
        return walk(loaded.items, "")
    }

    fun folders(root: Path? = _config.value.root): List<String> = root?.let(controller.workspace::folders).orEmpty()

    fun environments(root: Path? = _config.value.root): List<String> = root?.let { controller.workspace.collection(it)?.environments }.orEmpty()

    // ---- planning ---------------------------------------------------------------------------

    /** The requests the current configuration would run, in collection order. Throws [PlanException] when nothing matches. */
    fun plan(config: RunnerConfig = _config.value, only: Set<String>? = null): Plan {
        val root = config.root ?: throw PlanException("Open a collection first.")
        val loaded = controller.workspace.collection(root)?.loaded ?: throw PlanException("Collection is not open: $root")
        val collection = loaded.copy(config = controller.sessionVars.overlay(loaded.config, root.toString()))
        val all = Planner.plan(collection)
        val items = when {
            only != null -> all.items.filter { it.path in only }
            config.scope == RunScope.COLLECTION -> all.items
            config.scope == RunScope.FOLDER -> Planner.plan(collection, folder = config.folder ?: throw PlanException("Choose a folder.")).items
            else -> all.items.filter { it.path in config.selected }
        }
        if (items.isEmpty()) throw PlanException(if (config.scope == RunScope.SELECTED) "Tick at least one request." else "Nothing to run.")
        return Plan(collection, items)
    }

    // ---- running ----------------------------------------------------------------------------

    fun start(): Job = launchRun(null)

    /** Runs again only the requests that failed (error or failed test) in the last run, with the same settings. */
    fun rerunFailed(): Job {
        val failed = _rows.value.filterNot { it.passed }.map { it.path }.toSet()
        return launchRun(failed)
    }

    private fun launchRun(only: Set<String>?): Job {
        if (running) return job!!
        val cfg = _config.value
        _rows.value = emptyList(); _console.value = emptyList()
        val plan: Plan
        val data: List<Map<String, String>>
        try {
            plan = plan(cfg, only)
            data = cfg.dataFile?.let { DataFiles.load(it) }.orEmpty()
        } catch (e: PlanException) { return fail(e.message ?: "Nothing to run.")
        } catch (e: DataFileException) { return fail(e.message ?: "Bad data file.") }
        val root = cfg.root!!
        val rootKey = root.toString()
        val trustedNow = controller.isTrusted(root)
        val iterCount = cfg.iterations ?: data.size.coerceAtLeast(1)
        _status.value = RunnerStatus.Running(1, iterCount, null, 0, plan.items.size * iterCount)
        log("Running ${plan.items.size} request(s) of '${plan.collection.config.name}'" + (cfg.environment?.let { " in environment '$it'" } ?: "") + (if (data.isNotEmpty()) " with ${data.size} data row(s)" else ""))
        val j = controller.scope.launch {
            try {
                var trusted = trustedNow
                val hasScripts = plan.items.any { r -> runCatching { lh.storage.Inheritance.resolve(plan.collection, r.path) }.getOrNull()?.let { (it.preScripts + it.postScripts + it.testScripts).isNotEmpty() } == true }
                if (hasScripts && !trusted && controller.scripts.available) {
                    val ok = controller.trustPrompt?.invoke(root, plan.collection.config.name) ?: false
                    if (ok) { controller.trust(root); trusted = true }
                }
                if (hasScripts && !trusted) log("Scripts are skipped: the collection is not trusted.")
                val env = cfg.environment?.let { controller.workspace.loadEnvironment(root, it) }?.let { controller.sessionVars.overlay(it, rootKey, cfg.environment) }
                val options = RunOptions(
                    environmentName = cfg.environment, iterations = cfg.iterations, data = data, delayMs = cfg.delayMs, bail = cfg.bail,
                    timeoutMs = cfg.timeoutMs, vars = controller.sessionVars.runtime(), globals = controller.sessionVars.globals(), secretGlobals = controller.sessionVars.secretGlobalNames(),
                    scriptsTrusted = trusted && controller.scripts.available, sqlTrusted = trusted, secretProviders = controller.secrets.providers(root),
                    tlsApp = controller.tls.appLayer(), proxyOverrides = controller.proxy.overrides,
                )
                val hooks = controller.scripts.hooks { call, outcome -> controller.sessionVars.record(rootKey, cfg.environment, call, outcome) }
                val runner = Runner(controller.engines, hooks, AuthApplier(controller.oauth.runtime(controller.oauthKey(root))))
                val responses = HashMap<Pair<Int, String>, ResponseView>()
                var seq = 0
                val report = runner.run(plan, env, options) { ev -> onEvent(ev, plan, responses) { ++seq } }
                _status.value = RunnerStatus.Finished(report)
                log("Done: ${report.items.size} request(s), ${report.totalTests - report.failedTests}/${report.totalTests} tests passed, ${report.erroredItems} error(s), ${report.durationMs} ms")
            } catch (e: CancellationException) {
                _status.value = RunnerStatus.Cancelled; log("Run cancelled.")
                throw e
            } catch (e: Throwable) {
                val m = e.message ?: e.toString()
                _status.value = RunnerStatus.Failed(m); log("Run aborted: $m")
            }
        }
        job = j
        return j
    }

    private fun fail(message: String): Job {
        _status.value = RunnerStatus.Failed(message); log(message)
        return controller.scope.launch { }
    }

    private fun onEvent(ev: RunEvent, plan: Plan, responses: MutableMap<Pair<Int, String>, ResponseView>, next: () -> Int) {
        when (ev) {
            is RunEvent.IterationStarted -> _status.update { (it as? RunnerStatus.Running)?.copy(iteration = ev.iteration, iterations = ev.count) ?: it }
            is RunEvent.ItemStarted -> { _status.update { (it as? RunnerStatus.Running)?.copy(current = ev.name) ?: it }; log("▶ ${ev.name}" + if (_status.value.let { it is RunnerStatus.Running && it.iterations > 1 }) "  (iteration ${ev.iteration})" else "") }
            is RunEvent.Exec -> when (val x = ev.event) {
                is ExecEvent.Response -> responses[ev.iteration to ev.name] = ResponseViews.from(x.response)
                is ExecEvent.Log -> log("   [${x.level}] ${x.text}")
                else -> Unit
            }
            is RunEvent.ItemFinished -> {
                val r: ItemResult = ev.result
                val item = plan.items.firstOrNull { it.name == r.name && (r.folder == null || it.path.substringBeforeLast('/', "") == r.folder) } ?: plan.items.firstOrNull { it.name == r.name }
                val row = RunRow(next(), r.iteration, r.name, item?.path.orEmpty(), r.folder, r.status, r.statusText, r.durationMs, r.sizeBytes, r.tests, r.error, r.logs, responses.remove(r.iteration to r.name))
                _rows.update { it + row }
                _status.update { (it as? RunnerStatus.Running)?.copy(done = row.seq) ?: it }
                log((if (row.passed) "  ✓ " else "  ✗ ") + "${r.name}  ${r.status ?: "—"}  ${r.durationMs} ms" + (r.error?.let { "  — $it" } ?: ""))
                r.tests.filterNot { it.passed }.forEach { log("      ✗ ${it.name}" + (it.message?.let { m -> ": $m" } ?: "")) }
            }
            is RunEvent.Finished -> Unit
        }
    }

    private fun log(line: String) { _console.update { it + line } }

    fun cancel() { job?.cancel() }

    // ---- results ----------------------------------------------------------------------------

    val lastReport: RunReport? get() = (_status.value as? RunnerStatus.Finished)?.report

    val hasFailures: Boolean get() = _rows.value.any { !it.passed }

    /** Writes the last report with the reporter [id] (`html`, `json`, `junit`, `text`). Returns the written path. */
    fun export(id: String, target: Path): Path {
        val report = lastReport ?: throw IllegalStateException("There is no finished run to export.")
        val reporter = RunnerExports.reporters[id] ?: throw IllegalArgumentException("Unknown report format: $id")
        target.toAbsolutePath().parent?.let { Files.createDirectories(it) }
        Files.writeString(target, reporter.render(report))
        return target
    }

    /** Text for the details pane: request outcome, tests, logs. */
    fun details(row: RunRow): String = buildString {
        append(row.name).append("  ").append(row.status?.let { "$it ${row.statusText.orEmpty()}" } ?: "no response").append("  ").append(row.durationMs).append(" ms\n")
        row.error?.let { append("\nError: ").append(it).append('\n') }
        if (row.tests.isNotEmpty()) { append("\nTests\n"); row.tests.forEach { append(if (it.passed) "  ✓ " else "  ✗ ").append(it.name).append(it.message?.let { m -> " — $m" } ?: "").append('\n') } }
        if (row.logs.isNotEmpty()) { append("\nConsole\n"); row.logs.forEach { append("  ").append(it).append('\n') } }
    }
}
