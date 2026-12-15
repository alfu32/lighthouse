package lh.app.proto

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import lh.app.vm.AppController
import lh.app.vm.RequestTabModel
import lh.exec.ResolvedRequest
import lh.runner.Runner

/**
 * Scripts of an interactive session (WebSocket, SSE), no Swing. With "Run scripts in session" on, connecting first runs the
 * request's pre-request scripts through the runner (so headers, URL and variables they set apply, exactly as in a send) and every
 * received message then runs its post-response and test scripts with that message as the response ([Runner.SessionScripts]).
 * Console output, test results and errors are collected in [log], one line each.
 *
 * Only trusted collections run scripts; an untrusted one is asked once (like a send) and otherwise the log says scripts were skipped.
 */
class SessionScriptState(private val controller: AppController, private val tab: RequestTabModel) {
    private var override: Boolean? = null
    private val _log = MutableStateFlow<List<String>>(emptyList())
    /** Script console lines, test results and errors of this session, in order. */
    val log: StateFlow<List<String>> = _log
    @Volatile private var hook: Runner.SessionScripts? = null

    /** The checkbox: on by default when the request (or its folders and collection) has scripts, until the user decides. */
    var enabled: Boolean
        get() = override ?: controller.hasScripts(tab)
        set(v) { override = v }

    fun clear() { _log.value = emptyList() }

    private fun add(lines: List<String>) { if (lines.isNotEmpty()) _log.update { (it + lines).takeLast(MAX_LINES) } }

    /** Called when a session starts: runs the pre-request scripts while resolving (when [enabled]) and arms the per-message hook. */
    suspend fun resolve(plain: suspend (preScripts: Boolean, onLog: (String) -> Unit) -> ResolvedRequest): ResolvedRequest {
        clear(); hook = null
        if (!enabled || !controller.hasScripts(tab)) return plain(false) {}
        if (!controller.scriptsAllowed(tab)) {
            add(listOf("scripts not run: the collection is not trusted (or the script engine is unavailable)"))
            return plain(false) {}
        }
        val resolved = plain(true) { line -> add(listOf("pre-request: $line")) }
        hook = controller.sessionScripts(tab, true).takeIf { it.active }
        return resolved
    }

    /** Runs the message scripts for one received message; its output goes to [log]. */
    suspend fun onMessage(text: String, atMs: Long, index: Int) {
        val h = hook ?: return
        val r = try { h.onMessage(text, atMs) } catch (e: kotlinx.coroutines.CancellationException) { throw e
        } catch (e: Exception) { add(listOf("#$index script failed: ${ProtoRuns.oneLine(e.message ?: e.toString())}")); return }
        add(
            r.console.map { "#$index console: $it" } +
                r.tests.map { t -> "#$index " + (if (t.passed) "PASS " else "FAIL ") + t.name + (t.message?.let { ": $it" } ?: "") } +
                listOfNotNull(r.error?.let { "#$index $it" }),
        )
    }

    companion object { const val MAX_LINES = 5_000 }
}
