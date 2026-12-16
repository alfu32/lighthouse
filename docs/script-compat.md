# Script compatibility (T1.4) — Postman `pm.*`, Bruno `bru.*`, `lh.*`

Module: `modules/script-quickjs` (`lh.script.api.ScriptSession`). Status: measured by `modules/script-quickjs/src/test` (137 tests, linux-x86_64; runner integration in `modules/runner/src/test`).

## Model
- Native API is `lh.*`. `pm.*`/`postman.*`/legacy globals and `bru`/`req`/`res`/`test`/`expect` are **shims over `lh.*`**, loaded only when the collection opts in (`Compat.PM` / `Compat.BRU`).
- Host calls are async, so `require()` is synchronous only because `require('literal')` calls are **statically scanned** (also transitively) and embedded before the run.
- Scripts run only if the collection is **trusted** (`ScriptTrust`, `LH_TRUST=1`, `--trust`); otherwise the run outcome is `skippedUntrusted`.
- Local modules are confined to the collection folder (no `..`, no symlink escape, ≤1 MB each, ≤200 modules).
- **Script libraries** (`_scripts/` of folders and the collection, a global `scripts/` folder, `lh run --scripts DIR`): bare `require('lib/x')` searches them innermost first after the bundled modules; prefixes `global:`, `collection:`, `folder:`. Not a Node `node_modules` lookup. See [scripts.md](scripts.md).

## Supported
| Area | Support |
|---|---|
| Tests/assertions | `pm.test`, `bru test`, `lh.test` (async, skip), chai `expect`/`assert`/`should` with chai-style messages |
| Variables | the `variables` API over 7 scopes (see below); `lh.environment`/`pm.environment`/`bru.getEnvVar`/… are views over it; `{{var}}` + dynamic vars (`$guid`, `$timestamp`, …) pinned per request; change log returned to caller |
| Request mutation | url, method, headers, body (raw), timeout, maxRedirects |
| Response | status, headers, text/json, bytes (base64), response time, `to.have.status/header/jsonBody/jsonSchema`, `to.be.ok/success/error/json` |
| Flow | `setNextRequest`, `skipRequest`, `bru.runner.*`, `postman.setNextRequest` |
| Network | `pm.sendRequest` (callback + promise), `bru.sendRequest`, `fetch`, `lh.sendRequest`; http(s) only, through the host `HttpBridge` |
| Globals | timers (bounded), `URL`, `URLSearchParams`, `TextEncoder/Decoder`, `Buffer` subset, `atob/btoa`, `crypto.randomUUID/getRandomValues/subtle.digest/importKey/sign/verify` (HMAC, SHA-*), `structuredClone`, console levels/group/table |
| Modules | `lodash`, `uuid`, `dayjs`/`moment`(alias), `crypto-js` (MD5, SHA1/256/384/512, Hmac*, enc.*), `ajv`, `tv4`, `xml2js`, `csv-parse(/sync)`, `querystring`, `url`, `path`, `events`, `util`, `assert`, `chai`, `buffer`, `crypto` (createHash/createHmac/randomBytes) |
| Declarative assertions | status, header, JSONPath, body-contains, body, response-time, JSON Schema; ops eq ne gt gte lt lte contains notContains matches startsWith endsWith in exists notExists type length empty |

## The `variables` API (FR-JS-14)
One store, seven scopes (low → high precedence): `global`, `collection`, `environment` (`env`), `folder`, `request`, `runtime` (`local`), `iteration` (`iterationData`, `data`). `lh.environment`, `lh.collectionVariables`, `lh.globals`, `lh.iterationData`, `pm.*` and `bru.*` variable calls are views over it; `variables` is a global (also `lh.vars`).

**Where a write ends up (desktop app).** `runtime` values live in memory until the app closes. `global` writes (`lh.globals.set`, `pm.globals.set`, `bru.setGlobalEnvVar`, `insomnia.setGlobalVar`) change the saved globals file, like Postman, unless Preferences > Variables > "Scripts may change saved globals" is off; then they are kept in memory like runtime values. `collection` and `environment` writes stay in memory for the session. Scripts never write collection, folder or request files. `lh run` starts with the globals given by `--globals FILE` (none by default) and never saves anything.

```js
variables.get('base')                         // expanded against the FINAL context (request > ... > global), memoized
variables.get('base', { scope: 'collection' })// the collection's definition, still expanded against the final context
variables.getRaw('base')                      // '{{host}}/api' (the definition, unexpanded)
variables.get('service.limits.rps')           // absolute dotted accessor (nested YAML scopes are plain dotted names)
variables.get('service')                      // prefix node -> { name: 'orders', limits: { rps: '5' } }
variables.has('x'); variables.all({ scope: 'folder' })   // all() is flat: { 'service.name': 'orders', ... }
variables.where('tier')                       // { scope: 'folder', origin: 'orders/v2', secret: false, shadows: ['environment'] }
variables.expand('{{host}}/{{service.name}}') // unresolved references stay as {{name}}
variables.diagnostics()                       // [{ name, scope, kind: 'unresolved' | 'cyclic' | 'deferred', ref }]

variables.set('token', 'abc')                           // default scope: runtime
variables.set('token', 'abc', { scope: 'env', secret: true })
variables.set('service', { name: 'orders', limits: { rps: 5 } })   // flattened to service.name, service.limits.rps (strings)
variables.unset('token', { scope: 'env' })

await variables.resolve('pw')                 // kp:/.env/process.env references are only resolved when you ask
await variables.expandAsync('Basic {{pw}}')
```

