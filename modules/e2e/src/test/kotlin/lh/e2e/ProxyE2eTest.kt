package lh.e2e

import lh.nettest.*
import lh.mqtt.testing.FakeMqttBroker
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Every protocol reaching a local origin through a local fake proxy of every type, driven through the real CLI (`--proxy`).
 * Targets use the unresolvable name `origin.test`, so success proves the proxy did the name resolution and the connection.
 */
class ProxyE2eTest {
    @TempDir lateinit var tmp: Path
    private val lo = InetAddress.getByName("127.0.0.1")

    @BeforeEach fun natives() { assumeTrue(lh.script.quickjs.QuickJsScriptEngine.isAvailable(), "libqjs not bundled for this platform") }

    private var n = 0
    private fun fx(vararg files: Pair<String, String>) = Fixture(tmp.resolve("col${n++}")).also { f ->
        f.write("lighthouse.yaml", "format: 1\nname: proxy\n")
        files.forEach { (n, t) -> f.write(n, t) }
    }
    private fun httpReq(url: String) = "http.req.yaml" to "format: 1\nname: Get\nhttp:\n  method: GET\n  url: \"$url\"\nassertions:\n  - type: status\n    op: eq\n    value: \"200\"\n  - type: bodycontains\n    value: hello-origin\n"

