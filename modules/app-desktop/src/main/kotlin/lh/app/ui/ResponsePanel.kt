package lh.app.ui

import lh.app.vm.AppController
import lh.app.vm.RequestTabModel
import lh.app.vm.ResponseState
import lh.app.vm.ResponseView
import lh.exec.Timings
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.BorderFactory
import javax.swing.ButtonGroup
import javax.swing.JButton
import javax.swing.JFileChooser
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JProgressBar
import javax.swing.JScrollPane
import javax.swing.JTabbedPane
import javax.swing.JTable
import javax.swing.JTextArea
import javax.swing.JToggleButton
import javax.swing.table.DefaultTableModel

/** Response viewer for one tab (FR-HTTP-08, FR-HTTP-09). */
class ResponsePanel(private val controller: AppController, private val tab: RequestTabModel) : JPanel(BorderLayout()) {

    private val cards = JPanel(CardLayout())
    private val statusLabel = JLabel(" ").apply { font = font.deriveFont(Font.BOLD) }
    private val metaLabel = JLabel(" ")
    private val truncatedLabel = JLabel(" ").apply { foreground = Color(0x9a6700) }
    private val prettyBtn = JToggleButton("Pretty", true)
    private val rawBtn = JToggleButton("Raw")
    private val bodyPane = lh.editor.EditorPane(Themes.newEditor("plain", readOnly = true))
    private val bodyEditor = bodyPane.editor
    private var shown: Triple<String, String, String?>? = null
    private val testsModel = DefaultTableModel(arrayOf("", "Test", "Message"), 0)
    private val headersModel = DefaultTableModel(arrayOf("Header", "Value"), 0)
    private val trailersModel = DefaultTableModel(arrayOf("Trailer", "Value"), 0)
    private val trailersTab by lazy { JScrollPane(JTable(trailersModel).apply { name = "response-trailers"; isEnabled = false; rowHeight = 22 }) }
    private val cookiesModel = DefaultTableModel(arrayOf("Cookie", "Value", "Attributes"), 0)
    private val timingBars = TimingBars()
    private val consoleArea = JTextArea().apply { isEditable = false; font = Themes.monospace(12) }
    private val errorArea = JTextArea().apply { isEditable = false; lineWrap = true; wrapStyleWord = true; font = Themes.monospace(12); foreground = Color(0xcf222e) }
    private val noticeLabel = JLabel(" ").apply { foreground = Color(0x9a6700) }
    private val tabs = JTabbedPane()
    /** What went on the wire for a response, and for a failure when the request did go out. */
    val sentRequest = SentRequestPanel()
    private val sentOnFailure = SentRequestPanel()
    /** The trust card of a request that failed on the server's certificate (FR-TLS). */
    val tlsHost = TlsFailureHost(controller)
    private var tlsDismissed: ResponseState? = null
    private var current: ResponseView? = null

    init {
        border = BorderFactory.createEmptyBorder(0, 8, 4, 8)
        val idle = JLabel("<html><div style='text-align:center'>Send the request to see the response here.<br><br>Ctrl+Enter sends, Ctrl+K opens the command palette.</div></html>", JLabel.CENTER)
        cards.add(idle, "idle")
        cards.add(JPanel(BorderLayout()).apply {
            add(JProgressBar().apply { isIndeterminate = true; preferredSize = Dimension(240, 8) }, BorderLayout.NORTH)
            add(JLabel("Sending…", JLabel.CENTER), BorderLayout.CENTER)
        }, "sending")
        cards.add(JPanel(BorderLayout()).apply {
            add(noticeLabel, BorderLayout.NORTH)
            add(javax.swing.JSplitPane(javax.swing.JSplitPane.VERTICAL_SPLIT, JScrollPane(errorArea), sentOnFailure).apply { resizeWeight = 0.25; name = "failed-split" }, BorderLayout.CENTER)
        }, "failed")
        cards.add(JPanel(BorderLayout()).apply { add(tlsHost, BorderLayout.CENTER) }, "tls")
        cards.add(buildDone(), "done")

        add(JPanel(FlowLayout(FlowLayout.LEFT, 12, 4)).apply {
            add(JLabel("Response").apply { font = font.deriveFont(Font.BOLD) }); add(statusLabel); add(metaLabel); add(truncatedLabel)
        }, BorderLayout.NORTH)
        add(cards, BorderLayout.CENTER)
        tab.response.collectOnEdt(controller.scope) { render(it) }
    }

