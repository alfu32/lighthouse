package lh.app.vm

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import lh.model.KeyValue
import lh.storage.CollectionRepository
import lh.storage.Diagnostic
import lh.storage.Example
import java.nio.file.Path

/** What an example operation did: the name the example ended up with, or why nothing was written. */
sealed interface ExampleOutcome {
    data class Done(val name: String) : ExampleOutcome
    data class Refused(val message: String) : ExampleOutcome
}

/**
 * The saved examples of one request tab (FR-WS-06). Plain Kotlin: no Swing.
 *
 * The examples live next to the request file (`<request>.examples.yaml`) and are not part of the request's unsaved state: every change is
 * written at once. The tab's current collection and path are read on every call, so the model follows a request that is renamed, moved or
 * saved for the first time while the tab is open. Each change starts from what is on disk, so an examples file changed by a Git pull or an
 * import is never overwritten with a stale copy; [reload] shows such a change.
 */
class ExamplesModel(
    private val tab: RequestTabModel,
    private val repo: CollectionRepository,
    /** Called with the collection root after every write (the workspace reloads so the tree shows the new count). */
    private val onChanged: (Path) -> Unit = {},
) {
    private val _examples = MutableStateFlow<List<Example>>(emptyList())
    val examples: StateFlow<List<Example>> = _examples

    /** True once the request has a file in a collection. */
    val canStore: Boolean get() = tab.path != null && tab.collectionRoot != null

    /** File name of the examples file of this request (what the save dialog names), or null for a request that is not saved yet. */
    val fileName: String? get() = tab.path?.let { repo.examplesPath(it).substringAfterLast('/') }

    /** Reads the examples from disk (empty for a request that is not saved). Returns them. */
    @Synchronized fun reload(): List<Example> {
        val list = read()?.first.orEmpty()
        _examples.value = list
        return list
    }

    /** Why [view] cannot be saved as an example, or null when it can. */
    fun refusal(view: ResponseView?): String? = when {
        !canStore -> NOT_SAVED
        view == null -> "Send the request first."
        view.truncated || view.bodyFile != null -> "The response body was truncated, so it cannot be saved as an example."
        view.binary || view.kind.binary || view.sizeBytes > MAX_BYTES || view.bodyBytes.size > MAX_BYTES -> TEXT_ONLY
        else -> null
    }

    /** `200 OK`; `200 Response` when the server sent no reason phrase. */
    fun defaultName(view: ResponseView): String = "${view.status} ${view.statusText.trim().ifEmpty { "Response" }}"

    /** Saves [view] as a new example. A blank [name] means [defaultName]; a name already in use gets " (2)", " (3)" ... */
    @Synchronized fun add(view: ResponseView, name: String = "", dropSetCookie: Boolean = true): ExampleOutcome {
        refusal(view)?.let { return ExampleOutcome.Refused(it) }
        val (current, root, path) = readForChange() ?: return unreadable()
        val unique = uniqueName(name.trim().ifEmpty { defaultName(view) }, current.map { it.name })
        val headers = view.headersOnly
            .filter { (n, _) -> keepHeader(n, dropSetCookie) }
            .map { (n, v) -> KeyValue(n, v) }
        val example = Example(unique, view.status, headers, view.raw, view.contentType)
        return write(root, path, current + example, unique)
    }

    /** Gives the example [old] the name [new] (made unique like in [add]). Blank or unchanged names do nothing. */
    @Synchronized fun rename(old: String, new: String): ExampleOutcome {
        val (current, root, path) = readForChange() ?: return unreadable()
        val index = current.indexOfFirst { it.name == old }
        if (index < 0) { _examples.value = current; return ExampleOutcome.Refused("The example '$old' no longer exists.") }
        val wanted = new.trim()
        if (wanted.isEmpty() || wanted == old) return ExampleOutcome.Done(old)
        val unique = uniqueName(wanted, current.filterIndexed { i, _ -> i != index }.map { it.name })
        return write(root, path, current.mapIndexed { i, e -> if (i == index) e.copy(name = unique) else e }, unique)
    }

    /** Removes the example [name]; removing the last one deletes the examples file. */
    @Synchronized fun delete(name: String): ExampleOutcome {
        val (current, root, path) = readForChange() ?: return unreadable()
        if (current.none { it.name == name }) { _examples.value = current; return ExampleOutcome.Refused("The example '$name' no longer exists.") }
        return write(root, path, current.filter { it.name != name }, name)
    }

    private data class Loaded(val examples: List<Example>, val root: Path, val path: String)

    /** The examples on disk with their place; null for an unsaved request. */
    private fun read(): Pair<List<Example>, List<Diagnostic>>? {
        val root = tab.collectionRoot ?: return null
        val path = tab.path ?: return null
        val diagnostics = mutableListOf<Diagnostic>()
        return try { repo.loadExamples(root, path, diagnostics) to diagnostics }
        catch (e: Exception) { emptyList<Example>() to listOf(Diagnostic(path, e.message.orEmpty())) }
    }

    private var problem: String? = null

    private fun readForChange(): Loaded? {
        problem = null
        val root = tab.collectionRoot ?: run { problem = NOT_SAVED; return null }
        val path = tab.path ?: run { problem = NOT_SAVED; return null }
        val (list, diagnostics) = read() ?: run { problem = NOT_SAVED; return null }
        if (diagnostics.isNotEmpty()) {
            // an examples file that cannot be read must not be overwritten by a list that looks empty
            problem = "The examples file ${repo.examplesPath(path).substringAfterLast('/')} cannot be read. Fix or delete it first."
            return null
        }
        return Loaded(list, root, path)
    }

    private fun unreadable() = ExampleOutcome.Refused(problem ?: NOT_SAVED)

    private fun write(root: Path, path: String, list: List<Example>, name: String): ExampleOutcome = try {
        repo.saveExamples(root, path, list)
        _examples.value = list
        onChanged(root)
        ExampleOutcome.Done(name)
    } catch (e: Exception) {
        ExampleOutcome.Refused("Could not write the examples file: ${e.message ?: e.javaClass.simpleName}")
    }

    companion object {
        const val MAX_BYTES = 1024 * 1024
        const val NOT_SAVED = "Save the request to a collection first."
        const val TEXT_ONLY = "Only text responses up to 1 MiB can be saved as examples."

        /** Headers that describe the transfer, not the response: the body is stored decoded, so they would be wrong when replayed. */
        private val transferHeaders = setOf("content-length", "content-encoding", "transfer-encoding", "connection", "keep-alive")

        private fun keepHeader(name: String, dropSetCookie: Boolean): Boolean {
            val l = name.lowercase()
            return !(l.startsWith(":") || l in transferHeaders || (dropSetCookie && l == "set-cookie"))
        }

        /** [wanted], or "wanted (2)", "wanted (3)" ... when [taken] has it (case-insensitive, like the mock's example selection). */
        fun uniqueName(wanted: String, taken: Collection<String>): String {
            val used = taken.mapTo(HashSet()) { it.lowercase() }
            if (wanted.lowercase() !in used) return wanted
            var n = 2
            while ("$wanted ($n)".lowercase() in used) n++
            return "$wanted ($n)"
        }
    }
}
