# MCP and LLM requests

Two request protocols for work on AI systems: `mcp` tests a Model Context Protocol server the way a client application
would talk to it, and `ai` sends chat requests to an LLM provider and lets you assert on the answer. Both run in
`lh run`, in CI, and in the desktop app like any other request: variables, secrets, inherited headers and auth, scripts,
assertions and reports all apply.

Every YAML block below is taken from the end-to-end tests (`modules/e2e/.../AiMcpE2eTest.kt`), which run these files
through the real CLI against in-process fake servers.

## MCP requests (`protocol: mcp`)

One request = connect, `initialize`, one operation, close. Lighthouse implements MCP revision **2025-06-18** and also
works with servers that negotiate 2025-03-26 or 2024-11-05. A server that answers with a newer revision is used anyway,
with a warning in the log.

```yaml
format: 1
name: Call echo
protocol: mcp
mcp:
  url: "{{mcpBase}}/mcp"
  operation: tools/call
  name: echo
  arguments: |
    {"text": "hello {{stage}}"}
assertions:
  - type: jsonpath
    path: $.content[0].text
    op: eq
    value: hello e2e
  - type: message-count        # notifications and server requests received
    op: eq
    value: "2"
scripts:
  post: |
    lh.test("the result is not a tool error", () => lh.expect(lh.response.json().isError).to.equal(undefined));
```

### Transports

| `transport` | What it does |
|---|---|
| `streamable-http` (default) | Every message is a POST to `url`. The server answers with JSON or with an event stream; the session id it issues (`Mcp-Session-Id`) and the negotiated `MCP-Protocol-Version` are sent on every later request. A stream that breaks before the result is resumed with `Last-Event-ID` when the server numbers its events. The session is ended with DELETE (`terminateSession: false` to skip). |
| `sse` | The 2024-11-05 HTTP+SSE transport: a GET event stream on `url`, whose `endpoint` event names where messages are POSTed. Set `protocolVersion: "2024-11-05"` for old servers. An endpoint on another origin is refused. |
| `auto` | Streamable HTTP first; on HTTP 400, 404 or 405 falls back to `sse`. |

**stdio is not supported, by design.** Lighthouse never starts programs, so it cannot launch `npx some-server` or any
other command. A request with `transport: stdio`, a `command:` / `args:` block, or a `url` that is really a command line fails
with this explanation:

> the stdio transport is not supported: Lighthouse never starts programs. Run the server with an HTTP transport (Streamable
> HTTP, or a bridge you start yourself) and set mcp.url to its endpoint, for example http://127.0.0.1:3000/mcp

To test a server that only speaks stdio, start it yourself in HTTP mode (most MCP SDKs have a Streamable HTTP option, and
stdio-to-HTTP bridges exist) and point `mcp.url` at it.

### Operations

| `operation` | Fields used |
|---|---|
| `initialize` | none; the response body is the server's `initialize` result (capabilities, `serverInfo`, `instructions`) |
| `ping` | |
| `tools/list`, `resources/list`, `resources/templates/list`, `prompts/list` | `cursor` (optional) |
| `tools/call` | `name`, `arguments` (JSON object text) |
| `resources/read` | `uri` |
| `prompts/get` | `name`, `arguments` |
| `completion/complete` | `name` (prompt) or `uri` (resource template), `argumentName`, `argumentValue` |
| `logging/setLevel` | `level` |
| anything else | sent as that JSON-RPC method with `params` (JSON object text). `params` also replaces the generated params of the operations above. |

Before a `tools/call`, the tool's `inputSchema` is fetched (`tools/list`) and the arguments are checked against it.
Violations are **warnings** in the log; the call is sent anyway, because sending invalid arguments is a legitimate test.
`validateArguments: false` skips the extra `tools/list`.

### The result

* The response body is the JSON-RPC `result`. Status is 200. Response headers `mcp-protocol-version`, `mcp-session-id`,
  `mcp-server` and `mcp-transport` describe the connection.
