package lh.http

import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.util.concurrent.CopyOnWriteArrayList

/** A cookie as persisted by a [CookieStore]. [expiresAtMs] is epoch millis; [persistent]=false means session cookie. */
data class StoredCookie(
    val name: String,
    val value: String,
    val domain: String,
    val path: String = "/",
    val expiresAtMs: Long = Long.MAX_VALUE,
    val persistent: Boolean = false,
    val secure: Boolean = false,
    val httpOnly: Boolean = false,
    val hostOnly: Boolean = true,
)

/** Cookie persistence SPI. The SQLite-backed implementation (T1.1.5) implements this; domain/path matching is the store's job. */
interface CookieStore {
    /** Called with every cookie parsed from a response (including already-expired ones, which mean "delete"). */
    fun save(requestUrl: String, cookies: List<StoredCookie>)
    /** Cookies to send for [requestUrl] (domain, path, secure and expiry already applied). */
    fun load(requestUrl: String): List<StoredCookie>
    fun all(): List<StoredCookie>
    fun clear()
}

class InMemoryCookieStore : CookieStore {
    private val cookies = CopyOnWriteArrayList<StoredCookie>()

    @Synchronized
    override fun save(requestUrl: String, cookies: List<StoredCookie>) {
        val now = System.currentTimeMillis()
        for (c in cookies) {
            this.cookies.removeIf { it.name == c.name && it.domain == c.domain && it.path == c.path }
            if (c.expiresAtMs > now) this.cookies.add(c)
        }
    }

    override fun load(requestUrl: String): List<StoredCookie> {
        val url = requestUrl.toHttpUrl()
        val now = System.currentTimeMillis()
        return cookies.filter { it.expiresAtMs > now && it.toOkHttp().matches(url) }
            .sortedByDescending { it.path.length }
    }

    override fun all(): List<StoredCookie> = cookies.toList()
    override fun clear() = cookies.clear()
}

internal class StoreCookieJar(private val store: CookieStore) : CookieJar {
    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (cookies.isNotEmpty()) store.save(url.toString(), cookies.map { it.toStored() })
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> = store.load(url.toString()).map { it.toOkHttp() }
}

private fun Cookie.toStored() = StoredCookie(name, value, domain, path, expiresAt, persistent, secure, httpOnly, hostOnly)

private fun StoredCookie.toOkHttp(): Cookie {
    val b = Cookie.Builder().name(name).value(value).path(path)
    if (hostOnly) b.hostOnlyDomain(domain) else b.domain(domain)
    if (persistent) b.expiresAt(expiresAtMs.coerceAtMost(253402300799999L))
    if (secure) b.secure()
    if (httpOnly) b.httpOnly()
    return b.build()
}
