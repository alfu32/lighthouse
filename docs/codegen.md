# Code generation

Lighthouse generates three kinds of code from what a collection already knows. All of it is template based
(Mustache, under `modules/codegen/src/main/resources/templates/`), deterministic (same input, same bytes) and
**never contains secrets**: credentials appear as `{{placeholders}}` or environment variable names.

| What | Command | Desktop |
|---|---|---|
| A request as code (17 targets) | `lh gen snippet` | Request ▸ Generate code… (Ctrl+Shift+G), tree context menu, command palette |
| The OAuth definition of a collection | `lh gen oauth-definition` | Generate code… ▸ Client / server project ▸ Show OAuth definition |
| OAuth client project | `lh gen client` | Generate code… ▸ Client / server project |
| Resource server project | `lh gen server` | same |
| Identity provider configuration | `lh gen idp` | same |

`lh gen targets` lists every target. The full option list is in [cli.md](cli.md).

## Snippets

```sh
lh gen snippet ./my-collection --request "orders/Create order" --target curl
lh gen snippet ./my-collection --request orders/create-order --target python-requests --env dev -o create.py
```

* `--request` takes the file path (`orders/create-order`, with or without `.req.yaml`), `folder/Request name`, or just the
  request name when it is unique.
* The snippet is the request **as it would be sent**: collection and folder headers, query defaults, default body, base URL
  and inherited auth are applied; `{{variables}}` are resolved from the collection, the folders, the request and `--env`.
* A variable without a value stays `{{visible}}` so you can see what is still missing.
* Secret variables, passwords, tokens and API keys stay placeholders. `--include-secrets` inlines them; treat that output
  like a password.
* Snippets exist for HTTP requests only.

Targets: `curl wget powershell kotlin-okhttp kotlin-ktor java-httpclient javascript-fetch javascript-axios javascript-node
python-requests python-httpx go csharp php ruby rust-reqwest swift`.

In the desktop dialog the preview follows the open tab, unsaved edits included, and uses the active environment.

## The OAuth definition

`lh gen oauth-definition <collection> [-o oauth.definition.yaml] [--env E] [--openapi api.yaml]` reads every request's
effective OAuth 2.0 settings (collection, folder and request level) and writes one document: issuer and endpoints, grants,
clients, scopes, and which operation needs which scopes. Requests with auth `none` are listed as public operations.

* `--openapi` merges the security schemes and per-operation scopes of an OpenAPI 3 document.
* Client secrets are never written. Values that come from secret variables stay `{{placeholders}}`.
* The file is the input of the project generators, so it can be reviewed, edited and committed.

## Client, server and IdP projects

```sh
lh gen client ./my-collection      --target kotlin-okhttp     -o ./generated/client
lh gen server oauth.definition.yaml --target spring-boot-kotlin -o ./generated/server --option package=com.acme.orders
lh gen idp    oauth.definition.yaml --target keycloak          -o ./generated/idp
```

The source is a collection folder or an `oauth.definition.yaml`.

| Kind | Targets | What you get |
|---|---|---|
| `client` | `kotlin-okhttp`, `kotlin-ktor`, `typescript`, `python` | token acquisition for the configured grants, caching and refresh, an interceptor that attaches the token |
| `server` | `spring-boot-kotlin`, `ktor`, `express`, `fastapi` | JWT validation against the issuer's JWKS, scope guards per operation, handler stubs, tests |
| `idp` | `keycloak`, `registration` | a Keycloak realm import / RFC 7591 client registration documents |

`--option key=value` (repeatable) sets target options such as the package name; each target's `target.yaml` lists them.

### Regeneration and protected regions

Generated files mark the places meant for your code:

```python
    # <lh:keep id=handler-list_orders>
    return {"operation": "listOrders"}
    # </lh:keep>
```

Running the same command again rewrites everything **except** the text between the markers. The command prints what happened:

```
  wrote      app/main.py
  unchanged  requirements.txt
server/fastapi -> ./generated/server: 1 file(s) written, 8 unchanged, 3 protected region(s) kept, 0 orphaned
```

* *written*: created or changed; *unchanged*: already identical (not touched, so timestamps and `git status` stay clean).
* *orphaned*: a region that exists in your file but no longer in the generated output (for example the request was deleted).
  Its content is kept at the end of the file and a warning names it; nothing you wrote is deleted.
* Text outside the markers is owned by the generator and is overwritten.
* Files the generator no longer produces are left alone.

## Your own templates

`--generators <dir>` (CLI) points at a directory laid out like the built-in one:

```
generators/
  snippet/my-curl/target.yaml  + *.mustache
  client/my-client/target.yaml + *.mustache
```

A target with the name of a built-in one replaces it; `extends: <built-in>` in `target.yaml` overrides single files.
`modules/codegen/README.md` documents the template context.
