package lh.script.quickjs

import java.io.File
import java.io.FileOutputStream
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SegmentAllocator
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import kotlin.system.exitProcess
import kotlinx.coroutines.runBlocking
import lh.nativebridge.NativeLoader
import lh.nativebridge.PlatformKey
import lh.script.HostFunction
import lh.script.ScriptInput
import lh.script.ScriptLimits

/** Upcall targets used only by the smoke scenarios (kept apart from production callbacks on purpose). */
object SmokeCallbacks {
    @JvmField var intrCalls = 0
    @JvmField var intrAfter = 3

    @JvmStatic
    fun intr(rt: MemorySegment, opaque: MemorySegment): Int {
        intrCalls++
        if (intrCalls == 1) NativeSmoke.p("interrupt handler first call (rt=0x${rt.address().toString(16)})")
        return if (intrCalls >= intrAfter) 1 else 0
    }

    @JvmStatic
    fun cfn(ctx: MemorySegment, thisVal: MemorySegment, argc: Int, argv: MemorySegment, magic: Int, data: MemorySegment): MemorySegment {
        NativeSmoke.p("callback entered: argc=$argc magic=$magic")
        val a = Arena.ofAuto()
        val arg0 = if (argc > 0) Qjs.toKString(ctx, a, JV.of(argv.reinterpret(16L * argc).asSlice(0, 16))) else null
        NativeSmoke.p("callback arg0=$arg0")
        return Qjs.newString(ctx, a, "from-callback").seg(a)
    }
}

/**
 * Stage-by-stage native smoke test: every FFM call is logged (stdout + fsynced file) BEFORE and AFTER it
 * runs, so a native crash is attributable to one call. One scenario per JVM: `NativeSmoke <scenario>`.
 */
object NativeSmoke {
    private val logFile: File? = System.getProperty("lh.smoke.log")?.let(::File)
    private val linker = Linker.nativeLinker()
    private val GC_EVERY = if (System.getProperty("lh.smoke.gc") == "true") 50 else 0

    val scenarios = listOf(
        "env", "version", "runtime", "eval", "eval-bigstack", "interrupt", "callback", "promise",
        "memlimit", "stack", "engine-basic", "engine-hostfn", "engine-timeout", "engine-memory", "engine-stack",
        "soak-plain", "soak-host", "soak-host2",
        // Same engine test class as Gradle runs, replayed in a child JVM. Suffixes: -notrace (no lh.trace wrapper), -c1 (C1 only), -xint (interpreter only).
        "crash-native", "crash-java", "crash-after-engine", "crash-after-engine-java", "junit-engine", "junit-engine-notrace", "junit-engine-notrace-c1", "junit-engine-notrace-xint", "soak-host2-notrace",
        // Gradle test executor conditions: -Xmx512m -ea, tiny heap (frequent GC), and explicit System.gc() every 50 runs.
        "junit-engine-notrace-xmx512", "soak-host2-notrace-xmx512", "soak-host2-notrace-xmx64", "soak-host2-notrace-gc", "soak-host2-notrace-xmx64-gc",
    )

    fun p(msg: String) {
        println("[smoke] $msg"); System.out.flush()
        logFile?.let { f -> FileOutputStream(f, true).use { it.write("$msg\n".toByteArray()); it.fd.sync() } }
    }

    private inline fun <T> stage(name: String, f: () -> T): T {
        p("BEGIN $name"); val r = f(); p("END   $name"); return r
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val sc = (args.firstOrNull() ?: "env")
        p("scenario=$sc os=${System.getProperty("os.name")} arch=${System.getProperty("os.arch")} java=${System.getProperty("java.version")} MALLOC_PERTURB_=${System.getenv("MALLOC_PERTURB_")} LD_PRELOAD=${System.getenv("LD_PRELOAD")}")
        try { run(sc); p("SCENARIO $sc PASSED"); exitProcess(0) }
        catch (t: Throwable) { p("SCENARIO $sc FAILED: $t"); t.printStackTrace(System.out); exitProcess(1) }
    }

