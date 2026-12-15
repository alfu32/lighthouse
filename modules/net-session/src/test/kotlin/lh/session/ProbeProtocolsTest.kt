package lh.session

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** SSH, AMQP, RTSP, SIP, WHOIS, MongoDB, NATS, Kafka, MySQL login and MQTT 3.1.1/5 against in-process fakes. */
class ProbeProtocolsTest {
    private fun u16(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())
    private fun u32(v: Int) = ByteBuffer.allocate(4).putInt(v).array()
    private fun u32le(v: Int) = ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(v).array()
    private fun cat(vararg b: ByteArray) = ByteArrayOutputStream().also { o -> b.forEach(o::write) }.toByteArray()
    private fun cstr(s: String) = s.toByteArray() + 0
    private fun sha1(vararg b: ByteArray) = MessageDigest.getInstance("SHA-1").digest(cat(*b))

    // ---- SSH -------------------------------------------------------------------------------------------------------

    private fun nameList(s: String) = cat(u32(s.length), s.toByteArray())

    private fun kexinit(lists: List<String>): ByteArray {
        val payload = cat(byteArrayOf(20), ByteArray(16) { it.toByte() }, *lists.map { nameList(it) }.toTypedArray(), byteArrayOf(0), u32(0))
        val padding = if ((payload.size + 5) % 8 == 0) 8 else 8 - (payload.size + 5) % 8
        return cat(u32(payload.size + 1 + padding), byteArrayOf(padding.toByte()), payload, ByteArray(padding))
    }

    @Test fun `ssh reports server software and the kexinit lists`() {
        val lists = listOf("curve25519-sha256,diffie-hellman-group14-sha256", "ssh-ed25519,rsa-sha2-512", "chacha20-poly1305@openssh.com,aes256-gcm@openssh.com", "aes128-ctr",
            "hmac-sha2-256", "hmac-sha2-512,umac-64@openssh.com", "none,zlib@openssh.com", "none", "", "")
        val got = CopyOnWriteArrayList<String>()
        FakeServer { w ->
            w.write(cat("Welcome notice\r\nSSH-2.0-OpenSSH_9.6p1 Ubuntu-3\r\n".toByteArray(), kexinit(lists)))   // banner and KEXINIT in one segment
            got += w.readLine()
            val disc = w.readN(24); assertEquals(1, disc[5].toInt())
        }.use { s ->
            val r = runLibrary("ssh", s.port).mustPass(); s.check()
            assertEquals(listOf("SSH-2.0-LighthouseProbe"), got.toList())
            assertEquals("2.0", r.variables["ssh.protocol"]); assertEquals("OpenSSH_9.6p1", r.variables["ssh.software"]); assertEquals("Ubuntu-3", r.variables["ssh.comment"])
            assertEquals(lists[0], r.variables["ssh.kex"]); assertEquals(lists[1], r.variables["ssh.hostKeys"]); assertEquals(lists[2], r.variables["ssh.ciphers"])
            assertEquals(lists[3], r.variables["ssh.ciphersServerToClient"]); assertEquals(lists[4], r.variables["ssh.macs"]); assertEquals(lists[5], r.variables["ssh.macsServerToClient"])
            assertEquals(lists[6], r.variables["ssh.compression"])
        }
    }

    @Test fun `ssh rejects an SSH-1 server and a refusal in place of KEXINIT`() {
        FakeServer { w -> w.line("SSH-1.5-old"); w.readLine() }.use { s ->
            val r = runLibrary("ssh", s.port); assertFalse(r.ok)
        }
        val disconnect = cat(byteArrayOf(1), u32(2), u32(11), "Too many connections".toByteArray(), u32(0))
        val pad = 8 - (disconnect.size + 5) % 8
        FakeServer { w -> w.write(cat("SSH-2.0-dropbear_2022.83\r\n".toByteArray(), u32(disconnect.size + 1 + pad), byteArrayOf(pad.toByte()), disconnect, ByteArray(pad))) }.use { s ->
            val r = runLibrary("ssh", s.port); assertFalse(r.ok); assertTrue(r.error!!.contains("instead of KEXINIT"), r.error)
        }
    }

    // ---- AMQP ------------------------------------------------------------------------------------------------------

