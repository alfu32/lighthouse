package lh.keepass

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

/** Outer cipher of the database payload. */
enum class KdbxCipher(internal val id: ByteArray, internal val ivLength: Int) {
    AES256(hex("31c1f2e6bf714350be5805216afc5aff"), 16),
    CHACHA20(hex("d6038a2b8b6f4cb5a524339a31dbb59a"), 12),
    TWOFISH(hex("ad68f29f576f4bb9a36ad47af965346c"), 16);

    companion object {
        internal fun of(id: ByteArray): KdbxCipher =
            entries.firstOrNull { it.id.contentEquals(id) } ?: throw UnsupportedKdbxException("Unsupported cipher ${id.joinToString("") { "%02x".format(it) }}")
    }
}

internal object KdfIds {
    val AES = hex("c9d9f39a628a4460bf740d08c18a4fea")
    val ARGON2D = hex("ef636ddf8c29444b91f7a9a403e30a0c")
    val ARGON2ID = hex("9e298b1956db4773b23dfc3ec6f0a1e6")
}

/** KDBX 4 `VariantDictionary`; values keep their raw type/bytes so unknown entries survive a rewrite. */
internal class VariantDictionary {
    class Item(val type: Int, val value: ByteArray)

    val items = LinkedHashMap<String, Item>()

    private fun le(key: String, len: Int): ByteBuffer? =
        items[key]?.value?.takeIf { it.size == len }?.let { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN) }

    fun u32(key: String): Long? = le(key, 4)?.getInt()?.toLong()?.and(0xFFFFFFFFL)
    fun u64(key: String): Long? = le(key, 8)?.getLong()
    fun bytes(key: String): ByteArray? = items[key]?.value

    fun putBytes(key: String, v: ByteArray) { items[key] = Item(0x42, v) }
    fun putU32(key: String, v: Long) { items[key] = Item(0x04, ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v.toInt()).array()) }
    fun putU64(key: String, v: Long) { items[key] = Item(0x05, ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array()) }

    fun toBytes(): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x00, 0x01)) // version 0x0100, little endian
        for ((k, item) in items) {
            val kb = k.toByteArray(Charsets.UTF_8)
            out.write(item.type)
            out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(kb.size).array())
            out.write(kb)
            out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(item.value.size).array())
            out.write(item.value)
        }
        out.write(0)
        return out.toByteArray()
    }

    companion object {
        fun parse(b: ByteArray): VariantDictionary {
            val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
            if (b.size < 3) throw CorruptDatabaseException("KDF parameters truncated")
            val version = bb.getShort().toInt() and 0xFFFF
            if ((version shr 8) != 1) throw UnsupportedKdbxException("Unsupported variant dictionary version $version")
            val vd = VariantDictionary()
            while (true) {
                if (!bb.hasRemaining()) throw CorruptDatabaseException("KDF parameters truncated")
                val type = bb.get().toInt() and 0xFF
                if (type == 0) break
                val klen = bb.getInt()
                if (klen < 0 || klen > bb.remaining()) throw CorruptDatabaseException("KDF parameters corrupt")
                val kb = ByteArray(klen); bb.get(kb)
                if (bb.remaining() < 4) throw CorruptDatabaseException("KDF parameters corrupt")
                val vlen = bb.getInt()
                if (vlen < 0 || vlen > bb.remaining()) throw CorruptDatabaseException("KDF parameters corrupt")
                val vb = ByteArray(vlen); bb.get(vb)
                vd.items[String(kb, Charsets.UTF_8)] = Item(type, vb)
            }
            return vd
        }
    }
}

/** Key-derivation settings used when creating a database. */
sealed interface KdfSettings {
    /** AES-KDF (works for 3.1 and 4.x). */
    data class AesKdf(val rounds: Long = 600_000) : KdfSettings

    /** Argon2 (4.x only). [memoryBytes] default 64 MiB. */
    data class Argon2(
        val id: Boolean = true,
        val memoryBytes: Long = 64L shl 20,
        val iterations: Long = 3,
        val parallelism: Int = 2,
    ) : KdfSettings
}

