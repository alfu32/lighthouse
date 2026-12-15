# 03 — Technical Specification

## 1. Technology baseline

| Concern | Decision |
|---|---|
| Language | Kotlin 2.x (JVM target), coroutines/Flow for concurrency |
| JDK | **25 LTS** minimum (FFM/Panama final; `Enable-Native-Access` manifest attribute) |
| **Build** | **Gradle with Kotlin DSL only** (`settings.gradle.kts`, `build.gradle.kts`, convention plugins in `build-logic/` as precompiled `*.gradle.kts` script plugins, version catalog `gradle/libs.versions.toml`), Gradle wrapper pinned, configuration cache and build cache on |
| Packaging | Shadow plugin (`com.gradleup.shadow`) → fat JAR |
| UI | Swing + FlatLaf (3.7.x) + **the existing editor from `../orchestra` (`GridCodeEditorAdapter`), extracted into a shared module** (ADR-004) |
| JS engine | QuickJS-NG from the owner's `alfu32/quickjs` fork (`../quickjs`): existing six-platform native payloads + JVM binding, JNI today, FFM later if needed (ADR-003) |
| HTTP | OkHttp (HTTP/1.1, HTTP/2, event timings) |
| Storage | Files (YAML) + SQLite (history, cookies, token cache) via `sqlite-jdbc` (embeds its own shared libs) |
| Git | JGit |
| Tests | JUnit 5, Kotest assertions, MockK, Testcontainers, Playwright-free GUI smoke via AssertJ-Swing |
| License gate | Gradle license report plugin; fail on denied/unknown |

## 2. Architecture overview

```
                +---------------------------+     +----------------------+
                |  app-desktop (Swing GUI)  |     |  cli (lh run/mock/…) |
                +-------------+-------------+     +----------+-----------+
                              \                              /
                               v                            v
                      +------------------------------------------+
                      |  application layer (use cases, services) |   <- same code for GUI & CLI
                      +------+-----------+-----------+-----------+
                             |           |           |
        +--------------------+   +-------+------+   +-------------------+
        |  runner-engine     |   | mock-engine  |   | codegen-engine    |
        +----------+---------+   +------+-------+   +---------+---------+
                   |                    |                     |
        +----------v--------------------v---------------------v----------+
        |  core: model · variables · auth(oauth/oidc) · scripting API    |
        |  protocol SPI · reporters · importers/exporters · storage      |
        +--+----------+-----------+------------+------------+------------+
           |          |           |            |            |
     proto-http  proto-grpc   proto-ws/sse  proto-mqtt  proto-net … (plug-ins)
           |
   +-------v---------------------------+
   | native-bridge (FFM) → lhjs shared lib (QuickJS) · sqlite · skiko-free |
   +-----------------------------------+
```

Principles:

1. **Headless-first core.** Nothing in `core`, `runner`, `mock`, `codegen`, `protocols`, `cli` depends on `java.awt`/Swing. A Gradle dependency rule (module boundary check) enforces this; CLI starts without loading GUI classes.
2. **One engine, three shells:** GUI, CLI, mock daemon all call the same application services.
3. **Protocols are plug-ins** discovered via `ServiceLoader` (SPI), so R2/R3 protocols do not touch the runner.
4. **Files are the source of truth;** SQLite is a cache/log only and always rebuildable.

## 3. Gradle project layout (Kotlin DSL)

```
lighthouse/
├─ settings.gradle.kts            // includeBuild("build-logic"), module includes, dependencyResolutionManagement
├─ build.gradle.kts               // root: lifecycle tasks only
├─ gradle/libs.versions.toml      // version catalog (all dependency versions)
├─ gradle.properties
├─ build-logic/                   // convention plugins (precompiled script plugins in *.gradle.kts)
│  └─ src/main/kotlin/
│     ├─ lighthouse.kotlin-library.gradle.kts   // Kotlin/JVM toolchain 25, detekt, ktlint, tests, license check
│     ├─ lighthouse.native-assets.gradle.kts    // consume native libs into resources
│     ├─ lighthouse.protocol-plugin.gradle.kts
│     └─ lighthouse.fatjar.gradle.kts           // shadow config, manifest, merge service files
├─ modules/
│  ├─ core-model/        ├─ core-vars/        ├─ core-auth/       ├─ core-script-api/
│  ├─ storage/           ├─ importers/        ├─ exporters/       ├─ reporters/
│  ├─ native-bridge/     ├─ script-quickjs/   ├─ http-engine/     ├─ runner/
│  ├─ mock-engine/       ├─ mock-excel/       ├─ mock-idp/        ├─ codegen/
│  ├─ git/
│  ├─ proto-graphql/ proto-grpc/ proto-ws/ proto-sse/ proto-socketio/ proto-soap/
│  ├─ proto-mqtt/ proto-mcp/ proto-ai/ proto-net/ net-codec/ net-session/ net-library/
│  ├─ app-services/      ├─ cli/              └─ app-desktop/
├─ native/                        // C/zig sources + build scripts for lhjs shared lib
│  ├─ lhjs/ (shim.c, shim.h, CMake or build.zig)  ├─ third_party/quickjs-ng/ (pinned submodule)
│  └─ prebuilt/<os>-<arch>/…      // CI output, checksummed
├─ distribution/                  // fat jar assembly, jlink/jpackage optional, docker
├─ examples/  docs/  conformance/
```

