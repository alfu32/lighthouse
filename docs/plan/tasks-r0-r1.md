# Tasks — R0 (Foundations) and R1 (Beacon)

Columns: **Est** = agent-assisted days · **Deps** = task ids · **Spec** = requirement ids · **Done when** = key tests/acceptance. `P1*` = cut line candidates if R1 overruns.

## R0 — Foundations (15 ad)

| ID | Task | Est | Deps | Spec | Done when |
|---|---|---|---|---|---|
| T0.1 | Repo bootstrap: `settings.gradle.kts`, `build-logic` convention plugins (kotlin-library, fatjar, native-assets, protocol-plugin), `libs.versions.toml`, Gradle wrapper, JDK 25 toolchain, detekt/ktlint, license-report gate, dependency verification, GitHub Actions skeleton (build, license) | 2 | — | 03 §3, §12 | `./gradlew build` green on 3 OS; licenseCheck fails on a seeded GPL dep |
| T0.2 | Audit `../quickjs`: build `quickjs-embed.jar`, list API (limits, interrupt, host fns, job pump, bytecode), verify payloads for 6 platforms (Windows DLL presence, arm64), define gap list (S2) | 2 | — | ADR-003 | Written gap report + decision (extend fork vs fallback) |
| T0.2b | (conditional) Extend fork: memory/stack limits, interrupt handler, host-callback API, promise/job pump, JSON boundary helpers, ABI version fn; upstream to fork | 5 | T0.2 | FR-JS-06/07 | C tests + Java facade tests pass on CI matrix |
| T0.3 | `native-bridge` NativeLoader: manifest+hash, content-addressed extract, lock, fallback dirs, ABI check, `lh doctor` stub (S1) | 3 | T0.1, T0.2 | 03 §4, FR-RUN-11 | Fat JAR smoke: load + eval `1+1` + limits on Win/Linux/macOS CI |
| T0.4 | Extract `lh-editor` from `../orchestra`: decouple Threadwork types, language-profile interface, MIT license, benchmark 20 MB JSON (S3) | 3 | T0.1 | ADR-004 | Demo app: fold/search/complete on 20 MB JSON; orchestra builds against the extracted module |
| T0.5 | File format v1: JSON Schemas + Kotlin model sketch for request/folder/env/collection/mock; deterministic YAML emitter; round-trip spike on 10 samples (S4) | 2 | T0.1 | FR-WS-01..07 | Round-trip identical bytes; schema published in `schemas/` |
| T0.6 | Conformance corpus: ≥50 public collections (Postman/Bruno/Insomnia) + script snippets with expected outputs + echo server harness | 2 | — | 01 §4 | `conformance/` committed with README and license notes |
| T0.7 | Excel write-through stress spike (POI streaming read + atomic write, 10k ops, Excel-open simulation) (S5) | 1 | T0.1 | FR-XLS-04/05 | No corruption; findings in ADR-009 |
| T0.8 | Fat-JAR size/startup measurement, universal vs per-OS (S6); answer OQ-4 | 0.5 | T0.3 | NFR-02 | Size report committed |
| T0.9 | Gate review G0: update ADRs, re-baseline R1 estimates | 0.5 | all | — | Signed-off gate report |

## R1 — Beacon (72 ad)

### E1 Core model, storage, workspace (8 ad)

| ID | Task | Est | Deps | Spec | Done when |
|---|---|---|---|---|---|
| T1.1.1 | `core-model` immutable types, polymorphic protocol registry, serializers, schema validation | 2 | T0.5 | FR-WS-01,07 | Property tests: encode/decode identity |
| T1.1.2 | `storage`: workspace/collection loader, atomic saver, folder ordering metadata, inheritance resolver | 2 | T1.1.1 | FR-WS-02..05 | Crash-injection test leaves no partial file |
| T1.1.3 | File watcher + external change/merge-conflict handling events | 1 | T1.1.2 | FR-WS-03 | Edit-on-disk event test |
| T1.1.4 | Examples storage, search index (name/URL/body), recent workspaces | 1 | T1.1.2 | FR-WS-06,08 | Search latency test on 5k requests |
| T1.1.5 | SQLite state DB (history, cookies, tokens tables), migrations, retention | 2 | T0.1 | FR-HTTP-10 | Migration tests; history cap respected |

### E2 Variables, environments, secrets (4 ad)

