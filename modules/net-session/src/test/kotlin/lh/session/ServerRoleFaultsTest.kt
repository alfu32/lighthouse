package lh.session

import lh.model.LhYaml
import lh.model.SessionSpec
import lh.net.ByteCodec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A client session against a server session (`role: server`), including every fault-injection step. */
class ServerRoleFaultsTest {
    private fun spec(yaml: String): SessionSpec = LhYaml.decode(SessionSpec.serializer(), yaml)
    private fun client(port: Int, yaml: String, rec: Recorder = Recorder()) =
        SessionInterpreter(spec(yaml).copy(host = "127.0.0.1", port = port.toString(), stepTimeoutMs = 3000), rec).run()

    private val greetServer = """
        role: server
        framing: line
        states:
          - name: talk
            steps:
              - {op: send, payload: 'HELLO\r\n'}
              - {op: expect, regex: '^PING (\w+)', captures: [{var: who, group: "1"}]}
              - {op: send, payload: 'PONG ${'$'}{who}\r\n'}
    """
    private val greetClient = """
        framing: line
        states:
          - name: talk
            steps:
              - {op: expect, equals: HELLO}
              - {op: send, payload: 'PING lh\r\n'}
              - {op: expect, regex: '^PONG (\w+)', captures: [{var: pong, group: "1"}]}
    """

    @Test fun `a client session talks to a server session`() {
        ScriptedPeer(spec(greetServer)).use { peer ->
            val r = client(peer.port, greetClient).mustPass()
            assertEquals("lh", r.variables["pong"])
            val s = peer.await(); assertTrue(s.ok, s.error); assertEquals("lh", s.variables["who"])
        }
    }

    @Test fun `server role keeps serving after a client that does not follow the script`() {
        ScriptedPeer(spec(greetServer)).use { peer ->
            val bad = client(peer.port, "framing: line\nstates:\n  - name: s\n    steps:\n      - {op: expect, equals: HELLO}\n      - {op: send, payload: 'NOPE\\r\\n'}\n      - {op: expect, equals: never, timeoutMs: 300}\n")
            assertFalse(bad.ok)
            assertFalse(peer.await().ok)
            client(peer.port, greetClient).mustPass()
            assertTrue(peer.await().ok)
        }
    }

    @Test fun `fault delay holds the reply back`() {
        val server = spec(greetServer.replace("- {op: send, payload: 'PONG", "- {op: delay, ms: 400}\n              - {op: send, payload: 'PONG"))
        ScriptedPeer(server).use { peer ->
            val t0 = System.nanoTime()
            client(peer.port, greetClient).mustPass()
            assertTrue((System.nanoTime() - t0) / 1_000_000 >= 350, "the reply came too early")
            peer.await()
        }
    }

    @Test fun `fault drop resets the connection instead of answering`() {
        val server = spec(greetServer.replace("- {op: send, payload: 'PONG ${'$'}{who}\\r\\n'}", "- {op: drop}"))
        ScriptedPeer(server).use { peer ->
            val r = client(peer.port, greetClient)
            assertFalse(r.ok); assertTrue(r.error!!.contains("closed by the peer"), r.error)
            assertTrue(peer.await().ok)   // dropping is the scripted outcome, not a failure of the peer
        }
    }

    @Test fun `fault garbage sends bytes that are not the protocol`() {
        val explicit = spec(greetServer.replace("- {op: send, payload: 'HELLO\\r\\n'}", "- {op: garbage, payload: 'fffe000d0a', encoding: hex}"))
        ScriptedPeer(explicit).use { peer ->
            val r = client(peer.port, greetClient)
            assertFalse(r.ok); assertTrue(r.error!!.contains("unexpected reply") && r.error!!.contains("hex fffe00"), r.error)
        }
        val random = spec("role: server\nstates:\n  - name: s\n    steps:\n      - {op: garbage, value: '12'}\n")
        ScriptedPeer(random).use { peer ->
            val r = client(peer.port, "framing: none\nstates:\n  - name: s\n    steps:\n      - {op: expect, captures: [{var: got, as: hex}]}\n").mustPass()
            val want = ByteArray(12).also { java.util.Random(0x5eedL).nextBytes(it) }
            assertEquals(ByteCodec.bytesToHex(want), r.variables["got"])
            assertTrue(peer.await().ok)
        }
    }

    @Test fun `fault truncate cuts the message short and closes`() {
        val server = spec("role: server\nstates:\n  - name: s\n    steps:\n      - {op: truncate, payload: 'HELLO WORLD\\r\\n', value: '5'}\n      - {op: send, payload: 'never sent'}\n")
        ScriptedPeer(server).use { peer ->
            val r = client(peer.port, "framing: all\nstates:\n  - name: s\n    steps:\n      - {op: expect, closeOk: true, captures: [{var: got, as: text}]}\n").mustPass()
            assertEquals("HELLO", r.variables["got"])
            assertEquals(5L, peer.await().bytesOut)
        }
    }

    @Test fun `fault slow-write limits the bytes per second`() {
        val text = "0123456789".repeat(4)
        val server = spec("role: server\nstates:\n  - name: s\n    steps:\n      - {op: slow-write, payload: '$text', value: '200'}\n")
        ScriptedPeer(server).use { peer ->
            val t0 = System.nanoTime()
            val r = client(peer.port, "framing: all\nstates:\n  - name: s\n    steps:\n      - {op: expect, closeOk: true, captures: [{var: got, as: text}]}\n").mustPass()
            val ms = (System.nanoTime() - t0) / 1_000_000
            assertEquals(text, r.variables["got"])
            assertTrue(ms >= 150, "40 bytes at 200 B/s should take about 200 ms, took $ms")
            assertEquals(40L, peer.await().bytesOut)
        }
    }

    @Test fun `server role over udp answers each datagram`() {
        val server = spec("role: server\ntransport: udp\nstates:\n  - name: s\n    steps:\n      - {op: expect, regex: '^ping'}\n      - {op: send, payload: pong}\n")
        ScriptedPeer(server).use { peer ->
            val r = client(peer.port, "transport: udp\nstates:\n  - name: s\n    steps:\n      - {op: send, payload: ping}\n      - {op: expect, equals: pong}\n").mustPass()
            assertTrue(peer.await().ok)
        }
    }
}
