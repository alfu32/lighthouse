package lh.e2e

import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * FR-TLS end to end through the real `lh` entry: the one-line failure, `--cacert`, `--insecure` and its warning in every report
 * format, `--require-tls-verify`, and `lh tls inspect|trust|list|untrust|set`. Every server listens on 127.0.0.1 with a
 * certificate made on the fly; the user's own settings are redirected to a temporary file.
 */
class TlsE2eTest {
    @TempDir lateinit var tmp: Path
    private var previous: String? = null
    private val cert = HeldCertificate.Builder().commonName("dev.internal").addSubjectAlternativeName("127.0.0.1").build()

    @BeforeEach fun isolateUserSettings() {
        previous = System.getProperty("lh.tls.config")
        System.setProperty("lh.tls.config", tmp.resolve("home/tls.yaml").toString())
    }
    @AfterEach fun restore() {
        if (previous == null) System.clearProperty("lh.tls.config") else System.setProperty("lh.tls.config", previous!!)
    }

    private fun https(held: HeldCertificate = cert, block: (MockWebServer) -> Unit) {
        val s = MockWebServer()
        s.useHttps(HandshakeCertificates.Builder().heldCertificate(held).build().sslSocketFactory())
        s.start(InetAddress.getByName("127.0.0.1"), 0)
        try { block(s) } finally { s.close() }
    }
    private fun ok() = MockResponse.Builder().code(200).body("{}").build()

    private fun collection(name: String, port: Int, extraConfig: String = ""): Fixture =
        Fixture(tmp.resolve(name))
            .write("lighthouse.yaml", "format: 1\nname: tls\n$extraConfig")
            .write("get.req.yaml", "format: 1\nname: Get\nhttp:\n  method: GET\n  url: \"https://127.0.0.1:$port/x\"\n")

    private fun fingerprint() = lh.tls.CertUtil.sha256(cert.certificate)

    @Test fun untrustedServerFailsWithOneLineSayingWhatToDo() = https { s ->
        val run = collection("c", s.port).run()
        assertEquals(1, run.code, run.cli.all)
        val line = run.cli.out.lines().single { it.contains("error:") }
        assertTrue(line.contains("Certificate for 127.0.0.1 is self-signed") && line.contains("lh tls trust 127.0.0.1:${s.port}") && line.contains("--cacert") && line.contains("--insecure"), line)
        assertFalse(run.cli.out.contains("\tat ") || run.cli.err.contains("\tat ") || run.cli.out.contains("Exception"), run.cli.all)
        assertFalse(run.cli.out.contains("DISABLED"), run.cli.out)
        assertEquals(0, run.json["summary"]!!.jsonObject["tlsVerifyDisabled"]!!.jsonPrimitive.int)
        assertEquals(0, s.requestCount)
    }

    @Test fun cacertTrustsTheServerForThisRun() = https { s ->
        val pem = tmp.resolve("dev.pem").also { Files.writeString(it, cert.certificatePem()) }
        s.enqueue(ok())
        val run = collection("c", s.port).run("--cacert", pem.toString())
        assertEquals(0, run.code, run.cli.all)
        assertFalse(run.cli.out.contains("DISABLED") || run.cli.err.contains("DISABLED"), run.cli.all)
        val missing = lh("run", tmp.resolve("c").toString(), "--cacert", tmp.resolve("nope.pem").toString())
        assertEquals(3, missing.code, missing.all)
        assertTrue(missing.err.contains("--cacert") && missing.err.contains("nope.pem"), missing.err)
    }

    @Test fun insecureSucceedsAndEveryReportFormatWarns() = https { s ->
        val fx = collection("c", s.port)
        s.enqueue(ok())
        val run = fx.run("--insecure")
        assertEquals(0, run.code, run.cli.all)
        val warning = "TLS certificate verification was DISABLED for 1 request(s)"
        assertTrue(run.cli.out.contains("WARNING: $warning"), run.cli.out)
        assertTrue(run.cli.err.contains(warning), "reports went to files: the warning is repeated on stderr\n${run.cli.err}")
        assertTrue(run.json["warnings"]!!.jsonArray.single().jsonPrimitive.content.contains(warning))
        assertEquals(1, run.json["summary"]!!.jsonObject["tlsVerifyDisabled"]!!.jsonPrimitive.int)
        assertEquals("true", run.item("Get")["tlsVerifyDisabled"].toString())
        assertTrue(run.junit.contains(warning) && run.junit.contains("lighthouse.tlsVerifyDisabled"), run.junit)
        for (format in listOf("html", "tap", "github")) {
            s.enqueue(ok())
            val c = lh("run", fx.root.toString(), "-r", format, "-k")
            assertEquals(0, c.code, c.all)
            assertTrue(c.out.contains(warning), "$format:\n${c.out}")
            assertTrue(c.err.contains(warning), "$format: stderr")
        }
    }

