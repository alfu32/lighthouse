# Lighthouse — Plan

Derived from `docs/spec/` v0.1. Capacity: **one developer + coding agents**. Estimates are in **agent-assisted working days** (ad): the time for the human to specify, review and integrate, with agents doing most typing. They are provisional and re-baselined at every gate.

Task files: [tasks-r0-r1.md](tasks-r0-r1.md) · [tasks-r2-r3.md](tasks-r2-r3.md)

## 1. Milestones and gates

| Gate | After | Exit criteria (all must hold) | Budget |
|---|---|---|---|
| **G0** Foundations | R0 | Fat JAR with natives loads on Win/Linux/macOS CI; QuickJS script runs with time/memory limits from the JAR; extracted editor opens 20 MB JSON acceptably; file format v1 round-trips 50 sample collections; Excel write-through stress passes; ADRs 001–010 confirmed or amended | 15 ad |
| **G1** Beacon (R1 GA) | R1 | All P0 R1 requirements green; success metrics in 01 §4 measured; GUI and CLI parity on conformance corpus; signed per-OS JARs published | 72 ad |
| **G2** Lantern | R2 | Protocol engines (GraphQL, gRPC, WS, SSE, raw TCP/UDP), mock-IdP, OAuth codegen green in CI incl. generated-project builds | 53 ad |
| **G3** Harbor | R3 | Negotiation designer + protocol library, remaining protocols, plugins/API design as scoped | 52 ad |

Total ≈ 201 ad ≈ 40–45 calendar weeks (matches 01 §11), with ~15% contingency not included in gate budgets.

## 1b. Re-baseline: machine-time execution waves (supersedes the calendar estimates above)

Calibration from the owner: 1 human team-week ≈ 160 man-hours at 50% efficiency ≈ ~3 machine days if run sequentially, less when parallel. The `ad` figures in the task files are therefore **relative sizes**, not durations. Scheduling is by **dependency waves**; each wave runs its tasks as parallel agents in separate worktrees, and a wave ends when its tests are green and merged.

| Wave | Contents (task ids) | Blocked only by |
|---|---|---|
| W0 | T0.1 bootstrap (done: Gradle KTS skeleton), shared contracts: `core-model`, `ProtocolEngine` SPI, `ExecEvent`, script C-ABI facade interface | — |
| W1 (parallel) | T0.2/T0.2b quickjs audit+extension · T0.3 NativeLoader · T0.4 lh-editor extraction · T0.5 format v1 · T0.6 corpus · T0.7 Excel spike · T1.1.* storage · T1.2.* vars/secrets · T1.3.* http engine · T1.7.1 import framework | W0 |
| W2 (parallel) | T1.4.* scripting + shims · T1.5.* runner/reporters/CLI · T1.6.* auth/OAuth/OIDC · T1.7.2–5 importers · T1.8 snippets · T1.9 mock basic · T1.10 git | W1 contracts |
| W3 (parallel) | T1.11.* desktop app · T1.12.* packaging · conformance runs · gate G0+G1 | W2 |
| W4 (parallel) | all of R2 (E13–E22) | G1 |
| W5 (parallel) | all of R3 (E23–E26) | G2 (E23 needs T2.16) |

What genuinely cannot be compressed by adding agents: (1) cross-OS native verification needs Win/macOS CI runners and signing certificates; (2) shared contracts must be fixed before fan-out, or merges conflict; (3) human review of security-critical code (sandbox, secrets, native loader, OAuth); (4) real-server integration tests (Keycloak, Postfix, etc.) depend on container availability. Everything else is parallel.

## 2. Critical path

```
T0.1 repo/build ─► T0.3 NativeLoader ─► T1.4.x script runtime ─► T1.5 runner/CLI ─► T1.12 packaging ─► G1
        │                                   ▲
        ├─► T0.2 quickjs audit ─────────────┘
        ├─► T1.1 model/storage ─► T1.2 vars ─► T1.3 http ─► T1.5
        └─► T0.4 lh-editor ─► T1.11 desktop app (parallelizable once T1.1 + T1.3 exist)
```

Parallelizable streams once G0 passes: (A) engine/CLI, (B) desktop UI, (C) auth/OAuth, (D) importers + snippets, (E) mock engine. With one developer these are interleaved by agent sessions, one stream per agent worktree.

## 3. Working agreement for agent-assisted delivery

1. **Spec-first tasks:** each task cites FR/NFR ids and ADRs; agent prompt = task card + the relevant spec sections + module README.
2. **Contract before code:** public interfaces (Kotlin interfaces, C ABI, file schemas) are written and reviewed by the human first; agents implement behind them.
3. **Tests define done:** each task lists the tests that must pass (unit, conformance corpus, golden). No merge without green CI (`./gradlew build conformanceTest licenseCheck`).
4. **Small vertical slices**, one worktree per task, PR per task; human reviews diffs of public APIs and security-sensitive code (sandbox, secrets, native loader, auth) line by line.
5. **Conformance corpora first** (`conformance/`): collected in R0 (T0.6), used by importer, script and runner tasks.
6. **Definition of Ready:** FR ids, interface sketch, test list, dependencies done. **Definition of Done:** 01 §12.
7. Keep `docs/adr/` updated whenever a task changes an ADR decision.

## 4. Risks tracked against the plan

| Risk | Early signal | Plan response |
|---|---|---|
| `../quickjs` lacks needed C API (limits, callbacks) | T0.2 gap list large | Add T0.2b: extend fork (budget +5 ad), still inside G0 |
| Editor large-doc performance | T0.4 benchmark misses | Add virtualized read-only viewer task (+4 ad) in R1 |
| pm/bru compat longer than planned | conformance < 70% at mid R1 | Cut P1 shims (insomnia), keep pm/bru core subset |
| R1 overrun | burn-down > 110% at week 10 | Defer P1s listed as "cut line" in tasks-r0-r1.md |
| Native signing/notarization friction | T1.12 slips | Ship unsigned preview first; signing follows |

## 5. Open questions still affecting plan

OQ-1 (Excel Access layout: deferred with the Excel mock), OQ-2 (server codegen scope, default resource-server + stubs), OQ-4 (JAR flavors, default both) — all land in R2, so they can be answered at G1. OQ-6 and OQ-8 are resolved (yes).

## 6. Immediate next actions (Sprint 0, week 1)

1. T0.1 repo bootstrap (Gradle KTS skeleton, build-logic, version catalog, CI, license gate).
2. T0.2 audit of `../quickjs` (`quickjs-embed.jar`, Windows/macOS payloads, C API gaps).
3. T0.6 start corpus collection (public Postman/Bruno/Insomnia collections) in parallel.
