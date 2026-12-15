# TLS certificates

Lighthouse decides whether to trust a server's certificate the same way for every protocol (HTTP, GraphQL, WebSocket, SSE,
gRPC, raw TLS, MQTT, Socket.IO, MCP, AI providers and the OAuth calls made on your behalf). There are two modes:

| Mode | What is accepted |
|---|---|
| **Verify certificates** (default) | Servers trusted by the certificate store, **plus** the certificates you list. |
| **Accept everything** | Any certificate, including expired ones and ones issued for another host. |

In the verifying mode the certificate store is the one shipped with Java plus, unless you switch it off, the store of your
operating system (Windows root store, macOS keychain, the Linux CA bundle). A server whose certificate comes from a company
authority that your computer already trusts therefore works without any setup.

## "I get a certificate error: what do I do?"

A request that fails on trust says why, shows the certificate, and tells you the fix in one line:

```
error: Certificate for api.dev.internal is self-signed (SHA-256 4F:1A:9C:…). Trust it with `lh tls trust api.dev.internal`,
add its CA with --cacert FILE, or skip verification with --insecure.
```

Pick one of three:

1. **Trust this certificate** (recommended). In the desktop app, press *Trust this certificate* in the failure message and
   choose where to keep it. On the command line:

   ```
   lh tls trust api.dev.internal            # asks y/N after showing the certificate; keeps it in your settings
   lh tls trust api.dev.internal:8443 --to collection:./my-api --yes
   ```

   Then send the request again. Check the SHA-256 fingerprint against what the server's owner gives you before saying yes.
2. **Trust the authority that issued it.** If you have the CA certificate as a file: `lh run ... --cacert corp-ca.pem`
   for one run, or `lh tls add corp-ca.pem` (optionally `--to collection:<dir>`) to keep it. `lh tls trust HOST --index 1`
   trusts the issuer the server sent along, when it sends one.
3. **Skip verification.** `lh run ... --insecure` (or `-k`) for one run, or the *Accept everything* setting. Every report
   then carries the line `WARNING: TLS certificate verification was DISABLED for N request(s)`.

To look before deciding: `lh tls inspect HOST[:PORT]` prints the chain the server presents (subject, issuer, validity, names,
SHA-256) and whether your current settings accept it.

## What "trusting a certificate" means

One list of trusted certificates, no separate kinds:

* If a listed certificate **is the server's own certificate** (same SHA-256), the server is accepted as it is: self-signed,
  expired, or issued for another host name. If the server later presents a different certificate, the request fails again.
* If a listed certificate is an **authority (CA)**, servers with certificates issued by it are accepted after the normal
  checks (chain, dates, host name).

Files may be PEM, DER, PKCS#7, PKCS#12 or JKS, or a directory of such files. Only certificates are read from them.

## Where the settings live

Settings exist at four levels. The innermost level that sets a switch wins; trusted certificates from all levels add up.

| Level | File | Applies to |
|---|---|---|
| Your settings | `~/.lighthouse/tls.yaml`, certificates in `~/.lighthouse/certs/` | every collection on this computer |
| Collection | `lighthouse.yaml`, certificates in `<collection>/certs/` | every request of the collection |
| Folder | `_folder.yaml` | requests in that folder |
| Request | the request file | that request |

Command line options (`--insecure`, `--cacert`, `--no-system-trust-store`) apply on top of all of them for one run.

The same block is used at every level; every key is optional:

```yaml
tls:
  verify: true              # false = accept everything
  useSystemStore: true      # false = ignore the operating system's certificate store
  trustedCerts:
    - certs/api.dev.internal-4f1a9c02.pem
    - certs/corp-ca.pem
```

In `~/.lighthouse/tls.yaml` the three keys are at the top level (no `tls:` wrapper). In a request file the block sits under
`http.options`; `verifyTls: false` there is a short form of `tls: { verify: false }`. gRPC's `caCertFile` /
`insecureSkipVerify` and raw TLS's `tls.caCertPem` / `tls.verify` feed the same decision.

Paths in a collection are **relative to the collection folder**, so the collection can be moved, cloned and shared. The files
under `certs/` contain public certificates only (no private keys): they are safe to commit, and committing them is how a team
shares trust in an internal server. Paths in your own settings are relative to `~/.lighthouse`.

## Every protocol, every place

The TLS tab of a request editor exists for every protocol. HTTP and SOAP keep the request's choice under `options`; every other
protocol (GraphQL, gRPC, WebSocket, SSE, TCP/UDP, negotiation sessions, MCP, AI, Socket.IO, MQTT) keeps it next to `auth` in the
request file:

```yaml
protocol: websocket
tls: { verify: false }      # or { trustedCerts: [certs/dev.pem] }
```

A WebSocket, SSE, MCP, GraphQL-introspection or gRPC-reflection failure on trust shows the same "certificate not trusted" card
inside the editor (Trust this certificate, Add certificate file, Trust everything) and tries again once you chose. Requests a script
sends (`lh.sendRequest`, `fetch`), the OAuth token and discovery calls made for a request, and the auth tab's "Get token" use the
policy of that request: your settings, the collection, its folders, the request itself and the command line options.

In the collection and folder TLS tab a certificate file is only listed while you edit; Save copies it into `certs/`, and removing a
certificate deletes its file from `certs/` on Save unless another level still lists it.

## Commands

| Command | Does |
|---|---|
| `lh tls inspect HOST[:PORT]` | show the certificate chain and whether it is accepted (exit 0 accepted, 1 not) |
| `lh tls trust HOST[:PORT] [--to app\|collection:<dir>\|folder:<dir>:<path>] [--yes] [--index N]` | trust the certificate the server presents |
| `lh tls add FILE [--to ...]` | trust a certificate file or directory you already have |
| `lh tls list [--to ...]` | show the settings and trusted certificates of a level |
| `lh tls untrust FINGERPRINT [--from ...]` | stop trusting a certificate (the first 8 or more hex digits are enough) |
| `lh tls set [--to ...] [--verify on\|off\|inherit] [--system-store on\|off\|inherit]` | change the two switches |
| `lh doctor` | lists the certificate stores in use and how many certificates each holds |

`lh run` options: `--insecure` / `-k`, `--cacert FILE` (repeatable), `--no-system-trust-store`, and
`--require-tls-verify`, which refuses to start (exit code 3) when verification is disabled for any request of the run, by a
flag or by any settings file. Use it in CI. Environment variables: `LH_TLS_INSECURE=1`, `LH_CACERT=<file>` (several files
separated like `PATH`), `LH_TLS_NO_SYSTEM_STORE=1`, `LH_TLS_CONFIG=<file>` to use another settings file.

## Client certificates (mutual TLS)

Client certificates are separate from trust: they identify *you* to the server. gRPC uses `clientCertFile` /
`clientKeyFile`; see [protocols.md](protocols.md).

## Notes

* If the operating system's store cannot be read, Lighthouse carries on with the other sources; `lh doctor` shows which
  stores were loaded.
* Private keys and passwords are never written to logs or reports. A failure message contains the certificate's subject and
  fingerprint only.
