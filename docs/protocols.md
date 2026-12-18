# Writing requests for each protocol

Every example below is taken from a fixture in `modules/e2e` that runs through the real `lh run` command against a local
server, so the shapes are known to work. A request file is `*.req.yaml`. Its `protocol` field picks the engine; the matching
block (`graphql`, `grpc`, `websocket`, `sse`, `net`, `socketio`, `soap`, `mqtt`, `sql` ...) holds the protocol's settings. `http` is the default and needs no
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
- **Base URL and URL fragments.** A relative URL (HTTP, GraphQL, SSE, SOAP, MCP) is completed with the collection `baseUrl`
  (`lighthouse.yaml`) followed by the `baseUrl` fragment of each enclosing folder (`_folder.yaml`), outermost first:
  collection `https://api.example.com/v1`, folder `orders` with `baseUrl: /orders`, subfolder `eu` with `baseUrl: eu` and a
  request `items/7` call `https://api.example.com/v1/orders/eu/items/7`. Exactly one `/` joins two parts whatever slashes they
  carry. A fragment with a scheme (`https://other.test`), or one starting with `{{` (a variable may hold a whole URL and
  variables expand only after the URL is composed), replaces everything before it; so does the same kind of request URL, which
  ignores all bases. A base must not contain `?` or `#` (reported as a diagnostic when the collection loads). `{{variables}}`
  are allowed after the first character (`/{{apiVersion}}/orders`) and resolve with the usual precedence. The settings tab of
  a collection (Base URL) and of a folder (URL fragment) shows the effective base while you type, and the request editor shows
  the full URL below the URL bar. `lh run`, `lh gen`, `lh export` and mocks from examples all use the composed URL.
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
- **TLS certificates.** Whether a server's certificate is trusted is decided the same way for every protocol, from the
  `tls` settings of your user settings, the collection, the folder and the request, plus `lh run --insecure` / `--cacert`.
  A failed check says why and how to fix it (`lh tls trust HOST`). See [tls.md](tls.md).
- **Proxy.** Outgoing connections can go through a proxy (system, HTTP, SOCKS, PAC); one table says which protocol is proxied how. See [proxy.md](proxy.md).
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
- Response headers and trailers are kept apart: the response carries `trailers` besides `headers`; `headers` stays the merged
  list (response headers, then trailers, then `grpc-status` / `grpc-message`) that assertions and reports read, so existing
  `header` assertions on trailers keep working. The desktop app shows them on separate tabs (Headers, Trailers).
- **Interactive streaming (desktop app).** For client-streaming and bidirectional methods the *Message* tab has Open call,
  Send message, Half-close and Cancel: the call stays open, each Send message writes the message shown in the editor
  (`{{variables}}` applied, invalid JSON refused without ending the call), replies appear as they arrive, Half-close says no
  more messages follow, Cancel aborts with status `CANCELLED`. The final status, headers and trailers become the tab's response.
  Invoke still sends the whole message list in one go, like `lh run`. In code this is `lh.grpc.GrpcSession`
  (`start` / `send` / `halfClose` / `cancel` / `awaitEnd`, events as for the engine).
- For TLS, the server is checked by the shared trust settings ([tls.md](tls.md)); `caCertFile` adds a certificate for this
  request and `insecureSkipVerify: true` accepts anything. `clientCertFile` / `clientKeyFile` (mutual TLS) are relative to
  the collection. Set `authority` when you connect by IP address and the certificate is issued for a name.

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

**Scripts in an interactive session (desktop app).** *Connect* normally does not run scripts. With *Run scripts in session*
ticked (on by default when the request, its folders or the collection have scripts, and only for a trusted collection) the
pre-request script runs first, through the runner, as in a send (headers, URL and variables it sets apply to the connection);
then every received frame runs the post-response and test scripts with that frame as the response (`lh.response.text()`,
`.json()`, `pm.response.json()`), and variables they set reach the app's runtime scope. Console output, `PASS` / `FAIL` per
test and script errors are listed in the Scripts tab of the log, one line each, numbered by frame. *Run* (and `lh run`) always
run the scripts the usual way. In code: `Runner.sessionScripts` (modules/runner).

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

The interactive stream of the desktop app has the same *Run scripts in session* option as WebSocket: the pre-request script
runs before connecting and every received event runs the post-response and test scripts (`lh.response.json()` is the event's
data), with the output in the Scripts tab.

## Raw TCP, TLS and UDP

