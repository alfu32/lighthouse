package lh.model

import kotlinx.serialization.Serializable

/**
 * SOAP request (FR-SOAP) sent as one HTTP POST through the HTTP engine. Owned by proto-soap; additive changes only.
 *
 * Either give the whole [envelope], or [body] (the XML placed inside `soap:Body`), or [operation] + [parameters]
 * (an element named [operation] in [namespace] with one child element per parameter).
 */
@Serializable
data class SoapSpec(
    val url: String,
    /** "1.1" or "1.2". */
    val version: String = "1.1",
    /** SOAPAction (1.1 header) / `action` content-type parameter (1.2). */
    val action: String = "",
    val envelope: String = "",
    val body: String = "",
    val operation: String = "",
    val namespace: String = "",
    val parameters: List<KeyValue> = emptyList(),
    /** Raw XML fragments placed inside `soap:Header`. */
    val soapHeaders: List<String> = emptyList(),
    /** HTTP headers. */
    val headers: List<KeyValue> = emptyList(),
    val security: SoapSecurity? = null,
    /** MTOM/XOP attachments (multipart/related). An element text `cid:<contentId>` in the body becomes an `xop:Include`. */
    val attachments: List<SoapAttachment> = emptyList(),
    /** A response carrying a SOAP Fault fails the request (the fault code and string are reported). */
    val failOnFault: Boolean = true,
    val options: HttpOptions = HttpOptions(),
) : ProtocolSpec

/** WS-Security UsernameToken (OASIS WSS 1.0/1.1). */
@Serializable
data class SoapSecurity(
    val username: String = "",
    val password: String = "",
    /** "text" (PasswordText) or "digest" (PasswordDigest = Base64(SHA-1(nonce + created + password))). */
    val passwordType: String = "text",
    /** Adds a `wsu:Timestamp` (Created/Expires) to the security header. */
    val timestamp: Boolean = false,
    val timestampTtlSeconds: Int = 300,
    val mustUnderstand: Boolean = true,
)

@Serializable
data class SoapAttachment(
    val contentId: String,
    val contentType: String = "application/octet-stream",
    /** File to send (relative to the collection); or inline [base64]. */
    val filePath: String? = null,
    val base64: String? = null,
)
