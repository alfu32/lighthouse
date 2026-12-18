package lh.netcfg

import kotlinx.serialization.Serializable
import lh.model.LhYaml
import lh.net.*
import lh.vars.SecretCipher
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/** On-disk form of [ProxySettings] without the secrets (`proxy.yaml`). */
@Serializable
data class ProxyConfigFile(
    val mode: String = "system",
    val kind: String = "http",
    val host: String = "",
    val port: Int = 0,
    val user: String? = null,
    val noProxy: List<String> = emptyList(),
    val pacSource: String? = null,
    val pacUser: String? = null,
    val pacDirectOnFailure: Boolean = false,
    val pacRefreshMinutes: Int = 60,
)

/**
 * The user's proxy settings: `proxy.yaml` in the Lighthouse home (same location rules as `tls.yaml`), the passwords encrypted with the
 * app's secret cipher in `proxy-secrets.json` next to it. Without an available cipher passwords are NOT written ([save] returns false).
 */
class ProxyConfigStore(private val dir: Path = lh.tls.TlsUserConfig.home(), private val cipher: SecretCipher? = null) {
    private val yaml get() = dir.resolve("proxy.yaml")
    private val secrets get() = dir.resolve("proxy-secrets.json")

    fun load(): ProxySettings {
        val f = if (Files.isRegularFile(yaml)) runCatching { LhYaml.decode(ProxyConfigFile.serializer(), Files.readString(yaml)) }.getOrNull() ?: ProxyConfigFile() else ProxyConfigFile()
        val sec = runCatching { if (cipher != null && Files.isRegularFile(secrets)) cipher.decrypt(Files.readString(secrets)) else emptyMap() }.getOrDefault(emptyMap())
        return ProxySettings(
            mode = runCatching { ProxyMode.valueOf(f.mode.uppercase()) }.getOrDefault(ProxyMode.SYSTEM),
            kind = runCatching { ProxyKind.valueOf(f.kind.uppercase()) }.getOrDefault(ProxyKind.HTTP),
            host = f.host, port = f.port, user = f.user, password = sec["password"],
            noProxy = f.noProxy, pacSource = f.pacSource, pacUser = f.pacUser, pacPassword = sec["pacPassword"],
            pacDirectOnFailure = f.pacDirectOnFailure, pacRefreshMinutes = f.pacRefreshMinutes,
        )
    }

    /** Returns false when passwords were set but could not be stored (no secret cipher): they then live only in memory. */
    fun save(s: ProxySettings): Boolean {
        Files.createDirectories(dir)
        val f = ProxyConfigFile(s.mode.name.lowercase(), s.kind.name.lowercase(), s.host, s.port, s.user, s.noProxy, s.pacSource, s.pacUser, s.pacDirectOnFailure, s.pacRefreshMinutes)
        write(yaml, "# Lighthouse proxy settings for this user. Passwords are in proxy-secrets.json (encrypted). See docs/proxy.md.\n" + LhYaml.encode(ProxyConfigFile.serializer(), f) + "\n")
        val sec = listOfNotNull(s.password?.takeIf { it.isNotEmpty() }?.let { "password" to it }, s.pacPassword?.takeIf { it.isNotEmpty() }?.let { "pacPassword" to it }).toMap()
        if (sec.isEmpty()) { Files.deleteIfExists(secrets); return true }
        if (cipher == null || !cipher.isAvailable()) return false
        write(secrets, cipher.encrypt(sec))
        return true
    }

    private fun write(p: Path, text: String) {
        val tmp = Files.createTempFile(dir, p.fileName.toString(), ".tmp")
        Files.writeString(tmp, text)
        try { Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE) } catch (_: java.nio.file.AtomicMoveNotSupportedException) { Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING) }
    }
}

/**
 * Builds the [ProxyResolver] for settings (starting a PAC provider when needed) and installs it as the process-wide
 * [ProxyContext]. One instance per application.
 */
class ProxyManager(
    private val env: EnvLookup = RealEnv,
    private val os: OsProxyLookup = JvmOsProxy,
    private val engineFactory: () -> lh.script.ScriptEngine = { lh.script.quickjs.QuickJsScriptEngine(poolSize = 2) },
    private val fetcher: PacFetcher = DefaultPacFetcher(),
    private val dns: PacDns = SystemPacDns(),
    private val log: (String) -> Unit = {},
    systemPacLookup: SystemPacLookup = OsSystemPacLookup(),
    clock: () -> Long = System::currentTimeMillis,
) : AutoCloseable {
    /** Detection of the system's PAC address and its script, for System mode (also per-collection `mode: system`). */
    val systemPac = SystemPacService(systemPacLookup, { sharedEngine }, fetcher, dns, clock, log)

    private var engine: lh.script.ScriptEngine? = null
    @Volatile var pac: PacProvider? = null
        private set
    @Volatile var settings: ProxySettings = ProxySettings.SYSTEM
        private set
    private val sharedEngine: lh.script.ScriptEngine get() = synchronized(this) { engine ?: engineFactory().also { engine = it } }

    /** A resolver for [s] without installing it (the Test tool, per-collection overrides). */
    fun resolverFor(s: ProxySettings): ProxyResolver {
        val provider = if (s.mode == ProxyMode.PAC && !s.pacSource.isNullOrBlank())
            PacProvider(s.pacSource!!, { sharedEngine }, fetcher, dns, s.pacRefreshMinutes, log = log) else null
        return ProxyResolver(s, env, os, provider, if (s.mode == ProxyMode.SYSTEM) systemPac else null)
    }

    fun apply(s: ProxySettings): ProxyResolver {
        val r = resolverFor(s)
        settings = s
        pac = (r.pacEvaluator as? PacProvider)
        ProxyContext.install(r)
        return r
    }

    /** Re-downloads/re-reads the PAC script now (the "Reload" button). */
    fun reloadPac(): Result<String> = runCatching { pac?.let { it.reload(); it.status } ?: "no PAC script configured" }

    override fun close() { (engine as? AutoCloseable)?.close() }
}
