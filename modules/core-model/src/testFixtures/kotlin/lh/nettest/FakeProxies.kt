package lh.nettest

import java.io.DataInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** Shared test servers (127.0.0.1 only). Every fake forwards whatever target it is asked for to [forward] and records what it saw. */
abstract class FakeProxyBase(protected val forward: InetSocketAddress) : AutoCloseable {
    protected val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = server.localPort
    /** Targets as the client named them (host:port), in order. */
    val targets = CopyOnWriteArrayList<String>()
    @Volatile var connections = 0

    protected fun start() {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val c = try { server.accept() } catch (_: Exception) { return@thread }
                connections++
                thread(isDaemon = true) { runCatching { handle(c) }.onFailure { runCatching { c.close() } } }
            }
        }
    }
    protected abstract fun handle(c: Socket)

    protected fun pump(c: Socket) {
        val up = Socket(forward.address, forward.port)
        val a = thread(isDaemon = true) { runCatching { c.getInputStream().transferTo(up.getOutputStream()) }; runCatching { up.shutdownOutput() } }
        runCatching { up.getInputStream().transferTo(c.getOutputStream()) }
        a.join(3000); runCatching { c.close() }; runCatching { up.close() }
    }
    protected fun InputStream.u8() = read().also { if (it < 0) error("eof") }
    override fun close() { server.close() }
}

/** HTTP proxy: CONNECT tunnels and absolute-form plain requests. [auth] = (user, password) makes Basic auth mandatory. */
class FakeHttpProxy(forward: InetSocketAddress, private val auth: Pair<String, String>? = null) : FakeProxyBase(forward) {
    /** Proxy-Authorization header values seen, per request (null = absent). */
    val authHeaders = CopyOnWriteArrayList<String?>()
    val requestLines = CopyOnWriteArrayList<String>()
    /** Headers of plain requests as forwarded to the origin (so a test can prove Proxy-Authorization is not forwarded). */
    val forwardedHeaders = CopyOnWriteArrayList<List<String>>()
    init { start() }

    private fun readHead(i: InputStream): List<String>? {
        val lines = ArrayList<String>(); val sb = StringBuilder()
        while (true) {
            val b = i.read(); if (b < 0) return null
            if (b == '\n'.code) { val l = sb.toString().trimEnd('\r'); sb.clear(); if (l.isEmpty()) return lines; lines += l } else sb.append(b.toChar())
        }
    }

    override fun handle(c: Socket) {
        val i = c.getInputStream(); val o = c.getOutputStream()
        while (true) {
            val head = readHead(i) ?: return
            val line = head[0]; requestLines += line
            val hdr = head.drop(1).filter { ':' in it }.associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
            val given = hdr["proxy-authorization"]
            authHeaders += given
            if (auth != null) {
                val expect = "Basic " + Base64.getEncoder().encodeToString("${auth.first}:${auth.second}".toByteArray())
                if (given != expect) {
                    o.write("HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=\"fake\"\r\nContent-Length: 0\r\nProxy-Connection: keep-alive\r\n\r\n".toByteArray()); o.flush()
                    continue
                }
            }
            val parts = line.split(' ')
            if (parts[0] == "CONNECT") {
                targets += parts[1]
                o.write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray()); o.flush()
                pump(c); return
            }
            // plain proxying: rewrite to origin-form and relay everything
            val u = java.net.URI(parts[1]); targets += "${u.host}:${if (u.port > 0) u.port else 80}"
            val fwd = head.drop(1).filterNot { it.startsWith("Proxy-", true) }
            forwardedHeaders += head.drop(1)
            val up = Socket(forward.address, forward.port)
            val raw = (listOf("${parts[0]} ${u.rawPath.ifEmpty { "/" }}${u.rawQuery?.let { "?$it" } ?: ""} ${parts[2]}") + fwd).joinToString("\r\n") + "\r\n\r\n"
            up.getOutputStream().write(raw.toByteArray()); up.getOutputStream().flush()
            val t = thread(isDaemon = true) { runCatching { i.transferTo(up.getOutputStream()) }; runCatching { up.shutdownOutput() } }
            runCatching { up.getInputStream().transferTo(o) }
            t.join(2000); runCatching { c.close() }; runCatching { up.close() }
            return
        }
    }
}

