package lh.netcfg

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import lh.net.PacEvaluator
import lh.script.ScriptEngine
import lh.script.ScriptInput
import lh.script.ScriptLimits
import java.net.InetAddress
import java.time.ZonedDateTime
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** DNS used by `dnsResolve`/`isResolvable`/`isInNet`; null = does not resolve. Injected so tests never touch the network. */
fun interface PacDns { fun resolve(host: String): String? }

/** Real DNS (IPv4 only, like browsers' PAC helpers) with a hard timeout per lookup. */
class SystemPacDns(private val timeoutMs: Long = 1500) : PacDns {
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "pac-dns").apply { isDaemon = true } }
    override fun resolve(host: String): String? {
        val f = pool.submit<String?> { InetAddress.getAllByName(host).firstOrNull { it.address.size == 4 }?.hostAddress }
        return try { f.get(timeoutMs, TimeUnit.MILLISECONDS) } catch (_: Exception) { f.cancel(true); null }
    }
}

/**
 * One PAC script, evaluated in a QuickJS runtime that has nothing but the standard PAC helpers (no `lh`, `pm`, `require`, file or
 * network access: the engine is the raw one, and DNS answers are looked up by the host *between* runs). Limits: 16 MiB heap, 2 s.
 *
 * DNS helpers are synchronous in PAC but host calls into QuickJS are asynchronous, so a lookup that is not cached makes the helper
 * return null and record the name; the host resolves the recorded names and runs the script again (bounded).
 */
