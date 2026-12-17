# Code generation

Lighthouse generates four kinds of code from what a collection already knows. All of it is template based
(Mustache, under `modules/codegen/src/main/resources/templates/`), deterministic (same input, same bytes) and
**never contains secrets**: credentials appear as `{{placeholders}}` or environment variable names.

| What | Command | Desktop |
|---|---|---|
| A request as code (66 targets) | `lh gen snippet` | Request ▸ Generate code… (Ctrl+Shift+G), tree context menu, command palette |
| The OAuth definition of a collection | `lh gen oauth-definition` | Generate code… ▸ Client / server project ▸ Show OAuth definition |
| OAuth client project | `lh gen client` | Generate code… ▸ Client / server project |
| Resource server project | `lh gen server` | same |
| Identity provider configuration | `lh gen idp` | same |
| Infrastructure, API test suites and load tests (OpenAPI, k6, JMeter, Gatling, Playwright, pytest, JUnit, CI, Compose, Envoy, nginx) | `lh gen infra` | same |

`lh gen targets` lists every target. The full option list is in [cli.md](cli.md).

## Snippets

```sh
lh gen snippet ./my-collection --request "orders/Create order" --target curl
lh gen snippet ./my-collection --request orders/create-order --target python-requests --env dev -o create.py
```

* `--request` takes the file path (`orders/create-order`, with or without `.req.yaml`), `folder/Request name`, or just the
  request name when it is unique.
* The snippet is the request **as it would be sent**: collection and folder headers, query defaults, default body, base URL
  and inherited auth are applied; `{{variables}}` are resolved from the collection, the folders, the request and `--env`.
* A variable without a value stays `{{visible}}` so you can see what is still missing.
* Secret variables, passwords, tokens and API keys stay placeholders. `--include-secrets` inlines them; treat that output
  like a password.
