# 02 — Functional Specification

Priority: **P0** must ship in the stated release, **P1** should, **P2** nice-to-have.
Release: R1 / R2 / R3 (see 01 §7). Every requirement is testable; acceptance criteria (AC) are given for the critical ones.

## 1. Workspace, collections, file format (FR-WS)

| ID | Requirement | Pri | Rel |
|---|---|---|---|
| FR-WS-01 | A **workspace** is a folder. A **collection** is a sub-folder containing `lighthouse.yaml` (collection config) and request files. Nested folders are supported. | P0 | R1 |
| FR-WS-02 | One request = one human-readable YAML file (`*.req.yaml`), stable key order, no volatile fields (timestamps, ids) so Git diffs are minimal. | P0 | R1 |
| FR-WS-03 | Saves are atomic (write temp + rename); the app never leaves a half-written file. File watcher reloads external changes (e.g. after `git pull`) and prompts on conflict with unsaved edits. | P0 | R1 |
| FR-WS-04 | Ordering of requests/folders is stored in folder metadata (`_folder.yaml`) with explicit `seq`, tolerant to merge conflicts. | P1 | R1 |
| FR-WS-05 | Folder-level and collection-level inheritance of: auth, headers, query parameters, default body (a request opts in with `inheritBody`; an explicit `none` at a folder stops the walk), variables, scripts, base URL. Nearest level wins (request > inner folder > outer folder > collection); header and query names merge case-insensitively / by name and a disabled row removes the inherited one; scripts run pre outer→inner, post/tests inner→outer. Applies to every protocol that carries headers (HTTP, GraphQL, WebSocket, SSE, gRPC metadata); raw TCP/UDP has none. The editor shows where each effective value comes from. | P0 | R1 |
| FR-WS-14 | **Base URL composition.** The collection `baseUrl` and each enclosing folder's `baseUrl` fragment (`_folder.yaml`) are joined outermost to innermost, then the request's relative URL, with exactly one `/` between parts. A fragment or request URL with a scheme (or a leading `{{`, since variables expand after composition) replaces everything before it; query strings and `#` fragments in a base are a load diagnostic. Applies to HTTP, GraphQL, SSE, SOAP and MCP; `lh run`, `lh gen`, `lh export`, mocks from examples and the desktop preview/send all use the same composition. The collection and folder settings tabs show the field and the effective base; the request editor shows the full URL. | P0 | R1 |
| FR-WS-06 | Request **examples** (saved responses) stored beside the request; used by mocks and docs. | P1 | R1 |
| FR-WS-07 | Format is versioned (`format: 1`); migrations are automatic and one-way with backup. | P0 | R1 |
| FR-WS-08 | Multiple collections open at once; recent list; workspace search (name, URL, body text). | P0 | R1 |
| FR-WS-09 | Import: Postman v2.0/2.1, Postman environments, Insomnia v4/v5 (+ env), Bruno (`.bru` folders), cURL, plain text URL list. Export: Postman v2.1, Bruno, OpenAPI (best effort), cURL. | P0 | R1 |
| FR-WS-10 | Import: OpenAPI 3.x/Swagger 2, HAR, WSDL, `.proto`, GraphQL SDL. | P1 | R2 |
| FR-WS-12 | **HAR 1.2 import** (Chrome, Firefox, Safari, Charles, Fiddler, Proxyman): one request per entry with query, headers (browser-added ones dropped), JSON/form/multipart/base64 bodies; folders by page or host/path; Bearer/Basic auth detection with credentials, cookies and API keys moved to secret variables and reported; shared origin extracted as `{{baseUrl}}`; responses saved as examples (replayable with `lh mock --from-examples`); WebSocket frames, SSE and GraphQL requests recognised; filters (XHR only, MIME, URL, host, status, static assets, de-duplication); malformed entries skipped with their index. Details in [docs/import.md](../import.md). | P1 | R2 |
| FR-WS-13 | **HAR 1.2 export** (`lh export --format har`): one entry per request and per saved example (response), `{{variables}}` resolved only with `--env`, literal secrets left out unless `--include-secrets`; round-trips through the HAR importer. OpenAPI file `$ref`s are confined to the spec's directory (`lh import --allow-refs-outside` opts out). Details in [docs/import.md](../import.md). | P2 | R2 |
| FR-WS-11 | Import produces a report listing unsupported constructs; nothing is silently dropped. | P0 | R1 |

AC (FR-WS-09): importing the conformance corpus yields collections where each request, when sent against the recorded echo server, produces byte-identical request payloads to the originals.

## 2. HTTP request editing and execution (FR-HTTP)

| ID | Requirement | Pri | Rel |
|---|---|---|---|
| FR-HTTP-01 | Methods: standard + custom. URL with path params (`:id`, `{{var}}`), query table with enable/disable per row. | P0 | R1 |
| FR-HTTP-02 | Headers table with autocompletion, enable/disable, inherited headers shown read-only, computed headers preview. | P0 | R1 |
| FR-HTTP-03 | Body types: none, JSON, XML, text, form-urlencoded, multipart (files), binary file, GraphQL, raw with content-type. | P0 | R1 |
| FR-HTTP-04 | HTTP/1.1 and HTTP/2; redirects (follow, max, preserve method), timeouts (connect/read/total), keep-alive, gzip/br/deflate decoding. | P0 | R1 |
| FR-HTTP-05 | TLS: client certificates (PEM/PKCS12) per host, TLS version/cipher options. Server trust (verify toggle, trusted certificates) is FR-TLS (§2.1) and is shared by every protocol. | P0 | R1 |
| FR-HTTP-06 | Proxy: system, manual (HTTP/SOCKS), per-collection, no-proxy list, proxy auth. | P0 | R1 |
| FR-HTTP-07 | Cookie jar per workspace with UI, domain/path rules, import/export, scripts access. | P0 | R1 |
| FR-HTTP-08 | Response viewer: pretty/raw/preview (HTML, image, PDF text), JSON/XML tree with fold, search, JSONPath/XPath/JMESPath filter, size/time/timing breakdown (DNS, connect, TLS, TTFB, download), headers, cookies, redirect chain. | P0 | R1 |
| FR-HTTP-16 | Body viewers chosen from the content type and the bytes: Pretty, Raw, Hex (virtualised, selection, copy as hex/text/base64/C array, go to, find, inspector) and Image (PNG, JPEG, GIF first frame, BMP, WBMP, TIFF, ICO, SVG without external loading; pixel-budget guard; WebP/AVIF reported as unsupported); binary bodies show a note before the text viewers; the same panel serves the runner, mock log, request body and frame lists. | P1 | R1 |
| FR-HTTP-09 | Large bodies: stream to disk above a threshold (default 10 MB), virtualized viewer, "save as". | P1 | R1 |
| FR-HTTP-10 | History of sent requests (SQLite), searchable, restorable, size-capped with retention policy. | P1 | R1 |
| FR-HTTP-11 | Cancel in-flight requests; concurrent requests across tabs. | P0 | R1 |
| FR-HTTP-12 | Request chaining via variables or `lh.sendRequest(...)` in scripts. | P0 | R1 |
| FR-HTTP-13 | HTTP/3 (QUIC) as an option when the engine supports it. | P2 | R3 |
| FR-HTTP-14 | Request diff: compare two responses or a response against a saved example. | P2 | R2 |
| FR-HTTP-15 | Sent-request view: every network exchange of a send (redirect hops, Digest/NTLM challenge rounds) with the request as written to the wire (engine-added headers, cookies, body capped at 1 MiB) and its response head; desktop Request tab (raw text, copy, copy as curl, reveal secrets, per-hop selector, "not sent" reason), `lh run -v`, JSON report `exchanges` (`--report-bodies`), `lh.request.sent`. Secrets masked everywhere but the desktop's reveal toggle. | P1 | R2 |

### 2.1 TLS server trust (FR-TLS)

The user is never left to fix certificate trust outside the application (no JVM options, no keytool). Trust is a user option
with two modes, identical for every protocol.