    private fun run(scenario: String) = when (val sc = scenario.substringBefore("-notrace").substringBefore("-c1").substringBefore("-xint").substringBefore("-xmx").substringBefore("-gc").let { if (scenario.startsWith("soak-host2")) "soak-host2" else it }) {
        "env" -> env()
        "version" -> version()
        "runtime" -> rtctx(0) { _, _, _ -> p("runtime/context created and about to be freed") }
        "eval" -> rtctx(0) { rt, ctx, a -> evalChecks(rt, ctx, a) }
        "eval-bigstack" -> rtctx(16) { rt, ctx, a -> evalChecks(rt, ctx, a) }
        "interrupt" -> rtctx(16) { rt, ctx, a -> interrupt(rt, ctx, a) }
        "callback" -> rtctx(16) { _, ctx, a -> callback(ctx, a) }
        "promise" -> rtctx(16) { rt, ctx, a -> promise(rt, ctx, a) }
        "memlimit" -> rtctx(16) { rt, ctx, a -> memlimit(rt, ctx, a) }
        "stack" -> rtctx(16) { rt, ctx, a -> stack(rt, ctx, a) }
        "engine-basic" -> engine("1+1") { r -> check(r.ok && r.resultJson == "2") { "unexpected ${r.errorMessage}" } }
        "engine-hostfn" -> engine("(async()=>{ return await h.echo('x') })()", host = true) { r -> check(r.ok && r.resultJson == "\"x\"") { "unexpected ${r.resultJson} ${r.errorMessage}" } }
        "engine-timeout" -> engine("while(true){}", ScriptLimits(timeoutMs = 300)) { r -> check(!r.ok && r.errorMessage!!.contains("timed out")) { "unexpected ${r.errorMessage}" } }
        "engine-memory" -> engine("const a=[]; while(true) a.push(new Array(100000).fill(1));", ScriptLimits(heapBytes = 16L shl 20, timeoutMs = 20_000)) { r -> check(!r.ok && r.errorMessage!!.lowercase().contains("memory")) { "unexpected ${r.errorMessage}" } }
        "engine-stack" -> engine("function f(){return f()+1} f()") { r -> check(!r.ok && r.errorMessage!!.lowercase().contains("stack")) { "unexpected ${r.errorMessage}" } }
        "soak-plain" -> soak(pool = 1, runs = 3000, host = false)
        "soak-host" -> soak(pool = 1, runs = 1500, host = true)
        "soak-host2" -> soak(pool = 2, runs = 1500, host = true)
        "junit-engine" -> junitEngine()
        // Deliberate faults: calibrate whether HotSpot's crash handler reports an AV inside the DLL / in Java on this runner.
        "crash-native" -> { p("about to call JS_NewPromiseCapability(ctx=0x10)"); Qjs.newPromiseCapability(MemorySegment.ofAddress(0x10), Arena.global()); p("UNREACHABLE: survived bad native call") }
        "crash-after-engine", "crash-after-engine-java" -> {
            // Does real engine activity displace HotSpot's unhandled-exception filter (=> no hs_err, exit code 0xC0000005)?
            val f0 = Win.filterOwner(); p("UEF before engine: $f0")
            soak(pool = 2, runs = 300, host = true)
            val f1 = Win.filterOwner(); p("UEF after engine soak: $f1 (changed=${f0 != f1})")
            if (sc == "crash-after-engine") { p("now: bad native call"); Qjs.newPromiseCapability(MemorySegment.ofAddress(0x10), Arena.global()) }
            else { p("now: bad Java read"); MemorySegment.ofAddress(0x10).reinterpret(8).get(java.lang.foreign.ValueLayout.JAVA_LONG, 0) }
            p("UNREACHABLE")
        }
        "crash-java" -> { p("about to read address 0x10"); MemorySegment.ofAddress(0x10).reinterpret(8).get(java.lang.foreign.ValueLayout.JAVA_LONG, 0); p("UNREACHABLE") }
        else -> error("unknown scenario $sc")
    }