internal class KdbxHeader(
    var major: Int,
    var minor: Int,
    var cipher: KdbxCipher,
    var compression: Int,
    var masterSeed: ByteArray,
    var iv: ByteArray,
    // 3.x only
    var transformSeed: ByteArray? = null,
    var transformRounds: Long = 0,
    var protectedStreamKey: ByteArray? = null,
    var streamStartBytes: ByteArray? = null,
    var innerStreamId: Int = InnerStream.ID_SALSA20,
    // 4.x only
    var kdf: VariantDictionary? = null,
    /** Header fields we do not interpret (comment, public custom data, unknown ids), kept for rewrite. */
    val extra: MutableList<Pair<Int, ByteArray>> = mutableListOf(),
) {
    val isV4: Boolean get() = major >= 4
    val versionString: String get() = "$major.$minor"
}

/** KDBX 4 inner header: stream parameters plus binaries (kept verbatim). */
internal class InnerHeader(
    var streamId: Int,
    var streamKey: ByteArray,
    val others: MutableList<Pair<Int, ByteArray>> = mutableListOf(),
)

internal class Decrypted(
    val header: KdbxHeader,
    val inner: InnerHeader?,
    val xml: ByteArray,
    val innerStreamId: Int,
    val innerStreamKey: ByteArray,
)

/** Context handed to the XML producer while writing: needed for the 3.x header hash and the inner stream. */
internal class WriteContext(val headerHash: ByteArray, val newInnerStream: () -> InnerStream)

internal object KdbxFormat {
    private const val SIG1 = 0x9AA2D903L
    private const val SIG2 = 0xB54BFB67L
    private const val SIG2_KDB1 = 0xB54BFB65L
    private val LE = ByteOrder.LITTLE_ENDIAN
    private const val BLOCK_SIZE = 1 shl 20

    private fun u32(bb: ByteBuffer): Long = bb.getInt().toLong() and 0xFFFFFFFFL

    // ---------------------------------------------------------------- header

    fun parseHeader(file: ByteArray): Pair<KdbxHeader, Int> {
        val bb = ByteBuffer.wrap(file).order(LE)
        if (file.size < 12) throw UnsupportedKdbxException("Not a KeePass 2.x database (file too small)")
        if (u32(bb) != SIG1) throw UnsupportedKdbxException("Not a KeePass database")
        val s2 = u32(bb)
        if (s2 == SIG2_KDB1) throw UnsupportedKdbxException("KeePass 1.x (.kdb) databases are not supported")
        if (s2 != SIG2) throw UnsupportedKdbxException("Unsupported KeePass file signature")
        val minor = bb.getShort().toInt() and 0xFFFF
        val major = bb.getShort().toInt() and 0xFFFF
        if (major != 3 && major != 4) throw UnsupportedKdbxException("Unsupported KDBX version $major.$minor (supported: 3.x, 4.x)")
        var cipher: KdbxCipher? = null
        var compression = 0
        var masterSeed: ByteArray? = null
        var iv: ByteArray? = null
        val h = KdbxHeader(major, minor, KdbxCipher.AES256, 0, ByteArray(0), ByteArray(0))
        while (true) {
            if (!bb.hasRemaining()) throw CorruptDatabaseException("Header truncated")
            val id = bb.get().toInt() and 0xFF
            val size = if (major >= 4) bb.getInt() else bb.getShort().toInt() and 0xFFFF
            if (size < 0 || size > bb.remaining()) throw CorruptDatabaseException("Header field $id has invalid size")
            val data = ByteArray(size); bb.get(data)
            when (id) {
                0 -> break
                2 -> cipher = KdbxCipher.of(data.also { if (it.size != 16) throw CorruptDatabaseException("Bad cipher id") })
                3 -> compression = ByteBuffer.wrap(data).order(LE).also { if (data.size != 4) throw CorruptDatabaseException("Bad compression flags") }.getInt()
                4 -> masterSeed = data
                5 -> h.transformSeed = data
                6 -> h.transformRounds = ByteBuffer.wrap(data).order(LE).also { if (data.size != 8) throw CorruptDatabaseException("Bad transform rounds") }.getLong()
                7 -> iv = data
                8 -> h.protectedStreamKey = data
                9 -> h.streamStartBytes = data
                10 -> h.innerStreamId = ByteBuffer.wrap(data).order(LE).also { if (data.size != 4) throw CorruptDatabaseException("Bad stream id") }.getInt()
                11 -> h.kdf = VariantDictionary.parse(data)
                else -> h.extra += id to data // comment (1), public custom data (12), unknown
            }
        }
        h.cipher = cipher ?: throw CorruptDatabaseException("Header lacks cipher")
        h.compression = compression
        h.masterSeed = masterSeed ?: throw CorruptDatabaseException("Header lacks master seed")
        h.iv = iv ?: throw CorruptDatabaseException("Header lacks IV")
        if (h.iv.size != h.cipher.ivLength) throw CorruptDatabaseException("Bad IV length")
        if (h.compression != 0 && h.compression != 1) throw UnsupportedKdbxException("Unsupported compression $compression")
        if (major < 4) {
            if (h.transformSeed == null || h.protectedStreamKey == null || h.streamStartBytes == null) throw CorruptDatabaseException("3.x header incomplete")
        } else if (h.kdf == null) throw CorruptDatabaseException("4.x header lacks KDF parameters")
        return h to bb.position()
    }

