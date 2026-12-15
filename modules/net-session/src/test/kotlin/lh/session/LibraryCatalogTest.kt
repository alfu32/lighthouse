package lh.session

import lh.model.LhYaml
import lh.model.Request
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LibraryCatalogTest {
    private val ops = setOf("send", "expect", "match", "branch", "goto", "set", "compute", "incr", "assert", "upgrade-tls", "tls-info", "open", "wait", "log", "shutdown-output", "close", "fail", "end")

    @Test fun `every bundled definition loads and is internally consistent`() {
        val all = ProtocolLibrary.list()
        assertEquals(31, all.size)
        assertEquals(all.size, all.map { it.id }.toSet().size)
        for (d in all) {
            assertTrue(d.name.isNotBlank() && d.summary.isNotBlank() && d.coverage.isNotBlank() && d.rfc.isNotBlank(), "${d.id}: metadata")
            assertTrue(d.defaultPort in 1..65535, "${d.id}: port")
            assertTrue(d.status in setOf("full", "handshake", "example"), "${d.id}: status ${d.status}")
            val states = d.session.states.map { it.name }
            assertTrue(states.isNotEmpty(), "${d.id}: states")
            assertEquals(states.size, states.toSet().size, "${d.id}: duplicate states")
            val params = d.session.params.map { it.name }.toSet()
            for (st in d.session.states) for (s in st.steps) {
                assertTrue(s.op in ops, "${d.id}/${st.name}: op ${s.op}")
                val targets = listOfNotNull(s.goto, s.otherwise, s.onTimeout) + s.cases.map { it.goto }
                for (t in targets) assertTrue(t in states, "${d.id}/${st.name}: jump to unknown state '$t'")
                if (s.op == "branch") assertTrue(s.cases.isNotEmpty(), "${d.id}/${st.name}: branch without cases")
                if (s.op == "send") assertNotNull(s.payload, "${d.id}/${st.name}: send without payload")
            }
            for (p in d.session.params) if (p.type == "enum") assertTrue(p.options.isNotEmpty() && (p.default == null || p.default in p.options), "${d.id}: enum ${p.name}")
            for (p in d.session.params.filter { it.type == "secret" }) assertTrue(p.name in params)
        }
    }

    @Test fun `scaffold round trips through the request yaml`() {
        for (d in ProtocolLibrary.list()) for (inline in listOf(false, true)) {
            val r = ProtocolLibrary.scaffold(d.id, inline = inline)
            val back = LhYaml.decode(Request.serializer(), LhYaml.encode(Request.serializer(), r))
            assertEquals(r, back, d.id)
            assertEquals("session", back.protocol)
            val resolved = ProtocolLibrary.resolve(back.session!!)
            assertEquals(d.session.states.map { it.name }, resolved.states.map { it.name })
            assertEquals(d.defaultPort.toString(), resolved.port)
        }
    }

    @Test fun `a request can replace and add states of a library protocol`() {
        val base = ProtocolLibrary.get("socks5")!!.session
        val own = lh.model.SessionState("tunnel", steps = listOf(lh.model.SessionStep(op = "send", payload = "hi")))
        val extra = lh.model.SessionState("after")
        val r = ProtocolLibrary.resolve(lh.model.SessionSpec(library = "socks5", host = "h", states = listOf(own, extra), with = mapOf("targetHost" to "x")))
        assertEquals(base.states.size + 1, r.states.size)
        assertEquals(own, r.states.first { it.name == "tunnel" })
        assertEquals("1080", r.port)
        assertEquals("x", r.with["targetHost"])
    }
}
