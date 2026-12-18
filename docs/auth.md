# Authentication

Auth is configured on a request, on a folder or on the collection. A request with `auth: {type: inherit}` (the default) uses
the nearest folder that sets one, then the collection. Every value may contain `{{variables}}`, including secrets from the
environment, `LH_SECRET_*` and KeePass (`{{kp:Entry/password}}`).

`lh run`, the desktop **Send** and the desktop request preview compute authentication with the same code, so the preview shows
the headers and URL that a send produces. Two things cannot be previewed because they depend on the server: OAuth 2.0 tokens
(fetched when the request is sent) and the answers to Digest and NTLM challenges.

Secret fields (marked *secret* below) are masked in run logs and error messages once resolved (values coming from secret variables are also masked in stream frames). Keep them in secret
variables rather than typing them into the collection, which is a plain file meant for Git.

| `type` | Scheme | Needs the server first |
|---|---|---|
| `none` / `inherit` | no auth / use the parent's | |
| `basic` | HTTP Basic (RFC 7617) | |
| `bearer` | `Authorization: Bearer <token>` | |
| `apikey` | a header, query parameter or cookie | |
| `oauth2` | OAuth 2.0 / OpenID Connect | token endpoint |
| `digest` | HTTP Digest (RFC 7616) | 401 challenge |
| `awsv4` | AWS Signature Version 4 | |
| `oauth1` | OAuth 1.0a (RFC 5849) | |
| `ntlm` | NTLMv2 | 401 handshake |
| `hawk` | Hawk | |
| `edgegrid` | Akamai EdgeGrid (EG1-HMAC-SHA256) | |
| `asap` | Atlassian ASAP (JWT bearer, RS256/ES256/PS256) | |

## Basic, bearer, API key

```yaml
auth:
  type: basic
  username: ada
  password: '{{password}}'        # secret
```

```yaml
auth:
  type: bearer
  token: '{{token}}'              # secret
```

```yaml
auth:
  type: apikey
  name: X-Api-Key
  value: '{{apiKey}}'             # secret
  location: header                # header (default) | query | cookie
```

## Digest

```yaml
auth:
  type: digest
  username: ada
  password: '{{password}}'        # secret
```

The request is first sent without credentials; the server's `401` challenge is answered once, automatically. Supported:
`MD5`, `MD5-sess`, `SHA-256`, `SHA-256-sess`, `SHA-512-256`, `SHA-512-256-sess` (the RFC 7616 section 3.9.2 example, username hash included, is reproduced by a test), `userhash=true`, qop `auth` and `auth-int` (SHA-256 is preferred, then SHA-512-256, then MD5, when the server offers several).
The nonce is remembered per host for the rest of the run, so later requests authenticate on the first try with an increasing
nonce count; a stale nonce is renewed once. Wrong credentials give you the server's `401` as the response.

A request with a body is transmitted twice when it has to be challenged first. Realm, nonce and opaque are taken from the
server and are not configured.

## AWS Signature v4

```yaml
auth:
  type: awsv4
  accessKey: '{{awsAccessKey}}'
  secretKey: '{{awsSecretKey}}'   # secret
  sessionToken: '{{awsSession}}'  # secret; only for temporary credentials
  region: eu-west-1               # default us-east-1
  service: s3                     # guessed from *.amazonaws.com hosts when empty
  placement: header               # header (default) | query (presigned URL)
  expiresSeconds: 900             # lifetime of a presigned URL
  unsignedPayload: false          # true: sign UNSIGNED-PAYLOAD instead of the body hash
  signAllHeaders: false           # true: sign every request header (except Authorization and hop-by-hop ones)
  algorithm: AWS4-HMAC-SHA256     # or AWS4-ECDSA-P256-SHA256 (SigV4A)
  regionSet: us-east-1,eu-west-1  # SigV4A only; * for all regions; defaults to `region`
```

