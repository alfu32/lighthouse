package lh.vars

import java.net.URLEncoder
import java.util.Base64
import kotlin.test.*

class RedactorTest {
    @Test fun masksKnownSecretInAllEncodings() {
        val r = Redactor(listOf("p@ss w0rd!"))
        val text = "a=p@ss w0rd! b=${URLEncoder.encode("p@ss w0rd!", Charsets.UTF_8)} c=${Base64.getEncoder().encodeToString("p@ss w0rd!".toByteArray())}"
        val out = r.redact(text)
        assertFalse(out.contains("w0rd"), out)
        assertEquals(3, out.split("****").size - 1)
    }

    @Test fun ignoresTooShortSecrets() {
        assertEquals("a b", Redactor(listOf("a")).redact("a b"))
    }

    @Test fun masksBearerBasicJwtAndAssignments() {
        val r = Redactor()
        assertEquals("Authorization: Bearer ****", r.redact("Authorization: Bearer abcdef123456"))
        assertFalse(r.redact("x eyJhbGciOiJI.eyJzdWIiOiIx.sig-abc y").contains("eyJ"))
        assertEquals("client_secret=****&grant_type=x", r.redact("client_secret=topsecret&grant_type=x"))
        assertEquals("{\"password\": \"****\"}", r.redact("{\"password\": \"hunter22\"}").replace("\"****\"", "\"****\""))
    }

    @Test fun sensitiveHeadersAreMasked() {
        val r = Redactor()
        assertEquals("****", r.redactHeader("Authorization", "anything"))
        assertEquals("****", r.redactHeader("cookie", "a=b"))
        assertEquals("application/json", r.redactHeader("Content-Type", "application/json"))
    }

    @Test fun fromContextCollectsSecretValues() {
        val c = VariableContext().set(Scope.ENVIRONMENT, "k", "supersecret", secret = true).set(Scope.ENVIRONMENT, "n", "plain")
        val out = Redactor.from(c).redact("supersecret and plain")
        assertEquals("**** and plain", out)
    }
}
