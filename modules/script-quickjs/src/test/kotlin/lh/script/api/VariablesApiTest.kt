package lh.script.api

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The `variables` API (FR-JS-14): one store, seven layers, eager expansion, absolute dotted accessors. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class VariablesApiTest {
    @BeforeAll fun natives() = Fixtures.requireNatives()

    private fun m(vararg p: Pair<String, String>): Map<String, JsonElement> = p.associate { (k, v) -> k to JsonPrimitive(v) }

    private fun ctx(layers: VariableLayers, phase: ScriptPhase = ScriptPhase.POST): ScriptContext =
        Fixtures.post().copy(layers = layers).let { if (phase == ScriptPhase.PRE) Fixtures.pre().copy(layers = layers) else it }

    private fun run(script: String, layers: VariableLayers = VariableLayers(), compat: Set<Compat> = emptySet(), session: ScriptSession? = null, phase: ScriptPhase = ScriptPhase.POST): ScriptOutcome {
        val c = ctx(layers, phase)
        val o = runBlocking { (session ?: Fixtures.session(compat)).run(script, c, trusted = true) }
        assertTrue(o.ok, "script failed: ${o.error} | console=${o.console} | unhandled=${o.unhandledErrors}")
        o.tests.filter { !it.passed && !it.skipped }.let { assertTrue(it.isEmpty(), "failed tests: $it") }
        return o
    }

    private fun change(o: ScriptOutcome, scope: VariableScope, key: String) = o.changes.singleOrNull { it.scope == scope && it.key == key }

    // ------------------------------------------------------------------ reads
    @Test fun precedenceIsGlobalToIterationAndEveryScopeCanBeReadAlone() {
        val l = VariableLayers(
            global = m("x" to "g"), collection = m("x" to "c"), environment = m("x" to "e"), folder = m("x" to "f"),
            request = m("x" to "r"), runtime = m("x" to "rt"), iteration = m("x" to "it"),
        )
        run("""
            lh.test('winner is iteration data', () => lh.expect(variables.get('x')).to.equal('it'));
            const each = { global: 'g', collection: 'c', environment: 'e', folder: 'f', request: 'r', runtime: 'rt', iteration: 'it' };
            for (const [s, v] of Object.entries(each)) lh.test('scope ' + s, () => lh.expect(variables.get('x', { scope: s })).to.equal(v));
            lh.test('aliases', () => {
              lh.expect(variables.get('x', { scope: 'env' })).to.equal('e');
              lh.expect(variables.get('x', { scope: 'local' })).to.equal('rt');
              lh.expect(variables.get('x', { scope: 'iterationData' })).to.equal('it');
              lh.expect(variables.get('x', { scope: 'data' })).to.equal('it');
              lh.expect(variables.get('x', 'collection')).to.equal('c');
            });
            lh.test('unknown scope is an error', () => lh.expect(() => variables.get('x', { scope: 'nope' })).to.throw(/unknown scope/));
            lh.test('has and undefined', () => { lh.expect(variables.has('x')).to.be.true; lh.expect(variables.has('nope')).to.be.false; lh.expect(variables.get('nope')).to.be.undefined; });
        """, l)
    }

    @Test fun valuesAreExpandedAgainstTheFinalContextAndRawIsAvailable() {
        val l = VariableLayers(
            collection = m("base" to "{{host}}/api", "host" to "collection.test"),
            environment = m("host" to "env.test", "label" to "[{{base}}]"),
            request = m("host" to "request.test"),
        )
        run("""
            lh.test('collection var sees the final host (request wins)', () => lh.expect(variables.get('base')).to.equal('request.test/api'));
            lh.test('chains expand', () => lh.expect(variables.get('label')).to.equal('[request.test/api]'));
            lh.test('raw keeps the definition', () => lh.expect(variables.getRaw('base')).to.equal('{{host}}/api'));
            lh.test('a shadowed definition is expanded against the final context too', () => lh.expect(variables.get('base', { scope: 'collection' })).to.equal('request.test/api'));
            lh.test('where', () => {
              const w = variables.where('host');
              lh.expect(w.scope).to.equal('request'); lh.expect(w.shadows).to.eql(['collection', 'environment']);
            });
        """, l)
    }

    @Test fun dottedAccessorsAndScopeNodesLikeTheYamlEditors() {
        // service: { name: orders, url: "{{baseUrl}}/{{service.name}}" }   auth.token.header / value
        val l = VariableLayers(
            environment = m("baseUrl" to "https://api.test"),
            folder = m("service.name" to "orders", "service.url" to "{{baseUrl}}/{{service.name}}", "auth.token.header" to "Authorization", "auth.token.value" to "Bearer abc", "pageSize" to "25"),
        )
        run("""
            lh.test('leaf by absolute name', () => lh.expect(variables.get('service.name')).to.equal('orders'));
            lh.test('leaf expands references to other dotted names', () => lh.expect(variables.get('service.url')).to.equal('https://api.test/orders'));
            lh.test('a scope node returns a nested object', () => lh.expect(variables.get('service')).to.eql({ name: 'orders', url: 'https://api.test/orders' }));
            lh.test('deeper node', () => lh.expect(variables.get('auth.token')).to.eql({ header: 'Authorization', value: 'Bearer abc' }));
            lh.test('the whole tree', () => lh.expect(variables.get('auth')).to.eql({ token: { header: 'Authorization', value: 'Bearer abc' } }));
            lh.test('has works for nodes', () => { lh.expect(variables.has('auth.token')).to.be.true; lh.expect(variables.has('auth.nope')).to.be.false; });
            lh.test('all() is flat', () => lh.expect(variables.all({ scope: 'folder' })).to.eql({ 'service.name': 'orders', 'service.url': 'https://api.test/orders', 'auth.token.header': 'Authorization', 'auth.token.value': 'Bearer abc', pageSize: '25' }));
            lh.test('expand with dotted names', () => lh.expect(variables.expand('{{service.name}}:{{pageSize}}')).to.equal('orders:25'));
        """, l)
    }

    @Test fun expandKeepsUnresolvedReferencesAndDiagnosticsReportThem() {
        val l = VariableLayers(collection = m("a" to "{{missing}}-x", "ok" to "fine"))
        run("""
            lh.test('unresolved stays verbatim', () => lh.expect(variables.expand('{{ok}} {{nope}} {{ a }}')).to.equal('fine {{nope}} {{missing}}-x'));
            lh.test('get leaves it too', () => lh.expect(variables.get('a')).to.equal('{{missing}}-x'));
            lh.test('diagnostics', () => lh.expect(variables.diagnostics()).to.deep.include({ name: 'a', scope: 'collection', kind: 'unresolved', ref: 'missing' }));
            lh.test('expand ignores non-strings', () => lh.expect(variables.expand(5)).to.equal(5));
        """, l)
    }

    @Test fun cyclesThrowANamedErrorButNeverBreakOtherReads() {
        val l = VariableLayers(runtime = m("a" to "{{b}}", "b" to "{{a}}", "fine" to "yes", "self" to "{{self}}"))
        run("""
            lh.test('cycle error names the path', () => {
              let msg = ''; try { variables.get('a'); } catch (e) { msg = e.message; }
              lh.expect(msg).to.match(/cyclic reference/); lh.expect(msg).to.match(/a -> b -> a|b -> a -> b/);
            });
            lh.test('self reference', () => lh.expect(() => variables.get('self')).to.throw(/self -> self/));
            lh.test('unrelated reads work', () => lh.expect(variables.get('fine')).to.equal('yes'));
            lh.test('expand and all do not throw', () => { variables.expand('{{a}}'); lh.expect(variables.all().fine).to.equal('yes'); });
            lh.test('diagnostics flag the cycle', () => lh.expect(variables.diagnostics().filter(d => d.kind === 'cyclic').map(d => d.name)).to.include.members(['a', 'b', 'self']));
        """, l)
    }

    @Test fun dynamicVariablesArePinnedAndHostPinnedValuesWin() {
        val l = VariableLayers(runtime = m("id" to "{{${'$'}guid}}", "t" to "{{${'$'}timestamp}}"), dynamic = mapOf("${'$'}timestamp" to "1700000000"))
        run("""
            lh.test('one guid for every use in the run', () => {
              const a = variables.get('id'), b = variables.get('id'), c = variables.expand('{{${'$'}guid}}');
              lh.expect(a).to.equal(b); lh.expect(a).to.equal(c); lh.expect(a).to.match(/^[0-9a-f-]{36}${'$'}/);
            });
            lh.test('host pinned value', () => lh.expect(variables.get('t')).to.equal('1700000000'));
        """, l)
    }

    // ------------------------------------------------------------------ writes
    @Test fun setWritesToRuntimeByDefaultStringifiesAndDependentsReEvaluate() {
        val l = VariableLayers(collection = m("base" to "{{host}}/api"), environment = m("host" to "env.test"))
        val o = run("""
            lh.test('before', () => lh.expect(variables.get('base')).to.equal('env.test/api'));
            variables.set('host', 'rt.test');
            lh.test('dependents re-evaluate after a write', () => lh.expect(variables.get('base')).to.equal('rt.test/api'));
            variables.set('n', 42); variables.set('flag', true); variables.set('nothing', null);
            lh.test('stringified', () => { lh.expect(variables.get('n')).to.equal('42'); lh.expect(variables.get('flag')).to.equal('true'); lh.expect(variables.get('nothing')).to.equal(''); });
            lh.test('undefined is refused', () => lh.expect(() => variables.set('x', undefined)).to.throw(/value is required/));
            lh.test('a blank accessor is refused', () => lh.expect(() => variables.set('', 'x')).to.throw(/accessor/));
            variables.unset('host');
            lh.test('unset reveals the lower scope again', () => lh.expect(variables.get('base')).to.equal('env.test/api'));
        """, l)
        assertEquals(JsonPrimitive("42"), change(o, VariableScope.LOCAL, "n")!!.value)
        assertNull(change(o, VariableScope.LOCAL, "host"), "a set followed by an unset is not a net change")
        assertEquals(JsonPrimitive("true"), change(o, VariableScope.LOCAL, "flag")!!.value)
    }

    @Test fun setWithAScopeWritesThatLayerAndObjectsFlattenToDottedLeaves() {
        val o = run("""
            variables.set('token', 'abc', { scope: 'env' });
            variables.set('service', { name: 'orders', limits: { rps: 5, burst: 10 }, tags: ['a', 'b'] }, { scope: 'collection' });
            variables.set('page', '3', { scope: 'folder' });
            variables.set('only', 'me', { scope: 'request' });
            variables.set('shared', 'g', { scope: 'global' });
            lh.test('read back by absolute names', () => {
              lh.expect(variables.get('service.limits.rps')).to.equal('5');
              lh.expect(variables.get('service.tags')).to.equal('["a","b"]');
              lh.expect(variables.get('service')).to.eql({ name: 'orders', limits: { rps: '5', burst: '10' }, tags: '["a","b"]' });
              lh.expect(variables.get('token', { scope: 'env' })).to.equal('abc');
              lh.expect(variables.get('token', { scope: 'runtime' })).to.be.undefined;
            });
            variables.set('service', { name: 'billing' }, { scope: 'collection' });
            lh.test('setting an object replaces the whole subtree', () => { lh.expect(variables.has('service.limits.rps')).to.be.false; lh.expect(variables.get('service.name')).to.equal('billing'); });
        """)
        val byKey = o.changes.associateBy { it.scope to it.key }
        assertEquals(JsonPrimitive("abc"), byKey[VariableScope.ENVIRONMENT to "token"]!!.value)
        assertEquals(JsonPrimitive("billing"), byKey[VariableScope.COLLECTION to "service.name"]!!.value)
        assertNull(byKey[VariableScope.COLLECTION to "service.limits.rps"], "replaced subtree leaves are not reported")
        assertEquals(JsonPrimitive("3"), byKey[VariableScope.FOLDER to "page"]!!.value)
        assertEquals(JsonPrimitive("me"), byKey[VariableScope.REQUEST to "only"]!!.value)
        assertEquals(JsonPrimitive("g"), byKey[VariableScope.GLOBAL to "shared"]!!.value)
    }

    @Test fun unsetAndDeletionsAreReportedWhenTheVariableExistedBefore() {
        val l = VariableLayers(environment = m("old" to "1", "keep" to "2", "tree.a" to "x", "tree.b" to "y"))
        val o = run("""
            variables.unset('old', { scope: 'env' }); variables.unset('tree', { scope: 'env' });
            lh.test('gone', () => { lh.expect(variables.has('old')).to.be.false; lh.expect(variables.has('tree')).to.be.false; lh.expect(variables.get('keep')).to.equal('2'); });
        """, l)
        assertTrue(change(o, VariableScope.ENVIRONMENT, "old")!!.deleted)
        assertTrue(change(o, VariableScope.ENVIRONMENT, "tree.a")!!.deleted)
        assertTrue(change(o, VariableScope.ENVIRONMENT, "tree.b")!!.deleted)
        assertNull(change(o, VariableScope.ENVIRONMENT, "keep"), "unchanged variables are not reported")
    }

    @Test fun secretWritesAreFlaggedInTheChangeLogAndKeepTheirFlagWhenOverwritten() {
        val l = VariableLayers(environment = m("apiKey" to "k1"), secrets = mapOf("environment" to listOf("apiKey")))
        val o = run("""
            variables.set('session', 's3cr3t', { secret: true });
            variables.set('apiKey', 'k2', { scope: 'environment' });   // overwriting a secret keeps it secret
            variables.set('plain', 'p');
        """, l)
        assertTrue(change(o, VariableScope.LOCAL, "session")!!.secret)
        assertTrue(change(o, VariableScope.ENVIRONMENT, "apiKey")!!.secret)
        assertFalse(change(o, VariableScope.LOCAL, "plain")!!.secret)
        assertTrue("session" in o.layers!!.secrets.getValue("runtime"))
    }

    @Test fun variablesSetInOneScriptAreVisibleToTheNextScriptThroughTheLayers() {
        val session = Fixtures.session()
        val first = runBlocking { session.run("variables.set('a', '1'); variables.set('b', 'two', { scope: 'folder' })", ctx(VariableLayers(environment = m("e" to "E"))), trusted = true) }
        assertTrue(first.ok, first.error.toString())
        val second = runBlocking {
            session.run("lh.test('carried', () => { lh.expect(variables.get('a')).to.equal('1'); lh.expect(variables.get('b', { scope: 'folder' })).to.equal('two'); lh.expect(variables.get('e')).to.equal('E'); }); variables.set('c', '3');", ctx(first.layers!!), trusted = true)
        }
        assertTrue(second.ok && second.allPassed, second.error.toString() + second.tests)
        assertEquals(listOf("c"), second.changes.map { it.key }, "only what the second script changed")
    }

    // ------------------------------------------------------------------ deferred externals (kp:, .env, process.env)
    @Test fun externalReferencesStayPlaceholdersUntilResolvedAndAreLookedUpOnce() {
        val calls = AtomicInteger()
        val resolver = ExternalResolver { name -> calls.incrementAndGet(); if (name == "kp:Bank/Login#Password") "p@ss" else null }
        val session = ScriptSession(Fixtures.engine, SessionOptions(externals = resolver))
        val l = VariableLayers(environment = m("pw" to "{{kp:Bank/Login#Password}}", "header" to "Basic {{pw}}"), externals = listOf("kp:Bank/Login#Password"))
        run("""
            lh.test('sync reads never resolve (no vault unlock)', () => {
              lh.expect(variables.get('pw')).to.equal('{{kp:Bank/Login#Password}}');
              lh.expect(variables.expand('x {{pw}}')).to.equal('x {{kp:Bank/Login#Password}}');
              lh.expect(variables.diagnostics()).to.deep.include({ name: 'pw', scope: 'environment', kind: 'deferred', ref: 'kp:Bank/Login#Password' });
            });
            lh.test('resolve', async () => { lh.expect(await variables.resolve('pw')).to.equal('p@ss'); lh.expect(await variables.resolve('header')).to.equal('Basic p@ss'); });
            lh.test('expandAsync', async () => lh.expect(await variables.expandAsync('[{{pw}}] [{{nope}}]')).to.equal('[p@ss] [{{nope}}]'));
        """, l, session = session)
        assertEquals(2, calls.get(), "one lookup for kp:... and one for the unknown name, each memoized for the run")
    }

    @Test fun nothingIsLookedUpWhenTheScriptOnlyReadsPlainVariables() {
        val calls = AtomicInteger()
        val session = ScriptSession(Fixtures.engine, SessionOptions(externals = ExternalResolver { calls.incrementAndGet(); "x" }))
        run("lh.test('plain', () => lh.expect(variables.get('a')).to.equal('1'))", VariableLayers(environment = m("a" to "1", "secret" to "{{kp:A#B}}"), externals = listOf("kp:A#B")), session = session)
        assertEquals(0, calls.get())
    }

    // ------------------------------------------------------------------ legacy surface = views over the same store
    @Test fun legacyApisAreViewsOverTheSameStore() {
        val l = VariableLayers(
            global = m("g" to "G"), collection = m("c" to "C"), environment = m("host" to "h.test", "url" to "https://{{host}}/v1"),
            folder = m("fold" to "F"), request = m("req" to "R"),
        )
        val o = run("""
            lh.test('pm and variables agree', () => {
              lh.expect(pm.environment.get('url')).to.equal('https://h.test/v1');
              lh.expect(pm.environment.get('url')).to.equal(variables.get('url', { scope: 'env' }));
              lh.expect(pm.collectionVariables.get('c')).to.equal(variables.get('c', { scope: 'collection' }));
              lh.expect(pm.globals.get('g')).to.equal('G');
              lh.expect(pm.variables.get('fold')).to.equal('F');           // folder and request variables are visible, too
              lh.expect(bru.getEnvVar('url')).to.equal('https://h.test/v1');
              lh.expect(bru.getVar('req')).to.equal('R');
              lh.expect(lh.variables.get('host')).to.equal('h.test');
              lh.expect(lh.vars.get('host')).to.equal('h.test');
            });
            pm.environment.set('viaPm', 'x'); bru.setEnvVar('viaBru', 'y'); lh.environment.set('viaLh', 'z');
            pm.variables.set('rt', 1);
            lh.test('writes through the shims are reads of the API', () => {
              lh.expect(variables.get('viaPm', { scope: 'env' })).to.equal('x'); lh.expect(variables.get('viaBru', { scope: 'env' })).to.equal('y'); lh.expect(variables.get('viaLh', { scope: 'environment' })).to.equal('z');
              lh.expect(variables.get('rt', { scope: 'runtime' })).to.equal(1);    // the legacy setters keep the JS type inside the run
            });
            variables.set('viaApi', 'v', { scope: 'env' });
            lh.test('and the other way round', () => { lh.expect(pm.environment.get('viaApi')).to.equal('v'); lh.expect(bru.getEnvVar('viaApi')).to.equal('v'); lh.expect(pm.environment.toObject().viaApi).to.equal('v'); });
        """, l, compat = setOf(Compat.PM, Compat.BRU))
        assertEquals(JsonPrimitive("x"), change(o, VariableScope.ENVIRONMENT, "viaPm")!!.value)
        assertEquals(JsonPrimitive("y"), change(o, VariableScope.ENVIRONMENT, "viaBru")!!.value)
        assertEquals(JsonPrimitive("v"), change(o, VariableScope.ENVIRONMENT, "viaApi")!!.value)
        assertNotNull(change(o, VariableScope.LOCAL, "rt"))
    }

    @Test fun variablesIsAGlobalButAScriptMayShadowItAndUntrustedScriptsNeverTouchIt() {
        run("""
            const variables = { get: () => 'mine' };
            lh.test('shadowing is plain JS', () => lh.expect(variables.get('x')).to.equal('mine'));
            lh.test('lh.vars is still the API', () => lh.expect(lh.vars.has('x')).to.be.false);
        """)
        val untrusted = runBlocking { Fixtures.session().run("variables.set('pwn', '1')", ctx(VariableLayers()), trusted = false) }
        assertTrue(untrusted.skippedUntrusted); assertTrue(untrusted.changes.isEmpty())
    }

    // ------------------------------------------------------------------ performance
    @Test fun tenThousandVariablesAreReadInConstantTimePerCallAfterTheFirstExpansion() {
        val vars = HashMap<String, JsonElement>()
        vars["base"] = JsonPrimitive("https://api.test")
        for (i in 0 until 10_000) vars["v$i"] = JsonPrimitive("{{base}}/item/$i")
        val o = run("""
            const t0 = Date.now(); let n = 0;
            for (let i = 0; i < 10000; i++) n += variables.get('v' + i).length;
            const first = Date.now() - t0;
            const t1 = Date.now();
            for (let r = 0; r < 5; r++) for (let i = 0; i < 10000; i++) n += variables.get('v' + i).length;
            const again = Date.now() - t1;
            lh.test('values are right', () => lh.expect(variables.get('v9999')).to.equal('https://api.test/item/9999'));
            lh.test('first pass is fast enough', () => lh.expect(first).to.be.below(5000));
            lh.test('50k memoized reads are fast', () => lh.expect(again).to.be.below(5000));
            variables.set('probe', String(first) + ',' + String(again));
        """, VariableLayers(collection = vars))
        val (first, again) = (change(o, VariableScope.LOCAL, "probe")!!.value as JsonPrimitive).content.split(",").map { it.toLong() }
        println("variables.get x10k: first=${first}ms, 5x10k memoized=${again}ms")
    }
}