    @Test fun requireTlsVerifyRefusesToRun() = https { s ->
        val refused = lh("run", collection("c", s.port).root.toString(), "--insecure", "--require-tls-verify")
        assertEquals(3, refused.code, refused.all)
        assertTrue(refused.err.contains("--require-tls-verify") && refused.err.contains("get.req.yaml") && refused.err.contains("command line"), refused.err)
        val byCollection = lh("run", collection("off", s.port, "tls:\n  verify: false\n").root.toString(), "--require-tls-verify")
        assertEquals(3, byCollection.code, byCollection.all)
        assertTrue(byCollection.err.contains("set by collection"), byCollection.err)
        assertEquals(0, s.requestCount, "nothing was sent")
        // verification on everywhere: the flag changes nothing (the request then fails on trust, exit 1)
        assertEquals(1, lh("run", tmp.resolve("c").toString(), "--require-tls-verify").code)
    }

    @Test fun collectionSettingsApplyWithoutAnyFlag() = https { s ->
        s.enqueue(ok())
        val off = collection("off", s.port, "tls:\n  verify: false\n").run()
        assertEquals(0, off.code, off.cli.all)
        assertTrue(off.cli.out.contains("DISABLED for 1 request(s)"))
        s.enqueue(ok())
        val fx = collection("listed", s.port, "tls:\n  trustedCerts:\n    - certs/dev.pem\n").write("certs/dev.pem", cert.certificatePem())
        val listed = fx.run()
        assertEquals(0, listed.code, listed.cli.all)
        assertFalse(listed.cli.out.contains("DISABLED"))
    }

    @Test fun inspectShowsTheChainAndTheVerdict() = https { s ->
        val c = lh("tls", "inspect", "127.0.0.1:${s.port}")
        assertEquals(1, c.code, c.all)
        assertTrue(c.out.contains(fingerprint()) && c.out.contains("CN=dev.internal") && c.out.contains("(self-signed)") && c.out.contains("names:    127.0.0.1"), c.out)
        assertTrue(c.out.contains("verification: FAILED (self signed)"), c.out)
        val pem = tmp.resolve("dev.pem").also { Files.writeString(it, cert.certificatePem()) }
        val ok = lh("tls", "inspect", "https://127.0.0.1:${s.port}/path", "--cacert", pem.toString(), "--pem")
        assertEquals(0, ok.code, ok.all)
        assertTrue(ok.out.contains("verification: OK") && ok.out.contains("-----BEGIN CERTIFICATE-----"), ok.out)
        assertTrue(lh("tls", "inspect", "127.0.0.1:${s.port}", "-k").out.contains("verification: DISABLED"))
        val closed = java.net.ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val down = lh("tls", "inspect", "127.0.0.1:$closed", "--timeout", "2000")
        assertEquals(2, down.code, down.all)
        assertTrue(down.err.contains("cannot get a certificate from 127.0.0.1:$closed") && !down.err.contains("\tat "), down.err)
    }

    @Test fun trustThenRunSucceedsAndUntrustFailsAgain() = https { s ->
        val fx = collection("c", s.port)
        assertEquals(1, fx.run().code)

        // without --yes the user is asked; anything but yes changes nothing
        val stdin = System.`in`
        System.setIn(ByteArrayInputStream("n\n".toByteArray()))
        val declined = try { lh("tls", "trust", "127.0.0.1:${s.port}") } finally { System.setIn(stdin) }
        assertEquals(1, declined.code, declined.all)
        assertTrue(declined.out.contains(fingerprint()) && declined.out.contains("[y/N]"), declined.out)
        assertFalse(Files.exists(tmp.resolve("home/tls.yaml")))

        val trusted = lh("tls", "trust", "127.0.0.1:${s.port}", "--yes")
        assertEquals(0, trusted.code, trusted.all)
        assertTrue(trusted.out.contains(fingerprint()), trusted.out)
        val stored = Files.list(tmp.resolve("home/certs")).use { it.toList() }.single()
        assertTrue(stored.fileName.toString().startsWith("dev.internal-") && !Files.readString(stored).contains("PRIVATE"))
        assertTrue(lh("tls", "trust", "127.0.0.1:${s.port}", "--yes").out.contains("already trusted"))

        s.enqueue(ok())
        val run = fx.run()
        assertEquals(0, run.code, run.cli.all)
        assertFalse(run.cli.out.contains("DISABLED"), "trusting a certificate is not disabling verification")

        val list = lh("tls", "list")
        assertTrue(list.out.contains(fingerprint()) && list.out.contains("CN=dev.internal"), list.out)
        assertEquals(1, lh("tls", "untrust", "00:11:22:33:44").code)
        val removed = lh("tls", "untrust", fingerprint().take(23))
        assertEquals(0, removed.code, removed.all)
        assertFalse(Files.exists(stored))
        assertEquals(1, fx.run().code)
    }

