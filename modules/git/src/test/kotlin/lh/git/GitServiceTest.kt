package lh.git

import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.LhYaml
import lh.model.Request
import lh.model.Scripts
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.PersonIdent
import org.eclipse.jgit.storage.file.WindowCacheConfig
import org.eclipse.jgit.internal.storage.file.WindowCache
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GitServiceTest {
    @TempDir lateinit var tmp: Path

    /**
     * JGit memory-maps pack files and keeps the mappings in a global cache even after a repository is closed. Windows
     * cannot delete a mapped file, so @TempDir cleanup would fail. Resetting the cache releases the mappings.
     */
    @AfterEach fun releaseJGitFileWindows() { WindowCache.reconfigure(WindowCacheConfig()) }

    private val me = PersonIdent("Test User", "test@example.com")

    private fun req(name: String, url: String = "https://api.example.com/$name", headers: List<KeyValue> = emptyList(), method: String = "GET", post: String? = null) =
        LhYaml.encodeRequest(Request(name = name, http = HttpSpec(method = method, url = url, headers = headers), scripts = Scripts(post = post)))

    private fun write(dir: Path, rel: String, text: String) { val f = dir.resolve(rel); Files.createDirectories(f.parent); Files.writeString(f, text) }

    private fun repo(name: String = "ws"): GitService = GitService.init(tmp.resolve(name), credentials = null)

    private fun GitService.commitAll(msg: String) { stageAll(); commit(msg, author = me) }

    /** A bare "remote" plus two clones (a, b) that both have `ping.req.yaml` committed and pushed. */
    private class Trio(val remote: Path, val a: GitService, val b: GitService)

    private fun trio(): Trio {
        val remote = tmp.resolve("remote.git")
        Git.init().setBare(true).setDirectory(remote.toFile()).setInitialBranch("main").call().close()
        val a = GitService.init(tmp.resolve("a"), credentials = null)
        write(a.workspace, "ping.req.yaml", req("ping", headers = listOf(KeyValue("Accept", "application/json"))))
        a.commitAll("initial")
        Git.open(a.workspace.toFile()).use { it.remoteAdd().setName("origin").setUri(org.eclipse.jgit.transport.URIish(remote.toUri().toString())).call() }
        val pushed = a.push(setUpstream = true)
        assertTrue(pushed.ok, pushed.message)
        val b = GitService.clone(remote.toUri().toString(), tmp.resolve("b"), credentials = null)
        return Trio(remote, a, b)
    }

    // ---- ignore -------------------------------------------------------------------------

    @Test
    fun `gitignore template is created and only the missing entries are appended`() {
        val dir = tmp.resolve("gi").also { Files.createDirectories(it) }
        val added = GitIgnore.ensure(dir)
        assertEquals(GitIgnore.ENTRIES, added)
        assertTrue(Files.readString(dir.resolve(".gitignore")).lines().contains("*.secrets"))
        assertEquals(emptyList(), GitIgnore.ensure(dir), "second run adds nothing")
        Files.writeString(dir.resolve(".gitignore"), "build/\n*.secrets")
        val more = GitIgnore.ensure(dir)
        assertFalse("*.secrets" in more)
        val text = Files.readString(dir.resolve(".gitignore"))
        assertTrue(text.startsWith("build/\n*.secrets\n"), text)
        assertTrue(".lighthouse/" in text)
        assertEquals(emptyList(), GitIgnore.missing(dir.resolve(".gitignore")))
    }

    @Test
    fun `ignored secrets file never shows up in the status`() {
        val git = repo()
        GitIgnore.ensure(git.workspace)
        write(git.workspace, "prod.secrets", "token=abc")
        write(git.workspace, "ping.req.yaml", req("ping"))
        val files = git.status().files.map { it.path }
        assertTrue("ping.req.yaml" in files)
        assertFalse("prod.secrets" in files)
        git.close()
    }

    // ---- local workflow -----------------------------------------------------------------

    @Test
    fun `find returns null outside a repository and detects a subfolder of one`() {
        val git = repo("outer")
        val sub = git.workspace.resolve("collections/api").also { Files.createDirectories(it) }
        GitService.find(sub, null)!!.use { s -> assertEquals(git.repositoryRoot, s.repositoryRoot) }
        git.close()
    }

    @Test
    fun `status follows the file through new, staged, committed and modified`() {
        val git = repo()
        assertTrue(git.status().clean)
        assertEquals("main", git.status().branch)
        write(git.workspace, "a.req.yaml", req("a"))
        assertEquals(ChangeKind.UNTRACKED, git.status().files.single().unstaged)
        git.stage(listOf("a.req.yaml"))
        var f = git.status().files.single()
        assertEquals(ChangeKind.ADDED, f.staged); assertNull(f.unstaged)
        git.unstage(listOf("a.req.yaml"))
        assertEquals(ChangeKind.UNTRACKED, git.status().files.single().unstaged)
        git.stage(listOf("a.req.yaml"))
        val c = git.commit("add a", author = me)
        assertEquals("add a", c.summary); assertEquals("Test User", c.author)
        assertTrue(git.status().clean)
        write(git.workspace, "a.req.yaml", req("a", url = "https://other"))
        f = git.status().files.single()
        assertEquals(ChangeKind.MODIFIED, f.unstaged); assertEquals(ChangeKind.MODIFIED, f.effective)
        Files.delete(git.workspace.resolve("a.req.yaml"))
        assertEquals(ChangeKind.DELETED, git.status().files.single().unstaged)
        git.stage(listOf("a.req.yaml"))
        assertEquals(ChangeKind.DELETED, git.status().files.single().staged)
        git.close()
    }

    @Test
    fun `commit refuses an empty message or nothing staged and amend rewrites the last commit`() {
        val git = repo()
        write(git.workspace, "a.req.yaml", req("a"))
        git.stage(listOf("a.req.yaml"))
        assertFailsWith<GitException> { git.commit("  ") }
        git.commit("first", author = me)
        assertFailsWith<GitException> { git.commit("again") }
        write(git.workspace, "b.req.yaml", req("b"))
        git.stage(listOf("b.req.yaml"))
        val amended = git.commit("first, with b", amend = true, author = me)
        assertEquals(1, git.log().size)
        assertEquals("first, with b", git.log().single().summary)
        assertEquals(amended.id, git.log().single().id)
        git.close()
    }

    @Test
    fun `discard restores modified files and deletes untracked ones`() {
        val git = repo()
        write(git.workspace, "a.req.yaml", req("a"))
        git.commitAll("a")
        val original = Files.readString(git.workspace.resolve("a.req.yaml"))
        write(git.workspace, "a.req.yaml", req("a", url = "https://changed"))
        write(git.workspace, "new.req.yaml", req("new"))
        git.discard(listOf("a.req.yaml", "new.req.yaml"))
        // Git for Windows defaults core.autocrlf=true, so the restored file may have CRLF endings: compare line-ending-neutral.
        assertEquals(original.replace("\r\n", "\n"), Files.readString(git.workspace.resolve("a.req.yaml")).replace("\r\n", "\n"))
        assertFalse(Files.exists(git.workspace.resolve("new.req.yaml")))
        assertTrue(git.status().clean)
        git.close()
    }

    @Test
    fun `branches can be created, switched and deleted and uncommitted conflicts are reported`() {
        val git = repo()
        assertFailsWith<GitException> { git.createBranch("x") }
        write(git.workspace, "a.req.yaml", req("a"))
        git.commitAll("a")
        git.createBranch("feature")
        assertEquals("feature", git.status().branch)
        write(git.workspace, "a.req.yaml", req("a", url = "https://feature"))
        git.commitAll("feature change")
        git.switchTo("main")
        assertTrue(Files.readString(git.workspace.resolve("a.req.yaml")).contains("api.example.com"))
        assertEquals(setOf("feature", "main"), git.branches().filterNot { it.remote }.map { it.name }.toSet())
        assertTrue(git.branches().single { it.name == "main" }.current)
        // dirty tree blocks a switch that would overwrite it
        write(git.workspace, "a.req.yaml", req("a", url = "https://dirty"))
        assertFailsWith<GitException> { git.switchTo("feature") }
        git.discard(listOf("a.req.yaml"))
        assertFailsWith<GitException> { git.deleteBranch("feature") }   // unmerged
        git.deleteBranch("feature", force = true)
        assertEquals(listOf("main"), git.branches().map { it.name })
        assertFailsWith<GitException> { git.switchTo("nope") }
        git.close()
    }

    @Test
    fun `log lists commits newest first and per file history filters`() {
        val git = repo()
        write(git.workspace, "a.req.yaml", req("a")); git.commitAll("add a")
        write(git.workspace, "b.req.yaml", req("b")); git.commitAll("add b")
        write(git.workspace, "a.req.yaml", req("a", url = "https://v2")); git.commitAll("change a")
        assertEquals(listOf("change a", "add b", "add a"), git.log().map { it.summary })
        assertEquals(listOf("change a", "add a"), git.log(path = "a.req.yaml").map { it.summary })
        assertEquals(1, git.log(max = 1).size)
        repo("empty").use { assertEquals(emptyList(), it.log()) }
        git.close()
    }

    @Test
    fun `stash saves local changes and pop brings them back`() {
        val git = repo()
        write(git.workspace, "a.req.yaml", req("a")); git.commitAll("a")
        write(git.workspace, "a.req.yaml", req("a", url = "https://wip"))
        write(git.workspace, "wip.req.yaml", req("wip"))
        assertTrue(git.stash("wip"))
        assertTrue(git.status().clean)
        assertEquals(1, git.stashes().size)
        assertTrue(git.stashes().single().message.contains("wip"))
        git.applyStash()
        assertTrue(Files.readString(git.workspace.resolve("a.req.yaml")).contains("https://wip"))
        assertTrue(Files.exists(git.workspace.resolve("wip.req.yaml")))
        assertEquals(0, git.stashes().size)
        git.discard(listOf("a.req.yaml", "wip.req.yaml"))
        assertTrue(git.status().clean)
        assertFalse(git.stash(), "nothing to stash returns false")
        git.close()
    }

    @Test
    fun `workspace in a sub folder of the repository sees only its own paths`() {
        val root = repo("mono")
        write(root.workspace, "other/x.txt", "x")
        write(root.workspace, "api/ping.req.yaml", req("ping"))
        root.commitAll("init")
        val ws = GitService.find(root.workspace.resolve("api"), null)!!
        write(ws.workspace, "ping.req.yaml", req("ping", url = "https://changed"))
        write(root.workspace, "other/x.txt", "changed")
        assertEquals(listOf("ping.req.yaml"), ws.status().files.map { it.path })
        assertEquals(listOf("other/x.txt", "api/ping.req.yaml").sorted(), root.status().files.map { it.path }.sorted())
        ws.stage(listOf("ping.req.yaml"))
        assertEquals(ChangeKind.MODIFIED, ws.status().files.single().staged)
        assertEquals(listOf("add ping change"), run { ws.commit("add ping change", author = me); ws.log(path = "ping.req.yaml").take(1).map { it.summary } })
        assertTrue(ws.contentAt("ping.req.yaml")!!.contains("https://changed"))
        ws.close(); root.close()
    }

    // ---- diff ---------------------------------------------------------------------------

    @Test
    fun `text and semantic diff of unstaged and staged changes`() {
        val git = repo()
        write(git.workspace, "a.req.yaml", req("a", headers = listOf(KeyValue("Accept", "text/plain"))))
        git.commitAll("a")
        write(git.workspace, "a.req.yaml", req("a", url = "https://changed", method = "POST", headers = listOf(KeyValue("Accept", "application/json"), KeyValue("X-Trace", "1")), post = "console.log(1)"))
        val text = git.diff("a.req.yaml")
        assertTrue(text.contains("+  url: https://changed") || text.contains("https://changed"), text)
        val sem = git.semanticDiff("a.req.yaml")!!.associateBy { it.path }
        assertEquals(ChangeType.CHANGED, sem.getValue("http.url").type)
        assertEquals("https://changed", sem.getValue("http.url").after)
        assertEquals("GET", sem.getValue("http.method").before)
        assertEquals("application/json", sem.getValue("http.headers[Accept]").after)
        assertEquals(ChangeType.ADDED, sem.getValue("http.headers[X-Trace]").type)
        assertEquals(ChangeType.ADDED, sem.getValue("scripts.post").type)
        assertEquals("Header X-Trace", RequestDiff.label("http.headers[X-Trace]"))
        assertEquals("URL", RequestDiff.label("http.url"))
        assertTrue(git.semanticDiff("a.req.yaml", staged = true)!!.isEmpty())
        git.stage(listOf("a.req.yaml"))
        assertTrue(git.semanticDiff("a.req.yaml", staged = true)!!.isNotEmpty())
        assertTrue(git.diff("a.req.yaml", staged = true).contains("https://changed"))
        assertTrue(git.semanticDiff("a.req.yaml")!!.isEmpty())
        git.close()
    }

    @Test
    fun `diff of an untracked file and of a repository without commits`() {
        val git = repo()
        write(git.workspace, "n.req.yaml", req("n"))
        assertTrue(git.diff("n.req.yaml").contains("+name: n"))
        val sem = git.semanticDiff("n.req.yaml")!!
        assertTrue(sem.isEmpty() || sem.all { it.type == ChangeType.ADDED }, "nothing in the index yet: untracked yields no semantic base")
        git.stage(listOf("n.req.yaml"))
        assertTrue(git.diff("n.req.yaml", staged = true).contains("+name: n"))
        assertTrue(git.semanticDiff("n.req.yaml", staged = true)!!.all { it.type == ChangeType.ADDED })
        git.close()
    }

    @Test
    fun `a header row is one field and its flags show as part of it`() {
        val a = LhYaml.encodeRequest(Request(name = "a", http = HttpSpec(url = "u", headers = listOf(KeyValue("A", "1"), KeyValue("S", "x")))))
        val b = LhYaml.encodeRequest(Request(name = "a", http = HttpSpec(url = "u", headers = listOf(KeyValue("A", "1", enabled = false), KeyValue("S", "x", secret = true), KeyValue("N", "new")))))
        val d = RequestDiff.diffText(a, b)!!.associateBy { it.path }
        assertEquals(setOf("http.headers[A]", "http.headers[S]", "http.headers[N]"), d.keys)
        assertEquals("1", d.getValue("http.headers[A]").before)
        assertEquals("1  [disabled]", d.getValue("http.headers[A]").after)
        assertEquals("x  [secret]", d.getValue("http.headers[S]").after)
        assertEquals(ChangeType.ADDED, d.getValue("http.headers[N]").type)
        assertEquals("Header N", RequestDiff.label("http.headers[N]"))
    }

    @Test
    fun `semantic diff ignores key order and formatting and survives garbage`() {
        val a = req("a", headers = listOf(KeyValue("A", "1"), KeyValue("B", "2")))
        val reordered = "# a comment\n" + a
        assertEquals(emptyList(), RequestDiff.diffText(a, reordered))
        assertNull(RequestDiff.diffText(a, "::: not a request :::"))
        assertEquals(ChangeType.REMOVED, RequestDiff.diffText(req("a", headers = listOf(KeyValue("A", "1"))), a).orEmpty().let { RequestDiff.diffText(a, req("a", headers = listOf(KeyValue("A", "1"))))!!.first { it.path == "http.headers[B]" }.type })
    }

    // ---- remote -------------------------------------------------------------------------

    @Test
    fun `push, fetch and pull move commits through a bare remote`() {
        val t = trio()
        assertEquals("origin/main", t.a.status().upstream)
        assertEquals("origin/main", t.b.status().upstream)
        write(t.a.workspace, "ping.req.yaml", req("ping", url = "https://from-a", headers = listOf(KeyValue("Accept", "application/json"))))
        t.a.commitAll("a changes url")
        assertEquals(1, t.a.status().ahead)
        assertTrue(t.a.push().ok)
        assertEquals(0, t.a.status().ahead)
        val fetched = t.b.fetch()
        assertTrue(fetched.updatedRefs.isNotEmpty())
        assertEquals(1, t.b.status().behind)
        val out = t.b.pull()
        assertEquals(MergeKind.FAST_FORWARD, out.kind)
        assertTrue(Files.readString(t.b.workspace.resolve("ping.req.yaml")).contains("https://from-a"))
        assertEquals(0, t.b.status().behind)
        assertEquals(MergeKind.UP_TO_DATE, t.b.pull().kind)
        t.a.close(); t.b.close()
    }

    @Test
    fun `push is rejected when the remote moved and a divergent pull creates a merge commit`() {
        val t = trio()
        write(t.a.workspace, "one.req.yaml", req("one")); t.a.commitAll("a adds one"); assertTrue(t.a.push().ok)
        write(t.b.workspace, "two.req.yaml", req("two")); t.b.commitAll("b adds two")
        val rejected = t.b.push()
        assertFalse(rejected.ok, "non fast-forward push must be rejected")
        val pulled = t.b.pull()
        assertEquals(MergeKind.MERGED, pulled.kind)
        assertTrue(Files.exists(t.b.workspace.resolve("one.req.yaml")))
        assertTrue(t.b.push().ok)
        assertEquals(2, t.b.log().first().parents.size)
        t.a.close(); t.b.close()
    }

    @Test
    fun `new branch needs set-upstream the first time and remote branches can be checked out`() {
        val t = trio()
        t.a.createBranch("feature")
        write(t.a.workspace, "f.req.yaml", req("f")); t.a.commitAll("feature work")
        assertNull(t.a.status().upstream)
        assertTrue(t.a.push(setUpstream = true).ok)
        assertEquals("origin/feature", t.a.status().upstream)
        t.b.fetch()
        assertTrue(t.b.branches().any { it.remote && it.name == "origin/feature" })
        t.b.switchTo("origin/feature")
        assertEquals("feature", t.b.status().branch)
        assertTrue(Files.exists(t.b.workspace.resolve("f.req.yaml")))
        t.a.close(); t.b.close()
    }

    // ---- merge / conflicts --------------------------------------------------------------

    @Test
    fun `merge of divergent branches without overlap completes`() {
        val git = repo()
        write(git.workspace, "a.req.yaml", req("a")); git.commitAll("a")
        git.createBranch("feature")
        write(git.workspace, "f.req.yaml", req("f")); git.commitAll("f")
        git.switchTo("main")
        write(git.workspace, "m.req.yaml", req("m")); git.commitAll("m")
        val r = git.merge("feature")
        assertEquals(MergeKind.MERGED, r.kind)
        assertTrue(git.status().clean)
        assertEquals(MergeKind.UP_TO_DATE, git.merge("feature").kind)
        assertFailsWith<GitException> { git.merge("nope") }
        git.close()
    }

    private fun conflictRepo(name: String = "ws"): GitService {
        val git = repo(name)
        write(git.workspace, "a.req.yaml", req("a", headers = listOf(KeyValue("Accept", "text/plain"))))
        git.commitAll("base")
        git.createBranch("feature")
        write(git.workspace, "a.req.yaml", req("a", url = "https://feature", headers = listOf(KeyValue("Accept", "text/plain"), KeyValue("X-Feature", "1"))))
        git.commitAll("feature edits")
        git.switchTo("main")
        write(git.workspace, "a.req.yaml", req("a", url = "https://main", headers = listOf(KeyValue("Accept", "text/plain"), KeyValue("X-Main", "1"))))
        git.commitAll("main edits")
        return git
    }

    @Test
    fun `conflicting merge exposes three sides and can be aborted`() {
        val git = conflictRepo()
        val before = git.status().headId
        val r = git.merge("feature")
        assertEquals(MergeKind.CONFLICTS, r.kind)
        assertEquals(listOf("a.req.yaml"), r.conflicts)
        val st = git.status()
        assertTrue(st.merging)
        assertEquals(listOf("a.req.yaml"), st.conflicts.map { it.path })
        assertEquals(ChangeKind.CONFLICTED, st.files.single().effective)
        val t = git.threeWay("a.req.yaml")
        assertTrue(t.base!!.contains("api.example.com"))
        assertTrue(t.ours!!.contains("https://main"))
        assertTrue(t.theirs!!.contains("https://feature"))
        assertTrue(t.working!!.contains("<<<<<<<"))
        assertFailsWith<GitException> { git.commit("too early") }
        git.abortMerge()
        assertFalse(git.status().merging)
        assertTrue(git.status().clean)
        assertEquals(before, git.status().headId)
        git.close()
    }

    @Test
    fun `field level merge reports the real conflict and keeps both added headers`() {
        val git = conflictRepo()
        git.merge("feature")
        val m = git.requestMerge("a.req.yaml")!!
        assertEquals(listOf("http.url"), m.conflicts.map { it.path })
        assertEquals("https://main", m.conflicts.single().ours)
        assertEquals("https://feature", m.conflicts.single().theirs)
        val keys = m.merged!!.http!!.headers.map { it.key }
        assertEquals(listOf("Accept", "X-Main", "X-Feature"), keys)
        // not resolvable without a pick
        git.autoResolveRequest("a.req.yaml")
        assertTrue(git.status().conflicts.isNotEmpty())
        // choose theirs for the URL
        val picked = git.autoResolveRequest("a.req.yaml", mapOf("http.url" to Side.THEIRS))!!
        assertEquals("https://feature", picked.merged!!.http!!.url)
        assertTrue(git.status().conflicts.isEmpty())
        val c = git.commit("")        // empty message uses the prepared merge message
        assertEquals(2, c.parents.size)
        assertTrue(c.summary.startsWith("Merge"))
        assertFalse(git.status().merging)
        val finalReq = LhYaml.decodeRequest(Files.readString(git.workspace.resolve("a.req.yaml")))
        assertEquals("https://feature", finalReq.http!!.url)
        assertEquals(3, finalReq.http!!.headers.size)
        git.close()
    }

    @Test
    fun `resolve with ours, theirs or custom text stages the file`() {
        for ((i, pair) in listOf(Resolution.Ours to "https://main", Resolution.Theirs to "https://feature", Resolution.Text("name: hand\n") to "name: hand").withIndex()) {
            val (res, expect) = pair
            val git = conflictRepo("ws$i").also { it.merge("feature") }
            git.resolve("a.req.yaml", res)
            assertTrue(git.status().conflicts.isEmpty(), "resolved with $res")
            assertTrue(Files.readString(git.workspace.resolve("a.req.yaml")).contains(expect))
            git.commit("merged", author = me)
            assertTrue(git.status().clean)
            git.close()
        }
    }

    @Test
    fun `pull with a conflicting remote change leaves a merge to resolve`() {
        val t = trio()
        write(t.a.workspace, "ping.req.yaml", req("ping", url = "https://a", headers = listOf(KeyValue("Accept", "application/json"))))
        t.a.commitAll("a url"); assertTrue(t.a.push().ok)
        write(t.b.workspace, "ping.req.yaml", req("ping", url = "https://b", headers = listOf(KeyValue("Accept", "application/json"))))
        t.b.commitAll("b url")
        val r = t.b.pull()
        assertEquals(MergeKind.CONFLICTS, r.kind)
        assertEquals(listOf("ping.req.yaml"), r.conflicts)
        val m = t.b.requestMerge("ping.req.yaml")!!
        assertEquals(listOf("http.url"), m.conflicts.map { it.path })
        t.b.autoResolveRequest("ping.req.yaml", mapOf("http.url" to Side.OURS))
        t.b.commit("", author = me)
        assertTrue(t.b.push().ok)
        t.a.fetch(); assertEquals(2, t.a.status().behind, "a is behind b's commit and the merge commit")
        t.a.close(); t.b.close()
    }

    @Test
    fun `request merge combines non overlapping edits without conflicts`() {
        val base = req("a", headers = listOf(KeyValue("A", "1")))
        val ours = req("a", url = "https://ours", headers = listOf(KeyValue("A", "1")))
        val theirs = req("a", headers = listOf(KeyValue("A", "1"), KeyValue("B", "2")), post = "x()")
        val r = RequestMerge.merge(base, ours, theirs)!!
        assertTrue(r.clean)
        assertEquals("https://ours", r.merged!!.http!!.url)
        assertEquals(listOf("A", "B"), r.merged!!.http!!.headers.map { it.key })
        assertEquals("x()", r.merged!!.scripts.post)
        // deleting on one side and editing on the other conflicts
        val del = RequestMerge.merge(base, req("a", headers = emptyList()), req("a", headers = listOf(KeyValue("A", "changed"))))!!
        assertEquals(1, del.conflicts.size)
        assertNull(RequestMerge.merge("::: bad", base, theirs))
    }
}
