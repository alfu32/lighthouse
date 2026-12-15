package lh.app.session

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import lh.exec.Direction
import lh.model.LhYaml
import lh.model.SessionCapture
import lh.model.SessionCase
import lh.model.SessionSpec
import lh.model.SessionState
import lh.model.SessionStep
import lh.session.ProtocolDefinition
import lh.session.ProtocolLibrary
import lh.session.SessionInterpreter
import lh.session.SessionListener
import lh.session.SessionResult
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean

/** One line of the live transcript: a payload sent or a frame received, with the state and step that produced it. */
class TranscriptRow(val direction: Direction, val atMs: Long, val state: String, val label: String, val channel: String, val bytes: ByteArray) {
    val text: String? get() = lh.app.proto.FrameRow.textOf(bytes)
    val preview: String get() = (text ?: bytes.take(40).joinToString(" ") { "%02x".format(it) }).replace("\r", "\\r").replace("\n", "\\n").take(300)
}

enum class RunStatus { IDLE, RUNNING, PAUSED, PASSED, FAILED, CANCELLED }

/** Snapshot of a designer run; replaced as a whole on every event. */
data class RunView(
    val status: RunStatus = RunStatus.IDLE,
    /** Where the interpreter is: the state and the index of the step about to run (PAUSED) or running. */
    val state: String? = null,
    val stepIndex: Int? = null,
    val label: String? = null,
    val rows: List<TranscriptRow> = emptyList(),
    val variables: Map<String, String> = emptyMap(),
    val logs: List<String> = emptyList(),
    val tests: List<Triple<String, Boolean, String?>> = emptyList(),
    val error: String? = null,
    val result: SessionResult? = null,
) {
    val active: Boolean get() = status == RunStatus.RUNNING || status == RunStatus.PAUSED
}

/** A parameter of the selected library protocol with the value the request gives it. */
data class ParamRow(val name: String, val value: String, val type: String, val required: Boolean, val options: List<String>, val description: String, val isSet: Boolean)

/** One editable property of a step in the per-step form. [kind]: text | bool | int | state (a jump target) | choice. */
data class StepField(val key: String, val label: String, val value: String, val kind: String = "text", val choices: List<String> = emptyList())

/**
 * View model of the negotiation designer (FR-NEG-08), free of Swing: edits a [SessionSpec] (states, steps, per-step fields),
 * keeps a YAML text view in sync, applies well-known protocols from the library, and runs the session with a live transcript,
 * captured variables and optional step-through.
 *
 * With `library:` set, the states shown are the library's; editing one copies it into the request first (a request state
 * replaces the library state of the same name), so a library protocol can be adjusted without inlining all of it.
 */
class SessionDesignerModel(initial: SessionSpec = SessionSpec(), private val onChange: (SessionSpec) -> Unit = {}) {
    var spec: SessionSpec = initial
        private set

    /** Replaces the spec without notifying (the draft changed elsewhere). */
    fun load(s: SessionSpec) { spec = s }

    private fun change(f: (SessionSpec) -> SessionSpec) { val n = f(spec); if (n != spec) { spec = n; onChange(n) } }

    // ---- library ---------------------------------------------------------------------------------------------------------

    val library: ProtocolDefinition? get() = spec.library?.let { ProtocolLibrary.get(it) }

    /** What actually runs: the library definition with this request's settings on top (the spec itself without `library`). */
    fun effective(): SessionSpec = runCatching { ProtocolLibrary.resolve(spec) }.getOrDefault(spec)

    fun states(): List<SessionState> = effective().states
    fun isOwn(state: String): Boolean = spec.states.any { it.name == state }

