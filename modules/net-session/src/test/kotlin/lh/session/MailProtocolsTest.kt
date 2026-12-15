package lh.session

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MailProtocolsTest {
    @TempDir lateinit var dir: Path
    private fun b64(s: String) = Base64.getEncoder().encodeToString(s.toByteArray())

    /** A small SMTP server: EHLO, STARTTLS, AUTH PLAIN/LOGIN (alice/s3cret), MAIL/RCPT/DATA, QUIT. */
    private fun smtp(tls: Tls?, offerStartTls: Boolean = true, mechanisms: String = "PLAIN LOGIN", data: StringBuilder = StringBuilder()) = FakeServer(tls) { w ->
        w.line("220-fake.example ESMTP")
        w.line("220 ready")
        var authed = false
        while (true) {
            val l = w.readLine()
            val cmd = l.substringBefore(' ').uppercase()
            when {
                cmd == "EHLO" -> {
                    w.line("250-fake.example greets ${l.substringAfter(' ')}")
                    if (offerStartTls && !w.tls) w.line("250-STARTTLS")
                    w.line("250-AUTH $mechanisms")
                    w.line("250 SIZE 1000000")
                }
                cmd == "STARTTLS" -> { w.line("220 go ahead"); w.startTls() }
                l.startsWith("AUTH PLAIN ") -> if (l.substringAfter("AUTH PLAIN ") == b64("\u0000alice\u0000s3cret")) { authed = true; w.line("235 2.7.0 ok") } else w.line("535 5.7.8 bad credentials")
                l == "AUTH LOGIN" -> {
                    w.line("334 " + b64("Username:")); val u = w.readLine()
                    w.line("334 " + b64("Password:")); val p = w.readLine()
                    if (u == b64("alice") && p == b64("s3cret")) { authed = true; w.line("235 2.7.0 ok") } else w.line("535 5.7.8 bad credentials")
                }
                cmd == "MAIL" -> w.line(if (authed) "250 2.1.0 sender ok" else "530 5.7.0 authentication required")
                cmd == "RCPT" -> w.line("250 2.1.5 recipient ok")
                cmd == "DATA" -> { w.line("354 end with <CRLF>.<CRLF>"); data.append(String(w.readUntil("\r\n.\r\n".toByteArray()))); w.line("250 2.0.0 queued as ABC123") }
                cmd == "QUIT" -> { w.line("221 bye"); return@FakeServer }
                else -> w.line("500 unknown")
            }
        }
    }

    private val mail = mapOf("username" to "alice", "password" to "s3cret", "from" to "a@example.test", "to" to "b@example.test", "subject" to "Hi", "body" to "line one")

    @Test fun `smtp upgrades with STARTTLS, authenticates with PLAIN and sends a message`() {
        val tls = Tls(dir); val data = StringBuilder()
        smtp(tls, data = data).use { s ->
            val r = runLibrary("smtp", s.port, mail, tls = tls.trust).mustPass()
            s.check()
            assertEquals("queued as ABC123", r.variables["smtp.queued"]?.substringAfter(' '))
            assertEquals("plain", r.variables["smtp.authenticated"])
            assertEquals("true", r.variables["tls.active"])
            assertEquals("TLSv1.3", r.variables["tls.version"])
            assertEquals(mapOf("smtp.queued" to "2.0.0 queued as ABC123"), r.exported)
            assertEquals(2, s.seen.count { it.startsWith("EHLO localhost") }, "EHLO is repeated after STARTTLS")
            assertTrue(data.toString().contains("Subject: Hi\r\n\r\nline one"), data.toString())
            assertFalse(r.variables.containsKey("password"), "secret parameters are not reported")
            val shown = r.transcript.render()
            assertFalse(shown.contains(b64("\u0000alice\u0000s3cret").take(12)), "sensitive payloads are hidden in the transcript")
        }
    }

    @Test fun `smtp falls back to AUTH LOGIN and works without TLS`() {
        smtp(null, offerStartTls = false, mechanisms = "LOGIN").use { s ->
            val r = runLibrary("smtp", s.port, mail).mustPass()
            s.check()
            assertEquals("login", r.variables["smtp.authenticated"])
            assertEquals("false", r.variables["tls.active"])
        }
    }

    @Test fun `smtp reports refused credentials, missing STARTTLS and an untrusted certificate`() {
        smtp(null, offerStartTls = false).use { s ->
            val r = runLibrary("smtp", s.port, mail + ("password" to "wrong"))
            assertFalse(r.ok); assertTrue(r.error!!.contains("authentication failed: 535"), r.error)
        }
        smtp(null, offerStartTls = false).use { s ->
            val r = runLibrary("smtp", s.port, mail + ("starttls" to "required"))
            assertFalse(r.ok); assertTrue(r.error!!.contains("does not offer STARTTLS"), r.error)
        }
        val tls = Tls(dir)
        smtp(tls).use { s ->
            val r = runLibrary("smtp", s.port, mail) // certificate not trusted
            assertFalse(r.ok); assertTrue(r.error!!.contains("TLS", ignoreCase = true), r.error)
            assertFalse(s.seen.any { it.startsWith("AUTH") }, "no credentials after a failed handshake")
        }
    }

    @Test fun `smtp probe without credentials or message just says hello`() {
        smtp(null, offerStartTls = false).use { s ->
            val r = runLibrary("smtp", s.port).mustPass()
            s.check()
            assertEquals(listOf("EHLO localhost", "QUIT"), s.seen)
            assertEquals("ready", r.variables["smtp.banner"])
            assertTrue(r.variables["smtp.capabilities"]!!.contains("250-AUTH PLAIN LOGIN"))
        }
    }

    private fun pop3(tls: Tls?) = FakeServer(tls) { w ->
        w.line("+OK POP3 ready <1896.697170952@fake.example>")
        while (true) {
            val l = w.readLine()
            when (l.substringBefore(' ').uppercase()) {
                "CAPA" -> { w.line("+OK"); w.line("USER"); if (tls != null && !w.tls) w.line("STLS"); w.line(".") }
                "STLS" -> { w.line("+OK begin TLS"); w.startTls() }
                "USER" -> w.line("+OK")
                "PASS" -> w.line(if (l == "PASS s3cret") "+OK logged in" else "-ERR invalid password")
                "STAT" -> w.line("+OK 2 320")
                "LIST" -> { w.line("+OK 2 messages"); w.line("1 120"); w.line("2 200"); w.line(".") }
                "RETR" -> { w.line("+OK 120 octets"); w.say("Subject: one\r\n\r\nfirst body\r\nsecond line\r\n.\r\n") }
                "QUIT" -> { w.line("+OK bye"); return@FakeServer }
                else -> w.line("-ERR unknown")
            }
        }
    }

    @Test fun `pop3 logs in, lists and retrieves a message`() {
        pop3(null).use { s ->
            val r = runLibrary("pop3", s.port, mapOf("username" to "alice", "password" to "s3cret", "retrieve" to "1")).mustPass()
            s.check()
            assertEquals("2", r.variables["pop3.count"]); assertEquals("320", r.variables["pop3.size"])
            assertEquals("1 120\n2 200\n.", r.variables["pop3.list"])
            assertEquals("Subject: one\r\n\r\nfirst body\r\nsecond line", r.variables["pop3.message"])
            assertEquals(listOf("USER alice", "PASS s3cret", "STAT", "LIST", "RETR 1", "QUIT"), s.seen)
        }
    }

    @Test fun `pop3 upgrades with STLS and rejects a bad password`() {
        val tls = Tls(dir)
        pop3(tls).use { s ->
            val r = runLibrary("pop3", s.port, mapOf("username" to "alice", "password" to "s3cret", "stls" to "auto", "list" to "false"), tls = tls.trust).mustPass()
            s.check()
            assertEquals("true", r.variables["tls.active"])
            assertEquals(listOf("CAPA", "STLS", "USER alice", "PASS s3cret", "STAT", "QUIT"), s.seen)
        }
        pop3(null).use { s ->
            val r = runLibrary("pop3", s.port, mapOf("username" to "alice", "password" to "nope"))
            assertFalse(r.ok); assertTrue(r.error!!.contains("authentication failed: -ERR invalid password"), r.error)
        }
    }

    private fun imap(tls: Tls?) = FakeServer(tls) { w ->
        w.line("* OK IMAP4rev1 fake ready")
        while (true) {
            val l = w.readLine()
            val tag = l.substringBefore(' '); val rest = l.substringAfter(' ')
            when {
                rest == "CAPABILITY" -> { w.line("* CAPABILITY IMAP4rev1${if (tls != null && !w.tls) " STARTTLS" else ""} AUTH=PLAIN"); w.line("$tag OK done") }
                rest == "STARTTLS" -> { w.line("$tag OK begin TLS"); w.startTls() }
                rest.startsWith("LOGIN ") -> w.line(if (rest == "LOGIN \"alice\" \"s3cret\"") "$tag OK logged in" else "$tag NO [AUTHENTICATIONFAILED] invalid credentials")
                rest.startsWith("SELECT ") -> { w.line("* 3 EXISTS"); w.line("* 0 RECENT"); w.line("* OK [UIDVALIDITY 1700000000] ok"); w.line("$tag OK [READ-WRITE] done") }
                rest.startsWith("FETCH ") -> { w.line("* 1 FETCH (FLAGS (\\Seen) BODY[HEADER.FIELDS (SUBJECT FROM DATE)] {22}"); w.line("Subject: hello there"); w.line(")"); w.line("$tag OK fetch done") }
                rest == "LOGOUT" -> { w.line("* BYE"); w.line("$tag OK bye"); return@FakeServer }
                else -> w.line("$tag BAD unknown")
            }
        }
    }

    @Test fun `imap logs in over STARTTLS, selects and fetches`() {
        val tls = Tls(dir)
        imap(tls).use { s ->
            val r = runLibrary("imap", s.port, mapOf("username" to "alice", "password" to "s3cret", "starttls" to "required", "fetch" to "1"), tls = tls.trust).mustPass()
            s.check()
            assertEquals("3", r.variables["imap.exists"]); assertEquals("1700000000", r.variables["imap.uidvalidity"])
            assertTrue(r.variables["imap.fetched"]!!.contains("Subject: hello there"))
            assertTrue("a5 FETCH 1 (FLAGS BODY.PEEK[HEADER.FIELDS (SUBJECT FROM DATE)])" in s.seen, s.seen.toString())
            assertEquals("true", r.variables["tls.active"])
        }
    }

    @Test fun `imap reports a failed login and a server without STARTTLS`() {
        imap(null).use { s ->
            val r = runLibrary("imap", s.port, mapOf("username" to "alice", "password" to "bad"))
            assertFalse(r.ok); assertTrue(r.error!!.contains("login failed: a3 NO"), r.error)
        }
        imap(null).use { s ->
            val r = runLibrary("imap", s.port, mapOf("username" to "alice", "password" to "s3cret", "starttls" to "required"))
            assertFalse(r.ok); assertTrue(r.error!!.contains("does not offer STARTTLS"), r.error)
        }
    }
}