/** SOCKS5; [creds] makes user/password auth mandatory. [addressTypes] records "name" (ATYP 3) or "ip" (ATYP 1/4) per request. */
class FakeSocks5(forward: InetSocketAddress, private val creds: Pair<String, String>? = null) : FakeProxyBase(forward) {
    val addressTypes = CopyOnWriteArrayList<String>()
    @Volatile var authUser: String? = null
    @Volatile var authFailures = 0
    init { start() }
    override fun handle(c: Socket) {
        val i = DataInputStream(c.getInputStream()); val o = c.getOutputStream()
        check(i.u8() == 5)
        val methods = ByteArray(i.u8()).also { i.readFully(it) }.map { it.toInt() }
        if (creds != null) {
            if (2 !in methods) { o.write(byteArrayOf(5, 0xFF.toByte())); o.flush(); c.close(); return }
            o.write(byteArrayOf(5, 2)); o.flush()
            check(i.u8() == 1)
            val u = String(ByteArray(i.u8()).also { i.readFully(it) }); val p = String(ByteArray(i.u8()).also { i.readFully(it) })
            if (u == creds.first && p == creds.second) { authUser = u; o.write(byteArrayOf(1, 0)) } else { authFailures++; o.write(byteArrayOf(1, 1)); o.flush(); c.close(); return }
        } else { check(0 in methods); o.write(byteArrayOf(5, 0)) }
        o.flush()
        check(i.u8() == 5 && i.u8() == 1); i.u8()
        val host = when (i.u8()) {
            3 -> { addressTypes += "name"; String(ByteArray(i.u8()).also { i.readFully(it) }) }
            1 -> { addressTypes += "ip"; InetAddress.getByAddress(ByteArray(4).also { i.readFully(it) }).hostAddress }
            4 -> { addressTypes += "ip"; InetAddress.getByAddress(ByteArray(16).also { i.readFully(it) }).hostAddress }
            else -> error("atyp")
        }
        val port = i.readUnsignedShort(); targets += "$host:$port"
        o.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0)); o.flush()
        pump(c)
    }
}

/** SOCKS4 / 4a. */
class FakeSocks4(forward: InetSocketAddress) : FakeProxyBase(forward) {
    val userIds = CopyOnWriteArrayList<String>()
    val addressTypes = CopyOnWriteArrayList<String>()
    init { start() }
    private fun cstr(i: DataInputStream): String { val sb = StringBuilder(); while (true) { val b = i.u8(); if (b == 0) return sb.toString(); sb.append(b.toChar()) } }
    override fun handle(c: Socket) {
        val i = DataInputStream(c.getInputStream()); val o = c.getOutputStream()
        check(i.u8() == 4 && i.u8() == 1)
        val port = i.readUnsignedShort(); val ip = ByteArray(4).also { i.readFully(it) }
        userIds += cstr(i)
        val host = if (ip[0].toInt() == 0 && ip[1].toInt() == 0 && ip[2].toInt() == 0 && ip[3].toInt() != 0) { addressTypes += "name"; cstr(i) }
        else { addressTypes += "ip"; InetAddress.getByAddress(ip).hostAddress }
        targets += "$host:$port"
        o.write(byteArrayOf(0, 90, 0, 0, 0, 0, 0, 0)); o.flush()
        pump(c)
    }
}

/** Accepts connections and echoes every byte back; stands in for a TCP origin. */
class EchoServer : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = server.localPort
    val address get() = InetSocketAddress(InetAddress.getByName("127.0.0.1"), port)
    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val c = try { server.accept() } catch (_: Exception) { return@thread }
                thread(isDaemon = true) { runCatching { c.use { it.getInputStream().transferTo(it.getOutputStream()) } } }
            }
        }
    }
    override fun close() { server.close() }
}
