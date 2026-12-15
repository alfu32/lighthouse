# Tasks — R2 (Lantern) and R3 (Harbor)

Same conventions as `tasks-r0-r1.md`. Estimates are rougher here and will be re-baselined at G1 and G2. IDs prefixed T2/T3.

## R2 — Lantern (53 ad; Excel mock deferred)

### E13 GraphQL (5 ad)
| ID | Task | Est | Deps | Spec |
|---|---|---|---|---|
| T2.13.1 | `proto-graphql` engine: query/mutation over HTTP, variables, headers/auth reuse | 1.5 | G1 | FR-GQL |
| T2.13.2 | Introspection + SDL schema loader (graphql-java), validation, schema cache | 1.5 | T2.13.1 | FR-GQL |
| T2.13.3 | Editor language profile: completion, hover docs, field hints via `lh-editor` | 1.5 | T2.13.2 | FR-GQL |
| T2.13.4 | Subscriptions over WS/SSE | 0.5 | T2.15.1 | FR-GQL |

### E14 gRPC (8 ad)
| ID | Task | Est | Deps | Spec |
|---|---|---|---|---|
| T2.14.1 | `.proto` loading (Wire schema, imports), descriptor registry | 2 | G1 | FR-GRPC |
| T2.14.2 | Server reflection client, TLS/mTLS, metadata, deadlines | 2 | T2.14.1 | FR-GRPC |
| T2.14.3 | Unary + server/client/bidi streaming with `DynamicMessage`, JSON<->proto conversion | 2.5 | T2.14.2 | FR-GRPC |
| T2.14.4 | UI: service tree, message editor with schema completion, stream log; runner support + script hooks | 1.5 | T2.14.3 | FR-GRPC, FR-PROTO-02,03 |

### E15 WebSocket and SSE (5 ad)
| ID | Task | Est | Deps | Spec |
|---|---|---|---|---|
| T2.15.1 | `proto-ws`: sessions, message log component, saved messages, reconnect, scripting hooks | 2.5 | G1 | FR-WS, FR-PROTO-02,03 |
| T2.15.2 | `proto-sse`: parser, resume, filtering, UI | 1.5 | G1 | FR-SSE |
| T2.15.3 | Runner assertions for streams ("N messages within T") | 1 | T2.15.1 | FR-PROTO-03 |

### E16 Raw TCP/UDP (6 ad)
| ID | Task | Est | Deps | Spec |
|---|---|---|---|---|
| T2.16.1 | `proto-net` transports: TCP/TLS/UDP, multicast, STARTTLS-capable `Connection`, transcript recorder | 2 | G1 | FR-NET-01,05,07 |
| T2.16.2 | `net-codec` framers (delimiter/fixed/length-field/TLV/STX-ETX-LRC) with incremental buffers | 1.5 | T2.16.1 | FR-NET-03 |
| T2.16.3 | Payload templating + helper functions (crc/hmac/packers) | 1 | T2.16.1 | FR-NET-02 |
| T2.16.4 | Request model `*.net.yaml`, termination rules, assertions, message log + hexdump UI, runner integration | 1.5 | T2.16.2 | FR-NET-01,08,09 |

### E17 Mock IdP (5 ad)
| ID | Task | Est | Deps | Spec |
|---|---|---|---|---|
| T2.17.1 | `mock-idp`: discovery, JWKS, authorize (login page/auto-approve), token for all grants, userinfo, introspect, revoke, end_session; `UserDirectory` SPI (YAML, in-memory) | 4 | T1.9.1, T1.6.* | FR-MOCK-IDP, FR-OAUTH-12 |
| T2.17.2 | Use mock-idp as default target of OAuth integration tests (replace Keycloak where possible) | 1 | T2.17.1 | FR-OAUTH |

### E18 Excel-backed mock (9 ad) — DEFERRED / BACKLOG (owner decision; not part of R2, may become a separate tool)
| ID | Task | Est | Deps | Spec |
|---|---|---|---|---|
| T2.18.1 | Workbook reader: sheet resolution by name, header validation, type mapping, error reporting | 2 | T0.7, T1.9.1 | FR-XLS-01,03,11 |
| T2.18.2 | `Users` + `Access` parsing (matrix and long form auto-detect), permission compiler, `UserDirectory` impl | 1.5 | T2.18.1, T2.17.1 | FR-XLS-06,07 |
| T2.18.3 | REST resource generation per sheet (CRUD, filter, sort, paging, bulk), authorization plugin | 2 | T2.18.2 | FR-XLS-02,07 |
| T2.18.4 | Write-through persistence: single writer queue, atomic save, `.bak`, file watch/reload, Excel-lock handling | 2 | T2.18.3 | FR-XLS-04,05,12 |
| T2.18.5 | OpenAPI auto-doc, CLI `lh mock run data.xlsx`, GUI wizard + permission-matrix viewer | 1.5 | T2.18.3 | FR-XLS-09,10 |