* A **tool error** (`isError: true` in the result) is a result: status 200, status text `OK (tool error)`. Assert on
  `$.isError`.
* A **protocol error** (a JSON-RPC error) fails the request with `MCP error <code>: <message>`. To test for an expected
  error, set `failOnError: false`: the response then has status 400 (`-32700`, `-32600`, `-32602`), 404 (`-32601`,
  `-32002`) or 500 and the body `{"error": {"code", "message", "data"}}`:

```yaml
format: 1
name: Protocol error asserted
protocol: mcp
mcp:
  url: "{{mcpBase}}/mcp"
  operation: resources/read
  uri: file:///missing
  failOnError: false
assertions:
  - type: status
    op: eq
    value: "404"
  - type: jsonpath
    path: $.error.code
    op: eq
    value: "-32002"
```

* Notifications (`notifications/progress`, `notifications/message`, `list_changed`...) and requests the server sends to
  the client are the request's **messages**: they show in the message log, count for `message-count`, and are available
  to scripts. `listenMs` keeps the session open after the result to collect late ones (it also opens the optional
  server-to-client GET stream).

### Requests from the server

| Server request | Answer |
|---|---|
| `roots/list` | the `roots` of the request (`uri`, optional `name`) |
| `sampling/createMessage` | `sampling.mode`: `reject` (default: error -1), `respond` (`sampling.response` is the JSON result; a canned assistant message when empty) or `unsupported` (capability not announced) |
| `elicitation/create` | `elicitation.mode`: `reject` (default: `{"action": "decline"}`), `respond` (`elicitation.response`, default `{"action": "accept", "content": {}}`) or `unsupported` |
| `ping` | `{}` |

```yaml
format: 1
name: Server asks for roots
protocol: mcp
mcp:
  url: "{{mcpBase}}/mcp"
  operation: tools/call
  name: ask_roots
  roots:
    - uri: file:///workspace/{{stage}}
      name: workspace
assertions:
  - type: jsonpath
    path: $.content[0].text
    op: eq
    value: "roots: file:///workspace/e2e"
```

### Headers, base URL and authorization

`headers`, the collection `baseUrl` (for a relative `url` such as `/mcp`) and `auth` are inherited from the folder and
the collection like for HTTP requests. Every HTTP request of the session carries them.

MCP servers that require OAuth answer 401 with a `WWW-Authenticate` header. By default Lighthouse handles that itself
(`mcp.oauth.auto`, on unless you switch it off), in `lh run` and in the desktop editor:

1. discovery: protected resource metadata (RFC 9728), then authorization server metadata (RFC 8414 or OpenID Connect);
2. a client: `oauth.clientId` if you set one, else a client remembered for that server, else dynamic registration
   (RFC 7591, public client) when the server offers it (`oauth.register: false` turns that off);
3. a token through the regular OAuth 2 machinery: authorization code with PKCE S256 and the RFC 8707 `resource`
   parameter, or client credentials when `oauth.clientSecret` is set; it is cached for the run (and across runs when a
   token store is configured), so later requests send it immediately;
4. the request is sent again, once.

```yaml
mcp:
  url: "{{mcpBase}}/mcp"
  operation: tools/list
  oauth:
    clientId: my-ci-client          # optional with dynamic registration
    clientSecret: "{{mcpSecret}}"   # a secret variable; with it the grant is client_credentials
    scope: mcp:tools                # default: what the server announces
```

**Headless runs never start an interactive grant.** Without a browser (`lh run` without `--open-browser` or
`--oauth-callback-url`) only client credentials, or a cached/refreshable token, can succeed; otherwise the run fails with
`automatic OAuth failed: ...` and says what to configure. The desktop app opens the system browser for the authorization
code grant. Nothing is attempted when the request already sends an `Authorization` header (your own header, or an `auth`
block): a 401 is then reported as is. With `oauth.auto: false` the 401 error lists what discovery found, ready to copy into
an explicit `auth` block:

