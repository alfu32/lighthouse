package lh.app.proto.socketio

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import lh.app.proto.FrameListView
import lh.app.proto.FrameRow
import lh.app.proto.ProtoPanel
import lh.app.proto.ProtoResponsePanel
import lh.app.proto.SpecTable
import lh.app.proto.form
import lh.app.proto.row
import lh.app.ui.Themes
import lh.app.ui.collectOnEdt
import lh.app.vm.AppController
import lh.app.vm.KvKind
import lh.app.vm.RequestTabModel
import lh.app.vm.ResponseState
import lh.exec.Direction
import lh.exec.ExecEvent
import lh.model.KeyValue
import lh.model.Request
import lh.model.SocketIoEmit
import lh.model.SocketIoSpec
import lh.socketio.SocketIoSession
import java.awt.BorderLayout
import java.awt.Color
import javax.swing.BorderFactory
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel

private fun Request.sio(): SocketIoSpec = socketio ?: SocketIoSpec(url = "")
private fun Request.sio(f: (SocketIoSpec) -> SocketIoSpec): Request = copy(socketio = f(sio()))

/** Logic of the Socket.IO editor that needs no widgets. */
object SocketIoEditorModel {
    /** One-line problem with the draft, or null. Mirrors what the engine refuses before connecting. */
    fun problem(s: SocketIoSpec): String? {
        if (s.auth.isNotBlank() && "{{" !in s.auth) runCatching { SocketIoSession.authPayload(s.auth) }.exceptionOrNull()?.let { return it.message }
        s.emits.forEachIndexed { i, e ->
            if (e.event.isEmpty()) return "Emit ${i + 1} has no event name"
            e.binary.forEachIndexed { j, b -> if ("{{" !in b && runCatching { java.util.Base64.getDecoder().decode(b.trim()) }.isFailure) return "Emit ${i + 1} '${e.event}': binary ${j + 1} is not valid base64" }
        }
        return null
    }

    fun listenText(s: SocketIoSpec): String = s.listen.joinToString(", ")
    fun listenOf(text: String): List<String> = text.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    fun binaryText(e: SocketIoEmit): String = e.binary.joinToString(", ")
    fun binaryOf(text: String): List<String> = text.split(',').map { it.trim() }.filter { it.isNotEmpty() }

    /** Frame list columns for one engine frame: the event (or `ack: <event>`) and its arguments. */
    fun row(m: ExecEvent.Message): FrameRow {
        val text = FrameRow.textOf(m.payload)
        val o: JsonObject? = text?.let { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() }
        val event = (o?.get("event") as? JsonPrimitive)?.content
        val ack = (o?.get("ack") as? JsonPrimitive)?.takeIf { it.isString }?.content
        val type = event ?: ack?.let { "ack: $it" } ?: ""
        val args = o?.get("args")?.toString()
        return FrameRow(m.direction, m.atMs, (args ?: text.orEmpty()).toByteArray(Charsets.UTF_8).takeIf { text != null } ?: m.payload, if (text == null) null else args ?: text, type)
    }
}

/**
 * Socket.IO request editor: server URL, the namespace and handshake settings, the list of events to emit (arguments as JSON,
 * optional acknowledgement and binary attachments), which events to listen for and when the run stops.
 */
class SocketIoPanel(controller: AppController, tab: RequestTabModel, onSave: () -> Unit) : ProtoPanel(controller, tab, onSave) {
    private val urlField = text("Server URL, e.g. {{baseUrl}} or https://host", "sio-url", { it.sio().url }) { r, v -> r.sio { it.copy(url = v) } }
    private val namespaceField = text("/", "sio-namespace", { it.sio().namespace }) { r, v -> r.sio { it.copy(namespace = v.trim().ifEmpty { "/" }) } }.apply { columns = 10; toolTipText = "Namespace" }

    val emits = SpecTable(
        "sio-emits",
        listOf(
            SpecTable.Col<SocketIoEmit>("Event", 140, { it.event }, { e, v -> e.copy(event = (v as String).trim()) }),
            SpecTable.Col("Arguments (JSON array, a JSON value, or text)", 360, { it.args }, { e, v -> e.copy(args = v as String) }),
            SpecTable.Col("Wait for ack", 80, { it.ack }, { e, v -> e.copy(ack = v as Boolean) }),
            SpecTable.Col("Ack timeout (ms)", 100, { it.ackTimeoutMs.toString() }, { e, v -> e.copy(ackTimeoutMs = (v as String).trim().toLongOrNull()?.takeIf { it > 0 } ?: e.ackTimeoutMs) }),
            SpecTable.Col("Binary (base64, comma separated)", 200, { SocketIoEditorModel.binaryText(it) }, { e, v -> e.copy(binary = SocketIoEditorModel.binaryOf(v as String)) }),
        ),
        { SocketIoEmit(event = "message") },
        hint = "Emitted in this order after the namespace is connected.",
    )