```yaml
format: 1
name: Tcp ping
protocol: net
net:
  transport: tcp                  # tcp | tls | udp
  host: 127.0.0.1                 # may be a variable
  port: 7001                      # a number, or a variable such as "{{tcpPort}}" (expanded before the request is sent)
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

TLS adds a `tls` block. `caCertPem` lists extra trusted certificates for this request (relative to the collection);
certificates trusted by the collection or your settings apply as well ([tls.md](tls.md)):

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

`port` is read as a number or as text, so `port: "{{tcpPort}}"` works like any other field; after expansion it must be a whole
number from 1 to 65535 (otherwise the request fails with `port must be 1..65535 (got '...')`). Plain numbers are still
written as numbers.

`framing` and `readUntil` are shorthands. For the full set of options write the structured `framer` and `termination`
blocks, which win over the shorthands (the desktop app edits them on the Framing tab):

```yaml
net:
  host: 127.0.0.1
  port: "{{tcpPort}}"
  framer:                         # none | delimiter | line | fixed | length | tlv | stxetx
    type: length
    lengthOffset: 0               # length: where the length field starts, its size, byte order and adjustment
    lengthSize: 2
    byteOrder: big                # big | little
    lengthAdjust: 0
    maxFrameBytes: 1048576
  termination:                    # idle | close | bytes | delimiter | regex | frames | length-prefix
    type: frames
    count: 1
```

Fields by type: `delimiter` takes `delimiter` (+ `delimiterEncoding` text|hex|base64, `keepDelimiter`); `fixed` takes `length`;
`length` takes `lengthOffset`, `lengthSize`, `byteOrder`, `lengthAdjust`; `tlv` takes `tagSize`, `lengthSize`, `byteOrder`;
`stxetx` takes `stx`, `etx`, `lrc`. Terminations: `bytes` and `frames` take `count`, `delimiter` takes `value` (+ `encoding`),
`regex` takes `value`.

Raw sockets have no Auth tab on purpose: TCP, TLS and UDP carry no header or challenge mechanism that an auth scheme could
fill in, so there is nothing for `auth:` to do. Put credentials in the payload (a variable, `{{secret}}` marked secret), or use
the negotiation designer for a login exchange; TLS client certificates are set under the TLS tab / [tls.md](tls.md).

UDP sends one datagram and reads until `readUntil` (here `frames:1`). `idle` (the default) stops after `idleMs` of silence
(300 ms unless set) and `timeoutMs` (5,000 ms) caps the whole receive phase. The transcript of a TCP, TLS or UDP exchange is
logged as a hex dump at debug level. Multi-step negotiation sessions (`*.session.yaml`) are specified in section 8.1.1 of
the functional spec but are not implemented yet; today a request is a single exchange.

## MCP

`protocol: mcp` is an MCP client for testing MCP servers (revision 2025-06-18; Streamable HTTP and the older HTTP+SSE
transport; no stdio, because Lighthouse never starts programs). One request connects, runs `initialize`, performs one
operation and closes.

```yaml
format: 1
name: List tools
protocol: mcp
mcp:
  url: "{{mcpBase}}/mcp"
  operation: tools/list
assertions:
  - type: jsonpath
    path: $.tools[0].name
    op: eq
    value: echo
  - type: header
    path: mcp-protocol-version
    op: eq
    value: "2025-06-18"
```

The response body is the JSON-RPC `result`; a JSON-RPC error fails the request unless `failOnError: false`; server
notifications and server requests are the request's messages. Operations, transports, answers to server requests and
OAuth are described in [ai-mcp.md](ai-mcp.md).

## LLM requests

`protocol: ai` sends a chat request to an LLM: the Anthropic Messages API, OpenAI-compatible Chat Completions (also
Ollama, vLLM, LM Studio), a Responses-style endpoint, or a raw body.

```yaml
format: 1
name: OpenAI compatible
protocol: ai
ai:
  provider: openai
  baseUrl: "{{aiBase}}/v1"
  apiKey: "{{apiKey}}"
  model: llama3
  messages:
    - role: user
      content: Hello
  params:
    maxTokens: 64
    temperature: 0.2
assertions:
  - type: ai.text
    op: eq
    value: Hello from fake GPT
  - type: ai.usage.inputTokens
    op: eq
    value: "11"
