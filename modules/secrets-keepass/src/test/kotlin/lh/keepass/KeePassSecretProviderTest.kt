package lh.keepass

import lh.vars.Scope
import lh.vars.SecretProviders
import lh.vars.VariableContext
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KeePassSecretProviderTest {
    @TempDir lateinit var tmp: Path

    private fun newDb(): KeePassDatabase {
        val db = KeePassDatabase.create(tmp.resolve("p.kdbx"), "m".toCharArray(), kdf = KdfSettings.AesKdf(300))
        val web = db.createGroup(db.root(), "Web")
        val gh = db.createEntry(web, "Github", "octocat", "gh-pass-123".toCharArray(), "https://github.com")
        gh.set("api-token", "tok_ABCDEF", protect = true)
        db.createEntry(web, "Dup", "u1", "pw-a".toCharArray())
        db.createEntry(web, "Dup", "u2", "pw-b".toCharArray())
        db.createEntry(db.createGroup(db.root(), "a/b"), "x#y", "weird", "weird-pw".toCharArray())
        db.save()
        return db
    }

    @Test
    fun resolvesPathsFieldsAndUuids() {
        newDb().use { db ->
            val p = KeePassSecretProvider(db)
            assertEquals("gh-pass-123", p.resolve("Web/Github")?.value)
            assertEquals("gh-pass-123", p.resolve("Web/Github#Password")?.value)
            assertEquals("octocat", p.resolve("Web/Github#UserName")?.value)
            assertEquals("https://github.com", p.resolve("Web/Github#URL")?.value)
            assertEquals("tok_ABCDEF", p.resolve("Web/Github#api-token")?.value)
            assertEquals("gh-pass-123", p.resolve("Database/Web/Github")?.value, "root group name is optional")
            val uuid = db.findEntry("Web/Github")!!.uuid!!
            assertEquals("octocat", p.resolve("uuid:$uuid#UserName")?.value)
            assertEquals("octocat", p.resolve("uuid:${uuid.toString().replace("-", "")}#UserName")?.value)
            assertEquals("weird-pw", p.resolve("a\\/b/x\\#y")?.value, "escaped / and # in names")
            assertNull(p.resolve("Web/Nope"))
            assertNull(p.resolve("Web/Github#nofield"))
            assertTrue("keepass:p.kdbx/Web/Github#Password" == p.resolve("Web/Github")?.label, "label must not contain the value")
        }
    }

    @Test
    fun ambiguousAndLockedReferencesRaiseWithoutLeakingValues() {
        newDb().use { db ->
            val p = KeePassSecretProvider(db)
            val amb = assertFailsWith<lh.vars.SecretUnavailableException> { p.resolve("Web/Dup") }
            assertTrue(amb.message!!.contains("ambiguous"))
            assertFalse(amb.message!!.contains("pw-a"))
            val uuid = db.findEntries("Web/Dup").first().uuid!!
            assertNotNull(p.resolve("uuid:$uuid"))
            db.lock()
            assertFalse(p.isUnlocked)
            val locked = assertFailsWith<lh.vars.SecretUnavailableException> { p.resolve("Web/Github") }
            assertTrue(locked.message!!.contains("locked"))
            assertFailsWith<lh.vars.SecretUnavailableException> { p.resolve("uuid:not-a-uuid") }
        }
    }

    @Test
    fun interpolationRedactionAndFailureReporting() {
        newDb().use { db ->
            val providers = SecretProviders().register(KeePassSecretProvider(db))
            val ctx = VariableContext(external = listOf(providers.asExternalSource()))
            ctx.set(Scope.ENVIRONMENT, "host", "api.example.com")
            val r = providers.interpolate(ctx, "curl -u {{kp:Web/Github#UserName}}:{{kp:Web/Github}} https://{{host}}/x?t={{kp:Web/Github#api-token}}")
            assertEquals("curl -u octocat:gh-pass-123 https://api.example.com/x?t=tok_ABCDEF", r.text)
            assertEquals(setOf("kp:Web/Github#UserName", "kp:Web/Github", "kp:Web/Github#api-token"), r.secretsUsed)
            assertTrue(r.complete)

            val masked = providers.redactor(ctx).redact(r.text)
            assertFalse(masked.contains("gh-pass-123")); assertFalse(masked.contains("tok_ABCDEF"))

            // Unknown entries stay verbatim and are reported as unresolved (not secret).
            val miss = providers.interpolate(ctx, "{{kp:Web/Missing}}")
            assertEquals("{{kp:Web/Missing}}", miss.text)
            assertEquals(setOf("kp:Web/Missing"), miss.unresolved)

            // Locked vault: lookups fail softly and are recorded so a UI can prompt for the master password.
            db.lock()
            val locked = providers.interpolate(ctx, "{{kp:Web/Github}}")
            assertEquals("{{kp:Web/Github}}", locked.text)
            val failure = providers.failures().single()
            assertEquals("kp:Web/Github", failure.name)
            assertTrue(failure.reason.contains("locked"))
            assertFalse(failure.reason.contains("gh-pass-123"))
            providers.lockAll()
        }
    }

    @Test
    fun otherPrefixesAreIgnored() {
        newDb().use { db ->
            val providers = SecretProviders().register(KeePassSecretProvider(db))
            assertNull(providers.lookup("vault:Web/Github"))
            assertNull(providers.lookup("nocolon"))
            assertNull(providers.lookup(":x"))
            assertEquals("gh-pass-123", providers.lookup("KP:Web/Github"), "prefix is case-insensitive")
        }
    }

    @Test
    fun unlockHelpersHonourPrecedenceAndWipePasswords() {
        val pwFile = tmp.resolve("pw.txt")
        Files.writeString(pwFile, "m\nsecond line ignored\n")
        runCatching { Files.setPosixFilePermissions(pwFile, PosixFilePermissions.fromString("rw-r--r--")) }
        val warnings = mutableListOf<String>()
        val c1 = KeePassUnlock.credentials(passwordFile = pwFile, env = mapOf(KeePassUnlock.PASSWORD_ENV to "env-pw"), warnings = warnings)
        assertEquals("m", String(c1.password!!), "password file beats env")
        if (System.getProperty("os.name").lowercase().contains("win").not()) assertTrue(warnings.any { it.contains("accessible by other users") })

        val c2 = KeePassUnlock.credentials(env = mapOf(KeePassUnlock.PASSWORD_ENV to "env-pw"), readStdin = { "stdin".toCharArray() })
        assertEquals("env-pw", String(c2.password!!), "env beats stdin")
        val c3 = KeePassUnlock.credentials(env = emptyMap(), readStdin = { "stdin".toCharArray() })
        assertEquals("stdin", String(c3.password!!))
        val kf = tmp.resolve("k.key")
        val c4 = KeePassUnlock.credentials(env = mapOf(KeePassUnlock.KEYFILE_ENV to kf.toString()))
        assertEquals(kf, c4.keyFile)
        assertNull(c4.password)
        assertTrue(KeePassUnlock.credentials(env = emptyMap()).isEmpty)

        val db = tmp.resolve("u.kdbx")
        KeePassDatabase.create(db, "m".toCharArray(), kdf = KdfSettings.AesKdf(300)).close()
        val creds = KeePassUnlock.credentials(passwordFile = pwFile, env = emptyMap())
        val pwArray = creds.password!!
        KeePassUnlock.open(db, creds).close()
        assertTrue(pwArray.all { it == '\u0000' }, "password array wiped after open")
        assertFailsWith<KdbxException> { KeePassUnlock.open(db, KeePassUnlock.credentials(env = emptyMap())) }
    }
}
