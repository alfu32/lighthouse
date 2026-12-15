package lh.idp

import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import lh.model.LhYaml

/** How access tokens are minted: self-contained signed JWTs (RFC 9068) or opaque random strings (introspection only). */
@Serializable
enum class TokenFormat {
    @SerialName("jwt") JWT,
    @SerialName("opaque") OPAQUE,
}

@Serializable
enum class SigningAlg {
    RS256, ES256,
    /** Symmetric: ID/access tokens are MACed with [SigningConfig.hmacSecret]; the JWKS is empty. */
    HS256,
}

/** `token_endpoint_auth_method` values (RFC 7591). */
@Serializable
enum class ClientAuth(val wire: String) {
    @SerialName("client_secret_basic") BASIC("client_secret_basic"),
    @SerialName("client_secret_post") POST("client_secret_post"),
    @SerialName("private_key_jwt") PRIVATE_KEY_JWT("private_key_jwt"),
    @SerialName("client_secret_jwt") SECRET_JWT("client_secret_jwt"),
    @SerialName("none") NONE("none"),
}

@Serializable
enum class GrantType(val wire: String) {
    @SerialName("authorization_code") AUTHORIZATION_CODE("authorization_code"),
    @SerialName("client_credentials") CLIENT_CREDENTIALS("client_credentials"),
    @SerialName("password") PASSWORD("password"),
    @SerialName("refresh_token") REFRESH_TOKEN("refresh_token"),
    @SerialName("device_code") DEVICE_CODE("urn:ietf:params:oauth:grant-type:device_code"),
    @SerialName("jwt_bearer") JWT_BEARER("urn:ietf:params:oauth:grant-type:jwt-bearer"),
    @SerialName("token_exchange") TOKEN_EXCHANGE("urn:ietf:params:oauth:grant-type:token-exchange");

    companion object {
        fun fromWire(s: String): GrantType? = entries.firstOrNull { it.wire == s }
    }
}

/** A registered OAuth client. Everything but [id] is optional; the defaults give a permissive client for quick mocks. */
@Serializable
data class IdpClient(
    val id: String,
    val secret: String? = null,
    val name: String? = null,
    /** Defaults to `client_secret_basic` when a [secret] is set, otherwise `none` (public client). Matching is strict. */
    val authMethod: ClientAuth? = null,
    /** Exact match, except that a registered loopback `http://127.0.0.1/path` (no port) matches any port (RFC 8252 §7.3). */
    val redirectUris: List<String> = emptyList(),
    val postLogoutRedirectUris: List<String> = emptyList(),
    val grantTypes: List<GrantType> = GrantType.entries,
    /** Allowed scopes; empty = anything is allowed. */
    val scopes: List<String> = emptyList(),
    /** Used when the request names no scope. */
    val defaultScopes: List<String> = emptyList(),
    /** `aud` of access tokens issued to this client (default: the client id). */
    val audience: String? = null,
    /** Overrides [IdpConfig.requirePkce]. Public clients should leave this on. */
    val requirePkce: Boolean? = null,
    /** Public key (JWK or JWK Set JSON) for `private_key_jwt` and for RFC 7523 assertions signed by this client. */
    val publicJwk: String? = null,
    val accessTokenFormat: TokenFormat? = null,
    val accessTokenTtlSec: Long? = null,
    /** Extra claims put into tokens issued to this client without a user (client_credentials). */
    val claims: Map<String, String> = emptyMap(),
) {
    val effectiveAuthMethod: ClientAuth get() = authMethod ?: if (secret != null) ClientAuth.BASIC else ClientAuth.NONE
    val confidential: Boolean get() = effectiveAuthMethod != ClientAuth.NONE
}

/** A user the mock can authenticate. Claim values are strings; `true`/`false` become booleans and `{…}`/`[…]` are parsed as JSON. */
@Serializable
data class IdpUser(
    val username: String,
    /** Null = the user cannot log in with a password (still usable via `login_hint` with auto-approve). */
    val password: String? = null,
    /** `sub` claim; defaults to [username]. */
    val sub: String? = null,
    val claims: Map<String, String> = emptyMap(),
    /** Multi-valued claims such as `roles` and `groups`. */
    val listClaims: Map<String, List<String>> = emptyMap(),
    val disabled: Boolean = false,
) {
    val subject: String get() = sub ?: username
}

/** An external party whose signed JWTs are accepted as RFC 7523 assertions. */
@Serializable
data class TrustedAssertionIssuer(
    val iss: String,
    /** JWK / JWK Set JSON used to verify RSA or EC assertions. */
    val publicJwk: String? = null,
    /** Shared secret for HS256 assertions (zero padded to 32 bytes, like core-auth does). */
    val hmacSecret: String? = null,
)

