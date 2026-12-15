package lh.model

import kotlinx.serialization.Serializable

/** GraphQL request (FR-GQL). Owned by the proto-graphql stream; additive changes only. */
@Serializable
data class GraphQlSpec(
    val url: String,
    val query: String = "",
    val variables: String = "{}",
    val operationName: String? = null,
    val headers: List<KeyValue> = emptyList(),
    /** "introspection" (default) or a path to an SDL file relative to the collection. */
    val schema: String = "introspection",
    /** Subscriptions transport: "graphql-transport-ws", "graphql-ws" (legacy) or "sse". */
    val subscriptionTransport: String = "graphql-transport-ws",
) : ProtocolSpec
