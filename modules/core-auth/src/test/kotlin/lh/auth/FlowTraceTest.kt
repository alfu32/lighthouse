package lh.auth

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FlowTraceTest {
    @Test fun `redactor masks form json headers and urls`() {
        assertEquals("grant_type=password&username=bob&password=[REDACTED]", Redactor.body("grant_type=password&username=bob&password=hunter2"))
        val json = Redactor.body("""{"access_token":"A","nested":{"refresh_token":"R","keep":"k"},"list":[{"id_token":"I"}],"expires_in":3600}""")!!
        assertFalse("\"A\"" in json || "\"R\"" in json || "\"I\"" in json, json)
        assertTrue("\"keep\":\"k\"" in json && "3600" in json)
        assertEquals(Redactor.MASK, Redactor.header("Authorization", "Bearer x"))
        assertEquals(Redactor.MASK, Redactor.header("Set-Cookie", "a=b"))
        assertEquals("text/plain", Redactor.header("Content-Type", "text/plain"))
        val u = Redactor.url("https://cb.test/callback?code=SECRET&state=abc#f")
        assertFalse("SECRET" in u); assertTrue("state=abc" in u && u.endsWith("#f"))
    }

    @Test fun `tracing http records redacted exchanges`() = runBlocking {
        val trace = FlowTrace()
        val http = TracingHttp({ TokenHttpResponse(200, listOf("Set-Cookie" to "sid=1"), """{"access_token":"AT-SECRET","expires_in":1}""") }, trace)
        http.send(TokenHttpRequest("POST", "https://as.test/token?client_secret=Q", listOf("Authorization" to "Basic c2VjcmV0"), "grant_type=authorization_code&code=CODE123&code_verifier=VER456"))
        val text = trace.toText()
        for (s in listOf("AT-SECRET", "CODE123", "VER456", "c2VjcmV0", "sid=1", "client_secret=Q")) assertFalse(s in text, "$s leaked:\n$text")
        assertTrue("grant_type=authorization_code" in text && "POST" in text && "200" in text)
        assertEquals(2, trace.entries.size)
    }
}
