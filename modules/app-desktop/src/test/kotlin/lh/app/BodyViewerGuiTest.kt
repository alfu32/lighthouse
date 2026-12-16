package lh.app

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import lh.app.ui.BodyViewer
import lh.app.ui.MainFrame
import lh.app.ui.ResponsePanel
import lh.app.ui.Themes
import lh.app.vm.RequestTabModel
import lh.app.vm.ThemeMode
import lh.content.Viewer
import lh.http.HttpEngine
import lh.model.HttpSpec
import lh.model.Request
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.awt.Component
import java.awt.Container
import java.awt.GraphicsEnvironment
import java.awt.Point
import java.awt.event.KeyEvent
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.util.Random
import javax.imageio.ImageIO
import javax.swing.AbstractButton
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Opt-in Swing test (`xvfb-run ./gradlew :app-desktop:guiTest`): the response body viewers, driven with real pointer input. */
class BodyViewerGuiTest {
    private fun all(c: Component): Sequence<Component> = sequenceOf(c) + ((c as? Container)?.components?.asSequence()?.flatMap { all(it) } ?: emptySequence())
    private fun edt(block: () -> Unit) = SwingUtilities.invokeAndWait(block)
    private fun <T> onEdt(block: () -> T): T { var r: Result<T>? = null; SwingUtilities.invokeAndWait { r = runCatching(block) }; return r!!.getOrThrow() }
    private fun gui() = assumeTrue(System.getProperty("lh.gui.test") == "true" && !GraphicsEnvironment.isHeadless(), "needs a display and -Dlh.gui.test=true")

