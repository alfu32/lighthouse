package lh.grpc

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import lh.exec.ExecEvent
import lh.exec.ResolvedRequest
import lh.model.GrpcSpec
import lh.model.Request
import lh.net.*
import lh.nettest.FakeHttpProxy
import lh.nettest.FakeSocks5
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files

/** gRPC follows the app-wide proxy settings: HTTP CONNECT only; a SOCKS route fails clearly instead of going direct. */
class GrpcProxyTest {
    private val dir = ProtoDir(Files.createTempDirectory("lh-grpc-proxy-test"))
    private val schema = GrpcSchemaService().loadProtos(listOf("echo.proto"), listOf(dir.protoRoot.toString()))
    private val lo = InetAddress.getByName("127.0.0.1")

    @AfterEach fun reset() {
        ProxyContext.install(ProxyResolver(ProxySettings.SYSTEM, env = { null }))
        dir.root.toFile().deleteRecursively()
    }

    private fun use(s: ProxySettings) = ProxyContext.install(ProxyResolver(s, env = { null }, os = { emptyList() }))
    private fun call(port: Int): List<ExecEvent> = runBlocking {
        withTimeout(10_000) {
            val spec = GrpcSpec(target = "origin.test:$port", service = "lh.test.Echo", method = "Unary", protoFiles = listOf("echo.proto"), importPaths = listOf(dir.protoRoot.toString()), messages = listOf("""{"text":"w","count":1}"""))
            GrpcEngine().execute(ResolvedRequest(Request(name = "t", protocol = "grpc", grpc = spec), emptyMap())).toList()
        }
    }

    @Test fun `unary call through an HTTP CONNECT proxy with Basic login`() {
        TestServer(schema, null, false, false).use { srv ->
            FakeHttpProxy(InetSocketAddress(lo, srv.target.substringAfter(':').toInt()), "g" to "h").use { proxy ->
                use(ProxySettings(ProxyMode.MANUAL, ProxyKind.HTTP, "127.0.0.1", proxy.port, "g", "h"))
                val ev = try { call(srv.target.substringAfter(':').toInt()) } catch (e: Exception) { throw AssertionError("hung; proxy saw lines=${proxy.requestLines} auth=${proxy.authHeaders} targets=${proxy.targets} conns=${proxy.connections}", e) }
                assertFalse(ev.any { it is ExecEvent.Failed }, ev.toString())
                assertTrue(ev.filterIsInstance<ExecEvent.Response>().single().response.status == 0)
                assertEquals("origin.test:${srv.target.substringAfter(':')}", proxy.targets.first())
                assertTrue(proxy.authHeaders.last()!!.startsWith("Basic "))
            }
        }
    }

    @Test fun `a SOCKS proxy fails the call without connecting directly`() {
        TestServer(schema, null, false, false).use { srv ->
            val port = srv.target.substringAfter(':').toInt()
            FakeSocks5(InetSocketAddress(lo, port)).use { socks ->
                use(ProxySettings(ProxyMode.MANUAL, ProxyKind.SOCKS5, "127.0.0.1", socks.port))
                val failed = call(port).filterIsInstance<ExecEvent.Failed>().single()
                assertTrue("gRPC can only use HTTP" in failed.error, failed.error)
                assertEquals(0, socks.connections)
            }
        }
    }
}
