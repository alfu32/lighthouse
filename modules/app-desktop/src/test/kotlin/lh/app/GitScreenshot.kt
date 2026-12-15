package lh.app

import lh.app.ui.MainFrame
import lh.app.vm.AppController
import lh.git.GitIgnore
import lh.git.GitService
import lh.model.Assertion
import lh.model.KeyValue
import lh.model.LhYaml
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.PersonIdent
import org.eclipse.jgit.transport.URIish
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.SwingUtilities

private fun components(c: java.awt.Component): Sequence<java.awt.Component> =
    sequenceOf(c) + ((c as? java.awt.Container)?.components?.asSequence()?.flatMap { components(it) } ?: emptySequence())

private fun onEdt(block: () -> Unit) = SwingUtilities.invokeAndWait(block)

private fun until(what: String, timeoutMs: Long = 15_000, cond: () -> Boolean) {
    val end = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < end) { if (cond()) return; Thread.sleep(100) }
    error("timed out waiting for $what")
}

/** Builds a realistic repository around the sample collection: a remote that is ahead and behind, and a mixed working tree. */
internal fun demoGit(frame: MainFrame, controller: AppController, root: Path) {
    val tmp = Files.createTempDirectory("lh-git-shot-")
    val remote = tmp.resolve("origin.git")
    Git.init().setBare(true).setDirectory(remote.toFile()).setInitialBranch("main").call().close()
    val author = PersonIdent("Ada Lovelace", "ada@example.com")
    fun edit(rel: String, f: (lh.model.Request) -> lh.model.Request) {
        val file = root.resolve(rel); Files.writeString(file, LhYaml.encodeRequest(f(LhYaml.decodeRequest(Files.readString(file)))))
    }

    GitIgnore.ensure(root)
    GitService.init(root, null).use { git ->
        git.stageAll(); git.commit("Initial collection", author = author)
        Git.open(root.toFile()).use { it.remoteAdd().setName("origin").setUri(URIish(remote.toUri().toString())).call() }
        git.push(setUpstream = true)
        edit("ping.req.yaml") { it.copy(assertions = it.assertions + Assertion("status", op = "lt", value = "400")) }
        git.stageAll(); git.commit("Ping: fail on 4xx and 5xx", author = author)
        git.createBranch("feature/orders-v2"); git.switchTo("main")
    }
    // a colleague pushes while we were working, so main is behind by one
    GitService.clone(remote.toUri().toString(), tmp.resolve("colleague"), null).use { c ->
        Files.writeString(c.workspace.resolve("colleague.req.yaml"), LhYaml.encodeRequest(lh.model.Request(name = "Colleague health check", http = lh.model.HttpSpec(url = "{{baseUrl}}/health"))))
        c.stageAll(); c.commit("Add health check", author = PersonIdent("Grace Hopper", "grace@example.com")); c.push()
    }
    GitService.find(root, null)!!.use { it.fetch() }

    // working tree: modified (unstaged and staged), new, deleted
    edit("echo/post-json.req.yaml") { it.copy(http = it.http!!.copy(url = "{{baseUrl}}/post?source=lighthouse", method = "PUT", headers = it.http!!.headers + KeyValue("X-Trace-Id", "{{traceId}}")), scripts = it.scripts.copy(post = "lh.test('created', () => lh.expect(lh.response.code).to.equal(201))")) }
    edit("ping.req.yaml") { it.copy(http = it.http!!.copy(url = "{{baseUrl}}/ping?verbose=true")) }
    edit("echo/path-variable.req.yaml") { it.copy(name = "Echo path variable (v2)") }
    Files.writeString(root.resolve("orders-list.req.yaml"), LhYaml.encodeRequest(lh.model.Request(name = "List orders", http = lh.model.HttpSpec(url = "{{baseUrl}}/orders"))))
    Files.deleteIfExists(root.resolve("echo/basic-auth.req.yaml"))
    GitService.find(root, null)!!.use { it.stage(listOf("echo/path-variable.req.yaml", "echo/basic-auth.req.yaml")) }

    onEdt { frame.showView("git") }
    until("the change lists") {
        components(frame.contentPane).filterIsInstance<javax.swing.JList<*>>().any { it.name == "git-changes" && it.model.size >= 3 } &&
            components(frame.contentPane).filterIsInstance<javax.swing.JList<*>>().any { it.name == "git-staged" && it.model.size == 2 }
    }
    val changes = components(frame.contentPane).filterIsInstance<javax.swing.JList<*>>().first { it.name == "git-changes" }
    val idx = (0 until changes.model.size).first { (changes.model.getElementAt(it) as lh.git.FileChange).path == "echo/post-json.req.yaml" }
    onEdt { changes.selectedIndex = idx }
    until("the diff") { components(frame.contentPane).filterIsInstance<javax.swing.JTable>().any { t -> t.isShowing && t.columnCount == 4 && t.getColumnName(0) == "Field" && t.rowCount >= 4 } }
    Thread.sleep(300)
}

/** A merge with one real field conflict (URL) and two headers added on different sides, shown in the conflict view. */
internal fun demoGitConflict(frame: MainFrame, controller: AppController, root: Path) {
    val author = PersonIdent("Ada Lovelace", "ada@example.com")
    fun edit(rel: String, f: (lh.model.Request) -> lh.model.Request) {
        val file = root.resolve(rel); Files.writeString(file, LhYaml.encodeRequest(f(LhYaml.decodeRequest(Files.readString(file)))))
    }
    GitIgnore.ensure(root)
    GitService.init(root, null).use { git ->
        git.stageAll(); git.commit("Initial collection", author = author)
        git.createBranch("feature/auth-header")
        edit("ping.req.yaml") { it.copy(http = it.http!!.copy(url = "{{baseUrl}}/v2/ping", headers = it.http!!.headers + KeyValue("Authorization", "Bearer {{token}}"))) }
        git.stageAll(); git.commit("Ping: v2 endpoint with auth header", author = author)
        git.switchTo("main")
        edit("ping.req.yaml") { it.copy(http = it.http!!.copy(url = "{{baseUrl}}/ping?verbose=true", headers = it.http!!.headers + KeyValue("X-Trace-Id", "{{traceId}}"))) }
        git.stageAll(); git.commit("Ping: verbose and trace id", author = author)
        git.merge("feature/auth-header")
    }
    onEdt { frame.showView("git") }
    until("the conflict list") { components(frame.contentPane).filterIsInstance<javax.swing.JList<*>>().any { it.name == "git-conflicts" && it.isShowing && it.model.size == 1 } }
    val list = components(frame.contentPane).filterIsInstance<javax.swing.JList<*>>().first { it.name == "git-conflicts" }
    onEdt { list.selectedIndex = 0 }
    until("the conflict table") { components(frame.contentPane).filterIsInstance<javax.swing.JTable>().any { t -> t.isShowing && t.columnCount == 5 && t.getColumnName(4) == "Use" && t.rowCount == 1 } }
    Thread.sleep(300)
}
