package lh.mock

import lh.model.LhYaml
import lh.model.SessionSpec
import lh.session.SessionInterpreter
import lh.session.SessionResult
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `role: server` negotiation sessions served by the mock manager (the same registry as HTTP mocks). */
class SessionMockTest {
    private val requestFile = """
        format: 1
        name: Echo line server
        protocol: session
        session:
          role: server
          host: 127.0.0.1
          port: "0"
          framing: line
          states:
            - name: talk
              steps:
                - {op: send, payload: 'READY\r\n'}
                - {op: expect, regex: '^SAY (.*)${'$'}', captures: [{var: said, group: "1"}]}
                - {op: send, payload: 'YOU SAID ${'$'}{said}\r\n'}
    """.trimIndent()

    private val clientYaml = "framing: line\nstates:\n  - name: s\n    steps:\n      - {op: expect, equals: READY}\n      - {op: send, payload: 'SAY hi\\r\\n'}\n      - {op: expect, regex: '^YOU SAID (.*)${'$'}', captures: [{var: echo, group: \"1\"}]}\n"

    private fun client(port: Int, yaml: String = clientYaml): SessionResult =
        SessionInterpreter(LhYaml.decode(SessionSpec.serializer(), yaml).copy(host = "127.0.0.1", port = port.toString(), stepTimeoutMs = 3000)).run()

    private fun eventually(what: String, cond: () -> Boolean) {
        val end = System.nanoTime() + 8_000_000_000L
        while (System.nanoTime() < end) { if (cond()) return; Thread.sleep(20) }
        throw AssertionError("timed out waiting for $what")
    }

    @Test fun `a session request file starts as a mock, serves clients, logs them and stops`() {
        val dir = createTempDirectory("lh-sessmock")
        val file = dir.resolve("echo.req.yaml").also { Files.writeString(it, requestFile) }
        MockManager(watchFiles = false).use { m ->
            val st = m.start(file)
            assertEquals("Echo-line-server", st.name); assertEquals(MockState.RUNNING, st.state); assertTrue(st.baseUrl!!.startsWith("tcp://127.0.0.1:"), st.baseUrl)
            assertTrue(st.port > 0); assertEquals(1, st.routes)
            assertEquals("hi", client(st.port).variables["echo"])
            eventually("the session in the log") { m.log(st.name).entries.value.isNotEmpty() }
            val e = m.log(st.name).entries.value.single()
            assertEquals("SESSION", e.method); assertTrue(e.matched); assertEquals("talk", e.route); assertTrue(e.bodyPreview.contains("YOU SAID hi"), e.bodyPreview)
            assertEquals(1L, m.status(st.name).requestsServed)
            m.stop(st.name)
            assertFalse(client(st.port).ok)
            assertNull(m.status(st.name).baseUrl)
        }
    }

    @Test fun `a bare server session file and a mock file with a session block work too`() {
        val dir = createTempDirectory("lh-sessmock")
        val bare = dir.resolve("greeter.session.yaml").also { Files.writeString(it, "role: server\nstates:\n  - name: s\n    steps:\n      - {op: send, payload: 'hello'}\n") }
        val inMock = dir.resolve("m.mock.yaml").also { Files.writeString(it, "name: m\nsession:\n  role: server\n  states:\n    - name: s\n      steps:\n        - {op: send, payload: 'hello'}\n") }
        MockManager(watchFiles = false).use { m ->
            for ((f, name) in listOf(bare to "greeter", inMock to "m")) {
                val st = m.start(f); assertEquals(name, st.name)
                assertEquals("hello", client(st.port, "framing: all\nstates:\n  - name: s\n    steps:\n      - {op: expect, closeOk: true, captures: [{var: got, as: text}]}\n").variables["got"])
            }
        }
    }

    @Test fun `a client role session is not a mock`() {
        val e = assertFailsWith<MockConfigException> { MockLoader.parse(requestFile.replace("role: server", "role: client"), "x.yaml") }
        assertTrue(e.message!!.contains("needs 'role: server'"), e.message)
    }

    @Test fun `a faulty server session resets the client and the mock keeps serving`() {
        val faulty = requestFile.lines().filterNot { it.contains("YOU SAID") }.joinToString("\n") + "\n        - {op: drop}"
        check(faulty.contains("op: drop") && !faulty.contains("YOU SAID"))
        MockManager(watchFiles = false).use { m ->
            val st = m.start(MockLoader.parse(faulty, "faulty.yaml"))
            val r = client(st.port); assertFalse(r.ok); assertTrue(r.error!!.contains("closed by the peer"), r.error)
            eventually("both sessions logged") { m.log(st.name).entries.value.isNotEmpty() }
            assertFalse(client(st.port).ok)
            eventually("second session logged") { m.log(st.name).entries.value.size == 2 }
        }
    }

    @Test fun `reload applies a changed session and keeps the port`() {
        val dir = createTempDirectory("lh-sessmock")
        val file = dir.resolve("echo.req.yaml").also { Files.writeString(it, requestFile) }
        MockManager(watchFiles = false).use { m ->
            val st = m.start(file)
            Files.writeString(file, requestFile.replace("READY", "WAITING"))
            m.reload(st.name)
            assertEquals(st.port, m.status(st.name).port)
            assertEquals("hi", client(st.port, clientYaml.replace("equals: READY", "equals: WAITING")).variables["echo"])
        }
    }

    @Test fun `a starttls session gets a generated certificate`() {
        val yaml = """
            name: starttls
            session:
              role: server
              framing: line
              states:
                - name: s
                  steps:
                    - {op: send, payload: 'READY\r\n'}
                    - {op: expect, equals: STARTTLS}
                    - {op: send, payload: 'GO\r\n'}
                    - {op: upgrade-tls}
                    - {op: send, payload: 'SECURE\r\n'}
        """.trimIndent()
        MockManager(watchFiles = false).use { m ->
            val st = m.start(MockLoader.parse(yaml, "t.mock.yaml"))
            assertTrue(st.tls); assertNotNull(st.certificatePem)
            val c = "framing: line\ntls: {verify: false}\nstates:\n  - name: s\n    steps:\n      - {op: expect, equals: READY}\n      - {op: send, payload: 'STARTTLS\\r\\n'}\n      - {op: expect, equals: GO}\n      - {op: upgrade-tls}\n      - {op: expect, captures: [{var: got, as: text}]}\n"
            assertEquals("SECURE", client(st.port, c).variables["got"])
        }
    }
}
