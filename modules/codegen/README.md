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
snippets.targets()                                    // 66 targets: id, title, language, file name, protocol
snippets.targetsFor(request)                          // the ones that apply (HTTP/GraphQL: all HTTP targets; gRPC, WebSocket, MQTT, SQL: their own)
snippets.render(request, "python-requests", SnippetOptions(variables = env, secretNames = setOf("token")))
```

* `{{var}}` placeholders are resolved from `variables`; unknown ones stay visible.
* Secrets are hidden by default (`<token>`, `<redacted>`): variables named in `secretNames`, `secret: true` key/values and
  every credential typed in literally. `includeSecrets = true` is an explicit opt in.
* Targets: see the table in [docs/codegen.md](../../docs/codegen.md#all-targets). Escapers available to templates: `dq`, `kt`, `sq`,
  `php` (also Perl and Ruby), `sh`, `ps`, `dart`, `ex` (Elixir), `raw`, plus `xml` and `hcl` in the project generators (`Escapers`). Protocol targets (`grpcurl`, `websocat`, `wscat`, `mosquitto`) are
  built from `ProtocolSnippets`; a GraphQL request is converted to its HTTP POST.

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
| `client` | `kotlin-okhttp` `kotlin-ktor` `typescript` (browser PKCE + Node) `python` `java` `go` `csharp` `rust` (each also gets a typed function per collection request) |
| `server` | `spring-boot-kotlin` `spring-boot-java` `quarkus` `micronaut` `ktor` `express` `fastify` `nestjs` `fastapi` `flask` `aspnet-minimal` `go-chi` `axum` |
| `infra` | `openapi` `k6` `jmeter` `gatling` `playwright` `pytest` `junit-restassured` `github-actions` `gitlab-ci` `docker-compose` `envoy` `nginx` (context adds `pathItems`, `yq`, `nginxRegex`, `scopeRegexes`) |
| `idp` | `keycloak` (realm import, `${ENV}` secret placeholders) `registration` (RFC 7591 requests) `auth0-terraform` (Auth0 provider resources) |

* Client targets: token per configured grant (client credentials, authorization code + PKCE, device code, password),
  cache, refresh near expiry, OIDC discovery bootstrap, an interceptor/plugin/middleware that attaches the token, tests, README.
  Option `client=<id>` selects which client of the definition to generate for.
* Server targets: JWT validation against the issuer JWKS (cached), `iss`/`aud`/`exp`/`nbf`, asymmetric algorithms only,
  scope/role guards per operation, 401/403 `application/problem+json`, CORS, `GET /health`, tests with token fixtures.
* **Collection requests.** `CodeGen.run(kind, def, target, options, api)` takes an `ApiModel` (built from the collection by
  `ApiModel.fromRequests`, or by the CLI's `GenService.apiModel`); without it the model is derived from the definition's operations
  (`fromOperations`). `ApiContext` adds to the template context: `baseUrl`, `folders[]` (`ident`, `snake`, `pascal`, `className`,
  `requests[]`, `isRoot`), the flat `apiRequests[]` and `sample`. A request has `fn`/`fnSnake`/`fnPascal`, `method`, `path`,
  `pathSegments[]` (`literal` | `isParam`, `ident`), `pathParams`/`queryParams`/`headerParams` (`wire`, `ident`, `snake`, `pascal`,
  `hasDefault`, `default`), `args` (signature order), `hasBody`/`bodyJson`/`bodyText`/`bodyExample`/`bodyExampleJson`/`contentType`,
  `useToken` and `assertions.<pytest|junit|playwright|gatling|jmeter>[]` (`line`, `isComment`) produced by `AssertionCodegen`.
  `hasCollection` tells whether a real collection was given; `pathItems[].ops[]` then carry `req` for the OpenAPI target.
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
