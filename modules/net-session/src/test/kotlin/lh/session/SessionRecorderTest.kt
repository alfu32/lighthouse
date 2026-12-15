package lh.session

import lh.model.LhYaml
import lh.model.Request
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Record to session: a relay in front of an in-process fake, then the recorded definition replayed against a fresh fake. */
class SessionRecorderTest {
    private fun lineServer(seen: MutableList<String> = CopyOnWriteArrayList()) = FakeServer { w ->
        w.line("220 fake ready")
        while (true) {
            val l = try { w.readLine() } catch (e: java.io.EOFException) { return@FakeServer }
            seen += l
            if (l == "QUIT") { w.line("221 bye"); return@FakeServer }
            w.line("250 ok ${'$'}{x} $l")
        }
    }

    private val chat = """
        framing: line
        states:
          - name: s
            steps:
              - {op: expect, startsWith: '220'}
              - {op: send, payload: 'HELO a\b\r\n'}
              - {op: expect, startsWith: '250'}
              - {op: send, payload: 'QUIT\r\n'}
              - {op: expect, startsWith: '221'}
    """.trimIndent()

    private fun run(port: Int, yaml: String) =
        SessionInterpreter(LhYaml.decode(lh.model.SessionSpec.serializer(), yaml).copy(host = "127.0.0.1", port = port.toString(), stepTimeoutMs = 3000)).run()

    @Test fun `a text conversation is recorded as send and expect steps and replays`() {
        val seen = CopyOnWriteArrayList<String>()
        val yaml: String
        lineServer(seen).use { server ->
            SessionRecorder("127.0.0.1", server.port).use { rec ->
                run(rec.port, chat).mustPass()
                assertTrue(rec.await(5_000)); server.check()
                val req = rec.toRequest("Recorded chat")
                yaml = LhYaml.encode(Request.serializer(), req)
                assertFalse(rec.tlsDetected)
            }
        }
        assertEquals(listOf("HELO a\\b", "QUIT"), seen.toList())
        val back = LhYaml.decode(Request.serializer(), yaml)
        assertEquals("session", back.protocol)
        val spec = back.session!!
        assertEquals("line", spec.framing)
        val steps = spec.states.single().steps
        assertEquals(listOf("expect", "send", "expect", "send", "expect"), steps.map { it.op })
        assertEquals("220 fake ready", steps[0].startsWith); assertEquals("HELO a\\\\b\\r\\n", steps[1].payload); assertEquals("QUIT\\r\\n", steps[3].payload)
        assertTrue(steps[2].startsWith!!.startsWith("250 ok $\$"), steps[2].startsWith)   // the "${x}" in the reply is escaped, not a variable
        // replay against a fresh server
        val replayed = CopyOnWriteArrayList<String>()
        lineServer(replayed).use { s2 ->
            val r = SessionInterpreter(spec.copy(host = "127.0.0.1", port = s2.port.toString(), stepTimeoutMs = 3000)).run().mustPass(); s2.check()
            assertEquals(5, r.framesIn + r.framesOut)
            assertEquals(seen.toList(), replayed.toList())
        }
    }

    @Test fun `a binary conversation is recorded as hex and keeps the first bytes of each reply`() {
        FakeServer { w -> check(w.readN(4).contentEquals(hex("0102ff00"))); w.write(hex("80ff00010203040506070809 0a0b0c0d0e0f1011".replace(" ", ""))) }.use { server ->
            SessionRecorder("127.0.0.1", server.port).use { rec ->
                val c = "framing: none\nstates:\n  - name: s\n    steps:\n      - {op: send, encoding: hex, payload: '0102ff00'}\n      - {op: expect, hex: '80ff'}\n"
                run(rec.port, c).mustPass(); assertTrue(rec.await(5_000)); server.check()
                val spec = rec.toSpec()
                assertEquals(null, spec.framing)
                val steps = spec.states.single().steps
                assertEquals("hex", steps[0].encoding); assertEquals("0102ff00", steps[0].payload)
                assertEquals("expect", steps[1].op); assertEquals("80ff000102030405060708090a0b0c0d", steps[1].hex)
                FakeServer { w -> check(w.readN(4).contentEquals(hex("0102ff00"))); w.write(hex("80ff000102030405060708090a0b0c0d0e0f1011")) }.use { s2 ->
                    SessionInterpreter(spec.copy(host = "127.0.0.1", port = s2.port.toString(), stepTimeoutMs = 3000)).run().let { assertTrue(it.ok, it.error) }
                }
            }
        }
    }

    @Test fun `tls is passed through and reported, an unreachable target is an error`() {
        val tls = Tls(java.nio.file.Files.createTempDirectory("lh-rec"))
        FakeServer(tls, implicitTls = true) { w -> w.say("secret\n") }.use { server ->
            SessionRecorder("127.0.0.1", server.port).use { rec ->
                val spec = lh.model.SessionSpec(transport = "tls", host = "127.0.0.1", port = rec.port.toString(), tls = tls.trust, framing = "line", stepTimeoutMs = 3000,
                    states = listOf(lh.model.SessionState("s", steps = listOf(lh.model.SessionStep(op = "expect", equals = "secret")))))
                SessionInterpreter(spec).run().mustPass()
                assertTrue(rec.await(5_000))
                assertTrue(rec.tlsDetected); assertTrue(rec.recorded.isEmpty()); assertTrue(rec.encryptedBytes > 0)
                assertTrue(rec.toRequest("t").docs!!.contains("TLS"))
            }
        }
        val dead = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }
        SessionRecorder("127.0.0.1", dead, connectTimeoutMs = 1000).use { rec ->
            runCatching { run(rec.port, "states:\n  - name: s\n    steps:\n      - {op: send, payload: x}\n      - {op: expect, timeoutMs: 500}\n") }
            assertTrue(rec.await(5_000))
            assertTrue(rec.error!!.contains("cannot connect"), rec.error)
        }
    }
}