Rules:

- Dependency versions only in `libs.versions.toml`; modules use `libs.*` accessors. Typesafe project accessors enabled.
- No Groovy DSL anywhere. Shared logic in `build-logic` precompiled script plugins, not in `buildSrc`.
- Tasks: `./gradlew build` (all tests), `:distribution:fatJar`, `:native:buildAll` (CI cross-compile), `licenseCheck`, `conformanceTest`, `smokeTestFatJar`.

## 4. Native binaries and fat-JAR packaging

### 4.1 What is embedded

All native artifacts are **shared libraries** (no executables):

| Library | Source | Purpose | Platforms |
|---|---|---|---|
| `lhjs.dll` / `liblhjs.so` / `liblhjs.dylib` | our C shim + quickjs-ng | JavaScript engine | win-x64, win-arm64, linux-x64, linux-arm64, macos-x64, macos-arm64 |
| `sqlitejdbc.dll` etc. | xerial sqlite-jdbc (already packaged) | history/cookies/tokens | same set (supplied by dependency) |
| Optional: `lhcrypto` | only if a JDK API gap is found (e.g. NTLM, Hawk) | | on demand |

Everything else (HTTP, gRPC, Excel, YAML, Git, TLS) is pure JVM. No process spawning of extracted binaries, anywhere (also a security property).

### 4.2 Fat-JAR layout

```
lighthouse-<ver>-all.jar
├─ META-INF/MANIFEST.MF           Main-Class, Multi-Release: true, Enable-Native-Access: ALL-UNNAMED,
│                                  Implementation-Version, SHA of natives
├─ lh/...                         all Kotlin classes (shaded, relocated where conflicts)
├─ native/<os>-<arch>/lhjs.(dll|so|dylib)  + native/manifest.json  (name, sha256, size, abi=N)
├─ js/ (bundled, pinned JS: chai, lodash, crypto-js, dayjs, ajv, uuid, compat shims)  + js/manifest.json
├─ templates/ (codegen), schemas/, i18n/, THIRD_PARTY_NOTICES
```

Build flavors from the same sources: `-all` (every OS/arch) and `-<os>-<arch>` (one set; recommended download).

### 4.3 NativeLoader (module `native-bridge`)

1. Resolve platform key from `os.name`/`os.arch`, with override `-Dlh.native.platform`.
2. Read `native/manifest.json`; verify the expected SHA-256 (also guards against tampering and partial extraction).
3. Extract to a **content-addressed cache dir**: `${lh.native.dir ?: $XDG_CACHE_HOME or %LOCALAPPDATA%}/lighthouse/native/<sha256>/`. If present and hash matches ⇒ reuse (no re-extract). Extraction is atomic (temp + rename) and lock-guarded (multiple `lh` processes in CI).
4. Load via FFM: `SymbolLookup.libraryLookup(path, Arena.global())`; never `System.load` into the system search path.
5. ABI check: call `lhjs_abi_version()`; mismatch ⇒ fail with a clear error.
6. Failure diagnostics (noexec mount, read-only FS, AV quarantine, missing VC runtime on Windows, glibc too old) are surfaced by `lh doctor` with remedies. Fallback order: configured dir → user cache → `java.io.tmpdir`.
7. Windows: shim built statically against the C runtime (`/MT` or zig/mingw static) to avoid a VC++ redistributable dependency; DLL is Authenticode-signed in release.
8. macOS: dylib is ad-hoc/notarized signed; extraction retains signature.

### 4.4 Building natives reproducibly

- Source of truth: `native/` (quickjs-ng pinned by commit, our shim ≈ 500 LOC).
- CI cross-compiles all six targets with `zig cc` (single toolchain, no per-OS runners required for compile), runs ABI tests natively on each OS in a CI matrix, records SHA-256 into `native/prebuilt/manifest.json`, and publishes as a CI artifact consumed by `:distribution`.
- Local dev can use prebuilt artifacts (`./gradlew fetchNatives`) or build the host target (`:native:buildHost`).

