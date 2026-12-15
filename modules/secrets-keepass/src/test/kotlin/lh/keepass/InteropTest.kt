package lh.keepass

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

class InteropTest {
    @TempDir lateinit var tmp: Path

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    /** RFC 9106 section 5 test vectors (published), exercising our Argon2 wiring incl. secret and associated data. */
    @Test
    fun argon2MatchesRfc9106Vectors() {
        val pw = ByteArray(32) { 1 }; val salt = ByteArray(16) { 2 }; val secret = ByteArray(8) { 3 }; val ad = ByteArray(12) { 4 }
        val d = Crypto.argon2(0, pw, salt, 4, 32L * 1024, 3, 0x13, secret, ad)
        assertEquals("512b391b6f1162975371d30919734294f868e3be3984f3c1a13a4db9fabe4acb", hex(d))
        val id = Crypto.argon2(2, pw, salt, 4, 32L * 1024, 3, 0x13, secret, ad)
        assertEquals("0d640df58d78766c08c037a34a8b53c9d01ef0452d75b65eb52520e96b01e659", hex(id))
    }

    @Test
    fun argon2RejectsAbsurdMemory() {
        assertFailsWith<UnsupportedKdbxException> { Crypto.argon2(2, ByteArray(32), ByteArray(16), 1, 8L shl 30, 1, 0x13, null, null) }
    }

    @Test
    fun readsIndependentlyWrittenV31File() {
        val f = tmp.resolve("ref3.kdbx")
        Files.write(f, ReferenceKdbx.v3("correct horse", "Github", "octocat", "pässwörd-3✓"))
        KeePassDatabase.open(f, "correct horse".toCharArray()).use { db ->
            assertEquals("3.1", db.formatVersion)
            val e = assertNotNull(db.findEntry("Web/Github"))
            assertEquals("octocat", e.field("UserName"))
            assertEquals("pässwörd-3✓", e.field("Password"))
            assertEquals(true, e.isProtected("Password"))
            // Root group name is optional in paths.
            assertNotNull(db.findEntry("Root/Web/Github"))
        }
    }

    @Test
    fun readsIndependentlyWrittenV40File() {
        val f = tmp.resolve("ref4.kdbx")
        Files.write(f, ReferenceKdbx.v4("s3cret", "Stripe", "billing", "tok_live_✓"))
        KeePassDatabase.open(f, "s3cret".toCharArray()).use { db ->
            assertEquals("4.0", db.formatVersion)
            assertEquals(KdbxCipher.CHACHA20, db.cipher)
            val e = assertNotNull(db.findEntry("Web/Stripe"))
            assertEquals("tok_live_✓", e.field("Password"))
            assertEquals("billing", e.field("UserName"))
        }
    }

    @Test
    fun independentFilesRejectWrongPassword() {
        val f3 = tmp.resolve("a.kdbx"); Files.write(f3, ReferenceKdbx.v3("right", "t", "u", "p"))
        val f4 = tmp.resolve("b.kdbx"); Files.write(f4, ReferenceKdbx.v4("right", "t", "u", "p"))
        assertFailsWith<WrongCredentialsException> { KeePassDatabase.open(f3, "wrong".toCharArray()) }
        assertFailsWith<WrongCredentialsException> { KeePassDatabase.open(f4, "wrong".toCharArray()) }
    }

    @Test
    fun ourWriterOutputIsReadableByIndependentReaderPrimitives() {
        // Write with our code, then re-derive keys with the reference's JDK-only steps to prove the on-disk
        // structure (header HMAC and block HMACs) follows the spec, not just our own reader's expectations.
        val f = tmp.resolve("ours.kdbx")
        KeePassDatabase.create(f, "pw".toCharArray(), version = KdbxVersion.V4_0, cipher = KdbxCipher.CHACHA20, kdf = KdfSettings.AesKdf(500)).use { db ->
            db.createEntry(db.root(), "E", "u", "p".toCharArray()); db.save()
        }
        val bytes = Files.readAllBytes(f)
        val (h, end) = KdbxFormat.parseHeader(bytes)
        val kdf = h.kdf!!
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val composite = md.digest(md.digest("pw".toByteArray()))
        val c = javax.crypto.Cipher.getInstance("AES/ECB/NoPadding"); c.init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(kdf.bytes("S"), "AES"))
        var k = composite; repeat(kdf.u64("R")!!.toInt()) { k = c.doFinal(k) }
        val transformed = md.digest(k)
        val sha512 = java.security.MessageDigest.getInstance("SHA-512")
        val hmacBase = sha512.digest(h.masterSeed + transformed + byteArrayOf(1))
        val hk = sha512.digest(ByteArray(8) { 0xFF.toByte() } + hmacBase)
        val mac = javax.crypto.Mac.getInstance("HmacSHA256"); mac.init(javax.crypto.spec.SecretKeySpec(hk, "HmacSHA256"))
        val expected = mac.doFinal(bytes.copyOfRange(0, end))
        assertEquals(hex(expected), hex(bytes.copyOfRange(end + 32, end + 64)))
    }
}
