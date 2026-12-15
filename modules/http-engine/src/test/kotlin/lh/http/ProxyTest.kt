package lh.http

import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import java.io.DataInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProxyTest {
    @Test fun `HTTP proxy receives absolute-form request`() = withServer { proxy ->
        proxy.enqueue(ok("via proxy"))
        val e = HttpEngine(HttpEngineConfig(proxy = ProxyOptions.Manual(host = "localhost", port = proxy.port)))
        assertEquals("via proxy", e.run(req("http://target.invalid/some/path?q=1")).response.text)
        proxy.take().also { assertEquals("GET http://target.invalid/some/path?q=1 HTTP/1.1", it.requestLine); assertEquals("target.invalid", it.headers["Host"]) }
    }

    @Test fun `HTTP proxy 407 is answered with basic credentials`() = withServer { proxy ->
        proxy.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) =
                if (request.headers["Proxy-Authorization"] == null) MockResponse.Builder().code(407).addHeader("Proxy-Authenticate", "Basic realm=\"p\"").build() else ok("authed")
        }
        val e = HttpEngine(HttpEngineConfig(proxy = ProxyOptions.Manual(host = "localhost", port = proxy.port, username = "u", password = "p")))
        assertEquals("authed", e.run(req("http://target.invalid/")).response.text)
        proxy.take(); assertEquals("Basic dTpw", proxy.take().headers["Proxy-Authorization"])
    }

    @Test fun `noProxy bypasses the proxy`() = withServer { target -> withServer { proxy ->
        target.enqueue(ok("direct"))
        val e = HttpEngine(HttpEngineConfig(proxy = ProxyOptions.Manual(host = "localhost", port = proxy.port, noProxy = listOf("127.0.0.1"))))
        assertEquals("direct", e.run(req(target.baseUrl())).response.text)
        assertEquals(0, proxy.requestCount)
    } }

    @Test fun `ProxyOptions None ignores system proxy`() = withServer { target ->
        target.enqueue(ok("direct"))
        assertEquals("direct", HttpEngine(HttpEngineConfig(proxy = ProxyOptions.None)).run(req(target.baseUrl())).response.text)
    }

    @Test fun `noProxy rule matching`() {
        assertTrue(matchesNoProxy("*", "x.com"))
        assertTrue(matchesNoProxy("localhost", "localhost"))
        assertTrue(matchesNoProxy("example.com", "api.example.com"))
        assertTrue(matchesNoProxy("example.com", "example.com"))
        assertFalse(matchesNoProxy("example.com", "notexample.com"))
        assertTrue(matchesNoProxy(".example.com", "a.example.com"))
        assertTrue(matchesNoProxy("*.example.com", "a.example.com"))
        assertFalse(matchesNoProxy("*.example.com", "example.org"))
        assertTrue(matchesNoProxy("10.0.0.0/8", "10.20.30.40"))
        assertFalse(matchesNoProxy("10.0.0.0/8", "11.0.0.1"))
        assertTrue(matchesNoProxy("192.168.1.0/24", "192.168.1.77"))
        assertFalse(matchesNoProxy("192.168.1.0/24", "192.168.2.1"))
        assertTrue(matchesNoProxy("::1/128", "[::1]"))
        assertFalse(matchesNoProxy("10.0.0.0/8", "example.com"))
    }

    /** Minimal SOCKS5 server forwarding every CONNECT to [target]; records the requested host and the auth used. */
    internal class Socks5(private val target: InetAddress, private val targetPort: Int, private val creds: Pair<String, String>?) : AutoCloseable {
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port get() = server.localPort
        @Volatile var requestedHost: String? = null
        @Volatile var authUser: String? = null
        private val t = thread(isDaemon = true) {
            while (!server.isClosed) {
                val c = try { server.accept() } catch (_: Exception) { return@thread }
                thread(isDaemon = true) { runCatching { handle(c) } }
            }
        }

        private fun InputStream.u8() = read().also { if (it < 0) error("eof") }
        private fun handle(c: Socket) {
            val i = DataInputStream(c.getInputStream()); val o = c.getOutputStream()
            check(i.u8() == 5)
            val methods = ByteArray(i.u8()).also { i.readFully(it) }.map { it.toInt() }
            if (creds != null) {
                check(2 in methods); o.write(byteArrayOf(5, 2)); o.flush()
                check(i.u8() == 1)
                val u = String(ByteArray(i.u8()).also { i.readFully(it) }); val p = String(ByteArray(i.u8()).also { i.readFully(it) })
                if (u == creds.first && p == creds.second) { authUser = u; o.write(byteArrayOf(1, 0)) } else { o.write(byteArrayOf(1, 1)); o.flush(); c.close(); return }
            } else { check(0 in methods); o.write(byteArrayOf(5, 0)) }
            o.flush()
            check(i.u8() == 5 && i.u8() == 1); i.u8()
            requestedHost = when (i.u8()) {
                3 -> String(ByteArray(i.u8()).also { i.readFully(it) })
                1 -> InetAddress.getByAddress(ByteArray(4).also { i.readFully(it) }).hostAddress
                else -> error("atyp")
            }
            i.readUnsignedShort()
            val up = Socket(target, targetPort)
            o.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0)); o.flush()
            val a = thread(isDaemon = true) { runCatching { c.getInputStream().transferTo(up.getOutputStream()) }; runCatching { up.shutdownOutput() } }
            runCatching { up.getInputStream().transferTo(o) }
            a.join(2000); c.close(); up.close()
        }
        override fun close() { server.close() }
    }

    @Test fun `SOCKS5 proxy without auth resolves host remotely`() = withServer { target ->
        target.enqueue(ok("socks ok"))
        Socks5(InetAddress.getByName("localhost"), target.port, null).use { socks ->
            val e = HttpEngine(HttpEngineConfig(proxy = ProxyOptions.Manual(ProxyType.SOCKS, "127.0.0.1", socks.port)))
            assertEquals("socks ok", e.run(req("http://remote.invalid:${target.port}/")).response.text)
            assertEquals("remote.invalid", socks.requestedHost)
        }
    }

    @Test fun `SOCKS5 proxy with username and password`() = withServer { target ->
        target.enqueue(ok("socks auth ok"))
        Socks5(InetAddress.getByName("localhost"), target.port, "su" to "sp").use { socks ->
            val e = HttpEngine(HttpEngineConfig(proxy = ProxyOptions.Manual(ProxyType.SOCKS, "127.0.0.1", socks.port, "su", "sp")))
            val ev = e.run(req("http://remote.invalid:${target.port}/"))
            assertEquals("socks auth ok", ev.response.text); assertEquals("su", socks.authUser)
        }
    }

    // ---- per-request proxy override (HttpOptions.proxy) ----

    @Test fun `proxy URL parsing`() {
        val http = parseProxyUrl("http://user:p%40ss@proxy.local:3128", ProxyOptions.System) as ProxyOptions.Manual
        assertEquals(ProxyType.HTTP, http.type); assertEquals("proxy.local", http.host); assertEquals(3128, http.port)
        assertEquals("user", http.username); assertEquals("p@ss", http.password)
        val socks = parseProxyUrl("socks5://10.0.0.1", ProxyOptions.System) as ProxyOptions.Manual
        assertEquals(ProxyType.SOCKS, socks.type); assertEquals(1080, socks.port)
        assertEquals(ProxyType.SOCKS, (parseProxyUrl("socks5h://h:9", ProxyOptions.System) as ProxyOptions.Manual).type)
        assertEquals(8080, (parseProxyUrl("host", ProxyOptions.System) as ProxyOptions.Manual).port)
        assertEquals(ProxyOptions.None, parseProxyUrl("none", ProxyOptions.System))
        assertEquals(ProxyOptions.None, parseProxyUrl("  ", ProxyOptions.System))
        val keep = parseProxyUrl("http://p:1", ProxyOptions.Manual(host = "x", port = 1, noProxy = listOf("localhost"))) as ProxyOptions.Manual
        assertEquals(listOf("localhost"), keep.noProxy)
        assertTrue(runCatching { parseProxyUrl("ftp://h:1", ProxyOptions.System) }.isFailure)
        assertTrue(runCatching { parseProxyUrl("http://:80", ProxyOptions.System) }.isFailure)
    }

    @Test fun `per-request HTTP proxy override on a default engine`() = withServer { proxy ->
        proxy.enqueue(ok("override"))
        val o = lh.model.HttpOptions(proxy = "http://127.0.0.1:${proxy.port}")
        assertEquals("override", HttpEngine().run(req("http://target.invalid/x", options = o)).response.text)
        assertEquals("GET http://target.invalid/x HTTP/1.1", proxy.take().requestLine)
    }

    @Test fun `per-request none overrides an engine proxy`() = withServer { target ->
        target.enqueue(ok("direct"))
        val dead = java.net.ServerSocket(0).use { it.localPort }
        val e = HttpEngine(HttpEngineConfig(proxy = ProxyOptions.Manual(host = "localhost", port = dead)))
        assertTrue(e.run(req(target.baseUrl())).failure != null)
        assertEquals("direct", e.run(req(target.baseUrl(), options = lh.model.HttpOptions(proxy = "none"))).response.text)
    }

    @Test fun `per-request socks5 URL with credentials`() = withServer { target ->
        target.enqueue(ok("s5"))
        Socks5(InetAddress.getByName("localhost"), target.port, "a" to "b").use { socks ->
            val o = lh.model.HttpOptions(proxy = "socks5://a:b@127.0.0.1:${socks.port}")
            assertEquals("s5", HttpEngine().run(req("http://remote.invalid:${target.port}/", options = o)).response.text)
            assertEquals("a", socks.authUser)
        }
    }

    @Test fun `invalid per-request proxy fails the request`() {
        val ev = HttpEngine().run(req("http://127.0.0.1:1/", options = lh.model.HttpOptions(proxy = "ftp://x:1")))
        assertContains(ev.failure!!.error, "Unsupported proxy scheme")
    }
}