AC test: scenario from 02 §7.1 implemented as an automated end-to-end test (alice/bob).

### E19 OAuth-driven code generation (8 ad)
| ID | Task | Est | Deps | Spec |
|---|---|---|---|---|
| T2.19.1 | OAuth definition IR + extraction from collection auth (+ OIDC discovery, OpenAPI security schemes), `oauth.definition.yaml` export | 2 | G1 | FR-GEN-O |
| T2.19.2 | Codegen framework: JMustache, target registry, virtual FS, protected regions, determinism, CLI/GUI preview | 2 | T2.19.1 | FR-GEN-O4,6,7 |
| T2.19.3 | Client targets: Kotlin (Ktor/OkHttp), TypeScript, Python (then Java, Go, C#) | 2 | T2.19.2 | FR-GEN-O1 |
| T2.19.4 | Server targets: Spring Boot (Kotlin), Ktor, Express, FastAPI (then ASP.NET, Go) with scope guards from operation security | 2 | T2.19.2 | FR-GEN-O2 |
| T2.19.5 | Generated-project build+test in CI; end-to-end against mock-idp; Keycloak/registration stubs `P1` | (in 2.19.3/4) | — | FR-GEN-O3,8 |

(Estimate counts container-based CI harness work inside T2.19.3/4.)

### E20 Mock advanced (6 ad)
| ID | Task | Est | Deps | Spec |
|---|---|---|---|---|
| T2.20.1 | Mocks from OpenAPI and from collection examples | 1.5 | T2.21.1 | FR-MOCK-05 |
| T2.20.2 | Record & replay / proxy mode | 1.5 | T1.9.1 | FR-MOCK-06 |
| T2.20.3 | Control API (`/__lh/…`) + CLI mirror, scenarios/stateful sequences, fault injection | 1.5 | T1.9.1 | FR-MOCK-03,10 |
| T2.20.4 | WS/SSE/gRPC/UDP-TCP basic mock protocols | 1.5 | T2.14, T2.15, T2.16 | FR-MOCK-09 |

### E21 Docs, import breadth (5 ad)
| ID | Task | Est | Deps | Spec |
|---|---|---|---|---|
| T2.21.1 | OpenAPI/Swagger, HAR, WSDL-stub, `.proto`, GraphQL SDL importers | 2.5 | T1.7.1 | FR-WS-10 |
| T2.21.2 | `lh docs build` static docs generator | 1.5 | T1.8.1 | FR-DOC-02 |
| T2.21.3 | Response diff | 1 | T1.11.4 | FR-HTTP-14 |

### E22 Runner/UI hardening (5 ad)
| ID | Task | Est | Deps | Spec |
|---|---|---|---|---|
| T2.22.1 | Parallel runs with isolated scopes/cookie jars | 1.5 | T1.5.1 | FR-RUN-08 |
| T2.22.2 | JS automations (`*.lhs.js`, `lh script`) | 1.5 | T1.5.3 | FR-JS-12 |
| T2.22.3 | Accessibility pass, i18n scaffolding, snippet templates override | 1 | T1.11.* | FR-UI-05,06, FR-GEN-S2 |
| T2.22.4 | G2 gate review, perf/soak, docs | 1 | all | — |

R2 sum at face value ≈ 5+8+5+6+5+8+6+5+5 = 53 ad (E18 Excel mock excluded).

## R3 — Harbor (52 ad)

### E23 TCP/UDP negotiation designer and protocol library (20 ad)
| ID | Task | Est | Deps | Spec |
|---|---|---|---|---|
| T3.23.1 | Codec engine: declarative layouts (bit fields, conditionals, TLV, checksums), encode/decode, hex annotation, JS hooks | 3 | T2.16.2 | FR-NET-04 |
| T3.23.2 | Session IR + interpreter: states, steps (`send/expect/branch/loop/call/script/upgrade-tls`), mailbox matchers, capture to variables, virtual clock | 4 | T2.16.1, T3.23.1 | FR-NEG-01,02,04 |
| T3.23.3 | Crypto/SASL helper steps (HMAC, CRAM-MD5, SCRAM, PLAIN/LOGIN), expression language | 1.5 | T3.23.2 | FR-NEG-03 |
| T3.23.4 | Server-role execution, in-process self-test pairing, mock integration | 2 | T3.23.2 | FR-NEG-07, FR-MOCK-09 |
| T3.23.5 | Static validator/linter, fault injection decorators, results→runner reports | 2 | T3.23.2 | FR-NEG-08,09,10 |
| T3.23.6 | Designer UI: YAML + sequence diagram + state graph views, step debugger, live trace | 3.5 | T3.23.2 | FR-NEG-05 |
| T3.23.7 | Record-to-session (capture, hexdump/pcap-text import) | 1.5 | T3.23.2 | FR-NEG-06 |
| T3.23.8 | Library packs batch 1: SMTP/ESMTP+STARTTLS, POP3/IMAP, FTP/FTPS, Telnet, Redis, DNS, SOCKS, raw HTTP (sessions+mocks+tests vs containers) | 2.5 | T3.23.4 | FR-STD-02..05,07,08,10,11 |
| T3.23.9 | Library packs batch 2: TLS inspection, SSH banner/KEXINIT, NTP, MQTT raw, Modbus/OPC UA hello, syslog/SNMP/TFTP/DHCP/mDNS/SSDP/STUN, DB handshakes; pack format + user packs | (spread, see below) | T3.23.8 | FR-STD-01,06,09,12..16 |

Budget: batch 2 is time-boxed to 2 ad plus incremental additions after G3; ordering by user demand. Subtotal ≈ 22 ad at face value; plan keeps 20 with batch 2 trimmed.

### E24 Remaining protocols (14 ad)
| ID | Task | Est | Deps | Spec |
|---|---|---|---|---|
| T3.24.1 | Socket.IO v2–v4 | 2 | T2.15.1 | FR-SIO |
| T3.24.2 | SOAP/WSDL: parser, envelope builder from XSD, WS-Security UsernameToken | 3 | T2.21.1 | FR-SOAP |
| T3.24.3 | MQTT 3.1.1/5 client + UI + MQTT broker-lite mock | 3 | T2.15.1 | FR-MQTT, FR-MOCK-09 |
| T3.24.4 | MCP client (Streamable HTTP/SSE; stdio opt-in with explicit consent) | 3 | T2.15.2 | FR-MCP |
| T3.24.5 | LLM API requests: provider templates, streaming, token stats | 2 | T2.15.2 | FR-AI |
| T3.24.6 | Listen/server mode for TCP/UDP | 1 | T3.23.4 | FR-NET-06 |

### E25 Platform features (12 ad)
| ID | Task | Est | Deps | Spec |
|---|---|---|---|---|
| T3.25.1 | Plugin SPI (JS and JVM plugins), signing/trust model, examples | 3 | G2 | roadmap |
| T3.25.2 | OpenAPI editor + lint + spec↔collection sync | 4 | T2.21.1 | FR-DOC-03 |
| T3.25.3 | Scheduler daemon + run history + notifications | 2 | T1.5.3 | FR-RUN-09 |
| T3.25.4 | Secret providers (Vault, cloud, 1Password CLI) | 1.5 | T1.2.3 | FR-ENV-07 |
| T3.25.5 | DPoP, PAR, HTTP/3 spike, perf smoke mode | 1.5 | T1.6.* | FR-OAUTH-09, FR-HTTP-13, FR-RUN-10 |

### E26 Closing (6 ad)
| ID | Task | Est | Deps | Spec |
|---|---|---|---|---|
| T3.26.1 | Soak/security pass (fuzzing JS boundary and codecs, sandbox escape tests, supply-chain review) | 3 | all | 03 §10, §11 |
| T3.26.2 | Docs, examples for every protocol, library catalog | 2 | all | 03 §14 |
| T3.26.3 | G3 gate review and release | 1 | all | — |

R3 sum ≈ 20+14+12+6 = 52 ad. Droppable in order if time is short: T3.25.5, T3.25.4, T3.25.2, T3.24.5, T3.24.2, T3.23.9.

## Traceability

A generated `docs/spec/traceability.md` (task T1.12.x) maps each FR id to tasks and tests; any FR with no task is a planning bug. First pass: every FR in 02 appears above except FR-GEN-S2 (T2.22.3), FR-UI-06 (T2.22.3), FR-WS-10 (T2.21.1), FR-GIT-06 (out of scope by design).
