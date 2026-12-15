package lh.vars

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SecretProvidersTest {
    private class Fake(override val prefix: String = "fake", var unlocked: Boolean = true) : SecretProvider {
        val data = mutableMapOf("a" to "alpha-secret", "b" to "bravo-secret")
        override val isUnlocked get() = unlocked
        override fun resolve(ref: String): SecretValue? {
            if (!unlocked) throw SecretUnavailableException("fake is locked")
            return data[ref]?.let { SecretValue(it, "fake:$ref") }
        }
        override fun lock() { unlocked = false }
    }

    @Test
    fun resolvesPrefixedNamesThroughTheInterpolator() {
        val providers = SecretProviders().register(Fake())
        val ctx = VariableContext(external = listOf(providers.asExternalSource()))
        ctx.set(Scope.ENVIRONMENT, "x", "plain")
        val r = providers.interpolate(ctx, "{{x}} {{fake:a}} {{fake:zzz}} {{ fake:b }}")
        assertEquals("plain alpha-secret {{fake:zzz}} bravo-secret", r.text)
        assertEquals(setOf("fake:a", "fake:b"), r.secretsUsed)
        assertEquals(setOf("fake:zzz"), r.unresolved)
    }

    @Test
    fun scopesShadowProvidersAndOtherPrefixesPassThrough() {
        val providers = SecretProviders().register(Fake())
        val ctx = VariableContext(external = listOf(providers.asExternalSource()))
        ctx.set(Scope.RUNTIME, "fake:a", "override")
        assertEquals("override", providers.interpolate(ctx, "{{fake:a}}").text)
        assertNull(providers.lookup("other:a"))
        assertNull(providers.lookup("plainname"))
    }

    @Test
    fun lockedProvidersFailSoftlyAndAreRecorded() {
        val fake = Fake()
        val providers = SecretProviders().register(fake)
        val ctx = VariableContext(external = listOf(providers.asExternalSource()))
        providers.lockAll()
        val r = providers.interpolate(ctx, "{{fake:a}}")
        assertEquals("{{fake:a}}", r.text)
        assertEquals("fake:a", providers.failures().single().name)
        providers.clearFailures()
        assertTrue(providers.failures().isEmpty())
    }

    @Test
    fun issuedValuesFeedTheRedactor() {
        val providers = SecretProviders().register(Fake())
        val ctx = VariableContext(external = listOf(providers.asExternalSource()))
        ctx.set(Scope.ENVIRONMENT, "own", "own-secret-value", secret = true)
        val text = providers.interpolate(ctx, "{{fake:a}}/{{own}}").text
        val masked = providers.redactor(ctx).redact(text)
        assertFalse(masked.contains("alpha-secret")); assertFalse(masked.contains("own-secret-value"))
        assertEquals(setOf("alpha-secret"), providers.issuedValues())
    }

    @Test
    fun invalidPrefixesAreRejected() {
        assertFailsWith<IllegalArgumentException> { SecretProviders().register(Fake(prefix = "a:b")) }
        assertFailsWith<IllegalArgumentException> { SecretProviders().register(Fake(prefix = "")) }
    }
}
