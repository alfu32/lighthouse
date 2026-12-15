package lh.codegen

import lh.model.Assertion
import lh.model.AuthSpec
import lh.model.Body
import lh.model.KeyValue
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

    /** The collection's requests with folders, parameters, bodies and assertions (typed clients, tests, OpenAPI). */
    val api: ApiModel by lazy {
        fun e(folder: String, r: Request) = ApiModel.Entry(folder, r)
        ApiModel.fromRequests(
            listOf(
                e("orders", Request(
                    name = "List orders", auth = oauth(),
                    http = HttpSpec(
                        method = "GET", url = "{{baseUrl}}/orders",
                        query = listOf(KeyValue("status", "{{status}}"), KeyValue("limit", "20"), KeyValue("token", "hunter2", secret = true)),
                        headers = listOf(KeyValue("X-Trace", "{{trace}}"), KeyValue("Accept", "application/json")),
                    ),
                    assertions = listOf(
                        Assertion("status", op = "eq", value = "200"),
                        Assertion("header", path = "Content-Type", op = "contains", value = "json"),
                        Assertion("jsonpath", path = "$.items[0].id", op = "exists"),
                        Assertion("jsonpath", path = "$.total", op = "gt", value = "0"),
                        Assertion("jsonpath", path = "$.items[?(@.price > 10)].id", op = "exists"),
                        Assertion("body-contains", value = "\"items\""),
                        Assertion("schema", value = "{\"type\":\"object\"}"),
                    ),
                )),
                e("orders", Request(
                    name = "Get order", auth = oauth("scope" to "orders.read"), http = HttpSpec(method = "GET", url = "{{baseUrl}}/orders/:id"),
                    assertions = listOf(Assertion("status", op = "eq", value = "2xx"), Assertion("jsonpath", path = "$.status", op = "eq", value = "open"), Assertion("jsonpath", path = "$.id", op = "eq", value = "7")),
                )),
                e("orders", Request(
                    name = "Create order", auth = oauth("scope" to "orders.write"),
                    http = HttpSpec(method = "POST", url = "{{baseUrl}}/orders", body = Body.Text("application/json", "{\"sku\": \"A-1\", \"qty\": 2, \"note\": \"say \\\"hi\\\" \\u00e9\"}")),
                    assertions = listOf(Assertion("status", op = "eq", value = "201"), Assertion("response-time", op = "lt", value = "800")),
                )),
                e("jobs/nightly", Request(
                    name = "Batch job", auth = AuthSpec.OAuth2(mapOf("grant_type" to "client_credentials", "access_token_url" to "https://idp.example.com/realms/demo/protocol/openid-connect/token", "client_id" to "batch", "scope" to "jobs.run")),
                    http = HttpSpec(method = "POST", url = "{{baseUrl}}/jobs/{{queue}}/run", body = Body.Text("text/plain", "run it")),
                )),
                e("", Request(name = "Health", http = HttpSpec(method = "GET", url = "{{baseUrl}}/health"), auth = AuthSpec.NoAuth, assertions = listOf(Assertion("status", op = "eq", value = "200")))),
                e("", Request(name = "Type", http = HttpSpec(method = "GET", url = "{{baseUrl}}/types/:class", query = listOf(KeyValue("class", "{{class}}"), KeyValue("in", "x"))), auth = AuthSpec.NoAuth)),
            ),
            variables = mapOf("baseUrl" to "https://api.example.com"),
        )
    }
}