* HTTP and GraphQL requests render with every HTTP target (a GraphQL request is sent as a JSON `POST`). gRPC, WebSocket and
  MQTT requests have their own targets: `grpcurl`, `websocat`, `wscat`, `mosquitto`. SQL requests have the `sql-*` targets
  (a complete small program per language: connect, bound parameters, iterate the rows, close; see
  [SQL requests: Code generation](sql.md#code-generation)). The dialog only lists the targets that apply to the open request.

All snippet targets are listed in the [target table](#all-targets) below.

In the desktop dialog the preview follows the open tab, unsaved edits included, and uses the active environment.

## The OAuth definition

`lh gen oauth-definition <collection> [-o oauth.definition.yaml] [--env E] [--openapi api.yaml]` reads every request's
effective OAuth 2.0 settings (collection, folder and request level) and writes one document: issuer and endpoints, grants,
clients, scopes, and which operation needs which scopes. Requests with auth `none` are listed as public operations.

* `--openapi` merges the security schemes and per-operation scopes of an OpenAPI 3 document.
* Client secrets are never written. Values that come from secret variables stay `{{placeholders}}`.
* The file is the input of the project generators, so it can be reviewed, edited and committed.

## Client, server and IdP projects

```sh
lh gen client ./my-collection      --target kotlin-okhttp     -o ./generated/client
lh gen server oauth.definition.yaml --target spring-boot-kotlin -o ./generated/server --option package=com.acme.orders
lh gen idp    oauth.definition.yaml --target keycloak          -o ./generated/idp
```

The source is a collection folder or an `oauth.definition.yaml`. `--collection <dir>` adds the collection's requests to a
definition source (the definition file keeps the OAuth settings, the folder supplies the requests), which is what the
typed clients, the test suites and the OpenAPI document below are built from.

| Kind | Targets | What you get |
|---|---|---|
| `client` | `kotlin-okhttp`, `kotlin-ktor`, `typescript`, `python`, `java`, `go`, `csharp`, `rust` | token acquisition for the configured grants, caching and refresh, an interceptor that attaches the token, and a typed function per collection request (see [Typed clients](#typed-clients)) |
| `server` | `spring-boot-kotlin`, `spring-boot-java`, `quarkus`, `micronaut`, `ktor`, `express`, `fastify`, `nestjs`, `fastapi`, `flask`, `aspnet-minimal`, `go-chi`, `axum` | JWT validation against the issuer's JWKS (issuer, audience, expiry, asymmetric algorithms only), scope and role guards per operation, a route stub per request, tests |
| `idp` | `keycloak`, `registration`, `auth0-terraform` | a Keycloak realm import, RFC 7591 client registration documents, Terraform for Auth0 (API with scopes, applications, client grants, roles; no secrets in the files) |
| `infra` | `openapi`, `k6`, `jmeter`, `gatling`, `playwright`, `pytest`, `junit-restassured`, `github-actions`, `gitlab-ci`, `docker-compose`, `envoy`, `nginx` | see [Infrastructure outputs](#infrastructure-outputs) |

### Typed clients

Every client target emits, next to the OAuth code, one typed function per request of the collection, grouped by folder
(`api.orders.listOrders(...)`, `Api.Orders.ListOrders(...)`; each language's own naming). Folder and request names become
identifiers; words that are keywords in some language get a trailing `_`.

* **Parameters.** `{{variable}}` placeholders in the URL path, query values and header values become arguments, `:name` path
  segments too; a literal value becomes the default. A JSON or text body is one argument. Secret-looking headers and query values
  are not generated. A request with auth `none` sends no token.
* **Response.** JSON responses come back parsed (`JsonElement`, `serde_json::Value`, `Map`, ...), anything else as text.
* **Base URL.** The origin of the collection's first absolute URL; every client takes it as a constructor argument or environment variable.
* **Tests.** Each client ships a test of the generated functions against an in-process stub server, next to the OAuth tests.
* **Regeneration.** Each function body sits in a `<lh:keep id=request-<folder>-<name>>` region; edits survive regeneration, a request
  that disappears from the collection leaves its region at the end of the file with a warning.

Without a collection (an `oauth.definition.yaml` only) the functions are derived from the definition's operations.

`--option key=value` (repeatable) sets target options such as the package name; each target's `target.yaml` lists them.

### Infrastructure outputs

`lh gen infra oauth.definition.yaml --target openapi -o ./generated/infra` (or a collection folder as the source) writes files
that are derived from the definition: its operations, scopes, issuer, JWKS and clients.

| Target | File | Notes |
|---|---|---|
| `openapi` | `openapi.yaml` | OpenAPI 3.1: `securitySchemes` (oauth2 flows for the grants in use, openIdConnect, bearer), per-operation `security` with the scopes (any one grants access), public operations get `security: []`. With a collection (`--collection` or a folder source) the operations also list the query and header parameters (defaults as `example`), the request body with its example, and the request's documentation as `description`. Response bodies are not part of a collection |
| `k6` | `k6/load-test.js` | gets a token with the client credentials grant (`OAUTH_CLIENT_ID`, `OAUTH_CLIENT_SECRET`) or uses `ACCESS_TOKEN`, calls every operation |
| `jmeter` | `jmeter/test-plan.jmx` | one HTTP sampler per request with the request's assertions as JMeter assertions; properties `API_BASE_URL`, `ACCESS_TOKEN`, `threads`, `loops` |
| `gatling` | `src/test/java/.../ApiSimulation.java`, `pom.xml` | Gatling (Java DSL) simulation, one `exec` per request with its assertions as checks; environment `API_BASE_URL`, `ACCESS_TOKEN`, `USERS` |
| `playwright` | `tests/api.spec.ts`, `playwright.config.ts`, `package.json` | `@playwright/test` API tests, one test per request grouped by folder |
| `pytest` | `tests/test_api.py` | pytest + httpx, one test per request |
| `junit-restassured` | `src/test/java/.../ApiTest.java`, `pom.xml` | JUnit 5 + REST Assured, one test per request |
| `github-actions` | `.github/workflows/lighthouse.yml` | runs `lh run` and uploads the reports; options `collection`, `environment`, `lh` |
| `gitlab-ci` | `.gitlab-ci.lighthouse.yml` | the same as a GitLab job with a JUnit report |
| `docker-compose` | `Dockerfile`, `docker-compose.yml` | the Lighthouse mock server and mock IdP; options `dist`, `mock`, `idpConfig` |
| `envoy` | `envoy/envoy-jwt.yaml` | `jwt_authn` (issuer, audience, JWKS) plus an RBAC filter per route checking the scope; options `cluster`, `idpHost` |
| `nginx` | `nginx/jwt.conf` | NGINX Plus `auth_jwt` (not available in open source nginx), issuer/audience/scope checks |

**Test suites from assertions.** `jmeter`, `gatling`, `playwright`, `pytest` and `junit-restassured` translate each request's
assertions: `status` (equals, not equals, `2xx` classes, comparisons, lists), `header`, `jsonpath` (simple name/index paths for the
code targets; any path for JMeter and Gatling), `body-contains`, `body` and `response-time` become the framework's own assertion.
An assertion with no equivalent (for example `schema`, a JSONPath filter in a code target) is **not dropped**: it becomes a comment
`TODO: assertion not translated: <the assertion>` in the test. A request without assertions checks that the status is below 400.
Path parameters are sent as `1`; query and header parameters only with their collection defaults; a bearer token comes from
`ACCESS_TOKEN`. Assertions sit in `<lh:keep>` regions (except JMeter, which is a single XML file that is replaced as a whole).

Postman, Bruno, Insomnia and curl exports of the whole collection already exist: `lh export` (see [cli.md](cli.md)). Keycloak,
client registration and Auth0 documents are the `idp` targets.

### Regeneration and protected regions

Generated files mark the places meant for your code:

```python
    # <lh:keep id=handler-list_orders>
    return {"operation": "listOrders"}
    # </lh:keep>
```

Running the same command again rewrites everything **except** the text between the markers. The command prints what happened:

```
  wrote      app/main.py
  unchanged  requirements.txt
server/fastapi -> ./generated/server: 1 file(s) written, 8 unchanged, 3 protected region(s) kept, 0 orphaned
```

* *written*: created or changed; *unchanged*: already identical (not touched, so timestamps and `git status` stay clean).
* *orphaned*: a region that exists in your file but no longer in the generated output (for example the request was deleted).
  Its content is kept at the end of the file and a warning names it; nothing you wrote is deleted.
* Text outside the markers is owned by the generator and is overwritten.
* Files the generator no longer produces are left alone.

## Your own templates

`--generators <dir>` (CLI) points at a directory laid out like the built-in one:

```
generators/
  snippet/my-curl/target.yaml  + *.mustache
  client/my-client/target.yaml + *.mustache
```

A target with the name of a built-in one replaces it; `extends: <built-in>` in `target.yaml` overrides single files.
`modules/codegen/README.md` documents the template context.

## Authentication in snippets

Snippets never hand-roll signing code. Where a well-known library signs the request (Digest, NTLM, AWS Signature v4, OAuth 1.0 HMAC-SHA1
header, Hawk) the snippet uses it; see the table in [auth.md](auth.md#import-export-and-snippets). All other combinations start with a
comment naming the scheme.

## All targets

The SQL targets are checked by `SqlSnippetToolchainTest`, which runs in the default `test` task and skips each check whose tool is missing.
For the other targets, "Syntax-checked" means the opt-in test (`./gradlew :codegen:test -Plh.codegen.verify=true`) parses the output with the real
toolchain when it is installed (the check is skipped, not failed, when the tool is missing). It never runs in the default
`test` task. "no" means no check exists for that target or no toolchain was available when this table was written: golden
files and an escaping test still cover it. "parse" means the syntax is parsed without resolving libraries.

### Request snippets

| id | Language | Kind | Syntax-checked |
|---|---|---|---|
| `curl`, `wget` | shell | HTTP | yes (`bash -n`, plus runs against an echo server) |
| `httpie` | shell | HTTP | yes (`bash -n`) |
| `raw-http` | HTTP | HTTP | no |
| `powershell`, `powershell-webrequest` | PowerShell | HTTP | yes (PowerShell parser) |
| `python-requests`, `python-httpx`, `python-aiohttp`, `python-http-client` | Python | HTTP | yes (`ast`; requests, httpx and http.client also run) |
| `javascript-fetch`, `javascript-node`, `javascript-axios`, `javascript-got`, `javascript-undici` | JavaScript | HTTP | yes (`node --check`; fetch and node also run) |
| `typescript-fetch` | TypeScript | HTTP | parse and type-check against the DOM `fetch` types when `tsc` is installed |
| `java-httpclient` | Java | HTTP | yes (`javac`, also runs) |
| `java-okhttp`, `java-apache-httpclient5`, `java-spring-restclient`, `java-spring-webclient` | Java | HTTP | parse (javac API) |
| `kotlin-httpclient` | Kotlin | HTTP | yes (`kotlinc`) |
| `kotlin-okhttp`, `kotlin-ktor` | Kotlin | HTTP | syntax only (`kotlinc`; errors about the missing libraries are ignored) |
| `csharp`, `csharp-restsharp` | C# | HTTP | syntax only when `dotnet` is installed (check written, not run where `dotnet` is missing) |
| `go`, `go-resty` | Go | HTTP | yes (`gofmt -e`; `go` also runs) |
| `rust-reqwest`, `rust-ureq` | Rust | HTTP | parse (`rustfmt`) |
| `php`, `php-guzzle` | PHP | HTTP | yes (`php -l`) |
| `ruby`, `ruby-faraday` | Ruby | HTTP | yes (`ruby -c`; `ruby` also runs) |
| `swift` | Swift | HTTP | when `swiftc` is installed (`swiftc -parse`) |
| `dart-http`, `dart-dio` | Dart | HTTP | when `dart` is installed (`dart format`) |
| `c-libcurl` | C | HTTP | yes when the libcurl headers are installed (`gcc -fsyntax-only`) |
| `cpp-cpr` | C++ | HTTP | no |
| `elixir-req`, `elixir-httpoison` | Elixir | HTTP | when `elixir` is installed (`Code.string_to_quoted!`) |
| `scala-sttp` | Scala | HTTP | when `scalac` is installed (`-Ystop-after:parser`) |
| `r-httr2` | R | HTTP | when `Rscript` is installed (`parse()`) |
| `perl-lwp` | Perl | HTTP | yes when LWP is installed (`perl -c`; also runs) |
| `lua` | Lua | HTTP | yes (`luac -p`) |
| `grpcurl` | shell | gRPC | yes (`bash -n`) |
| `websocat`, `wscat` | shell | WebSocket | yes (`bash -n`) |
| `mosquitto` | shell | MQTT | yes (`bash -n`) |
| `sql-java` | Java | SQL | yes (`javac`; also runs against H2) |
| `sql-kotlin` | Kotlin | SQL | yes (`kotlinc`, compiled) |
| `sql-scala` | Scala | SQL | no (no `scalac`) |
| `sql-python` | Python | SQL | yes (`py_compile`; the SQLite variant also runs) |
| `sql-python-sqlalchemy` | Python | SQL | yes (`py_compile`) |
| `sql-javascript` | JavaScript | SQL | yes (`node --check`) |
| `sql-typescript` | TypeScript | SQL | parse (`bun build` or `tsc` when installed) |
| `sql-csharp` | C# | SQL | no (no `dotnet`) |
| `sql-go` | Go | SQL | yes (`gofmt -e`) |
| `sql-php` | PHP | SQL | yes (`php -l`) |
| `sql-ruby` | Ruby | SQL | yes (`ruby -c`) |
| `sql-rust` | Rust | SQL | parse (`rustfmt`) |
| `sql-psql`, `sql-mysql`, `sql-sqlcmd`, `sql-sqlite3`, `sql-sqlplus` | shell | SQL (one database each) | yes (`sh -n`; the sqlite3 script also runs) |

### Projects

| kind/id | Language | What | Syntax-checked |
|---|---|---|---|
| `client/kotlin-okhttp`, `client/kotlin-ktor` | Kotlin | OAuth client + typed API | builds and runs its tests with Gradle when configured (`LH_VERIFY_GRADLE`) |
| `client/typescript` | TypeScript | OAuth client + typed API | `esbuild` parse; type-checked and run when `LH_VERIFY_NODE_MODULES` is set |
| `client/python` | Python | OAuth client + typed API | yes (`ast`; tests run when `requests` is installed) |
| `client/java` | Java | OAuth client + typed API | compiled and its JUnit tests run when `LH_VERIFY_JAVA_CLASSPATH` is set; otherwise javac parse |
| `client/go` | Go | OAuth client + typed API | `gofmt -e`; `go test` runs (needs only the standard library) |
| `client/rust` | Rust | OAuth client + typed API | `rustfmt` parse; `cargo test` runs when `cargo` and the crates are available |
| `client/csharp` | C# | OAuth client + typed API | no (no `dotnet`; only the project file is parsed as XML) |
| `server/spring-boot-kotlin`, `server/spring-boot-java`, `server/ktor` | Kotlin / Java | resource server | builds and runs its tests with Gradle when configured |
| `server/quarkus`, `server/micronaut` | Java | resource server | parse (javac API); not built (the frameworks are not available offline) |
| `server/nestjs` | TypeScript | resource server | parse (`esbuild`); not built or run |
| `server/axum` | Rust | resource server | parse (`rustfmt`); not built or run (the crates are not available offline) |
| `server/express` | TypeScript | resource server | type-checked and run when `LH_VERIFY_NODE_MODULES` is set |
| `server/fastify` | TypeScript | resource server | no |
| `server/fastapi` | Python | resource server | yes (`ast`; tests run when fastapi is installed) |
| `server/flask` | Python | resource server | yes (`ast`) |
| `server/aspnet-minimal` | C# | resource server | no (no `dotnet`) |
| `server/go-chi` | Go | resource server | yes (`gofmt -e`) |
| `idp/keycloak`, `idp/registration` | JSON | identity provider | yes (JSON parse) |
| `idp/auth0-terraform` | HCL | identity provider | no (no `terraform`) |
| `infra/openapi`, `infra/github-actions`, `infra/gitlab-ci`, `infra/docker-compose`, `infra/envoy` | YAML | infrastructure | when Python has PyYAML |
| `infra/k6` | JavaScript | load test | yes (`node --check`) |
| `infra/pytest` | Python | API tests | yes (`ast`); logic exercised against a stub server with shim `httpx`/`pytest` modules, not with the real packages |
| `infra/playwright` | TypeScript | API tests | parse (`esbuild`); not run |
| `infra/junit-restassured`, `infra/gatling` | Java | API tests / load test | parse (javac API); not built or run (REST Assured and Gatling are not available offline) |
| `infra/jmeter` | XML | load test | well-formed XML; not run (no JMeter) |
| `infra/nginx` | nginx | JWT enforcement | no |

Not generated yet: nothing from the original list is open. Not covered by any check: C# clients and the ASP.NET server (no `dotnet`
here), Terraform, JMeter/Gatling/Playwright/REST Assured execution, and running the Quarkus, Micronaut, NestJS and axum servers.
