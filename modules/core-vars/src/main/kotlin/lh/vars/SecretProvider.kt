package lh.vars

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ConcurrentHashMap

/** A value handed out by a [SecretProvider]. [label] is a safe description (never the value) for logs and hover. */
data class SecretValue(val value: String, val label: String)

/** Thrown by a provider when it cannot answer (locked, ambiguous reference, I/O failure). Message must not contain secrets. */
class SecretUnavailableException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * External secret source addressed as `{{prefix:reference}}` (FR-ENV-07/08), e.g. `{{kp:Web/Github#Password}}`.
 * Implementations must be thread-safe. Values are secrets: they are masked, redacted and never persisted.
 */
interface SecretProvider {
    /** Name before the first colon of a variable reference, e.g. `kp`. Lower-case, no colon. */
    val prefix: String
    val isUnlocked: Boolean

    /** @return the secret, or null when [ref] does not exist. @throws SecretUnavailableException when unavailable. */
    fun resolve(ref: String): SecretValue?

    /** Drop any decrypted material. */
    fun lock() {}
}

/** A failed provider lookup, for surfacing "unlock the vault" prompts without leaking values. */
data class SecretLookupFailure(val name: String, val reason: String)

/**
 * Registry of [SecretProvider]s plus the glue into [VariableContext] and [Redactor].
 *
 * Usage:
 * ```
 * val providers = SecretProviders().register(keePassProvider)
 * val ctx = VariableContext(external = listOf(providers.asExternalSource()))
 * val result = providers.interpolate(ctx, "Bearer {{kp:APIs/Stripe#Password}}")
 * val redactor = providers.redactor(ctx)      // includes every value a provider has issued
 * ```
 * Known limitation: [Interpolator] re-interpolates a resolved value, so a secret that itself contains `{{x}}`
 * would be expanded. Providers can opt out by returning values without `{{`.
 */
class SecretProviders {
    private val byPrefix = ConcurrentHashMap<String, SecretProvider>()
    private val issued = CopyOnWriteArrayList<Pair<String, String>>() // name -> value, in issue order
    private val failureLog = CopyOnWriteArrayList<SecretLookupFailure>()

    fun register(provider: SecretProvider): SecretProviders {
        require(provider.prefix.isNotEmpty() && ':' !in provider.prefix) { "invalid provider prefix '${provider.prefix}'" }
        byPrefix[provider.prefix.lowercase()] = provider
        return this
    }

    fun unregister(prefix: String) { byPrefix.remove(prefix.lowercase()) }

    fun provider(prefix: String): SecretProvider? = byPrefix[prefix.lowercase()]

    /** Locks every provider. */
    fun lockAll() = byPrefix.values.forEach { runCatching { it.lock() } }

    /** Resolves a full variable name like `kp:Group/Entry#Field`; null when no provider handles it or it is missing. */
    fun lookup(name: String): String? {
        val colon = name.indexOf(':')
        if (colon <= 0) return null
        val provider = byPrefix[name.substring(0, colon).lowercase()] ?: return null
        return try {
            val secret = provider.resolve(name.substring(colon + 1)) ?: return null
            issued += name to secret.value
            secret.value
        } catch (e: SecretUnavailableException) {
            failureLog += SecretLookupFailure(name, e.message ?: "unavailable")
            null
        }
    }

    /** Plug into `VariableContext(external = listOf(providers.asExternalSource()))`. */
    fun asExternalSource(): ExternalVariableSource = object : ExternalVariableSource {
        override fun lookup(name: String): String? = this@SecretProviders.lookup(name)
        override fun handles(name: String): Boolean = handlesName(name)
    }

    /** True when a registered provider owns [name] (`kp:...`). Never resolves anything, so it never unlocks a vault. */
    fun handlesName(name: String): Boolean {
        val colon = name.indexOf(':')
        return colon > 0 && byPrefix.containsKey(name.substring(0, colon).lowercase())
    }

    /** Every secret value issued so far (for redaction). */
    fun issuedValues(): Set<String> = issued.map { it.second }.filter { it.isNotEmpty() }.toSet()

    /** Lookups that failed since the last [clearFailures] (locked vault, ambiguous reference, ...). */
    fun failures(): List<SecretLookupFailure> = failureLog.toList()

    fun clearFailures() = failureLog.clear()

    /** A redactor covering the context's secret variables and everything the providers handed out. */
    fun redactor(context: VariableContext? = null): Redactor =
        Redactor(((context?.secretValues() ?: emptySet()) + issuedValues()).toList())

    /**
     * Interpolates like [VariableContext.interpolate] and additionally reports provider references
     * that were substituted in [InterpolationResult.secretsUsed], so callers mask the output.
     */
    fun interpolate(context: VariableContext, text: String): InterpolationResult {
        val mark = issued.size
        val result = context.interpolate(text)
        val used = issued.drop(mark).map { it.first }
        return if (used.isEmpty()) result else result.copy(secretsUsed = result.secretsUsed + used)
    }
}
