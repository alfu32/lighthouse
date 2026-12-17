# Syntax highlighting and code folding

Every editor and viewer in the app that shows code or structured text is a `CodeEditor` (module `lh-editor`) with a language profile.
A profile gives it colours (strings, comments, numbers, keywords, `{{variables}}` on top) and fold regions. Which language an
editor uses is decided in one place per editor: the `EditorSpot` registry (`modules/app-desktop/.../ui/EditorSpot.kt`) for the
starting language, and `lh.editor.Languages` for everything that depends on content:

- `Languages.forContentType(contentType, sample)` maps a media type (`application/problem+json`, `text/html; charset=utf-8`,
  `application/x-yaml`, `image/svg+xml` ...) to a language and falls back on `Languages.sniff(sample)` when the type says
  nothing (missing, `text/plain`, `application/octet-stream`). Sniffing looks at the first characters: JSON (`{` / `[` that look
  like JSON), XML (`<?xml`, `<tag`), HTML (doctype / `<html`), YAML (`---`, or at least two `key:` / `- ` lines), PEM, a raw HTTP message.
  Response bodies, runner results, the sent-request view, request bodies, inherited bodies and examples all call it.
- `Languages.forMessage(text)`: JSON when it looks like JSON (composers) or really parses (`strict`, frame viewers), else plain.
- `Languages.forFileName(name)`: `.yaml`, `Dockerfile`, `.env` ...
- `CodegenLanguages.editorLanguage(target.language)`: the generator target's language; a test checks that every target of
  every kind (`client`, `server`, `infra`, `idp`, `snippet`) maps to a registered profile.

## Where each language is used

| `Spot` | Where | Shows | Before | Now | Rule |
|---|---|---|---|---|---|
| `REQUEST_BODY` | Request > Body | request body text | json, switched to xml / plain by body type | `json` | body type (JSON/XML/Text), else the Content-Type, else sniffed content |
| `REQUEST_BODY_INHERITED` | Request > Body (inherited) | default body of a parent folder or collection | json always | `json` | Content-Type of the inherited body, else sniffed |
| `REQUEST_PRE_SCRIPT` | Request > Scripts | pre-request script | javascript | `javascript` | - |
| `REQUEST_POST_SCRIPT` | Request > Scripts | post-response script | javascript | `javascript` | - |
| `REQUEST_TESTS` | Request > Scripts | tests script | javascript | `javascript` | - |
| `KEY_VALUE_TEXT` | Request > Headers, Variables (Text mode) | raw headers / variables | properties / yaml / headers per format (unchanged) | `headers` | the text format: headers, properties (.env) or YAML |
| `RESPONSE_BODY` | Response > Body | response body | by Content-Type; sniffing knew JSON, XML, HTML only | `plain` | Content-Type, else sniffed (JSON, XML, HTML, YAML ...) |
| `RUNNER_RESPONSE_BODY` | Runner > selected result | response body of a run result | same limited rule | `plain` | Content-Type, else sniffed |
| `SENT_REQUEST` | Response > Request | the HTTP messages that went on the wire | plain | `http` | headers by name, body by its Content-Type |
| `MOCK_LOG_REQUEST` | Mock > log > Request | a received request (request line, headers, preview) | plain text area (no colours) | `http` | - |
| `SCOPE_PRE_SCRIPT` | Collection / folder settings > Scripts | pre-request script | javascript | `javascript` | - |
| `SCOPE_POST_SCRIPT` | Collection / folder settings > Scripts | post-response script | javascript | `javascript` | - |
| `SCOPE_TESTS` | Collection / folder settings > Scripts | tests script | javascript | `javascript` | - |
| `SCRIPT_LIBRARY` | Scripts sidebar > library file tab | a script library (`_scripts/*.js`, global `scripts/*.js`) | - | `javascript` | - |
| `SCOPE_DOCS` | Collection / folder settings > Docs | documentation | markdown | `markdown` | - |
| `INHERITED_SCRIPT` | Request > Scripts (inherited) | scripts inherited from folders | javascript | `javascript` | - |
| `CODEGEN_PREVIEW` | Generate code | generated snippet or project file | by target, but 16 target languages had no profile and showed plain (shell, powershell, hcl, nginx, elixir, php, ruby, dart, swift, lua, perl, r, scala, http, cpp, c) | `plain` | the generator target's language (every codegen target has a profile) |
| `GRAPHQL_QUERY` | GraphQL | query / mutation / subscription | graphql | `graphql` | - |
| `GRAPHQL_VARIABLES` | GraphQL | variables | json | `json` | - |
| `GRPC_MESSAGE` | gRPC | request message | json | `json` | - |
| `PROTO_SCRIPT` | WebSocket / SSE / Socket.IO / MQTT / gRPC / TCP > Scripts | scripts of a protocol request | javascript | `javascript` | - |
| `WS_COMPOSER` | WebSocket / Socket.IO / MQTT composer | message to send | plain | `plain` | JSON while the text parses as JSON, else plain |
| `NET_PAYLOAD` | TCP / UDP | payload text | plain | `plain` | raw bytes as text: plain |
| `SOAP_BODY` | SOAP | body XML | xml | `xml` | - |
| `SOAP_ENVELOPE` | SOAP | full envelope XML | xml | `xml` | - |
| `SOAP_HEADERS` | SOAP | header blocks XML | xml | `xml` | - |
| `SOAP_RESPONSE` | SOAP | response XML | xml | `xml` | - |
| `SOAP_PREVIEW` | SOAP | envelope that will be sent | plain text area (no colours) | `xml` | - |
| `MCP_ARGUMENTS` | MCP | tool arguments | json | `json` | - |
| `MCP_PARAMS` | MCP | raw request params | json | `json` | - |
| `MCP_SAMPLING_RESPONSE` | MCP | sampling reply | json | `json` | - |
| `MCP_ELICITATION_RESPONSE` | MCP | elicitation reply | json | `json` | - |
| `AI_SYSTEM` | AI | system prompt | plain | `plain` | prose: plain |
| `AI_CONTENT` | AI | user message | plain | `plain` | prose: plain |
| `AI_TOOL_SCHEMA` | AI | tool JSON schema | json | `json` | - |
| `AI_EXTRA_BODY` | AI | extra request body fields | json | `json` | - |
| `AI_RAW_BODY` | AI | raw request body | json | `json` | - |
| `FRAME_DETAIL` | Protocol panels > frame list | selected frame | plain text area (no colours) | `plain` | JSON while the frame parses as JSON, else plain |
| `SESSION_YAML` | Session designer | session file | yaml | `yaml` | - |
| `OAUTH_TRACE` | OAuth > Flow trace | redacted flow trace | plain | `http` | request lines, headers and bodies |
| `SQL_QUERY` | SQL | statements (with schema completion after Refresh schema) | sql | `sql` | - |
| `SQL_CELL` | SQL > result grid | a cell opened in the viewer | plain | `plain` | JSON cells as JSON, other values plain |
| `GIT_DIFF` | Git | text diff of the selected file | text pane with hand-made line colours | `diff` | - |

