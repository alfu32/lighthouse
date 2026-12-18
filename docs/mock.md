# Mock servers

Three things can be served locally, all bound to `127.0.0.1` unless you say otherwise:

1. a **mock definition** (`*.mock.yaml`): routes, templates, sequences, scenarios, faults, JS handlers;
2. the **saved examples** of a collection, or the documented responses of an OpenAPI / Postman / Insomnia file;
3. a **mock identity provider** (OAuth 2.0 / OpenID Connect).

Every option is listed in [cli.md](cli.md). In the desktop app the same things live in the *Mock servers* view.

## Mock definitions

```yaml
format: 1
name: orders-api
port: 8089            # 0 = pick a free port
routes:
  - match: { method: GET, path: /orders/{id} }
    response:
      headers: { Content-Type: application/json }
      body: '{"id": "{{request.path.id}}"}'
  - match: { method: POST, path: /orders, body: { json: { "$.qty": "re:[1-9]\\d*" } } }
    responses: [ { status: 201 }, { status: 409 } ]   # one per hit; sequence: last | cycle
  - match: { path: /flaky }
    response: { fault: reset }                        # reset | empty | timeout | malformed
fallback: { status: 404, body: '{"error":"no route"}' }
```

```sh
lh mock run orders.mock.yaml          # foreground, one log line per request, hot reload on save, Ctrl+C stops
lh mock start orders.mock.yaml        # background (a detached JVM of this application)
lh mock status | lh mock logs orders-api -f | lh mock stop orders-api
lh run ./collection --with-mock orders.mock.yaml     # started before the run, stopped after; URL is {{mockUrl}}
```

`--port N` and `--name X` override the file for one run (hot reload is off while overrides are in effect).

## Saved examples

An **example** is a saved response of a request: a name, the status, the response headers, the body text and the content type.
Examples are stored next to the request, in `<request>.examples.yaml` (for `list-users.req.yaml`: `list-users.examples.yaml`), so
they are part of the collection folder and of Git. They move, copy and delete together with the request. Imports (Postman,
Insomnia, OpenAPI, HAR) create them too.

![The Examples tab of a request](../modules/app-desktop/docs/examples-tab.png)

In the desktop app:

* The response panel has an **Examples** tab, titled `Examples (n)` when the request has n examples. It is there before the
  request was ever sent; opening a request that has examples shows them. The list is on the left (name, status, content type),
  the selected example on the right, read-only: body in the same viewer as a response, and its headers. A request with examples
  shows `n ex.` after its name in the collection tree.
* **Save as example…** next to the status line of a response (or **Save response as example…** in the Examples tab) asks for a
  name (default `200 OK`) and saves the response. A name that is already taken becomes `200 OK (2)`, `200 OK (3)` and so on.
* **Rename…** (F2 in the list) and **Delete** (Delete key; asks first) change the selected example. Deleting the last one
  removes the file.
* Every change is written at once. Examples are not part of the request's unsaved edits (the tab is not marked as changed, Save does not touch
  them). A file changed from outside (a `git pull`, an import) is read again when the tab is brought forward and when the
  collection reloads.

What is saved: the status, the response headers, the body as text and the content type. `Content-Length`, `Content-Encoding`,
`Transfer-Encoding`, `Connection` and `Keep-Alive` are left out because the body is stored decoded. The checkbox **Leave out
Set-Cookie headers** in the save dialog is on by default; cookies often carry session tokens. The examples file can end up in Git:
check a response for secrets (tokens in the body, ids, personal data) before saving it.

Limits: only text bodies up to 1 MiB can be saved (a binary body, a larger one, or one the app showed truncated is refused with a
message), the request must already be saved in a collection, and examples exist for HTTP-style responses only (the Examples tab
is not part of the WebSocket, SSE, gRPC, SQL and other protocol panels).

Examples are used by **Mock from examples** (below) and by the HAR export (one entry per example).

## Mocks from saved examples and from OpenAPI

```sh
lh mock run ./my-collection --from-examples
lh mock run openapi.yaml    --from-examples --port 8080
lh mock generate ./my-collection -o my.mock.yaml     # the same mock as a file you can edit
```

In the desktop app the Mocks view has **Mock from examples…**: *From this collection's saved examples*, or *From a file
(OpenAPI, Postman, Insomnia)…*. It runs the same code as `lh mock generate` (`lh.mock.ExampleCollections`) and writes
`mocks/<name>-examples.mock.yaml` into the open collection (never over an existing file; a second run adds `-2`), then lists
and selects it. What was left out (requests without examples) is mentioned in the message line.

* Every HTTP request that has at least one saved example becomes a route; requests without examples are listed as notes.
* The path is the request URL without scheme, host and base-URL variable. `:id`, `{id}` and `{{id}}` segments match anything;
  a literal path (`/pets/mine`) wins over a parameterized one (`/pets/{id}`).
* The **first** example is the default answer. Choose another one per call:

  | Header | Selects |
  |---|---|
  | `X-Mock-Example: <example name>` or `Prefer: example=<name>` | the example with that name |
  | `X-Mock-Status: 404` or `Prefer: code=404` | the first example with that status |

* Bodies are served exactly as saved (no templating). `Content-Length`/`Transfer-Encoding` of the saved response are recomputed.
* For an **OpenAPI 3** document each documented response is an example: its `example`, the first of `examples`, or a sample
  generated from the schema (`example`/`default`/`enum` values, otherwise type-shaped placeholders). A response with several
  named `examples` yields one example each. The same importer is behind `lh import openapi.yaml -o ./collection`, which
  also stores those examples in the collection.

