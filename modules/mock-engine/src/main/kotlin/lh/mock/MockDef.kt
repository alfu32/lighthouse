package lh.mock

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Current version of the `*.mock.yaml` format. */
const val MOCK_FORMAT = 1

/**
 * A mock server definition (`*.mock.yaml`, FR-MOCK-01).
 *
 * ```yaml
 * format: 1
 * name: orders-api
 * port: 8089            # 0 = pick a free port
 * routes:
 *   - match: { method: GET, path: /orders/{id} }
 *     response: { status: 200, body: '{"id": "{{request.path.id}}"}' }
 * ```
 */
@Serializable
data class MockDef(
    val format: Int = MOCK_FORMAT,
    val name: String,
    /** Bind address. Loopback by default; `0.0.0.0` exposes the mock to the network (callers should warn). */
    val host: String = "127.0.0.1",
    val port: Int = 0,
    /** Initial per-mock key/value state, readable as `{{state.key}}` and `ctx.state.get(key)`. */
    val state: Map<String, String> = emptyMap(),
    val routes: List<RouteDef> = emptyList(),
    /** Answer for requests that match no route (default: 404 JSON). */
    val fallback: ResponseDef? = null,
    /** HTTPS listener (FR-MOCK-07). Absent = plain HTTP. `tls: {}` = HTTPS with a generated self-signed certificate. */
    val tls: MockTlsDef? = null,
    /**
     * A TCP/UDP negotiation session in the server role (`role: server`) served instead of HTTP routes: the same state machine as
     * the client role, run against every client that connects. [host] and [port] are the listen address. See docs/negotiation.md.
     */
    val session: lh.model.SessionSpec? = null,
)

/**
 * ```yaml
 * tls: {}                                   # generated self-signed certificate (localhost, 127.0.0.1, ::1, the bind host)
 * tls: { cert: certs/server.pem, key: certs/server.key }   # PEM chain + unencrypted PKCS#8 key, relative to the mock file
 * ```
 */
@Serializable
data class MockTlsDef(
    val enabled: Boolean = true,
    /** PEM certificate (leaf first, then intermediates), relative to the mock file. */
    val cert: String? = null,
    /** Unencrypted PKCS#8 private key (`BEGIN PRIVATE KEY`), relative to the mock file. */
    val key: String? = null,
    /** Extra DNS names / IP literals for the generated certificate. */
    val hosts: List<String> = emptyList(),
)

@Serializable
data class RouteDef(
    val name: String? = null,
    /** Higher wins; ties keep file order. */
    val priority: Int = 0,
    val match: MatchDef = MatchDef(),
    /** Single response. Mutually exclusive with [responses] and [handler]/[handlerFile]. */
    val response: ResponseDef? = null,
    /** Ordered responses, one per hit (see [sequence]). */
    val responses: List<ResponseDef> = emptyList(),
    val sequence: SequenceMode = SequenceMode.LAST,
    /** JS function expression `(req, ctx) => ({ status, headers, body })` (FR-MOCK-04). */
    val handler: String? = null,
    /** Path (relative to the mock file) of a JS file containing the handler function expression. */
    val handlerFile: String? = null,
    /** Scenario state machine participation (WireMock style). */
    val scenario: ScenarioDef? = null,
    /** State keys to set when this route is hit; values are templates. */
    val set: Map<String, String> = emptyMap(),
)

@Serializable
enum class SequenceMode {
    /** Walk [RouteDef.responses] once, then repeat the last one. */
    @SerialName("last") LAST,
    /** Wrap around after the last response. */
    @SerialName("cycle") CYCLE,
}

/**
 * Request conditions. Value syntax for [query], [headers] and JSON paths:
 * `value` exact, `re:<regex>` full-match regex, `*` present, `!` absent.
 */
@Serializable
data class MatchDef(
    /** `GET`, `GET|POST`, or `*` (default). */
    val method: String = "*",
    /** Pattern: `/users/{id}`, `{rest*}` (rest of path), `*` (one segment), `**` (anything). */
    val path: String = "/**",
    val query: Map<String, String> = emptyMap(),
    val headers: Map<String, String> = emptyMap(),
    val body: BodyMatchDef? = null,
)

@Serializable
data class BodyMatchDef(
    @SerialName("equals") val equalTo: String? = null,
    val contains: String? = null,
    /** Regex searched (not anchored) in the body text. */
    val regex: String? = null,
    /** JSONPath (subset) → value matcher; all entries must hold. */
    val json: Map<String, String> = emptyMap(),
)

@Serializable
data class ResponseDef(
    val status: Int = 200,
    val headers: Map<String, String> = emptyMap(),
    /** Body template, see [Templates]. */
    val body: String? = null,
    /** Body file relative to the mock file, read on every request (edits are live). */
    val bodyFile: String? = null,
    /** Render `{{...}}` templates in the body (default true). */
    val template: Boolean = true,
    val delayMs: Long = 0,
    /** If set, delay is uniformly random in `[delayMs, delayMaxMs]`. */
    val delayMaxMs: Long? = null,
    val fault: FaultKind? = null,
    /** For [FaultKind.TIMEOUT]: how long the connection is held open silently. */
    val faultTimeoutMs: Long = 60_000,
)

@Serializable
enum class FaultKind {
    /** TCP RST (abortive close). */
    @SerialName("reset") RESET,
    /** Graceful close without sending a single byte. */
    @SerialName("empty") EMPTY,
    /** Accept the request, never answer (until client gives up or [ResponseDef.faultTimeoutMs]). */
    @SerialName("timeout") TIMEOUT,
    /** Garbage that is not valid HTTP. */
    @SerialName("malformed") MALFORMED,
}

@Serializable
data class ScenarioDef(
    val name: String,
    /** Route only matches while the scenario is in this state ("Started" initially). */
    val requiredState: String = "Started",
    /** State the scenario moves to when the route is hit. */
    val newState: String? = null,
)