    /** Switches the request to a library protocol by reference; the host is kept, the port becomes the protocol's default (a `{{variable}}` port is kept). */
    fun useLibrary(id: String) {
        val def = ProtocolLibrary.get(id) ?: throw IllegalArgumentException("unknown protocol '$id'")
        change { s ->
            SessionSpec(
                library = def.id, host = s.host, port = if (s.port.contains("{{")) s.port else def.defaultPort.toString(),
                tls = s.tls, with = def.session.params.filter { it.required }.associate { it.name to (s.with[it.name] ?: it.default.orEmpty()) },
            )
        }
    }

    /** Copies the whole library definition into the request so every state and step is editable ("New from well-known protocol"). */
    fun inlineLibrary() { if (spec.library != null) change { ProtocolLibrary.resolve(it) } }

    fun params(): List<ParamRow> = effective().params.map { p ->
        ParamRow(p.name, spec.with[p.name] ?: p.default.orEmpty(), p.type, p.required, p.options, p.description, spec.with.containsKey(p.name))
    }

    /** Sets a parameter; a value equal to the default (or empty for an optional one) removes the entry from `with`. */
    fun setParam(name: String, value: String) {
        val p = effective().params.firstOrNull { it.name == name }
        change { s -> s.copy(with = if (p != null && !p.required && value == p.default.orEmpty()) s.with - name else s.with + (name to value)) }
    }

    // ---- states ----------------------------------------------------------------------------------------------------------

    /** Makes [name] a state of the request itself (copying the library's) and applies [f] to it. */
    private fun editState(name: String, f: (SessionState) -> SessionState) = change { s ->
        val own = s.states.firstOrNull { it.name == name }
        if (own != null) s.copy(states = s.states.map { if (it.name == name) f(it) else it })
        else { val lib = effective().states.firstOrNull { it.name == name } ?: return@change s; s.copy(states = s.states + f(lib)) }
    }

    fun addState(name: String? = null): String {
        val taken = states().map { it.name }.toSet()
        val n = name?.trim()?.takeIf { it.isNotEmpty() && it !in taken } ?: generateSequence(1) { it + 1 }.map { "state-$it" }.first { it !in taken }
        change { it.copy(states = it.states + SessionState(n)) }
        return n
    }

    /** Removes a state of the request (for a library state: removes the request's override, the library's returns). */
    fun removeState(name: String) = change { it.copy(states = it.states.filterNot { st -> st.name == name }, start = it.start.takeIf { st -> st != name }) }

    /** Renames a state and every jump to it. Returns false when the name is empty or taken. */
    fun renameState(old: String, new: String): Boolean {
        val n = new.trim()
        if (n.isEmpty() || n == old || states().any { it.name == n }) return false
        if (!isOwn(old)) editState(old) { it }
        fun j(t: String?) = if (t == old) n else t
        change { s ->
            s.copy(start = j(s.start), states = s.states.map { st ->
                st.copy(name = if (st.name == old) n else st.name, steps = st.steps.map { x ->
                    x.copy(goto = j(x.goto), otherwise = j(x.otherwise), onTimeout = j(x.onTimeout), cases = x.cases.map { c -> c.copy(goto = j(c.goto) ?: c.goto) })
                })
            })
        }
        return true
    }

    fun moveState(name: String, delta: Int) = change { s ->
        val i = s.states.indexOfFirst { it.name == name }; val j = i + delta
        if (i < 0 || j !in s.states.indices) s else s.copy(states = s.states.toMutableList().apply { add(j, removeAt(i)) })
    }

    // ---- steps -----------------------------------------------------------------------------------------------------------

    fun steps(state: String): List<SessionStep> = states().firstOrNull { it.name == state }?.steps.orEmpty()

