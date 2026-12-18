package lh.http

import lh.exec.Exchange
import lh.exec.Exchanges
import lh.exec.ReceivedHead
import lh.exec.SentRequest
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.Protocol
import okhttp3.RequestBody
import okhttp3.Response
import okio.Buffer
import okio.BufferedSink
import okio.ForwardingSink
import okio.buffer
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/** What went on the wire during one send, collected by [ExchangeInterceptor] (the request carries it as a tag). */
class ExchangeLog {
    private val list = CopyOnWriteArrayList<Exchange>()
    internal fun add(make: (Int) -> Exchange) { synchronized(this) { list += make(list.size + 1) } }
    fun snapshot(): List<Exchange> = list.toList()
}

/**
 * Network interceptor: records every exchange (redirect hops, challenge rounds and retries each pass through it) as it is
 * written to the connection. The body is teed into a capped buffer while OkHttp writes it, so nothing is read or held twice.
 */
class ExchangeInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val req = chain.request()
        val log = req.tag(ExchangeLog::class.java) ?: return chain.proceed(req)
        val capture = BodyCapture()
        val original = req.body
        val toSend = if (original == null) req else req.newBuilder().method(req.method, CapturingBody(original, capture)).build()
        val proxy = chain.connection()?.route()?.proxy?.takeIf { it.type() != java.net.Proxy.Type.DIRECT }?.address()?.toString()?.removePrefix("/")
        val protocol = chain.connection()?.protocol() ?: Protocol.HTTP_1_1
        val version = versionOf(protocol)
        val plan = req.tag(HeaderPlan::class.java)
        val authority = req.url.let { if (it.port == HttpUrl.defaultPort(it.scheme)) it.host else "${it.host}:${it.port}" }
        val notes = if (plan == null) emptyList() else plan.notes +
            if (protocol == Protocol.HTTP_2) ConnectionHeaders.http2Notes(plan.typed, authority) else ConnectionHeaders.http1Notes(plan.typed, authority)
        // what HTTP/2 puts on the wire has no connection headers (OkHttp drops them, also the Connection: Keep-Alive it adds itself)
        fun wireHeaders(): List<Pair<String, String>> = req.headers.map { it.first to it.second }.let { if (protocol == Protocol.HTTP_2) ConnectionHeaders.forHttp2(it) else it }
        fun sent() = SentRequest(
            req.method, req.url.toString(), version, wireHeaders(),
            capture.bytes(), capture.total, capture.altered, proxy,
        )
        val resp = try {
            chain.proceed(toSend)
        } catch (e: IOException) {
            log.add { Exchange(it, sent(), null, e.message ?: e.javaClass.simpleName, notes = notes) }
            throw e
        }
        log.add { Exchange(it, sent(), ReceivedHead(versionOf(resp.protocol), resp.code, resp.message, resp.headers.map { h -> h.first to h.second }), notes = notes) }
        return resp
    }

    companion object {
        fun versionOf(p: Protocol): String = when (p) {
            Protocol.HTTP_1_0 -> "HTTP/1.0"; Protocol.HTTP_1_1 -> "HTTP/1.1"; Protocol.HTTP_2 -> "HTTP/2"; else -> p.toString().uppercase()
        }
    }
}

/** Collects the first [Exchanges.BODY_CAP] bytes of what is written; file parts (see [FileBody]) are replaced by a marker when large. */
internal class BodyCapture {
    private val out = ByteArrayOutputStream()
    var total = 0L; private set
    var altered = false; private set
    private var opaque = false
    private var opaqueTotal = 0L
    private val opaqueBuf = ByteArrayOutputStream()

    fun bytes(): ByteArray = out.toByteArray()

    fun accept(source: Buffer, byteCount: Long) {
        total += byteCount
        if (opaque) {
            opaqueTotal += byteCount
            val room = Exchanges.FILE_INLINE_CAP + 1 - opaqueBuf.size()
            if (room > 0) source.copyTo(opaqueBuf, 0, minOf(byteCount, room.toLong()))
        } else {
            val room = Exchanges.BODY_CAP - out.size()
            if (room > 0) source.copyTo(out, 0, minOf(byteCount, room.toLong())) 
            if (byteCount > room) altered = true
        }
    }

    fun beginOpaque() { opaque = true; opaqueTotal = 0; opaqueBuf.reset() }
    fun endOpaque(name: String) {
        opaque = false
        if (opaqueTotal <= Exchanges.FILE_INLINE_CAP) { if (out.size() + opaqueBuf.size() <= Exchanges.BODY_CAP) out.write(opaqueBuf.toByteArray()) else altered = true }
        else { altered = true; out.write("<$opaqueTotal bytes of $name>".toByteArray()) }
    }

    companion object { val current = ThreadLocal<BodyCapture?>() }
}

private class CapturingBody(private val d: RequestBody, private val capture: BodyCapture) : RequestBody() {
    override fun contentType(): MediaType? = d.contentType()
    override fun contentLength(): Long = d.contentLength()
    override fun isOneShot(): Boolean = d.isOneShot()
    override fun isDuplex(): Boolean = d.isDuplex()
    override fun writeTo(sink: BufferedSink) {
        val tee = object : ForwardingSink(sink) {
            override fun write(source: Buffer, byteCount: Long) { capture.accept(source, byteCount); super.write(source, byteCount) }
        }.buffer()
        val previous = BodyCapture.current.get()
        BodyCapture.current.set(capture)
        try { d.writeTo(tee); tee.emit() } finally { BodyCapture.current.set(previous) }
    }
}

/** A file body: shown as sent when small, otherwise replaced by `<N bytes of name>` in the captured request. */
internal class FileBody(private val d: RequestBody, private val name: String) : RequestBody() {
    override fun contentType(): MediaType? = d.contentType()
    override fun contentLength(): Long = d.contentLength()
    override fun isOneShot(): Boolean = d.isOneShot()
    override fun writeTo(sink: BufferedSink) {
        val cap = BodyCapture.current.get()
        if (cap == null) { d.writeTo(sink); return }
        sink.emit()
        cap.beginOpaque()
        try { d.writeTo(sink); sink.emit() } finally { cap.endOpaque(name) }
    }
}

/**
 * For clients whose calls are not seen by network interceptors (OkHttp skips them for WebSocket upgrades): the exchange rebuilt from
 * a response, whose network request carries the headers the transport added (Host, cookies, ...). Bodies are not available this way.
 */
object ExchangeOf {
    fun response(r: Response, index: Int = 1): Exchange {
        val net = r.networkResponse ?: r
        val q = net.request
        return Exchange(
            index,
            SentRequest(q.method, q.url.toString(), ExchangeInterceptor.versionOf(net.protocol), q.headers.map { it.first to it.second }),
            ReceivedHead(ExchangeInterceptor.versionOf(net.protocol), r.code, r.message, r.headers.map { it.first to it.second }),
        )
    }
}
