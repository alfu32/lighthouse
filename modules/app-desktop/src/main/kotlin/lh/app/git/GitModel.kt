package lh.app.git

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import lh.git.BranchInfo
import lh.git.ChangeKind
import lh.git.CommitInfo
import lh.git.FieldChange
import lh.git.GitException
import lh.git.GitIgnore
import lh.git.GitService
import lh.git.GitStatus
import lh.git.MergeKind
import lh.git.RequestMergeResult
import lh.git.Resolution
import lh.git.Side
import java.nio.file.Path

/** Everything the Git view shows besides the selected file. */
data class GitUiState(
    val root: Path? = null,
    val hasRepo: Boolean = false,
    val status: GitStatus? = null,
    val branches: List<BranchInfo> = emptyList(),
    val stashCount: Int = 0,
    /** `.gitignore` entries Lighthouse wants (secrets, history DB, token cache) that are not there yet. */
    val gitignoreMissing: List<String> = emptyList(),
    val busy: String? = null,
    val message: String? = null,
    val error: String? = null,
)

/** The file picked in the change lists and what to show for it. */
data class GitSelection(
    val path: String,
    val staged: Boolean,
    val text: String,
    /** Field-level diff of a request file; null when the file is not a request (or could not be parsed). */
    val fields: List<FieldChange>?,
    val history: List<CommitInfo>,
    /** For a conflicted file: the field-level merge; its [RequestMergeResult.conflicts] are the fields to decide. */
    val merge: RequestMergeResult? = null,
    val conflicted: Boolean = false,
)

/**
 * Git for the active collection folder (FR-GIT-01..05). Plain Kotlin, no Swing: state is in [StateFlow]s, actions run on [scope]
 * one at a time and return their [Job] so tests can join. Credentials are never stored here; see [lh.git.GitCredentials].
 */