| ID | Task | Est | Deps | Spec | Done when |
|---|---|---|---|---|---|
| T1.2.1 | `core-vars`: scopes, precedence, interpolation engine, dynamic vars (Postman-compatible set) | 2 | T1.1.1 | FR-ENV-01,04 | Conformance table of precedence cases |
| T1.2.2 | Environments files, switching, `.env`/process env opt-in | 0.5 | T1.2.1 | FR-ENV-02,06 | |
| T1.2.3 | Secrets: AES-GCM store, OS keystore adapters (DPAPI/Keychain/SecretService) + passphrase fallback, redaction filters | 1.5 | T1.2.1 | FR-ENV-03, NFR-06 | Secret never appears in logs/reports tests |
| T1.2.4 | `secrets-keepass`: KDBX 3.1/4 read/write (evaluate KeePassJava2 Apache-2.0 vs Bouncy Castle-based own codec; pure JVM, no new natives), `SecretProvider` SPI + `{{kp:…}}` resolution, unlock flows (GUI prompt, env/stdin/keyfile in CLI), idle auto-lock, entry CRUD with atomic save, round-trip fidelity tests against KeePassXC-generated fixtures | 4 | T1.2.1 | FR-ENV-08..10 | Opens KeePassXC-made v3.1 and v4 databases (AES/ChaCha20, Argon2/AES-KDF); round-trip preserves unknown data |

### E3 HTTP engine (7 ad)

| ID | Task | Est | Deps | Spec | Done when |
|---|---|---|---|---|---|
| T1.3.1 | OkHttp executor, body types (json/xml/form/multipart/binary), redirects, timeouts, decompression | 2 | T1.2.1 | FR-HTTP-01..04 | Echo-server conformance |
| T1.3.2 | TLS options (custom CA, client certs PEM/PKCS12, verify toggle), proxies (HTTP/SOCKS, auth, no-proxy) | 2 | T1.3.1 | FR-HTTP-05,06 | Tests with local TLS/proxy fixtures |
| T1.3.3 | Cookie jar (SQLite-backed), per-run isolation | 1 | T1.3.1, T1.1.5 | FR-HTTP-07 | Domain/path rule tests |
| T1.3.4 | Timing events (DNS/connect/TLS/TTFB), streaming-to-disk for large bodies, cancellation | 1.5 | T1.3.1 | FR-HTTP-08,09,11 | Timing sanity and cancel tests |
| T1.3.5 | `ProtocolEngine` SPI + `ExecEvent` flow, HTTP engine registration | 0.5 | T1.3.1 | FR-PROTO-01 | |

### E4 Scripting (12 ad)

| ID | Task | Est | Deps | Spec | Done when |
|---|---|---|---|---|---|
| T1.4.1 | `script-quickjs`: runtime pool, thread-pinned dispatcher, context lifecycle, limits, interrupt, error/stack mapping | 3 | T0.3 (T0.2b) | FR-JS-07, ADR-007 | Soak: 100k scripts, no native leak; infinite loop interrupted |
| T1.4.2 | JS bootstrap bundle: polyfills (console, timers, URL, TextEncoder, Buffer, atob/btoa, fetch), esbuild bundle task, bytecode precompile | 2 | T1.4.1 | FR-JS-06,08 | Polyfill conformance tests |
| T1.4.3 | `lh.*` API + host functions (vars, cookies, sendRequest, test/expect, setNextRequest, skipRequest) | 2 | T1.4.2, T1.3.5 | FR-JS-01,02 | API tests incl. async `sendRequest` |
| T1.4.4 | Bundled libs: chai, lodash, crypto-js, dayjs, ajv, uuid, csv-parse, xml parser; sandboxed `require` + collection-relative modules | 1.5 | T1.4.2 | FR-JS-04,05 | Module tests; traversal tests |
| T1.4.5 | Compat shim `pm.*` (vendored/ported from published OSS where licensed) | 2 | T1.4.3, T0.6 | FR-JS-03,13 | ≥90% of pm corpus passes |
| T1.4.6 | Compat shim `bru.*`/`req`/`res` (ported from Bruno MIT sources) | 1.5 | T1.4.3, T0.6 | FR-JS-03,13 | ≥90% of bru corpus passes |
| T1.4.7 | Declarative assertions engine (status/header/JSONPath/schema/time) | 1 | T1.3.1 | FR-JS-11 | |
| T1.4.8 | `insomnia.*` subset shim `P1*` | 1 | T1.4.3 | FR-JS-03 | Minimal corpus |
| T1.4.9 | Script trust model (import-untrusted until approved) | 0.5 | T1.4.1 | 03 §10 | CLI `--trust` gating test |

### E5 Runner, reporters, CLI (8 ad)