    fun serializeHeader(h: KdbxHeader): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(ByteBuffer.allocate(8).order(LE).putInt(SIG1.toInt()).putInt(SIG2.toInt()).array())
        out.write(ByteBuffer.allocate(4).order(LE).putShort(h.minor.toShort()).putShort(h.major.toShort()).array())
        fun field(id: Int, data: ByteArray) {
            out.write(id)
            if (h.isV4) out.write(ByteBuffer.allocate(4).order(LE).putInt(data.size).array())
            else out.write(ByteBuffer.allocate(2).order(LE).putShort(data.size.toShort()).array())
            out.write(data)
        }
        h.extra.filter { it.first == 1 }.forEach { field(it.first, it.second) }
        field(2, h.cipher.id)
        field(3, ByteBuffer.allocate(4).order(LE).putInt(h.compression).array())
        field(4, h.masterSeed)
        if (h.isV4) {
            field(11, h.kdf!!.toBytes())
            field(7, h.iv)
        } else {
            field(5, h.transformSeed!!)
            field(6, ByteBuffer.allocate(8).order(LE).putLong(h.transformRounds).array())
            field(7, h.iv)
            field(8, h.protectedStreamKey!!)
            field(9, h.streamStartBytes!!)
            field(10, ByteBuffer.allocate(4).order(LE).putInt(h.innerStreamId).array())
        }
        h.extra.filter { it.first != 1 }.forEach { field(it.first, it.second) }
        field(0, byteArrayOf(0x0D, 0x0A, 0x0D, 0x0A))
        return out.toByteArray()
    }

    // ------------------------------------------------------------ key derivation

    fun transform(h: KdbxHeader, composite: ByteArray): ByteArray {
        if (!h.isV4) return Crypto.aesKdf(composite, h.transformSeed!!, h.transformRounds)
        val kdf = h.kdf!!
        val uuid = kdf.bytes("\$UUID") ?: throw CorruptDatabaseException("KDF parameters lack \$UUID")
        return when {
            uuid.contentEquals(KdfIds.AES) -> Crypto.aesKdf(
                composite,
                kdf.bytes("S") ?: throw CorruptDatabaseException("AES-KDF lacks seed"),
                kdf.u64("R") ?: throw CorruptDatabaseException("AES-KDF lacks rounds"),
            )
            uuid.contentEquals(KdfIds.ARGON2D) || uuid.contentEquals(KdfIds.ARGON2ID) -> Crypto.argon2(
                if (uuid.contentEquals(KdfIds.ARGON2D)) 0 else 2,
                composite,
                kdf.bytes("S") ?: throw CorruptDatabaseException("Argon2 lacks salt"),
                (kdf.u32("P") ?: throw CorruptDatabaseException("Argon2 lacks parallelism")).toInt(),
                kdf.u64("M") ?: throw CorruptDatabaseException("Argon2 lacks memory"),
                kdf.u64("I") ?: throw CorruptDatabaseException("Argon2 lacks iterations"),
                (kdf.u32("V") ?: 0x13L).toInt(),
                kdf.bytes("K"), kdf.bytes("A"),
            )
            else -> throw UnsupportedKdbxException("Unsupported key derivation function")
        }
    }

    // ----------------------------------------------------------------- decrypt

    fun decrypt(file: ByteArray, composite: ByteArray): Decrypted {
        val (h, headerEnd) = parseHeader(file)
        val transformed = transform(h, composite)
        val master = Crypto.sha256(h.masterSeed, transformed)
        try {
            return if (h.isV4) decryptV4(file, h, headerEnd, transformed, master) else decryptV3(file, h, headerEnd, master)
        } finally {
            transformed.fill(0); master.fill(0)
        }
    }

    private fun decryptV3(file: ByteArray, h: KdbxHeader, headerEnd: Int, master: ByteArray): Decrypted {
        val enc = file.copyOfRange(headerEnd, file.size)
        val plain = try {
            Crypto.decrypt(h.cipher, master, h.iv, enc)
        } catch (e: Exception) {
            if (Crypto.isWrongKeySymptom(e)) throw WrongCredentialsException() else throw e
        }
        val ssb = h.streamStartBytes!!
        if (plain.size < 32 || !Crypto.constantTimeEquals(plain.copyOf(32), ssb)) throw WrongCredentialsException()
        val blocks = readHashedBlocks(plain, 32)
        val xml = if (h.compression == 1) gunzip(blocks) else blocks
        return Decrypted(h, null, xml, h.innerStreamId, h.protectedStreamKey!!)
    }

    private fun decryptV4(file: ByteArray, h: KdbxHeader, headerEnd: Int, transformed: ByteArray, master: ByteArray): Decrypted {
        if (file.size < headerEnd + 64) throw CorruptDatabaseException("File truncated")
        val storedSha = file.copyOfRange(headerEnd, headerEnd + 32)
        val storedHmac = file.copyOfRange(headerEnd + 32, headerEnd + 64)
        val headerBytes = file.copyOfRange(0, headerEnd)
        val hmacBase = Crypto.sha512(h.masterSeed, transformed, byteArrayOf(1))
        try {
            // Wrong credentials are detected first: the header HMAC depends on the key.
            val expected = Crypto.hmacSha256(headerHmacKey(hmacBase), headerBytes)
            if (!Crypto.constantTimeEquals(expected, storedHmac)) throw WrongCredentialsException()
            if (!Crypto.constantTimeEquals(Crypto.sha256(headerBytes), storedSha)) throw CorruptDatabaseException("Header checksum mismatch")
            val enc = readHmacBlocks(file, headerEnd + 64, hmacBase)
            val plain = try {
                Crypto.decrypt(h.cipher, master, h.iv, enc)
            } catch (e: Exception) {
                if (Crypto.isWrongKeySymptom(e)) throw CorruptDatabaseException("Payload cannot be decrypted", e) else throw e
            }
            val data = if (h.compression == 1) gunzip(plain) else plain
            val bb = ByteBuffer.wrap(data).order(LE)
            var streamId = -1
            var streamKey: ByteArray? = null
            val others = mutableListOf<Pair<Int, ByteArray>>()
            while (true) {
                if (!bb.hasRemaining()) throw CorruptDatabaseException("Inner header truncated")
                val id = bb.get().toInt() and 0xFF
                if (bb.remaining() < 4) throw CorruptDatabaseException("Inner header truncated")
                val size = bb.getInt()
                if (size < 0 || size > bb.remaining()) throw CorruptDatabaseException("Inner header field has invalid size")
                val d = ByteArray(size); bb.get(d)
                when (id) {
                    0 -> break
                    1 -> streamId = ByteBuffer.wrap(d).order(LE).also { if (d.size != 4) throw CorruptDatabaseException("Bad inner stream id") }.getInt()
                    2 -> streamKey = d
                    else -> others += id to d
                }
            }
            if (streamId < 0 || streamKey == null) throw CorruptDatabaseException("Inner header lacks stream parameters")
            val xml = ByteArray(bb.remaining()); bb.get(xml)
            return Decrypted(h, InnerHeader(streamId, streamKey, others), xml, streamId, streamKey)
        } finally {
            hmacBase.fill(0)
        }
    }

    private fun headerHmacKey(hmacBase: ByteArray): ByteArray =
        Crypto.sha512(ByteArray(8) { 0xFF.toByte() }, hmacBase)

    private fun blockHmacKey(index: Long, hmacBase: ByteArray): ByteArray =
        Crypto.sha512(ByteBuffer.allocate(8).order(LE).putLong(index).array(), hmacBase)

    private fun readHmacBlocks(file: ByteArray, start: Int, hmacBase: ByteArray): ByteArray {
        val bb = ByteBuffer.wrap(file).order(LE).also { it.position(start) }
        val out = ByteArrayOutputStream()
        var index = 0L
        while (true) {
            if (bb.remaining() < 36) throw CorruptDatabaseException("Block stream truncated")
            val mac = ByteArray(32); bb.get(mac)
            val size = bb.getInt()
            if (size < 0 || size > bb.remaining()) throw CorruptDatabaseException("Block has invalid size")
            val data = ByteArray(size); bb.get(data)
            val expected = Crypto.hmacSha256(
                blockHmacKey(index, hmacBase),
                ByteBuffer.allocate(8).order(LE).putLong(index).array(),
                ByteBuffer.allocate(4).order(LE).putInt(size).array(),
                data,
            )
            if (!Crypto.constantTimeEquals(expected, mac)) throw CorruptDatabaseException("Block $index failed its integrity check (file is damaged or was modified)")
            if (size == 0) break
            out.write(data)
            index++
        }
        return out.toByteArray()
    }

    private fun readHashedBlocks(plain: ByteArray, start: Int): ByteArray {
        val bb = ByteBuffer.wrap(plain).order(LE).also { it.position(start) }
        val out = ByteArrayOutputStream()
        var expectedIndex = 0L
        while (true) {
            if (bb.remaining() < 40) throw CorruptDatabaseException("Block stream truncated")
            val index = u32(bb)
            val hash = ByteArray(32); bb.get(hash)
            val size = bb.getInt()
            if (index != expectedIndex) throw CorruptDatabaseException("Block index mismatch")
            if (size < 0 || size > bb.remaining()) throw CorruptDatabaseException("Block has invalid size")
            if (size == 0) break
            val data = ByteArray(size); bb.get(data)
            if (!Crypto.constantTimeEquals(Crypto.sha256(data), hash)) throw CorruptDatabaseException("Block $index failed its integrity check (file is damaged or was modified)")
            out.write(data)
            expectedIndex++
        }
        return out.toByteArray()
    }

    private fun gunzip(b: ByteArray): ByteArray = try {
        GZIPInputStream(ByteArrayInputStream(b)).use { it.readBytes() }
    } catch (e: java.io.IOException) {
        throw CorruptDatabaseException("Payload is not valid gzip data", e)
    }

    private fun gzip(b: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(b) }
        return out.toByteArray()
    }

    // ------------------------------------------------------------------ write

    /**
     * Writes a complete database. Fresh seeds/IVs/stream keys are generated for every call (mutating [h] and [inner]);
     * [xml] is called once the header exists so it can embed the header hash and encrypt protected values.
     */
    fun encrypt(h: KdbxHeader, inner: InnerHeader?, composite: ByteArray, rnd: SecureRandom, xml: (WriteContext) -> ByteArray): ByteArray {
        h.masterSeed = ByteArray(32).also(rnd::nextBytes)
        h.iv = ByteArray(h.cipher.ivLength).also(rnd::nextBytes)
        val streamKey: ByteArray
        val streamId: Int
        if (h.isV4) {
            val kdf = h.kdf!!
            kdf.putBytes("S", ByteArray(32).also(rnd::nextBytes))
            val i = inner ?: throw IllegalStateException("4.x database lacks inner header")
            i.streamKey = ByteArray(64).also(rnd::nextBytes)
            if (i.streamId != InnerStream.ID_CHACHA20 && i.streamId != InnerStream.ID_SALSA20) i.streamId = InnerStream.ID_CHACHA20
            streamKey = i.streamKey; streamId = i.streamId
        } else {
            h.transformSeed = ByteArray(32).also(rnd::nextBytes)
            h.protectedStreamKey = ByteArray(32).also(rnd::nextBytes)
            h.streamStartBytes = ByteArray(32).also(rnd::nextBytes)
            h.innerStreamId = InnerStream.ID_SALSA20
            streamKey = h.protectedStreamKey!!; streamId = h.innerStreamId
        }
        val headerBytes = serializeHeader(h)
        val headerHash = Crypto.sha256(headerBytes)
        val xmlBytes = xml(WriteContext(headerHash) { InnerStream(streamId, streamKey) })
        val transformed = transform(h, composite)
        val master = Crypto.sha256(h.masterSeed, transformed)
        try {
            return if (h.isV4) encryptV4(h, inner!!, headerBytes, headerHash, xmlBytes, transformed, master)
            else encryptV3(h, headerBytes, xmlBytes, master)
        } finally {
            transformed.fill(0); master.fill(0)
        }
    }

    private fun encryptV3(h: KdbxHeader, headerBytes: ByteArray, xml: ByteArray, master: ByteArray): ByteArray {
        val body = if (h.compression == 1) gzip(xml) else xml
        val blocks = ByteArrayOutputStream()
        blocks.write(h.streamStartBytes!!)
        var index = 0L
        var off = 0
        while (off < body.size) {
            val n = minOf(BLOCK_SIZE, body.size - off)
            val data = body.copyOfRange(off, off + n)
            blocks.write(ByteBuffer.allocate(4).order(LE).putInt(index.toInt()).array())
            blocks.write(Crypto.sha256(data))
            blocks.write(ByteBuffer.allocate(4).order(LE).putInt(n).array())
            blocks.write(data)
            index++; off += n
        }
        blocks.write(ByteBuffer.allocate(4).order(LE).putInt(index.toInt()).array())
        blocks.write(ByteArray(32))
        blocks.write(ByteArray(4))
        val enc = Crypto.encrypt(h.cipher, master, h.iv, blocks.toByteArray())
        return headerBytes + enc
    }

    private fun encryptV4(h: KdbxHeader, inner: InnerHeader, headerBytes: ByteArray, headerHash: ByteArray, xml: ByteArray, transformed: ByteArray, master: ByteArray): ByteArray {
        val hmacBase = Crypto.sha512(h.masterSeed, transformed, byteArrayOf(1))
        try {
            val ih = ByteArrayOutputStream()
            fun field(id: Int, d: ByteArray) { ih.write(id); ih.write(ByteBuffer.allocate(4).order(LE).putInt(d.size).array()); ih.write(d) }
            field(1, ByteBuffer.allocate(4).order(LE).putInt(inner.streamId).array())
            field(2, inner.streamKey)
            inner.others.forEach { field(it.first, it.second) }
            field(0, ByteArray(0))
            ih.write(xml)
            val payload = if (h.compression == 1) gzip(ih.toByteArray()) else ih.toByteArray()
            val enc = Crypto.encrypt(h.cipher, master, h.iv, payload)
            val out = ByteArrayOutputStream()
            out.write(headerBytes)
            out.write(headerHash)
            out.write(Crypto.hmacSha256(headerHmacKey(hmacBase), headerBytes))
            var index = 0L
            var off = 0
            fun block(data: ByteArray) {
                val idx = ByteBuffer.allocate(8).order(LE).putLong(index).array()
                val size = ByteBuffer.allocate(4).order(LE).putInt(data.size).array()
                out.write(Crypto.hmacSha256(blockHmacKey(index, hmacBase), idx, size, data))
                out.write(size); out.write(data)
                index++
            }
            while (off < enc.size) {
                val n = minOf(BLOCK_SIZE, enc.size - off)
                block(enc.copyOfRange(off, off + n)); off += n
            }
            block(ByteArray(0))
            return out.toByteArray()
        } finally {
            hmacBase.fill(0)
        }
    }

    /** Fresh header for a new database. */
    fun newHeader(version: KdbxVersion, cipher: KdbxCipher, kdf: KdfSettings, rnd: SecureRandom): Pair<KdbxHeader, InnerHeader?> {
        val h = KdbxHeader(version.major, version.minor, cipher, 1, ByteArray(32), ByteArray(cipher.ivLength))
        if (version.major < 4) {
            if (kdf !is KdfSettings.AesKdf) throw UnsupportedKdbxException("KDBX 3.x supports only AES-KDF")
            if (cipher != KdbxCipher.AES256) throw UnsupportedKdbxException("KDBX 3.x supports only the AES cipher")
            h.transformRounds = kdf.rounds
            h.transformSeed = ByteArray(32); h.protectedStreamKey = ByteArray(32); h.streamStartBytes = ByteArray(32)
            return h to null
        }
        val vd = VariantDictionary()
        when (kdf) {
            is KdfSettings.AesKdf -> { vd.putBytes("\$UUID", KdfIds.AES); vd.putU64("R", kdf.rounds); vd.putBytes("S", ByteArray(32)) }
            is KdfSettings.Argon2 -> {
                vd.putBytes("\$UUID", if (kdf.id) KdfIds.ARGON2ID else KdfIds.ARGON2D)
                vd.putBytes("S", ByteArray(32)); vd.putU32("P", kdf.parallelism.toLong()); vd.putU64("M", kdf.memoryBytes)
                vd.putU64("I", kdf.iterations); vd.putU32("V", 0x13)
            }
        }
        h.kdf = vd
        return h to InnerHeader(InnerStream.ID_CHACHA20, ByteArray(64))
    }
}

enum class KdbxVersion(val major: Int, val minor: Int) { V3_1(3, 1), V4_0(4, 0), V4_1(4, 1) }
