package lh.git

import org.eclipse.jgit.api.CreateBranchCommand
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.api.ListBranchCommand.ListMode
import org.eclipse.jgit.api.MergeResult
import org.eclipse.jgit.api.ResetCommand
import org.eclipse.jgit.api.errors.CheckoutConflictException
import org.eclipse.jgit.api.errors.GitAPIException
import org.eclipse.jgit.api.errors.NoHeadException
import org.eclipse.jgit.lib.BranchConfig
import org.eclipse.jgit.lib.BranchTrackingStatus
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.PersonIdent
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.revwalk.RevCommit
import org.eclipse.jgit.storage.file.FileRepositoryBuilder
import org.eclipse.jgit.transport.CredentialsProvider
import org.eclipse.jgit.transport.RemoteRefUpdate
import org.eclipse.jgit.treewalk.filter.PathFilter
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

/**
 * Git for a Lighthouse workspace folder (FR-GIT-01..05). The folder may be the repository root or a sub-folder of it; every path
 * in and out of this class is relative to the workspace folder (`/` separators), so it lines up with the collection's request paths.
 * Blocking: call from a background dispatcher. Never stores credentials.
 */
class GitService private constructor(private val git: Git, val workspace: Path, private val credentials: CredentialsProvider?) : AutoCloseable {
    private val repo: Repository get() = git.repository
    val repositoryRoot: Path = repo.workTree.toPath().toRealPath()
    /** Repository-relative prefix of the workspace folder: "" when it is the repository root, else `sub/dir/`. */
    private val prefix: String = workspace.toRealPath().let { w -> repositoryRoot.relativize(w).toString().replace('\\', '/').let { if (it.isEmpty()) "" else "$it/" } }

    private fun rp(path: String) = prefix + path.trimStart('/')
    private fun wp(repoPath: String): String? = if (prefix.isEmpty()) repoPath else repoPath.takeIf { it.startsWith(prefix) }?.removePrefix(prefix)

    override fun close() = git.close()

    private inline fun <T> op(what: String, block: () -> T): T = try { block() } catch (e: GitException) { throw e } catch (e: CheckoutConflictException) {
        throw GitException("$what: local changes would be overwritten (${e.conflictingPaths.joinToString()}). Commit, stash or discard them first.", e)
    } catch (e: GitAPIException) { throw GitException("$what: ${e.message}", e) } catch (e: IOException) { throw GitException("$what: ${e.message}", e) }
    catch (e: IllegalStateException) { throw GitException("$what: ${e.message}", e) } catch (e: IllegalArgumentException) { throw GitException("$what: ${e.message}", e) }

    // ---- status ---------------------------------------------------------------------------

    val hasCommits: Boolean get() = repo.resolve(Constants.HEAD) != null

    fun status(): GitStatus = op("status") {
        val st = git.status().call()
        val map = LinkedHashMap<String, FileChange>()
        fun put(rawPath: String, f: (FileChange) -> FileChange) { val p = wp(rawPath) ?: return; map[p] = f(map[p] ?: FileChange(p)) }
        st.added.forEach { put(it) { c -> c.copy(staged = ChangeKind.ADDED) } }
        st.changed.forEach { put(it) { c -> c.copy(staged = ChangeKind.MODIFIED) } }
        st.removed.forEach { put(it) { c -> c.copy(staged = ChangeKind.DELETED) } }
        st.modified.forEach { put(it) { c -> c.copy(unstaged = ChangeKind.MODIFIED) } }
        st.missing.forEach { put(it) { c -> c.copy(unstaged = ChangeKind.DELETED) } }
        st.untracked.forEach { put(it) { c -> c.copy(unstaged = ChangeKind.UNTRACKED) } }
        st.conflicting.forEach { put(it) { c -> c.copy(conflict = true) } }
        val full = repo.fullBranch
        val detached = full == null || !full.startsWith(Constants.R_HEADS)
        val branch = if (detached) null else Repository.shortenRefName(full)
        val tracking = branch?.let { runCatching { BranchTrackingStatus.of(repo, it) }.getOrNull() }
        GitStatus(
            branch = branch, detached = detached, headId = repo.resolve(Constants.HEAD)?.name,
            upstream = tracking?.remoteTrackingBranch?.let { Repository.shortenRefName(it) },
            ahead = tracking?.aheadCount ?: 0, behind = tracking?.behindCount ?: 0,
            state = repo.repositoryState.name, files = map.values.sortedBy { it.path },
        )
    }

