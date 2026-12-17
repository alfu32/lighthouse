package lh.netcfg

import lh.net.*
import java.nio.file.Files
import java.nio.file.Path

/**
 * Turns a collection's `proxy` block into a resolver for one request, enforcing the rules of FR-PROXY-07:
 *  - a block that selects a different proxy than the app setting takes effect only for a trusted collection (an untrusted collection
 *    must not be able to route the user's traffic, credentials included, through a host of its author's choosing);
 *  - no literal credentials: `user`/`password` must be `{{variable}}` references;
 *  - a PAC file must be inside the collection folder after resolving symbolic links.
 * Anything refused falls back to the app-wide setting (never to a direct connection) and says so in the note.
 */
class ProxyOverrides(private val manager: ProxyManager, private val app: () -> ProxySettings) : ProxyOverrideProvider {
    override fun resolve(override: ProxyOverride, collectionRoot: Path, trusted: Boolean, interpolate: (String) -> String): ProxyOverrideOutcome {
        if (override.inherits) return ProxyOverrideOutcome(null)
        val mode = runCatching { ProxyMode.valueOf(override.mode.uppercase()) }.getOrNull()
            ?: return ProxyOverrideOutcome(null, "The collection's proxy mode '${override.mode}' is not valid (inherit, none, system, manual, pac); the app's proxy setting applies.")
        val notes = ArrayList<String>()
        fun cred(v: String?, what: String): String? {
            if (v.isNullOrBlank()) return null
            if (!REFERENCE.matches(v.trim())) { notes += "the collection's proxy $what is ignored: collection files may only reference variables like {{proxyPassword}}, never hold credentials"; return null }
            return interpolate(v.trim()).takeIf { it.isNotEmpty() && !it.contains("{{") }
        }
        val candidate = when (mode) {
            ProxyMode.NONE, ProxyMode.SYSTEM -> ProxySettings(mode, noProxy = override.noProxy)
            ProxyMode.MANUAL -> ProxySettings(
                ProxyMode.MANUAL, when (override.type.lowercase()) { "socks5", "socks" -> ProxyKind.SOCKS5; "socks4" -> ProxyKind.SOCKS4; else -> ProxyKind.HTTP },
                override.host.trim(), override.port, cred(override.user, "user"), cred(override.password, "password"), override.noProxy,
            )
            ProxyMode.PAC -> {
                val src = override.pac?.trim().orEmpty()
                val checked = if (src.isEmpty()) return ProxyOverrideOutcome(null, "The collection's proxy block selects a PAC script but names none; the app's proxy setting applies.")
                else if (src.startsWith("http://", true) || src.startsWith("https://", true)) src
                else insideCollection(collectionRoot, src) ?: return ProxyOverrideOutcome(null, "The collection's PAC file '$src' is outside the collection folder and was refused; the app's proxy setting applies.")
                ProxySettings(ProxyMode.PAC, noProxy = override.noProxy, pacSource = checked, pacUser = cred(override.user, "user"), pacPassword = cred(override.password, "password"))
            }
        }
        val current = app()
        val differs = !sameRouting(candidate, current)
        val extra = notes.joinToString("; ").let { if (it.isEmpty()) "" else " ($it)" }
        if (!differs) return ProxyOverrideOutcome(null, notes.takeIf { it.isNotEmpty() }?.let { "Collection proxy: ${it.joinToString("; ")}" })
        if (!trusted) return ProxyOverrideOutcome(null, "The collection's proxy setting (${ProxyContext.describe(candidate).let { ProxyCli.mask(it) }}) was ignored because the collection is not trusted; the app's proxy setting applies (trust the collection to use it).")
        return ProxyOverrideOutcome(manager.resolverFor(candidate), "Using the collection's proxy setting: ${ProxyCli.mask(ProxyContext.describe(candidate))}$extra")
    }

    private fun sameRouting(a: ProxySettings, b: ProxySettings) =
        a.mode == b.mode && a.noProxy == b.noProxy && (a.mode != ProxyMode.MANUAL || (a.kind == b.kind && a.host.equals(b.host, true) && a.port == b.port)) &&
            (a.mode != ProxyMode.PAC || a.pacSource == b.pacSource)

    companion object {
        private val REFERENCE = Regex("""\{\{[^{}]+}}""")

        /** [file] resolved against [root], both with symbolic links resolved; null unless it is an existing file inside [root]. */
        fun insideCollection(root: Path, file: String): String? = runCatching {
            val realRoot = root.toRealPath()
            val real = realRoot.resolve(file).toRealPath()
            if (real.startsWith(realRoot) && Files.isRegularFile(real)) real.toString() else null
        }.getOrNull()
    }
}