    /** Adds a step with sensible starting values; returns its index. */
    fun addStep(state: String, op: String, at: Int? = null): Int {
        val step = when (op) {
            "send" -> SessionStep(op = op, payload = "")
            "expect" -> SessionStep(op = op, regex = "")
            "branch" -> SessionStep(op = op, cases = listOf(SessionCase(`when` = "", goto = state)))
            "set", "compute", "incr" -> SessionStep(op = op, `var` = "name", value = if (op == "incr") "1" else "")
            "assert" -> SessionStep(op = op, `when` = "")
            "wait", "delay" -> SessionStep(op = op, ms = 100)
            "truncate" -> SessionStep(op = op, payload = "", value = "")
            "garbage" -> SessionStep(op = op, value = "16")
            "slow-write" -> SessionStep(op = op, payload = "", value = "10")
            "goto" -> SessionStep(op = op, goto = state)
            "fail", "log" -> SessionStep(op = op, message = "")
            else -> SessionStep(op = op)
        }
        var index = 0
        editState(state) { st -> index = (at ?: st.steps.size).coerceIn(0, st.steps.size); st.copy(steps = st.steps.toMutableList().apply { add(index, step) }) }
        return index
    }

    fun removeStep(state: String, index: Int) = editState(state) { st -> if (index in st.steps.indices) st.copy(steps = st.steps.filterIndexed { i, _ -> i != index }) else st }

    /** Moves a step up (-1) or down (+1); returns its new index. */
    fun moveStep(state: String, index: Int, delta: Int): Int {
        var at = index
        editState(state) { st ->
            val j = index + delta
            if (index !in st.steps.indices || j !in st.steps.indices) st else { at = j; st.copy(steps = st.steps.toMutableList().apply { add(j, removeAt(index)) }) }
        }
        return at
    }

    fun updateStep(state: String, index: Int, f: (SessionStep) -> SessionStep) = editState(state) { st ->
        if (index in st.steps.indices) st.copy(steps = st.steps.mapIndexed { i, s -> if (i == index) f(s) else s }) else st
    }

    /** The properties the per-step form shows for a step, in order (only the ones its op uses). */
    fun fields(step: SessionStep): List<StepField> {
        val s = step
        fun t(key: String, label: String, v: String?) = StepField(key, label, v.orEmpty())
        fun b(key: String, label: String, v: Boolean) = StepField(key, label, v.toString(), "bool")
        fun jump(key: String, label: String, v: String?) = StepField(key, label, v.orEmpty(), "state")
        val name = t("name", "Name", s.name)
        val matchers = listOf(t("regex", "Regex", s.regex), t("contains", "Contains", s.contains), t("equals", "Equals", s.equals), t("startsWith", "Starts with", s.startsWith), t("hex", "Hex pattern (?? = any)", s.hex), t("offset", "Hex pattern offset", s.offset))
        val channel = t("channel", "Channel", s.channel)
        val then = jump("goto", "Then go to", s.goto)
        return when (s.op.lowercase()) {
            "send" -> listOf(name, t("payload", "Payload", s.payload), StepField("encoding", "Encoding", s.encoding, "choice", ENCODINGS), b("sensitive", "Hide in transcript", s.sensitive), channel, then)
            "expect" -> listOf(name) + matchers + listOf(
                t("skip", "Skip frames matching", s.skip), t("collect", "Collect frames into", s.collect), t("framing", "Framing", s.framing),
                StepField("timeoutMs", "Timeout (ms)", s.timeoutMs?.toString().orEmpty(), "int"), StepField("retransmit", "Retransmits (UDP)", s.retransmit.toString(), "int"),
                b("closeOk", "Peer close counts as a match", s.closeOk), jump("otherwise", "No match: go to", s.otherwise), jump("onTimeout", "Timeout: go to", s.onTimeout), channel, then,
            )
            "match" -> listOf(name, t("value", "Value", s.value), StepField("encoding", "Value is", s.encoding, "choice", listOf("text", "hex"))) + matchers + listOf(jump("otherwise", "No match: go to", s.otherwise), then)
            "branch" -> listOf(name, jump("otherwise", "Otherwise go to", s.otherwise))
            "goto" -> listOf(jump("goto", "Go to", s.goto))
            "set" -> listOf(t("var", "Variable", s.`var`), t("value", "Value", s.value), then)
            "compute" -> listOf(t("var", "Variable", s.`var`), t("value", "Template", s.value), StepField("as", "Store as", s.`as` ?: "hex", "choice", listOf("hex", "text", "base64", "uint", "int")), then)
            "incr" -> listOf(t("var", "Variable", s.`var`), t("value", "Add (integer expression)", s.value), then)
            "assert" -> listOf(name, t("when", "Condition", s.`when`), b("required", "Fail the session when false", s.required), t("message", "Message", s.message))
            "upgrade-tls", "starttls" -> listOf(t("value", "Server name (default: host)", s.value), channel, then)
            "open" -> listOf(t("channel", "Channel name", s.channel), t("host", "Host (default: session host)", s.host), t("port", "Port", s.port), StepField("transport", "Transport", s.transport ?: "tcp", "choice", listOf("tcp", "tls", "udp")), then)
            "wait", "delay" -> listOf(StepField("ms", "Milliseconds", s.ms?.toString().orEmpty(), "int"), then)
            "drop" -> listOf(channel)
            "truncate" -> listOf(name, t("payload", "Payload", s.payload), StepField("encoding", "Encoding", s.encoding, "choice", ENCODINGS), t("value", "Bytes to send before closing (default half)", s.value), channel)
            "garbage" -> listOf(name, t("payload", "Bytes (empty: random)", s.payload), StepField("encoding", "Encoding", s.encoding, "choice", ENCODINGS), t("value", "Random byte count", s.value), channel, then)
            "slow-write" -> listOf(name, t("payload", "Payload", s.payload), StepField("encoding", "Encoding", s.encoding, "choice", ENCODINGS), t("value", "Bytes per second", s.value), channel, then)
            "log", "fail" -> listOf(t("message", "Message", s.message))
            "tls-info", "close", "shutdown-output" -> listOf(channel, then)
            else -> emptyList()
        }
    }

