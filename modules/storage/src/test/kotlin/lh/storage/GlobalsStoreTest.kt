package lh.storage

import lh.model.KeyValue
import lh.vars.PassphraseKeyProvider
import lh.vars.SecretCipher
import lh.vars.SecretsException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GlobalsStoreTest {
    private fun dir(): Path = Files.createTempDirectory("lh-globals-")
    private fun cipher(pass: String = "pw") = SecretCipher(PassphraseKeyProvider(pass.toCharArray()), iterations = 1_000)

    @Test
    fun roundTripKeepsEveryField() {
        val store = GlobalsStore(dir().resolve("globals.yaml"))
        assertEquals(GlobalsStore.Loaded(), store.load())
        val rows = listOf(KeyValue("a", "1"), KeyValue("b", "2", enabled = false))
        store.save(rows)
        assertEquals(rows, store.load().vars)
    }

    @Test
    fun secretsAreEncryptedNeverWrittenToTheYamlAndNeedAKey() {
        val d = dir()
        val store = GlobalsStore(d.resolve("globals.yaml"), EnvironmentRepository(cipher = cipher()))
        store.save(listOf(KeyValue("token", "hunter2", secret = true), KeyValue("plain", "x")))
        assertFalse("hunter2" in Files.readString(store.file))
        assertFalse("hunter2" in Files.readString(store.secretsFile))
        assertEquals("hunter2", store.load().vars.first { it.key == "token" }.value)
        // wrong key: locked placeholders, a warning
        val locked = GlobalsStore(store.file, EnvironmentRepository(cipher = cipher("other"))).load()
        assertTrue(locked.secretsLocked)
        assertEquals("", locked.vars.first { it.key == "token" }.value)
        // no key at all: saving a secret fails and writes nothing
        val keyless = GlobalsStore(d.resolve("g2.yaml"), EnvironmentRepository())
        assertFailsWith<SecretsException> { keyless.save(listOf(KeyValue("t", "v", secret = true))) }
        assertFalse(Files.exists(keyless.file))
    }

    @Test
    fun corruptedFileIsReportedAndLeftAlone() {
        val f = dir().resolve("globals.yaml")
        Files.writeString(f, "name: [unclosed\n  - : :")
        val l = GlobalsStore(f).load()
        assertTrue(l.unreadable)
        assertTrue(l.vars.isEmpty())
        assertTrue(l.warning!!.contains("left untouched"))
        assertEquals("name: [unclosed\n  - : :", Files.readString(f))
    }
}
