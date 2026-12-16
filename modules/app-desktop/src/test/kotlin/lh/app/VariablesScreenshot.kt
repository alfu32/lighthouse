package lh.app

import lh.app.ui.VariablesPanel
import java.awt.Component
import java.awt.Container
import java.awt.Rectangle
import java.awt.Robot
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import javax.swing.JList
import javax.swing.JTable
import javax.swing.SwingUtilities
import kotlin.system.exitProcess

private fun all(c: Component): Sequence<Component> = sequenceOf(c) + ((c as? Container)?.components?.asSequence()?.flatMap { all(it) } ?: emptySequence())
private fun onEdt(block: () -> Unit) = SwingUtilities.invokeAndWait(block)

/**
 * Manual tool: the Variables tab, By scope (runtime selected) and Resolved. Args: manager.png resolved.png [dark].
 *   xvfb-run -a -s "-screen 0 1440x900x24" ./gradlew :app-desktop:variablesShots
 */
fun main(args: Array<String>) {
    val out1 = Path.of(args.getOrElse(0) { "variables-manager.png" })
    val out2 = Path.of(args.getOrElse(1) { "variables-resolved.png" })
    val dark = args.getOrNull(2) == "dark"
    val home = Files.createTempDirectory("lh-vars-shot-")
    System.setProperty("lh.home", home.toString())
    val f = VariablesFixture(home, dark = dark, width = 1280, height = 720)
    f.populate()
    f.controller.updateSettings { it.copy(windowWidth = 1280, windowHeight = 720, sidebarWidth = 240) }
    val frame = f.show()
    Thread.sleep(1200)
    onEdt { frame.openVariables() }
    Thread.sleep(800)
    val panel = all(frame.contentPane).filterIsInstance<VariablesPanel>().first()
    fun select(id: String) = onEdt {
        val l = all(panel).first { it.name == "vars-scopes" } as JList<*>
        l.selectedIndex = (0 until l.model.size).first { (l.model.getElementAt(it) as lh.app.vm.ScopeEntry).id == id }
    }
    fun shot(p: Path) {
        Thread.sleep(700)
        val img = Robot().createScreenCapture(Rectangle(frame.x, frame.y, frame.width, frame.height))
        Files.createDirectories(p.toAbsolutePath().parent)
        ImageIO.write(img, "png", p.toFile())
        println("wrote $p ${img.width}x${img.height}")
    }
    select("runtime")
    shot(out1)
    onEdt { all(panel).first { it.name == "vars-view-resolved" }.let { (it as javax.swing.AbstractButton).doClick() } }
    Thread.sleep(500)
    onEdt {
        val t = all(panel).first { it.name == "vars-resolved-table" } as JTable
        val i = (0 until t.rowCount).first { t.getValueAt(it, 0) == "tenant" }
        t.setRowSelectionInterval(i, i)
    }
    shot(out2)
    onEdt { frame.dispose() }
    exitProcess(0)
}