```

The response body is the provider's JSON; `ai.*` assertions and `lh.ai` in scripts read a provider-neutral view (text,
tool calls, stop reason, token usage, latency). Streaming, tools, canned tool results for multi-turn conversations and
the provider notes are in [ai-mcp.md](ai-mcp.md).

## Socket.IO

`protocol: socketio` speaks Engine.IO v4 and Socket.IO protocol v5 (Socket.IO server v3 and v4). A run connects to one
namespace, sends the `emits` in order, collects events until a stop condition, then disconnects.

```yaml
format: 1
name: Chat
protocol: socketio
socketio:
  url: "{{sioUrl}}"                 # http(s):// or ws(s)://; the path comes from `path` (default /socket.io/)
  namespace: /admin
  transport: polling                # HTTP long-polling handshake, then upgrade; default is websocket
  auth: '{"token":"{{apiKey}}"}'    # JSON object sent with the namespace CONNECT
  emits:
    - event: save
      args: '[{"stage":"{{stage}}"}]'   # JSON array of arguments
      ack: true                         # wait for the acknowledgement (ackTimeoutMs, default 5000)
    - event: echo
      args: '["key={{apiKey}}"]'
      binary: ["AP9/"]                  # base64; sent as binary attachments after the JSON arguments
    - event: shout
      args: '"hey"'                     # any other JSON value, or plain text, is one argument
  listen: [echo, shouted]           # only these events are reported and counted; empty = all
  expectCount: 4
  idleTimeoutMs: 4000
assertions:
  - type: message-count
    op: eq
    value: "5"
  - type: jsonpath
    path: $[0].ack
    op: eq
    value: save
  - type: jsonpath
    path: $[1].args[1]
    op: eq
    value: "base64:AP9/"
```

- **Frames.** A received event is `{"event":"news","args":[…]}`; an acknowledgement is `{"ack":"save","args":[…]}`; binary
  arguments appear as `"base64:<data>"`. Acknowledgements are frames, so `message-count` counts them, but `expectCount`
  counts events only (the run already waits for every requested acknowledgement).
- **Stop conditions** (first wins): `expectCount` events, `idleTimeoutMs` without an event (0 = never), `maxDurationMs`.
- **Failures.** A refused namespace (`the server refused namespace '/admin': Not authorized`), a missing acknowledgement
  and a connection lost for good fail the request. `autoReconnect: true` re-establishes a lost connection
  (`reconnectMaxAttempts`, `reconnectBackoffMs` × attempt) and joins the namespace again.
- Collection and folder headers and auth go on the handshake requests. `query` adds parameters to the handshake URL.
- An event from the server that asks for an acknowledgement is acknowledged with no arguments.

## SOAP

`protocol: soap` sends one HTTP POST through the HTTP engine, so TLS trust, proxy, redirects, cookies and inherited
headers and auth behave exactly as for `http`. Give the whole `envelope`, or the `body` to wrap, or an `operation` with
`parameters`.

```yaml
format: 1
name: Price
protocol: soap
soap:
  url: "{{soapUrl}}/shop"           # a relative url joins the collection baseUrl
  action: "urn:shop#GetPrice"       # SOAPAction header (1.1) or content-type action parameter (1.2)
  operation: GetPrice
  namespace: urn:shop
  parameters:
    - key: item
      value: "apple-{{stage}}"
  security:                         # WS-Security UsernameToken
    username: alice
    password: "{{apiKey}}"
    passwordType: digest            # or text
    timestamp: true
assertions:
  - type: status
    value: "200"
  - type: xpath
    path: //m:Price
    op: eq
    value: "9.5"
  - type: xpath
    path: //m:Price/@currency
    op: eq
    value: EUR
  - type: xpath
    path: //m:Tag
    op: length
    value: "2"
```

- `version: "1.2"` switches the envelope namespace and sends `application/soap+xml` instead of `text/xml`.
- `soapHeaders` is a list of XML fragments for `soap:Header`. With a hand-written `envelope`, the security header and
  these fragments are inserted into its Header.
- **Faults.** A response carrying a SOAP Fault fails the request with `SOAP Fault <code>: <reason>`, whatever the HTTP
  status. Set `failOnFault: false` to assert on the fault yourself:

  ```yaml
  soap:
    url: "{{soapUrl}}/shop"
    body: "<m:Buy xmlns:m=\"urn:shop\"/>"
    failOnFault: false
  assertions:
    - type: status
      value: "500"
    - type: xpath
      path: //faultstring
      op: eq
      value: Out of stock
  ```
- **`xpath` assertions** (any protocol with an XML body) evaluate XPath 1.0. Prefixes are the ones the response itself
  declares; for a default namespace use `//*[local-name()='Name']`. Ops: `exists`, `notExists`, `length` (number of
  matching nodes), or any comparison (`eq`, `gt`, `contains`, `matches` …) against the first match's text. Expressions
  such as `count(//m:Tag)` work too. Documents with a DOCTYPE are never parsed.
