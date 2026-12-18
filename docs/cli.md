# `lh` command reference

<!-- Generated from the command definitions by `./gradlew :cli:generateCliDocs`. Do not edit by hand. -->

Exit codes: `0` success, `1` failed assertions or request errors, `2` usage or runtime error, `3` configuration error.

## Commands

- [`lh run`](#lh-run)
- [`lh doctor`](#lh-doctor)
- [`lh version`](#lh-version)
- [`lh import`](#lh-import)
- [`lh export`](#lh-export)
- [`lh mock`](#lh-mock)
  - [`lh mock run`](#lh-mock-run)
  - [`lh mock start`](#lh-mock-start)
  - [`lh mock stop`](#lh-mock-stop)
  - [`lh mock status`](#lh-mock-status)
  - [`lh mock logs`](#lh-mock-logs)
  - [`lh mock idp`](#lh-mock-idp)
  - [`lh mock generate`](#lh-mock-generate)
- [`lh gen`](#lh-gen)
  - [`lh gen targets`](#lh-gen-targets)
  - [`lh gen snippet`](#lh-gen-snippet)
  - [`lh gen oauth-definition`](#lh-gen-oauth-definition)
  - [`lh gen client`](#lh-gen-client)
  - [`lh gen server`](#lh-gen-server)
  - [`lh gen idp`](#lh-gen-idp)
  - [`lh gen infra`](#lh-gen-infra)
- [`lh tls`](#lh-tls)
  - [`lh tls inspect`](#lh-tls-inspect)
  - [`lh tls trust`](#lh-tls-trust)
  - [`lh tls add`](#lh-tls-add)
  - [`lh tls list`](#lh-tls-list)
  - [`lh tls untrust`](#lh-tls-untrust)
  - [`lh tls set`](#lh-tls-set)
- [`lh net`](#lh-net)
  - [`lh net protocols`](#lh-net-protocols)
  - [`lh net show`](#lh-net-show)
  - [`lh net new`](#lh-net-new)
  - [`lh net record`](#lh-net-record)
- [`lh sql`](#lh-sql)
  - [`lh sql dialects`](#lh-sql-dialects)
  - [`lh sql url`](#lh-sql-url)
  - [`lh sql test`](#lh-sql-test)
  - [`lh sql driver`](#lh-sql-driver)
    - [`lh sql driver list`](#lh-sql-driver-list)
    - [`lh sql driver install`](#lh-sql-driver-install)
    - [`lh sql driver remove`](#lh-sql-driver-remove)
- [`lh proxy`](#lh-proxy)
  - [`lh proxy test`](#lh-proxy-test)
  - [`lh proxy detect`](#lh-proxy-detect)

## `lh`

```text
Usage: lh [<options>] <command> [<args>]...

  Lighthouse: API client, test runner and mock server

Proxy options:
  --proxy=<text>           proxy server URL: http://, socks5:// (local DNS), socks5h:// (proxy resolves
                           names), socks4:// or socks4a://, optionally user:pass@host:port. A password in the
                           URL is visible to other users in the process list: prefer --proxy-user-env or
                           LH_PROXY_USER/LH_PROXY_PASSWORD (also LH_PROXY)
  --no-proxy=<text>        comma separated hosts that bypass the proxy: example.com, .example.com,
                           *.example.com, 10.0.0.0/8, <local>, localhost, host:port, * (also LH_NO_PROXY; in
                           system mode NO_PROXY)
  --proxy-pac=<text>       proxy auto-config script: http(s) URL (fetched without a proxy) or a local file
                           (also LH_PROXY_PAC)
  --proxy-mode=<text>      none, system, manual or pac. Default: manual with --proxy, pac with --proxy-pac,
                           else system = HTTPS_PROXY/HTTP_PROXY/ALL_PROXY/NO_PROXY and the OS settings (also
                           LH_PROXY_MODE)
  --proxy-user-env=<name>  name of an environment variable holding user:password for the proxy (more private
                           than a password in the URL)

Options:
  -h, --help  Show this message and exit

Commands:
  run      Run a collection headlessly. Exit codes: 0 pass, 1 test/request failures, 2 runtime or usage error,
           3 configuration error.
  doctor   Check the JVM, native libraries and cache directories (FR-RUN-11)
  version  Print the version
  import   Import a Postman, Insomnia, Bruno, OpenAPI 3, WSDL, HAR or cURL file into a new Lighthouse
           collection
  export   Export a collection as Insomnia v4, Postman v2.1, Bruno, cURL commands, HAR 1.2 or an SQL script
           (its SQL requests only)
  mock     Run and manage mock servers (*.mock.yaml, saved examples, OpenAPI) and the mock OAuth/OIDC provider
  gen      Generate code: request snippets, the OAuth definition, client and server projects
  tls      Inspect server certificates and manage the certificates Lighthouse trusts
  net      Negotiation sessions over TCP/TLS/UDP: the well-known protocol library.
  sql      SQL over JDBC: build a connection URL, test a connection, list databases and drivers (requests run
           with `lh run`).
  proxy    Proxy diagnostics. Proxy settings come from the proxy options, LH_PROXY* variables and the system
           (HTTPS_PROXY/HTTP_PROXY/ALL_PROXY/NO_PROXY); see docs/proxy.md
```

## `lh run`

```text
Usage: lh run [<options>] <collection>

  Run a collection headlessly. Exit codes: 0 pass, 1 test/request failures, 2 runtime or usage error, 3
  configuration error.

Proxy options:
  --proxy=<text>           proxy server URL: http://, socks5:// (local DNS), socks5h:// (proxy resolves
                           names), socks4:// or socks4a://, optionally user:pass@host:port. A password in the
                           URL is visible to other users in the process list: prefer --proxy-user-env or
                           LH_PROXY_USER/LH_PROXY_PASSWORD (also LH_PROXY)
  --no-proxy=<text>        comma separated hosts that bypass the proxy: example.com, .example.com,
                           *.example.com, 10.0.0.0/8, <local>, localhost, host:port, * (also LH_NO_PROXY; in
                           system mode NO_PROXY)
  --proxy-pac=<text>       proxy auto-config script: http(s) URL (fetched without a proxy) or a local file
                           (also LH_PROXY_PAC)
  --proxy-mode=<text>      none, system, manual or pac. Default: manual with --proxy, pac with --proxy-pac,
                           else system = HTTPS_PROXY/HTTP_PROXY/ALL_PROXY/NO_PROXY and the OS settings (also
                           LH_PROXY_MODE)
  --proxy-user-env=<name>  name of an environment variable holding user:password for the proxy (more private
                           than a password in the URL)

Options:
  -e, --env=<text>                environment name
  -n, --iterations=<int>          number of iterations (default: data rows, or 1)
  -d, --data=<path>               CSV/TSV/JSON iteration data file
  --delay=<int>                   delay between requests in ms
  --bail                          stop after the first failing request
  --timeout=<int>                 per-request timeout in ms
  -r, --reporter=<text>           console, json, junit, html, tap or github (repeatable, or comma separated)
  -o, --out=<path>                directory for non-console reports
  --var=<text>                    variable name=value (repeatable)
  --globals=<path>                YAML file of global variables (the shape of an environment file; secret
                                  values need LH_MASTER_KEY). The desktop app's globals file is never read
                                  implicitly
  --folder=<text>                 run only this folder (path or name)
  --request=<text>                run only this request (path or name)
  --seed=<int>                    seed for dynamic variables
  --trust                         trust the collection: scripts run and SQL requests may open files outside it
                                  and, with allowCodeExecution, use database features that run code (or set
                                  LH_TRUST=1)
  --secrets-file=<path>           KEY=VALUE file with CI secrets (also LH_SECRET_<NAME> env vars)
  --oauth-callback-url=<text>     redirected URL for the authorization code flow without a browser; `-` prints
                                  the authorization URL and reads the redirected URL from standard input
  --open-browser                  open the system browser for interactive OAuth
  -k, --insecure                  do not verify TLS certificates (or LH_TLS_INSECURE=1); reports carry a
                                  warning
  --cacert=<path>                 extra trusted certificate file or directory: PEM, DER, PKCS#7, PKCS#12, JKS
                                  (repeatable; or LH_CACERT)
  --no-system-trust-store         do not use the operating system's certificate store
  --require-tls-verify            refuse to run (exit 3) when certificate verification is disabled for any
                                  request
  -v, --verbose                   print every sent request and response head to stderr, curl style (> and <
                                  prefixes; secrets masked)
  --report-bodies                 JSON report: include the (masked) request body of every sent exchange;
                                  headers are always included
  --compat=<text>                 script shims: auto (detect pm./bru. use), none, all, pm, bru
  --scripts=<path>                directory of global script libraries: require('x') finds *.js there after
                                  the collection's and folders' _scripts/ libraries, require('global:x') only
                                  there. The desktop app's own folder is never read implicitly
  --keepass=<path>                KeePass database (.kdbx) resolving {{kp:Group/Entry#Field}} (repeatable);
                                  unlock with LH_KEEPASS_PASSWORD, --keepass-password-file or
                                  --keepass-password-stdin
  --keepass-keyfile=<path>        KeePass key file (or LH_KEEPASS_KEYFILE)
  --keepass-password-file=<path>  file whose first line is the KeePass master password (chmod 600)
  --keepass-password-stdin        read the KeePass master password from the first line of stdin
  --driver=<path>                 JDBC driver JAR for sql requests (repeatable; also the LH_JDBC_DRIVERS path
                                  list). The JAR runs inside this process with your privileges; drivers are
                                  never read from a collection
  --with-mock=<path>              start this *.mock.yaml before the run and stop it after (repeatable); its
                                  URL is {{mock.<name>.url}}
  --with-idp=<path>               start a mock OAuth/OIDC provider from this config before the run and stop it
                                  after; endpoints are {{idp.issuer}}, {{idp.token_url}},
                                  {{idp.authorization_url}}, ...
  --parallel=<int>                run top-level folders concurrently with N workers; each folder gets isolated
                                  variables (default 1)
  --parallel-requests=<int>       run individual requests concurrently with N workers, each with isolated
                                  variables; refused when a script uses setNextRequest or writes variables
                                  (default 1)
  -h, --help                      Show this message and exit

Arguments:
  <collection>  collection folder (contains lighthouse.yaml)
```

## `lh doctor`

```text
Usage: lh doctor [<options>]

  Check the JVM, native libraries and cache directories (FR-RUN-11)

Options:
  -h, --help  Show this message and exit
```

## `lh version`

```text
Usage: lh version [<options>]

  Print the version

Options:
  -h, --help  Show this message and exit
```

## `lh import`

```text
Usage: lh import [<options>] <file>

  Import a Postman, Insomnia, Bruno, OpenAPI 3, WSDL, HAR or cURL file into a new Lighthouse collection

Options:
  -o, --out=<path>      target collection folder
  --keep-headers        HAR: keep browser-added headers (Host, Content-Length, Connection, Accept-Encoding,
                        sec-*)
  --keep-cookies        HAR: keep Cookie headers (their values become secret variables)
  --only-xhr            HAR: keep only XHR/fetch/WebSocket/EventSource entries
  --mime=<text>         HAR: keep entries whose response MIME type matches this glob (repeatable), e.g.
                        application/json
  --url-pattern=<text>  HAR: keep entries whose URL matches this regular expression
  --host=<text>         HAR: keep entries for this host (repeatable; *.example.com allowed)
  --status=<text>       HAR: keep entries with this response status (repeatable), e.g. 200, 2xx
  --include-static      HAR: keep images, fonts, stylesheets and scripts (skipped by default)
  --dedupe              HAR: merge identical requests; their responses become extra examples
  --flat                HAR: one flat list in capture order instead of folders by page or host
  --no-responses        HAR: do not save the captured responses as examples
  --allow-refs-outside  OpenAPI/Swagger: also read file $refs that resolve outside the spec's directory (off
                        by default)
  --allow-remote-refs   OpenAPI/Swagger: fetch http(s) $ref targets (relative file refs are always read;
                        remote ones are off by default)
  -h, --help            Show this message and exit
```

## `lh export`

```text
Usage: lh export [<options>] <collection>

  Export a collection as Insomnia v4, Postman v2.1, Bruno, cURL commands, HAR 1.2 or an SQL script (its SQL
  requests only)

Options:
  --format=(insomnia|postman|bruno|curl|har|sql)
                     target format
  -o, --out=<path>   output file (a folder for bruno); standard output when omitted
  --folder=<text>    sql: export only the SQL requests of this folder (path inside the collection)
  -e, --env=<text>   HAR: resolve {{variables}} with this environment (otherwise they are left as written)
  --include-secrets  HAR: also write literal secrets (auth credentials, Authorization/Cookie headers, secret
                     variables); left out by default
  -h, --help         Show this message and exit

Arguments:
  <collection>  collection folder
```

## `lh mock`

```text
Usage: lh mock [<options>] <command> [<args>]...

  Run and manage mock servers (*.mock.yaml, saved examples, OpenAPI) and the mock OAuth/OIDC provider

Options:
  -h, --help  Show this message and exit

Commands:
  run       Serve a mock in the foreground until Ctrl+C; every request is logged to stdout
  start     Start a mock in the background (a detached JVM of this application) and register it
  stop      Stop background mocks by name (or --all)
  status    List background mocks
  logs      Show the request log of a background mock
  idp       Serve a mock OAuth 2.0 / OpenID Connect provider (discovery, JWKS, authorize, token, device,
            userinfo, introspection)
  generate  Write a *.mock.yaml built from the saved examples of a collection (or the responses of an
            OpenAPI/Postman/Insomnia document)
```

## `lh mock run`

```text
Usage: lh mock run [<options>] <file>

  Serve a mock in the foreground until Ctrl+C; every request is logged to stdout

Overrides:
  --from-examples       serve the saved examples of a collection folder, or the documented responses of an
                        OpenAPI/Postman/Insomnia file
  -p, --port=<int>      listen port (overrides the file; 0 picks a free one)
  --name=<text>         mock name (overrides the file)
  --tls                 serve HTTPS with a generated self-signed certificate
  --tls-cert=<path>     serve HTTPS with this PEM certificate (chain)
  --tls-key=<path>      unencrypted PKCS#8 private key for --tls-cert
  --export-cert=<path>  write the served certificate (PEM) to this file so clients can trust it

Options:
  --no-watch  do not hot-reload when the file changes
  --daemon    register in ~/.lighthouse/run/mocks.json (used by `mock start`)
  -h, --help  Show this message and exit

Arguments:
  <file>  mock definition (*.mock.yaml); with --from-examples a collection folder or an
          OpenAPI/Postman/Insomnia document
```

## `lh mock start`

```text
Usage: lh mock start [<options>] <file>

  Start a mock in the background (a detached JVM of this application) and register it

Overrides:
  --from-examples       serve the saved examples of a collection folder, or the documented responses of an
                        OpenAPI/Postman/Insomnia file
  -p, --port=<int>      listen port (overrides the file; 0 picks a free one)
  --name=<text>         mock name (overrides the file)
  --tls                 serve HTTPS with a generated self-signed certificate
  --tls-cert=<path>     serve HTTPS with this PEM certificate (chain)
  --tls-key=<path>      unencrypted PKCS#8 private key for --tls-cert
  --export-cert=<path>  write the served certificate (PEM) to this file so clients can trust it

Options:
  -h, --help  Show this message and exit

Arguments:
  <file>  mock definition (*.mock.yaml); with --from-examples a collection folder or an
          OpenAPI/Postman/Insomnia document
```

## `lh mock stop`

```text
Usage: lh mock stop [<options>] [<name>]...

  Stop background mocks by name (or --all)

Options:
  --all       stop every background mock
  -h, --help  Show this message and exit
```

## `lh mock status`

```text
Usage: lh mock status [<options>]

  List background mocks

Options:
  -h, --help  Show this message and exit
```

## `lh mock logs`

```text
Usage: lh mock logs [<options>] <name>

  Show the request log of a background mock

Options:
  -n, --lines=<int>  number of lines
  -f, --follow       keep printing new lines
  -h, --help         Show this message and exit
```

## `lh mock idp`

```text
Usage: lh mock idp [<options>]

  Serve a mock OAuth 2.0 / OpenID Connect provider (discovery, JWKS, authorize, token, device, userinfo,
  introspection)

Options:
  -c, --config=<path>   IdP config (YAML: clients, users, scopes, token lifetimes); defaults when omitted
  -p, --port=<int>      listen port (overrides the config; 0 picks a free one)
  --detach              run in the background; manage with `lh mock status|stop|logs`
  --name=<text>         name in the background registry
  --daemon              register in the background registry (used by --detach)
  --tls                 serve HTTPS with a generated self-signed certificate (issuer and endpoints become
                        https://)
  --tls-cert=<path>     serve HTTPS with this PEM certificate (chain)
  --tls-key=<path>      unencrypted PKCS#8 private key for --tls-cert
  --export-cert=<path>  write the served certificate (PEM) to this file so clients can trust it (lh run
                        --cacert FILE)
  -h, --help            Show this message and exit
```

## `lh mock generate`

```text
Usage: lh mock generate [<options>] <source>

  Write a *.mock.yaml built from the saved examples of a collection (or the responses of an
  OpenAPI/Postman/Insomnia document)

Options:
  -o, --out=<path>  file to write (stdout when omitted)
  -h, --help        Show this message and exit

Arguments:
  <source>  collection folder or importable document
```

## `lh gen`

```text
Usage: lh gen [<options>] <command> [<args>]...

  Generate code: request snippets, the OAuth definition, client and server projects

Options:
  -h, --help  Show this message and exit

Commands:
  targets           List snippet, client, server, idp and infra targets
  snippet           Print one request as code (cURL, Kotlin, Python, ...). Secrets are hidden unless
                    --include-secrets
  oauth-definition  Extract oauth.definition.yaml from the collection's OAuth settings (never contains
                    secrets)
  client            Generate a client project (token acquisition, refresh, a typed function per request) from
                    a collection or oauth.definition.yaml
  server            Generate a resource-server project (JWT validation, scope guards) from a collection or
                    oauth.definition.yaml
  idp               Generate identity-provider configuration (Keycloak realm, client registration) from a
                    collection or oauth.definition.yaml
  infra             Generate infrastructure and test outputs (OpenAPI, load and API tests, CI workflows,
                    Docker Compose, Envoy, nginx) from a collection or oauth.definition.yaml
```

## `lh gen targets`

```text
Usage: lh gen targets [<options>]

  List snippet, client, server, idp and infra targets

Options:
  --generators=<path>  directory with user templates (generators/<kind>/<name>/)
  -h, --help           Show this message and exit
```

## `lh gen snippet`

```text
Usage: lh gen snippet [<options>] <collection>

  Print one request as code (cURL, Kotlin, Python, ...). Secrets are hidden unless --include-secrets

Options:
  --request=<text>     request path or name
  -t, --target=<text>  snippet target (see `lh gen targets`)
  -e, --env=<text>     environment name
  --include-secrets    inline secret values instead of placeholders
  -o, --out=<path>     write to this file instead of stdout
  --generators=<path>  directory with user templates
  -h, --help           Show this message and exit

Arguments:
  <collection>  collection folder
```

## `lh gen oauth-definition`

```text
Usage: lh gen oauth-definition [<options>] <collection>

  Extract oauth.definition.yaml from the collection's OAuth settings (never contains secrets)

Options:
  -e, --env=<text>  environment used to resolve {{variables}}
  --openapi=<path>  OpenAPI document whose security schemes are merged in
  -o, --out=<path>  write to this file instead of stdout
  -h, --help        Show this message and exit

Arguments:
  <collection>  collection folder
```

## `lh gen client`

```text
Usage: lh gen client [<options>] <source>

  Generate a client project (token acquisition, refresh, a typed function per request) from a collection or
  oauth.definition.yaml

Options:
  -t, --target=<text>  target (see `lh gen targets`)
  -o, --out=<path>     output directory
  --option=<text>      target option key=value (repeatable)
  -e, --env=<text>     environment used to resolve {{variables}} (collection source)
  --collection=<path>  collection folder whose requests (parameters, bodies, assertions) feed typed clients,
                       tests and OpenAPI; implied when the source is a collection folder
  --openapi=<path>     OpenAPI document merged into the definition
  --generators=<path>  directory with user templates
  -h, --help           Show this message and exit

Arguments:
  <source>  collection folder or oauth.definition.yaml
```

## `lh gen server`

```text
Usage: lh gen server [<options>] <source>

  Generate a resource-server project (JWT validation, scope guards) from a collection or oauth.definition.yaml

Options:
  -t, --target=<text>  target (see `lh gen targets`)
  -o, --out=<path>     output directory
  --option=<text>      target option key=value (repeatable)
  -e, --env=<text>     environment used to resolve {{variables}} (collection source)
  --collection=<path>  collection folder whose requests (parameters, bodies, assertions) feed typed clients,
                       tests and OpenAPI; implied when the source is a collection folder
  --openapi=<path>     OpenAPI document merged into the definition
  --generators=<path>  directory with user templates
  -h, --help           Show this message and exit

Arguments:
  <source>  collection folder or oauth.definition.yaml
```

## `lh gen idp`

```text
Usage: lh gen idp [<options>] <source>

  Generate identity-provider configuration (Keycloak realm, client registration) from a collection or
  oauth.definition.yaml

Options:
  -t, --target=<text>  target (see `lh gen targets`)
  -o, --out=<path>     output directory
  --option=<text>      target option key=value (repeatable)
  -e, --env=<text>     environment used to resolve {{variables}} (collection source)
  --collection=<path>  collection folder whose requests (parameters, bodies, assertions) feed typed clients,
                       tests and OpenAPI; implied when the source is a collection folder
  --openapi=<path>     OpenAPI document merged into the definition
  --generators=<path>  directory with user templates
  -h, --help           Show this message and exit

Arguments:
  <source>  collection folder or oauth.definition.yaml
```

## `lh gen infra`

```text
Usage: lh gen infra [<options>] <source>

  Generate infrastructure and test outputs (OpenAPI, load and API tests, CI workflows, Docker Compose, Envoy,
  nginx) from a collection or oauth.definition.yaml

Options:
  -t, --target=<text>  target (see `lh gen targets`)
  -o, --out=<path>     output directory
  --option=<text>      target option key=value (repeatable)
  -e, --env=<text>     environment used to resolve {{variables}} (collection source)
  --collection=<path>  collection folder whose requests (parameters, bodies, assertions) feed typed clients,
                       tests and OpenAPI; implied when the source is a collection folder
  --openapi=<path>     OpenAPI document merged into the definition
  --generators=<path>  directory with user templates
  -h, --help           Show this message and exit

Arguments:
  <source>  collection folder or oauth.definition.yaml
```

## `lh tls`

```text
Usage: lh tls [<options>] <command> [<args>]...

  Inspect server certificates and manage the certificates Lighthouse trusts

Options:
  -h, --help  Show this message and exit

Commands:
  inspect  Show the certificate chain a server presents and whether it is trusted
  trust    Trust the certificate a server presents (asks first; --yes skips the question)
  add      Trust a certificate file or a directory of certificates (referenced by path, not copied)
  list     List TLS settings and trusted certificates
  untrust  Stop trusting a certificate (SHA-256 fingerprint or its first 8+ hex digits, or the listed path)
  set      Change certificate handling: --verify off accepts every certificate, --system-store off ignores the
           operating system store
```

## `lh tls inspect`

```text
Usage: lh tls inspect [<options>] <host>

  Show the certificate chain a server presents and whether it is trusted

Options:
  -k, --insecure           do not verify TLS certificates
  --cacert=<path>          extra trusted certificate file or directory (PEM, DER, PKCS#7, PKCS#12, JKS;
                           repeatable)
  --no-system-trust-store  do not use the operating system's certificate store
  --collection=<path>      also apply this collection's TLS settings
  --timeout=<int>          connect and handshake timeout in ms
  --pem                    also print each certificate as PEM
  -h, --help               Show this message and exit

Arguments:
  <host>  HOST, HOST:PORT or a URL (default port 443)
```

## `lh tls trust`

```text
Usage: lh tls trust [<options>] <host>

  Trust the certificate a server presents (asks first; --yes skips the question)

Options:
  -k, --insecure           do not verify TLS certificates
  --cacert=<path>          extra trusted certificate file or directory (PEM, DER, PKCS#7, PKCS#12, JKS;
                           repeatable)
  --no-system-trust-store  do not use the operating system's certificate store
  --collection=<path>      also apply this collection's TLS settings
  --timeout=<int>          connect and handshake timeout in ms
  --to=<text>              where: app (your settings, default), collection:<dir> or folder:<dir>:<folder path>
  -y, --yes                do not ask for confirmation
  --index=<int>            which certificate of the chain: 0 the server's own (default), 1.. its issuers
  -h, --help               Show this message and exit

Arguments:
  <host>  HOST, HOST:PORT or a URL (default port 443)
```

## `lh tls add`

```text
Usage: lh tls add [<options>] <file>

  Trust a certificate file or a directory of certificates (referenced by path, not copied)

Options:
  --to=<text>  where: app (your settings, default), collection:<dir> or folder:<dir>:<folder path>
  -h, --help   Show this message and exit
```

## `lh tls list`

```text
Usage: lh tls list [<options>]

  List TLS settings and trusted certificates

Options:
  --to, --in=<text>  where: app (your settings, default), collection:<dir> or folder:<dir>:<folder path>
                     (repeatable; default: app)
  -h, --help         Show this message and exit
```

## `lh tls untrust`

```text
Usage: lh tls untrust [<options>] <fingerprint>

  Stop trusting a certificate (SHA-256 fingerprint or its first 8+ hex digits, or the listed path)

Options:
  --to, --from=<text>  where: app (your settings, default), collection:<dir> or folder:<dir>:<folder path>
  -h, --help           Show this message and exit
```

## `lh tls set`

```text
Usage: lh tls set [<options>]

  Change certificate handling: --verify off accepts every certificate, --system-store off ignores the
  operating system store

Options:
  --to=<text>            where: app (your settings, default), collection:<dir> or folder:<dir>:<folder path>
  --verify=<text>        on, off or inherit
  --system-store=<text>  on, off or inherit
  -h, --help             Show this message and exit
```

## `lh net`

```text
Usage: lh net [<options>] <command> [<args>]...

  Negotiation sessions over TCP/TLS/UDP: the well-known protocol library.

Options:
  -h, --help  Show this message and exit

Commands:
  protocols  List the bundled well-known protocols (SMTP, IMAP, DNS, PostgreSQL, ...).
  show       Show one protocol: coverage, parameters, exported variables and states.
  new        Create a `session` request from a library protocol.
  record     Record a conversation: relay a local port to a server (plain TCP; TLS is passed through unparsed)
             and write the first connection as a session.
```

## `lh net protocols`

```text
Usage: lh net protocols [<options>]

  List the bundled well-known protocols (SMTP, IMAP, DNS, PostgreSQL, ...).

Options:
  --json      Machine readable output, including every parameter.
  -h, --help  Show this message and exit
```

## `lh net show`

```text
Usage: lh net show [<options>] <protocol>

  Show one protocol: coverage, parameters, exported variables and states.

Options:
  -h, --help  Show this message and exit

Arguments:
  <protocol>  Protocol id from `lh net protocols`.
```

## `lh net new`

```text
Usage: lh net new [<options>] <protocol>

  Create a `session` request from a library protocol.

Options:
  -o, --output=<path>  Request file to write (inside a collection folder). Prints to stdout when omitted.
  --name=<text>        Request name. Default: the protocol name.
  --host=<text>        Server host.
  --inline             Copy the whole definition into the request so states and steps can be edited.
  --force              Overwrite an existing file.
  -h, --help           Show this message and exit

Arguments:
  <protocol>  Protocol id from `lh net protocols`.
```

## `lh net record`

```text
Usage: lh net record [<options>]

  Record a conversation: relay a local port to a server (plain TCP; TLS is passed through unparsed) and write
  the first connection as a session.

Options:
  --listen=<text>          Local address to listen on, host:port (port 0 picks a free one).
  --to=<text>              Server to relay to, host:port.
  -o, --output=<path>      Session request file to write. Prints to stdout when omitted.
  --name=<text>            Request name. Default: Recorded session host:port.
  --max-connections=<int>  Stop after this many connections have closed (only the first is recorded).
  --force                  Overwrite an existing file.
  -h, --help               Show this message and exit
```

## `lh sql`

```text
Usage: lh sql [<options>] <command> [<args>]...

  SQL over JDBC: build a connection URL, test a connection, list databases and drivers (requests run with `lh
  run`).

Options:
  -h, --help  Show this message and exit

Commands:
  dialects  List the known databases with their default port, driver status and URL template.
  url       Print the JDBC URL for a database (non-interactive builder). Credentials do not belong in the URL:
            use the user and password fields.
  test      Connect to a JDBC URL and print the product, driver and latency. The password comes from an
            environment variable or stdin, never from the command line.
  driver    Download, list and remove JDBC drivers that are not bundled (MySQL, MariaDB, Oracle, Db2, ...).
            Drivers go to <config>/drivers (the per-user folder, LH_HOME or ~/.lighthouse); `lh run` and `lh
            sql test` load the ones that are exactly a catalog download. Nothing is downloaded unless you run
            `install`.
```

## `lh sql dialects`

```text
Usage: lh sql dialects [<options>]

  List the known databases with their default port, driver status and URL template.

Options:
  -h, --help  Show this message and exit
```

## `lh sql url`

```text
Usage: lh sql url [<options>] <database>

  Print the JDBC URL for a database (non-interactive builder). Credentials do not belong in the URL: use the
  user and password fields.

Options:
  --form=<text>  URL form of the database, e.g. service or sid (Oracle), mem, file or tcp (H2)
  --host=<text>  host name
  --port=<text>  port (default: the database's own)
  --db=<text>    database, service name, SID, file or in-memory name
  --opt=<text>   URL option name=value (repeatable), e.g. --opt sslmode=require
  -h, --help     Show this message and exit

Arguments:
  <database>  database id from `lh sql dialects` (postgresql, mysql, sqlserver, oracle, sqlite, h2, ...)
```

## `lh sql test`

```text
Usage: lh sql test [<options>] <jdbc-url>

  Connect to a JDBC URL and print the product, driver and latency. The password comes from an environment
  variable or stdin, never from the command line.

Options:
  -u, --user=<text>      user name
  --password-env=<text>  name of the environment variable holding the password
  --password-stdin       read the password from the first line of stdin
  --driver=<path>        JDBC driver JAR (repeatable; also LH_JDBC_DRIVERS)
  --allow-sql-code       allow URL parameters that load or run code (H2 INIT, driver class-name properties,
                         SQLite load_extension); refused by default
  -h, --help             Show this message and exit
```

## `lh sql driver`

```text
Usage: lh sql driver [<options>] <command> [<args>]...

  Download, list and remove JDBC drivers that are not bundled (MySQL, MariaDB, Oracle, Db2, ...). Drivers go
  to <config>/drivers (the per-user folder, LH_HOME or ~/.lighthouse); `lh run` and `lh sql test` load the
  ones that are exactly a catalog download. Nothing is downloaded unless you run `install`.

Options:
  -h, --help  Show this message and exit

Commands:
  list     List the bundled drivers and the catalog of downloadable ones with their installed state.
  install  Download a JDBC driver from Maven Central, verify its SHA-256 and install it. Asks for confirmation
           on a terminal; elsewhere --yes is required.
  remove   Delete a downloaded driver from the drivers folder.
```

## `lh sql driver list`

```text
Usage: lh sql driver list [<options>]

  List the bundled drivers and the catalog of downloadable ones with their installed state.

Options:
  --dir=<path>  drivers folder to inspect (default: <config>/drivers)
  -h, --help    Show this message and exit
```

## `lh sql driver install`

```text
Usage: lh sql driver install [<options>] <database>

  Download a JDBC driver from Maven Central, verify its SHA-256 and install it. Asks for confirmation on a
  terminal; elsewhere --yes is required.

Options:
  --dir=<path>  install into this folder instead of <config>/drivers (then pass the JAR with --driver)
  -y, --yes     do not ask for confirmation
  -h, --help    Show this message and exit

Arguments:
  <database>  database id or alias from `lh sql driver list` (mysql, mariadb, oracle, db2, ...)
```

## `lh sql driver remove`

```text
Usage: lh sql driver remove [<options>] <database>

  Delete a downloaded driver from the drivers folder.

Options:
  --dir=<path>  drivers folder (default: <config>/drivers)
  -h, --help    Show this message and exit

Arguments:
  <database>  database id or alias
```

## `lh proxy`

```text
Usage: lh proxy [<options>] <command> [<args>]...

  Proxy diagnostics. Proxy settings come from the proxy options, LH_PROXY* variables and the system
  (HTTPS_PROXY/HTTP_PROXY/ALL_PROXY/NO_PROXY); see docs/proxy.md

Options:
  -h, --help  Show this message and exit

Commands:
  test    Show which proxy would be used for a URL and try to connect through it (TCP, plus a TLS handshake
          for https). Exit 0 when the connection works.
  detect  Show the proxy auto-config (PAC) address the operating system's proxy settings name, and where it
          was read from. System mode uses it. Exit 0 whatever the answer.
```

## `lh proxy test`

```text
Usage: lh proxy test [<options>] <url>

  Show which proxy would be used for a URL and try to connect through it (TCP, plus a TLS handshake for
  https). Exit 0 when the connection works.

Proxy options:
  --proxy=<text>           proxy server URL: http://, socks5:// (local DNS), socks5h:// (proxy resolves
                           names), socks4:// or socks4a://, optionally user:pass@host:port. A password in the
                           URL is visible to other users in the process list: prefer --proxy-user-env or
                           LH_PROXY_USER/LH_PROXY_PASSWORD (also LH_PROXY)
  --no-proxy=<text>        comma separated hosts that bypass the proxy: example.com, .example.com,
                           *.example.com, 10.0.0.0/8, <local>, localhost, host:port, * (also LH_NO_PROXY; in
                           system mode NO_PROXY)
  --proxy-pac=<text>       proxy auto-config script: http(s) URL (fetched without a proxy) or a local file
                           (also LH_PROXY_PAC)
  --proxy-mode=<text>      none, system, manual or pac. Default: manual with --proxy, pac with --proxy-pac,
                           else system = HTTPS_PROXY/HTTP_PROXY/ALL_PROXY/NO_PROXY and the OS settings (also
                           LH_PROXY_MODE)
  --proxy-user-env=<name>  name of an environment variable holding user:password for the proxy (more private
                           than a password in the URL)

Options:
  --timeout=<int>  milliseconds
  -h, --help       Show this message and exit

Arguments:
  <url>  e.g. https://api.example.com
```

## `lh proxy detect`

```text
Usage: lh proxy detect [<options>]

  Show the proxy auto-config (PAC) address the operating system's proxy settings name, and where it was read
  from. System mode uses it. Exit 0 whatever the answer.

Options:
  -h, --help  Show this message and exit
```