### 4.5 JVM requirements and launch

- `java -jar lighthouse.jar` (GUI default), `java -jar lighthouse.jar run …` (CLI subcommand; GUI classes not touched), or wrapper scripts `lh`/`lh.cmd`.
- Manifest `Enable-Native-Access: ALL-UNNAMED` removes the FFM warning/denial.
- The jar requires a JDK/JRE 25. Optional `jpackage`/`jlink` bundles are produced separately and are not the primary deliverable.

## 5. Core design

### 5.1 Domain model (`core-model`)

Immutable Kotlin data classes, serialization via `kotlinx.serialization` + a YAML codec (`kaml` or SnakeYAML-engine with deterministic emitter).

```
Workspace ─ Collection ─ Folder* ─ Item(Request | Mock | Run | Doc)
Request { id=path, name, protocol, spec: ProtocolSpec, auth: AuthSpec?, vars, scripts{pre,post,tests}, assertions[], examples[], docs }
ProtocolSpec = Http | GraphQl | Grpc | WebSocket | Sse | SocketIo | Soap | Mqtt | Mcp | Ai | Net   // sealed, extended by plug-ins via polymorphic registry
AuthSpec = Basic | Bearer | ApiKey | Digest | OAuth1 | OAuth2(config) | Oidc(config) | AwsV4 | Ntlm | Hawk | JwtBearer | Custom
Environment { name, vars[], secrets[] }   RunPlan { items, env, data, iterations, options }
```

Example request file (`orders/create.req.yaml`):

```yaml
format: 1
name: Create order
protocol: http
http:
  method: POST
  url: "{{baseUrl}}/orders"
  headers: { Content-Type: application/json }
  body: { type: json, content: |
    { "sku": "{{sku}}", "qty": 2 } }
auth: inherit
scripts:
  post: |
    lh.test("created", () => lh.expect(lh.response.code).to.equal(201));
    lh.variables.set("orderId", lh.response.json().id);
assertions:
  - { type: status, op: eq, value: 201 }
  - { type: jsonpath, path: $.id, op: exists }
```

### 5.2 Execution pipeline (`runner`)

```
resolve plan → for each iteration → for each item:
  build effective context (scopes, inherited auth/headers/scripts)
  → pre-request scripts (outer→inner)
  → interpolate → apply auth (may trigger token flow)
  → protocol engine executes (via SPI) → events (Flow<ExecEvent>)
  → post-response scripts (inner→outer) → declarative assertions → tests
  → result record → reporters (streaming)
```

- `ExecEvent` Flow is the one contract GUI, CLI reporters and mocks' recorders consume.
- Cancellation via structured concurrency; each item has a timeout scope.
- Isolation: per-run variable store and cookie jar; no global mutable state.

### 5.3 Protocol SPI (`proto-*`)

```kotlin
interface ProtocolEngine {
    val id: String                       // "http", "grpc", ...
    val specSerializer: KSerializer<out ProtocolSpec>
    suspend fun execute(spec: ProtocolSpec, ctx: ExecContext): Flow<ExecEvent>   // unary or streaming
    fun open(spec: ProtocolSpec, ctx: ExecContext): Session?   // interactive sessions (WS/MQTT/TCP)
    val capabilities: Set<Capability>    // STREAMING, INTERACTIVE, SCRIPT_HOOKS, MOCKABLE, ...
}
interface ProtocolUi { fun editor(...): Component; fun viewer(...): Component }    // only in app-desktop, discovered by id
```

Engine libraries: HTTP/WS/SSE = OkHttp; gRPC = grpc-java (+ reflection, protobuf `DynamicMessage`; `.proto` parsing via Square Wire schema); GraphQL = graphql-java (schema/validation); Socket.IO = socket.io-client-java; MQTT = HiveMQ MQTT client; MCP = official MCP Kotlin SDK; SOAP = JAXP/Woodstox + own WSDL reader; AI = SSE + provider templates; TCP/UDP = NIO. *All licenses to be re-verified by the license gate.*

### 5.3.1 Socket and negotiation engine (`proto-net`, `net-codec`, `net-session`)

Split in three layers so each is testable alone:

