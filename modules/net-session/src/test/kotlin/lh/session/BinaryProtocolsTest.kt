package lh.session

import lh.net.ByteCodec
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BinaryProtocolsTest {
    @TempDir lateinit var dir: Path

    private fun u16(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())
    private fun u32(v: Int) = ByteBuffer.allocate(4).putInt(v).array()
    private fun cat(vararg b: ByteArray) = ByteArrayOutputStream().also { o -> b.forEach(o::write) }.toByteArray()

    // ---- SOCKS5 ----------------------------------------------------------------------------------------------------

    private fun socks(requireAuth: Boolean, reply: Int = 0, targets: MutableList<String> = CopyOnWriteArrayList()) = FakeServer { w ->
        val hello = w.readN(2); check(hello[0].toInt() == 5)
        val methods = w.readN(hello[1].toInt()).map { it.toInt() }
        if (requireAuth) {
            if (2 !in methods) { w.write(hex("05ff")); return@FakeServer }
            w.write(hex("0502"))
            check(w.readByte() == 1)
            val u = String(w.readN(w.readByte())); val p = String(w.readN(w.readByte()))
            if (u != "u" || p != "p") { w.write(hex("0101")); return@FakeServer }
            w.write(hex("0100"))
        } else w.write(hex("0500"))
        val req = w.readN(4); check(req.contentEquals(hex("05010003"))) { ByteCodec.bytesToHex(req) }
        val host = String(w.readN(w.readByte())); val port = w.readN(2).let { ((it[0].toInt() and 0xFF) shl 8) or (it[1].toInt() and 0xFF) }
        targets += "$host:$port"
        if (reply != 0) { w.write(cat(byteArrayOf(5, reply.toByte(), 0, 1), ByteArray(6))); return@FakeServer }
        w.write(cat(hex("05000001"), byteArrayOf(10, 1, 2, 3), u16(4321)))
        w.say("through:" + String(w.readUntil("\n".toByteArray())) + "\n")
    }
    private val tunnel = lh.model.SessionState("tunnel", steps = listOf(
        lh.model.SessionStep(op = "send", payload = "ping\\n"),
        lh.model.SessionStep(op = "expect", framing = "line", captures = listOf(lh.model.SessionCapture(`var` = "echo", `as` = "text"))),
    ))

    @Test fun `socks5 negotiates without and with authentication and tunnels data`() {
        val targets = CopyOnWriteArrayList<String>()
        socks(false, targets = targets).use { s ->
            val r = runLibrary("socks5", s.port, mapOf("targetHost" to "example.test", "targetPort" to "8443")) { it.copy(states = listOf(tunnel)) }.mustPass()
            s.check()
            assertEquals("through:ping", r.variables["echo"]); assertEquals("10.1.2.3", r.variables["socks.boundAddress"]); assertEquals("4321", r.variables["socks.boundPort"])
            assertEquals(listOf("example.test:8443"), targets)
        }
        socks(true).use { s ->
            val r = runLibrary("socks5", s.port, mapOf("targetHost" to "h", "targetPort" to "1", "username" to "u", "password" to "p")) { it.copy(states = listOf(tunnel)) }.mustPass()
            s.check(); assertEquals("2", r.variables["socks.method"])
        }
    }

    @Test fun `socks5 reports refused methods, bad credentials and a refused connect`() {
        socks(true).use { s ->
            val r = runLibrary("socks5", s.port, mapOf("targetHost" to "h", "targetPort" to "1"))
            assertFalse(r.ok); assertTrue(r.error!!.contains("none of the offered authentication methods"), r.error)
        }
        socks(true).use { s ->
            val r = runLibrary("socks5", s.port, mapOf("targetHost" to "h", "targetPort" to "1", "username" to "u", "password" to "bad"))
            assertFalse(r.ok); assertTrue(r.error!!.contains("SOCKS5 authentication failed"), r.error)
        }
        socks(false, reply = 5).use { s ->
            val r = runLibrary("socks5", s.port, mapOf("targetHost" to "h", "targetPort" to "1"))
            assertFalse(r.ok); assertTrue(r.error!!.contains("refused: reply code 5"), r.error)
        }
        val missing = runLibrary("socks5", 9)
        assertFalse(missing.ok); assertTrue(missing.error!!.contains("parameter 'targetHost' is required"), missing.error)
    }

    // ---- PROXY protocol --------------------------------------------------------------------------------------------

    @Test fun `proxy protocol v1 and v2 headers are understood by a parsing server`() {
        val server = { w: Wire ->
            val first = w.readN(5)
            val src = if (String(first) == "PROXY") {
                val parts = (String(first) + String(w.readUntil("\r\n".toByteArray()))).split(' ')
                check(parts[1] == "TCP4"); "v1 ${parts[2]}:${parts[4]} -> ${parts[3]}:${parts[5]}"
            } else {
                val sig = cat(first, w.readN(7)); check(sig.contentEquals(hex("0d0a0d0a000d0a515549540a")))
                val vc = w.readByte(); val fam = w.readByte(); val len = w.readN(2).let { (it[0].toInt() shl 8) or it[1].toInt() }
                check(vc == 0x21 && fam == 0x11 && len == 12)
                val a = w.readN(12).map { it.toInt() and 0xFF }
                "v2 ${a.subList(0, 4).joinToString(".")}:${(a[8] shl 8) or a[9]} -> ${a.subList(4, 8).joinToString(".")}:${(a[10] shl 8) or a[11]}"
            }
            w.say("$src | " + String(w.readUntil("\n".toByteArray())))
        }
        val with = mapOf("sourceAddress" to "203.0.113.7", "destinationAddress" to "198.51.100.9", "sourcePort" to "40000", "destinationPort" to "443", "payload" to "hello\\n")
        FakeServer(handler = server).use { s ->
            assertEquals("v1 203.0.113.7:40000 -> 198.51.100.9:443 | hello", runLibrary("proxy-protocol", s.port, with).mustPass().variables["proxy.reply"]); s.check()
        }
        FakeServer(handler = server).use { s ->
            assertEquals("v2 203.0.113.7:40000 -> 198.51.100.9:443 | hello", runLibrary("proxy-protocol", s.port, with + ("version" to "2")).mustPass().variables["proxy.reply"]); s.check()
        }
    }

    // ---- DNS -------------------------------------------------------------------------------------------------------

    /** Answers the question in [q] with compressed-name records for A, AAAA or TXT. */
    private fun dnsAnswer(q: ByteArray, rcode: Int = 0): ByteArray {
        var i = 12; while (q[i].toInt() != 0) i += 1 + q[i]; i++
        val qtype = ((q[i].toInt() and 0xFF) shl 8) or (q[i + 1].toInt() and 0xFF)
        val question = q.copyOfRange(12, i + 4)
        val rdata: List<ByteArray> = when (qtype) {
            1 -> listOf(byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34), byteArrayOf(10, 0, 0, 1))
            28 -> listOf(hex("20010db8000000000000000000000001"))
            16 -> listOf(cat(byteArrayOf(11), "v=spf1 -all".toByteArray(), byteArrayOf(2), "ok".toByteArray()))
            else -> emptyList()
        }
        val answers = if (rcode != 0) emptyList() else rdata
        val out = ByteArrayOutputStream()
        out.write(q, 0, 2); out.write(hex("818${rcode}")); out.write(u16(1)); out.write(u16(answers.size)); out.write(u16(0)); out.write(u16(0))
        out.write(question)
        for (rd in answers) { out.write(hex("c00c")); out.write(u16(qtype)); out.write(u16(1)); out.write(u32(300)); out.write(u16(rd.size)); out.write(rd) }
        return out.toByteArray()
    }

    @Test fun `dns over udp resolves A, AAAA and TXT and retransmits a lost query`() {
        FakeUdp { q, n -> if (n == 1) null else dnsAnswer(q) }.use { s ->   // first datagram is "lost"
            val r = runLibrary("dns", s.port, mapOf("name" to "example.com")) { it.copy(states = it.states) }.mustPass()
            assertEquals("93.184.216.34", r.variables["dns.answer"]); assertEquals("NOERROR", r.variables["dns.rcode"]); assertEquals("2", r.variables["dns.answers"])
            assertTrue(r.variables["dns.response"]!!.contains("example.com. 300 A 10.0.0.1"), r.variables["dns.response"])
            assertEquals(2, s.received.size); assertContentEquals(s.received[0], s.received[1])
            val q = s.received[0]
            assertContentEquals(cat(hex("010000010000000000000765"), "xample".toByteArray(), byteArrayOf(3), "com".toByteArray(), hex("0000010001")), q.copyOfRange(2, q.size))
        }
        FakeUdp { q, _ -> dnsAnswer(q) }.use { s ->
            assertEquals("2001:db8:0:0:0:0:0:1", runLibrary("dns", s.port, mapOf("name" to "example.com", "type" to "AAAA")).mustPass().variables["dns.answer"])
            assertEquals("\"v=spf1 -all\" \"ok\"", runLibrary("dns", s.port, mapOf("name" to "example.com.", "type" to "TXT")).mustPass().variables["dns.answer"])
        }
    }

    @Test fun `dns reports NXDOMAIN as a failed assertion and silence as a timeout`() {
        FakeUdp { q, _ -> dnsAnswer(q, rcode = 3) }.use { s ->
            val rec = Recorder()
            val r = runLibrary("dns", s.port, mapOf("name" to "nope.example"), listener = rec).mustPass()
            assertEquals("NXDOMAIN", r.variables["dns.rcode"]); assertFalse(r.variables.containsKey("dns.answer"))
            assertEquals(listOf(Triple("DNS rcode is NOERROR", false, "expected \${dns.rcode} == NOERROR, got NXDOMAIN == NOERROR")), rec.tests.toList())
        }
        FakeUdp { _, _ -> null }.use { s ->
            val r = runLibrary("dns", s.port, mapOf("name" to "example.com")) { spec ->
                spec.copy(states = listOf(ProtocolLibrary.get("dns")!!.session.states[0].let { st -> st.copy(steps = st.steps.map { if (it.op == "expect") it.copy(timeoutMs = 150) else it }) }))
            }
            assertFalse(r.ok); assertTrue(r.error!!.contains("no reply within 150 ms after 2 retransmit(s)"), r.error)
            assertEquals(3, s.received.size)
        }
    }

    @Test fun `dns over tcp uses the two byte length prefix`() {
        FakeServer { w ->
            val n = w.readN(2).let { ((it[0].toInt() and 0xFF) shl 8) or (it[1].toInt() and 0xFF) }
            val a = dnsAnswer(w.readN(n)); w.write(cat(u16(a.size), a))
        }.use { s ->
            val r = runLibrary("dns", s.port, mapOf("name" to "example.com"), transport = "tcp").mustPass()
            s.check(); assertEquals("93.184.216.34", r.variables["dns.answer"])
        }
    }

    // ---- NTP, syslog -----------------------------------------------------------------------------------------------

    @Test fun `ntp reads stratum and the server clock`() {
        FakeUdp { q, _ ->
            check(q.size == 48 && q[0].toInt() == 0x23)
            ByteArray(48).also { it[0] = 0x24; it[1] = 2; "GPS".toByteArray().copyInto(it, 12); u32((1_700_000_000L + 2_208_988_800L).toInt()).copyInto(it, 40) }
        }.use { s ->
            val rec = Recorder()
            val r = runLibrary("ntp", s.port, listener = rec).mustPass()
            assertEquals("1700000000", r.variables["ntp.unixTime"]); assertEquals("2", r.variables["ntp.stratum"]); assertEquals("47505300", r.variables["ntp.referenceId"])
            assertEquals(listOf(true), rec.tests.map { it.second })
            val sentSeconds = ByteBuffer.wrap(s.received[0], 40, 4).int.toLong().and(0xFFFFFFFFL) - 2_208_988_800L
            assertTrue(kotlin.math.abs(sentSeconds - System.currentTimeMillis() / 1000) < 120, "transmit timestamp is now")
        }
    }

    @Test fun `syslog sends rfc5424 and bsd messages over udp and tcp`() {
        FakeUdp { _, _ -> null }.use { s ->
            val r = runLibrary("syslog", s.port, mapOf("facility" to "4", "severity" to "2", "message" to "disk full é", "app" to "backup")).mustPass()
            assertTrue(s.got.await(5, TimeUnit.SECONDS))
            val line = String(s.received[0])
            assertTrue(Regex("<34>1 \\d{4}-\\d\\d-\\d\\dT[\\d:.]+Z lighthouse backup - - - disk full é").matches(line), line)
            assertEquals(line, r.variables["syslog.sent"]); assertEquals("34", r.variables["syslog.pri"])
        }
        FakeUdp { _, _ -> null }.use { s ->
            runLibrary("syslog", s.port, mapOf("format" to "3164", "message" to "hi")).mustPass()
            assertTrue(s.got.await(5, TimeUnit.SECONDS)); assertEquals("<14>lighthouse lh: hi", String(s.received[0]))
        }
        val got = CopyOnWriteArrayList<String>()
        FakeServer { w -> val n = String(w.readUntil(" ".toByteArray())).toInt(); got += String(w.readN(n)) }.use { s ->
            runLibrary("syslog", s.port, mapOf("format" to "3164", "message" to "octet counted"), transport = "tcp").mustPass(); s.check()
        }
        FakeServer { w -> got += String(w.readUntil("\n".toByteArray())) }.use { s ->
            runLibrary("syslog", s.port, mapOf("format" to "3164", "message" to "lf framed", "tcpFraming" to "lf"), transport = "tcp").mustPass(); s.check()
        }
        assertEquals(listOf("<14>lighthouse lh: octet counted", "<14>lighthouse lh: lf framed"), got.toList())
    }

    // ---- Telnet ----------------------------------------------------------------------------------------------------

    @Test fun `telnet refuses every option and captures the banner`() {
        val replies = CopyOnWriteArrayList<String>()
        FakeServer { w ->
            // DO TERMINAL-TYPE, WILL ECHO, WILL SUPPRESS-GA, a subnegotiation, NOP, DONT LINEMODE
            w.write(hex("fffd18 fffb01 fffb03 fffa1801fff0 fff1 fffe22"))
            repeat(3) { replies += ByteCodec.bytesToHex(w.readN(3)) }
            w.say("Ubuntu 24.04 LTS\r\nlogin: ")
            w.readByte()
        }.use { s ->
            val r = runLibrary("telnet", s.port).mustPass()
            assertEquals(listOf("fffc18", "fffe01", "fffe03"), replies.toList())
            assertEquals("Ubuntu 24.04 LTS\r\nlogin: ", r.variables["telnet.banner"]); assertEquals("3", r.variables["telnet.options"])
        }
    }

    // ---- MQTT ------------------------------------------------------------------------------------------------------

    private fun mqtt(connects: MutableList<ByteArray>, check: (String?, String?) -> Int) = FakeServer { w ->
        check(w.readByte() == 0x10)
        val body = w.readN(w.readByte()); connects += body
        var i = 10
        fun str(): String { val n = ((body[i].toInt() and 0xFF) shl 8) or (body[i + 1].toInt() and 0xFF); return String(body, i + 2, n).also { i += 2 + n } }
        val flags = body[7].toInt() and 0xFF
        str()
        val user = if (flags and 0x80 != 0) str() else null; val pass = if (flags and 0x40 != 0) str() else null
        val rc = check(user, pass)
        w.write(byteArrayOf(0x20, 2, 0, rc.toByte()))
        if (rc != 0) return@FakeServer
        check(w.readN(2).contentEquals(hex("c000"))); w.write(hex("d000"))
        check(w.readN(2).contentEquals(hex("e000")))
    }

    @Test fun `mqtt connects with and without credentials and reports a refusal`() {
        val connects = CopyOnWriteArrayList<ByteArray>()
        mqtt(connects) { _, _ -> 0 }.use { s ->
            val r = runLibrary("mqtt", s.port, mapOf("clientId" to "probe-1", "keepAlive" to "45")).mustPass(); s.check()
            assertEquals("0", r.variables["mqtt.returnCode"])
            assertContentEquals(cat(hex("00044d5154540402002d0007"), "probe-1".toByteArray()), connects.single())
        }
        mqtt(connects) { u, p -> if (u == "u" && p == "p") 0 else 4 }.use { s -> runLibrary("mqtt", s.port, mapOf("username" to "u", "password" to "p")).mustPass(); s.check() }
        mqtt(connects) { u, p -> if (u == "u" && p == null) 0 else 4 }.use { s -> runLibrary("mqtt", s.port, mapOf("username" to "u")).mustPass(); s.check() }
        mqtt(connects) { _, _ -> 5 }.use { s ->
            val r = runLibrary("mqtt", s.port)
            assertFalse(r.ok); assertTrue(r.error!!.contains("CONNACK return code 5"), r.error)
        }
    }

    // ---- PostgreSQL ------------------------------------------------------------------------------------------------

    private fun hmac(key: ByteArray, data: ByteArray) = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)
    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)
    private fun md5hex(b: ByteArray) = ByteCodec.bytesToHex(MessageDigest.getInstance("MD5").digest(b))
    private fun msg(type: Char, body: ByteArray) = cat(byteArrayOf(type.code.toByte()), u32(body.size + 4), body)
    private fun cstr(s: String) = s.toByteArray() + 0

    /** PostgreSQL backend: [auth] = trust | cleartext | md5 | scram; user alice / password s3cret. */
    private fun postgres(auth: String, tls: Tls? = null, badSignature: Boolean = false) = FakeServer(tls) { w ->
        fun read(): Pair<Char, ByteArray> { val t = w.readByte().toChar(); val n = ByteBuffer.wrap(w.readN(4)).int; return t to w.readN(n - 4) }
        fun error(code: String, text: String) = w.write(msg('E', cat(cstr("SFATAL"), cstr("VFATAL"), cstr("C$code"), cstr("M$text"), byteArrayOf(0))))
        var len = ByteBuffer.wrap(w.readN(4)).int
        var first = w.readN(len - 4)
        if (first.contentEquals(hex("04d2162f"))) {
            w.seen += "SSLRequest"
            if (tls != null) { w.say("S"); w.startTls() } else w.say("N")
            len = ByteBuffer.wrap(w.readN(4)).int; first = w.readN(len - 4)
        }
        check(first.copyOfRange(0, 4).contentEquals(hex("00030000")))
        val kv = String(first, 4, first.size - 4).split('\u0000').filter { it.isNotEmpty() }.chunked(2).associate { it[0] to it[1] }
        w.seen += "startup $kv tls=${w.tls}"
        val password = "s3cret"
        when (auth) {
            "cleartext" -> { w.write(msg('R', u32(3))); val (t, b) = read(); if (t != 'p' || !b.contentEquals(cstr(password))) { error("28P01", "password authentication failed for user \"${kv["user"]}\""); return@FakeServer } }
            "md5" -> {
                val salt = hex("01020304"); w.write(msg('R', cat(u32(5), salt)))
                val expected = "md5" + md5hex(md5hex((password + kv["user"]).toByteArray()).toByteArray() + salt)
                val (_, b) = read(); if (!b.contentEquals(cstr(expected))) { error("28P01", "password authentication failed"); return@FakeServer }
            }
            "scram" -> {
                w.write(msg('R', cat(u32(10), cstr("SCRAM-SHA-256"), byteArrayOf(0))))
                val (_, init) = read()
                val mechEnd = init.indexOf(0); check(String(init, 0, mechEnd) == "SCRAM-SHA-256")
                val clientFirst = String(init, mechEnd + 5, init.size - mechEnd - 5); check(clientFirst.startsWith("n,,"))
                val bare = clientFirst.removePrefix("n,,"); val cnonce = bare.substringAfter("r=")
                val salt = "saltsaltsalt1234".toByteArray(); val iterations = 4096; val snonce = cnonce + "SERVERNONCE"
                val serverFirst = "r=$snonce,s=${Base64.getEncoder().encodeToString(salt)},i=$iterations"
                w.write(msg('R', cat(u32(11), serverFirst.toByteArray())))
                val (_, fin) = read(); val clientFinal = String(fin)
                val withoutProof = clientFinal.substringBeforeLast(",p="); val proof = Base64.getDecoder().decode(clientFinal.substringAfterLast(",p="))
                val salted = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(PBEKeySpec(password.toCharArray(), salt, iterations, 256)).encoded
                val clientKey = hmac(salted, "Client Key".toByteArray()); val storedKey = sha256(clientKey)
                val authMessage = "$bare,$serverFirst,$withoutProof".toByteArray()
                val sig = hmac(storedKey, authMessage)
                val recovered = ByteArray(32) { (proof[it].toInt() xor sig[it].toInt()).toByte() }
                if (!sha256(recovered).contentEquals(storedKey) || withoutProof != "c=biws,r=$snonce") { error("28P01", "password authentication failed (SCRAM)"); return@FakeServer }
                val serverSig = if (badSignature) ByteArray(32) else hmac(hmac(salted, "Server Key".toByteArray()), authMessage)
                w.write(msg('R', cat(u32(12), "v=${Base64.getEncoder().encodeToString(serverSig)}".toByteArray())))
            }
        }
        w.write(msg('R', u32(0)))
        w.write(msg('S', cat(cstr("server_version"), cstr("16.3")))); w.write(msg('S', cat(cstr("client_encoding"), cstr("UTF8"))))
        w.write(msg('K', cat(u32(4242), u32(99)))); w.write(msg('Z', "I".toByteArray()))
        while (true) {
            val (t, b) = read()
            when (t) {
                'Q' -> {
                    val sql = String(b, 0, b.size - 1); w.seen += "query $sql"
                    if (sql.startsWith("BAD")) error("42601", "syntax error at or near \"BAD\"") else {
                        w.write(msg('T', cat(u16(1), cstr("?column?"), u32(0), u16(0), u32(23), u16(4), u32(-1), u16(0))))
                        val v = "forty-two".toByteArray()
                        w.write(msg('D', cat(u16(1), u32(v.size), v))); w.write(msg('C', cstr("SELECT 1")))
                    }
                    w.write(msg('Z', "I".toByteArray()))
                }
                'X' -> { w.seen += "terminate"; return@FakeServer }
            }
        }
    }
    private val pg = mapOf("user" to "alice", "password" to "s3cret", "database" to "shop")

    @Test fun `postgres authenticates with trust, cleartext, md5 and scram and runs a query`() {
        for (auth in listOf("trust", "cleartext", "md5", "scram")) postgres(auth).use { s ->
            val rec = Recorder()
            val r = runLibrary("postgres", s.port, pg, listener = rec).mustPass()
            s.check()
            assertEquals("forty-two", r.variables["pg.value"], auth); assertEquals("16.3", r.variables["pg.serverVersion"], auth)
            assertEquals(listOf("startup {user=alice, database=shop} tls=false", "query SELECT 1", "terminate"), s.seen, auth)
            if (auth == "scram") { assertEquals("scram-sha-256", r.variables["pg.auth"]); assertEquals(listOf(true, true), rec.tests.map { it.second }) }
            assertFalse(r.transcript.render().contains("s3cret"), "$auth: the password is not in the transcript")
        }
    }

    @Test fun `postgres rejects wrong passwords, forged server signatures and sql errors`() {
        for (auth in listOf("cleartext", "md5", "scram")) postgres(auth).use { s ->
            val r = runLibrary("postgres", s.port, pg + ("password" to "wrong"))
            assertFalse(r.ok, auth); assertTrue(r.error!!.contains("server error 28P01: password authentication failed"), "$auth: ${r.error}")
        }
        postgres("scram", badSignature = true).use { s ->
            val r = runLibrary("postgres", s.port, pg)
            assertFalse(r.ok); assertTrue(r.error!!.contains("assertion failed"), r.error)
            assertFalse(s.seen.any { it.startsWith("query") }, "no query is sent to a server that failed mutual authentication")
        }
        postgres("trust").use { s ->
            val r = runLibrary("postgres", s.port, pg + ("query" to "BAD SQL"))
            assertFalse(r.ok); assertTrue(r.error!!.contains("server error 42601: syntax error"), r.error)
        }
    }

    @Test fun `postgres upgrades with SSLRequest and honours sslmode`() {
        val tls = Tls(dir)
        postgres("scram", tls).use { s ->
            val r = runLibrary("postgres", s.port, pg + ("sslmode" to "require"), tls = tls.trust).mustPass(); s.check()
            assertEquals("true", r.variables["tls.active"]); assertEquals("SSLRequest", s.seen[0]); assertTrue(s.seen[1].endsWith("tls=true"))
        }
        postgres("trust").use { s ->
            runLibrary("postgres", s.port, pg + ("sslmode" to "prefer")).mustPass(); s.check()
            assertTrue(s.seen[1].endsWith("tls=false"))
        }
        postgres("trust").use { s ->
            val r = runLibrary("postgres", s.port, pg + ("sslmode" to "require"))
            assertFalse(r.ok); assertTrue(r.error!!.contains("does not accept TLS"), r.error)
        }
    }

    // ---- MySQL, LDAP, Modbus, ISO 8583 -----------------------------------------------------------------------------

    @Test fun `mysql greeting is parsed and an error packet is reported`() {
        val payload = cat(byteArrayOf(10), cstr("8.0.36-fake"), byteArrayOf(0x2a, 0, 0, 0), "abcdefgh".toByteArray(), byteArrayOf(0),
            byteArrayOf(0xff.toByte(), 0xf7.toByte()), byteArrayOf(45), byteArrayOf(2, 0), byteArrayOf(0xff.toByte(), 0xdf.toByte()), byteArrayOf(21), ByteArray(10),
            cstr("ijklmnopqrst"), cstr("caching_sha2_password"))
        FakeServer { w -> w.write(cat(byteArrayOf(payload.size.toByte(), 0, 0, 0), payload)); w.readByte() }.use { s ->
            val rec = Recorder()
            val r = runLibrary("mysql", s.port, listener = rec).mustPass()
            assertEquals("8.0.36-fake", r.variables["mysql.serverVersion"]); assertEquals("42", r.variables["mysql.connectionId"])
            assertEquals("45", r.variables["mysql.charset"]); assertEquals("2", r.variables["mysql.status"])
            assertEquals("caching_sha2_password", r.variables["mysql.authPlugin"])
            assertEquals((0xdfffL shl 16 or 0xf7ffL).toString(), r.variables["mysql.capabilities"])
            assertEquals(listOf(true), rec.tests.map { it.second })
        }
        val err = cat(byteArrayOf(0xff.toByte(), 0x10, 0x04), "Too many connections".toByteArray())
        FakeServer { w -> w.write(cat(byteArrayOf(err.size.toByte(), 0, 0, 0), err)) }.use { s ->
            val r = runLibrary("mysql", s.port)
            assertFalse(r.ok); assertTrue(r.error!!.contains("refused the connection: Too many connections"), r.error)
        }
    }

    private fun ber(tag: Int, content: ByteArray): ByteArray = cat(byteArrayOf(tag.toByte()), if (content.size < 128) byteArrayOf(content.size.toByte()) else byteArrayOf(0x81.toByte(), content.size.toByte()), content)
    /** Minimal LDAP server: parses BER, checks dn/password, optional StartTLS. */
    private fun ldap(tls: Tls? = null, diag: String = "") = FakeServer(tls) { w ->
        fun readMsg(): ByteArray { check(w.readByte() == 0x30); var n = w.readByte(); if (n >= 0x80) { n = w.readN(n and 0x7f).fold(0) { a, b -> (a shl 8) or (b.toInt() and 0xFF) } }; return w.readN(n) }
        fun tlv(b: ByteArray, at: Int): Triple<Int, ByteArray, Int> {
            var n = b[at + 1].toInt() and 0xFF; var h = 2
            if (n >= 0x80) { val k = n and 0x7f; n = 0; repeat(k) { n = (n shl 8) or (b[at + 2 + it].toInt() and 0xFF) }; h = 2 + k }
            return Triple(b[at].toInt() and 0xFF, b.copyOfRange(at + h, at + h + n), at + h + n)
        }
        while (true) {
            val m = try { readMsg() } catch (e: Exception) { return@FakeServer }
            val (_, id, next) = tlv(m, 0); val (op, body, _) = tlv(m, next)
            when (op) {
                0x77 -> { w.seen += "starttls ${String(tlv(body, 0).second)}"; w.write(ber(0x30, cat(ber(2, id), ber(0x78, cat(ber(0x0a, byteArrayOf(0)), ber(4, ByteArray(0)), ber(4, ByteArray(0))))))); w.startTls() }
                0x60 -> {
                    val (_, ver, a) = tlv(body, 0); val (_, dn, b) = tlv(body, a); val (ptag, pw, _) = tlv(body, b)
                    check(ver[0].toInt() == 3 && ptag == 0x80)
                    w.seen += "bind ${String(dn)} tls=${w.tls}"
                    val rc = if ((dn.isEmpty() && pw.isEmpty()) || (String(dn) == "cn=admin,dc=example,dc=org" && String(pw) == "s3cret")) 0 else 49
                    w.write(ber(0x30, cat(ber(2, id), ber(0x61, cat(ber(0x0a, byteArrayOf(rc.toByte())), ber(4, ByteArray(0)), ber(4, diag.toByteArray()))))))
                }
                0x42 -> { w.seen += "unbind"; return@FakeServer }
            }
        }
    }

    @Test fun `ldap simple bind succeeds, fails with 49 and binds anonymously`() {
        ldap(diag = "x".repeat(200)).use { s ->   // a long diagnostic forces long-form BER lengths
            val r = runLibrary("ldap", s.port, mapOf("dn" to "cn=admin,dc=example,dc=org", "password" to "s3cret")).mustPass(); s.check()
            assertEquals("0", r.variables["ldap.resultCode"]); assertEquals(listOf("bind cn=admin,dc=example,dc=org tls=false", "unbind"), s.seen)
        }
        ldap().use { s ->
            val r = runLibrary("ldap", s.port, mapOf("dn" to "cn=admin,dc=example,dc=org", "password" to "bad"))
            assertFalse(r.ok); assertTrue(r.error!!.contains("LDAP result code 49"), r.error); s.check(); assertEquals("unbind", s.seen.last())
        }
        ldap().use { s -> runLibrary("ldap", s.port).mustPass(); s.check(); assertEquals("bind  tls=false", s.seen[0]) }
    }

    @Test fun `ldap binds after StartTLS`() {
        val tls = Tls(dir)
        ldap(tls).use { s ->
            runLibrary("ldap", s.port, mapOf("dn" to "cn=admin,dc=example,dc=org", "password" to "s3cret", "starttls" to "true"), tls = tls.trust).mustPass(); s.check()
            assertEquals(listOf("starttls 1.3.6.1.4.1.1466.20037", "bind cn=admin,dc=example,dc=org tls=true", "unbind"), s.seen)
        }
    }

    @Test fun `modbus reads holding registers and reports an exception`() {
        val server = { w: Wire ->
            val h = w.readN(7); val pdu = w.readN(((h[4].toInt() and 0xFF) shl 8 or (h[5].toInt() and 0xFF)) - 1)
            w.seen += ByteCodec.bytesToHex(cat(h, pdu))
            val addr = ((pdu[1].toInt() and 0xFF) shl 8) or (pdu[2].toInt() and 0xFF); val count = pdu[4].toInt()
            val body = if (addr >= 100) byteArrayOf(0x83.toByte(), 2) else cat(byteArrayOf(3, (count * 2).toByte()), *Array(count) { u16(1000 + addr + it) })
            w.write(cat(h.copyOfRange(0, 4), u16(body.size + 1), byteArrayOf(h[6]), body))
        }
        FakeServer(handler = server).use { s ->
            val rec = Recorder()
            val r = runLibrary("modbus", s.port, mapOf("unit" to "17", "address" to "5", "count" to "3"), listener = rec).mustPass(); s.check()
            assertEquals("03ed03ee03ef", r.variables["modbus.registers"]); assertEquals("1005", r.variables["modbus.first"])
            assertEquals("000100000006110300050003", s.seen.single()); assertEquals(listOf(true), rec.tests.map { it.second })
        }
        FakeServer(handler = server).use { s ->
            val r = runLibrary("modbus", s.port, mapOf("address" to "100"))
            assertFalse(r.ok); assertTrue(r.error!!.contains("Modbus exception 2"), r.error)
        }
    }

    @Test fun `iso8583 echo round trips and a declined response fails the assertion`() {
        fun server(code: String) = FakeServer { w ->
            val n = w.readN(2).let { ((it[0].toInt() and 0xFF) shl 8) or (it[1].toInt() and 0xFF) }
            val m = w.readN(n); w.seen += String(m, 0, 4) + "|" + ByteCodec.bytesToHex(m.copyOfRange(4, 12)) + "|" + String(m, 12, n - 12)
            val reply = cat("0810".toByteArray(), hex("0220000002000000"), m.copyOfRange(12, 28), code.toByteArray())
            w.write(cat(u16(reply.size), reply))
        }
        server("00").use { s ->
            val rec = Recorder()
            val r = runLibrary("iso8583", s.port, mapOf("stan" to "123456", "datetime" to "1231235959"), listener = rec).mustPass(); s.check()
            assertEquals("0800|0220000000000000|1231235959123456", s.seen.single())
            assertEquals("00", r.variables["iso.responseCode"]); assertEquals(listOf(true, true, true), rec.tests.map { it.second })
        }
        server("05").use { s ->
            val rec = Recorder()
            val r = runLibrary("iso8583", s.port, listener = rec).mustPass()
            assertEquals("05", r.exported["iso.responseCode"]); assertEquals(listOf(true, true, false), rec.tests.map { it.second })
        }
    }
}
