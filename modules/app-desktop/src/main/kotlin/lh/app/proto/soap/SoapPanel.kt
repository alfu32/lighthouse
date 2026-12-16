package lh.app.proto.soap

import lh.app.proto.ProtoPanel
import lh.app.proto.ProtoResponsePanel
import lh.app.proto.form
import lh.app.proto.row
import lh.app.ui.EditorSpot
import lh.app.ui.Themes
import lh.app.ui.indexAt
import lh.app.ui.onClick
import lh.app.ui.collectOnEdt
import lh.app.vm.AppController
import lh.app.vm.KvKind
import lh.app.vm.RequestTabModel
import lh.app.vm.ResponseState
import lh.model.KeyValue
import lh.model.Request
import lh.model.SoapSecurity
import lh.model.SoapSpec
import lh.soap.SoapOperation
import java.awt.BorderLayout
import java.awt.Color
import javax.swing.BorderFactory
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTabbedPane
import javax.swing.JTextArea
import javax.swing.JTextField

private fun Request.sp(): SoapSpec = soap ?: SoapSpec(url = "")
private fun Request.sp(f: (SoapSpec) -> SoapSpec): Request = copy(soap = f(sp()))
private fun SoapSpec.sec(): SoapSecurity = security ?: SoapSecurity()
private fun SoapSpec.sec(f: (SoapSecurity) -> SoapSecurity): SoapSpec = f(sec()).let { copy(security = if (it == SoapSecurity()) null else it) }

/**
 * SOAP request editor: version and endpoint, the three ways to give the message (Body, Operation + parameters, full Envelope) with
 * a line saying which one is in effect and a preview of the envelope, SOAPAction, WS-Security, `soap:Header` fragments and a WSDL
 * browser that fills the request from an operation.
 */
class SoapPanel(controller: AppController, tab: RequestTabModel, onSave: () -> Unit) : ProtoPanel(controller, tab, onSave) {
    private val versionBox = combo(listOf("1.1", "1.2"), "soap-version", { it.sp().version }, { r, v -> r.sp { it.copy(version = v) } })
    private val urlField = text("Endpoint URL, e.g. {{baseUrl}}/service", "soap-url", { it.sp().url }) { r, v -> r.sp { it.copy(url = v) } }

    val bodyEditor = editor(EditorSpot.SOAP_BODY, "soap-body", { it.sp().body }) { r, v -> r.sp { it.copy(body = v) } }
    val envelopeEditor = editor(EditorSpot.SOAP_ENVELOPE, "soap-envelope", { it.sp().envelope }) { r, v -> r.sp { it.copy(envelope = v) } }
    private val operationField = text("element name, e.g. GetPrice", "soap-operation", { it.sp().operation }) { r, v -> r.sp { it.copy(operation = v.trim()) } }
    private val namespaceField = text("namespace of the operation element", "soap-namespace", { it.sp().namespace }) { r, v -> r.sp { it.copy(namespace = v.trim()) } }
    private val parameters = keyValues(KvKind.VARIABLES, "Parameter", { it.sp().parameters }) { r, rows -> r.sp { it.copy(parameters = rows) } }
    val sourceLabel = JLabel(" ").apply { name = "soap-source"; border = BorderFactory.createEmptyBorder(2, 6, 2, 6) }
    val preview = Themes.newEditor(EditorSpot.SOAP_PREVIEW, readOnly = true).apply { name = "soap-preview" }
    private val formatButton = JButton("Format XML").apply { name = "soap-format"; toolTipText = "Re-indent the Body and Envelope tabs" }

