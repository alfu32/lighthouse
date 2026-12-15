package lh.app.session

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import lh.app.newController
import lh.app.proto.ProtoFiles
import lh.app.proto.ProtoPanels
import lh.app.proto.ProtoRuns
import lh.app.proto.Protocols
import lh.app.tempDir
import lh.app.vm.ResponseState
import lh.exec.Direction
import lh.model.Assertion
import lh.model.Environment
import lh.model.KeyValue
import lh.model.SessionSpec
import lh.model.SessionState
import lh.model.SessionStep
import lh.session.ProtocolLibrary
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Headless tests of the negotiation designer's view model. Every test method returns Unit. */
class SessionDesignerVmTest {
    private fun SessionDesignerModel.await(what: String, timeoutMs: Long = 15_000, pred: (RunView) -> Boolean): RunView = runBlocking {
        try { withTimeout(timeoutMs) { run.first(pred) } } catch (e: kotlinx.coroutines.TimeoutCancellationException) { throw AssertionError("timed out waiting for $what; last: ${run.value.status} ${run.value.state}/${run.value.stepIndex} ${run.value.error}") }
    }
    private fun client(port: Int, user: String = "alice", password: String = "s3cret"): SessionSpec =
        lh.model.LhYaml.decode(SessionSpec.serializer(), SessionFixtures.LOGIN_CLIENT.replace("{{stage}}", "test").replace("{{user}}", user).replace("{{password}}", password)).copy(host = "127.0.0.1", port = port.toString())

    @Test fun `states and steps can be added, reordered, renamed and removed`() {
        val changes = ArrayList<SessionSpec>()
        val m = SessionDesignerModel(SessionSpec(host = "h", port = "1")) { changes += it }
        assertEquals("state-1", m.addState()); assertEquals("auth", m.addState("auth")); assertEquals("state-2", m.addState("auth"), "a taken name gets a generated one")
        assertEquals(0, m.addStep("state-1", "send")); assertEquals(1, m.addStep("state-1", "expect")); assertEquals(1, m.addStep("state-1", "branch", at = 1))
        assertEquals(listOf("send", "branch", "expect"), m.steps("state-1").map { it.op })
        assertEquals(2, m.moveStep("state-1", 1, 1)); assertEquals(0, m.moveStep("state-1", 0, -1), "moving past the edge does nothing")
        assertEquals(listOf("send", "expect", "branch"), m.steps("state-1").map { it.op })

        m.setField("state-1", 0, "payload", "HELLO\\r\\n"); m.setField("state-1", 0, "sensitive", "true"); m.setField("state-1", 0, "goto", "auth")
        m.setField("state-1", 1, "regex", "^OK (\\d+)"); m.setField("state-1", 1, "timeoutMs", "1500"); m.setField("state-1", 1, "otherwise", "auth"); m.setField("state-1", 1, "closeOk", "true")
        assertNull(m.setDetailsYaml("state-1", 1, "captures:\n  - {var: code, group: \"1\", as: int}\n"))
        assertNull(m.setDetailsYaml("state-1", 2, "cases:\n  - {when: '\${code} == 1', goto: auth}\n  - {goto: state-2}\n"))
        val send = m.steps("state-1")[0]; val expect = m.steps("state-1")[1]; val branch = m.steps("state-1")[2]
        assertEquals(SessionStep(op = "send", payload = "HELLO\\r\\n", sensitive = true, goto = "auth"), send)
        assertEquals(1500L, expect.timeoutMs); assertTrue(expect.closeOk); assertEquals("code", expect.captures.single().`var`); assertEquals(2, branch.cases.size)
        assertEquals("HELLO\\r\\n  → auth", SessionDesignerModel.summary(send))
        assertEquals("/^OK (\\d+)/  ⇒ code  else → auth", SessionDesignerModel.summary(expect))
        assertEquals("\${code} == 1 → auth; else → state-2", SessionDesignerModel.summary(branch))
        assertEquals(listOf("name", "payload", "encoding", "sensitive", "channel", "goto"), m.fields(send).map { it.key })
        assertEquals("captures:\n  - var: code\n    group: \"1\"\n    as: int\n", m.detailsYaml(expect))
        assertNotNull(m.setDetailsYaml("state-1", 1, "captures: [oops"), "invalid details are reported")
        assertEquals("code", m.steps("state-1")[1].captures.single().`var`, "and change nothing")

        assertTrue(m.renameState("auth", "login")); assertFalse(m.renameState("login", "state-2"), "taken"); assertFalse(m.renameState("login", " "))
        assertEquals(listOf("state-1", "login", "state-2"), m.states().map { it.name })
        assertEquals("login", m.steps("state-1")[0].goto); assertEquals("login", m.steps("state-1")[1].otherwise); assertEquals("login", m.steps("state-1")[2].cases[0].goto)
        m.moveState("state-2", -2); assertEquals(listOf("state-2", "state-1", "login"), m.states().map { it.name })
        m.removeStep("state-1", 2); m.removeState("state-2")
        assertEquals(listOf("state-1", "login"), m.states().map { it.name }); assertEquals(2, m.steps("state-1").size)
        assertEquals(m.spec, changes.last(), "every edit is published")
        assertTrue(m.problems().isEmpty(), m.problems().toString())
    }