    // ------------------------------------------------------------------ scenarios

    private fun env() {
        val key = PlatformKey.current()
        p("platformKey=$key lib=${Qjs.libraryName} javaHome=${System.getProperty("java.home")} vm=${System.getProperty("java.vm.name")}")
        p("cacheDirs=${NativeLoader.default.cacheDirs}")
        val (bytes, sha) = stage("bundled bytes") { NativeLoader.default.bundled(Qjs.libraryName) }
        p("bundled size=${bytes.size} sha256=$sha  PE header magic=${bytes.take(2).map { it.toInt().toChar() }.joinToString("")}")
        val ex = stage("extract") { NativeLoader.default.extract(Qjs.libraryName) }
        p("extracted path=${ex.path} exists=${ex.path.toFile().exists()} size=${ex.path.toFile().length()} reused=${ex.reused}")
        val lib = stage("load (SymbolLookup.libraryLookup + ABI probe)") { Qjs.library }
        val names = listOf(
            "JS_GetVersion", "JS_NewRuntime", "JS_FreeRuntime", "JS_SetMemoryLimit", "JS_SetMaxStackSize", "JS_SetInterruptHandler", "JS_RunGC",
            "JS_NewContext", "JS_FreeContext", "JS_Eval", "JS_FreeValue", "JS_DupValue", "JS_GetException", "JS_ToCStringLen2", "JS_FreeCString",
            "JS_NewStringLen", "JS_GetGlobalObject", "JS_SetPropertyStr", "JS_GetPropertyStr", "JS_NewCFunctionData", "JS_NewPromiseCapability",
            "JS_Call", "JS_ExecutePendingJob", "JS_PromiseState", "JS_PromiseResult", "JS_JSONStringify", "JS_ParseJSON", "JS_NewError", "JS_Throw",
        )
        val missing = names.filter { lib.lookup.find(it).isEmpty }
        p("symbols: ${names.size - missing.size}/${names.size} present; missing=$missing")
        check(missing.isEmpty()) { "missing exports: $missing" }
    }

    private fun version() {
        val lib = Qjs.library
        val addr = lib.lookup.find("JS_GetVersion").orElseThrow()
        val mh = stage("downcallHandle JS_GetVersion") { linker.downcallHandle(addr, FunctionDescriptor.of(ADDRESS)) }
        val v = stage("call JS_GetVersion") { (mh.invoke() as MemorySegment).reinterpret(64).getString(0) }
        p("version=$v")
    }

    /** Creates runtime + context on a thread with [stackMb] stack (0 = default JVM stack), runs [body], frees everything. */
    private fun rtctx(stackMb: Long, body: (MemorySegment, MemorySegment, SegmentAllocator) -> Unit) {
        var failure: Throwable? = null
        val work = Runnable {
            try {
                p("thread=${Thread.currentThread().name} requestedStackMb=$stackMb")
                val arena = Arena.ofConfined()
                val rt = stage("JS_NewRuntime") { Qjs.newRuntime() }
                check(rt.address() != 0L) { "JS_NewRuntime returned NULL" }
                p("rt=0x${rt.address().toString(16)}")
                stage("JS_SetMemoryLimit(256MB)") { Qjs.setMemoryLimit(rt, 256L shl 20) }
                stage("JS_SetMaxStackSize(1MB)") { Qjs.setMaxStackSize(rt, 1L shl 20) }
                val ctx = stage("JS_NewContext") { Qjs.newContext(rt) }
                check(ctx.address() != 0L) { "JS_NewContext returned NULL" }
                try { body(rt, ctx, arena) }
                finally {
                    stage("JS_FreeContext") { Qjs.freeContext(ctx) }
                    stage("JS_RunGC") { Qjs.runGc(rt) }
                    stage("JS_FreeRuntime") { Qjs.freeRuntime(rt) }
                    arena.close()
                }
            } catch (t: Throwable) { failure = t }
        }
        if (stackMb == 0L) work.run() else Thread(null, work, "smoke-${stackMb}mb", stackMb shl 20).also { it.start(); it.join() }
        failure?.let { throw it }
    }

