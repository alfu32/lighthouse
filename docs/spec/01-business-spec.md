# 01 — Business Specification

## 1. Vision

One tool that replaces Postman, Insomnia and Bruno for developers who want **their API work to live in
plain files, in Git, runnable anywhere**: in a desktop IDE, in CI, or as a long-running mock server. It
speaks every protocol a modern backend team touches (HTTP, GraphQL, gRPC, WebSocket, Socket.IO, SSE,
SOAP, MQTT, MCP/LLM, raw TCP/UDP), scripts with JavaScript, and treats OAuth/OIDC as a first-class
concern, down to generating client and server code from the auth definitions.

## 2. Problem statement

| Pain | Today | Lighthouse answer |
|---|---|---|
| Collections trapped in a vendor cloud | Postman requires account/sync for team use | Collections are text files in the repo; Git is the collaboration layer |
| Tools are split by protocol | gRPC/MQTT/WS support is uneven across tools | One request model, pluggable protocol engines |
| Test automation needs a second tool | Newman / inso / bruno-cli are separate stories | Same engine runs in GUI and `lh run`; identical results |
| Mocking is a paid or cloud feature | Postman mock servers are cloud-hosted | Local/offscreen mock servers, including Excel-backed stateful mocks |
| Auth setup is manual and error-prone | OAuth config is re-implemented per consumer | Auth definitions drive both token acquisition and generated client/server code |
| Heavy Electron footprint | Hundreds of MB, Node runtime | One JAR; JVM + small native libs |

## 3. Audience

**Primary (R1): developers and small teams (1–15 people) working with local files and Git.**
Implications for priority:

- Prioritize: file format quality, Git ergonomics (diffs, merges, branches), CLI/CI runner, environments with local secrets, scripting compatibility, importers (Postman/Bruno/Insomnia), mocks.
- Deprioritize: accounts, cloud sync, roles/RBAC, workspaces hosted server, audit logs, SSO for the app itself, public API network, monitors-as-a-service.

**Secondary (R2+):** QA engineers (data-driven runs, reports), API designers (OpenAPI), platform/security teams (OAuth tooling, codegen).

**Out of scope for now:** enterprise administration, hosted collaboration, SaaS.

### Personas

| Persona | Needs | Key flows |
|---|---|---|
| **Dana, backend dev** | Fast request authoring, env switching, Git-friendly files | Create request → send → save → commit; import Postman collection |
| **Sam, QA/SDET** | Data-driven runs, assertions, reports, CI | Build collection → CSV iterations → `lh run` in pipeline → JUnit |
| **Priya, integration dev** | OAuth/OIDC against many IdPs, gRPC/MQTT | Configure auth code+PKCE → inspect tokens → generate client |
| **Lee, frontend dev** | Realistic backend before it exists | Spin up a mock with users and permissions (YAML-defined; Excel-backed variant deferred) |

## 4. Goals and success metrics

| Goal | Metric (target for R1 GA) |
|---|---|
| Replace incumbents for the primary audience | Import of 95% of sampled public Postman/Bruno/Insomnia collections without manual edits (corpus of ≥200) |
| Script compatibility | ≥90% pass rate on a curated `pm.*`/`bru.*` conformance suite |
| Headless parity | Same collection yields identical pass/fail in GUI and CLI (100% on conformance corpus) |
| Footprint | Cold start to usable window ≤ 3 s on reference laptop; idle RSS ≤ 400 MB; universal JAR size reported, per-OS JAR ≤ 120 MB |
| Reliability | No data loss on crash: all saves atomic; zero corrupt-file bugs in beta |
| Automation | `lh run` starts ≤ 1 s excluding network; 1k-request collection run with bounded memory |

## 5. Non-goals (explicit)

- No hosted cloud, accounts, or telemetry-by-default.
- No browser version, no Electron/JCEF shell.
- Not an API gateway or load-testing tool (basic concurrency in runner only, no distributed load).
- Not a full OAuth authorization server (mock IdP only, for testing).
- No proprietary-code reuse from Postman's application; only compatible formats and its open-source libraries.

## 6. Competitive scope — feature parity map

Legend: R1/R2/R3 = release; ✔ = Lighthouse delivers; — = not planned.