    private val actionField = text("SOAPAction, e.g. urn:shop#GetPrice", "soap-action", { it.sp().action }) { r, v -> r.sp { it.copy(action = v) } }
    private val failOnFault = check("A SOAP Fault in the response fails the request", "soap-fail-on-fault", { it.sp().failOnFault }) { r, v -> r.sp { it.copy(failOnFault = v) } }
    private val userField = text("no WS-Security header when empty", "soap-wss-user", { it.sp().sec().username }) { r, v -> r.sp { s -> s.sec { it.copy(username = v) } } }
    private val passField = text("password, e.g. {{password}}", "soap-wss-password", { it.sp().sec().password }) { r, v -> r.sp { s -> s.sec { it.copy(password = v) } } }
    private val passType = combo(listOf("text", "digest"), "soap-wss-type", { it.sp().sec().passwordType }, { r, v -> r.sp { s -> s.sec { it.copy(passwordType = v) } } })
    private val timestamp = check("Add a wsu:Timestamp", "soap-wss-timestamp", { it.sp().sec().timestamp }) { r, v -> r.sp { s -> s.sec { it.copy(timestamp = v) } } }
    private val soapHeaders = editor(EditorSpot.SOAP_HEADERS, "soap-headers", { SoapEditorModel.headersText(it.sp()) }) { r, v -> r.sp { it.copy(soapHeaders = SoapEditorModel.headersOf(v)) } }

    private val wsdlPath = JTextField().apply { name = "soap-wsdl-path"; putClientProperty("JTextField.placeholderText", "service.wsdl (relative to the collection, or absolute)") }
    private val wsdlBrowse = JButton("Browse…")
    val wsdlLoad = JButton("Load").apply { name = "soap-wsdl-load" }
    private val wsdlUse = JButton("Use operation").apply { name = "soap-wsdl-use"; toolTipText = "Set the endpoint, version, action and a sample body from the selected operation" }
    private val wsdlError = JLabel(" ").apply { name = "soap-wsdl-error"; foreground = Color(0xcf222e) }
    private val wsdlModel = DefaultListModel<String>()
    val wsdlList = JList(wsdlModel).apply { name = "soap-wsdl-operations" }
    private var wsdlOps: List<SoapOperation> = emptyList()

    override val addressField: JComponent get() = urlField
    override fun addressBar() = listOf<Pair<JComponent, Double>>(versionBox to 0.0, urlField to 1.0, sendButton to 0.0)
    override fun headers(r: Request): List<KeyValue> = r.sp().headers
    override fun withHeaders(r: Request, rows: List<KeyValue>): Request = r.sp { it.copy(headers = rows) }
    override val headersTitle: String get() = "HTTP headers"
    override fun notice(): String? = SoapEditorModel.problem(tab.draft.sp())

    init {
        val message = JTabbedPane(JTabbedPane.BOTTOM).apply {
            name = "soap-message-tabs"
            addTab("Body", bodyEditor)
            addTab("Operation", JPanel(BorderLayout()).apply { add(form("Operation" to operationField, "Namespace" to namespaceField), BorderLayout.NORTH); add(parameters, BorderLayout.CENTER) })
            addTab("Envelope", envelopeEditor)
            addTab("Preview", lh.editor.EditorPane(preview))
        }
        tabs.addTab("Message", JPanel(BorderLayout()).apply {
            add(JPanel(BorderLayout()).apply { add(sourceLabel, BorderLayout.CENTER); add(row(formatButton), BorderLayout.EAST) }, BorderLayout.NORTH)
            add(message, BorderLayout.CENTER)
        })
        tabs.addTab("SOAP", JPanel(BorderLayout()).apply {
            add(form(
                "Action" to actionField, "Faults" to failOnFault,
                "WS-Security user" to userField, "Password" to passField, "Password type" to row(passType, timestamp),
            ), BorderLayout.NORTH)
            add(JPanel(BorderLayout()).apply {
                add(JLabel("soap:Header entries (XML fragments, separated by a blank line)").apply { border = BorderFactory.createEmptyBorder(4, 6, 4, 6) }, BorderLayout.NORTH)
                add(soapHeaders, BorderLayout.CENTER)
            }, BorderLayout.CENTER)
        })
        tabs.addTab("WSDL", JPanel(BorderLayout()).apply {
            add(JPanel(BorderLayout(6, 0)).apply {
                border = BorderFactory.createEmptyBorder(6, 6, 6, 6)
                add(wsdlPath, BorderLayout.CENTER); add(row(wsdlBrowse, wsdlLoad, wsdlUse), BorderLayout.EAST); add(wsdlError, BorderLayout.SOUTH)
            }, BorderLayout.NORTH)
            add(JScrollPane(wsdlList), BorderLayout.CENTER)
        })
        addCommonTabs()

        formatButton.addActionListener {
            commitEdits()
            edit { r -> r.sp { it.copy(body = SoapEditorModel.format(it.body), envelope = SoapEditorModel.format(it.envelope)) } }
        }
        wsdlBrowse.addActionListener {
            lh.app.ui.FileDialogs.openFile(this, lh.app.ui.FilePurpose.WSDL, "WSDL file", listOf(lh.app.ui.FileTypeFilter("WSDL / XML", "wsdl", "xml")), initial = tab.collectionRoot)?.let { wsdlPath.text = it.toAbsolutePath().toString(); loadWsdl() }
        }
        wsdlLoad.addActionListener { loadWsdl() }
        wsdlPath.addActionListener { loadWsdl() }
        wsdlUse.addActionListener { useSelected() }
        wsdlList.onClick(target = { wsdlList.indexAt(it) }) { _, count, _ -> if (count == 2) useSelected() }
        start()
    }

