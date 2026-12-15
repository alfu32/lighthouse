package lh.session

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import lh.exec.Direction
import lh.exec.ExecEvent
import lh.exec.ResolvedRequest
import lh.model.LhYaml
import lh.model.Request
import lh.model.SessionCapture
import lh.model.SessionCase
import lh.model.SessionSpec
import lh.model.SessionState
import lh.model.SessionStep
import lh.net.Checksums
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SessionCoreTest {
    private fun spec(port: Int, yaml: String): SessionSpec = LhYaml.decode(SessionSpec.serializer(), yaml).copy(host = "127.0.0.1", port = port.toString())
    private fun run(port: Int, yaml: String, listener: SessionListener = Recorder()) = SessionInterpreter(spec(port, yaml), listener).run()

    @Test fun `variables, filters and escaping`() {
        val v = SessionVars(mapOf("a" to "héllo", "h" to "00ff10", "empty" to "", "q" to "\"quoted\"\n"))
        assertEquals("héllo|68c3a96c6c6f|aMOpbGxv|6|HÉLLO", v.text("\${a}|\${a|hex}|\${a|base64}|\${a|len}|\${a|upper}"))
        assertEquals("3", v.text("\${h|unhex|len}"))
        assertEquals("fallback/fallback/", v.text("\${missing:-fallback}/\${empty:-fallback}/\${missing}"))
        assertEquals("\\\"quoted\\\"\\n", v.text("\${q|json}"))
        assertEquals("\${a} stays", v.text("$\${a} stays"))
        assertEquals("\\x22\\x71", v.escaped("\${q}").take(8), "values are byte-escaped in payload contexts")
        assertEquals("00ff10", v.escaped("\${h|raw}"))
        assertFailsWith<SessionException> { v.text("\${a|nope}") }
        assertFailsWith<SessionException> { v.text("\${a|unhex}") }
    }

    @Test fun `integer expressions and conditions`() {
        assertEquals(26L, IntExpr.eval(" 2 + 3 * (0x0A - 2) ")); assertEquals(-3L, IntExpr.eval("-7 / 2")); assertEquals(1L, IntExpr.eval("7 % 2"))
        assertFailsWith<SessionException> { IntExpr.eval("1 +") }; assertFailsWith<SessionException> { IntExpr.eval("1 / 0") }; assertFailsWith<SessionException> { IntExpr.eval("2 x") }
        val v = SessionVars(mapOf("code" to "250", "caps" to "AUTH PLAIN\nSTARTTLS", "evil" to "1 || true", "zero" to "0", "name" to "abc"))
        fun c(s: String) = Condition.eval(s, v)
        assertTrue(c("\${code} == 250")); assertTrue(c("\${code} == 0250")); assertTrue(c("\${code} != 251")); assertTrue(c("\${code} >= 200 && \${code} < 300"))
        assertTrue(c("\${name} == abc")); assertTrue(c("\${name} < abd")); assertTrue(c("\${name} == \"abc\""))
        assertTrue(c("\${caps} contains STARTTLS")); assertTrue(c("\${caps} matches (?m)^START")); assertTrue(c("\${name} startsWith ab")); assertTrue(c("\${name} endsWith bc"))
        assertTrue(c("defined code")); assertFalse(c("defined nope")); assertTrue(c("not defined nope")); assertTrue(c("!\${zero}")); assertFalse(c("\${missing}")); assertTrue(c("\${name}"))
        assertTrue(c("\${code} == 1 || \${code} == 250")); assertFalse(c("\${code} == 1 || \${code} == 2 && true"))
        assertFalse(c("\${evil} == 2"), "an operator inside a value cannot change the condition")
        assertTrue(c("else")); assertTrue(c(""))
    }

    /** A custom binary protocol, client AND server written in the session language: `LEN(2) TYPE(1) BODY CRC16(2)` frames. */
    private val binaryServer = """
        framing: 'length:0,2,be,0'
        states:
          - name: hello
            steps:
              - {op: expect, hex: '01', offset: "2", captures: [{var: client, offset: "3", length: "4", as: text}, {var: body, offset: "2", length: "5"}, {var: crc, offset: "7", length: "2"}]}
              - {op: compute, var: expected, value: '@{u16(crc16(unhex("${'$'}{body}")))}'}
              - {op: branch, cases: [{when: '${'$'}{crc} != ${'$'}{expected}', goto: bad}]}
              - {op: send, encoding: template, payload: '@{u16(len(${'$'}m))}@[m]@[c]\x81@{u32(0x0BADCAFE)}@[/c]@{u16(crc16(${'$'}c))}@[/m]'}
              - {op: goto, goto: loop}
          - name: loop
            maxVisits: 10
            steps:
              - {op: expect, closeOk: true, captures: [{var: type, offset: "2", length: "1", as: uint}, {var: n, offset: "3", length: "1", as: uint}]}
              - op: branch
                cases:
                  - {when: '${'$'}{last.hex} == ""', goto: done}
                  - {when: '${'$'}{type} == 2', goto: reply}
                otherwise: bad
          - name: reply
            maxVisits: 10
            steps:
              - {op: incr, var: n, value: "1"}
              - {op: send, encoding: template, payload: '@{u16(len(${'$'}m))}@[m]@[c]\x82@{u8(${'$'}{n|raw})}@[/c]@{u16(crc16(${'$'}c))}@[/m]', goto: loop}
          - name: bad
            steps:
              - {op: send, encoding: hex, payload: '0003 ff 0000'}
          - name: done
            steps: []
    """.trimIndent()

    private val binaryClient = """
        framing: 'length:0,2,be,0'
        export: [session.token, counter]
        vars: {counter: "0"}
        states:
          - name: hello
            steps:
              - {op: send, name: HELLO, encoding: template, payload: '@{u16(len(${'$'}m))}@[m]@[c]\x01LHC1@[/c]@{u16(crc16(${'$'}c))}@[/m]'}
              - op: expect
                name: WELCOME
                hex: '?? ?? 81'
                captures:
                  - {var: session.token, offset: "3", length: "4", as: hex}
                  - {var: body, offset: "2", length: "5"}
                  - {var: crc, offset: "7", length: "2", as: uint}
              - {op: compute, var: expected, as: text, value: '@{str(crc16(unhex("${'$'}{body}")))}'}
              - {op: assert, name: welcome CRC is valid, when: '${'$'}{crc} == ${'$'}{expected}', required: true}
              - {op: goto, goto: count}
          - name: count
            maxVisits: 10
            steps:
              - {op: send, name: INCR, encoding: template, payload: '@{u16(len(${'$'}m))}@[m]@[c]\x02@{u8(${'$'}{counter|raw})}@[/c]@{u16(crc16(${'$'}c))}@[/m]'}
              - {op: expect, hex: '82', offset: "2", captures: [{var: counter, offset: "3", length: "1", as: uint}]}
              - {op: branch, cases: [{when: '${'$'}{counter} < 3', goto: count}]}
    """.trimIndent()

    @Test fun `custom binary protocol with CRC runs against a scripted peer in the server role`() {
        ScriptedPeer(LhYaml.decode(SessionSpec.serializer(), binaryServer)).use { peer ->
            val rec = Recorder()
            val r = run(peer.port, binaryClient, rec).mustPass()
            assertEquals(mapOf("session.token" to "0badcafe", "counter" to "3"), r.exported)
            assertEquals(listOf("hello", "count", "count", "count"), rec.states.toList())
            assertEquals(listOf(Triple("welcome CRC is valid", true, null)), rec.tests.toList())
            assertEquals(4, r.framesOut); assertEquals(4, r.framesIn)
            val first = r.transcript.entries.first()
            assertEquals(Direction.OUT, first.direction)
            val crc = Checksums.crc16Modbus(byteArrayOf(1) + "LHC1".toByteArray())
            assertEquals("0007014c484331%04x".format(crc), lh.net.ByteCodec.bytesToHex(r.transcript.bytes(Direction.OUT).copyOfRange(0, 9)))
            val server = peer.await()
            assertTrue(server.ok, server.error); assertEquals("done", server.endState); assertEquals("LHC1", server.variables["client"])
        }
    }

    @Test fun `scripted peer speaks udp and the client retransmits until it answers`() {
        val server = LhYaml.decode(SessionSpec.serializer(), """
            transport: udp
            stepTimeoutMs: 300
            states:
              - name: s
                steps:
                  - {op: expect, startsWith: 'PING '}
                  - {op: expect, startsWith: 'PING ', captures: [{var: n, regex: 'PING (\d+)'}]}
                  - {op: send, payload: 'PONG ${'$'}{n}'}
        """.trimIndent())
        ScriptedPeer(server).use { peer ->
            val r = run(peer.port, """
                transport: udp
                states:
                  - name: c
                    steps:
                      - {op: send, payload: 'PING 7'}
                      - {op: expect, regex: '^PONG (\d+)$', timeoutMs: 150, retransmit: 3, captures: [{var: echoed, group: "1", as: int}]}
            """.trimIndent()).mustPass()
            assertEquals("7", r.variables["echoed"]); assertEquals(2, r.framesOut, "one retransmit: the peer answers the second datagram")
            assertTrue(peer.await().ok)
        }
    }

    @Test fun `framing can change mid stream without losing pipelined bytes`() {
        // Everything arrives in one segment: two lines, a 5 byte blob, a TLV, then text until close.
        FakeServer { w -> w.readLine(); w.write("L1\r\nL2\r\nABCDE".toByteArray() + hex("07021234") + "tail-1\ntail-2".toByteArray()) }.use { s ->
            val r = run(s.port, """
                framing: 'delimiter:\r\n'
                states:
                  - name: a
                    steps:
                      - {op: send, payload: 'go\r\n'}
                      - {op: wait, ms: 150}
                      - {op: expect, equals: L1}
                      - {op: expect, framing: 'fixed:1', captures: [{var: c1, as: text}]}
                      - {op: expect, framing: line, captures: [{var: l2, as: text}]}
                      - {op: expect, framing: 'fixed:2+3', captures: [{var: blob, as: text}]}
                      - {op: expect, framing: 'tlv:1,1', captures: [{var: tlv, tlvTag: "07"}, {var: none, tlvTag: "09"}]}
                      - {op: expect, framing: all, closeOk: true, captures: [{var: rest, as: text}]}
            """.trimIndent()).mustPass()
            assertEquals("L", r.variables["c1"]); assertEquals("2", r.variables["l2"]); assertEquals("ABCDE", r.variables["blob"])
            assertEquals("1234", r.variables["tlv"]); assertNull(r.variables["none"]); assertEquals("tail-1\ntail-2", r.variables["rest"])
        }
    }

    @Test fun `timeouts, onTimeout, otherwise, peer close, maxVisits and fail are reported with state and step`() {
        fun silent() = FakeServer { w -> w.readByte() }
        silent().use { s ->
            val r = run(s.port, "states: [{name: wait, steps: [{op: expect, name: greeting, timeoutMs: 120}]}]")
            assertEquals("state 'wait', step 'greeting': no reply within 120 ms", r.error); assertFalse(r.ok)
        }
        silent().use { s ->
            val r = run(s.port, "states: [{name: a, steps: [{op: expect, timeoutMs: 100, onTimeout: quiet}]}, {name: quiet, steps: [{op: set, var: x, value: y}]}]").mustPass()
            assertEquals("quiet", r.endState); assertEquals("y", r.variables["x"])
        }
        silent().use { s ->
            val r = run(s.port, "timeoutMs: 250\nstates: [{name: a, maxVisits: 100000, steps: [{op: wait, ms: 20}, {op: goto, goto: a}]}]")
            assertTrue(r.error!!.contains("session timeout after 250 ms"), r.error)
        }
        silent().use { s ->
            val r = run(s.port, "states: [{name: a, maxVisits: 3, steps: [{op: goto, goto: a}]}]")
            assertEquals("state 'a': entered more than 3 times (maxVisits)", r.error)
        }
        FakeServer { w -> w.line("500 no") }.use { s ->
            val r = run(s.port, "framing: line\nstates: [{name: a, steps: [{op: expect, regex: '^2'}]}]")
            assertEquals("state 'a', step 'expect#1': unexpected reply: \"500 no\"", r.error)
            val o = run(s.port, "framing: line\nstates: [{name: a, steps: [{op: expect, regex: '^2', otherwise: b}]}, {name: b, steps: [{op: fail, message: 'server said ${'$'}{last}'}]}]")
            assertEquals("state 'b', step 'fail#1': server said 500 no", o.error)
        }
        FakeServer { }.use { s ->
            assertEquals("state 'a', step 'expect#1': connection closed by the peer", run(s.port, "states: [{name: a, steps: [{op: expect}]}]").error)
            run(s.port, "states: [{name: a, steps: [{op: expect, closeOk: true}, {op: end}, {op: fail}]}]").mustPass()
        }
        val refused = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }
        assertFalse(run(refused, "states: [{name: a, steps: []}]").ok)
        assertTrue(SessionInterpreter(SessionSpec(host = "127.0.0.1", port = "abc", states = listOf(SessionState("a")))).run().error!!.contains("'port' must be 1-65535"))
        assertTrue(SessionInterpreter(SessionSpec(port = "9", states = listOf(SessionState("a")))).run().error!!.contains("'host' is required"))
    }

    @Test fun `unknown ops, bad jumps and parameter validation fail clearly`() {
        FakeServer { w -> w.readByte() }.use { s ->
            assertTrue(run(s.port, "states: [{name: a, steps: [{op: dance}]}]").error!!.contains("unknown op 'dance'"))
            assertEquals("state 'a', step 'goto#1': goto unknown state 'zz'", run(s.port, "states: [{name: a, steps: [{op: goto, goto: zz}]}]").error)
            assertTrue(run(s.port, "states: [{name: a}, {name: a}]").error!!.contains("duplicate state name(s): a"))
            assertTrue(run(s.port, "states: []").error!!.contains("no states defined"))
            val params = "params: [{name: n, type: int}, {name: mode, type: enum, options: [x, y], default: x}, {name: need, required: true}]\nstates: [{name: a}]\n"
            assertTrue(run(s.port, params + "with: {need: '1', n: abc}").error!!.contains("parameter 'n' must be an integer"))
            assertTrue(run(s.port, params + "with: {need: '1', mode: z}").error!!.contains("must be one of x, y"))
            assertTrue(run(s.port, params + "with: {mode: x}").error!!.contains("parameter 'need' is required"))
            assertTrue(run(s.port, params + "with: {need: '1', typo: x}").error!!.contains("unknown parameter 'typo'"))
            run(s.port, params + "with: {need: '1', n: '5'}").mustPass()
        }
    }

    @Test fun `cancellation stops a waiting session and step hooks can pause it`() {
        FakeServer { w -> w.readByte() }.use { s ->
            val cancel = AtomicBoolean(false); val waiting = CountDownLatch(1)
            val listener = object : SessionListener {
                override fun onStep(state: String, index: Int, step: SessionStep, label: String) { if (step.op == "expect") waiting.countDown() }
                override fun cancelled() = cancel.get()
            }
            val t = java.util.concurrent.CompletableFuture.supplyAsync { run(s.port, "states: [{name: a, steps: [{op: expect, timeoutMs: 20000}]}]", listener) }
            assertTrue(waiting.await(5, TimeUnit.SECONDS)); cancel.set(true)
            val r = t.get(5, TimeUnit.SECONDS)
            assertTrue(r.cancelled); assertFalse(r.ok)
        }
    }

    @Test fun `engine emits the documented events, hides sensitive payloads and exports variables`() {
        FakeServer { w -> w.line("HELLO srv-9"); val l = w.readLine(); w.line(if (l == "LOGIN hunter2") "OK token=abc123" else "NO") }.use { s ->
            val session = spec(s.port, """
                framing: line
                export: [token]
                params: [{name: password, type: secret}]
                with: {password: hunter2}
                states:
                  - name: greet
                    steps:
                      - {op: expect, name: banner, regex: '^HELLO (\S+)', captures: [{var: server, group: "1"}]}
                      - {op: send, name: login, sensitive: true, payload: 'LOGIN ${'$'}{password}\r\n'}
                      - {op: expect, regex: '^OK token=(\w+)', captures: [{var: token, group: "1"}]}
                      - {op: assert, name: token issued, when: 'defined token'}
            """.trimIndent())
            val events = runBlocking { SessionEngine().execute(ResolvedRequest(Request(name = "login", protocol = "session", session = session), emptyMap())).toList() }
            assertIs<ExecEvent.Started>(events.first()); assertIs<ExecEvent.Completed>(events.last())
            val messages = events.filterIsInstance<ExecEvent.Message>()
            assertEquals(listOf(Direction.IN, Direction.OUT, Direction.IN), messages.map { it.direction })
            assertEquals("<hidden: 15 bytes>", String(messages[1].payload))
            assertFalse(events.any { it.toString().contains("hunter2") || (it is ExecEvent.Message && String(it.payload).contains("hunter2")) || (it is ExecEvent.Log && it.text.contains("hunter2")) })
            assertEquals(listOf(ExecEvent.TestResult("token issued", true, null)), events.filterIsInstance<ExecEvent.TestResult>())
            assertTrue(events.filterIsInstance<ExecEvent.Log>().any { it.text == "[greet/banner] expect" })
            val resp = events.filterIsInstance<ExecEvent.Response>().single().response
            assertEquals(200, resp.status)
            assertEquals("abc123", resp.headers.first { it.first == "x-session-export-token" }.second)
            val json = Json.parseToJsonElement(String(resp.body)).jsonObject
            assertEquals("srv-9", json["variables"]!!.jsonObject["server"]!!.jsonPrimitive.content)
            assertNull(json["variables"]!!.jsonObject["password"], "secret parameters are not in the result")
        }
        FakeServer { w -> w.line("NOPE") }.use { s ->
            val session = spec(s.port, "framing: line\nstates: [{name: a, steps: [{op: expect, regex: '^HELLO'}]}]")
            val events = runBlocking { SessionEngine().execute(ResolvedRequest(Request(name = "x", protocol = "session", session = session), emptyMap())).toList() }
            val failed = events.filterIsInstance<ExecEvent.Failed>().single()
            assertEquals("session failed: state 'a', step 'expect#1': unexpected reply: \"NOPE\"", failed.error)
            assertFalse(events.any { it is ExecEvent.Completed || it is ExecEvent.Response })
        }
        val events = runBlocking { SessionEngine().execute(ResolvedRequest(Request(name = "x", protocol = "session", session = SessionSpec(library = "nope", host = "h")), emptyMap())).toList() }
        assertTrue(events.filterIsInstance<ExecEvent.Failed>().single().error.contains("unknown library protocol 'nope'"))
    }

    @Test fun `engine is discoverable through ServiceLoader`() {
        val ids = java.util.ServiceLoader.load(lh.exec.ProtocolEngine::class.java).map { it.id }
        assertTrue("session" in ids, ids.toString())
    }

    @Test fun `session yaml round trips`() {
        val s = SessionSpec(host = "h", port = "1", framing = "line", states = listOf(SessionState("a", steps = listOf(
            SessionStep(op = "expect", regex = "^x", captures = listOf(SessionCapture(`var` = "v", group = "1", `as` = "int")), otherwise = "a"),
            SessionStep(op = "branch", cases = listOf(SessionCase(`when` = "\${v} == 1", goto = "a"))),
        ))))
        val yaml = LhYaml.encode(SessionSpec.serializer(), s)
        assertEquals(s, LhYaml.decode(SessionSpec.serializer(), yaml))
        assertTrue(yaml.contains("op: expect") && yaml.contains("when: "), yaml)
    }
}
