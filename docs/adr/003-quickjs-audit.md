# ADR-003 addendum — QuickJS fork audit (T0.2)

Status: accepted (Stream A). Audited: `~/Development/quickjs` (fork, MIT, QuickJS-NG **0.16.2**) and its released artifact `~/Development/orchestra/lib/quickjs-embed.jar` (8 MB).

## What the artifact contains

| Item | Finding |
|---|---|
| Payload keys | `linux-{x86_64,aarch64}`, `macos-{x86_64,aarch64}`, `windows-{x86_64,aarch64}` (matches our platform keys 1:1) |
| Shared libs | `libqjs.so` / `libqjs.dylib` / `libqjs.dll` (full QuickJS-NG, 1.0–1.35 MB each) and `libquickjs_jni.*` (13–105 KB JNI shim) |
| **Executables** | Every payload also ships `bin/qjs` / `qjs.exe`, and `org.quickjs.QuickJS.executeQjs(String...)` spawns it. **Conflicts with "DLLs not exe"; we never copy or call these.** |
| Static libs | `libqjs.a`, `libqjs.lib` (not needed) |
| Licence | MIT (Fabrice Bellard, QuickJS-NG; fork LICENSE is MIT) |
| JVM facade | `org.quickjs.QuickJS`: `new QuickJS()`, `evaluate(src[, name]) : String`, `close()`. Nothing else. |

## Gap list vs FR-JS-07 / ADR-007

| Requirement | JNI facade (`QuickJS`) | `libqjs` C API (exported) |
|---|---|---|
| Memory limit | ✗ | ✔ `JS_SetMemoryLimit` |
| Stack limit | ✗ | ✔ `JS_SetMaxStackSize` |
| Interrupt / timeout | ✗ | ✔ `JS_SetInterruptHandler` |
| Host callbacks | ✗ | ✔ `JS_NewCFunctionData` (+ `magic`) |
| Promises / job pump | ✗ (no job loop; `await` unusable) | ✔ `JS_NewPromiseCapability`, `JS_ExecutePendingJob`, `JS_IsJobPending`, `JS_PromiseState/Result` |
| JSON boundary | string only, result stringified by facade | ✔ `JS_ParseJSON`, `JS_JSONStringify` |
| Error + stack | exception message only | ✔ `JS_GetException` + `message`/`stack` props |
| ABI/version probe | ✗ | ✔ `JS_GetVersion` |
| Windows DLL name | `libqjs.dll` (mingw prefix) | same |

## Decision

1. **Do not extend the fork's C code, and do not use the JNI facade.** Bind `libqjs` directly with the JDK 25 **FFM API** (Panama): all gaps close on the JVM side. Struct-by-value (`JSValue`, 16 bytes `{union, int64 tag}`), upcall stubs for host functions and the interrupt handler.
2. Only `libqjs.{so,dylib,dll}` is bundled into Lighthouse (build task `extractQuickJsNatives` copies exactly those files plus a `.sha256` sidecar from the embed jar into generated resources `native/<platform>/`). Nothing is committed to git; the jar path is configurable via `-Plh.quickjs.jar=…` (default `~/Development/orchestra/lib/quickjs-embed.jar`).
3. Extraction, caching, hash and ABI checks live in `native-bridge` (`NativeLoader`), reusable by any future native library.

## Known remaining gaps / risks

- Only linux-x86_64 is exercised in this environment; macOS/Windows/arm64 payloads exist but are unverified until the CI matrix (T1.12.1). FFM struct-by-value passing differs per ABI (SysV, AAPCS64, Win64) but is handled by the JDK linker.
- No `setTimeout`/`fetch`/`require` polyfills yet (T1.4.2). Promises and `async/await` work through the job pump.
- A leaked JS value at `JS_FreeRuntime` can abort (assertion in the C library): every run frees contexts in `finally` and the soak test guards it.
- `qjs` executables remain inside the upstream jar. The fork's release workflow should offer a library-only bundle (follow-up for the fork, not blocking).
