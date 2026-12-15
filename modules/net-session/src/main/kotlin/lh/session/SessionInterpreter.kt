package lh.session

import lh.exec.Direction
import lh.model.NetSpec
import lh.model.NetTls
import lh.model.SessionCapture
import lh.model.SessionSpec
import lh.model.SessionState
import lh.model.SessionStep
import lh.net.ByteCodec
import lh.net.Connection
import lh.net.Connections
import lh.net.Endian
import lh.net.Escapes
import lh.net.Framer
import lh.net.Framers
import lh.net.Pack
import lh.net.PayloadTemplate
import lh.net.Transcript
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.cert.X509Certificate

/** Observer of a running session. All callbacks come from the thread that runs the session, in order. */
interface SessionListener {
    fun onState(state: String) {}
    /** Called before each step; may block (step-through debugging). */
    fun onStep(state: String, index: Int, step: SessionStep, label: String) {}
    /** One frame received or one payload sent. [shown] is what may be displayed (a placeholder for `sensitive` sends). */
    fun onMessage(direction: Direction, shown: ByteArray, atMs: Long, state: String, label: String, channel: String) {}
    fun onLog(level: String, text: String) {}
    fun onTest(name: String, passed: Boolean, message: String?) {}
    fun onVariable(name: String, value: String) {}
    fun cancelled(): Boolean = false
}

class SessionResult(
    val ok: Boolean,
    /** Failure reason; null when [ok]. */
    val error: String?,
    val cause: Throwable?,
    val cancelled: Boolean,
    val endState: String,
    val steps: Int,
    /** Session variables at the end (secret parameters removed). */
    val variables: Map<String, String>,
    /** Variables named by [SessionSpec.export] (only when [ok]). */
    val exported: Map<String, String>,
    val transcript: Transcript,
    val framesIn: Int,
    val framesOut: Int,
    val bytesIn: Long,
    val bytesOut: Long,
    val dnsMs: Long,
    val connectMs: Long,
    val tlsMs: Long,
    val totalMs: Long,
    val host: String,
    val port: Int,
)

/** A connection that can be torn down with a TCP reset (the `drop` step). */
interface Resettable { fun reset() }

private class Cancelled : RuntimeException("cancelled")
private class Goto(val state: String) : RuntimeException(null, null, false, false)
private class End : RuntimeException(null, null, false, false)

/**
 * Runs a [SessionSpec] (FR-NEG). Blocking; never throws: the outcome is the [SessionResult].
 *
 * [spec] must already be library-resolved ([ProtocolLibrary.resolve]). [open] connects a transport (tests and the server role
 * inject their own); [tlsOverride] forces `verify=false` / extra trusted certificate files from the effective TLS policy.
 */
