package lh.app.proto

import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import lh.app.ui.EditorSpot
import lh.app.ui.Themes
import lh.app.ui.collectOnEdt
import lh.app.vm.AppController
import lh.app.vm.RequestTabModel
import lh.app.vm.ResponseState
import lh.grpc.GrpcState
import lh.model.GrpcSpec
import lh.model.KeyValue
import lh.model.Request
import java.awt.BorderLayout
import java.awt.Color
import java.awt.GridLayout
import javax.swing.BorderFactory
import javax.swing.ButtonGroup
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JFileChooser
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JRadioButton
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.ListSelectionModel
import javax.swing.filechooser.FileNameExtensionFilter

private fun Request.rpc(): GrpcSpec = grpc ?: GrpcSpec(target = "")
private fun Request.rpc(f: (GrpcSpec) -> GrpcSpec): Request = copy(grpc = f(rpc()))

/**
 * gRPC request editor: target and TLS, the service definition (proto files with import paths, or server reflection) with a
 * Load button, service and method pickers, request message(s) as JSON with "Generate sample", metadata and deadline.
 */
class GrpcPanel(controller: AppController, tab: RequestTabModel, onSave: () -> Unit) : ProtoPanel(controller, tab, onSave) {
    val model = GrpcModel(tab, controller.scope, resolver, interpolate = { interpolate(it) }, prepared = { ProtoRuns.preview(controller, tab) })

    private val targetField = text("host:port, e.g. {{grpcHost}}:443", "grpc-target", { it.rpc().target }) { r, v -> r.rpc { it.copy(target = v) } }
    private val tlsCheck = check("TLS", "grpc-tls", { it.rpc().tls }) { r, v -> r.rpc { it.copy(tls = v) } }
    private val protoRadio = JRadioButton("Proto files").apply { name = "grpc-source-protos" }
    private val reflectionRadio = JRadioButton("Use reflection").apply { name = "grpc-source-reflection" }
    private val loadButton = JButton("Load").apply { name = "grpc-load"; toolTipText = "Read the services from the proto files, or ask the server (reflection)" }
    private val schemaLabel = JLabel("Services not loaded").apply { name = "grpc-schema-status"; foreground = Themes.muted() }
    private val protoModel = DefaultListModel<String>()
    private val protoList = JList(protoModel).apply { name = "grpc-proto-files"; visibleRowCount = 3 }
    private val importModel = DefaultListModel<String>()
    private val importList = JList(importModel).apply { name = "grpc-import-paths"; visibleRowCount = 3 }
    val serviceBox = JComboBox<String>().apply { name = "grpc-service"; isEditable = true }
    val methodBox = JComboBox<String>().apply { name = "grpc-method"; isEditable = true }
    private val kindLabel = JLabel(" ").apply { name = "grpc-kind"; foreground = Themes.muted() }
    private val deadlineField = text("none", "grpc-deadline", { it.rpc().deadlineMs?.toString().orEmpty() }, { r, v -> r.rpc { it.copy(deadlineMs = v.trim().toLongOrNull()) } }).apply { columns = 8 }

    private val messageModel = DefaultListModel<String>()
    private val messageList = JList(messageModel).apply { name = "grpc-messages"; selectionMode = ListSelectionModel.SINGLE_SELECTION }
    val messageEditor = Themes.newEditor(EditorSpot.GRPC_MESSAGE).apply { name = "grpc-message" }
    private val sampleButton = JButton("Generate sample").apply { name = "grpc-sample"; toolTipText = "Fill the message with every field of the request type" }
    private val addMessage = JButton("Add message").apply { name = "grpc-add-message" }
    private val removeMessage = JButton("Remove")
    private val streamHint = JLabel(" ").apply { foreground = Themes.muted() }
    // interactive call (client-streaming and bidi): the call stays open while messages are sent one by one
    val openCallButton = JButton("Open call").apply { name = "grpc-open-call"; toolTipText = "Start the call and keep it open; messages are sent one by one" }
    val sendMessageButton = JButton("Send message").apply { name = "grpc-send-message"; toolTipText = "Send the message shown below on the open call" }
    val halfCloseButton = JButton("Half-close").apply { name = "grpc-half-close"; toolTipText = "Tell the server no more messages follow" }
    val cancelCallButton = JButton("Cancel").apply { name = "grpc-cancel-call"; toolTipText = "Abort the call (status CANCELLED)" }
    val callLabel = JLabel(" ").apply { name = "grpc-call-state"; foreground = Themes.muted() }

