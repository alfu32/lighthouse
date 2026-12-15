# Importing

Import turns files from other tools into a Lighthouse collection (FR-WS-09, FR-WS-10, FR-WS-11). Use `lh import <file> -o <folder>`
or File > Import in the desktop app. The format is detected from the content (and, for HAR, the `.har` extension), so you never name
it. Every construct that cannot be represented is listed in the import report; nothing is dropped silently. The CLI prints the report
on stderr, the desktop app shows it in the dialog.

| Format | Detected by | Notes |
|---|---|---|
| Postman Collection v2.0 / v2.1 | `info.schema` / `item` | folders, auth, scripts, variables, saved responses become examples |
| Postman environment / globals | `values` + `_postman_variable_scope` | secret variables stay secret |
| Insomnia v4 JSON / v5 YAML | `_type: export` / `type: collection.insomnia.rest/5.0` | |
| Bruno | a folder with `bruno.json` / `.bru` files | |
| OpenAPI 3.x / Swagger 2 | `openapi` / `swagger` | `servers[0]` becomes `{{baseUrl}}`; see [mock.md](mock.md) |
| WSDL | `definitions` | SOAP requests |
| cURL | first line starts with `curl` | one request per command |
| HAR 1.2 | `.har` extension, or a top-level `log` object with `entries` | below |

## HAR (HTTP Archive)

A HAR file is a browser or proxy capture (Chrome, Firefox and Safari "Save all as HAR", Charles, Fiddler, Proxyman). Lighthouse reads
HAR 1.2 leniently: optional fields may be missing, `comment` and vendor `_` fields are ignored (except the ones used below), a UTF-8 BOM
is accepted, non-UTF-8 bytes are replaced rather than fatal, and an entry that cannot be read is skipped with a warning that names its
index (`entry 7`), never a crash. The file is read as a stream, so a huge capture is not first copied into one big string.

```
lh import capture.har -o ./collection
lh import capture.har -o ./collection --only-xhr --host api.example.com --dedupe
lh mock run ./collection --from-examples        # replay the capture as a mock server
```

### What becomes a request

* One request per entry, named `METHOD /path` (duplicates get ` (2)`, ` (3)`, ...).
* Query parameters come from `queryString` (already decoded, so they are not encoded twice); without it they are parsed from the URL.
* Headers are replayed except the ones a browser adds: HTTP/2 pseudo-headers (`:authority`, always), `Host`, `Content-Length`,
  `Connection`, `Accept-Encoding`, `sec-*` and `Cookie`. `Content-Type` moves into the body setting. The report names the dropped headers.
* Bodies from `postData`: JSON and other text as a text body, `application/x-www-form-urlencoded` as form fields (from `params`, or
  parsed from `text` when a tool only wrote text), `multipart/form-data` as multipart parts (file parts keep the file name as a file
  reference; a raw multipart `text` is split by its boundary), base64 `encoding` is decoded. A binary request body cannot be stored as
  text and is reported. The HTTP version is ignored.
* GraphQL: a JSON POST body with a `query` becomes a GraphQL request with its operation name and variables.
* WebSocket (`_resourceType: websocket` or `_webSocketMessages`, Chrome): a WebSocket request whose sent messages are saved messages
  (binary frames as base64). Received frames are counted in the report but not stored. Subprotocols come from `Sec-WebSocket-Protocol`.
* Server-Sent Events (response `text/event-stream`): an SSE request.

### Folders

By page (`pageref` to the page title) when the capture has pages; otherwise by host and then first path segment (the host level is
omitted when there is only one host). `--flat` keeps one list in capture order.

### Secrets

HAR files routinely contain live credentials. The importer moves them out of the request files:

* `Authorization: Bearer ...` becomes the request's Bearer auth, `Authorization: Basic ...` its Basic auth (the user name stays, the
  password moves); other `Authorization` schemes stay a header with a variable.
* Bearer tokens, passwords, cookies (with `--keep-cookies`) and API-key-looking headers (`x-api-key`, `*token*`, `*secret*`, ...) and
  query parameters (`api_key`, `access_token`, `token`, `key`, ...) become variables such as `{{bearer_token}}`, whose values are
  secret variables in an environment named `HAR secrets` (stored encrypted, never in a request file). The report lists the variable
  names (never values). Select that environment to run the requests.
* Request bodies and saved responses are imported verbatim and may still contain credentials; the report says so. Importing never
  logs header or body values. `Set-Cookie` response headers are not stored in the examples.
* When every request goes to one scheme and host, that origin becomes the collection variable `{{baseUrl}}`.

