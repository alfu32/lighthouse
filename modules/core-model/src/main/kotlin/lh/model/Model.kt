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
    val session: SessionSpec? = null,
    val socketio: SocketIoSpec? = null,
    val soap: SoapSpec? = null,
    val mqtt: MqttSpec? = null,
    val mcp: McpSpec? = null,
    val ai: AiSpec? = null,
    val sql: SqlSpec? = null,
    val auth: AuthSpec = AuthSpec.Inherit,
    /**
     * This request's own TLS layer for every protocol except HTTP and SOAP (those keep it under `options`): `verify`, `useSystemStore`
     * and trusted certificates, resolved after the folder layers (FR-TLS-02).
     */
    val tls: TlsConfig? = null,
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
    /** Request-level TLS trust layer; `verifyTls = false` is shorthand for `tls.verify = false`. */
    val tls: TlsConfig? = null,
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
    /** HTTP Digest (RFC 7616). Challenge-response: the first 401 is answered automatically; nonces are cached per run. */
    @Serializable @SerialName("digest") data class Digest(val username: String, val password: String) : AuthSpec
    /**
     * AWS Signature Version 4. [placement] `header` (Authorization header) or `query` (presigned URL, valid [expiresSeconds]).
     * [unsignedPayload] sends `UNSIGNED-PAYLOAD` instead of hashing the body (S3 style).
     */
    @Serializable @SerialName("awsv4") data class AwsV4(
        val accessKey: String, val secretKey: String, val sessionToken: String = "", val region: String = "us-east-1",
        val service: String = "", val placement: String = "header", val expiresSeconds: Int = 900, val unsignedPayload: Boolean = false,
        /** `AWS4-HMAC-SHA256` (default) or `AWS4-ECDSA-P256-SHA256` (SigV4A, multi-region: [regionSet] is sent as `X-Amz-Region-Set`). */
        val algorithm: String = "AWS4-HMAC-SHA256", val regionSet: String = "",
        /** Sign every header of the request instead of the minimal set (host, content-type, content-md5, x-amz-*). */
        val signAllHeaders: Boolean = false,
    ) : AuthSpec
    /**
     * OAuth 1.0a (RFC 5849). [signatureMethod]: HMAC-SHA1, HMAC-SHA256, RSA-SHA1 (needs [privateKey], PKCS#8 PEM) or PLAINTEXT.
     * [placement]: `header`, `query` or `body` (form bodies only). Empty [timestamp]/[nonce] are generated per request.
     */
    @Serializable @SerialName("oauth1") data class OAuth1(
        val consumerKey: String, val consumerSecret: String = "", val token: String = "", val tokenSecret: String = "",
        val signatureMethod: String = "HMAC-SHA1", val privateKey: String = "", val placement: String = "header",
        val realm: String = "", val callback: String = "", val verifier: String = "", val timestamp: String = "",
        val nonce: String = "", val version: String = "1.0", val includeBodyHash: Boolean = false,
        /** Endpoints of the three-legged flow ("Get access token"); the obtained token is stored like OAuth 2.0 tokens and used when [token] is empty. */
        val requestTokenUrl: String = "", val authorizeUrl: String = "", val accessTokenUrl: String = "",
    ) : AuthSpec
    /** Akamai EdgeGrid (EG1-HMAC-SHA256). [headersToSign] is a comma separated list of header names; [maxBody] bytes of a POST body are hashed. */
    @Serializable @SerialName("edgegrid") data class EdgeGrid(
        val clientToken: String, val clientSecret: String, val accessToken: String, val headersToSign: String = "", val maxBody: Int = 131072,
        val timestamp: String = "", val nonce: String = "",
    ) : AuthSpec
    /** Atlassian ASAP: a JWT bearer token ([algorithm] RS256, ES256 or PS256 and others, [keyId] as `kid`). [subject] defaults to [issuer]. */
    @Serializable @SerialName("asap") data class Asap(
        val issuer: String, val audience: String, val keyId: String, val privateKey: String, val algorithm: String = "RS256",
        val subject: String = "", val lifetimeSeconds: Int = 3600,
    ) : AuthSpec
    /** NTLMv2 (challenge handshake on a kept-alive connection). */
    @Serializable @SerialName("ntlm") data class Ntlm(val username: String, val password: String, val domain: String = "", val workstation: String = "") : AuthSpec
    /** Hawk (header scheme). [algorithm] `sha256` or `sha1`. Empty [timestamp]/[nonce] are generated per request. */
    @Serializable @SerialName("hawk") data class Hawk(
        val id: String, val key: String, val algorithm: String = "sha256", val ext: String = "", val app: String = "",
        val dlg: String = "", val nonce: String = "", val timestamp: String = "", val includePayloadHash: Boolean = false,
    ) : AuthSpec
}

@Serializable
data class Environment(val name: String, val vars: List<KeyValue> = emptyList())