| ID | Task | Est | Deps | Spec | Done when |
|---|---|---|---|---|---|
| T1.5.1 | `runner`: plan resolution, pipeline (pre→auth→send→post→tests), iterations, data files (CSV/JSON), flow control, bail | 3 | T1.3.5, T1.4.3, T1.2.1 | FR-RUN-01,03,04, FR-JS-01 | Conformance corpus run identical to expected |
| T1.5.2 | Reporters: console, JSON, JUnit, HTML (self-contained) | 2 | T1.5.1 | FR-RUN-05 | Schema validation of JUnit/JSON; HTML snapshot |
| T1.5.3 | CLI (Clikt): `run`, `doctor`, `version`, `import`, `export`; exit codes; secrets from env; headless guarantee (no AWT classes loaded) | 2 | T1.5.1 | FR-RUN-02,06,07,11 | ArchUnit test: cli has no AWT dependency; exit-code tests |
| T1.5.4 | Docker image + GitHub Actions example | 0.5 | T1.5.3 | FR-RUN-12 | Example workflow runs in CI |
| T1.5.5 | Seeded determinism (`--seed`), `lh run --with-mock` hook (stub until E9) | 0.5 | T1.5.1 | NFR-10, FR-MOCK-11 | |

### E6 Authentication, OAuth 2.0, OIDC (10 ad)

| ID | Task | Est | Deps | Spec | Done when |
|---|---|---|---|---|---|
| T1.6.1 | Simple auth types: basic, bearer, API key, digest, AWS SigV4, JWT bearer, custom-script auth | 2 | T1.3.1 | FR-AUTH | Vector tests from RFCs/AWS examples |
| T1.6.2 | OAuth core: client auth methods, token endpoint client, error mapping, state/nonce/PKCE | 1.5 | T1.3.1 | FR-OAUTH-01,04,08 | Unit tests vs RFC examples |
| T1.6.3 | Flows: client credentials, password, refresh, device authorization, JWT bearer assertion, token exchange `P1*` | 2 | T1.6.2 | FR-OAUTH-01,10 | Tested against a Testcontainers Keycloak |
| T1.6.4 | Authorization code + PKCE with loopback listener, system browser launcher, manual-paste fallback | 1.5 | T1.6.2 | FR-OAUTH-03,10 | Scripted-browser test vs Keycloak |
| T1.6.5 | OIDC discovery (+RFC 8414), JWKS cache, ID token validation, userinfo, logout | 1.5 | T1.6.4 | FR-OAUTH-02,06,07 | Negative tests: bad aud/iss/nonce/sig |
| T1.6.6 | Token manager: encrypted store, auto-refresh with skew, per-config scoping, flow trace | 1 | T1.6.3, T1.2.3 | FR-OAUTH-05,11 | Refresh race tests |
| T1.6.7 | OAuth 1.0a, NTLM, Hawk `P1*` | 1 | T1.6.1 | FR-AUTH | Vector tests |

### E7 Importers / exporters (7 ad)

| ID | Task | Est | Deps | Spec | Done when |
|---|---|---|---|---|---|
| T1.7.1 | Import framework + diagnostics report | 1 | T1.1.1 | FR-WS-11 | |
| T1.7.2 | Postman v2.0/2.1 collection + environment import | 2 | T1.7.1, T0.6 | FR-WS-09 | Corpus: byte-identical requests via echo harness |
| T1.7.3 | Bruno `.bru` parser/importer (port grammar from Bruno MIT) | 2 | T1.7.1, T0.6 | FR-WS-09 | Corpus pass |
| T1.7.4 | Insomnia v4/v5 import | 1 | T1.7.1, T0.6 | FR-WS-09 | Corpus pass |
| T1.7.5 | cURL import/export; Postman v2.1 + Bruno export | 1 | T1.7.1 | FR-WS-09 | Round-trip tests |

### E8 Snippets (2 ad)

| ID | Task | Est | Deps | Spec | Done when |
|---|---|---|---|---|---|
| T1.8.1 | Snippet engine + templates: cURL, Kotlin(OkHttp/Ktor), Java, JS(fetch/axios), Python(requests) | 1.5 | T1.1.1 | FR-GEN-S1 | Golden outputs |
| T1.8.2 | Remaining snippet targets `P1*` | 0.5 | T1.8.1 | FR-GEN-S1 | |

### E9 Mock engine (basic) (6 ad)