    private fun amqpFrame(payload: ByteArray) = cat(byteArrayOf(1, 0, 0), u32(payload.size), payload, byteArrayOf(0xce.toByte()))
    private fun field(name: String, v: String) = cat(byteArrayOf(name.length.toByte()), name.toByteArray(), byteArrayOf('S'.code.toByte()), u32(v.length), v.toByteArray())

    private fun amqp(vhosts: MutableList<String>, user: String = "guest", pass: String = "guest") = FakeServer { w ->
        assertContentEquals(hex("414d515000000901"), w.readN(8))
        val props = cat(field("product", "RabbitMQ"), field("version", "3.13.1"), field("platform", "Erlang/OTP"))
        val start = cat(byteArrayOf(0, 10, 0, 10, 0, 9), u32(props.size), props, u32(14), "PLAIN AMQPLAIN".toByteArray(), u32(5), "en_US".toByteArray())
        w.write(amqpFrame(start))
        fun frame(): ByteArray { val h = w.readN(7); val b = w.readN(ByteBuffer.wrap(h, 3, 4).int + 1); return h + b }
        val startOk = frame()
        val txt = String(startOk, Charsets.ISO_8859_1)
        if (!txt.contains("\u0000$user\u0000$pass")) { w.close(); return@FakeServer }
        w.write(amqpFrame(cat(byteArrayOf(0, 10, 0, 30), u16(2047), u32(131072), u16(60))))
        val tuneOk = frame(); check(tuneOk[10].toInt() == 31) // method 31
        val open = frame(); check(open[10].toInt() == 40)
        vhosts += String(open, 12, open[11].toInt())
        w.write(amqpFrame(cat(byteArrayOf(0, 10, 0, 41, 0))))
        val close = frame(); check(close[10].toInt() == 50)
        w.write(amqpFrame(byteArrayOf(0, 10, 0, 51)))
    }

    @Test fun `amqp negotiates start, tune, open and close`() {
        val vhosts = CopyOnWriteArrayList<String>()
        amqp(vhosts).use { s ->
            val r = runLibrary("amqp", s.port, mapOf("vhost" to "/prod")).mustPass(); s.check()
            assertEquals(listOf("/prod"), vhosts.toList())
            assertEquals("RabbitMQ", r.variables["amqp.product"]); assertEquals("3.13.1", r.variables["amqp.serverVersion"]); assertEquals("PLAIN AMQPLAIN", r.variables["amqp.mechanisms"])
            assertEquals("2047", r.variables["amqp.channelMax"]); assertEquals("131072", r.variables["amqp.frameMax"]); assertEquals("60", r.variables["amqp.heartbeat"])
        }
        amqp(vhosts, "u", "p").use { s -> runLibrary("amqp", s.port, mapOf("username" to "u", "password" to "p")).mustPass(); s.check() }
        amqp(vhosts, "u", "p").use { s ->
            val r = runLibrary("amqp", s.port, mapOf("password" to "wrong")); assertFalse(r.ok); assertTrue(r.error!!.contains("credentials refused"), r.error)
            assertFalse(r.variables.containsValue("wrong"))
        }
    }

    // ---- RTSP ------------------------------------------------------------------------------------------------------

    @Test fun `rtsp options and describe`() {
        val sdp = "v=0\r\ns=Lighthouse stream\r\nm=video 0 RTP/AVP 96\r\n"
        val requests = CopyOnWriteArrayList<String>()
        FakeServer { w ->
            requests += w.readUntil("\r\n\r\n".toByteArray()).let(::String)
            w.say("RTSP/1.0 200 OK\r\nCSeq: 1\r\nPublic: OPTIONS, DESCRIBE, SETUP, PLAY\r\nServer: FakeCam/1.2\r\n\r\n")
            requests += w.readUntil("\r\n\r\n".toByteArray()).let(::String)
            w.say("RTSP/1.0 200 OK\r\nCSeq: 2\r\nContent-Type: application/sdp\r\nContent-Length: ${sdp.length}\r\n\r\n$sdp")
        }.use { s ->
            val r = runLibrary("rtsp", s.port, mapOf("path" to "/cam1")).mustPass(); s.check()
            assertTrue(requests[0].startsWith("OPTIONS rtsp://127.0.0.1:${s.port}/cam1 RTSP/1.0"), requests[0]); assertTrue(requests[1].startsWith("DESCRIBE "))
            assertEquals("200", r.variables["rtsp.status"]); assertEquals("OPTIONS, DESCRIBE, SETUP, PLAY", r.variables["rtsp.public"]); assertEquals("FakeCam/1.2", r.variables["rtsp.server"])
            assertEquals("application/sdp", r.variables["rtsp.contentType"]); assertEquals(sdp, r.variables["rtsp.sdp"])
        }
        FakeServer { w -> w.readUntil("\r\n\r\n".toByteArray()); w.say("RTSP/1.0 200 OK\r\nCSeq: 1\r\nPublic: OPTIONS\r\n\r\n") }.use { s ->
            val r = runLibrary("rtsp", s.port, mapOf("describe" to "false")).mustPass(); s.check()
            assertEquals("OPTIONS", r.variables["rtsp.public"])
        }
        FakeServer { w -> w.readUntil("\r\n\r\n".toByteArray()); w.say("HTTP/1.1 400 Bad\r\n\r\n") }.use { s ->
            assertFalse(runLibrary("rtsp", s.port).ok)
        }
    }

