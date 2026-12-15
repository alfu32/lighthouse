package lh.idp

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import lh.model.LhYaml

/**
 * Where the IdP looks users up. Implement this to back the mock with another source (CSV, a spreadsheet, a database);
 * the built-ins are [InMemoryUserDirectory] and [YamlUserDirectory].
 */
interface UserDirectory {
    fun findByUsername(username: String): IdpUser?
    fun findBySubject(sub: String): IdpUser?
    /** First user, used by auto-approve when no `login_hint` is given. */
    fun first(): IdpUser?

    /** Password check. Disabled users and users without a password never authenticate. */
    fun authenticate(username: String, password: String): IdpUser? {
        val u = findByUsername(username) ?: return null
        val expected = u.password ?: return null
        if (u.disabled) return null
        return if (MessageDigest.isEqual(expected.toByteArray(), password.toByteArray())) u else null
    }
}

class InMemoryUserDirectory(users: List<IdpUser> = emptyList()) : UserDirectory {
    private val list = java.util.concurrent.CopyOnWriteArrayList(users)
    fun add(user: IdpUser) { list.removeIf { it.username == user.username }; list += user }
    fun remove(username: String) = list.removeIf { it.username == username }
    override fun findByUsername(username: String) = list.firstOrNull { it.username == username }
    override fun findBySubject(sub: String) = list.firstOrNull { it.subject == sub }
    override fun first() = list.firstOrNull { !it.disabled }
}

/** Users from a YAML file (`users:` list). Reloads when the file's modification time changes, so edits show up without a restart. */
class YamlUserDirectory(private val file: Path) : UserDirectory {
    private data class Snapshot(val stamp: Long, val users: List<IdpUser>)
    @Volatile private var snap = Snapshot(Long.MIN_VALUE, emptyList())

    private fun users(): List<IdpUser> {
        val stamp = runCatching { Files.getLastModifiedTime(file).toMillis() }.getOrNull() ?: return emptyList()
        val s = snap
        if (s.stamp == stamp) return s.users
        val parsed = runCatching { LhYaml.decode(UsersFile.serializer(), Files.readString(file)).users }.getOrNull() ?: return s.users
        snap = Snapshot(stamp, parsed)
        return parsed
    }

    override fun findByUsername(username: String) = users().firstOrNull { it.username == username }
    override fun findBySubject(sub: String) = users().firstOrNull { it.subject == sub }
    override fun first() = users().firstOrNull { !it.disabled }
}

/** Tries each directory in order; the first hit wins. */
class CompositeUserDirectory(private val parts: List<UserDirectory>) : UserDirectory {
    override fun findByUsername(username: String) = parts.firstNotNullOfOrNull { it.findByUsername(username) }
    override fun findBySubject(sub: String) = parts.firstNotNullOfOrNull { it.findBySubject(sub) }
    override fun first() = parts.firstNotNullOfOrNull { it.first() }
    override fun authenticate(username: String, password: String) = parts.firstNotNullOfOrNull { it.authenticate(username, password) }
}
