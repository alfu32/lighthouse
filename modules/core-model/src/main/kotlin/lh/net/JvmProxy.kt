package lh.net

import java.net.Authenticator
import java.net.PasswordAuthentication
import java.net.ProxySelector

/**
 * Makes the JVM-wide defaults follow [ProxyContext]: `ProxySelector.setDefault` (read by JGit, `HttpURLConnection`, gRPC's proxy
 * detector, OkHttp clients built later, `HttpClient.newBuilder().proxy(ProxySelector.getDefault())`) and a default
 * `java.net.Authenticator` that answers proxy challenges only for the proxies our selector handed out.
 * The selector that was the default before ([original], i.e. the OS/JVM one) stays reachable for SYSTEM mode.
 */
object JvmProxy {
    @Volatile var original: ProxySelector? = null
        private set
    private var selector: JavaProxySelector? = null

    /** The selector installed as JVM default (null before [install]); use it for `HttpClient.Builder.proxy`/`.authenticator`. */
    val installed: JavaProxySelector? get() = selector

    @Synchronized
    fun install(resolver: ProxyResolver = ProxyContext.resolver) {
        if (selector != null) return
        val prevSel = ProxySelector.getDefault()
        original = prevSel
        val sel = if (resolver === ProxyContext.resolver) ProxyContext.javaSelector else JavaProxySelector(resolver)
        selector = sel
        ProxySelector.setDefault(sel)
        val prevAuth = runCatching { Authenticator.getDefault() }.getOrNull()
        Authenticator.setDefault(object : Authenticator() {
            override fun getPasswordAuthentication(): PasswordAuthentication? {
                return sel.authenticator.requestPasswordAuthenticationInstance(requestingHost, requestingSite, requestingPort, requestingProtocol, requestingPrompt, requestingScheme, requestingURL, requestorType)
                    ?: prevAuth?.requestPasswordAuthenticationInstance(requestingHost, requestingSite, requestingPort, requestingProtocol, requestingPrompt, requestingScheme, requestingURL, requestorType)
            }
        })
    }
}
