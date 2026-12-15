package lh.app

import lh.app.ui.AuthEditorPanel
import lh.app.ui.AuthSchemeForms
import lh.app.vm.InheritedViews
import lh.app.vm.RequestPreparer
import lh.auth.AuthRequest
import lh.model.AuthSpec
import lh.model.Body
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import lh.runner.AuthSchemes
import lh.storage.CollectionConfig
import lh.storage.Inheritance
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JTextField
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AuthSchemesUiTest {
    private val samples = listOf(
        AuthSpec.Digest("ada", "{{pw}}"),
        AuthSpec.AwsV4("AKID", "sec", "tok", "eu-west-1", "s3", "query", 60, true),
        AuthSpec.OAuth1("ck", "cs", "t", "ts", "RSA-SHA1", "PEM", "body", "realm", "cb", "ver", "1", "n", "1.0", true),
        AuthSpec.Ntlm("ada", "pw", "CORP", "WS"),
        AuthSpec.Hawk("id", "key", "sha1", "ext", "app", "dlg", "n", "5", true),
    )

    @Test fun everySchemeLoadsIntoItsFormAndEditsComeBackUnchanged(): Unit = SwingUtilities.invokeAndWait {
        for (s in samples) {
            val edits = mutableListOf<AuthSpec>()
            val forms = AuthSchemeForms { edits += it }
            assertTrue(forms.load(s))
            assertTrue(edits.isEmpty(), "loading must not fire an edit")
            val id = AuthSchemeForms.IDS[forms.indexOf(s)]
            // touching any field re-emits the whole value: nothing that was loaded is lost
            val first = when (s) { is AuthSpec.AwsV4 -> "accessKey"; is AuthSpec.OAuth1 -> "consumerKey"; is AuthSpec.Hawk -> "id"; else -> "username" }
            val f = forms.widget(id, first) as JTextField
            f.text = f.text + "!"
            val expected: AuthSpec = when (s) {
                is AuthSpec.Digest -> s.copy(username = "ada!"); is AuthSpec.AwsV4 -> s.copy(accessKey = "AKID!"); is AuthSpec.OAuth1 -> s.copy(consumerKey = "ck!")
                is AuthSpec.Ntlm -> s.copy(username = "ada!"); is AuthSpec.Hawk -> s.copy(id = "id!"); else -> s
            }
            assertEquals(expected, edits.last())
        }
        val forms = AuthSchemeForms { }
        assertFalse(forms.load(AuthSpec.Basic("u", "p")))
        assertEquals(AuthSpec.Hawk("", ""), forms.forIndex(4, AuthSpec.Digest("u", "p")))
        val kept = AuthSpec.Ntlm("u", "p"); assertEquals(kept, forms.forIndex(3, kept))
    }

    @Test fun settingsEditorSelectsAndEditsTheNewTypes(): Unit = SwingUtilities.invokeAndWait {
        val out = mutableListOf<AuthSpec>()
        val panel = AuthEditorPanel("Inherit", "inherits") { out += it }
        fun <T> find(c: java.awt.Container, cls: Class<T>, pred: (T) -> Boolean): T? {
            for (ch in c.components) {
                if (cls.isInstance(ch) && pred(cls.cast(ch))) return cls.cast(ch)
                if (ch is java.awt.Container) find(ch, cls, pred)?.let { return it }
            }
            return null
        }
        val type = find(panel, JComboBox::class.java) { it.itemCount == 13 }!!
        assertEquals(listOf("Digest", "AWS Signature", "OAuth 1.0", "NTLM", "Hawk", "Akamai EdgeGrid", "Atlassian ASAP"), (6..12).map { type.getItemAt(it) })
        type.selectedIndex = 7
        assertEquals(AuthSpec.AwsV4("", ""), out.last())
        find(panel, JTextField::class.java) { it.name == "auth.service" }!!.text = "s3"
        find(panel, JCheckBox::class.java) { it.name == "auth.unsignedPayload" }!!.doClick()
        assertEquals(AuthSpec.AwsV4("", "", service = "s3", unsignedPayload = true), out.last())
        for (s in samples) {
            val n = out.size
            panel.load(s)
            assertEquals(n, out.size, "load is silent")
            assertEquals(6 + samples.indexOf(s), type.selectedIndex)
        }
        panel.load(AuthSpec.Basic("u", "p")); assertEquals(2, type.selectedIndex)
    }

    @Test fun inheritedDisplayDescribesEveryScheme(): Unit {
        assertEquals("Digest auth as ada", InheritedViews.describeAuth(samples[0]))
        assertEquals("AWS Signature v4 (s3/eu-west-1), presigned URL", InheritedViews.describeAuth(samples[1]))
        assertEquals("OAuth 1.0 (RSA-SHA1)", InheritedViews.describeAuth(samples[2]))
        assertEquals("NTLM as CORP\\ada", InheritedViews.describeAuth(samples[3]))
        assertEquals("Hawk (id id)", InheritedViews.describeAuth(samples[4]))
    }

    private fun eff(r: Request, config: CollectionConfig) = Inheritance.resolve(config, emptyList(), "r.req.yaml", r)

    /** Preview and send share one applier: with a pinned timestamp/nonce the previewed header is byte for byte the sent one. */
    @Test fun previewEqualsWhatTheRunnerApplies(): Unit {
        val body = Body.Form(listOf(KeyValue("a", "1 2")))
        val cases = listOf(
            AuthSpec.OAuth1("ck", "{{sec}}", timestamp = "1", nonce = "n"),
            AuthSpec.OAuth1("ck", "{{sec}}", timestamp = "1", nonce = "n", placement = "body"),
            AuthSpec.Hawk("id", "{{sec}}", nonce = "abc", timestamp = "5", includePayloadHash = true),
            AuthSpec.Basic("u", "{{sec}}"), AuthSpec.ApiKey("k", "{{sec}}", "query"),
        )
        for (auth in cases) {
            val config = CollectionConfig(name = "c", auth = auth, vars = listOf(KeyValue("sec", "s3cret")))
            val req = Request(name = "r", http = HttpSpec("POST", "https://x.test/p", query = listOf(KeyValue("q", "v w")), body = body))
            val p = RequestPreparer.prepare(eff(req, config), null).resolved.request.http!!
            val view = AuthSchemes.bodyView(auth, body)
            val ar = AuthRequest("POST", AuthSchemes.fullUrl("https://x.test/p", listOf("q" to "v w")), mutableListOf(), view.bytes, view.contentType)
            AuthSchemes.apply(auth, ar, { it.replace("{{sec}}", "s3cret") })
            assertEquals(ar.url, lh.runner.AuthSchemes.fullUrl(p.url, p.query.map { it.key to it.value }), auth.toString())
            assertEquals(ar.headers, p.headers.map { it.key to it.value }, auth.toString())
            if (auth is AuthSpec.OAuth1 && auth.placement == "body") assertEquals(String(ar.body!!), (p.body as Body.Text).content)
        }
        // the inherited scheme is shown on a request that says "inherit"; an invalid configuration is a preview warning, not a crash
        val bad = RequestPreparer.prepare(eff(Request(name = "r", http = HttpSpec("GET", "https://x.test")), CollectionConfig(name = "c", auth = AuthSpec.OAuth1("ck", signatureMethod = "RSA-SHA1"))), null)
        assertTrue(bad.warnings.single().startsWith("Auth: "), bad.warnings.toString())
        val aws = RequestPreparer.prepare(eff(Request(name = "r", http = HttpSpec("GET", "https://x.test")), CollectionConfig(name = "c", auth = AuthSpec.AwsV4("A", "S", service = "s3"))), null)
        assertTrue(aws.resolved.request.http!!.headers.first { it.key == "Authorization" }.value.startsWith("AWS4-HMAC-SHA256 Credential=A/"))
    }
}
