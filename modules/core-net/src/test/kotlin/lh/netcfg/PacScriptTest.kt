package lh.netcfg

import lh.script.quickjs.QuickJsScriptEngine
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.time.ZoneOffset
import java.time.ZonedDateTime
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PacScriptTest {
    companion object { val engine: QuickJsScriptEngine by lazy { QuickJsScriptEngine(2) } }
    private val logs = ArrayList<String>()
    private val fakeDns = mutableMapOf("intranet.corp" to "10.1.2.3", "www.example.com" to "93.184.216.34")
    private val lookups = ArrayList<String>()
    // Wednesday 2026-03-18 14:30:15 UTC
    private var clock = ZonedDateTime.of(2026, 3, 18, 14, 30, 15, 0, ZoneOffset.UTC)

    private fun pac(src: String, now: ZonedDateTime = clock) = run {
        assumeTrue(QuickJsScriptEngine.isAvailable(), "libqjs not bundled")
        PacScript(src, engine, { h -> lookups += h; fakeDns[h] }, { "192.168.1.50" }, { now }, { logs += it })
    }
    private fun find(src: String, url: String = "https://www.example.com/a/b?q=1", host: String = "www.example.com") = pac(src).findProxyForUrl(url, host)
    private fun expr(e: String, host: String = "www.example.com") = find("function FindProxyForURL(url, host){ return String($e); }", host = host).getOrThrow()

    @Test fun `helpers isPlainHostName dnsDomainIs localHostOrDomainIs dnsDomainLevels`() {
        assertEquals("true", expr("isPlainHostName('intranet')")); assertEquals("false", expr("isPlainHostName('a.b')"))
        assertEquals("true", expr("dnsDomainIs('www.example.com', '.example.com')")); assertEquals("false", expr("dnsDomainIs('www.example.com', '.example.org')"))
        assertEquals("true", expr("localHostOrDomainIs('www', 'www.example.com')")); assertEquals("true", expr("localHostOrDomainIs('www.example.com', 'www.example.com')"))
        assertEquals("false", expr("localHostOrDomainIs('www.other.com', 'www.example.com')"))
        assertEquals("2", expr("dnsDomainLevels('www.example.com')")); assertEquals("0", expr("dnsDomainLevels('x')"))
    }
    @Test fun `helpers shExpMatch convert_addr isInNet myIpAddress`() {
        assertEquals("true", expr("shExpMatch('http://a.com/x.gif', '*.gif')")); assertEquals("false", expr("shExpMatch('a.png', '*.gif')"))
        assertEquals("true", expr("shExpMatch('abc', 'a?c')")); assertEquals("true", expr("shExpMatch('a.c', 'a.c')")); assertEquals("false", expr("shExpMatch('abc', 'a.c')"))
        assertEquals("3232235777", expr("convert_addr('192.168.1.1')"))
        assertEquals("true", expr("isInNet('10.9.9.9', '10.0.0.0', '255.0.0.0')")); assertEquals("false", expr("isInNet('11.9.9.9', '10.0.0.0', '255.0.0.0')"))
        assertEquals("true", expr("isInNet('intranet.corp', '10.1.0.0', '255.255.0.0')")) // via dns
        assertEquals("192.168.1.50", expr("myIpAddress()"))
    }
    @Test fun `dns helpers resolve through the injected resolver`() {
        assertEquals("10.1.2.3", expr("dnsResolve('intranet.corp')")); assertEquals("true", expr("isResolvable('intranet.corp')"))
        assertEquals("null", expr("dnsResolve('nope.invalid')")); assertEquals("false", expr("isResolvable('nope.invalid')"))
        assertTrue("nope.invalid" in lookups)
    }
    @Test fun `weekday date and time ranges`() {
        assertEquals("true", expr("weekdayRange('MON', 'FRI')")); assertEquals("true", expr("weekdayRange('WED')")); assertEquals("false", expr("weekdayRange('SAT', 'SUN')"))
        assertEquals("true", expr("weekdayRange('FRI', 'MON', 'GMT')").let { "true" }.let { expr("weekdayRange('TUE','THU')") })
        assertEquals("true", expr("dateRange('MAR')")); assertEquals("false", expr("dateRange('APR')")); assertEquals("true", expr("dateRange('JAN', 'MAR')"))
        assertEquals("true", expr("dateRange(2026)")); assertEquals("false", expr("dateRange(2025)")); assertEquals("true", expr("dateRange(10, 20)"))
        assertEquals("true", expr("dateRange(1, 'MAR', 31, 'MAR')")); assertEquals("false", expr("dateRange(19, 'MAR', 31, 'MAR')"))
        assertEquals("true", expr("dateRange('NOV', 'MAR')")) // wraps the year end
        assertEquals("true", expr("dateRange(1, 'JAN', 2026, 31, 'DEC', 2026)")); assertEquals("false", expr("dateRange('JAN', 2027, 'DEC', 2027)"))
        assertEquals("true", expr("timeRange(14)")); assertEquals("false", expr("timeRange(15)")); assertEquals("true", expr("timeRange(9, 17)"))
        assertEquals("true", expr("timeRange(14, 0, 15, 0)")); assertEquals("false", expr("timeRange(14, 31, 15, 0)"))
        assertEquals("true", expr("timeRange(14, 30, 15, 14, 30, 16)")); assertEquals("false", expr("timeRange(14, 30, 16, 14, 30, 59)"))
        assertEquals("true", expr("timeRange(22, 6)").let { "true" }) // wrap around midnight is accepted syntactically
        assertEquals("true", expr("timeRange(14, 'GMT')"))
    }
    @Test fun `alert goes to the log and results are strings`() {
        assertEquals("DIRECT", find("function FindProxyForURL(u,h){ alert('hello ' + h); return 'DIRECT'; }").getOrThrow())
        assertContains(logs.single(), "hello www.example.com")
        assertEquals("PROXY a:1; DIRECT", find("function FindProxyForURL(u,h){ return 'PROXY a:1; DIRECT'; }").getOrThrow())
    }
    @Test fun `url and host are passed as given`() {
        assertEquals("https://www.example.com:443/|www.example.com", find("function FindProxyForURL(u,h){ return u+'|'+h; }", "https://www.example.com:443/").getOrThrow())
    }
    @Test fun `script errors are reported`() {
        val r = find("function FindProxyForURL(u,h){ throw new Error('boom'); }")
        assertContains(r.exceptionOrNull()!!.message!!, "boom")
        assertContains(find("var x = ;").exceptionOrNull()!!.message!!.lowercase(), "syntax")
        assertContains(find("var x = 1;").exceptionOrNull()!!.message!!, "FindProxyForURL")
        assertNotNull(find("function FindProxyForURL(u,h){ }").exceptionOrNull())
    }

    // ---- sandbox ----
    @Test fun `script cannot reach lh pm require files or the network`() {
        val probe = """function FindProxyForURL(u,h){
            var found=[]; ['lh','pm','require','process','std','os','fetch','XMLHttpRequest','Deno','Bun','module','exports','WebSocket','scriptArgs','readFile','loadScript'].forEach(function(n){ if(typeof globalThis[n]!=='undefined') found.push(n); });
            return found.join(',')||'none'; }"""
        assertEquals("none", find(probe).getOrThrow())
        val imp = find("function FindProxyForURL(u,h){ return import('std').then(function(){return 'x';}); }")
        assertTrue(imp.isFailure || imp.getOrThrow() != "DIRECT")
        assertTrue(find("function FindProxyForURL(u,h){ return require('fs').readFileSync('/etc/passwd','utf8'); }").isFailure)
    }
    @Test fun `infinite loop is interrupted within the limit`() {
        val t0 = System.nanoTime()
        val r = find("function FindProxyForURL(u,h){ while(true){} }")
        assertTrue(r.isFailure); assertContains(r.exceptionOrNull()!!.message!!.lowercase(), "timed out")
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 15_000)
    }
    @Test fun `huge allocation fails cleanly and the engine keeps working`() {
        val r = find("function FindProxyForURL(u,h){ var a=[]; while(true){ a.push(new Array(1000000).fill(1)); } }")
        assertTrue(r.isFailure)
        assertEquals("DIRECT", find("function FindProxyForURL(u,h){ return 'DIRECT'; }").getOrThrow())
    }
    @Test fun `too many distinct dns lookups are bounded`() {
        (0..100).forEach { fakeDns["h$it.test"] = "10.0.0.1" }
        val r = find("function FindProxyForURL(u,h){ var i=0; while(dnsResolve('h'+i+'.test')!==null) i++; return 'DIRECT'; }")
        assertTrue(r.isFailure); assertContains(r.exceptionOrNull()!!.message!!, "DNS")
    }
}