    // ---- SIP -------------------------------------------------------------------------------------------------------

    private val sipReply = "SIP/2.0 200 OK\r\nVia: SIP/2.0/UDP x\r\nAllow: INVITE, ACK, OPTIONS, BYE\r\nSupported: replaces, timer\r\nServer: FakePBX/9\r\nContent-Length: 0\r\n\r\n"

    @Test fun `sip options over udp retransmits and over tcp`() {
        FakeUdp { _, n -> if (n == 1) null else sipReply.toByteArray() }.use { u ->   // the first datagram is lost
            val r = runLibrary("sip", u.port, mapOf("target" to "ping@pbx.test"), transport = "udp").mustPass()
            assertEquals(2, u.received.size)
            assertTrue(String(u.received[0]).startsWith("OPTIONS sip:ping@pbx.test SIP/2.0\r\nVia: SIP/2.0/UDP "), String(u.received[0]))
            assertEquals("200", r.variables["sip.status"]); assertEquals("INVITE, ACK, OPTIONS, BYE", r.variables["sip.allow"])
            assertEquals("replaces, timer", r.variables["sip.supported"]); assertEquals("FakePBX/9", r.variables["sip.server"])
        }
        val seen = CopyOnWriteArrayList<String>()
        FakeServer { w ->
            seen += w.readUntil("\r\n\r\n".toByteArray()).let(::String)
            w.say("SIP/2.0 100 Trying\r\nContent-Length: 0\r\n\r\n$sipReply")
        }.use { s ->
            val r = runLibrary("sip", s.port, transport = "tcp").mustPass(); s.check()
            assertTrue(seen.single().startsWith("OPTIONS sip:127.0.0.1 SIP/2.0\r\nVia: SIP/2.0/TCP "), seen.single())
            assertEquals("200", r.variables["sip.status"]); assertEquals("FakePBX/9", r.variables["sip.server"])
        }
        FakeServer { w -> w.readUntil("\r\n\r\n".toByteArray()); w.say("SIP/2.0 401 Unauthorized\r\nContent-Length: 0\r\n\r\n") }.use { s ->
            assertEquals("401", runLibrary("sip", s.port, transport = "tcp").mustPass().variables["sip.status"])
        }
    }

    // ---- WHOIS -----------------------------------------------------------------------------------------------------

    @Test fun `whois sends the query and reads until close`() {
        val asked = CopyOnWriteArrayList<String>()
        FakeServer { w ->
            asked += w.readLine()
            w.say("Domain Name: EXAMPLE.TEST\r\nRegistrar WHOIS Server: whois.registrar.test\r\nRegistrar: Fake Inc\r\n")
        }.use { s ->
            val r = runLibrary("whois", s.port, mapOf("query" to "example.test")).mustPass(); s.check()
            assertEquals(listOf("example.test"), asked.toList())
            assertTrue(r.variables["whois.response"]!!.contains("Registrar: Fake Inc")); assertEquals("whois.registrar.test", r.variables["whois.referral"])
        }
        FakeServer { w -> w.readLine() }.use { s -> assertFalse(runLibrary("whois", s.port).ok) }
    }

    // ---- MongoDB ---------------------------------------------------------------------------------------------------