| Capability | Postman | Insomnia | Bruno | Lighthouse |
|---|---|---|---|---|
| REST request builder, all body types | ✔ | ✔ | ✔ | R1 |
| Environments, globals, collection vars, secrets | ✔ | ✔ | ✔ | R1 |
| Pre-request / post-response scripts, tests | ✔ | ✔ | ✔ | R1 |
| Collection runner, data files, reports | ✔ | ✔ (inso) | ✔ (CLI) | R1 |
| File-based, Git-native collections | partial | partial | ✔ | R1 |
| Import: Postman/Insomnia/Bruno/OpenAPI/cURL/HAR | ✔ | ✔ | ✔ | R1 (OpenAPI/HAR R2) |
| OAuth 2.0 (all grants) + OIDC | ✔ | ✔ | ✔ | R1 |
| Other auth (Digest, AWS SigV4, NTLM, Hawk, OAuth1, mTLS) | ✔ | ✔ | partial | R1/R2 |
| Code snippet generation | ✔ | ✔ | ✔ | R1 |
| GraphQL (introspection, autocomplete) | ✔ | ✔ | ✔ | R2 |
| gRPC (proto + reflection, streaming) | ✔ | ✔ | ✔ | R2 |
| WebSocket / SSE | ✔ | ✔ | ✔ | R2 |
| Socket.IO | ✔ | ✔ | — | R3 |
| SOAP/WSDL | ✔ | ✔ | partial | R3 |
| MQTT | ✔ | — | — | R3 |
| AI/LLM and MCP requests | ✔ | — | — | R3 |
| Raw TCP/UDP (R2) + multistep negotiation designer + well-known protocol library (R3) | partial | — | — | R2/R3 (differentiator) |
| Mock servers (local/offscreen) | cloud | plugin | — | R1 basic, R2 advanced |
| **Excel-backed stateful mock** | — | — | — | Deferred (backlog / possible separate tool) |
| **Codegen from OAuth definitions** | — | — | — | R2 (differentiator) |
| API design (OpenAPI editor, linting) | ✔ | ✔ | — | R3 |
| Docs generation | ✔ | ✔ | — | R2 |
| Cloud sync, teams, monitors | ✔ | ✔ | paid | — |
| Plugins/extensions | partial | ✔ | — | R3 |

## 7. Release scope

| Release | Theme | Contents |
|---|---|---|
| **R0** (foundation) | Prove the risky parts | Native loader + QuickJS shim on 3 OSes, fat-JAR smoke test, file format v1, editor spike |
| **R1** (MVP, "Beacon") | Daily-driver REST + CI | HTTP client, collections on disk, envs/secrets, scripting+tests, runner GUI+CLI, OAuth2/OIDC auth, importers, Git panel, snippets, basic mock server (GUI+headless) |
| **R2** ("Lantern") | Protocols + differentiators | GraphQL, gRPC, WS, SSE, raw TCP/UDP requests with framing, advanced mock (OpenAPI, record/replay, faults), OAuth-driven codegen, docs generation, OpenAPI/HAR import |
| **R3** ("Harbor") | Long tail | Socket.IO, SOAP, MQTT, MCP/AI, TCP/UDP negotiation designer + codecs + well-known protocol library, API design, plugins, scheduled runs |

## 8. Licensing and reuse policy

User direction: anything open-source and MIT-licensed from Postman/Insomnia/Bruno may be reused.

| Source | Status (to be verified at vendoring time; do not trust this table as legal advice) | Reuse plan |
|---|---|---|
| **Bruno** (usebruno/bruno) | MIT for the open-source repo. Some features are sold under a commercial edition; only reuse what is under the MIT license in the repo. | Port/vendor: `.bru` grammar and parser semantics (importer), `bruno-js` script shims (`bru.*`, `req`, `res`, test helpers), converters (Postman→Bruno), test fixtures. JS parts can run directly inside QuickJS. |
| **Insomnia** (Kong/insomnia) | Believed Apache-2.0 (earlier MIT). Permissive, requires NOTICE/attribution. | Use for importer/exporter behavior, `inso` CLI semantics, export format fixtures. Attribution in `THIRD_PARTY_NOTICES`. |
| **Postman** | The app is proprietary. Open-source libs (`postman-collection`, `postman-sandbox`, `postman-runtime`, collection JSON schemas) are published under Apache-2.0 on GitHub/npm. | Use the published collection v2.1 schema and the `pm.*` documented API as the compat target; run vendored JS libs inside QuickJS where useful. No code from the proprietary client. |

