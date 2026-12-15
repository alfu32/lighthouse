package lh.script.quickjs

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.SegmentAllocator
import java.lang.foreign.StructLayout
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_BOOLEAN
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import lh.nativebridge.NativeLibrary
import lh.nativebridge.NativeLoader
import lh.nativebridge.PlatformKey

/** A QuickJS `JSValue` (16 bytes: 8-byte union + int64 tag) passed by value across FFM. */
internal data class JV(val u: Long, val tag: Long) {
    val tag32: Int get() = tag.toInt()
    val isException get() = tag32 == 6
    val isUndefined get() = tag32 == 3
    val isNull get() = tag32 == 2
    val isString get() = tag32 == -7 || tag32 == -6
    val isObject get() = tag32 == -1

    fun seg(a: SegmentAllocator): MemorySegment = a.allocate(Qjs.JSVALUE).also { it.set(JAVA_LONG, 0, u); it.set(JAVA_LONG, 8, tag) }

    companion object {
        fun of(s: MemorySegment) = JV(s.get(JAVA_LONG, 0), s.get(JAVA_LONG, 8))
        val UNDEFINED = JV(0, 3)
        val NULL = JV(0, 2)
        val EXCEPTION = JV(0, 6)
    }
}

/** Thin binding of the QuickJS-NG C API exported by `libqjs` (see docs/adr/003-quickjs-audit.md). */
internal object Qjs {
    val JSVALUE: StructLayout = MemoryLayout.structLayout(JAVA_LONG.withName("u"), JAVA_LONG.withName("tag"))
    const val EVAL_GLOBAL = 0
    const val PROMISE_PENDING = 0
    const val PROMISE_FULFILLED = 1
    const val PROMISE_REJECTED = 2

    private val linker: Linker = Linker.nativeLinker()
    val libraryName: String = PlatformKey.current().libraryFileName("qjs")

    val library: NativeLibrary by lazy {
        NativeLoader.default.load(libraryName) { lookup ->
            val v = lookup.find("JS_GetVersion").orElseThrow { IllegalStateException("libqjs lacks JS_GetVersion; unsupported build") }
            val ver = (linker.downcallHandle(v, FunctionDescriptor.of(ADDRESS)).invoke() as MemorySegment).reinterpret(64).getString(0)
            check(ver.isNotBlank()) { "libqjs returned an empty version" }
        }
    }

    val available: Boolean by lazy { NativeLoader.default.isBundled(libraryName) }

    private val lookup: SymbolLookup get() = library.lookup

    private val traceCall: MethodHandle by lazy {
        MethodHandles.lookup().findStatic(Trace::class.java, "call", MethodType.methodType(Void.TYPE, String::class.java))
    }

    private fun h(name: String, fd: FunctionDescriptor): MethodHandle {
        val mh = linker.downcallHandle(lookup.find(name).orElseThrow { IllegalStateException("libqjs symbol missing: $name") }, fd)
        // With -Dlh.trace set, log the symbol name before every downcall (crash attribution; see Trace).
        return if (Trace.on()) MethodHandles.foldArguments(mh, MethodHandles.insertArguments(traceCall, 0, name)) else mh
    }