1. **Transport layer** (`proto-net`): NIO/Netty-free, coroutine-based `Connection` abstraction over TCP, TLS (`SSLEngine`, supports in-place **STARTTLS upgrade** by wrapping the live socket), UDP (`DatagramChannel`, multicast), Unix sockets. Exposes `suspend send(bytes)`, `Flow<Chunk> incoming`, `upgradeTls(opts)`, `close()/halfClose()`, with timestamps and a byte-exact transcript recorder (every read/write kept for logs, retries and pcap-text export). Fault-injection decorator (delay/truncate/corrupt/reset) wraps `Connection` for FR-NEG-08.
2. **Framing and codec layer** (`net-codec`):
   - `Framer` strategies (delimiter, fixed, length-field, TLV, STX/ETX+LRC, regex-until, custom JS) turn the byte stream into messages with an incremental buffer (handles partial and coalesced reads).
   - `Codec` compiles `*.codec.yaml` into an executable layout tree: bit-level reader/writer, endianness, conditional/dependent fields (length-of, count-of, checksum-of covering ranges), enums, nested structs and repeated groups. Same definition runs encode and decode; also drives hexdump annotation in the UI. A JS hook may implement `encode/decode` for fields the declarative model cannot express.
3. **Session layer** (`net-session`): the negotiation interpreter.

```
SessionDef (YAML) ──parse/validate──> StateMachine IR
  states: { name, entry steps, transitions[{when: Matcher|Timeout|Event, do: Actions, to: state}] }
  globals: variables, framing, codec refs, role (client|server), timeouts
Interpreter (coroutine per session):
  loop: current state → run steps sequentially
        steps await on a Mailbox of framed inbound messages (matcher-driven receive with timeout)
        concurrent "background" coroutines: heartbeats, unsolicited handlers (on: matcher → action)
  every step emits ExecEvent(step, bytesIn/out, vars diff, verdict) → runner/GUI trace
```

   - **Matchers:** bytes/hex pattern with wildcards, regex (on decoded text), codec field predicates, JSONPath on decoded JSON, JS predicate, length, "any".
   - **Variable capture and expressions:** capture groups and codec fields into a session scope (merged into the standard variable scopes of 02 FR-ENV-01); expressions evaluated by a small safe expression language (`${a + 1}`, `${hex(hmac_sha256(key, nonce))}`) with QuickJS fallback for `script` steps.
   - **Roles:** the interpreter is role-symmetric: in `role: server` it uses `accept` (listen) as the first step and the same `expect/send` steps with matchers, so one definition can validate both sides and the self-test (client ⇄ server in-process over loopback or an in-memory pipe).
   - **Determinism:** explicit clock abstraction and seeded RNG so sessions replay deterministically in tests (virtual time for timers in unit tests).
   - **Static checker:** graph analysis for unreachable states, missing timeouts, undefined variables, unmatched `expect` after `send` without timeout.
   - **Debugger:** interpreter supports pause points between steps (the GUI debugger and CLI `--step` use the same hook); snapshots of variables and transcript.

Session YAML example (abridged SMTP with STARTTLS):

```yaml
format: 1
protocol: net
session:
  transport: { type: tcp, host: "{{host}}", port: 587 }
  framing: { type: delimiter, value: "\r\n" }
  states:
    start:
      - expect: { match: { regex: '^220 ' }, timeout: 10s }
      - send: "EHLO lighthouse.local\r\n"
      - expect: { until: { regex: '^250 ' }, capture: { starttls: { regex: '250[- ]STARTTLS' } } }
      - branch:
          - when: "${starttls != null}"
            do:
              - send: "STARTTLS\r\n"
              - expect: { match: { regex: '^220 ' } }
              - upgrade-tls: { sni: "{{host}}" }
              - send: "EHLO lighthouse.local\r\n"
              - expect: { until: { regex: '^250 ' } }
      - send: "AUTH PLAIN ${b64('\0' + user + '\0' + pass)}\r\n"
      - expect: { match: { regex: '^235 ' }, onMismatch: { fail: "auth rejected: ${last}" } }
      - send: "QUIT\r\n"
      - expect: { match: { regex: '^221 ' } }
      - close: {}
```

**Library packs** (`library/net/<proto>/`) are data: session, codec, request templates, mock counterpart, tests. They are validated in CI against real servers (Testcontainers: Postfix/MailHog, vsftpd, Redis, CoreDNS, Mosquitto, a Telnet echo) and against their own mock counterpart. Any protocol too stateful for the declarative model (e.g. full SSH, full TLS) is limited to inspection/probe scope in the spec (FR-STD-01/06) and uses JVM libraries (`SSLEngine`, JSch-style KEXINIT parsing) rather than reimplementing crypto.

**Mocking:** `mock-engine` hosts `net-session` in server role (`FR-MOCK-09`); the mock YAML references a session or a codec plus reply rules.

