package lh.codegen

import lh.model.AuthSpec
import lh.model.Body
import lh.model.HttpOptions
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.MultipartPart
import lh.model.Request

/** Requests used by the snippet golden tests and the cross-language conformance run. */
object SnippetScenarios {
    class Scenario(val id: String, val request: Request, val options: SnippetOptions = SnippetOptions(), val conformance: Boolean = true)

    const val JSON_BODY = "{\n  \"name\": \"Ada \\\"Lovelace\\\"\",\n  \"price\": \"\$5\",\n  \"note\": \"café ✓\",\n  \"path\": \"C:\\\\tmp\"\n}"

    fun all(filePath: String = "/tmp/lh-upload.txt", baseUrl: String = "https://api.example.com"): List<Scenario> {
        val vars = mapOf("baseUrl" to baseUrl, "token" to "tok-123", "user" to "ada", "pw" to "pw-456", "key" to "key-789")
        val base = SnippetOptions(variables = vars, includeSecrets = true)
        fun req(name: String, http: HttpSpec, auth: AuthSpec = AuthSpec.NoAuth) = Request(name = name, http = http, auth = auth)
        return listOf(
            Scenario("get-simple", req("simple", HttpSpec(method = "GET", url = "{{baseUrl}}/ping", headers = listOf(KeyValue("X-Trace", "abc")))), base),
            Scenario(
                "get-query-path",
                req(
                    "query", HttpSpec(
                        method = "GET", url = "{{baseUrl}}/users/:id", pathParams = listOf(KeyValue("id", "42")),
                        query = listOf(KeyValue("a", "1"), KeyValue("b", "two words"), KeyValue("c", "é&=x"), KeyValue("off", "no", enabled = false)),
                    ),
                ),
                base,
            ),
            Scenario(
                "post-json-bearer",
                req(
                    "json", HttpSpec(method = "POST", url = "{{baseUrl}}/orders", headers = listOf(KeyValue("X-Custom", "v1")), body = Body.Text("application/json", JSON_BODY)),
                    AuthSpec.Bearer("{{token}}"),
                ),
                base,
            ),
            Scenario(
                "post-form",
                req("form", HttpSpec(method = "POST", url = "{{baseUrl}}/login", body = Body.Form(listOf(KeyValue("a", "1"), KeyValue("b", "x y&z"), KeyValue("c", "é"))))),
                base,
            ),
            Scenario(
                "multipart",
                req(
                    "multipart", HttpSpec(
                        method = "POST", url = "{{baseUrl}}/upload",
                        body = Body.Multipart(listOf(MultipartPart("title", value = "hello"), MultipartPart("file", filePath = filePath, contentType = "text/plain"))),
                    ),
                ),
                base,
            ),
            Scenario("put-file", req("file", HttpSpec(method = "PUT", url = "{{baseUrl}}/blob", body = Body.File(filePath), headers = listOf(KeyValue("Content-Type", "text/plain")))), base),
            Scenario("basic-auth", req("basic", HttpSpec(method = "GET", url = "{{baseUrl}}/secure"), AuthSpec.Basic("{{user}}", "{{pw}}")), base),
            Scenario("apikey-query", req("apikey", HttpSpec(method = "GET", url = "{{baseUrl}}/data"), AuthSpec.ApiKey("api_key", "{{key}}", "query")), base),
            Scenario("apikey-header", req("apikey-h", HttpSpec(method = "GET", url = "{{baseUrl}}/data"), AuthSpec.ApiKey("X-Api-Key", "{{key}}")), base),
            Scenario("delete-no-body", req("delete", HttpSpec(method = "DELETE", url = "{{baseUrl}}/orders/7")), base),
            Scenario("patch-text", req("patch", HttpSpec(method = "PATCH", url = "{{baseUrl}}/orders/7", body = Body.Text("text/plain", "line1\nline2 'quoted' \$HOME `tick`"))), base),
            // golden only from here on (they need TLS, redirects or placeholders that cannot run)
            Scenario(
                "flags",
                req("flags", HttpSpec(method = "GET", url = "{{baseUrl}}/slow", options = HttpOptions(verifyTls = false, followRedirects = false, timeoutMs = 2500))),
                base, conformance = false,
            ),
            Scenario("unresolved", req("unresolved", HttpSpec(method = "GET", url = "{{baseUrl}}/x/{{id}}", headers = listOf(KeyValue("X-Env", "{{env}}")))), SnippetOptions(variables = mapOf("baseUrl" to baseUrl)), conformance = false),
            Scenario(
                "secrets-hidden",
                req(
                    "secrets", HttpSpec(method = "GET", url = "{{baseUrl}}/s", headers = listOf(KeyValue("X-Secret", "shh", secret = true), KeyValue("X-Ref", "{{token}}"))),
                    AuthSpec.Bearer("literal-secret-token"),
                ),
                SnippetOptions(variables = vars, secretNames = setOf("token")), conformance = false,
            ),
            Scenario(
                "oauth2",
                req("oauth", HttpSpec(method = "GET", url = "{{baseUrl}}/me"), AuthSpec.OAuth2(mapOf("grant_type" to "client_credentials", "client_secret" to "never-shown", "token_header_prefix" to "Bearer"))),
                base, conformance = false,
            ),
        )
    }
}
