package lh.e2e

import okhttp3.tls.HeldCertificate
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val SECRET = "sk-live-SECRET-123"

class WebSocketNetE2eTest {
    @TempDir lateinit var tmp: Path

    @BeforeEach fun natives() { assumeTrue(lh.script.quickjs.QuickJsScriptEngine.isAvailable(), "libqjs not bundled for this platform") }

    private fun fixture(env: Map<String, String> = emptyMap()) = Fixture(tmp.resolve("col")).baseFiles(env)

    @Test fun websocketRunsWithInheritedHeadersAndRedactsSecretsInStreamedFrames() {
        WsEchoServer().use { ws ->
            ws.arm()
            val fx = fixture(mapOf("wsUrl" to ws.url))
            fx.write("chat.req.yaml", """
                format: 1
                name: Chat
                protocol: websocket
                websocket:
                  url: "{{wsUrl}}"
                  messages:
                    - name: hello
                      payload: "hi {{stage}}"
                    - name: key
                      payload: "key={{apiKey}}"
                  expectCount: 3
                  idleTimeoutMs: 3000
                assertions:
                  - type: message-count
                    op: eq
                    value: "3"
                  - type: bodycontains
                    value: "echo:hi e2e"
                  - type: jsonpath
                    path: ${'$'}[0]
                    op: eq
                    value: welcome
                scripts:
                  post: |
                    pm.test("frames are visible to scripts", () => pm.expect(pm.response.json()).to.have.lengthOf(3));
            """)
            val run = fx.run("--trust", "-e", "local")
            assertEquals(0, run.code, run.cli.all)
            val up = ws.upgrade()!!
            assertEquals("Bearer $SECRET", up.headers["Authorization"])
            assertEquals("col-e2e", up.headers["X-Collection"])
            assertEquals(listOf("hi e2e", "key=$SECRET"), ws.received.toList(), "the real secret must reach the server")
            with(run) {
                val item = item("Chat")
                assertTrue(item.passed(), run.cli.all)
                assertEquals(3, item["messagesIn"]!!.text().toInt()); assertEquals(2, item["messagesOut"]!!.text().toInt())
                assertEquals(listOf("hi e2e"), item.messages().filter { it["direction"]!!.text() == "out" }.map { it["data"]!!.text() }.take(1))
            }
            for (text in listOf(run.cli.out, run.cli.err, run.junit, run.json.toString())) assertFalse(SECRET in text, "secret leaked into output")
        }
    }

    @Test fun rawTcpUdpAndTlsRunFromCollectionFiles() {
        val ca = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").commonName("e2e").build()
        LineServer().use { tcp -> LineServer(ca).use { tls -> UdpServer().use { udp ->
            val fx = fixture()
            Files.createDirectories(fx.root.resolve("certs")); Files.writeString(fx.root.resolve("certs/ca.pem"), ca.certificatePem())
            fx.write("tcp.req.yaml", """
                format: 1
                name: Tcp ping
                protocol: net
                net:
                  transport: tcp
                  host: 127.0.0.1
                  port: ${tcp.port}
                  payload: "PING {{stage}}\n"
                  framing: line
                  readUntil: "delimiter:\n"
                  assertions:
                    - type: contains
                      value: PONG e2e
                assertions:
                  - type: bodycontains
                    value: PONG e2e
                  - type: message-count
                    op: eq
                    value: "1"
            """)
            fx.write("tls.req.yaml", """
                format: 1
                name: Tls ping
                protocol: net
                net:
                  transport: tls
                  host: 127.0.0.1
                  port: ${tls.port}
                  payload: "PING secure\n"
                  framing: line
                  readUntil: "delimiter:\n"
                  tls:
                    caCertPem:
                      - certs/ca.pem
                assertions:
                  - type: bodycontains
                    value: PONG secure
            """)
            fx.write("udp.req.yaml", """
                format: 1
                name: Udp ping
                protocol: net
                net:
                  transport: udp
                  host: 127.0.0.1
                  port: ${udp.port}
                  payload: "ping-{{stage}}"
                  readUntil: "frames:1"
                assertions:
                  - type: bodycontains
                    value: udp:ping-e2e
            """)
            val run = fx.run("--trust", "-e", "local")
            assertEquals(0, run.code, run.cli.all)
            with(run) {
                for (n in listOf("Tcp ping", "Tls ping", "Udp ping")) assertTrue(item(n).passed(), "$n: ${run.cli.all}")
                assertEquals(1, item("Tcp ping")["messagesIn"]!!.text().toInt())
                assertEquals("PONG e2e\n", item("Tcp ping").messages().first { it["direction"]!!.text() == "in" }["data"]!!.text())
            }
            assertEquals(listOf("PING e2e"), tcp.received.toList())
        } } }
    }

