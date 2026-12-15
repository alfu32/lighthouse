package lh.model

import kotlinx.serialization.Serializable

/**
 * Raw TCP/UDP request (FR-NET). Owned by the proto-net stream; additive changes only.
 *
 * A single exchange: connect, send [payload] (if any), read until the termination rule is met, close.
 *
 * Shorthand strings (used when the structured [framer] / [termination] are null):
 *  - [framing]: `none` (every read chunk is a frame) | `line` | `delimiter:<escaped text>` | `fixed:<n>` |
 *    `length:<offset>,<size>,<be|le>,<adjust>` | `tlv:<tagSize>,<lengthSize>,<be|le>` | `stxetx` | `stxetx-nolrc`
 *  - [readUntil]: `idle` | `close` | `bytes:<n>` | `delimiter:<escaped text>` | `regex:<pattern>` | `frames:<n>` | `length-prefix`
 *
 * Escapes recognised in delimiter text: `\r \n \t \0 \\ \xHH`.
 */
@Serializable
data class NetSpec(
    /** "tcp", "tls" or "udp". */
    val transport: String = "tcp",
    val host: String,
    val port: Int,
    val payload: String = "",
    /** "text" (UTF-8 literal), "hex", "base64" or "template" (literal text with `@{fn(...)}` helper calls). */
    val payloadEncoding: String = "text",
    val framing: String = "none",
    val readUntil: String = "idle",
    /** Overall budget for the receive phase (and the wait for the first byte when terminating on idle). */
    val timeoutMs: Long = 5000,
    val connectTimeoutMs: Long = 10_000,
    /** Silence that ends an `idle` termination once data has been received. */
    val idleMs: Long = 300,
    val localHost: String? = null,
    val localPort: Int = 0,
    val tls: NetTls = NetTls(),
    val keepAlive: Boolean = false,
    val tcpNoDelay: Boolean = true,
    val receiveBufferSize: Int? = null,
    val sendBufferSize: Int? = null,
    /** "any", "4" or "6". */
    val ipVersion: String = "any",
    /** `socks5://host:port` or `http://host:port` (CONNECT); credentials in the URL are not supported. */
    val proxy: String? = null,
    val halfCloseAfterSend: Boolean = false,
    val udp: NetUdp = NetUdp(),
    val framer: NetFramer? = null,
    val termination: NetTermination? = null,
    val assertions: List<NetAssertion> = emptyList(),
) : ProtocolSpec

@Serializable
data class NetTls(
    val verify: Boolean = true,
    /** Extra trusted CA certificates (PEM file paths), added to the system trust store. */
    val caCertPem: List<String> = emptyList(),
    /** Server name to send; defaults to [NetSpec.host] when that is a host name (never for IP literals). */
    val sni: String? = null,
    val alpn: List<String> = emptyList(),
    val protocols: List<String>? = null,
    val cipherSuites: List<String>? = null,
)

@Serializable
data class NetUdp(
    val broadcast: Boolean = false,
    /** Join this multicast group (also used for sending when [NetSpec.host] is the group). */
    val multicastGroup: String? = null,
    val multicastInterface: String? = null,
    val ttl: Int? = null,
    /** Only accept datagrams from this source: `host` or `host:port`. */
    val sourceFilter: String? = null,
)

/** Structured framer. [type]: none | delimiter | fixed | length | tlv | stxetx. */
@Serializable
data class NetFramer(
    val type: String = "none",
    val delimiter: String? = null,
    /** "text" (with escapes), "hex" or "base64". */
    val delimiterEncoding: String = "text",
    val keepDelimiter: Boolean = true,
    val length: Int? = null,
    val lengthOffset: Int = 0,
    val lengthSize: Int = 4,
    /** "big" or "little". */
    val byteOrder: String = "big",
    /** total frame size = offset + size + value + adjust (use a negative adjust when the value counts the header). */
    val lengthAdjust: Int = 0,
    val tagSize: Int = 1,
    val stx: Int = 2,
    val etx: Int = 3,
    /** STX/ETX: a one-byte XOR LRC follows ETX. */
    val lrc: Boolean = true,
    val maxFrameBytes: Int = 16 shl 20,
)

/** Structured termination rule. [type]: idle | close | bytes | delimiter | regex | frames | length-prefix. */
@Serializable
data class NetTermination(
    val type: String = "idle",
    val value: String? = null,
    val encoding: String = "text",
    val count: Int? = null,
)

/**
 * Assertion over the received bytes. [type]: equals | contains | regex | length | frame-count | no-data-within.
 * [frame] selects one received frame (0-based); null = the whole received stream.
 * [op] (length, frame-count): eq | ne | gt | gte | lt | lte. [ms] (no-data-within): window after the send.
 */
@Serializable
data class NetAssertion(
    val type: String,
    val value: String? = null,
    val encoding: String = "text",
    val frame: Int? = null,
    val op: String = "eq",
    val ms: Long? = null,
    val name: String? = null,
)
