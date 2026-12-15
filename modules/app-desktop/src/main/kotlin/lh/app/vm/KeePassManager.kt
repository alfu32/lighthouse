package lh.app.vm

import lh.vars.SecretProviders
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * Keeps one [KeePassSession] per bound workspace (collection root). The binding (database path and optional key file path)
 * lives in settings; the password never does. Sessions are created lazily and start locked.
 */
class KeePassManager(
    private val settings: () -> AppSettings,
    private val update: ((AppSettings) -> AppSettings) -> Unit,
) : AutoCloseable {
    private val sessions = ConcurrentHashMap<String, KeePassSession>()

    private fun key(root: Path) = root.toAbsolutePath().normalize().toString()
    private fun idleMs() = settings().keepassIdleMinutes.coerceAtLeast(0) * 60_000L

    fun binding(root: Path?): KeePassBinding? = root?.let { settings().keepass[key(it)] }

    fun session(root: Path?): KeePassSession? {
        root ?: return null
        val k = key(root)
        val b = settings().keepass[k] ?: return null
        return sessions.computeIfAbsent(k) { KeePassSession(Path.of(b.database), b.keyFile?.let(Path::of), idleMs()) }
    }

    fun bind(root: Path, database: Path, keyFile: Path?): KeePassSession {
        val k = key(root)
        sessions.remove(k)?.close()
        val b = KeePassBinding(database.toAbsolutePath().normalize().toString(), keyFile?.toAbsolutePath()?.normalize()?.toString())
        update { it.copy(keepass = it.keepass + (k to b)) }
        return session(root)!!
    }

    fun unbind(root: Path) {
        val k = key(root)
        sessions.remove(k)?.close()
        update { it.copy(keepass = it.keepass - k) }
    }

    /** The provider registry to hand to the runner; null when the workspace has no database. */
    fun providers(root: Path?): SecretProviders? = session(root)?.providers

    fun applyIdleSetting() { val ms = idleMs(); sessions.values.forEach { it.idleLockMillis = ms } }

    fun lockAll() = sessions.values.forEach { it.lock() }

    /** True when [texts] reference `{{kp:...}}` and the workspace's database is bound but locked: the UI should ask for the password. */
    fun needsUnlock(root: Path?, texts: Collection<String>): Boolean {
        val s = session(root) ?: return false
        return s.isLocked && texts.any { it.contains("{{kp:", ignoreCase = true) || it.contains("{{ kp:", ignoreCase = true) }
    }

    override fun close() { sessions.values.forEach { it.close() }; sessions.clear() }
}