- **Attachments** (MTOM): list `attachments` with a `contentId` and `filePath` (relative to the collection) or `base64`;
  an element whose text is `cid:<contentId>` becomes the `xop:Include`.
- **WSDL.** `lh import service.wsdl -o my-collection` creates one `soap` request per operation of every SOAP 1.1/1.2
  port, with the endpoint, action and a sample body drafted from the schema. Imports of local `.xsd`/`.wsdl` files next
  to the document are followed; nothing is fetched from the network.

## MQTT

`protocol: mqtt` is an MQTT 3.1.1 (default) or 5.0 client over `mqtt://`, `mqtts://`, `ws://` or `wss://`. A run
connects, performs the `actions` in order, keeps receiving until a stop condition, then disconnects.

```yaml
format: 1
name: Sensors
protocol: mqtt
mqtt:
  url: "{{mqttUrl}}"                # mqtt://host[:1883], mqtts://host[:8883], ws(s)://host/path
  version: "5"                      # or "3.1.1"
  clientId: "lh-{{stage}}"          # blank = generated
  username: device
  password: "{{apiKey}}"
  will:
    topic: status/lh
    payload: offline
    qos: 1
  actions:
    - type: subscribe
      topic: config/#               # + and # wildcards
      qos: 1
    - type: subscribe
      topic: sensors/+/temp
      qos: 2
    - type: publish
      topic: sensors/kitchen/temp
      payload: "21.5"
      qos: 2
      contentType: text/plain       # MQTT 5 properties: contentType, responseTopic, userProperties
    - type: publish
      topic: sensors/hall/temp
      payload: "key={{apiKey}}"
      qos: 1
  expectCount: 3
  idleTimeoutMs: 4000
assertions:
  - type: message-count
    op: eq
    value: "3"
  - type: jsonpath
    path: $[0].retain
    op: eq
    value: "true"
  - type: jsonpath
    path: $[1].payload
    op: eq
    value: "21.5"
```

- **Actions:** `subscribe`, `publish` (`qos` 0/1/2, `retain`, `payloadEncoding: text | hex | base64`), `unsubscribe` and
  `wait` (`waitMs`). A publish returns when the broker has acknowledged it (PUBACK, or PUBREC/PUBCOMP for QoS 2).
- **Frames.** A received message is `{"topic":"a/b","payload":"21.5","qos":1,"retain":false}`, plus `contentType`,
  `responseTopic` and `userProperties` on MQTT 5. A payload that is not UTF-8 text is `"payload":"<base64>"` with
  `"encoding":"base64"`.
- **Stop conditions** (first wins): `expectCount` messages, `idleTimeoutMs` without a message after the last action
  (0 = never), `maxDurationMs`.
- **Failures.** A refused connection (`broker refused the connection: bad user name or password`), a refused
  subscription, a missing acknowledgement and a connection the broker closed fail the request.
- `cleanStart`, `keepAliveSeconds`, `sessionExpirySeconds`, `receiveMaximum` and connect `userProperties` are available.
  The will is published by the broker only when the connection drops; a normal run ends with DISCONNECT.
- TLS (`mqtts://`, `wss://`) follows the same trust settings as every other protocol. Collection headers and auth apply
  only to the WebSocket upgrade of `ws://` and `wss://` brokers.

## SQL (JDBC)

`protocol: sql` runs statements over JDBC and answers with a JSON document of result sets (`resultSets`, `statements`, `error` with `sqlState`). The `sql` block holds `connection` (a JDBC URL, usually a
`{{variable}}`), `user`, `password`, `sql`, `params`, `maxRows`, `timeoutSeconds`, `readOnly`, `transaction` and `stopOnError`. PostgreSQL, SQLite, H2 and SQL Server drivers are bundled; others are downloaded on request (connection helper, `lh sql driver install`) or added as JARs
(`--driver`, `LH_JDBC_DRIVERS`, Preferences > Database drivers). Full description, the desktop grid and the connection helper: [sql.md](sql.md).

## Viewing a response body: text, hex, image

