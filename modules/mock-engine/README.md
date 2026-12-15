# mock-engine

HTTP mock servers for Lighthouse (FR-MOCK-01..03, 07, 08). Headless: no AWT/Swing dependency, so the
same code serves the GUI mock panel and `lh mock` offscreen.

## Public surface (package `lh.mock`)

| Type | Role |
|---|---|
| `MockDef` / `MockLoader` | `*.mock.yaml` model, parser, validator (all problems reported at once, with line:column for YAML errors) |
| `MockManager` | start/stop/reload/reset/status of many mocks, hot reload (file watcher, 150 ms debounce), port-conflict diagnostics, `events` flow |
| `MockRuntime` | transport-agnostic brain (a `WireHandler`): matching, templating, sequences, scenarios, state, JS handlers |
| `RequestLog` | bounded log: `entries` (StateFlow snapshot) and `events` (SharedFlow), `matched` flag, faults |
| `MockHttpServer` / `MockHttpServerFactory` | transport seam; default `RawHttpServer` (HTTP/1.1, virtual threads). Swap for Ktor/Netty to add TLS/HTTP2 |

## File format

```yaml
format: 1
name: orders-api            # unique per manager, no whitespace
host: 127.0.0.1             # loopback by default; 0.0.0.0 exposes the mock (callers should warn)
port: 0                     # 0 = automatic free port
state: { greeting: hello }  # initial key/value state
routes:
  - name: get-order
    priority: 0             # higher wins, ties keep file order
    match:
      method: GET           # GET | "GET|POST" | "*"
      path: "/orders/{id}"  # {id} one segment, {rest*} the rest, * one segment, ** anything
      query:   { expand: "*" }          # "v" exact | "re:regex" full match | "*" present | "!" absent
      headers: { X-Mode: "re:a|b" }
      body: { json: { "$.user.role": "admin" }, contains: "x", regex: "y", equals: "z" }
    response:
      status: 200
      headers: { X-Id: "{{request.path.id}}" }
      body: '{"id":"{{request.path.id}}"}'     # or bodyFile: file.json (re-read per request)
      delayMs: 100          # + delayMaxMs for a random delay
      fault: reset          # reset | empty | timeout | malformed
  - match: { path: /seq }
    sequence: last          # last (default) | cycle
    responses: [ { body: one }, { body: two } ]
  - match: { method: POST, path: /cart }
    scenario: { name: cart, requiredState: Started, newState: Filled }
    set: { lastCart: "{{request.body.json.id}}" }  # templated writes to mock state
    response: { status: 201 }
  - match: { path: /dyn }
    handler: |              # or handlerFile: h.js ; a single function expression
      async (req, ctx) => {
        const n = (ctx.state.get('n') || 0) + 1; ctx.state.set('n', n);
        return { status: 200, headers: {}, body: { n } };   // also: delayMs, fault
      }
fallback: { status: 404, body: nope }   # optional; default is a 404 JSON
```

**YAML gotcha:** inside a flow mapping `{ ... }` a path containing braces must be quoted
(`path: "/orders/{id}"`); the loader reports the exact line and column when it is not.

### Templates

`{{request.method|url|path|body|host|ip}}`, `{{request.path.<param>}}`, `{{request.query.<n>}}`,
`{{request.headers.<n>}}`, `{{request.body.json.<jsonpath>}}`, `{{random.int a b}}`, `{{random.uuid}}`,
`{{random.string n}}`, `{{random.bool}}`, `{{random.pick a b c}}`, `{{now}}`, `{{now.epoch}}`,
`{{now.epochMs}}`, `{{state.k}}`, `{{scenario.name}}`, `{{counter.name}}` (increments), Postman-style
`{{$guid}}`, `{{$randomInt}}`, `{{$timestamp}}`. Filters: `| json | upper | lower | urlencode | base64 | default "x"`.
Unknown expressions render empty; `\{{` is a literal.

### JS handlers

`(req, ctx) => response`, run on the injected `lh.script.ScriptEngine` with a fresh context per request
(5 s default timeout, memory-limited). `req`: `method, url, path, query, queryAll, headers (lower-case),
pathParams, body, json, remote`. `ctx.state.get/set/all` is synchronous: a snapshot goes in and the
writes are merged back after the run. Errors answer 500 with message and stack and are noted in the log.
Without a script engine, handler routes answer 501.

## Behaviour notes

- Faults are exact because the wire server is hand-written: `reset` is a real TCP RST (`SO_LINGER 0`),
  `empty` closes without a byte, `timeout` holds the connection silently, `malformed` writes non-HTTP bytes.
- `bodyFile`/`handlerFile` paths cannot escape the mock's directory.
- Reload keeps the port, state and log; a broken file keeps the previous routes and sets `lastError`.
  A changed `host` or non-zero `port` rebinds. Renaming the mock on reload is rejected.
- A failed bind leaves the mock registered as `FAILED` with an actionable message and a free-port suggestion.

## Not in this module yet

Mocks from saved request examples (no example type in `core-model` yet), OpenAPI generation, record/replay,
control API (R2), TLS and HTTP/2 (needs the Ktor/Netty `MockHttpServerFactory`), WS/SSE/gRPC/TCP mocks.
