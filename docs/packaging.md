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

# Native packages: AppImage, snap, MSIX

Besides the fat JARs (which need a Java 24+ you install yourself) Lighthouse is packaged with **its own Java runtime**, for Linux
(AppImage, snap) and Windows (MSIX for the Microsoft Store), for x86_64/amd64 and aarch64/arm64. Every package installs the
desktop launcher and the `lh` command. Everything is built by `.github/workflows/packages.yml` (called by the release workflow) from
the sources in `packaging/`; macOS (dmg/pkg) is not packaged yet (follow-up).

## What is inside

- **Runtime**: `jlink` of the JDK that builds the package (Temurin 25.x on CI, the same one the tests run on; the Windows arm64 package is the exception: Temurin has no Windows arm64 build of JDK 25 that CI can install, so it is built with, and bundles, the Microsoft Build of OpenJDK 25), trimmed with
  `--strip-debug --no-header-files --no-man-pages --compress zip-6`: about 76 MB on Linux x86_64 instead of a 300 MB JDK. Its version
  is in `lib/runtime/release` of the package. Modules = `packaging/runtime-modules.txt` (what `jdeps --print-module-deps
  --multi-release 25` reports for the platform jar) + `packaging/runtime-extra-modules.txt` (loaded by name, so jdeps cannot see
  them; each line says why: charsets, locale data, zipfs, PKCS#11, Kerberos/JAAS for integrated database login, SASL, JNDI DNS,
  XML signatures, `com.sun.management`, prefs, logging). `:distribution:verifyRuntimeModules` fails with the list of missing
  modules when a new dependency makes jdeps report one that the checked-in file lacks, so a missing module is caught at build time,
  not as a `NoClassDefFoundError` in the field.
