package lh.model

import kotlinx.serialization.Serializable

/**
 * Multistep negotiation session over TCP/TLS/UDP (FR-NEG, protocol id `session`). Owned by the net-session stream; additive changes only.
 *
 * A session is a state machine: the interpreter connects, enters [start] (default: the first state) and runs that state's
 * steps in order. A step may jump to another state (`goto`, `branch`, `otherwise`, `onTimeout`); running off the end of a
 * state ends the session successfully. See docs/negotiation.md for the full reference.
 *
 * Two variable syntaxes meet here: `{{name}}` is a collection/environment variable, resolved by the runner BEFORE the
 * session starts; `${name}` is a session variable (parameter, `set`, capture), resolved by the interpreter at each step.
 * `${name|filter}` applies a filter: hex, unhex, base64, unbase64, len, upper, lower, trim, urlencode, json.
 */
@Serializable
data class SessionSpec(
    /** Run a bundled well-known protocol (`lh net protocols`), e.g. "smtp"; [with] sets its parameters. [states] may then add states or replace library states of the same name. */
    val library: String? = null,
    /** Parameter values (for [library] definitions and for [params] of an inline definition). */
    val with: Map<String, String> = emptyMap(),
    /** "tcp" (default), "tls" (TLS from the first byte) or "udp". Empty: the library definition's transport, else tcp. */
    val transport: String = "",
    val host: String = "",
    /** Port number, or a `${param}` reference (kept as text so library definitions can parameterise it). */
    val port: String = "",
    val tls: NetTls = NetTls(),
    /** Default 10000. */
    val connectTimeoutMs: Long? = null,
    /** Budget for the whole session. Default 30000. */
    val timeoutMs: Long? = null,
    /** Default budget of one `expect`. Default 5000. */
    val stepTimeoutMs: Long? = null,
    /** Default framer for received data (NetSpec shorthand: none | line | delimiter:.. | fixed:n | length:off,size,be|le,adjust | tlv:.. | stxetx; plus `all` = everything until the peer closes, `ber` = one BER/DER element; `fixed:` accepts `${var}` and + - * /). */
    val framing: String? = null,
    /** Typed parameters a caller may set through [with]. */
    val params: List<SessionParam> = emptyList(),
    /** Initial session variables. */
    val vars: Map<String, String> = emptyMap(),
    /** First state; default: the first of [states]. */
    val start: String? = null,
    val states: List<SessionState> = emptyList(),
    /** Session variables copied to the run's runtime scope when the session succeeds (visible to later requests as `{{name}}`). */
    val export: List<String> = emptyList(),
    /** Safety limit on executed steps (loops). */
    val maxSteps: Int = 10_000,
    val localHost: String? = null,
    val proxy: String? = null,
    /**
     * `client` (default): connect to [host]:[port] and run the states. `server`: listen on [host] (bind address, default 127.0.0.1)
     * and [port] (0 = a free one) and run the states, mirrored, against every client that connects (a mock; `lh mock run|start`).
     */
    val role: String = "client",
) : ProtocolSpec

/** [type]: string | int | bool | secret | enum (documentation and validation; values are always text). */
@Serializable
data class SessionParam(
    val name: String,
    val default: String? = null,
    val description: String = "",
    val type: String = "string",
    val required: Boolean = false,
    val options: List<String> = emptyList(),
)

@Serializable
data class SessionState(
    val name: String,
    /** Framer used by `expect` steps of this state (overrides [SessionSpec.framing]). */
    val framing: String? = null,
    /** Times this state may be entered before the session fails (loop guard). */
    val maxVisits: Int = 1000,
    val steps: List<SessionStep> = emptyList(),
    val docs: String? = null,
)

