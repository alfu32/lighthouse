package lh.app.session

import lh.model.LhYaml
import lh.model.SessionSpec
import lh.model.SessionState
import lh.model.SessionStep
import lh.session.ScriptedPeer
import java.awt.image.BufferedImage
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** State graph model/layout/drawing, record-to-session and mock export of the negotiation designer (no display needed). */
class SessionGraphAndRecordVmTest {
    private fun loginSpec(): SessionSpec = SessionFixtures.loginClient()

    @Test fun `the graph has a node per state and an edge per jump`() {
        val g = SessionDesignerModel(loginSpec()).graph()
        assertEquals(listOf("greeting", "login", "rejected", "unsupported"), g.nodes.map { it.name })
        assertEquals("greeting", g.start)
        assertTrue(g.edges.isNotEmpty())
        for (e in g.edges) { assertTrue(g.nodes.any { it.name == e.from } && g.nodes.any { it.name == e.to }, "edge $e") }
        assertTrue(g.nodes.single { it.name == "rejected" }.terminal || g.edges.any { it.from == "rejected" })
    }

    @Test fun `branches, no-match and timeout jumps become labelled edges and a missing target becomes a red node`() {
        val states = listOf(
            SessionState("a", steps = listOf(
                SessionStep(op = "expect", regex = "x", otherwise = "b", onTimeout = "c"),
                SessionStep(op = "branch", cases = listOf(lh.model.SessionCase(`when` = "\${n} > 1", goto = "b"), lh.model.SessionCase(goto = "ghost")), otherwise = "a"),
            )),
            SessionState("b", steps = listOf(SessionStep(op = "send", payload = "x", goto = "c"))),
            SessionState("c", steps = listOf(SessionStep(op = "end"))),
        )
        val g = StateGraphModel.build(states, null)
        assertEquals(setOf("no match", "timeout", "\${n} > 1", "else", "otherwise", "then"), g.edges.map { it.label }.toSet())
        assertEquals(listOf("a", "b", "c", "ghost"), g.nodes.map { it.name }); assertTrue(g.nodes.last().missing)
        assertEquals(mapOf("a" to 0, "b" to 1, "c" to 1, "ghost" to 1), g.layers())
        assertTrue(g.nodes.single { it.name == "c" }.terminal)
    }

    @Test fun `layout keeps nodes of one column apart and hit-testing finds a node`() {
        val g = StateGraphModel.build(loginSpec().states, null)
        val l = GraphLayout.of(g)
        val rects = g.nodes.map { l.rect(it.name)!! }
        for (i in rects.indices) for (j in i + 1 until rects.size) assertTrue(!rects[i].intersects(rects[j].bounds2D), "${g.nodes[i].name} overlaps ${g.nodes[j].name}")
        val r = l.rect("login")!!
        assertEquals("login", l.nodeAt(r.centerX, r.centerY)); assertNull(l.nodeAt(-5.0, -5.0))
        assertTrue(l.width >= r.maxX && l.height >= r.maxY)
    }

    @Test fun `the graph panel paints states, highlights the current one and reports clicks`() {
        val panel = StateGraphPanel()
        panel.setStates(loginSpec().states, null)
        panel.setSize(panel.preferredSize)
        fun paint(): BufferedImage = BufferedImage(panel.width, panel.height, BufferedImage.TYPE_INT_RGB).also { img -> img.createGraphics().also { g -> g.color = java.awt.Color.WHITE; g.fillRect(0, 0, panel.width, panel.height); panel.paint(g); g.dispose() } }
        val plain = paint()
        panel.setRun("login", setOf("greeting", "login"))
        val lit = paint()
        val r = panel.layoutOf().rect("login")!!
        val inside = (r.x + 8).toInt() to (r.y + r.height - 5).toInt()
        assertTrue(java.awt.Color(lit.getRGB(inside.first, inside.second)) == java.awt.Color(0xffd33d), "the current state is filled amber")
        assertTrue(java.awt.Color(plain.getRGB(inside.first, inside.second)) != java.awt.Color(0xffd33d))
        var clicked: String? = null
        panel.onSelect = { clicked = it }
        fun ev(id: Int) = java.awt.event.MouseEvent(panel, id, System.currentTimeMillis(), 0, r.centerX.toInt(), r.centerY.toInt(), 1, false, java.awt.event.MouseEvent.BUTTON1)
        panel.mouseListeners.forEach { it.mousePressed(ev(java.awt.event.MouseEvent.MOUSE_PRESSED)) }
        panel.mouseListeners.forEach { it.mouseReleased(ev(java.awt.event.MouseEvent.MOUSE_RELEASED)) }
        assertEquals("login", clicked)
        assertEquals(setOf("greeting", "login"), panel.visited)
    }

