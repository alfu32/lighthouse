package lh.app.vm

import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import lh.mock.LogEntry
import lh.mock.MockManager
import lh.mock.MockState
import lh.mock.MockStartException
import lh.mock.MockStatus
import java.nio.file.Files
import java.nio.file.Path
import kotlin.streams.asSequence

/** A `*.mock.yaml` found in the workspace, with its live status once it was started. */
data class MockRow(val file: Path, val relative: String, val name: String, val status: MockStatus?) {
    val running: Boolean get() = status?.state == MockState.RUNNING
    val state: String get() = status?.state?.name?.lowercase() ?: "stopped"
    val url: String? get() = status?.baseUrl.takeIf { running }
}

/**
 * Mock servers in the desktop app (FR-MOCK-*): lists the `*.mock.yaml` files of a collection, starts and stops them through the
 * shared [MockManager], and exposes the request log of the selected mock. Plain Kotlin: no Swing.
 */
class MockModel(private val controller: AppController, private val managerFactory: () -> MockManager = { defaultManager(controller) }) : AutoCloseable {
    private val manager: MockManager by lazy(managerFactory)
    private val _rows = MutableStateFlow<List<MockRow>>(emptyList())
    val rows: StateFlow<List<MockRow>> = _rows
    private val _selected = MutableStateFlow<String?>(null)
    val selected: StateFlow<String?> = _selected
    private val _log = MutableStateFlow<List<LogEntry>>(emptyList())
    /** Request log of the selected mock, newest last. */
    val log: StateFlow<List<LogEntry>> = _log
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message
    private var logJob: Job? = null
    private var root: Path? = null

    /** Scans [root] for mock definitions (not in `.git`, `node_modules` or `.lighthouse`). */
    fun scan(root: Path?) {
        this.root = root
        val files = if (root == null || !Files.isDirectory(root)) emptyList() else Files.walk(root, 6).use { s ->
            s.asSequence().filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".mock.yaml") }
                .filter { p -> root.relativize(p).none { seg -> seg.toString() in setOf(".git", "node_modules", ".lighthouse") } }
                .sorted().toList()
        }
        val statuses = runCatching { manager.statuses() }.getOrDefault(emptyList())
        _rows.value = files.map { f -> rowFor(root!!, f, statuses) }
        if (_selected.value == null || _rows.value.none { it.relative == _selected.value }) select(_rows.value.firstOrNull()?.relative)
    }

    private fun rowFor(root: Path, f: Path, statuses: List<MockStatus>): MockRow {
        val abs = f.toAbsolutePath().normalize()
        val st = statuses.firstOrNull { it.source == abs }
        return MockRow(abs, root.relativize(f).toString().replace('\\', '/'), st?.name ?: f.fileName.toString().removeSuffix(".mock.yaml"), st)
    }

    /** Re-reads statuses (request counters change without events); cheap, call it from a timer. */
    fun refresh() {
        val r = root ?: return
        val statuses = runCatching { manager.statuses() }.getOrDefault(emptyList())
        _rows.update { rows -> rows.map { rowFor(r, it.file, statuses) } }
    }

    fun select(relative: String?) {
        _selected.value = relative
        logJob?.cancel()
        _log.value = emptyList()
        val row = _rows.value.firstOrNull { it.relative == relative }
        val name = row?.status?.name ?: return
        attachLog(name)
    }

    private fun attachLog(name: String) {
        logJob?.cancel()
        logJob = controller.scope.launch {
            runCatching { manager.log(name).entries.collect { _log.value = it } }
        }
    }

    fun start(relative: String): Boolean {
        val row = _rows.value.firstOrNull { it.relative == relative } ?: return false
        return try {
            val st = manager.start(row.file)
            _message.value = "Started '${st.name}' at ${st.baseUrl}"
            refresh()
            if (_selected.value == relative) attachLog(st.name)
            true
        } catch (e: MockStartException) {
            _message.value = e.message + (e.suggestedPort?.let { "\nPort $it is free." } ?: "")
            false
        } catch (e: Exception) { _message.value = e.message ?: e.toString(); false }
    }

    fun stop(relative: String): Boolean {
        val name = _rows.value.firstOrNull { it.relative == relative }?.status?.name ?: return false
        return try { manager.stop(name); _message.value = "Stopped '$name'"; refresh(); true } catch (e: Exception) { _message.value = e.message; false }
    }

    /**
     * "Mock from examples": builds a mock from the saved examples of [source] (a collection folder, or an OpenAPI / Postman /
     * Insomnia file; null = the open collection), the same code as `lh mock generate`, and writes it into the open collection as
     * `<name>.mock.yaml` (a free name: an existing file is never overwritten). The new mock is listed and selected.
     * Returns the file, or null with [message] explaining why nothing was written.
     */
    fun mockFromExamples(source: Path? = null): Path? {
        val r = root ?: run { _message.value = "Open a collection first: the mock file is written into it."; return null }
        val src = source ?: r
        return try {
            val base = (if (Files.isDirectory(src)) src.fileName?.toString() else src.fileName?.toString()?.substringBeforeLast('.'))
                ?.takeIf { it.isNotBlank() } ?: "examples"
            var out = r.resolve("mocks").resolve("$base-examples.mock.yaml")
            var n = 2
            while (Files.exists(out)) out = r.resolve("mocks").resolve("$base-examples-$n.mock.yaml").also { n++ }
            val g = lh.mock.ExampleCollections.generate(src, out)
            _message.value = "Wrote ${r.relativize(g.file).toString().replace('\\', '/')} (${g.routes} route(s))" + (if (g.skipped.isEmpty()) "" else ". Left out: ${g.skipped.size} (${g.skipped.first()})")
            scan(r)
            select(r.relativize(g.file).toString().replace('\\', '/'))
            g.file
        } catch (e: lh.mock.ExampleSourceException) { _message.value = e.message; null
        } catch (e: java.io.IOException) { _message.value = "Cannot write the mock: ${e.message}"; null
        } catch (e: Exception) { _message.value = "Cannot read $src: ${e.message ?: e.javaClass.simpleName}"; null }
    }

    fun clearLog() { _selected.value?.let { rel -> _rows.value.firstOrNull { it.relative == rel }?.status?.name }?.let { runCatching { manager.log(it).clear() } }; _log.value = emptyList() }

    fun stopAll() { runCatching { manager.stopAll() }; refresh() }

    override fun close() { logJob?.cancel(); runCatching { manager.close() } }

    companion object {
        /** JS route handlers need the script engine, which only runs for trusted collections. */
        fun defaultManager(controller: AppController): MockManager =
            MockManager(scriptEngine = controller.scripts.engine().takeIf { controller.settings.value.trustedCollections.isNotEmpty() })
    }
}
