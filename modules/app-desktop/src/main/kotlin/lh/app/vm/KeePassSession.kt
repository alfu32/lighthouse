package lh.app.vm

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import lh.keepass.DatabaseLockedException
import lh.keepass.ExternalModificationException
import lh.keepass.KdbxException
import lh.keepass.KeePassDatabase
import lh.keepass.KeePassSecretProvider
import lh.keepass.WrongCredentialsException
import lh.vars.SecretProviders
import lh.vars.SecretUnavailableException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** What settings remember about a workspace's KeePass database: paths only, never the password. */
@Serializable
data class KeePassBinding(val database: String, val keyFile: String? = null)

enum class RefState { RESOLVED, LOCKED, MISSING }

/** Snapshot nodes: plain data so views never hold decrypting handles. */
data class KpEntryRow(val uuid: String, val title: String, val userName: String, val path: String)
data class KpGroupNode(val uuid: String, val name: String, val groups: List<KpGroupNode>, val entries: List<KpEntryRow>) {
    val count: Int get() = entries.size + groups.sumOf { it.count }
}
data class KpField(val name: String, val protected: Boolean, val standard: Boolean, /** null for protected fields until revealed */ val value: String?)
data class KpEntryDetail(val uuid: String, val path: String, val fields: List<KpField>, val historyCount: Int) {
    fun field(name: String) = fields.firstOrNull { it.name == name }
    /** Reference to paste into a request, e.g. `{{kp:APIs/Stripe#api-token}}`. */
    fun reference(field: String = "Password"): String = "{{kp:" + path + (if (field == "Password") "" else "#" + field.replace("\\", "\\\\").replace("#", "\\#")) + "}}"
}

/** A field edit: [value] null on an existing protected field means "keep the stored value". */
data class KpFieldEdit(val name: String, val value: String?, val protect: Boolean)

sealed interface KpSaveResult {
    data object Saved : KpSaveResult
    data object NothingToSave : KpSaveResult
    /** The file changed on disk since it was opened; the UI asks before overwriting (then calls `save(force = true)`). */
    data object ModifiedOnDisk : KpSaveResult
    data class Failed(val message: String) : KpSaveResult
}

sealed interface KpUnlockResult {
    data object Ok : KpUnlockResult
    data object WrongCredentials : KpUnlockResult
    data class Failed(val message: String) : KpUnlockResult
}

data class KpState(val database: Path, val locked: Boolean = true, val dirty: Boolean = false, val notice: String? = null) {
    val fileName: String get() = database.fileName.toString()
}

/**
 * One KeePass database bound to a workspace (FR-ENV-08..10). Credentials are used to unlock and then wiped; nothing about
 * the password is kept or written anywhere. Auto-lock and "lock now" zero the key material in [KeePassDatabase].
 * Pure Kotlin so every behaviour is unit-testable; the Swing panel is a thin view.
 */
class KeePassSession(val database: Path, keyFile: Path?, idleLockMillis: Long = 5 * 60_000L) : AutoCloseable {
    @Volatile var keyFile: Path? = keyFile
    private var db: KeePassDatabase? = null
    @Volatile var idleLockMillis: Long = idleLockMillis
        set(v) { field = v; db?.idleLockMillis = v }

    val providers = SecretProviders()
    private val refCache = ConcurrentHashMap<String, RefState>()

    private val _state = MutableStateFlow(KpState(database))
    val state: StateFlow<KpState> = _state

    /** Bumped on every lock/unlock/edit so views know to re-resolve `{{kp:...}}` references. */
    private val _version = MutableStateFlow(0L)
    val version: StateFlow<Long> = _version

    val isLocked: Boolean get() = db?.isLocked ?: true

    // ---- unlock / lock --------------------------------------------------------------------

    /** Unlocks with [password] and/or [keyFile]. The array is zeroed before returning, success or not. */
    fun unlock(password: CharArray?, keyFile: Path? = this.keyFile): KpUnlockResult {
        try {
            val existing = db
            if (existing == null) {
                val opened = KeePassDatabase.open(database, password, keyFile, idleLockMillis)
                opened.onLock = { discarded -> onLocked(discarded) }
                db = opened
                providers.register(KeePassSecretProvider(opened))
            } else existing.unlock(password, keyFile)
            this.keyFile = keyFile
            refCache.clear(); bump()
            _state.value = KpState(database, locked = false)
            return KpUnlockResult.Ok
        } catch (e: WrongCredentialsException) {
            return KpUnlockResult.WrongCredentials
        } catch (e: KdbxException) {
            return KpUnlockResult.Failed(e.message ?: e.toString())
        } catch (e: java.io.IOException) {
            return KpUnlockResult.Failed("Cannot read ${database.fileName}: ${e.javaClass.simpleName}")
        } finally { password?.fill('\u0000') }
    }

    fun lock() { db?.lock() ?: onLocked(false) }

    private fun onLocked(discarded: Boolean) {
        refCache.clear(); bump()
        _state.value = KpState(database, locked = true, notice = if (discarded) "Locked: unsaved changes were discarded." else null)
    }

    private fun bump() { _version.value = _version.value + 1 }

    private fun open(): KeePassDatabase = db?.takeIf { !it.isLocked } ?: throw DatabaseLockedException()

    // ---- browsing -------------------------------------------------------------------------

