package lh.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.groups.OptionGroup
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import lh.net.ProxyContext
import lh.net.ProxyMode
import lh.netcfg.OsSystemPacLookup
import lh.netcfg.ProxyCli
import lh.netcfg.ProxyManager
import lh.netcfg.ProxyOutcome
import lh.netcfg.ProxyTester
import lh.netcfg.SystemPacLookup
import lh.netcfg.SystemPacService

/** Proxy flags (FR-PROXY-06). Accepted before the sub-command (`lh --proxy URL run ...`) and by `run`, `proxy test`. */
class ProxyOptionGroup : OptionGroup("Proxy options") {
    val proxy by option("--proxy", help = "proxy server URL: http://, socks5:// (local DNS), socks5h:// (proxy resolves names), socks4:// or socks4a://, optionally user:pass@host:port. A password in the URL is visible to other users in the process list: prefer --proxy-user-env or LH_PROXY_USER/LH_PROXY_PASSWORD (also LH_PROXY)")
    val noProxy by option("--no-proxy", help = "comma separated hosts that bypass the proxy: example.com, .example.com, *.example.com, 10.0.0.0/8, <local>, localhost, host:port, * (also LH_NO_PROXY; in system mode NO_PROXY)")
    val pac by option("--proxy-pac", help = "proxy auto-config script: http(s) URL (fetched without a proxy) or a local file (also LH_PROXY_PAC)")
    val mode by option("--proxy-mode", help = "none, system, manual or pac. Default: manual with --proxy, pac with --proxy-pac, else system = HTTPS_PROXY/HTTP_PROXY/ALL_PROXY/NO_PROXY and the OS settings (also LH_PROXY_MODE)")
    val userEnv by option("--proxy-user-env", help = "name of an environment variable holding user:password for the proxy (more private than a password in the URL)", metavar = "NAME")

    fun isSet() = listOf(proxy, noProxy, pac, mode, userEnv).any { it != null }
}

/** Installs the proxy settings for this process; one manager per process. */
object ProxyService {
    /** Reads the system's PAC address (System mode and `lh proxy detect`); replaceable in tests. */
    @Volatile var pacLookup: SystemPacLookup = OsSystemPacLookup()
        set(v) { field = v; manager.systemPac.invalidate() }
    private val manager by lazy { ProxyManager(log = { System.err.println("proxy: " + ProxyCli.mask(it)) }, systemPacLookup = { pacLookup.detect() }) }

    fun install(g: ProxyOptionGroup, env: Map<String, String> = System.getenv()) {
        val s = try { ProxyCli.settings(g.proxy, g.noProxy, g.pac, g.mode, g.userEnv, env) } catch (e: ProxyCli.ConfigException) { throw ConfigError(e.message ?: "invalid proxy options") }
        ProxyContext.enableSystemProxies()
        manager.apply(s)
        ProxyContext.installJvmDefaults()
    }

    fun resolverFor(g: ProxyOptionGroup, env: Map<String, String> = System.getenv()) = manager.resolverFor(
        try { ProxyCli.settings(g.proxy, g.noProxy, g.pac, g.mode, g.userEnv, env) } catch (e: ProxyCli.ConfigException) { throw ConfigError(e.message ?: "invalid proxy options") },
    )

    /** Applies collections' `proxy` blocks for `lh run` (trusted collections only). */
    val overrides: lh.net.ProxyOverrideProvider by lazy { lh.netcfg.ProxyOverrides(manager) { manager.settings } }

    fun doctorLines(): List<String> = listOf("Proxy: ${ProxyCli.mask(ProxyContext.describe())}")
}

fun proxyCommand(): CliktCommand = ProxyRoot().subcommands(ProxyTest(), ProxyDetect())

class ProxyRoot : CliktCommand(name = "proxy") {
    override fun help(context: Context) = "Proxy diagnostics. Proxy settings come from the proxy options, LH_PROXY* variables and the system (HTTPS_PROXY/HTTP_PROXY/ALL_PROXY/NO_PROXY); see docs/proxy.md"
    override fun run() = Unit
}

class ProxyTest : CliktCommand(name = "test") {
    override fun help(context: Context) = "Show which proxy would be used for a URL and try to connect through it (TCP, plus a TLS handshake for https). Exit 0 when the connection works."
    private val opts by ProxyOptionGroup()
    private val url by argument("url", help = "e.g. https://api.example.com")
    private val timeout by option("--timeout", help = "milliseconds").int().default(10_000)
    override fun run() {
        if (opts.isSet()) ProxyService.install(opts)
        val resolver = if (opts.isSet()) ProxyService.resolverFor(opts) else ProxyContext.resolver
        val r = ProxyTester.test(resolver, url, timeout)
        echo(ProxyCli.mask(r.render()))
        if (r.outcome != ProxyOutcome.OK) throw ProgramResult(ExitCodes.RUNTIME_OR_USAGE)
    }
}

class ProxyDetect : CliktCommand(name = "detect") {
    override fun help(context: Context) = "Show the proxy auto-config (PAC) address the operating system's proxy settings name, and where it was read from. System mode uses it. Exit 0 whatever the answer."
    override fun run() {
        val i = ProxyService.pacLookup.detect()
        val url = i.url
        when {
            url != null -> { echo("System PAC script: ${SystemPacService.mask(url)}"); echo("Read from: ${i.origin}") }
            i.autoDiscover -> echo("The system is set to find the proxy automatically (WPAD), which Lighthouse does not do. No PAC script address is set (${i.origin}).")
            else -> echo("The system settings name no PAC script.")
        }
    }
}
