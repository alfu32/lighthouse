package lh.script.quickjs

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.SegmentAllocator
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import lh.script.HostFunction
import lh.script.ScriptInput
import lh.script.ScriptResult

internal class RunRequest(
    val input: ScriptInput,
    val hostFns: Map<String, HostFunction>,
    val deferred: CompletableDeferred<ScriptResult>,
) {
    val cancelled = AtomicBoolean(false)
}

internal class Completion(val runId: Long, val callId: Long, val result: Result<String>)

private class Pending(val resolve: JV, val reject: JV)

/** Per-run state keyed by JSContext address; touched only from the owning worker thread. */
internal class RunState(val worker: Worker, val ctx: MemorySegment, val hostFns: Map<String, HostFunction>, val runId: Long, val scope: CoroutineScope) {
    val console = ArrayList<String>()
    internal val pending = HashMap<Long, Any>()
    val jobs = ArrayList<Job>()
    var nextCall = 1L

    fun dispatch(a: SegmentAllocator, magic: Int, argc: Int, argv: MemorySegment): JV {
        fun arg(i: Int) = if (i < argc) JV.of(argv.asSlice(16L * i, 16)) else JV.UNDEFINED
        fun str(i: Int) = Qjs.toKString(ctx, a, arg(i)) ?: ""
        return when (magic) {
            MAGIC_LOG -> {
                val level = str(0)
                console += if (level == "log") str(1) else "[$level] ${str(1)}"
                JV.UNDEFINED
            }
            MAGIC_CALL -> hostCall(a, str(0), str(1))
            else -> Qjs.throwError(ctx, a, "unknown native function $magic")
        }
    }

    private fun hostCall(a: SegmentAllocator, name: String, argsJson: String): JV {
        val fn = hostFns[name] ?: return Qjs.throwError(ctx, a, "unknown host function '$name'")
        val (promise, resolve, reject) = Qjs.newPromiseCapability(ctx, a)
        val id = nextCall++
        pending[id] = Pending(resolve, reject)
        val runId = runId
        val w = worker
        jobs += scope.launch {
            val r = try {
                Result.success(fn.call(argsJson))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Result.failure(e)
            }
            w.post(Completion(runId, id, r))
        }
        return promise
    }

    /** Settles the promise of a finished host call. Returns false for stale completions. */
    fun settle(a: SegmentAllocator, c: Completion): Boolean {
        if (c.runId != runId) return false
        val p = pending.remove(c.callId) as? Pending ?: return false
        val (fn, payload) = c.result.fold({ p.resolve to it }, { p.reject to (it.message ?: it.javaClass.simpleName) })
        val s = Qjs.newString(ctx, a, payload)
        Qjs.free(ctx, a, Qjs.call(ctx, a, fn, JV.UNDEFINED, listOf(s)))
        Qjs.free(ctx, a, s)
        Qjs.free(ctx, a, p.resolve)
        Qjs.free(ctx, a, p.reject)
        return true
    }

    fun releasePending(a: SegmentAllocator) {
        pending.values.forEach { (it as Pending).also { p -> Qjs.free(ctx, a, p.resolve); Qjs.free(ctx, a, p.reject) } }
        pending.clear()
        jobs.forEach { it.cancel() }
    }

    companion object {
        const val MAGIC_LOG = 0
        const val MAGIC_CALL = 1
    }
}

internal object Callbacks {
    val runs = ConcurrentHashMap<Long, RunState>()
    val workers = ConcurrentHashMap<Long, Worker>()

    /** `JSCFunctionData` upcall. Must never throw: an exception here would take the JVM down. */
    @JvmStatic
    fun cfunctionData(ctx: MemorySegment, thisVal: MemorySegment, argc: Int, argv: MemorySegment, magic: Int, funcData: MemorySegment): MemorySegment {
        val a = Arena.ofAuto()
        val v = try {
            val st = runs[ctx.address()]
            if (st == null) Qjs.throwError(ctx, a, "no active run for this context")
            else st.dispatch(a, magic, argc, argv.reinterpret(16L * argc))
        } catch (t: Throwable) {
            try { Qjs.throwError(ctx, a, "host error: ${t.message ?: t.javaClass.simpleName}") } catch (_: Throwable) { JV.EXCEPTION }
        }
        return v.seg(a)
    }