    private fun evalChecks(rt: MemorySegment, ctx: MemorySegment, a: SegmentAllocator) {
        val v = stage("JS_Eval(1+1)") { Qjs.eval(ctx, a, "1+1", "smoke.js") }
        p("value u=${v.u} tag=${v.tag32} isException=${v.isException}")
        check(!v.isException && v.u.toInt() == 2) { "1+1 did not return int 2" }
        val s = stage("JS_ToCStringLen2(1+1)") { Qjs.toKString(ctx, a, v) }
        p("string=$s"); check(s == "2")
        stage("JS_FreeValue(int)") { Qjs.free(ctx, a, v) }
        val o = stage("JS_Eval(object literal)") { Qjs.eval(ctx, a, "({a:[1,2,'x'],u:'héllo'})", "smoke.js") }
        val j = stage("JS_JSONStringify") { Qjs.jsonStringify(ctx, a, o) }
        p("json=${Qjs.toKString(ctx, a, j)}")
        stage("JS_FreeValue(json)") { Qjs.free(ctx, a, j) }
        stage("JS_FreeValue(object)") { Qjs.free(ctx, a, o) }
        val e = stage("JS_Eval(syntax error)") { Qjs.eval(ctx, a, "let x = ;", "bad.js") }
        check(e.isException) { "syntax error did not yield exception marker (tag=${e.tag32})" }
        val ex = stage("JS_GetException") { Qjs.exception(ctx, a) }
        val msg = stage("JS_GetPropertyStr(message)") { Qjs.getProperty(ctx, a, ex, "message") }
        p("exception message=${Qjs.toKString(ctx, a, msg)}")
        stage("JS_FreeValue(message)") { Qjs.free(ctx, a, msg) }
        stage("JS_FreeValue(exception)") { Qjs.free(ctx, a, ex) }
        val g = stage("JS_GetGlobalObject") { Qjs.global(ctx, a) }
        val str = stage("JS_NewStringLen") { Qjs.newString(ctx, a, "héllo 日本語") }
        stage("JS_SetPropertyStr(global.s)") { Qjs.setProperty(ctx, a, g, "s", str) }
        stage("JS_FreeValue(global)") { Qjs.free(ctx, a, g) }
        val r = stage("JS_Eval(s.length)") { Qjs.eval(ctx, a, "s.length", "smoke.js") }
        p("s.length=${r.u.toInt()}"); Qjs.free(ctx, a, r)
    }