```yaml
auth:
  type: oauth2
  config:
    grant_type: authorization_code      # PKCE S256 is the default for this grant
    authorization_url: https://auth.example.com/authorize
    access_token_url: https://auth.example.com/token
    client_id: my-registered-client
    client_auth_method: none
    scope: mcp:tools
    resource: https://mcp.example.com/mcp   # RFC 8707 resource indicator, required by MCP
```

The flow itself (browser, token storage, refresh) is the existing OAuth 2 support.

## LLM requests (`protocol: ai`)

```yaml
format: 1
name: Anthropic message
protocol: ai
ai:
  provider: anthropic
  apiKey: "{{apiKey}}"            # a secret variable or {{kp:Entry/password}}; never a literal key
  model: claude-opus-5-5
  system: You are terse.
  params:
    maxTokens: 1024
  messages:
    - role: user
      content: Say hello to {{stage}}.
assertions:
  - type: status
    op: eq
    value: "200"
  - type: ai.text
    op: contains
    value: Hello
  - type: ai.stopReason
    op: eq
    value: end_turn
  - type: ai.usage.outputTokens
    op: lt
    value: "100"
scripts:
  post: |
    lh.test("raw JSON and normalized view agree", () => {
      lh.expect(lh.response.json().content[0].text).to.equal(lh.ai.text);
      lh.expect(lh.ai.provider).to.equal("anthropic");
    });
```

### Providers

| `provider` | Endpoint (default `baseUrl` + path) | Key header |
|---|---|---|
| `anthropic` | `https://api.anthropic.com` + `/v1/messages` | `x-api-key`, plus `anthropic-version` (default `2026-10-21`, change with `apiVersion`) |
| `openai` | `https://api.openai.com/v1` + `/chat/completions` | `Authorization: Bearer` |
| `openai-responses` | `https://api.openai.com/v1` + `/responses` | `Authorization: Bearer` |
| `gemini` | `https://generativelanguage.googleapis.com` + `/v1beta/models/<model>:generateContent` (`:streamGenerateContent?alt=sse` when streaming) | `x-goog-api-key` |
| `raw` | `baseUrl` + `path`, both yours | `Authorization: Bearer` when `apiKey` is set |

`openai` is the format most local and self-hosted servers speak. Point `baseUrl` at them:
Ollama `http://127.0.0.1:11434/v1`, LM Studio `http://127.0.0.1:1234/v1`, vLLM `http://127.0.0.1:8000/v1`.
`apiKey` may stay empty for servers that need none.

`raw` posts `body` exactly as written (after `{{variables}}`) and still gives you streaming and, when the answer has
one of the known shapes, the normalized view.

When `apiKey` is set it is the credential: an inherited `Authorization` header is not sent along. Leave `apiKey`
empty to authenticate with headers or an `auth` block instead (for example an OAuth bearer token).

### Notes for the Anthropic Messages API

* `maxTokens` is required by the API; when you leave it out Lighthouse sends 16000 (64000 when streaming).
* With `anthropic-version: 2026-10-21` the API rejects `temperature`, `topP` and `topK` (HTTP 400). Lighthouse sends
  what you configured and warns in the log.
* Current model ids: `claude-opus-5-5`, `claude-sonnet-5-5`, `claude-haiku-5-5`, `claude-fable-5-2`.
* `params.effort` becomes `output_config.effort`. Anything else goes through `extraBody`, for example
  `extraBody: '{"thinking": {"type": "adaptive", "display": "summarized"}}'`.
* `toolChoice: required` or a tool name is sent as `{"type": "any"}` / `{"type": "tool"}`; the newest models only accept
  `auto` and answer 400 to forced choices.
* Always check `ai.stopReason` before trusting `ai.text`: `refusal` and `max_tokens` are successful HTTP responses. To
  let the API retry a refusal on another model, add header `anthropic-beta: server-side-fallback-2026-07-01` and
  `extraBody: '{"fallbacks": [{"model": "claude-opus-4-8"}]}'`.