/** A proxy that wants NTLM: the handshake is per connection, like Squid or ISA. */
class NtlmProxyTest {
    private val serverChallenge = byteArrayOf(0x01, 0x23, 0x45, 0x67, 0x89.toByte(), 0xab.toByte(), 0xcd.toByte(), 0xef.toByte())
    // MS-NLMP 4.2.4.3 CHALLENGE_MESSAGE
    private val type2 = ("4e544c4d53535000020000000c000c003800000033828ae20123456789abcdef00000000000000002400240044000000060070170000000f" +
        "53006500720076006500720002000c0044006f006d00610069006e0001000c0053006500720076006500720000000000").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private class Proxy(val serverChallenge: ByteArray, val type2: ByteArray, val user: String, val pass: String, val domain: String) : AutoCloseable {
        val ss = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val log = java.util.concurrent.CopyOnWriteArrayList<String>()
        private var connections = 0
        init { thread(isDaemon = true) { try { while (true) { val s = ss.accept(); val n = ++connections; thread(isDaemon = true) { s.use { serve(it, n) } } } } catch (_: Exception) {} } }

        private fun serve(s: Socket, n: Int) {
            val input = s.getInputStream(); val out = s.getOutputStream()
            var authed = false
            while (true) {
                val head = java.io.ByteArrayOutputStream()
                while (true) {
                    val b = input.read(); if (b < 0) return
                    head.write(b); val a = head.toByteArray(); val l = a.size
                    if (l >= 4 && a[l - 4] == 13.toByte() && a[l - 3] == 10.toByte() && a[l - 2] == 13.toByte() && a[l - 1] == 10.toByte()) break
                }
                val headers = head.toString(Charsets.ISO_8859_1).split("\r\n").drop(1).filter { it.contains(':') }.associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
                val token = headers["proxy-authorization"]?.takeIf { it.startsWith("NTLM ") }?.removePrefix("NTLM ")?.let { runCatching { java.util.Base64.getDecoder().decode(it) }.getOrNull() }
                fun respond(status: String, extra: String = "", body: String = "") { out.write("HTTP/1.1 $status\r\nContent-Length: ${body.length}\r\nProxy-Connection: keep-alive\r\n$extra\r\n$body".toByteArray()); out.flush() }
                when {
                    authed -> { log += "$n: ok"; respond("200 OK", body = "via ntlm proxy") }
                    token == null -> { log += "$n: anonymous"; respond("407 Proxy Authentication Required", "Proxy-Authenticate: NTLM\r\n") }
                    token[8].toInt() == 1 -> { log += "$n: type1"; respond("407 Proxy Authentication Required", "Proxy-Authenticate: NTLM ${java.util.Base64.getEncoder().encodeToString(type2)}\r\n") }
                    token[8].toInt() == 3 && verify(token) -> { log += "$n: type3"; authed = true; respond("200 OK", body = "via ntlm proxy") }
                    else -> { log += "$n: rejected"; respond("407 Proxy Authentication Required", "Proxy-Authenticate: NTLM\r\n") }
                }
            }
        }
        private fun field(m: ByteArray, at: Int): ByteArray {
            val b = java.nio.ByteBuffer.wrap(m).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            return m.copyOfRange(b.getInt(at + 4), b.getInt(at + 4) + (b.getShort(at).toInt() and 0xffff))
        }
        private fun verify(t3: ByteArray): Boolean {
            val nt = field(t3, 20)
            if (nt.size < 16 || String(field(t3, 36), Charsets.UTF_16LE) != user || String(field(t3, 28), Charsets.UTF_16LE) != domain) return false
            val key = lh.auth.Ntlm.ntowfv2(user, pass, domain)
            val mac = javax.crypto.Mac.getInstance("HmacMD5").apply { init(javax.crypto.spec.SecretKeySpec(key, "HmacMD5")) }
            return mac.doFinal(serverChallenge + nt.copyOfRange(16, nt.size)).contentEquals(nt.copyOfRange(0, 16))
        }
        override fun close() { ss.close() }
    }

    @Test fun `proxy 407 NTLM is answered with type 1 then type 3 on one connection`(): Unit {
        Proxy(serverChallenge, type2, "User", "Password", "Domain").use { p ->
            val e = HttpEngine(HttpEngineConfig(proxy = ProxyOptions.Manual(host = "127.0.0.1", port = p.ss.localPort, username = "Domain\\User", password = "Password")))
            assertEquals("via ntlm proxy", e.run(req("http://target.invalid/")).response.text)
            assertEquals(listOf("1: anonymous", "1: type1", "1: type3"), p.log.toList())
        }
    }

    @Test fun `proxy NTLM with wrong password gives the 407`(): Unit {
        Proxy(serverChallenge, type2, "User", "Password", "Domain").use { p ->
            val e = HttpEngine(HttpEngineConfig(proxy = ProxyOptions.Manual(host = "127.0.0.1", port = p.ss.localPort, username = "Domain\\User", password = "nope")))
            assertEquals(407, e.run(req("http://target.invalid/")).response.status)
            assertTrue(p.log.contains("1: rejected"), p.log.toString())
        }
    }
}
