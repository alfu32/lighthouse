package lh.vars.text

import lh.model.KeyValue

/** A problem found while parsing raw text. [line] and [column] are 1-based; column 0 means "whole line". */
data class TextIssue(val line: Int, val column: Int, val message: String)

/** [value] is always usable (best effort) even when [issues] is not empty. Parsers never throw. */
data class ParseResult<T>(val value: T, val issues: List<TextIssue> = emptyList()) {
    val ok: Boolean get() = issues.isEmpty()
}

/**
 * Raw-text forms of a variable table. Two syntaxes, both lossless for `KeyValue(key, value, enabled, secret)`:
 *
 * `.properties` style (see [parseProperties]):
 * ```
 * # a comment
 * host=api.example.com
 * @secret token=abc{{suffix}}
 * #! legacy=off            <- a disabled row
 * #! @secret old=x         <- a disabled secret row
 * ```
 * YAML style (see [parseYaml]): nested maps flatten to absolute dotted names; flags use tags.
 * ```
 * scope:
 *   subscope:
 *     var1: value/{{expression}}
 *     var2: !secret hunter2
 *     var3: !off disabled value
 * ```
 * is the same as `scope.subscope.var1`, `scope.subscope.var2` (secret), `scope.subscope.var3` (disabled).
 */
object VarsText {
    fun parseProperties(text: String): ParseResult<List<KeyValue>> = PropertiesCodec.parse(text)
    fun formatProperties(vars: List<KeyValue>): String = PropertiesCodec.format(vars)
    fun parseYaml(text: String): ParseResult<List<KeyValue>> = YamlVarsCodec.parse(text)
    fun formatYaml(vars: List<KeyValue>): String = YamlVarsCodec.format(vars)
}

/**
 * Raw-text form of a header table: one `Header-Name: value` per line (see [parse]).
 * ```
 * Content-Type: application/json
 * Authorization: Bearer {{token}}
 * # X-Debug: 1            <- a disabled row (a line starting with `#` or `//`)
 * ```
 */
object HeadersText {
    fun parse(text: String): ParseResult<List<KeyValue>> = HeadersCodec.parse(text)
    fun format(headers: List<KeyValue>): String = HeadersCodec.format(headers)
}