OpenAPI import limits (each is reported, nothing is dropped silently): external `$ref`s are not followed; callbacks, links,
webhooks and cookie parameters are not imported; Swagger 2.0 is rejected; of several security alternatives the first one
Lighthouse can express is used; in YAML, a quoted scalar that looks like a number (`"12345"`) is read as a number.

## HTTPS

```yaml
name: secure-api
tls: {}                                             # self-signed certificate generated at start
# tls: { cert: certs/server.pem, key: certs/server.key }   # your PEM chain + unencrypted PKCS#8 key
# tls: { hosts: [api.local] }                              # extra names for the generated certificate
```

or on the command line, for any mock: `--tls`, or `--tls-cert server.pem --tls-key server.key`.

* The generated certificate is valid for `localhost`, `127.0.0.1`, `::1`, the bind host and `hosts`, for one year, and is new
  on every start (it survives hot reloads). It is created in memory with the JDK only; no key is written to disk.
* A client rejects it until told otherwise, which is the point: it lets you exercise certificate trust locally.
  `--export-cert mock.pem` writes the served certificate so it can be added to a collection's or the application's trusted
  certificates (`lh tls add mock.pem`); `lh tls trust HOST:PORT` does both steps against the running mock, and
  `lh run --insecure` skips verification for one run. See [tls.md](tls.md).
* Keys in the legacy `BEGIN RSA PRIVATE KEY` format or encrypted keys are refused with a message that says how to proceed.

## TCP and UDP mocks: server-role sessions

A negotiation session with `role: server` is a mock of a TCP/UDP peer (SMTP greeting, a binary handshake, a misbehaving device).
`lh mock run|start <file>` and the desktop Mocks view serve it like any other mock (`lh mock status|logs|stop`, hot reload,
one log entry per client), with fault-injection steps (`delay`, `drop`, `garbage`, `truncate`, `slow-write`). The file is a
session request (`protocol: session`) or a `*.mock.yaml` with a `session:` block instead of `routes:`. See
[negotiation.md](negotiation.md#server-role-sessions-as-mocks).

## Mock identity provider

```yaml
# idp.yaml
autoApprove: true            # no login page: authorization requests are approved as autoApproveUser
autoApproveUser: alice
clients:
  - id: svc
    secret: svc-secret       # confidential client (client_secret_basic)
  - id: app                  # public client
    redirectUris: [ "http://127.0.0.1/callback" ]   # loopback without a port matches any port
users:
  - username: alice
    password: wonderland
    claims: { email: alice@example.test }
    listClaims: { roles: [admin] }
```

```sh
lh mock idp --config idp.yaml             # prints every endpoint, serves until Ctrl+C, logs each request
lh mock idp --config idp.yaml --detach    # background; shows up in `lh mock status`, stop with `lh mock stop idp`
lh mock idp                               # defaults: any client id is accepted, no users
lh mock idp --tls --export-cert idp.pem   # HTTPS with a generated self-signed certificate; clients trust idp.pem (lh run --cacert idp.pem)
lh mock idp --tls-cert c.pem --tls-key k.pem   # HTTPS with your own certificate (PKCS#8 key); issuer and endpoints become https://
```

It implements discovery, JWKS, authorization code (+PKCE), client credentials, password, refresh, device authorization, JWT
bearer, token exchange, userinfo, introspection, revocation and logout. Everything is in memory: stop it and every token it
issued is void. It is a test tool; do not expose it to a network.

### Running a collection against it

```sh
lh run ./my-collection --with-idp idp.yaml
# HTTPS IdP: put `tls: { cert: idp-cert.pem, key: idp-key.pem }` in idp.yaml (paths relative to it) and add --cacert idp-cert.pem
```

starts the provider before the run and stops it afterwards. The collection reaches it through variables:

| Variable | |
|---|---|
| `{{idp.issuer}}`, `{{idp.url}}` | issuer / base URL (use `issuer` in an OAuth config to rely on discovery) |
| `{{idp.token_url}}`, `{{idp.authorization_url}}`, `{{idp.device_authorization_url}}` | grant endpoints |
| `{{idp.userinfo_url}}`, `{{idp.jwks_url}}`, `{{idp.introspection_url}}`, `{{idp.revocation_url}}`, `{{idp.discovery_url}}`, `{{idp.end_session_url}}` | the rest |

With `autoApprove: true` the authorization-code flow completes without a browser: the runner follows the redirect itself
when (and only when) the authorization URL belongs to the IdP it started. With `autoApprove: false` an interactive grant
waits for a person, and `lh run` says so at start.

### In the desktop app

*Mock servers ▸ Mock IdP*: choose a config file (or none), Start/Stop, the endpoint list with *Copy URL*, the live request
log, and *Device approvals* where pending device codes are approved or denied.

## Reports and parallel runs (`lh run`)

* `--reporter tap` writes TAP 13 (`lh-report.tap`): one test point per assertion, a failing point per request error.
* `--reporter github` writes GitHub Actions annotations (`lh-report.txt`): one `::error` per failure and a summary line;
  `cat` it in a workflow step.
* Reporters can be repeated or comma separated: `--reporter console,junit,tap`.
* `--parallel N` runs the **top-level folders** of the collection concurrently on N workers. Inside a folder the order and
  the variables set by scripts behave exactly as in a sequential run; a variable set by a script in one folder is not
  visible in another. Requests at the collection root form one group. Cookies and OAuth tokens are shared. `--bail` stops
  the folder that failed. The report is always in collection order, whatever finished first.