* Beta features: add the `anthropic-beta` header under `headers`.

### Notes for the Gemini API

The native adapter speaks the public `generateContent` REST shapes (checked against the current API reference).
`system` becomes `systemInstruction`; `params` map to `generationConfig` (`maxOutputTokens`, `temperature`, `topP`, `topK`,
`stopSequences`, `seed`; `effort` becomes `thinkingConfig.thinkingLevel`); tools become `functionDeclarations` with the schema in
`parametersJsonSchema`; `toolChoice` becomes `toolConfig.functionCallingConfig` (`auto`, `none`, `any`/`required`, or a tool name
as `ANY` with `allowedFunctionNames`). Images are `inlineData` (or `fileData` for a `url`, which Gemini only accepts for
its own file URIs). Gemini does not always give function calls an id; Lighthouse then names them `call_<n>`.
The model's content goes back unchanged in conversations (thought signatures included). Mapping to the normalized view:
`STOP` is `end_turn` (`tool_use` when the content has a function call), `MAX_TOKENS` is `max_tokens`, safety-style finish
reasons and a blocked prompt are `content_filter` (`rawStopReason` has the original); usage is `promptTokenCount`,
`candidatesTokenCount` + `thoughtsTokenCount`, `totalTokenCount`, `cachedContentTokenCount`; thought parts are `thinking`.
Its OpenAI-compatible endpoint also works through the `openai` provider.

### Messages, images and tools

`content` is plain text. `parts` adds mixed content: `text`; `image` with `url`, or `file` (relative to the collection)
or base64 `data` plus `mediaType`; and, to replay a tool exchange by hand, `tool_use` (`id`, `name`, `input`) on an
assistant message followed by `tool_result` (`toolUseId`, `text`, `isError`) on a user message.

Tools are JSON Schema definitions. `extra` is merged into the generated definition for provider-specific fields.

### Streaming

`stream: true` reads the provider's event stream. Each text delta is a message (visible live in the app, counted by
`message-count`). The response body is the final message reassembled into the provider's ordinary, non-streaming JSON,
so the same assertions work with and without streaming. `ai.timeToFirstTokenMs` is only set for streams.

### Conversation mode: canned tool results

With `toolResults`, Lighthouse plays the tool side of the conversation: when the model stops to call tools and each of
them has a result here (`"*"` matches any tool), the results are sent back and the model is called again, up to
`maxTurns` model calls. A result starting with `ERROR:` is sent as a failed tool call.

```yaml
format: 1
name: Anthropic tool conversation
protocol: ai
ai:
  provider: anthropic
  apiKey: "{{apiKey}}"
  model: claude-opus-5-5
  stream: true
  messages:
    - role: user
      content: What is the weather in Paris?
  tools:
    - name: get_weather
      description: Get current weather for a location
      schema: |
        {"type": "object", "properties": {"location": {"type": "string"}}, "required": ["location"]}
  toolResults:
    get_weather: 18°C and sunny
  maxTurns: 3
assertions:
  - type: ai.turns
    op: eq
    value: "2"
  - type: ai.allToolCalls[0].name
    op: eq
    value: get_weather
  - type: ai.allToolCalls[0].arguments
    op: json-schema
    value: '{"type": "object", "required": ["location"], "properties": {"location": {"const": "Paris"}}}'
  - type: ai.text
    op: eq
    value: "The weather: 18°C and sunny."
```

The model's turn is sent back unchanged (thinking blocks and their signatures included), as the providers require.
Without `toolResults` (and without a script hook) the request ends at the first answer and you assert on `ai.toolCalls`.

### Conversation mode: results computed by a script

For results that depend on the arguments, register a handler in the **pre-request script**. It is used for every tool call
that has no canned result (canned results win; `maxTurns` still applies). It may be synchronous or `async`, and may return
a string or any JSON value (sent as JSON text); returning nothing ends the conversation there; throwing sends the message back
as a failed tool call.

