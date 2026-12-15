package lh.model

import kotlinx.serialization.Serializable

/** gRPC request (FR-GRPC). Owned by the proto-grpc stream; additive changes only. */
@Serializable
data class GrpcSpec(
    val target: String,
    val service: String = "",
    val method: String = "",
    val protoFiles: List<String> = emptyList(),
    val importPaths: List<String> = emptyList(),
    val useReflection: Boolean = false,
    /** Request message(s) as JSON; for client/bidi streaming, one per element. */
    val messages: List<String> = listOf("{}"),
    val metadata: List<KeyValue> = emptyList(),
    val tls: Boolean = false,
    val deadlineMs: Long? = null,
    /** PEM file with CA certificate(s) to trust (TLS only); null = JVM default trust store. */
    val caCertFile: String? = null,
    /** PEM client certificate chain + PKCS#8 PEM private key for mTLS (both or neither). */
    val clientCertFile: String? = null,
    val clientKeyFile: String? = null,
    /** Trust any server certificate (TLS only). Dev use; the engine logs a warning. */
    val insecureSkipVerify: Boolean = false,
    /** Overrides the :authority / TLS server name (e.g. when connecting by IP). */
    val authority: String? = null,
) : ProtocolSpec