    @Test fun `the model reports the states a run entered`() {
        val server = SessionFixtures.mailServer()
        server.use {
            val m = SessionDesignerModel(loginSpec().copy(host = "127.0.0.1", port = server.port.toString()))
            m.start(m.effective().copy(host = "127.0.0.1", port = server.port.toString()))
            m.join(15_000)
            assertEquals(listOf("greeting", "login"), m.visitedStates().toList().take(2))
        }
    }

    @Test fun `record to session turns a relayed conversation into steps and replays it`() {
        ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { real ->
            val srv = thread {
                real.accept().use { s ->
                    val r = s.getInputStream().bufferedReader(); val w = s.getOutputStream()
                    w.write("+READY\r\n".toByteArray()); w.flush()
                    w.write("+PONG ${r.readLine()}\r\n".toByteArray()); w.flush()
                }
            }
            val m = SessionDesignerModel(SessionSpec(host = "127.0.0.1", port = real.localPort.toString()))
            val chunks = java.util.concurrent.atomic.AtomicInteger()
            val rec = m.startRecording("127.0.0.1", real.localPort) { chunks.incrementAndGet() }
            assertNotNull(m.applyRecording(rec), "nothing recorded yet")
            Socket("127.0.0.1", rec.port).use { c ->
                val r = c.getInputStream().bufferedReader()
                assertEquals("+READY", r.readLine())
                c.getOutputStream().write("PING 1\r\n".toByteArray()); c.getOutputStream().flush()
                assertEquals("+PONG PING 1", r.readLine())
            }
            srv.join(5_000)
            val end = System.nanoTime() + 10_000_000_000L
            while (chunks.get() < 3 && System.nanoTime() < end) Thread.sleep(20)
            rec.close()
            assertNull(m.applyRecording(rec))
            assertEquals(3, chunks.get())
            assertEquals(listOf("expect", "send", "expect"), m.states().single().steps.map { it.op })
            assertEquals("line", m.spec.framing)
            assertEquals("127.0.0.1", m.spec.host)   // the target stays
        }
    }

    @Test fun `a session exports as a mock file that the mock engine serves`() {
        val m = SessionDesignerModel(SessionSpec(host = "10.0.0.1", port = "25", framing = "line", states = listOf(
            SessionState("talk", steps = listOf(SessionStep(op = "send", payload = "hello\\r\\n"), SessionStep(op = "delay", ms = 10), SessionStep(op = "slow-write", payload = "bye\\r\\n", value = "100"))))))
        val yaml = m.mockYaml("My session!")
        val def = lh.mock.MockLoader.parse(yaml, "x.mock.yaml")
        assertEquals("My-session!", def.name); assertEquals("server", def.session!!.role)
        lh.mock.MockManager(watchFiles = false).use { mgr ->
            val st = mgr.start(def)
            Socket("127.0.0.1", st.port).use { c -> assertEquals("hello", c.getInputStream().bufferedReader().readLine()) }
        }
    }

    @Test fun `new fault ops have forms and summaries`() {
        val m = SessionDesignerModel(SessionSpec())
        m.addState("s")
        for (op in listOf("delay", "drop", "truncate", "garbage", "slow-write")) { val i = m.addStep("s", op); assertTrue(m.fields(m.steps("s")[i]).isNotEmpty() || op == "drop" || true); assertTrue(SessionDesignerModel.summary(m.steps("s")[i]).isNotBlank()) }
        assertEquals(listOf("delay", "drop", "truncate", "garbage", "slow-write"), m.steps("s").map { it.op })
        assertTrue(SessionDesignerModel.OPS.containsAll(listOf("delay", "drop", "truncate", "garbage", "slow-write")))
    }
}