**SigV4A** (`AWS4-ECDSA-P256-SHA256`, for multi-region access points and similar) derives an ECDSA P-256 key from the secret key
as the AWS specification describes (NIST SP 800-108 counter-mode HMAC-SHA256), signs with ECDSA and sends the DER signature as
hex. The credential scope has no region; `X-Amz-Region-Set` is sent (header placement) or added as a query parameter
(presign) and is signed. Verification status: the key derivation reproduces the published public key of the AWS SDK for Go v2
test (`AKISORANDOMAASORANDOM`); signatures are checked by ECDSA verification against that public key over an independently
rebuilt string to sign. A full request has **not** been compared with an AWS-issued test vector (none was reachable offline),
so test it against your service before relying on it. S3 chunked uploads (`STREAMING-AWS4-HMAC-SHA256-PAYLOAD`) are not supported.

Header placement adds `X-Amz-Date`, `Authorization` and, when set, `X-Amz-Security-Token`; for S3 also
`X-Amz-Content-Sha256`. `host`, `content-type`, `content-md5` and every `x-amz-*` header are signed. Query placement puts the
`X-Amz-*` parameters in the URL and signs `host` only.

The payload hash covers the exact bytes that are sent (a form body is sent as the urlencoded text that was signed). Bodies
that cannot be hashed up front (multipart, files over 64 MiB) are signed as `UNSIGNED-PAYLOAD` and a note is logged; services
other than S3 usually reject that.

## OAuth 1.0a

```yaml
auth:
  type: oauth1
  consumerKey: '{{consumerKey}}'
  consumerSecret: '{{consumerSecret}}'   # secret
  token: '{{token}}'
  tokenSecret: '{{tokenSecret}}'         # secret
  signatureMethod: HMAC-SHA1             # HMAC-SHA1 | HMAC-SHA256 | RSA-SHA1 | PLAINTEXT
  placement: header                      # header (default) | query | body
  # optional
  privateKey: '{{rsaKey}}'               # secret; RSA-SHA1: PKCS#8 PEM (-----BEGIN PRIVATE KEY-----)
  realm: ''
  callback: ''
  verifier: ''
  timestamp: ''                          # generated when empty
  nonce: ''                              # generated when empty
  version: '1.0'
  includeBodyHash: false                 # oauth_body_hash for non-form bodies
```

`body` placement needs a form-urlencoded body. Form fields and query parameters are part of the signature, as the RFC
requires. A PKCS#1 key (`BEGIN RSA PRIVATE KEY`) must be converted first:
`openssl pkcs8 -topk8 -nocrypt -in key.pem`.

### Three-legged flow

Fill in the three endpoints and leave `token` empty to let Lighthouse obtain the access token:

```yaml
  requestTokenUrl: https://api.example.com/oauth/request_token
  authorizeUrl: https://api.example.com/oauth/authorize
  accessTokenUrl: https://api.example.com/oauth/access_token
  callback: http://127.0.0.1:8123/cb      # or "oob" for out-of-band
```

