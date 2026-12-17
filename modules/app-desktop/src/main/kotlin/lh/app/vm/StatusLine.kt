package lh.app.vm

/** The status bar's text for a tab's last run (no Swing): what the active tab's [ResponseState] says, one line; blank when it never ran. */
object StatusLine {
    fun of(r: ResponseState?): String = when (r) {
        is ResponseState.Done -> sqlLine(r.view) ?: "${r.view.status} ${r.view.statusText} · ${r.view.durationLabel} · ${r.view.sizeLabel}"
        is ResponseState.Failed -> "Request failed: ${r.message.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()}"
        is ResponseState.Sending -> "Sending…"
        ResponseState.Idle, null -> " "
    }

    /** SQL requests answer with HTTP-shaped numbers that mean nothing to a database user: `OK · 3 rows · 12 ms`, or `SQL error`. Null for every other protocol. */
    private fun sqlLine(v: ResponseView): String? {
        if (v.headers.none { it.first.equals("lh-sql", ignoreCase = true) }) return null
        if (v.status >= 400) return "SQL error"
        val rows = v.headers.firstOrNull { it.first.equals("lh-sql-rows", ignoreCase = true) }?.second?.toLongOrNull() ?: 0L
        return "OK · $rows ${if (rows == 1L) "row" else "rows"} · ${v.durationLabel}"
    }
}
