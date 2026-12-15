package lh.auth

import java.time.Instant
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TokenInspectorTest {
    private val now = Instant.parse("2030-01-01T00:00:00Z")
    private val key = TestTokens.rsaKey("k")

    @Test fun `decodes header claims and human times`() {
        val t = TestTokens.idToken(key, "https://iss", JsonPrimitive("c"), now, overrides = mapOf("nbf" to JsonPrimitive(now.epochSecond - 30)))
        val i = TokenInspector.inspect(t, now.plusSeconds(90))
        assertTrue(i.isJwt)
        assertEquals("RS256", (i.header!!["alg"] as JsonPrimitive).content)
        assertEquals("https://iss", (i.claims!!["iss"] as JsonPrimitive).content)
        val exp = i.times.single { it.name == "exp" }
        assertEquals(now.epochSecond + 600, exp.epochSeconds)
        assertEquals("in 8m 30s", exp.relative)
        assertEquals("1m 30s ago", i.times.single { it.name == "iat" }.relative)
        assertEquals(TimeStatus.VALID, i.timeStatus)
    }

    @Test fun `expired and not yet valid`() {
        val t = TestTokens.idToken(key, "i", JsonPrimitive("c"), now, overrides = mapOf("nbf" to JsonPrimitive(now.epochSecond + 100)))
        assertEquals(TimeStatus.EXPIRED, TokenInspector.inspect(t, now.plusSeconds(601)).timeStatus)
        assertEquals(TimeStatus.NOT_YET_VALID, TokenInspector.inspect(t, now).timeStatus)
    }

    @Test fun `opaque and garbage tokens are not jwts`() {
        assertFalse(TokenInspector.inspect("opaque-token-123").isJwt)
        assertFalse(TokenInspector.inspect("a.b.c").isJwt)
        assertEquals("in 1d 2h 3m 4s", TokenInspector.relative(now.epochSecond + 93784, now))
        assertEquals("0s ago".replace(" ago", ""), TokenInspector.relative(now.epochSecond, now).removePrefix("in "))
    }
}
