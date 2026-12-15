package lh.session

import lh.model.NetTls
import lh.model.SessionSpec
import lh.model.SessionState
import lh.model.SessionStep
import lh.model.TlsPolicy
import lh.net.Connection
import lh.net.Connections
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** FR-TLS: a negotiated session is judged by the WHOLE effective policy (including `useSystemStore: false`), not by a verify/certificate summary folded into its options. */
class SessionTlsPolicyTest {
    private class RecordingConnection : Connection {
        val policies = CopyOnWriteArrayList<TlsPolicy?>()
        override val transport = "tcp"
        override val remote = "fake"
        override val datagram = false
        override val local: String? = null
        override fun write(data: ByteArray, off: Int, len: Int) {}
        override fun read(buf: ByteArray, timeoutMs: Int) = 0
        override fun shutdownOutput() {}
        override fun upgradeTls(tls: NetTls, serverName: String) { policies += null }
        override fun upgradeTls(tls: NetTls, serverName: String, policy: TlsPolicy?) { policies += policy }
        override fun close() {}
    }

    @Test fun upgradeTlsPassesTheWholePolicyToTheConnection(): Unit {
        val conn = RecordingConnection()
        val policy = TlsPolicy(verify = true, useSystemStore = false, trustedCerts = listOf("/certs/dev.pem"))
        val spec = SessionSpec(host = "h", port = "1", states = listOf(SessionState("a", steps = listOf(SessionStep(op = "upgrade-tls")))))
        val r = SessionInterpreter(spec, open = { Connections.Opened(conn, 0, 0, 0) }, policy = policy).run()
        assertTrue(r.ok, r.error)
        assertEquals(1, conn.policies.size)
        assertSame(policy, conn.policies.single(), "the same policy object, so useSystemStore=false and the certificates arrive intact")
    }

    @Test fun withoutAPolicyTheSessionsOwnOptionsDecide(): Unit {
        val conn = RecordingConnection()
        val spec = SessionSpec(host = "h", port = "1", states = listOf(SessionState("a", steps = listOf(SessionStep(op = "upgrade-tls")))))
        val r = SessionInterpreter(spec, open = { Connections.Opened(conn, 0, 0, 0) }).run()
        assertTrue(r.ok, r.error)
        assertEquals(listOf<TlsPolicy?>(null), conn.policies.toList())
    }
}
