package lh.idp

import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import java.net.CookieManager
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Base64
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import lh.auth.BrowserLauncher
import lh.auth.Form

class MutableClock(var now: Instant = Instant.now()) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId?): Clock = this
    override fun instant(): Instant = now
    fun advanceSeconds(s: Long) { now = now.plusSeconds(s) }
}

/** `@Test fun x() = suspendTest { ... }` keeps the test method returning Unit (JUnit 5 silently skips value-returning tests). */
fun suspendTest(block: suspend () -> Unit) { runBlocking { block() } }

class R(val status: Int, val headers: Map<String, List<String>>, val body: String) {
    fun header(n: String): String? = headers.entries.firstOrNull { it.key.equals(n, true) }?.value?.firstOrNull()
    val location: String? get() = header("location")
    fun json(): JsonObject = Json.parseToJsonElement(body).jsonObject
    fun str(k: String): String? = (json()[k] as? kotlinx.serialization.json.JsonPrimitive)?.content
    fun locationParams(): Map<String, String> = Form.decode(URI(location!!).rawQuery.orEmpty()).toMap()
}

/** Raw HTTP with a cookie jar and no redirect following: this is "the browser" and "the client" in tests. */
class Http(private val cookies: Boolean = true) {
    private val client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
        .apply { if (cookies) cookieHandler(CookieManager()) }.build()

    private fun send(b: HttpRequest.Builder): R {
        val r = client.send(b.build(), HttpResponse.BodyHandlers.ofString())
        return R(r.statusCode(), r.headers().map(), r.body())
    }

    fun get(url: String, headers: Map<String, String> = emptyMap()): R =
        send(HttpRequest.newBuilder(URI.create(url)).also { b -> headers.forEach { (k, v) -> b.header(k, v) } }.GET())

    fun post(url: String, form: List<Pair<String, String>>, headers: Map<String, String> = emptyMap()): R =
        send(
            HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "application/x-www-form-urlencoded")
                .also { b -> headers.forEach { (k, v) -> b.header(k, v) } }
                .POST(HttpRequest.BodyPublishers.ofString(Form.encode(form))),
        )

    fun options(url: String): R = send(HttpRequest.newBuilder(URI.create(url)).method("OPTIONS", HttpRequest.BodyPublishers.noBody()))

    /**
     * Plays the user's browser against an authorization URL: follows the login page (if shown) and returns the final
     * redirect back to the client (`Location` of the last response), or the response if it never redirects.
     */
    fun authorize(url: String, user: String? = "alice", password: String = "pw1"): R {
        val first = get(url)
        if (first.status != 200 || user == null) return first
        val hidden = Regex("""<input type="hidden" name="([^"]*)" value="([^"]*)">""").findAll(first.body)
            .map { unesc(it.groupValues[1]) to unesc(it.groupValues[2]) }.toList()
        val action = Regex("""<form method="post" action="([^"]*)">""").find(first.body)!!.groupValues[1]
        return post(URI.create(url).resolve(unesc(action)).toString(), hidden + listOf("username" to user, "password" to password, "action" to "login"))
    }

    private fun unesc(s: String) = s.replace("&quot;", "\"").replace("&lt;", "<").replace("&gt;", ">").replace("&#39;", "'").replace("&amp;", "&")
}

/** Launches "the browser" for core-auth's authorization-code flow and delivers the redirect to the loopback listener. */
class DrivingBrowser(private val user: String? = "alice", private val password: String = "pw1") : BrowserLauncher {
    @Volatile var lastAuthorizeUrl: String? = null
    @Volatile var lastResponse: R? = null
    override fun open(url: String): Boolean {
        lastAuthorizeUrl = url
        val http = Http()
        val r = http.authorize(url, user, password)
        lastResponse = r
        r.location?.let { http.get(it) }
        return true
    }
}

fun claimsOf(jwt: String): JWTClaimsSet = SignedJWT.parse(jwt).jwtClaimsSet

fun basic(id: String, secret: String) = mapOf("Authorization" to "Basic " + Base64.getEncoder().encodeToString("${Form.enc(id)}:${Form.enc(secret)}".toByteArray()))

fun rsa(kid: String): RSAKey = RSAKeyGenerator(2048).keyID(kid).generate()
fun publicJwks(k: RSAKey): String = JWKSet(k.toPublicJWK()).toString()

object Fx {
    const val WEB_SECRET = "s3cret & more"
    const val SVC_SECRET = "svc-secret"
    const val CSJ_SECRET = "a-very-long-client-secret-0123456789abcdef"
    val pkjKey: RSAKey = rsa("pkj-1")
    val partnerKey: RSAKey = rsa("partner-1")

    val alice = IdpUser(
        "alice", "pw1",
        claims = mapOf("email" to "alice@example.test", "email_verified" to "true", "name" to "Alice A", "preferred_username" to "alice", "tenant" to "acme"),
        listClaims = mapOf("roles" to listOf("admin", "dev")),
    )
    val bob = IdpUser("bob", "pw2", sub = "user-bob")

    val clients = listOf(
        IdpClient("web", WEB_SECRET, name = "Web App", redirectUris = listOf("http://127.0.0.1/callback")),
        IdpClient("spa", redirectUris = listOf("http://127.0.0.1/callback"), requirePkce = true),
        IdpClient("svc", SVC_SECRET, authMethod = ClientAuth.POST, scopes = listOf("read", "write"), claims = mapOf("tenant" to "acme"), grantTypes = listOf(GrantType.CLIENT_CREDENTIALS, GrantType.TOKEN_EXCHANGE)),
        IdpClient("pkj", authMethod = ClientAuth.PRIVATE_KEY_JWT, publicJwk = publicJwks(pkjKey)),
        IdpClient("csj", CSJ_SECRET, authMethod = ClientAuth.SECRET_JWT),
        IdpClient("tv", grantTypes = listOf(GrantType.DEVICE_CODE, GrantType.REFRESH_TOKEN)),
        IdpClient("locked", "x", scopes = listOf("read"), grantTypes = listOf(GrantType.CLIENT_CREDENTIALS)),
    )

    fun config(
        autoApprove: Boolean = true, refreshRotation: Boolean = false, format: TokenFormat = TokenFormat.JWT, signing: SigningConfig = SigningConfig(),
        extra: (IdpConfig) -> IdpConfig = { it },
    ) = extra(
        IdpConfig(
            clients = clients, users = listOf(alice, bob), autoApprove = autoApprove, refreshRotation = refreshRotation,
            accessTokenFormat = format, signing = signing,
            trustedAssertionIssuers = listOf(TrustedAssertionIssuer("partner", publicJwk = publicJwks(partnerKey))),
        ),
    )
}
