package lh.app.vm

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import lh.model.KeyValue
import lh.storage.GlobalsStore
import java.nio.file.Path

/**
 * The saved global variables (scope GLOBAL): loaded from the globals file of the application configuration folder at start-up and
 * written when the user edits them. Secrets follow the environment rules (see [GlobalsStore]).
 *
 * A file that cannot be read gives an empty set and a [warning]; it is not overwritten until the user edits the globals
 * ([replaceAll] / [upsert]). Script changes ([scriptSet]) are saved too when [persistScripts] is on, otherwise they are kept in
 * memory only as an overlay on the saved values.
 */
class Globals(private val store: GlobalsStore?) {
    private val lock = Any()
    private var rows: List<KeyValue> = emptyList()
    private var unreadable = false
    private val overlay = LinkedHashMap<String, String?>()
    private val _warning = MutableStateFlow<String?>(null)
    private val _version = MutableStateFlow(0L)

    /** A visible problem with the globals file (unreadable, secrets locked, a failed save); null when everything is fine. */
    val warning: StateFlow<String?> = _warning
    /** Bumped whenever the effective globals change. */
    val version: StateFlow<Long> = _version

    val file: Path? get() = store?.file

    init { reload() }

    /** Reads the file again (start-up, import). */
    fun reload() {
        val l = store?.load() ?: GlobalsStore.Loaded()
        synchronized(lock) { rows = l.vars; unreadable = l.unreadable; overlay.clear() }
        _warning.value = l.warning
        bump()
    }

    private fun bump() { _version.value = _version.value + 1 }

    /** The saved rows (not including script overlays). */
    fun rows(): List<KeyValue> = synchronized(lock) { rows }

    /** Effective values: enabled saved rows with the in-memory script changes on top. */
    fun values(): Map<String, String> = synchronized(lock) {
        val m = LinkedHashMap<String, String>()
        rows.filter { it.enabled }.forEach { m[it.key] = it.value }
        overlay.forEach { (k, v) -> if (v == null) m.remove(k) else m[k] = v }
        m
    }

    fun secretNames(): Set<String> = synchronized(lock) { rows.filter { it.secret && it.enabled }.map { it.key }.toSet() }

    /** Names whose value is changed by a script without being saved ([persistScripts] off, or an unreadable file). */
    fun overlaid(): Set<String> = synchronized(lock) { overlay.keys.toSet() }

    /** The user replaces the set (table or text edit, import). Returns an error message when it could not be saved; the rows stay in memory. */
    fun replaceAll(new: List<KeyValue>): String? {
        val error = synchronized(lock) {
            val old = rows.associateBy { it.key }
            val changed = (new.filter { old[it.key] != it }.map { it.key } + old.keys.filter { k -> new.none { it.key == k } }).toSet()
            overlay.keys.removeAll(changed)
            rows = new
            persistLocked(byUser = true)
        }
        bump()
        return error
    }

    /** Sets one global by hand (the value popover). */
    fun upsert(name: String, value: String, secret: Boolean? = null): String? =
        replaceAll(rows().let { r ->
            val i = r.indexOfFirst { it.key == name }
            if (i >= 0) r.toMutableList().also { it[i] = it[i].copy(value = value, enabled = true, secret = secret ?: it[i].secret) } else r + KeyValue(name, value, true, secret ?: false)
        })

    /** A script set ([value]) or unset (null) a global. Saved when [persist] and the file is readable, else kept in memory. */
    fun scriptSet(name: String, value: String?, persist: Boolean) {
        synchronized(lock) {
            if (persist && !unreadable && store != null) {
                val i = rows.indexOfFirst { it.key == name }
                rows = when {
                    value == null -> rows.filterNot { it.key == name }
                    i >= 0 -> rows.toMutableList().also { it[i] = it[i].copy(value = value, enabled = true) }
                    else -> rows + KeyValue(name, value)
                }
                overlay.remove(name)
                persistLocked(byUser = false)
            } else overlay[name] = value
        }
        bump()
    }

    /** Writes the file; true persistence failures keep the in-memory rows and raise [warning]. Caller holds [lock]. */
    private fun persistLocked(byUser: Boolean): String? {
        val s = store ?: return null
        if (unreadable && !byUser) return null
        return try {
            s.save(rows)
            unreadable = false
            _warning.value = null
            null
        } catch (e: Exception) {
            val msg = e.message ?: e.javaClass.simpleName
            _warning.value = "Globals could not be saved: $msg"
            msg
        }
    }
}