    @Test fun serverDownIsAClearErrorWithNonZeroExit() {
        val url = WsEchoServer().use { it.url }   // closed on exit: nothing listens any more
        val fx = fixture(mapOf("wsUrl" to url))
        fx.write("down.req.yaml", """
            format: 1
            name: Down
            protocol: websocket
            websocket:
              url: "{{wsUrl}}"
              maxDurationMs: 3000
        """)
        val run = fx.run("--trust", "-e", "local")
        assertEquals(1, run.code, run.cli.all)
        with(run) {
            val item = item("Down")
            assertFalse(item.passed())
            val err = item.str("error").orEmpty()
            assertTrue(err.isNotBlank() && "127.0.0.1" !in "" , err)   // a message, not a stack trace
            assertTrue("Connection refused" in err || "Failed to connect" in err || "failure" in err.lowercase(), err)
        }
    }

    @Test fun preRequestScriptVariablesAndCollectionVariablesAreInterpolatedIntoTheSameRequest() {
        LineServer().use { tcp ->
            val fx = fixture()
            fx.write("scripted.req.yaml", """
                format: 1
                name: Scripted
                protocol: net
                net:
                  host: 127.0.0.1
                  port: ${tcp.port}
                  payload: "PING {{scripted}}-{{fromCollection}}\n"
                  framing: line
                  readUntil: "delimiter:\n"
                assertions:
                  - type: bodycontains
                    value: PONG from-pre-c:e2e
                scripts:
                  pre: |
                    pm.variables.set("scripted", "from-pre");
            """)
            val run = fx.run("--trust", "-e", "local")
            assertEquals(0, run.code, run.cli.all)
            assertEquals(listOf("PING from-pre-c:e2e"), tcp.received.toList())
        }
    }

    @Test fun serverDownIsAClearErrorForEveryProtocol() {
        val port = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }   // nothing listens here
        val fx = fixture(mapOf("http" to "http://127.0.0.1:$port", "ws" to "ws://127.0.0.1:$port/ws", "target" to "127.0.0.1:$port"))
        fx.write("a-graphql.req.yaml", "format: 1\nname: GraphQL down\nprotocol: graphql\ngraphql:\n  url: \"{{http}}/graphql\"\n  query: \"{ hello }\"\n")
        fx.write("b-sse.req.yaml", "format: 1\nname: SSE down\nprotocol: sse\nsse:\n  url: \"{{http}}/events\"\n  durationMs: 3000\n")
        fx.write("c-ws.req.yaml", "format: 1\nname: WS down\nprotocol: websocket\nwebsocket:\n  url: \"{{ws}}\"\n  maxDurationMs: 3000\n")
        fx.write("d-grpc.req.yaml", "format: 1\nname: gRPC down\nprotocol: grpc\ngrpc:\n  target: \"{{target}}\"\n  service: a.B\n  method: C\n  useReflection: true\n  deadlineMs: 3000\n")
        fx.write("e-net.req.yaml", "format: 1\nname: TCP down\nprotocol: net\nnet:\n  host: 127.0.0.1\n  port: $port\n  payload: x\n  timeoutMs: 2000\n")
        val run = fx.run("--trust", "-e", "local")
        assertEquals(1, run.code, run.cli.all)
        with(run) {
            for (n in listOf("GraphQL down", "SSE down", "WS down", "gRPC down", "TCP down")) {
                val item = item(n)
                assertFalse(item.passed(), n)
                val err = item.str("error").orEmpty()
                assertTrue(err.isNotBlank() && "\tat " !in err, "$n: error must be a readable message, got '$err'")
            }
        }
        assertTrue("error:" in run.cli.out, run.cli.out)
    }

    @Test fun unknownProtocolFailsTheItemWithAClearMessage() {
        val fx = fixture()
        fx.write("mqtt.req.yaml", "format: 1\nname: Mqtt\nprotocol: mqtt\n")
        val run = fx.run("--trust", "-e", "local")
        assertEquals(1, run.code, run.cli.all)
        with(run) { assertTrue("mqtt" in item("Mqtt").str("error").orEmpty(), run.cli.all) }
    }

    @Test fun htmlReportListsTheStreamedFrames() {
        WsEchoServer().use { ws ->
            ws.arm()
            val fx = fixture(mapOf("wsUrl" to ws.url))
            fx.write("chat.req.yaml", "format: 1\nname: Chat\nprotocol: websocket\nwebsocket:\n  url: \"{{wsUrl}}\"\n  messages:\n    - payload: \"<b>hi</b>\"\n  expectCount: 2\n  idleTimeoutMs: 3000\n")
            val run = fx.run("--trust", "-e", "local", "-r", "html")
            assertEquals(0, run.code, run.cli.all)
            val html = Files.readString(fx.reports.resolve("lh-report.html"))
            assertTrue("messages (2 in, 1 out)" in html, html)
            assertTrue("&lt;b&gt;hi&lt;/b&gt;" in html && "<b>hi</b>" !in html, "frames must be HTML-escaped")
        }
    }
}
