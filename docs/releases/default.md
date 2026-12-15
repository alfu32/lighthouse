Lighthouse preview build. Download **one** file:

- `lighthouse-<version>-<os>-<arch>.jar` (linux, macos, windows × x86_64, aarch64): the fat JAR for your platform, about 44 MB;
- `lighthouse-<version>-all.jar`: the universal fat JAR with the natives for all six platforms, about 47 MB;
- `SHA256SUMS` to verify them (`sha256sum -c SHA256SUMS`).

Run with Java 24 or newer (built and tested with 25): `java -jar lighthouse-<version>-<flavor>.jar doctor`, then `... run <collection> --env <name>`; with no arguments it opens the desktop app. The jars contain shared libraries only (no executables) and are unsigned. See docs/packaging.md.
Specs: docs/spec · Plan: docs/plan.