    /** `JSInterruptHandler` upcall: non-zero aborts the running script. */
    @JvmStatic
    fun interrupt(rt: MemorySegment, opaque: MemorySegment): Int =
        try { if (workers[opaque.address()]?.shouldInterrupt() == true) 1 else 0 } catch (_: Throwable) { 1 }
}

private const val STACK_RESERVE = 16L shl 20
private const val STACK_PRECOMMIT = 2L shl 20       // > the default QuickJS stack limit (1 MB) plus VM/upcall overhead
private const val TOUCH_FRAME_ESTIMATE = 80L        // bytes per interpreted frame of touchStack, conservative

/** One thread + one JSRuntime (QuickJS is single-threaded per runtime). A fresh JSContext per run. */
internal class Worker(private val scope: CoroutineScope) {
    private val id = IDS.incrementAndGet()
    private val requests = LinkedBlockingQueue<Any>()
    private val completions = LinkedBlockingQueue<Completion>()
    private lateinit var rt: MemorySegment

    @Volatile private var current: RunRequest? = null
    @Volatile private var deadlineNanos = Long.MAX_VALUE
    @Volatile private var timedOut = false
    private val runIds = AtomicLong()

    // Large Java stack so QuickJS' own stack limit (not the JVM guard page) triggers first.
    private val thread = Thread(null, ::loop, "lh-quickjs-$id", STACK_RESERVE).apply { isDaemon = true }

    fun start(): Worker { thread.start(); return this }
    fun submit(r: RunRequest) = requests.put(r)
    fun post(c: Completion) = completions.put(c)
    fun shutdown(joinMillis: Long = 5000) { requests.put(SHUTDOWN); thread.join(joinMillis) }

    fun shouldInterrupt(): Boolean {
        if (current?.cancelled?.get() == true) return true
        if (System.nanoTime() - deadlineNanos > 0) { timedOut = true; return true }
        return false
    }

    /**
     * A thread with a large explicit stack size starts with a small committed stack. On Windows (observed on Server 2025,
     * JDK 25) later growth taken from a VM-internal `__chkstk` probe inside a native->Java upcall can land on reserved
     * memory with no guard page: a plain access violation that the kernel cannot dispatch on the exhausted stack, so the
     * whole JVM dies with 0xC0000005 and no hs_err. Growing the stack once, in small sequential frames, at thread start
     * keeps growth on the normal guard-page path and leaves [STACK_PRECOMMIT] bytes committed. Harmless elsewhere.
     */
    private fun precommitStack() {
        try { touchStack((STACK_PRECOMMIT / TOUCH_FRAME_ESTIMATE).toInt()) } catch (_: Throwable) { /* best effort */ }
    }

    private fun touchStack(depth: Int): Int = if (depth <= 0) 0 else touchStack(depth - 1) + 1

    private fun loop() {
        precommitStack()
        rt = Qjs.newRuntime()
        Callbacks.workers[id] = this
        Qjs.setInterruptHandler(rt, Qjs.interruptStub, MemorySegment.ofAddress(id))
        try {
            while (true) {
                val msg = requests.take()
                if (msg === SHUTDOWN) break
                val req = msg as RunRequest
                val result = try { execute(req) } catch (t: Throwable) { ScriptResult(false, errorMessage = "engine failure: ${t.message ?: t.javaClass.name}") }
                current = null
                req.deferred.complete(result)
            }
        } finally {
            Callbacks.workers.remove(id)
            Qjs.freeRuntime(rt)
        }
    }

    private class Err(val message: String, val stack: String?)

    private fun execute(req: RunRequest): ScriptResult {
        current = req
        timedOut = false
        completions.clear()
        val limits = req.input.limits
        val nanos = limits.timeoutMs.coerceIn(1, Long.MAX_VALUE / 4_000_000) * 1_000_000
        deadlineNanos = System.nanoTime() + nanos
        Qjs.setMemoryLimit(rt, limits.heapBytes)
        Qjs.setMaxStackSize(rt, limits.stackBytes)
        val arena = Arena.ofConfined()
        try {
            return runScript(req, arena)
        } finally {
            arena.close()
            Qjs.runGc(rt)
        }
    }

