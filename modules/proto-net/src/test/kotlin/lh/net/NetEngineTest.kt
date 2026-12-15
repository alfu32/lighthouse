package lh.net

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import lh.exec.Direction
import lh.exec.ExecEvent
import lh.exec.HttpResponse
import lh.exec.ProtocolEngine
import lh.exec.ResolvedRequest
import lh.model.NetAssertion
import lh.model.NetFramer
import lh.model.NetSpec
import lh.model.NetTermination
import lh.model.NetTls
import lh.model.NetUdp
import lh.model.Request
import okhttp3.tls.HandshakeCertificates
import org.junit.jupiter.api.io.TempDir
import java.net.ServerSocket
import java.nio.file.Path
import java.util.ServiceLoader
import javax.net.ssl.SSLSocket
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// NOTE: every @Test returns Unit on purpose: JUnit 5 silently skips test methods with another return type.
class NetEngineTest {
    private val engine = NetEngine()

    private fun run(spec: NetSpec): List<ExecEvent> =
        runBlocking { engine.execute(ResolvedRequest(Request(name = "t", protocol = "net", net = spec), emptyMap())).toList() }

    private val List<ExecEvent>.response: HttpResponse get() = filterIsInstance<ExecEvent.Response>().single().response
    private val List<ExecEvent>.failure: ExecEvent.Failed? get() = filterIsInstance<ExecEvent.Failed>().singleOrNull()
    private val List<ExecEvent>.inFrames: List<ByteArray> get() = filterIsInstance<ExecEvent.Message>().filter { it.direction == Direction.IN }.map { it.payload }
    private val List<ExecEvent>.tests: List<ExecEvent.TestResult> get() = filterIsInstance<ExecEvent.TestResult>()
    private fun header(r: HttpResponse, k: String) = r.headers.first { it.first == k }.second
    private fun List<ExecEvent>.assertOk() { assertNull(failure?.error, "unexpected failure"); assertTrue(last() is ExecEvent.Completed) }

    private fun spec(port: Int, payload: String = "", until: String = "idle", framing: String = "none", transport: String = "tcp", timeoutMs: Long = 3000, idleMs: Long = 150) =
        NetSpec(transport = transport, host = LOOP, port = port, payload = payload, readUntil = until, framing = framing, timeoutMs = timeoutMs, idleMs = idleMs)

    @Test
    fun serviceLoaderFindsEngine() {
        val ids = ServiceLoader.load(ProtocolEngine::class.java).map { it.id }
        assertTrue("net" in ids, "engines: $ids")
    }

    @Test
    fun tcpEchoEndsOnIdleAndEmitsEventSequence() {
        TcpServer.echo().use { srv ->
            val ev = run(spec(srv.port, "hello"))
            ev.assertOk()
            assertTrue(ev.first() is ExecEvent.Started)
            val out = ev.filterIsInstance<ExecEvent.Message>().first()
            assertEquals(Direction.OUT, out.direction)
            assertEquals("hello", String(out.payload))
            assertEquals(5L, ev.filterIsInstance<ExecEvent.Sent>().single().bytes)
            assertEquals(listOf("hello"), ev.inFrames.map { String(it) })
            val r = ev.response
            assertEquals(200, r.status)
            assertEquals("hello", String(r.body))
            assertEquals("idle", header(r, "x-net-terminated-by"))
            assertEquals("127.0.0.1:${srv.port}", header(r, "x-net-remote"))
            assertEquals("5", header(r, "x-net-bytes-out"))
            assertEquals("5", header(r, "x-net-bytes-in"))
            assertTrue(ev.filterIsInstance<ExecEvent.Log>().any { it.level == "debug" && "68 65 6c 6c 6f" in it.text }, "transcript hexdump log missing")
            // event order: Started < Message(OUT) < Message(IN) < Response < Completed
            val idx = { c: Class<*> -> ev.indexOfFirst { c.isInstance(it) } }
            assertTrue(idx(ExecEvent.Started::class.java) < idx(ExecEvent.Message::class.java))
            assertTrue(idx(ExecEvent.Message::class.java) < idx(ExecEvent.Response::class.java))
            assertTrue(idx(ExecEvent.Response::class.java) < idx(ExecEvent.Completed::class.java))
        }
    }

