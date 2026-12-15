package lh.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.path
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import lh.model.LhYaml
import lh.model.Request
import lh.session.ProtocolDefinition
import lh.session.ProtocolLibrary
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path

/** `lh net ...` without Clikt: the well-known protocol library of negotiation sessions (FR-STD). Returns exit codes. */
object NetService {
    fun protocols(out: PrintStream, json: Boolean): Int {
        val all = ProtocolLibrary.list()
        if (json) {
            out.println(JsonArray(all.map { d ->
                buildJsonObject {
                    put("id", d.id); put("name", d.name); put("rfc", d.rfc); put("defaultPort", d.defaultPort)
                    put("transport", d.session.transport.ifBlank { "tcp" }); put("status", d.status); put("summary", d.summary); put("coverage", d.coverage)
                    put("parameters", JsonArray(d.session.params.map { p ->
                        buildJsonObject {
                            put("name", p.name); put("type", p.type); put("required", p.required)
                            p.default?.let { put("default", it) }
                            if (p.options.isNotEmpty()) put("options", JsonArray(p.options.map(::JsonPrimitive)))
                            if (p.description.isNotEmpty()) put("description", p.description)
                        }
                    }))
                }
            }).toString())
            return 0
        }
        val idW = all.maxOf { it.id.length }; val nameW = all.maxOf { it.name.length }
        out.println("%-${idW}s  %-${nameW}s  %5s  %-4s  %-9s  %s".format("ID", "NAME", "PORT", "OVER", "STATUS", "SUMMARY"))
        for (d in all) out.println("%-${idW}s  %-${nameW}s  %5d  %-4s  %-9s  %s".format(d.id, d.name, d.defaultPort, d.session.transport.ifBlank { "tcp" }, d.status, d.summary))
        out.println()
        out.println("${all.size} protocols. `lh net show <id>` lists parameters; `lh net new <id> -o request.yaml` creates a request.")
        return 0
    }

    private fun find(id: String): ProtocolDefinition =
        ProtocolLibrary.get(id) ?: throw ConfigError("unknown protocol '$id'. Known: ${ProtocolLibrary.list().joinToString(", ") { it.id }}")

    fun show(out: PrintStream, id: String): Int {
        val d = find(id)
        out.println("${d.name} (${d.id})")
        out.println("  ${d.summary}")
        out.println("  reference: ${d.rfc}")
        out.println("  default:   ${d.session.transport.ifBlank { "tcp" }} port ${d.defaultPort}, status ${d.status}")
        out.println("  coverage:  ${d.coverage}")
        if (d.session.params.isEmpty()) out.println("  parameters: none") else {
            out.println("  parameters (set under `with:`):")
            val w = d.session.params.maxOf { it.name.length }
            for (p in d.session.params) {
                val kind = buildString {
                    append(p.type); if (p.options.isNotEmpty()) append(" ").append(p.options.joinToString("|"))
                    if (p.required) append(", required") else if (p.type != "secret" && !p.default.isNullOrEmpty()) append(", default ").append(p.default)
                }
                out.println("    %-${w}s  %s%s".format(p.name, kind, if (p.description.isEmpty()) "" else "  - ${p.description}"))
            }
        }
        if (d.session.export.isNotEmpty()) out.println("  exports to later requests: ${d.session.export.joinToString(", ") { "{{$it}}" }}")
        out.println("  states: ${d.session.states.joinToString(" ") { it.name }}")
        return 0
    }

    /** Writes a `session` request for [id] to [file] (or prints it when [file] is null). */
    fun new(out: PrintStream, id: String, file: Path?, name: String?, host: String, inline: Boolean, force: Boolean): Int {
        val d = find(id)
        val yaml = LhYaml.encode(Request.serializer(), ProtocolLibrary.scaffold(d.id, name, host, inline))
        if (file == null) { out.print(yaml); return 0 }
        if (Files.exists(file) && !force) throw ConfigError("$file already exists (use --force to overwrite)")
        file.toAbsolutePath().parent?.let(Files::createDirectories)
        Files.writeString(file, yaml)
        out.println("wrote $file (${d.name}${if (inline) ", full definition inlined" else ", library reference"})")
        val missing = d.session.params.filter { it.required }.map { it.name }
        if (missing.isNotEmpty()) out.println("fill in: ${missing.joinToString(", ")}")
        return 0
    }

    /** `host:port` or `[v6]:port`; [what] names the option in errors. */
    fun hostPort(text: String, what: String): Pair<String, Int> {
        val t = text.trim()
        val i = t.lastIndexOf(':')
        val host = (if (i > 0) t.substring(0, i) else "").removePrefix("[").removeSuffix("]")
        val port = if (i > 0) t.substring(i + 1).toIntOrNull() else null
        if (host.isEmpty() || port == null || port !in 0..65535) throw ConfigError("$what must be host:port, got '$text'")
        return host to port
    }