    private fun buildDone(): JPanel {
        val group = ButtonGroup().also { it.add(prettyBtn); it.add(rawBtn) }
        prettyBtn.addActionListener { showBody() }; rawBtn.addActionListener { showBody() }
        val body = JPanel(BorderLayout()).apply {
            add(JPanel(FlowLayout(FlowLayout.LEFT, 6, 2)).apply {
                add(prettyBtn); add(rawBtn)
                add(JButton("Copy").apply { addActionListener { current?.let { Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(bodyText(it)), null) } } })
                add(JButton("Find").apply { toolTipText = "Find in body (Ctrl+F)"; addActionListener { bodyPane.findBar.open(bodyEditor.selectedText()) } })
                add(JButton("Save as…").apply { addActionListener { saveBody() } })
            }, BorderLayout.NORTH)
            add(bodyPane, BorderLayout.CENTER)
        }
        tabs.addTab("Body", body)
        tabs.addTab("Headers", JScrollPane(JTable(headersModel).apply { isEnabled = false; rowHeight = 22; preferredScrollableViewportSize = Dimension(400, 80) }))
        tabs.addTab("Cookies", JScrollPane(JTable(cookiesModel).apply { isEnabled = false; rowHeight = 22 }))
        tabs.addTab("Timings", timingBars)
        tabs.addTab("Tests", JScrollPane(JTable(testsModel).apply {
            isEnabled = false; rowHeight = 22
            columnModel.getColumn(0).apply { maxWidth = 28; preferredWidth = 28 }
            preferredScrollableViewportSize = Dimension(400, 80)
        }))
        tabs.addTab("Console", JScrollPane(consoleArea))
        tabs.addTab("Request", sentRequest)
        return JPanel(BorderLayout()).apply { add(tabs, BorderLayout.CENTER) }
    }

    private fun show(card: String) { (cards.layout as CardLayout).show(cards, card) }

    private fun bodyText(v: ResponseView) = if (prettyBtn.isSelected) v.pretty else v.raw

    /** Shows the body in the read-only large-text viewer: no undo/analysis, streams a spilled body file in Raw mode. */
    private fun showBody() {
        val v = current ?: return
        val raw = rawBtn.isSelected
        val file = if (raw) v.bodyFile else null
        val key = Triple(v.language, if (file != null) "file:$file" else "text:${System.identityHashCode(v)}:$raw", file)
        if (shown == key) return
        shown = key
        if (file != null) bodyEditor.openReadOnlyFile(Path.of(file), v.language)
        else bodyEditor.openReadOnly(bodyText(v), v.language)
    }

    private fun render(state: ResponseState) {
        when (state) {
            ResponseState.Idle -> { shown = null; statusLabel.text = " "; metaLabel.text = " "; truncatedLabel.text = " "; current = null; show("idle") }
            is ResponseState.Sending -> { statusLabel.text = "Sending…"; statusLabel.foreground = Themes.muted(); metaLabel.text = " "; truncatedLabel.text = " "; show("sending") }
            is ResponseState.Failed -> {
                statusLabel.text = "Error"; statusLabel.foreground = Themes.statusColor(500); metaLabel.text = " "; truncatedLabel.text = " "
                errorArea.text = state.message
                // HTTP requests say whether they left: the sent exchange, or why they did not
                val httpLike = tab.draft.protocol in setOf("http", "graphql", "soap")
                sentOnFailure.show(if (httpLike) state.exchanges else emptyList(), state.message)
                sentOnFailure.isVisible = httpLike
                noticeLabel.text = state.prepared?.let { p -> (p.unresolved.takeIf { it.isNotEmpty() }?.let { "Unresolved variables: ${it.joinToString()}   " } ?: "") + p.warnings.joinToString("   ") } ?: " "
                val tls = state.tls?.takeIf { state !== tlsDismissed }
                if (tls != null) {
                    statusLabel.text = "Certificate not trusted"
                    tlsHost.show(tls, tab, onCancel = { tlsDismissed = state; show("failed") }) { controller.send(tab) }
                    show("tls")
                } else show("failed")
            }
            is ResponseState.Done -> {
                val v = state.view
                if (current !== v) shown = null
                current = v
                statusLabel.text = "${v.status} ${v.statusText}".trim()
                statusLabel.foreground = Themes.statusColor(v.status)
                metaLabel.text = "${v.durationLabel}   ${v.sizeLabel}"
                truncatedLabel.text = when {
                    v.bodyFile != null -> "Large body: showing a preview. Full body saved at ${v.bodyFile}"
                    v.truncated -> "Display truncated"
                    else -> " "
                }
                headersModel.setDataVector(v.headersOnly.map { arrayOf<Any>(it.first, it.second) }.toTypedArray(), arrayOf<Any>("Header", "Value"))
                // gRPC: trailers are a tab of their own, appended after the fixed tabs so their indexes stay put
                trailersModel.setDataVector(v.trailers.map { arrayOf<Any>(it.first, it.second) }.toTypedArray(), arrayOf<Any>("Trailer", "Value"))
                val trailersIndex = tabs.indexOfComponent(trailersTab)
                if (v.trailers.isEmpty() && trailersIndex >= 0) tabs.removeTabAt(trailersIndex)
                if (v.trailers.isNotEmpty() && trailersIndex < 0) tabs.addTab("Trailers", trailersTab)
                if (v.trailers.isNotEmpty()) tabs.setTitleAt(tabs.indexOfComponent(trailersTab), "Trailers (${v.trailers.size})")
                cookiesModel.setDataVector(v.cookies.map { arrayOf<Any>(it.name, it.value, it.attributes) }.toTypedArray(), arrayOf<Any>("Cookie", "Value", "Attributes"))
                timingBars.set(v.timings)
                val notes = buildList {
                    addAll(v.logs)
                    if (v.redirects.isNotEmpty()) add("Redirect chain: " + v.redirects.joinToString("  →  "))
                    state.prepared.unresolved.takeIf { it.isNotEmpty() }?.let { add("Unresolved variables: ${it.joinToString()}") }
                    addAll(state.prepared.warnings)
                }
                consoleArea.text = notes.joinToString("\n")
                testsModel.setDataVector(state.tests.map { arrayOf<Any>(if (it.passed) "✓" else "✗", it.name, it.message.orEmpty()) }.toTypedArray(), arrayOf<Any>("", "Test", "Message"))
                tabs.setTitleAt(4, if (state.tests.isEmpty()) "Tests" else "Tests (${state.tests.count { it.passed }}/${state.tests.size})")
                if (state.tests.any { !it.passed }) tabs.setForegroundAt(4, Themes.statusColor(500)) else tabs.setForegroundAt(4, null)
                tabs.setTitleAt(1, "Headers (${v.headersOnly.size})")
                tabs.setTitleAt(2, "Cookies (${v.cookies.size})")
                showBody()
                sentRequest.show(state.exchanges)
                val sentIndex = tabs.indexOfComponent(sentRequest)
                tabs.setEnabledAt(sentIndex, state.exchanges.isNotEmpty())
                tabs.setToolTipTextAt(sentIndex, if (state.exchanges.isEmpty()) "This protocol does not report a wire-level HTTP exchange" else "The request as it went on the wire")
                show("done")
            }
        }
    }

    private fun saveBody() {
        val v = current ?: return
        val fc = JFileChooser().apply { selectedFile = java.io.File("response." + when (v.language) { "json" -> "json"; "xml" -> "xml"; "html" -> "html"; else -> "txt" }) }
        if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return
        val target = fc.selectedFile.toPath()
        runCatching {
            val file = v.bodyFile
            if (file != null) Files.copy(Path.of(file), target, java.nio.file.StandardCopyOption.REPLACE_EXISTING) else Files.writeString(target, v.raw)
        }.onFailure { javax.swing.JOptionPane.showMessageDialog(this, "Could not save: ${it.message}", "Save failed", javax.swing.JOptionPane.ERROR_MESSAGE) }
    }
}

