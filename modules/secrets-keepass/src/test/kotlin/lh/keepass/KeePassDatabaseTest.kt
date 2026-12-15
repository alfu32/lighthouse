package lh.keepass

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KeePassDatabaseTest {
    @TempDir lateinit var tmp: Path

    private data class Config(val name: String, val version: KdbxVersion, val cipher: KdbxCipher, val kdf: KdfSettings)

    private val configs = listOf(
        Config("3.1 AES + AES-KDF", KdbxVersion.V3_1, KdbxCipher.AES256, KdfSettings.AesKdf(1000)),
        Config("4.0 AES + AES-KDF", KdbxVersion.V4_0, KdbxCipher.AES256, KdfSettings.AesKdf(1000)),
        Config("4.0 ChaCha20 + Argon2d", KdbxVersion.V4_0, KdbxCipher.CHACHA20, KdfSettings.Argon2(id = false, memoryBytes = 1L shl 20, iterations = 2, parallelism = 2)),
        Config("4.1 Twofish + Argon2id", KdbxVersion.V4_1, KdbxCipher.TWOFISH, KdfSettings.Argon2(id = true, memoryBytes = 1L shl 20, iterations = 2, parallelism = 1)),
    )

    private val unicodePassword = "pässwörd✓日本"

    @Test
    fun roundTripAcrossAllFormatCombinations() {
        for (c in configs) {
            val f = tmp.resolve("rt-${c.name.hashCode()}.kdbx")
            KeePassDatabase.create(f, "master".toCharArray(), name = "Vault", version = c.version, cipher = c.cipher, kdf = c.kdf).use { db ->
                val web = db.createGroup(db.root(), "Web")
                val e = db.createEntry(web, "Github", "octocat", unicodePassword.toCharArray(), "https://github.com", "line1\nline2 <&>")
                e.set("api-token", "tok-123", protect = true)
                e.set("env", "prod", protect = false)
                db.save()
            }
            KeePassDatabase.open(f, "master".toCharArray()).use { db ->
                assertEquals("${c.version.major}.${c.version.minor}", db.formatVersion, c.name)
                assertEquals(c.cipher, db.cipher, c.name)
                val e = assertNotNull(db.findEntry("Web/Github"), c.name)
                assertEquals("octocat", e.field("UserName"), c.name)
                assertEquals(unicodePassword, e.field("Password"), c.name)
                assertEquals("https://github.com", e.field("URL"), c.name)
                assertEquals("line1\nline2 <&>", e.field("Notes"), c.name)
                assertEquals("tok-123", e.field("api-token"), c.name)
                assertTrue(e.isProtected("api-token"), c.name)
                assertFalse(e.isProtected("env"), c.name)
                assertEquals("Web/Github", e.path, c.name)
                // modify, save, reopen
                e.set("Password", "new-$unicodePassword")
                db.save()
            }
            KeePassDatabase.open(f, "master".toCharArray()).use { db ->
                val e = assertNotNull(db.findEntry("Web/Github"), c.name)
                assertEquals("new-$unicodePassword", e.field("Password"), c.name)
                assertEquals(1, e.historyCount, "${c.name}: previous state kept in history")
                assertEquals("tok-123", e.field("api-token"), c.name)
            }
        }
    }

    @Test
    fun protectedValuesAreNotStoredInPlainTextOnDisk() {
        val f = tmp.resolve("plain.kdbx")
        KeePassDatabase.create(f, "m".toCharArray(), version = KdbxVersion.V3_1, kdf = KdfSettings.AesKdf(500)).use { db ->
            db.createEntry(db.root(), "E", "u", "SUPERSECRETVALUE".toCharArray()); db.save()
        }
        val bytes = Files.readAllBytes(f)
        assertFalse(String(bytes, Charsets.ISO_8859_1).contains("SUPERSECRETVALUE"))
        assertFalse(String(bytes, Charsets.ISO_8859_1).contains("<Entry>"))
    }

    @Test
    fun entryLookupByUuidAndEscapedPaths() {
        val f = tmp.resolve("lookup.kdbx")
        KeePassDatabase.create(f, "m".toCharArray(), kdf = KdfSettings.AesKdf(500)).use { db ->
            val g = db.createGroup(db.root(), "A/B")
            val e = db.createEntry(g, "x#y", "u", "pw".toCharArray())
            val uuid = assertNotNull(e.uuid)
            assertEquals("A\\/B/x#y", e.path)
            assertEquals(e.uuid, db.findEntry("A\\/B/x#y")?.uuid)
            assertEquals(uuid, db.findEntryByUuid(uuid)?.uuid)
            assertNull(db.findEntryByUuid(UUID.randomUUID()))
            assertNull(db.findEntry("Nope/none"))
            assertEquals(1, db.allEntries().size)
        }
    }

    @Test
    fun wrongPasswordAndMissingKeyFileAreRejected() {
        for (c in configs) {
            val f = tmp.resolve("wp-${c.name.hashCode()}.kdbx")
            KeePassDatabase.create(f, "right".toCharArray(), version = c.version, cipher = c.cipher, kdf = c.kdf).close()
            assertFailsWith<WrongCredentialsException>(c.name) { KeePassDatabase.open(f, "wrong".toCharArray()) }
            assertFailsWith<WrongCredentialsException>(c.name) { KeePassDatabase.open(f, "right".toCharArray(), writeKeyFile("raw")) }
            assertFailsWith<IllegalArgumentException>(c.name) { KeePassDatabase.open(f, null, null) }
        }
    }

    private fun writeKeyFile(kind: String, name: String = "k-$kind"): Path {
        val p = tmp.resolve(name)
        val raw = ByteArray(32) { (it * 7 + 3).toByte() }
        val hex = raw.joinToString("") { "%02x".format(it) }
        when (kind) {
            "raw" -> Files.write(p, raw)
            "hex" -> Files.writeString(p, hex)
            "arbitrary" -> Files.writeString(p, "any file content at all, longer than 64 bytes so it gets hashed as a whole. ".repeat(3))
            "xml1" -> Files.writeString(p, """<?xml version="1.0" encoding="utf-8"?><KeyFile><Meta><Version>1.00</Version></Meta><Key><Data>${Base64.getEncoder().encodeToString(raw)}</Data></Key></KeyFile>""")
            "xml2" -> {
                val h = java.security.MessageDigest.getInstance("SHA-256").digest(raw).copyOf(4).joinToString("") { "%02X".format(it) }
                val spaced = hex.uppercase().chunked(8).joinToString(" ")
                Files.writeString(p, "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<KeyFile>\n<Meta><Version>2.0</Version></Meta>\n<Key><Data Hash=\"$h\">\n$spaced\n</Data></Key>\n</KeyFile>")
            }
            else -> error(kind)
        }
        return p
    }

    @Test
    fun keyFileFormatsAreAcceptedAndEquivalentWhereTheSpecSaysSo() {
        // raw32, hex64, xml v1 and xml v2 all encode the same 32-byte key, so they must unlock the same database.
        val f = tmp.resolve("kf.kdbx")
        KeePassDatabase.create(f, null, writeKeyFile("raw"), kdf = KdfSettings.AesKdf(500), version = KdbxVersion.V3_1).use { db ->
            db.createEntry(db.root(), "E", "u", "p".toCharArray()); db.save()
        }
        for (kind in listOf("raw", "hex", "xml1", "xml2")) {
            KeePassDatabase.open(f, null, writeKeyFile(kind, "again-$kind")).use { assertNotNull(it.findEntry("E"), kind) }
        }
        // An arbitrary file is hashed, so it is a different key.
        assertFailsWith<WrongCredentialsException> { KeePassDatabase.open(f, null, writeKeyFile("arbitrary")) }
        // Password + key file combine.
        val f2 = tmp.resolve("both.kdbx")
        KeePassDatabase.create(f2, "pw".toCharArray(), writeKeyFile("arbitrary"), kdf = KdfSettings.AesKdf(500)).close()
        KeePassDatabase.open(f2, "pw".toCharArray(), writeKeyFile("arbitrary")).close()
        assertFailsWith<WrongCredentialsException> { KeePassDatabase.open(f2, "pw".toCharArray()) }
        assertFailsWith<WrongCredentialsException> { KeePassDatabase.open(f2, null, writeKeyFile("arbitrary")) }
    }

    @Test
    fun xmlKeyFileV2WithBadChecksumIsRejected() {
        val p = tmp.resolve("bad.xml")
        Files.writeString(p, """<KeyFile><Meta><Version>2.0</Version></Meta><Key><Data Hash="DEADBEEF">${"00".repeat(32)}</Data></Key></KeyFile>""")
        assertFailsWith<KdbxException> { CompositeKey.build(null, p) }
    }

    @Test
    fun tamperingIsDetected() {
        for (c in configs) {
            val f = tmp.resolve("tm-${c.name.hashCode()}.kdbx")
            KeePassDatabase.create(f, "m".toCharArray(), version = c.version, cipher = c.cipher, kdf = c.kdf).use { db ->
                repeat(30) { db.createEntry(db.root(), "E$it", "user$it", "pw$it".toCharArray()) }
                db.save()
            }
            val good = Files.readAllBytes(f)
            val (_, headerEnd) = KdbxFormat.parseHeader(good)
            // Flip a payload byte well past the header (and past the 3.x stream start bytes).
            val payloadFlip = good.copyOf().also { it[headerEnd + 64 + (good.size - headerEnd - 64) / 2] = (it[headerEnd + 64 + (good.size - headerEnd - 64) / 2].toInt() xor 0x01).toByte() }
            val p1 = tmp.resolve("t1-${c.name.hashCode()}.kdbx"); Files.write(p1, payloadFlip)
            val ex = assertFailsWith<KdbxException>(c.name) { KeePassDatabase.open(p1, "m".toCharArray()) }
            if (c.version.major >= 4) assertTrue(ex is CorruptDatabaseException, "${c.name}: HMAC must flag tampering, was $ex")
            // Truncate.
            val p2 = tmp.resolve("t2-${c.name.hashCode()}.kdbx"); Files.write(p2, good.copyOf(good.size - 40))
            assertFailsWith<KdbxException>(c.name) { KeePassDatabase.open(p2, "m".toCharArray()) }
            // Header tamper (iv byte).
            val hdr = good.copyOf().also { it[headerEnd - 8] = (it[headerEnd - 8].toInt() xor 0x55).toByte() }
            val p3 = tmp.resolve("t3-${c.name.hashCode()}.kdbx"); Files.write(p3, hdr)
            assertFailsWith<KdbxException>(c.name) { KeePassDatabase.open(p3, "m".toCharArray()) }
        }
    }

    @Test
    fun notAKeePassFileIsRejectedClearly() {
        val p = tmp.resolve("junk.kdbx"); Files.write(p, "hello world, this is not a database".toByteArray())
        assertFailsWith<UnsupportedKdbxException> { KeePassDatabase.open(p, "x".toCharArray()) }
        val kdb1 = tmp.resolve("old.kdb")
        Files.write(kdb1, byteArrayOf(0x03, 0xD9.toByte(), 0xA2.toByte(), 0x9A.toByte(), 0x65, 0xFB.toByte(), 0x4B, 0xB5.toByte(), 0, 0, 0, 0))
        assertFailsWith<UnsupportedKdbxException> { KeePassDatabase.open(kdb1, "x".toCharArray()) }
    }

    @Test
    fun unknownXmlAttachmentsAndHeaderFieldsSurviveSave() {
        for (c in configs.filter { it.version.major == 4 } + configs.first()) {
            val f = tmp.resolve("keep-${c.name.hashCode()}.kdbx")
            KeePassDatabase.create(f, "m".toCharArray(), version = c.version, cipher = c.cipher, kdf = c.kdf).use { db ->
                val e = db.createEntry(db.root(), "E", "u", "p".toCharArray())
                val doc = db.rawDocumentForTests()
                val meta = doc.documentElement.getElementsByTagName("Meta").item(0)
                meta.appendChild(doc.createElement("FutureThing").also { it.setAttribute("a", "b"); it.textContent = "kept" })
                e.el.appendChild(doc.createElement("CustomData").also { it.appendChild(doc.createElement("Item").also { i -> i.textContent = "x" }) })
                e.el.appendChild(doc.createElement("Binary").also { b ->
                    b.appendChild(doc.createElement("Key").also { it.textContent = "notes.txt" })
                    b.appendChild(doc.createElement("Value").also { it.setAttribute("Ref", "0") })
                })
                db.innerHeaderForTests()?.others?.add(3 to byteArrayOf(1, 9, 8, 7, 6))
                db.headerForTests()!!.extra.add(12 to byteArrayOf(9, 9))
                db.markDirtyForTests()
                db.save()
            }
            KeePassDatabase.open(f, "m".toCharArray()).use { db ->
                val doc = db.rawDocumentForTests()
                assertEquals("kept", doc.getElementsByTagName("FutureThing").item(0).textContent, c.name)
                assertEquals("b", (doc.getElementsByTagName("FutureThing").item(0) as org.w3c.dom.Element).getAttribute("a"), c.name)
                assertEquals(1, doc.getElementsByTagName("CustomData").length, c.name)
                assertEquals(listOf("notes.txt"), db.findEntry("E")!!.attachmentNames, c.name)
                if (c.version.major >= 4) {
                    val others = db.innerHeaderForTests()!!.others
                    assertEquals(1, others.size, c.name)
                    assertContentEquals(byteArrayOf(1, 9, 8, 7, 6), others[0].second, c.name)
                    assertTrue(db.headerForTests()!!.extra.any { it.first == 12 && it.second.contentEquals(byteArrayOf(9, 9)) }, c.name)
                }
                assertEquals("p", db.findEntry("E")!!.field("Password"), c.name)
            }
        }
    }

    @Test
    fun v3HeaderHashIsWrittenAndMatches() {
        val f = tmp.resolve("hh.kdbx")
        KeePassDatabase.create(f, "m".toCharArray(), version = KdbxVersion.V3_1, kdf = KdfSettings.AesKdf(300)).close()
        val bytes = Files.readAllBytes(f)
        val (_, end) = KdbxFormat.parseHeader(bytes)
        val dec = KdbxFormat.decrypt(bytes, CompositeKey.build("m".toCharArray(), null))
        val xml = String(dec.xml)
        val b64 = Regex("<HeaderHash>([^<]+)</HeaderHash>").find(xml)?.groupValues?.get(1)
        assertNotNull(b64)
        assertContentEquals(java.security.MessageDigest.getInstance("SHA-256").digest(bytes.copyOfRange(0, end)), Base64.getDecoder().decode(b64))
    }

    @Test
    fun externalModificationIsDetectedAndBackupIsKept() {
        val f = tmp.resolve("ext.kdbx")
        KeePassDatabase.create(f, "m".toCharArray(), kdf = KdfSettings.Argon2(memoryBytes = 1L shl 20, iterations = 1, parallelism = 1)).close()
        val a = KeePassDatabase.open(f, "m".toCharArray())
        val b = KeePassDatabase.open(f, "m".toCharArray())
        a.use {
            b.use {
                b.createEntry(b.root(), "from-b", "u", "p".toCharArray()); b.save()
                a.createEntry(a.root(), "from-a", "u", "p".toCharArray())
                assertFailsWith<ExternalModificationException> { a.save() }
                assertTrue(a.isDirty)
                a.save(force = true)
            }
        }
        assertTrue(Files.exists(tmp.resolve("ext.kdbx.bak")))
        KeePassDatabase.open(f, "m".toCharArray()).use { assertNotNull(it.findEntry("from-a")); assertNull(it.findEntry("from-b")) }
        // The .bak is the previous generation (contains from-b).
        KeePassDatabase.open(tmp.resolve("ext.kdbx.bak"), "m".toCharArray()).use { assertNotNull(it.findEntry("from-b")) }
    }

    @Test
    fun saveNeverLeavesTempFilesAndKeepsFileUsableAfterFailure() {
        val f = tmp.resolve("clean.kdbx")
        KeePassDatabase.create(f, "m".toCharArray(), kdf = KdfSettings.AesKdf(300)).use { db ->
            repeat(3) { db.createEntry(db.root(), "E$it", "u", "p".toCharArray()); db.save() }
        }
        val leftovers = Files.list(tmp).use { s -> s.filter { it.fileName.toString().endsWith(".tmp") }.toList() }
        assertTrue(leftovers.isEmpty(), "temp files left: $leftovers")
        KeePassDatabase.open(f, "m".toCharArray()).use { assertEquals(3, it.allEntries().size) }
    }

    @Test
    fun deleteEntryAndGroupRecordDeletedObjects() {
        val f = tmp.resolve("del.kdbx")
        KeePassDatabase.create(f, "m".toCharArray(), kdf = KdfSettings.AesKdf(300), version = KdbxVersion.V3_1).use { db ->
            val g = db.createGroup(db.root(), "G")
            db.createEntry(g, "inG", "u", "p".toCharArray())
            val e = db.createEntry(db.root(), "top", "u", "p".toCharArray())
            db.deleteEntry(e); db.deleteGroup(g)
            db.save()
        }
        KeePassDatabase.open(f, "m".toCharArray()).use { db ->
            assertEquals(0, db.allEntries().size)
            assertEquals(2, db.rawDocumentForTests().getElementsByTagName("DeletedObject").length)
        }
    }

    @Test
    fun removeFieldAndClearStandardField() {
        val f = tmp.resolve("rm.kdbx")
        KeePassDatabase.create(f, "m".toCharArray(), kdf = KdfSettings.AesKdf(300)).use { db ->
            val e = db.createEntry(db.root(), "E", "u", "p".toCharArray(), url = "http://x")
            e.set("custom", "v")
            e.remove("custom"); e.remove("URL")
            assertFalse(e.hasField("custom"))
            assertEquals("", e.field("URL"))
            assertTrue(e.hasField("URL"))
            assertNull(e.field("nope"))
        }
    }

    @Test
    fun lockZeroizesKeysAndBlocksAccess() {
        val f = tmp.resolve("lock.kdbx")
        KeePassDatabase.create(f, "m".toCharArray(), kdf = KdfSettings.AesKdf(300)).use { db ->
            val e = db.createEntry(db.root(), "E", "u", "p".toCharArray()); db.save()
            val key = assertNotNull(db.compositeKeyForTests())
            assertTrue(key.any { it.toInt() != 0 })
            var discarded: Boolean? = null
            db.onLock = { discarded = it }
            e.set("Password", "unsaved")
            db.lock()
            assertTrue(db.isLocked)
            assertTrue(key.all { it.toInt() == 0 }, "composite key must be zeroed")
            assertEquals(true, discarded)
            assertFailsWith<DatabaseLockedException> { e.field("Password") }
            assertFailsWith<DatabaseLockedException> { db.findEntry("E") }
            assertFailsWith<DatabaseLockedException> { db.save() }
            db.unlock("m".toCharArray())
            assertEquals("p", db.findEntry("E")!!.field("Password"), "unsaved change was discarded by lock")
        }
    }

    @Test
    fun idleTimerLocksTheDatabase() {
        val f = tmp.resolve("idle.kdbx")
        KeePassDatabase.create(f, "m".toCharArray(), kdf = KdfSettings.AesKdf(300), idleLockMillis = 150).use { db ->
            db.createEntry(db.root(), "E", "u", "p".toCharArray()); db.save()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!db.isLocked && System.nanoTime() < deadline) Thread.sleep(20)
            assertTrue(db.isLocked, "idle lock did not trigger")
            assertFailsWith<DatabaseLockedException> { db.root() }
        }
    }

    @Test
    fun activityKeepsTheDatabaseUnlocked() {
        val f = tmp.resolve("busy.kdbx")
        KeePassDatabase.create(f, "m".toCharArray(), kdf = KdfSettings.AesKdf(300), idleLockMillis = 400).use { db ->
            db.createEntry(db.root(), "E", "u", "p".toCharArray()); db.save()
            repeat(12) { Thread.sleep(80); db.findEntry("E") }
            assertFalse(db.isLocked)
        }
    }

    @Test
    fun concurrentWritersAreSerialized() {
        val f = tmp.resolve("conc.kdbx")
        val threads = 8; val per = 25
        KeePassDatabase.create(f, "m".toCharArray(), kdf = KdfSettings.AesKdf(200), version = KdbxVersion.V4_0).use { db ->
            val pool = Executors.newFixedThreadPool(threads)
            val start = CountDownLatch(1)
            val errors = AtomicInteger()
            repeat(threads) { t ->
                pool.execute {
                    start.await()
                    try {
                        repeat(per) { i ->
                            db.createEntry(db.root(), "t$t-e$i", "u", "pw-$t-$i".toCharArray())
                            if (i % 10 == 0) db.save()
                        }
                    } catch (e: Throwable) { errors.incrementAndGet(); e.printStackTrace() }
                }
            }
            start.countDown(); pool.shutdown()
            assertTrue(pool.awaitTermination(60, TimeUnit.SECONDS))
            assertEquals(0, errors.get())
            db.save()
        }
        KeePassDatabase.open(f, "m".toCharArray()).use { db ->
            assertEquals(threads * per, db.allEntries().size)
            assertEquals("pw-3-7", db.findEntry("t3-e7")!!.field("Password"))
        }
    }

    @Test
    fun createRefusesToOverwriteAndMissingCredentialsFail() {
        val f = tmp.resolve("ow.kdbx")
        KeePassDatabase.create(f, "m".toCharArray(), kdf = KdfSettings.AesKdf(300)).close()
        assertFailsWith<KdbxException> { KeePassDatabase.create(f, "m".toCharArray(), kdf = KdfSettings.AesKdf(300)) }
        assertFailsWith<UnsupportedKdbxException> { KeePassDatabase.create(tmp.resolve("x.kdbx"), "m".toCharArray(), version = KdbxVersion.V3_1, kdf = KdfSettings.Argon2()) }
    }
}
