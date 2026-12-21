# Privacy policy

Lighthouse is an API testing tool with a SQL query sandbox. It runs on your computer. The publisher (K3D0, project [alfu32/lighthouse](https://github.com/alfu32/lighthouse)) runs no server for it, has no accounts, and **collects no data about you or your use of the application**.

Last updated: 2026-12-21. This applies to every Lighthouse download: the JARs, the AppImage, the snap `lighthouse-ce` and the Microsoft Store app.

## What Lighthouse does not do

- No telemetry, analytics, crash reports or usage statistics.
- No automatic update check, no advertising, no tracking identifiers.
- No sign-in, and nothing is uploaded to the publisher.

## What stays on your computer

Everything you create or enter is stored on your computer, in files you can read and delete:

- **Collections** (requests, folders, environments, scripts, examples): plain folders you choose. If you keep them in Git, Git sends them where you tell it to.
- **Settings, mock registry, downloaded JDBC drivers, proxy and TLS configuration**: `~/.lighthouse` (JAR, AppImage, MSIX) or `~/snap/lighthouse-ce/common/lighthouse` (snap).
- **History** of sent requests: the `.lighthouse/` folder inside each collection (excluded from Git by default), removed with the collection.
- **Secrets**: variables you mark secret, saved OAuth tokens and credentials are kept in files on your computer. OAuth tokens are in an encrypted file whose key lies next to it, which protects against casual copying only. Keep your collections and your home folder as private as the data in them requires. A password typed as a literal into a request or collection file is saved in that file.
- **KeePass** databases you open stay where they are; Lighthouse reads them locally.

Deleting these files removes the data. Uninstalling the application does not delete collections.

## When data leaves your computer

Only because you asked for it, and only to the destination you chose:

- **Requests you send** (HTTP, GraphQL, gRPC, WebSocket, MQTT, MCP, SQL and the other protocols, and collection runs) go to the servers and databases you address, with the headers, credentials and bodies you configured. That server's own privacy policy applies. The sample collection sends requests to public test servers (for example `httpbin.org`) only when you send them.
- **OAuth / OpenID Connect login** talks to the identity provider you configure. The browser opens that provider's own pages.
- **AI / LLM requests** go to the provider you configure (Anthropic, OpenAI, Google or a server of your own) using your own API key. Lighthouse has no AI service of its own.
- **JDBC drivers** that are not bundled (MySQL, MariaDB, Oracle, Db2 and others) are downloaded from the vendor's public repository (Maven Central) only when you choose to install one, and checked against a checksum. Only the download request is made; no information about you is sent on purpose.
- **Git** operations contact the remote you configured.
- **Proxy**: if you set or detect a proxy, your traffic goes through it, and the proxy operator can see what the proxy can see.
- **Links**: "Buy me a coffee" and similar links open in your browser; the QR code is bundled, nothing is fetched by the application. What the destination site records is governed by its policy.

Your network or an intermediary can see traffic you send, as with any network client.

## The app stores

The Snap Store (Canonical) and the Microsoft Store (Microsoft) may collect installation and usage information about their own services. That is outside the publisher's control and is covered by their policies, not this one. The publisher receives only what those stores report in aggregate, if anything.

## Children

Lighthouse is a developer tool and is not directed at children.

## Changes

Changes are made in this file and show in its Git history: <https://github.com/alfu32/lighthouse/commits/main/PRIVACY.md>. If Lighthouse ever gains a feature that sends data to the publisher, it will be opt-in and described here first.

## Contact

Questions about this policy: open an issue at <https://github.com/alfu32/lighthouse/issues>.
