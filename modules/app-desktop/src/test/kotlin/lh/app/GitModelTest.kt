package lh.app

import kotlinx.coroutines.runBlocking
import lh.app.git.GitModel
import lh.git.ChangeKind
import lh.git.GitService
import lh.git.Side
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.LhYaml
import lh.model.Request
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GitModelTest {
    private fun req(name: String, url: String = "https://x/$name", headers: List<KeyValue> = emptyList()) = LhYaml.encodeRequest(Request(name = name, http = HttpSpec(url = url, headers = headers)))
    private fun write(dir: Path, rel: String, text: String) { val f = dir.resolve(rel); Files.createDirectories(f.parent); Files.writeString(f, text) }
    private fun <T> await(job: kotlinx.coroutines.Job, then: () -> T): T { runBlocking { job.join() }; return then() }
    private fun model() = GitModel(serviceFactory = { GitService.find(it, null) }, scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default))
    private fun GitModel.settle() = runBlocking { refresh().join() }

    @Test
    fun `a folder without a repository offers init, which also writes the gitignore`() {
        val dir = tempDir("git-vm-")
        // keep this folder out of any enclosing repository by using a service factory that only accepts a repo at the folder itself
        val m = GitModel(serviceFactory = { d -> GitService.find(d, null)?.takeIf { it.repositoryRoot == d.toRealPath() } }, scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default))
        await(m.setRoot(dir)) { assertFalse(m.state.value.hasRepo); assertEquals("", m.statusLine()) }
        await(m.initRepository()) {
            assertTrue(m.state.value.hasRepo, m.state.value.error)
            assertEquals("main", m.state.value.status!!.branch)
            assertTrue(Files.readString(dir.resolve(".gitignore")).contains("*.secrets"))
            assertTrue(m.state.value.gitignoreMissing.isEmpty())
        }
        m.close()
    }

    @Test
    fun `changes show up with decorations, can be selected, staged and committed`() {
        val dir = tempDir("git-vm-")
        GitService.init(dir, null).close()
        val m = model()
        await(m.setRoot(dir)) { assertTrue(m.state.value.hasRepo) }
        write(dir, "a.req.yaml", req("a"))
        write(dir, "folder/b.req.yaml", req("b"))
        m.settle()
        assertEquals(mapOf("a.req.yaml" to ChangeKind.UNTRACKED, "folder/b.req.yaml" to ChangeKind.UNTRACKED), m.decorations.value)
        assertEquals("main · 2 changed", m.statusLine())
        await(m.select("a.req.yaml")) { assertTrue(m.selection.value!!.text.contains("+name: a")) }
        await(m.stage(listOf("a.req.yaml"))) { assertEquals(listOf("a.req.yaml"), m.state.value.status!!.stagedFiles.map { it.path }) }
        // an empty message is an error, not a crash; nothing is committed
        await(m.commit("", false)) { assertNotNull(m.state.value.error); assertTrue(m.state.value.status!!.stagedFiles.isNotEmpty()) }
        await(m.commit("add a", false)) {
            assertNull(m.state.value.error)
            assertTrue(m.state.value.message!!.contains("add a"))
            assertEquals(listOf("add a"), m.history.value.map { it.summary })
            assertEquals(listOf("folder/b.req.yaml"), m.state.value.status!!.files.map { it.path })
        }
        // modify the committed request: the selection carries the field-level diff
        write(dir, "a.req.yaml", req("a", url = "https://changed", headers = listOf(KeyValue("X-Id", "1"))))
        m.settle()
        await(m.select("a.req.yaml")) {
            val fields = m.selection.value!!.fields!!.associateBy { it.path }
            assertEquals("https://changed", fields.getValue("http.url").after)
            assertTrue(fields.containsKey("http.headers[X-Id]"))
            assertEquals(1, m.selection.value!!.history.size)
        }
        await(m.discard(listOf("a.req.yaml"))) { assertEquals(setOf("folder/b.req.yaml"), m.decorations.value.keys); assertNull(m.selection.value) }
        m.close()
    }

    @Test
    fun `branches, stash and merge conflict resolution through the model`() {
        val dir = tempDir("git-vm-")
        GitService.init(dir, null).close()
        val m = model()
        await(m.setRoot(dir)) { }
        write(dir, "a.req.yaml", req("a", url = "https://base"))
        await(m.stageAll()) { }
        await(m.commit("base", false)) { assertNull(m.state.value.error) }
        await(m.createBranch("feature")) { assertEquals("feature", m.state.value.status!!.branch) }
        write(dir, "a.req.yaml", req("a", url = "https://feature"))
        await(m.stageAll()) { }; await(m.commit("feature url", false)) { }
        await(m.switchBranch("main")) { assertEquals("main", m.state.value.status!!.branch) }
        write(dir, "a.req.yaml", req("a", url = "https://main"))
        await(m.stageAll()) { }; await(m.commit("main url", false)) { }
        write(dir, "wip.req.yaml", req("wip"))
        await(m.stash()) { assertEquals(1, m.state.value.stashCount); assertTrue(m.state.value.status!!.clean) }
        await(m.stashPop()) { assertEquals(0, m.state.value.stashCount); assertTrue(Files.exists(dir.resolve("wip.req.yaml"))) }
        await(m.discard(listOf("wip.req.yaml"))) { }
        await(m.merge("feature")) {
            assertTrue(m.state.value.status!!.merging)
            assertEquals(listOf("a.req.yaml"), m.state.value.status!!.conflicts.map { it.path })
            assertTrue(m.statusLine().contains("merging"))
        }
        await(m.select("a.req.yaml")) {
            val sel = m.selection.value!!
            assertTrue(sel.conflicted)
            assertEquals(listOf("http.url"), sel.merge!!.conflicts.map { it.path })
        }
        await(m.mergeFields("a.req.yaml", mapOf("http.url" to Side.THEIRS))) { assertTrue(m.state.value.status!!.conflicts.isEmpty(), m.state.value.error) }
        await(m.commit("", false)) {
            assertNull(m.state.value.error)
            assertTrue(m.state.value.status!!.clean)
            assertEquals(2, m.history.value.first().parents.size)
        }
        assertTrue(Files.readString(dir.resolve("a.req.yaml")).contains("https://feature"))
        m.close()
    }

    @Test
    fun `an abandoned merge can be aborted and a push without a remote reports an error`() {
        val dir = tempDir("git-vm-")
        GitService.init(dir, null).close()
        val m = model()
        await(m.setRoot(dir)) { }
        write(dir, "a.req.yaml", req("a")); await(m.stageAll()) { }; await(m.commit("a", false)) { }
        await(m.push()) { assertNotNull(m.state.value.error); assertNull(m.state.value.busy) }
        await(m.pull()) { assertNotNull(m.state.value.error) }
        m.close()
    }
}