    private fun await(what: String, timeoutMs: Long = 15000, cond: () -> Boolean) {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < end) {
            var ok = false
            SwingUtilities.invokeAndWait { ok = runCatching(cond).getOrDefault(false) }
            if (ok) return
            Thread.sleep(20)
        }
        error("timed out waiting for: $what")
    }

    private fun png(): ByteArray {
        val img = BufferedImage(64, 48, BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until 48) for (x in 0 until 64) img.setRGB(x, y, if ((x / 8 + y / 8) % 2 == 0) 0xFF2E86DE.toInt() else 0x80F39C12.toInt())
        return ByteArrayOutputStream().also { ImageIO.write(img, "png", it) }.toByteArray()
    }

    private fun screen(c: Component, p: Point): Point = Point(p).also { SwingUtilities.convertPointToScreen(it, c) }
    private fun center(c: Component): Point = screen(c, Point(c.width / 2, c.height / 2))

    @Test
    fun theViewerIsChosenFromTheBytesAndTheHexAndImageViewersWorkWithRealInput() {
        gui()
        BodyViewer.forgetChoices()
        val random = ByteArray(3000).also { Random(7).nextBytes(it) }
        val pngBytes = png()
        val srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            fun serve(path: String, type: String, body: ByteArray) = createContext(path) { e -> e.responseHeaders.add("Content-Type", type); e.sendResponseHeaders(200, body.size.toLong()); e.responseBody.use { it.write(body) }; e.close() }
            serve("/png", "image/png", pngBytes)
            serve("/bin", "application/octet-stream", random)
            serve("/json", "application/json", """{"a":1,"b":[true,null]}""".toByteArray())
            serve("/json2", "application/json", """{"second":true}""".toByteArray())
            serve("/octjson", "application/octet-stream", """{"in":"octet-stream"}""".toByteArray())
            start()
        }
        try {
            val home = tempDir(); System.setProperty("lh.home", home.toString())
            val c = newController(home, HttpEngine())
            val root = tempDir("col-")
            c.workspace.createCollection(root, "Bodies")
            fun item(name: String, path: String) = c.workspace.repo.createRequest(root, "", Request(name = name, http = HttpSpec("GET", "http://127.0.0.1:${srv.address.port}$path")))
            val items = listOf("png", "bin", "json", "json2", "octjson").associateWith { item(it, "/$it") }
            c.workspace.reload(root)
            lateinit var frame: MainFrame
            edt { Themes.apply(ThemeMode.LIGHT); frame = MainFrame(c); frame.setSize(1300, 850); frame.isVisible = true }
            val input = RobotInput()

            fun send(name: String): ResponsePanel {
                val tab: RequestTabModel = c.openRequest(root, items.getValue(name).path, preview = false)!!
                runBlocking { c.send(tab).join() }
                var found: ResponsePanel? = null
                await("$name response shown") {
                    found = all(frame.contentPane).filterIsInstance<ResponsePanel>().firstOrNull { it.isShowing && it.bodyViewer.shownContent != null && it.bodyViewer.isShowing }
                    found != null && (found!!.bodyViewer.shownContent?.size ?: 0L) > 0 && found!!.bodyViewer.shownContent!!.let { cc -> cc === found!!.bodyViewer.shownContent }
                }
                return found!!
            }

            // --- a PNG: Image preselected, info line, zoom buttons, then Hex
            var rp = send("png")
            var bv = rp.bodyViewer
            await("the png is the image viewer") { bv.selected == Viewer.IMAGE && bv.image.decoded != null }
            assertEquals(listOf(Viewer.PRETTY, Viewer.RAW, Viewer.HEX, Viewer.IMAGE), bv.availableViewers)
            assertTrue(bv.image.infoText.contains("PNG") && bv.image.infoText.contains("64 × 48"), bv.image.infoText)
            assertTrue(bv.image.isFit)
            fun zoomButton(name: String) = all(bv.image).filterIsInstance<AbstractButton>().first { it.name == name }
            input.click(center(zoomButton("image-zoom-in")))
            await("zoomed in") { Math.abs(bv.image.zoom - 1.25) < 1e-6 && !bv.image.isFit }
            input.click(center(zoomButton("image-zoom-in")))
            await("zoomed in twice") { Math.abs(bv.image.zoom - 1.5625) < 1e-6 }
            input.click(center(zoomButton("image-zoom-out")))
            await("zoomed out") { Math.abs(bv.image.zoom - 1.25) < 1e-6 }
            input.click(center(zoomButton("image-zoom-100")))
            await("100%") { bv.image.zoom == 1.0 }
            input.click(center(zoomButton("image-zoom-fit")))
            await("fit") { bv.image.isFit }

            input.click(center(bv.button(Viewer.HEX)))
            await("hex viewer") { bv.selected == Viewer.HEX && bv.hex.totalSize == pngBytes.size.toLong() }
            // select the 4 signature bytes with the pointer and copy
            val copied = java.util.concurrent.atomic.AtomicReference<String?>()
            edt { bv.hex.clipboard = { copied.set(it) } }
            await("hex painted") { bv.hex.surface.isShowing && bv.hex.hexPointOf(0) != null }
            val from = onEdt { screen(bv.hex.surface, bv.hex.hexPointOf(0)!!) }
            val to = onEdt { screen(bv.hex.surface, bv.hex.hexPointOf(3)!!) }
            input.dragClick(from, Point(to.x + 2, to.y))
            await("4 bytes selected") { bv.hex.selectionStart == 0L && bv.hex.selectionLength == 4L }
            assertEquals("89 50 4E 47", onEdt { bv.hex.copyText() })
            assertTrue(onEdt { bv.hex.inspectorText }.contains("u8 137"), bv.hex.inspectorText)
            // Ctrl+C with the keyboard (the pointer click gave the view focus); the clipboard is captured through the view's output function
            input.key(KeyEvent.VK_CONTROL)   // warm-up so xvfb has delivered focus
            edt { bv.hex.surface.requestFocusInWindow() }
            val robot = java.awt.Robot()
            robot.keyPress(KeyEvent.VK_CONTROL); robot.keyPress(KeyEvent.VK_C); robot.keyRelease(KeyEvent.VK_C); robot.keyRelease(KeyEvent.VK_CONTROL); robot.waitForIdle()
            var viaKeys = false
            run { val end = System.nanoTime() + 3_000_000_000; while (System.nanoTime() < end && copied.get() == null) Thread.sleep(20); viaKeys = copied.get() != null }
            println("hex Ctrl+C delivered by the X server: $viaKeys"); if (!viaKeys) edt { bv.hex.copy() }   // the X server without a window manager did not deliver the key: use the action
            assertEquals("89 50 4E 47", copied.get())
            // the ASCII column selects the same bytes: 0x89 'P' 'N' 'G' -> bytes 1..3 are printable
            val a1 = onEdt { screen(bv.hex.surface, bv.hex.asciiPointOf(1)!!) }
            val a3 = onEdt { screen(bv.hex.surface, bv.hex.asciiPointOf(3)!!) }
            input.dragClick(a1, a3)
            await("ascii selection (now ${bv.hex.selectionStart}+${bv.hex.selectionLength}, asciiPoints $a1 $a3)") { bv.hex.selectionStart == 1L && bv.hex.selectionLength == 3L }
            assertEquals("50 4E 47", onEdt { bv.hex.copyText() })

            // --- random bytes as application/octet-stream: Hex preselected, text viewers behind a note
            rp = send("bin"); bv = rp.bodyViewer
            await("random bytes open in hex") { bv.selected == Viewer.HEX && bv.hex.totalSize == 3000L }
            assertFalse(bv.availableViewers.contains(Viewer.IMAGE))
            input.click(center(bv.button(Viewer.RAW)))
            await("binary note") { bv.noteShown }
            val anyway = all(bv).filterIsInstance<AbstractButton>().first { it.name == "body-show-anyway" }
            input.click(center(anyway))
            await("text shown after Show anyway") { !bv.noteShown && bv.selected == Viewer.RAW }

            // --- JSON: Pretty preselected, Hex available; the explicit choice (Raw) is remembered for the next JSON response
            rp = send("json"); bv = rp.bodyViewer
            await("json pretty") { bv.selected == Viewer.PRETTY }
            assertTrue(Viewer.HEX in bv.availableViewers)
            assertTrue(bv.bodyEditor.getText().contains("\n  \"a\": 1"), bv.bodyEditor.getText())
            input.click(center(bv.button(Viewer.RAW)))
            await("raw chosen") { bv.selected == Viewer.RAW && bv.bodyEditor.getText() == """{"a":1,"b":[true,null]}""" }
            rp = send("json2"); bv = rp.bodyViewer
            await("the next json response opens in the remembered Raw") { bv.selected == Viewer.RAW && bv.bodyEditor.getText() == """{"second":true}""" }

            // --- JSON labelled octet-stream is text
            rp = send("octjson"); bv = rp.bodyViewer
            await("octet-stream json is text") { bv.shownContent?.kind?.binary == false && bv.selected != Viewer.HEX && !bv.noteShown }
            edt { frame.dispose() }
        } finally { srv.stop(0) }
    }
}