class PacScript(
    private val source: String,
    private val engine: ScriptEngine,
    private val dns: PacDns = SystemPacDns(),
    private val localAddress: () -> String = { runCatching { InetAddress.getLocalHost().hostAddress }.getOrDefault("127.0.0.1") },
    private val now: () -> ZonedDateTime = { ZonedDateTime.now() },
    private val log: (String) -> Unit = {},
    private val limits: ScriptLimits = ScriptLimits(timeoutMs = 2_000, heapBytes = 16L shl 20, stackBytes = 512L shl 10),
) : PacEvaluator {
    override fun findProxyForUrl(url: String, host: String): Result<String> = runCatching {
        val cache = LinkedHashMap<String, String?>()
        val myIp by lazy { localAddress() }
        repeat(MAX_ROUNDS) {
            val t = now()
            val bindings = JsonObject(mapOf(
                "url" to JsonPrimitive(url), "host" to JsonPrimitive(host),
                "dns" to JsonObject(cache.mapValues { (_, v) -> if (v == null) JsonNull else JsonPrimitive(v) }),
                "myIp" to JsonPrimitive(myIp),
                "now" to JsonArray(listOf(t.year, t.monthValue - 1, t.dayOfMonth, t.dayOfWeek.value % 7, t.hour, t.minute, t.second).map { JsonPrimitive(it) }),
                "gmt" to JsonArray(now().withZoneSameInstant(java.time.ZoneOffset.UTC).let { g -> listOf(g.year, g.monthValue - 1, g.dayOfMonth, g.dayOfWeek.value % 7, g.hour, g.minute, g.second) }.map { JsonPrimitive(it) }),
            )).toString()
            val r = runBlocking { engine.run(ScriptInput(PRELUDE + "\n" + source + "\n;\n" + EPILOGUE, "pac.js", bindings, limits)) }
            r.console.forEach { log(it) }
            if (!r.ok) error(r.errorMessage ?: "script failed")
            val o = Json.parseToJsonElement(r.resultJson ?: error("script returned nothing")).jsonObject
            val need = o["need"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty().filter { it !in cache }
            if (need.isNotEmpty()) { need.forEach { cache[it] = runCatching { dns.resolve(it) }.getOrNull() }; return@repeat }
            o["err"]?.jsonPrimitive?.contentOrNull?.let { error("FindProxyForURL threw: $it") }
            return@runCatching o["r"]?.jsonPrimitive?.contentOrNull ?: error("FindProxyForURL did not return a string")
        }
        error("too many distinct DNS lookups in the PAC script")
    }

    companion object {
        const val MAX_ROUNDS = 24

        private const val EPILOGUE = """(function(){var r=null,err=null;try{
  if(typeof FindProxyForURL!=='function'){err='the script defines no FindProxyForURL function';}
  else{var v=FindProxyForURL(bindings.url,bindings.host);r=(v===undefined||v===null)?null:String(v);}
}catch(e){err=String((e&&e.message)||e);}
return {r:r,err:err,need:__need};})()"""

        private const val PRELUDE = """
var __need=[];
var __days={SUN:0,MON:1,TUE:2,WED:3,THU:4,FRI:5,SAT:6};
var __mons={JAN:0,FEB:1,MAR:2,APR:3,MAY:4,JUN:5,JUL:6,AUG:7,SEP:8,OCT:9,NOV:10,DEC:11};
function alert(m){console.log('PAC alert: '+String(m));}
function __dns(h){var d=bindings.dns;if(Object.prototype.hasOwnProperty.call(d,h))return d[h];if(__need.indexOf(h)<0)__need.push(h);return null;}
function dnsResolve(h){h=String(h);if(/^\d+\.\d+\.\d+\.\d+${'$'}/.test(h))return h;return __dns(h);}
function isResolvable(h){return dnsResolve(h)!==null;}
function myIpAddress(){return bindings.myIp;}
function isPlainHostName(h){return String(h).indexOf('.')<0;}
function dnsDomainIs(h,d){h=String(h);d=String(d);return h.length>=d.length&&h.substring(h.length-d.length)===d;}
function localHostOrDomainIs(h,hd){h=String(h);hd=String(hd);return h===hd||(h.indexOf('.')<0&&hd.indexOf(h+'.')===0);}
function dnsDomainLevels(h){var m=String(h).match(/\./g);return m?m.length:0;}
function convert_addr(ip){var p=String(ip).split('.');return (((+p[0])*16777216)+((+p[1])*65536)+((+p[2])*256)+(+p[3]));}
function isInNet(h,pat,mask){var ip=dnsResolve(h);if(!ip||!/^\d+\.\d+\.\d+\.\d+${'$'}/.test(ip))return false;
  var a=convert_addr(ip),p=convert_addr(pat),m=convert_addr(mask);return ((a&m)>>>0)===((p&m)>>>0);}
function shExpMatch(s,g){s=String(s);g=String(g);var re='^';for(var i=0;i<g.length;i++){var c=g.charAt(i);
  if(c==='*')re+='.*';else if(c==='?')re+='.';else re+=c.replace(/[.+^${'$'}{}()|\[\]\\\/]/g,'\\${'$'}&');}
  return new RegExp(re+'${'$'}').test(s);}
function __t(gmt){var n=gmt?bindings.gmt:bindings.now;return {y:n[0],mo:n[1],d:n[2],wd:n[3],h:n[4],mi:n[5],s:n[6]};}
function __inRange(cur,a,b){return a<=b?(cur>=a&&cur<=b):(cur>=a||cur<=b);}
function weekdayRange(){var a=[].slice.call(arguments),gmt=false;if(a.length&&String(a[a.length-1]).toUpperCase()==='GMT'){gmt=true;a.pop();}
  var t=__t(gmt),w1=__days[String(a[0]).toUpperCase()],w2=a.length>1?__days[String(a[1]).toUpperCase()]:w1;
  if(w1===undefined||w2===undefined)return false;return __inRange(t.wd,w1,w2);}
function dateRange(){var a=[].slice.call(arguments),gmt=false;if(a.length&&String(a[a.length-1]).toUpperCase()==='GMT'){gmt=true;a.pop();}
  var t=__t(gmt);
  function cls(v){if(typeof v==='string'){var m=__mons[v.toUpperCase()];return m===undefined?null:{k:'mo',v:m};}v=+v;return v>31?{k:'y',v:v}:{k:'d',v:v};}
  var p=a.map(cls);for(var i=0;i<p.length;i++)if(p[i]===null)return false;
  var n=p.length,h1,h2;if(n===1){h1=h2=p;}else if(n%2===0){h1=p.slice(0,n/2);h2=p.slice(n/2);}else return false;
  function key(h,src){var o=[],ks={y:0,mo:1,d:2};var f={};h.forEach(function(x){f[x.k]=true;});
    var v=[];['y','mo','d'].forEach(function(k){if(f[k])v.push(k==='y'?src.y:k==='mo'?src.mo:src.d);});return v.reduce(function(acc,x,i){return acc*10000+x;},0);}
  function hv(h){var v=[];var m={};h.forEach(function(x){m[x.k]=x.v;});['y','mo','d'].forEach(function(k){if(m[k]!==undefined)v.push(m[k]);});return v.reduce(function(acc,x){return acc*10000+x;},0);}
  return __inRange(key(h1,t),hv(h1),hv(h2));}
function timeRange(){var a=[].slice.call(arguments),gmt=false;if(a.length&&String(a[a.length-1]).toUpperCase()==='GMT'){gmt=true;a.pop();}
  var t=__t(gmt),cur=t.h*3600+t.mi*60+t.s,s,e,n=a.length;a=a.map(Number);
  if(n===1){s=a[0]*3600;e=a[0]*3600+3599;}else if(n===2){s=a[0]*3600;e=a[1]*3600+3599;}
  else if(n===4){s=a[0]*3600+a[1]*60;e=a[2]*3600+a[3]*60+59;}else if(n===6){s=a[0]*3600+a[1]*60+a[2];e=a[3]*3600+a[4]*60+a[5];}else return false;
  return __inRange(cur,s,e);}
"""
    }
}