### Responses as examples

Each entry's response (status, headers, body) is saved as an example of its request (`HTTP 200`), so `lh mock run <collection>
--from-examples` replays the capture. Base64 content is decoded; a binary body cannot be stored as text and the example is saved
without a body, with a warning. Bodies larger than 1 MiB are truncated with a warning; a body missing from the capture or cut short
by the browser is reported. Timings are not stored. Turn this off with `--no-responses`.

### Options

| `lh import` flag | Desktop checkbox / field | Effect |
|---|---|---|
| `--keep-headers` | Keep browser headers | keep `Host`, `Content-Length`, `Connection`, `Accept-Encoding`, `sec-*` |
| `--keep-cookies` | Keep cookies | keep `Cookie` headers (as secret variables) |
| `--only-xhr` | Only XHR / fetch / WebSocket | by `_resourceType`; without it, guessed from MIME type, `X-Requested-With` and the method |
| `--mime <glob>` (repeatable) | MIME types | keep entries whose response MIME type matches, e.g. `application/json`, `text/*` |
| `--url-pattern <regex>` | URL pattern | keep entries whose URL contains a match |
| `--host <host>` (repeatable) | Hosts | keep entries for a host; `*.example.com` and `host:port` work |
| `--status <n or Nxx>` (repeatable) | Statuses | keep entries with this response status, e.g. `200`, `5xx` |
| `--include-static` | Include images, fonts, CSS and scripts | static assets are skipped by default (by `_resourceType`, extension or MIME type) and counted in the report |
| `--dedupe` | Merge identical requests | same method, URL, headers and body: one request, extra responses become extra examples |
| `--flat` | Flat list | no folders, capture order |
| `--no-responses` | Do not save responses | no examples |

The flags are ignored for other formats. The desktop dialog shows the HAR options as soon as the chosen file is detected as a HAR.

### Not covered

Exporting a HAR (`lh run --reporter har`) is not implemented. Response timings, received WebSocket frames,
cookies arrays and cache information are not stored.

### OpenAPI and Swagger details

- **External `$ref`s**: relative files (`$ref: 'schemas/pet.yaml#/Pet'`, whole-file refs, refs between files, `#/...` inside them) are read
  relative to the referring file but are confined to the directory of the root spec: the target is normalised and symlinks are resolved,
  and anything outside (`../../etc/passwd`, absolute paths, `file:` URLs) is refused with a warning naming the ref. `lh import --allow-refs-outside`
  lifts that (off by default). `http(s)` refs are fetched only with `--allow-remote-refs` (off by default). Limits: 200 documents, 16 MiB per
  file, 64 MiB of local files in total; ref cycles are resolved by embedding each document once. Unreadable or refused refs are warnings.
- **Swagger 2.0** is converted (host/basePath/schemes, `in: body` and `formData`, `consumes`/`produces`, `securityDefinitions`,
  response examples) and then imported like OpenAPI 3.
- **Callbacks** become a folder `<operation> callbacks` and **webhooks** a folder `Webhooks`; their URL is `{{callbackUrl}}` /
  `{{webhookUrl}}` (collection variables to set to your listener).
- **Cookie parameters** become one `Cookie` header (enabled only when a cookie parameter is required).
- Quoted YAML scalars stay strings (`"12345"` is not turned into a number in generated example bodies).

### Exporting

`lh export <collection> --format insomnia|postman|bruno|curl [--out FILE]` writes a collection in another tool's format
(Insomnia v4 JSON with `{{ _.var }}` variables, folders as request groups; Bruno needs a folder as `--out`). Whatever the target cannot
express (EdgeGrid auth in Insomnia, assertions, non-HTTP protocols) is printed as a warning and not silently dropped.

## Exporting to HAR

`lh export COLLECTION --format har [--out FILE] [--env NAME] [--include-secrets]` writes HAR 1.2: one entry per HTTP request, and one entry
per saved example (the example becomes the entry's response; a request without examples gets one entry with status 0). `{{variables}}` are
left as written unless `--env` is given, which resolves them with the collection variables and that environment (secret variables stay
`{{name}}` unless `--include-secrets`). Literal secrets (auth credentials, literal `Authorization`/`Cookie`/`X-Api-Key` headers) are
left out with a warning unless `--include-secrets`. Auth types that are computed per request (OAuth, AWS, Hawk, ...) and non-HTTP protocols
are reported and skipped. A HAR with unresolved variables is not importable (URLs must be absolute); pass `--env` for a round trip.
A run reporter (`--reporter har`) is not provided: the report model keeps statuses and timings but not request and response headers or bodies.
