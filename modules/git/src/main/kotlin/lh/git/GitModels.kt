package lh.git

import java.time.Instant

/** What happened to a file, in the index (staged) or in the working tree (unstaged). */
enum class ChangeKind { ADDED, MODIFIED, DELETED, RENAMED, UNTRACKED, CONFLICTED }

/** One changed path (relative to the repository root, `/` separators). */
data class FileChange(
    val path: String,
    val staged: ChangeKind? = null,
    val unstaged: ChangeKind? = null,
    val conflict: Boolean = false,
) {
    /** The single state shown in a tree decoration: conflict wins, then unstaged, then staged. */
    val effective: ChangeKind get() = if (conflict) ChangeKind.CONFLICTED else unstaged ?: staged ?: ChangeKind.MODIFIED
}

data class GitStatus(
    val branch: String?,
    val detached: Boolean,
    val headId: String?,
    val upstream: String?,
    val ahead: Int,
    val behind: Int,
    val state: String,
    val files: List<FileChange>,
) {
    val clean: Boolean get() = files.isEmpty()
    val merging: Boolean get() = state.startsWith("MERGING")
    val stagedFiles: List<FileChange> get() = files.filter { it.staged != null && !it.conflict }
    val unstagedFiles: List<FileChange> get() = files.filter { it.unstaged != null && !it.conflict }
    val conflicts: List<FileChange> get() = files.filter { it.conflict }
}

data class CommitInfo(
    val id: String,
    val shortId: String,
    val author: String,
    val email: String,
    val time: Instant,
    val summary: String,
    val message: String,
    val parents: List<String>,
)

data class BranchInfo(val name: String, val current: Boolean, val remote: Boolean, val upstream: String?, val headId: String?)

data class StashInfo(val index: Int, val message: String, val id: String, val time: Instant)

enum class MergeKind { UP_TO_DATE, FAST_FORWARD, MERGED, CONFLICTS, FAILED, ABORTED, OTHER }

data class MergeOutcome(val kind: MergeKind, val conflicts: List<String> = emptyList(), val message: String = "") {
    val ok: Boolean get() = kind == MergeKind.UP_TO_DATE || kind == MergeKind.FAST_FORWARD || kind == MergeKind.MERGED
}

data class PushOutcome(val ok: Boolean, val updates: List<String>, val message: String = "")

data class FetchOutcome(val updatedRefs: List<String>, val message: String = "")

/** The three versions of a conflicted file (stages 1, 2, 3) plus what is in the working tree now. */
data class ThreeWayContent(val path: String, val base: String?, val ours: String?, val theirs: String?, val working: String?)

sealed interface Resolution {
    data object Ours : Resolution
    data object Theirs : Resolution
    data class Text(val content: String) : Resolution
}

enum class ChangeType { ADDED, REMOVED, CHANGED }

/** One field-level difference between two versions of a request (FR-GIT-03). [path] reads like `http.headers[Accept].value`. */
data class FieldChange(val path: String, val type: ChangeType, val before: String?, val after: String?)

class GitException(message: String, cause: Throwable? = null) : Exception(message, cause)
