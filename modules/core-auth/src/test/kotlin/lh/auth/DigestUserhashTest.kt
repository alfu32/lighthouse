package lh.auth

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DigestUserhashTest {
    // SHA-256 variant of the RFC example input (the RFC's own vector is SHA-512-256, see the next test); expectation computed independently.
    @Test fun `userhash sends H(username colon realm) and the flag, response still uses the real user name`() {
        val c = DigestChallenge("api@example.org", "5TsQWLVdgBdmrQ0XsxbDODV+57QdFR34I9HAbC/RVvkK", "HRPCssKJSGjCrkzDg8OhwpzCiGPChXYjwrI2QmXDnsOS", listOf("auth"), "SHA-256", userhash = true)
        val h = DigestAuth.authorization(c, "GET", "/doe.json", "J\u00e4s\u00f8n Doe", "Secret, or not?", 1, "NTg6RKcb9boFIAS3KrFK9BGeh+iDa/sm6jUMp2wds69v")
        // RFC 7616 section 3.9.2: SHA-256("J\u00e4s\u00f8n Doe:api@example.org")
        assertTrue(h.contains("username=\"5a1a8a47df5c298551b9b42ba9b05835174a5bd7d511ff7fe9191d8e946fc4e7\""), h)
        assertTrue(h.contains("userhash=true"), h)
        val plain = DigestAuth.authorization(c.copy(userhash = false), "GET", "/doe.json", "J\u00e4s\u00f8n Doe", "Secret, or not?", 1, "NTg6RKcb9boFIAS3KrFK9BGeh+iDa/sm6jUMp2wds69v")
        assertEquals(h.substringAfter("response=\"").substringBefore('"'), plain.substringAfter("response=\"").substringBefore('"'))
    }

    // RFC 7616 section 3.9.2 uses SHA-512-256 (not SHA-256): this reproduces the published username hash and response exactly.
    @Test fun `RFC 7616 section 3_9_2 SHA-512-256 example with userhash is reproduced`() {
        val c = DigestChallenge("api@example.org", "5TsQWLVdgBdmrQ0XsxbDODV+57QdFR34I9HAbC/RVvkK", "HRPCssKJSGjCrkzDg8OhwpzCiGPChXYjwrI2QmXDnsOS", listOf("auth"), "SHA-512-256", userhash = true)
        val h = DigestAuth.authorization(c, "GET", "/doe.json", "J\u00e4s\u00f8n Doe", "Secret, or not?", 1, "NTg6RKcb9boFIAS3KrFK9BGeh+iDa/sm6jUMp2wds69v")
        assertTrue(h.contains("username=\"793263caabb707a56211940d90411ea4a575adeccb7e360aeb624ed06ece9b0b\""), h)
        assertTrue(h.contains("response=\"3798d4131c277846293534c3edc11bd8a5e4cdcbff78b05db9d95eeb1cec68a5\""), h)
    }

    @Test fun `challenge parsing reads userhash`() {
        assertTrue(DigestAuth.parseChallenge("Digest realm=\"r\", nonce=\"n\", userhash=true")!!.userhash)
    }
}