    @Test fun `yaml mode stays in sync and rejects invalid text without losing the definition`() {
        val m = SessionDesignerModel(SessionFixtures.loginClient().copy(host = "127.0.0.1", port = "25"))
        val yaml = m.yaml()
        assertTrue(yaml.contains("name: greeting") && yaml.contains("op: expect") && yaml.contains("export:"), yaml)
        assertNull(m.applyYaml(yaml.replace("name: banner", "name: hello-banner")))
        assertEquals("hello-banner", m.steps("greeting")[0].name)
        val before = m.spec
        val err = m.applyYaml("states:\n  - name: [broken")
        assertNotNull(err); assertEquals(before, m.spec)
        m.addStep("login", "wait")
        assertTrue(m.yaml().contains("op: wait"), "designer edits show up in the yaml")
        assertEquals(m.spec, lh.model.LhYaml.decode(SessionSpec.serializer(), m.yaml()))
    }

    @Test fun `library protocols are referenced, parameterised, overridden per state and inlined`() {
        val m = SessionDesignerModel(SessionSpec(host = "mail.example.test", port = ""))
        m.useLibrary("pop3")
        assertEquals(SessionSpec(library = "pop3", host = "mail.example.test", port = "110", with = mapOf("username" to "")), m.spec)
        assertEquals(ProtocolLibrary.get("pop3")!!.session.states.map { it.name }, m.states().map { it.name })
        assertEquals(listOf("Parameter 'username' is required."), m.problems())
        val user = m.params().first { it.name == "username" }
        assertTrue(user.required); assertEquals("enum", m.params().first { it.name == "stls" }.type); assertEquals(listOf("none", "auto", "required"), m.params().first { it.name == "stls" }.options)
        m.setParam("username", "alice"); m.setParam("stls", "auto"); m.setParam("list", "false")
        assertEquals(mapOf("username" to "alice", "stls" to "auto", "list" to "false"), m.spec.with)
        m.setParam("stls", "none")
        assertFalse(m.spec.with.containsKey("stls"), "a value equal to the default is not stored")
        assertTrue(m.problems().isEmpty())

        // editing a library state copies just that state into the request
        assertFalse(m.isOwn("quit"))
        m.addStep("quit", "log", at = 0); m.setField("quit", 0, "message", "saying goodbye")
        assertTrue(m.isOwn("quit")); assertEquals(listOf("quit"), m.spec.states.map { it.name }); assertEquals(3, m.steps("quit").size)
        assertEquals(ProtocolLibrary.get("pop3")!!.session.states.size, m.states().size)
        m.removeState("quit")
        assertFalse(m.isOwn("quit")); assertEquals(2, m.steps("quit").size, "removing the override restores the library state")

        m.inlineLibrary()
        assertNull(m.spec.library); assertEquals("mail.example.test", m.spec.host); assertEquals("110", m.spec.port); assertEquals("alice", m.spec.with["username"])
        assertTrue(m.spec.states.size > 5 && m.isOwn("greeting"))
        m.useLibrary("redis")
        assertEquals("redis", m.spec.library); assertEquals("6379", m.spec.port); assertTrue(m.spec.states.isEmpty())
    }