    private fun runScript(req: RunRequest, a: SegmentAllocator): ScriptResult {
        val ctx = Qjs.newContext(rt)
        if (ctx.address() == 0L) return ScriptResult(false, errorMessage = "could not create JS context (out of memory?)")
        val st = RunState(this, ctx, req.hostFns, runIds.incrementAndGet(), scope)
        Callbacks.runs[ctx.address()] = st
        val toFree = ArrayList<JV>()
        try {
            install(ctx, a, st, req)?.let { return fail(st, it) }
            val v = Qjs.eval(ctx, a, req.input.source, req.input.name)
            if (v.isException) return fail(st, errorOf(ctx, a, Qjs.exception(ctx, a), req))
            toFree += v
            val isPromise = Qjs.promiseState(ctx, a, v) >= 0
            pump(ctx, a, st, req, if (isPromise) v else null)?.let { return fail(st, it) }
            val value: JV = if (isPromise) {
                val r = Qjs.promiseResult(ctx, a, v).also { toFree += it }
                if (Qjs.promiseState(ctx, a, v) == Qjs.PROMISE_REJECTED) return fail(st, errorOf(ctx, a, Qjs.dup(ctx, a, r), req))
                r
            } else v
            if (value.isUndefined) return ok(st, null)
            val s = Qjs.jsonStringify(ctx, a, value)
            if (s.isException) {
                val e = errorOf(ctx, a, Qjs.exception(ctx, a), req)
                return fail(st, Err("Result is not JSON-serializable: ${e.message}", e.stack))
            }
            toFree += s
            return ok(st, if (s.isUndefined) null else Qjs.toKString(ctx, a, s))
        } finally {
            st.releasePending(a)
            toFree.forEach { Qjs.free(ctx, a, it) }
            Callbacks.runs.remove(ctx.address())
            Qjs.freeContext(ctx)
        }
    }

    private fun ok(st: RunState, json: String?) = ScriptResult(true, resultJson = json, console = st.console.toList())
    private fun fail(st: RunState, e: Err) = ScriptResult(false, errorMessage = e.message, stack = e.stack, console = st.console.toList())

    /** Installs natives, bindings and the JS prelude (console + host function wrappers). */
    private fun install(ctx: MemorySegment, a: SegmentAllocator, st: RunState, req: RunRequest): Err? {
        val g = Qjs.global(ctx, a)
        try {
            Qjs.setProperty(ctx, a, g, "__lh_log", Qjs.newCFunctionData(ctx, a, Qjs.cfunctionDataStub, 2, RunState.MAGIC_LOG))
            Qjs.setProperty(ctx, a, g, "__lh_call", Qjs.newCFunctionData(ctx, a, Qjs.cfunctionDataStub, 2, RunState.MAGIC_CALL))
            val b = Qjs.parseJson(ctx, a, req.input.bindingsJson.ifBlank { "{}" })
            if (b.isException) return Err("invalid bindings JSON: ${errorOf(ctx, a, Qjs.exception(ctx, a), req).message}", null)
            Qjs.setProperty(ctx, a, g, "bindings", b)
            val hosts = JsonArray(req.hostFns.keys.sorted().map(::JsonPrimitive)).toString()
            val p = Qjs.eval(ctx, a, PRELUDE.replace("__HOSTS__", hosts), "<lh-prelude>")
            if (p.isException) return Err("prelude failed: ${errorOf(ctx, a, Qjs.exception(ctx, a), req).message}", null)
            Qjs.free(ctx, a, p)
            return null
        } finally {
            Qjs.free(ctx, a, g)
        }
    }

    /**
     * Drives microtasks and host-call completions until [promise] settles (or, without a promise,
     * until no host calls are outstanding). Returns an error, or null.
     */
    private fun pump(ctx: MemorySegment, a: SegmentAllocator, st: RunState, req: RunRequest, promise: JV?): Err? {
        while (true) {
            while (true) {
                val (r, pctx) = Qjs.executePendingJob(rt, a)
                if (r == 0) break
                if (r < 0) return errorOf(pctx ?: ctx, a, Qjs.exception(pctx ?: ctx, a), req)
            }
            if (req.cancelled.get()) return Err("Script execution cancelled", null)
            if (promise != null && Qjs.promiseState(ctx, a, promise) != Qjs.PROMISE_PENDING) return null
            if (st.pending.isEmpty()) {
                return if (promise != null) Err("Script returned a promise that never settles (no pending host calls)", null) else null
            }
            val remaining = deadlineNanos - System.nanoTime()
            val c = if (remaining > 0) completions.poll(minOf(remaining, 50_000_000L), TimeUnit.NANOSECONDS) else null
            if (c != null) { st.settle(a, c); continue }
            if (System.nanoTime() - deadlineNanos > 0) { timedOut = true; return errorOf(ctx, a, JV.UNDEFINED, req) }
        }
    }

