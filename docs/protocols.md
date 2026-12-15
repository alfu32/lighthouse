# Writing requests for each protocol

Every example below is taken from a fixture in `modules/e2e` that runs through the real `lh run` command against a local
server, so the shapes are known to work. A request file is `*.req.yaml`. Its `protocol` field picks the engine; the matching
block (`graphql`, `grpc`, `websocket`, `sse`, `net`) holds the protocol's settings. `http` is the default and needs no
`protocol` line.

```
my-collection/
  lighthouse.yaml            # collection settings: headers, auth, vars, scripts ...
  environments/local.env.yaml
  api/_folder.yaml           # folder settings, same fields
  api/hello.req.yaml
```

## What every protocol shares

- **Inheritance.** Collection and folder `headers`, `auth`, `vars` and `scripts` apply to every protocol. For gRPC the
  headers become call metadata; for WebSocket they go on the upgrade request. A request's own value wins over the folder's,
  and the folder's over the collection's.
- **Variables.** `{{name}}` works in every string field of the block (URLs, queries, messages, payloads, headers). Values
  are expanded eagerly, once per request, against the final precedence (global < collection < environment < folder <
  request < runtime < iteration data). A missing variable is reported before the request is sent.
- **Secrets.** A variable marked `secret: true` reaches the server unchanged, but is masked as `****` in every report,
  log and **streamed frame**.
- **Scripts.** `scripts.pre` and `scripts.post` run for every protocol (`lh run --trust` is required). In a post script,
  `pm.response.json()` and `pm.response.text()` give the response body. For streaming protocols that body is the received
  frames as a JSON array (see below).
- **Assertions.** A request's `assertions:` list works for every protocol: `status`, `header`, `jsonpath`, `bodycontains`,
  `body`, `response-time`, `schema`, and `message-count`.
- **Exit code.** `0` all passed, `1` a request or assertion failed (including a server that is not reachable), `2` usage or
  runtime error, `3` configuration error.
- **File paths** (`protoFiles`, `importPaths`, `caCertFile`, `clientCertFile`, `clientKeyFile`, `tls.caCertPem`) are
  relative to the **collection folder**, not to where you start `lh`. Absolute paths are kept as they are.

## Streaming protocols: how the result is built

WebSocket, SSE, GraphQL subscriptions, gRPC streams and raw TCP/UDP exchange *frames*. For these:

1. The **response body** is a JSON array of the frames received, in order. A frame that is valid JSON is embedded as JSON
   (`{"n":1}` becomes an object, `3` a number); any other text becomes a JSON string; a binary frame becomes a string
   `"base64:<data>"`. So `$[0].n`, `$[2]` and `pm.response.json()[1]` all work. The array keeps at most 10,000 frames or
   16 MiB; further frames are counted but not kept, and the run log says so.
2. A stream that ends normally without a summary response is a **success** shown as `200 OK (stream)`. A stream that fails
   (connection refused, handshake rejected, deadline exceeded) fails the request with a readable message.
3. `message-count` compares the number of **received** frames with `value`; `op` is `eq`, `ne`, `gt`, `gte`, `lt` or
   `lte` and `value` must be a whole number.
4. Reports list every frame: `messagesIn`, `messagesOut` and `messages` in the JSON report, a preview in the console, a
   `<details>` block in HTML, and lines in the JUnit `system-out`. The first 1,000 frames are kept, each cut at 16,384
   characters (`truncated: true`; `sizeBytes` is always the full size). Binary frames are base64 (`encoding: base64`).

```yaml
assertions:
  - type: message-count
    op: gte
    value: "3"
```

## GraphQL

```yaml
format: 1
name: Hello
protocol: graphql
graphql:
  url: "{{gqlUrl}}"                  # a relative URL is resolved against the collection baseUrl
  query: |
    query Hello($name: String) { hello(name: $name) }
  variables: '{"name": "{{who}}"}'   # a JSON string
  operationName: Hello
assertions:
  - type: status
    op: eq
    value: "200"
  - type: jsonpath
    path: $.data.hello
    op: eq
    value: hello e2e-user
```

A **subscription** uses the same block; add the transport and the frames are the result:

```yaml
protocol: graphql
graphql:
  url: "{{gqlWsUrl}}"
  query: |
    subscription { tick }
  subscriptionTransport: graphql-transport-ws
```

## gRPC

Give the schema as `.proto` files, or ask the server with reflection.

