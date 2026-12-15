package lh.codegen

import lh.model.AuthSpec
import lh.model.HttpSpec
import lh.model.Request

/** A collection with two OAuth2 requests (and a secret that must never reach generated output). */
object Fixtures {
    const val SECRET = "s3cr3t-DO-NOT-LEAK-9f2a"

    fun oauth(vararg extra: Pair<String, String>) = AuthSpec.OAuth2(
        mapOf(
            "grant_type" to "authorization_code", "authorization_url" to "https://idp.example.com/realms/demo/protocol/openid-connect/auth",
            "access_token_url" to "https://idp.example.com/realms/demo/protocol/openid-connect/token",
            "issuer" to "https://idp.example.com/realms/demo", "client_id" to "orders-web", "client_secret" to SECRET,
            "scope" to "orders.read orders.write openid", "redirect_uri" to "http://127.0.0.1:8765/callback", "pkce" to "S256",
            "audience" to "orders-api",
        ) + extra,
    )

    fun requests(): List<Request> = listOf(
        Request(name = "List orders", http = HttpSpec(method = "GET", url = "{{baseUrl}}/orders"), auth = oauth()),
        Request(name = "Get order", http = HttpSpec(method = "GET", url = "{{baseUrl}}/orders/:id"), auth = oauth("scope" to "orders.read")),
        Request(name = "Create order", http = HttpSpec(method = "POST", url = "{{baseUrl}}/orders"), auth = oauth("scope" to "orders.write")),
        Request(
            name = "Batch job",
            http = HttpSpec(method = "POST", url = "{{baseUrl}}/jobs"),
            auth = AuthSpec.OAuth2(mapOf("grant_type" to "client_credentials", "access_token_url" to "https://idp.example.com/realms/demo/protocol/openid-connect/token", "client_id" to "batch", "client_secret" to SECRET, "scope" to "jobs.run", "issuer" to "https://idp.example.com/realms/demo")),
        ),
        Request(name = "Health", http = HttpSpec(method = "GET", url = "{{baseUrl}}/health"), auth = AuthSpec.NoAuth),
    )

    /** Second shape: confidential machine client posting its secret in the body, token in the query string, plus a device-code CLI. */
    fun m2mRequests(): List<Request> = listOf(
        Request(
            name = "Export", http = HttpSpec(method = "GET", url = "https://api.example.com/export/:kind"),
            auth = AuthSpec.OAuth2(
                mapOf(
                    "grant_type" to "client_credentials", "access_token_url" to "https://login.example.com/oauth/token", "client_id" to "svc", "client_secret" to SECRET,
                    "scope" to "export:read export:write", "client_auth_method" to "client_secret_post", "token_placement" to "query", "token_query_param" to "access_token",
                ),
            ),
        ),
        Request(
            name = "Admin", http = HttpSpec(method = "DELETE", url = "https://api.example.com/admin/cache"),
            auth = AuthSpec.OAuth2(
                mapOf(
                    "grant_type" to "device_code", "access_token_url" to "https://login.example.com/oauth/token", "device_authorization_url" to "https://login.example.com/oauth/device",
                    "client_id" to "cli", "scope" to "admin", "token_placement" to "query", "token_query_param" to "access_token",
                ),
            ),
        ),
    )

    val m2m: OAuthDefinition by lazy { DefinitionExtractor.fromRequests("export-api", m2mRequests()).definition }

    val definition: OAuthDefinition by lazy { DefinitionExtractor.fromRequests("orders", requests(), variables = mapOf("baseUrl" to "https://api.example.com")).definition }
}