| ID | Requirement | Pri | Rel |
|---|---|---|---|
| FR-TLS-01 | Two modes. **Accept everything** (`verify: false`): any certificate and any host name. **Verify** (default): accept a server when ANY source validates it: the JVM trust store, the operating system store (`useSystemStore`, default on: Windows root store, macOS keychain, Linux CA bundle; a store that cannot be loaded is skipped and reported by `lh doctor`, never fatal), and ONE list of trusted certificates (`trustedCerts`: PEM, DER, PKCS#7, PKCS#12, JKS files or directories). | P0 | R1 |
| FR-TLS-02 | The same `tls` block (`verify`, `useSystemStore`, `trustedCerts`) exists in the user's settings (`~/.lighthouse/tls.yaml`, certificates in `~/.lighthouse/certs/`), `lighthouse.yaml`, `_folder.yaml` and the request. Precedence request > folder > collection > user settings for the two switches (unset = inherit); `trustedCerts` accumulate. Collection paths are relative to the collection; the files hold public certificates only and are safe to commit. Command line options are the innermost layer. | P0 | R1 |
| FR-TLS-03 | Meaning of a trusted certificate: one whose SHA-256 equals the server's leaf certificate is accepted outright (self-signed, expired or wrong host name included; a different certificate on that server fails again); any other is a trust anchor with normal chain, validity and host name checks. There are no separate "pins". | P0 | R1 |
| FR-TLS-04 | A trust failure is reported with the full chain (leaf first: subject, issuer, validity, names, SHA-256, PEM), a reason (unknown issuer, self-signed, expired, not yet valid, host name mismatch, revoked, other) and one line that states the fix. No stack trace in `lh run`. The failure travels with the request result (`ExecEvent.Failed.tls`) so the UI can offer the fix in place. | P0 | R1 |
| FR-TLS-05 | Convenience: "trust this certificate" from a failure stores the chosen chain entry as a PEM file and lists it in the chosen level (user settings, collection, folder), idempotently; the request is then resent. Same function behind `lh tls trust HOST[:PORT] [--to ...] [--yes]`. Removal by fingerprint (`lh tls untrust`). | P0 | R1 |
| FR-TLS-06 | One policy for every outbound TLS connection: HTTP, GraphQL (queries and subscriptions), WebSocket, SSE, gRPC, raw TLS and STARTTLS, negotiated sessions, Socket.IO, MQTT, MCP, AI providers, and OAuth/OIDC calls (discovery, token, JWKS, device, revocation). Existing per-protocol fields (`verifyTls`, gRPC `insecureSkipVerify` / `caCertFile`, raw TLS `tls.verify` / `caCertPem`) feed the same policy. CLI: `--insecure`/`-k`, `--cacert FILE` (repeatable), `--no-system-trust-store`, `LH_TLS_INSECURE`, `LH_CACERT`; `lh tls inspect|trust|add|list|untrust|set`; `lh doctor` lists the trust sources and their sizes. | P0 | R1 |
| FR-TLS-07 | Disabled verification is never silent: each affected request logs a warning, and console, JSON (`warnings`, `summary.tlsVerifyDisabled`, per item flag), JUnit, HTML, TAP and GitHub reports carry "TLS certificate verification was DISABLED for N request(s)". `lh run --require-tls-verify` refuses to start (exit 3) when any request of the run has verification disabled by any level. | P0 | R1 |
| FR-TLS-08 | Desktop: Preferences > Security (mode, system store, trusted certificates of the user), a TLS section in collection and folder settings, and the failure prompt of FR-TLS-05 with the target chooser. | P0 | R1 |
| FR-TLS-09 | Per-request TLS for every protocol and the same failure card everywhere. A request of any protocol other than HTTP and SOAP carries its own layer in the request file (`tls: { verify, useSystemStore, trustedCerts }`, resolved after the folder layers); the desktop shows the TLS tab (Inherit / verify / trust everything, effective-policy line, padlock) in every protocol editor. A connect or load that fails on trust (WebSocket, SSE, MCP connect, GraphQL introspection, gRPC reflection; Socket.IO, MQTT, AI and the rest through the response viewer) carries the structured failure and shows the "certificate not trusted" card in the editor with Trust this certificate / Add certificate file / Trust everything, then retries. Requests sent by scripts (`lh.sendRequest`, `fetch`), OAuth token/discovery calls made for a request and the desktop "Get token" use the full policy of the request being run (user settings + collection + folders + request + command line), and a trust failure while fetching a token reaches the result as `ExecEvent.Failed.tls`. Negotiated sessions are judged by the whole policy (including `useSystemStore: false`). Certificate files added in a collection/folder TLS tab are copied into `certs/` when the tab is saved, and the files of removed certificates are deleted on save when no other level lists them. | P0 | R1 |

User guide: [docs/tls.md](../tls.md).

## 3. Variables, environments, secrets (FR-ENV)

| ID | Requirement | Pri | Rel |
|---|---|---|---|
| FR-ENV-01 | Scopes (low→high precedence): global, collection, environment, folder, request, runtime (script-set), iteration data. `{{var}}` interpolation everywhere (URL, headers, body, auth, scripts via API). | P0 | R1 |
| FR-ENV-02 | Environments are files in the collection (`environments/*.env.yaml`); switching is instant; a "no environment" state is valid. | P0 | R1 |
| FR-ENV-03 | **Secret variables**: values are never written to tracked files; stored in a local, git-ignored `*.secrets` file encrypted with a key held in the OS keystore (fallback: passphrase). Placeholder entries (names only) are committed. | P0 | R1 |
| FR-ENV-04 | Dynamic variables (`{{$guid}}`, `{{$timestamp}}`, `{{$randomInt}}`, faker-style set), compatible with Postman names. | P0 | R1 |
| FR-ENV-05 | **`{{variable}}` highlighting and value popover** (Postman/Bruno style), one component (`VariableUi`) for every place that takes interpolated text: the URL bar, key/value table cells (params, headers, variables, forms), single-line fields of the auth forms and protocol editors, and every code editor. *Highlighting* is by state: resolved (accent), unresolved (red), secret, dynamic (`{{$guid}}`, `{{$timestamp}}`) and external (`{{kp:...}}`, `{{process.env.X}}`, `.env`) each have their own colour in the light and dark themes; dotted names (`scope.sub.var`) and spaces inside the braces (`{{ name }}`) work; text fields and cells draw a tinted chip behind the reference, code editors colour the text, only visible lines are tokenized. *Popover*: hovering a reference (about 0.35 s), Ctrl/Cmd+click, or Ctrl+Shift+Space / Alt+Enter with the caret inside it opens a popover with the name, the resolved (expanded) value and, underneath, the expression when it differs, the scope it comes from (global, collection, environment `"name"`, folder `"path"`, request, runtime, iteration data, `.env`, process env, KeePass, dynamic) and the scopes it shadows. Secrets are masked with a reveal (eye) toggle and Copy. KeePass references are never resolved by hovering (the popover says "KeePass entry, click to resolve"; the Resolve button reads that one entry when it is unlocked). The value can be edited in place and Save writes it to the scope that defines it through the same store the variable editors use (environment file, collection or folder settings, the request's variables; global values go to the globals file (FR-ENV-18), runtime values stay in memory until the app closes; "Show all scopes" opens the Variables tab (FR-ENV-17) on the name; an open, unsaved settings tab receives the change in its draft and keeps its other edits); a scope selector defines it in another scope instead (an override that shadows the original); process env, `.env`, iteration data and dynamic values are read-only. An undefined name shows "not defined" and "Add to…" (active environment by default). The popover stays while the pointer is inside it or a field has focus, closes on Escape, a click elsewhere or typing in the editor, never takes focus on its own and does not open during a drag selection. After a save every open editor re-highlights without reopening tabs. *Completion*: typing `{{` (or Ctrl+Space inside it) lists the variables in scope with a value preview (secrets masked) and the scope. | P1 | R1 |
| FR-ENV-06 | Environment variables from OS env (`{{process.env.NAME}}`) and `.env` files, opt-in per collection. | P1 | R1 |
| FR-ENV-07 | External secret providers (Vault, AWS/GCP/Azure secrets managers, 1Password CLI). Pluggable provider SPI. | P2 | R3 |
| FR-ENV-08 | **KeePass (KDBX 3.1 and 4.x) as a native secret source.** A collection/environment can bind a `.kdbx` file (path relative to the workspace or absolute; never copied into the repo by the app). Variables resolve from entries via references such as `{{kp:Group/Sub/Entry}}` (password), `{{kp:Group/Entry#UserName}}`, `{{kp:Group/Entry#URL}}`, `{{kp:Group/Entry#CustomField}}`, or by entry UUID. Secrets resolved this way are marked secret (masked, redacted, never written to tracked files, reports or history). | P0 | R1 |
| FR-ENV-09 | Unlock: master password and/or key file (and Windows-account key is out of scope). GUI prompts once per session and holds the key in memory only, with idle auto-lock; CLI/CI reads password from `LH_KEEPASS_PASSWORD` or `--keepass-password-stdin`/file, key file from `--keepass-keyfile`. Never persist the master password; never write decrypted data to disk. | P0 | R1 |
| FR-ENV-10 | **Direct editing**: browse groups/entries in a KeePass panel, create/update/delete entries and custom fields, save back to the `.kdbx` (atomic write with `.bak`, preserves unknown XML/attachments/history/icons, KDBX 4 ciphers: AES, ChaCha20, Twofish; KDFs: AES-KDF, Argon2d/2id). Detect external modification (file changed since open) and refuse blind overwrite. | P1 | R1 |
| FR-ENV-11 | Write-back from flows: OAuth tokens/refresh tokens (FR-OAUTH-05) and script-set secrets can optionally be stored into a chosen KeePass entry instead of the app token store. | P1 | R2 |
| FR-ENV-12 | Import `.kdbx` entries into a collection's environment as secret placeholders (names only committed); CSV/XML KeePass export import. KeePassXC browser/auto-type features are out of scope. | P2 | R2 |
| FR-ENV-13 | **Evaluation model: eager, once, against the final context.** For every request run the variable stack is assembled by ONE shared builder (`VariableStack`; the runner, the CLI, the request preview and the editors all use it) and then *frozen* (`VariableContext.freeze()`): every variable's value is expanded exactly once, memoized, in dependency order, against the winner of each name across ALL scopes (it is NOT evaluated lexically by the scope it was written in). Consequences, stated exactly: (a) a collection variable `base={{host}}/api` sees `host` from the environment although the environment has higher precedence; (b) a request-level override of `host` DOES change `base` for that request; (c) a value is expanded once per request run, not once per use, so `{{$guid}}`, `{{$timestamp}}`, `{{$randomInt}}` give the same value everywhere inside one request run and a new value for the next request (a variable that a pre-request script changes is re-evaluated because the freeze happens after that script); (d) unresolved and cyclic references are diagnosed at the DEFINITION (per variable: name, scope, the missing/cyclic names) as well as at each use, so the UI flags the broken variable itself; (e) an external reference (`{{kp:...}}`, `{{process.env.X}}`, `.env`) is deferred: the variable keeps a placeholder and the source is only asked, once, when a value that actually uses it is interpolated — variables nobody uses never unlock a vault or touch the keystore, and a provider value is inserted verbatim, never re-expanded; (f) a variable that refers to itself, or to the same name it shadows, is a cycle. Names may contain dots (`scope.subscope.var1`), which makes nested YAML scopes ordinary names. | P0 | R1 |
| FR-ENV-14 | **Raw-text editing of variable and header tables** alongside the table editor. Variables: `.properties` (`name=value`; `#` comments; `@secret name=value`; `#! name=value` disabled) or YAML (nested maps flatten to absolute dotted names `scope.subscope.var1`; `!secret`, `!disabled`, `!disabled-secret` tags; `{{expr}}` needs no quotes). Headers: `Header-Name: value` per line (`# Name: value` / `// Name: value` disabled; indented continuation lines). Parsing never throws and reports problems with line numbers; table and text round-trip losslessly (headers cannot carry the secret flag; the editor keeps it). | P1 | R1 |
| FR-ENV-15 | **The environment reaches every level.** The active environment, globals, runtime variables and script-set overlays are part of the variable context of a request AND of the collection/folder settings editors, the inherited-value views and the OAuth panel; a name defined in any of them is never reported as missing. The `.env`/`process.env` sources follow the collection's opt-ins in the preview exactly as in a send. | P0 | R1 |
| FR-ENV-16 | **Scopes, lifetime and precedence are documented in the product.** Every scope states where it is stored, who can change it and how long it lives (global: the globals file, saved, all collections; collection, environment, folder, request: files of the collection; runtime: memory until the app closes; iteration data: one iteration of a run). The table in `docs/variables.md` is generated from `ScopeDocs`/`Scope` and a test fails when it drifts. UI wording never says "this session": it says "runtime (until the app closes)" and "global (saved, all collections)". | P0 | R1 |
| FR-ENV-17 | **Variables tab (desktop).** One editor tab (View > Variables, the "Variables…" buttons of the title row and the Environments panel, the command palette, "Show all scopes" in the value popover) answers "what is defined where and what wins" for the active collection and a chosen context (collection, folder, or open request). Left: the scopes in precedence order (highest first) with counts and a one-line lifetime/storage description, and a legend with a tooltip per scope. *By scope*: the selected scope's variables in the usual table / raw-text editor; edits take the owner's save path (an open collection/folder settings tab's draft, the request tab's draft, the environment file, the globals file, memory for runtime). *Resolved*: every visible name with its effective value (`{{refs}}` expanded), the winning scope and the shadowed definitions (with values, secrets masked and revealable), filter, copy, copy/move to another scope, unresolved names of the request in red, double-click jumps to the owning scope. *Runtime*: each value with its origin (script phase and request, session export, popover, Variables tab) and time; remove, "Clear runtime", "Promote to…" environment/collection/globals. *Global*: add, edit, delete, raw text, import and export of the YAML. | P0 | R1 |
| FR-ENV-18 | **Persistent globals.** Global variables live in `globals.yaml` in the application configuration folder (same place as `settings.yaml`), in the shape of an environment file, and are loaded at start-up and written when edited. Secrets follow FR-ENV-03 exactly (encrypted `globals.secrets`, empty placeholders in the YAML, refusal without a key). A file that cannot be read produces a visible warning and is not overwritten until the user edits the globals. `lh.globals.set` / `pm.globals.set` / `bru.setGlobalEnvVar` update the saved global (Postman semantics) unless Preferences > Variables "Scripts may change saved globals" is off, in which case the change is held in memory like a runtime value; scripts still never write collection, folder or request files. `lh run` never reads the desktop file implicitly (reproducible runs); `lh run --globals FILE` reads the same YAML explicitly. | P0 | R1 |
| FR-ENV-19 | **Import and export of environments and globals (desktop).** "Import…" (Variables tab, Environments panel and dialog) takes several files: Postman environment and globals exports, Insomnia base/sub-environments, Bruno environment files, `.env` files, Lighthouse YAML; a review step shows name, variable and secret counts and, per item, the target (environment, or Globals for a Postman globals export) and the collision choice (replace, merge file wins, merge existing wins, keep both). "Export…" writes an environment or the globals as Postman JSON or Lighthouse YAML; secret values are left out unless explicitly included. | P1 | R1 |

## 4. Authentication (FR-AUTH)

Types: None, Inherit, Basic, Bearer, API key (header/query/cookie), Digest, OAuth 1.0a, **OAuth 2.0**, **OpenID Connect**, AWS Signature v4, NTLM, Hawk, JWT bearer (sign with HS/RS/ES key), mTLS (via FR-HTTP-05), custom (script).

User guide with YAML examples: [docs/auth.md](../auth.md).

| ID | Requirement | Pri | Rel |
|---|---|---|---|
| FR-AUTH-01 | Auth is set on a request, a folder or the collection (`auth:` with a `type`); `inherit` resolves request → folders → collection. Every value accepts `{{variables}}`. The editors show what an inheriting request resolves to and where it comes from. | P0 | R1 |
| FR-AUTH-02 | Selectable types (collection YAML `type`): `none`, `inherit`, `basic`, `bearer`, `apikey`, `oauth2`, `digest`, `awsv4`, `oauth1`, `ntlm`, `hawk`, `edgegrid`, `asap`. All are editable in the request editor and in the collection/folder settings editor with the same forms. | P0 | R1 |
| FR-AUTH-03 | **One applier.** Authentication is computed in one place (`lh.runner.AuthSchemes`) used by `lh run`, the desktop send path and the desktop preview: the preview shows the headers/URL that a send produces. Not previewable by nature: OAuth 2.0 tokens (acquired at send time) and the answers to Digest/NTLM challenges. | P0 | R1 |
| FR-AUTH-04 | **Digest** (RFC 7616/2617): MD5, MD5-sess, SHA-256, SHA-256-sess; qop `auth` and `auth-int`; SHA-256 preferred when several challenges are offered. The first `401` is answered once automatically; the nonce is cached per origin for the run and reused preemptively with an increasing `nc`; a stale nonce is renewed once; a rejected answer is returned as the `401` it is (no retry loop). | P0 | R1 |
| FR-AUTH-05 | **AWS Signature v4**: header signing or query signing (presigned URL with expiry); session token; region/service (service guessed from `*.amazonaws.com` hosts when empty); payload hashing of the exact bytes sent, `UNSIGNED-PAYLOAD` on request and automatically for bodies that cannot be hashed (multipart, files over 64 MiB), with a log note. | P0 | R1 |
| FR-AUTH-06 | **OAuth 1.0a** (RFC 5849): HMAC-SHA1, HMAC-SHA256, RSA-SHA1 (PKCS#8 PEM key), PLAINTEXT; parameters in the `Authorization` header, the query or a form body; optional realm, callback, verifier, fixed timestamp/nonce, `oauth_body_hash`; three-legged flow (request token, browser authorization with loopback callback or pasted verifier, access token stored like OAuth 2.0 tokens). | P0 | R1 |
| FR-AUTH-07 | **NTLM**: NTLMv2 (with LMv2), pure JVM, also for HTTP proxies (407); Kerberos/Negotiate is not supported; negotiate → challenge → authenticate on one kept-alive connection; domain and workstation; `DOMAIN\user` accepted in the user field. | P1 | R1 |
| FR-AUTH-08 | **Hawk**: header scheme with `sha256`/`sha1`, optional payload hash, `ext`, `app`/`dlg`, fixed timestamp/nonce. Server response validation (`Server-Authorization`) is not performed. | P1 | R1 |
| FR-AUTH-09 | Auth applies to every protocol that carries request headers through the shared inheritance path (HTTP, GraphQL, SSE, WebSocket handshake, SOAP, gRPC metadata, ...). Challenge-response schemes (Digest, NTLM) are answered on HTTP requests only; elsewhere a warning is logged (Digest still authenticates preemptively when the run already holds a nonce for the host). Raw TCP/UDP and scripted sessions carry no auth. | P0 | R1 |
| FR-AUTH-10 | Secret fields (passwords, tokens, signing keys, secret keys) are flagged in the model (`lh.model.AuthSecrets`); their resolved values are masked in run logs and error messages (stream frames: what the client sends is masked like logs, with secret variables AND resolved auth secrets; what the server sends is shown as received, like a response body, and only secret variables are masked in it, so a server echoing a credential stays readable; response bodies are masked for secret variables only); code snippets hide typed-in credentials unless asked to include secrets. | P0 | R1 |
| FR-AUTH-11 | Interchange: Postman (`digest`, `awsv4`, `oauth1`, `ntlm`, `hawk`, `edgegrid`, `asap`), Insomnia (`digest`, `iam`, `oauth1`, `ntlm`, `hawk`, `asap`), Bruno (`digest`, `awsv4`, `ntlm`) and curl (`--digest`, `--ntlm`, `--aws-sigv4`) are mapped both ways where the format has the scheme; everything that cannot be expressed is reported as a diagnostic, never dropped silently. | P0 | R1 |
| FR-AUTH-12 | Code snippets: curl uses `--digest`, `--ntlm`, `--aws-sigv4`; other targets use a signing library where a well-known one exists (Python requests, httpx, resty, Guzzle, libcurl, Apache HttpClient 5) and otherwise start with a comment naming the scheme. | P1 | R1 |
| FR-AUTH-13 | **Further schemes**: AWS Signature V4A (ECDSA P-256, `X-Amz-Region-Set`, header and presign) and "sign all headers"; Akamai EdgeGrid (EG1-HMAC-SHA256, verified against published vectors); Atlassian ASAP (JWT bearer RS256/ES256/PS256 with `kid`). Kerberos/Negotiate is not supported. | P2 | R2 |

### 4.1 OAuth 2.0 / OIDC (FR-OAUTH)

| ID | Requirement | Pri | Rel |
|---|---|---|---|
| FR-OAUTH-01 | Grants: authorization code (+PKCE S256/plain), client credentials, resource owner password (flagged deprecated), implicit (flagged deprecated), device authorization (RFC 8628), refresh token, token exchange (RFC 8693), JWT bearer assertion (RFC 7523). | P0 (all but token exchange P1) | R1 |
| FR-OAUTH-02 | **OIDC discovery**: given an issuer URL fetch `/.well-known/openid-configuration` (and OAuth AS metadata RFC 8414 fallback); auto-fill endpoints, supported scopes/grants/algs; refresh cached metadata on demand. | P0 | R1 |
| FR-OAUTH-03 | Authorization code flow opens the **system browser**; redirect captured by a loopback listener (`http://127.0.0.1:{port}/callback`, random or fixed port) or a manual "paste redirected URL" fallback (for headless/CI use). | P0 | R1 |
| FR-OAUTH-04 | Client authentication: `client_secret_basic`, `client_secret_post`, `private_key_jwt`, `client_secret_jwt`, `none`, mTLS (RFC 8705). Collection keys: `client_auth_method`; for `private_key_jwt` the signing key in `private_key` (PKCS#8 PEM, RSA or EC, or a private JWK), `client_assertion_alg` (default by key: RS256, ES256/384/512), `client_assertion_kid`, `client_assertion_audience` (default: the token endpoint); `client_secret_jwt` signs with HS256 from `client_secret`. | P0 (jwt variants P1) | R1 |
| FR-OAUTH-05 | Token manager: store access/refresh/id tokens per (collection, config, user); auto-refresh before expiry (skew configurable); manual refresh/clear; secrets stored per FR-ENV-03. | P0 | R1 |
| FR-OAUTH-06 | **Token inspector**: decode JWT header/claims, show exp/nbf/iat as human time, validate signature via JWKS (discovered), validate `iss`, `aud`, `nonce`, `at_hash`/`c_hash` for ID tokens. | P0 | R1 |
| FR-OAUTH-07 | OIDC: nonce/state handling, `userinfo` call, `end_session` logout, `prompt`/`login_hint`/`acr_values`/`max_age` params, request objects (JAR) optional. | P1 | R1 |
| FR-OAUTH-08 | Extra token/authorize params (audience, resource, custom), custom headers, scope picker from discovery. | P0 | R1 |
| FR-OAUTH-09 | DPoP (RFC 9449) and PAR (RFC 9126). | P2 | R3 |
| FR-OAUTH-10 | **Headless OAuth**: in CLI, client-credentials/refresh/device flows work unattended; auth-code flow supports pre-seeded refresh token, `--oauth-callback-url` paste, or loopback if a browser is available. | P0 | R1 |
| FR-OAUTH-11 | Flow trace view: every HTTP exchange of the flow (authorize URL, token request/response) visible and redacted-copyable. | P1 | R1 |
| FR-OAUTH-12 | Mock IdP (see FR-MOCK-IDP) to test flows without an external provider. | P0 | R2 |

AC (FR-OAUTH-03): with PKCE enabled, the authorize URL contains `code_challenge` and `code_challenge_method=S256`; the token request contains the matching `code_verifier`; the flow completes against the mock IdP in an automated test with a scripted browser client.

## 5. Scripting and tests (FR-JS)

Engine: **QuickJS** (ES2023, modules, promises, async/await) via embedded native library. JavaScriptCore is not used (ADR-003).

| ID | Requirement | Pri | Rel |
|---|---|---|---|
| FR-JS-01 | Script hooks at collection, folder and request level: **pre-request**, **post-response**, **tests**; plus collection `before-all`/`after-all` in runner. Execution order is inherited outer→inner for pre, inner→outer for post. | P0 | R1 |
| FR-JS-02 | Native API `lh.*`: `lh.request`, `lh.response`, `lh.variables/environment/collectionVariables/globals`, `lh.test(name, fn)`, `lh.expect`, `lh.sendRequest`, `lh.setNextRequest`, `lh.cookies`, `lh.info`, `lh.execution.skipRequest()`. | P0 | R1 |
| FR-JS-03 | **Compatibility shims** loaded on demand per collection setting: `pm.*` (Postman) and `bru.*`/`req`/`res`/`test`/`expect` (Bruno), and an `insomnia.*` subset. | P0 (pm, bru) / P1 (insomnia) | R1 |
| FR-JS-04 | Assertion library: Chai `expect/assert/should` bundled; BDD helpers; JSON schema assertion (Ajv); XML assertion. | P0 | R1 |
| FR-JS-05 | Bundled `require()` modules (offline, pinned): `lodash`, `crypto-js`, `dayjs`, `uuid`, `ajv`, `chai`, `xml2js`-equivalent, `csv-parse`, `cheerio`-like HTML parse (P1), `buffer`, `url`, `querystring`, `atob/btoa`, `TextEncoder/Decoder`, WebCrypto subset (digest, HMAC, RSA/EC sign, AES). User-provided local JS files via `require('./lib.js')` inside the collection folder. | P0 | R1 |
| FR-JS-06 | Async support: `await lh.sendRequest(...)`, `setTimeout`, `setInterval` (bounded), `fetch`-compatible global backed by the HTTP engine (honors proxy/TLS/cookie settings). | P0 | R1 |
| FR-JS-07 | Sandbox: no filesystem, process, or raw network access except through explicit APIs; per-script limits (default 30 s CPU/wall, 128 MB heap, 1 MB stack) configurable; infinite loops interrupted and reported with line number. | P0 | R1 |
| FR-JS-08 | Script console: `console.log/warn/error/table`, shown in a Console pane (GUI) and stdout/JSON (CLI), with source file/line. | P0 | R1 |
| FR-JS-09 | Script editor: syntax highlight, completion for `lh/pm/bru` APIs, lint errors, "run script only" against last response. | P0 | R1 |
| FR-JS-10 | Debugging: breakpoints/step is **not** required; `console` + exceptions with stack traces mapped to source. Optional DAP bridge. | P2 | R3 |
| FR-JS-11 | **Declarative tests**: assertion table (status, header, JSONPath, body contains, response time, schema) usable without writing code. | P0 | R1 |
| FR-JS-12 | **Automations**: standalone `*.lhs.js` workflow scripts that orchestrate requests/runs (`lh.run(collection, opts)`) runnable via `lh script file.js`. | P1 | R2 |
| FR-JS-13 | Conformance suite: ≥90% pass vs curated Postman and Bruno script samples (see 01 §4). | P0 | R1 |
| FR-JS-14 | **Variables API for scripts.** One global `variables` object (also `lh.vars`) is THE way scripts read and write variables; `lh.variables/environment/collectionVariables/globals/iterationData` and the `pm.*`/`bru.*` variable functions are thin views over the same store, so all of them always agree. **Accessors** are absolute names (`service.limits.rps`; nested YAML scopes are ordinary dotted names); a name that is a prefix of other names returns the nested object (`variables.get('service')` -> `{name, limits: {rps}}`). **Reads** are eager-model reads (FR-ENV-13): `get(name, {scope?})` = the expanded value, resolved against the final precedence-resolved context and memoized; a cycle throws an error naming the path; an unresolved reference stays `{{name}}`; `getRaw` returns the definition; `has`, `all({scope?})`, `where(name)` (`{scope, origin, secret, shadows}`; origin = environment name / folder path / request), `expand(text)`, `diagnostics()` (unresolved/cyclic/deferred, per definition). **Writes**: `set(name, value, {scope?, secret?})` (default scope `runtime`; numbers/booleans are stringified; an object is flattened to dotted leaves and replaces the subtree), `unset(name, {scope?})`. Scopes: `global`, `collection`, `environment` (`env`), `folder`, `request`, `runtime` (`local`), `iteration` (`iterationData`, `data`). A write drops the memo, so dependents re-evaluate on their next read; pre-request writes reach the request being sent, post-response writes reach the next request, and tests see all of it. **External sources** (`kp:`, `.env`, `process.env`) are never resolved by synchronous reads (they stay placeholders and are reported as `deferred`); `await variables.resolve(name)` / `await variables.expandAsync(text)` ask the source once (memoized), so a vault is only unlocked when a script asks. **Persistence**: the script's net changes are returned as a change log (`scope`, `key`, `value`/`deleted`, `secret`); the runner applies global/collection/environment/runtime changes to the run's state and the caller persists them as before (desktop: runtime, environment and collection changes stay in memory; a global is saved to the globals file unless "Scripts may change saved globals" is off, FR-ENV-18). `folder` and `request` writes last for the run (request scope: one request) and are NEVER written to collection/folder/request files; scripts cannot edit definitions. Secret-flagged writes are redacted from reports and logs. Dynamic variables (`{{$guid}}`) are pinned per request execution. | P0 | R1 |

## 6. Collection runner and offscreen execution (FR-RUN)

| ID | Requirement | Pri | Rel |
|---|---|---|---|
| FR-RUN-01 | GUI runner: select collection/folder/requests, environment, iterations, delay, stop on failure, persist cookies toggle; live results table, per-request details, re-run failed. | P0 | R1 |
| FR-RUN-02 | **CLI** `lh run <path> [--env --iterations --data file.csv|json --delay --bail --timeout --reporter --out --var k=v --folder --request --parallel N]`. Exit code 0 pass, 1 test failures, 2 runtime/usage error, 3 config error. | P0 | R1 |
| FR-RUN-03 | Data-driven: CSV and JSON files map columns to iteration variables; per-iteration environment overrides. | P0 | R1 |
| FR-RUN-04 | Flow control: `lh.setNextRequest(name|null)`, conditional skip, repeat/loop until condition, ordering by `seq`. | P0 | R1 |
| FR-RUN-05 | Reporters: console (human), JSON, **JUnit XML**, HTML (self-contained), TAP, GitHub Actions annotations; multiple reporters at once. | P0 (console/JSON/JUnit/HTML) | R1 |
| FR-RUN-06 | **Offscreen mode**: the whole engine (HTTP, scripts, OAuth, protocols, mocks) runs with no display server (`java.awt.headless=true`; GUI classes never loaded). Same results as GUI. | P0 | R1 |
| FR-RUN-07 | Secrets in CI: variables from env vars (`LH_SECRET_*`, `--secrets-file`), masked in logs and reports. | P0 | R1 |
| FR-RUN-08 | Parallel run of independent folders/collections with isolated cookie jars and variable scopes (`--parallel N`); `--parallel-requests N` runs single requests concurrently, refused when scripts use `setNextRequest` or write variables; `--bail` stops every group. | P1 | R2 |
| FR-RUN-09 | Scheduled runs (cron-like) via `lh schedule` daemon or in-app (tray) with notifications and run history. | P2 | R3 |
| FR-RUN-10 | Performance smoke mode: N virtual users/iterations with latency percentiles (not a load tester). | P2 | R3 |
| FR-RUN-11 | `lh doctor`: prints JVM, OS/arch, native-library load status and extract path, proxy, cert store; non-zero exit if natives cannot load. | P0 | R1 |
| FR-RUN-12 | Docker image / `Dockerfile` example and GitHub Actions example documented. | P1 | R1 |

## 7. Mock servers (FR-MOCK)

Run **on-screen** (managed in a Mock panel with live request log) or **offscreen** (`lh mock start|stop|status|logs`, or `lh mock run` foreground).

| ID | Requirement | Pri | Rel |
|---|---|---|---|
| FR-MOCK-01 | A mock is defined in `*.mock.yaml`: port(s), host binding (default `127.0.0.1`), TLS optional, routes. | P0 | R1 |
| FR-MOCK-02 | Route matching: method, path pattern (`/users/{id}`), query, header, body (JSONPath/regex/schema) conditions, priority ordering. | P0 | R1 |
| FR-MOCK-03 | Responses: static (status, headers, body), from saved request **examples**, templated (`{{request.path.id}}`, faker, JS expressions), sequence/stateful scenarios, delays (fixed/random), faults (reset, empty, timeout, malformed). | P0 (faults P1) | R1 |
| FR-MOCK-04 | **JS handlers**: a route may run a QuickJS handler `(req, ctx) => response` with access to a per-mock key-value state and a shared-memory store. | P0 | R1 |
| FR-MOCK-05 | Generate a mock from an OpenAPI spec (examples/schemas → data) and from a collection's examples (`lh mock generate`, desktop "Mock from examples…"). | P1 | R2 |
| FR-MOCK-06 | **Record & replay / proxy mode**: forward unmatched requests to a real upstream; record to examples; replay offline. | P1 | R2 |
| FR-MOCK-07 | Live request log with filters, matched/unmatched flag, "create route from this request". | P0 | R1 |
| FR-MOCK-08 | Hot reload of mock files; port conflict diagnostics. | P0 | R1 |
| FR-MOCK-09 | Protocol mocks: HTTP/1.1+2 (R1), WebSocket/SSE (R2), gRPC from `.proto` (R2), TCP/UDP scripted (R3), MQTT broker-lite (R3). | P1 | per protocol |
| FR-MOCK-10 | Control API (`/__lh/…`) for tests: reset state, verify calls, set scenario, inject fault. CLI mirrors it. | P1 | R2 |
| FR-MOCK-11 | Mock lifecycle usable from the runner: `lh run --with-mock api.mock.yaml` starts it before and stops it after. | P0 | R1 |
| FR-MOCK-IDP | **Mock IdP**: OIDC discovery, JWKS, `authorize` (simple login page or auto-approve), `token` (all FR-OAUTH-01 grants), `userinfo`, `introspect`, `revoke`, `end_session`. Users from YAML or the Excel Users sheet. Configurable claims, token lifetimes, algs (RS256/ES256/HS256). | P0 | R2 |

### 7.1 Excel-backed mock (FR-XLS) — DEFERRED (backlog; may become a separate tool)

> Owner decision: not in R2. Requirements are kept for reference. Nothing here is planned, and the mock engine must not depend on it. The `UserDirectory` SPI used by the mock IdP keeps an Excel implementation possible later.

Input: an `.xlsx` workbook used as both **data store and identity/permission model**.

**Required worksheets** (names configurable in `*.mock.yaml`, defaults shown, matched case-insensitively):

| Sheet | Purpose | Columns (row 1 = headers) |
|---|---|---|
| `Users` | Identity directory for the mock IdP and API authorization | `id` (unique), `username` (unique), `password` (plain or `{bcrypt}`/`{sha256}` hash), `email`, `roles` (comma list), `enabled` (bool), any extra columns → custom claims |
| `Access` | N:N mapping of users to worksheets | **Matrix form (canonical):** first column `username`; each further column header is a worksheet name; cell value is a permission string (`R`, `RW`, `RWD`, `*`, blank = none). **Long form (also accepted):** columns `username`, `worksheet`, `permissions`. Format auto-detected. |
| *every other sheet* | A resource collection ("table") | Row 1 = field names, one row per record; sheet name = resource name |

| ID | Requirement | Pri |
|---|---|---|
| FR-XLS-01 | Worksheets are resolved **by name**, never by position. Missing required sheet or duplicate column ⇒ startup fails with an actionable error listing sheet/column/row. | P0 |
| FR-XLS-02 | Each data sheet is exposed as REST resource `/{sheet}`: `GET` list (filter `?field=value`, `?q=`, sort `?sort=-field`, paging `?page&size` or `limit/offset`), `GET /{id}`, `POST`, `PUT`, `PATCH`, `DELETE`, bulk `POST /{sheet}:bulk`. ID column = `id` (configurable); auto-generated if blank. | P0 |
| FR-XLS-03 | Type mapping: number→JSON number, boolean, date/datetime→ISO-8601, text; cells starting with `{`/`[` parsed as JSON when column flagged `json`; formulas are evaluated read-only (cached value); empty→null. Writes preserve column types. | P0 |
| FR-XLS-04 | **Persistence**: every mutating call is written back to the `.xlsx` (write-through with ≤250 ms debounce, atomic replace, rolling backup `.bak`). In-memory mode available (`persist: false`). | P0 |
| FR-XLS-05 | External edits to the file (user saves in Excel) hot-reload; if the file is locked by Excel, the mock continues in memory and reconciles on release, with a warning. | P1 |
| FR-XLS-06 | **Authentication**: requests carry a bearer token (from mock IdP backed by the `Users` sheet), Basic auth against `Users`, or API-key-per-user column. | P0 |
| FR-XLS-07 | **Authorization**: user may access `/{sheet}` only if `Access` grants it: `R` ⇒ GET, `W` ⇒ POST/PUT/PATCH, `D` ⇒ DELETE. Violations: 401 (no/invalid token), 403 (no permission), 404 (unknown sheet, not leaked for unauthorized users when `hideUnauthorized: true`). Users with `enabled=false` rejected. | P0 |
| FR-XLS-08 | Row-level scoping (optional): `ownerColumn: owner` restricts rows to those whose column equals the user id/username unless user has role `admin`. | P2 |
| FR-XLS-09 | Auto-generated OpenAPI 3.1 doc (`/__lh/openapi.json`) and Swagger-style viewer, one path set per accessible sheet; schema inferred from headers and cell types. | P1 |
| FR-XLS-10 | Offscreen and on-screen: `lh mock run data.xlsx` (zero-config) and GUI wizard with sheet preview and permission matrix viewer. | P0 |
| FR-XLS-11 | Limits: documented defaults (≤ 50 sheets, ≤ 100k rows/sheet, ≤ 50 MB); streaming read for large files. | P1 |
| FR-XLS-12 | Concurrency: single writer queue per workbook; reads are snapshot-consistent. | P0 |

AC (FR-XLS-07): given Users `alice, bob`, Access matrix `alice: orders=RW, invoices=R; bob: orders=R`, then `bob` gets 403 on `POST /orders`, 200 on `GET /orders`, 403 (or 404 if hidden) on `GET /invoices`; `alice` gets 403 on `DELETE /orders/1`; mutations by `alice` appear in the `.xlsx` within 1 s.

## 8. Protocols (FR-PROTO)

Common model: a **request** has a `protocol` field; each protocol provides editor, connection/session lifecycle, message log, scripting hooks, and CLI runner support (where meaningful).

| ID | Protocol | Requirements | Pri | Rel |
|---|---|---|---|---|
| FR-GQL | **GraphQL** | Query/mutation/subscription editor with variables; introspection or SDL-file schema; schema explorer/docs panel; autocompletion, validation, field hints; operation picker; headers/auth reuse; subscriptions over WS (graphql-transport-ws and legacy) and SSE; file upload spec. | P0 | R2 |
| FR-GRPC | **gRPC** | Load `.proto` (with import paths) or **server reflection**; service/method tree; unary, server-stream, client-stream, bidi; message JSON editor with schema-based completion; metadata, deadlines, TLS/mTLS; message log with timings; status/trailers; scripts on each message. Desktop: interactive client-streaming/bidi calls (Open call, Send message, Half-close, Cancel), response headers and trailers on separate tabs. | P0 | R2 |
| FR-WS | **WebSocket** | Connect with headers/subprotocols, send text/binary (hex/base64), saved messages, auto-reconnect option, ping/pong, timeline log with filters, compression. Desktop sessions can run the pre-request script on connect and the post-response/test scripts per received frame ("Run scripts in session"). | P0 | R2 |
| FR-SIO | **Socket.IO** | v2/v3/v4 protocols, namespaces, events with ack, auth payload, listeners table, log. | P1 | R3 |
| FR-SSE | **Server-Sent Events** | Connect (GET/POST), event stream with id/event/data/retry fields, Last-Event-ID resume, filtering, auto-reconnect; optional per-event scripts in the desktop session ("Run scripts in session"). | P0 | R2 |
| FR-SOAP | **SOAP/XML** | WSDL 1.1/2.0 import (operations → requests), envelope builder from XSD with sample generation, WS-Security UsernameToken, MTOM optional, XML pretty/validate, XPath assertions. | P1 | R3 |
| FR-MQTT | **MQTT** 3.1.1/5 | Connect (TCP/TLS/WS), subscribe with QoS/topics/wildcards, publish with retain/QoS/properties, will, session persistence, message log, payload decoders (JSON/hex/Protobuf). | P1 | R3 |
| FR-MCP | **MCP** | MCP client for testing servers (revision 2025-06-18; Streamable HTTP with session id and stream resumption, and the 2024-11-05 HTTP+SSE transport; **no stdio**: Lighthouse never starts programs; a `stdio` transport or `command:` config fails with an explanation pointing to HTTP transports). `initialize` handshake with version negotiation; tools/resources/prompts list, call, read, get; ping, completion, logging level, raw methods; arguments validated against the tool's JSON Schema (warnings); server requests answered (`roots/list`, sampling and elicitation by policy); notifications as messages; automatic OAuth on 401: discovery (RFC 9728/8414), optional dynamic client registration (RFC 7591), token through the existing OAuth 2 runtime with PKCE and the `resource` parameter, one retry (headless: client credentials or cached/refresh token; interactive grant in the desktop); schema-driven argument forms; session log. See docs/ai-mcp.md. | P1 | R3 |
| FR-AI | **LLM APIs** | Providers: Anthropic Messages, OpenAI-compatible Chat Completions (Ollama, vLLM, LM Studio), Responses-style, Gemini-native (generateContent / streamGenerateContent), raw passthrough. Messages with text/image/tool parts, parameters, tools and tool choice, streaming with deltas as messages, canned tool results or a script hook (`lh.ai.onToolCall`) for multi-turn conversations (max turns), keys only via variables/secrets. Provider-neutral view (text, tool calls, stop reason, usage, latency, time to first token) for `ai.*` assertions and `lh.ai` in scripts; works in the runner. See docs/ai-mcp.md. | P1 | R3 |
| FR-NET | **TCP/UDP** | Raw and structured socket requests, multistep negotiation designer, well-known protocol library. Full requirements in §8.1. | P1 | R2 (raw) / R3 (designer, library) |

### 8.1 TCP/UDP: raw, custom and negotiated protocols (FR-NET)

A **socket request** (`*.net.yaml`) is either a **single exchange** or a **session** (multistep negotiation). Collections can mix them, so a binary or text protocol is testable like any REST collection (variables, scripts, assertions, runner, reports, mocks).

**Transports:** TCP, TLS (incl. mTLS, ALPN, SNI, custom CA), STARTTLS upgrade mid-session, UDP unicast/broadcast/multicast, DTLS (P2), Unix domain sockets on Linux/macOS (P2), serial-over-TCP via raw TCP.

| ID | Requirement | Pri | Rel |
|---|---|---|---|
| FR-NET-01 | Single exchange: connect, send payload, read until a **termination rule** (delimiter, byte count, length-prefix, idle timeout, close, regex match, script predicate), close or keep open. | P0 | R2 |
| FR-NET-02 | Payload editor with views: text, hex dump, base64, structured (see codec). Templating with variables and helper functions: `len()`, `crc16/crc32/adler`, `xor`, `lrc`, `md5/sha*`, `hmac`, `base64`, `hex`, integer packers (u8..u64, BE/LE), varint, ASCII/UTF-16, timestamps, random bytes. | P0 | R2 |
| FR-NET-03 | **Framing rules** (reusable, per request or per session): delimiter-based, fixed length, length field (offset, size, endianness, adjustment), TLV, STX/ETX with LRC, line-based, "read all until close". Applied to both send and receive for streaming connections. The port may be a `{{variable}}`; the desktop editor edits the structured `framer` / `termination` blocks visually. | P0 | R2 |
| FR-NET-04 | **Codec definitions** (`*.codec.yaml`): declarative binary message layouts (fields: int types, bit flags, enums, strings with encoding/length, arrays, repeated TLVs, conditional fields, checksums, padding, nested structs) with encode (from JSON/YAML) and decode (to JSON) support, plus JS hooks for non-declarative parts. Codec preview shows byte-annotated hex. | P0 | R3 |
| FR-NET-05 | UDP: send/receive datagrams, response wait window, multiple replies, source-address filter, broadcast/multicast join, TTL, listen mode with datagram log. | P0 | R2 |
| FR-NET-06 | **Listen/server mode:** open a TCP/UDP listener, log connections and messages, auto-reply by rules or script (usable as a mock, FR-MOCK-09). | P1 | R3 |
| FR-NET-07 | Connection options: local bind address/port, keep-alive, nodelay, buffer sizes, connect/read timeouts, half-close, source IP selection, IPv4/IPv6, proxy (SOCKS5/HTTP CONNECT). | P1 | R2 |
| FR-NET-08 | Message log: direction, timestamp, bytes, decoded view (codec), time deltas, hex/ASCII side by side, export (hex dump, pcap-like JSON, Wireshark-importable text hexdump). | P0 | R2 |
| FR-NET-09 | Assertions on received bytes/fields: equals, contains, regex, field-path (via codec), length, timing, "no data within T", ordering across a session. | P0 | R2 |

#### 8.1.1 Multistep negotiation (FR-NEG)

A **session** (`*.session.yaml`) is a **state machine** describing a negotiation: handshake, authentication, capability exchange, command phase, teardown. Designed visually and in YAML, executable in GUI, CLI runner and mocks (the same definition can run in **client role** or **server role** for mocking a peer).

| ID | Requirement | Pri | Rel |
|---|---|---|---|
| FR-NEG-01 | States, transitions, and steps: `send`, `expect` (with matcher and timeout), `wait`, `upgrade-tls`, `set` (variables), `branch` (conditions on received data/variables), `loop` (repeat until/for N), `call` (reusable sub-sequence), `script` (QuickJS step), `close`, `fail`, `assert`. | P0 | R3 |
| FR-NEG-02 | **Data flow between steps:** values captured from received messages (regex groups, codec fields, JSONPath, byte offsets) become session variables used in later sends (nonces, session IDs, challenge-response, sequence numbers, counters). | P0 | R3 |
| FR-NEG-03 | Built-in **security/crypto steps** for challenge-response: HMAC, MD5/SHA digests, CRAM-MD5, SCRAM-SHA-1/256 (as library macros), base64 SASL PLAIN/LOGIN, NTLM message exchange (P2), Diffie-Hellman/ECDH helper, AES/ChaCha helpers in JS. | P1 | R3 |
| FR-NEG-04 | **Timers & retry semantics:** per-step timeouts, retries with backoff, keepalive/heartbeat steps running concurrently with the main flow, out-of-order/unsolicited message handlers (`on: <matcher> → action`). | P0 | R3 |
| FR-NEG-05 | **Visual designer:** sequence-diagram view (client ⇄ server lanes) and state-graph view, generated from the YAML and editable; step-by-step debugger (run to step, step over, inspect variables and the last bytes), live trace overlay while running. | P1 | R3 |
| FR-NEG-06 | **Record-to-session:** capture a live connection (or paste a hexdump/pcap-text) and convert to a draft session; user generalizes fields into variables. | P1 | R3 |
| FR-NEG-07 | **Server-role execution:** same session in `role: server` replies to a real client (mock), validating the client's side of the negotiation; both roles can run against each other in one process for self-tests. | P1 | R3 |
| FR-NEG-08 | **Negative testing:** fault injection per step (delay, truncate, corrupt byte at offset, wrong checksum, duplicate, reorder, reset connection, half-close) to test peer robustness. | P2 | R3 |
| FR-NEG-09 | Session results integrate with runner reports (steps as test cases, durations, transcript attached). | P0 | R3 |
| FR-NEG-10 | Static validation of a session definition (unreachable states, missing timeouts, undefined variables, deadlock-prone waits) with lint messages. | P1 | R3 |

Implementation status: FR-NEG-05 has the state-graph view (read only; sequence-diagram lanes are not drawn); FR-NEG-06 is `lh net record` and the designer's Record... (TCP relay; no pcap/hexdump import); FR-NEG-07 is `role: server` served by `lh mock run|start` and the Mocks view (docs/negotiation.md); FR-NEG-08 has `delay`, `drop` (reset), `garbage`, `truncate` and `slow-write` (no corrupt-at-offset, duplicate, reorder or half-close step). See docs/negotiation.md.

#### 8.1.2 Well-known protocol library (FR-STD)

Ships as **versioned, editable session/codec templates** (plain files in `library/net/`, overridable per workspace), not hard-coded engines, so users can inspect, fork and extend them. Each template has: connection parameters, negotiation session, command requests, codec(s), assertion samples, and a mock (server-role) counterpart where practical.

| ID | Protocol (standard negotiation) | Included flow | Pri | Rel |
|---|---|---|---|---|
| FR-STD-01 | **TLS** | Handshake inspection report (version, cipher, ALPN, cert chain, OCSP stapling, session resumption), probing supported versions/ciphers | P1 | R3 |
| FR-STD-02 | **SMTP/ESMTP** | Banner, EHLO, STARTTLS, AUTH PLAIN/LOGIN/CRAM-MD5, MAIL/RCPT/DATA, QUIT | P0 | R3 |
| FR-STD-03 | **POP3, IMAP** | Greeting, CAPA/CAPABILITY, STLS/STARTTLS, auth, list/fetch, logout | P1 | R3 |
| FR-STD-04 | **FTP/FTPS** | Control-channel login, PASV/EPSV data channel (multi-connection session), LIST/RETR/STOR | P1 | R3 |
| FR-STD-05 | **Telnet** | Option negotiation (IAC DO/DONT/WILL/WONT, NAWS, TTYPE), login prompts | P1 | R3 |
| FR-STD-06 | **SSH** (identification + KEXINIT inspection only; no full client) | Banner exchange, algorithm list capture | P2 | R3 |
| FR-STD-07 | **Redis (RESP2/3)** | HELLO, AUTH, commands, pub/sub streaming | P1 | R3 |
| FR-STD-08 | **DNS** over UDP/TCP/DoT | Query builder, record types, EDNS0, truncation→TCP fallback, zone transfer probe | P1 | R3 |
| FR-STD-09 | **NTP, SNTP** | Client request, offset/delay computation | P2 | R3 |
| FR-STD-10 | **SOCKS4/5, HTTP CONNECT** | Method negotiation, auth, connect/bind/UDP associate | P1 | R3 |
| FR-STD-11 | **Raw HTTP/1.1** | Hand-built requests, smuggling-style malformed cases for diagnostics | P1 | R3 |
| FR-STD-12 | **MQTT raw packets** | CONNECT/CONNACK, SUBSCRIBE, PUBLISH at byte level (complements FR-MQTT) | P2 | R3 |
| FR-STD-13 | **Modbus TCP, OPC UA binary handshake (Hello/Ack), S7comm, DNP3** (industrial, read-only helper set) | MBAP framing, function codes, unit IDs | P2 | R3 |
| FR-STD-14 | **Syslog (UDP/TCP/TLS), SNMP v1/v2c (v3 P2), TFTP, DHCP (discover/offer inspection), mDNS/SSDP discovery, WOL, Memcached, STUN** | Message builders, parsers, request/response flows | P2 | R3 |
| FR-STD-15 | **Databases' startup/handshakes** (PostgreSQL startup/SCRAM, MySQL handshake v10) as read-only connectivity probes | Greeting parse, auth negotiation inspection | P2 | R3 |
| FR-STD-16 | **Template mechanism:** user can publish their own protocol packs (`library/net/<name>/pack.yaml`), versioned and shareable via Git. | P1 | R3 |

AC (FR-NEG-02, FR-STD-02): running the SMTP template against the built-in SMTP session mock (server role) completes `EHLO → STARTTLS → upgrade-tls → EHLO → AUTH PLAIN → MAIL → RCPT → DATA → QUIT`; the runner report lists each step as a test case; a deliberately wrong password makes the AUTH step fail with the received `535` line and the session ends with exit code 1.

AC (FR-NET-03/04): a codec with a length-prefixed TLV message round-trips: decode(encode(x)) == x for 1,000 randomized property-test inputs and encodes byte-identical to the golden hexdump.

Cross-cutting protocol requirements:

- FR-PROTO-01: protocol engines are plug-ins behind one SPI (see 03 §5); adding a protocol must not change the runner, reporter, or file layout.
- FR-PROTO-02: streaming protocols expose a **message log** with direction, timestamp, size, and payload decoders; log exportable.
- FR-PROTO-03: scripts get protocol-specific hooks (`onMessage`, `onConnect`, `onClose`) and test assertions work on streamed messages (e.g. "receive N messages within T seconds").
- FR-PROTO-04: all protocols honor environment variables, auth inheritance (where applicable), proxies (where the transport allows), and TLS settings.
- FR-PROTO-05: **Stream result.** For an engine that streams (WebSocket, SSE, GraphQL subscription, gRPC streaming, raw TCP/UDP) the runner builds the response body as a **JSON array of the received frames** when the engine supplies no body: a frame that is strictly valid JSON is embedded as JSON, other text becomes a JSON string, a binary frame becomes `"base64:<data>"`. JSONPath and body assertions, `pm.response.json()` and `lh.response` therefore work on streams. A stream that completes without a summary response is a success reported as `200 OK (stream)`; a failed stream fails the item. At most 10,000 frames / 16 MiB are kept for assertions and scripts (the rest are counted, and a warning is logged).
- FR-PROTO-06: **`message-count` assertion.** `{type: message-count, op: eq|ne|gt|gte|lt|lte, value: <integer>}` compares the number of received frames with `value`; a non-integer `value` fails the assertion with a message (it never passes by accident). Scripts see the frames through the JSON-array body (`pm.response.json()[i]`); per-frame direction and timestamps are in the reports only (the script bridge does not expose them yet).
- FR-PROTO-07: **Frames in reports and secrets.** Every report format lists the exchanged frames: JSON `messages[]` (`direction` in|out, `atMs`, `sizeBytes`, `encoding` text|base64, `data`, `truncated`) with `messagesIn` / `messagesOut` totals (absent for request/response protocols), console preview with counts, an HTML details block, and JUnit `system-out` lines. At most 1,000 frames are kept per request and each payload is cut at 16,384 characters (`sizeBytes` stays the true size). Outgoing text frames are redacted with the same secret masking as every other output (secret variables and resolved auth secrets); incoming frames are masked for secret variables only and otherwise shown as received (an auth credential echoed by a peer stays readable, as in a response body).
- FR-PROTO-08: **Collection-relative file references.** `protoFiles` / `importPaths` (gRPC), `caCertFile` / `clientCertFile` / `clientKeyFile`, and `net.tls.caCertPem` resolve against the **collection folder**, never the working directory of `lh`, so a collection runs the same from any directory and on CI. gRPC import paths are made collection-relative and the collection folder is always searched last. Absolute paths are kept.
- FR-PROTO-09: **gRPC status.** The gRPC status code is reported as the request's `status` (0 = OK, 5 = NOT_FOUND, ...), so `status eq 0` is the success assertion and a non-zero code fails it and exits 1.
- FR-PROTO-10 (known gaps, not yet scheduled): `net.port` is an integer, so a variable port (`"{{port}}"`) is not possible (hosts can be variables); the WebSocket "send ping" action is unavailable because the HTTP client library answers pings itself.

AC (FR-PROTO-05..09): `modules/e2e` runs GraphQL (query and subscription), gRPC (unary, server stream, reflection, error status), WebSocket, SSE, raw TCP, TLS and UDP requests from collection files through the `lh run` command against local servers, plus the installed `bin/lh` script as a subprocess, and asserts exit codes, per-request results, assertions, captured frames, variable resolution, secret redaction and the server-down failure of every protocol.

## 9. Code generation (FR-GEN)

### 9.1 Request snippets (FR-GEN-S)

| ID | Requirement | Pri | Rel |
|---|---|---|---|
| FR-GEN-S1 | Snippets for a request in: cURL, HTTPie, Kotlin (OkHttp, Ktor), Java (HttpClient, OkHttp), JavaScript (fetch, axios, Node), TypeScript, Python (requests, httpx), Go, C#, PHP, Ruby, Rust (reqwest), Swift, PowerShell, wget. Variables resolved or kept as placeholders (option). | P0 (cURL/Kotlin/Java/JS/Python) / P1 rest | R1 |
| FR-GEN-S2 | Templates are user-overridable files; community templates loadable. | P1 | R2 |
| FR-GEN-S3 | Extended snippet targets (about 50 in total, see [codegen.md](../codegen.md)): Python (aiohttp, http.client), JavaScript (got, undici), TypeScript fetch, Java (OkHttp, Apache HttpClient 5, Spring RestClient/WebClient), Kotlin (java.net.http), C# RestSharp, Go resty, Rust ureq, PHP Guzzle, Ruby Faraday, Dart (http, dio), C libcurl, C++ cpr, Elixir (Req, HTTPoison), Scala sttp, R httr2, Perl LWP, Lua, PowerShell Invoke-WebRequest, HTTPie, raw HTTP message. Protocol targets: `grpcurl` (gRPC), `websocat` (WebSocket), `mosquitto_pub/sub` (MQTT); GraphQL requests render with every HTTP target. Each handles method, URL and query, headers, JSON/form/multipart/raw/file bodies, basic/bearer auth and the string escaping of its language. | P1 | R2 |

### 9.2 OAuth-definition-driven client and server generation (FR-GEN-O) — R2 differentiator

**Input** ("OAuth definition model"): the auth configurations in a collection (type, flow(s), endpoints, scopes, client auth method, redirect URIs, audiences, claims mapping), optionally enriched from OIDC discovery and OpenAPI `securitySchemes`/operation `security`. A "definition" can be exported to `oauth.definition.yaml` for review.

| ID | Requirement | Pri |
|---|---|---|
| FR-GEN-O1 | **Client generation** targets: Kotlin (Ktor + OkHttp), Java, TypeScript (browser PKCE + Node), Python, Go, C#, Rust. Output: token acquisition per configured grant, token cache and refresh, PKCE, discovery bootstrap, interceptor/middleware that attaches the token, minimal tests, README with config. | P0 |
| FR-GEN-O2 | **Server (resource server) generation** targets: Spring Boot (Kotlin), Ktor, Node/Express, FastAPI, ASP.NET Core, Go (net/http). Output: JWT validation against issuer JWKS (caching, rotation), `iss/aud/exp/nbf` checks, **scope/role guards generated per operation** from the collection/OpenAPI security requirements, 401/403 problem+json, CORS, health route, test with token fixtures. | P0 |
| FR-GEN-O3 | **Auth-server config stubs** for Keycloak realm export, and generic OIDC client registration JSON (client id, redirect URIs, scopes) matching the collection. | P1 |
| FR-GEN-O4 | Generation is deterministic (same input → same bytes), template-based, idempotent (re-run updates only generated regions; user code preserved by "protected regions" markers). | P0 |
| FR-GEN-O5 | No secrets embedded; placeholders reference env vars/config. | P0 |
| FR-GEN-O6 | Templates and target registry are extensible by dropping a directory into `generators/`. | P1 |
| FR-GEN-O7 | CLI: `lh gen client|server --target kotlin-ktor --from collection --out dir`; GUI wizard with live file tree preview. | P0 |
| FR-GEN-O8 | Generated projects compile and pass their own tests in CI (golden test per target). | P0 |
| FR-GEN-O9 | Additional resource-server targets (Flask, Fastify, ASP.NET Core minimal API, Go chi) and `lh gen infra` outputs from the OAuth definition: OpenAPI 3.1 with securitySchemes, k6 script, GitHub Actions workflow, GitLab CI job, Dockerfile + Compose for the mock server and mock IdP, Envoy `jwt_authn`+RBAC and NGINX Plus `auth_jwt` configuration. Postman, Bruno, Insomnia and curl collections come from `lh export`. | P1 | R2 |
| FR-GEN-O10 | **Typed clients and collection-derived outputs.** Every client target also emits one typed function per collection request, grouped by folder (path, query and header parameters from `{{variables}}` and `:path` params, a JSON/text body as an argument, the response as parsed JSON or text), a README and `<lh:keep>` regions preserved on regeneration; client targets: Kotlin OkHttp/Ktor, TypeScript, Python, Java, Go, C#, Rust. `lh gen client|server|idp|infra` accept `--collection` next to an OAuth definition. Further resource servers: Spring Boot (Java), Quarkus, Micronaut, NestJS, Rust axum. Test and load outputs from request assertions (status, header, JSON path, body, response time; untranslatable kinds become a `TODO: assertion not translated` comment): JMeter `.jmx`, Gatling, Playwright, pytest + httpx, JUnit 5 + REST Assured. The `openapi` output includes the requests' parameters and body examples. `idp` target `auth0-terraform`. Snippet target `wscat`. | P1 | R2 |

## 10. Git and collaboration (FR-GIT)

| ID | Requirement | Pri | Rel |
|---|---|---|---|
| FR-GIT-01 | Detect repository; show branch, changed files, per-request status (modified/new/deleted) in tree. | P0 | R1 |
| FR-GIT-02 | Stage, unstage, commit, amend, discard, branch create/switch, pull, push, fetch, stash, merge, simple conflict view (3-way) for request files. | P0 (merge/conflict P1) | R1 |
| FR-GIT-03 | Semantic diff of a request (field-level: URL, headers, body, scripts) in addition to text diff. | P1 | R1 |
| FR-GIT-04 | Credentials via system SSH agent/credential helper; no secrets stored by the app. | P0 | R1 |
| FR-GIT-05 | `.gitignore` template includes `*.secrets`, history DB, token cache. | P0 | R1 |
| FR-GIT-06 | Optional shared "team" features beyond Git (comments, cloud sync): **out of scope**. | — | — |

## 11. Documentation and design (FR-DOC)

| ID | Requirement | Pri | Rel |
|---|---|---|---|
| FR-DOC-01 | Markdown description on collections/folders/requests. | P0 | R1 |
| FR-DOC-02 | Generate static HTML/Markdown docs from a collection with examples and snippet tabs; `lh docs build`. | P1 | R2 |
| FR-DOC-03 | OpenAPI editor with validation, lint rules (Spectral-compatible subset), preview, "generate collection from spec" and "sync spec ↔ collection". | P2 | R3 |

## 12. UI/UX (FR-UI)

| ID | Requirement | Pri | Rel |
|---|---|---|---|
| FR-UI-01 | Layout: sidebar (collections/envs/history/mocks/git), tabbed request area, response pane (right or bottom), console/log dock, status bar. Dockable/resizable; layout persisted. The status bar shows the active tab's own last run; tree search results and history entries carry protocol badges. | P0 | R1 |
| FR-UI-02 | Command palette (Ctrl/Cmd+K), global search, keyboard-first navigation, customizable shortcuts. | P0 | R1 |
| FR-UI-03 | Themes: light, dark, system; high-contrast; UI scale for HiDPI. | P0 | R1 |
| FR-UI-04 | Tabs: preview/pinned, restore session, unsaved indicator, drag reorder. | P0 | R1 |
| FR-UI-05 | Accessibility: keyboard operable, screen-reader labels on primary controls (best effort with Swing). | P1 | R2 |
| FR-UI-06 | i18n scaffolding (English first). | P2 | R2 |
| FR-UI-07 | Settings UI backed by a single `settings.yaml`; every GUI setting has a CLI/config equivalent. | P0 | R1 |
| FR-UI-08 | First-run: open folder, create collection, or import; sample collection with mock. | P1 | R1 |
| FR-UI-09 | On-screen runner and mock panels reuse the exact engine used offscreen (no separate code path). | P0 | R1 |
| FR-UI-10 | **Code editor behaves like a desktop code editor.** One keymap (`EditorKeymap`: VS Code bindings, IntelliJ aliases where they do not collide, macOS column with Alt+arrows by word and Cmd+arrows by line/document) drives every key; it also supplies the context-menu accelerators, **Help > Keyboard shortcuts** and the generated `docs/editor-keys.md` (a test fails when the document is stale). Covers caret movement by character, word (identifier run / punctuation run / blanks, stopping at line ends, unicode and combining marks aware), row (goal column kept), smart Home, line, document, page; scroll without moving the caret; Shift variants selecting; select all / line / expand and shrink selection; add caret above/below, Alt+click, Shift+Alt+drag column selection, add next / all occurrences; double-click word, triple-click line, Shift+click, drag after double/triple-click by word/line; delete by character, word, to line start/end, line; duplicate, move, join lines, insert line above/below; indent / outdent; line and block comment toggle per language; case toggle; copy/cut of the line without selection, paste of a line above the caret, paste across carets; undo/redo (one step per command); find bar inside the editor (Ctrl+F / Ctrl+H, F3 / Shift+F3, match case, whole word, regex, count), go to line, matching bracket, fold / unfold / all, completion popup keys, zoom (keys and Ctrl+wheel, shared with the app text size), Insert overwrite, Escape layers. Right-click / menu key opens Undo, Redo | Cut, Copy, Paste | Select All | Find, Replace | Toggle Comment, Format | Fold All, Unfold All, with shortcuts shown and items enabled by state (read-only editors: Copy, Select All, Find); a click inside a selection keeps it, outside moves the caret; hosts add items (`contextMenuContributors`, an Inspect Variable item when the variable hook is registered) and a formatter. App shortcuts (Ctrl+S, Ctrl+Enter, Ctrl+K, Ctrl+W ...) are never consumed. | P0 | R1 |
| FR-UI-11 | **Collection tree interaction.** A single click on a collection or folder row opens its settings tab, or switches to it when open (never a duplicate, never toggling the node). The expand arrow and a double click expand/collapse; Left/Right collapse/expand; Enter opens the settings of the selected collection or folder. Right-click (menu only), the arrow, drags, keyboard navigation, search filtering, programmatic selection, tree rebuilds and session restore never open a tab. Requests keep the preview/pinned convention (click previews, double-click pins). | P0 | R1 |
| FR-UI-12 | **Plain text inputs share one context menu and undo.** Every Swing text field, area and cell editor (URL bar, key/value cells, auth and dialog fields) gets, from one installer applied when the component is shown, a right-click / menu-key menu (Undo, Redo | Cut, Copy, Paste, Delete | Select All) and Ctrl/Cmd+Z, Ctrl+Y, Ctrl+Shift+Z with typing grouped into steps and programmatic text excluded; password fields offer only Paste and Select All; read-only components Copy and Select All. | P1 | R1 |
| FR-UI-13 | **One title bar.** The window has a single title bar holding, from the left: the application icon, "Lighthouse", the menus (File, Edit, Request, View, Help), small buttons for Open collection, Import, Export, Save (enabled only while the active tab has unsaved changes; Shift-click saves every tab with a file), Undo and Redo (act on the focused editor or text field, never take focus) and Application settings, then the active collection's name and folder (muted, shortened in the middle, hidden first when the bar is narrow; click opens another collection); right-aligned the version (click: About) and the command palette button, then the window buttons. Directly below is the aspect switcher row (Requests, Runner, Mocks, Git, KeePass; environment selector). Every button shares its Action with the menu item and shortcut, has a tooltip with the shortcut, an accessible name and no focus. Windows and Linux (X11) use FlatLaf custom window decorations; macOS, Wayland and the setting **Use combined title bar** switched off (Preferences > Window, read at start-up) keep the native title bar and show the same controls in one row under it. Export writes the collection as Postman, Insomnia, Bruno, cURL or HAR (same exporters as `lh export`). Icons are drawn in code. | P1 | R1 |
| FR-UI-14 | **Every editor and viewer that shows code or structured text highlights and folds it.** One registry (`EditorSpot`) lists each editor with its language; content-dependent ones choose with `Languages.forContentType(contentType, sample)` (media type first, sniffed content when the type is generic) and `Languages.forMessage`: request and response bodies, runner results, the sent-request view (an `http` language whose body follows the message's Content-Type), mock request log, examples, history, raw variables and headers, scripts, GraphQL query and variables, gRPC / WebSocket / SSE / Socket.IO / MQTT messages and frames, SOAP XML, code generator previews (every generator target has a profile), docs (Markdown), OAuth trace, Git diffs. Profiles: JSON (and JSONC), XML, HTML, YAML, TOML, INI, properties / `.env`, header lists, CSV, HTTP messages, diff, PEM, Markdown, JavaScript, TypeScript, GraphQL, Protobuf, Python, C, C++, Objective-C, C#, Go, Java, Kotlin, Rust, Swift, Dart, Scala, Groovy, PHP, Ruby, Lua, Perl, PowerShell, R, Elixir, CSS, SQL, shell, Dockerfile, HCL, nginx. Comments, strings, numbers and keywords are right across lines (block comments, triple-quoted and template strings, CDATA, YAML block scalars, Markdown fences, HTTP bodies) with the state kept incrementally; `{{variables}}` stay highlighted on top of every language. Folding by brackets, XML / HTML tags (multi-line tags, comments, CDATA, mismatches tolerated), YAML (mappings, sequences, items, block scalars, documents, flow collections), indentation, Markdown headings and fences, sections, HTTP headers / body, diff hunks, regions and multi-line comments; markers in the gutter, click and keymap, fold / unfold all, in read-only viewers, after `setText` and while editing. See `docs/editor-languages.md`. | P0 | R1 |

## 13. Non-functional requirements (NFR)

| ID | Requirement |
|---|---|
| NFR-01 Performance | Window usable ≤ 3 s; send-to-first-render overhead ≤ 50 ms above network time; typing latency in editors ≤ 16 ms for ≤ 1 MB bodies. |
| NFR-02 Footprint | See 01 §4. Native extraction ≤ 2 s first run, cached after. |
| NFR-03 Portability | Windows 10+ (x64, arm64), Linux (x64, arm64, glibc 2.31+; musl best-effort), macOS 12+ (x64, arm64). |
| NFR-04 Offline | Everything works offline; no network calls other than user-initiated requests (update check opt-in). |
| NFR-05 Privacy | No telemetry unless explicitly enabled; no data leaves the machine. |
| NFR-06 Security | See 03 §10. Secrets never in logs, reports, crash dumps, or tracked files. |
| NFR-07 Reliability | Crash-safe saves; autosave drafts; crash in a script or protocol engine must not crash the app. |
| NFR-08 Compatibility | Format and script compat measured by corpus (01 §4). |
| NFR-09 Observability | Structured logs (`~/.lighthouse/logs`), log level flag, redaction, `lh doctor`. |
| NFR-10 Determinism | Same collection + same inputs + same server ⇒ same runner output (modulo time/random dynamics seeded via `--seed`). |
| NFR-11 Stability of CLI | Flags and exit codes are a public contract; semver for CLI and file format. |

## 14. Traceability

Each FR ID will appear in: test names (`FR_OAUTH_03_...`), the task breakdown, and the changelog. A coverage table `docs/spec/traceability.md` is generated by the build from test annotations (planned in the task breakdown).
