package lh.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** File format version of all Lighthouse files (FR-WS-07). */
const val FORMAT_VERSION = 1

@Serializable
data class KeyValue(val key: String, val value: String, val enabled: Boolean = true, val secret: Boolean = false)

@Serializable
data class Scripts(val pre: String? = null, val post: String? = null, val tests: String? = null)

@Serializable
data class Assertion(val type: String, val path: String? = null, val op: String = "eq", val value: String? = null, val enabled: Boolean = true)

/** A request file (`*.req.yaml`). [protocol] selects the [ProtocolSpec] subtype (see 03 §5.1). */
@Serializable
data class Request(
    val format: Int = FORMAT_VERSION,
    val name: String,
    val protocol: String = "http",
    val http: HttpSpec? = null,
    val graphql: GraphQlSpec? = null,
    val grpc: GrpcSpec? = null,
    val websocket: WebSocketSpec? = null,
    val sse: SseSpec? = null,
    val net: NetSpec? = null,
    val auth: AuthSpec = AuthSpec.Inherit,
    val vars: List<KeyValue> = emptyList(),
    val scripts: Scripts = Scripts(),
    val assertions: List<Assertion> = emptyList(),
    val docs: String? = null,
)

@Serializable
sealed interface ProtocolSpec

@Serializable
data class HttpSpec(
    val method: String = "GET",
    val url: String,
    val headers: List<KeyValue> = emptyList(),
    val query: List<KeyValue> = emptyList(),
    /** Values for `:name` path parameters in [url]. */
    val pathParams: List<KeyValue> = emptyList(),
    val body: Body = Body.None,
    val options: HttpOptions = HttpOptions(),
    /** When true and [body] is none, use the nearest folder/collection default body. */
    val inheritBody: Boolean = false,
) : ProtocolSpec

/** Per-request transport overrides; null means "use engine/collection default". */
@Serializable
data class HttpOptions(
    val followRedirects: Boolean? = null,
    val maxRedirects: Int? = null,
    val timeoutMs: Long? = null,
    val verifyTls: Boolean? = null,
    val proxy: String? = null,
)

@Serializable
sealed interface Body {
    @Serializable @SerialName("none") data object None : Body
    @Serializable @SerialName("text") data class Text(val contentType: String, val content: String) : Body
    @Serializable @SerialName("form") data class Form(val fields: List<KeyValue>) : Body
    @Serializable @SerialName("multipart") data class Multipart(val parts: List<MultipartPart>) : Body
    @Serializable @SerialName("file") data class File(val path: String) : Body
}

@Serializable
data class MultipartPart(val name: String, val value: String? = null, val filePath: String? = null, val contentType: String? = null, val enabled: Boolean = true)

@Serializable
sealed interface AuthSpec {
    @Serializable @SerialName("inherit") data object Inherit : AuthSpec
    @Serializable @SerialName("none") data object NoAuth : AuthSpec
    @Serializable @SerialName("basic") data class Basic(val username: String, val password: String) : AuthSpec
    @Serializable @SerialName("bearer") data class Bearer(val token: String) : AuthSpec
    @Serializable @SerialName("apikey") data class ApiKey(val name: String, val value: String, val location: String = "header") : AuthSpec
    @Serializable @SerialName("oauth2") data class OAuth2(val config: Map<String, String>) : AuthSpec
}

@Serializable
data class Environment(val name: String, val vars: List<KeyValue> = emptyList())