The Body tab of the response (and the same panel in the Runner results, the mock request log, the Request tab's body of an
upload and the frame lists of WebSocket, SSE, MQTT, Socket.IO and raw sockets) offers the viewers that apply to the bytes:
**Pretty**, **Raw**, **Hex** and **Image**. The first one is chosen from the content type and the bytes together:
a recognised image signature opens **Image**, a body that is not text in its charset (a `text/plain` that is not valid UTF-8,
random bytes labelled `application/octet-stream`) opens **Hex**, and JSON labelled `application/octet-stream` opens **Pretty**.
Your explicit choice is remembered per kind of body (image, binary, JSON, XML, ...) for the session; the viewer never switches
by itself while you look at a response. Pretty and Raw of a binary body first show "Binary content, N bytes" with **Show anyway**.

- **Hex.** Offset, 16 bytes per row in two groups of 8 (8 or 32 in the selector), ASCII column. Drag or shift-click to select
  in either column, double-click a byte for its row, Ctrl+A for everything. Ctrl+C copies the selection as hex; the context
  menu also copies text, base64 and a C array (selections above 8 MiB are refused). Ctrl+G goes to an offset (`0x1F40` or
  decimal), Ctrl+F finds hex bytes (`DE AD BE EF`) or text (UTF-8 or Latin-1) in a background search with **Cancel**; F3 repeats.
  The strip under the view shows the size, the selection and the number under it as int8/uint8, int16, int32, int64, float and
  double, little- and big-endian. Only the visible rows are read, so a body of any size scrolls smoothly; a body that was spilled
  to disk is read from the file in 64 KB windows, never loaded whole.
- **Image.** PNG, JPEG, GIF (animated GIFs show the first frame, the info line says so), BMP, WBMP, TIFF, ICO (embedded PNG and
  24/32-bit icons) and SVG. WebP, AVIF and HEIC have no built-in decoder: the viewer says so and offers Hex and Save. It fits
  the picture to the window (**Fit**), zooms with the buttons, Ctrl+wheel and Ctrl+`=`/`-`/`0` (0 is 100%), pans by dragging,
  draws a checkerboard behind transparency, shows pixels crisp above 400%, and **Copy image** / **Save...** are in the bar.
  The info line gives format, size in pixels, colour depth and file size. Decoding is off the UI thread; an image above
  100 megapixels is refused (decompression bomb guard), above 16 megapixels it is decoded subsampled, and a corrupt or truncated
  file gives a message, never an error dialog. SVG is drawn with every external reference denied: no files, no network, no
  scripts, and a document that declares XML entities is not rendered (use Raw).

![hex viewer](../modules/app-desktop/docs/response-hex.png)
![image viewer](../modules/app-desktop/docs/response-image.png)

## What was actually sent

The request you edit is the app's intent. The wire request also has headers the engine adds (`Host`, `Content-Length`,
`User-Agent`, `Accept-Encoding`, cookies from the jar), and redirects and Digest/NTLM challenges send more requests. Every
send therefore records each network exchange: method, full URL, HTTP version, the header list in wire order, the body (the
first 1 MiB; multipart file parts and file bodies above 4 KiB appear as `<N bytes of name>`) and the response status line and
headers of the same hop. It is on the response as `exchanges` and works for HTTP, GraphQL and SOAP requests, the WebSocket
upgrade, the SSE handshake and AI requests.

- **Desktop.** The **Request** tab of the response panel shows it as raw HTTP text (`POST /p?x=1 HTTP/1.1`, headers, blank
  line, body, then the response head). With several hops a selector lists them (`1: POST /a -> 302`, `2: GET /b -> 200`, or
  all stacked). **Copy**, **Copy as curl** (the sent values) and **Reveal secrets** are in the bar. A failed send keeps the
  tab when the request went out (a timeout after the headers were written) and says "The request was not sent." with the
  reason when it never left (DNS, TLS trust, validation). The Console tab has one line per hop.
- **Secrets.** Secret variables, resolved auth secrets (Authorization, Proxy-Authorization, Cookie, API-key headers and
  query parameters, passwords in bodies) are masked as `****`. "Reveal secrets" shows the originals; it is per response and
  off again for every new one. Everything outside the desktop view stays masked.
- **CLI.** `lh run -v` prints every sent request and response head curl style (`> ` and `< ` lines) to stderr. The JSON
  report (`--reporter json`) has `exchanges` per item with headers; `--report-bodies` adds the (masked) request bodies.