    @Test fun `problems are found before running`() {
        val m = SessionDesignerModel(SessionSpec(states = listOf(SessionState("a", steps = listOf(SessionStep(op = "goto", goto = "nowhere"), SessionStep(op = "dance"))))))
        assertEquals(listOf("Enter the host.", "Enter the port.", "a #1: jumps to unknown state 'nowhere'.", "a #2: unknown op 'dance'."), m.problems())
        assertEquals(listOf("session: unknown library protocol 'nope' (see `lh net protocols`)"), SessionDesignerModel(SessionSpec(library = "nope")).problems())
    }

    @Test fun `a run produces a labelled transcript, captured variables and assertion results`() {
        SessionFixtures.mailServer().use { server ->
            val m = SessionDesignerModel()
            m.start(client(server.port))
            val v = m.await("the run to finish") { !it.active && it.status != RunStatus.IDLE }
            assertEquals(RunStatus.PASSED, v.status, v.error)
            assertEquals(listOf("greeting/banner", "greeting/hello", "greeting/capabilities", "greeting/capabilities", "greeting/capabilities", "login/credentials", "login/accepted", "login/send#4", "login/expect#5"), v.rows.map { "${it.state}/${it.label}" })
            assertEquals(listOf(Direction.IN, Direction.OUT, Direction.IN, Direction.IN, Direction.IN, Direction.OUT, Direction.IN, Direction.OUT, Direction.IN), v.rows.map { it.direction })
            assertEquals("220 demo.example ESMTP ready", v.rows[0].preview); assertEquals("EHLO test.example\\r\\n", v.rows[1].preview)
            assertEquals("<hidden: 33 bytes>", v.rows[5].text, "sensitive payloads never reach the transcript")
            assertEquals("demo.example", v.variables["mail.banner"]); assertTrue(v.variables["caps"]!!.contains("AUTH PLAIN LOGIN"))
            assertEquals(listOf(Triple("server offers LOGIN too", true, null)), v.tests)
            assertEquals(mapOf("mail.banner" to "demo.example"), v.result!!.exported)
            assertTrue(v.logs.any { it == "[info] state login" })
        }
    }

    @Test fun `a failing run reports the state, step and server reply`() {
        SessionFixtures.mailServer().use { server ->
            val m = SessionDesignerModel()
            m.start(client(server.port, password = "wrong"))
            val v = m.await("the run to fail") { !it.active && it.status != RunStatus.IDLE }
            assertEquals(RunStatus.FAILED, v.status)
            assertEquals("state 'rejected', step 'fail#1': login rejected: 535 5.7.8 bad credentials", v.error)
            assertEquals("rejected", v.state)
        }
        val m = SessionDesignerModel(); m.failBeforeStart("unresolved variable")
        assertEquals(RunStatus.FAILED, m.run.value.status); assertEquals("unresolved variable", m.run.value.error)
    }

