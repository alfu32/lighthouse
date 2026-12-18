package lh.script.quickjs

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import lh.script.HostFunction
import lh.script.ScriptInput
import lh.script.ScriptLimits
import lh.script.ScriptResult
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class QuickJsScriptEngineTest {
    @BeforeAll fun requireNatives() {
        assumeTrue(QuickJsScriptEngine.isAvailable(), "libqjs not bundled for this platform (set -Plh.quickjs.jar)")
    }

    private fun <T> withEngine(pool: Int = 1, block: suspend kotlinx.coroutines.CoroutineScope.(QuickJsScriptEngine) -> T): T =
        QuickJsScriptEngine(pool).use { e -> runBlocking { block(e) } }

    private fun ScriptResult.assertOk(json: String?) { assertTrue(ok, "expected ok but got error: $errorMessage\n$stack"); assertEquals(json, resultJson) }
    private suspend fun QuickJsScriptEngine.eval(src: String, bindings: String = "{}", limits: ScriptLimits = ScriptLimits()) =
        run(ScriptInput(src, "test.js", bindings, limits))

    @Test fun evaluatesExpressionsToJson() = withEngine { e ->
        e.eval("1 + 2").assertOk("3")
        e.eval("({a: 1, b: [true, null, 'x']})").assertOk("""{"a":1,"b":[true,null,"x"]}""")
        e.eval("'héllo 日本語 🎉'").assertOk("\"héllo 日本語 🎉\"")
        e.eval("undefined").assertOk(null)
        e.eval("(function(){})").assertOk(null)
    }

    @Test fun capturesConsoleOutput() = withEngine { e ->
        val r = e.eval("console.log('a', 1, {x: 2}); console.warn('careful'); console.error('bad'); 7")
        r.assertOk("7")
        assertEquals(listOf("a 1 {\"x\":2}", "[warn] careful", "[error] bad"), r.console)
    }

    @Test fun consoleRendersObjectsErrorsAndFormatSpecifiersSensibly() = withEngine { e ->
        val r = e.eval("""
            console.log({a: 1, nested: {b: [1, 2]}});
            console.log('%s is %d years and %i, %f, %j %%', 'Ann', 42.5, 7.9, '1.5', {k: 1}, 'rest', {z: 1});
            console.log(new Error('boom'));
            console.log(null, undefined, true, 12n, [1, 'a']);
            const c = {name: 'c'}; c.self = c; console.log(c);
            console.log('100% sure', 'x');
            console.log('%s', 'only');
            console.log(() => 1);
            7
        """.trimIndent())
        r.assertOk("7")
        assertEquals(
            listOf(
                "{\"a\":1,\"nested\":{\"b\":[1,2]}}",
                "Ann is 42.5 years and 7, 1.5, {\"k\":1} % rest {\"z\":1}",
                "Error: boom",
                "null undefined true 12n [1,\"a\"]",
                "{\"name\":\"c\",\"self\":\"[Circular]\"}",
                "100% sure x",
                "only",
                "() => 1",
            ),
            r.console,
        )
        assertFalse(r.console.any { "[object Object]" in it })
    }

    @Test fun bindingsAreVisibleAsObjectAndGlobals() = withEngine { e ->
        e.eval("bindings.env + ':' + env + ':' + n", """{"env":"dev","n":5}""").assertOk("\"dev:dev:5\"")
        val bad = e.eval("1", "{not json")
        assertFalse(bad.ok); assertContains(bad.errorMessage!!, "invalid bindings")
    }

    @Test fun syntaxErrorsAreReportedWithLocation() = withEngine { e ->
        val r = e.eval("let x = ;")
        assertFalse(r.ok)
        assertContains(r.errorMessage!!, "SyntaxError")
        assertNotNull(r.stack); assertContains(r.stack!!, "test.js")
    }

    @Test fun runtimeErrorsCarryNameMessageAndStack() = withEngine { e ->
        val r = e.eval("function boom(){ throw new TypeError('nope'); }\nboom();")
        assertFalse(r.ok)
        assertEquals("TypeError: nope", r.errorMessage)
        assertContains(r.stack!!, "boom"); assertContains(r.stack!!, "test.js:1")
        val s = e.eval("throw 'plain string'")
        assertFalse(s.ok); assertEquals("plain string", s.errorMessage)
    }

    @Test fun eachRunGetsAFreshContext() = withEngine { e ->
        e.eval("globalThis.leak = 42; leak").assertOk("42")
        e.eval("typeof leak").assertOk("\"undefined\"")
    }

    @Test fun infiniteLoopIsInterruptedAndEngineStaysUsable() = withEngine { e ->
        val t0 = System.nanoTime()
        val r = e.eval("while (true) {}", limits = ScriptLimits(timeoutMs = 300))
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertFalse(r.ok); assertContains(r.errorMessage!!, "timed out after 300 ms")
        assertTrue(ms < 3000, "interrupt took $ms ms")
        e.eval("40 + 2").assertOk("42")
    }

    @Test fun memoryLimitIsEnforced() = withEngine { e ->
        val r = e.eval("const a = []; while (true) a.push(new Array(100000).fill(1));", limits = ScriptLimits(heapBytes = 16L shl 20, timeoutMs = 20_000))
        assertFalse(r.ok); assertContains(r.errorMessage!!.lowercase(), "memory")
        e.eval("'still alive'").assertOk("\"still alive\"")
    }

    @Test fun stackOverflowIsAnErrorNotACrash() = withEngine { e ->
        val r = e.eval("function f(){ return f() + 1 } f()")
        assertFalse(r.ok); assertContains(r.errorMessage!!.lowercase(), "stack")
        e.eval("1").assertOk("1")
    }

    @Test fun promisesAndAsyncAwaitResolve() = withEngine { e ->
        e.eval("(async () => { const a = await Promise.resolve(20); return a + 22 })()").assertOk("42")
        e.eval("Promise.resolve(1).then(x => x + 1)").assertOk("2")
        val rej = e.eval("(async () => { throw new RangeError('late') })()")
        assertFalse(rej.ok); assertEquals("RangeError: late", rej.errorMessage)
        val never = e.eval("new Promise(() => {})")
        assertFalse(never.ok); assertContains(never.errorMessage!!, "never settles")
    }

    @Test fun hostFunctionsAreAsyncAndJsonBased() = withEngine { e ->
        e.registerHostFunction("math.add", HostFunction { args -> delay(30); val (a, b) = Regex("-?\\d+").findAll(args).map { it.value.toInt() }.toList(); "${a + b}" })
        e.registerHostFunction("util.nothing", HostFunction { "" })
        e.registerHostFunction("util.fail", HostFunction { error("kaboom") })
        e.eval("(async () => ({ sum: await math.add(2, 3), nil: await util.nothing() }))()").assertOk("""{"sum":5}""")
        e.eval("(async () => { try { await util.fail() } catch (err) { return err.message } })()").assertOk("\"kaboom\"")
        val unknown = e.eval("typeof missing.fn")
        assertFalse(unknown.ok)
    }

    @Test fun fireAndForgetHostCallsAreAwaitedBeforeFinishing() = withEngine { e ->
        val done = CompletableDeferred<String>()
        e.registerHostFunction("side.effect", HostFunction { delay(50); done.complete("ran"); "" })
        e.eval("side.effect(); 1").assertOk("1")
        assertEquals("ran", withTimeout(2000) { done.await() })
    }

    @Test fun hostCallsCountAgainstTheTimeout() = withEngine { e ->
        e.registerHostFunction("slow", HostFunction { delay(5000); "" })
        val r = e.eval("(async () => { await slow(); return 1 })()", limits = ScriptLimits(timeoutMs = 300))
        assertFalse(r.ok); assertContains(r.errorMessage!!, "timed out")
        e.eval("2").assertOk("2")
    }

    @Test fun hostFunctionNamesAreValidated() = withEngine { e ->
        runCatching { e.registerHostFunction("a.__proto__.x", HostFunction { "" }) }.also { assertTrue(it.isFailure) }
        runCatching { e.registerHostFunction("bad name", HostFunction { "" }) }.also { assertTrue(it.isFailure) }
    }

    @Test fun cancellationInterruptsARunningScript() = withEngine { e ->
        val job = launchScript(e)
        delay(200)
        val t0 = System.nanoTime()
        job.cancelAndJoin()
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 3000)
        e.eval("5").assertOk("5") // worker recovered
    }

    private fun kotlinx.coroutines.CoroutineScope.launchScript(e: QuickJsScriptEngine) =
        launch(Dispatchers.Default) { e.eval("while (true) {}", limits = ScriptLimits(timeoutMs = 60_000)) }

    @Test fun poolRunsScriptsInParallel() = withEngine(pool = 4) { e ->
        val t0 = System.nanoTime()
        val rs = (1..8).map { i -> async(Dispatchers.Default) { e.eval("let s = 0; for (let i = 0; i < 2e6; i++) s += i % 7; s + $i") } }.awaitAll()
        rs.forEach { r -> assertTrue(r.ok, r.errorMessage) }
        assertEquals(8, rs.map { it.resultJson }.toSet().size)
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 30_000)
    }

    @Test fun soakManyRunsDoNotLeakOrCrash() = withEngine(pool = 2) { e ->
        e.registerHostFunction("id", HostFunction { it })
        repeat(1500) { i ->
            val r = e.eval("(async () => { const o = {i: $i, d: new Array(50).fill('x')}; return (await id(o.i))[0] })()")
            assertTrue(r.ok, "run $i: ${r.errorMessage}")
            assertEquals("$i", r.resultJson)
        }
    }

    @Test fun doctorReportsLoadedLibrary() {
        val r = QuickJsScriptEngine.doctor()
        assertTrue(r.ok, r.render())
        assertContains(r.render(), Qjs.libraryName)
    }
}