| ID | Task | Est | Deps | Spec | Done when |
|---|---|---|---|---|---|
| T1.9.1 | `mock-engine`: Ktor/Netty server, `*.mock.yaml`, matcher tree, static/example responses, templating, delays | 2.5 | T1.1.1, T1.3.5 | FR-MOCK-01..03 | Route-matching property tests |
| T1.9.2 | JS handlers on QuickJS pool + per-mock state | 1.5 | T1.9.1, T1.4.1 | FR-MOCK-04 | Handler tests |
| T1.9.3 | Request log, hot reload, port diagnostics, `MockManager` | 1 | T1.9.1 | FR-MOCK-07,08 | |
| T1.9.4 | CLI `lh mock run|start|stop|status|logs` + `--with-mock` integration, daemon registry | 1 | T1.9.3, T1.5.3 | FR-MOCK-11, FR-RUN-06 | Offscreen start/stop test |

### E10 Git (3 ad)

| ID | Task | Est | Deps | Spec | Done when |
|---|---|---|---|---|---|
| T1.10.1 | JGit service: status, stage/commit/amend/discard, branches, pull/push/fetch, stash, credentials via agent/helper | 2 | T1.1.2 | FR-GIT-01,02,04,05 | Tests on temp repos |
| T1.10.2 | Semantic request diff and 3-way conflict resolution model `P1*` | 1 | T1.10.1 | FR-GIT-02,03 | |

### E11 Desktop application (15 ad)

| ID | Task | Est | Deps | Spec | Done when |
|---|---|---|---|---|---|
| T1.11.1 | App shell: FlatLaf themes, layout/docking, sidebar, tabs, status bar, session restore, settings UI | 3 | T0.4, T1.1.2 | FR-UI-01,03,04,07 | AssertJ-Swing smoke |
| T1.11.2 | Collections tree: CRUD, drag/drop order, search, import wizard | 2 | T1.11.1, T1.7.2 | FR-WS-08, FR-UI-08 | |
| T1.11.3 | Request editor (URL/params/headers/body/auth/scripts/assertions) using `lh-editor`, variable highlighting/hover, command palette | 3 | T1.11.1, T1.3.5 | FR-HTTP-01..03, FR-ENV-05, FR-UI-02 | |
| T1.11.4 | Response viewer (pretty/raw/preview/tree, filters, timings, headers, cookies) + large-body mode | 2.5 | T1.11.3 | FR-HTTP-08,09 | 20 MB body OK |
| T1.11.5 | Environments + secrets UI, cookies UI, history | 1.5 | T1.11.3, T1.2.3 | FR-ENV, FR-HTTP-07,10 | |
| T1.11.6 | Auth UIs incl. OAuth/OIDC config, token inspector, flow trace, scope picker | 2 | T1.11.3, T1.6.5 | FR-OAUTH-06,08,11 | |
| T1.11.7 | Runner UI, console pane, snippet dialog, mock panel (start/stop/log) | 2 | T1.11.3, T1.5.1, T1.9.3 | FR-RUN-01, FR-UI-09, FR-MOCK-07 | Same engine as CLI (test asserts) |
| T1.11.8 | Git panel UI | 1 | T1.11.1, T1.10.1 | FR-GIT | |

### E12 Packaging, quality, docs (6 ad)

| ID | Task | Est | Deps | Spec | Done when |
|---|---|---|---|---|---|
| T1.12.1 | Fat JAR assembly (universal + per-OS), manifest, THIRD_PARTY_NOTICES, SBOM, smoke tests on 3 OS | 2 | T0.3, T1.5.3 | 03 §4 | `smokeTestFatJar` green |
| T1.12.2 | Code signing/notarization of natives and jars (can follow GA as preview) | 1 | T1.12.1 | 03 §4.3 | |
| T1.12.3 | Performance budgets harness (JMH + startup), nightly | 1 | T1.12.1 | NFR-01,02 | Budgets reported |
| T1.12.4 | Docs: user guide, CLI reference, scripting API reference, file-format reference, examples | 1.5 | all | 03 §14 | Docs build in CI |
| T1.12.5 | Gate review G1, beta feedback fixes | 0.5 | all | — | Gate report |

R1 sum: 8+4+7+12+8+10+7+2+6+3+15+6 = 88 ad if every item is taken at face value. The 72 ad budget assumes **cut-line (`P1*`) items deferred (−8 ad) and ~8 ad of parallel agent throughput on independent streams (E7/E8/E10 alongside E5/E6)**. If at week 10 burn-down is above 110%, defer: T1.4.8, T1.6.7, T1.8.2, T1.10.2, T1.6.3 token-exchange.
