package lh.app

import lh.auth.BrowserLauncher
import lh.auth.Form
import lh.idp.IdpClient
import lh.idp.IdpConfig
import lh.idp.IdpUser
import lh.idp.MockIdp
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/** Shared by the OAuth panel GUI test and screenshot tool: an in-process identity provider on 127.0.0.1 and a "browser" that is plain HTTP. */
object OAuthFixtures {
    const val CLIENT = "my-client"

    fun freePort(): Int = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

    /** A public client with PKCE; [redirects] are the registered redirect URIs. The user signs in automatically (no login page is needed without a person). */
    fun idp(vararg redirects: String, scopes: List<String> = emptyList()): MockIdp = MockIdp.start(IdpConfig(
        clients = listOf(IdpClient(CLIENT, name = "Lighthouse demo", redirectUris = redirects.toList(), requirePkce = true, scopes = scopes)),
        users = listOf(IdpUser("alice", "pw", claims = mapOf("name" to "Alice Example", "email" to "alice@example.test", "email_verified" to "true"))),
        autoApprove = true,
    ))
}

/**
 * Stands in for the system browser: follows the authorization URL's redirects over HTTP and, unless [deliver] is false, makes the last request,
 * to the address the app listens on. With [deliver] false it only records that address-with-result ([finalLocation]), which is what a user would copy and paste.
 */
class DrivingBrowser(@Volatile var deliver: Boolean = true) : BrowserLauncher {
    val urls = java.util.concurrent.CopyOnWriteArrayList<String>()
    @Volatile var finalLocation: String? = null

    override fun open(url: String): Boolean {
        urls += url
        thread(isDaemon = true, name = "fake-browser") {
            val c = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
            var next = url
            repeat(6) {
                val r = c.send(HttpRequest.newBuilder(URI(next)).GET().build(), HttpResponse.BodyHandlers.discarding())
                val loc = r.headers().firstValue("location").orElse(null) ?: return@thread
                val target = URI(next).resolve(loc)
                val q = Form.decode(target.rawQuery.orEmpty()).toMap()
                if ("code" in q || "error" in q) {
                    finalLocation = target.toString()
                    if (deliver) c.send(HttpRequest.newBuilder(target).GET().build(), HttpResponse.BodyHandlers.discarding())
                    return@thread
                }
                next = target.toString()
            }
        }
        return true
    }
}
