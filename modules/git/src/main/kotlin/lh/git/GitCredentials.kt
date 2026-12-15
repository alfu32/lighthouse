package lh.git

import org.eclipse.jgit.errors.UnsupportedCredentialItem
import org.eclipse.jgit.transport.CredentialItem
import org.eclipse.jgit.transport.CredentialsProvider
import org.eclipse.jgit.transport.URIish
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider
import java.util.concurrent.TimeUnit

/**
 * Credentials for fetch/pull/push without Lighthouse ever storing a secret (FR-GIT-04):
 *  - SSH remotes use JGit's SshdSessionFactory, which reads `~/.ssh` and the system ssh configuration.
 *  - HTTPS remotes ask the user's own `git credential` helper (keychain, manager-core, libsecret ...), when `git` is installed.
 *  - [token] keeps a token in memory for one session (for example one typed into a dialog); it is never written anywhere.
 */
object GitCredentials {
    fun token(user: String, secret: CharArray): CredentialsProvider = UsernamePasswordCredentialsProvider(user, secret)

    /** A provider that delegates to `git credential fill`; it reports "no credentials" when git or a helper is missing. */
    fun systemHelper(gitExecutable: String = "git"): CredentialsProvider = HelperProvider(gitExecutable)

    private class HelperProvider(private val git: String) : CredentialsProvider() {
        override fun isInteractive() = false
        override fun supports(vararg items: CredentialItem): Boolean = items.all { it is CredentialItem.Username || it is CredentialItem.Password }

        override fun get(uri: URIish, vararg items: CredentialItem): Boolean {
            val input = buildString {
                append("protocol=").append(uri.scheme ?: "https").append('\n')
                append("host=").append(uri.host ?: return false).append('\n')
                uri.path?.trim('/')?.takeIf { it.isNotEmpty() }?.let { append("path=").append(it).append('\n') }
                uri.user?.let { append("username=").append(it).append('\n') }
                append('\n')
            }
            val fields = runCatching {
                val p = ProcessBuilder(git, "credential", "fill").redirectErrorStream(false).apply { environment()["GIT_TERMINAL_PROMPT"] = "0" }.start()
                p.outputStream.use { it.write(input.toByteArray()) }
                val text = p.inputStream.bufferedReader().readText()
                if (!p.waitFor(20, TimeUnit.SECONDS)) { p.destroyForcibly(); return false }
                if (p.exitValue() != 0) return false
                text.lineSequence().mapNotNull { l -> l.indexOf('=').takeIf { it > 0 }?.let { l.substring(0, it) to l.substring(it + 1) } }.toMap()
            }.getOrNull() ?: return false
            val user = fields["username"]; val pass = fields["password"]
            if (pass == null) return false
            for (it in items) when (it) {
                is CredentialItem.Username -> it.value = user ?: uri.user ?: return false
                is CredentialItem.Password -> it.value = pass.toCharArray()
                else -> throw UnsupportedCredentialItem(uri, it.javaClass.name + ":" + it.promptText)
            }
            return true
        }
    }
}