- **App image** (`jpackage --type app-image`, about 133 MB on Linux): the **platform** fat JAR (not the universal one, so only that
  platform's natives), the runtime and two launchers from one jar and one main class (`lh.dist.Launcher`):
  `lighthouse` (desktop, no console window on Windows) and `lh` (command line; `lh` without arguments prints the help and never opens a
  window; it sets `-Dlh.launcher=cli`). The launchers carry `--enable-native-access=ALL-UNNAMED` themselves; there is nothing to pass.
- Vendor K3D0. The repository has **no licence file**: the AppStream `project_license` is `LicenseRef-proprietary` and the snap's
  `license` is `Proprietary` as placeholders; set both when a licence is chosen.

## Version numbers

jpackage (Windows) and the Microsoft Store need numbers. `lh.dist.pkg.PackageVersion` maps `major.minor.patch[-stage.n]` to
`A.B.C` (MSIX `A.B.C.0`: the Store requires the last part 0 and every upload higher than the last):
`A = major + 1` (the Store does not accept a first part of 0), `B = minor`, `C = patch*1000 + stage*100 + n` with stage dev 0, alpha 1, beta 2, rc 3, final 9.

| Lighthouse | MSIX / jpackage |
|---|---|
| `0.1.0-alpha.16` | `1.1.116.0` |
| `0.1.0-beta.1` | `1.1.201.0` |
| `0.1.0-rc.2` | `1.1.302.0` |
| `0.1.0` | `1.1.900.0` |
| `0.1.1-alpha.1` | `1.1.1101.0` |
| `1.0.0` | `2.0.900.0` |
| `0.0.0-dev.12` (workflow_dispatch builds, never for a store) | `1.0.12.0` |

Limits: pre-release number at most 99, patch at most 65. The order alpha < beta < rc < final is tested (`PackageVersionTest`).

## AppImage

Files: `Lighthouse-<version>-x86_64.AppImage`, `Lighthouse-<version>-aarch64.AppImage` and their `.zsync` files (update information
`gh-releases-zsync|alfu32|lighthouse|latest|Lighthouse-*-<arch>.AppImage.zsync` is embedded, so AppImageUpdate and managers can
delta-update; note GitHub's `latest` means the latest non-pre-release release, so updating only works from the first stable release on).

```
chmod +x Lighthouse-<version>-x86_64.AppImage
./Lighthouse-<version>-x86_64.AppImage              # desktop app
./Lighthouse-<version>-x86_64.AppImage lh run my-collection   # command line (also: --cli ...)
./Lighthouse-<version>-x86_64.AppImage --install    # menu entry + icons + the `lh` command for this user
./Lighthouse-<version>-x86_64.AppImage --uninstall
```

`--install` writes `~/.local/share/applications/lighthouse-ce.desktop` (Exec = this file), icons under
`~/.local/share/icons/hicolor/<size>/apps/`, and the symlink `~/.local/bin/lh` to the AppImage (started under the name `lh`, `AppRun`
runs the command line). It prints each file, never touches system folders, can be repeated, and refuses when `$APPIMAGE` is not set
(not started from the AppImage file). `--uninstall` removes exactly those files (and the link only if it points to a Lighthouse
AppImage); `~/.lighthouse` and the caches stay. Move the file first, then run `--install` again, if you relocate it.

Discoverability (what AppImage managers read): `lighthouse-ce.desktop` (Name, GenericName=API Client, Categories=Development;Network;,
StartupWMClass=`lh-dist-Launcher`, the window class Swing gives the app, checked with `xprop`), the icon as `lighthouse-ce.png` and `.DirIcon`,
and `usr/share/metainfo/io.github.alfu32.lighthouse.appdata.xml` (AppStream: summary, description, developer K3D0, homepage and bug
tracker, OARS content rating, three screenshots from this repository, one `release` entry). To list it on
[appimage.github.io](https://github.com/AppImage/appimage.github.io) the owner opens a pull request that adds `data/Lighthouse` with
the repository link (see that repository's README); nothing is submitted by the build. Tools that index it
(Gear Lever, AppImageLauncher, appimaged, AM) use the data above.

Requirements: an X11 or XWayland session with the usual desktop libraries (libX11, fontconfig), a glibc of at least **2.35** (Ubuntu 22.04,
Debian 12, Fedora 36 and newer; the limit comes from the QuickJS library `libqjs.so`, the bundled JDK needs 2.17), and FUSE 2 or
`--appimage-extract-and-run` (also set by `APPIMAGE_EXTRACT_AND_RUN=1`). Native libraries are extracted to `~/.cache/lighthouse/native`
(never into the read-only mount); settings live in `~/.lighthouse`.

## snap

Store listing: title, summary and description are in `packaging/snap/snap/snapcraft.yaml`. The Store takes them from the first upload only; after a
change run `snapcraft upload-metadata <file>.snap --force`. Banner, icon, screenshots and the dashboard settings: `packaging/snap/store/`.

`lighthouse-ce_<version>_amd64.snap` and `_arm64.snap`: base core24, strict confinement. `prepare-snap.sh` sets the grade from the
version: `devel` for a pre-release (the Store takes `devel` snaps only in edge and beta), `stable` for a plain version.

```
sudo snap install --dangerous lighthouse-ce_<version>_amd64.snap     # until it is in the Store
lighthouse-ce                       # desktop app (also in the application menu)
lighthouse-ce.lh version            # command line
sudo snap alias lighthouse-ce.lh lh # then just: lh run ...
```

Plugs: desktop, desktop-legacy, x11, wayland, unity7, opengl, home, removable-media, network, network-bind (mock servers listen). The
`lh` app has home, removable-media, network, network-bind. **Data location**: a strict snap cannot write hidden folders in the real
home, and the JVM takes `user.home` from the passwd entry (not from the `HOME` snapd remaps). So the snap's own launcher
(`packaging/snap/snap-run`) sets `LH_HOME=$SNAP_USER_COMMON/lighthouse` and `LH_NATIVE_DIR=$SNAP_USER_COMMON/native`, i.e.
`~/snap/lighthouse-ce/common/lighthouse`: settings, mock registry, JDBC drivers, proxy and TLS config. An existing `~/.lighthouse` is not
migrated (copy it there by hand). Collections are normal folders; the home plug gives access to **visible** files in the real home (a
collection in `~/api` works, one in `~/.hidden/api` does not), and removable media. Files such as `~/.gitconfig` and `~/.ssh` are
not readable (hidden), so Git over SSH from inside the snap is limited; use the AppImage or the jar for that.

File dialogs: GTK 3 is not staged (the native chooser needs schemas and themes a plain strict snap lacks), so `isGtk3Available()` is false and
FlatLaf shows the Swing dialog (`FileDialogs`, `SystemFileDialogBackend.nativeAvailable`); nothing to configure.

The snap declares the alias (`aliases: [lh]` on the `lh` app), but it is only set up automatically after the Snap Store approves it; until then `snap install` leaves just `lighthouse-ce.lh` (issue #20) and the user runs `sudo snap alias lighthouse-ce.lh lh`. After the first upload the owner asks on <https://forum.snapcraft.io> (category
"store-requests"): *"Please grant the auto-alias `lh` to `lighthouse-ce.lh` of the snap `lighthouse-ce`. `lh` is the documented command-line name of
Lighthouse (https://github.com/alfu32/lighthouse), the upstream project, whose own docs, scripts and CI examples all call it `lh`; publisher K3D0 owns the project."*

Store upload: `snapcraft register lighthouse-ce`; `snapcraft export-login --snaps lighthouse-ce --acls package_access,package_push,package_release -`
and store the output as the repository secret `SNAPCRAFT_STORE_CREDENTIALS`. A release then uploads both snaps (skipped silently without the secret):
a plain version to `stable`, `candidate`, `beta` and `edge`, a pre-release to `edge`. By hand: `snapcraft upload <file>.snap --release=<channels>`.

## MSI (double-click installer, x64)

File: `Lighthouse-<version>-x64.msi`, built by `packaging/msi/build-msi.ps1` (jpackage `--type msi` over the same app image, WiX 3.14 downloaded in the
Windows x64 job). Per-user install (no administrator prompt), Start menu entry and desktop shortcut; a fixed upgrade UUID lets a newer MSI replace an older
one. It is **unsigned**, so SmartScreen warns and download sites that check signatures may not accept it; signing needs a code-signing certificate
(not available yet). No arm64 MSI: WiX 3 is an x86 tool. First built by CI on the next release tag; it has not run locally (no Windows here).

## MSIX (Microsoft Store)

Files: `Lighthouse-<version>-x64.msix`, `-arm64.msix`, `Lighthouse-<version>.msixbundle` (both; this is what Partner Center
takes. The Packages workflow also makes a `.msixupload`, the bundle in a zip, as a workflow artifact; it is not attached to releases). They are **unsigned**: the Store signs what it publishes. An unsigned package cannot
be installed by double-clicking, and signing it with a private certificate would not honestly carry the Store publisher identity, so there is no
sideload build.

Identity (reserved by the owner): Name `K3D0.lighthouse-ce`, Publisher `CN=7F0CBC95-8035-4AF2-9B17-C38D58351CE5`, PublisherDisplayName `K3D0`, `Properties/DisplayName` `lighthouse-ce` (the reserved app name; the Store checks it),
Package Family Name `K3D0.lighthouse-ce_tfmtd4yrk952g`, Store ID `9PJMGHPS7DM2`. `MsixManifestTest` pins the first three.

Design (`packaging/msix/AppxManifest.xml.in`): two applications from the same app image under `App\`: `Lighthouse` (`lighthouse.exe`, tile and
Start entry) and `Lh` (`lh.exe`, console, its own Start entry: the Store rejects `AppListEntry="none"` as a headless app without a waiver) with an **app execution alias** `lh.exe`, so `lh` works in any terminal after
installing. Capabilities: `runFullTrust` (a Java desktop app is a full-trust Win32 app), `internetClient`, `internetClientServer` and
`privateNetworkClientServer` (mock servers listen, local servers are called). `MinVersion 10.0.17763.0` (Windows 10 1809) is the oldest release with the
execution-alias and `desktop4` elements used. Logos (StoreLogo, Square44, Square150, Wide310x150 at scales 100/200/400, Square44 target sizes
incl. unplated) are rendered from the SVG master by `lh.dist.pkg.Msix` (pure JVM, no tools).

Where it writes: user data goes to `%USERPROFILE%\.lighthouse` (outside AppData, not virtualised, shared with the jar and the CLI); the native
library cache is `%LOCALAPPDATA%\lighthouse\native`, which a packaged app sees redirected to its package folder (writable, and DLLs load from it).
Nothing is written next to the executable (the package folder is read-only).

Privacy policy URL for the listings (Partner Center, Snap Store): <https://github.com/alfu32/lighthouse/blob/main/PRIVACY.md>.

Owner steps: Partner Center > the reserved app "lighthouse-ce" > new submission > upload the `.msixbundle`; check the age rating, privacy policy URL
and the store listing text; `runFullTrust` needs the "restricted capability" justification (a Java desktop app has no packaged-UWP alternative).
For local development: `./gradlew :distribution:msixLayout` (on Windows after `:distribution:appImage`) then, in an elevated or developer-mode
PowerShell, `Add-AppxPackage -Register modules\distribution\build\packaging\msix-layout\AppxManifest.xml` registers the unpacked layout without signing.

## Building locally

```
export JAVA_HOME=<a Temurin 25 JDK>
Q="-Plh.quickjs.zip=/path/quickjs-ffi-libraries.zip -Plh.version=0.1.0-alpha.17"
./gradlew :distribution:runtimeImage $Q          # build/packaging/runtime
./gradlew :distribution:appImage $Q              # build/packaging/app-image/lighthouse (host platform only)
./gradlew :distribution:smokeTestAppImage $Q     # runs lh version, lh doctor, lh, and the desktop launcher (xvfb-run when headless)
./gradlew :distribution:appImagePackage $Q       # Linux: AppDir + .AppImage + .zsync in build/packaging/appimage-out (downloads the pinned appimagetool)
./gradlew :distribution:snapProject $Q           # Linux: snapcraft project; then `snapcraft pack` in build/packaging/snap-project
./gradlew :distribution:msixLayout $Q            # MSIX layout (any OS; Windows: after appImage; elsewhere add -Plh.msix.appImage=<dir> -Plh.msix.arch=x64)
pwsh packaging/msix/build-msix.ps1 -Layout modules/distribution/build/packaging/msix-layout -Version 0.1.0-alpha.17 -Arch x64 -Out out   # Windows SDK
```

None of these is part of `build`/`check`; the unit tests of the version mapping, manifest, assets and AppStream template run in `test`.
Validators used when installed: `desktop-file-validate`, `appstreamcli validate --no-net`. `appimagetool` and the AppImage runtime are pinned by version
and SHA-256 in `packaging/appimage/appimagetool.sha256`.

## Known limits

- Packages are built on Linux x86_64 and checked locally there; the arm64 packages, the snap build and the MSIX packing run for the first time in CI.
- No licence file in the repository (placeholders above). The MSIX is unsigned outside the Store. The AppImage `latest` update channel skips pre-releases.
- The window class is `lh-dist-Launcher` (the main class), not a friendly name; JDK 25 has no supported property to change it without reflection on `sun.awt.X11`.
- The desktop app prints two SLF4J "no-operation logger" lines on stderr when started from a terminal (a bundled library; harmless).