Lighthouse signs a request to `requestTokenUrl` (with `oauth_callback`), opens `authorizeUrl?oauth_token=...` in the system
browser (`java.awt.Desktop`, falling back to the operating system's URL handler), receives the redirect on a 127.0.0.1 loopback
listener (non-loopback callbacks are refused), and exchanges the verifier at `accessTokenUrl`. With `callback: oob` (or
`--oauth-callback-url` on the command line) you paste the verifier or the redirected URL instead. The token and its secret are
stored like OAuth 2.0 tokens (per collection and environment, encrypted at rest) and reused until you press **Get access token**
again in the OAuth 1.0 form (desktop). In `lh run` the flow runs once when no token is stored; in a headless run the authorization
step needs `--open-browser` or `--oauth-callback-url`.

## Akamai EdgeGrid

```yaml
auth:
  type: edgegrid
  clientToken: '{{clientToken}}'
  clientSecret: '{{clientSecret}}'   # secret
  accessToken: '{{accessToken}}'     # secret
  headersToSign: ''                  # comma separated header names, usually empty
  maxBody: 131072                    # POST body bytes included in the hash
  timestamp: ''                      # fixed value for tests; generated when empty
  nonce: ''
```

`Authorization: EG1-HMAC-SHA256 client_token=...;access_token=...;timestamp=...;nonce=...;signature=...` is computed per
request. Verified against the published vectors of the `AkamaiOPEN-edgegrid-python` test suite (GET, query, POST within and
beyond `maxBody`, empty POST, signed headers).

## Atlassian ASAP

```yaml
auth:
  type: asap
  issuer: my-service
  audience: target-service
  keyId: my-service/key-1
  privateKey: '{{asapKey}}'          # secret, PKCS#8 PEM
  algorithm: RS256                   # RS256 | ES256 | PS256 (and the 384/512 variants)
  subject: ''                        # defaults to the issuer
  lifetimeSeconds: 3600
```

A JWT with `iss`, `aud`, `sub`, `iat`, `exp`, `jti` and the `kid` header is signed per request and sent as
`Authorization: Bearer <jwt>`.

## NTLM

```yaml
auth:
  type: ntlm
  username: ada                   # or CORP\ada
  password: '{{password}}'        # secret
  domain: CORP
  workstation: ''
```

NTLMv2, implemented in the JVM (no native helpers). The negotiate, challenge and authenticate messages are exchanged on one
kept-alive connection when the request is sent; NTLM authenticates the connection, so a server or proxy that closes it
between the two legs cannot be used. NTLMv1, Kerberos/Negotiate and message signing are not supported.

**Kerberos / Negotiate (SPNEGO) is not implemented** and will not be: it needs the platform's ticket cache or native GSS
libraries. Use NTLM, Basic over TLS, or a token scheme instead.

NTLM also answers `407 Proxy Authentication Required` from an HTTP proxy (the proxy's credentials from the proxy settings,
used when the proxy offers `NTLM`; Basic otherwise). The three messages travel over the connection OkHttp reuses for the
retry; the handshake is not pinned to a connection by Lighthouse, so a proxy that closes the connection between the legs
fails. Tested against an in-process raw-socket proxy.

## Hawk

```yaml
auth:
  type: hawk
  id: dh37fgj492je
  key: '{{hawkKey}}'              # secret
  algorithm: sha256               # sha256 (default) | sha1
  includePayloadHash: false
  # optional
  ext: ''
  app: ''
  dlg: ''
  nonce: ''                       # generated when empty
  timestamp: ''                   # generated when empty
```

The `Server-Authorization` response header is not validated.

## OAuth 2.0 and OpenID Connect

Use `oauth2` when the API sits behind an identity provider (Keycloak, Entra ID, Okta, Auth0, Google, ...). Lighthouse gets an access
token from the provider, keeps it, refreshes it, and sends it with the request (`Authorization: Bearer <token>`).

![The OAuth 2.0 panel after a browser login](../modules/app-desktop/docs/oauth-panel.png)

### Which grant

| You want to... | Grant (`grant_type`) |
|---|---|
| call the API **as a person** who logs in (including password managers, SSO and two-factor) | `authorization_code` (panel: "Authorization code (+PKCE)") |
| call the API **as a service**, no person involved | `client_credentials` |
| log in on a machine without a usable browser, or from a terminal | `device_code` (you open a web address on any other device) |
| reuse a refresh token you already have | `refresh_token` |
| use a provider that offers nothing else and has no 2FA | `password` (deprecated) |
| exchange a JWT you sign yourself (RFC 7523) | `jwt_bearer` |

If in doubt, take `authorization_code` for a person and `client_credentials` for a service. The implicit grant is not supported
(`grant_type: implicit` is rejected); token exchange (RFC 8693) is not selectable from the app or a collection.

### Browser login step by step (authorization code with PKCE)

**At the identity provider**, register the app once:

1. Create a client (a "native" / "desktop" / "public" application, or a "web" application with a secret if the provider insists).
   A public client has no secret and relies on PKCE; a confidential client has a `client_secret`.
2. Add the **redirect URL exactly as Lighthouse shows it** under *Register this URL* (see below), for example
   `http://127.0.0.1:8765/callback`.
3. Allow the scopes you will ask for (for OpenID Connect `openid`, usually also `profile email`, and `offline_access` if you want a
   refresh token).

**In Lighthouse** (request > *Auth* > Type *OAuth 2.0*; the same form exists for a folder or the whole collection):

1. *Grant type*: Authorization code (+PKCE). A line under it says what the grant does.
2. *Issuer*: the provider's issuer URL, for example `https://id.example.com/realms/main`. Press **Discover** to fetch the endpoints
   (blank *Authorization URL* and *Token URL* are filled; anything you typed stays). Without an issuer, type both URLs.
3. *Client ID*, and *Client secret* for a confidential client. *Scope*: `openid profile email offline_access`.
4. *Redirect URI*: leave it empty for a free port at each login, or press **Use a fixed port** to write
   `http://127.0.0.1:8765/callback`. **Register this URL** shows what the provider must have; **Copy** puts it on the clipboard.
   Most providers (Entra ID, Okta, Auth0, Keycloak, Google) accept only a redirect URL that is registered exactly, so use a fixed
   port for them. Some accept any port for a loopback address (RFC 8252); with those an empty field works.
5. Press **Get token**. The system browser opens at the provider. Log in there, **including any second factor**: the provider does
   that, Lighthouse has no setting for it and never sees your password or code. The provider sends the browser back to the redirect
   URL; the browser then shows "Sign-in finished. You can close this window and return to Lighthouse." and the panel shows the result.

What the panel shows after a login: token type, when it expires, the granted scopes, whether there is a refresh token, who signed
in (from the ID token), and what was verified (below). *Access token*, *ID token*, *Refresh token* and *Flow trace* tabs show the
decoded tokens and every HTTP call of the login with secrets masked.

How it works, exactly:

- The app listens on `127.0.0.1` (this machine only) at the redirect URL's port and path (default path `/callback`), and only
  while a login waits. The URL sent to the provider is `http://127.0.0.1:<port>/callback`, with a free port when none is set.
- PKCE with `S256` is on by default (`pkce: plain` or `pkce: false` to change). A random `state` is checked on the way back (a
  mismatch fails the login). With the `openid` scope a random `nonce` is sent and checked too.
- If the provider redirects with `error=...` (for example the user pressed Deny), the login fails and the panel shows the provider's
  error and description; the browser tab says "Sign-in failed: <error>".
- If nothing comes back within 5 minutes the login fails with a timeout. Closing the browser tab does not cancel the wait; press
  **Cancel** or wait for the timeout. The prompt area shows the authorization URL, so you can open it yourself if no browser started.
- A visit to the redirect address without a result (a prefetch, a bookmark) is ignored and does not end the wait.
- `localhost` works in *Redirect URI*: `http://localhost:8765/callback` is sent to the provider as typed. The app still listens on
  IPv4 `127.0.0.1`, so a browser that resolves `localhost` to `::1` only will not connect; use `127.0.0.1` or the paste-back below.

**Paste-back.** A redirect URL that is not on this machine (`https://app.example.com/cb`, or a custom scheme) cannot be listened on.
Set it in *Redirect URI*, press **Get token**, log in, and when the browser ends on that address (it may show an error page; that
does not matter) copy the full address from the address bar into the *Paste the redirected URL* field that appears while the login
waits, and press *Use this URL*. The paste field also works for a loopback redirect when the browser cannot reach the listener.
On the command line the same is `--oauth-callback-url -` (below).

### OpenID Connect: issuer, discovery, ID token, JWKS

- **Discovery.** Lighthouse fetches `<issuer>/.well-known/openid-configuration`; if that fails it tries the OAuth 2.0 metadata
  address `<origin>/.well-known/oauth-authorization-server<path>` (RFC 8414). It takes the authorization, token and device
  authorization endpoints and the `jwks_uri` from it, and refuses a document whose `issuer` differs from the one you typed. The
  desktop **Discover** button always fetches fresh and lists what was found and the scopes the provider offers.
  At run time the document is read when *Token URL* (or, for the code grant, *Authorization URL*) is missing, and for the check below.
- **ID token check.** At an `authorization_code` login with the `openid` scope and an *Issuer*, the ID token is validated before the
  login counts as successful: the signature against the provider's JWKS (`RS256/384/512`, `PS256/384/512`, `ES256/384/512`; the key
  is chosen by the token's `kid`, and without a `kid` every signing key is tried), `iss` equal to the discovered issuer, `aud`
  containing your client ID (and `azp` equal to it when `aud` has several values), `exp` and `nbf` (60 seconds of clock skew),
  `iat` and `sub` present, `nonce` equal to the one sent, and `at_hash` / `c_hash` when the token has them. All problems are
  reported together and the login fails with `invalid_id_token`. `none` and `HS*` (symmetric) tokens are refused. The device grant
  does not validate an ID token at login (the panel still checks it when it shows it).
  The JWKS is cached for an hour and fetched again (at most every 10 seconds) when a token names an unknown `kid`, so key rotation
  is followed.
- **Not checked:** `acr` and `auth_time` (the `max_age` check exists in the library but is not wired to a setting), encrypted ID
  tokens, and the audience and expiry of the **access token**: a JWT access token is only decoded and its signature is checked
  against the JWKS for display; whether it is acceptable is for the API to decide. Without an *Issuer* nothing is verified and the
  panel says so. For a provider whose ID tokens cannot be validated this way, set `validate_id_token: false`.
- **What the panel shows.** On the *ID token* and *Access token* tabs and in the summary: the signature result with the algorithm
  and key id, the issuer, audience and expiry result, or the failure spelled out ("Signature NOT verified: no matching signing key
  for kid=...", "FAILED: aud does not contain client_id."). The check is repeated whenever a stored token is shown (the nonce is
  only checked at login).
- **Userinfo and logout.** The code base has a userinfo call and an end-session URL builder, but neither is available from the app
  or the command line. To call the userinfo endpoint, make it a normal request: it takes the same OAuth token.
- **Extra login parameters.** `extra_authorize_params` (the *Extra login parameters* field, `k=v&k2=v2`) is appended to the
  authorization URL: `prompt=login`, `login_hint=alice@example.com`, `acr_values=...`, `max_age=0`, `audience=...`. The same
  for the token call: `extra_token_params`. `audience` and `resource` have their own fields.

### Two-factor authentication

It happens in the browser at the provider, between "log in" and the redirect. Nothing is configured in Lighthouse and nothing
changes in the flow: the app receives the code after the provider is satisfied. To make the provider ask again, add
`prompt=login` (or `max_age=0`) to the extra login parameters; to ask for a stronger method, `acr_values=...` with the
provider's value. This works the same for the device grant. The `client_credentials` and `password` grants have no browser, so a
second factor cannot be answered there: use the authorization code or device grant for accounts with 2FA.

### Device authorization

Choose *Device code*, set the *Issuer* (or *Device authorization URL* and *Token URL*), *Client ID* and *Scope*, and press **Get
token**. The panel shows "To sign in, open <address> and enter code <CODE>"; do that on any device (the provider asks for the second
factor there). Lighthouse polls the token endpoint at the interval the provider gave (and slows down when told to) until the code is
approved, denied or expired.

### Client credentials

No person and no browser: set *Token URL* (or *Issuer*), *Client ID*, *Client secret*, *Scope* and, if the provider needs it,
*Audience*. The token is requested when the first request needs one. How the client proves itself (secret in a header, in the form,
or a signed assertion) is chosen in *Client authentication*; see the next section.

### Refresh, lifetime, storage

- A token is reused until 60 seconds before it expires. Then, when the provider gave a refresh token (`offline_access` at most
  providers), the next request refreshes it first and stores the new tokens; a new refresh token from the provider replaces the old
  one. **Refresh** in the panel does that on demand. If there is no refresh token, or the provider answers `invalid_grant` or
  `invalid_token`, the stored token is discarded and a full login runs again: for a browser grant the browser opens on the next send.
- **Clear** removes the stored token; **New token** discards it and logs in again. Changing the token URL, client ID, scope or
  grant gives a different token (the cache key is the collection plus a fingerprint of those, or `id`; add `user: alice` to keep
  several logins side by side).
- Desktop: tokens are kept in `~/.lighthouse/tokens.enc` (AES-256-GCM). The key is in `~/.lighthouse/master.key` in the same
  folder, so the protection is the file permissions of that folder, not a password. Tokens are per collection folder; inherited
  settings (folder or collection auth) share the token of the configuration. The summary line and the tabs show type and expiry.
- Command line: tokens live in memory for one run, unless `LH_MASTER_KEY` is set; then `<collection>/.lighthouse/tokens.enc` (kept
  out of Git by the collection's `.gitignore`) keeps them between runs. The desktop and the command line do not share tokens.
- Tokens, codes and client secrets are masked in logs, the flow trace and error messages.
- The token is sent as `Authorization: Bearer <token>`. `token_header_prefix` changes the word; a `token_type` other than `Bearer`
  from the provider is used as the word instead. `token_placement: query` sends it as `?access_token=` (`token_query_param` renames it).

### The same in collection YAML

All values may contain `{{variables}}`; keep secrets in secret variables or `{{kp:...}}`. Set `auth` on a request, folder or
collection. Keys are listed on `lh.runner.OAuthConfigMapper`.

Browser login with discovery (public client):

```yaml
auth:
  type: oauth2
  config:
    grant_type: authorization_code
    issuer: https://id.example.com/realms/main
    client_id: my-client
    scope: openid profile email offline_access
    redirect_uri: http://127.0.0.1:8765/callback     # the URL registered at the provider; empty = a free port
    extra_authorize_params: prompt=login             # optional
```

Browser login without discovery, confidential client, custom endpoints:

```yaml
auth:
  type: oauth2
  config:
    grant_type: authorization_code
    authorization_url: https://id.example.com/oauth/authorize
    access_token_url: https://id.example.com/oauth/token
    client_id: my-client
    client_secret: '{{clientSecret}}'                # secret
    scope: read write
    audience: https://api.example.com
    redirect_uri: http://localhost:8765/callback
    pkce: S256                                       # S256 (default), plain or false
```

Service to service:

```yaml
auth:
  type: oauth2
  config:
    grant_type: client_credentials
    access_token_url: https://id.example.com/oauth/token
    client_id: my-service
    client_secret: '{{serviceSecret}}'               # secret
    scope: orders.read
```

Device authorization:

```yaml
auth:
  type: oauth2
  config:
    grant_type: device_code
    issuer: https://id.example.com/realms/main
    client_id: my-tv
    scope: openid profile
```

A refresh token you already have:

```yaml
auth:
  type: oauth2
  config:
    grant_type: refresh_token
    access_token_url: https://id.example.com/oauth/token
    client_id: my-client
    refresh_token: '{{refreshToken}}'                # secret
```

JWT bearer assertion (RFC 7523):

```yaml
auth:
  type: oauth2
  config:
    grant_type: jwt_bearer
    access_token_url: https://id.example.com/oauth/token
    client_id: my-service
    assertion: '{{signedJwt}}'                       # secret
```

Password grant (deprecated; `username` and `password` are sent to the token endpoint):

```yaml
auth:
  type: oauth2
  config:
    grant_type: password
    access_token_url: https://id.example.com/oauth/token
    client_id: my-client
    username: ada
    password: '{{password}}'                         # secret
```

### From the command line and CI

`lh run` uses the same configuration and prints what the person must do to stderr.

| Situation | What to do |
|---|---|
| service account | `client_credentials`: nothing else, it runs unattended |
| device grant | the run prints "To sign in, open ... and enter code ...", a person approves, the run continues |
| a login on your own machine | `lh run my-collection --open-browser` opens the system browser and listens on the loopback address as in the desktop |
| a machine without a browser | `lh run my-collection --oauth-callback-url -`: the run prints the authorization URL; open it anywhere, log in, then paste the address the browser ends up at (the redirected URL) and press Enter. Needed for a non-loopback `redirect_uri`, too |
| unattended, a person logged in once | set `LH_MASTER_KEY` so the tokens are stored in `<collection>/.lighthouse/tokens.enc`; later runs reuse and refresh them |
| unattended, you hold a refresh token | `grant_type: refresh_token` with `refresh_token: '{{refreshToken}}'` (from `LH_SECRET_refreshToken` or a secrets file) |
| a token obtained elsewhere | `auth: {type: bearer, token: '{{token}}'}` |

Without `--open-browser` or `--oauth-callback-url`, a request that needs a browser login and has no stored token fails with a message
saying so. A `--oauth-callback-url` with a fixed URL cannot complete an OAuth 2.0 browser login, because the `state` and the PKCE
verifier are random per run; use `-`.

### Trying it locally with `lh mock idp`

`lh mock idp` is a small identity provider for tests (discovery, JWKS, authorize with a login page, token, device authorization,
userinfo, introspection, end-session). Everything stays on 127.0.0.1.

```yaml
# idp.yaml
clients:
  - id: my-client                        # public client
    redirectUris: [ "http://127.0.0.1:8765/callback" ]
    requirePkce: true
  - id: my-service
    secret: my-secret
    grantTypes: [client_credentials]
users:
  - username: alice
    password: wonderland
    claims: { name: Alice Example, email: alice@example.test }
```

```
lh mock idp --config idp.yaml --port 9100
```

It prints every endpoint. In a request use `issuer: http://127.0.0.1:9100`, client `my-client`, scope `openid profile email` and the
redirect URI above; **Get token** opens the mock's sign-in page (user `alice`, password `wonderland`). The desktop app can start the
same provider from *Mocks > Mock IdP*. For unattended runs add `autoApprove: true` (no login page), or let `lh run` start it:

```
lh run my-collection --with-idp idp.yaml     # {{idp.issuer}}, {{idp.token_url}}, ... in the collection
```

With `--with-idp` the "browser" is built in, so authorization code logins finish by themselves. The mock has a username and
password page and an approve/deny choice; it has **no second factor and no consent screen**, so those cannot be tried with it. It
accepts `prompt`, `login_hint` and `max_age`.

### Limits

- The browser is always the system browser; there is no embedded login window. Closing it does not cancel the wait.
- No implicit grant, no token exchange or DPoP/PAR from the app or collections, no SAML.
- The redirect listener serves plain `http` on loopback. A provider that insists on an `https` redirect URL needs the paste-back.
- Userinfo and logout are not available from the app or CLI; signed or encrypted userinfo and encrypted ID tokens are not supported.
- ID tokens signed with a shared secret (`HS256`) are refused unless `validate_id_token: false`; `acr`/`auth_time` are not enforced.
- The desktop and the command line keep separate token stores; a login made in one is not seen by the other.

## OAuth 2.0 client authentication

`oauth2` takes a `config` map (see the key table on `lh.runner.OAuthConfigMapper`). How the client authenticates at the token
endpoint is chosen with `client_auth_method`:

| value | what is sent |
|---|---|
| `client_secret_basic` (default with a secret) | `Authorization: Basic` |
| `client_secret_post` | `client_id` + `client_secret` in the form |
| `client_secret_jwt` | a JWT assertion signed with HS256 from `client_secret` |
| `private_key_jwt` | a JWT assertion signed with your private key |
| `none` (default without a secret) | `client_id` only |

```yaml
auth:
  type: oauth2
  config:
    grant_type: client_credentials
    access_token_url: https://id.example.com/oauth/token
    client_id: billing-service
    client_auth_method: private_key_jwt
    private_key: '{{clientKey}}'        # secret; PKCS#8 PEM (RSA or EC) or a private JWK
    client_assertion_kid: key-2026      # optional; a JWK's own kid is used when present
    client_assertion_alg: RS256         # optional; default RS256 for RSA, ES256/384/512 for EC
    client_assertion_audience: ''       # optional; default: the token endpoint URL
    scope: invoices.read
```

The assertion carries `iss` = `sub` = the client id, a random `jti` and a five-minute lifetime. Try it without an external
provider: `lh mock idp` accepts both JWT methods (register the client's `publicJwk`, or its `secret` for `client_secret_jwt`).

## Other protocols

Auth is applied wherever a request carries headers: HTTP, GraphQL, SSE, SOAP, the WebSocket handshake and gRPC metadata.

- gRPC: header schemes (Basic, Bearer, API key in a header, OAuth 2.0) become metadata. Signature schemes see a synthetic URL
  and are not meaningful there.
- Digest and NTLM answer a challenge on HTTP requests only. On other protocols a warning is logged; Digest still
  authenticates when the run already holds a nonce for that host.
- Raw TCP/UDP and scripted sessions have no auth step.

## Import, export and snippets

| Scheme | Postman | Insomnia | Bruno | curl |
|---|---|---|---|---|
| Digest | `digest` | `digest` | `auth:digest` | `--digest -u` |
| AWS Signature | `awsv4` | `iam` | `auth:awsv4` | `--aws-sigv4 -u` |
| OAuth 1.0 | `oauth1` | `oauth1` | not available | not expressible |
| NTLM | `ntlm` | `ntlm` | `auth:ntlm` | `--ntlm -u` |
| Hawk | `hawk` | `hawk` | not available | not expressible |
| Akamai EdgeGrid | `edgegrid` | not available | not available | not expressible |
| Atlassian ASAP | `asap` | `asap` (import) / `asap` | not available | not expressible |

Import works from all three tools and curl; export exists for Postman, Bruno, Insomnia (v4) and curl (`lh export`). Anything a format cannot hold is
reported as a diagnostic: OAuth 1.0 and Hawk exported to Bruno become `inherit`; a presigned-URL placement exported to Bruno
or curl becomes header signing; Postman's OAuth 1.0 "add to body/URL" is imported as query placement; AWS profiles (Bruno)
are not read. Postman `edgegrid`/`asap` and Insomnia `asap` are imported; Insomnia `netrc` and Bruno `wsse` are not supported and import as
`inherit` with a warning. EdgeGrid and SigV4A have no Insomnia equivalent (exported without auth / as SigV4, with a warning).

Code snippets: curl uses its native options for Digest, NTLM and AWS Signature. Other targets get working code only where a
well-known library does the signing (Python requests: `HTTPDigestAuth`, `requests-ntlm`, `requests-aws4auth`, `requests-oauthlib`,
`mohawk`; httpx and resty: Digest; Guzzle: Digest and NTLM; libcurl: `CURLAUTH_DIGEST`, `CURLAUTH_NTLM`, `CURLOPT_AWS_SIGV4`; Apache
HttpClient 5: Digest). Everywhere else, and for schemes without such a library (EdgeGrid, ASAP, SigV4A, presigned URLs, unsigned
payload, RSA/PLAINTEXT OAuth 1.0), the snippet starts with a comment naming the scheme; no signature code is generated by hand.
