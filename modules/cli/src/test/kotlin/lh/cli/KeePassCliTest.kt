package lh.cli

import lh.keepass.KdfSettings
import lh.keepass.KeePassDatabase
import lh.model.Assertion
import lh.model.AuthSpec
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import lh.model.Scripts
import lh.script.quickjs.QuickJsScriptEngine
import lh.storage.CollectionConfig
import lh.storage.CollectionRepository
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `{{kp:...}}` end to end: a real .kdbx, a real HTTP server that echoes Authorization, and every output channel checked for leaks. */
class KeePassCliTest {
    @TempDir lateinit var tmp: Path

    private val masterPassword = "master-PASSWORD-9f3a"
    private val apiToken = "sk_live_TOPSECRET_41d7c9"
    private val userName = "svc-account-77"

    private fun vault(name: String = "vault.kdbx", password: String? = masterPassword, keyFile: Path? = null, fill: (KeePassDatabase) -> Unit = ::defaultEntries): Path {
        val f = tmp.resolve(name)
        KeePassDatabase.create(f, password?.toCharArray(), keyFile, kdf = KdfSettings.AesKdf(1000)).use { db -> fill(db); db.save() }
        return f
    }

    private fun defaultEntries(db: KeePassDatabase) {
        val apis = db.createGroup(db.root(), "APIs")
        db.createEntry(apis, "Stripe", userName, apiToken.toCharArray())
        db.createEntry(apis, "Dup", "a", "dup-pw-one".toCharArray())
        db.createEntry(apis, "Dup", "b", "dup-pw-two".toCharArray())
    }

    private fun pwFile(content: String = masterPassword): Path =
        Files.writeString(tmp.resolve("pw.txt"), content + "\n").also { runCatching { Files.setPosixFilePermissions(it, PosixFilePermissions.fromString("rw-------")) } } // POSIX-only; skipped on Windows

    private fun collection(base: String, vararg reqs: Request, vars: List<KeyValue> = emptyList(), auth: AuthSpec = AuthSpec.Inherit): Path {
        val root = tmp.resolve("col")
        val repo = CollectionRepository()
        repo.create(root, "kp")
        repo.saveConfig(root, CollectionConfig(name = "kp", baseUrl = base, vars = vars, auth = auth))
        reqs.forEach { repo.createRequest(root, "", it) }
        return root
    }

    private fun req(name: String, url: String = "/echo", headers: List<KeyValue> = emptyList(), auth: AuthSpec = AuthSpec.Inherit, assertions: List<Assertion> = emptyList(), scripts: Scripts = Scripts()) =
        Request(name = name, http = HttpSpec("GET", url, headers = headers), auth = auth, assertions = assertions, scripts = scripts)

    /** Every byte the user could see or a CI would archive. */
    private fun assertNoLeaks(r: Captured, reportDir: Path, vararg secrets: String) {
        val files = if (Files.isDirectory(reportDir)) Files.list(reportDir).use { it.toList() } else emptyList()
        val text = r.out + "\n" + r.err + files.joinToString("\n") { Files.readString(it) }
        for (s in secrets) assertFalse(s in text, "leaked '$s' in output/reports:\n${r.all}")
    }

