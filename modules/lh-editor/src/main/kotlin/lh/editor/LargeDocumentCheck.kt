package lh.editor

import com.formdev.flatlaf.FlatDarkLaf
import java.awt.Dimension
import java.awt.Point
import java.awt.Robot
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import javax.swing.JFrame
import javax.swing.SwingUtilities
import javax.swing.WindowConstants

/**
 * Manual large-document check (needs a display; run under xvfb):
 *
 *     xvfb-run -a ./gradlew :lh-editor:largeDocCheck -PlargeDocMb=20
 *
 * Opens generated JSON of the requested size in a real frame and prints timings for opening,
 * painting, scrolling (direct and via java.awt.Robot wheel input), folding, find, typing, undo and
 * pure formatting helpers. Numbers are printed as `CHECK ...` lines so they can be pasted into the README.
 */
fun main(args: Array<String>) {
    val mb = args.firstOrNull()?.toIntOrNull() ?: 20
    System.setProperty("sun.java2d.uiScale", "1")
    println("CHECK jvm=${System.getProperty("java.version")} heapMax=${Runtime.getRuntime().maxMemory() shr 20}MB cpus=${Runtime.getRuntime().availableProcessors()}")
    run("pretty (foldable)", mb) { generatePretty(it) }
    run("dense (one object per line)", mb) { generateDense(it) }
    run("minified (single 20MB line)", mb) { Formatters.minifyJson(generatePretty(it))!! }
    System.exit(0)
}

private fun generatePretty(mb: Int): String {
    val sb = StringBuilder(mb shl 20)
    sb.append("[\n")
    var i = 0
    while (sb.length < (mb shl 20)) {
        sb.append("  {\n")
        sb.append("    \"id\": ").append(i).append(", \"name\": \"item-").append(i).append("\", \"tags\": [\"a\", \"b\", \"c\"], \"url\": \"{{baseUrl}}/items/").append(i).append("/details\", \"ok\": true,\n")
        sb.append("    \"meta\": { \"created\": \"2026-01-01T00:00:00Z\", \"owner\": \"user-").append(i).append("\", \"labels\": [\"x\", \"y\", \"z\"] }\n")
        sb.append("  },\n")
        i++
    }
    sb.append("  {}\n]\n")
    return sb.toString()
}

private fun generateDense(mb: Int): String {
    val sb = StringBuilder(mb shl 20)
    sb.append("{\n  \"items\": [\n")
    var i = 0
    while (sb.length < (mb shl 20)) {
        sb.append("    { \"id\": ").append(i++).append(", \"name\": \"item-").append(i).append("\", \"tags\": [\"a\", \"b\"], \"ok\": true, \"url\": \"{{baseUrl}}/x/").append(i).append("\" },\n")
    }
    sb.append("    {}\n  ]\n}\n")
    return sb.toString()
}

private class Stats(val name: String) {
    val samples = ArrayList<Double>()
    fun add(ms: Double) { samples += ms }
    fun report(): String {
        if (samples.isEmpty()) return "$name: no samples"
        val s = samples.sorted()
        fun pct(p: Double) = s[((s.size - 1) * p).toInt()]
        return "%s: n=%d avg=%.2fms p50=%.2fms p95=%.2fms max=%.2fms".format(name, s.size, s.average(), pct(0.5), pct(0.95), s.last())
    }
}

private fun <T> edt(block: () -> T): T {
    var result: Result<T>? = null
    SwingUtilities.invokeAndWait { result = runCatching(block) }
    return result!!.getOrThrow()
}

private fun timedEdt(block: () -> Unit): Double {
    var ms = 0.0
    SwingUtilities.invokeAndWait {
        val t0 = System.nanoTime()
        block()
        ms = (System.nanoTime() - t0) / 1e6
    }
    return ms
}

