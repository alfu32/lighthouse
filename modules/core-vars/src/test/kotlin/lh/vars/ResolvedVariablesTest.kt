package lh.vars

import lh.model.KeyValue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** FR-ENV-13: eager, memoized evaluation against the FINAL precedence-resolved context. */
class ResolvedVariablesTest {
    private fun ctx(external: List<ExternalVariableSource> = emptyList(), build: VariableContext.() -> Unit): VariableContext =
        VariableContext(external).apply(build)

    @Test
    fun aLowerPrecedenceVariableSeesAHigherPrecedenceOneThatIsDefinedElsewhere() {
        // collection < environment in precedence, yet the collection value refers to the environment's host
        val f = ctx {
            set(Scope.COLLECTION, "base", "{{host}}/api")
            set(Scope.ENVIRONMENT, "host", "https://env.example")
        }.freeze()
        assertEquals("https://env.example/api", f["base"]!!.value)
        assertEquals("https://env.example/api/x", f.interpolate("{{base}}/x").text)
        assertTrue(f["base"]!!.ok)
    }

    @Test
    fun aRequestLevelOverrideOfAVariableChangesTheValuesThatUseIt() {
        val f = ctx {
            set(Scope.COLLECTION, "base", "{{host}}/api")
            set(Scope.ENVIRONMENT, "host", "https://env.example")
            set(Scope.REQUEST, "host", "https://request.example")
        }.freeze()
        assertEquals("https://request.example/api", f["base"]!!.value, "evaluation uses the final context, not the scope the value was written in")
    }

    @Test
    fun everyValueIsExpandedOnceAndInDependencyOrder() {
        val f = ctx {
            set(Scope.ENVIRONMENT, "c", "{{b}}-c")
            set(Scope.ENVIRONMENT, "b", "{{a}}-b")
            set(Scope.ENVIRONMENT, "a", "a")
        }.freeze()
        assertEquals("a-b-c", f["c"]!!.value)
        assertEquals(mapOf("a" to "a", "b" to "a-b", "c" to "a-b-c"), f.snapshot())
    }

    @Test
    fun dynamicVariablesAreEvaluatedOncePerFrozenViewSoEveryUseSeesTheSameValue() {
        val c = ctx { set(Scope.ENVIRONMENT, "id", "{{\$guid}}") }
        val f = c.freeze()
        val a = f.interpolate("{{\$guid}}|{{\$guid}}|{{id}}|{{id}}").text.split("|")
        assertEquals(1, a.toSet().size, "one value for the whole request run: $a")
        val g = c.freeze().interpolate("{{\$guid}}").text
        assertNotEquals(a[0], g, "a new run (a new freeze) generates a new value")
    }

    @Test
    fun unresolvedAndCyclicReferencesAreDiagnosedAtTheDefinitionAndAtTheUse() {
        val f = ctx {
            set(Scope.ENVIRONMENT, "broken", "x-{{nowhere}}")
            set(Scope.ENVIRONMENT, "p", "{{q}}")
            set(Scope.ENVIRONMENT, "q", "{{p}}")
            set(Scope.ENVIRONMENT, "usesBroken", "[{{broken}}]")
            set(Scope.ENVIRONMENT, "fine", "ok")
        }.freeze()
        assertEquals(setOf("nowhere"), f["broken"]!!.unresolved)
        assertEquals("x-{{nowhere}}", f["broken"]!!.value)
        assertEquals(setOf("nowhere"), f["usesBroken"]!!.unresolved, "a dependent inherits the diagnostic")
        assertTrue(f["p"]!!.cyclic.isNotEmpty() && f["q"]!!.cyclic.isNotEmpty(), "every member of the cycle is flagged")
        assertTrue(f["fine"]!!.ok)
        assertEquals(setOf("broken", "p", "q", "usesBroken"), f.broken.map { it.name }.toSet())
        val use = f.interpolate("{{broken}} {{missing}} {{p}}")
        assertEquals(setOf("nowhere", "missing"), use.unresolved)
        assertTrue(use.cyclic.isNotEmpty())
        assertTrue(use.text.contains("{{missing}}"), "unresolved text stays verbatim")
    }

    @Test
    fun selfReferenceIsACycleNotAnInfiniteLoop() {
        val f = ctx { set(Scope.ENVIRONMENT, "a", "{{a}}!") }.freeze()
        assertEquals(setOf("a"), f["a"]!!.cyclic)
    }

    @Test
    fun secretsFlowIsTrackedAndSecretValuesAreCollectedForRedaction() {
        val f = ctx {
            set(Scope.ENVIRONMENT, "token", "s3cr3t", secret = true)
            set(Scope.ENVIRONMENT, "header", "Bearer {{token}}")
        }.freeze()
        assertEquals(setOf("token"), f["header"]!!.secretsUsed)
        assertEquals(setOf("token"), f.interpolate("{{header}}").secretsUsed)
        assertEquals(setOf("s3cr3t"), f.secretValues())
    }

