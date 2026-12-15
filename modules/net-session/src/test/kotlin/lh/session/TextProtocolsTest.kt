package lh.session

import org.junit.jupiter.api.io.TempDir
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TextProtocolsTest {
    @TempDir lateinit var dir: Path

    private fun ftp(epsv: Boolean, listing: String, needPassword: Boolean = true) = FakeServer { w ->
        w.line("220-Welcome"); w.line("220 fake FTP ready")
        var data: ServerSocket? = null
        try {
            while (true) {
                val l = w.readLine()
                when (l.substringBefore(' ').uppercase()) {
                    "USER" -> w.line(if (needPassword) "331 password required" else "230 logged in")
                    "PASS" -> w.line(if (l == "PASS s3cret") "230 logged in" else "530 login incorrect")
                    "SYST" -> w.line("215 UNIX Type: L8")
                    "PWD" -> w.line("257 \"/home/alice\" is the current directory")
                    "PASV", "EPSV" -> {
                        data = ServerSocket().apply { bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0)) }
                        val p = data.localPort
                        w.line(if (l == "EPSV") "229 Entering Extended Passive Mode (|||$p|)" else "227 Entering Passive Mode (10,9,8,7,${p / 256},${p % 256}).")
                    }
                    "LIST" -> {
                        val d = data!!.accept()
                        w.line("150 here comes the listing")
                        d.getOutputStream().apply { write(listing.toByteArray()); flush() }
                        d.close()
                        w.line("226 transfer complete")
                    }
                    "QUIT" -> { w.line("221 bye"); return@FakeServer }
                    else -> w.line("502 not implemented")
                }
            }
        } finally { runCatching { data?.close() } }
    }

    @Test fun `ftp logs in and lists over a PASV data connection`() {
        val listing = "-rw-r--r-- 1 alice users 12 Jan 01 00:00 a.txt\r\ndrwxr-xr-x 2 alice users 4096 Jan 01 00:00 docs\r\n"
        ftp(false, listing).use { s ->
            val r = runLibrary("ftp", s.port, mapOf("username" to "alice", "password" to "s3cret", "path" to "/home/alice")).mustPass()
            s.check()
            assertEquals(listing, r.variables["ftp.listing"])
            assertEquals("/home/alice", r.variables["ftp.cwd"]); assertEquals("UNIX Type: L8", r.variables["ftp.system"])
            assertEquals(listOf("USER alice", "PASS s3cret", "SYST", "PWD", "PASV", "LIST /home/alice", "QUIT"), s.seen)
        }
    }

    @Test fun `ftp supports EPSV, an empty listing, anonymous login and a bad password`() {
        ftp(true, "", needPassword = false).use { s ->
            val r = runLibrary("ftp", s.port, mapOf("passive" to "epsv")).mustPass()
            s.check()
            assertEquals("", r.variables["ftp.listing"])
            assertEquals(listOf("USER anonymous", "SYST", "PWD", "EPSV", "LIST ", "QUIT"), s.seen)
        }
        ftp(false, "").use { s ->
            val r = runLibrary("ftp", s.port, mapOf("username" to "alice", "password" to "bad"))
            assertFalse(r.ok); assertTrue(r.error!!.contains("login failed: 530"), r.error)
        }
    }

    /** A RESP2 server with a tiny key space. */
    private fun redis(password: String?) = FakeServer { w ->
        val store = HashMap<String, String>()
        var authed = password == null
        while (true) {
            val head = try { w.readLine() } catch (e: java.io.EOFException) { return@FakeServer }
            check(head.startsWith("*")) { "not an array: $head" }
            val args = (1..head.drop(1).toInt()).map { val n = w.readLine().drop(1).toInt(); String(w.readN(n)).also { w.readN(2) } }
            when {
                args[0] == "AUTH" -> if (args.last() == password) { authed = true; w.line("+OK") } else w.line("-WRONGPASS invalid username-password pair")
                !authed -> w.line("-NOAUTH Authentication required.")
                args[0] == "PING" -> w.line("+PONG")
                args[0] == "SET" -> { store[args[1]] = args[2]; w.line("+OK") }
                args[0] == "GET" -> store[args[1]]?.let { w.say("$${it.toByteArray().size}\r\n$it\r\n") } ?: w.line("$-1")
                else -> w.line("-ERR unknown command")
            }
        }
    }

    @Test fun `redis authenticates, sets and gets a value with CRLF inside`() {
        redis("pw").use { s ->
            val r = runLibrary("redis", s.port, mapOf("password" to "pw", "key" to "k:1", "value" to "two\r\nlines é")).mustPass()
            assertEquals("two\r\nlines é", r.variables["redis.value"])
        }
    }

    @Test fun `redis reports a missing key, a wrong password and NOAUTH`() {
        redis(null).use { s ->
            val r = runLibrary("redis", s.port, mapOf("key" to "nothing", "value" to "")).mustPass()
            assertFalse(r.variables.containsKey("redis.value")); assertEquals("nil", r.endState)
        }
        redis("pw").use { s ->
            val r = runLibrary("redis", s.port, mapOf("password" to "bad"))
            assertFalse(r.ok); assertTrue(r.error!!.contains("redis replied: -WRONGPASS"), r.error)
        }
        redis("pw").use { s ->
            val r = runLibrary("redis", s.port)
            assertFalse(r.ok); assertTrue(r.error!!.contains("-NOAUTH"), r.error)
        }
    }

    @Test fun `memcached stores and reads back a value`() {
        FakeServer { w ->
            val store = HashMap<String, Pair<String, ByteArray>>()
            while (true) {
                val l = w.readLine(); val a = l.split(' ')
                when (a[0]) {
                    "version" -> w.line("VERSION 1.6.21")
                    "set" -> { store[a[1]] = a[2] to w.readN(a[4].toInt()); w.readN(2); w.line("STORED") }
                    "get" -> { store[a[1]]?.let { (f, v) -> w.line("VALUE ${a[1]} $f ${v.size}"); w.write(v); w.say("\r\n") }; w.line("END") }
                    "quit" -> return@FakeServer
                    else -> w.line("ERROR")
                }
            }
        }.use { s ->
            val r = runLibrary("memcached", s.port, mapOf("key" to "k", "value" to "END\r\nnot the end", "flags" to "7")).mustPass()
            s.check()
            assertEquals("END\r\nnot the end", r.variables["memcached.value"])
            assertEquals("7", r.variables["memcached.flags"]); assertEquals("1.6.21", r.variables["memcached.version"])
            val miss = runLibrary("memcached", s.port, mapOf("key" to "absent", "value" to "")).mustPass()
            assertFalse(miss.variables.containsKey("memcached.value"))
        }
    }

    private fun http(response: (String, String) -> String, requests: MutableList<String> = CopyOnWriteArrayList()) = FakeServer { w ->
        val head = String(w.readUntil("\r\n\r\n".toByteArray()))
        val len = Regex("(?im)^content-length:\\s*(\\d+)").find(head)?.groupValues?.get(1)?.toInt() ?: 0
        val body = String(w.readN(len))
        requests += head + "\r\n\r\n" + body
        w.say(response(head, body))
    }

    @Test fun `http raw parses content-length, chunked and until-close bodies`() {
        http({ _, _ -> "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 11\r\n\r\nhello\r\nbody" }).use { s ->
            val r = runLibrary("http", s.port, mapOf("path" to "/a?b=1")).mustPass()
            assertEquals("200", r.variables["http.status"]); assertEquals("OK", r.variables["http.reason"])
            assertEquals("hello\r\nbody", r.variables["http.body"])
            assertTrue(r.variables["http.headers"]!!.contains("Content-Type: text/plain"))
        }
        http({ _, _ -> "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n8;ext=1\r\n, world!\r\n0\r\nX-Trailer: 1\r\n\r\n" }).use { s ->
            val r = runLibrary("http", s.port).mustPass()
            assertEquals("hello, world!", r.variables["http.body"])
        }
        http({ _, _ -> "HTTP/1.0 404 Not Found\r\nServer: old\r\n\r\ngone until close" }).use { s ->
            val r = runLibrary("http", s.port).mustPass()
            assertEquals("404", r.variables["http.status"]); assertEquals("gone until close", r.variables["http.body"])
        }
        http({ _, _ -> "HTTP/1.1 204 No Content\r\n\r\n" }).use { s ->
            val r = runLibrary("http", s.port).mustPass()
            assertEquals("204", r.variables["http.status"]); assertEquals("", r.variables["http.body"])
        }
    }

    @Test fun `http raw sends a body, extra headers and a custom host header`() {
        val requests = CopyOnWriteArrayList<String>()
        http({ _, body -> "HTTP/1.1 201 Created\r\nContent-Length: ${body.length}\r\n\r\n$body" }, requests).use { s ->
            val r = runLibrary("http", s.port, mapOf("method" to "POST", "path" to "/items", "body" to "{\"a\":1}", "contentType" to "application/json", "headers" to "X-One: 1\\r\\nX-Two: 2\\r\\n", "hostHeader" to "api.example.test")).mustPass()
            assertEquals("{\"a\":1}", r.variables["http.body"])
            val req = requests.single()
            assertTrue(req.startsWith("POST /items HTTP/1.1\r\nHost: api.example.test\r\n"), req)
            assertTrue(req.contains("\r\nContent-Length: 7\r\nX-One: 1\r\nX-Two: 2\r\n\r\n{\"a\":1}"), req)
        }
    }

    @Test fun `http raw works over TLS`() {
        val tls = Tls(dir)
        FakeServer(tls, implicitTls = true) { w -> w.readUntil("\r\n\r\n".toByteArray()); w.say("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok") }.use { s ->
            val r = runLibrary("http", s.port, tls = tls.trust, transport = "tls").mustPass()
            assertEquals("ok", r.variables["http.body"]); assertEquals("true", r.variables["tls.active"])
        }
    }

    private fun websocket(badAccept: Boolean = false) = FakeServer { w ->
        val head = String(w.readUntil("\r\n\r\n".toByteArray()))
        w.seen += head
        val key = Regex("(?im)^sec-websocket-key:\\s*(\\S+)").find(head)!!.groupValues[1]
        val accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()))
        w.say("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: ${if (badAccept) "AAAA" else accept}\r\nSec-WebSocket-Protocol: chat\r\n\r\n")
        if (badAccept) return@FakeServer
        while (true) {
            val h = w.readN(2)
            val op = h[0].toInt() and 0x0F; val len = h[1].toInt() and 0x7F
            check(h[1].toInt() and 0x80 != 0) { "client frames must be masked" }
            val mask = w.readN(4); val payload = w.readN(len).mapIndexed { i, b -> (b.toInt() xor mask[i % 4].toInt()).toByte() }.toByteArray()
            when (op) {
                9 -> w.write(byteArrayOf(0x8A.toByte(), len.toByte()) + payload)
                8 -> { w.write(byteArrayOf(0x88.toByte(), 0)); return@FakeServer }
            }
        }
    }

    @Test fun `websocket handshake verifies the accept key and exchanges ping and close`() {
        websocket().use { s ->
            val rec = Recorder()
            val r = runLibrary("websocket", s.port, mapOf("path" to "/chat", "origin" to "https://example.test", "subprotocol" to "chat"), listener = rec).mustPass()
            s.check()
            assertEquals("chat", r.variables["ws.protocol"]); assertEquals(r.variables["ws.expected"], r.variables["ws.accept"])
            assertEquals(listOf(true, true), rec.tests.map { it.second })
            val head = s.seen.single()
            assertTrue(head.startsWith("GET /chat HTTP/1.1\r\n") && head.contains("\r\nOrigin: https://example.test\r\nSec-WebSocket-Protocol: chat"), head)
        }
    }

    @Test fun `websocket handshake fails on a wrong accept value`() {
        websocket(badAccept = true).use { s ->
            val rec = Recorder()
            val r = runLibrary("websocket", s.port, listener = rec)
            assertFalse(r.ok); assertTrue(r.error!!.contains("assertion failed"), r.error)
            assertEquals(listOf("status is 101 Switching Protocols" to true, "Sec-WebSocket-Accept matches the key" to false), rec.tests.map { it.first to it.second })
        }
    }

    @Test fun `http connect proxy opens a tunnel with basic auth and reports a refusal`() {
        val proxy = { w: Wire ->
            val head = String(w.readUntil("\r\n\r\n".toByteArray())); w.seen += head
            if (head.contains("Proxy-Authorization: Basic " + Base64.getEncoder().encodeToString("u:p".toByteArray()))) {
                w.say("HTTP/1.1 200 Connection established\r\nVia: fake\r\n\r\n")
                w.say("tunnel:" + String(w.readUntil("\n".toByteArray())) + "\n")
            } else w.say("HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=\"x\"\r\n\r\n")
        }
        FakeServer(handler = proxy).use { s ->
            val through = lh.model.SessionState("tunnel", steps = listOf(
                lh.model.SessionStep(op = "send", payload = "ping\\n"),
                lh.model.SessionStep(op = "expect", framing = "line", captures = listOf(lh.model.SessionCapture(`var` = "echo", `as` = "text"))),
            ))
            val r = runLibrary("http-connect", s.port, mapOf("targetHost" to "db.internal", "targetPort" to "5432", "username" to "u", "password" to "p")) { it.copy(states = listOf(through)) }.mustPass()
            s.check()
            assertEquals("tunnel:ping", r.variables["echo"]); assertEquals("200", r.variables["proxy.status"])
            assertTrue(s.seen.single().startsWith("CONNECT db.internal:5432 HTTP/1.1\r\nHost: db.internal:5432\r\n"))
        }
        FakeServer(handler = proxy).use { s ->
            val r = runLibrary("http-connect", s.port, mapOf("targetHost" to "db.internal", "targetPort" to "5432"))
            assertFalse(r.ok); assertTrue(r.error!!.contains("the proxy refused CONNECT: 407 Proxy Authentication Required"), r.error)
        }
    }

    @Test fun `stomp connects, subscribes, sends and receives`() {
        val broker = { w: Wire ->
            fun frame() = String(w.readUntil(byteArrayOf(0))).trimStart('\n').also { w.seen += it }
            fun header(f: String, n: String) = Regex("(?m)^$n:(.*)$").find(f)?.groupValues?.get(1)
            val c = frame()
            if (header(c, "login") != null && header(c, "passcode") != "pw") w.say("ERROR\nmessage:bad credentials\n\n\u0000")
            else {
                w.say("CONNECTED\nversion:1.2\nserver:fake/1.0\n\n\u0000\n")
                var subscribed = false
                while (true) {
                    val f = frame()
                    val receipt = header(f, "receipt")
                    when (f.substringBefore('\n')) {
                        "SUBSCRIBE" -> subscribed = true
                        "SEND" -> if (subscribed) w.say("MESSAGE\nsubscription:0\nmessage-id:1\ndestination:${header(f, "destination")}\n\n${f.substringAfter("\n\n")}\u0000")
                    }
                    if (receipt != null) w.say("RECEIPT\nreceipt-id:$receipt\n\n\u0000")
                    if (f.startsWith("DISCONNECT")) break
                }
            }
        }
        FakeServer(handler = broker).use { s ->
            val r = runLibrary("stomp", s.port, mapOf("login" to "u", "passcode" to "pw", "destination" to "/queue/a", "message" to "hello\nworld", "subscribe" to "true")).mustPass()
            s.check()
            assertEquals("hello\nworld", r.variables["stomp.received"]); assertEquals("1.2", r.variables["stomp.version"])
            assertEquals(listOf("CONNECT", "SUBSCRIBE", "SEND", "DISCONNECT"), s.seen.map { it.substringBefore('\n') })
        }
        FakeServer(handler = broker).use { s ->
            runLibrary("stomp", s.port, mapOf("destination" to "/queue/a")).mustPass()
            s.check()
            assertEquals(listOf("CONNECT", "SEND", "DISCONNECT"), s.seen.map { it.substringBefore('\n') })
        }
        FakeServer(handler = broker).use { s ->
            val r = runLibrary("stomp", s.port, mapOf("login" to "u", "passcode" to "bad"))
            assertFalse(r.ok); assertTrue(r.error!!.contains("the broker replied: ERROR"), r.error)
        }
    }

    @Test fun `tls probe reports the handshake and fails on an untrusted certificate`() {
        val tls = Tls(dir)
        FakeServer(tls, implicitTls = true) { w -> w.readByte() }.use { s ->
            val r = runLibrary("tls-probe", s.port, tls = tls.trust).mustPass()
            assertEquals("TLSv1.3", r.variables["tls.version"]); assertEquals("1", r.variables["tls.chain.length"])
            assertEquals("CN=localhost", r.variables["tls.peer.subject"]); assertEquals(64, r.variables["tls.peer.sha256"]!!.length)
            assertTrue(r.variables["tls.cipher"]!!.startsWith("TLS_")); assertTrue(r.variables["tls.peer.sans"]!!.contains("127.0.0.1"))
            assertEquals(setOf("tls.version", "tls.cipher", "tls.peer.sha256"), r.exported.keys)
            val untrusted = runLibrary("tls-probe", s.port)
            assertFalse(untrusted.ok)
            val insecure = runLibrary("tls-probe", s.port, tls = lh.model.NetTls(verify = false)).mustPass()
            assertEquals(r.variables["tls.peer.sha256"], insecure.variables["tls.peer.sha256"])
        }
    }
}
