package lh.e2e

import lh.net.Checksums
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Negotiation sessions (protocol `session`) from collection files through `lh run`: a library protocol and a custom binary one. */
class SessionE2eTest {
    @TempDir lateinit var tmp: Path
    private val loopback = InetAddress.getByName("127.0.0.1")

    private abstract inner class Server : AutoCloseable {
        val socket = ServerSocket(0, 50, loopback)
        val port: Int get() = socket.localPort
        val errors = CopyOnWriteArrayList<Throwable>()
        private val open = CopyOnWriteArrayList<Socket>()
        private val accept = thread(isDaemon = true, name = "e2e-session-server") {
            while (!socket.isClosed) {
                val c = try { socket.accept() } catch (_: Exception) { break }
                open += c
                thread(isDaemon = true) { try { serve(c) } catch (e: Throwable) { errors += e } finally { runCatching { c.close() } } }
            }
        }
        abstract fun serve(c: Socket)
        override fun close() { socket.close(); open.forEach { runCatching { it.close() } }; accept.join(2000) }
    }

    /** SMTP with STARTTLS and AUTH PLAIN (alice / the secret); refuses AUTH and MAIL before TLS. */
    private inner class Smtp(cert: HeldCertificate, private val password: String) : Server() {
        val log = CopyOnWriteArrayList<String>()
        val mails = CopyOnWriteArrayList<String>()
        private val certs = HandshakeCertificates.Builder().heldCertificate(cert).build()
        override fun serve(c: Socket) {
            var s = c
            fun say(l: String) { s.getOutputStream().apply { write((l + "\r\n").toByteArray()); flush() } }
            fun until(end: String): String {
                val out = ByteArrayOutputStream()
                while (!out.toString(Charsets.ISO_8859_1).endsWith(end)) { val b = s.getInputStream().read(); if (b < 0) throw java.io.EOFException(); out.write(b) }
                return out.toString(Charsets.UTF_8).removeSuffix(end)
            }
            var tls = false; var authed = false
            say("220 e2e ESMTP")
            while (true) {
                val l = until("\r\n")
                log += (if (tls) "tls " else "plain ") + l.substringBefore(' ')
                when {
                    l.startsWith("EHLO") -> { say("250-e2e"); if (!tls) say("250-STARTTLS") else say("250-AUTH PLAIN"); say("250 OK") }
                    l == "STARTTLS" -> {
                        say("220 go")
                        s = (certs.sslSocketFactory().createSocket(c, null, c.port, true) as SSLSocket).apply { useClientMode = false; startHandshake() }
                        tls = true
                    }
                    l.startsWith("AUTH PLAIN ") -> {
                        val ok = tls && String(Base64.getDecoder().decode(l.substringAfter("AUTH PLAIN "))) == "\u0000alice\u0000$password"
                        authed = ok; say(if (ok) "235 welcome" else "535 no")
                    }
                    l.startsWith("MAIL") -> say(if (authed) "250 ok" else "530 auth first")
                    l.startsWith("RCPT") -> say("250 ok")
                    l == "DATA" -> { say("354 go"); mails += until("\r\n.\r\n"); say("250 queued as E2E-${mails.size}") }
                    l == "QUIT" -> { say("221 bye"); return }
                    else -> say("500 what")
                }
            }
        }
    }

