package lh.vars

import kotlin.test.*

class SecretsTest {
    private val fast = 1_000

    @Test fun passphraseRoundTrip() {
        val c = SecretCipher(PassphraseKeyProvider("hunter2".toCharArray()), fast)
        val text = c.encrypt(mapOf("tok" to "abc", "pw" to "p@ss"))
        assertFalse(text.contains("abc") || text.contains("p@ss"))
        assertEquals(mapOf("tok" to "abc", "pw" to "p@ss"), c.decrypt(text))
    }

    @Test fun eachEncryptionIsDifferent() {
        val c = SecretCipher(PassphraseKeyProvider("k".toCharArray()), fast)
        assertNotEquals(c.encrypt(mapOf("a" to "b")), c.encrypt(mapOf("a" to "b")))
    }

    @Test fun wrongKeyFails() {
        val text = SecretCipher(PassphraseKeyProvider("right".toCharArray()), fast).encrypt(mapOf("a" to "b"))
        assertFailsWith<SecretsException> { SecretCipher(PassphraseKeyProvider("wrong".toCharArray()), fast).decrypt(text) }
    }

    @Test fun tamperedCiphertextFails() {
        val c = SecretCipher(PassphraseKeyProvider("k".toCharArray()), fast)
        val text = c.encrypt(mapOf("a" to "b"))
        val tampered = Regex("\"ct\": \"(.)").replace(text) { "\"ct\": \"" + (if (it.groupValues[1] == "A") "B" else "A") }
        assertFailsWith<SecretsException> { c.decrypt(tampered) }
    }

    @Test fun garbageFails() {
        assertFailsWith<SecretsException> { SecretCipher(PassphraseKeyProvider("k".toCharArray()), fast).decrypt("not json") }
    }

    @Test fun envProviderUsesMasterKeyVariable() {
        val env = mapOf("LH_MASTER_KEY" to "ci-key")
        val c = SecretCipher(EnvKeyProvider(env), fast)
        assertEquals(mapOf("a" to "b"), c.decrypt(c.encrypt(mapOf("a" to "b"))))
        assertFalse(EnvKeyProvider(emptyMap()).isAvailable())
        assertFalse(SecretCipher(EnvKeyProvider(emptyMap()), fast).isAvailable())
        assertFailsWith<SecretsException> { SecretCipher(EnvKeyProvider(emptyMap()), fast).encrypt(mapOf("a" to "b")) }
    }

    @Test fun keystoreProviderCreatesAndReusesKey() {
        val ks = InMemoryKeystore()
        val first = SecretCipher(KeystoreKeyProvider(ks), fast).encrypt(mapOf("a" to "b"))
        assertNotNull(ks.load("lighthouse-master-key"))
        assertEquals(mapOf("a" to "b"), SecretCipher(KeystoreKeyProvider(ks), fast).decrypt(first))
    }

    @Test fun chainPicksProviderMatchingFileKdf() {
        val ks = InMemoryKeystore()
        val text = SecretCipher(KeystoreKeyProvider(ks), fast).encrypt(mapOf("a" to "b"))
        val chain = SecretCipher(listOf(EnvKeyProvider(emptyMap()), PassphraseKeyProvider("x".toCharArray()), KeystoreKeyProvider(ks)), fast)
        assertEquals(mapOf("a" to "b"), chain.decrypt(text))
    }
}
