package lh.codegen

import lh.model.AuthSpec
import lh.model.HttpSpec
import lh.model.Request
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AuthSnippetsTest {
    private val snippets = Snippets()
    private fun req(auth: AuthSpec) = Request(name = "r", auth = auth, http = HttpSpec("GET", "https://api.example.com/x"))
    private val secrets = SnippetOptions(includeSecrets = true)

    @Test fun curlUsesItsNativeOptionsForDigestNtlmAndSigV4(): Unit {
        assertContains(snippets.render(req(AuthSpec.Digest("ada", "it's")), "curl", secrets), "  --digest --user 'ada:it'\\''s' \\\n")
        assertContains(snippets.render(req(AuthSpec.Ntlm("ada", "pw", "CORP")), "curl", secrets), "  --ntlm --user 'CORP\\ada:pw' \\\n")
        val aws = snippets.render(req(AuthSpec.AwsV4("AKID", "{{awsSecret}}", sessionToken = "tok", region = "eu-west-1", service = "s3", unsignedPayload = true)), "curl", secrets)
        assertContains(aws, "  --aws-sigv4 'aws:amz:eu-west-1:s3' --user 'AKID:{{awsSecret}}' \\\n")
        assertContains(aws, "--header 'X-Amz-Security-Token: tok'"); assertContains(aws, "--header 'X-Amz-Content-Sha256: UNSIGNED-PAYLOAD'")
        // typed-in credentials are hidden unless secrets are included
        val hidden = snippets.render(req(AuthSpec.Digest("ada", "pw")), "curl")
        assertContains(hidden, "--digest --user '<username>:<password>'"); assertFalse(hidden.contains("pw'"))
        assertTrue(snippets.render(req(AuthSpec.AwsV4("a", "b", service = "s3", placement = "query")), "curl", secrets).startsWith("# AWS Signature v4 query"))
    }

    @Test fun signatureSchemesBecomeACommentInEveryTarget(): Unit {
        for (auth in listOf(AuthSpec.OAuth1("ck", "cs"), AuthSpec.Hawk("id1", "k"), AuthSpec.Digest("u", "p"), AuthSpec.Ntlm("u", "p"), AuthSpec.AwsV4("a", "b", service = "s3"))) {
            for (t in snippets.targets()) {
                val text = snippets.render(req(auth), t.id, secrets)
                val word = when (auth) { is AuthSpec.OAuth1 -> "OAuth 1.0a"; is AuthSpec.Hawk -> "Hawk"; is AuthSpec.Digest -> "Digest"; is AuthSpec.Ntlm -> "NTLM"; else -> "AWS Signature v4" }
                val expressed = t.id == "curl" && (auth is AuthSpec.Digest || auth is AuthSpec.Ntlm || auth is AuthSpec.AwsV4)
                if (expressed) assertFalse(text.lines().first().startsWith("#"), "${t.id}: $text")
                else assertTrue(text.lines().take(2).any { (it.startsWith("#") || it.startsWith("//")) && it.contains(word) }, "${t.id} $word:\n$text")
                assertFalse(text.contains("cs&") || text.contains("consumerSecret"), t.id)
            }
        }
    }
}