    /**
     * Custom binary protocol: frames `LEN(2, big endian) TYPE(1) BODY CRC16-MODBUS(2)`, LEN counts everything after itself.
     * 0x01 LOGIN name -> 0x81 token(4);  0x02 USE token(4) text -> 0x82 "ok:" + text;  bad CRC -> 0xFF.
     */
    private inner class Binary : Server() {
        val seen = CopyOnWriteArrayList<String>()
        override fun serve(c: Socket) {
            val ins = c.getInputStream()
            fun reply(type: Int, body: ByteArray) {
                val content = byteArrayOf(type.toByte()) + body
                val crc = Checksums.crc16Modbus(content)
                val len = content.size + 2
                c.getOutputStream().apply { write(byteArrayOf((len shr 8).toByte(), len.toByte()) + content + byteArrayOf((crc shr 8).toByte(), crc.toByte())); flush() }
            }
            while (true) {
                val h = ins.readNBytes(2); if (h.size < 2) return
                val frame = ins.readNBytes(((h[0].toInt() and 0xFF) shl 8) or (h[1].toInt() and 0xFF))
                val content = frame.copyOfRange(0, frame.size - 2)
                val crc = ((frame[frame.size - 2].toInt() and 0xFF) shl 8) or (frame[frame.size - 1].toInt() and 0xFF)
                if (crc != Checksums.crc16Modbus(content)) { seen += "bad-crc"; reply(0xFF, ByteArray(0)); continue }
                when (content[0].toInt()) {
                    1 -> { seen += "login ${String(content, 1, content.size - 1)}"; reply(0x81, byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0x00, 0x2A)) }
                    2 -> {
                        val token = content.copyOfRange(1, 5).joinToString("") { "%02x".format(it) }; val text = String(content, 5, content.size - 5)
                        seen += "use $token $text"; reply(0x82, "ok:$text".toByteArray())
                    }
                }
            }
        }
    }

    @Test fun smtpLibraryAndCustomBinarySessionsRunFromCollectionFilesAndShareVariables() {
        val secret = "pa55-e2e-SECRET"
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").commonName("e2e-smtp").build()
        Smtp(cert, secret).use { smtp -> Binary().use { bin ->
            val fx = Fixture(tmp.resolve("col")).baseFiles(mapOf("smtpPort" to smtp.port.toString(), "binPort" to bin.port.toString(), "device" to "dev-7"))
            Files.createDirectories(fx.root.resolve("certs")); Files.writeString(fx.root.resolve("certs/smtp.pem"), cert.certificatePem())
            Files.writeString(fx.root.resolve("environments/local.env.yaml"),
                Files.readString(fx.root.resolve("environments/local.env.yaml")) + "  - key: smtpPass\n    value: $secret\n    secret: true\n")
            fx.write("1-mail.req.yaml", """
                format: 1
                name: Mail send
                protocol: session
                session:
                  library: smtp
                  host: 127.0.0.1
                  port: "{{smtpPort}}"
                  tls:
                    caCertPem:
                      - certs/smtp.pem
                  with:
                    starttls: required
                    username: alice
                    password: "{{smtpPass}}"
                    from: lh@example.test
                    to: ops@example.test
                    subject: "Deploy {{stage}}"
                    body: All good.
                  export:
                    - smtp.authenticated
                assertions:
                  - type: status
                    value: "200"
                  - type: bodycontains
                    value: queued as E2E-1
                scripts:
                  tests: |
                    const v = pm.response.json().variables;
                    pm.test("authenticated over TLS", () => { pm.expect(v["smtp.authenticated"]).to.eql("plain"); pm.expect(v["tls.active"]).to.eql("true"); });
                    pm.test("no password in the result", () => pm.expect(JSON.stringify(v)).to.not.include("pa55"));
            """)
            fx.write("2-login.req.yaml", """
                format: 1
                name: Token login
                protocol: session
                session:
                  host: 127.0.0.1
                  port: "{{binPort}}"
                  framing: "length:0,2,be,0"
                  export: [token]
                  states:
                    - name: login
                      steps:
                        - op: send
                          name: LOGIN
                          encoding: template
                          payload: '@{u16(len(${'$'}m))}@[m]@[c]\x01{{device}}@[/c]@{u16(crc16(${'$'}c))}@[/m]'
                        - op: expect
                          name: TOKEN
                          hex: "?? ?? 81"
                          captures:
                            - {var: token, offset: "3", length: "4", as: hex}
                            - {var: content, offset: "2", length: "5"}
                            - {var: crc, offset: "7", length: "2", as: uint}
                        - {op: compute, var: expected, as: text, value: '@{str(crc16(unhex("${'$'}{content}")))}'}
                        - {op: assert, name: reply CRC is valid, when: '${'$'}{crc} == ${'$'}{expected}', required: true}
                assertions:
                  - type: jsonpath
                    path: ${'$'}.variables.token
                    value: cafe002a
            """)
            fx.write("3-use.req.yaml", """
                format: 1
                name: Token use
                protocol: session
                session:
                  host: 127.0.0.1
                  port: "{{binPort}}"
                  framing: "length:0,2,be,0"
                  states:
                    - name: use
                      steps:
                        - op: send
                          encoding: template
                          payload: '@{u16(len(${'$'}m))}@[m]@[c]\x02@{unhex("{{token}}")}mail={{smtp.authenticated}}@[/c]@{u16(crc16(${'$'}c))}@[/m]'
                        - {op: expect, hex: "82", offset: "2", captures: [{var: answer, offset: "3", length: '${'$'}{last.hex|unhex|len}-5', as: text}]}
                        - op: send
                          name: corrupted frame
                          encoding: hex
                          payload: "0004 02 00 0000"
                        - {op: expect, hex: "ff", offset: "2"}
                assertions:
                  - type: jsonpath
                    path: ${'$'}.variables.answer
                    value: "ok:mail=plain"
            """)
            val run = fx.run("--trust", "-e", "local")
            assertEquals(0, run.code, run.cli.all)
            with(run) {
                for (n in listOf("Mail send", "Token login", "Token use")) assertTrue(item(n).passed(), "$n: ${run.cli.all}")
                assertEquals(listOf("reply CRC is valid"), item("Token login").tests().map { it["name"]!!.text() }.filter { it.contains("CRC") })
                assertTrue(item("Mail send")["messagesIn"]!!.text().toInt() >= 9, run.cli.all)
            }
            assertEquals(listOf("plain EHLO", "plain STARTTLS", "tls EHLO", "tls AUTH", "tls MAIL", "tls RCPT", "tls DATA", "tls QUIT"), smtp.log.toList())
            assertTrue(smtp.mails.single().contains("Subject: Deploy e2e\r\n\r\nAll good."), smtp.mails.toString())
            assertEquals(listOf("login dev-7", "use cafe002a mail=plain", "bad-crc"), bin.seen.toList())
            assertTrue(smtp.errors.isEmpty() && bin.errors.isEmpty(), "${smtp.errors} ${bin.errors}")
            val b64 = Base64.getEncoder().encodeToString("\u0000alice\u0000$secret".toByteArray())
            for (text in listOf(run.cli.out, run.cli.err, run.junit, run.json.toString())) {
                assertFalse(secret in text, "secret leaked into output"); assertFalse(b64 in text, "encoded credentials leaked into output")
            }
        } }
    }

    @Test fun aFailedNegotiationFailsTheRunWithTheStateAndStep() {
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").commonName("e2e-smtp").build()
        Smtp(cert, "right").use { smtp ->
            val fx = Fixture(tmp.resolve("col")).baseFiles(mapOf("smtpPort" to smtp.port.toString()))
            fx.write("mail.req.yaml", """
                format: 1
                name: Wrong password
                protocol: session
                session:
                  library: smtp
                  host: 127.0.0.1
                  port: "{{smtpPort}}"
                  tls:
                    verify: false
                  with:
                    username: alice
                    password: wrong
            """)
            val run = fx.run("--trust", "-e", "local")
            assertEquals(1, run.code, run.cli.all)
            with(run) {
                assertFalse(item("Wrong password").passed())
                assertTrue(run.json.toString().contains("session failed: state 'auth-failed', step 'fail#1': authentication failed: 535 no"), run.cli.all)
            }
        }
    }

    @Test fun netCommandsListShowAndScaffoldLibraryProtocols() {
        val list = lh("net", "protocols")
        assertEquals(0, list.code, list.all)
        for (id in listOf("smtp", "postgres", "dns", "iso8583")) assertTrue(Regex("(?m)^$id\\s").containsMatchIn(list.out), list.out)
        val expected = lh.session.ProtocolLibrary.list().size
        assertTrue(list.out.contains("$expected protocols."), "expected '$expected protocols.' in: ${list.out}")
        assertTrue(lh("net", "protocols", "--json").out.trim().let { it.startsWith("[{\"id\":\"smtp\"") && it.contains("\"parameters\":[") })
        val show = lh("net", "show", "postgres")
        assertTrue(show.out.contains("sslmode") && show.out.contains("enum disable|prefer|require") && show.out.contains("{{pg.value}}"), show.out)
        assertEquals(3, lh("net", "show", "nope").code)

        val file = tmp.resolve("col/probe/redis.req.yaml")
        val made = lh("net", "new", "redis", "-o", file.toString(), "--host", "cache.internal", "--name", "Cache probe")
        assertEquals(0, made.code, made.all)
        val text = Files.readString(file)
        assertTrue(text.contains("protocol: session") && text.contains("library: redis") && text.contains("host: cache.internal") && text.contains("name: Cache probe"), text)
        assertEquals(3, lh("net", "new", "redis", "-o", file.toString()).code, "refuses to overwrite")
        assertEquals(0, lh("net", "new", "redis", "-o", file.toString(), "--force", "--inline").code)
        assertTrue(Files.readString(file).contains("op: expect"))
        assertTrue(lh("net", "new", "dns").out.contains("library: dns"))
    }
}