/** Horizontal bars for the request timing phases (FR-HTTP-08). */
class TimingBars : JPanel() {
    private var t: Timings = Timings()
    init { preferredSize = Dimension(400, 180); border = BorderFactory.createEmptyBorder(10, 12, 10, 12) }

    fun set(timings: Timings) { t = timings; repaint() }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        val g2 = g.create() as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        lh.editor.TextHints.apply(g2)
        val phases = listOf(
            "DNS lookup" to t.dnsMs, "TCP connect" to t.connectMs, "TLS handshake" to t.tlsMs,
            "Waiting (TTFB)" to t.ttfbMs, "Download" to (t.totalMs - t.ttfbMs.coerceAtLeast(0)).coerceAtLeast(0), "Total" to t.totalMs,
        )
        val max = phases.maxOf { it.second }.coerceAtLeast(1)
        val left = 130; val right = 70; val barH = 16; val gap = 12
        var y = 14
        g2.font = font
        val fm = g2.fontMetrics
        for ((i, p) in phases.withIndex()) {
            g2.color = foreground
            g2.drawString(p.first, 12, y + barH - 3)
            val w = ((width - left - right - 24) * (p.second.toDouble() / max)).toInt().coerceAtLeast(if (p.second > 0) 2 else 0)
            g2.color = if (i == phases.lastIndex) Themes.statusColor(200) else Color(0x4b8bf5)
            g2.fillRoundRect(left, y, w, barH, 6, 6)
            g2.color = foreground
            g2.drawString("${p.second} ms", left + w + 8, y + barH - 3 + (fm.ascent - fm.ascent))
            y += barH + gap
        }
        g2.dispose()
    }
}