### 5.4 Scripting (`script-quickjs`, `core-script-api`)

- **C ABI of `lhjs`** (minimal, stable, versioned): `rt_new(limits)`, `ctx_new`, `eval(src,name)`, `call`, `set_host_fn(name, cb)`, `promise_resolve/reject`, `run_jobs`, `set_interrupt(cb)`, `mem_usage`, `free`. Values cross the boundary as **JSON strings or length-prefixed byte buffers** (no object-handle leakage into Kotlin), which keeps the binding small and leak-safe.
- **Kotlin side:** `ScriptRuntime` = one QuickJS runtime pinned to one dedicated thread (QuickJS is not thread-safe); a pool of N runtimes; contexts are per-script-execution and disposed after (fresh isolation each run; optional warm context reuse for mock handlers).
- **Host functions** (async via promises): `__http.send`, `__vars.get/set`, `__cookies.*`, `__log`, `__crypto.*` (delegated to JCA for speed/safety), `__fs.readCollectionFile` (sandboxed to collection root, read-only).
- **Bootstrap bundle** (`js/`): polyfills (`console`, timers, `URL`, `TextEncoder`, `Buffer`, `atob/btoa`, `fetch`), `lh` API, compat shims (`pm`, `bru`, `insomnia`), bundled libs. Bundle is pre-compiled to QuickJS bytecode at build time per ABI version for faster startup (fallback to source).
- **Limits:** memory via `JS_SetMemoryLimit`, stack via `JS_SetMaxStackSize`, time via interrupt handler polling a deadline; exceptions carry mapped source name/line.
- **Reuse:** Bruno's MIT `bruno-js` shim code and `postman-sandbox` ideas serve as compat reference; copied JS stays headed with license and is bundled through esbuild at build time (Gradle task `bundleJs`, run with a pinned Node **only at build time, never shipped**; output committed hash-checked).
- **Mock handlers** use the same runtime pool.

### 5.5 OAuth/OIDC (`core-auth`)

- Pure Kotlin on top of `http-engine`; JOSE (JWT/JWKS) via Nimbus JOSE+JWT (Apache-2.0).
- State machine per grant, each a testable pure `Flow` of steps (build authorize URL → await redirect → token request → store).
- Redirect capture: embedded loopback listener (JDK `HttpServer`), `Desktop.browse` when available, otherwise prints URL (headless).
- Token store: SQLite table `tokens`, values encrypted with AES-256-GCM; key from OS keystore (Windows DPAPI/Credential Manager, macOS Keychain, Linux Secret Service via DBus-Java; fallback passphrase / `LH_MASTER_KEY`).
- Discovery cache with ETag/TTL; JWKS cache with rotation on `kid` miss.

### 5.5.1 KeePass integration (`secrets-keepass`)

- Pure JVM (no new natives). Candidate base: KeePassJava2 (Apache-2.0, KDBX 3/4); fallback: own codec on Bouncy Castle (Argon2, ChaCha20, Twofish, AES-KDF). License gate decides; verify Argon2 implementation is pure Java.
- `SecretProvider` SPI in `core-vars` (`resolve(ref): SecretValue?`, `isUnlocked`, `lock()`); `kp:` provider registered through the same `{{prefix:ref}}` hook the interpolator uses for dynamic variables, so scripts, auth, mock templates and runner all get it uniformly.
- Decrypted material lives only in `CharArray`/zeroizable buffers inside the provider; idle timer locks and zeroes. Nothing decrypted is logged (Redactor registers every resolved value) or written to history/state.db.
- Writes: edit in memory, serialize through the full KDBX pipeline, write temp + fsync + rename, keep `.bak`, verify by re-opening before replacing; compare mtime/hash at save to detect external changes (KeePassXC may have the file open).

### 5.6 Mock engine (`mock-engine`, `mock-excel`, `mock-idp`)

