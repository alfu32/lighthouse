package lh.app.ui

import lh.app.vm.AppController
import lh.app.vm.ExamplesModel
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
    /** The body: viewer selector (Pretty, Raw, Hex, Image), text editor, hex view and image view. */
    val bodyViewer = BodyViewer()
    private val testsModel = DefaultTableModel(arrayOf("", "Test", "Message"), 0)
    private val headersModel = DefaultTableModel(arrayOf("Header", "Value"), 0)
    private val trailersModel = DefaultTableModel(arrayOf("Trailer", "Value"), 0)
    private val trailersTab by lazy { JScrollPane(JTable(trailersModel).apply { name = "response-trailers"; isEnabled = false; rowHeight = 22 }) }
    private val cookiesModel = DefaultTableModel(arrayOf("Cookie", "Value", "Attributes"), 0)
    private val timingBars = TimingBars()
    private val consoleArea = JTextArea().apply { name = "console-area"; isEditable = false; font = Themes.monospace(12) }
    private val consoleScroll = JScrollPane(consoleArea)
    private val errorArea = JTextArea().apply { isEditable = false; lineWrap = true; wrapStyleWord = true; font = Themes.monospace(12); foreground = Color(0xcf222e) }
    private val noticeLabel = JLabel(" ").apply { foreground = Color(0x9a6700) }
    private val proxyText = JLabel(" ").apply { name = "proxy-failure"; foreground = Color(0xcf222e) }
    /** Shown above a failure that came from the proxy rather than the origin (407, refused tunnel, PAC error). */
    private val proxyBanner = JPanel(FlowLayout(FlowLayout.LEFT, 6, 2)).apply {
        isVisible = false; name = "proxy-failure-banner"
        add(proxyText)
        add(javax.swing.JButton("Open Proxy settings").apply {
            name = "proxy-failure-open"
            addActionListener { PreferencesDialog.open(javax.swing.SwingUtilities.getWindowAncestor(this@ResponsePanel) as? java.awt.Frame, controller, "Proxy") }
        })
    }
    private val tabs = JTabbedPane()
    /** The saved examples of the request (FR-WS-06): a tab of [tabs] when a response is shown, of [idleTabs] while there is none. */
    val examples = ExamplesPanel(controller, tab, ExamplesModel(tab, controller.workspace.repo) { root -> controller.workspace.reload(root) }) { (tab.response.value as? ResponseState.Done)?.view }
    private val idleTabs = JTabbedPane().apply { name = "response-idle-tabs" }
    private val saveExample = JButton("Save as example…").apply {
        name = "response-save-example"; isVisible = false
        accessibleContext.accessibleName = "Save response as example"
        addActionListener { examples.saveResponse() }
    }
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
        idleTabs.addTab("Response", idle)
        cards.add(idleTabs, "idle")
        cards.add(JPanel(BorderLayout()).apply {
            add(JProgressBar().apply { isIndeterminate = true; preferredSize = Dimension(240, 8) }, BorderLayout.NORTH)
            add(JLabel("Sending…", JLabel.CENTER), BorderLayout.CENTER)
        }, "sending")
        cards.add(JPanel(BorderLayout()).apply {
            add(javax.swing.Box.createVerticalBox().apply { add(noticeLabel); add(proxyBanner) }, BorderLayout.NORTH)
            add(javax.swing.JSplitPane(javax.swing.JSplitPane.VERTICAL_SPLIT, JScrollPane(errorArea), sentOnFailure).apply { resizeWeight = 0.25; name = "failed-split" }, BorderLayout.CENTER)
        }, "failed")
        cards.add(JPanel(BorderLayout()).apply { add(tlsHost, BorderLayout.CENTER) }, "tls")
        cards.add(buildDone(), "done")

        add(JPanel(FlowLayout(FlowLayout.LEFT, 12, 4)).apply {
            add(JLabel("Response").apply { font = font.deriveFont(Font.BOLD) }); add(statusLabel); add(metaLabel); add(saveExample); add(truncatedLabel)
        }, BorderLayout.NORTH)
        add(cards, BorderLayout.CENTER)
        examples.onSaved = { host().selectedComponent = examples }
        examples.model.examples.collectOnEdt(controller.scope) { retitleExamples(it.size) }
        tab.state.collectOnEdt(controller.scope) { updateSaveExample() }
        host().addTab("Examples", examples)
        retitleExamples(examples.model.examples.value.size)
        tab.response.collectOnEdt(controller.scope) { render(it) }
    }

    /** The tabbed pane that currently holds the Examples tab. */
    private fun host(): JTabbedPane = if (tabs.indexOfComponent(examples) >= 0) tabs else idleTabs

    private fun retitleExamples(n: Int) {
        val h = host()
        val i = h.indexOfComponent(examples)
        if (i >= 0) h.setTitleAt(i, if (n > 0) "Examples ($n)" else "Examples")
    }

    /** Moves the Examples tab to the tabs that suit the state (the response tabs, or the idle ones), keeping it selected if it was. */
    private fun hostExamplesIn(target: JTabbedPane) {
        val from = host()
        if (from === target) return
        val wasSelected = from.selectedComponent === examples
        from.remove(examples)
        target.addTab("Examples", examples)
        retitleExamples(examples.model.examples.value.size)
        if (wasSelected) target.selectedComponent = examples
    }

    private fun updateSaveExample() {
        saveExample.isEnabled = examples.model.canStore
        saveExample.toolTipText = if (examples.model.canStore) "Save this response in the collection as an example" else ExamplesModel.NOT_SAVED
        examples.updateButtons()
    }

    private fun buildDone(): JPanel {
        val body = bodyViewer
        tabs.addTab("Body", body)
        tabs.addTab("Headers", JScrollPane(JTable(headersModel).apply { isEnabled = false; rowHeight = 22; preferredScrollableViewportSize = Dimension(400, 80) }))
        tabs.addTab("Cookies", JScrollPane(JTable(cookiesModel).apply { isEnabled = false; rowHeight = 22 }))
        tabs.addTab("Timings", timingBars)
        tabs.addTab("Tests", JScrollPane(JTable(testsModel).apply {
            isEnabled = false; rowHeight = 22
            columnModel.getColumn(0).apply { maxWidth = 28; preferredWidth = 28 }
            preferredScrollableViewportSize = Dimension(400, 80)
        }))
        tabs.addTab("Console", consoleScroll)
        tabs.addTab("Request", sentRequest)
        return JPanel(BorderLayout()).apply { add(tabs, BorderLayout.CENTER) }
    }

    private fun show(card: String) { (cards.layout as CardLayout).show(cards, card) }

    private fun render(state: ResponseState) {
        when (state) {
            ResponseState.Idle -> { tabs.setTitleAt(tabs.indexOfComponent(consoleScroll), "Console"); hostExamplesIn(idleTabs); saveExample.isVisible = false; bodyViewer.show(null); statusLabel.text = " "; metaLabel.text = " "; truncatedLabel.text = " "; current = null; show("idle") }
            is ResponseState.Sending -> { tabs.setTitleAt(tabs.indexOfComponent(consoleScroll), "Console"); saveExample.isVisible = false; statusLabel.text = "Sending…"; statusLabel.foreground = Themes.muted(); metaLabel.text = " "; truncatedLabel.text = " "; show("sending") }
            is ResponseState.Failed -> {
                saveExample.isVisible = false
                statusLabel.text = "Error"; statusLabel.foreground = Themes.statusColor(500); metaLabel.text = " "; truncatedLabel.text = " "
                errorArea.text = state.message
                val pf = lh.netcfg.ProxyFailure.classify(state.message)
                proxyBanner.isVisible = pf != null
                proxyText.text = pf?.let { "Proxy: " + it.text } ?: " "
                // HTTP requests say whether they left: the sent exchange, or why they did not
                val httpLike = tab.draft.protocol in setOf("http", "graphql", "soap")
                sentOnFailure.show(if (httpLike) state.exchanges else emptyList(), state.message, state.via)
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
                hostExamplesIn(tabs)
                saveExample.isVisible = true
                updateSaveExample()
                val fresh = current !== v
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
                // script output (console.log, ...) shows level and source; the tab title counts those lines for this send only
                val scriptLines = v.logs.count { lh.script.ConsoleLine.parse(it.removePrefix("[console] ")) != null }
                val notes = buildList {
                    addAll(v.logs.map { l -> l.removePrefix("[console] ").let { t -> lh.script.ConsoleLine.display(t, "    ") ?: l } })
                    if (v.redirects.isNotEmpty()) add("Redirect chain: " + v.redirects.joinToString("  →  "))
                    state.prepared.unresolved.takeIf { it.isNotEmpty() }?.let { add("Unresolved variables: ${it.joinToString()}") }
                    addAll(state.prepared.warnings)
                }
                consoleArea.text = notes.joinToString("\n")
                tabs.setTitleAt(tabs.indexOfComponent(consoleScroll), if (scriptLines == 0) "Console" else "Console ($scriptLines)")
                testsModel.setDataVector(state.tests.map { arrayOf<Any>(if (it.passed) "✓" else "✗", it.name, it.message.orEmpty()) }.toTypedArray(), arrayOf<Any>("", "Test", "Message"))
                tabs.setTitleAt(4, if (state.tests.isEmpty()) "Tests" else "Tests (${state.tests.count { it.passed }}/${state.tests.size})")
                if (state.tests.any { !it.passed }) tabs.setForegroundAt(4, Themes.statusColor(500)) else tabs.setForegroundAt(4, null)
                tabs.setTitleAt(1, "Headers (${v.headersOnly.size})")
                tabs.setTitleAt(2, "Cookies (${v.cookies.size})")
                if (fresh) bodyViewer.show(BodyContent.of(v))
                sentRequest.show(state.exchanges, null, state.via)
                val sentIndex = tabs.indexOfComponent(sentRequest)
                tabs.setEnabledAt(sentIndex, state.exchanges.isNotEmpty())
                tabs.setToolTipTextAt(sentIndex, if (state.exchanges.isEmpty()) "This protocol does not report a wire-level HTTP exchange" else "The request as it went on the wire")
                show("done")
            }
        }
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