    /** Sets one property by its [StepField.key]; empty text clears optional ones. */
    fun setField(state: String, index: Int, key: String, value: String) = updateStep(state, index) { s ->
        val v = value.ifEmpty { null }
        when (key) {
            "name" -> s.copy(name = v); "payload" -> s.copy(payload = value); "encoding" -> s.copy(encoding = value.ifBlank { "text" })
            "sensitive" -> s.copy(sensitive = value == "true"); "regex" -> s.copy(regex = v); "contains" -> s.copy(contains = v); "equals" -> s.copy(equals = v)
            "startsWith" -> s.copy(startsWith = v); "hex" -> s.copy(hex = v); "offset" -> s.copy(offset = v); "skip" -> s.copy(skip = v); "collect" -> s.copy(collect = v)
            "framing" -> s.copy(framing = v); "timeoutMs" -> s.copy(timeoutMs = value.trim().toLongOrNull()); "retransmit" -> s.copy(retransmit = value.trim().toIntOrNull() ?: 0)
            "closeOk" -> s.copy(closeOk = value == "true"); "otherwise" -> s.copy(otherwise = v); "onTimeout" -> s.copy(onTimeout = v); "goto" -> s.copy(goto = v)
            "var" -> s.copy(`var` = v); "value" -> s.copy(value = if (s.op == "upgrade-tls") v else value); "as" -> s.copy(`as` = v); "when" -> s.copy(`when` = v)
            "required" -> s.copy(required = value == "true"); "message" -> s.copy(message = v); "ms" -> s.copy(ms = value.trim().toLongOrNull())
            "channel" -> s.copy(channel = v); "host" -> s.copy(host = v); "port" -> s.copy(port = v); "transport" -> s.copy(transport = v)
            else -> s
        }
    }

    @Serializable private data class Details(val captures: List<SessionCapture> = emptyList(), val cases: List<SessionCase> = emptyList())

