package lh.mock

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlException
import java.nio.file.Files
import java.nio.file.Path

/** Raised when a mock definition cannot be parsed or is inconsistent; [problems] are user-facing lines. */
class MockConfigException(val problems: List<String>, cause: Throwable? = null) :
    RuntimeException(problems.joinToString("\n"), cause)

object MockLoader {
    fun load(file: Path): MockDef = parse(Files.readString(file), file.toString())

    private val sessionRequest = Regex("(?m)^protocol:\\s*[\"']?session[\"']?\\s*$")
    private val bareSession = Regex("(?m)^role:\\s*[\"']?server[\"']?\\s*$")

    /**
     * A negotiation session as a mock: a request file (`protocol: session`, `session: {role: server, ...}`) or a bare session
     * definition (`role: server`, `states: ...`, named after the file). Null when [text] is an ordinary `*.mock.yaml`.
     */
    private fun sessionMock(text: String, source: String): MockDef? {
        val spec: lh.model.SessionSpec; val name: String
        when {
            sessionRequest.containsMatchIn(text) -> {
                val r = try { lh.model.LhYaml.decode(lh.model.Request.serializer(), text) } catch (e: Exception) { throw MockConfigException(listOf("$source: ${e.message}"), e) }
                spec = r.session ?: throw MockConfigException(listOf("$source: a session request needs a 'session:' block"))
                name = r.name
            }
            bareSession.containsMatchIn(text) && !Regex("(?m)^routes:").containsMatchIn(text) -> {
                spec = try { lh.model.LhYaml.decode(lh.model.SessionSpec.serializer(), text) } catch (e: Exception) { throw MockConfigException(listOf("$source: ${e.message}"), e) }
                name = Path.of(source).fileName?.toString().orEmpty().removeSuffix(".yaml").removeSuffix(".yml").removeSuffix(".session").removeSuffix(".req").ifBlank { "session" }
            }
            else -> return null
        }
        return MockDef(name = name.trim().replace(Regex("[\\s/\\\\]+"), "-").ifBlank { "session" }, host = spec.host.ifBlank { "127.0.0.1" }, port = spec.port.trim().ifEmpty { "0" }.toIntOrNull() ?: -1, session = spec)
    }

    fun parse(text: String, source: String = "<mock>"): MockDef {
        val def = try {
            sessionMock(text, source) ?: Yaml.default.decodeFromString(MockDef.serializer(), text)
        } catch (e: YamlException) {
            throw MockConfigException(listOf("$source:${e.line}:${e.column}: ${e.message}"), e)
        } catch (e: IllegalArgumentException) {
            throw MockConfigException(listOf("$source: ${e.message}"), e)
        }
        val problems = validate(def)
        if (problems.isNotEmpty()) throw MockConfigException(problems.map { "$source: $it" })
        return def
    }

    /** Returns human-readable problems; empty when the definition is usable. */
    fun validate(def: MockDef): List<String> {
        val p = ArrayList<String>()
        if (def.format != MOCK_FORMAT) p += "unsupported format ${def.format} (this build reads format $MOCK_FORMAT)"
        if (def.name.isBlank() || def.name.any { it.isWhitespace() || it == '/' || it == '\\' }) p += "name must be non-blank without whitespace or slashes (got '${def.name}')"
        if (def.port !in 0..65535) p += "port ${def.port} is out of range 0..65535"
        def.session?.let { s ->
            if (!s.role.equals("server", true)) p += "session: a session mock needs 'role: server' (this one is '${s.role}')"
            if (s.states.isEmpty() && s.library.isNullOrBlank()) p += "session: no states defined"
            if (s.transport.isNotBlank() && s.transport.lowercase() !in setOf("tcp", "tls", "udp")) p += "session: transport must be tcp, tls or udp (got '${s.transport}')"
            if (def.routes.isNotEmpty()) p += "session: a mock serves either a session or HTTP routes, not both"
        }
        def.routes.forEachIndexed { i, r ->
            val id = "routes[$i]" + (r.name?.let { " ('$it')" } ?: "")
            val kinds = listOf(r.response != null, r.responses.isNotEmpty(), r.handler != null || r.handlerFile != null).count { it }
            if (kinds == 0) p += "$id: needs one of response, responses or handler/handlerFile"
            if (kinds > 1) p += "$id: response, responses and handler/handlerFile are mutually exclusive"
            if (r.handler != null && r.handlerFile != null) p += "$id: use either handler or handlerFile"
            runCatching { PathPattern.compile(r.match.path) }.onFailure { p += "$id: bad path pattern '${r.match.path}': ${it.message}" }
            if (r.match.method.isBlank()) p += "$id: match.method must not be blank"
            (r.match.query + r.match.headers).forEach { (k, v) -> ValueMatcher.validate(v)?.let { m -> p += "$id: '$k': $m" } }
            r.match.body?.let { b ->
                b.regex?.let { rx -> runCatching { Regex(rx) }.onFailure { p += "$id: body.regex is not a valid regex: ${it.message}" } }
                b.json.forEach { (path, v) ->
                    runCatching { JsonPathLite.parse(path) }.onFailure { p += "$id: body.json path '$path': ${it.message}" }
                    ValueMatcher.validate(v)?.let { m -> p += "$id: body.json '$path': $m" }
                }
            }
            (listOfNotNull(r.response) + r.responses).forEach { rd -> validateResponse(id, rd, p) }
        }
        def.fallback?.let { validateResponse("fallback", it, p) }
        return p
    }

    private fun validateResponse(id: String, rd: ResponseDef, p: MutableList<String>) {
        if (rd.status !in 100..999) p += "$id: status ${rd.status} is invalid"
        if (rd.delayMs < 0) p += "$id: delayMs must be >= 0"
        if (rd.delayMaxMs != null && rd.delayMaxMs < rd.delayMs) p += "$id: delayMaxMs must be >= delayMs"
        if (rd.body != null && rd.bodyFile != null) p += "$id: use either body or bodyFile"
    }
}