private fun run(label: String, mb: Int, generate: (Int) -> String) {
    println("CHECK ===== $label ${mb}MB =====")
    val text = generate(mb)
    val lines = text.count { it == '\n' } + 1
    println("CHECK document: ${text.length / (1 shl 20)} MB, $lines lines")

    lateinit var frame: JFrame
    lateinit var editor: CodeEditor
    edt {
        FlatDarkLaf.setup()
        editor = CodeEditor().apply { setLanguage("json") }
        frame = JFrame("lh-editor large document check").apply {
            defaultCloseOperation = WindowConstants.DISPOSE_ON_CLOSE
            add(editor)
            preferredSize = Dimension(1400, 900)
            pack(); setLocation(0, 0); isVisible = true
        }
        editor.requestFocusInWindow()
    }
    Thread.sleep(500)

    fun paintNow(): Double = timedEdt { editor.paintImmediately(0, 0, editor.width, editor.height) }

    val open = timedEdt { editor.setText(text) }
    println("CHECK open (setText): %.1f ms".format(open))
    println("CHECK first paint: %.1f ms".format(paintNow()))
    println("CHECK second paint: %.1f ms".format(paintNow()))

    val t0 = System.nanoTime()
    var folds = 0
    while (System.nanoTime() - t0 < 5e9) {   // documents without folds simply report 0
        folds = edt { editor.foldCount() }
        if (folds > 0) break
        Thread.sleep(10)
    }
    println("CHECK folds ready after %.0f ms (%d fold ranges)".format((System.nanoTime() - t0) / 1e6, folds))
    paintNow()

    // --- scrolling (direct) ---
    val rows = edt { editor.visualRowCount }
    println("CHECK visual rows: $rows")
    val jump = Stats("scroll jump + paint")
    repeat(300) { k -> edt { editor.scrollToVisualRow((k.toLong() * (rows - 60) / 300).toInt()) }; jump.add(paintNow()) }
    println("CHECK ${jump.report()}")
    val step = Stats("scroll +3 rows + paint")
    var row = rows / 2
    repeat(300) { row += 3; edt { editor.scrollToVisualRow(row) }; step.add(paintNow()) }
    println("CHECK ${step.report()}")

    // --- scrolling via real input (Robot wheel) ---
    run {
        val robot = Robot()
        edt { editor.scrollToVisualRow(0) }
        paintNow()
        val origin = edt { editor.locationOnScreen }
        robot.mouseMove(origin.x + 300, origin.y + 300)
        robot.waitForIdle()
        val tw = System.nanoTime()
        repeat(200) { robot.mouseWheel(3); if (it % 20 == 0) robot.waitForIdle() }
        robot.waitForIdle()
        Thread.sleep(200)
        val first = edt { editor.firstVisibleRow }
        println("CHECK robot wheel: 200 notches in %.0f ms, first visible row -> %d".format((System.nanoTime() - tw) / 1e6, first))
        val img = robot.createScreenCapture(java.awt.Rectangle(origin.x, origin.y, editor.width, editor.height))
        var nonBackground = 0
        val bg = img.getRGB(1100, 3)   // body background, right of the text
        for (y in 0 until img.height step 2) for (x in 90 until minOf(1100, img.width) step 2) if (img.getRGB(x, y) != bg) nonBackground++
        println("CHECK robot screenshot: $nonBackground sampled non-background pixels (text rendered)")
        System.getProperty("lh.check.out")?.let { dir ->
            javax.imageio.ImageIO.write(img, "png", java.io.File(dir, "check-${label.substringBefore(' ')}.png"))
        }
    }

    // --- folds ---
    if (folds > 0) {
        val firstFoldLine = edt { editor.scrollToLine(lines / 2); editor.firstVisibleLine }
        var foldLine = firstFoldLine
        while (!edt { editor.setFolded(foldLine, true) } && foldLine < firstFoldLine + 50) foldLine++
        println("CHECK fold one region + paint: %.1f ms".format(timedEdt { editor.setFolded(foldLine, true) } + paintNow()))
        val many = timedEdt { for (l in generateSequence(1) { it + 4 }.take(20_000)) editor.setFolded(l, true) }
        println("CHECK fold ~20k regions: %.0f ms, then paint %.1f ms, rows=%d".format(many, paintNow(), edt { editor.visualRowCount }))
        println("CHECK unfold all + paint: %.1f ms".format(timedEdt { editor.unfoldAll() } + paintNow()))
        println("CHECK fold all (${edt { editor.foldCount() }} regions) + paint: %.1f ms, rows=%d".format(timedEdt { editor.foldAll() } + paintNow(), edt { editor.visualRowCount }))
        edt { editor.unfoldAll() }
    }

    // --- find ---
    val findNeedle = "item-4321\""
    edt { editor.setFindQuery(FindQuery(findNeedle, caseSensitive = true)) }
    println("CHECK find: count %.1f ms".format(timedEdt { editor.countMatches() }))
    println("CHECK find: next from top %.1f ms + paint %.1f ms".format(timedEdt { editor.scrollToVisualRow(0); editor.setCaret(0, 0); editor.findNext() }, paintNow()))
    edt { editor.setFindQuery(FindQuery("\"id\": (\\d+)5,", regex = true)) }
    println("CHECK find: regex count %.1f ms".format(timedEdt { editor.countMatches(1_000_000) }))
    edt { editor.setFindQuery(null) }

    // --- typing ---
    edt { editor.setCaret(lines / 2, 8) }
    paintNow()
    println("CHECK (typing caret at line ${lines / 2 + 1}, col 9)")
    val typing = Stats("type 1 char + paint")
    repeat(100) { timedEdt { editor.insertText("a") }.let { a -> typing.add(a + paintNow()) } }
    println("CHECK ${typing.report()}")
    val enters = Stats("type Enter + paint")
    repeat(20) { timedEdt { editor.insertText("\n") }.let { a -> enters.add(a + paintNow()) } }
    println("CHECK ${enters.report()}")
    val undo = Stats("undo + paint")
    repeat(10) { undo.add(timedEdt { editor.commandUndo() } + paintNow()) }
    println("CHECK ${undo.report()}")
    println("CHECK getText() after edit (join): %.1f ms, cached: %.2f ms".format(timedEdt { editor.getText() }, timedEdt { editor.getText() }))
    println("CHECK replace all (1 line pattern): %.1f ms".format(timedEdt {
        editor.setFindQuery(FindQuery("item-7\"", caseSensitive = true)); editor.replaceAll("ITEM-7\"")
    }))

    // --- pure formatting helpers on the whole document ---
    val tm = System.nanoTime()
    val min = Formatters.minifyJson(text)
    val tMin = (System.nanoTime() - tm) / 1e6
    val tp = System.nanoTime()
    val pretty = min?.let { Formatters.prettyJson(it) }
    val tPretty = (System.nanoTime() - tp) / 1e6
    println("CHECK minifyJson %.0f ms, prettyJson %.0f ms (valid=${pretty != null})".format(tMin, tPretty))

    val rt = Runtime.getRuntime()
    System.gc()
    println("CHECK heap used after run: ${(rt.totalMemory() - rt.freeMemory()) shr 20} MB")
    edt { frame.dispose() }
}