### Text areas that stay plain on purpose

They show prose, logs or mixed reports, not a language: the response Console and Error tabs, the runner Console and the result
summary text, the OAuth token view (a report with a JWT header, claims and times), TLS certificate reports (a report followed by a
PEM block), MCP tool details (prose plus schemas), the AI answer and tool-call list (streamed prose), TCP/UDP hex dump, text and
transcript, the session designer's step details and logs, variable popover notes and the font dialog preview. The Git commit
message box is prose. The hex viewer, image preview and viewer selector are the body viewer (`BodyViewer`), which itself hosts the
text editors above.

## Languages

Aliases resolve to the canonical id (`js` -> `javascript`, `yml` -> `yaml`, `sh` / `shell` / `bash` -> `shellscript`,
`terraform` -> `hcl`, `json5` -> `jsonc`, `objc` -> `objective-c`, ...).

| Language id | Highlights | Folds |
|---|---|---|
| `plain` | nothing (only `{{variables}}`) | none |
| `json` | keys, strings, numbers, `true` / `false` / `null` | `{}` `[]` |
| `jsonc` | JSON plus comments, single-quoted and bare keys (JSON5) | `{}` `[]`, block comments, regions |
| `xml` | tags, attributes, values, entities, processing instructions, comments and CDATA over several lines | element pairs (also multi-line open tags), comments, CDATA, doctype, processing instructions |
| `html` | as `xml`, void elements | as `xml`; `<script>` / `<style>` content is skipped; names are case-insensitive |
| `yaml` | keys, scalars, anchors, tags, comments, `|` / `>` block scalars as strings across lines | mappings, sequences (also at the key's indentation), each sequence item, block scalars, `---` documents, multi-line flow collections |
| `toml` | tables, keys, strings, multi-line strings, dates | `[table]` sections, arrays, multi-line strings |
| `ini` | sections, keys, comments (`;` `#`) | `[section]` |
| `properties` | keys, `export`, comments; also `.env` (alias `dotenv`) | none |
| `headers` | header names, comments | none |
| `csv` | separators, quoted fields, numbers (also tsv) | none |
| `http` | request line, status line, header names; the body is highlighted by the message's `Content-Type` (JSON, XML, HTML, YAML, JavaScript, GraphQL, CSS, Markdown, CSV, TOML, SQL), several messages in one text | headers block, body |
| `diff` | file headers, hunk headers, added and removed lines | files, hunks |
| `pem` | `BEGIN` / `END` lines, base64 body, headers | BEGIN..END blocks |
| `markdown` | headings, inline code, bold, links, list markers, quotes, fenced code | headings (until the next same or higher level), fenced code blocks |
| `javascript` | keywords, strings, template literals over lines, numbers, comments, decorators, calls | `{}` `[]` `()`, block comments, template literals, regions |
| `typescript` | as JavaScript plus types and modifiers | as JavaScript |
| `graphql` | keywords, variables, directives, types, fields, `"""` descriptions | selection sets, arguments, descriptions |
| `protobuf` | keywords, scalar types, comments | messages, services, enums |
| `python` | keywords, decorators, strings, `'''` and `"""` over lines, comments | indentation after `:`, brackets, triple-quoted strings, regions |
| `c`, `cpp`, `objective-c`, `csharp`, `go`, `java`, `kotlin`, `rust`, `swift`, `dart`, `scala`, `groovy`, `php` | keywords, types, constants, annotations, strings (incl. raw / triple / backtick strings over lines), numbers (hex, binary, underscores), comments (line, block), preprocessor, `$vars` | braces, brackets, parentheses, block comments, multi-line strings, `// region` |
| `ruby`, `lua`, `elixir` | keywords, symbols / atoms, strings, comments, `=begin`..`=end`, `--[[ ]]`, heredoc-style strings | indentation, brackets, block comments |
| `perl`, `r`, `powershell` | keywords, variables, cmdlets, here-strings, `<# #>` comments | brackets, block comments |
| `css` | selectors, properties, colours, units, `@rules`, `!important` | rule blocks, comments |
| `sql` | keywords (case-insensitive), types, functions, strings, comments | parentheses, block comments |
| `shellscript` | commands, flags, variables, keywords, quoted strings over lines (cURL snippets) | braces, multi-line quoted strings |
| `dockerfile` | instructions, flags, variables, comments | none |
| `hcl` | blocks, attributes, interpolation `${...}`, comments | braces, brackets, regions |
| `nginx` | directives, variables, sizes, comments | `{}` blocks |

## How it works

- Colours come from a per-line tokenizer (`RegexSyntaxHighlighter`). Constructs that continue on the next line (block comments,
  triple-quoted and template strings, CDATA, YAML block scalars, Markdown fences, the body of an HTTP message) are carried as a small
  integer state from line to line. The editor keeps the state at the start of every line in an array that is extended lazily
  (`endState` is a regex-free scan) and cut back at the first edited line, so a keystroke recolours at most the lines whose state
  really changed, and a 30 MB document is not rescanned. Tokens are cached per (state, line).
- Folds come from `FoldingEngine` (one linear pass per fold kind, never throws on malformed text): brackets, comment/string
  regions, XML tags (a real tag scanner: multi-line tags, quotes containing `>`, comments, CDATA, processing instructions,
  self-closing, mismatched tags), YAML (indentation tree, sequences at the key's indentation, block scalars, documents, flow
  collections), indentation, Markdown, sections, HTTP, diff and PEM. Big documents (over 1 million characters) fold in a background thread.
- The gutter shows `-` / `+` for foldable lines; click it, or use the keymap: fold, unfold, fold all, unfold all (`Ctrl+Shift+[` / `Ctrl+Shift+]` at the caret, `Ctrl+Shift+-` / `Ctrl+Shift++` for all; see [editor-keys.md](editor-keys.md)). Read-only viewers fold too, and folds are recomputed after `setText`,
  `setLanguage` and edits.

## Tests

`lh-editor`: `LanguageTokensTest` (token roles at chosen offsets of a realistic sample per language, `src/test/resources/lang`),
`LanguageFoldsTest` (expected fold ranges, tricky XML and YAML), `LanguageRobustnessTest` (random truncations and splices, huge and
deeply nested input, 5 MB XML / YAML under a time budget), `LanguageEditorTest` (the component: read-only viewers, `setText` on an
existing editor, gutter click, fold shortcuts, multi-line state after edits). `app-desktop`: `EditorLanguagesTest` (every language id
in use and every codegen target resolves, content-type mapping and sniffing, this document lists every editor), and the GUI test
`EditorLanguagesGuiTest` (a YAML and an XML response, the XML body editor and the YAML variables editor are coloured and fold on a gutter click).
Screenshots: `./gradlew :app-desktop:languageShots` writes `lang-yaml-fold.png`, `lang-xml-fold.png`, `lang-http.png`, `lang-snippet.png`.