- **Scripts.** Post-response and test scripts read `lh.request.sent` (`method`, `url`, `httpVersion`, `headers` of the final
  hop, secrets masked). `lh.request.headers` stays what you configured.

Not covered: MCP, Socket.IO, MQTT, gRPC and raw sockets have no HTTP exchange to show (the tab is disabled), and the
proxy `CONNECT` request is not visible to the HTTP client (the proxy appears as `via`). The AI request is masked inside
the engine, so "Reveal secrets" cannot show its provider key, and a WebSocket upgrade is rebuilt from the response (no body).

## Headers the client manages

Some request headers describe the connection or the framing of the message, not the request. You can type them (a header
table is the place to test how a server reacts), and the client treats each one by a fixed rule, the same for `lh run`:

| Header | HTTP/1.1 | HTTP/2 |
|---|---|---|
| `Content-Length`, `Transfer-Encoding` | Not sent as typed. The client sets the framing from the body, so a wrong value cannot desynchronise the connection (and a typed `Transfer-Encoding: chunked` on a GET no longer makes the request wait for a body that never comes). A `Content-Length` equal to the real size is dropped without a note. | Same. |
| `Connection` | Sent as typed. `Connection: close` is honoured: the connection is closed after the response and the next request opens a new one. | Not sent (HTTP/2 has no connection headers). |
| `Keep-Alive`, `Proxy-Connection`, `Upgrade` | Sent as typed. | Not sent. |
| `TE` | Sent as typed. | Sent only as `TE: trailers`, otherwise not sent. |
| `Host` | Sent as typed. The request still goes to the address of the URL, so this tests virtual hosts. | Becomes the `:authority` of the request. The connection still goes to the URL's address. |
| `Accept-Encoding` | Sent as typed. Bodies compressed with gzip, deflate or br are still shown decoded. | Same. |
| `Expect: 100-continue` | Sent as typed; the body follows after the server's `100 Continue`. A server that never answers makes the request time out. | Same. |

The TLS server name (SNI) and the certificate host check always use the host of the URL, whatever `Host` says.
Whether a request used HTTP/1.1 or HTTP/2 is shown in the **Request** tab.

Whenever the client dropped or changed something you typed, the Request tab (and the Console tab; `lh run -v` prints it as `* note:` lines) says so with one note per header, for example `# Note: Connection: keep-alive was not sent: HTTP/2 has no connection
headers.` The headers listed above the note are the ones that really went on the wire. In the header editor a muted line under
the table explains the rule as soon as you type one of these names.

An HTTP/1.1 connection the server closed while it sat idle in the pool is replaced by a fresh one automatically. If the server
hangs up without answering on a fresh connection, the error reads "The server closed the connection before sending a
response" (not a bare `EOFException`). The SSE client applies the `Content-Length` / `Transfer-Encoding` rule too; WebSocket,
Socket.IO, MCP, AI and GraphQL-over-WebSocket requests build their own handshake headers and pass typed headers through
unchanged; GraphQL and SOAP over HTTP go through the same engine as above.

## A request file that cannot be read

The IDE opens a collection even when one file is malformed. `lh run` runs the readable requests but prints
`error: <file>: invalid request file: ...` for each unreadable request or folder file, says how many were not run, and
**exits with 3** so a typo cannot make a CI run look green. A malformed `_folder.yaml` counts too, because its inherited
headers, auth and variables would otherwise be dropped without a trace.

## When the server is not there

Every protocol above turns an unreachable server into a failed request with a one-line message (`Connection refused`,
`handshake failed`, deadline exceeded ...), prints it in the console report, records it as `error` in the JSON and JUnit
reports, and makes `lh run` exit with 1. No stack trace is shown.

A server whose certificate is not trusted fails the same way, with the reason, the certificate's fingerprint and the fix
(`lh tls trust HOST`, `--cacert FILE` or `--insecure`); see [tls.md](tls.md).

## Known limitations

- gRPC status codes are reported through the HTTP-style `status` field, so a gRPC request has no separate "HTTP status".
- Socket.IO: a server that offers no WebSocket upgrade (long-polling only) is refused; one request joins one namespace.
- MQTT: no persistent client-side session state across runs, no MQTT 5 enhanced authentication (AUTH), no
  outbound topic aliases; a run does not reconnect.
- SOAP: WS-Security covers UsernameToken and Timestamp, not XML Signature or Encryption. WSDL 2.0 and remote schema
  imports are not read.
