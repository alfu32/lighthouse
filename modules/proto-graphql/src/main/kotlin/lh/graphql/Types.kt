package lh.graphql

import lh.http.HttpEngine
import okhttp3.OkHttpClient

/** One completion item. [replaceFrom, replaceTo) is the range of the already typed prefix that [insertText] replaces. */
data class Completion(
    val label: String,
    /** field, argument, type, enum, directive, variable, keyword, fragment, value */
    val kind: String,
    val detail: String? = null,
    val documentation: String? = null,
    val insertText: String = label,
    val replaceFrom: Int = 0,
    val replaceTo: Int = 0,
)

/** Hover text for a token. */
data class Description(val title: String, val body: String = "")

data class GqlDiagnostic(val message: String, val line: Int, val column: Int, val offset: Int, val severity: String = "error")

class GraphQlException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Engine configuration. [http] performs queries and mutations (keeps TLS/proxy/cookie behavior of the http engine);
 * subscriptions use [subscriptionClient] (plain OkHttp, no read timeout) because WebSocket/SSE need long-lived connections.
 * [subscriptionTimeoutMs] / [maxSubscriptionEvents] bound a subscription (0 / Int.MAX = until the server completes or the flow is cancelled).
 */
data class GraphQlEngineConfig(
    val http: HttpEngine? = null,
    val subscriptionClient: OkHttpClient? = null,
    val subscriptionTimeoutMs: Long = 0,
    val maxSubscriptionEvents: Int = Int.MAX_VALUE,
    val connectTimeoutMs: Long = 15_000,
)