class SessionInterpreter(
    private val spec: SessionSpec,
    private val listener: SessionListener = object : SessionListener {},
    open: ((NetSpec) -> Connections.Opened)? = null,
    /** Parameters whose values must not appear in results (type `secret`). */
    private val secretNames: Set<String> = spec.params.filter { it.type.equals("secret", true) }.map { it.name }.toSet(),
    /**
     * The whole effective trust policy (app + collection + folders + request, FR-TLS): handshakes of every channel, implicit TLS and
     * `upgrade-tls`, are judged by it, so `useSystemStore: false` and the listed certificates apply as they do for any request.
     * Null: the session's own `tls` options decide.
     */
    private val policy: lh.model.TlsPolicy? = null,
) {
    private val opener: (NetSpec) -> Connections.Opened = open ?: { Connections.open(it, policy) }
    private val vars = SessionVars()
    private val transcript = Transcript()
    private val started = System.nanoTime()
    private val deadline = started + (spec.timeoutMs ?: 30_000) * 1_000_000
    private val channels = LinkedHashMap<String, Chan>()
    private var framesIn = 0; private var framesOut = 0; private var bytesIn = 0L; private var bytesOut = 0L
    private var state = ""; private var label = ""
    private var steps = 0

    private class Chan(val name: String, val conn: Connection, val host: String) {
        var key: String? = null
        var framer: Framer? = null
        val queue = ArrayDeque<ByteArray>()
        val raw = ByteArrayOutputStream()
        var consumed = 0
        var eof = false
        var lastSent: ByteArray? = null
        var lastSentSensitive = false
    }

    private fun nowMs() = (System.nanoTime() - started) / 1_000_000
    private fun setVar(name: String, value: String) { vars[name] = value; listener.onVariable(name, if (name in secretNames) "***" else value) }
    private fun checkCancel() { if (listener.cancelled() || Thread.currentThread().isInterrupted) throw Cancelled() }

    /** Client role: connects to [SessionSpec.host]:[SessionSpec.port] and runs the states. */
    fun run(): SessionResult = execute(null)

    /** Server role (or tests): runs the states over an already established connection. */
    fun runOn(connection: Connection): SessionResult = execute(connection)

    private fun execute(given: Connection?): SessionResult {
        var error: String? = null; var cause: Throwable? = null; var cancelled = false
        var dns = 0L; var connect = 0L; var tls = 0L
        var host = spec.host; var port = 0
        try {
            initVars()
            host = vars.text(spec.host).trim()
            val portText = vars.text(spec.port).trim()
            if (given == null) {
                if (host.isEmpty()) throw SessionException("session: 'host' is required")
                port = portText.toIntOrNull()?.takeIf { it in 1..65535 } ?: throw SessionException("session: 'port' must be 1-65535, got '${portText.ifEmpty { "(empty)" }}'")
            } else port = portText.toIntOrNull() ?: 0
            setVar("host", host); setVar("port", port.toString())
            if (spec.states.isEmpty()) throw SessionException("session: no states defined")
            val dup = spec.states.groupBy { it.name }.filter { it.value.size > 1 }.keys
            if (dup.isNotEmpty()) throw SessionException("session: duplicate state name(s): ${dup.joinToString(", ")}")
            val main = if (given != null) Chan("main", given, host) else {
                val transport = spec.transport.ifBlank { "tcp" }.lowercase()
                listener.onLog("info", "connecting to $host:$port ($transport)")
                val o = opener(NetSpec(
                    transport = transport, host = host, port = port, tls = spec.tls, connectTimeoutMs = spec.connectTimeoutMs ?: 10_000,
                    localHost = spec.localHost, proxy = spec.proxy,
                ))
                dns = o.dnsMs; connect = o.connectMs; tls = o.tlsMs
                Chan("main", o.connection, host)
            }
            channels["main"] = main
            setVar("transport", main.conn.transport)
            setVar("tls.active", (main.conn.tlsSession() != null).toString())
            runStates()
        } catch (e: Cancelled) { cancelled = true; error = "cancelled"
        } catch (e: End) { // normal end
        } catch (e: SessionException) { error = e.message; cause = e.cause ?: e
        } catch (e: Exception) { error = where() + (e.message ?: e::class.simpleName ?: "error"); cause = e
        } finally {
            channels.values.forEach { runCatching { it.conn.close() } }
        }
        val all = vars.snapshot().filterKeys { it !in secretNames }
        return SessionResult(
            ok = error == null, error = error, cause = cause, cancelled = cancelled, endState = state, steps = steps,
            variables = all, exported = if (error == null) spec.export.mapNotNull { n -> vars[n]?.let { n to it } }.toMap() else emptyMap(),
            transcript = transcript, framesIn = framesIn, framesOut = framesOut, bytesIn = bytesIn, bytesOut = bytesOut,
            dnsMs = dns, connectMs = connect, tlsMs = tls, totalMs = nowMs(), host = host, port = port,
        )
    }

    private fun where() = if (state.isEmpty()) "" else "state '$state'${if (label.isEmpty()) "" else ", step '$label'"}: "
    private fun fail(msg: String, cause: Throwable? = null): Nothing = throw SessionException(where() + msg, cause)

    private fun initVars() {
        for (p in spec.params) p.default?.let { vars[p.name] = it }
        for ((k, v) in spec.with) {
            if (spec.params.isNotEmpty() && spec.params.none { it.name == k }) throw SessionException("session: unknown parameter '$k' (known: ${spec.params.joinToString(", ") { it.name }})")
            vars[k] = v
        }
        for (p in spec.params) {
            val v = vars[p.name]
            if (p.required && v.isNullOrEmpty()) throw SessionException("session: parameter '${p.name}' is required${if (p.description.isEmpty()) "" else " (${p.description})"}")
            if (v == null) continue
            when (p.type.lowercase()) {
                "int" -> if (v.isNotEmpty() && v.trim().toLongOrNull() == null) throw SessionException("session: parameter '${p.name}' must be an integer, got '$v'")
                "bool" -> if (v.lowercase() !in setOf("true", "false", "")) throw SessionException("session: parameter '${p.name}' must be true or false, got '$v'")
                "enum" -> if (p.options.isNotEmpty() && v !in p.options) throw SessionException("session: parameter '${p.name}' must be one of ${p.options.joinToString(", ")}, got '$v'")
            }
        }
        for ((k, v) in spec.vars) vars[k] = vars.text(v)
    }

    private fun runStates() {
        val byName = spec.states.associateBy { it.name }
        val visits = HashMap<String, Int>()
        var current: SessionState? = byName[spec.start ?: spec.states.first().name] ?: throw SessionException("session: start state '${spec.start}' does not exist")
        while (current != null) {
            val st = current
            state = st.name; label = ""
            val n = (visits[st.name] ?: 0) + 1
            visits[st.name] = n
            if (n > st.maxVisits) fail("entered more than ${st.maxVisits} times (maxVisits)")
            vars["state"] = st.name
            listener.onState(st.name)
            listener.onLog("info", "state ${st.name}")
            var next: String? = null
            try {
                for ((idx, step) in st.steps.withIndex()) {
                    checkCancel()
                    if (System.nanoTime() > deadline) fail("session timeout after ${spec.timeoutMs ?: 30_000} ms")
                    if (++steps > spec.maxSteps) fail("more than ${spec.maxSteps} steps executed (maxSteps)")
                    label = step.name ?: "${step.op}#${idx + 1}"
                    listener.onStep(st.name, idx, step, label)
                    checkCancel()
                    step(st, step)
                    step.goto?.takeIf { step.op != "goto" }?.let { throw Goto(vars.text(it)) }
                }
            } catch (g: Goto) { next = g.state }
            current = if (next == null) null else byName[next] ?: fail("goto unknown state '$next'")
        }
    }

    private fun chan(step: SessionStep): Chan {
        val name = step.channel?.let { vars.text(it) } ?: "main"
        return channels[name] ?: fail("channel '$name' is not open")
    }

    private fun step(st: SessionState, s: SessionStep) {
        when (s.op.lowercase()) {
            "send" -> send(chan(s), s)
            "expect" -> expect(st, chan(s), s)
            "branch" -> {
                for (c in s.cases) if (c.`when` == null || Condition.eval(c.`when`!!, vars)) throw Goto(vars.text(c.goto))
                s.otherwise?.let { throw Goto(vars.text(it)) }
            }
            "match" -> match(s)
            "goto" -> throw Goto(vars.text(s.goto ?: fail("goto needs 'goto'")))
            "set" -> setVar(s.`var` ?: fail("set needs 'var'"), vars.text(s.value.orEmpty()))
            "compute" -> {
                val bytes = try { PayloadTemplate.render(vars.escaped(s.value ?: fail("compute needs 'value'"))) } catch (e: IllegalArgumentException) { fail("compute: ${e.message}") }
                setVar(s.`var` ?: fail("compute needs 'var'"), convert(bytes, s.`as` ?: "hex"))
            }
            "incr" -> {
                val name = s.`var` ?: fail("incr needs 'var'")
                val cur = vars[name]?.trim().orEmpty().ifEmpty { "0" }.toLongOrNull() ?: fail("incr: '$name' is not an integer")
                setVar(name, (cur + IntExpr.eval(vars.text(s.value ?: "1"))).toString())
            }
            "assert" -> {
                val cond = s.`when` ?: fail("assert needs 'when'")
                val ok = Condition.eval(cond, vars)
                val name = s.name ?: cond
                val msg = if (ok) null else s.message?.let { vars.text(it) } ?: "expected $cond, got ${vars.text(cond)}"
                listener.onTest(name, ok, msg)
                if (!ok && s.required) fail("assertion failed: $msg")
            }
            "upgrade-tls", "starttls" -> {
                val c = chan(s)
                val leftover = c.queue.sumOf { it.size } + (c.framer?.drain()?.size ?: 0)
                if (leftover > 0) fail("upgrade-tls: $leftover unread plaintext byte(s) from the peer are pending (possible STARTTLS injection)")
                c.key = null; c.framer = null; c.queue.clear(); c.raw.reset(); c.consumed = 0
                val name = s.value?.let { vars.text(it) }?.takeIf { it.isNotBlank() } ?: spec.tls.sni ?: c.host
                val t0 = System.nanoTime()
                c.conn.upgradeTls(spec.tls, name, policy)
                if (c.name == "main") setVar("tls.active", "true")
                listener.onLog("info", "TLS established with $name in ${(System.nanoTime() - t0) / 1_000_000} ms${c.conn.tlsSession()?.let { " (${it.protocol}, ${it.cipherSuite})" }.orEmpty()}")
                tlsInfo(c)
            }
            "tls-info" -> if (!tlsInfo(chan(s))) fail("tls-info: the connection is not TLS")
            "open" -> {
                val name = vars.text(s.channel ?: fail("open needs 'channel'"))
                if (name == "main" || channels.containsKey(name)) fail("open: channel '$name' already exists")
                val h = vars.text(s.host ?: spec.host).trim()
                val p = vars.text(s.port ?: fail("open needs 'port'")).trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: fail("open: bad port '${vars.text(s.port!!)}'")
                val tr = (s.transport?.let { vars.text(it) } ?: "tcp").lowercase()
                listener.onLog("info", "opening channel '$name' to $h:$p ($tr)")
                channels[name] = Chan(name, opener(NetSpec(transport = tr, host = h, port = p, tls = spec.tls, connectTimeoutMs = spec.connectTimeoutMs ?: 10_000, localHost = spec.localHost, proxy = spec.proxy)).connection, h)
            }
            "drop" -> {
                val c = chan(s)
                listener.onLog("info", "dropping the connection (reset)")
                (c.conn as? Resettable)?.reset() ?: c.conn.close()
                channels.remove(c.name)
                if (c.name == "main") throw End()
            }
            "truncate" -> {
                val c = chan(s)
                val all = payload(s)
                val n = (s.value?.let { int(it) } ?: (all.size / 2)).coerceIn(0, all.size)
                if (n > 0) write(c, all.copyOf(n), s.sensitive)
                listener.onLog("info", "truncated: sent $n of ${all.size} bytes, closing")
                runCatching { c.conn.close() }
                channels.remove(c.name)
                if (c.name == "main") throw End()
            }
            "garbage" -> {
                val c = chan(s)
                val bytes = if (s.payload != null) payload(s) else java.util.Random(0x5eedL).let { r -> ByteArray(s.value?.let { int(it) } ?: 16).also(r::nextBytes) }
                write(c, bytes, s.sensitive)
            }
            "slow-write" -> {
                val c = chan(s)
                val all = payload(s)
                val bps = (s.value?.let { int(it) } ?: 10).coerceAtLeast(1)
                val chunk = maxOf(1, bps / 20)
                var i = 0
                val t0 = System.nanoTime()
                while (i < all.size) {
                    checkCancel()
                    val n = minOf(chunk, all.size - i)
                    c.conn.write(all, i, n)
                    i += n
                    if (i < all.size) { val due = t0 + i * 1_000_000_000L / bps; val wait = (due - System.nanoTime()) / 1_000_000; if (wait > 0) Thread.sleep(wait) }
                }
                val shown = if (s.sensitive) "<hidden: ${all.size} bytes>".toByteArray() else all
                val at = nowMs()
                transcript.record(Direction.OUT, at, shown, 0, shown.size)
                framesOut++; bytesOut += all.size
                listener.onMessage(Direction.OUT, shown, at, state, label, c.name)
            }
            "wait", "delay" -> {
                val until = System.nanoTime() + (s.ms ?: 0) * 1_000_000
                while (System.nanoTime() < until) { checkCancel(); Thread.sleep(minOf(50, maxOf(1, (until - System.nanoTime()) / 1_000_000))) }
            }
            "log" -> listener.onLog("info", vars.text(s.message ?: s.value.orEmpty()))
            "shutdown-output" -> chan(s).conn.shutdownOutput()
            "close" -> {
                val c = chan(s)
                runCatching { c.conn.close() }
                channels.remove(c.name)
                listener.onLog("info", "channel '${c.name}' closed")
            }
            "fail" -> fail(vars.text(s.message ?: "failed"))
            "end" -> throw End()
            else -> fail("unknown op '${s.op}' (send, expect, match, branch, goto, set, compute, incr, assert, upgrade-tls, tls-info, open, wait, delay, drop, truncate, garbage, slow-write, log, shutdown-output, close, fail, end)")
        }
    }

    // ---- send ----------------------------------------------------------------------------------------------------

    private fun payload(s: SessionStep): ByteArray {
        val p = s.payload ?: fail("send needs 'payload'")
        return try {
            when (s.encoding.lowercase()) {
                "text" -> Escapes.decode(vars.escaped(p))
                "template" -> PayloadTemplate.render(vars.escaped(p))
                "hex" -> ByteCodec.hexToBytes(vars.text(p))
                "base64" -> ByteCodec.base64ToBytes(vars.text(p))
                else -> fail("unknown encoding '${s.encoding}' (text, template, hex, base64)")
            }
        } catch (e: IllegalArgumentException) { fail("payload: ${e.message}") }
    }

    private fun send(c: Chan, s: SessionStep) {
        val bytes = payload(s)
        write(c, bytes, s.sensitive)
        c.lastSent = bytes; c.lastSentSensitive = s.sensitive
    }

    private fun write(c: Chan, bytes: ByteArray, sensitive: Boolean) {
        c.conn.write(bytes)
        val shown = if (sensitive) "<hidden: ${bytes.size} bytes>".toByteArray() else bytes
        val at = nowMs()
        transcript.record(Direction.OUT, at, shown, 0, shown.size)
        framesOut++; bytesOut += bytes.size
        listener.onMessage(Direction.OUT, shown, at, state, label, c.name)
    }

    // ---- receive -------------------------------------------------------------------------------------------------

    private fun framing(c: Chan, key: String) {
        if (c.key == key && c.framer != null) return
        val old = c.framer
        val leftover: ByteArray = when {
            old == null -> ByteArray(0)
            c.queue.isEmpty() -> old.drain()
            c.key.isNullOrBlank() || c.key == "none" -> ByteArrayOutputStream().also { o -> c.queue.forEach(o::write) }.toByteArray()
            else -> {
                // Frames of the old framing are still queued: find where the consumed ones ended by replaying the raw bytes.
                val raw = c.raw.toByteArray()
                val replay = SessionFramers.parse(c.key!!)
                var seen = 0; var i = 0
                while (i < raw.size && seen < c.consumed) { seen += replay.feed(raw, i, 1).size; i++ }
                raw.copyOfRange(i, raw.size)
            }
        }
        c.framer = try { SessionFramers.parse(key) } catch (e: IllegalArgumentException) { fail("framing: ${e.message}") }
        c.key = key; c.queue.clear(); c.raw.reset(); c.consumed = 0
        if (leftover.isNotEmpty()) feed(c, leftover, leftover.size)
    }

    private fun feed(c: Chan, buf: ByteArray, n: Int) {
        val framer = c.framer!!
        val none = c.key.isNullOrBlank() || c.key == "none"
        if (!none) {
            if (c.queue.isEmpty() && c.raw.size() > 1 shl 20) {
                // bound the replay log: everything before the framer's partial tail has been consumed
                val tail = framer.drain(); c.raw.reset(); c.consumed = 0
                if (tail.isNotEmpty()) { c.raw.write(tail); c.queue.addAll(framer.feed(tail, 0, tail.size)) }
            }
            c.raw.write(buf, 0, n)
        }
        c.queue.addAll(framer.feed(buf, 0, n))
        framer.takeWarnings().forEach { listener.onLog("warn", it) }
    }

    private val buf = ByteArray(65536)

    /** Next frame, or [TIMEOUT] / [EOF]. */
    private fun nextFrame(c: Chan, until: Long): ByteArray {
        while (true) {
            c.queue.removeFirstOrNull()?.let { c.consumed++; return it }
            if (c.eof) return EOF
            checkCancel()
            val now = System.nanoTime()
            val limit = minOf(until, deadline)
            if (now >= limit) return TIMEOUT
            val n = try { c.conn.read(buf, maxOf(1, minOf(100, (limit - now) / 1_000_000)).toInt()) } catch (e: java.io.IOException) {
                listener.onLog("warn", "read failed: ${e.message}"); -1
            }
            when {
                n > 0 -> { bytesIn += n; feed(c, buf, n) }
                n < 0 -> {
                    c.eof = true
                    val tail = c.framer!!.drain()
                    if (tail.isNotEmpty()) { c.consumed++; return tail }
                    return EOF
                }
            }
        }
    }

    private fun expect(st: SessionState, c: Chan, s: SessionStep) {
        framing(c, framingKey(s.framing ?: st.framing ?: spec.framing ?: "none"))
        val timeout = s.timeoutMs ?: spec.stepTimeoutMs ?: 5_000
        val regex = s.regex?.let { rx(vars.text(it)) }
        val skip = s.skip?.let { rx(vars.text(it)) }
        val collected = if (s.collect != null) StringBuilder() else null
        var resends = 0
        var until = System.nanoTime() + timeout * 1_000_000
        while (true) {
            var frame = nextFrame(c, until)
            if (frame === TIMEOUT) {
                if (System.nanoTime() >= deadline) fail("session timeout after ${spec.timeoutMs ?: 30_000} ms")
                val last = c.lastSent
                if (resends < s.retransmit && last != null) {
                    resends++
                    listener.onLog("info", "no reply within $timeout ms: retransmit $resends/${s.retransmit}")
                    write(c, last, c.lastSentSensitive)
                    until = System.nanoTime() + timeout * 1_000_000
                    continue
                }
                s.onTimeout?.let { listener.onLog("info", "no reply within $timeout ms"); throw Goto(vars.text(it)) }
                fail("no reply within $timeout ms${if (s.retransmit > 0) " after ${s.retransmit} retransmit(s)" else ""}")
            }
            val closed = frame === EOF
            if (closed) {
                if (!s.closeOk) fail("connection closed by the peer")
                frame = ByteArray(0)
                listener.onLog("info", "connection closed by the peer")
            } else {
                val at = nowMs()
                transcript.record(Direction.IN, at, frame, 0, frame.size)
                framesIn++
                listener.onMessage(Direction.IN, frame, at, state, label, c.name)
            }
            val latin = String(frame, StandardCharsets.ISO_8859_1)
            collected?.let { if (it.isNotEmpty()) it.append('\n'); it.append(text(frame)) }
            if (!closed && skip != null && skip.containsMatchIn(latin)) continue
            s.collect?.let { setVar(it, collected.toString()) }
            val m = regex?.find(latin)
            val ok = closed || ((regex == null || m != null) && literalsMatch(s, frame))
            setVar("last", text(frame))
            setVar("last.hex", ByteCodec.bytesToHex(frame))
            if (!ok) {
                s.otherwise?.let { throw Goto(vars.text(it)) }
                fail("unexpected reply: ${preview(frame)}")
            }
            if (!closed) for (cap in s.captures) capture(cap, frame, latin, m)
            return
        }
    }

    private fun literalsMatch(s: SessionStep, frame: ByteArray): Boolean =
        (s.contains == null || indexOf(frame, lit(s.contains!!)) >= 0)
            && (s.equals == null || frame.contentEquals(lit(s.equals!!)))
            && (s.startsWith == null || startsWith(frame, lit(s.startsWith!!), 0))
            && (s.hex == null || hexMatch(frame, vars.text(s.hex!!), s.offset?.let { int(it) } ?: 0))

    /** `match`: the matchers and captures of `expect`, applied to a value instead of a received frame. */
    private fun match(s: SessionStep) {
        val text = vars.text(s.value ?: fail("match needs 'value'"))
        val frame = if (s.encoding.equals("hex", true)) (try { ByteCodec.hexToBytes(text) } catch (e: Exception) { fail("match: value is not hex") }) else text.toByteArray()
        val latin = String(frame, StandardCharsets.ISO_8859_1)
        val m = s.regex?.let { rx(vars.text(it)).find(latin) }
        if ((s.regex != null && m == null) || !literalsMatch(s, frame)) {
            s.otherwise?.let { throw Goto(vars.text(it)) }
            fail("no match for ${preview(frame)}")
        }
        for (cap in s.captures) capture(cap, frame, latin, m)
    }

    /** Variables in the framing shorthand; `fixed:` takes an integer expression (`fixed:${n}+2`). */
    private fun framingKey(raw: String): String {
        val k = vars.text(raw)
        return if (k.startsWith("fixed:")) "fixed:" + IntExpr.eval(k.substring(6)) else k
    }

    private fun rx(p: String): Regex = try { Regex(p, RegexOption.DOT_MATCHES_ALL) } catch (e: Exception) { fail("bad regex '$p': ${e.message}") }
    private fun lit(s: String): ByteArray = try { Escapes.decode(vars.escaped(s)) } catch (e: IllegalArgumentException) { fail(e.message ?: "bad literal") }
    private fun int(expr: String): Int = IntExpr.eval(vars.text(expr)).let { if (it < 0 || it > Int.MAX_VALUE) fail("offset/length out of range: $it") else it.toInt() }

    private fun capture(cap: SessionCapture, frame: ByteArray, latin: String, m: MatchResult?) {
        fun missing(what: String) { if (cap.required) fail("capture '${cap.`var`}': $what") }
        val bytes: ByteArray? = when {
            cap.group != null -> {
                if (m == null) fail("capture '${cap.`var`}': 'group' needs the step to have a 'regex'")
                val g = try { cap.group!!.toIntOrNull()?.let { m.groups[it] } ?: m.groups[cap.group!!] } catch (e: Exception) { null }
                g?.value?.toByteArray(StandardCharsets.ISO_8859_1)
            }
            cap.regex != null -> rx(vars.text(cap.regex!!)).find(cap.from?.let { f -> String((vars[vars.text(f)] ?: "").toByteArray(), StandardCharsets.ISO_8859_1) } ?: latin)?.let { r -> (r.groups.takeIf { it.size > 1 }?.get(1) ?: r.groups[0])?.value?.toByteArray(StandardCharsets.ISO_8859_1) }
            cap.tlvTag != null -> tlv(frame, cap)
            cap.offset != null || cap.length != null -> {
                val off = cap.offset?.let { int(it) } ?: 0
                val len = cap.length?.let { int(it) } ?: (frame.size - off)
                if (off > frame.size || len < 0 || off + len > frame.size) null else frame.copyOfRange(off, off + len)
            }
            else -> frame
        }
        if (bytes == null) { missing("not found in ${preview(frame)}"); return }
        val default = if (cap.group != null || cap.regex != null) "text" else "hex"
        setVar(cap.`var`, convert(bytes, cap.`as` ?: default))
    }

    private fun tlv(frame: ByteArray, cap: SessionCapture): ByteArray? {
        val want = try { ByteCodec.hexToBytes(vars.text(cap.tlvTag!!)) } catch (e: Exception) { fail("capture '${cap.`var`}': tlvTag must be hex") }
        var i = cap.offset?.let { int(it) } ?: 0
        while (i + cap.tagSize + cap.lengthSize <= frame.size) {
            val len = Pack.readUInt(frame, i + cap.tagSize, cap.lengthSize, Endian.BIG).toInt()
            val v = i + cap.tagSize + cap.lengthSize
            if (len < 0 || v + len > frame.size) return null
            if (startsWith(frame, want, i) && want.size == cap.tagSize) return frame.copyOfRange(v, v + len)
            i = v + len
        }
        return null
    }

    private fun convert(b: ByteArray, mode: String): String = when (mode.lowercase()) {
        "text", "string" -> text(b)
        "hex" -> ByteCodec.bytesToHex(b)
        "base64" -> ByteCodec.bytesToBase64(b)
        "uint", "uint-be", "uintbe" -> if (b.isEmpty() || b.size > 8) fail("as: uint needs 1 to 8 bytes, got ${b.size}") else java.lang.Long.toUnsignedString(Pack.readUInt(b, 0, b.size, Endian.BIG))
        "uint-le", "uintle" -> if (b.isEmpty() || b.size > 8) fail("as: uint-le needs 1 to 8 bytes, got ${b.size}") else java.lang.Long.toUnsignedString(Pack.readUInt(b, 0, b.size, Endian.LITTLE))
        "hexint" -> text(b).trim().let { it.toLongOrNull(16)?.toString() ?: fail("as: hexint: '$it' is not a hexadecimal number") }
        "dns" -> try { DnsText.decode(b) } catch (e: Exception) { fail("as: dns: malformed DNS message (${e.message})") }
        "int" -> text(b).trim().let { it.toLongOrNull()?.toString() ?: fail("as: int: '$it' is not a number") }
        "ipv4" -> if (b.size != 4) fail("as: ipv4 needs 4 bytes") else b.joinToString(".") { (it.toInt() and 0xFF).toString() }
        "ipv6" -> if (b.size != 16) fail("as: ipv6 needs 16 bytes") else InetAddress.getByAddress(b).hostAddress
        "cstring" -> text(b.copyOfRange(0, b.indexOf(0).let { if (it < 0) b.size else it }))
        "len", "length" -> b.size.toString()
        else -> fail("unknown conversion '$mode' (text, hex, base64, uint-be, uint-le, int, hexint, ipv4, ipv6, cstring, len, dns)")
    }

    private fun tlsInfo(c: Chan): Boolean {
        val s = c.conn.tlsSession() ?: return false
        setVar("tls.version", s.protocol)
        setVar("tls.cipher", s.cipherSuite)
        setVar("tls.alpn", c.conn.alpn().orEmpty())
        val chain = runCatching { s.peerCertificates.filterIsInstance<X509Certificate>() }.getOrDefault(emptyList())
        setVar("tls.chain.length", chain.size.toString())
        chain.firstOrNull()?.let { leaf ->
            setVar("tls.peer.subject", leaf.subjectX500Principal.name)
            setVar("tls.peer.issuer", leaf.issuerX500Principal.name)
            setVar("tls.peer.notAfter", leaf.notAfter.toInstant().toString())
            setVar("tls.peer.sha256", ByteCodec.bytesToHex(MessageDigest.getInstance("SHA-256").digest(leaf.encoded)))
            setVar("tls.peer.sans", runCatching { leaf.subjectAlternativeNames?.joinToString(",") { it[1].toString() } }.getOrNull().orEmpty())
        }
        return true
    }

    companion object {
        private val TIMEOUT = ByteArray(0)
        private val EOF = ByteArray(0)

        /** UTF-8 when the bytes are valid UTF-8, Latin-1 otherwise (never lossy). */
        fun text(b: ByteArray): String = try {
            StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(b)).toString()
        } catch (e: CharacterCodingException) { String(b, StandardCharsets.ISO_8859_1) }

        fun preview(b: ByteArray): String {
            val head = if (b.size > 96) b.copyOfRange(0, 96) else b
            val printable = head.all { it in 32..126 || it.toInt() == 9 || it.toInt() == 10 || it.toInt() == 13 }
            val body = if (printable && head.isNotEmpty()) "\"" + String(head, StandardCharsets.US_ASCII).replace("\r", "\\r").replace("\n", "\\n") + "\"" else "hex " + ByteCodec.bytesToHex(head)
            return if (b.size > 96) "$body... (${b.size} bytes)" else if (b.isEmpty()) "(empty)" else body
        }

        internal fun indexOf(h: ByteArray, n: ByteArray): Int {
            if (n.isEmpty()) return 0
            outer@ for (i in 0..h.size - n.size) { for (j in n.indices) if (h[i + j] != n[j]) continue@outer; return i }
            return -1
        }

        internal fun startsWith(h: ByteArray, n: ByteArray, at: Int): Boolean {
            if (at < 0 || at + n.size > h.size) return false
            for (j in n.indices) if (h[at + j] != n[j]) return false
            return true
        }

        /** Hex pattern with `??` wildcards, compared at [offset]. */
        internal fun hexMatch(frame: ByteArray, pattern: String, offset: Int): Boolean {
            val p = pattern.filterNot { it.isWhitespace() || it == ':' }
            if (p.length % 2 != 0) throw SessionException("hex pattern has an odd number of digits: '$pattern'")
            val n = p.length / 2
            if (offset + n > frame.size) return false
            for (i in 0 until n) {
                val d = p.substring(i * 2, i * 2 + 2)
                if (d == "??") continue
                val v = d.toIntOrNull(16) ?: throw SessionException("bad hex pattern '$pattern'")
                if ((frame[offset + i].toInt() and 0xFF) != v) return false
            }
            return true
        }

        /** Older, lossy way of applying a policy (folds verify and certificates into the options; `useSystemStore` is lost). Prefer passing the policy to [SessionInterpreter]. */
        fun withPolicy(tls: NetTls, policy: lh.model.TlsPolicy?): NetTls =
            if (policy == null) tls else tls.copy(verify = tls.verify && policy.verify, caCertPem = (tls.caCertPem + policy.trustedCerts).distinct())
    }
}
