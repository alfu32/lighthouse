# Proxy

Lighthouse can send its outgoing connections through a proxy server: none, the system's, one you enter, or one chosen by a
proxy auto-config (PAC) script. The same settings apply to every protocol that opens an outgoing connection (table below).

Desktop: **Preferences > Proxy**. CLI: `--proxy`, `--no-proxy`, `--proxy-pac`, `--proxy-mode`, `lh proxy test`. Per collection: the
`proxy` block of `lighthouse.yaml` (only honoured for a trusted collection).

![Preferences > Proxy with a successful Test](../modules/app-desktop/docs/proxy-settings.png)

## Modes

| Mode | What happens |
|---|---|
| **None** | Every connection goes directly. Nothing is read from the system or the environment. |
| **System** (default) | 1. The operating system's proxy settings as the JDK reads them (the app sets `java.net.useSystemProxies=true` itself at start-up). If that names a proxy, it is used. 2. Otherwise the environment variables `HTTPS_PROXY` / `HTTP_PROXY` / `ALL_PROXY` and `NO_PROXY`, upper or lower case (lower case wins). 3. Otherwise direct. Loopback addresses (`localhost`, `127.0.0.0/8`, `::1`) are never sent to a proxy in system mode. |
| **Manual** | One proxy: HTTP (CONNECT for https), SOCKS5 or SOCKS4, with host, port and optional user / password. |
| **PAC** | A `FindProxyForURL` script from an http(s) URL or a local file. |

In **manual** and **PAC** mode the no-proxy list is applied first; a matching host goes directly. In **system** mode the list
you enter is applied first as well (and `NO_PROXY` applies to the environment variables).