```yaml
scripts:
  pre: |
    lh.ai.onToolCall(async (call) => {
      // call: { id, name, arguments (parsed, null if the model sent invalid JSON), argumentsRaw }
      if (call.name === "get_weather") return { tempC: call.arguments.location === "Paris" ? 18 : 25 };
      throw new Error("unexpected tool " + call.name);
    });
```

How it runs: each tool call evaluates the pre-request scripts again in a fresh context (scripts are isolated and cannot be
kept alive across the model call), then calls the handler. Keep top-level code cheap and free of side effects: in these runs
variable writes, request changes and `lh.test` results are discarded, only `console.log` output reaches the log. Only
scripts whose text contains `onToolCall` are re-run. The hook needs a trusted collection like every script.

### The normalized view

The response body is always the provider's own JSON. Next to it, every provider's answer is mapped to one shape:

| Field | Meaning |
|---|---|
| `text` | the text of the last model message |
| `toolCalls[]` | `id`, `name`, `arguments` (parsed JSON, `null` when the model produced invalid JSON), `argumentsRaw` |
| `stopReason` | `end_turn`, `max_tokens`, `tool_use`, `stop_sequence`, `refusal`, `pause_turn`, `content_filter`, or the provider's value; `rawStopReason` is always the provider's |
| `usage` | `inputTokens`, `outputTokens`, `totalTokens`, `cacheReadTokens`, `cacheWriteTokens` of the last call |
| `turns`, `allToolCalls[]`, `totalUsage` | over the whole conversation |
| `latencyMs`, `timeToFirstTokenMs`, `streamed` | timing |
| `model`, `id`, `provider`, `thinking` | as reported |
| `error` | `status`, `type`, `message` when the provider answered with an HTTP error |

* **Assertions**: `type: ai.<field>` (`ai.text`, `ai.toolCalls[0].name`, `ai.usage.outputTokens`...), or `type: ai` with
  `path`. Operators: those of `jsonpath` assertions, plus `regex` and `json-schema` (text is parsed as JSON first, then
  validated against the schema in `value`).
* **Scripts**: `lh.ai` is the object above; `lh.response.json()` / `pm.response.json()` is the raw provider JSON. In pre-request scripts
  `lh.ai.onToolCall(fn)` is available (see above).
* It also travels as the response header `lh-ai`, which is where reports show it.

A provider error (wrong key, bad parameter, rate limit) is an ordinary response: assert on `status` or `ai.error.type`.
Transport failures and an error event inside a stream fail the request.

### Keys

Put the key in a secret environment variable, a `.env` value or a KeePass entry and reference it (`{{apiKey}}`,
`{{kp:Anthropic/password}}`). Lighthouse sends it only in the provider's key header; it is not part of the logged
request body, and secret values are masked in console output and reports.

## Limits

* No stdio transport for MCP (by design; run the server over HTTP).
* MCP: one operation per request. Subscriptions (`resources/subscribe`) can be sent, and updates collected with
  `listenMs`, but there is no long-lived interactive session in `lh run`; the desktop MCP panel keeps a session open.
* MCP OAuth: needs the server's metadata documents and, for a headless run, client credentials or a cached token (see
  above). A token the server rejects after it was cached is dropped and obtained again once per request; a revoked refresh
  token ends in the explanatory error. The desktop's MCP server browser authorizes on connect the same way.
* AI: audio and file parts are not modelled; send them with `raw` or `extraBody`. The Gemini adapter is tested against the
  built-in fake, not the live service.
* AI: the script hook re-runs the pre-request scripts per tool call (see above); it is not a long-lived session.
* The Responses-style adapter and `max_completion_tokens` (sent instead of `max_tokens` only for `api.openai.com`)
  follow the published API shapes and are tested against the built-in fake, not against the live service.