Policy:

1. **Allow:** MIT, Apache-2.0, BSD-2/3, ISC, EPL-2.0 (as unmodified dependency), MPL-2.0 (file-level). **Deny:** GPL, AGPL, SSPL, BUSL, "source-available" licenses. **LGPL:** only as a separately loadable library, never embedded in the fat JAR without legal review.
2. Every vendored file keeps its header; a generated `THIRD_PARTY_NOTICES` is part of the build and included in the JAR (`META-INF/`).
3. CI license gate (Gradle license report) fails the build on denied or unknown licenses.
4. Lighthouse's own license: **MIT** (recommended, so downstream can reuse freely).
5. Reused JS bundles (chai, lodash, crypto-js, ajv, dayjs, uuid, …) are pinned by version and hash.

## 9. Constraints

- One developer plus coding agents: scope must be modular, test-driven, and heavily generated/templated; every module needs an automated conformance suite so agent output can be trusted.
- Cross-platform native binaries must be built reproducibly in CI (no local developer machines in the release path).
- Compatibility with three ecosystems means the importer and script-compat layers are the highest-leverage and highest-risk work.

## 10. Risks

| ID | Risk | Likelihood | Impact | Mitigation |
|---|---|---|---|---|
| RK-1 | Code editor quality (highlighting, folding, autocomplete, huge responses) in a JVM UI | High | High | Reuse the already-built `../orchestra` editor (lowers risk); R0 spike gate; virtualized read-only viewer for >5 MB bodies |
| RK-2 | QuickJS binding stability/leaks, thread-affinity bugs | Med | High | Thin C shim with tiny ABI; one runtime per thread; fuzz and soak tests; interrupt + memory limits |
| RK-3 | `pm.*`/`bru.*` compat surface is huge | High | Med | Conformance suite from Postman docs and Bruno tests; measure % pass; ship compat gaps list |
| RK-4 | Universal fat JAR size and native-extract problems (noexec /tmp, AV false positives on Windows DLLs, read-only FS) | Med | Med | Configurable extract dir, hash-named cache, signed natives, fallback to per-OS JAR, loud diagnostics (`lh doctor`) |
| RK-5 | Scope: ten protocols × GUI + CLI + mock | High | High | Strict release gating; protocol engines behind one SPI so GUI/CLI/mock get each protocol cheaply; R3 items are droppable |
| RK-6 | License surprises in reused code | Low | High | License gate in CI; vendoring log; legal-review checklist per vendored source |
| RK-7 | (Deferred with the Excel mock) Excel as database: concurrency, corruption, performance | Med | Med | Single-writer, atomic replace, backup, file-lock detection, documented size limits |
| RK-8 | Agents producing plausible but wrong protocol code | Med | Med | Golden/contract tests against real servers (Testcontainers), spec-level property tests |

## 11. Provisional schedule

Capacity: **1 developer + coding agents**. Estimates are *provisional* and will be replaced by the task breakdown. They assume ~4 productive days/week of agent-assisted work and that R0 spikes pass.

| Phase | Duration | Cumulative |
|---|---|---|
| R0 Foundation & spikes | 3 weeks | 3 w |
| R1 MVP | 14–16 weeks | ~19 w |
| R2 Protocols + differentiators | 12–14 weeks | ~33 w |
| R3 Long tail | 10–12 weeks | ~45 w |

Schedule levers if time is short: cut R3 items individually; defer API design and plugins; ship per-OS JARs first.

## 12. Definition of done (per feature)

1. Requirement IDs covered with automated tests (unit + conformance/integration where applicable).
2. Works in GUI **and** CLI (or is explicitly GUI-only/CLI-only in the spec).
3. Docs page + example collection in `examples/`.
4. License gate and native smoke tests green on Windows, Linux, macOS.