    // ---- staging, commit --------------------------------------------------------------------

    fun stage(paths: Collection<String>) = op("stage") {
        for (p in paths) {
            if (Files.exists(workspace.resolve(p))) git.add().addFilepattern(rp(p)).call()
            else git.rm().setCached(true).addFilepattern(rp(p)).call()
        }
    }

    fun stageAll() = op("stage all") { git.add().addFilepattern(if (prefix.isEmpty()) "." else prefix.trimEnd('/')).call(); git.add().setUpdate(true).addFilepattern(if (prefix.isEmpty()) "." else prefix.trimEnd('/')).call() }

    fun unstage(paths: Collection<String>) = op("unstage") {
        if (hasCommits) git.reset().apply { paths.forEach { addPath(rp(it)) } }.call()
        else paths.forEach { git.rm().setCached(true).addFilepattern(rp(it)).call() }
    }

    /** Commits what is staged. During a merge, an empty [message] uses the prepared merge message. [amend] rewrites the last commit. */
    fun commit(message: String, amend: Boolean = false, author: PersonIdent? = null): CommitInfo = op("commit") {
        val st = status()
        val msg = message.ifBlank { if (st.merging) repo.readMergeCommitMsg().orEmpty() else if (amend) lastMessage() else "" }
        if (msg.isBlank()) throw GitException("commit: the message is empty")
        if (!amend && !st.merging && st.stagedFiles.isEmpty()) throw GitException("commit: nothing is staged")
        if (st.conflicts.isNotEmpty()) throw GitException("commit: resolve the conflicts in ${st.conflicts.joinToString { it.path }} first")
        val c = git.commit().setMessage(msg.trim()).setAmend(amend).setAllowEmpty(amend || st.merging).apply { author?.let { setAuthor(it) } }.call()
        c.toInfo()
    }

    private fun lastMessage(): String = repo.resolve(Constants.HEAD)?.let { org.eclipse.jgit.revwalk.RevWalk(repo).use { w -> w.parseCommit(it).fullMessage } }.orEmpty()

    /** Throws away local changes to [paths]: tracked files go back to the staged version, untracked files are deleted. */
    fun discard(paths: Collection<String>) = op("discard") {
        val byPath = status().files.associateBy { it.path }
        val restore = ArrayList<String>()
        for (p in paths) {
            val c = byPath[p] ?: continue
            when (c.unstaged) {
                ChangeKind.UNTRACKED -> Files.deleteIfExists(workspace.resolve(p))
                null -> Unit
                else -> restore += rp(p)
            }
        }
        if (restore.isNotEmpty()) git.checkout().apply { restore.forEach { addPath(it) } }.call()
    }

    // ---- branches ---------------------------------------------------------------------------

    fun branches(): List<BranchInfo> = op("branches") {
        val current = status().branch
        git.branchList().setListMode(ListMode.ALL).call().filterNot { it.name == Constants.HEAD || it.name.endsWith("/HEAD") }.map { r ->
            val remote = r.name.startsWith(Constants.R_REMOTES)
            val name = Repository.shortenRefName(r.name)
            BranchInfo(name, !remote && name == current, remote, if (remote) null else BranchConfig(repo.config, name).trackingBranch?.let { Repository.shortenRefName(it) }, r.objectId?.name)
        }.sortedWith(compareBy({ it.remote }, { it.name }))
    }

    fun createBranch(name: String, startPoint: String? = null, checkout: Boolean = true) = op("create branch") {
        if (!hasCommits) throw GitException("create branch: commit something first")
        git.branchCreate().setName(name).apply { startPoint?.let { setStartPoint(it) } }.call()
        if (checkout) switchTo(name)
    }