Environment variable details (system mode, when the OS gave no proxy): `https://` and `wss://` targets read `HTTPS_PROXY`, then
`ALL_PROXY`; `http://` and `ws://` read `HTTP_PROXY`, then `ALL_PROXY`; every other protocol (MQTT, raw TCP) reads `ALL_PROXY` only.
Values may be `http://[user:pass@]host:port`, `socks5://`, `socks5h://`, `socks4://` or `socks4a://` (a missing scheme means HTTP).
`socks5` and `socks4` resolve the target name on your machine; `socks5h` and `socks4a` let the proxy resolve it (curl's rule).
The desktop shows which rule decided in **Preferences > Proxy > Test**.

### What the JDK's system selector supports

Checked in the local JDK 25 (`sun.net.spi.DefaultProxySelector` source and the strings of `libnet.so`):

- Always: the `http.proxyHost`/`https.proxyHost`/`socksProxyHost` family of JVM properties and `http.nonProxyHosts`.
- With `java.net.useSystemProxies=true` the selector calls a native `getSystemProxies`. In the Linux build this reads GNOME settings
  through GIO (`g_proxy_resolver`) and, as a fallback, the old GConf keys (`/system/proxy/mode`, `/system/http_proxy/host`, ...).
  It does **not** read KDE settings, `/etc/environment` or the shell environment: that is why Lighthouse reads the environment
  variables itself.
- The Java source documents the same property for Windows and macOS system settings. **Not verified here** (no Windows or macOS
  machine): which Windows/macOS settings are honoured, in particular PAC/WPAD entries of the OS (the JDK selector does not run
  PAC scripts; use PAC mode with the script's address instead).

No external program is started to read settings.

## No-proxy list

One entry per line or comma separated; case-insensitive; an optional `:port` limits an entry to that port; IPv6 literals in brackets.

| Entry | Matches |
|---|---|
| `example.com` | `example.com` and every subdomain |
| `.example.com` | the same (leading dot) |
| `*.example.com` | subdomains only |
| `*` | everything |
| `<local>` | host names without a dot (not IP literals) |
| `localhost` | `localhost`, `*.localhost`, `127.0.0.0/8`, `::1` |
| `10.0.0.0/8`, `fd00::/8` | CIDR ranges (IP-literal hosts only: names are never resolved for this) |
| `10.1.2.3`, `[::1]` | one address |
| `example.com:8443` | that host on that port |

## Proxy authentication

HTTP proxies: Basic, and NTLM for the OkHttp-based protocols. SOCKS5: user name and password. SOCKS4: the user id.
Credentials are only ever sent to the proxy they were configured for, never to a different proxy host and never to the origin
(`Proxy-Authorization` is not forwarded). A `407` that the credentials do not fix is shown as a proxy error with a button that
opens Preferences > Proxy. The password is stored in the app's secret store (`~/.lighthouse/proxy-secrets.json`, encrypted with the
same master key as environment secrets), never in `proxy.yaml`. Without a secret store it is kept only until the app closes.
Passwords are masked in every message, log and report.

A TLS connection **to** an HTTPS proxy is not supported (`HTTPS host:port` entries of a PAC result are skipped). TLS **through**
a proxy works as everywhere: the origin's certificate is judged by the app's trust settings ([tls.md](tls.md)).

## PAC scripts

The script is fetched without any proxy (limit 1 MiB, 10 s) from an http(s) URL or read from a file, cached for the refresh
interval (default 60 min) and reloaded with **Reload**. A failed refresh keeps the previous script.

It runs in a separate QuickJS runtime with 16 MiB of memory and 2 s per call. The script sees only the standard helpers:
`isPlainHostName`, `dnsDomainIs`, `localHostOrDomainIs`, `isResolvable`, `isInNet`, `dnsResolve`, `convert_addr`, `myIpAddress`,
`dnsDomainLevels`, `shExpMatch`, `weekdayRange`, `dateRange`, `timeRange` and `alert` (written to the log). There is no `lh`, `pm`,
`require`, `fetch`, file or network access. DNS lookups are done by the app (IPv4, 1.5 s each) between runs of the script, so a
script that depends on more than 24 distinct lookups fails. For `https://` targets (and every other scheme) the script gets
`scheme://host:port/` only, never the path or query.

Results: `DIRECT`, `PROXY h:p`, `HTTP h:p`, `SOCKS h:p` (SOCKS5), `SOCKS4 h:p`, `SOCKS5 h:p`, separated by `;`. The routes are tried in
order; a proxy that failed to connect is tried last for 30 s. `HTTPS h:p` entries are skipped.

**Failure policy.** If the script cannot be loaded, throws, times out or returns nothing usable, the request fails with a clear
proxy error. It does *not* silently connect directly, because that would bypass a corporate proxy. Tick **Connect directly when the
PAC script fails** to opt in to the direct fallback.

## Per collection

```yaml
# lighthouse.yaml
proxy:
  mode: manual          # inherit (default) | none | system | manual | pac
  type: http            # http | socks5 | socks4
  host: proxy.corp
  port: 8080
  user: "{{proxyUser}}"         # only {{variables}}; literal credentials are ignored
  password: "{{proxyPassword}}"
  noProxy: [".internal"]
  # pac: proxy.pac      # mode: pac; an http(s) URL, or a file inside the collection folder
```

An untrusted collection could otherwise send your traffic, with the credentials in your requests, through a host its author
chose. So a block that differs from the app setting takes effect only for a **trusted** collection (the same trust as scripts and
SQL: the prompt in the desktop app, `--trust` on the command line). Otherwise the app setting is used and the request log says
that the collection's proxy was ignored. A PAC file path is resolved with symbolic links and must stay inside the collection
folder. The override applies to HTTP, GraphQL and SOAP requests; other protocols use the app-wide setting.

## CLI

```
lh run COLLECTION --proxy http://proxy.corp:8080 --no-proxy ".internal,10.0.0.0/8"
lh run COLLECTION --proxy socks5h://proxy.corp:1080 --proxy-user-env PROXY_LOGIN   # PROXY_LOGIN=user:password
lh run COLLECTION --proxy-pac https://wpad.corp/proxy.pac
lh proxy test https://api.example.com
lh doctor        # prints "Proxy: ..." (credentials masked)
```

Default (no options): system mode. The options can also go before the sub-command (`lh --proxy URL run ...`) and have environment
equivalents: `LH_PROXY`, `LH_NO_PROXY`, `LH_PROXY_PAC`, `LH_PROXY_MODE`, `LH_PROXY_USER`, `LH_PROXY_PASSWORD`. A password inside
`--proxy URL` is visible to other users of the machine in the process list: prefer `--proxy-user-env` or `LH_PROXY_PASSWORD`.
The command line never reads the desktop app's `proxy.yaml`.

`lh proxy test URL` prints the decision and why, then connects (and does a TLS handshake for https) through it; exit code 0 means it worked.

## What is proxied

| Protocol / feature | Proxied | How |
|---|---|---|
| HTTP, GraphQL, SOAP | yes | HTTP proxy (absolute-form, CONNECT), SOCKS5, SOCKS4 (see note) |
| WebSocket `ws`/`wss`, GraphQL subscriptions, Socket.IO | yes | same client library |
| SSE | yes | same |
| MCP, AI providers | yes | same |
| MQTT over WebSocket | yes | same |
| MQTT over TCP/TLS | yes | CONNECT / SOCKS5 / SOCKS4a tunnel, then TLS on top |
| Raw TCP / TLS (`net`, negotiation sessions) | yes | tunnel as above; a per-request `proxy` URL wins over the settings |
| UDP | **no** | SOCKS5 UDP associate is not supported; UDP goes directly |
| gRPC | HTTP proxies only | CONNECT; a SOCKS route fails the call with a clear message instead of going direct |
| OAuth / OIDC discovery and token calls | HTTP proxies only | JDK HTTP client with the same selector and proxy login; a SOCKS route fails with a clear message instead of going direct |
| Remote OpenAPI `$ref` / URL loading | HTTP proxies only | same |
| `lh tls trust` certificate fetch | yes | tunnel |
| JDBC (SQL) connections | **no** | the database driver connects itself |
| JDBC driver download | yes | same client as HTTP, with proxy login |
| PAC script download | never | always direct |
| Git remote operations | via the JVM default selector | JGit asks it (installed at start-up by the desktop app and the CLI); checked only with an HTTP request, not against a real remote; SOCKS depends on the JDK |
| Mock servers, mock IdP | n/a | inbound |

Note on SOCKS4: the OkHttp-based protocols use the JDK's SOCKS support, which speaks SOCKS5 and falls back to
SOCKS4 on its own; "SOCKS4" there is not enforced. MQTT over TCP, raw TCP/TLS, `lh tls trust` and `lh proxy test` speak SOCKS4/4a
themselves.

## Not verified

Real corporate proxies (NTLM against a real server, Kerberos is not supported), PAC scripts from real deployments, and the
Windows and macOS system settings.
