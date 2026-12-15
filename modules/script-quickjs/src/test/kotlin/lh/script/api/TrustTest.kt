package lh.script.api

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.io.TempDir
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TrustTest {
    @TempDir lateinit var tmp: Path

    @Test fun decisionsPersistPerCollectionAndCanBeRevoked() {
        val store = ScriptTrust(tmp.resolve("state/trusted.txt"))
        val a = Files.createDirectories(tmp.resolve("a")); val b = Files.createDirectories(tmp.resolve("b"))
        assertFalse(store.isTrusted(a)); store.trust(a)
        assertTrue(store.isTrusted(a)); assertFalse(store.isTrusted(b)); assertTrue(ScriptTrust(tmp.resolve("state/trusted.txt")).isTrusted(a), "survives a new instance")
        store.trust(b); store.revoke(a); assertFalse(store.isTrusted(a)); assertTrue(store.isTrusted(b))
        assertFalse(Files.readString(tmp.resolve("state/trusted.txt")).contains(a.toString()), "paths are hashed, not stored")
    }

    @Test fun resolutionOrderIsFlagThenEnvThenStore() {
        val store = ScriptTrust(tmp.resolve("t.txt")); val root = Files.createDirectories(tmp.resolve("c"))
        assertFalse(ScriptTrust.resolve(null, root, store, emptyMap())); assertTrue(ScriptTrust.resolve(null, root, store, mapOf("LH_TRUST" to "1")))
        assertFalse(ScriptTrust.resolve(false, root, store, mapOf("LH_TRUST" to "1")), "explicit --no-trust wins"); assertTrue(ScriptTrust.resolve(true, root, store, emptyMap()))
        store.trust(root); assertTrue(ScriptTrust.resolve(null, root, store, emptyMap()))
    }
}