    /**
     * `lh net record`: a plain TCP relay `listen -> to` that records the first connection and writes it as a session request to
     * [output] (printed when null). Ends when [maxConnections] connections have closed or [stop] is released.
     */
    fun record(
        out: PrintStream, err: PrintStream, listen: String, to: String, output: Path?, name: String?, maxConnections: Int, force: Boolean, stop: java.util.concurrent.CountDownLatch,
        started: ((lh.session.SessionRecorder) -> Unit)? = null,
    ): Int {
        val (lHost, lPort) = hostPort(listen, "--listen")
        val (tHost, tPort) = hostPort(to, "--to")
        if (tPort == 0) throw ConfigError("--to needs a port")
        if (output != null && Files.exists(output) && !force) throw ConfigError("$output already exists (use --force to overwrite)")
        val recorder = try { lh.session.SessionRecorder(tHost, tPort, lHost, lPort, maxConnections.coerceAtLeast(1)) } catch (e: java.io.IOException) {
            throw ConfigError("cannot listen on $lHost:$lPort: ${e.message}")
        }
        recorder.use { r ->
            err.println("recording: relaying $lHost:${r.port} -> $tHost:$tPort; point the client at $lHost:${r.port} (Ctrl+C to finish)")
            started?.invoke(r)
            while (!r.await(100) && !stop.await(0, java.util.concurrent.TimeUnit.MILLISECONDS)) Unit
            r.error?.let { throw ConfigError(it) }
            if (r.recorded.isEmpty() && !r.tlsDetected) throw ConfigError("nothing was recorded: no client connected, or it sent and received no data")
            val req = r.toRequest(name ?: "Recorded session $tHost:$tPort", tHost, tPort)
            val yaml = LhYaml.encode(Request.serializer(), req)
            if (r.tlsDetected) err.println("warning: the connection used TLS; the relay passed ${r.encryptedBytes} encrypted byte(s) through and recorded no steps")
            if (r.connections > 1) err.println("note: ${r.connections} connections were relayed; only the first was recorded")
            if (output == null) out.print(yaml) else {
                output.toAbsolutePath().parent?.let(Files::createDirectories)
                Files.writeString(output, yaml)
                out.println("wrote $output (${req.session?.states?.firstOrNull()?.steps?.size ?: 0} steps from ${r.recorded.size} chunk(s))")
            }
        }
        return 0
    }
}

class Net : CliktCommand(name = "net") {
    override fun help(context: Context) = "Negotiation sessions over TCP/TLS/UDP: the well-known protocol library."
    override fun run() = Unit
}

class NetProtocols : CliktCommand(name = "protocols") {
    override fun help(context: Context) = "List the bundled well-known protocols (SMTP, IMAP, DNS, PostgreSQL, ...)."
    private val json by option("--json", help = "Machine readable output, including every parameter.").flag()
    override fun run() { val c = NetService.protocols(System.out, json); if (c != 0) throw ProgramResult(c) }
}

class NetShow : CliktCommand(name = "show") {
    override fun help(context: Context) = "Show one protocol: coverage, parameters, exported variables and states."
    private val protocol by argument(help = "Protocol id from `lh net protocols`.")
    override fun run() { val c = NetService.show(System.out, protocol); if (c != 0) throw ProgramResult(c) }
}

class NetNew : CliktCommand(name = "new") {
    override fun help(context: Context) = "Create a `session` request from a library protocol."
    private val protocol by argument(help = "Protocol id from `lh net protocols`.")
    private val output by option("-o", "--output", help = "Request file to write (inside a collection folder). Prints to stdout when omitted.").path()
    private val name by option("--name", help = "Request name. Default: the protocol name.")
    private val host by option("--host", help = "Server host.").default("127.0.0.1")
    private val inline by option("--inline", help = "Copy the whole definition into the request so states and steps can be edited.").flag()
    private val force by option("--force", help = "Overwrite an existing file.").flag()
    override fun run() { val c = NetService.new(System.out, protocol, output, name, host, inline, force); if (c != 0) throw ProgramResult(c) }
}

/** Runs [block] with a latch released by Ctrl+C / SIGTERM; the hook waits for the `done` latch so the recording is written first. */
private fun <T> untilCtrlC(block: (stop: java.util.concurrent.CountDownLatch, done: java.util.concurrent.CountDownLatch) -> T): T {
    val stop = java.util.concurrent.CountDownLatch(1); val done = java.util.concurrent.CountDownLatch(1)
    val hook = Thread({ stop.countDown(); done.await(5, java.util.concurrent.TimeUnit.SECONDS) }, "lh-net-shutdown")
    Runtime.getRuntime().addShutdownHook(hook)
    try { return block(stop, done) } finally { runCatching { Runtime.getRuntime().removeShutdownHook(hook) } }
}

class NetRecord : CliktCommand(name = "record") {
    override fun help(context: Context) = "Record a conversation: relay a local port to a server (plain TCP; TLS is passed through unparsed) and write the first connection as a session."
    private val listen by option("--listen", help = "Local address to listen on, host:port (port 0 picks a free one).").default("127.0.0.1:0")
    private val to by option("--to", help = "Server to relay to, host:port.").required()
    private val output by option("-o", "--output", help = "Session request file to write. Prints to stdout when omitted.").path()
    private val name by option("--name", help = "Request name. Default: Recorded session host:port.")
    private val maxConnections by option("--max-connections", help = "Stop after this many connections have closed (only the first is recorded).").int().default(1)
    private val force by option("--force", help = "Overwrite an existing file.").flag()
    override fun run() {
        val code = untilCtrlC { stop, done -> try { NetService.record(System.out, System.err, listen, to, output, name, maxConnections, force, stop) } finally { done.countDown() } }
        if (code != 0) throw ProgramResult(code)
    }
}

fun netCommand(): CliktCommand = Net().subcommands(NetProtocols(), NetShow(), NetNew(), NetRecord())
