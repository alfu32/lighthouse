package lh.auth

import com.nimbusds.jose.JWSAlgorithm
import java.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

data class TimeClaim(val name: String, val epochSeconds: Long, val iso: String, val relative: String)

enum class TimeStatus { VALID, EXPIRED, NOT_YET_VALID, NO_EXPIRY }

data class InspectedToken(
    val isJwt: Boolean,
    val header: JsonObject?,
    val claims: JsonObject?,
    val times: List<TimeClaim>,
    val timeStatus: TimeStatus,
    /** null = signature not checked. */
    val validation: IdTokenResult? = null,
)

/** Decodes tokens for display (FR-OAUTH-06). Decoding never implies trust; see [validation]. */
object TokenInspector {
    private val timeNames = listOf("iat", "nbf", "exp", "auth_time")

    fun inspect(token: String, now: Instant = Instant.now()): InspectedToken {
        val parts = token.split('.')
        if (parts.size != 3) return InspectedToken(false, null, null, emptyList(), TimeStatus.NO_EXPIRY)
        val (header, claims) = try {
            Json.parseToJsonElement(String(Codec.b64urlDecode(parts[0]))).jsonObject to
                Json.parseToJsonElement(String(Codec.b64urlDecode(parts[1]))).jsonObject
        } catch (e: Exception) { return InspectedToken(false, null, null, emptyList(), TimeStatus.NO_EXPIRY) }
        val times = timeNames.mapNotNull { n -> claims[n]?.long()?.let { TimeClaim(n, it, Instant.ofEpochSecond(it).toString(), relative(it, now)) } }
        val exp = claims["exp"]?.long(); val nbf = claims["nbf"]?.long()
        val status = when {
            exp != null && now.epochSecond >= exp -> TimeStatus.EXPIRED
            nbf != null && now.epochSecond < nbf -> TimeStatus.NOT_YET_VALID
            exp == null -> TimeStatus.NO_EXPIRY
            else -> TimeStatus.VALID
        }
        return InspectedToken(true, header, claims, times, status)
    }

    /** Decode + validate signature/claims through [validator] (needs issuer, client and JWKS URI). */
    suspend fun inspectAndValidate(token: String, validator: IdTokenValidator, params: IdTokenParams, now: Instant = Instant.now()): InspectedToken =
        inspect(token, now).let { it.copy(validation = validator.validate(token, params)) }

    fun relative(epochSec: Long, now: Instant): String {
        val d = epochSec - now.epochSecond
        val a = kotlin.math.abs(d)
        val txt = buildString {
            val days = a / 86400; val h = a % 86400 / 3600; val m = a % 3600 / 60; val s = a % 60
            if (days > 0) append("${days}d ")
            if (h > 0) append("${h}h ")
            if (m > 0) append("${m}m ")
            if (s > 0 || isEmpty()) append("${s}s")
        }.trim()
        return if (d >= 0) "in $txt" else "$txt ago"
    }

    @Suppress("unused") val defaultAlg = JWSAlgorithm.RS256
}
