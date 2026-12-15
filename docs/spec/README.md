# Lighthouse — Specification Index

Working name: **Lighthouse** (CLI: `lh`). A Kotlin-based API client IDE that covers the feature
surface of Postman, Insomnia and Bruno, runs headless, hosts mock servers, and ships as one fat JAR
with embedded native shared libraries.

| Doc | Purpose |
|---|---|
| [01-business-spec.md](01-business-spec.md) | Vision, audience, goals, competitive scope, release scope, licensing/reuse policy, risks, provisional schedule |
| [02-functional-spec.md](02-functional-spec.md) | What the product does: numbered requirements (FR-*), priorities, acceptance criteria |
| [03-technical-spec.md](03-technical-spec.md) | How it is built: architecture, modules, ADRs, native packaging, file formats, security, testing, CI |

Status: **DRAFT v0.1 for review.** Next step after approval: task breakdown and plan (`docs/plan/`).

## Inputs already decided (from you)

1. First-release audience: **developers and small teams using local files and Git**.
2. Delivery capacity: **one developer working with coding agents**.
3. Language: **Kotlin**. Scripting: **QuickJS** (JavaScriptCore rejected, see ADR-003).
4. Packaging: **fat JAR**; every embedded binary is a **shared library (.dll / .so / .dylib), never an executable**.
3b. **Existing assets to reuse (owner's own code):** the Swing/FlatLaf code editor in `../orchestra` (folding, suggest, hover, diagnostics) and the QuickJS-NG fork with six-platform native payloads and JVM binding in `../quickjs`. See 03 ADR-003/004.
4b. Build: **Gradle with Kotlin DSL** (`*.gradle.kts`, convention plugins, version catalog). No Groovy DSL.
4c. TCP/UDP: binary/basic/custom requests, **multistep negotiation designer** (state-machine sessions, client and server roles) and a **library of well-known protocol negotiations** (SMTP, FTP, IMAP/POP3, Telnet, Redis, DNS, SOCKS, Modbus, etc.), see 02 §8.1 and 03 §5.3.1.
5. Open-source MIT-licensed code from the reference projects may be reused (policy and caveats in 01 §8).
6. Headless ("offscreen") collection runs and mock servers, plus on-screen versions of both.
7. OAuth 2.x / OIDC support; code generation from the collection's OAuth definitions.
8. Excel-backed mock persistence with a Users sheet and an N:N user-to-worksheet Access sheet. **Deferred by owner decision (later, possibly a separate tool).**
9. Extra protocols: GraphQL, gRPC, WebSocket, Socket.IO, SSE, SOAP, MQTT, AI/LLM, MCP, raw TCP/UDP.

## Assumptions I made (challenge any of these)

- A1. "DLL not exe" is read as "no child-process binaries". On Linux/macOS the same mechanism uses `.so`/`.dylib`. Nothing is ever spawned from an extracted executable.
- A2. "Offscreen" means **headless**: no window, no display server, runs in CI and on servers. A desktop "background run" mode (tray, no window) is a bonus.
- A3. "Server code generation from OAuth definitions" means **resource-server** scaffolding (JWT/scope validation, discovery, JWKS) plus optional authorization-server **config stubs**, not a full IdP. See OQ-2.
- A4. No cloud backend, accounts, or sync in R1. Collaboration = Git.
- A5. Product is free/open source. No monetization design in this spec.
- A6. Target JDK: **25 LTS** (FFM API final, `Enable-Native-Access` manifest attribute).

## Open questions (need your answer before or during planning)

| ID | Question | Default if unanswered |
|---|---|---|
| OQ-1 | (DEFERRED with Excel mock) Excel `Access` sheet layout: matrix (users × sheets) or long form (user, sheet, perms)? | Support both, auto-detect; document matrix as canonical |
| OQ-2 | Server codegen = resource server only, or also an authorization-server skeleton? | Resource server + AS config stubs |
| OQ-3 | Are the non-Users/non-Access worksheets each a REST "resource" (CRUD by sheet name)? | Yes: `/{sheetName}` with row 1 as headers |
| OQ-4 | ~~Single universal JAR or one JAR per OS?~~ **RESOLVED: both** from the same build (universal ≈ 47 MB, per-platform ≈ 44 MB each); see tech spec §4 and docs/packaging.md | — |
| OQ-5 | Is a GPL-free policy acceptable, with Apache-2.0/BSD/ISC allowed alongside MIT? | Yes (MIT-only is impractical: OkHttp, grpc-java, POI are Apache-2.0) |
| OQ-6 | ~~Editor sharing~~ **RESOLVED: yes.** Extract the `../orchestra` editor into a shared `lh-editor` module, MIT | — |
| OQ-8 | ~~`../quickjs` dependency~~ **RESOLVED: yes.** Lighthouse depends on the fork and may extend its C API, upstreaming to it | — |
| OQ-7 | Postman-compatible `pm.*` scripting: how complete must it be in R1? | Common 90% (tests, env, request/response, sendRequest, expect/chai) |