    private val caField = text("PEM file with CA certificate(s)", "grpc-ca", { it.rpc().caCertFile.orEmpty() }) { r, v -> r.rpc { it.copy(caCertFile = v.ifBlank { null }) } }
    private val certField = text("PEM client certificate chain (mTLS)", "grpc-cert", { it.rpc().clientCertFile.orEmpty() }) { r, v -> r.rpc { it.copy(clientCertFile = v.ifBlank { null }) } }
    private val keyField = text("PKCS#8 PEM private key (mTLS)", "grpc-key", { it.rpc().clientKeyFile.orEmpty() }) { r, v -> r.rpc { it.copy(clientKeyFile = v.ifBlank { null }) } }
    private val authorityField = text("Overrides :authority / the TLS server name", "grpc-authority", { it.rpc().authority.orEmpty() }) { r, v -> r.rpc { it.copy(authority = v.ifBlank { null }) } }
    private val insecureCheck = check("Trust any server certificate (development only)", "grpc-insecure", { it.rpc().insecureSkipVerify }) { r, v -> r.rpc { it.copy(insecureSkipVerify = v) } }

    override val addressField: JComponent get() = targetField
    override fun addressBar() = listOf<Pair<JComponent, Double>>(targetField to 1.0, tlsCheck to 0.0, sendButton to 0.0)
    override fun headers(r: Request): List<KeyValue> = r.rpc().metadata
    override fun withHeaders(r: Request, rows: List<KeyValue>): Request = r.rpc { it.copy(metadata = rows) }
    override val headersTitle: String get() = "Metadata"
    override fun sendLabel(): String = "Invoke"

    private var messageIndex = 0

    init {
        ButtonGroup().apply { add(protoRadio); add(reflectionRadio) }
        fun listPanel(title: String, list: JList<String>, add: () -> Unit, remove: () -> Unit) = JPanel(BorderLayout()).apply {
            border = BorderFactory.createTitledBorder(title)
            add(JScrollPane(list), BorderLayout.CENTER)
            add(row(JButton("Add…").apply { name = "${list.name}-add"; addActionListener { add() } }, JButton("Remove").apply { addActionListener { remove() } }), BorderLayout.SOUTH)
        }
        val files = JPanel(GridLayout(1, 2, 6, 0)).apply {
            add(listPanel("Proto files", protoList, {
                chooseFiles(false)?.let { picked -> edit { r -> r.rpc { it.copy(protoFiles = (it.protoFiles + picked).distinct(), useReflection = false) } } }
            }, { protoList.selectedValue?.let { v -> edit { r -> r.rpc { it.copy(protoFiles = it.protoFiles - v) } } } }))
            add(listPanel("Import paths", importList, {
                chooseFiles(true)?.let { picked -> edit { r -> r.rpc { it.copy(importPaths = (it.importPaths + picked).distinct()) } } }
            }, { importList.selectedValue?.let { v -> edit { r -> r.rpc { it.copy(importPaths = it.importPaths - v) } } } }))
        }
        val pickers = form("Service" to serviceBox, "Method" to methodBox, "" to kindLabel, "Deadline (ms)" to row(deadlineField))
        tabs.addTab("Method", JPanel(BorderLayout()).apply {
            add(row(JLabel("Service definition:"), protoRadio, reflectionRadio, loadButton, schemaLabel), BorderLayout.NORTH)
            add(JSplitPane(JSplitPane.VERTICAL_SPLIT, files, pickers).apply { resizeWeight = 0.45; border = null }, BorderLayout.CENTER)
        })
        tabs.addTab("Message", JPanel(BorderLayout()).apply {
            add(JPanel(java.awt.GridLayout(0, 1)).apply {
                add(row(sampleButton, addMessage, removeMessage, streamHint))
                add(row(openCallButton, sendMessageButton, halfCloseButton, cancelCallButton, callLabel))
            }, BorderLayout.NORTH)
            add(JSplitPane(JSplitPane.HORIZONTAL_SPLIT, JScrollPane(messageList), messageEditor).apply { resizeWeight = 0.18; border = null }, BorderLayout.CENTER)
        })
        addCommonTabs()
        tabs.addTab("TLS", form("CA certificate file" to caField, "Client certificate" to certField, "Client key" to keyField, "Authority" to authorityField, "" to insecureCheck))

        protoRadio.addActionListener { edit { r -> r.rpc { it.copy(useReflection = false) } } }
        reflectionRadio.addActionListener { edit { r -> r.rpc { it.copy(useReflection = true) } } }
        loadButton.addActionListener { model.load() }
        openCallButton.addActionListener { commitEdits(); model.openCall() }
        sendMessageButton.addActionListener { commitEdits(); model.sendMessage(messageEditor.getText()) }
        halfCloseButton.addActionListener { model.halfClose() }
        cancelCallButton.addActionListener { model.cancelCall() }
        model.call.collectOnEdt(controller.scope) { refreshCall() }
        model.callError.collectOnEdt(controller.scope) { refreshCall() }
        serviceBox.addActionListener {
            val s = (serviceBox.selectedItem as? String)?.trim().orEmpty()
            edit { r -> r.rpc { g -> if (g.service == s) g else g.copy(service = s, method = model.methods(s).firstOrNull()?.method ?: g.method) } }
        }
        methodBox.addActionListener { (methodBox.selectedItem as? String)?.trim()?.let { m -> edit { r -> r.rpc { it.copy(method = m) } } } }
        messageList.addListSelectionListener { if (!updating && !it.valueIsAdjusting && messageList.selectedIndex >= 0) { messageIndex = messageList.selectedIndex; showMessage(tab.draft.rpc()) } }
        messageEditor.onTextChanged = { t ->
            edit { r -> r.rpc { g -> g.messages.ifEmpty { listOf("{}") }.toMutableList().also { l -> l[messageIndex.coerceIn(0, l.lastIndex)] = t }.let { g.copy(messages = it) } } }
        }
        sampleButton.addActionListener {
            if (!model.generateSample(messageIndex)) schemaLabel.text = "Load the services and pick a method to generate a sample."
        }
        addMessage.addActionListener {
            val json = model.sample() ?: "{}"
            messageIndex = tab.draft.rpc().messages.size
            tab.update { r -> r.rpc { it.copy(messages = it.messages + json) } }
        }
        removeMessage.addActionListener {
            val i = messageIndex
            tab.update { r -> r.rpc { g -> if (g.messages.size <= 1) g else g.copy(messages = g.messages.filterIndexed { n, _ -> n != i }) } }
        }

        model.schema.collectOnEdt(controller.scope) { s ->
            schemaLabel.text = when (s) {
                GrpcModel.SchemaState.None -> "Services not loaded"
                is GrpcModel.SchemaState.Loading -> "Loading (${s.source})…"
                is GrpcModel.SchemaState.Ready -> "${s.methods.map { it.service }.distinct().size} service(s), ${s.methods.size} method(s) from ${s.source}"
                is GrpcModel.SchemaState.Failed -> s.message
            }
            schemaLabel.foreground = if (s is GrpcModel.SchemaState.Failed) Color(0xcf222e) else Themes.muted()
            schemaLabel.toolTipText = schemaLabel.text
            loadButton.isEnabled = s !is GrpcModel.SchemaState.Loading
            updating = true
            try { fillPickers(tab.draft.rpc()) } finally { updating = false }
        }
        start()
    }