class GitModel(
    private val serviceFactory: (Path) -> GitService? = { GitService.find(it) },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : AutoCloseable {
    private val _state = MutableStateFlow(GitUiState())
    val state: StateFlow<GitUiState> = _state
    private val _selection = MutableStateFlow<GitSelection?>(null)
    val selection: StateFlow<GitSelection?> = _selection
    private val _history = MutableStateFlow<List<CommitInfo>>(emptyList())
    /** History of the whole branch (newest first). */
    val history: StateFlow<List<CommitInfo>> = _history
    private val _decorations = MutableStateFlow<Map<String, ChangeKind>>(emptyMap())
    /** Workspace-relative path -> change, for decorating the request tree. Empty without a repository. */
    val decorations: StateFlow<Map<String, ChangeKind>> = _decorations

    private val lock = Mutex()
    private var service: GitService? = null
    private var wanted: Pair<String, Boolean>? = null
    private var poller: Job? = null

    // ---- lifecycle -------------------------------------------------------------------------

    /** Points the model at [root] (the active collection folder) or at nothing. Detects the repository. */
    fun setRoot(root: Path?): Job = scope.launch {
        lock.withLock {
            if (root == _state.value.root && service != null) return@withLock
            service?.close(); service = null
            _selection.value = null; wanted = null
            _state.value = GitUiState(root = root)
            if (root != null && java.nio.file.Files.isDirectory(root)) service = runCatching { serviceFactory(root) }.getOrNull()
            reload()
        }
    }

    /** Re-reads status, branches and the selected diff (cheap enough to call every few seconds). */
    fun refresh(): Job = scope.launch { lock.withLock { reload() } }

    /** Refreshes every [intervalMs] while the model lives; the first call wins. */
    fun startPolling(intervalMs: Long = 10_000) {
        if (poller?.isActive == true) return
        poller = scope.launch { while (true) { delay(intervalMs); if (service != null) lock.withLock { reload() } } }
    }

    override fun close() { poller?.cancel(); scope.cancel(); service?.close(); service = null }

    private fun reload() {
        val svc = service
        val root = _state.value.root
        if (svc == null) {
            _state.update { it.copy(hasRepo = false, status = null, branches = emptyList(), stashCount = 0, gitignoreMissing = emptyList(), busy = null) }
            _decorations.value = emptyMap(); _selection.value = null; _history.value = emptyList()
            return
        }
        try {
            val st = svc.status()
            val missing = root?.let { GitIgnore.missing(it.resolve(".gitignore")) }.orEmpty()
            _state.update { it.copy(hasRepo = true, status = st, branches = runCatching { svc.branches() }.getOrDefault(emptyList()), stashCount = runCatching { svc.stashes().size }.getOrDefault(0), gitignoreMissing = missing, busy = null) }
            _decorations.value = st.files.associate { it.path to it.effective }
            _history.value = svc.log(60)
            wanted?.let { (p, staged) -> if (st.files.any { it.path == p }) loadSelection(svc, p, staged) else { wanted = null; _selection.value = null } }
        } catch (e: GitException) {
            _state.update { it.copy(error = e.message, busy = null) }
        }
    }

    private fun loadSelection(svc: GitService, path: String, staged: Boolean) {
        val conflicted = _state.value.status?.conflicts?.any { it.path == path } == true
        _selection.value = if (conflicted) {
            val t = svc.threeWay(path)
            GitSelection(path, false, t.working.orEmpty(), null, emptyList(), svc.requestMerge(path), true)
        } else GitSelection(path, staged, svc.diff(path, staged), svc.semanticDiff(path, staged), svc.log(30, path))
    }

    /** Runs [block] on the repository, one action at a time; shows [label] while busy and the error if it throws. */
    private fun act(label: String, success: String? = null, block: (GitService) -> String?): Job = scope.launch {
        lock.withLock {
            val svc = service ?: return@withLock
            _state.update { it.copy(busy = label, error = null, message = null) }
            val msg = try { block(svc) ?: success } catch (e: GitException) { _state.update { it.copy(error = e.message) }; null }
            reload()
            if (msg != null) _state.update { it.copy(message = msg) }
        }
    }

    // ---- actions ---------------------------------------------------------------------------

    /** Selects a file to inspect; `null` clears it. */
    fun select(path: String?, staged: Boolean = false): Job = scope.launch {
        lock.withLock {
            val svc = service ?: return@withLock
            if (path == null) { wanted = null; _selection.value = null; return@withLock }
            wanted = path to staged
            runCatching { loadSelection(svc, path, staged) }.onFailure { e -> _state.update { it.copy(error = e.message) } }
        }
    }

    /** `git init` in the folder and the Lighthouse `.gitignore` entries, so secrets are never committed (FR-GIT-05). */
    fun initRepository(): Job = scope.launch {
        lock.withLock {
            val root = _state.value.root ?: return@withLock
            try {
                GitIgnore.ensure(root)
                service?.close(); service = GitService.init(root)
                _state.update { it.copy(message = "Initialized a Git repository on branch main", error = null) }
            } catch (e: GitException) { _state.update { it.copy(error = e.message) } }
            reload()
        }
    }

    fun addGitignoreEntries(): Job = act("gitignore") { _ ->
        val root = _state.value.root ?: return@act null
        val added = GitIgnore.ensure(root)
        if (added.isEmpty()) "`.gitignore` is already complete" else "Added ${added.joinToString()} to .gitignore"
    }

    fun stage(paths: Collection<String>) = act("stage") { it.stage(paths); null }
    fun stageAll() = act("stage all") { it.stageAll(); null }
    fun unstage(paths: Collection<String>) = act("unstage") { it.unstage(paths); null }
    fun unstageAll() = act("unstage all") { svc -> svc.unstage(svc.status().stagedFiles.map { it.path }); null }
    fun discard(paths: Collection<String>) = act("discard", "Discarded ${paths.size} file(s)") { it.discard(paths); null }

    fun commit(message: String, amend: Boolean = false) = act("commit") { svc ->
        val c = svc.commit(message, amend)
        _selection.value = null; wanted = null
        (if (amend) "Amended" else "Committed") + " ${c.shortId}: ${c.summary}"
    }

    fun switchBranch(name: String) = act("switch to $name", "On branch $name") { it.switchTo(name); null }
    fun createBranch(name: String) = act("create $name", "Created and switched to $name") { it.createBranch(name); null }
    fun deleteBranch(name: String, force: Boolean = false) = act("delete $name", "Deleted branch $name") { it.deleteBranch(name, force); null }

    fun fetch() = act("fetch") { svc -> svc.fetch().let { if (it.updatedRefs.isEmpty()) "Already up to date" else "Fetched ${it.updatedRefs.size} ref(s)" } }

    fun pull() = act("pull") { svc ->
        val r = svc.pull()
        when (r.kind) {
            MergeKind.UP_TO_DATE -> "Already up to date"
            MergeKind.FAST_FORWARD, MergeKind.MERGED -> "Pulled"
            MergeKind.CONFLICTS -> "Pull stopped: resolve ${r.conflicts.size} conflicted file(s) and commit"
            else -> throw GitException("pull: ${r.kind.name.lowercase()} ${r.message}".trim())
        }
    }

    fun push() = act("push") { svc ->
        val r = svc.push()
        if (!r.ok) throw GitException("push rejected: ${r.message.ifBlank { r.updates.joinToString() }}. Pull first, then push again.")
        "Pushed"
    }

    fun stash() = act("stash") { if (it.stash()) "Stashed local changes" else "Nothing to stash" }
    fun stashPop() = act("pop stash", "Applied the latest stash") { it.applyStash(0, drop = true); null }

    fun merge(branch: String) = act("merge $branch") { svc ->
        val r = svc.merge(branch)
        when (r.kind) {
            MergeKind.UP_TO_DATE -> "Already up to date"
            MergeKind.CONFLICTS -> "Merge stopped: resolve ${r.conflicts.size} conflicted file(s) and commit"
            else -> if (r.ok) "Merged $branch" else throw GitException("merge: ${r.kind.name.lowercase()} ${r.message}".trim())
        }
    }

    fun abortMerge() = act("abort merge", "Merge aborted") { it.abortMerge(); null }

    /** Resolves a conflicted file with one side. */
    fun resolve(path: String, side: Side) = act("resolve", "Resolved $path") { it.resolve(path, if (side == Side.OURS) Resolution.Ours else Resolution.Theirs); null }

    /** Merges a conflicted request field by field; [picks] decides the fields both sides changed (ours wins when not given). */
    fun mergeFields(path: String, picks: Map<String, Side>) = act("merge fields") { svc ->
        val result = svc.requestMerge(path, picks) ?: throw GitException("merge: $path is not a request file that can be merged by field")
        val full = result.conflicts.all { it.path in picks }
        if (full) { svc.resolve(path, Resolution.Text(result.yaml ?: throw GitException("merge: no result"))); "Merged $path" }
        else "${result.conflicts.size} field(s) still need a choice"
    }

    // ---- display helpers -------------------------------------------------------------------

    /** `main ↑1 ↓2 · 3 changed` for the status bar; empty without a repository. */
    fun statusLine(): String {
        val st = _state.value.status ?: return ""
        val head = st.branch ?: st.headId?.take(7)?.let { "detached $it" } ?: "no commits"
        val sync = buildString { if (st.ahead > 0) append(" ↑${st.ahead}"); if (st.behind > 0) append(" ↓${st.behind}") }
        val n = st.files.size
        return head + sync + (if (st.merging) " · merging" else "") + (if (n > 0) " · $n changed" else "")
    }
}