Semantics:
- **Eager, once.** A read expands the value once against the final precedence-resolved context and memoizes it; every write drops the memo, so dependents re-evaluate on their next read (`variables.set('host', ...)` changes `base={{host}}/api`). Reads of defined names are O(1) after the first expansion (10k independent variables: ~0.1 s for the first pass, ~0.1 s for 50k memoized reads); `get`/`has` of an undefined name also scans for a prefix node, which is O(number of variables).
- **Errors.** `get` throws `variables: cyclic reference while expanding 'a': a -> b -> a`; `set` refuses `undefined` and blank names; an unknown scope is an error. An unresolved reference is not an error: it stays `{{name}}` and shows up in `diagnostics()`.
- **Strings.** The strict API stores strings (numbers/booleans stringified, objects flattened, arrays kept as JSON text). `lh.variables.set` and the `pm`/`bru` setters keep JS types inside the run for backward compatibility (the change log carries the value as written).
- **Flow.** Pre-request writes reach the request being sent (interpolation happens after the pre-request scripts); post-response writes reach the next request; `tests` see everything. `{{$guid}}`/`{{$timestamp}}` are pinned per request execution, so the pre-script, the wire request and the tests share one value.
- **Persistence.** Scripts never write collection, folder or request files. The change log (`scope`, `key`, `value` | `deleted`, `secret`) is the net effect of the script; the runner applies global/collection/environment/runtime changes to the run, and the caller decides what to persist. `folder` and `request` writes last for the run (request: one request) and print a console note that they are not persisted.
- **Secrets.** `{ secret: true }` marks a write; secret values are redacted from reports and logs, and an overwrite keeps the flag.
- **Untrusted collections** run no scripts, so they never reach this API.

## The request as sent

* `lh.request.sent` (post-response and test scripts of HTTP-based requests): the final network exchange as it went on the wire,
  `{ method, url, httpVersion, headers }` with `headers` a header list (`get`, `getAll`, `has`, `all`). It includes what the engine
  adds (`Host`, `Content-Length`, `User-Agent`, cookies) and is masked like the console. `lh.request.headers` / `pm.request.headers`
  keep the configured request, as in Postman; undefined before the request is sent.

## Streams and AI conversations

* `lh.response.frames` (post-response and test scripts of streaming protocols: WebSocket, SSE, MQTT, Socket.IO, GraphQL
  subscriptions, gRPC streams, raw sockets, MCP, AI streams): every frame of the exchange in order, **both directions**, as
  `{ index, direction ("in" | "out"), time (ms since the start), type, size, event, id, meta, data }` with `text()`, `json()`
  and `bytes()`. `type` is the frame kind (`text`/`binary` for WebSocket and unknown frames, `event` for SSE and Socket.IO,
  `publish` for MQTT); `event` and `id` are set where the protocol has them (SSE `event:`/`id:`, Socket.IO event name); `meta` has
  the protocol's own fields (MQTT `topic`, `qos`). `data` is the text, `undefined` for binary frames (`binary: true`).
  The array is bounded like the response body (10 000 frames, 16 MB). `lh.response.json()` stays the array of received data.
* `lh.ai.onToolCall(fn)` in pre-request scripts of `ai` requests: computes tool results in conversation mode
  (docs/ai-mcp.md).

## Not supported (throws a clear error unless noted)
- CryptoJS `AES/DES/TripleDES/RC4/Rabbit/PBKDF2/EvpKDF/SHA3/RIPEMD160/SHA224` (use `crypto.subtle` for HMAC/digest).
- `cheerio`, `node-fetch`, `fs`, `child_process`, `process`, `XMLHttpRequest`, any other npm package; ES-module `import` (use `require` / `module.exports`; libraries are CommonJS too).
- Dynamic `require(expr)` unless the same module is also required with a literal elsewhere in the run.
- `pm.sendRequest` with formdata/file bodies; `pm.visualizer`; `pm.vault`; `pm.collectionVariables` persistence beyond the returned change log (the caller persists); writing folder/request definitions from scripts (by design).
- Bruno `@usebruno/query` deep queries beyond dotted/indexed paths; `bru.interpolate` is supported, `bru.cookies.jar()` is not.
- Postman sandbox `pm.cookies.jar()` with real cookie persistence (changes are returned, not stored).
- `setTimeout` > 30 s, > 200 live timers, interval storms (1000 ticks) are refused/stopped.

## Verification status
Linux x86_64 only. macOS/Windows/aarch64 libraries are bundled but unexercised until CI runners exist.
