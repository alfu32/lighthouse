package lh.app.vm

/** The status bar's text for a tab's last run (no Swing): what the active tab's [ResponseState] says, one line; blank when it never ran. */
object StatusLine {
    fun of(r: ResponseState?): String = when (r) {
        is ResponseState.Done -> "${r.view.status} ${r.view.statusText} · ${r.view.durationLabel} · ${r.view.sizeLabel}"
        is ResponseState.Failed -> "Request failed: ${r.message.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()}"
        is ResponseState.Sending -> "Sending…"
        ResponseState.Idle, null -> " "
    }
}