    private val pathField = text("/socket.io/", "sio-path", { it.sio().path }) { r, v -> r.sio { it.copy(path = v.trim().ifEmpty { "/socket.io/" }) } }
    private val transportBox = combo(listOf("websocket", "polling"), "sio-transport", { it.sio().transport }, { r, v -> r.sio { it.copy(transport = v) } })
    private val authField = text("JSON object sent when joining the namespace, e.g. {\"token\":\"{{token}}\"}", "sio-auth", { it.sio().auth }) { r, v -> r.sio { it.copy(auth = v) } }
    private val query = keyValues(KvKind.VARIABLES, "Handshake query parameter", { it.sio().query }) { r, rows -> r.sio { it.copy(query = rows) } }
    private val listenField = text("all events (or: news, chat)", "sio-listen", { SocketIoEditorModel.listenText(it.sio()) }) { r, v -> r.sio { it.copy(listen = SocketIoEditorModel.listenOf(v)) } }
    private val expectField = text("no limit", "sio-expect", { it.sio().expectCount?.toString().orEmpty() }, { r, v -> r.sio { it.copy(expectCount = v.trim().toIntOrNull()) } }).apply { columns = 8 }
    private fun ms(name: String, get: (SocketIoSpec) -> Long, set: (SocketIoSpec, Long) -> SocketIoSpec) =
        text("ms", name, { get(it.sio()).toString() }, { r, v -> r.sio { s -> v.trim().toLongOrNull()?.takeIf { it >= 0 }?.let { set(s, it) } ?: s } }).apply { columns = 8 }
    private val idleField = ms("sio-idle", { it.idleTimeoutMs }) { s, v -> s.copy(idleTimeoutMs = v) }
    private val maxField = ms("sio-max", { it.maxDurationMs }) { s, v -> s.copy(maxDurationMs = v) }
    private val delayField = ms("sio-delay", { it.sendDelayMs }) { s, v -> s.copy(sendDelayMs = v) }
    private val reconnect = check("Reconnect when the connection drops", "sio-reconnect", { it.sio().autoReconnect }) { r, v -> r.sio { it.copy(autoReconnect = v) } }
    private val attempts = text("3", "sio-reconnect-attempts", { it.sio().reconnectMaxAttempts.toString() }, { r, v -> r.sio { s -> v.trim().toIntOrNull()?.let { s.copy(reconnectMaxAttempts = it) } ?: s } }).apply { columns = 4 }

    override val addressField: JComponent get() = urlField
    override fun addressBar() = listOf<Pair<JComponent, Double>>(urlField to 1.0, namespaceField to 0.0, sendButton to 0.0)
    override fun headers(r: Request): List<KeyValue> = r.sio().headers
    override fun withHeaders(r: Request, rows: List<KeyValue>): Request = r.sio { it.copy(headers = rows) }
    override val headersTitle: String get() = "Handshake headers"
    override fun sendLabel(): String = "Run"
    override fun notice(): String? = SocketIoEditorModel.problem(tab.draft.sio())

    init {
        sendButton.toolTipText = "Connect, emit the events, collect what the server sends until the limits, then check assertions (Ctrl+Enter)"
        emits.onChange = { rows -> edit { r -> r.sio { it.copy(emits = rows) } } }
        tabs.addTab("Emits", emits)
        tabs.addTab("Connection", JPanel(BorderLayout()).apply {
            add(form(
                "Path" to pathField, "Transport" to row(transportBox, JLabel("polling = HTTP handshake, then upgrade to WebSocket").apply { foreground = Themes.muted() }),
                "Auth" to authField, "Listen for" to listenField,
                "Stop after events" to row(expectField, JLabel("idle (ms)"), idleField, JLabel("at most (ms)"), maxField),
                "Delay between emits (ms)" to row(delayField), "Reconnect" to row(reconnect, JLabel("attempts"), attempts),
            ), BorderLayout.NORTH)
            add(query, BorderLayout.CENTER)
        })
        addCommonTabs()
        start()
    }

    override fun renderSpec(r: Request) { emits.setRows(r.sio().emits) }
    override fun sendOrCancel() { emits.table.cellEditor?.stopCellEditing(); super.sendOrCancel() }
}

/** Events and acknowledgements of the run as they arrive (event name in the Type column), then the standard viewer. */
class SocketIoResponsePanel(controller: AppController, tab: RequestTabModel) : ProtoResponsePanel(controller, tab) {
    val frames = FrameListView(typeColumn = true, filterTip = "Filter by event name or content")
    val status = JLabel(" ").apply { name = "sio-status"; border = BorderFactory.createEmptyBorder(2, 8, 2, 8) }

    init {
        views.addTab("Events", frames)
        addStandard("Result & tests")
        add(status, BorderLayout.NORTH)
        frames.onClear = { tab.clearLive() }
        tab.live.collectOnEdt(controller.scope) { l ->
            frames.setRows(l.map(SocketIoEditorModel::row))
            views.setTitleAt(0, if (l.isEmpty()) "Events" else "Events (${l.count { it.direction == Direction.IN }} in, ${l.count { it.direction == Direction.OUT }} out)")
        }
        tab.response.collectOnEdt(controller.scope) { r ->
            when (r) {
                is ResponseState.Done -> {
                    val failed = r.tests.count { !it.passed }
                    status.text = "Finished   ${r.view.durationLabel}" + (if (r.tests.isEmpty()) "" else "   tests ${r.tests.size - failed}/${r.tests.size}")
                    status.foreground = if (failed == 0) Color(0x1a7f37) else Color(0xcf222e)
                }
                is ResponseState.Failed -> { status.text = r.message; status.foreground = Color(0xcf222e) }
                is ResponseState.Sending -> { status.text = "Running…"; status.foreground = Themes.muted() }
                else -> status.text = " "
            }
        }
    }
}