    /** The list-valued parts of a step (captures of expect/match, cases of branch) as a small YAML document for the form's text box. */
    fun detailsYaml(step: SessionStep): String = when (step.op.lowercase()) {
        "expect", "match" -> if (step.captures.isEmpty()) "captures: []\n" else LhYaml.encode(Details.serializer(), Details(captures = step.captures))
        "branch" -> if (step.cases.isEmpty()) "cases: []\n" else LhYaml.encode(Details.serializer(), Details(cases = step.cases))
        else -> ""
    }

    /** Applies edited details; returns an error message and changes nothing when the text is not valid. */
    fun setDetailsYaml(state: String, index: Int, text: String): String? {
        val d = try { if (text.isBlank()) Details() else LhYaml.decode(Details.serializer(), text) } catch (e: Exception) { return oneLine(e) }
        updateStep(state, index) { s -> if (s.op.equals("branch", true)) s.copy(cases = d.cases) else s.copy(captures = d.captures) }
        return null
    }

    // ---- state graph -----------------------------------------------------------------------------------------------------

    fun graph(): StateGraphModel = effective().let { StateGraphModel.build(it.states, it.start) }

    /** States the run has entered so far, in order of first entry (drives the graph's visited tint). */
    fun visitedStates(): Set<String> = _run.value.logs.mapNotNull { l -> l.removePrefix("[info] state ").takeIf { l.startsWith("[info] state ") } }.toCollection(LinkedHashSet())

    // ---- record to session -----------------------------------------------------------------------------------------------

    /** Starts a relay on 127.0.0.1:[listenPort] (0 = a free port) to [targetHost]:[targetPort] that records the first connection. */
    fun startRecording(targetHost: String, targetPort: Int, listenPort: Int = 0, onChunk: ((lh.session.RecordedChunk) -> Unit)? = null): lh.session.SessionRecorder =
        lh.session.SessionRecorder(targetHost, targetPort, "127.0.0.1", listenPort, maxConnections = Int.MAX_VALUE, onChunk = onChunk)

    /**
     * Replaces the states of the request by the recording (the host, port, TLS options and parameters stay); returns a message
     * and changes nothing when there is nothing to use.
     */
    fun applyRecording(recorder: lh.session.SessionRecorder): String? {
        recorder.error?.let { return it }
        if (recorder.recorded.isEmpty()) return if (recorder.tlsDetected) "The connection used TLS, which the relay passes through unparsed: nothing could be recorded. Record against a plain-text port." else "Nothing was recorded: no client connected, or it exchanged no data."
        val rec = recorder.toSpec(spec.host, spec.port.toIntOrNull() ?: 0)
        change { s -> s.copy(library = null, with = emptyMap(), framing = rec.framing, start = null, states = rec.states, params = emptyList()) }
        return null
    }

    // ---- mock export -----------------------------------------------------------------------------------------------------

    /** The session as a `*.mock.yaml` (server role, listening on [host]:[port]) that the Mocks view and `lh mock run` serve. */
    fun mockYaml(name: String, host: String = "127.0.0.1", port: Int = 0): String {
        val e = effective().copy(role = "server", host = host, port = port.toString())
        return LhYaml.encode(lh.mock.MockDef.serializer(), lh.mock.MockDef(name = name.trim().replace(Regex("[\\s/\\\\]+"), "-").ifBlank { "session" }, host = host, port = port, session = e))
    }

    // ---- YAML mode -------------------------------------------------------------------------------------------------------

    fun yaml(): String = LhYaml.encode(SessionSpec.serializer(), spec)

    /** Parses the raw YAML view into the spec; returns an error message (and keeps the spec) when it does not parse. */
    fun applyYaml(text: String): String? {
        val parsed = try { if (text.isBlank()) SessionSpec() else LhYaml.decode(SessionSpec.serializer(), text) } catch (e: Exception) { return oneLine(e) }
        change { parsed }
        return null
    }

