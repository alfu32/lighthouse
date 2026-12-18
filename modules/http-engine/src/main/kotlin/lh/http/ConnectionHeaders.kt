package lh.http

/**
 * The rules for request headers that belong to the connection or to the message framing rather than to the request: one place,
 * used by the engine when it builds a request, by the exchange recorder (which adds the per-protocol notes) and by the desktop's
 * header editor (hints).
 *
 * | header                      | HTTP/1.1                                   | HTTP/2                                             |
 * |-----------------------------|--------------------------------------------|----------------------------------------------------|
 * | Content-Length              | computed from the body; typed value dropped| same                                               |
 * | Transfer-Encoding           | chosen from the body; typed value dropped  | same                                               |
 * | Connection, Keep-Alive      | sent as typed (`close` closes afterwards)  | not sent (no connection headers in HTTP/2)         |
 * | Proxy-Connection, Upgrade   | sent as typed                              | not sent                                           |
 * | TE                          | sent as typed                              | sent only as `TE: trailers`, otherwise not sent   |
 * | Host                        | sent as typed; the request still goes to the URL's address | becomes the `:authority` pseudo header |
 * | Accept-Encoding             | sent as typed; gzip, deflate and br bodies are still decoded by the engine | same         |
 * | Expect                      | sent as typed (the server must answer `100 Continue`)      | same                      |
 *
 * TLS server name (SNI) and certificate host checks always use the URL's host, whatever Host says.
 */
object ConnectionHeaders {
    /** Result of [prepare]: what goes to the HTTP library and the notes about what was dropped (shown in the sent-request view). */
    class Prepared(val headers: List<Pair<String, String>>, val typed: List<Pair<String, String>>, val notes: List<String>)

    private val FRAMING = setOf("content-length", "transfer-encoding")
    /** Headers HTTP/2 has no place for (RFC 9113 8.2.2); `TE` only with the value `trailers`. */
    private val H2_FORBIDDEN = setOf("connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade", "te")
    private val MANAGED = FRAMING + H2_FORBIDDEN + "host"

    /**
     * Applies the protocol independent rules to the [typed] headers: a typed Content-Length / Transfer-Encoding is dropped, because
     * the client frames the body itself (a wrong value would desynchronise the connection; on a body-less request the server would
     * wait for a body that never comes). A Content-Length equal to the real [bodyLength] is dropped silently. The connection-level
     * headers stay; [http2Notes] / [forHttp2] deal with them once the protocol is known.
     */
    fun prepare(typed: List<Pair<String, String>>, bodyLength: Long?): Prepared {
        val notes = mutableListOf<String>()
        val kept = typed.filter { (k, v) ->
            val n = k.trim().lowercase()
            if (n !in FRAMING) return@filter true
            val same = n == "content-length" && bodyLength != null && v.trim() == bodyLength.toString()
            if (!same) notes += "$k: ${v.trim()} was not sent: the client sets it from the request body."
            false
        }
        return Prepared(kept, typed, notes)
    }

    /** The headers of a request as they go out on HTTP/2: connection-specific ones removed (`TE: trailers` stays). */
    fun forHttp2(headers: List<Pair<String, String>>): List<Pair<String, String>> = headers.filterNot { (k, v) -> notSentOnHttp2(k, v) }

    private fun notSentOnHttp2(k: String, v: String): Boolean {
        val n = k.trim().lowercase()
        return n in H2_FORBIDDEN && !(n == "te" && v.trim().equals("trailers", true))
    }

    /** One note for each typed header that HTTP/2 does not send, plus the effect of a Host override. [urlAuthority] is `host[:port]` of the URL. */
    fun http2Notes(typed: List<Pair<String, String>>, urlAuthority: String): List<String> = buildList {
        for ((k, v) in typed) {
            if (notSentOnHttp2(k, v)) add("$k: ${v.trim()} was not sent: HTTP/2 has no connection headers.")
            else if (k.trim().equals("Host", true) && !v.trim().equals(urlAuthority, true)) {
                add("Host: ${v.trim()} is sent as the :authority of the request. The connection and the TLS server name still use $urlAuthority.")
            }
        }
    }

    /** A Host override on HTTP/1.1: informs that the request still goes to the URL's address. */
    fun http1Notes(typed: List<Pair<String, String>>, urlAuthority: String): List<String> = typed
        .filter { it.first.trim().equals("Host", true) && !it.second.trim().equals(urlAuthority, true) }
        .map { "Host: ${it.second.trim()} replaces the Host of the URL. The request is still sent to $urlAuthority, and the TLS server name uses that host." }

    /** Hint for the header editor when the user types [name]; null for ordinary headers. */
    fun hint(name: String): String? = when (name.trim().lowercase()) {
        "content-length" -> "Content-Length is set by the client from the body; a typed value is not sent."
        "transfer-encoding" -> "Transfer-Encoding is chosen by the client from the body; a typed value is not sent."
        "connection" -> "Connection: close is honoured on HTTP/1.1 (the connection is closed after the response). On HTTP/2 connection headers are not sent."
        "keep-alive", "proxy-connection", "upgrade" -> "${name.trim()} is sent on HTTP/1.1 and not sent on HTTP/2 (HTTP/2 has no connection headers)."
        "te" -> "TE is sent on HTTP/1.1. On HTTP/2 only TE: trailers is sent."
        "host" -> "Host overrides the Host header only. The request still goes to the URL's address; on HTTP/2 it becomes :authority. The TLS server name stays the URL's host."
        "accept-encoding" -> "Responses compressed with gzip, deflate or br are still shown decoded."
        "expect" -> "Expect: 100-continue waits for the server's 100 Continue before the body is sent; a server that never answers makes the request time out."
        else -> null
    }

    fun isManaged(name: String): Boolean = name.trim().lowercase() in MANAGED
}

/** Travels with an OkHttp request (as a tag): the headers the user typed and the notes already known when the request was built. */
class HeaderPlan(val typed: List<Pair<String, String>>, val notes: List<String>)