    private fun interrupt(rt: MemorySegment, ctx: MemorySegment, a: SegmentAllocator) {
        val mh = MethodHandles.lookup().findStatic(SmokeCallbacks::class.java, "intr", MethodType.methodType(Int::class.javaPrimitiveType, MemorySegment::class.java, MemorySegment::class.java))
        val stub = stage("upcallStub(interrupt)") { linker.upcallStub(mh, FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS), Arena.global()) }
        SmokeCallbacks.intrAfter = 3
        stage("JS_SetInterruptHandler") { Qjs.setInterruptHandler(rt, stub, MemorySegment.NULL) }
        val v = stage("JS_Eval(while(true){})") { Qjs.eval(ctx, a, "while(true){}", "loop.js") }
        p("handler calls=${SmokeCallbacks.intrCalls} isException=${v.isException}")
        check(v.isException && SmokeCallbacks.intrCalls >= 3)
        Qjs.free(ctx, a, Qjs.exception(ctx, a))
    }

    private fun callback(ctx: MemorySegment, a: SegmentAllocator) {
        val mh = MethodHandles.lookup().findStatic(
            SmokeCallbacks::class.java, "cfn",
            MethodType.methodType(MemorySegment::class.java, MemorySegment::class.java, MemorySegment::class.java, Int::class.javaPrimitiveType, MemorySegment::class.java, Int::class.javaPrimitiveType, MemorySegment::class.java),
        )
        val stub = stage("upcallStub(cfunctionData, returns JSValue by value)") {
            linker.upcallStub(mh, FunctionDescriptor.of(Qjs.JSVALUE, ADDRESS, Qjs.JSVALUE, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS), Arena.global())
        }
        val f = stage("JS_NewCFunctionData") { Qjs.newCFunctionData(ctx, a, stub, 1, 7) }
        val g = Qjs.global(ctx, a)
        stage("JS_SetPropertyStr(hostf)") { Qjs.setProperty(ctx, a, g, "hostf", f) }
        Qjs.free(ctx, a, g)
        val r = stage("JS_Eval(hostf('x') + '!')") { Qjs.eval(ctx, a, "hostf('x') + '!'", "cb.js") }
        check(!r.isException) { "callback script threw: ${Qjs.toKString(ctx, a, Qjs.exception(ctx, a))}" }
        val s = Qjs.toKString(ctx, a, r); p("result=$s"); Qjs.free(ctx, a, r)
        check(s == "from-callback!")
    }

    private fun promise(rt: MemorySegment, ctx: MemorySegment, a: SegmentAllocator) {
        val (pr, resolve, reject) = stage("JS_NewPromiseCapability") { Qjs.newPromiseCapability(ctx, a) }
        p("state(before)=${Qjs.promiseState(ctx, a, pr)}")
        val arg = Qjs.newString(ctx, a, "done")
        val cr = stage("JS_Call(resolve)") { Qjs.call(ctx, a, resolve, JV.UNDEFINED, listOf(arg)) }
        Qjs.free(ctx, a, cr); Qjs.free(ctx, a, arg)
        p("state(after)=${Qjs.promiseState(ctx, a, pr)}")
        val res = Qjs.promiseResult(ctx, a, pr); p("result=${Qjs.toKString(ctx, a, res)}")
        Qjs.free(ctx, a, res); Qjs.free(ctx, a, pr); Qjs.free(ctx, a, resolve); Qjs.free(ctx, a, reject)
        val v = stage("JS_Eval(Promise.resolve(5).then(x=>x*2))") { Qjs.eval(ctx, a, "Promise.resolve(5).then(x=>x*2)", "p.js") }
        var jobs = 0
        stage("JS_ExecutePendingJob loop") { while (Qjs.executePendingJob(rt, a).first > 0) jobs++ }
        val pv = Qjs.promiseResult(ctx, a, v); p("jobs=$jobs result=${Qjs.toKString(ctx, a, pv)}")
        Qjs.free(ctx, a, pv); Qjs.free(ctx, a, v)
    }

    private fun memlimit(rt: MemorySegment, ctx: MemorySegment, a: SegmentAllocator) {
        stage("JS_SetMemoryLimit(16MB)") { Qjs.setMemoryLimit(rt, 16L shl 20) }
        val v = stage("JS_Eval(allocate until OOM)") { Qjs.eval(ctx, a, "const a=[]; while(true) a.push(new Array(100000).fill(1));", "mem.js") }
        check(v.isException)
        val ex = Qjs.exception(ctx, a); p("exception=${Qjs.toKString(ctx, a, ex)}"); Qjs.free(ctx, a, ex)
        Qjs.setMemoryLimit(rt, 256L shl 20)
    }

    private fun stack(rt: MemorySegment, ctx: MemorySegment, a: SegmentAllocator) {
        val v = stage("JS_Eval(infinite recursion, maxStack=1MB)") { Qjs.eval(ctx, a, "function f(){return f()+1} f()", "rec.js") }
        check(v.isException)
        val ex = Qjs.exception(ctx, a); p("exception=${Qjs.toKString(ctx, a, ex)}"); Qjs.free(ctx, a, ex)
    }

    /** Many sequential runs on a fresh engine; progress is logged every 100 runs so a crash shows how far it got. */
    private fun soak(pool: Int, runs: Int, host: Boolean) {
        val e = QuickJsScriptEngine(pool)
        try {
            if (host) e.registerHostFunction("id", HostFunction { it })
            runBlocking {
                for (i in 0 until runs) {
                    if (Trace.on()) Trace.t("SOAK iteration $i")
                    if (i % 100 == 0) p("soak iteration $i/$runs pool=$pool host=$host")
                    if (GC_EVERY > 0 && i % GC_EVERY == 0) System.gc()
                    val src = if (host) "(async () => { const o = {i: $i, d: new Array(50).fill('x')}; return (await id(o.i))[0] })()" else "[$i, 1+1][0]"
                    val r = e.run(ScriptInput(src, "soak.js"))
                    check(r.ok && r.resultJson == "$i") { "run $i: ok=${r.ok} json=${r.resultJson} err=${r.errorMessage}" }
                }
            }
            p("soak finished $runs runs")
        } finally { e.close() }
    }

    /** Windows only: identifies which module owns the process-wide unhandled-exception filter (HotSpot's should own it). */
    private object Win {
        private val k32 by lazy { SymbolLookup.libraryLookup("kernel32", Arena.global()) }
        private val l = Linker.nativeLinker()
        private val setUef by lazy { l.downcallHandle(k32.find("SetUnhandledExceptionFilter").get(), FunctionDescriptor.of(ADDRESS, ADDRESS)) }
        private val getModEx by lazy { l.downcallHandle(k32.find("GetModuleHandleExW").get(), FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, ADDRESS)) }
        private val getModName by lazy { l.downcallHandle(k32.find("GetModuleFileNameW").get(), FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT)) }
        fun filterOwner(): String {
            if (!System.getProperty("os.name").lowercase().startsWith("windows")) return "n/a"
            val prev = setUef.invoke(MemorySegment.NULL) as MemorySegment      // read ...
            setUef.invoke(prev)                                                 // ... and restore
            if (prev.address() == 0L) return "NULL (no filter installed)"
            Arena.ofConfined().use { a ->
                val hmod = a.allocate(8); val name = a.allocate(1040)
                val ok = getModEx.invoke(0x4 or 0x2, prev, hmod) as Int       // FROM_ADDRESS | UNCHANGED_REFCOUNT
                if (ok == 0) return "0x${prev.address().toString(16)} (module lookup failed)"
                val n = getModName.invoke(hmod.get(ADDRESS, 0), name, 520) as Int
                return "0x${prev.address().toString(16)} in " + (0 until n).map { name.get(java.lang.foreign.ValueLayout.JAVA_CHAR, it * 2L) }.joinToString("")
            }
        }
    }

    private fun junitEngine() {
        val request = org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder.request()
            .selectors(org.junit.platform.engine.discovery.DiscoverySelectors.selectClass(QuickJsScriptEngineTest::class.java)).build()
        var failed = 0
        val listener = object : org.junit.platform.launcher.TestExecutionListener {
            override fun executionStarted(id: org.junit.platform.launcher.TestIdentifier) { if (id.isTest) p("TEST START ${id.displayName}") }
            override fun executionFinished(id: org.junit.platform.launcher.TestIdentifier, r: org.junit.platform.engine.TestExecutionResult) {
                if (id.isTest) { p("TEST END   ${id.displayName} ${r.status}"); if (r.status != org.junit.platform.engine.TestExecutionResult.Status.SUCCESSFUL) failed++ }
            }
        }
        org.junit.platform.launcher.core.LauncherFactory.create().execute(request, listener)
        check(failed == 0) { "$failed engine test(s) failed" }
    }

    private fun engine(src: String, limits: ScriptLimits = ScriptLimits(), host: Boolean = false, verify: (lh.script.ScriptResult) -> Unit) {
        val e = stage("QuickJsScriptEngine(1)") { QuickJsScriptEngine(1) }
        try {
            if (host) e.registerHostFunction("h.echo", HostFunction { args -> args.removePrefix("[").removeSuffix("]") })
            val r = stage("engine.run") { runBlocking { e.run(ScriptInput(src, "smoke.js", "{}", limits)) } }
            p("result ok=${r.ok} json=${r.resultJson} error=${r.errorMessage}")
            verify(r)
        } finally { stage("engine.close") { e.close() } }
    }
}
