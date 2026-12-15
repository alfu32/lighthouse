# TLS trust API (stream T1) — for the desktop UI and new engines

Owner model: **two options**. (A) trust everything (`verify = false`); (B) certificate store (JVM `cacerts`, plus the OS store when
`useSystemStore`, default on) **+ one list of trusted certificates** that lives in the app config or the collection/folder/request,
**+ a convenience call that adds a certificate when a request failed on trust**. There are no "pins".
Requirements: FR-TLS in `docs/spec/02-functional-spec.md` §2.1; user guide `docs/tls.md`.

## Types

| Where | Name | Notes |
|---|---|---|
| `core-model` `lh.model` | `TlsConfig(verify: Boolean?, useSystemStore: Boolean?, trustedCerts: List<String>)` | ONE layer; null/empty = inherit. On `CollectionConfig.tls`, `FolderMeta.tls`, `HttpOptions.tls` (all `TlsConfig?`). `HttpOptions.verifyTls=false` stays as shorthand (`tls.verify` wins when both are set). |
| `core-model` `lh.model` | `TlsPolicy(verify, useSystemStore, trustedCerts /*absolute paths*/)`, `TlsPolicy.DEFAULT`, `TlsPolicy.VERIFY_DISABLED_WARNING` | effective policy; `ResolvedRequest.tls: TlsPolicy?` carries it to every engine |
| `core-model` `lh.exec` | `TlsFailure(host, port, reason: TlsFailureReason, chain: List<CertInfo> /*leaf first*/, message)`, `.leaf`, `CertInfo(subject, issuer, notBefore, notAfter, sha256, sans, selfSigned, pem)` | `ExecEvent.Failed.tls: TlsFailure?` is set when a request failed on certificate trust (additive third parameter) |
| `core-tls` `lh.tls` | `TlsLayer(config: TlsConfig?, baseDir: Path?, origin: String)`; `TlsLayers.resolve(layers /*outer→inner*/): TlsPolicy`; `TlsLayers.explain(layers): TlsExplained(policy, verifyOrigin, systemStoreOrigin, certs: List<Pair<absPath, origin>>)` | first non-null from the inside wins for the two switches; `trustedCerts` accumulate; origin `"default"` when no layer set it |
| `core-tls` `lh.tls` | `TlsUserConfig.path()`, `.load(): TlsConfig`, `.save(TlsConfig)`, `.layer(): TlsLayer`, `.certsDir()`, `.certificates()`, `.addCertificate(pem)`, `.removeCertificate(sha256)` | `~/.lighthouse/tls.yaml` (`-Dlh.tls.config` / `LH_TLS_CONFIG`, else `tls.yaml` under `-Dlh.home` / `LH_HOME` / `~/.lighthouse`); atomic writes |
| `storage` `lh.storage` | `TlsTarget.App`, `TlsTarget.Collection(root)`, `TlsTarget.Folder(root, folderPath)` | where a setting or certificate is stored |
| `storage` `lh.storage` | `TlsTrustStore().add(pem, target): AddedCertificate(file, listedAs, sha256, alreadyPresent)`, `.addPath(file, target)`, `.remove(sha256OrPrefix, target): Int`, `.removeEntry(listedAs, target)`, `.list(target): List<TrustedCertificate(listedAs, file, info: CertInfo?, error)>`, `.config(target)`, `.saveConfig(target, TlsConfig)` | THE convenience function for all targets. Collection/folder: PEM written to `<collection>/certs/<cn>-<sha8>.pem`, relative entry appended to `tls.trustedCerts` of `lighthouse.yaml` / `_folder.yaml` (public data, safe to commit) |
| `storage` `lh.storage` | `TlsInheritance.layers(collection, requestPath, request, app = TlsUserConfig.layer())`, `.policy(...)`, `.explain(...)`, `.requestLayer(request)` | app + collection + folders + request (incl. `verifyTls`, gRPC `insecureSkipVerify`/`caCertFile`, raw TLS `tls.verify`/`caCertPem`) |
| `core-tls` `lh.tls` | `TlsTrust.cached(policy): TlsContext(policy, sslContext, trustManager, hostnameVerifier)` with `.socketFactory`, `.applyTo(sslSocket)`; `TlsTrust.context(policy, keyManagers)`; `TlsTrust.check(policy, chain, host, port): TlsFailure?` | for engines |
| `core-tls` `lh.tls` | `OkHttpTls.apply(builder, policy, keyManagers = null)` | OkHttp engines: one call |
| `core-tls` `lh.tls` | `TlsErrors.failureOf(throwable, host, port): TlsFailure?`, `TlsErrors.failedEvent(t, host, port, fallbackMessage): ExecEvent.Failed`, `TlsTrustException(failure)` | turn any exception into the structured failure |
| `core-tls` `lh.tls` | `TlsInspector.inspect(host, port = 443, policy, timeoutMs = 10_000): InspectResult(host, port, certificates, failure, protocol, cipherSuite)` with `.chain: List<CertInfo>`, `.accepted`; `TlsInspector.parseTarget("host[:port]" or URL)` | connects, sends no application data |
| `core-tls` `lh.tls` | `TlsTrustReport.current(policy = TlsPolicy.DEFAULT): TlsTrustReport(policy, sources: List<Source(name, anchors, error)>)`, `.lines()` | `lh doctor` / Preferences |
| `core-tls` `lh.tls` | `CertFiles.loadFile(path)`, `CertFiles.loadEntry(path)`, `CertUtil.info(cert)`, `CertUtil.parsePem(text)`, `CertUtil.sha256(cert)`, `CertUtil.toPem(cert)` | details of a certificate file |
| `runner` | `RunOptions.tlsApp: TlsLayer?` (pass `TlsUserConfig.layer()`; null leaves the user's settings out), `RunOptions.tlsOverride: TlsConfig?` (innermost, command line) | the runner resolves the policy per request and sets `ResolvedRequest.tls` |
| `reporters` | `ItemResult.tlsVerifyDisabled`, `RunReport.tlsVerifyDisabled`, `RunReport.tlsWarning` | FR-TLS-07 |

## Semantics

* A listed certificate whose SHA-256 equals the server's **leaf** is accepted outright (self-signed, expired, wrong host name: all fine).
  A different certificate on that server fails again.
* A listed **CA** is a trust anchor: chain, expiry and host name are checked normally.
* `verify = false` accepts everything, including expired certificates and wrong host names.
* The "Trust this certificate" action = `TlsTrustStore().add(failure.chain[i].pem, target)` then resend.
  Adding the leaf always works; adding an issuing CA (a later chain entry) trusts everything that CA issued.
* A trust failure is never retried by auto-reconnect (WebSocket, SSE): it is reported at once with the chain.

## Engines and services that take a policy without a `ResolvedRequest`

| Call | Parameter |
|---|---|
| `HttpEngineConfig.trust`, `WsEngineConfig.trust` | engine-wide base policy for requests that carry none (OAuth calls, script requests) |
| `WebSocketEngine.newSession(spec, scope, tls)`, `WebSocketSession(..., tls = policy)` | interactive WebSocket |
| `SseClient.stream(spec, limits, tls)`, `SseSession(..., tls = policy)`; `SseSignal.Failed.tls` | interactive SSE |
| `SchemaService.introspect(url, headers, tls)` | GraphQL introspection |
| `GrpcSchemaService.load(spec, tls)` / `.loadReflection(spec, tls)` | gRPC reflection |
| `EngineTokenHttp(engine, timeoutMs, tls)`; `JdkTokenHttp.withPolicy(policy)` | OAuth/OIDC discovery, token, JWKS, device, revocation; failures are `OAuthException(error = "tls_error", tlsFailure = ...)` |
| `Connections.open(spec, policy)`, `Connection.upgradeTls(tls, serverName, policy)`, `Exchange.run(spec, sink, extraReceiveMs, tls)` | raw TLS / STARTTLS |

## For new engines

Read `request.tls ?: TlsPolicy.DEFAULT` from the `ResolvedRequest`; OkHttp: `OkHttpTls.apply(builder, policy)`; plain sockets:
`TlsTrust.cached(policy)` → `socketFactory.createSocket(...)` + `ctx.applyTo(sslSocket)`; on error emit
`TlsErrors.failedEvent(e, host, port, message)`. Do not log `TlsPolicy.VERIFY_DISABLED_WARNING` yourself when `request.tls` is set:
the runner does (reports count that line).
