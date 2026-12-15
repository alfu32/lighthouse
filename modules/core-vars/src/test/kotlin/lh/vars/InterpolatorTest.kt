package lh.vars

import lh.model.Environment
import lh.model.KeyValue
import kotlin.test.*

class InterpolatorTest {
    private fun ctx() = VariableContext()

    @Test fun precedenceFollowsScopeOrder() {
        val c = ctx()
        Scope.entries.forEach { c.set(it, "x", it.label) }
        assertEquals("iteration data", c.interpolate("{{x}}").text)
        c.unset(Scope.ITERATION_DATA, "x"); assertEquals("runtime", c.interpolate("{{x}}").text)
        c.unset(Scope.RUNTIME, "x"); assertEquals("request", c.interpolate("{{x}}").text)
        c.unset(Scope.REQUEST, "x"); assertEquals("folder", c.interpolate("{{x}}").text)
        c.unset(Scope.FOLDER, "x"); assertEquals("environment", c.interpolate("{{x}}").text)
        c.unset(Scope.ENVIRONMENT, "x"); assertEquals("collection", c.interpolate("{{x}}").text)
        c.unset(Scope.COLLECTION, "x"); assertEquals("global", c.interpolate("{{x}}").text)
    }

    @Test fun resolveReportsSourceScope() {
        val c = ctx().set(Scope.GLOBAL, "a", "1").set(Scope.ENVIRONMENT, "a", "2")
        val v = assertNotNull(c.lookup("a"))
        assertEquals(Scope.ENVIRONMENT, v.scope)
        assertEquals("2", v.value)
    }

    @Test fun whitespaceAndDottedNames() {
        val c = ctx().set(Scope.ENVIRONMENT, "user.id", "42")
        assertEquals("/u/42/x", c.interpolate("/u/{{ user.id }}/x").text)
    }

    @Test fun unresolvedAreKeptVerbatimAndReported() {
        val r = ctx().set(Scope.ENVIRONMENT, "a", "1").interpolate("{{a}}-{{missing}}-{{ also }}")
        assertEquals("1-{{missing}}-{{ also }}", r.text)
        assertEquals(setOf("missing", "also"), r.unresolved)
        assertFalse(r.complete)
    }

    @Test fun valuesMayReferenceOtherVariables() {
        val c = ctx().set(Scope.ENVIRONMENT, "base", "http://h").set(Scope.ENVIRONMENT, "url", "{{base}}/api")
        assertEquals("http://h/api/x", c.interpolate("{{url}}/x").text)
    }

    @Test fun nestedNames() {
        val c = ctx().set(Scope.ENVIRONMENT, "env", "dev").set(Scope.ENVIRONMENT, "host_dev", "dev.local")
        assertEquals("dev.local", c.interpolate("{{host_{{env}}}}").text)
    }

    @Test fun cyclesAreDetected() {
        val c = ctx().set(Scope.ENVIRONMENT, "a", "{{b}}").set(Scope.ENVIRONMENT, "b", "{{a}}")
        val r = c.interpolate("{{a}}")
        assertTrue(r.cyclic.isNotEmpty())
        assertFalse(r.complete)
    }

    @Test fun selfReferenceIsACycle() {
        val r = ctx().set(Scope.ENVIRONMENT, "a", "x{{a}}").interpolate("{{a}}")
        assertEquals(setOf("a"), r.cyclic)
    }

    @Test fun unbalancedBracesAreLiteral() {
        assertEquals("{{oops", ctx().interpolate("{{oops").text)
        assertEquals("a }} b", ctx().interpolate("a }} b").text)
    }

    @Test fun secretsAreTracked() {
        val c = ctx().set(Scope.ENVIRONMENT, "tok", "s3cr3t", secret = true).set(Scope.ENVIRONMENT, "u", "bob")
        val r = c.interpolate("{{u}}:{{tok}}")
        assertEquals("bob:s3cr3t", r.text)
        assertEquals(setOf("tok"), r.secretsUsed)
        assertEquals(setOf("s3cr3t"), c.secretValues())
    }

    @Test fun disabledEnvironmentVariablesAreIgnored() {
        val c = ctx().loadEnvironment(Environment("e", listOf(KeyValue("a", "1"), KeyValue("b", "2", enabled = false))))
        assertEquals("1-{{b}}", c.interpolate("{{a}}-{{b}}").text)
    }

    @Test fun copyIsIsolated() {
        val c = ctx().set(Scope.RUNTIME, "n", "1")
        val d = c.copy().set(Scope.RUNTIME, "n", "2")
        assertEquals("1", c.interpolate("{{n}}").text)
        assertEquals("2", d.interpolate("{{n}}").text)
    }

    @Test fun processEnvIsOptIn() {
        val src = ProcessEnvSource(mapOf("HOME" to "/h"))
        assertEquals("{{process.env.HOME}}", VariableContext().interpolate("{{process.env.HOME}}").text)
        assertEquals("/h", VariableContext(listOf(src)).interpolate("{{process.env.HOME}}").text)
    }

    @Test fun dynamicVariablesInText() {
        val r = VariableContext(dynamic = DynamicVariables(seed = 7)).interpolate("{{\$guid}}|{{\$randomInt}}|{{\$nope}}")
        val parts = r.text.split("|")
        assertTrue(Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}").matches(parts[0]), parts[0])
        assertTrue(parts[1].toInt() in 0..1000)
        assertEquals("{{\$nope}}", parts[2])
        assertEquals(setOf("\$nope"), r.unresolved)
    }
}
