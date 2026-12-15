package lh.app.proto.mqtt

import kotlinx.serialization.json.Json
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
import lh.app.vm.RequestTabModel
import lh.app.vm.ResponseState
import lh.exec.Direction
import lh.exec.ExecEvent
import lh.model.KeyValue
import lh.model.MqttAction
import lh.model.MqttSpec
import lh.model.MqttWill
import lh.model.Request
import lh.mqtt.MqttEngine
import java.awt.BorderLayout
import java.awt.Color
import javax.swing.BorderFactory
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel

private fun Request.mq(): MqttSpec = mqtt ?: MqttSpec(url = "")
private fun Request.mq(f: (MqttSpec) -> MqttSpec): Request = copy(mqtt = f(mq()))

/** Logic of the MQTT editor that needs no widgets. */
object MqttEditorModel {
    val actionTypes = listOf("subscribe", "publish", "unsubscribe", "wait")
    val encodings = listOf("text", "hex", "base64")

    /** One-line problem with the draft (what the engine would refuse before connecting), or null. Fields with `{{variables}}` are checked when sent. */
    fun problem(s: MqttSpec): String? {
        if (s.url.isBlank()) return null
        val literal = s.copy(
            url = if ("{{" in s.url) "mqtt://placeholder" else s.url,
            actions = s.actions.map { a -> if ("{{" in a.topic || "{{" in a.payload) a.copy(topic = a.topic.replace(Regex("\\{\\{[^}]*}}"), "x"), payload = "", payloadEncoding = "text") else a },
            will = s.will?.let { w -> if ("{{" in w.topic) w.copy(topic = "x") else w },
        )
        return try { lh.mqtt.MqttEndpoint.parse(literal.url); MqttEngine.validate(literal); null } catch (e: IllegalArgumentException) { e.message }
    }

    /** The will is edited as four fields; an empty topic means "no will". */
    fun withWill(s: MqttSpec, f: (MqttWill) -> MqttWill): MqttSpec = f(s.will ?: MqttWill(topic = "")).let { s.copy(will = if (it.topic.isBlank()) null else it) }

    fun qos(text: Any, fallback: Int): Int = text.toString().trim().toIntOrNull()?.takeIf { it in 0..2 } ?: fallback

    /** Frame list columns for one engine frame: the topic in the Type column, `q<qos>` (+ ` retained`) as id, the payload as data. */
    fun row(m: ExecEvent.Message): FrameRow {
        val text = FrameRow.textOf(m.payload)
        val o = text?.let { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() } ?: return FrameRow.of(m)
        val topic = (o["topic"] as? JsonPrimitive)?.content.orEmpty()
        val payload = (o["payload"] as? JsonPrimitive)?.content.orEmpty()
        val binary = (o["encoding"] as? JsonPrimitive)?.content == "base64"
        val bytes = if (binary) runCatching { java.util.Base64.getDecoder().decode(payload) }.getOrDefault(ByteArray(0)) else payload.toByteArray(Charsets.UTF_8)
        val id = "q${(o["qos"] as? JsonPrimitive)?.content ?: "0"}" + (if ((o["retain"] as? JsonPrimitive)?.content == "true") " retained" else "")
        return FrameRow(m.direction, m.atMs, bytes, if (binary) null else payload, topic, id)
    }
}

/**
 * MQTT request editor: broker URL and protocol version, the ordered list of actions (subscribe, publish, unsubscribe, wait), the
 * connection settings (client id, credentials, keep-alive, will) and when the run stops.
 */
class MqttPanel(controller: AppController, tab: RequestTabModel, onSave: () -> Unit) : ProtoPanel(controller, tab, onSave) {
    private val versionBox = combo(listOf("3.1.1", "5"), "mqtt-version", { it.mq().version }, { r, v -> r.mq { it.copy(version = v) } })
    private val urlField = text("Broker, e.g. mqtt://host:1883, mqtts://host:8883 or wss://host/mqtt", "mqtt-url", { it.mq().url }) { r, v -> r.mq { it.copy(url = v) } }

    val actions = SpecTable(
        "mqtt-actions",
        listOf(
            SpecTable.Col<MqttAction>("Action", 100, { it.type }, { a, v -> a.copy(type = v as String) }, MqttEditorModel.actionTypes),
            SpecTable.Col("Topic / filter", 220, { it.topic }, { a, v -> a.copy(topic = (v as String).trim()) }),
            SpecTable.Col("Payload", 280, { it.payload }, { a, v -> a.copy(payload = v as String) }),
            SpecTable.Col("Encoding", 80, { it.payloadEncoding }, { a, v -> a.copy(payloadEncoding = v as String) }, MqttEditorModel.encodings),
            SpecTable.Col("QoS", 50, { it.qos.toString() }, { a, v -> a.copy(qos = MqttEditorModel.qos(v, a.qos)) }, listOf("0", "1", "2")),
            SpecTable.Col("Retain", 60, { it.retain }, { a, v -> a.copy(retain = v as Boolean) }),
            SpecTable.Col("Wait (ms)", 80, { it.waitMs.takeIf { w -> w > 0 }?.toString().orEmpty() }, { a, v -> a.copy(waitMs = (v as String).trim().toLongOrNull()?.takeIf { it >= 0 } ?: 0) }),
        ),
        { MqttAction(type = "subscribe", topic = "#") },
        hint = "Run in this order after CONNECT. Filters may use + and #.",
    )

