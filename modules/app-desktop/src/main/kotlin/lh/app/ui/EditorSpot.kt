package lh.app.ui

import lh.editor.Languages

/**
 * Every place in the app that shows code or structured text in a [lh.editor.CodeEditor], with the language it starts in
 * ([language]) and, for editors whose content varies, the rule that picks the language afterwards ([rule]).
 * The single registry the language tests enumerate and docs/editor-languages.md is checked against.
 */
enum class EditorSpot(val where: String, val shows: String, val language: String, val rule: String = "") {
    REQUEST_BODY("Request > Body", "request body text", Languages.JSON, "body type (JSON/XML/Text), else the Content-Type, else sniffed content"),
    REQUEST_BODY_INHERITED("Request > Body (inherited)", "default body of a parent folder or collection", Languages.JSON, "Content-Type of the inherited body, else sniffed"),
    REQUEST_PRE_SCRIPT("Request > Scripts", "pre-request script", Languages.JAVASCRIPT),
    REQUEST_POST_SCRIPT("Request > Scripts", "post-response script", Languages.JAVASCRIPT),
    REQUEST_TESTS("Request > Scripts", "tests script", Languages.JAVASCRIPT),
    KEY_VALUE_TEXT("Request > Headers, Variables (Text mode)", "raw headers / variables", Languages.HEADERS, "the text format: headers, properties (.env) or YAML"),
    RESPONSE_BODY("Response > Body", "response body", Languages.PLAIN, "Content-Type, else sniffed (JSON, XML, HTML, YAML ...)"),
    RUNNER_RESPONSE_BODY("Runner > selected result", "response body of a run result", Languages.PLAIN, "Content-Type, else sniffed"),
    SENT_REQUEST("Response > Request", "the HTTP messages that went on the wire", Languages.HTTP, "headers by name, body by its Content-Type"),
    MOCK_LOG_REQUEST("Mock > log > Request", "a received request (request line, headers, preview)", Languages.HTTP),
    SCOPE_PRE_SCRIPT("Collection / folder settings > Scripts", "pre-request script", Languages.JAVASCRIPT),
    SCOPE_POST_SCRIPT("Collection / folder settings > Scripts", "post-response script", Languages.JAVASCRIPT),
    SCOPE_TESTS("Collection / folder settings > Scripts", "tests script", Languages.JAVASCRIPT),
    SCRIPT_LIBRARY("Scripts sidebar > library file tab", "a script library (`_scripts/*.js`, global `scripts/*.js`)", Languages.JAVASCRIPT),
    SCOPE_DOCS("Collection / folder settings > Docs", "documentation", Languages.MARKDOWN),
    INHERITED_SCRIPT("Request > Scripts (inherited)", "scripts inherited from folders", Languages.JAVASCRIPT),
    CODEGEN_PREVIEW("Generate code", "generated snippet or project file", Languages.PLAIN, "the generator target's language (every codegen target has a profile)"),
    GRAPHQL_QUERY("GraphQL", "query / mutation / subscription", Languages.GRAPHQL),
    GRAPHQL_VARIABLES("GraphQL", "variables", Languages.JSON),
    GRPC_MESSAGE("gRPC", "request message", Languages.JSON),
    PROTO_SCRIPT("WebSocket / SSE / Socket.IO / MQTT / gRPC / TCP > Scripts", "scripts of a protocol request", Languages.JAVASCRIPT),
    WS_COMPOSER("WebSocket / Socket.IO / MQTT composer", "message to send", Languages.PLAIN, "JSON while the text parses as JSON, else plain"),
    NET_PAYLOAD("TCP / UDP", "payload text", Languages.PLAIN, "raw bytes as text: plain"),
    SOAP_BODY("SOAP", "body XML", Languages.XML),
    SOAP_ENVELOPE("SOAP", "full envelope XML", Languages.XML),
    SOAP_HEADERS("SOAP", "header blocks XML", Languages.XML),
    SOAP_RESPONSE("SOAP", "response XML", Languages.XML),
    SOAP_PREVIEW("SOAP", "envelope that will be sent", Languages.XML),
    MCP_ARGUMENTS("MCP", "tool arguments", Languages.JSON),
    MCP_PARAMS("MCP", "raw request params", Languages.JSON),
    MCP_SAMPLING_RESPONSE("MCP", "sampling reply", Languages.JSON),
    MCP_ELICITATION_RESPONSE("MCP", "elicitation reply", Languages.JSON),
    AI_SYSTEM("AI", "system prompt", Languages.PLAIN, "prose: plain"),
    AI_CONTENT("AI", "user message", Languages.PLAIN, "prose: plain"),
    AI_TOOL_SCHEMA("AI", "tool JSON schema", Languages.JSON),
    AI_EXTRA_BODY("AI", "extra request body fields", Languages.JSON),
    AI_RAW_BODY("AI", "raw request body", Languages.JSON),
    FRAME_DETAIL("Protocol panels > frame list", "selected frame", Languages.PLAIN, "JSON while the frame parses as JSON, else plain"),
    SESSION_YAML("Session designer", "session file", Languages.YAML),
    OAUTH_TRACE("OAuth > Flow trace", "redacted flow trace", Languages.HTTP, "request lines, headers and bodies"),
    SQL_QUERY("SQL", "statements (with schema completion after Refresh schema)", Languages.SQL),
    SQL_CELL("SQL > result grid", "a cell opened in the viewer", Languages.PLAIN, "JSON cells as JSON, other values plain"),
    GIT_DIFF("Git", "text diff of the selected file", Languages.DIFF),
;
}
