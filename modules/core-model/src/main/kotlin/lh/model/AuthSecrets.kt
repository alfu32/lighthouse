package lh.model

/** Which fields of an [AuthSpec] are secret: their (resolved) values are masked in logs, reports and exports. */
object AuthSecrets {
    /** Secret field values as written (may still contain `{{variables}}`); blank values are skipped. */
    fun values(spec: AuthSpec): List<String> = when (spec) {
        AuthSpec.Inherit, AuthSpec.NoAuth -> emptyList()
        is AuthSpec.Basic -> listOf(spec.password)
        is AuthSpec.Bearer -> listOf(spec.token)
        is AuthSpec.ApiKey -> listOf(spec.value)
        is AuthSpec.OAuth2 -> SECRET_OAUTH2_KEYS.mapNotNull { spec.config[it] }
        is AuthSpec.Digest -> listOf(spec.password)
        is AuthSpec.AwsV4 -> listOf(spec.secretKey, spec.sessionToken)
        is AuthSpec.OAuth1 -> listOf(spec.consumerSecret, spec.tokenSecret, spec.privateKey)
        is AuthSpec.Ntlm -> listOf(spec.password)
        is AuthSpec.Hawk -> listOf(spec.key)
        is AuthSpec.EdgeGrid -> listOf(spec.clientSecret, spec.accessToken)
        is AuthSpec.Asap -> listOf(spec.privateKey)
    }.filter { it.isNotBlank() }

    /** Names of the secret fields, for editors (masked input) and exporters. */
    fun fieldNames(spec: AuthSpec): Set<String> = when (spec) {
        AuthSpec.Inherit, AuthSpec.NoAuth -> emptySet()
        is AuthSpec.Basic, is AuthSpec.Digest, is AuthSpec.Ntlm -> setOf("password")
        is AuthSpec.Bearer -> setOf("token")
        is AuthSpec.ApiKey -> setOf("value")
        is AuthSpec.OAuth2 -> SECRET_OAUTH2_KEYS
        is AuthSpec.AwsV4 -> setOf("secretKey", "sessionToken")
        is AuthSpec.OAuth1 -> setOf("consumerSecret", "tokenSecret", "privateKey")
        is AuthSpec.Hawk -> setOf("key")
        is AuthSpec.EdgeGrid -> setOf("clientSecret", "accessToken")
        is AuthSpec.Asap -> setOf("privateKey")
    }

    val SECRET_OAUTH2_KEYS: Set<String> = setOf("client_secret", "password", "access_token", "refresh_token", "assertion", "private_key", "client_assertion_key")
}
