# Packaging: the fat JARs

Lighthouse is released as **fat JARs**: one file with the classes of every module, all third-party libraries and the native
shared libraries QuickJS needs. There is nothing to unzip or install; you need Java.

```
java -jar lighthouse-<version>-all.jar version
java -jar lighthouse-<version>-all.jar doctor
java -jar lighthouse-<version>-all.jar run path/to/collection --env staging -r console -r junit -o reports
java -jar lighthouse-<version>-all.jar            # desktop app (CLI help when there is no display)
java -jar lighthouse-<version>-all.jar gui path/to/collection
```

(An alias such as `alias lh='java -jar ~/lighthouse.jar'` makes it read like the `lh` commands in the rest of the docs.)

## Which file to download

| File | Natives inside | Size | Use it when |
|---|---|---|---|
| `lighthouse-<version>-<os>-<arch>.jar` for `linux`, `macos`, `windows` × `x86_64`, `aarch64` | that platform only | about 44 MB | you know the machine (CI images, your laptop) |
| `lighthouse-<version>-all.jar` | all six platforms | about 47 MB | one file must run anywhere (shared drive, a repo checked out on several OSes) |
| `SHA256SUMS` | | | verify with `sha256sum -c SHA256SUMS` |

Both come from the same build and the same classes. A per-platform jar started on another platform says so and names the
universal jar:

```
[FAIL] library libqjs.dylib: not bundled for macos-aarch64 (resource native/macos-aarch64/libqjs.dylib). This jar bundles natives for: linux-x86_64. Download the universal lighthouse-<version>-all.jar, or the jar built for macos-aarch64, from the release page.
```

(the same sentence is the error of any command that needs the engine, such as `run`)

## Requirements

- **Java 24 or newer**; Lighthouse is built with JDK 25 and only 25 is tested. On an older Java the jar prints
  `Lighthouse needs Java 24 or newer, but this is Java 21 …` and exits with 1 (rather than a class-version error).
- The manifest sets `Enable-Native-Access: ALL-UNNAMED`, so there is no FFM warning and no `--enable-native-access` flag to pass.
- A display for the desktop app. Without one, no arguments prints the CLI help and `gui` exits with code 2 and a message.

## The native libraries

The jar contains **shared libraries only, never an executable**, and Lighthouse never runs anything it extracts.

