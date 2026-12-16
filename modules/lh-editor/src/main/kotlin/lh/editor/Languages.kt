package lh.editor

/**
 * Language ids of the built-in [LanguageProfile]s and the one place that maps content types, file names and content samples to
 * them. Hosts refer to these constants instead of string literals, so a test can enumerate every id in use.
 */
object Languages {
    const val PLAIN = "plain"
    const val JSON = "json"
    const val JSONC = "jsonc"
    const val XML = "xml"
    const val HTML = "html"
    const val YAML = "yaml"
    const val JAVASCRIPT = "javascript"
    const val TYPESCRIPT = "typescript"
    const val GRAPHQL = "graphql"
    const val PROTOBUF = "protobuf"
    const val PYTHON = "python"
    const val MARKDOWN = "markdown"
    const val HTTP = "http"
    const val HEADERS = "headers"
    const val PROPERTIES = "properties"
    const val INI = "ini"
    const val TOML = "toml"
    const val CSV = "csv"
    const val SHELL = "shellscript"
    const val SQL = "sql"
    const val DIFF = "diff"
    const val PEM = "pem"
    const val CSS = "css"
    const val DOCKERFILE = "dockerfile"
    const val HCL = "hcl"
    const val NGINX = "nginx"

    /** Languages an HTTP message body can be highlighted as (index = position in the highlighter's state). */
    val embeddedBodyLanguages: List<String> = listOf(PLAIN, JSON, XML, HTML, YAML, JAVASCRIPT, GRAPHQL, CSS, MARKDOWN, CSV, TOML, SQL)

    /**
     * The language of a body with [contentType] (parameters allowed, may be null). When the content type says nothing useful
     * (missing, `text/plain`, `application/octet-stream`, a generic type) the start of the content, [sample], is sniffed.
     */
    fun forContentType(contentType: String?, sample: String = ""): String {
        val ct = contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        val byType = when {
            ct.isEmpty() -> null
            ct.endsWith("json") || ct.endsWith("+json") || "json" in ct -> JSON
            ct.contains("html") -> HTML
            ct.contains("xml") || ct.endsWith("+xml") || ct.contains("wsdl") || ct.contains("svg") -> XML
            ct.contains("javascript") || ct.contains("ecmascript") -> JAVASCRIPT
            ct.contains("typescript") -> TYPESCRIPT
            ct.contains("yaml") || ct.contains("yml") -> YAML
            ct.contains("graphql") -> GRAPHQL
            ct.contains("markdown") -> MARKDOWN
            ct == "text/css" -> CSS
            ct.contains("csv") || ct.contains("tab-separated") -> CSV
            ct.contains("toml") -> TOML
            ct.contains("sql") -> SQL
            ct.contains("diff") || ct.contains("patch") -> DIFF
            ct.contains("x-pem") || ct.contains("pkix") || ct.contains("x509") -> PEM
            ct.contains("x-sh") || ct.contains("shellscript") -> SHELL
            ct.contains("x-python") -> PYTHON
            ct == "text/x-properties" || ct.contains("java-properties") -> PROPERTIES
            else -> null
        }
        return byType ?: sniff(sample)
    }

    /** Guesses the language from the first characters of [sample]; [PLAIN] when unsure. */
    fun sniff(sample: String): String {
        val head = sample.take(4096).trimStart('﻿', ' ', '\t', '\r', '\n')
        if (head.isEmpty()) return PLAIN
        val c = head[0]
        if (c == '{' || c == '[') return if (looksLikeJson(head)) JSON else PLAIN
        if (c == '<') {
            val lower = head.take(64).lowercase()
            return when {
                lower.startsWith("<!doctype html") || lower.startsWith("<html") -> HTML
                lower.startsWith("<?xml") -> XML
                head.length > 1 && (head[1].isLetter() || head[1] == '!' || head[1] == '?') -> if (lower.startsWith("<!doctype") || lower.contains("<body") || lower.contains("<head")) HTML else XML
                else -> PLAIN
            }
        }
        if (head.startsWith("-----BEGIN ")) return PEM
        if (head.startsWith("diff --git ") || (head.startsWith("--- ") && head.contains("\n+++ "))) return DIFF
        if (head.startsWith("---") && (head.length == 3 || head[3].isWhitespace())) return YAML
        if (head.startsWith("HTTP/") || Regex("""^[A-Z]{3,8} \S+ HTTP/\d""").containsMatchIn(head)) return HTTP
        if (looksLikeYaml(head)) return YAML
        return PLAIN
    }

    /**
     * Language of a message or frame: JSON when it looks like JSON (when [strict], only if it really parses), else [PLAIN].
     * Used by composers (lenient: a half-typed object stays JSON) and frame viewers (strict).
     */
    fun forMessage(text: String, strict: Boolean = false): String {
        val t = text.trimStart()
        if (t.isEmpty() || (t[0] != '{' && t[0] != '[')) return PLAIN
        if (!strict) return JSON
        return if (text.length > 2_000_000 || Formatters.prettyJson(text) != null) JSON else PLAIN
    }

    private fun looksLikeJson(head: String): Boolean {
        // `[1, 2]` and `{"a": 1}` yes; `[INFO] starting` and `{{var}}` no
        if (head.startsWith("{{")) return false
        val second = head.drop(1).trimStart().firstOrNull() ?: return true
        return when (head[0]) {
            '{' -> second == '"' || second == '}' || second == '\'' || second == '\n'
            else -> second == '{' || second == '[' || second == '"' || second == ']' || second.isDigit() || second == '-' || second == 't' && head.contains("true") || second == 'n' && head.contains("null") || second == 'f' && head.contains("false")
        }
    }

    private val yamlKey = Regex("""^[A-Za-z_][\w.-]*:(?:\s|$)""")
    private val yamlItem = Regex("""^-\s+\S""")

    private fun looksLikeYaml(head: String): Boolean {
        var keys = 0
        var n = 0
        for (raw in head.lineSequence()) {
            if (n++ > 12) break
            val l = raw.trimEnd()
            if (l.isBlank() || l.startsWith("#")) continue
            val t = l.trimStart()
            if (yamlKey.containsMatchIn(t) || yamlItem.containsMatchIn(t)) keys++ else if (l.startsWith(" ") || l.startsWith("\t")) continue else return false
        }
        return keys >= 2
    }

    /** The language for a file name (`*.yaml`, `Dockerfile`, `.env` ...); [PLAIN] when unknown. */
    fun forFileName(name: String): String {
        val n = name.substringAfterLast('/').substringAfterLast('\\').lowercase()
        if (n == "dockerfile" || n.startsWith("dockerfile.")) return DOCKERFILE
        if (n == ".env" || n.startsWith(".env.")) return PROPERTIES
        if (n == "nginx.conf") return NGINX
        val ext = n.substringAfterLast('.', "")
        return if (ext.isEmpty()) PLAIN else LanguageProfiles.normalize(ext)
    }
}
