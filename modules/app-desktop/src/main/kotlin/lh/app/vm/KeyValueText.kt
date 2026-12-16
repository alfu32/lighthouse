package lh.app.vm

import lh.model.KeyValue
import lh.vars.text.HeadersText
import lh.vars.text.ParseResult
import lh.vars.text.TextIssue
import lh.vars.text.VarsText

/** What a key/value editor edits: HTTP headers or variables. */
enum class KvKind { HEADERS, VARIABLES }

/** Raw-text syntaxes. [language] is the lh-editor language id used to highlight them. */
enum class TextFormat(val id: String, val label: String, val language: String) {
    PROPERTIES("properties", "Properties", lh.editor.Languages.PROPERTIES),
    YAML("yaml", "YAML", lh.editor.Languages.YAML),
    HEADERS("headers", "Headers", lh.editor.Languages.HEADERS);

    companion object { fun byId(id: String?): TextFormat? = entries.firstOrNull { it.id == id } }
}

/** Text <-> rows for the Table/Text editors. A thin dispatcher over the `lh.vars.text` codecs. */
object KeyValueText {
    fun formatsFor(kind: KvKind): List<TextFormat> = if (kind == KvKind.HEADERS) listOf(TextFormat.HEADERS) else listOf(TextFormat.PROPERTIES, TextFormat.YAML)

    fun format(fmt: TextFormat, rows: List<KeyValue>): String = when (fmt) {
        TextFormat.PROPERTIES -> VarsText.formatProperties(rows)
        TextFormat.YAML -> VarsText.formatYaml(rows)
        TextFormat.HEADERS -> HeadersText.format(rows)
    }

    /** `.env` files are pasted often: a leading `export ` is accepted and dropped (columns of that line shift, line numbers do not). */
    private val EXPORT_PREFIX = Regex("^(\\s*)export\\s+(?=[^\\s=])", RegexOption.MULTILINE)

    fun parse(fmt: TextFormat, text: String): ParseResult<List<KeyValue>> = when (fmt) {
        TextFormat.PROPERTIES -> VarsText.parseProperties(EXPORT_PREFIX.replace(text, "$1"))
        TextFormat.YAML -> VarsText.parseYaml(text)
        TextFormat.HEADERS -> HeadersText.parse(text)
    }

    /** True when [rows] survive a trip through [fmt] unchanged (YAML cannot hold `a=1` next to `a.b=2`, for instance). */
    fun roundTrips(fmt: TextFormat, rows: List<KeyValue>): Boolean {
        val back = parse(fmt, format(fmt, rows))
        return back.issues.isEmpty() && back.value == rows
    }
}

/**
 * Headless state of the Text mode of a key/value editor. The model rows only change from text that parses without issues,
 * so a half-typed line never drops entries; [issues] then say what is wrong and [canLeave] is false.
 */
class KeyValueTextSession(val kind: KvKind, rows: List<KeyValue> = emptyList(), format: TextFormat = KeyValueText.formatsFor(kind).first()) {
    var format: TextFormat = format
        private set
    /** The last rows that were applied to the model (what Table mode shows). */
    var rows: List<KeyValue> = rows
        private set
    var text: String = KeyValueText.format(format, rows)
        private set
    var issues: List<TextIssue> = emptyList()
        private set

    /** Lossy for the current syntax: some rows cannot be written back unchanged. */
    var lossy: Boolean = !KeyValueText.roundTrips(format, rows)
        private set

    val canLeave: Boolean get() = issues.isEmpty()

    /** The user edited the text. Returns the new rows when they changed and should be committed to the model, else null. */
    fun edit(newText: String): List<KeyValue>? {
        text = newText
        val r = KeyValueText.parse(format, newText)
        issues = r.issues
        if (r.issues.isNotEmpty() || r.value == rows) return null
        rows = r.value
        return rows
    }

    /** The model changed from outside (revert, reload, edits in the table). Returns true when the text was rewritten. */
    fun external(newRows: List<KeyValue>): Boolean {
        if (newRows == rows) return false // includes the echo of our own edit, and unparsable text in progress
        rows = newRows
        text = KeyValueText.format(format, newRows)
        issues = emptyList()
        lossy = !KeyValueText.roundTrips(format, newRows)
        return true
    }

    /** Switches syntax (properties <-> YAML) keeping the rows. Refused while the text has issues. */
    fun switchFormat(next: TextFormat): Boolean {
        require(next in KeyValueText.formatsFor(kind)) { "$next is not a $kind format" }
        if (!canLeave) return false
        format = next
        text = KeyValueText.format(next, rows)
        issues = emptyList()
        lossy = !KeyValueText.roundTrips(next, rows)
        return true
    }

    /** Drops unparsable text and shows the rows again. */
    fun discard() {
        text = KeyValueText.format(format, rows)
        issues = emptyList()
    }
}
