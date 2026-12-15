package lh.graphql

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import lh.exec.ExecEvent
import lh.exec.TlsFailureReason
import lh.model.TlsPolicy
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** FR-TLS: queries and both subscription transports follow the trust policy carried by the request. */
class GraphQlTlsTest {
    private val tmp: Path = Files.createTempDirectory("lh-gql-tls")
    private val ca = HeldCertificate.Builder().certificateAuthority(0).commonName("gql test ca").build()
    private fun leaf(san: String = "127.0.0.1") = HeldCertificate.Builder().commonName("leaf").addSubjectAlternativeName(san).signedBy(ca).build()
    private fun selfSigned() = HeldCertificate.Builder().commonName("dev").addSubjectAlternativeName("127.0.0.1").build()
    private fun pem(name: String, c: HeldCertificate) = tmp.resolve(name).also { Files.writeString(it, c.certificatePem()) }.toString()
    private val sub = "subscription { ticks }"

    private fun server(cert: HeldCertificate, block: (MockWebServer) -> Unit) {
        val s = MockWebServer()
        s.useHttps(HandshakeCertificates.Builder().heldCertificate(cert).build().sslSocketFactory())
        s.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        try { block(s) } finally { s.close() }
    }
    private fun MockWebServer.https() = "https://127.0.0.1:$port/graphql"

    private class Ticks : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            when (gqlJson.parseToJsonElement(text).jsonObject["type"]!!.jsonPrimitive.content) {
                "connection_init" -> webSocket.send("""{"type":"connection_ack"}""")
                "subscribe" -> { webSocket.send("""{"id":"1","type":"next","payload":{"data":{"ticks":1}}}"""); webSocket.send("""{"id":"1","type":"complete"}""") }
            }
        }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, reason) }
    }

    private fun query(s: MockWebServer, policy: TlsPolicy?): List<ExecEvent> {
        s.enqueue(json("""{"data":{"user":null}}"""))
        return GraphQlEngine().use { it.run(gql(s.https(), "{ user(id: 1) { id } }").copy(tls = policy)) }
    }
    private fun wsSub(s: MockWebServer, policy: TlsPolicy?): List<ExecEvent> {
        s.enqueue(MockResponse.Builder().webSocketUpgrade(Ticks()).build())
        return GraphQlEngine().use { it.run(gql(s.https(), sub).copy(tls = policy)) }
    }
    private fun sseSub(s: MockWebServer, policy: TlsPolicy?): List<ExecEvent> {
        s.enqueue(MockResponse.Builder().code(200).addHeader("Content-Type", "text/event-stream")
            .body("event: next\ndata: {\"data\":{\"ticks\":1}}\n\nevent: complete\ndata:\n\n").build())
        return GraphQlEngine().use { it.run(gql(s.https(), sub, transport = "sse").copy(tls = policy)) }
    }
    private val modes: List<Pair<String, (MockWebServer, TlsPolicy?) -> List<ExecEvent>>> = listOf("query" to ::query, "ws subscription" to ::wsSub, "sse subscription" to ::sseSub)

    @Test fun `default policy fails with the reason and the chain`() {
        for ((name, run) in modes) {
            for ((cert, reason) in listOf(selfSigned() to TlsFailureReason.SELF_SIGNED, leaf() to TlsFailureReason.UNKNOWN_ISSUER)) server(cert) { s ->
                for (policy in listOf(TlsPolicy.DEFAULT, null)) {
                    val f = assertNotNull(run(s, policy).failed, name)
                    assertEquals(reason, f.tls?.reason, "$name: ${f.error}")
                    assertEquals(lh.tls.CertUtil.sha256(cert.certificate), f.tls!!.chain.first().sha256)
                    assertTrue(f.error.contains("lh tls trust 127.0.0.1:${s.port}"), f.error)
                }
            }
            server(leaf("other.example")) { s ->
                assertEquals(TlsFailureReason.HOSTNAME_MISMATCH, run(s, TlsPolicy(trustedCerts = listOf(pem("ca.pem", ca)))).failed?.tls?.reason, name)
            }
        }
    }

    @Test fun `trusted certificates and verify off`() {
        for ((name, run) in modes) {
            fun List<ExecEvent>.assertOk() {
                assertNull(failed, "$name: $this")
                if (name == "query") assertEquals(200, filterIsInstance<ExecEvent.Response>().single().response.status)
                else assertEquals(listOf("""{"data":{"ticks":1}}"""), messagesIn, name)
            }
            server(leaf()) { s -> run(s, TlsPolicy(trustedCerts = listOf(pem("ca.pem", ca)))).assertOk() }
            val self = selfSigned()
            val exact = TlsPolicy(trustedCerts = listOf(pem("self-${self.certificate.serialNumber}.pem", self)))
            server(self) { s -> run(s, exact).assertOk() }
            server(selfSigned()) { s -> assertNotNull(run(s, exact).failed?.tls, "$name: a changed certificate fails again") }
            server(leaf("other.example")) { s -> run(s, TlsPolicy(verify = false)).assertOk() }
        }
    }
}