    @Test fun secretIsSentInUrlHeaderAuthAndVariablesButMaskedEverywhereAfterwards() {
        RecordingServer().use { srv ->
            val root = collection(
                srv.base,
                req("01 bearer", auth = AuthSpec.Bearer("{{kp:APIs/Stripe}}"), headers = listOf(KeyValue("X-User", "{{kp:APIs/Stripe#UserName}}")),
                    assertions = listOf(Assertion("status", op = "eq", value = "200"))),
                req("02 via variable", url = "/echo?u={{kp:APIs/Stripe#UserName}}", headers = listOf(KeyValue("Authorization", "Token {{stripeToken}}"))),
                vars = listOf(KeyValue("stripeToken", "{{kp:APIs/Stripe}}")),
            )
            val outDir = tmp.resolve("reports")
            val r = captureCli("run", root.toString(), "--keepass", vault().toString(), "--keepass-password-file", pwFile().toString(),
                "-r", "console", "-r", "json", "-r", "junit", "-r", "html", "-o", outDir.toString())
            assertEquals(0, r.code, r.all)
            // sent for real
            assertEquals("Bearer $apiToken", srv.seen[0].headers["authorization"])
            assertEquals(userName, srv.seen[0].headers["x-user"])
            assertEquals("Token $apiToken", srv.seen[1].headers["authorization"])
            assertEquals("u=$userName", srv.seen[1].query)
            // never shown
            assertNoLeaks(r, outDir, apiToken, masterPassword)
            assertTrue(Files.list(outDir).use { it.count() } == 3L, "json, junit and html reports written")
        }
    }

    @Test fun secretsEchoedByTheServerAreMaskedInTestMessagesLogsAndErrors() {
        assumeTrue(QuickJsScriptEngine.isAvailable(), "libqjs not bundled for this platform")
        RecordingServer().use { srv ->
            val root = collection(
                srv.base,
                // "Token ..." is deliberately not a Bearer/JWT shape, so only the provider-aware redactor can hide it.
                req("01 echo", headers = listOf(KeyValue("Authorization", "Token {{kp:APIs/Stripe}}")),
                    assertions = listOf(Assertion("jsonpath", path = "$.auth", op = "eq", value = "nope")),
                    scripts = Scripts(post = """
                        console.log('server saw: ' + pm.response.json().auth);
                        pm.test('echo is wrong on purpose', () => pm.expect(pm.response.json().auth).to.equal('nope'));
                        pm.test('name leaks ' + pm.response.json().auth, () => {});
                    """.trimIndent())),
            )
            val outDir = tmp.resolve("reports")
            val r = captureCli("run", root.toString(), "--trust", "--keepass", vault().toString(), "--keepass-password-file", pwFile().toString(),
                "-r", "console", "-r", "json", "-r", "junit", "-r", "html", "-o", outDir.toString())
            assertEquals(1, r.code, r.all)
            assertTrue("echo is wrong on purpose" in r.out, r.all)
            assertEquals("Token $apiToken", srv.seen.single().headers["authorization"])
            assertNoLeaks(r, outDir, apiToken, masterPassword)
            assertTrue("***" in Files.readString(outDir.resolve("lh-report.json")), "mask marker present in the json report")
        }
    }

    @Test fun passwordCanComeFromStdinEnvironmentOrKeyFile() {
        RecordingServer().use { srv ->
            val root = collection(srv.base, req("01 bearer", auth = AuthSpec.Bearer("{{kp:APIs/Stripe}}")))
            val db = vault()
            // stdin
            val prev = System.`in`
            System.setIn(ByteArrayInputStream("$masterPassword\nignored\n".toByteArray()))
            try {
                val r = captureCli("run", root.toString(), "--keepass", db.toString(), "--keepass-password-stdin")
                assertEquals(0, r.code, r.all)
            } finally { System.setIn(prev) }
            // LH_KEEPASS_PASSWORD through the service entry point (the process environment cannot be changed in-process)
            val o = ByteArrayOutputStream(); val e = ByteArrayOutputStream()
            val code = RunService.execute(RunConfig(root, keepass = KeePassOptions(listOf(db))), PrintStream(o, true), PrintStream(e, true), environment = mapOf("LH_KEEPASS_PASSWORD" to masterPassword))
            assertEquals(0, code, o.toString() + e.toString())
            // key file only (LH_KEEPASS_KEYFILE)
            val key = Files.write(tmp.resolve("vault.key"), ByteArray(32) { (it * 7).toByte() })
            val keyed = vault("keyed.kdbx", password = null, keyFile = key)
            val code2 = RunService.execute(RunConfig(root, keepass = KeePassOptions(listOf(keyed))), PrintStream(o, true), PrintStream(e, true), environment = mapOf("LH_KEEPASS_KEYFILE" to key.toString()))
            assertEquals(0, code2, o.toString() + e.toString())
            assertEquals(3, srv.seen.size)
            assertTrue(srv.seen.all { it.headers["authorization"] == "Bearer $apiToken" })
        }
    }