@Serializable
data class SigningConfig(
    val alg: SigningAlg = SigningAlg.RS256,
    val keyId: String = "lh-idp-1",
    /** Private JWK JSON (RSA or EC). Omit to generate an ephemeral key at start. */
    val privateJwk: String? = null,
    /** Same as [privateJwk] but read from a file (relative to the config file). */
    val privateJwkFile: String? = null,
    /** HS256 only. */
    val hmacSecret: String? = null,
)

@Serializable
data class IdpConfig(
    /** Defaults to `http://<host>:<port>`. A path (`http://x/realms/a`) makes every endpoint live under that prefix. */
    val issuer: String? = null,
    /** Always loopback in practice; the IdP issues tokens for anyone who can reach it. */
    val host: String = "127.0.0.1",
    val port: Int = 0,
    /**
     * Serve HTTPS (like the mock server's `tls:` block): `tls: {}` generates a self-signed certificate for this run, `cert` + `key`
     * (PEM, PKCS#8; relative to [MockIdp.start]'s `baseDir`) serve your own. The issuer and all endpoints then start with `https://`.
     */
    val tls: lh.mock.MockTlsDef? = null,
    val clients: List<IdpClient> = emptyList(),
    val users: List<IdpUser> = emptyList(),
    /** YAML file (`users:` list) read on every lookup when it changes; used in addition to [users]. */
    val usersFile: String? = null,
    /** scope → claims it releases. Merged over the built-in OIDC scopes. */
    val scopes: Map<String, List<String>> = emptyMap(),
    /** Rename claims on output (`roles: realm_roles`). */
    val claimMap: Map<String, String> = emptyMap(),
    /** User list-claims that always go into access tokens (resource servers usually want roles there). */
    val accessTokenClaims: List<String> = listOf("roles", "groups"),
    val accessTokenFormat: TokenFormat = TokenFormat.JWT,
    val signing: SigningConfig = SigningConfig(),
    val accessTokenTtlSec: Long = 3600,
    val idTokenTtlSec: Long = 3600,
    val refreshTokenTtlSec: Long = 86_400,
    val authCodeTtlSec: Long = 60,
    val deviceCodeTtlSec: Long = 600,
    val deviceIntervalSec: Long = 5,
    val sessionTtlSec: Long = 3600,
    /** Rotate refresh tokens on use; reuse of a rotated token revokes the whole grant family (RFC 9700 §4.14). */
    val refreshRotation: Boolean = false,
    /** Issue refresh tokens without `offline_access`. */
    val refreshWithoutOfflineAccess: Boolean = true,
    /** Put the scope's profile/email claims into the ID token too (not only /userinfo). */
    val idTokenIncludesClaims: Boolean = true,
    val requirePkce: Boolean = false,
    /** Skip the login page: the user is `login_hint` or [autoApproveUser] or the first user. */
    val autoApprove: Boolean = false,
    val autoApproveUser: String? = null,
    /** Device flow without a human: approve automatically on the Nth token poll (null = wait for the verification page). */
    val deviceApproveAfterPolls: Int? = null,
    /** Default `aud` for access tokens when the client sets none. */
    val audience: String? = null,
    val trustedAssertionIssuers: List<TrustedAssertionIssuer> = emptyList(),
    /** `Access-Control-Allow-Origin: *` on the JSON endpoints so browser apps can use the mock. */
    val cors: Boolean = true,
) {
    companion object {
        fun fromYaml(text: String): IdpConfig = LhYaml.decode(serializer(), text)

        /** Reads a config file. Relative `usersFile` / `privateJwkFile` paths are resolved against the file's directory. */
        fun load(path: Path): IdpConfig {
            val cfg = fromYaml(Files.readString(path))
            val dir = path.toAbsolutePath().parent
            return cfg.copy(
                usersFile = cfg.usersFile?.let { dir.resolve(it).toString() },
                signing = cfg.signing.copy(privateJwkFile = cfg.signing.privateJwkFile?.let { dir.resolve(it).toString() }),
            )
        }
    }

    fun toYaml(): String = LhYaml.encode(serializer(), this)
}

/** The users file format: `users: [ {username, password, claims…} ]`. */
@Serializable
internal data class UsersFile(val users: List<IdpUser> = emptyList())

/** Built-in OIDC scope → claim mapping (OIDC Core §5.4). */
internal val DEFAULT_SCOPE_CLAIMS: Map<String, List<String>> = mapOf(
    "openid" to emptyList(),
    "offline_access" to emptyList(),
    "profile" to listOf(
        "name", "family_name", "given_name", "middle_name", "nickname", "preferred_username", "profile", "picture",
        "website", "gender", "birthdate", "zoneinfo", "locale", "updated_at",
    ),
    "email" to listOf("email", "email_verified"),
    "phone" to listOf("phone_number", "phone_number_verified"),
    "address" to listOf("address"),
    "roles" to listOf("roles"),
    "groups" to listOf("groups"),
)
