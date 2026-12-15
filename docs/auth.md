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
`MD5`, `MD5-sess`, `SHA-256`, `SHA-256-sess`, qop `auth` and `auth-int` (SHA-256 is preferred when the server offers both).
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
```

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

Import works from all three tools and curl; export exists for Postman, Bruno and curl. Anything a format cannot hold is
reported as a diagnostic: OAuth 1.0 and Hawk exported to Bruno become `inherit`; a presigned-URL placement exported to Bruno
or curl becomes header signing; Postman's OAuth 1.0 "add to body/URL" is imported as query placement; AWS profiles (Bruno)
are not read. Postman `edgegrid` and `asap`, Insomnia `asap`/`netrc` and Bruno `wsse` are not supported and import as
`inherit` with a warning.

Code snippets: curl uses its native options for Digest, NTLM and AWS Signature. For every other target, and for OAuth 1.0 and
Hawk in curl, the snippet starts with a comment naming the scheme, because the signature has to be computed per request.
