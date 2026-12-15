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
