package lh.session

import kotlinx.serialization.Serializable
import lh.model.LhYaml
import lh.model.Request
import lh.model.SessionSpec

/**
 * A well-known protocol shipped as a session definition (FR-STD): `resources/protocols/<id>.yaml`.
 * [status]: `full` (the listed commands work end to end), `handshake` (connection setup / probe only), `example`.
 */
@Serializable
data class ProtocolDefinition(
    val id: String,
    val name: String,
    val rfc: String = "",
    val defaultPort: Int = 0,
    val status: String = "full",
    val summary: String = "",
    /** What is and is not covered, honestly. */
    val coverage: String = "",
    val session: SessionSpec,
)

object ProtocolLibrary {
    private val all: List<ProtocolDefinition> by lazy {
        val index = resource("protocols/index.txt") ?: error("protocol library index is missing")
        index.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.map { id ->
            val text = resource("protocols/$id.yaml") ?: error("protocol library: protocols/$id.yaml is missing")
            try { LhYaml.decode(ProtocolDefinition.serializer(), text) } catch (e: Exception) { throw IllegalStateException("protocol library: protocols/$id.yaml: ${e.message}", e) }
                .also { check(it.id == id) { "protocols/$id.yaml declares id '${it.id}'" } }
        }.toList()
    }

    private fun resource(path: String): String? =
        ProtocolLibrary::class.java.classLoader.getResourceAsStream(path)?.use { String(it.readAllBytes(), Charsets.UTF_8) }

    fun list(): List<ProtocolDefinition> = all
    fun get(id: String): ProtocolDefinition? = all.firstOrNull { it.id.equals(id.trim(), true) }

    /**
     * The spec the interpreter runs: for `library: <id>` the bundled definition with the caller's host, port, transport, TLS
     * options, timeouts and parameters on top; states the caller defines replace library states of the same name or are added.
     * A spec without `library` is returned as is.
     */
    fun resolve(spec: SessionSpec): SessionSpec {
        val id = spec.library?.trim()?.takeIf { it.isNotEmpty() } ?: return spec
        val def = get(id) ?: throw SessionException("session: unknown library protocol '$id' (see `lh net protocols`)")
        val base = def.session
        val own = spec.states.map { it.name }.toSet()
        return base.copy(
            library = null,
            with = base.with + spec.with,
            transport = spec.transport.ifBlank { base.transport },
            host = spec.host.ifBlank { base.host },
            port = spec.port.ifBlank { base.port.ifBlank { def.defaultPort.toString() } },
            tls = spec.tls,
            connectTimeoutMs = spec.connectTimeoutMs ?: base.connectTimeoutMs,
            timeoutMs = spec.timeoutMs ?: base.timeoutMs,
            stepTimeoutMs = spec.stepTimeoutMs ?: base.stepTimeoutMs,
            framing = spec.framing ?: base.framing,
            params = base.params + spec.params.filter { p -> base.params.none { it.name == p.name } },
            vars = base.vars + spec.vars,
            start = spec.start ?: base.start,
            states = base.states.map { s -> spec.states.firstOrNull { it.name == s.name } ?: s } + spec.states.filter { s -> base.states.none { it.name == s.name } },
            export = (base.export + spec.export).distinct(),
            maxSteps = minOf(spec.maxSteps, base.maxSteps).takeIf { spec.maxSteps != SessionSpec().maxSteps } ?: base.maxSteps,
            localHost = spec.localHost ?: base.localHost,
            proxy = spec.proxy ?: base.proxy,
            role = if (spec.role.equals("client", true)) base.role else spec.role,
        ).also { r -> check(own.all { n -> r.states.any { it.name == n } }) }
    }

    /**
     * A request scaffold for `lh net new`: by reference (`library: <id>` plus the parameters, short) or, with [inline], the
     * whole definition copied into the request so every state and step can be edited.
     */
    fun scaffold(id: String, name: String? = null, host: String = "127.0.0.1", inline: Boolean = false): Request {
        val def = get(id) ?: throw SessionException("unknown library protocol '$id' (see `lh net protocols`)")
        val with = def.session.params.filter { it.required || it.default != null }.associate { it.name to (it.default ?: "") }
        val session = if (inline) def.session.copy(host = host, port = def.session.port.ifBlank { def.defaultPort.toString() }, with = with)
        else SessionSpec(library = def.id, host = host, port = def.defaultPort.toString(), with = with)
        return Request(name = name ?: def.name, protocol = "session", session = session, docs = listOf(def.summary, def.coverage, def.rfc).filter { it.isNotBlank() }.joinToString("\n").ifBlank { null })
    }
}
