package lh.storage

import lh.model.KeyValue
import lh.model.Request

/**
 * Where each protocol keeps the URL and the headers that collection/folder settings and auth apply to (FR-WS-05).
 * HTTP, GraphQL, WebSocket and SSE carry `headers`; gRPC carries `metadata` (the same inheritance, different name);
 * raw TCP/UDP ([lh.model.NetSpec]) has neither, so inherited headers and auth do not apply to it.
 */
object ProtocolInheritance {
    fun hasSpec(r: Request): Boolean = when (r.protocol) {
        "http" -> r.http != null
        "graphql" -> r.graphql != null
        "grpc" -> r.grpc != null
        "websocket" -> r.websocket != null
        "sse" -> r.sse != null
        "net" -> r.net != null
        else -> false
    }

    /** The address field (URL, gRPC target, or `host:port`), or null for unknown protocols. */
    fun url(r: Request): String? = when (r.protocol) {
        "http" -> r.http?.url
        "graphql" -> r.graphql?.url
        "grpc" -> r.grpc?.target
        "websocket" -> r.websocket?.url
        "sse" -> r.sse?.url
        "net" -> r.net?.let { "${it.host}:${it.port}" }
        else -> null
    }

    /** The collection `baseUrl` completes relative HTTP, GraphQL and SSE URLs; WebSocket, gRPC and raw sockets always name their endpoint. */
    fun usesBaseUrl(protocol: String): Boolean = protocol == "http" || protocol == "graphql" || protocol == "sse"

    /** True when inherited headers/auth can be applied (everything but raw sockets). */
    fun supportsHeaders(protocol: String): Boolean = protocol != "net"

    /** The request's own headers (gRPC: metadata) in the protocol's spec. */
    fun ownHeaders(r: Request): List<KeyValue> = when (r.protocol) {
        "http" -> r.http?.headers
        "graphql" -> r.graphql?.headers
        "grpc" -> r.grpc?.metadata
        "websocket" -> r.websocket?.headers
        "sse" -> r.sse?.headers
        else -> null
    }.orEmpty()

    /** HTTP-like verb shown to scripts (`pm.request.method`). */
    fun method(r: Request): String = when (r.protocol) {
        "http" -> r.http?.method ?: "GET"
        "sse" -> r.sse?.method ?: "GET"
        "websocket" -> "GET"
        else -> "POST"
    }

    /** Copy of [r] with the protocol's address and headers replaced; other fields untouched. For `net` the request is returned as is. */
    fun withWire(r: Request, url: String, headers: List<KeyValue>): Request = when (r.protocol) {
        "http" -> r.copy(http = r.http?.copy(url = url, headers = headers))
        "graphql" -> r.copy(graphql = r.graphql?.copy(url = url, headers = headers))
        "grpc" -> r.copy(grpc = r.grpc?.copy(target = url, metadata = headers))
        "websocket" -> r.copy(websocket = r.websocket?.copy(url = url, headers = headers))
        "sse" -> r.copy(sse = r.sse?.copy(url = url, headers = headers))
        else -> r
    }
}