    @Test fun lockedWrongPasswordMissingAndAmbiguousReferencesAreConfigErrorsAndNothingIsSent() {
        RecordingServer().use { srv ->
            val db = vault()
            fun runWith(ref: String, vararg extra: String): Captured =
                captureCli("run", collection(srv.base, req("01 r", auth = AuthSpec.Bearer("{{$ref}}"))).toString(), "--keepass", db.toString(), *extra).also { tmp.resolve("col").toFile().deleteRecursively() }

            val noCreds = runWith("kp:APIs/Stripe")
            assertEquals(3, noCreds.code, noCreds.all); assertTrue("locked" in noCreds.err && "LH_KEEPASS_PASSWORD" in noCreds.err, noCreds.all)

            val wrong = runWith("kp:APIs/Stripe", "--keepass-password-file", pwFile("not-the-password").toString())
            assertEquals(3, wrong.code, wrong.all); assertTrue("locked" in wrong.err.lowercase() || "invalid" in wrong.err.lowercase(), wrong.all)
            assertFalse("not-the-password" in wrong.all)

            val missing = runWith("kp:APIs/Nope", "--keepass-password-file", pwFile().toString())
            assertEquals(3, missing.code, missing.all); assertTrue("kp:APIs/Nope" in missing.err && "not found" in missing.err, missing.all)

            val field = runWith("kp:APIs/Stripe#NoSuchField", "--keepass-password-file", pwFile().toString())
            assertEquals(3, field.code, field.all); assertTrue("not found" in field.err, field.all)

            val ambiguous = runWith("kp:APIs/Dup", "--keepass-password-file", pwFile().toString())
            assertEquals(3, ambiguous.code, ambiguous.all); assertTrue("ambiguous" in ambiguous.err, ambiguous.all)
            assertFalse("dup-pw-one" in ambiguous.all)

            val noFile = captureCli("run", collection(srv.base, req("01 r")).toString(), "--keepass", tmp.resolve("absent.kdbx").toString())
            assertEquals(2, noFile.code, "missing --keepass file is a usage error: ${noFile.all}")

            assertTrue(srv.seen.isEmpty(), "no request may be sent with an unresolved secret: ${srv.seen.map { it.path }}")
        }
    }

    @Test fun uuidReferencesAndSeveralDatabasesWork() {
        RecordingServer().use { srv ->
            var uuid: UUID? = null
            val db1 = vault("one.kdbx") { db ->
                val g = db.createGroup(db.root(), "APIs")
                uuid = db.createEntry(g, "Stripe", userName, apiToken.toCharArray()).uuid
            }
            val db2 = vault("two.kdbx") { db -> db.createEntry(db.createGroup(db.root(), "Other"), "Svc", "u2", "second-db-secret".toCharArray()) }
            val root = collection(srv.base, req("01 r", headers = listOf(KeyValue("X-A", "{{kp:uuid:$uuid}}"), KeyValue("X-B", "{{kp:Other/Svc}}"), KeyValue("X-C", "{{kp:APIs/Stripe#UserName}}"))))
            val outDir = tmp.resolve("reports")
            val r = captureCli("run", root.toString(), "--keepass", db1.toString(), "--keepass", db2.toString(), "--keepass-password-file", pwFile().toString(), "-r", "json", "-o", outDir.toString())
            assertEquals(0, r.code, r.all)
            val h = srv.seen.single().headers
            assertEquals(apiToken, h["x-a"]); assertEquals("second-db-secret", h["x-b"]); assertEquals(userName, h["x-c"])
            assertNoLeaks(r, outDir, apiToken, "second-db-secret", masterPassword)
        }
    }
}
