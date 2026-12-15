package lh.runner

import lh.auth.ApiKeyAuth
import lh.auth.ApiKeyLocation
import lh.auth.AuthRequest
import lh.auth.AwsCredentials
import lh.auth.AwsSigV4
import lh.auth.BasicAuth
import lh.auth.BearerAuth
import lh.auth.DigestAuth
import lh.auth.DigestChallenge
import lh.auth.Hawk
import lh.auth.Ntlm
import lh.auth.OAuth1
import lh.model.AuthSpec
import lh.model.Body
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Digest nonces learned during a run, per origin: later requests authenticate preemptively (RFC 7616 §3.3 `nc` counting). */
class DigestSession {
    private class Entry(val challenge: DigestChallenge, val nc: AtomicInteger = AtomicInteger(0))
    private val entries = ConcurrentHashMap<String, Entry>()

    internal fun origin(req: AuthRequest): String = req.uri().let { "${it.scheme?.lowercase()}://${it.host?.lowercase()}:${it.port}" }
    fun remember(req: AuthRequest, c: DigestChallenge) { entries[origin(req)] = Entry(c) }
    fun forget(req: AuthRequest) { entries.remove(origin(req)) }
    /** The cached challenge and the next nonce count for [req]'s origin. */
    fun next(req: AuthRequest): Pair<DigestChallenge, Int>? = entries[origin(req)]?.let { it.challenge to it.nc.incrementAndGet() }
    fun nonce(req: AuthRequest): String? = entries[origin(req)]?.challenge?.nonce
}

/**
 * The one place where request authentication is computed (FR-AUTH): the runner (send) and the desktop preview both call
 * [apply], so what is previewed is what is sent. OAuth 2.0 is the only scheme that needs the network before the request
 * and is handled by [AuthApplier]; Digest and NTLM additionally answer a server challenge ([answerChallenge]).
 */
object AuthSchemes {
    /** What a scheme needs to know about the request beyond [AuthRequest]. */
    class Context(
        val clock: Clock = Clock.systemUTC(),
        /** Nonce cache of the run; null in the preview (nothing is applied before the first challenge). */
        val digest: DigestSession? = null,
        /** The body cannot be hashed (multipart, large file): signing schemes fall back to unsigned payload. */
        val opaqueBody: Boolean = false,
        /** False where a 401 challenge cannot be answered (non-HTTP protocols, preview). */
        val challengeCapable: Boolean = true,
    )

    fun isChallenge(spec: AuthSpec): Boolean = spec is AuthSpec.Digest || spec is AuthSpec.Ntlm
    /** Schemes whose signature covers the body: form bodies are sent exactly as signed. */
    fun signsBody(spec: AuthSpec): Boolean = spec is AuthSpec.AwsV4 || spec is AuthSpec.OAuth1 || spec is AuthSpec.Hawk || spec is AuthSpec.Digest

    class BodyView(val body: Body, val bytes: ByteArray?, val opaque: Boolean, val contentType: String? = (body as? Body.Text)?.contentType)

    private fun formEnc(s: String) = URLEncoder.encode(s, StandardCharsets.UTF_8)
    private const val MAX_SIGNED_FILE = 64L * 1024 * 1024

    /**
     * The bytes authentication sees for an already interpolated [body]. For body-signing schemes a form body becomes the
     * exact urlencoded text that is signed, so the wire bytes match the signature.
     */
    fun bodyView(spec: AuthSpec, body: Body): BodyView = when (body) {
        Body.None -> BodyView(body, null, false)
        is Body.Text -> BodyView(body, body.content.toByteArray(StandardCharsets.UTF_8), false)
        is Body.Form -> if (signsBody(spec)) {
            val text = body.fields.filter { it.enabled }.joinToString("&") { "${formEnc(it.key)}=${formEnc(it.value)}" }
            BodyView(Body.Text("application/x-www-form-urlencoded", text), text.toByteArray(StandardCharsets.UTF_8), false)
        } else BodyView(body, null, false)
        is Body.File -> {
            val bytes = if (signsBody(spec)) runCatching { Path.of(body.path).takeIf { Files.isRegularFile(it) && Files.size(it) <= MAX_SIGNED_FILE }?.let(Files::readAllBytes) }.getOrNull() else null
            BodyView(body, bytes, signsBody(spec) && bytes == null)
        }
        is Body.Multipart -> BodyView(body, null, signsBody(spec))
    }

    /** [url] with [query] appended the way the runner does it. */
    fun fullUrl(url: String, query: List<Pair<String, String>>): String = UrlTools.appendQuery(url, query)

