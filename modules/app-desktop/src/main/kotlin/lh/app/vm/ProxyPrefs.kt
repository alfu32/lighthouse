package lh.app.vm

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import lh.net.ProxyContext
import lh.net.ProxyRoute
import lh.net.ProxySettings
import lh.net.ProxyTarget
import lh.netcfg.OsSystemPacLookup
import lh.netcfg.ProxyConfigStore
import lh.netcfg.SystemPacInfo
import lh.netcfg.SystemPacLookup
import lh.netcfg.ProxyManager
import lh.netcfg.ProxyTestResult
import lh.netcfg.ProxyTester
import lh.vars.SecretCipher
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

/**
 * App-level proxy settings (Preferences > Proxy): persisted in `proxy.yaml` (password in the secret store), installed as the
 * process-wide [ProxyContext] so every engine follows them. Plain Kotlin, no Swing.
 */
class ProxyPrefs(cipher: SecretCipher?, dir: Path = AppDirs.home, log: (String) -> Unit = {}) : AutoCloseable {
    private val store = ProxyConfigStore(dir, cipher)
    /** Reads the system's PAC address; replaceable (tests). Used by System mode and the Detect button. */
    @Volatile var systemPacLookup: SystemPacLookup = OsSystemPacLookup()
    val manager = ProxyManager(log = log, systemPacLookup = { systemPacLookup.detect() })
    private val _settings = MutableStateFlow(runCatching { store.load() }.getOrDefault(ProxySettings.SYSTEM))
    val settings: StateFlow<ProxySettings> = _settings

    /** True when the last [save] could not store a password (no secret store): it then only lives until the app closes. */
    @Volatile var passwordNotPersisted: Boolean = false
        private set

    /** Applies collections' `proxy` blocks (trusted collections only). */
    val overrides = lh.netcfg.ProxyOverrides(manager) { _settings.value }

    init { manager.apply(_settings.value) }

    fun save(s: ProxySettings) {
        passwordNotPersisted = !(runCatching { store.save(s) }.getOrDefault(false))
        _settings.value = s
        manager.apply(s)
    }

    /** What the system settings say about a PAC script, read now (not from the cache). Blocking: call off the UI thread. */
    fun detectSystemPac(): SystemPacInfo = manager.systemPac.detect(refresh = true)

    /** Re-reads the PAC script now; the message says what happened. */
    fun reloadPac(): String = manager.reloadPac().fold({ it }, { "Reload failed: ${it.message}" })

    /** Decision and a real connection for [url] with [settings] (not necessarily the saved ones). Blocking: call off the UI thread. */
    fun test(url: String, settings: ProxySettings = _settings.value, cancel: AtomicBoolean = AtomicBoolean(false)): ProxyTestResult =
        ProxyTester.test(manager.resolverFor(settings), url, cancel = cancel)

    /** "via HTTP proxy host:port" / "direct" for the Request tab and console; never credentials. Blocking (PAC may resolve names). */
    fun routeLabel(url: String): String? = runCatching {
        val d = ProxyContext.resolver.resolve(ProxyTarget.parse(url))
        when (val r = d.first) { ProxyRoute.Direct -> "direct"; is ProxyRoute.Via -> "via ${r.label}" }
    }.getOrElse { "proxy error: ${it.message}" }

    override fun close() = manager.close()
}