/**
 * One step. [op] selects which fields apply:
 *
 * - `send`: [payload] in [encoding] (text | hex | base64 | template), optional [channel]; [sensitive] hides the bytes from events.
 * - `expect`: read frames ([framing] override) until one matches ([regex] | [contains] | [equals] | [startsWith] | [hex]; none = any frame).
 *   Frames matching [skip] (regex) are ignored. A frame that matches nothing jumps to [otherwise] (or fails). No frame within
 *   [timeoutMs] jumps to [onTimeout] (or fails); [retransmit] resends the last sent payload that many times first (UDP).
 *   [captures] extract variables from the matched frame. [closeOk]: the peer closing counts as a match of an empty frame.
 * - `match`: the matchers and [captures] of `expect` applied to [value] (text, or hex with `encoding: hex`) instead of a frame; no match jumps to [otherwise] (or fails).
 * - `branch`: first of [cases] whose `when` holds decides the next state.
 * - `goto`: jump to state [goto]. Any other step may also carry [goto] to jump after it succeeded.
 * - `set`: [var] = [value]. `compute`: [var] = result of the payload template in [value], stored as [as] (hex | text | base64 | int).
 * - `incr`: [var] += [value] (integer expression, default 1).
 * - `assert`: [when] must hold; reported as a test named [name]; with [required] the session fails when it does not.
 * - `upgrade-tls`: TLS handshake on the open connection (STARTTLS), [value] = server name override.
 * - `tls-info`: copies tls.version, tls.cipher, tls.alpn, tls.peer.subject, tls.peer.issuer, tls.peer.sha256, tls.peer.notAfter, tls.chain.length into variables.
 * - `open`: opens a secondary connection [channel] to [host]:[port] over [transport] (e.g. an FTP data connection).
 * - Fault injection (any role, meant for the server role): `delay`: [ms] (same as `wait`). `drop`: reset the connection (TCP RST) and end the session.
 *   `garbage`: send [payload] or, without one, [value] (default 16) pseudo-random bytes. `truncate`: send the first [value] bytes of [payload]
 *   (default half), close and end the session. `slow-write`: send [payload] at [value] bytes per second.
 * - `wait`: [ms]. `log`: [message]. `shutdown-output`: half close. `close`: closes [channel] (default: main). `fail`: [message]. `end`: stop successfully.
 */
@Serializable
data class SessionStep(
    val op: String,
    val name: String? = null,
    val payload: String? = null,
    val encoding: String = "text",
    val sensitive: Boolean = false,
    val regex: String? = null,
    val contains: String? = null,
    val equals: String? = null,
    val startsWith: String? = null,
    /** Hex bytes compared at [offset] of the frame; `??` matches any byte. */
    val hex: String? = null,
    val offset: String? = null,
    val skip: String? = null,
    /** Variable that receives every frame this step read (skipped ones and the match), as text joined with `\n`. */
    val collect: String? = null,
    val framing: String? = null,
    val timeoutMs: Long? = null,
    val retransmit: Int = 0,
    val closeOk: Boolean = false,
    val captures: List<SessionCapture> = emptyList(),
    val otherwise: String? = null,
    val onTimeout: String? = null,
    val cases: List<SessionCase> = emptyList(),
    val goto: String? = null,
    val `var`: String? = null,
    val value: String? = null,
    val `as`: String? = null,
    val `when`: String? = null,
    val required: Boolean = false,
    val message: String? = null,
    val ms: Long? = null,
    val channel: String? = null,
    val host: String? = null,
    val port: String? = null,
    val transport: String? = null,
    val docs: String? = null,
)

/**
 * Extracts a variable from the matched frame. Exactly one source:
 *  - [group]: regex group of the step's [SessionStep.regex] (number or name);
 *  - [regex]: its own pattern applied to the frame text (group 1, or the whole match);
 *  - [offset] (+ [length], default: to the end): a byte slice; both are integer expressions and may use `${var}`;
 *  - [tlvTag]: value of the TLV element with this tag (hex), scanning from [offset] with [tagSize]/[lengthSize] byte fields.
 * [as] converts the bytes: text (default for regex), hex (default for slices), base64, uint-be, uint-le, int (decimal text),
 * hexint (hexadecimal text to decimal), ipv4, ipv6, cstring (text up to the first NUL), len (byte count),
 * dns (a DNS message decoded to text: a header line, then one `name ttl TYPE data` line per record).
 */
@Serializable
data class SessionCapture(
    val `var`: String,
    /** Apply [regex] to this variable's text instead of the matched frame (e.g. the text gathered by `collect`). */
    val from: String? = null,
    val group: String? = null,
    val regex: String? = null,
    val offset: String? = null,
    val length: String? = null,
    val tlvTag: String? = null,
    val tagSize: Int = 1,
    val lengthSize: Int = 1,
    val `as`: String? = null,
    /** Fail the step when the source is missing (default: leave the variable unset). */
    val required: Boolean = false,
)

/** `when`: condition (`${code} == 250`, `${caps} contains STARTTLS`, `${n} < 3`, `${x} matches ^2`, `defined name`, `not ...`, `a && b`, `a || b`); null or "else" always holds. */
@Serializable
data class SessionCase(val `when`: String? = null, val goto: String)
