package lh.app.vm

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * Edit buffer for one KeePass entry (existing or new). Protected values are never loaded until the user asks to reveal them:
 * a protected row with `value == null` means "keep what is stored"; typing a replacement sets it.
 */
class KpEntryEditor(private val session: KeePassSession, val uuid: String?, private val groupUuid: String? = null) {
    data class Row(val name: String, val value: String?, val protect: Boolean, val standard: Boolean, val revealed: Boolean = false, val changed: Boolean = false) {
        /** What the table shows: bullets for protected values that are not revealed. */
        val display: String get() = if (protect && !revealed) (if (value != null) "••••••••" else "••••••••") else value.orEmpty()
    }

    private val _rows = MutableStateFlow<List<Row>>(emptyList())
    val rows: StateFlow<List<Row>> = _rows
    private val removed = linkedSetOf<String>()

    init { load() }

    fun load() {
        removed.clear()
        _rows.value = if (uuid == null) listOf(
            Row("Title", "", false, true, changed = true), Row("UserName", "", false, true), Row("Password", "", true, true, revealed = false),
            Row("URL", "", false, true), Row("Notes", "", false, true),
        ) else session.entry(uuid)?.let { d ->
            val order = listOf("Title", "UserName", "Password", "URL", "Notes")
            (order.mapNotNull { n -> d.field(n) } + d.fields.filterNot { it.name in order })
                .map { f -> Row(f.name, f.value, f.protected, f.standard) }
        } ?: emptyList()
    }

    val dirty: Boolean get() = _rows.value.any { it.changed } || removed.isNotEmpty()
    val isNew: Boolean get() = uuid == null

    fun row(name: String): Row? = _rows.value.firstOrNull { it.name == name }

    /** Sets the value. For a protected row an empty string means "no change" unless the row was already revealed. */
    fun setValue(name: String, value: String) = mutate(name) { r ->
        if (r.protect && !r.revealed && value.isEmpty() && r.value == null) r else r.copy(value = value, changed = true)
    }

    fun setProtect(name: String, protect: Boolean) = mutate(name) { r ->
        if (r.protect == protect) r else {
            // un-protecting needs the plain value; fetch it so it is not lost
            val v = r.value ?: session.reveal(uuid.orEmpty(), name)
            r.copy(protect = protect, value = v, revealed = !protect && r.revealed, changed = true)
        }
    }

    fun reveal(name: String) = mutate(name) { r ->
        if (r.revealed) r else r.copy(value = r.value ?: uuid?.let { session.reveal(it, name) }.orEmpty(), revealed = true)
    }

    fun hide(name: String) = mutate(name) { it.copy(revealed = false) }

    fun addField(name: String, protect: Boolean = false): Boolean {
        val n = name.trim()
        if (n.isEmpty() || _rows.value.any { it.name.equals(n, true) }) return false
        removed.remove(n)
        _rows.update { it + Row(n, "", protect, false, revealed = true, changed = true) }
        return true
    }

    fun removeField(name: String) {
        val r = row(name) ?: return
        if (r.standard) return
        _rows.update { list -> list.filterNot { it.name == name } }
        removed += name
    }

    /** Plain value for the clipboard (reveals a protected value only inside this call). */
    fun valueForCopy(name: String): String? = row(name)?.let { r -> r.value ?: uuid?.let { session.reveal(it, name) } }

    private fun mutate(name: String, f: (Row) -> Row) { _rows.update { list -> list.map { if (it.name == name) f(it) else it } } }

    /** Writes the buffer into the open database (not to disk). Returns the entry's uuid. */
    fun apply(): String {
        val byName = _rows.value.associateBy { it.name }
        val title = byName["Title"]?.value.orEmpty().trim()
        require(title.isNotEmpty()) { "An entry needs a title." }
        val id = uuid ?: session.createEntry(
            groupUuid, title, byName["UserName"]?.value.orEmpty(), byName["Password"]?.value.orEmpty(), byName["URL"]?.value.orEmpty(), byName["Notes"]?.value.orEmpty(),
        )
        val edits = _rows.value.filter { r -> r.changed || (uuid == null && !r.standard) }.map { KpFieldEdit(it.name, it.value, it.protect) }
        // a new entry already carries the standard fields; only extras and protection changes need applying
        session.updateEntry(id, if (uuid == null) edits.filterNot { it.name in setOf("Title", "UserName", "Password", "URL", "Notes") } else edits, removed)
        load2(id)
        return id
    }

    private fun load2(id: String) { removed.clear(); _rows.update { list -> list.map { it.copy(changed = false) } } }
}