    @Test fun `step-through pauses before every step, continues on demand and can be stopped`() {
        SessionFixtures.mailServer().use { server ->
            val m = SessionDesignerModel()
            m.start(client(server.port), stepThrough = true)
            var v = m.await("pause before the first step") { it.status == RunStatus.PAUSED }
            assertEquals("greeting" to 0, v.state to v.stepIndex); assertEquals("banner", v.label); assertTrue(v.rows.isEmpty(), "nothing has been exchanged yet")
            m.step()
            v = m.await("pause before step 2") { it.status == RunStatus.PAUSED && it.stepIndex == 1 }
            assertEquals(1, v.rows.size); assertEquals("demo.example", v.variables["mail.banner"], "captures are visible while paused")
            m.step()
            v = m.await("pause before step 3") { it.status == RunStatus.PAUSED && it.stepIndex == 2 }
            assertEquals(listOf(Direction.IN, Direction.OUT), v.rows.map { it.direction })
            m.step(); m.await("pause at the branch") { it.status == RunStatus.PAUSED && it.stepIndex == 3 }
            m.step()
            v = m.await("pause in the next state") { it.status == RunStatus.PAUSED && it.state == "login" }
            assertEquals(0, v.stepIndex)
            m.resume()
            v = m.await("run to the end") { !it.active }
            assertEquals(RunStatus.PASSED, v.status, v.error); assertEquals(9, v.rows.size)
        }
        SessionFixtures.mailServer().use { server ->
            val m = SessionDesignerModel()
            m.start(client(server.port), stepThrough = true)
            m.await("pause") { it.status == RunStatus.PAUSED }
            m.cancel()
            val v = m.await("stop") { !it.active }
            assertEquals(RunStatus.CANCELLED, v.status); assertNull(v.error)
            m.clearRun(); assertEquals(RunStatus.IDLE, m.run.value.status)
        }
    }

    @Test fun `session requests are created, saved and sent through the app pipeline with exported variables`() {
        val home = tempDir(); val root = tempDir("session-col-")
        val controller = newController(home, lh.http.HttpEngine())
        try { SessionFixtures.mailServer().use { server ->
            assertTrue(ProtoPanels.supports("session")); assertEquals("NEG", Protocols.badge(Protocols.blank("session")))
            controller.workspace.createCollection(root, "Sessions")
            controller.workspace.envRepo.save(root, Environment("dev", listOf(KeyValue("stage", "dev"), KeyValue("user", "alice"), KeyValue("password", "s3cret"), KeyValue("mailPort", server.port.toString()))))
            controller.workspace.reload(root); controller.workspace.refreshEnvironments(root); controller.workspace.setActiveEnvironment(root, "dev")
            val item = ProtoFiles.create(controller, root, "", "Mail login", "session")
            assertEquals(listOf("start"), item.request.session!!.states.map { it.name })
            controller.workspace.saveRequest(root, item.path, item.request.copy(
                session = SessionFixtures.loginClient().copy(host = "127.0.0.1", port = "{{mailPort}}"),
                assertions = listOf(Assertion("status", value = "200"), Assertion("bodycontains", value = "demo.example")),
            ))
            val tab = controller.openRequest(root, item.path, preview = false)!!
            assertEquals("127.0.0.1:{{mailPort}}", Protocols.address(tab.draft))
            assertTrue(controller.prepare(tab).unresolved.isEmpty(), controller.prepare(tab).unresolved.toString())

            // the designer's own run uses the runner-resolved request: variables and secrets interpolated
            val resolved = runBlocking { ProtoRuns.resolve(controller, tab) }
            assertEquals(server.port.toString(), resolved.request.session!!.port)
            assertTrue(resolved.request.session!!.states[1].steps[0].payload!!.contains("\\0alice\\0s3cret"))

            runBlocking { withTimeout(30_000) { controller.send(tab).join() } }
            val done = assertIs<ResponseState.Done>(tab.response.value, (tab.response.value as? ResponseState.Failed)?.message)
            assertEquals(200, done.view.status)
            assertTrue(done.view.raw.contains("\"mail.banner\":\"demo.example\""), done.view.raw)
            assertEquals(listOf("server offers LOGIN too", "status eq 200", "bodycontains eq demo.example").size, done.tests.size, done.tests.toString())
            assertTrue(done.tests.all { it.passed }, done.tests.toString())
            assertEquals(9, tab.live.value.size)
            assertFalse(tab.live.value.any { String(it.payload).contains("s3cret") || String(it.payload).contains("AGFsaWNlAHMzY3JldA") }, "credentials are not shown")
            assertEquals("demo.example", controller.sessionVars.runtime()["mail.banner"], "exported variables reach later requests")
        } } finally { controller.close() }
    }
}
