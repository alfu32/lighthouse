package lh.netcfg

import lh.net.PacEvaluator
import lh.net.SystemPacScript
import lh.net.SystemPacSource
import lh.script.ScriptEngine

/**
 * Owns the detection of the system's PAC address and one [PacProvider] per detected address, for System mode.
 *  - Detection is lazy (first use) and cached for [cacheMs], so a changed network is picked up without a restart.
 *  - A script that cannot be loaded is not requested again for [cacheMs] (negative cache), so a dead address costs one timeout a
 *    minute rather than one per request.
 */
class SystemPacService(
    private val lookup: SystemPacLookup,
    private val engine: () -> ScriptEngine,
    private val fetcher: PacFetcher,
    private val dns: PacDns,
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
    private val cacheMs: Long = 60_000,
) : SystemPacSource {
    private var info: SystemPacInfo? = null
    private var detectedAt = 0L
    private val providers = HashMap<String, PacProvider>()

    /** The current detection result; [refresh] ignores the cache (the Detect button). Never throws. */
    @Synchronized fun detect(refresh: Boolean = false): SystemPacInfo {
        val cached = info
        if (!refresh && cached != null && clock() - detectedAt < cacheMs) return cached
        val fresh = try { lookup.detect() } catch (_: Throwable) { SystemPacInfo.NONE }
        info = fresh; detectedAt = clock()
        providers.keys.retainAll(setOfNotNull(fresh.url))
        return fresh
    }

    /** Forgets the cached detection (the next use reads the system again). */
    @Synchronized fun invalidate() { info = null }

    override fun current(): SystemPacScript? {
        val provider: PacProvider; val origin: String; val url: String
        synchronized(this) {
            val i = detect()
            url = i.url?.takeIf { it.isNotBlank() } ?: return null
            origin = i.origin
            provider = providers.getOrPut(url) { PacProvider(url, engine, fetcher, dns, clock = clock, log = log, failedLoadRetryMs = cacheMs) }
        }
        return SystemPacScript(mask(url), origin, PacEvaluator { u, h -> provider.findProxyForUrl(u, h) })
    }

    companion object {
        /** A PAC address shown to the user must not carry a password. */
        fun mask(url: String): String = url.replace(Regex("(?<=://)([^/@\\s:]+):[^/@\\s]*@"), "$1:***@")
    }
}
