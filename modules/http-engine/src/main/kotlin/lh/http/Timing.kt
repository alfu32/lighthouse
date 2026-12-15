package lh.http

import lh.exec.Timings
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.Protocol
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy

/** Accumulates timings across all hops of one logical request (tagged onto each OkHttp request). */
internal class TimingCollector {
    private val startNs = System.nanoTime()
    var dnsNs = 0L
    var tcpNs = 0L
    var tlsNs = 0L
    var ttfbNs = 0L

    fun snapshot(): Timings {
        fun ms(ns: Long) = ns / 1_000_000
        return Timings(ms(dnsNs), ms(tcpNs), ms(tlsNs), ms(ttfbNs), ms(System.nanoTime() - startNs))
    }
}

internal class TimingListener(private val c: TimingCollector) : EventListener() {
    private var dnsStart = 0L
    private var connectStart = 0L
    private var tlsStart = 0L
    private var tlsDuration = 0L
    private var callStart = 0L
    private var requestEnd = 0L

    override fun callStart(call: Call) { callStart = System.nanoTime() }
    override fun dnsStart(call: Call, domainName: String) { dnsStart = System.nanoTime() }
    override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) { c.dnsNs += System.nanoTime() - dnsStart }
    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) { connectStart = System.nanoTime(); tlsDuration = 0 }
    override fun secureConnectStart(call: Call) { tlsStart = System.nanoTime() }
    override fun secureConnectEnd(call: Call, handshake: Handshake?) { tlsDuration = System.nanoTime() - tlsStart; c.tlsNs += tlsDuration }
    override fun connectEnd(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?) {
        c.tcpNs += (System.nanoTime() - connectStart - tlsDuration).coerceAtLeast(0)
    }
    override fun connectionAcquired(call: Call, connection: Connection) {}
    override fun requestHeadersEnd(call: Call, request: okhttp3.Request) { requestEnd = System.nanoTime() }
    override fun requestBodyEnd(call: Call, byteCount: Long) { requestEnd = System.nanoTime() }
    override fun responseHeadersStart(call: Call) {
        c.ttfbNs = System.nanoTime() - (if (requestEnd != 0L) requestEnd else callStart)
    }
}
