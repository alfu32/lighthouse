package lh.cli

import lh.model.LhYaml
import lh.model.SessionSpec
import lh.session.SessionInterpreter
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/** `lh mock run|start|status|logs|stop` with a `role: server` negotiation session. */
class MockSessionCliTest {
    @TempDir lateinit var tmp: Path

    private fun stream() = ByteArrayOutputStream().let { it to PrintStream(it, true) }
    private fun eventually(what: String, cond: () -> Boolean) {
        val end = System.nanoTime() + 15_000_000_000L
        while (System.nanoTime() < end) { if (runCatching(cond).getOrDefault(false)) return; Thread.sleep(40) }
        fail("timed out waiting for $what")
    }

    private fun sessionFile(name: String): Path = tmp.resolve("$name.req.yaml").also {
        Files.writeString(it, """
            format: 1
            name: $name
            protocol: session
            session:
              role: server
              framing: line
              states:
                - name: talk
                  steps:
                    - {op: send, payload: 'HELLO\r\n'}
                    - {op: expect, regex: '^SAY (.*)${'$'}', captures: [{var: said, group: "1"}]}
                    - {op: send, payload: 'OK ${'$'}{said}\r\n'}
        """.trimIndent())
    }

    private fun talk(port: Int) = SessionInterpreter(LhYaml.decode(SessionSpec.serializer(),
        "framing: line\nstates:\n  - name: s\n    steps:\n      - {op: expect, equals: HELLO}\n      - {op: send, payload: 'SAY mock\\r\\n'}\n      - {op: expect, regex: '^OK (.*)${'$'}', captures: [{var: echo, group: \"1\"}]}\n")
        .copy(host = "127.0.0.1", port = port.toString(), stepTimeoutMs = 3000)).run()

    @Test fun `mock run serves a server session in the foreground and logs each client`() {
        val (outBytes, out) = stream(); val (errBytes, err) = stream()
        val stop = CountDownLatch(1)
        var code = -1
        val t = thread { code = MockService.serve(sessionFile("fg"), out, err, stop, watch = false) }
        eventually("banner") { "serving" in errBytes.toString() }
        val port = Regex("tcp://127\\.0\\.0\\.1:(\\d+)").find(errBytes.toString())!!.groupValues[1].toInt()
        assertTrue("session state(s)" in errBytes.toString(), errBytes.toString())
        assertEquals("mock", talk(port).mustOk().variables["echo"])
        eventually("log line") { outBytes.toString().lines().any { "SESSION 127.0.0.1:" in it && "-> - talk" in it } }
        stop.countDown(); t.join(10_000)
        assertEquals(0, code)
    }

    @Test fun `mock start registers a server session and status, logs and stop manage it`() {
        val reg = MockRegistry(tmp.resolve("home"))
        val (_, out) = stream()
        MockService.start(sessionFile("bgs"), out, reg)
        try {
            val entry = reg.get("bgs") ?: fail("not registered")
            assertTrue(entry.baseUrl.startsWith("tcp://127.0.0.1:"), entry.baseUrl)
            assertEquals("mock", talk(entry.port).mustOk().variables["echo"])
            val (s, sOut) = stream(); MockService.status(sOut, reg)
            assertTrue("bgs" in s.toString() && entry.baseUrl in s.toString(), s.toString())
            eventually("log line in file") { Files.readString(Path.of(entry.log)).contains("SESSION 127.0.0.1:") }
            val (l, lOut) = stream(); MockService.logs("bgs", 20, false, lOut, registry = reg)
            assertTrue("SESSION" in l.toString(), l.toString())
        } finally {
            val (stopped, sOut) = stream()
            val entry = reg.get("bgs")
            MockService.stop(listOf("bgs"), false, sOut, reg)
            assertTrue("stopped mock 'bgs'" in stopped.toString())
            if (entry != null) {
                assertTrue(ProcessHandle.of(entry.pid).map { !it.isAlive }.orElse(true), "the mock process must be gone after stop")
                // Windows releases a terminated process's file handles a moment after it exits; @TempDir cleanup must not race that.
                eventually("log file released") { runCatching { Files.deleteIfExists(Path.of(entry.log)) }.isSuccess }
            }
        }
        assertTrue(reg.list().isEmpty())
    }

    private fun lh.session.SessionResult.mustOk() = also { if (!ok) fail("session failed: $error") }
}