    /** Checks out [name]; a remote branch such as `origin/feature` becomes a tracking local branch. */
    fun switchTo(name: String) = op("switch") {
        val local = repo.findRef(Constants.R_HEADS + name)
        if (local != null) git.checkout().setName(name).call()
        else {
            val remote = repo.findRef(Constants.R_REMOTES + name) ?: throw GitException("switch: no branch called $name")
            val short = Repository.shortenRefName(remote.name).substringAfter('/')
            git.checkout().setCreateBranch(true).setName(short).setStartPoint(remote.name).setUpstreamMode(CreateBranchCommand.SetupUpstreamMode.TRACK).call()
        }
    }

    fun deleteBranch(name: String, force: Boolean = false) = op("delete branch") {
        val r = git.branchDelete().setBranchNames(name).setForce(force).call()
        if (r.isEmpty()) throw GitException("delete branch: $name was not deleted (is it checked out or unmerged? use force)")
    }

    // ---- remotes ----------------------------------------------------------------------------

    fun remotes(): List<String> = repo.remoteNames.sorted()

    fun fetch(remote: String = "origin"): FetchOutcome = op("fetch") {
        val r = git.fetch().setRemote(remote).setRemoveDeletedRefs(true).apply { credentials?.let { setCredentialsProvider(it) } }.call()
        FetchOutcome(r.trackingRefUpdates.map { "${Repository.shortenRefName(it.localName)} ${it.result.name.lowercase()}" }, r.messages.trim())
    }

    /** Fetch plus merge of the upstream branch. A conflicting pull leaves the repository in the merging state. */
    fun pull(): MergeOutcome = op("pull") {
        val r = git.pull().setRebase(false).apply { credentials?.let { setCredentialsProvider(it) } }.call()
        r.mergeResult?.let { return@op it.toOutcome() } ?: MergeOutcome(if (r.isSuccessful) MergeKind.UP_TO_DATE else MergeKind.FAILED, message = r.fetchResult?.messages.orEmpty())
    }

    /** Pushes the current branch to [remote]. With [setUpstream] the branch starts tracking it (needed the first time). */
    fun push(remote: String = "origin", setUpstream: Boolean = false): PushOutcome = op("push") {
        val branch = status().branch ?: throw GitException("push: not on a branch")
        val cmd = git.push().setRemote(remote).add(branch).apply { credentials?.let { setCredentialsProvider(it) } }
        val results = cmd.call()
        val updates = ArrayList<String>(); var ok = true; val msgs = ArrayList<String>()
        for (res in results) {
            if (res.messages.isNotBlank()) msgs += res.messages.trim()
            for (u in res.remoteUpdates) {
                updates += "${u.remoteName} ${u.status.name.lowercase()}"
                if (u.status != RemoteRefUpdate.Status.OK && u.status != RemoteRefUpdate.Status.UP_TO_DATE) { ok = false; u.message?.let { msgs += it } }
            }
        }
        if (ok && (setUpstream || BranchConfig(repo.config, branch).trackingBranch == null)) {
            repo.config.apply { setString("branch", branch, "remote", remote); setString("branch", branch, "merge", Constants.R_HEADS + branch); save() }
        }
        PushOutcome(ok, updates, msgs.joinToString("; "))
    }

    // ---- stash ------------------------------------------------------------------------------

    fun stash(message: String? = null, includeUntracked: Boolean = true): Boolean = op("stash") {
        git.stashCreate().setIncludeUntracked(includeUntracked).apply { if (!message.isNullOrBlank()) setWorkingDirectoryMessage(message) }.call() != null
    }

    fun stashes(): List<StashInfo> = op("stash list") {
        if (!hasCommits) emptyList() else git.stashList().call().mapIndexed { i, c -> StashInfo(i, c.shortMessage, c.name, Instant.ofEpochSecond(c.commitTime.toLong())) }
    }

    /** Re-applies stash [index]; with [drop] it is removed afterwards (a "pop"). */
    fun applyStash(index: Int = 0, drop: Boolean = true) = op("apply stash") {
        git.stashApply().setStashRef("stash@{$index}").call()
        if (drop) git.stashDrop().setStashRef(index).call()
    }

    fun dropStash(index: Int) = op("drop stash") { git.stashDrop().setStashRef(index).call() }

    // ---- merge and conflicts ----------------------------------------------------------------