    @Test fun trustIntoACollectionIsRelativeAndTravelsWithIt() = https { s ->
        val fx = collection("c", s.port)
        val c = lh("tls", "trust", "127.0.0.1:${s.port}", "--to", "collection:${fx.root}", "-y")
        assertEquals(0, c.code, c.all)
        assertTrue(c.out.contains("safe to commit"), c.out)
        val yaml = Files.readString(fx.root.resolve("lighthouse.yaml"))
        val entry = yaml.lines().single { it.trim().startsWith("- ") && it.contains("certs/") }.trim().removePrefix("- ").trim('"')
        assertTrue(entry.startsWith("certs/dev.internal-") && entry.endsWith(".pem"), yaml)
        assertTrue(Files.isRegularFile(fx.root.resolve(entry)))
        assertFalse(Files.exists(tmp.resolve("home/tls.yaml")), "the user's own settings were not touched")
        // the collection is moved: relative entries keep working
        val moved = tmp.resolve("moved")
        Files.move(fx.root, moved)
        s.enqueue(ok())
        val run = Fixture(moved).run()
        assertEquals(0, run.code, run.cli.all)
        assertTrue(lh("tls", "list", "--to", "collection:$moved").out.contains(fingerprint()))
        assertEquals(0, lh("tls", "untrust", fingerprint(), "--from", "collection:$moved").code)
        assertFalse(Files.exists(moved.resolve(entry)))
        assertEquals(3, lh("tls", "list", "--to", "collection:${tmp.resolve("nowhere")}").code)
    }

    @Test fun userSettingsSwitchVerificationOffAndBackOn() = https { s ->
        val fx = collection("c", s.port)
        val set = lh("tls", "set", "--verify", "off")
        assertEquals(0, set.code, set.all)
        assertTrue(set.out.contains("DISABLED"), set.out)
        s.enqueue(ok())
        val run = fx.run()
        assertEquals(0, run.code, run.cli.all)
        assertTrue(run.cli.out.contains("DISABLED for 1 request(s)"))
        assertTrue(lh("tls", "list").out.contains("NO (everything is accepted)"))
        assertEquals(3, lh("run", fx.root.toString(), "--require-tls-verify").code)
        assertEquals(0, lh("tls", "set", "--verify", "inherit").code)
        assertEquals(1, fx.run().code)
        assertEquals(3, lh("tls", "set", "--verify", "maybe").code)
    }

    @Test fun doctorReportsTheTrustSources() {
        val c = lh("doctor")
        assertTrue(c.out.contains("TLS trust (settings: ") && Regex("Java trust store: \\d+ trusted certificate").containsMatchIn(c.out), c.all)
        assertTrue(c.out.contains("operating system store"), c.out)
    }

    /** WebSocket (wss) and raw TLS requests in one collection run trust the same listed certificate. */
    @Test fun otherProtocolsUseTheSamePolicy() = https { s ->
        val received = CopyOnWriteArrayList<String>()
        s.enqueue(MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) { received += text; webSocket.send("echo:$text") }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, reason) }
        }).build())
        val server = HandshakeCertificates.Builder().heldCertificate(cert).build().sslContext().serverSocketFactory
            .createServerSocket(0, 10, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        val acceptor = Thread {
            while (!server.isClosed) {
                val sock = try { server.accept() as SSLSocket } catch (_: Exception) { break }
                Thread {
                    try { sock.use { val line = it.inputStream.bufferedReader().readLine(); it.outputStream.write("PONG $line\n".toByteArray()); it.outputStream.flush() } } catch (_: Exception) {}
                }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true; start() }
        try {
            val fx = Fixture(tmp.resolve("multi"))
                .write("lighthouse.yaml", "format: 1\nname: tls\n")
                .write("ws.req.yaml", """
                    format: 1
                    name: Ws
                    protocol: websocket
                    websocket:
                      url: "wss://127.0.0.1:${s.port}/ws"
                      messages:
                        - name: m
                          payload: hi
                          encoding: text
                      expectCount: 1
                """)
                .write("net.req.yaml", """
                    format: 1
                    name: Net
                    protocol: net
                    net:
                      transport: tls
                      host: 127.0.0.1
                      port: ${server.localPort}
                      payload: "PING\n"
                      framing: line
                      readUntil: "delimiter:\n"
                """)
            val before = fx.run()
            assertEquals(1, before.code, before.cli.all)
            for (name in listOf("Ws", "Net")) assertTrue(before.item(name)["error"].toString().contains("lh tls trust 127.0.0.1:"), before.item(name).toString())

            assertEquals(0, lh("tls", "trust", "127.0.0.1:${server.localPort}", "--to", "collection:${fx.root}", "--yes").code)
            val after = fx.run()
            assertEquals(0, after.code, after.cli.all)
            assertEquals(listOf("hi"), received.toList())
            assertEquals(0, after.json["summary"]!!.jsonObject["tlsVerifyDisabled"]!!.jsonPrimitive.int)
        } finally {
            server.close(); acceptor.join(2000)
        }
    }
}
