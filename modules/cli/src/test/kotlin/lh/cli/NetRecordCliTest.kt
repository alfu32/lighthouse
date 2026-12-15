package lh.cli

import lh.model.LhYaml
import lh.model.Request
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** `lh net record`: a relay in front of an in-process line server, written out as a session request. */
class NetRecordCliTest {
    @TempDir lateinit var tmp: Path

    @Test fun `net record relays a conversation and writes it as a session`() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val srv = thread {
                server.accept().use { s ->
                    val r = s.getInputStream().bufferedReader(); val w = s.getOutputStream()
                    w.write("+HELLO\r\n".toByteArray()); w.flush()
                    val line = r.readLine()
                    w.write("+ECHO $line\r\n".toByteArray()); w.flush()
                }
            }
            val out = ByteArrayOutputStream(); val err = ByteArrayOutputStream()
            val file = tmp.resolve("rec/session.yaml")
            val rec = AtomicReference<lh.session.SessionRecorder>(); val up = CountDownLatch(1)
            val code = AtomicReference<Int>()
            val stop = CountDownLatch(1)
            val t = thread {
                code.set(NetService.record(PrintStream(out, true), PrintStream(err, true), "127.0.0.1:0", "127.0.0.1:${server.localPort}", file, "Recorded echo", 1, false, stop, started = { rec.set(it); up.countDown() }))
            }
            assertTrue(up.await(10, TimeUnit.SECONDS))
            Socket("127.0.0.1", rec.get().port).use { c ->
                val r = c.getInputStream().bufferedReader()
                assertEquals("+HELLO", r.readLine())
                c.getOutputStream().write("ping\r\n".toByteArray()); c.getOutputStream().flush()
                assertEquals("+ECHO ping", r.readLine())
            }
            t.join(15_000); srv.join(5_000)
            assertEquals(0, code.get())
            assertTrue("wrote" in out.toString(), out.toString())
            val req = LhYaml.decode(Request.serializer(), Files.readString(file))
            assertEquals("Recorded echo", req.name)
            val steps = req.session!!.states.single().steps
            assertEquals(listOf("expect", "send", "expect"), steps.map { it.op })
            assertEquals("+HELLO", steps[0].startsWith); assertEquals("ping\\r\\n", steps[1].payload)
        }
    }

    @Test fun `net record validates its arguments and refuses to overwrite`() {
        val stop = CountDownLatch(1)
        val o = PrintStream(ByteArrayOutputStream()); 
        assertFailsWith<ConfigError> { NetService.record(o, o, "nonsense", "127.0.0.1:1", null, null, 1, false, stop) }
        assertFailsWith<ConfigError> { NetService.record(o, o, "127.0.0.1:0", "127.0.0.1", null, null, 1, false, stop) }
        val existing = tmp.resolve("x.yaml"); Files.writeString(existing, "x")
        assertFailsWith<ConfigError> { NetService.record(o, o, "127.0.0.1:0", "127.0.0.1:9", existing, null, 1, false, stop) }
        assertEquals(0, captureCli("net", "record", "--help").code)
    }
}
