package lh.net

import lh.nettest.*
import java.net.Socket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProxyTunnelTest {
    private fun settings(kind: ProxyKind, port: Int, user: String? = null, pass: String? = null, np: List<String> = emptyList()) =
        ProxySettings(ProxyMode.MANUAL, kind, "127.0.0.1", port, user, pass, np)
    private fun resolver(s: ProxySettings) = ProxyResolver(s, env = { null }, os = { emptyList() })
    private fun echo(sock: Socket, text: String): String {
        sock.getOutputStream().write(text.toByteArray()); sock.getOutputStream().flush()
        val buf = ByteArray(text.length); var n = 0
        while (n < buf.size) { val r = sock.getInputStream().read(buf, n, buf.size - n); if (r < 0) break; n += r }
        return String(buf, 0, n)
    }

    @Test fun `HTTP CONNECT without auth`() = EchoServer().use { origin -> FakeHttpProxy(origin.address).use { p ->
        val t = ProxyTunnel.connect(resolver(settings(ProxyKind.HTTP, p.port)), "tcp", "origin.test", 5555)
        t.socket.use { assertEquals("hello", echo(it, "hello")) }
        assertEquals(listOf("origin.test:5555"), p.targets); assertEquals("HTTP proxy 127.0.0.1:${p.port}", t.via)
    } }

    @Test fun `HTTP CONNECT with Basic auth and wrong or missing credentials`() = EchoServer().use { origin -> FakeHttpProxy(origin.address, "u" to "pw").use { p ->
        ProxyTunnel.connect(resolver(settings(ProxyKind.HTTP, p.port, "u", "pw")), "tcp", "o.test", 1).socket.use { assertEquals("x", echo(it, "x")) }
        assertEquals("Basic dTpwdw==", p.authHeaders.last())
        val bad = assertFailsWith<ProxyException> { ProxyTunnel.connect(resolver(settings(ProxyKind.HTTP, p.port, "u", "SECRETWRONG")), "tcp", "o.test", 1) }
        assertEquals(ProxyException.Kind.AUTH_REQUIRED, bad.kind); assertTrue("407" in bad.message!!); assertFalse("SECRETWRONG" in bad.message!!)
        val none = assertFailsWith<ProxyException> { ProxyTunnel.connect(resolver(settings(ProxyKind.HTTP, p.port)), "tcp", "o.test", 1) }
        assertEquals(ProxyException.Kind.AUTH_REQUIRED, none.kind)
    } }

    @Test fun `SOCKS5 remote DNS vs local DNS and ip literals`() = EchoServer().use { origin -> FakeSocks5(origin.address).use { p ->
        val remote = ProxySettings(ProxyMode.MANUAL, ProxyKind.SOCKS5, "127.0.0.1", p.port)
        ProxyTunnel.connect(resolver(remote), "tcp", "remote.invalid", 80).socket.use { assertEquals("a", echo(it, "a")) }
        // a Manual proxy resolves names remotely (socks5h behaviour); literals are sent as addresses
        ProxyTunnel.connect(resolver(remote), "tcp", "127.0.0.1", 81).socket.close()
        assertEquals(listOf("name", "ip"), p.addressTypes); assertEquals("remote.invalid:80", p.targets[0])
        // local DNS: socks5:// from an environment variable resolves "localhost" before asking the proxy
        val local = ProxyRoute.Via(ProxyEndpoint(ProxyKind.SOCKS5, "127.0.0.1", p.port, remoteDns = false))
        ProxyTunnel.connectVia(local, "localhost", 82, 5000).close()
        assertEquals("ip", p.addressTypes.last())
    } }

    @Test fun `SOCKS5 user and password`() = EchoServer().use { origin -> FakeSocks5(origin.address, "su" to "sp").use { p ->
        ProxyTunnel.connect(resolver(settings(ProxyKind.SOCKS5, p.port, "su", "sp")), "tcp", "x.test", 1).socket.use { assertEquals("q", echo(it, "q")) }
        assertEquals("su", p.authUser)
        assertEquals(ProxyException.Kind.AUTH_REQUIRED, assertFailsWith<ProxyException> { ProxyTunnel.connect(resolver(settings(ProxyKind.SOCKS5, p.port, "su", "no")), "tcp", "x", 1) }.kind)
        assertEquals(ProxyException.Kind.AUTH_REQUIRED, assertFailsWith<ProxyException> { ProxyTunnel.connect(resolver(settings(ProxyKind.SOCKS5, p.port)), "tcp", "x", 1) }.kind)
    } }

    @Test fun `SOCKS4a sends the name and SOCKS4 an address`() = EchoServer().use { origin -> FakeSocks4(origin.address).use { p ->
        ProxyTunnel.connect(resolver(settings(ProxyKind.SOCKS4, p.port, "me")), "tcp", "name.invalid", 9).socket.use { assertEquals("z", echo(it, "z")) }
        assertEquals(listOf("name"), p.addressTypes); assertEquals(listOf("me"), p.userIds); assertEquals("name.invalid:9", p.targets[0])
        val local = ProxyRoute.Via(ProxyEndpoint(ProxyKind.SOCKS4, "127.0.0.1", p.port, remoteDns = false))
        ProxyTunnel.connectVia(local, "localhost", 10, 5000).close()
        assertEquals("ip", p.addressTypes.last())
    } }

    @Test fun `no-proxy goes direct and a dead first proxy falls back`() = EchoServer().use { origin -> FakeHttpProxy(origin.address).use { p ->
        val direct = ProxyTunnel.connect(resolver(settings(ProxyKind.HTTP, p.port, np = listOf("127.0.0.1"))), "tcp", "127.0.0.1", origin.port)
        direct.socket.use { assertEquals("d", echo(it, "d")) }; assertEquals("direct", direct.via); assertEquals(0, p.connections)
        val dead = java.net.ServerSocket(0).use { it.localPort }
        val pac = PacEvaluator { _, _ -> Result.success("PROXY 127.0.0.1:$dead; PROXY 127.0.0.1:${p.port}") }
        val r = ProxyResolver(ProxySettings(ProxyMode.PAC, pacSource = "x"), { null }, { emptyList() }, pac)
        BadProxies.clear()
        val t = ProxyTunnel.connect(r, "tcp", "o.test", 7)
        t.socket.use { assertEquals("f", echo(it, "f")) }; assertTrue(t.via.endsWith(":${p.port}"))
    } }

    @Test fun `unreachable proxy and resolution failure are proxy errors`() {
        val dead = java.net.ServerSocket(0).use { it.localPort }
        BadProxies.clear()
        assertEquals(ProxyException.Kind.UNREACHABLE, assertFailsWith<ProxyException> { ProxyTunnel.connect(resolver(settings(ProxyKind.HTTP, dead)), "tcp", "x", 1) }.kind)
        assertEquals(ProxyException.Kind.RESOLUTION, assertFailsWith<ProxyException> { ProxyTunnel.connect(resolver(ProxySettings(ProxyMode.MANUAL)), "tcp", "x", 1) }.kind)
    }
}