    private val NewRuntime by lazy { h("JS_NewRuntime", FunctionDescriptor.of(ADDRESS)) }
    private val FreeRuntime by lazy { h("JS_FreeRuntime", FunctionDescriptor.ofVoid(ADDRESS)) }
    private val SetMemoryLimit by lazy { h("JS_SetMemoryLimit", FunctionDescriptor.ofVoid(ADDRESS, JAVA_LONG)) }
    private val SetMaxStackSize by lazy { h("JS_SetMaxStackSize", FunctionDescriptor.ofVoid(ADDRESS, JAVA_LONG)) }
    private val SetInterruptHandler by lazy { h("JS_SetInterruptHandler", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, ADDRESS)) }
    private val RunGC by lazy { h("JS_RunGC", FunctionDescriptor.ofVoid(ADDRESS)) }
    private val NewContext by lazy { h("JS_NewContext", FunctionDescriptor.of(ADDRESS, ADDRESS)) }
    private val FreeContext by lazy { h("JS_FreeContext", FunctionDescriptor.ofVoid(ADDRESS)) }
    private val Eval by lazy { h("JS_Eval", FunctionDescriptor.of(JSVALUE, ADDRESS, ADDRESS, JAVA_LONG, ADDRESS, JAVA_INT)) }
    private val FreeValue by lazy { h("JS_FreeValue", FunctionDescriptor.ofVoid(ADDRESS, JSVALUE)) }
    private val DupValue by lazy { h("JS_DupValue", FunctionDescriptor.of(JSVALUE, ADDRESS, JSVALUE)) }
    private val GetException by lazy { h("JS_GetException", FunctionDescriptor.of(JSVALUE, ADDRESS)) }
    private val ToCStringLen2 by lazy { h("JS_ToCStringLen2", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, JSVALUE, JAVA_BOOLEAN)) }
    private val FreeCString by lazy { h("JS_FreeCString", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS)) }
    private val NewStringLen by lazy { h("JS_NewStringLen", FunctionDescriptor.of(JSVALUE, ADDRESS, ADDRESS, JAVA_LONG)) }
    private val GetGlobalObject by lazy { h("JS_GetGlobalObject", FunctionDescriptor.of(JSVALUE, ADDRESS)) }
    private val SetPropertyStr by lazy { h("JS_SetPropertyStr", FunctionDescriptor.of(JAVA_INT, ADDRESS, JSVALUE, ADDRESS, JSVALUE)) }
    private val GetPropertyStr by lazy { h("JS_GetPropertyStr", FunctionDescriptor.of(JSVALUE, ADDRESS, JSVALUE, ADDRESS)) }
    private val NewCFunctionData by lazy { h("JS_NewCFunctionData", FunctionDescriptor.of(JSVALUE, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS)) }
    private val NewPromiseCapability by lazy { h("JS_NewPromiseCapability", FunctionDescriptor.of(JSVALUE, ADDRESS, ADDRESS)) }
    private val Call by lazy { h("JS_Call", FunctionDescriptor.of(JSVALUE, ADDRESS, JSVALUE, JSVALUE, JAVA_INT, ADDRESS)) }
    private val ExecutePendingJob by lazy { h("JS_ExecutePendingJob", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS)) }
    private val PromiseState by lazy { h("JS_PromiseState", FunctionDescriptor.of(JAVA_INT, ADDRESS, JSVALUE)) }
    private val PromiseResult by lazy { h("JS_PromiseResult", FunctionDescriptor.of(JSVALUE, ADDRESS, JSVALUE)) }
    private val JSONStringify by lazy { h("JS_JSONStringify", FunctionDescriptor.of(JSVALUE, ADDRESS, JSVALUE, JSVALUE, JSVALUE)) }
    private val ParseJSON by lazy { h("JS_ParseJSON", FunctionDescriptor.of(JSVALUE, ADDRESS, ADDRESS, JAVA_LONG, ADDRESS)) }
    private val NewError by lazy { h("JS_NewError", FunctionDescriptor.of(JSVALUE, ADDRESS)) }
    private val Throw by lazy { h("JS_Throw", FunctionDescriptor.of(JSVALUE, ADDRESS, JSVALUE)) }

    // ---- runtime / context
    fun newRuntime(): MemorySegment = NewRuntime.invoke() as MemorySegment
    fun freeRuntime(rt: MemorySegment) { FreeRuntime.invoke(rt) }
    fun setMemoryLimit(rt: MemorySegment, bytes: Long) { SetMemoryLimit.invoke(rt, bytes) }
    fun setMaxStackSize(rt: MemorySegment, bytes: Long) { SetMaxStackSize.invoke(rt, bytes) }
    fun setInterruptHandler(rt: MemorySegment, cb: MemorySegment, opaque: MemorySegment) { SetInterruptHandler.invoke(rt, cb, opaque) }
    fun runGc(rt: MemorySegment) { RunGC.invoke(rt) }
    fun newContext(rt: MemorySegment): MemorySegment = NewContext.invoke(rt) as MemorySegment
    fun freeContext(ctx: MemorySegment) { FreeContext.invoke(ctx) }

    // ---- values
    fun eval(ctx: MemorySegment, a: SegmentAllocator, src: String, file: String, flags: Int = EVAL_GLOBAL): JV {
        val bytes = src.toByteArray(Charsets.UTF_8)
        val buf = a.allocate(bytes.size + 1L)
        MemorySegment.copy(bytes, 0, buf, JAVA_BYTE, 0, bytes.size)
        buf.set(JAVA_BYTE, bytes.size.toLong(), 0)
        return JV.of(Eval.invoke(a, ctx, buf, bytes.size.toLong(), a.allocateFrom(file), flags) as MemorySegment)
    }

    fun free(ctx: MemorySegment, a: SegmentAllocator, v: JV) { FreeValue.invoke(ctx, v.seg(a)) }
    fun dup(ctx: MemorySegment, a: SegmentAllocator, v: JV): JV = JV.of(DupValue.invoke(a, ctx, v.seg(a)) as MemorySegment)
    fun exception(ctx: MemorySegment, a: SegmentAllocator): JV = JV.of(GetException.invoke(a, ctx) as MemorySegment)
    fun global(ctx: MemorySegment, a: SegmentAllocator): JV = JV.of(GetGlobalObject.invoke(a, ctx) as MemorySegment)

    /** Reads any JS value as UTF-8 text through `ToString` (null if the engine could not convert). */
    fun toKString(ctx: MemorySegment, a: SegmentAllocator, v: JV): String? {
        val lenSeg = a.allocate(JAVA_LONG)
        val p = ToCStringLen2.invoke(ctx, lenSeg, v.seg(a), false) as MemorySegment
        if (p.address() == 0L) return null
        return try {
            val len = lenSeg.get(JAVA_LONG, 0)
            String(p.reinterpret(len).toArray(JAVA_BYTE), Charsets.UTF_8)
        } finally {
            FreeCString.invoke(ctx, p)
        }
    }

    fun newString(ctx: MemorySegment, a: SegmentAllocator, s: String): JV {
        val bytes = s.toByteArray(Charsets.UTF_8)
        val buf = a.allocate(maxOf(1L, bytes.size.toLong()))
        MemorySegment.copy(bytes, 0, buf, JAVA_BYTE, 0, bytes.size)
        return JV.of(NewStringLen.invoke(a, ctx, buf, bytes.size.toLong()) as MemorySegment)
    }

    /** Takes ownership of [value]. */
    fun setProperty(ctx: MemorySegment, a: SegmentAllocator, obj: JV, name: String, value: JV): Int =
        SetPropertyStr.invoke(ctx, obj.seg(a), a.allocateFrom(name), value.seg(a)) as Int

    fun getProperty(ctx: MemorySegment, a: SegmentAllocator, obj: JV, name: String): JV =
        JV.of(GetPropertyStr.invoke(a, ctx, obj.seg(a), a.allocateFrom(name)) as MemorySegment)

    fun newCFunctionData(ctx: MemorySegment, a: SegmentAllocator, stub: MemorySegment, length: Int, magic: Int): JV =
        JV.of(NewCFunctionData.invoke(a, ctx, stub, length, magic, 0, MemorySegment.NULL) as MemorySegment)

    /** Returns (promise, resolve, reject); all three are owned references. */
    fun newPromiseCapability(ctx: MemorySegment, a: SegmentAllocator): Triple<JV, JV, JV> {
        val funcs = a.allocate(32)
        val promise = JV.of(NewPromiseCapability.invoke(a, ctx, funcs) as MemorySegment)
        if (Trace.on()) Trace.t("RET JS_NewPromiseCapability")
        return Triple(promise, JV(funcs.get(JAVA_LONG, 0), funcs.get(JAVA_LONG, 8)), JV(funcs.get(JAVA_LONG, 16), funcs.get(JAVA_LONG, 24)))
    }

    /** Calls [fn] with [args] (borrowed); returns an owned result (may be the exception marker). */
    fun call(ctx: MemorySegment, a: SegmentAllocator, fn: JV, thisVal: JV, args: List<JV>): JV {
        val argv = a.allocate(16L * maxOf(1, args.size))
        args.forEachIndexed { i, v -> argv.set(JAVA_LONG, 16L * i, v.u); argv.set(JAVA_LONG, 16L * i + 8, v.tag) }
        return JV.of(Call.invoke(a, ctx, fn.seg(a), thisVal.seg(a), args.size, argv) as MemorySegment)
    }

    /** Runs one pending microtask. >0 ran a job, 0 none left, <0 a job threw (exception is in the returned ctx). */
    fun executePendingJob(rt: MemorySegment, a: SegmentAllocator): Pair<Int, MemorySegment?> {
        val pctx = a.allocate(ADDRESS)
        val r = ExecutePendingJob.invoke(rt, pctx) as Int
        return r to (if (r < 0) pctx.get(ADDRESS, 0) else null)
    }

    fun promiseState(ctx: MemorySegment, a: SegmentAllocator, v: JV): Int = PromiseState.invoke(ctx, v.seg(a)) as Int
    fun promiseResult(ctx: MemorySegment, a: SegmentAllocator, v: JV): JV = JV.of(PromiseResult.invoke(a, ctx, v.seg(a)) as MemorySegment)
    fun jsonStringify(ctx: MemorySegment, a: SegmentAllocator, v: JV): JV =
        JV.of(JSONStringify.invoke(a, ctx, v.seg(a), JV.UNDEFINED.seg(a), JV.UNDEFINED.seg(a)) as MemorySegment)

    fun parseJson(ctx: MemorySegment, a: SegmentAllocator, json: String): JV {
        val bytes = json.toByteArray(Charsets.UTF_8)
        val buf = a.allocate(bytes.size + 1L)
        MemorySegment.copy(bytes, 0, buf, JAVA_BYTE, 0, bytes.size)
        buf.set(JAVA_BYTE, bytes.size.toLong(), 0)
        return JV.of(ParseJSON.invoke(a, ctx, buf, bytes.size.toLong(), a.allocateFrom("<json>")) as MemorySegment)
    }

    /** Throws a JS `Error(message)` and returns the exception marker for a C-function return. */
    fun throwError(ctx: MemorySegment, a: SegmentAllocator, message: String): JV {
        val err = JV.of(NewError.invoke(a, ctx) as MemorySegment)
        setProperty(ctx, a, err, "message", newString(ctx, a, message))
        return JV.of(Throw.invoke(a, ctx, err.seg(a)) as MemorySegment)
    }

    // ---- upcall stubs (shared by all runtimes; dispatch by context address / opaque id)
    val cfunctionDataStub: MemorySegment by lazy {
        val mh = MethodHandles.lookup().findStatic(
            Callbacks::class.java, "cfunctionData",
            MethodType.methodType(MemorySegment::class.java, MemorySegment::class.java, MemorySegment::class.java, Int::class.javaPrimitiveType, MemorySegment::class.java, Int::class.javaPrimitiveType, MemorySegment::class.java),
        )
        linker.upcallStub(mh, FunctionDescriptor.of(JSVALUE, ADDRESS, JSVALUE, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS), Arena.global())
    }

    val interruptStub: MemorySegment by lazy {
        val mh = MethodHandles.lookup().findStatic(
            Callbacks::class.java, "interrupt",
            MethodType.methodType(Int::class.javaPrimitiveType, MemorySegment::class.java, MemorySegment::class.java),
        )
        linker.upcallStub(mh, FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS), Arena.global())
    }
}