    fun merge(branch: String): MergeOutcome = op("merge") {
        val id = repo.resolve(branch) ?: throw GitException("merge: unknown branch $branch")
        git.merge().include(id).setCommit(true).setMessage("Merge branch '$branch'").call().toOutcome()
    }

    /** Abandons a merge in progress and restores HEAD. */
    fun abortMerge() = op("abort merge") { git.reset().setMode(ResetCommand.ResetType.HARD).setRef(Constants.HEAD).call() }

    /** The three sides of a conflicted file (UTF-8 text); `null` means absent on that side. */
    fun threeWay(path: String): ThreeWayContent = op("conflict") {
        val dc = repo.readDirCache()
        var base: String? = null; var ours: String? = null; var theirs: String? = null
        val target = rp(path)
        for (i in 0 until dc.entryCount) {
            val e = dc.getEntry(i)
            if (e.pathString != target) continue
            val text = String(repo.open(e.objectId).bytes, Charsets.UTF_8)
            when (e.stage) { 1 -> base = text; 2 -> ours = text; 3 -> theirs = text }
        }
        ThreeWayContent(path, base, ours, theirs, runCatching { Files.readString(workspace.resolve(path)) }.getOrNull())
    }

    /** Field-level view of a conflicted request file; `null` when the file is not a parseable request. */
    fun requestMerge(path: String, picks: Map<String, Side> = emptyMap()): RequestMergeResult? = threeWay(path).let { RequestMerge.merge(it.base, it.ours, it.theirs, picks) }

    /** Writes the chosen content for a conflicted [path] and stages it (marks it resolved). */
    fun resolve(path: String, resolution: Resolution) = op("resolve") {
        val t = threeWay(path)
        val content = when (resolution) { Resolution.Ours -> t.ours; Resolution.Theirs -> t.theirs; is Resolution.Text -> resolution.content }
        val file = workspace.resolve(path)
        if (content == null) { Files.deleteIfExists(file); git.rm().addFilepattern(rp(path)).call() }
        else { Files.createDirectories(file.parent); Files.writeString(file, content); git.add().addFilepattern(rp(path)).call() }
    }

    /** Merges a conflicted request file field by field and, when no field conflicts, writes and stages the result. Returns the merge. */
    fun autoResolveRequest(path: String, picks: Map<String, Side> = emptyMap()): RequestMergeResult? {
        val r = requestMerge(path, picks) ?: return null
        val yaml = r.yaml
        if (r.conflicts.isEmpty() || picks.keys.containsAll(r.conflicts.map { it.path })) if (yaml != null) resolve(path, Resolution.Text(yaml))
        return r
    }

    private fun MergeResult.toOutcome(): MergeOutcome {
        val kind = when (mergeStatus) {
            MergeResult.MergeStatus.ALREADY_UP_TO_DATE -> MergeKind.UP_TO_DATE
            MergeResult.MergeStatus.FAST_FORWARD, MergeResult.MergeStatus.FAST_FORWARD_SQUASHED -> MergeKind.FAST_FORWARD
            MergeResult.MergeStatus.MERGED, MergeResult.MergeStatus.MERGED_SQUASHED, MergeResult.MergeStatus.MERGED_NOT_COMMITTED, MergeResult.MergeStatus.MERGED_SQUASHED_NOT_COMMITTED -> MergeKind.MERGED
            MergeResult.MergeStatus.CONFLICTING -> MergeKind.CONFLICTS
            MergeResult.MergeStatus.FAILED -> MergeKind.FAILED
            MergeResult.MergeStatus.ABORTED -> MergeKind.ABORTED
            else -> MergeKind.OTHER
        }
        val files = (conflicts?.keys ?: failingPaths?.keys ?: emptySet()).mapNotNull(::wp).sorted()
        return MergeOutcome(kind, files, mergeStatus.toString())
    }

    // ---- history and diff -------------------------------------------------------------------

    /** Newest first. With [path] only the commits touching that file (per-file history). */
    fun log(max: Int = 100, path: String? = null): List<CommitInfo> = op("log") {
        if (!hasCommits) return@op emptyList()
        try { git.log().setMaxCount(max).apply { path?.let { addPath(rp(it)) } }.call().map { it.toInfo() } } catch (_: NoHeadException) { emptyList() }
    }