    /** Loads the WSDL named in the path field and lists its operations. */
    fun loadWsdl() {
        val w = SoapEditorModel.loadWsdl(wsdlPath.text, tab.collectionRoot)
        wsdlOps = w.operations
        wsdlModel.clear(); w.operations.forEach { wsdlModel.addElement(SoapEditorModel.label(it)) }
        wsdlError.text = w.error ?: " "
        if (w.operations.isNotEmpty()) wsdlList.selectedIndex = 0
    }

    fun setWsdlPath(path: String) { wsdlPath.text = path }

    fun useSelected() {
        val op = wsdlOps.getOrNull(wsdlList.selectedIndex) ?: return
        tab.update { r -> r.sp { SoapEditorModel.apply(it, op) }.let { if (it.name.isBlank() || it.name == "New request") it.copy(name = op.name) else it } }
        tabs.selectedIndex = 0
    }

    override fun renderSpec(r: Request) {
        val s = r.sp()
        val src = SoapEditorModel.source(s)
        sourceLabel.text = src.label
        sourceLabel.foreground = if (src == SoapEditorModel.Source.NOTHING) Color(0xbf8700) else Themes.muted()
        val shown = SoapEditorModel.preview(s).fold({ it }, { "Cannot build the envelope: ${it.message}" })
        if (preview.getText() != shown) preview.openReadOnly(shown, lh.editor.Languages.XML)
    }
}

/** SOAP response: the XML re-indented, with the fault (if any) called out above it; then the standard viewer. */
class SoapResponsePanel(controller: AppController, tab: RequestTabModel) : ProtoResponsePanel(controller, tab) {
    val xml = Themes.newEditor(EditorSpot.SOAP_RESPONSE, readOnly = true).apply { name = "soap-response-xml" }
    val status = JLabel(" ").apply { name = "soap-status"; border = BorderFactory.createEmptyBorder(2, 8, 2, 8) }

    init {
        views.addTab("XML", xml)
        addStandard("Response & tests")
        add(status, BorderLayout.NORTH)
        tab.response.collectOnEdt(controller.scope) { r ->
            when (r) {
                is ResponseState.Done -> {
                    val fault = SoapEditorModel.faultLine(r.view.raw)
                    val failed = r.tests.count { !it.passed }
                    xml.setText(SoapEditorModel.format(r.view.raw)); xml.flushChanges()
                    status.text = (fault ?: "${r.view.status} ${r.view.statusText}") + "   ${r.view.durationLabel}" + (if (r.tests.isEmpty()) "" else "   tests ${r.tests.size - failed}/${r.tests.size}")
                    status.foreground = if (fault == null && r.view.status in 200..299 && failed == 0) Color(0x1a7f37) else Color(0xcf222e)
                    select(xml)
                }
                is ResponseState.Failed -> { status.text = r.message; status.foreground = Color(0xcf222e); select(standard) }
                is ResponseState.Sending -> { status.text = "Sending…"; status.foreground = Themes.muted() }
                else -> { status.text = " " }
            }
        }
    }
}
