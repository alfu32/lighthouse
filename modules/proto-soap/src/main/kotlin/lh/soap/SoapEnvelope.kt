package lh.soap

import lh.model.SoapSecurity
import lh.model.SoapSpec
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64

/** Builds the request envelope of a [SoapSpec]. Deterministic given [clock] and [nonce] (tests pin both). */
class SoapEnvelopeBuilder(
    private val clock: () -> Instant = Instant::now,
    private val nonce: () -> ByteArray = { ByteArray(16).also { SecureRandom().nextBytes(it) } },
) {
    companion object {
        const val NS_WSSE = "http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-secext-1.0.xsd"
        const val NS_WSU = "http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-utility-1.0.xsd"
        const val PW_TEXT = "http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-username-token-profile-1.0#PasswordText"
        const val PW_DIGEST = "http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-username-token-profile-1.0#PasswordDigest"
        const val ENC_BASE64 = "http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-soap-message-security-1.0#Base64Binary"

        fun envelopeNs(version: String): String = if (is12(version)) SoapXml.NS_SOAP12 else SoapXml.NS_SOAP11
        fun is12(version: String): Boolean = version.trim() == "1.2" || version.trim() == "12"
    }

    /**
     * The envelope to send. Precedence: [SoapSpec.envelope] as written (security and extra headers are merged into its
     * Header); else [SoapSpec.body] wrapped in an envelope; else an element built from operation + parameters.
     * @throws IllegalArgumentException when nothing can be built or names are not valid XML names.
     */
    fun build(spec: SoapSpec): String {
        val headerXml = buildString {
            spec.security?.let { append(security(it, spec.version)) }
            spec.soapHeaders.filter { it.isNotBlank() }.forEach { append(it.trim()) }
        }
        if (spec.envelope.isNotBlank()) return if (headerXml.isEmpty()) spec.envelope else mergeHeader(spec.envelope, headerXml)
        val ns = envelopeNs(spec.version)
        val bodyXml = when {
            spec.body.isNotBlank() -> spec.body.trim()
            spec.operation.isNotBlank() -> operationElement(spec)
            else -> throw IllegalArgumentException("SOAP request needs an envelope, a body or an operation")
        }
        return buildString {
            append("<soap:Envelope xmlns:soap=\"").append(ns).append("\">")
            if (headerXml.isNotEmpty()) append("<soap:Header>").append(headerXml).append("</soap:Header>")
            append("<soap:Body>").append(bodyXml).append("</soap:Body></soap:Envelope>")
        }
    }

    private fun operationElement(spec: SoapSpec): String {
        require(SoapXml.isName(spec.operation)) { "operation '${spec.operation}' is not a valid XML name" }
        val prefixed = spec.operation.contains(':')
        return buildString {
            append('<').append(spec.operation)
            if (spec.namespace.isNotBlank()) {
                if (prefixed) append(" xmlns:").append(spec.operation.substringBefore(':')) else append(" xmlns")
                append("=\"").append(SoapXml.escape(spec.namespace)).append('"')
            }
            append('>')
            for (p in spec.parameters.filter { it.enabled && it.key.isNotBlank() }) {
                require(SoapXml.isName(p.key)) { "parameter '${p.key}' is not a valid XML name" }
                append('<').append(p.key).append('>').append(SoapXml.escape(p.value)).append("</").append(p.key).append('>')
            }
            append("</").append(spec.operation).append('>')
        }
    }

    /** WS-Security header: UsernameToken (PasswordText or PasswordDigest) and an optional Timestamp. */
    fun security(s: SoapSecurity, version: String): String {
        val now = clock().truncatedTo(ChronoUnit.MILLIS)
        val created = now.toString()
        val mu = if (s.mustUnderstand) " soap:mustUnderstand=\"${if (is12(version)) "true" else "1"}\" xmlns:soap=\"${envelopeNs(version)}\"" else ""
        return buildString {
            append("<wsse:Security xmlns:wsse=\"$NS_WSSE\" xmlns:wsu=\"$NS_WSU\"$mu>")
            if (s.timestamp) {
                append("<wsu:Timestamp wsu:Id=\"TS-1\"><wsu:Created>").append(created).append("</wsu:Created><wsu:Expires>")
                append(now.plusSeconds(s.timestampTtlSeconds.toLong()).toString()).append("</wsu:Expires></wsu:Timestamp>")
            }
            if (s.username.isNotEmpty()) {
                append("<wsse:UsernameToken wsu:Id=\"UsernameToken-1\"><wsse:Username>").append(SoapXml.escape(s.username)).append("</wsse:Username>")
                if (s.passwordType.equals("digest", true)) {
                    val n = nonce()
                    val digest = MessageDigest.getInstance("SHA-1").digest(n + created.toByteArray(Charsets.UTF_8) + s.password.toByteArray(Charsets.UTF_8))
                    append("<wsse:Password Type=\"$PW_DIGEST\">").append(Base64.getEncoder().encodeToString(digest)).append("</wsse:Password>")
                    append("<wsse:Nonce EncodingType=\"$ENC_BASE64\">").append(Base64.getEncoder().encodeToString(n)).append("</wsse:Nonce>")
                    append("<wsu:Created>").append(created).append("</wsu:Created>")
                } else {
                    append("<wsse:Password Type=\"$PW_TEXT\">").append(SoapXml.escape(s.password)).append("</wsse:Password>")
                }
                append("</wsse:UsernameToken>")
            }
            append("</wsse:Security>")
        }
    }

    /** Inserts [headerXml] into the Header of a user-written envelope (creating the Header when missing), textually so formatting is kept. */
    private fun mergeHeader(envelope: String, headerXml: String): String {
        val closeHeader = Regex("</([A-Za-z0-9_.\\-]+:)?Header\\s*>").find(envelope)
        if (closeHeader != null) return envelope.substring(0, closeHeader.range.first) + headerXml + envelope.substring(closeHeader.range.first)
        val emptyHeader = Regex("<(([A-Za-z0-9_.\\-]+:)?Header)\\s*/>").find(envelope)
        if (emptyHeader != null) {
            val name = emptyHeader.groupValues[1]
            return envelope.replaceRange(emptyHeader.range, "<$name>$headerXml</$name>")
        }
        val body = Regex("<(([A-Za-z0-9_.\\-]+:)?)Body[\\s>/]").find(envelope) ?: throw IllegalArgumentException("the envelope has no Body element")
        val prefix = body.groupValues[1]
        return envelope.substring(0, body.range.first) + "<${prefix}Header>$headerXml</${prefix}Header>" + envelope.substring(body.range.first)
    }
}