- Inside the jar: `native/<os>-<arch>/libqjs.so|dylib|dll`, a `.sha256` next to each, and `native/manifest.json`
  (name, sha256, size per library; the manifest's own hash is in the jar manifest as `Lighthouse-Natives-Sha256`).
- At the first use the library for the current platform is **extracted once** into a content-addressed cache and loaded
  from there with the JDK FFM API (not `System.load`, no system search path). The directory is named by the file's sha256, so a
  new Lighthouse version with the same library reuses it, and a changed file can never be mistaken for an old one.
- Where it goes, first usable wins:
  1. `-Dlh.native.dir=<dir>`
  2. `LH_NATIVE_DIR=<dir>`
  3. the per-user cache: `$XDG_CACHE_HOME/lighthouse/native` or `~/.cache/lighthouse/native` (Linux), `~/Library/Caches/lighthouse/native` (macOS), `%LOCALAPPDATA%\lighthouse\native` (Windows)
  4. `<java.io.tmpdir>/lighthouse-native-<user>`

  Option 1 and 2 are used as given: `<dir>/<sha256>/libqjs.so`.
- `lh doctor` shows the platform, which natives the jar carries, which directory was used and the sha256 it loaded.

### If the library cannot be loaded

| Symptom | Cause and fix |
|---|---|
| `doctor` says a cache dir is not writable | a read-only home (containers, some CI): set `LH_NATIVE_DIR` to a writable directory |
| `cannot load <path> (noexec mount, antivirus quarantine, or wrong architecture?)` | the directory is mounted `noexec` (often `/tmp`): point `LH_NATIVE_DIR` at an exec-mounted directory; or see the next two rows |
| the file disappears after extraction | antivirus quarantine (mostly Windows): allow-list the cache directory or move it with `LH_NATIVE_DIR` |
| `not bundled for platform …` | wrong per-platform jar; use the universal jar or the right one. Platforms are `linux`, `macos`, `windows` × `x86_64`, `aarch64` |
| `needs Java 24 or newer` | start the jar with a newer JDK |

Other native files inside the jar belong to dependencies and sit in their own folders, where those libraries find them:
FlatLaf's window-decoration libraries (`com/formdev/flatlaf/natives/`) and JNA's `jnidispatch` for many platforms
(`com/sun/jna/…`, used by the CLI's terminal detection). They are shared objects too; Lighthouse's own code never loads them
by path. JNA alone brings about 180 files (5 MB uncompressed, 1.8 MB inside the jar) for platforms from AIX to Windows ARM. They could be pruned per platform to make the platform jars about 1.7 MB smaller; this is not done because the effect on terminal detection on the pruned platforms was not tested.

**Open and save dialogs.** The operating system's own file dialogs (Windows, macOS, GTK 3 on Linux) come from the same FlatLaf
library: `SystemFileChooser` calls `com/formdev/flatlaf/natives/` (`flatlaf-windows-x86_64|x86|arm64.dll`,
`libflatlaf-macos-x86_64|arm64.dylib`, `libflatlaf-linux-x86_64|arm64.so`, all in every jar), which FlatLaf extracts to
`<java.io.tmpdir>/flatlaf.temp` and loads in-process; on Linux it opens GTK 3 (`libgtk-3.so.0`) itself. No external program
(zenity, kdialog, a portal client) is ever started. Without a usable library or GTK 3 (or on a Wayland-native Java toolkit, or
with a `noexec` temp directory) the dialogs are Swing's, and **Preferences > Window > Use system file dialogs** switches to
Swing on purpose.

Other bundled resources: the JetBrains Mono code font (four TTF faces, SIL OFL 1.1, `com/formdev/flatlaf/fonts/jetbrains_mono/`,
about 1.1 MB) with its licence text `OFL.txt`; see `THIRD-PARTY-NOTICES.md`. `JarContentTest` asserts both are in every jar.

## What is merged and what is dropped

- `META-INF/services/*` are **merged** (all protocol engines, gRPC name resolvers, load balancers and channel providers, the
  OkHttp and Kotlin services). `java -jar <jar> --lh-selfcheck` prints what the running jar sees.
- Dropped: signature files (`*.SF`, `*.RSA`, `*.DSA`, `*.EC` — a re-packed jar would fail verification), `INDEX.LIST`,
  `module-info.class` (the jar runs on the class path), `META-INF/maven/**`. `NOTICE` and `LICENSE` files are concatenated.
- Packages are **not relocated**. `verifyShadingConflicts` found no clashes that matter: the 13 differing duplicates are
  OSGi bundle metadata, ProGuard rule snippets and the `google/protobuf/*.proto` sources that both protobuf-java and Wire ship
  (Wire's copy, which includes a newer `descriptor.proto`, wins; this is asserted).
- Kotlin: dependencies ask for `kotlin-stdlib` versions from 1.9.23 to 2.1.21; all resolve to the 2.2.0 the modules are compiled
  with, and the jar contains a single copy.

## Building

```
# local development: reuse the embed jar from ../orchestra (provides the natives for the platforms it has)
./gradlew :distribution:assemble -Plh.quickjs.jar=$HOME/Development/orchestra/lib/quickjs-embed.jar -Plh.version=0.1.0-dev

# what CI and releases use: the fork's release asset with all six platforms
gh release download 0.16.2 -R alfu32/quickjs -p quickjs-ffi-libraries.zip -D /tmp/qjs
./gradlew build :distribution:fatJars -Plh.quickjs.zip=/tmp/qjs/quickjs-ffi-libraries.zip -Plh.version=1.2.3
```

Outputs are in `modules/distribution/build/libs/`: `lighthouse-<version>-all.jar` and one `lighthouse-<version>-<os>-<arch>.jar`
per platform whose natives were available. `assemble` builds the universal jar and the jar for the machine you are on
(`-Plh.dist.platform=<os>-<arch>` overrides it). The version comes from `-Plh.version` (default `0.1.0-dev`) and is what
`lh version`, the desktop title bar and the About box show. `./gradlew :cli:distZip` still builds the older zip with launcher
scripts (releases up to v0.1.0-alpha.3 shipped only that; it is not published any more).

## Icons

The icons are released next to the jars: `lighthouse.ico`, `lighthouse.svg`, `lighthouse.png` (512 px) and `lighthouse-icons-<version>.zip` with `svg/`, `png/<variant>/<size>.png`, `ico/`, `icns/` and a `README.txt`. All are listed in `SHA256SUMS`.

- **Masters** are hand-written SVGs in `docs/assets`: `lighthouse-icon.svg` (colour) and the one-colour designs `lighthouse-icon-black`, `-white`, `-mono-tile`, `-mono-tile-light` and `-symbolic` (`currentColor`). The one-colour ones are a separate drawing, not a desaturated copy: stripes are cut out of the tower, the beams are solid wedges. `-small` masters (no stripes, bolder beams, a sea line on the pixel grid) are used for 24 px and below.
- **Rendering** is `:app-desktop:renderIcons`: a small program in the `icontools` source set (JSVG and Java2D, fixed rendering hints, no external tools) writes `build/icons/{png,ico,icns}`. PNGs are 16, 20, 24, 32, 40, 48, 64, 128, 256, 512, 1024 px. ICO files hold 16 to 256 px (32-bit BMP pictures below 256, PNG at 256); ICNS files hold PNG pictures (`icp4`..`icp6`, `ic07`..`ic14`).
- **Committed outputs**: the window icon PNGs (`modules/app-desktop/src/main/resources/lh/app/icons/lighthouse[-black|-white]-<size>.png`) and `docs/assets/lighthouse*.ico`, so a plain checkout builds and the repository shows them. After changing a master run `./gradlew :app-desktop:generateIcons`. `IconsUpToDateTest` (in `test`, so in `check` and CI) renders into a temporary directory and fails when a committed file differs from its master. It compares decoded pixels with a tolerance of 12 per channel rather than bytes, because PNG encoders and anti-aliasing may differ between JDKs and operating systems.
- **Release**: `./gradlew :distribution:iconsZip` builds the zip; `:distribution:releaseIcons` lays out the zip and the three top-level files in `modules/distribution/build/release-icons`, which the release workflow copies to the files it publishes. `:distribution:verifyIconsZip` (part of `check`) lists the zip.

## Verification (part of `./gradlew check` and of CI)

| Task | What it proves |
|---|---|
| `:distribution:verifyShadingConflicts` | no unexplained differing duplicate between dependencies; report in `build/verification/shading-conflicts.txt` |
| `:distribution:verifyFatJars` | the jars on disk: no duplicate entries or signatures; only `libqjs` files, sidecars and `manifest.json` under `native/`; every native is a real shared object and not an executable (ELF `ET_DYN`, Mach-O `MH_DYLIB`, PE with the DLL flag); no `.exe`/`.bat`/`.sh`/`qjs` anywhere; manifest hashes and sizes match; per-platform jars carry exactly their platform; merged services; Wire's `.proto` wins |
| `:distribution:smokeTestFatJar` | the real `java -jar` with a fresh native cache: `lh version` equals the injected version, `doctor` loads from the hash-named cache (cold and warm), a collection with a QuickJS test script runs against a local server, the engines and gRPC providers are registered, no-argument and `gui` behave headless, an unsupported platform gets the explanatory message |

CI (`CI=true`) checks every per-platform jar and runs the smoke test with this OS's jar on Linux, Windows and macOS. On a
developer machine only the host's jar is scanned unless `-Plh.verify.allFlavors=true` is given.

**What is not verified on a single machine:** a Windows or macOS jar was never *run* on Linux; their natives are checked for
their file format only. The CI matrix runs each OS's own jar. The jars are **unsigned** (no code signing, no notarization),
so macOS Gatekeeper and Windows SmartScreen behaviour for a downloaded jar and its extracted library has not been assessed.

## Timings (Linux x86_64, JDK 25, universal jar, warm file cache)

`lh version` about 0.27 s; `lh doctor` about 0.33 s, cold (extracting the 1.3 MB library) and warm alike; resident memory for
`lh version` about 83 MB. The desktop app was started from the jar on a virtual display (Xvfb) and rendered its main window with nothing on stderr; start-up time of the window was not measured.