    @Test
    fun hexAndBase64Payloads() {
        TcpServer.echo().use { srv ->
            val hex = run(spec(srv.port, "de ad be ef").copy(payloadEncoding = "hex"))
            assertContentEquals(byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte()), hex.response.body)
            val b64 = run(spec(srv.port, "AAH/").copy(payloadEncoding = "base64"))
            assertContentEquals(byteArrayOf(0, 1, 0xFF.toByte()), b64.response.body)
        }
    }

    @Test
    fun templatePayloadIsRendered() {
        TcpServer.echo().use { srv ->
            val ev = run(spec(srv.port, "@{u16(len(\$next))}abc").copy(payloadEncoding = "template"))
            assertContentEquals(byteArrayOf(0, 3, 'a'.code.toByte(), 'b'.code.toByte(), 'c'.code.toByte()), ev.response.body)
        }
    }

    @Test
    fun invalidTemplateFailsBeforeConnecting() {
        TcpServer.echo().use { srv ->
            val ev = run(spec(srv.port, "@{nope(1)}").copy(payloadEncoding = "template"))
            assertNotNull(ev.failure)
            assertTrue(ev.failure!!.error.contains("nope"))
            assertEquals(0, srv.accepted.get())
            assertTrue(ev.none { it is ExecEvent.Completed })
        }
    }

    @Test
    fun lineFramingSplitsCoalescedAndPartialWrites() {
        // server writes "one\ntw", pauses, then "o\nthree\n" so a frame straddles two reads and two frames coalesce.
        TcpServer { s ->
            s.getInputStream().read()
            val o = s.getOutputStream()
            o.write("one\ntw".toByteArray()); o.flush(); Thread.sleep(80)
            o.write("o\nthree\n".toByteArray()); o.flush()
            Thread.sleep(500)
        }.use { srv ->
            val ev = run(spec(srv.port, "x", until = "frames:3", framing = "line"))
            ev.assertOk()
            assertEquals(listOf("one\n", "two\n", "three\n"), ev.inFrames.map { String(it) })
            assertEquals("frames:3", header(ev.response, "x-net-terminated-by"))
            assertEquals("3", header(ev.response, "x-net-frames"))
        }
    }

    @Test
    fun bytesTermination() {
        TcpServer { s -> s.getInputStream().read(); s.getOutputStream().write(ByteArray(100) { 7 }); s.getOutputStream().flush(); Thread.sleep(800) }.use { srv ->
            val ev = run(spec(srv.port, "x", until = "bytes:100"))
            assertEquals("bytes:100", header(ev.response, "x-net-terminated-by"))
            assertEquals(100, ev.response.body.size)
            assertEquals(200, ev.response.status)
        }
    }

    @Test
    fun delimiterTermination() {
        TcpServer { s ->
            s.getInputStream().read()
            val o = s.getOutputStream()
            o.write("HELLO\r".toByteArray()); o.flush(); Thread.sleep(60)
            o.write("\nmore".toByteArray()); o.flush(); Thread.sleep(800)
        }.use { srv ->
            val ev = run(spec(srv.port, "x", until = "delimiter:\\r\\n"))
            assertEquals("delimiter", header(ev.response, "x-net-terminated-by"))
            assertTrue(String(ev.response.body).startsWith("HELLO\r\n"))
        }
    }

    @Test
    fun regexTermination() {
        TcpServer { s ->
            s.getInputStream().read()
            val o = s.getOutputStream()
            for (part in listOf("220 ready\r\n", "250-a\r\n", "250 done\r\n")) { o.write(part.toByteArray()); o.flush(); Thread.sleep(40) }
            Thread.sleep(800)
        }.use { srv ->
            val ev = run(spec(srv.port, "x", until = "regex:(?m)^250 "))
            assertEquals("regex", header(ev.response, "x-net-terminated-by"))
            assertTrue(String(ev.response.body).endsWith("250 done\r\n"))
        }
    }

    @Test
    fun lengthPrefixTermination() {
        val frame1 = Pack.u16(3) + "abc".toByteArray()
        val frame2 = Pack.u16(2) + "zz".toByteArray()
        TcpServer { s -> s.getInputStream().read(); s.getOutputStream().write(frame1 + frame2); s.getOutputStream().flush(); Thread.sleep(800) }.use { srv ->
            val ev = run(spec(srv.port, "x", until = "length-prefix", framing = "length:0,2,be,0"))
            ev.assertOk()
            assertEquals("length-prefix", header(ev.response, "x-net-terminated-by"))
            assertContentEquals(frame1, ev.inFrames.first())
        }
        TcpServer.echo().use { srv ->
            val ev = run(spec(srv.port, "x", until = "length-prefix"))   // no length framer configured
            assertNotNull(ev.failure)
            assertTrue(ev.failure!!.error.contains("length"))
        }
    }

    @Test
    fun closeTermination() {
        TcpServer { s -> s.getInputStream().read(); s.getOutputStream().write("bye".toByteArray()); s.getOutputStream().flush() }.use { srv ->
            val ev = run(spec(srv.port, "x", until = "close"))
            assertEquals("close", header(ev.response, "x-net-terminated-by"))
            assertEquals(200, ev.response.status)
            assertEquals("bye", String(ev.response.body))
        }
    }

    @Test
    fun peerClosingBeforeRuleIsMetGives499() {
        TcpServer { s -> s.getInputStream().read(); s.getOutputStream().write("par".toByteArray()); s.getOutputStream().flush() }.use { srv ->
            val ev = run(spec(srv.port, "x", until = "bytes:10"))
            assertEquals(499, ev.response.status)
            assertEquals("close", header(ev.response, "x-net-terminated-by"))
            assertEquals("par", String(ev.response.body))
        }
    }

    @Test
    fun timeoutWhenRuleNotMetGives408ButKeepsData() {
        TcpServer { s -> s.getInputStream().read(); s.getOutputStream().write("partial".toByteArray()); s.getOutputStream().flush(); Thread.sleep(2000) }.use { srv ->
            val t0 = System.nanoTime()
            val ev = run(spec(srv.port, "x", until = "delimiter:\\n", timeoutMs = 400))
            val took = (System.nanoTime() - t0) / 1_000_000
            ev.assertOk()
            assertEquals(408, ev.response.status)
            assertEquals("timeout", header(ev.response, "x-net-terminated-by"))
            assertEquals("partial", String(ev.response.body))
            assertTrue(took < 1800, "should stop at the timeout, took ${took}ms")
        }
    }

    @Test
    fun trailingPartialFrameIsDeliveredWithWarning() {
        TcpServer { s -> s.getInputStream().read(); s.getOutputStream().write("ab\ncd".toByteArray()); s.getOutputStream().flush() }.use { srv ->
            val ev = run(spec(srv.port, "x", until = "close", framing = "line"))
            assertEquals(listOf("ab\n", "cd"), ev.inFrames.map { String(it) })
            assertTrue(ev.filterIsInstance<ExecEvent.Log>().any { it.level == "warn" && "trailing" in it.text })
        }
    }

    @Test
    fun structuredFramerAndTerminationOverrideShorthand() {
        TcpServer { s -> s.getInputStream().read(); s.getOutputStream().write(byteArrayOf(1, 0, 2, 9, 9, 2, 0, 1, 5)); s.getOutputStream().flush(); Thread.sleep(500) }.use { srv ->
            val sp = spec(srv.port, "x", until = "idle", framing = "line").copy(
                framer = NetFramer(type = "tlv", tagSize = 1, lengthSize = 2),
                termination = NetTermination(type = "frames", count = 2),
            )
            val ev = run(sp)
            assertEquals(2, ev.inFrames.size)
            assertEquals("frames:2", header(ev.response, "x-net-terminated-by"))
        }
    }

    @Test
    fun connectionRefusedFails() {
        val port = ServerSocket(0, 1, java.net.InetAddress.getByName(LOOP)).use { it.localPort }   // closed again: nothing listens
        val ev = run(spec(port, "x").copy(connectTimeoutMs = 2000))
        assertNotNull(ev.failure)
        assertTrue(ev.failure!!.error.contains("connect"), ev.failure!!.error)
        assertTrue(ev.none { it is ExecEvent.Completed })
    }

    @Test
    fun missingNetSectionFails() {
        val ev = runBlocking { engine.execute(ResolvedRequest(Request(name = "t"), emptyMap())).toList() }
        assertNotNull(ev.filterIsInstance<ExecEvent.Failed>().singleOrNull())
    }

    @Test
    fun assertionsPassAndFail() {
        TcpServer.echo().use { srv ->
            val sp = spec(srv.port, "ping").copy(
                assertions = listOf(
                    NetAssertion("equals", "ping"),
                    NetAssertion("equals", "pong"),
                    NetAssertion("contains", "in"),
                    NetAssertion("contains", "7069", encoding = "hex"),
                    NetAssertion("regex", "^p.ng$"),
                    NetAssertion("regex", "^x"),
                    NetAssertion("length", "4"),
                    NetAssertion("length", "10", op = "gt"),
                    NetAssertion("frame-count", "1"),
                    NetAssertion("equals", "ping", frame = 0),
                    NetAssertion("equals", "x", frame = 5),
                    NetAssertion("bogus", "x"),
                ),
            )
            val t = run(sp).tests
            assertEquals(12, t.size)
            assertEquals(
                listOf(true, false, true, true, true, false, true, false, true, true, false, false),
                t.map { it.passed },
                t.joinToString("\n") { "${it.name}: ${it.passed} ${it.message}" },
            )
            assertTrue(t[1].message!!.contains("pong"))
            assertTrue(t[11].message!!.contains("unknown assertion"))
        }
    }

    @Test
    fun noDataWithinPassesForSilentServerAndWaitsForTheWindow() {
        TcpServer { s -> s.getInputStream().read(); Thread.sleep(2000) }.use { srv ->
            val t0 = System.nanoTime()
            val ev = run(spec(srv.port, "x", timeoutMs = 100).copy(assertions = listOf(NetAssertion("no-data-within", ms = 500))))
            val took = (System.nanoTime() - t0) / 1_000_000
            assertTrue(ev.tests.single().passed, ev.tests.single().message ?: "")
            assertTrue(took >= 450, "must listen for the whole quiet window, took ${took}ms")
        }
    }

    @Test
    fun cancellationStopsALongReceive() {
        TcpServer { s -> s.getInputStream().read(); Thread.sleep(5000) }.use { srv ->
            val t0 = System.nanoTime()
            val got = runBlocking {
                withTimeoutOrNull(300) {
                    engine.execute(ResolvedRequest(Request(name = "t", protocol = "net", net = spec(srv.port, "x", until = "close", timeoutMs = 60_000)), emptyMap())).toList()
                }
            }
            assertNull(got)
            assertTrue((System.nanoTime() - t0) / 1_000_000 < 3000)
        }
    }

    // ---- TLS ----

    @Test
    fun tlsEchoWithCustomCa(@TempDir dir: Path) {
        val cert = selfSigned()
        val pem = writePem(dir, "ca.pem", cert)
        TcpServer.echo(cert).use { srv ->
            val sp = spec(srv.port, "secure", transport = "tls").copy(tls = NetTls(caCertPem = listOf(pem.toString())))
            val ev = run(sp)
            ev.assertOk()
            assertEquals("secure", String(ev.response.body))
            assertEquals("tls", header(ev.response, "x-net-transport"))
            assertTrue(ev.response.timings.tlsMs >= 0)
        }
    }

    @Test
    fun tlsWithoutTrustedCaFailsAndInsecureSucceeds() {
        val cert = selfSigned()
        TcpServer.echo(cert).use { srv ->
            val bad = run(spec(srv.port, "x", transport = "tls"))
            assertNotNull(bad.failure)
            assertEquals(lh.exec.TlsFailureReason.SELF_SIGNED, bad.failure!!.tls?.reason, bad.failure!!.error)
            assertTrue(bad.failure!!.error.contains("lh tls trust 127.0.0.1:${srv.port}"), bad.failure!!.error)
            val ok = run(spec(srv.port, "x", transport = "tls").copy(tls = NetTls(verify = false)))
            ok.assertOk()
            assertEquals("x", String(ok.response.body))
        }
    }

    @Test
    fun tlsHostnameMismatchFailsEvenWithTrustedCa(@TempDir dir: Path) {
        // certificate is valid for a different IP only
        val ca = okhttp3.tls.HeldCertificate.Builder().certificateAuthority(0).commonName("net test ca").build()
        val cert = okhttp3.tls.HeldCertificate.Builder().commonName("other").addSubjectAlternativeName("10.9.8.7").signedBy(ca).build()
        val pem = writePem(dir, "ca.pem", ca)
        TcpServer.echo(cert).use { srv ->
            val ev = run(spec(srv.port, "x", transport = "tls").copy(tls = NetTls(caCertPem = listOf(pem.toString()))))
            assertEquals(lh.exec.TlsFailureReason.HOSTNAME_MISMATCH, ev.failure?.tls?.reason, ev.failure?.error)
            // FR-TLS-03: listing the server's own certificate trusts exactly that certificate, whatever name it carries
            val exact = run(spec(srv.port, "x", transport = "tls").copy(tls = NetTls(caCertPem = listOf(writePem(dir, "leaf.pem", cert).toString()))))
            exact.assertOk()
            val lenient = run(spec(srv.port, "x", transport = "tls").copy(tls = NetTls(verify = false)))
            lenient.assertOk()
        }
    }

    @Test
    fun starttlsUpgradesAnExistingConnection(@TempDir dir: Path) {
        val cert = selfSigned()
        val pem = writePem(dir, "ca.pem", cert)
        val hc = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val server = TcpServer { s ->
            val ins = s.getInputStream(); val outs = s.getOutputStream()
            val line = StringBuilder()
            while (true) { val c = ins.read(); if (c < 0) return@TcpServer; if (c == '\n'.code) break; line.append(c.toChar()) }
            check(line.toString() == "STARTTLS")
            outs.write("220 go ahead\n".toByteArray()); outs.flush()
            val ssl = hc.sslContext().socketFactory.createSocket(s, null, s.port, true) as SSLSocket
            ssl.useClientMode = false
            ssl.startHandshake()
            val buf = ByteArray(64); val n = ssl.inputStream.read(buf)
            ssl.outputStream.write("secure:".toByteArray() + buf.copyOf(n)); ssl.outputStream.flush()
            Thread.sleep(500)
        }
        server.use { srv ->
            val sp = spec(srv.port, "", transport = "tcp")
            val opened = Connections.open(sp)
            opened.connection.use { c ->
                c.write("STARTTLS\n".toByteArray())
                val buf = ByteArray(256)
                var n = 0
                val deadline = System.currentTimeMillis() + 3000
                while (n <= 0 && System.currentTimeMillis() < deadline) n = c.read(buf, 200)
                assertEquals("220 go ahead\n", String(buf, 0, n))
                c.upgradeTls(NetTls(caCertPem = listOf(pem.toString())), LOOP)
                c.write("ping".toByteArray())
                n = 0
                while (n <= 0 && System.currentTimeMillis() < deadline + 3000) n = c.read(buf, 200)
                assertEquals("secure:ping", String(buf, 0, n))
            }
        }
    }

    // ---- UDP ----

    @Test
    fun udpUnicastEcho() {
        UdpEchoServer().use { srv ->
            val ev = run(spec(srv.port, "datagram", transport = "udp"))
            ev.assertOk()
            assertEquals("datagram", String(ev.response.body))
            assertEquals("udp", header(ev.response, "x-net-transport"))
        }
    }

    @Test
    fun udpEachDatagramIsAFrameAndFramerIsIgnored() {
        UdpEchoServer { listOf("a\nb".toByteArray(), "c".toByteArray(), "d".toByteArray()) }.use { srv ->
            val ev = run(spec(srv.port, "go", until = "frames:3", framing = "line", transport = "udp"))
            assertEquals(listOf("a\nb", "c", "d"), ev.inFrames.map { String(it) })
            assertEquals("frames:3", header(ev.response, "x-net-terminated-by"))
        }
    }

    @Test
    fun udpNoReplyEndsAtTimeout() {
        UdpEchoServer { emptyList() }.use { srv ->
            val ev = run(spec(srv.port, "hello?", transport = "udp", timeoutMs = 300))
            ev.assertOk()
            assertEquals(0, ev.response.body.size)
            assertEquals("timeout", header(ev.response, "x-net-terminated-by"))
        }
    }

    @Test
    fun udpBroadcastFlagAndLocalBindWork() {
        UdpEchoServer().use { srv ->
            val sp = spec(srv.port, "b", transport = "udp").copy(udp = NetUdp(broadcast = true), localHost = LOOP)
            val ev = run(sp)
            ev.assertOk()
            assertEquals("b", String(ev.response.body))
        }
    }

    @Test
    fun udpSourceFilterDropsOtherSenders() {
        UdpEchoServer().use { srv ->
            val drop = run(spec(srv.port, "x", transport = "udp", timeoutMs = 300).copy(udp = NetUdp(sourceFilter = "127.0.0.2")))
            assertEquals(0, drop.response.body.size)
            val keep = run(spec(srv.port, "x", transport = "udp").copy(udp = NetUdp(sourceFilter = "$LOOP:${srv.port}")))
            assertEquals("x", String(keep.response.body))
        }
    }

    @Test
    fun tcpLocalBindUsesRequestedPort() {
        val hold = ServerSocket(0, 1, java.net.InetAddress.getByName(LOOP))
        val free = hold.localPort; hold.close()
        TcpServer { s -> val o = s.getOutputStream(); o.write(s.remoteSocketAddress.toString().toByteArray()); o.flush(); Thread.sleep(300) }.use { srv ->
            val ev = run(spec(srv.port, "", until = "close").copy(localHost = LOOP, localPort = free))
            assertTrue(String(ev.response.body).endsWith(":$free"), String(ev.response.body))
        }
    }

    @Test
    fun largeTransferIsReassembledByteExact() {
        val data = ByteArray(300_000) { (it * 31).toByte() }
        TcpServer { s -> s.getInputStream().read(); s.getOutputStream().write(data); s.getOutputStream().flush(); Thread.sleep(300) }.use { srv ->
            val ev = run(spec(srv.port, "x", until = "bytes:${data.size}", timeoutMs = 10_000))
            assertContentEquals(data, ev.response.body)
        }
    }

    @Test
    fun transcriptIsByteExactAndOrdered() {
        TcpServer.echo().use { srv ->
            val r = Exchange.run(spec(srv.port, "\u0000\u0001abc").copy(payloadEncoding = "text"))
            val e = r.transcript.entries
            assertEquals(Direction.OUT, e.first().direction)
            assertContentEquals("\u0000\u0001abc".toByteArray(), r.transcript.bytes(Direction.OUT))
            assertContentEquals("\u0000\u0001abc".toByteArray(), r.transcript.bytes(Direction.IN))
            assertTrue(e.zipWithNext().all { (a, b) -> a.atMs <= b.atMs })
            assertTrue(r.transcript.render().contains("> t="))
            assertTrue(r.transcript.render().contains("< t="))
            assertNotNull(r.firstByteAfterSendMs)
        }
    }
}