    @Test fun `mongodb hello reports wire versions`() {
        fun bson(vararg e: ByteArray) = cat(*e).let { cat(u32le(it.size + 5), it, byteArrayOf(0)) }
        val int = { n: String, v: Int -> cat(byteArrayOf(0x10), cstr(n), u32le(v)) }
        val doc = bson(cat(byteArrayOf(8), cstr("isWritablePrimary"), byteArrayOf(1)), int("maxBsonObjectSize", 16777216), int("minWireVersion", 0), int("maxWireVersion", 21),
            cat(byteArrayOf(2), cstr("setName"), u32le("rs0".length + 1), cstr("rs0")), cat(byteArrayOf(1), cstr("ok"), hex("000000000000f03f")))
        val body = cat(u32le(0), byteArrayOf(0), doc)
        val request = CopyOnWriteArrayList<ByteArray>()
        FakeServer { w ->
            val len = ByteBuffer.wrap(w.readN(4)).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
            request += w.readN(len - 4)
            w.write(cat(u32le(16 + body.size), u32le(7), u32le(1), u32le(2013), body))
        }.use { s ->
            val r = runLibrary("mongodb", s.port).mustPass(); s.check()
            assertEquals(48, request.single().size)
            assertTrue(String(request.single(), Charsets.ISO_8859_1).contains("hello") && String(request.single(), Charsets.ISO_8859_1).contains("\$db"))
            assertEquals("21", r.variables["mongo.maxWireVersion"]); assertEquals("0", r.variables["mongo.minWireVersion"]); assertEquals("16777216", r.variables["mongo.maxBsonObjectSize"])
            assertEquals("1", r.variables["mongo.isWritablePrimary"]); assertEquals("rs0", r.variables["mongo.setName"])
        }
        FakeServer { w -> w.write(cat(u32le(20), u32le(1), u32le(1), u32le(1), u32le(0))) }.use { s -> assertFalse(runLibrary("mongodb", s.port).ok) }
    }

    // ---- NATS ------------------------------------------------------------------------------------------------------

