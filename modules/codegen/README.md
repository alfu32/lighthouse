# codegen

Code generation for Lighthouse (FR-GEN-S1, FR-GEN-O1..O8): request snippets, the normalized OAuth definition, and
client / resource-server / identity-provider generators driven by it.

```
Request ──Snippets──────────────────────────────▶ cURL, Kotlin, Java, JS, Python, Go, C#, PHP, Ruby, Rust, Swift, ...
collection ──DefinitionExtractor──▶ OAuthDefinition ──CodeGen──▶ client/* | server/* | idp/*   (+ oauth.definition.yaml)
```

## Request snippets

```kotlin
val snippets = Snippets(userGeneratorsDir)            // dir is optional
snippets.targets()                                    // 17 targets: id, title, language, file name
snippets.render(request, "python-requests", SnippetOptions(variables = env, secretNames = setOf("token")))
```

* `{{var}}` placeholders are resolved from `variables`; unknown ones stay visible.
* Secrets are hidden by default (`<token>`, `<redacted>`): variables named in `secretNames`, `secret: true` key/values and
  every credential typed in literally. `includeSecrets = true` is an explicit opt in.
* Targets: `curl wget powershell kotlin-okhttp kotlin-ktor java-httpclient javascript-fetch javascript-axios javascript-node
  python-requests python-httpx go csharp php ruby rust-reqwest swift`.

## OAuth definition (T2.19.1)

`DefinitionExtractor.fromRequests(name, requests, inheritedAuth, variables)` turns the `AuthSpec.OAuth2.config` keys of a
collection (snake_case vocabulary of `lh.runner.OAuthConfigMapper`) into an `OAuthDefinition`: issuer and endpoints,
grants, clients (auth method, PKCE, redirect URIs, scopes), the API scope catalog and per-operation security.
`mergeOpenApi(def, text)` adds OpenAPI `securitySchemes` and per-operation `security`. `def.toYaml()` is
`oauth.definition.yaml`: deterministic, **never contains secrets**, safe to commit and to edit by hand.

Operation scopes are a heuristic (the non-OIDC scopes the collection requests for that request); a server accepts a token
holding **any one** of them. Tighten them in the YAML.

## Generators (T2.19.2 .. T2.19.4)

```kotlin
val gen = CodeGen(userGeneratorsDir)
gen.client(def, "python", mapOf("client" to "orders-web")).writeTo(outDir)   // returns diagnostics
gen.server(def, "fastapi").writeTo(outDir)
gen.idp(def, "keycloak").writeTo(outDir)
```

| kind | targets |
|------|---------|
| `client` | `kotlin-okhttp` `kotlin-ktor` `typescript` (browser PKCE + Node) `python` |
| `server` | `spring-boot-kotlin` `ktor` `express` `fastapi` |
| `idp` | `keycloak` (realm import, `${ENV}` secret placeholders) `registration` (RFC 7591 requests) |

* Client targets: token per configured grant (client credentials, authorization code + PKCE, device code, password),
  cache, refresh near expiry, OIDC discovery bootstrap, an interceptor/plugin/middleware that attaches the token, tests, README.
  Option `client=<id>` selects which client of the definition to generate for.
* Server targets: JWT validation against the issuer JWKS (cached), `iss`/`aud`/`exp`/`nbf`, asymmetric algorithms only,
  scope/role guards per operation, 401/403 `application/problem+json`, CORS, `GET /health`, tests with token fixtures.
* **Deterministic**: same input gives the same bytes (sorted trees, LF, no timestamps).
* **No secrets**: client secrets are only referenced as environment variable names.
* **Protected regions**: `// <lh:keep id=handler-getOrders> ... // </lh:keep>` blocks survive regeneration; a region whose
  operation disappeared is appended to the file and reported.

### Extending

Templates are [JMustache](https://github.com/samskivert/jmustache) (BSD). A built-in target is
`src/main/resources/templates/<kind>/<name>/target.yaml` + `*.mustache` (registered in `templates/targets.txt`).
A user directory `generators/<kind>/<name>/` is layered on top: same-named templates override built-in ones, and a new
`target.yaml` may `extends: client/python` to reuse a built-in target's files.

```yaml
name: mine
kind: client
extends: client/python
files:
  - { template: README.md.mustache, output: README.md }
```

## Tests and verification

`gradle :codegen:test` runs the unit and golden tests (`src/test/resources/golden`, refresh with `-Plh.codegen.update=true`
and review the diff). The golden files only prove *stability*; correctness is checked by running the generated code:

`gradle :codegen:test -Plh.codegen.verify=true` additionally

* runs every snippet with the real tools against a local echo server and compares what each language sent (method, path+query,
  headers, body), and syntax checks them (`bash -n`, python `ast`, `node --check`, `php -l`, `ruby -c`, `gofmt -e`, `javac`,
  PowerShell parser, `rustfmt`);
* runs the generated Python and TypeScript projects' own tests (`LH_VERIFY_PYTHON`, `LH_VERIFY_NODE_MODULES`);
* builds and tests the generated Kotlin projects with Gradle (`LH_VERIFY_GRADLE`, `LH_VERIFY_GRADLE_JAVA_HOME` = JDK 21).

Whatever is not installed is skipped and printed, never silently counted as verified. Not verifiable offline here:
C# and Swift snippets (golden only), PHP snippets (syntax only when PHP has no cURL extension), Rust (syntax only).