    @Test fun `plain HTTP through an HTTP proxy with Basic auth, credentials stay with the proxy`() {
        MockWebServer().use { origin ->
            origin.start(lo, 0); origin.enqueue(MockResponse.Builder().code(200).body("hello-origin").build())
            FakeHttpProxy(InetSocketAddress(lo, origin.port), "alice" to "pw1").use { proxy ->
                val run = fx(httpReq("http://origin.test:${origin.port}/x?q=1")).run("--trust", "--proxy", "http://alice:pw1@127.0.0.1:${proxy.port}")
                assertEquals(0, run.code, run.cli.all)
                assertEquals(listOf("origin.test:${origin.port}"), proxy.targets)
                assertEquals("Basic YWxpY2U6cHcx", proxy.authHeaders.last())
                val seen = origin.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)!!
                assertNull(seen.headers["Proxy-Authorization"], "proxy credentials must never reach the origin")
                assertFalse("pw1" in run.cli.all, "the password must not be printed")
            }
        }
    }

    @Test fun `a collection proxy block applies only to a trusted collection, and never carries literal credentials`() {
        MockWebServer().use { origin ->
            origin.start(lo, 0); repeat(3) { origin.enqueue(MockResponse.Builder().code(200).body("hello-origin").build()) }
            FakeHttpProxy(InetSocketAddress(lo, origin.port), null).use { proxy ->
                val config = "format: 1\nname: proxy\nproxy:\n  mode: manual\n  type: http\n  host: 127.0.0.1\n  port: ${proxy.port}\n"
                fun col(extra: String = "") = fx(httpReq("http://origin.test:${origin.port}/")).also { it.write("lighthouse.yaml", config + extra) }
                // not trusted: the block is ignored, the request would go to origin.test directly (and fail to resolve), never to the proxy
                val untrusted = col().run("--proxy-mode", "none")
                assertTrue(proxy.targets.isEmpty(), "an untrusted collection must not steer traffic: ${proxy.targets}")
                assertEquals(1, untrusted.code, untrusted.cli.all)
                assertTrue("not trusted" in untrusted.cli.all, untrusted.cli.all)
                // trusted: used
                val trusted = col().run("--trust", "--proxy-mode", "none")
                assertEquals(0, trusted.code, trusted.cli.all)
                assertEquals(listOf("origin.test:${origin.port}"), proxy.targets)
                // literal credentials in the file are dropped with a note, not sent
                val literal = col("  user: bob\n  password: file-secret\n").run("--trust", "--proxy-mode", "none")
                assertFalse("file-secret" in literal.cli.all, literal.cli.all)
                assertTrue(proxy.authHeaders.none { it != null }, proxy.authHeaders.toString())
            }
        }
    }

    @Test fun `HTTPS through CONNECT keeps the TLS trust policy and a missing password is a clear proxy error`() {
        val ca = HeldCertificate.Builder().certificateAuthority(0).commonName("lh proxy test ca").build()
        val leaf = HeldCertificate.Builder().commonName("origin.test").addSubjectAlternativeName("origin.test").signedBy(ca).build()
        val certs = HandshakeCertificates.Builder().heldCertificate(leaf, ca.certificate).build()
        MockWebServer().use { origin ->
            origin.useHttps(certs.sslSocketFactory()); origin.start(lo, 0)
            origin.enqueue(MockResponse.Builder().code(200).body("hello-origin").build())
            val caFile = tmp.resolve("ca.pem").also { Files.writeString(it, ca.certificatePem()) }
            FakeHttpProxy(InetSocketAddress(lo, origin.port), "u" to "p").use { proxy ->
                val f = fx(httpReq("https://origin.test:${origin.port}/"))
                val ok = f.run("--trust", "--cacert", caFile.toString(), "--proxy", "http://u:p@127.0.0.1:${proxy.port}")
                assertEquals(0, ok.code, ok.cli.all + "\nproxy saw: ${proxy.requestLines} auth=${proxy.authHeaders}")
                assertEquals(listOf("origin.test:${origin.port}"), proxy.targets)
                val noPw = f.run("--trust", "--cacert", caFile.toString(), "--proxy", "http://127.0.0.1:${proxy.port}")
                assertEquals(1, noPw.code, noPw.cli.all)
                assertTrue("407" in noPw.cli.all || "Proxy" in noPw.cli.all, noPw.cli.all)
                // untrusted: the tunnel works, the origin certificate is judged by our policy
                val untrusted = f.run("--trust", "--proxy", "http://u:p@127.0.0.1:${proxy.port}")
                assertEquals(1, untrusted.code, untrusted.cli.all)
            }
        }
    }

    @Test fun `no-proxy list bypasses the proxy`() {
        MockWebServer().use { origin ->
            origin.start(lo, 0); origin.enqueue(MockResponse.Builder().code(200).body("hello-origin").build())
            FakeHttpProxy(InetSocketAddress(lo, origin.port)).use { proxy ->
                val run = fx(httpReq("http://127.0.0.1:${origin.port}/")).run("--trust", "--proxy", "http://127.0.0.1:${proxy.port}", "--no-proxy", "127.0.0.1")
                assertEquals(0, run.code, run.cli.all); assertEquals(0, proxy.connections)
            }
        }
    }

    @Test fun `WebSocket and SSE through HTTP CONNECT and SOCKS5 with remote DNS`() {
        WsEchoServer().use { ws -> SseServer().use { sse ->
            ws.arm()
            val wsPort = ws.server.port; val ssePort = sse.url.substringAfter("127.0.0.1:").substringBefore('/').toInt()
            val f = fx(
                "ws.req.yaml" to "format: 1\nname: Ws\nprotocol: websocket\nwebsocket:\n  url: \"ws://origin.test:$wsPort/ws\"\n  messages:\n    - payload: hi\n  expectCount: 2\n  idleTimeoutMs: 3000\nassertions:\n  - type: bodycontains\n    value: echo:hi\n",
            )
            FakeHttpProxy(InetSocketAddress(lo, wsPort)).use { proxy ->
                val run = f.run("--trust", "--proxy", "http://127.0.0.1:${proxy.port}")
                assertEquals(0, run.code, run.cli.all); assertEquals("origin.test:$wsPort", proxy.targets.first())
            }
            val g = fx("sse.req.yaml" to "format: 1\nname: Sse\nprotocol: sse\nsse:\n  url: \"http://origin.test:$ssePort/events\"\n  maxEvents: 3\n  durationMs: 5000\nassertions:\n  - type: message-count\n    op: eq\n    value: \"3\"\n")
            FakeSocks5(InetSocketAddress(lo, ssePort), "su" to "sp").use { socks ->
                val run = g.run("--trust", "--proxy", "socks5h://su:sp@127.0.0.1:${socks.port}")
                assertEquals(0, run.code, run.cli.all)
                assertEquals(listOf("name"), socks.addressTypes.distinct()); assertEquals("su", socks.authUser)
            }
        } }
    }

    @Test fun `raw TCP through SOCKS5 SOCKS4a and HTTP CONNECT`() {
        LineServer().use { tcp ->
            val req = "tcp.req.yaml" to "format: 1\nname: Tcp\nprotocol: net\nnet:\n  transport: tcp\n  host: origin.test\n  port: ${tcp.port}\n  payload: \"PING x\\n\"\n  framing: line\n  readUntil: \"delimiter:\\n\"\nassertions:\n  - type: bodycontains\n    value: PONG x\n"
            val f = fx(req)
            FakeSocks5(InetSocketAddress(lo, tcp.port)).use { p ->
                assertEquals(0, f.run("--trust", "--proxy", "socks5h://127.0.0.1:${p.port}").code); assertEquals(listOf("origin.test:${tcp.port}"), p.targets)
            }
            FakeSocks4(InetSocketAddress(lo, tcp.port)).use { p ->
                assertEquals(0, f.run("--trust", "--proxy", "socks4a://127.0.0.1:${p.port}").code); assertEquals(listOf("name"), p.addressTypes)
            }
            FakeHttpProxy(InetSocketAddress(lo, tcp.port)).use { p ->
                assertEquals(0, f.run("--trust", "--proxy", "http://127.0.0.1:${p.port}").code); assertEquals(listOf("origin.test:${tcp.port}"), p.targets)
            }
        }
    }

    @Test fun `MQTT over TCP through HTTP CONNECT`() {
        FakeMqttBroker().use { broker ->
            broker.publish("t/a", "v", qos = 0, retain = true)
            val f = fx("mqtt.req.yaml" to "format: 1\nname: Mqtt\nprotocol: mqtt\nmqtt:\n  url: \"mqtt://origin.test:${broker.port}\"\n  actions:\n    - type: subscribe\n      topic: t/#\n  expectCount: 1\n  idleTimeoutMs: 3000\nassertions:\n  - type: message-count\n    op: eq\n    value: \"1\"\n")
            FakeHttpProxy(InetSocketAddress(lo, broker.port)).use { p ->
                val run = f.run("--trust", "--proxy", "http://127.0.0.1:${p.port}")
                assertEquals(0, run.code, run.cli.all); assertEquals(listOf("origin.test:${broker.port}"), p.targets)
            }
        }
    }

    @Test fun `gRPC through HTTP CONNECT, and a SOCKS proxy fails instead of going direct`() {
        val f0 = fx()
        Files.createDirectories(f0.root.resolve("protos/common"))
        Files.writeString(f0.root.resolve("protos/hello.proto"), HELLO_PROTO)
        Files.writeString(f0.root.resolve("protos/common/common.proto"), COMMON_PROTO)
        val schema = lh.grpc.GrpcSchemaService().loadProtos(listOf("hello.proto"), listOf(f0.root.resolve("protos").toString()))
        GrpcGreeterServer(schema).use { srv ->
            val port = srv.target.substringAfter(':').toInt()
            f0.write("hello.req.yaml", "format: 1\nname: Hello\nprotocol: grpc\ngrpc:\n  target: \"origin.test:$port\"\n  service: lh.e2e.Greeter\n  method: SayHello\n  protoFiles:\n    - hello.proto\n  importPaths:\n    - protos\n  messages:\n    - '{\"name\": \"px\"}'\nassertions:\n  - type: status\n    op: eq\n    value: \"0\"\n")
            FakeHttpProxy(InetSocketAddress(lo, port), "g" to "h").use { p ->
                val run = f0.run("--trust", "--proxy", "http://g:h@127.0.0.1:${p.port}")
                assertEquals(0, run.code, run.cli.all); assertEquals(listOf("origin.test:$port"), p.targets)
            }
            FakeSocks5(InetSocketAddress(lo, port)).use { s ->
                val run = f0.run("--trust", "--proxy", "socks5://127.0.0.1:${s.port}")
                assertEquals(1, run.code, run.cli.all); assertEquals(0, s.connections); assertTrue("gRPC can only use HTTP" in run.cli.all, run.cli.all)
            }
        }
    }

    @Test fun `lh proxy test prints the decision and connects`() {
        EchoServer().use { echo ->
            FakeSocks5(echo.address).use { p ->
                val ok = lh("proxy", "test", "http://origin.test:${echo.port}", "--proxy", "socks5h://127.0.0.1:${p.port}")
                assertEquals(0, ok.code, ok.all); assertTrue("SOCKS5 proxy 127.0.0.1:${p.port}" in ok.out, ok.out); assertTrue("OK" in ok.out)
                val direct = lh("proxy", "test", "http://127.0.0.1:${echo.port}", "--proxy-mode", "none")
                assertEquals(0, direct.code, direct.all); assertTrue("direct" in direct.out)
            }
            val bad = lh("proxy", "test", "http://origin.test:1", "--proxy", "http://u:topsecret@127.0.0.1:${java.net.ServerSocket(0).use { it.localPort }}")
            assertEquals(2, bad.code, bad.all); assertFalse("topsecret" in bad.all)
            assertEquals(3, lh("proxy", "test", "http://x", "--proxy-mode", "manual").code)
        }
    }

    @Test fun `doctor prints the effective proxy mode with credentials masked`() {
        val d = lh("--proxy", "http://me:topsecret@10.9.9.9:3128", "doctor")
        assertTrue("Proxy: manual http 10.9.9.9:3128 (user me)" in d.out, d.all); assertFalse("topsecret" in d.all)
    }
}
