package lh.app.vm

import lh.model.KeyValue

/** Pure helpers behind the key/value tables (params, headers, variables). */
object KeyValueRows {
    /** Rows shown in a table: the data plus one empty row for adding. */
    fun withTrailingBlank(rows: List<KeyValue>): List<KeyValue> =
        if (rows.isNotEmpty() && rows.last().key.isBlank() && rows.last().value.isBlank()) rows else rows + KeyValue("", "")

    /** Rows to persist: blank rows dropped. */
    fun persisted(rows: List<KeyValue>): List<KeyValue> = rows.filter { it.key.isNotBlank() || it.value.isNotBlank() }

    /** Query parameters parsed from a URL's `?a=b&c` part (values are kept as typed, not decoded). */
    fun parseQuery(url: String): List<KeyValue> {
        val q = url.substringAfter('?', "").substringBefore('#')
        if (q.isEmpty()) return emptyList()
        return q.split('&').filter { it.isNotEmpty() }.map { KeyValue(it.substringBefore('='), it.substringAfter('=', "")) }
    }

    /** `:name` path-parameter names found in [url]'s path. */
    fun pathParamNames(url: String): List<String> {
        val authorityEnd = url.indexOf("://").let { i -> if (i < 0) 0 else (url.indexOf('/', i + 3).takeIf { it >= 0 } ?: url.length) }
        val tail = url.substring(authorityEnd).substringBefore('?').substringBefore('#')
        return Regex("(?<=/):([A-Za-z_][A-Za-z0-9_-]*)").findAll(tail).map { it.groupValues[1] }.distinct().toList()
    }
}
