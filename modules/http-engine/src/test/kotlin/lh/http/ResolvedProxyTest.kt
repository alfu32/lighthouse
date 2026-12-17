package lh.http

import lh.net.*
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The OkHttp adapter of [ProxyResolver] (FR-PROXY-05). Never touches the real environment or OS settings. */
class ResolvedProxyTest {
    private val noEnv = EnvLookup { null }
    private val noOs = OsProxyLookup { emptyList() }
    private fun engine(s: ProxySettings, pac: PacEvaluator? = null, env: EnvLookup = noEnv) =
        HttpEngine(HttpEngineConfig(proxy = ProxyOptions.Resolved(ProxyResolver(s, env, noOs, pac))))
    private fun manual(port: Int, user: String? = null, pass: String? = null, np: List<String> = emptyList()) =
        ProxySettings(ProxyMode.MANUAL, ProxyKind.HTTP, "127.0.0.1", port, user, pass, np)

    @Test fun `manual HTTP proxy with basic auth, credentials only to that proxy`() = withServer { proxy ->
        proxy.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) =
                if (request.headers["Proxy-Authorization"] == null) MockResponse.Builder().code(407).addHeader("Proxy-Authenticate", "Basic realm=\"p\"").build() else ok("authed")
        }
        assertEquals("authed", engine(manual(proxy.port, "u", "p")).run(req("http://target.invalid/")).response.text)
        proxy.take(); assertEquals("Basic dTpw", proxy.take().headers["Proxy-Authorization"])
    }

    @Test fun `407 without credentials is a clear failure`() = withServer { proxy ->
        proxy.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse.Builder().code(407).addHeader("Proxy-Authenticate", "Basic realm=\"p\"").build()
        }
        val ev = engine(manual(proxy.port)).run(req("http://target.invalid/"))
        assertTrue(ev.failure != null || ev.response?.status == 407)
    }

    @Test fun `no-proxy list bypasses and Proxy-Authorization never reaches the origin`() = withServer { target -> withServer { proxy ->
        target.enqueue(ok("direct"))
        val e = engine(manual(proxy.port, "u", "p", listOf("127.0.0.1")))
        assertEquals("direct", e.run(req(target.baseUrl())).response.text)
        assertEquals(0, proxy.requestCount)
        assertNull(target.take().headers["Proxy-Authorization"])
    } }

    @Test fun `second route is used when the first proxy is dead`() = withServer { good ->
        good.enqueue(ok("fallback"))
        val dead = java.net.ServerSocket(0).use { it.localPort }
        val pac = PacEvaluator { _, _ -> Result.success("PROXY 127.0.0.1:$dead; PROXY 127.0.0.1:${good.port}") }
        val e = engine(ProxySettings(ProxyMode.PAC, pacSource = "x"), pac)
        assertEquals("fallback", e.run(req("http://target.invalid/")).response.text)
    }

    @Test fun `PAC failure fails the request unless direct fallback is ticked`() = withServer { target ->
        target.enqueue(ok("direct"))
        val failing = PacEvaluator { _, _ -> Result.failure(RuntimeException("script error")) }
        val ev = engine(ProxySettings(ProxyMode.PAC, pacSource = "x"), failing).run(req(target.baseUrl()))
        assertContains(ev.failure!!.error, "Proxy error: PAC script failed")
        assertEquals("direct", engine(ProxySettings(ProxyMode.PAC, pacSource = "x", pacDirectOnFailure = true), failing).run(req(target.baseUrl())).response.text)
    }

    @Test fun `system mode uses environment variables from the injected lookup`() = withServer { proxy ->
        proxy.enqueue(ok("env"))
        val env = EnvLookup { if (it == "HTTP_PROXY") "http://127.0.0.1:${proxy.port}" else null }
        assertEquals("env", engine(ProxySettings.SYSTEM, env = env).run(req("http://target.invalid/p")).response.text)
        assertEquals("GET http://target.invalid/p HTTP/1.1", proxy.take().requestLine)
    }

    @Test fun `socks5h proxy from env resolves remotely`() = withServer { target ->
        target.enqueue(ok("s5"))
        ProxyTest.Socks5(java.net.InetAddress.getByName("localhost"), target.port, "a" to "b").use { socks ->
            val s = ProxySettings(ProxyMode.MANUAL, ProxyKind.SOCKS5, "127.0.0.1", socks.port, "a", "b")
            assertEquals("s5", engine(s).run(req("http://remote.invalid:${target.port}/")).response.text)
            assertEquals("remote.invalid", socks.requestedHost); assertEquals("a", socks.authUser)
        }
    }

    @Test fun `HTTPS through CONNECT with Basic login, TLS judged by the trust policy, credentials only to the proxy`() {
        val ca = okhttp3.tls.HeldCertificate.Builder().certificateAuthority(0).commonName("lh proxy ca").build()
        val leaf = okhttp3.tls.HeldCertificate.Builder().commonName("origin.test").addSubjectAlternativeName("origin.test").signedBy(ca).build()
        val certs = okhttp3.tls.HandshakeCertificates.Builder().heldCertificate(leaf, ca.certificate).build()
        val lo = java.net.InetAddress.getByName("127.0.0.1")
        mockwebserver3.MockWebServer().use { origin ->
            origin.useHttps(certs.sslSocketFactory()); origin.start(lo, 0); origin.enqueue(ok("secure"))
            lh.nettest.FakeHttpProxy(java.net.InetSocketAddress(lo, origin.port), "u" to "p").use { proxy ->
                val caFile = java.nio.file.Files.createTempFile("lh-ca", ".pem").also { java.nio.file.Files.writeString(it, ca.certificatePem()) }
                val e = HttpEngine(HttpEngineConfig(
                    proxy = ProxyOptions.Resolved(ProxyResolver(manual(proxy.port, "u", "p"), noEnv, noOs)),
                    tls = TlsOptions(caCertPem = listOf(caFile)),
                ))
                val ev = e.run(req("https://origin.test:${origin.port}/s"))
                assertEquals("secure", ev.response?.text, ev.failure?.error)
                assertEquals(listOf("origin.test:${origin.port}"), proxy.targets)
                assertEquals("Basic dTpw", proxy.authHeaders.last())
                assertNull(origin.take().headers["Proxy-Authorization"])
                // the runner's resolved policy (per-request trust) takes the clientFor() override path
                origin.enqueue(ok("secure2"))
                val viaPolicy = HttpEngine(HttpEngineConfig(proxy = ProxyOptions.Resolved(ProxyResolver(manual(proxy.port, "u", "p"), noEnv, noOs))))
                val ev2 = viaPolicy.run(req("https://origin.test:${origin.port}/s").copy(tls = lh.model.TlsPolicy(trustedCerts = listOf(caFile.toString()))))
                assertEquals("secure2", ev2.response?.text, ev2.failure?.error)
                // a wrong login is a proxy error, not a connection failure of the origin
                val bad = HttpEngine(HttpEngineConfig(proxy = ProxyOptions.Resolved(ProxyResolver(manual(proxy.port, "u", "wrong"), noEnv, noOs)), tls = TlsOptions(caCertPem = listOf(caFile))))
                assertContains(bad.run(req("https://origin.test:${origin.port}/s")).failure!!.error, "407")
            }
        }
    }
}