    /** Problems a run would hit, found without connecting: unknown jump targets, unknown ops, a missing address or parameter. */
    fun problems(): List<String> {
        val e = try { ProtocolLibrary.resolve(spec) } catch (ex: Exception) { return listOf(oneLine(ex)) }
        val names = e.states.map { it.name }.toSet()
        return buildList {
            val server = e.role.equals("server", true)
            if (e.host.isBlank() && !server) add("Enter the host.")
            if (e.port.isBlank() && !server) add("Enter the port.")
            if (server) add("Server role: this session runs as a mock (Save as mock, then start it in the Mocks view or with `lh mock run`); Run here is for client sessions.")
            if (e.states.isEmpty()) add("Add a state, or pick a well-known protocol.")
            e.start?.let { if (it !in names) add("Start state '$it' does not exist.") }
            for (st in e.states) st.steps.forEachIndexed { i, s ->
                if (s.op.lowercase() !in OPS && s.op != "starttls") add("${st.name} #${i + 1}: unknown op '${s.op}'.")
                for (t in listOfNotNull(s.goto, s.otherwise, s.onTimeout) + s.cases.map { it.goto }) if (!t.contains("\${") && t !in names) add("${st.name} #${i + 1}: jumps to unknown state '$t'.")
            }
            for (p in e.params) if (p.required && spec.with[p.name].isNullOrEmpty() && p.default.isNullOrEmpty()) add("Parameter '${p.name}' is required.")
        }
    }

    // ---- running ---------------------------------------------------------------------------------------------------------

    private val _run = MutableStateFlow(RunView())
    val run: StateFlow<RunView> = _run
    private val gate = Semaphore(0)
    private val cancelled = AtomicBoolean(false)
    @Volatile private var stepping = false
    @Volatile private var thread: Thread? = null

    /**
     * Runs [resolved] (variables already interpolated, library applied) on a background thread. With [stepThrough] the run
     * pauses before every step until [step] or [resume]. A run in progress is cancelled first.
     */
    /** [tls] is the whole effective trust policy of the request (see [SessionInterpreter]). */
    fun start(resolved: SessionSpec, stepThrough: Boolean = false, tls: lh.model.TlsPolicy? = null) {
        cancel(); thread?.join(5_000)
        cancelled.set(false); gate.drainPermits(); stepping = stepThrough
        _run.value = RunView(status = RunStatus.RUNNING)
        val listener = object : SessionListener {
            override fun onStep(state: String, index: Int, step: SessionStep, label: String) {
                _run.update { it.copy(state = state, stepIndex = index, label = label, status = if (stepping) RunStatus.PAUSED else RunStatus.RUNNING) }
                if (stepping) { gate.acquireUninterruptibly(); _run.update { if (it.status == RunStatus.PAUSED) it.copy(status = RunStatus.RUNNING) else it } }
            }
            override fun onMessage(direction: Direction, shown: ByteArray, atMs: Long, state: String, label: String, channel: String) {
                _run.update { it.copy(rows = it.rows + TranscriptRow(direction, atMs, state, label, channel, shown)) }
            }
            override fun onLog(level: String, text: String) { _run.update { it.copy(logs = it.logs + "[$level] $text") } }
            override fun onTest(name: String, passed: Boolean, message: String?) { _run.update { it.copy(tests = it.tests + Triple(name, passed, message)) } }
            override fun onVariable(name: String, value: String) { _run.update { it.copy(variables = it.variables + (name to value)) } }
            override fun cancelled(): Boolean = cancelled.get()
        }
        thread = Thread({
            val r = SessionInterpreter(resolved, listener, policy = tls).run()
            _run.update {
                it.copy(
                    status = when { r.cancelled -> RunStatus.CANCELLED; r.ok && it.tests.all { t -> t.second } -> RunStatus.PASSED; else -> RunStatus.FAILED },
                    error = if (r.cancelled) null else r.error ?: it.tests.firstOrNull { t -> !t.second }?.let { t -> "assertion failed: ${t.first}" },
                    variables = r.variables, result = r,
                )
            }
        }, "lh-session-designer").apply { isDaemon = true; start() }
    }