    private fun refreshCall() {
        val st = model.call.value
        val open = st is GrpcState.Open
        val busy = st is GrpcState.Connecting
        val interactive = model.canInteract()
        listOf(openCallButton, sendMessageButton, halfCloseButton, cancelCallButton).forEach { it.isVisible = interactive }
        callLabel.isVisible = interactive
        openCallButton.isEnabled = interactive && !open && !busy
        sendMessageButton.isEnabled = open && !(st as GrpcState.Open).halfClosed
        halfCloseButton.isEnabled = open && !(st as GrpcState.Open).halfClosed
        cancelCallButton.isEnabled = open || busy
        val err = model.callError.value
        callLabel.text = err ?: when (st) {
            GrpcState.Idle -> " "
            GrpcState.Connecting -> "Opening the call…"
            is GrpcState.Open -> if (st.halfClosed) "Half-closed: waiting for the server to finish" else "Call open: send messages, then half-close"
            is GrpcState.Closed -> "Call ended: ${st.response.statusText} (${st.response.status})"
            is GrpcState.Failed -> st.error
        }
        callLabel.foreground = if (err != null || st is GrpcState.Failed) Color(0xcf222e) else Themes.muted()
        callLabel.toolTipText = callLabel.text
        sendButton.isEnabled = !open && !busy
    }