    @Test
    fun externalReferencesAreDeferredAndNeverTouchedForVariablesNobodyUses() {
        val lookups = AtomicInteger()
        val source = object : ExternalVariableSource {
            override fun lookup(name: String): String? { lookups.incrementAndGet(); return if (name == "kp:Group/Entry#Password") "vault-pw" else null }
            override fun handles(name: String) = name.startsWith("kp:")
        }
        val f = ctx(listOf(source)) {
            set(Scope.ENVIRONMENT, "pw", "{{kp:Group/Entry#Password}}")
            set(Scope.ENVIRONMENT, "auth", "Basic {{pw}}")
            set(Scope.ENVIRONMENT, "unused", "{{kp:Other/Entry#Password}}")
        }.freeze()
        assertEquals(0, lookups.get(), "freezing never asks the vault")
        assertEquals("Basic {{kp:Group/Entry#Password}}", f["auth"]!!.value)
        assertEquals(setOf("kp:Group/Entry#Password"), f["auth"]!!.deferred)
        assertEquals("Authorization: Basic vault-pw", "Authorization: " + f.interpolate("{{auth}}").text)
        assertEquals("vault-pw|vault-pw", f.interpolate("{{pw}}|{{kp:Group/Entry#Password}}").text)
        assertEquals(1, lookups.get(), "asked once, remembered")
    }

    @Test
    fun anExternalValueIsInsertedVerbatimAndNotReExpanded() {
        val source = ExternalVariableSource { if (it == "kp:x") "{{notAVariable}}" else null }
        val f = ctx(listOf(source)) { set(Scope.ENVIRONMENT, "v", "{{kp:x}}") }.freeze()
        val r = f.interpolate("{{v}}")
        assertEquals("{{notAVariable}}", r.text)
        assertTrue(r.unresolved.isEmpty())
    }

    @Test
    fun missingExternalReferenceIsReportedAtTheUseSite() {
        val source = object : ExternalVariableSource {
            override fun lookup(name: String): String? = null
            override fun handles(name: String) = name.startsWith("kp:")
        }
        val f = ctx(listOf(source)) { set(Scope.ENVIRONMENT, "v", "{{kp:nope}}") }.freeze()
        assertEquals(setOf("kp:nope"), f.interpolate("{{v}}").unresolved)
        assertEquals(setOf("kp:nope"), f.interpolate("{{kp:nope}}").unresolved)
    }

    @Test
    fun dottedNamesAreOrdinaryNamesAndDoNotCollideWithExternalPrefixes() {
        val f = ctx(listOf(ProcessEnvSource(mapOf("HOME" to "/home/x")))) {
            set(Scope.ENVIRONMENT, "scope.subscope.var1", "one")
            set(Scope.ENVIRONMENT, "scope.subscope.var2", "{{scope.subscope.var1}}-two")
        }.freeze()
        assertEquals("one-two", f.interpolate("{{scope.subscope.var2}}").text)
        assertEquals("/home/x", f.interpolate("{{process.env.HOME}}").text)
        // a variable literally named like an external reference wins (scopes are consulted first)
        val g = ctx(listOf(ProcessEnvSource(mapOf("HOME" to "/home/x")))) { set(Scope.ENVIRONMENT, "process.env.HOME", "mine") }.freeze()
        assertEquals("mine", g.interpolate("{{process.env.HOME}}").text)
    }

    @Test
    fun nestedNamesAreSupported() {
        val f = ctx {
            set(Scope.ENVIRONMENT, "which", "b")
            set(Scope.ENVIRONMENT, "val_b", "chosen")
        }.freeze()
        assertEquals("chosen", f.interpolate("{{val_{{which}}}}").text)
    }

    @Test
    fun lookupSeesExpandedValuesDynamicAndExternalNames() {
        val f = ctx(listOf(ProcessEnvSource(mapOf("X" to "1")))) {
            set(Scope.COLLECTION, "base", "{{host}}/api")
            set(Scope.ENVIRONMENT, "host", "h")
        }.freeze()
        assertEquals("h/api", f.lookup("base")!!.value)
        assertEquals(Scope.COLLECTION, f.lookup("base")!!.scope)
        assertTrue(f.lookup("\$guid") != null)
        assertEquals("1", f.lookup("process.env.X")!!.value)
        assertNull(f.lookup("nothing"))
    }

    @Test
    fun rebuildingAfterARuntimeChangeReEvaluatesDependents() {
        val c = ctx { set(Scope.ENVIRONMENT, "url", "{{host}}/x"); set(Scope.RUNTIME, "host", "one") }
        assertEquals("one/x", c.freeze()["url"]!!.value)
        c.set(Scope.RUNTIME, "host", "two") // what a script did
        assertEquals("two/x", c.freeze()["url"]!!.value)
    }

    @Test
    fun disabledRowsDefineNothingAndShadowedDefinitionsAreIgnoredForEvaluation() {
        val c = VariableStack.build(
            environment = listOf(KeyValue("a", "env"), KeyValue("off", "x", enabled = false)),
            request = listOf(KeyValue("a", "req")),
        )
        val f = c.freeze()
        assertEquals("req", f["a"]!!.value)
        assertNull(f["off"])
        assertFalse(f.variables.containsKey("off"))
    }

    @Test
    fun theSharedBuilderAppliesTheDocumentedPrecedence() {
        val c = VariableStack.build(
            globals = mapOf("v" to "global"),
            collection = listOf(KeyValue("v", "collection")),
            environment = listOf(KeyValue("v", "environment")),
            folder = listOf(KeyValue("v", "outer"), KeyValue("v", "inner")),
        )
        assertEquals("inner", c.freeze()["v"]!!.value)
        val d = VariableStack.build(globals = mapOf("v" to "g"), collection = listOf(KeyValue("v", "c")), environment = listOf(KeyValue("v", "e")))
        assertEquals("e", d.freeze()["v"]!!.value, "the environment beats the collection")
        val e = VariableStack.build(environment = listOf(KeyValue("v", "e")), runtime = mapOf("v" to "r"), iterationData = mapOf("v" to "d"))
        assertEquals("d", e.freeze()["v"]!!.value)
    }
}