    fun tree(): KpGroupNode {
        val d = open()
        fun node(g: KeePassDatabase.Group): KpGroupNode = KpGroupNode(
            g.uuid?.toString().orEmpty(), g.name,
            g.groups.map(::node).sortedBy { it.name.lowercase() },
            g.entries.map { e -> KpEntryRow(e.uuid?.toString().orEmpty(), e.title, e.field("UserName").orEmpty(), e.path) }.sortedBy { it.title.lowercase() },
        )
        return node(d.root())
    }

    fun entry(uuid: String): KpEntryDetail? {
        val e = find(uuid) ?: return null
        val fields = e.fieldNames.map { n ->
            val prot = e.isProtected(n)
            KpField(n, prot, n in KeePassDatabase.STANDARD_FIELDS, if (prot) null else e.field(n).orEmpty())
        }
        return KpEntryDetail(uuid, e.path, fields, e.historyCount)
    }

    /** The plain value of a protected field. Hand it to the clipboard guard or a "reveal" toggle and nothing else. */
    fun reveal(uuid: String, field: String): String? = find(uuid)?.field(field)

    private fun find(uuid: String): KeePassDatabase.Entry? = runCatching { UUID.fromString(uuid) }.getOrNull()?.let { open().findEntryByUuid(it) }

    fun search(text: String): List<KpEntryRow> {
        val q = text.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        return open().allEntries().filter { e -> e.title.lowercase().contains(q) || e.field("UserName").orEmpty().lowercase().contains(q) || e.field("URL").orEmpty().lowercase().contains(q) }
            .map { e -> KpEntryRow(e.uuid?.toString().orEmpty(), e.title, e.field("UserName").orEmpty(), e.path) }
    }

    // ---- editing --------------------------------------------------------------------------

    fun createGroup(parentUuid: String?, name: String): String {
        val d = open()
        val parent = parentUuid?.let { id -> findGroup(d.root(), id) } ?: d.root()
        val g = d.createGroup(parent, name)
        changed()
        return g.uuid.toString()
    }

    fun createEntry(groupUuid: String?, title: String, userName: String = "", password: String = "", url: String = "", notes: String = ""): String {
        val d = open()
        val group = groupUuid?.let { id -> findGroup(d.root(), id) } ?: d.root()
        val e = d.createEntry(group, title, userName, password.toCharArray(), url, notes)
        changed()
        return e.uuid.toString()
    }

    /** Applies [edits] and removes [removed] custom fields. Standard fields are created/overwritten, never removed. */
    fun updateEntry(uuid: String, edits: List<KpFieldEdit>, removed: Collection<String> = emptyList()) {
        val e = find(uuid) ?: throw NoSuchElementException("entry $uuid")
        edits.forEach { f ->
            val v = f.value ?: return@forEach
            if (e.hasField(f.name) && e.field(f.name) == v && e.isProtected(f.name) == f.protect) return@forEach
            e.set(f.name, v, f.protect)
        }
        removed.filter { it !in KeePassDatabase.STANDARD_FIELDS }.forEach { e.remove(it) }
        changed()
    }

    fun deleteEntry(uuid: String) { open().deleteEntry(find(uuid) ?: return); changed() }

    fun deleteGroup(uuid: String) { val d = open(); findGroup(d.root(), uuid)?.let { d.deleteGroup(it) }; changed() }

    private fun findGroup(g: KeePassDatabase.Group, uuid: String): KeePassDatabase.Group? {
        if (g.uuid?.toString() == uuid) return g
        for (c in g.groups) findGroup(c, uuid)?.let { return it }
        return null
    }

    private fun changed() {
        refCache.clear(); bump()
        _state.value = _state.value.copy(dirty = db?.isDirty == true)
    }

    // ---- saving ---------------------------------------------------------------------------

    /** Saves atomically. When the file changed on disk, [KpSaveResult.ModifiedOnDisk] is returned and nothing is written unless [force]. */
    fun save(force: Boolean = false): KpSaveResult {
        val d = db?.takeIf { !it.isLocked } ?: return KpSaveResult.Failed("The database is locked.")
        if (!d.isDirty) return KpSaveResult.NothingToSave
        return try {
            d.save(force)
            _state.value = _state.value.copy(dirty = false, notice = null)
            KpSaveResult.Saved
        } catch (e: ExternalModificationException) { KpSaveResult.ModifiedOnDisk
        } catch (e: KdbxException) { KpSaveResult.Failed(e.message ?: e.toString())
        } catch (e: java.io.IOException) { KpSaveResult.Failed("Could not write ${database.fileName}: ${e.javaClass.simpleName}") }
    }

    // ---- references -----------------------------------------------------------------------

    /**
     * State of a `{{kp:...}}` name (without braces) for editor highlighting. Never returns or logs the value; results are cached
     * until the database changes.
     */
    fun refState(name: String): RefState {
        val ref = name.trim().removePrefix("kp:").removePrefix("KP:")
        if (isLocked) return RefState.LOCKED
        return refCache.getOrPut(ref) {
            try {
                val p = providers.provider("kp") ?: return@getOrPut RefState.MISSING
                if (p.resolve(ref) != null) RefState.RESOLVED else RefState.MISSING
            } catch (e: SecretUnavailableException) {
                if (isLocked) RefState.LOCKED else RefState.MISSING
            } catch (e: DatabaseLockedException) { RefState.LOCKED }
        }
    }

    fun fileExists(): Boolean = Files.isRegularFile(database)

    override fun close() { db?.close(); db = null }
}