```yaml
format: 1
name: Say hello
protocol: grpc
grpc:
  target: "{{grpcTarget}}"        # host:port
  service: lh.e2e.Greeter
  method: SayHello
  protoFiles: [hello.proto]       # looked up through importPaths
  importPaths: [protos]           # relative to the collection; the collection folder itself is always searched last
  messages:
    - '{"name": "{{stage}}"}'     # one JSON message per request; several for client streaming
assertions:
  - type: status
    op: eq
    value: "0"                    # the gRPC status code: 0 = OK, 5 = NOT_FOUND, ...
  - type: jsonpath
    path: $.text
    op: eq
    value: hello e2e
```

- With `useReflection: true` instead of `protoFiles`, the schema is fetched from the server.
- A **unary** call returns the message as the body. A **server-streaming** call returns the array of messages
  (`$[0].n`, `message-count`).
- The gRPC status code is the request's `status`, so `status eq 0` means success. A non-zero status fails that assertion
  and the run exits with 1.
- Collection and folder headers are sent as call metadata.
- For TLS use `caCertFile` (and `clientCertFile` / `clientKeyFile` for mutual TLS), relative to the collection.

## WebSocket

```yaml
format: 1
name: Chat
protocol: websocket
websocket:
  url: "{{wsUrl}}"
  messages:                       # sent in order once connected
    - name: hello
      payload: "hi {{stage}}"
    - name: key
      payload: "key={{apiKey}}"   # a secret: the server gets the real value, reports show ****
  expectCount: 3                  # stop after 3 received frames ...
  idleTimeoutMs: 3000             # ... or after 3 s without a frame
assertions:
  - type: message-count
    op: eq
    value: "3"
  - type: jsonpath
    path: $[0]
    op: eq
    value: welcome
```

Inherited headers (such as `Authorization`) go on the upgrade request. The ping button of the UI is not available:
OkHttp answers server pings itself and does not expose a way to send one.

## Server-Sent Events

```yaml
format: 1
name: Events
protocol: sse
sse:
  url: "{{sseUrl}}"
  maxEvents: 3                    # stop after 3 events ...
  durationMs: 5000                # ... or after 5 s
assertions:
  - type: jsonpath
    path: $[2].n
    op: eq
    value: "3"
  - type: message-count
    op: eq
    value: "3"
```

`method` and `body` are available when the stream must be opened with POST. Each event's `data` is one frame.

## Raw TCP, TLS and UDP

```yaml
format: 1
name: Tcp ping
protocol: net
net:
  transport: tcp                  # tcp | tls | udp
  host: 127.0.0.1                 # may be a variable
  port: 7001                      # a number: ports cannot be variables (see the limitations)
  payload: "PING {{stage}}\n"
  framing: line
  readUntil: "delimiter:\n"       # when to stop reading: idle (default) | close | bytes:N | delimiter:X | regex:P | frames:N | length-prefix
assertions:
  - type: bodycontains
    value: PONG e2e
  - type: message-count
    op: eq
    value: "1"
```

TLS adds a `tls` block; the CA file is relative to the collection:

```yaml
net:
  transport: tls
  host: 127.0.0.1
  port: 7443
  payload: "PING secure\n"
  framing: line
  readUntil: "delimiter:\n"
  tls:
    caCertPem:
      - certs/ca.pem
```

UDP sends one datagram and reads until `readUntil` (here `frames:1`). `idle` (the default) stops after `idleMs` of silence
(300 ms unless set) and `timeoutMs` (5,000 ms) caps the whole receive phase. The transcript of a TCP, TLS or UDP exchange is
logged as a hex dump at debug level. Multi-step negotiation sessions (`*.session.yaml`) are specified in section 8.1.1 of
the functional spec but are not implemented yet; today a request is a single exchange.

## A request file that cannot be read

The IDE opens a collection even when one file is malformed. `lh run` runs the readable requests but prints
`error: <file>: invalid request file: ...` for each unreadable request or folder file, says how many were not run, and
**exits with 3** so a typo cannot make a CI run look green. A malformed `_folder.yaml` counts too, because its inherited
headers, auth and variables would otherwise be dropped without a trace.

## When the server is not there

Every protocol above turns an unreachable server into a failed request with a one-line message (`Connection refused`,
`handshake failed`, deadline exceeded ...), prints it in the console report, records it as `error` in the JSON and JUnit
reports, and makes `lh run` exit with 1. No stack trace is shown.

## Known limitations

- `net.port` must be a literal number. `port: "{{var}}"` makes the request file unreadable (`invalid request file: Value
  for 'port' is invalid`), so it is not run and `lh run` exits with 3 (see below). Hosts can be variables. Use a literal
  port, or one collection per environment, until the port becomes a string-or-number field.
- gRPC status codes are reported through the HTTP-style `status` field, so a gRPC request has no separate "HTTP status".
- Socket.IO, MQTT, SOAP, MCP and AI requests are not available yet.