- Server: **Ktor server on Netty** (HTTP/1.1, HTTP/2, TLS, WS, SSE) or JDK `HttpServer` for minimal mode; chosen: Ktor/Netty.
- Router compiles `*.mock.yaml` routes to a matcher tree; response pipeline: match → scenario state → template (Mustache-like + JS expressions) → delay/fault → write.
- Lifecycle: `MockManager` (start/stop/reload/status); GUI binds to its `StateFlow`; CLI daemon persists `~/.lighthouse/run/mocks.json` (pid, ports) and exposes the control API on a local-only socket.
- **Excel** (`mock-excel`): Apache POI **streaming read** (`XSSF` SAX / `fastexcel-reader`) into an in-memory typed table store (`Map<sheetName, Table>`); writer applies row operations via POI `XSSFWorkbook` on a single-threaded write queue, saves to temp then atomic rename, keeps `.bak`; sheets matched by **normalized name** (trim, case-insensitive, duplicates = startup error). `Users` and `Access` are parsed first; `Access` matrix/long form auto-detected; permissions compile to `Map<UserId, Map<SheetName, Set<R|W|D>>>`; authorizer is a Ktor plugin evaluated before routing. File watcher (NIO WatchService + size/mtime debounce) for external edits; detect Excel lock file `~$name.xlsx`.
- **Mock IdP** shares the `Users` abstraction (`UserDirectory` SPI: YAML, Excel, in-memory), signs with an ephemeral or configured key, and implements the grants in FR-OAUTH-01 so the same collection tests work offline.

### 5.7 Codegen (`codegen`)

- Pipeline: collection → **OAuthDefinition IR** (normalized YAML/JSON model) → target generator → file tree (virtual FS) → preview/write.
- Templates: Mustache (JMustache, BSD) with helper functions; one directory per target under `templates/<kind>/<target>/` with a `target.yaml` (files, language, post-steps).
- Protected regions (`// <lh:keep id="…"> … // </lh:keep>`) merged on regeneration.
- Golden tests: for each target generate → compile/run tests in CI containers (Gradle/npm/pytest/go/dotnet) → also run generated server against the mock IdP + collection to prove end-to-end.

### 5.8 Importers/exporters