    /** Shows a failure that happened before the session could start (unresolved request, invalid definition). */
    fun failBeforeStart(message: String) { _run.value = RunView(status = RunStatus.FAILED, error = message) }

    /** Runs the step the session is paused at, then pauses again. */
    fun step() { if (_run.value.status == RunStatus.PAUSED) gate.release() }

    /** Leaves step-through: the session runs to its end. */
    fun resume() { stepping = false; gate.release() }

    fun cancel() { cancelled.set(true); stepping = false; gate.release() }

    /** Waits for the background run to finish (tests). */
    fun join(timeoutMs: Long = 15_000) { thread?.join(timeoutMs) }

    fun clearRun() { if (!_run.value.active) _run.value = RunView() }

    companion object {
        val OPS = listOf("send", "expect", "match", "branch", "goto", "set", "compute", "incr", "assert", "upgrade-tls", "tls-info", "open", "wait", "delay", "drop", "truncate", "garbage", "slow-write", "log", "shutdown-output", "close", "fail", "end")
        val ENCODINGS = listOf("text", "template", "hex", "base64")
        val FRAMINGS = listOf("none", "line", "delimiter:\\r\\n", "fixed:4", "length:0,2,be,0", "tlv:1,1", "ber", "all")

        private fun oneLine(e: Throwable): String = (e.message ?: e.toString()).lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ").take(300)

        /** One-line description of a step for the step table. */
        fun summary(s: SessionStep): String {
            fun q(v: String?) = v.orEmpty().replace("\r", "\\r").replace("\n", "\\n").take(90)
            val then = s.goto?.takeIf { s.op != "goto" }?.let { "  → $it" }.orEmpty()
            return when (s.op.lowercase()) {
                "send" -> (if (s.encoding == "text") "" else "[${s.encoding}] ") + q(s.payload) + then
                "expect", "match" -> (listOfNotNull(
                    s.regex?.let { "/${q(it)}/" }, s.contains?.let { "contains ${q(it)}" }, s.equals?.let { "= ${q(it)}" }, s.startsWith?.let { "starts with ${q(it)}" },
                    s.hex?.let { "hex ${q(it)}" + (s.offset?.let { o -> " @$o" } ?: "") },
                ).joinToString(" and ").ifEmpty { if (s.op == "match") q(s.value) else "any frame" }) +
                    (if (s.captures.isEmpty()) "" else "  ⇒ " + s.captures.joinToString(", ") { it.`var` }) + (s.otherwise?.let { "  else → $it" } ?: "") + then
                "branch" -> s.cases.joinToString("; ") { "${q(it.`when` ?: "else")} → ${it.goto}" } + (s.otherwise?.let { "; else → $it" } ?: "")
                "goto" -> "→ ${s.goto.orEmpty()}"
                "set", "compute" -> "${s.`var`.orEmpty()} = ${q(s.value)}$then"
                "incr" -> "${s.`var`.orEmpty()} += ${q(s.value ?: "1")}$then"
                "assert" -> q(s.`when`) + if (s.required) "  (required)" else ""
                "wait", "delay" -> "${s.ms ?: 0} ms$then"
                "drop" -> "reset the connection"
                "truncate" -> "send ${s.value?.ifBlank { null } ?: "half of"} byte(s) of ${q(s.payload)}, then close"
                "garbage" -> if (s.payload.isNullOrEmpty()) "${s.value ?: "16"} random bytes$then" else "[${s.encoding}] ${q(s.payload)}$then"
                "slow-write" -> "${s.value ?: "10"} B/s: ${q(s.payload)}$then"
                "open" -> "${s.channel.orEmpty()} → ${s.host ?: "host"}:${s.port.orEmpty()}$then"
                "log", "fail" -> q(s.message)
                else -> (s.channel ?: s.value.orEmpty()) + then
            }
        }
    }
}