    private val clientId = text("generated when empty", "mqtt-client-id", { it.mq().clientId }) { r, v -> r.mq { it.copy(clientId = v.trim()) } }
    private val userField = text("user name", "mqtt-username", { it.mq().username }) { r, v -> r.mq { it.copy(username = v) } }
    private val passField = text("password, e.g. {{password}}", "mqtt-password", { it.mq().password }) { r, v -> r.mq { it.copy(password = v) } }
    private val cleanStart = check("Clean start (discard any previous session)", "mqtt-clean", { it.mq().cleanStart }) { r, v -> r.mq { it.copy(cleanStart = v) } }
    private val keepAlive = text("60", "mqtt-keepalive", { it.mq().keepAliveSeconds.toString() }, { r, v -> r.mq { s -> v.trim().toIntOrNull()?.takeIf { it in 0..65535 }?.let { s.copy(keepAliveSeconds = it) } ?: s } }).apply { columns = 6 }
    private val willTopic = text("no will when empty", "mqtt-will-topic", { it.mq().will?.topic.orEmpty() }) { r, v -> r.mq { s -> MqttEditorModel.withWill(s) { it.copy(topic = v.trim()) } } }
    private val willPayload = text("will payload", "mqtt-will-payload", { it.mq().will?.payload.orEmpty() }) { r, v -> r.mq { s -> MqttEditorModel.withWill(s) { it.copy(payload = v) } } }
    private val willQos = combo(listOf("0", "1", "2"), "mqtt-will-qos", { (it.mq().will?.qos ?: 0).toString() }, { r, v -> r.mq { s -> MqttEditorModel.withWill(s) { it.copy(qos = MqttEditorModel.qos(v, it.qos)) } } })
    private val willRetain = check("retain", "mqtt-will-retain", { it.mq().will?.retain ?: false }) { r, v -> r.mq { s -> MqttEditorModel.withWill(s) { it.copy(retain = v) } } }
    private val expectField = text("no limit", "mqtt-expect", { it.mq().expectCount?.toString().orEmpty() }, { r, v -> r.mq { it.copy(expectCount = v.trim().toIntOrNull()) } }).apply { columns = 8 }
    private fun ms(name: String, get: (MqttSpec) -> Long, set: (MqttSpec, Long) -> MqttSpec) =
        text("ms", name, { get(it.mq()).toString() }, { r, v -> r.mq { s -> v.trim().toLongOrNull()?.takeIf { it >= 0 }?.let { set(s, it) } ?: s } }).apply { columns = 8 }
    private val idleField = ms("mqtt-idle", { it.idleTimeoutMs }) { s, v -> s.copy(idleTimeoutMs = v) }
    private val maxField = ms("mqtt-max", { it.maxDurationMs }) { s, v -> s.copy(maxDurationMs = v) }
    private val sessionExpiry = text("broker default", "mqtt-session-expiry", { it.mq().sessionExpirySeconds?.toString().orEmpty() }, { r, v -> r.mq { it.copy(sessionExpirySeconds = v.trim().toLongOrNull()) } }).apply { columns = 8 }

    override val addressField: JComponent get() = urlField
    override fun addressBar() = listOf<Pair<JComponent, Double>>(versionBox to 0.0, urlField to 1.0, sendButton to 0.0)
    override fun headers(r: Request): List<KeyValue> = r.mq().headers
    override fun withHeaders(r: Request, rows: List<KeyValue>): Request = r.mq { it.copy(headers = rows) }
    override val headersTitle: String get() = "WebSocket headers"
    override fun sendLabel(): String = "Run"
    override fun notice(): String? = MqttEditorModel.problem(tab.draft.mq())

    init {
        sendButton.toolTipText = "Connect, run the actions, collect messages until the limits, then check assertions (Ctrl+Enter)"
        actions.onChange = { rows -> edit { r -> r.mq { it.copy(actions = rows) } } }
        tabs.addTab("Actions", actions)
        tabs.addTab("Connection", JPanel(BorderLayout()).apply {
            add(form(
                "Client id" to clientId, "User name" to userField, "Password" to passField,
                "Session" to row(cleanStart, JLabel("keep-alive (s)"), keepAlive, JLabel("session expiry (s, MQTT 5)"), sessionExpiry),
                "Will topic" to willTopic, "Will payload" to row(willPayload.apply { columns = 30 }, JLabel("QoS"), willQos, willRetain),
                "Stop after messages" to row(expectField, JLabel("idle (ms)"), idleField, JLabel("at most (ms)"), maxField),
            ), BorderLayout.NORTH)
        })
        addCommonTabs(auth = false)
        start()
    }

    override fun renderSpec(r: Request) { actions.setRows(r.mq().actions) }
    override fun sendOrCancel() { actions.table.cellEditor?.stopCellEditing(); super.sendOrCancel() }
}

/** Published and received messages of the run as they arrive (topic in the Type column), then the standard viewer. */
class MqttResponsePanel(controller: AppController, tab: RequestTabModel) : ProtoResponsePanel(controller, tab) {
    val frames = FrameListView(typeColumn = true, idColumn = true, filterTip = "Filter by topic or payload")
    val status = JLabel(" ").apply { name = "mqtt-status"; border = BorderFactory.createEmptyBorder(2, 8, 2, 8) }

    init {
        views.addTab("Messages", frames)
        addStandard("Result & tests")
        add(status, BorderLayout.NORTH)
        frames.onClear = { tab.clearLive() }
        tab.live.collectOnEdt(controller.scope) { l ->
            frames.setRows(l.map(MqttEditorModel::row))
            views.setTitleAt(0, if (l.isEmpty()) "Messages" else "Messages (${l.count { it.direction == Direction.IN }} in, ${l.count { it.direction == Direction.OUT }} out)")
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
