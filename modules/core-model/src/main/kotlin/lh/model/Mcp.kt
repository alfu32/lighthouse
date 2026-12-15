package lh.model

import kotlinx.serialization.Serializable

/**
 * MCP (Model Context Protocol) client request (FR-MCP): one operation against an MCP server, after the `initialize`
 * handshake. Owned by proto-mcp; additive changes only. Implements MCP revision 2025-06-18 (Streamable HTTP) and the
 * 2024-11-05 HTTP+SSE transport. The stdio transport is not supported: Lighthouse never starts executables.
 */
@Serializable
data class McpSpec(
    /** The MCP endpoint (Streamable HTTP) or the SSE endpoint (legacy HTTP+SSE). */
    val url: String = "",
    /** `streamable-http` (default), `sse` (legacy HTTP+SSE, protocol 2024-11-05) or `auto` (Streamable HTTP, falling back to HTTP+SSE on 400/404/405). */
    val transport: String = "streamable-http",
    /** Protocol revision offered in `initialize`; the server may answer with another one it supports. */
    val protocolVersion: String = "2025-06-18",
    /**
     * `initialize`, `ping`, `tools/list`, `tools/call`, `resources/list`, `resources/read`, `resources/templates/list`,
     * `prompts/list`, `prompts/get`, `completion/complete`, `logging/setLevel`; any other value is sent as a raw
     * JSON-RPC method with [params].
     */
    val operation: String = "tools/list",
    /** Tool name (`tools/call`), prompt name (`prompts/get`, `completion/complete`). */
    val name: String? = null,
    /** JSON object text: tool arguments (`tools/call`) or prompt arguments (`prompts/get`). */
    val arguments: String? = null,
    /** Resource URI (`resources/read`) or resource template URI (`completion/complete`). */
    val uri: String? = null,
    /** Pagination cursor for the list operations. */
    val cursor: String? = null,
    /** Log level for `logging/setLevel` (debug, info, notice, warning, error, critical, alert, emergency). */
    val level: String? = null,
    /** `completion/complete`: the argument being completed. */
    val argumentName: String? = null,
    val argumentValue: String? = null,
    /** JSON object text sent as `params` verbatim; when set it replaces the params built from the fields above. */
    val params: String? = null,
    val headers: List<KeyValue> = emptyList(),
    /** Roots answered to the server's `roots/list` request. */
    val roots: List<McpRoot> = emptyList(),
    /** Answer to the server's `sampling/createMessage` requests. */
    val sampling: McpReplyPolicy = McpReplyPolicy(),
    /** Answer to the server's `elicitation/create` requests. */
    val elicitation: McpReplyPolicy = McpReplyPolicy(),
    val clientName: String = "lighthouse",
    val clientVersion: String = "",
    /** Per JSON-RPC request. */
    val timeoutMs: Long = 30_000,
    /** `tools/call`: fetch the tool's `inputSchema` and validate [arguments] before sending; violations are warnings, the call is still sent. */
    val validateArguments: Boolean = true,
    /** Keep the session open this long after the result, collecting notifications and server requests. */
    val listenMs: Long = 0,
    /** A JSON-RPC error fails the request. Set false to assert on the error (`$.error.code`) instead. */
    val failOnError: Boolean = true,
    /** Send HTTP DELETE for the session when done (Streamable HTTP with a session id). */
    val terminateSession: Boolean = true,
) : ProtocolSpec

@Serializable
data class McpRoot(val uri: String, val name: String? = null)

/**
 * How a server-initiated request is answered.
 * [mode]: `unsupported` (capability not announced; JSON-RPC error -32601), `reject` (announced; sampling: error -1,
 * elicitation: `{"action":"decline"}`) or `respond` ([response] is the JSON result; a default canned result when empty).
 */
@Serializable
data class McpReplyPolicy(val mode: String = "reject", val response: String? = null)
