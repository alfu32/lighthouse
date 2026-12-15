package lh.codegen

import kotlinx.serialization.Serializable
import lh.model.LhYaml

/**
 * Normalized OAuth 2.0 / OIDC definition: the single input of every client and server generator (FR-GEN-O).
 *
 * It never contains secrets (client secrets, passwords, refresh tokens and assertions are dropped on extraction).
 * Everything is deterministic: lists are sorted by the extractor, and YAML export has a stable key order.
 */
@Serializable
data class OAuthDefinition(
    val version: Int = 1,
    val name: String = "api",
    val issuer: String? = null,
    val authorizationUrl: String? = null,
    val tokenUrl: String? = null,
    val deviceAuthorizationUrl: String? = null,
    val jwksUri: String? = null,
    val userinfoUrl: String? = null,
    val audience: String? = null,
    /** Grant types in use, normalized: authorization_code, client_credentials, device_code, password, refresh_token, jwt_bearer. */
    val grants: List<String> = emptyList(),
    val clients: List<OAuthClient> = emptyList(),
    val scopes: List<OAuthScope> = emptyList(),
    val operations: List<OperationSecurity> = emptyList(),
    /** How the access token is attached to API calls: `header` or `query`. */
    val tokenPlacement: String = "header",
    val tokenHeaderPrefix: String = "Bearer",
    val tokenQueryParam: String = "access_token",
) {
    fun toYaml(): String = LhYaml.encode(serializer(), this)

    companion object {
        fun fromYaml(text: String): OAuthDefinition = LhYaml.decode(serializer(), text)
        const val FILE_NAME = "oauth.definition.yaml"
    }
}

@Serializable
data class OAuthClient(
    /** Stable id for the client config inside the collection (never a secret). */
    val id: String,
    val clientId: String = "",
    /** client_secret_basic, client_secret_post, none ... (the secret itself is never stored). */
    val authMethod: String = "none",
    val grants: List<String> = emptyList(),
    val scopes: List<String> = emptyList(),
    val redirectUris: List<String> = emptyList(),
    val pkce: Boolean = false,
    val audience: String? = null,
)

@Serializable
data class OAuthScope(val name: String, val description: String? = null)

/** Security requirement of one API operation: the scopes (any one of [scopes] grants access) and/or roles it needs. */
@Serializable
data class OperationSecurity(
    val method: String,
    /** Path template with `{param}` segments, without host or query. */
    val path: String,
    val name: String? = null,
    val scopes: List<String> = emptyList(),
    val roles: List<String> = emptyList(),
    /** True when the operation explicitly needs no authentication. */
    val public: Boolean = false,
)

/** Keys that must never leave the extractor. */
internal val SECRET_KEYS = setOf(
    "client_secret", "password", "refresh_token", "access_token", "assertion", "token", "secret", "private_key", "api_key", "key",
)

internal fun normalizeGrant(raw: String?): String? = when (raw?.trim()?.lowercase()?.replace('-', '_')?.replace(' ', '_')) {
    null, "" -> null
    "authorization_code", "code", "auth_code", "authorizationcode" -> "authorization_code"
    "client_credentials", "clientcredentials" -> "client_credentials"
    "password", "resource_owner_password", "ropc" -> "password"
    "refresh_token", "refresh" -> "refresh_token"
    "device_code", "device", "device_authorization", "urn:ietf:params:oauth:grant_type:device_code" -> "device_code"
    "jwt_bearer", "jwt", "urn:ietf:params:oauth:grant_type:jwt_bearer" -> "jwt_bearer"
    "implicit" -> "implicit"
    else -> raw.trim().lowercase()
}
