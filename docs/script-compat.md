# Script compatibility (T1.4) — Postman `pm.*`, Bruno `bru.*`, `lh.*`

Module: `modules/script-quickjs` (`lh.script.api.ScriptSession`). Status: measured by `modules/script-quickjs/src/test` (121 tests, linux-x86_64).

## Model
- Native API is `lh.*`. `pm.*`/`postman.*`/legacy globals and `bru`/`req`/`res`/`test`/`expect` are **shims over `lh.*`**, loaded only when the collection opts in (`Compat.PM` / `Compat.BRU`).
- Host calls are async, so `require()` is synchronous only because `require('literal')` calls are **statically scanned** (also transitively) and embedded before the run.
- Scripts run only if the collection is **trusted** (`ScriptTrust`, `LH_TRUST=1`, `--trust`); otherwise the run outcome is `skippedUntrusted`.
- Local modules are confined to the collection folder (no `..`, no symlink escape, ≤1 MB each, ≤200 modules).

## Supported
| Area | Support |
|---|---|
| Tests/assertions | `pm.test`, `bru test`, `lh.test` (async, skip), chai `expect`/`assert`/`should` with chai-style messages |
| Variables | local/iterationData/environment/collection/global, `{{var}}` + dynamic vars (`$guid`, `$timestamp`, …), change log returned to caller |
| Request mutation | url, method, headers, body (raw), timeout, maxRedirects |
| Response | status, headers, text/json, bytes (base64), response time, `to.have.status/header/jsonBody/jsonSchema`, `to.be.ok/success/error/json` |
| Flow | `setNextRequest`, `skipRequest`, `bru.runner.*`, `postman.setNextRequest` |
| Network | `pm.sendRequest` (callback + promise), `bru.sendRequest`, `fetch`, `lh.sendRequest`; http(s) only, through the host `HttpBridge` |
| Globals | timers (bounded), `URL`, `URLSearchParams`, `TextEncoder/Decoder`, `Buffer` subset, `atob/btoa`, `crypto.randomUUID/getRandomValues/subtle.digest/importKey/sign/verify` (HMAC, SHA-*), `structuredClone`, console levels/group/table |
| Modules | `lodash`, `uuid`, `dayjs`/`moment`(alias), `crypto-js` (MD5, SHA1/256/384/512, Hmac*, enc.*), `ajv`, `tv4`, `xml2js`, `csv-parse(/sync)`, `querystring`, `url`, `path`, `events`, `util`, `assert`, `chai`, `buffer`, `crypto` (createHash/createHmac/randomBytes) |
| Declarative assertions | status, header, JSONPath, body-contains, body, response-time, JSON Schema; ops eq ne gt gte lt lte contains notContains matches startsWith endsWith in exists notExists type length empty |

## Not supported (throws a clear error unless noted)
- CryptoJS `AES/DES/TripleDES/RC4/Rabbit/PBKDF2/EvpKDF/SHA3/RIPEMD160/SHA224` (use `crypto.subtle` for HMAC/digest).
- `cheerio`, `node-fetch`, `fs`, `child_process`, `process`, `XMLHttpRequest`, any other npm package; ES-module `import`.
- Dynamic `require(expr)` unless the same module is also required with a literal elsewhere in the run.
- `pm.sendRequest` with formdata/file bodies; `pm.visualizer`; `pm.vault`; `pm.collectionVariables` persistence beyond the returned change log (the caller persists).
- Bruno `@usebruno/query` deep queries beyond dotted/indexed paths; `bru.interpolate` is supported, `bru.cookies.jar()` is not.
- Postman sandbox `pm.cookies.jar()` with real cookie persistence (changes are returned, not stored).
- `setTimeout` > 30 s, > 200 live timers, interval storms (1000 ticks) are refused/stopped.

## Verification status
Linux x86_64 only. macOS/Windows/aarch64 libraries are bundled but unexercised until CI runners exist.