    /**
     * Applies [spec] to [req]. Returns a note for the user when something could not be applied as configured, else null.
     * `OAuth2`, `Inherit` and `NoAuth` do nothing here. Throws [IllegalArgumentException] on invalid configuration.
     */
    fun apply(spec: AuthSpec, req: AuthRequest, interpolate: (String) -> String, ctx: Context = Context()): String? {
        fun v(s: String) = interpolate(s)
        when (spec) {
            AuthSpec.Inherit, AuthSpec.NoAuth, is AuthSpec.OAuth2 -> {}
            is AuthSpec.Basic -> BasicAuth.apply(req, v(spec.username), v(spec.password))
            is AuthSpec.Bearer -> BearerAuth.apply(req, v(spec.token))
            is AuthSpec.ApiKey -> ApiKeyAuth.apply(
                req, v(spec.name), v(spec.value),
                when (spec.location.lowercase()) { "query" -> ApiKeyLocation.QUERY; "cookie" -> ApiKeyLocation.COOKIE; else -> ApiKeyLocation.HEADER },
            )
            is AuthSpec.Digest -> {
                // Preemptive only with a nonce learned earlier in the run; otherwise the 401 challenge is answered.
                val cached = ctx.digest?.next(req)
                if (cached != null) digestHeader(req, cached.first, v(spec.username), v(spec.password), cached.second)
                else if (!ctx.challengeCapable) return "Digest auth needs a server challenge: it is answered on HTTP requests only (no cached nonce for this host)"
            }
            is AuthSpec.Ntlm -> {
                if (!ctx.challengeCapable) return "NTLM auth needs a challenge handshake: it is performed on HTTP requests only"
                req.setHeader("Authorization", "NTLM " + Ntlm.type1())
            }
            is AuthSpec.AwsV4 -> {
                val creds = AwsCredentials(v(spec.accessKey), v(spec.secretKey), v(spec.sessionToken).takeIf { it.isNotEmpty() })
                val service = v(spec.service).ifEmpty { guessAwsService(req) ?: throw IllegalArgumentException("AWS Signature needs a service name (e.g. s3, execute-api)") }
                val region = v(spec.region).ifEmpty { "us-east-1" }
                val now = ctx.clock.instant()
                val v4a = spec.algorithm.equals(AwsSigV4.ALG_V4A, true) || spec.algorithm.equals("sigv4a", true)
                val regionSet = if (v4a) v(spec.regionSet).ifEmpty { v(spec.region).ifEmpty { "*" } } else null
                if (spec.placement.equals("query", true)) AwsSigV4.presign(req, creds, region, service, now, spec.expiresSeconds, signPayload = !spec.unsignedPayload && !ctx.opaqueBody, regionSet = regionSet)
                else AwsSigV4.sign(req, creds, region, service, now, unsignedPayload = spec.unsignedPayload || ctx.opaqueBody, regionSet = regionSet, signAllHeaders = spec.signAllHeaders)
                if (ctx.opaqueBody && !spec.unsignedPayload) return "AWS Signature: this body cannot be hashed (multipart or large file), sent as UNSIGNED-PAYLOAD"
            }
            is AuthSpec.OAuth1 -> {
                val placement = when (spec.placement.lowercase()) { "query" -> OAuth1.Placement.QUERY; "body" -> OAuth1.Placement.BODY; else -> OAuth1.Placement.HEADER }
                OAuth1.apply(req, OAuth1.Params(
                    v(spec.consumerKey), v(spec.consumerSecret), v(spec.token), v(spec.tokenSecret), v(spec.signatureMethod).ifEmpty { "HMAC-SHA1" },
                    v(spec.privateKey), placement, v(spec.realm), v(spec.callback), v(spec.verifier), v(spec.timestamp), v(spec.nonce), v(spec.version),
                    spec.includeBodyHash && !ctx.opaqueBody,
                ), ctx.clock.instant())
                if (ctx.opaqueBody && spec.includeBodyHash) return "OAuth 1.0: this body cannot be hashed (multipart or large file), oauth_body_hash omitted"
            }
            is AuthSpec.EdgeGrid -> lh.auth.EdgeGrid.apply(req, lh.auth.EdgeGrid.Params(
                v(spec.clientToken), v(spec.clientSecret), v(spec.accessToken), v(spec.headersToSign).split(',').map { it.trim() }.filter { it.isNotEmpty() },
                spec.maxBody, v(spec.timestamp), v(spec.nonce)), ctx.clock.instant())
            is AuthSpec.Asap -> lh.auth.Asap.apply(req, v(spec.issuer), v(spec.audience), v(spec.keyId), v(spec.privateKey), v(spec.algorithm).ifEmpty { "RS256" }, v(spec.subject), spec.lifetimeSeconds, ctx.clock.instant())
            is AuthSpec.Hawk -> {
                Hawk.apply(req, Hawk.Params(
                    v(spec.id), v(spec.key), v(spec.algorithm).ifEmpty { "sha256" }, v(spec.ext), v(spec.app), v(spec.dlg), v(spec.nonce), v(spec.timestamp),
                    spec.includePayloadHash && !ctx.opaqueBody,
                ), ctx.clock.instant())
                if (ctx.opaqueBody && spec.includePayloadHash) return "Hawk: this body cannot be hashed (multipart or large file), payload hash omitted"
            }
        }
        return null
    }