    private fun errorOf(ctx: MemorySegment, a: SegmentAllocator, ex: JV, req: RunRequest): Err {
        try {
            if (req.cancelled.get()) return Err("Script execution cancelled", null)
            if (timedOut) return Err("Script execution timed out after ${req.input.limits.timeoutMs} ms", null)
            if (ex.isObject) {
                fun prop(n: String): String? {
                    val v = Qjs.getProperty(ctx, a, ex, n)
                    try { return if (v.isUndefined || v.isNull) null else Qjs.toKString(ctx, a, v) } finally { Qjs.free(ctx, a, v) }
                }
                val name = prop("name"); val msg = prop("message")
                val text = listOfNotNull(name, msg).joinToString(": ").ifBlank { Qjs.toKString(ctx, a, ex) ?: "unknown error" }
                return Err(text, prop("stack"))
            }
            return Err(Qjs.toKString(ctx, a, ex) ?: "unknown error", null)
        } finally {
            Qjs.free(ctx, a, ex)
        }
    }

    private companion object {
        val IDS = AtomicLong()
        val SHUTDOWN = Any()

        const val PRELUDE = """
(function (g) {
  const log = g.__lh_log, call = g.__lh_call;
  delete g.__lh_log; delete g.__lh_call;
  // one argument as text: strings as they are, errors as "Name: message", objects as JSON (circular and BigInt values do not throw)
  const json = v => {
    try { return JSON.stringify(v, (k, x) => typeof x === 'bigint' ? x.toString() + 'n' : x); } catch (e) {}
    const seen = [];
    try { return JSON.stringify(v, (k, x) => { if (typeof x === 'bigint') return x.toString() + 'n'; if (x !== null && typeof x === 'object') { if (seen.includes(x)) return '[Circular]'; seen.push(x); } return x; }); } catch (e) { return String(v); }
  };
  const fmt = v => {
    if (typeof v === 'string') return v;
    if (v instanceof Error) return (v.name || 'Error') + ': ' + v.message;
    if (typeof v === 'bigint') return v.toString() + 'n';
    if (typeof v === 'function' || typeof v === 'symbol' || v === undefined) return String(v);
    const s = json(v);
    return s === undefined ? String(v) : s;
  };
  // printf style first argument (%s %d %i %f %j %o %O %%) as in Node, remaining arguments joined by a space
  const fmtAll = a => {
    if (a.length > 1 && typeof a[0] === 'string' && /%[sdifjoO%]/.test(a[0])) {
      let i = 1;
      const head = a[0].replace(/%([sdifjoO%])/g, (m, c) => {
        if (c === '%') return '%';
        if (i >= a.length) return m;
        const v = a[i++];
        if (c === 's') return fmt(v);
        if (c === 'd') return String(Number(v));
        if (c === 'i') return String(parseInt(v, 10));
        if (c === 'f') return String(parseFloat(v));
        return fmt(v);
      });
      return [head].concat(a.slice(i).map(fmt)).join(' ');
    }
    return a.map(fmt).join(' ');
  };
  const mk = lvl => (...a) => { log(lvl, fmtAll(a)); };
  g.console = { log: mk('log'), info: mk('info'), warn: mk('warn'), error: mk('error'), debug: mk('debug') };
  Object.defineProperty(g.console, '__fmt', { value: fmtAll, enumerable: false });
  for (const name of __HOSTS__) {
    const parts = name.split('.'); let o = g;
    for (let i = 0; i < parts.length - 1; i++) { o = (o[parts[i]] ??= {}); }
    o[parts[parts.length - 1]] = (...a) => call(name, JSON.stringify(a)).then(r => r === '' ? undefined : JSON.parse(r), m => { throw new Error(m); });
  }
  if (g.bindings && typeof g.bindings === 'object') for (const k of Object.keys(g.bindings)) if (!(k in g)) g[k] = g.bindings[k];
})(globalThis);
"""
    }
}