    /** Text of [path] at [rev] (`HEAD`, a commit id, a branch), or null when it did not exist there. */
    fun contentAt(path: String, rev: String = "HEAD"): String? = op("show") {
        val id = repo.resolve("$rev:${rp(path)}") ?: return@op null
        String(repo.open(id).bytes, Charsets.UTF_8)
    }

    fun contentInIndex(path: String): String? = op("show") {
        val e = repo.readDirCache().getEntry(rp(path)) ?: return@op null
        String(repo.open(e.objectId).bytes, Charsets.UTF_8)
    }

    fun contentInWorkingTree(path: String): String? = workspace.resolve(path).takeIf { Files.isRegularFile(it) }?.let { Files.readString(it) }

    /** Unified diff of one file: [staged] compares HEAD with the index, otherwise the index with the working tree. */
    fun diff(path: String, staged: Boolean = false): String = op("diff") {
        val status = status().files.firstOrNull { it.path == path }
        if (!staged && status?.unstaged == ChangeKind.UNTRACKED) return@op syntheticAdd(path, contentInWorkingTree(path).orEmpty())
        if (staged && !hasCommits) return@op syntheticAdd(path, contentInIndex(path).orEmpty())
        val out = ByteArrayOutputStream()
        git.diff().setCached(staged).setPathFilter(PathFilter.create(rp(path))).setOutputStream(out).call()
        out.toString(Charsets.UTF_8)
    }

    private fun syntheticAdd(path: String, text: String): String {
        val lines = text.lines().let { if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it }
        return "diff --git a/$path b/$path\nnew file\n--- /dev/null\n+++ b/$path\n@@ -0,0 +1,${lines.size} @@\n" + lines.joinToString("") { "+$it\n" }
    }

    /** Field-level diff of a request file (see [RequestDiff]); null when [path] is not a parseable request on either side. */
    fun semanticDiff(path: String, staged: Boolean = false): List<FieldChange>? {
        val before = if (staged) contentAt(path, "HEAD") else (contentInIndex(path) ?: null)
        val after = if (staged) contentInIndex(path) else contentInWorkingTree(path)
        if (before == null && after == null) return null
        return RequestDiff.diffText(before, after)
    }

    private fun RevCommit.toInfo(): CommitInfo = CommitInfo(
        id = name, shortId = name.take(7), author = authorIdent.name, email = authorIdent.emailAddress,
        time = authorIdent.whenAsInstant, summary = shortMessage, message = fullMessage.trim(), parents = parents.map { it.name },
    )

    companion object {
        /** The service for the repository containing [dir] (it may be a sub-folder), or null when [dir] is not inside a Git repository. */
        fun find(dir: Path, credentials: CredentialsProvider? = GitCredentials.systemHelper()): GitService? {
            val gitDir = FileRepositoryBuilder().findGitDir(dir.toFile()).gitDir ?: return null
            val repo = FileRepositoryBuilder().setGitDir(gitDir).readEnvironment().build()
            return GitService(Git(repo), dir.toAbsolutePath().normalize(), credentials)
        }

        /** `git init` in [dir] (default branch `main`) and returns the service. */
        fun init(dir: Path, credentials: CredentialsProvider? = GitCredentials.systemHelper()): GitService {
            Files.createDirectories(dir)
            val git = try { Git.init().setDirectory(dir.toFile()).setInitialBranch("main").call() } catch (e: GitAPIException) { throw GitException("init: ${e.message}", e) }
            return GitService(git, dir.toAbsolutePath().normalize(), credentials)
        }

        fun clone(uri: String, dir: Path, credentials: CredentialsProvider? = GitCredentials.systemHelper()): GitService {
            val git = try { Git.cloneRepository().setURI(uri).setDirectory(dir.toFile()).apply { credentials?.let { setCredentialsProvider(it) } }.call() } catch (e: GitAPIException) { throw GitException("clone: ${e.message}", e) }
            return GitService(git, dir.toAbsolutePath().normalize(), credentials)
        }
    }
}
