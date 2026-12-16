<p align="center"><img src="docs/assets/lighthouse-icon.svg" width="128" alt="Lighthouse"></p>

# Lighthouse

An API client IDE in Kotlin: collections as local files in Git, scripts on QuickJS, headless runs, mock servers, OAuth/OIDC. **Preview software, not production ready.**

- **Protocols:** HTTP, GraphQL, gRPC, WebSocket, Socket.IO, SSE, SOAP, MQTT, MCP, AI/LLM, raw TCP/UDP and multistep negotiations.
- **One file to run:** `java -jar lighthouse-<version>-all.jar` opens the desktop app; with arguments it is the `lh` command line (`java -jar lighthouse-<version>-all.jar run ./collection`). Needs Java 24 or newer.
- **Response viewers:** Pretty, Raw, Hex (selection, copy as hex/text/base64/C array, go to offset, find, number inspector) and Image (PNG, JPEG, GIF, BMP, TIFF, ICO, SVG) picked from the content type and the bytes, for HTTP bodies and for binary frames of WebSocket, MQTT and raw sockets. ![hex viewer](modules/app-desktop/docs/response-hex.png)
- **Desktop layout:** one title bar (icon, menus, open / import / export / save / undo / redo / settings buttons, the open collection, the version and the command palette) above a row that switches between Requests, Runner, Mocks, Git and KeePass. Preferences > Window turns the combined title bar off for a native one. ![title bar](modules/app-desktop/docs/title-bar.png)
- **Downloads and release notes:** see [Releases](../../releases).

Documentation is under [`docs/`](docs): [CLI](docs/cli.md), [protocols](docs/protocols.md), [TLS trust](docs/tls.md), [auth](docs/auth.md), [variables, scopes and precedence](docs/variables.md), [mocks](docs/mock.md), [code generation](docs/codegen.md), [editor keyboard shortcuts](docs/editor-keys.md), [editor languages and folding](docs/editor-languages.md), [negotiation sessions](docs/negotiation.md), [AI and MCP](docs/ai-mcp.md), [packaging](docs/packaging.md).

## Build

```
./gradlew build -Plh.quickjs.zip=/path/to/quickjs-ffi-libraries.zip
```

The QuickJS native libraries come from the `quickjs-ffi-libraries.zip` asset of [alfu32/quickjs](https://github.com/alfu32/quickjs/releases). The JARs are written to `modules/distribution/build/libs/`.