    @Test fun `nats connects, publishes and reads the message back`() {
        val lines = CopyOnWriteArrayList<String>()
        fun nats(auth: (String) -> Boolean) = FakeServer { w ->
            w.line("""INFO {"server_id":"X","server_name":"fake-nats","version":"2.10.5","max_payload":1048576,"auth_required":true}""")
            val connect = w.readLine(); lines += connect; val ping = w.readLine(); check(ping == "PING")
            if (!auth(connect)) { w.line("-ERR 'Authorization Violation'"); return@FakeServer }
            w.line("PONG")
            val sub = try { w.readLine() } catch (e: java.io.EOFException) { return@FakeServer }   // no payload: the client leaves after PONG
            val pub = w.readLine(); val payload = w.readLine(); check(w.readLine() == "PING")
            lines += sub; lines += pub
            val subj = sub.split(' ')[1]; val n = pub.split(' ')[2]
            w.say("MSG $subj 1 $n\r\n$payload\r\nPONG\r\n")
        }
        nats { true }.use { s ->
            val r = runLibrary("nats", s.port, mapOf("subject" to "orders.new", "payload" to "hi there")).mustPass(); s.check()
            assertEquals("2.10.5", r.variables["nats.version"]); assertEquals("fake-nats", r.variables["nats.serverName"]); assertEquals("1048576", r.variables["nats.maxPayload"])
            assertEquals("hi there", r.variables["nats.received"])
            assertEquals(listOf("SUB orders.new 1", "PUB orders.new 8"), lines.drop(1))
        }
        nats { it.contains(""""user":"u","pass":"p"""") }.use { s -> runLibrary("nats", s.port, mapOf("username" to "u", "password" to "p", "payload" to "")).mustPass(); s.check() }
        nats { it.contains(""""auth_token":"tok"""") }.use { s -> runLibrary("nats", s.port, mapOf("token" to "tok", "payload" to "")).mustPass(); s.check() }
        nats { false }.use { s ->
            val r = runLibrary("nats", s.port); assertFalse(r.ok); assertTrue(r.error!!.contains("Authorization Violation"), r.error)
        }
    }

    // ---- Kafka -----------------------------------------------------------------------------------------------------

    @Test fun `kafka apiversions lists every api with its version range`() {
        val apis = listOf(Triple(0, 0, 9), Triple(1, 0, 13), Triple(18, 0, 3), Triple(3, 0, 12))
        val req = CopyOnWriteArrayList<ByteArray>()
        FakeServer { w ->
            val n = ByteBuffer.wrap(w.readN(4)).int; req += w.readN(n)
            w.write(cat(u32(4 + 2 + 4 + 6 * apis.size), u32(42), u16(0), u32(apis.size), *apis.map { cat(u16(it.first), u16(it.second), u16(it.third)) }.toTypedArray()))
        }.use { s ->
            val r = runLibrary("kafka", s.port).mustPass(); s.check()
            assertContentEquals(hex("00120000" + "0000002a" + "000a" + lh.net.ByteCodec.bytesToHex("lighthouse".toByteArray())), req.single())
            assertEquals("4", r.variables["kafka.apiCount"]); assertEquals("0:0-9 1:0-13 18:0-3 3:0-12", r.variables["kafka.apis"]); assertEquals("0", r.variables["kafka.errorCode"])
        }
        FakeServer { w -> val n = ByteBuffer.wrap(w.readN(4)).int; w.readN(n); w.write(cat(u32(10), u32(42), u16(58), u32(0))) }.use { s ->
            val r = runLibrary("kafka", s.port); assertFalse(r.ok); assertTrue(r.error!!.contains("error code 58"), r.error)
        }
    }

    // ---- MySQL login -----------------------------------------------------------------------------------------------

    private val scramble = "abcdefghijklmnopqrst".toByteArray()
    private fun mysqlPacket(seq: Int, payload: ByteArray) = cat(byteArrayOf(payload.size.toByte(), (payload.size shr 8).toByte(), 0, seq.toByte()), payload)
    private fun greeting() = mysqlPacket(0, cat(byteArrayOf(10), cstr("8.0.36-fake"), u32le(42), scramble.copyOfRange(0, 8), byteArrayOf(0), byteArrayOf(0xff.toByte(), 0xf7.toByte()), byteArrayOf(45),
        byteArrayOf(2, 0), byteArrayOf(0xff.toByte(), 0xdf.toByte()), byteArrayOf(21), ByteArray(10), scramble.copyOfRange(8, 20) + 0, cstr("mysql_native_password")))
    private fun token(pw: String, sc: ByteArray): ByteArray { val a = sha1(pw.toByteArray()); val b = sha1(sc, sha1(a)); return ByteArray(20) { (a[it].toInt() xor b[it].toInt()).toByte() } }

    private class Login(val user: String, val token: ByteArray, val db: String?, val plugin: String, val flags: Int)
    private fun parseLogin(p: ByteArray): Login {
        val flags = ByteBuffer.wrap(p, 0, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
        var i = 32
        val ue = p.indexOf(0, i); val user = String(p, i, ue - i); i = ue + 1
        val tl = p[i].toInt() and 0xff; val tok = p.copyOfRange(i + 1, i + 1 + tl); i += 1 + tl
        var db: String? = null
        if (flags and 8 != 0) { val e = p.indexOf(0, i); db = String(p, i, e - i); i = e + 1 }
        val pe = p.indexOf(0, i)
        return Login(user, tok, db, String(p, i, pe - i), flags)
    }
    private fun ByteArray.indexOf(b: Int, from: Int): Int { for (k in from until size) if (this[k].toInt() == b) return k; error("no terminator") }

    private fun mysql(logins: MutableList<Login>, password: String, switch: Boolean = false) = FakeServer { w ->
        w.write(greeting())
        val h = w.readN(4); val p = w.readN((h[0].toInt() and 0xff) or ((h[1].toInt() and 0xff) shl 8)); check(h[3].toInt() == 1)
        val l = parseLogin(p); logins += l
        var tok = l.token; var sc = scramble
        if (switch) {
            val sc2 = "ZYXWVUTSRQPONMLKJIHG".toByteArray()
            w.write(mysqlPacket(2, cat(byteArrayOf(0xfe.toByte()), cstr("mysql_native_password"), sc2, byteArrayOf(0))))
            val h2 = w.readN(4); tok = w.readN(h2[0].toInt()); check(h2[3].toInt() == 3); sc = sc2
        }
        if (l.user == "root" && tok.contentEquals(if (password.isEmpty()) ByteArray(0) else token(password, sc))) {
            w.write(mysqlPacket(if (switch) 4 else 2, hex("00000002000000")))
            val q = w.readN(5); check(q.contentEquals(hex("0100000001")))
        } else w.write(mysqlPacket(if (switch) 4 else 2, cat(byteArrayOf(0xff.toByte(), 0x15, 0x04, '#'.code.toByte()), "28000".toByteArray(), "Access denied for user 'root'".toByteArray())))
    }

    @Test fun `mysql logs in with mysql_native_password and quits`() {
        val logins = CopyOnWriteArrayList<Login>()
        mysql(logins, "s3cret").use { s ->
            val r = runLibrary("mysql", s.port, mapOf("username" to "root", "password" to "s3cret")).mustPass(); s.check()
            assertEquals("true", r.variables["mysql.authenticated"]); assertEquals("8.0.36-fake", r.variables["mysql.serverVersion"])
            assertEquals("root", logins.single().user); assertEquals("mysql_native_password", logins.single().plugin); assertEquals(null, logins.single().db)
            assertFalse(r.variables.containsValue("s3cret"))
        }
        mysql(logins, "s3cret").use { s ->
            val r = runLibrary("mysql", s.port, mapOf("username" to "root", "password" to "s3cret", "database" to "shop")).mustPass(); s.check()
            assertEquals("shop", logins.last().db)
        }
        mysql(logins, "").use { s -> runLibrary("mysql", s.port, mapOf("username" to "root")).mustPass(); s.check() }
        mysql(logins, "s3cret", switch = true).use { s -> runLibrary("mysql", s.port, mapOf("username" to "root", "password" to "s3cret")).mustPass(); s.check() }
        mysql(logins, "s3cret").use { s ->
            val r = runLibrary("mysql", s.port, mapOf("username" to "root", "password" to "nope"))
            assertFalse(r.ok); assertTrue(r.error!!.contains("login refused (error 1045): Access denied"), r.error)
        }
        FakeServer { w -> w.write(greeting()); w.readByte() }.use { s ->  // no username: greeting only, as before
            assertEquals("false", runLibrary("mysql", s.port).mustPass().variables["mysql.authenticated"])
        }
    }

    // ---- MQTT 3.1.1 and 5 ------------------------------------------------------------------------------------------

    @Test fun `mqtt 5 sends the protocol level and an empty property block`() {
        val connects = CopyOnWriteArrayList<ByteArray>()
        FakeServer { w ->
            check(w.readByte() == 0x10); val body = w.readN(w.readByte()); connects += body
            w.write(hex("2003000000")); // CONNACK, session present 0, reason 0, no properties
            check(w.readN(2).contentEquals(hex("c000"))); w.write(hex("d000")); check(w.readN(2).contentEquals(hex("e000")))
        }.use { s ->
            runLibrary("mqtt", s.port, mapOf("version" to "5", "clientId" to "c5", "username" to "u", "password" to "p")).mustPass(); s.check()
            val b = connects.single()
            assertEquals(5, b[6].toInt()); assertEquals(0xc2, b[7].toInt() and 0xff); assertEquals(0, b[10].toInt()) // property length
            assertEquals("c5", String(b, 13, 2))
        }
        FakeServer { w -> w.readByte(); w.readN(w.readByte()); w.write(hex("2003008600")) }.use { s ->
            val r = runLibrary("mqtt", s.port, mapOf("version" to "5")); assertFalse(r.ok); assertTrue(r.error!!.contains("CONNACK return code 134"), r.error)
        }
        // a CONNACK with a 2-byte remaining length (reason string property) is framed and its refusal code is read from the right offset
        val reason = ByteArray(150) { 'x'.code.toByte() }
        FakeServer { w ->
            w.readByte(); w.readN(w.readByte())
            w.write(cat(hex("20"), byteArrayOf(0x9D.toByte(), 0x01), hex("0086"), byteArrayOf(0x99.toByte(), 0x01, 0x1F), u16(150), reason))   // remaining length 157
        }.use { s -> val r = runLibrary("mqtt", s.port, mapOf("version" to "5")); assertFalse(r.ok); assertTrue(r.error!!.contains("CONNACK return code 134"), r.error) }
        FakeServer { w ->
            w.readByte(); w.readN(w.readByte())
            w.write(cat(hex("20"), byteArrayOf(0x9D.toByte(), 0x01), hex("0000"), byteArrayOf(0x99.toByte(), 0x01, 0x1F), u16(150), reason))
            check(w.readN(2).contentEquals(hex("c000"))); w.write(hex("d000")); check(w.readN(2).contentEquals(hex("e000")))
        }.use { s -> runLibrary("mqtt", s.port, mapOf("version" to "5")).mustPass(); s.check() }
        assertFalse(runLibrary("mqtt", 1, mapOf("version" to "4")).ok)  // version must be 3.1.1 or 5
    }
}