- Streaming parsers into the common IR with a diagnostics list (unsupported fields). Postman v2.1 via JSON schema-aware models; Bruno `.bru` via a hand-written parser (grammar reused from Bruno's MIT sources as reference, tests ported); Insomnia v4/v5 JSON/YAML; OpenAPI via swagger-parser (Apache-2.0); HAR; cURL parser (shlex-style).
- Round-trip tests on the conformance corpus (`conformance/corpus/`).

### 5.9 Storage and state

- Settings: `~/.lighthouse/settings.yaml`; per-collection overrides in `lighthouse.yaml`.
- SQLite `~/.lighthouse/state.db`: `history`, `cookies`, `tokens`, `mock_log`, `run_history`; migrations via Flyway-lite (own, trivial).
- Secrets file `collection/.lighthouse/secrets.enc` (git-ignored).

## 6. UI architecture (`app-desktop`)

**ADR-004** (revised): Swing + FlatLaf (look & feel, dark/light) + JTree/JTable (virtualized) + a docking approach chosen in R0. The **code editor is reused from the owner's existing project in `../orchestra`** (Gradle root project `threadwork`; class `com.threadwork.app.editor.GridCodeEditorAdapter`, ~1.9k lines, custom-painted Swing component). From inspection it already provides: regex syntax highlighting (`RegexSyntaxHighlighter`), a completion popup with keyboard/mouse navigation, code folding with folded-line summaries, hover popups, diagnostics, a pinned header, semantic identifier colors, and a palette abstraction, all behind a `CodeEditorAdapter` interface (`setText/getText/setLanguage/setReadOnly/setDiagnostics`, `onCompletionRequested`, `onHoverInfoRequested`, …). It replaces the earlier RSyntaxTextArea plan.

Reuse plan:
1. Extract the `editor` package (and the generic parts of `completion-core`) into a standalone module `lh-editor` (Kotlin, Swing, FlatLaf-only dependency), consumed by both Threadwork and Lighthouse via included build or published artifact. Decouple Threadwork-specific types (`NodeTextSection`, `TechnologyMetadata`, `NodeId`) behind generic `EditorContext`/`LanguageProfile` interfaces.
2. Add language profiles needed here: JSON, XML/HTML, YAML, JavaScript (with `lh/pm/bru` API completion), GraphQL, protobuf, plain/hex. Highlighters stay regex-based initially; `completion-core` already has a Tree-sitter provider for deeper analysis.
3. Gaps to verify and close for an API client (not evidenced in the code inspected): large-document performance (line index, lazy highlighting, read-only mode for >5 MB bodies), find/replace with regex, JSON/XML-aware folding, `{{variable}}` highlighting and hover, bracket matching, undo coalescing, IME, accessibility.
4. License: no LICENSE file was found at the root of `../orchestra`. As the owner's code, the extracted `lh-editor` should be explicitly licensed MIT.

Compose Desktop stays rejected (this product is editor-dominated). JCEF/Monaco stays rejected (~200 MB native Chromium, conflicts with fat-JAR goals). **Spike gate (R0, 3 days):** open a 20 MB JSON in the extracted editor with fold/search/scroll, JSON-schema completion, dark theme on Win/Linux/macOS. If large-document performance fails, add a virtualized read-only viewer for responses and keep the editor for authoring.

- MVVM-ish: Kotlin `StateFlow` view-models in `app-services`; Swing views subscribe on EDT via a `flow.collectOnEdt` adapter. No business logic in views.
- Long operations never on the EDT; streaming message logs batched to 60 fps.
- Large response viewer: memory-mapped file model, line index, lazy highlighting.

## 7. CLI (`cli`)

- Library: Clikt (Apache-2.0). Commands: `run`, `mock (run|start|stop|status|logs)`, `gen`, `import`, `export`, `docs`, `script`, `doctor`, `version`, `completion`.
- GUI is launched by `lh` with no args or `lh gui` (when a display is available); otherwise prints help.
- Output contracts: human text, `--json` (stable schema), exit codes per FR-RUN-02.

## 8. Concurrency and resources

- Dispatchers: `IO` for network/files, a single-thread dispatcher per QuickJS runtime, `Dispatchers.Swing`/EDT adapter for UI.
- Back-pressure on streams (bounded channels, drop-oldest option for logs).
- Resource accounting: sockets/threads/runtimes owned by scopes; `AutoCloseable` everywhere; leak tests (JVM + native memory) in nightly soak.

## 9. Architecture decision records (summary)

| ADR | Decision | Alternatives rejected | Rationale |
|---|---|---|---|
| 001 | Files (YAML) as source of truth, Git as collab | Proprietary DB/cloud | Target audience; diff/merge; offline |
| 002 | Headless-first core with enforced module boundaries | GUI-centric app with CLI bolted on | Offscreen runner/mocks are core requirements |
| 003 | **QuickJS-NG via the owner's `alfu32/quickjs` fork (`../quickjs`)**, which Threadwork already consumes as `quickjs-cli.jar`/`quickjs-embed.jar`: six-platform shared-library payloads (`libquickjs_jni.so`, `qjs.so`, Windows DLLs, macOS dylibs), JNI facade `org.quickjs.QuickJS`, CI release pipeline. Lighthouse adds a thin sandbox layer (memory/stack/interrupt limits, JSON boundary, host-function callbacks), in C if the fork's API lacks them, then optionally moves the Kotlin side to FFM. Third-party bindings (quickjs-kt, Zipline) are fallbacks only | JavaScriptCore; Rhino/GraalJS; V8 (Javet) | JSC has no practical cross-OS embeddable build for JVM; Graal is a JVM-heavy dependency; V8 is huge (~30 MB+/OS) and slower to start; QuickJS is ~1 MB, ES2023, fast startup, embeddable, MIT |
| 004 | Swing + FlatLaf + **reused `../orchestra` editor (`lh-editor`)** | RSyntaxTextArea, Compose Desktop, JavaFX+WebView, JCEF/Monaco | Editor already built (folding, suggest, hover, diagnostics), same stack, no heavy natives, owner controls it |
| 005 | OkHttp for HTTP/WS/SSE | JDK HttpClient, Ktor client | Event listener timings, HTTP/2, proxies/TLS control, maturity |
| 006 | Shared libs only, extracted to a content-addressed cache and loaded by FFM; no child processes | JNI with `System.loadLibrary`; executables | Matches "DLL not exe"; safer; AV/audit friendly; simpler cleanup |
| 007 | JSON-string/byte-buffer boundary for JS | Object handle proxies | Smaller ABI, fewer leaks, easier fuzzing |
| 008 | Gradle Kotlin DSL + convention plugins + version catalog | Groovy DSL, Maven, buildSrc | Per user direction; type-safe, consistent builds |
| 009 | Excel via POI streaming + single writer queue + atomic replace | Embedding SQLite and syncing to xlsx | Excel is required as persistence layer, simplest honest model |
| 010 | Template-based codegen with an IR | AST generation per language | One IR, community-extensible templates, deterministic output |

## 10. Security design

| Area | Controls |
|---|---|
| Script sandbox | No ambient FS/network/process; allow-listed host APIs; limits (time/mem/stack); per-script fresh context; `require` limited to bundled and collection-relative modules; path traversal checks |
| Secrets | Encrypted at rest (AES-GCM, OS keystore key); never in logs/reports/exports (redaction rules by variable flag and by pattern); masked in UI; clipboard-copy warns |
| Native code | Hash-verified extraction, signed binaries, no exec; minimal C surface; fuzzed ABI (libFuzzer on `eval`/boundary parsers) |
| Network | TLS verify default on; warn when disabled; mocks bind to loopback by default and warn when exposing `0.0.0.0` |
| Imports | Treat imported collections as untrusted: scripts disabled until the user approves ("trust this collection" per path hash); CLI requires `--trust` or `LH_TRUST=1` |
| OAuth | PKCE default for code flow; `state`/`nonce` checked; loopback redirect only on 127.0.0.1/::1; refuse non-HTTPS endpoints unless explicitly allowed (localhost exempt) |
| Supply chain | Pinned deps with checksum verification (Gradle dependency verification), license gate, SBOM (CycloneDX) generated per release, reproducible builds |
| Mock | Excel passwords: prefer hashed; plain accepted for test data with a warning; XXE-safe XML parsing; zip-bomb limits on xlsx |
| Updates | Opt-in only, signature-verified (R3) |

## 11. Testing strategy

| Layer | Approach |
|---|---|
| Unit | JUnit5/Kotest on core, auth state machines, importers, matchers |
| Conformance | `conformance/` corpora: Postman/Bruno/Insomnia collections and script snippets, expected outputs; % reported in CI; regressions block |
| Contract | Protocol engines against real servers via Testcontainers (Keycloak for OIDC, a gRPC echo/reflection server, Mosquitto, a Socket.IO server, a SOAP service) and against our own mock engine |
| Native | CI matrix on win/linux/macos × x64/arm64 (where runners exist): load, ABI, memory-limit, interrupt, soak; fat-JAR smoke test (`java -jar … doctor && run sample`) |
| GUI | AssertJ-Swing smoke flows (send request, run collection, start mock), screenshot diffs minimal |
| Codegen | Generate → build → test generated projects in containers |
| Excel mock | Property tests for permission matrix, concurrency tests (parallel writes), corrupt/locked-file cases |
| Performance | JMH for interpolation, matcher, JS boundary; budgets enforced in nightly |
| Security | Fuzz JS boundary and parsers; dependency scanning; script sandbox escape tests |

Agent-assisted development guardrails: each module has a `README` with its public contract, a conformance/golden suite, and CI that must be green before merging agent output; prompts/templates for agents live in `docs/agents/`.

## 12. CI/CD and release

- GitHub Actions: `build` (Gradle, unit), `natives` (zig cross-compile + per-OS load tests), `conformance`, `integration` (Testcontainers), `license-sbom`, `package` (fat JARs: universal + per-OS, checksums, signatures), `smoke` (run released JAR on each OS), `release` (GitHub Releases, optional Homebrew/Scoop/Winget manifests, Docker image).
- Versioning: semver; file format and CLI contracts versioned independently (documented).

## 13. Performance budgets (initial)

| Item | Budget |
|---|---|
| Cold start to window | ≤ 3 s |
| `lh run` JVM start + 1 request | ≤ 1 s excluding network |
| JS context create + run trivial script | ≤ 5 ms warm / ≤ 30 ms cold |
| JS ↔ host call | ≤ 50 µs per call |
| Mock throughput (static route) | ≥ 5k req/s on reference laptop |
| Excel mock read at 100k rows | ≤ 5 s load; write-through p95 ≤ 250 ms (small writes) |

## 14. Documentation deliverables

User guide, CLI reference (generated), file-format reference (JSON Schema published in `schemas/`), scripting API reference (also shipped as editor completion data), mock/Excel guide, OAuth/codegen guide, contributor guide, `THIRD_PARTY_NOTICES`, ADR log (`docs/adr/`).

## 15. Technical risks and R0 spike list

| Spike | Question | Exit criterion |
|---|---|---|
| S1 Native loader + QuickJS shim | Can we load `lhjs` on all six targets from the fat JAR and run scripts with limits/interrupt? | `doctor` + sample script green on CI matrix |
| S2 Existing bindings | Does `../quickjs` (`quickjs-embed.jar`) expose what we need (memory/stack/interrupt limits, host callbacks, promises/job pump, bytecode precompile, Windows DLL name/arch coverage)? What must be added in C? | Gap list; decide extend-fork vs fallback binding |
| S3 Editor | Does the extracted `../orchestra` editor meet the ADR-004 spike gate? | See §6 |
| S4 Format | Is the YAML file format merge-friendly and round-trips Postman/Bruno corpus? | Round-trip tests pass on 50-collection sample |
| S5 Excel write-through | Atomic save under concurrent writes while Excel has file open | No corruption in 10k-op stress test |
| S6 Fat JAR size | Universal JAR size/startup acceptable? | Report size; decide OQ-4 |
