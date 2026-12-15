package lh.app.vm

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Remembered Table | Text choice of the key/value editors (headers and variables), shared by every editor of a kind so that
 * switching in one place switches them all. Persisted in the user's settings once [install]ed; works in memory before that.
 */
object KeyValueEditorPrefs {
    data class Prefs(val headersText: Boolean = false, val varsText: Boolean = false, val varsFormat: TextFormat = TextFormat.PROPERTIES) {
        fun textMode(kind: KvKind) = if (kind == KvKind.HEADERS) headersText else varsText
    }

    private val _prefs = MutableStateFlow(Prefs())
    val prefs: StateFlow<Prefs> = _prefs

    @Volatile private var save: ((Prefs) -> Unit)? = null

    /** Loads the stored choice and writes later changes back to the settings file. */
    fun install(controller: AppController) {
        val s = controller.settings.value
        _prefs.value = Prefs(s.headersTextMode, s.varsTextMode, TextFormat.byId(s.varsTextFormat)?.takeIf { it != TextFormat.HEADERS } ?: TextFormat.PROPERTIES)
        save = { p -> controller.updateSettings { it.copy(headersTextMode = p.headersText, varsTextMode = p.varsText, varsTextFormat = p.varsFormat.id) } }
    }

    /** Forgets the controller and resets to defaults (tests). */
    fun reset() { save = null; _prefs.value = Prefs() }

    fun setTextMode(kind: KvKind, on: Boolean) = update { if (kind == KvKind.HEADERS) it.copy(headersText = on) else it.copy(varsText = on) }

    fun setVarsFormat(format: TextFormat) {
        require(format != TextFormat.HEADERS) { "headers have a single text format" }
        update { it.copy(varsFormat = format) }
    }

    private fun update(f: (Prefs) -> Prefs) {
        val next = f(_prefs.value)
        if (next == _prefs.value) return
        _prefs.value = next
        save?.invoke(next)
    }
}