    private fun chooseFiles(directories: Boolean): List<String>? {
        val root = tab.collectionRoot
        val fc = JFileChooser(root?.toFile()).apply {
            isMultiSelectionEnabled = true
            if (directories) fileSelectionMode = JFileChooser.DIRECTORIES_ONLY else fileFilter = FileNameExtensionFilter("Protocol Buffers (*.proto)", "proto")
        }
        if (fc.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return null
        // inside the collection: store collection-relative paths, which is what the runner resolves and what travels in Git
        return fc.selectedFiles.map { f ->
            val p = f.toPath().toAbsolutePath().normalize()
            if (root != null && p.startsWith(root)) root.relativize(p).joinToString("/").ifEmpty { "." } else p.toString()
        }
    }

    private fun fillPickers(g: GrpcSpec) {
        fun fill(box: JComboBox<String>, items: List<String>, selected: String) {
            val current = (0 until box.itemCount).map { box.getItemAt(it) }
            if (current != items) { box.removeAllItems(); items.forEach(box::addItem) }
            if (box.selectedItem != selected) box.selectedItem = selected
        }
        fill(serviceBox, (model.services() + g.service).filter { it.isNotBlank() }.distinct(), g.service)
        fill(methodBox, (model.methods(g.service).map { it.method } + g.method).filter { it.isNotBlank() }.distinct(), g.method)
        val m = model.selected()
        kindLabel.text = m?.let { "${it.kind.name.lowercase().replace('_', ' ')}:  ${it.inputType}  →  ${it.outputType}" } ?: " "
        refreshCall()
        streamHint.text = when {
            m == null -> " "
            m.clientStreaming -> "Invoke sends every message in the list, in order. Or Open call, then send them one by one."
            g.messages.size > 1 -> "This method takes one message: only the first is sent."
            else -> " "
        }
    }

    private fun showMessage(g: GrpcSpec) {
        val text = g.messages.getOrNull(messageIndex) ?: g.messages.firstOrNull() ?: "{}"
        val was = updating
        updating = true
        try { if (messageEditor.getText() != text) { messageEditor.setText(text); messageEditor.flushChanges() } } finally { updating = was }
    }

    override fun tlsFailureSource() = TlsFailureSource(
        kotlinx.coroutines.flow.merge(model.schema.map { (it as? GrpcModel.SchemaState.Failed)?.tls }.distinctUntilChanged(), model.callTlsFailure),
    ) { if (model.callTlsFailure.value != null) model.openCall() else model.load() }

    override fun renderSpec(r: Request) {
        val g = r.rpc()
        protoRadio.isSelected = !g.useReflection; reflectionRadio.isSelected = g.useReflection
        fun sync(m: DefaultListModel<String>, items: List<String>) { if ((0 until m.size()).map { m[it] } != items) { m.clear(); items.forEach(m::addElement) } }
        sync(protoModel, g.protoFiles); sync(importModel, g.importPaths)
        protoList.isEnabled = !g.useReflection; importList.isEnabled = !g.useReflection
        fillPickers(g)
        val labels = g.messages.ifEmpty { listOf("{}") }.indices.map { "Message ${it + 1}" }
        sync(messageModel, labels)
        messageIndex = messageIndex.coerceIn(0, labels.lastIndex)
        if (messageList.selectedIndex != messageIndex) messageList.selectedIndex = messageIndex
        showMessage(g)
    }

    override fun notice(): String? = tab.draft.rpc().let { g ->
        when {
            g.target.isNotBlank() && (g.service.isBlank() || g.method.isBlank()) -> "Pick a service and a method (Load reads them from the proto files or the server)."
            else -> null
        }
    }
}

/** gRPC response side: status code and name, the message list (sent and received, live for streams), then the standard viewer with headers and trailers. */
class GrpcResponsePanel(controller: AppController, tab: RequestTabModel) : ProtoResponsePanel(controller, tab) {
    val messages = FrameListView()
    val status = JLabel(" ").apply { name = "grpc-status"; font = font.deriveFont(java.awt.Font.BOLD) }

    init {
        messages.toolbar.add(status)
        messages.onClear = { tab.clearLive() }
        views.addTab("Messages", messages)
        addStandard("Status, headers & trailers")
        tab.live.collectOnEdt(controller.scope) { l ->
            messages.setRows(l.map { FrameRow.of(it, if (it.direction == lh.exec.Direction.OUT) "request" else "response") })
            views.setTitleAt(0, if (l.isEmpty()) "Messages" else "Messages (${l.count { it.direction == lh.exec.Direction.IN }} received)")
        }
        tab.response.collectOnEdt(controller.scope) { r ->
            when (r) {
                is ResponseState.Done -> {
                    val detail = r.view.headers.firstOrNull { it.first == "grpc-message" }?.second
                    status.text = "${r.view.statusText} (${r.view.status})" + (detail?.let { ": $it" } ?: "") + "   ${r.view.durationLabel}"
                    status.foreground = if (r.view.status == 0) Color(0x1a7f37) else Color(0xcf222e)
                }
                is ResponseState.Failed -> { status.text = ProtoRuns.oneLine(r.message); status.foreground = Color(0xcf222e) }
                is ResponseState.Sending -> { status.text = "Calling…"; status.foreground = Themes.muted() }
                else -> status.text = " "
            }
        }
    }
}
