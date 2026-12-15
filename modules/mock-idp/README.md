# mock-idp

A mock OAuth 2.0 / OpenID Connect identity provider for testing clients (FR-MOCK-IDP, FR-OAUTH-12). In-memory, loopback-bound, no external dependencies beyond `core-auth` (Nimbus JOSE) and `mock-engine`'s HTTP server seam.

```kotlin
val idp = MockIdp.start(IdpConfig.load(Path.of("idp.yaml")))   // or IdpConfig(clients = …, users = …)
val cfg = idp.oauthConfig("web", scopes = listOf("openid", "profile"))   // core-auth OAuthConfig pointing at it
idp.close()
```

`idp.endpoints` has the absolute URLs; discovery is at `<issuer>/.well-known/openid-configuration` (and the RFC 8414 path).

## Endpoints and grants

| Path | What |
|---|---|
| `/authorize` | code flow; login page or `autoApprove`; PKCE `S256`/`plain`; `state`/`nonce`/`prompt`/`login_hint`/`max_age`; `iss` in the response (RFC 9207) |
| `/token` | `authorization_code`, `client_credentials`, `password`, `refresh_token` (optional rotation + reuse detection), `device_code`, `jwt-bearer` (RFC 7523), `token-exchange` (RFC 8693) |
| `/device_authorization`, `/device` | RFC 8628 (`authorization_pending`, `slow_down`, `expired_token`, verification page) |
| `/userinfo`, `/introspect`, `/revoke`, `/logout`, `/jwks` | OIDC Core §5.3, RFC 7662, RFC 7009, RP-initiated logout |

Client authentication is strict: the client's registered `authMethod` (`client_secret_basic` default with a secret, `client_secret_post`, `private_key_jwt`, `client_secret_jwt`, `none`) is the only one accepted.

## Config (YAML)

```yaml
issuer: http://127.0.0.1:9100/realms/dev   # optional; a path puts every endpoint under it
port: 9100
signing: { alg: RS256 }                    # RS256 | ES256 | HS256; privateJwk / privateJwkFile / hmacSecret to pin keys
accessTokenFormat: jwt                     # jwt | opaque
autoApprove: true
refreshRotation: false
requirePkce: false
usersFile: users.yaml                      # `users:` list, reloaded when the file changes
clients:
  - id: web
    secret: s3cret
    redirectUris: [ "http://127.0.0.1/callback" ]   # a portless loopback URI matches any port
    grantTypes: [ authorization_code, refresh_token ]
    scopes: [ openid, profile, email ]
users:
  - username: alice
    password: pw
    claims: { email: alice@example.test, email_verified: "true" }
    listClaims: { roles: [ admin ] }
```

Claims are released per scope (`profile`, `email`, `phone`, `address`, `roles`, `groups` are built in; add more under `scopes:`). `claimMap` renames output claims. Lifetimes: `accessTokenTtlSec`, `idTokenTtlSec`, `refreshTokenTtlSec`, `authCodeTtlSec`, `deviceCodeTtlSec`, `deviceIntervalSec`, `sessionTtlSec`.

## Plugging in another user source

Implement `UserDirectory` (`findByUsername`, `findBySubject`, `first`) and pass it as `MockIdp.start(config, users = …)`. Built-ins: `InMemoryUserDirectory`, `YamlUserDirectory`, `CompositeUserDirectory`.

## Testing helpers

`idp.requests` (request log), `idp.devices()` / `approveDevice()` / `denyDevice()`, `idp.rotateKeys()`, `idp.revokeAll()`, and an injectable `Clock` (`MockIdp.start(config, clock)`) to expire codes and tokens without sleeping.

## Notes

- Binds `host` (default `127.0.0.1`). It hands out tokens to anyone who can reach it, so keep it on loopback.
- Plain HTTP only; TLS/HTTP2 arrive by swapping the `MockHttpServerFactory`.
- State is in memory: stopping the IdP voids everything it issued.
- Only `response_type=code` and `response_mode=query` are implemented (no implicit/hybrid, no `form_post`), and no consent screen beyond the login page.
