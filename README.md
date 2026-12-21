<p align="center"><img src="docs/assets/lighthouse-icon.svg" width="128" alt="Lighthouse"></p>

# Lighthouse


An API client IDE in Kotlin: collections as local files in Git, scripts on QuickJS, headless runs, mock servers, OAuth/OIDC. **Preview software, not production ready.**

- **Protocols:** HTTP, GraphQL, gRPC, WebSocket, Socket.IO, SSE, SOAP, MQTT, MCP, AI/LLM, SQL over JDBC (PostgreSQL, SQLite, H2 and SQL Server drivers bundled, MySQL, MariaDB, Oracle, Db2 and others downloaded on request with a checksum check, or added as a JAR), raw TCP/UDP and multistep negotiations.
- **One file to run:** `java -jar lighthouse-<version>-all.jar` opens the desktop app; with arguments it is the `lh` command line (`java -jar lighthouse-<version>-all.jar run ./collection`). Needs Java 24 or newer.
- **Response viewers:** Pretty, Raw, Hex (selection, copy as hex/text/base64/C array, go to offset, find, number inspector) and Image (PNG, JPEG, GIF, BMP, TIFF, ICO, SVG) picked from the content type and the bytes, for HTTP bodies and for binary frames of WebSocket, MQTT and raw sockets. ![hex viewer](modules/app-desktop/docs/response-hex.png)
- **Desktop layout:** one title bar (icon, menus, open / import / export / save / undo / redo / settings buttons, the open collection, the version and the command palette) above a row that switches between Requests, Runner, Mocks, Git and KeePass. Preferences > Window turns the combined title bar off for a native one. Open/save dialogs are the operating system's own (Windows, macOS, GTK on Linux; from FlatLaf's bundled library, no external program); Preferences > Window > Use system file dialogs switches back to Swing's. ![title bar](modules/app-desktop/docs/title-bar.png)
- **Left panel, four trees of one shape** (Global, then one node per open collection, folders below): *Collections*, *Variables* (collection variables, environments with the active one marked, folder variables), *Scripts* (script libraries and scripts, with find usages) and *History* (grouped by day). History is kept per collection in its git-ignored `.lighthouse/` folder and leaves with the collection when it is closed. ![sidebar scripts](modules/app-desktop/docs/sidebar-scripts.png) ![sidebar history](modules/app-desktop/docs/sidebar-history.png)
- **Script libraries:** shared `*.js` modules in `_scripts/` of any folder or collection and a global `scripts/` folder, found by `require('lib/x')` (innermost first; `global:`, `collection:`, `folder:` prefixes), with `require` completion, go to file and diagnostics in every script editor and `lh run --scripts DIR` for headless runs. See [docs/scripts.md](docs/scripts.md).
- **Downloads and release notes:** see [Releases](../../releases).
- **Privacy:** no telemetry, no account, no data sent to the publisher: [PRIVACY.md](PRIVACY.md).

Documentation is under [`docs/`](docs): [CLI](docs/cli.md), [protocols](docs/protocols.md), [TLS trust](docs/tls.md), [proxy](docs/proxy.md), [auth](docs/auth.md), [variables, scopes and precedence](docs/variables.md), [script libraries](docs/scripts.md), [SQL requests](docs/sql.md), [mocks](docs/mock.md), [code generation](docs/codegen.md), [editor keyboard shortcuts](docs/editor-keys.md), [editor languages and folding](docs/editor-languages.md), [negotiation sessions](docs/negotiation.md), [AI and MCP](docs/ai-mcp.md), [packaging](docs/packaging.md).

## Icon

The application icon and four one-colour designs of it, all drawn as SVG in [`docs/assets`](docs/assets) (`lighthouse-icon*.svg`):

| Colour | Black | White (on dark) | Mono tile | Mono tile, light | Symbolic |
|---|---|---|---|---|---|
| <img src="docs/assets/lighthouse-icon.svg" width="64"> | <img src="docs/assets/lighthouse-icon-black.svg" width="64"> | <img src="docs/assets/lighthouse-icon-white.svg" width="64" style="background:#222"> | <img src="docs/assets/lighthouse-icon-mono-tile.svg" width="64"> | <img src="docs/assets/lighthouse-icon-mono-tile-light.svg" width="64"> | <img src="docs/assets/lighthouse-icon-symbolic.svg" width="64"> |

Every release publishes `lighthouse.ico`, `lighthouse.svg`, `lighthouse.png` (512 px) and `lighthouse-icons-<version>.zip` (all variants as SVG, PNG from 16 to 1024 px, ICO and ICNS) next to the jars. Windows `.ico` files for every variant are also in [`docs/assets`](docs/assets). How they are generated: [packaging](docs/packaging.md#icons).

## Build

```
./gradlew build -Plh.quickjs.zip=/path/to/quickjs-ffi-libraries.zip
```

The QuickJS native libraries come from the `quickjs-ffi-libraries.zip` asset of [alfu32/quickjs](https://github.com/alfu32/quickjs/releases). The JARs are written to `modules/distribution/build/libs/`.


You found it useful or entertaining, buy me a C0FFEE or a BEER<br>
<img width="300" height="300" alt="qr-code" src="https://github.com/user-attachments/assets/8ee4d468-164b-4c07-a2df-cfdc068181e5" />