    /**
     * Answers a `401` for the challenge-response schemes: sets the `Authorization` header on [req] and returns true when the
     * request should be sent again (once). [sentAuthorization] is what the rejected attempt carried.
     */
    fun answerChallenge(
        spec: AuthSpec, req: AuthRequest, interpolate: (String) -> String, status: Int, responseHeaders: List<Pair<String, String>>,
        digest: DigestSession? = null,
    ): Boolean {
        if (status != 401) return false
        val offers = responseHeaders.filter { it.first.equals("WWW-Authenticate", true) }.map { it.second }
        when (spec) {
            is AuthSpec.Digest -> {
                // Prefer SHA-256 when the server offers several Digest challenges (RFC 7616 §3.7).
                val challenges = offers.flatMap(::splitChallenges).filter { it.startsWith("Digest", true) }.mapNotNull(DigestAuth::parseChallenge)
                val c = challenges.firstOrNull { it.algorithm?.startsWith("SHA-256", true) == true }
                    ?: challenges.firstOrNull { it.algorithm?.startsWith("SHA-512-256", true) == true }
                    ?: challenges.firstOrNull { it.algorithm == null || it.algorithm!!.startsWith("MD5", true) } ?: return false
                // The same nonce was already rejected and is not merely stale: the credentials are wrong.
                val sent = req.header("Authorization")
                if (sent != null && sent.contains("nonce=\"${c.nonce}\"") && !c.stale) { digest?.forget(req); return false }
                digest?.remember(req, c)
                val nc = digest?.next(req)?.second ?: 1
                digestHeader(req, c, interpolate(spec.username), interpolate(spec.password), nc)
                return true
            }
            is AuthSpec.Ntlm -> {
                val token = Ntlm.challengeToken(offers)?.takeIf { it.isNotEmpty() } ?: return false
                val c = Ntlm.parseType2(token) ?: return false
                req.setHeader("Authorization", "NTLM " + Ntlm.type3(c, interpolate(spec.username), interpolate(spec.password), interpolate(spec.domain), interpolate(spec.workstation)))
                return true
            }
            else -> return false
        }
    }

    private fun digestHeader(req: AuthRequest, c: DigestChallenge, user: String, pass: String, nc: Int) {
        val u = req.uri()
        val target = (u.rawPath?.ifEmpty { "/" } ?: "/") + (u.rawQuery?.let { "?$it" } ?: "")
        req.setHeader("Authorization", DigestAuth.authorization(c, req.method.uppercase(), target, user, pass, nc, DigestAuth.randomCnonce(), req.body))
    }

    /** `Digest a="x, y", Basic realm=z, NTLM` → one string per challenge. */
    internal fun splitChallenges(header: String): List<String> {
        val pieces = ArrayList<String>()
        val cur = StringBuilder(); var quoted = false
        for ((idx, ch) in header.withIndex()) {
            if (ch == '"' && (idx == 0 || header[idx - 1] != '\\')) quoted = !quoted
            if (ch == ',' && !quoted) { pieces += cur.toString(); cur.setLength(0) } else cur.append(ch)
        }
        pieces += cur.toString()
        // A piece opens a new challenge when it is a bare scheme (`NTLM`) or `scheme SP something`; `key=value` continues one.
        val opens = Regex("^[A-Za-z][A-Za-z0-9_-]*(\\s+\\S.*)?$")
        val out = ArrayList<String>()
        for (p in pieces.map { it.trim() }.filter { it.isNotEmpty() }) {
            if (out.isEmpty() || opens.matches(p)) out += p else out[out.size - 1] = out.last() + ", " + p
        }
        return out
    }

    /** `<service>.<region>.amazonaws.com` style hosts. */
    private fun guessAwsService(req: AuthRequest): String? {
        val host = runCatching { req.uri().host }.getOrNull()?.lowercase() ?: return null
        if (!host.endsWith(".amazonaws.com")) return null
        val labels = host.removeSuffix(".amazonaws.com").split('.')
        return when {
            labels.any { it == "s3" || it.startsWith("s3-") } -> "s3"
            labels.size >= 2 -> labels[labels.size - 2]
            else -> labels.firstOrNull()
        }
    }
}
