package lh.keepass

import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import kotlin.concurrent.withLock

/** In-memory AES-GCM wrapper for protected values while the database is unlocked; the key dies on lock. */
internal class SessionVault {
    private var key: ByteArray? = ByteArray(32).also { SecureRandom().nextBytes(it) }
    private val rnd = SecureRandom()

    fun seal(plain: ByteArray): String {
        val k = key ?: throw DatabaseLockedException()
        val nonce = ByteArray(12).also(rnd::nextBytes)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(k, "AES"), GCMParameterSpec(128, nonce))
        return Base64.getEncoder().encodeToString(nonce + c.doFinal(plain))
    }

    fun open(sealed: String): ByteArray {
        val k = key ?: throw DatabaseLockedException()
        val raw = Base64.getDecoder().decode(sealed)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(k, "AES"), GCMParameterSpec(128, raw.copyOfRange(0, 12)))
        return c.doFinal(raw, 12, raw.size - 12)
    }

    fun destroy() { key?.fill(0); key = null }
}

internal object CompositeKey {
    fun build(password: CharArray?, keyFile: Path?): ByteArray {
        require(password != null || keyFile != null) { "A password or a key file is required" }
        val parts = ArrayList<ByteArray>()
        try {
            if (password != null) {
                val bb = Charsets.UTF_8.encode(CharBuffer.wrap(password))
                val pw = ByteArray(bb.remaining()); bb.get(pw); bb.array().fill(0)
                parts += Crypto.sha256(pw); pw.fill(0)
            }
            if (keyFile != null) {
                val raw = try { Files.readAllBytes(keyFile) } catch (e: java.io.IOException) { throw KdbxException("Cannot read key file: ${e.javaClass.simpleName}", e) }
                parts += keyFileHash(raw); raw.fill(0)
            }
            return Crypto.sha256(*parts.toTypedArray())
        } finally {
            parts.forEach { it.fill(0) }
        }
    }

    fun keyFileHash(b: ByteArray): ByteArray {
        xmlKeyFile(b)?.let { return it }
        if (b.size == 32) return b.copyOf()
        if (b.size == 64 && b.all { it.toInt().toChar().isHexDigit() }) return unhex(String(b, Charsets.US_ASCII))
        return Crypto.sha256(b)
    }

    private fun Char.isHexDigit() = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

    private fun unhex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun xmlKeyFile(b: ByteArray): ByteArray? {
        val first = b.firstOrNull { !it.toInt().toChar().isWhitespace() && it.toInt() != 0xEF && it.toInt() != 0xBB && it.toInt() != 0xBF } ?: return null
        if (first.toInt().toChar() != '<') return null
        val doc = try { Xml.parse(b) } catch (e: Exception) { return null }
        val root = doc.documentElement
        if (root.tagName != "KeyFile") return null
        val version = Xml.child(Xml.child(root, "Meta"), "Version")?.textContent?.trim() ?: return null
        val data = Xml.child(Xml.child(root, "Key"), "Data") ?: return null
        return if (version.startsWith("2")) {
            val hexText = data.textContent.filter { !it.isWhitespace() }
            if (hexText.length != 64 || !hexText.all { it.isHexDigit() }) throw KdbxException("Key file (v2) has malformed key data")
            val key = unhex(hexText)
            val expected = data.getAttribute("Hash").replace(" ", "")
            if (expected.isNotEmpty() && !expected.equals(Crypto.sha256(key).copyOf(4).joinToString("") { "%02x".format(it) }, ignoreCase = true)) {
                throw KdbxException("Key file (v2) failed its integrity check")
            }
            key
        } else {
            val key = try { Base64.getMimeDecoder().decode(data.textContent.trim()) } catch (e: IllegalArgumentException) { throw KdbxException("Key file (v1) has malformed key data") }
            if (key.size == 32) key else Crypto.sha256(key)
        }
    }
}

internal object Xml {
    fun parse(bytes: ByteArray): Document {
        val f = DocumentBuilderFactory.newInstance()
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        f.isXIncludeAware = false
        f.isExpandEntityReferences = false
        return f.newDocumentBuilder().parse(ByteArrayInputStream(bytes))
    }

    fun serialize(doc: Document): ByteArray {
        doc.xmlStandalone = true
        val tf = TransformerFactory.newInstance()
        tf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        val t = tf.newTransformer()
        t.setOutputProperty(OutputKeys.ENCODING, "UTF-8")
        t.setOutputProperty(OutputKeys.INDENT, "no")
        val out = ByteArrayOutputStream()
        t.transform(DOMSource(doc), StreamResult(out))
        return out.toByteArray()
    }

    fun children(e: Element?, name: String): List<Element> {
        if (e == null) return emptyList()
        val out = ArrayList<Element>()
        var n: Node? = e.firstChild
        while (n != null) { if (n is Element && n.tagName == name) out += n; n = n.nextSibling }
        return out
    }

    fun child(e: Element?, name: String): Element? = children(e, name).firstOrNull()

    fun isProtected(e: Element) = e.getAttribute("Protected").equals("True", ignoreCase = true)

    /** Every element flagged `Protected="True"`, in document order (the inner stream's order). */
    fun protectedElements(doc: Document): List<Element> {
        val all = doc.getElementsByTagName("*")
        val out = ArrayList<Element>()
        for (i in 0 until all.length) (all.item(i) as Element).takeIf { isProtected(it) }?.let { out += it }
        return out
    }
}

/**
 * A KeePass KDBX 3.1 / 4.x database opened for reading and writing (FR-ENV-08..10).
 *
 * - Protected values (passwords, protected custom fields) are re-encrypted in memory with a per-session key and
 *   only decrypted on access; [lock] (explicit or idle) destroys the session key and the decrypted model.
 * - Unknown XML elements, attachments, history and icons are preserved on save.
 * - [save] is atomic (temp + fsync + rename), keeps a `.bak`, verifies by re-decrypting before replacing the file, and
 *   refuses to overwrite a file that changed on disk since it was opened (unless forced).
 * - JVM limitation: Strings handed out by [Entry.field] cannot be zeroized; use [Entry.fieldChars] when possible.
 * Thread-safe.
 */
class KeePassDatabase private constructor(val path: Path, idleLockMillis: Long) : AutoCloseable {
    private val mutex = ReentrantLock()
    private val rnd = SecureRandom()

    private var composite: ByteArray? = null
    private var header: KdbxHeader? = null
    private var inner: InnerHeader? = null
    private var doc: Document? = null
    private var vault: SessionVault? = null
    private var openedHash: ByteArray = ByteArray(0)
    private var dirty = false
    private val snapshotted = java.util.IdentityHashMap<Element, Boolean>()
    @Volatile private var lastAccess = System.nanoTime()
    private var idleTask: ScheduledFuture<*>? = null

    /** Idle timeout in milliseconds; 0 disables auto-lock. */
    @Volatile var idleLockMillis: Long = idleLockMillis
        set(v) { field = v; rescheduleIdle() }

    /** Called after the database locked; the argument is true when unsaved changes were discarded. */
    @Volatile var onLock: ((discardedChanges: Boolean) -> Unit)? = null

    val isLocked: Boolean get() = mutex.withLock { doc == null }
    val isDirty: Boolean get() = mutex.withLock { dirty }
    val formatVersion: String get() = mutex.withLock { requireOpen().first.versionString }
    val cipher: KdbxCipher get() = mutex.withLock { requireOpen().first.cipher }

    init { rescheduleIdle() }

    // ------------------------------------------------------------------ open / create

    companion object {
        private val scheduler = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "keepass-idle-lock").apply { isDaemon = true } }
            .also { it.removeOnCancelPolicy = true }

        private val TIME_V3: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC)
        private const val EPOCH_OFFSET = 62_135_596_800L // seconds between 0001-01-01 and 1970-01-01
        val STANDARD_FIELDS: Set<String> = linkedSetOf("Title", "UserName", "Password", "URL", "Notes")

        /** Opens and decrypts [path]. The caller should zero [password] afterwards; this class never keeps it. */
        @JvmStatic
        @JvmOverloads
        fun open(path: Path, password: CharArray? = null, keyFile: Path? = null, idleLockMillis: Long = 0): KeePassDatabase {
            val db = KeePassDatabase(path, idleLockMillis)
            try { db.load(password, keyFile) } catch (e: Throwable) { db.close(); throw e }
            return db
        }

        /** Creates (and writes) a new empty database. Fails when [path] exists unless [overwrite]. */
        @JvmStatic
        @JvmOverloads
        fun create(
            path: Path, password: CharArray? = null, keyFile: Path? = null, name: String = "Database",
            version: KdbxVersion = KdbxVersion.V4_0, cipher: KdbxCipher = if (version.major >= 4) KdbxCipher.CHACHA20 else KdbxCipher.AES256,
            kdf: KdfSettings = if (version.major >= 4) KdfSettings.Argon2() else KdfSettings.AesKdf(),
            idleLockMillis: Long = 0, overwrite: Boolean = false,
        ): KeePassDatabase {
            if (!overwrite && Files.exists(path)) throw KdbxException("Refusing to overwrite existing file")
            val db = KeePassDatabase(path, idleLockMillis)
            try {
                db.mutex.withLock {
                    db.composite = CompositeKey.build(password, keyFile)
                    val (h, ih) = KdbxFormat.newHeader(version, cipher, kdf, db.rnd)
                    db.header = h; db.inner = ih
                    db.vault = SessionVault()
                    db.doc = newDocument(name, version.major >= 4)
                    db.dirty = true
                    db.openedHash = ByteArray(0)
                    db.saveLocked(force = true)
                }
            } catch (e: Throwable) { db.close(); throw e }
            return db
        }

        private fun newDocument(name: String, v4: Boolean): Document {
            val now = timeString(Instant.now(), v4)
            val xml = """<?xml version="1.0" encoding="utf-8" standalone="yes"?><KeePassFile><Meta><Generator>Lighthouse</Generator><DatabaseName>${esc(name)}</DatabaseName><DatabaseNameChanged>$now</DatabaseNameChanged><MemoryProtection><ProtectTitle>False</ProtectTitle><ProtectUserName>False</ProtectUserName><ProtectPassword>True</ProtectPassword><ProtectURL>False</ProtectURL><ProtectNotes>False</ProtectNotes></MemoryProtection><RecycleBinEnabled>True</RecycleBinEnabled></Meta><Root><Group><UUID>${newUuid()}</UUID><Name>${esc(name)}</Name><Notes></Notes><IconID>48</IconID><IsExpanded>True</IsExpanded></Group><DeletedObjects></DeletedObjects></Root></KeePassFile>"""
            return Xml.parse(xml.toByteArray(Charsets.UTF_8))
        }

        private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        private fun newUuid(): String = encodeUuid(UUID.randomUUID())
        internal fun encodeUuid(u: UUID): String = Base64.getEncoder().encodeToString(
            ByteBuffer.allocate(16).putLong(u.mostSignificantBits).putLong(u.leastSignificantBits).array(),
        )
        internal fun decodeUuid(b64: String): UUID? = try {
            Base64.getDecoder().decode(b64.trim()).takeIf { it.size == 16 }?.let { ByteBuffer.wrap(it).let { bb -> UUID(bb.getLong(), bb.getLong()) } }
        } catch (e: IllegalArgumentException) { null }

        internal fun timeString(t: Instant, v4: Boolean): String =
            if (v4) Base64.getEncoder().encodeToString(ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN).putLong(t.epochSecond + EPOCH_OFFSET).array())
            else TIME_V3.format(t)
    }

    private fun load(password: CharArray?, keyFile: Path?) = mutex.withLock {
        val bytes = try { Files.readAllBytes(path) } catch (e: java.io.IOException) { throw KdbxException("Cannot read database: ${e.javaClass.simpleName}", e) }
        val comp = CompositeKey.build(password, keyFile)
        try {
            val d = KdbxFormat.decrypt(bytes, comp)
            val document = try { Xml.parse(d.xml) } catch (e: Exception) { throw CorruptDatabaseException("Database XML is invalid", e) }
            val v = SessionVault()
            try {
                decodeProtected(document, InnerStream(d.innerStreamId, d.innerStreamKey), v)
            } catch (e: Throwable) { v.destroy(); throw e }
            d.innerStreamKey.fill(0)
            header = d.header; inner = d.inner; doc = document; vault = v; composite = comp
            openedHash = Crypto.sha256(bytes); dirty = false
            if (document.documentElement.tagName != "KeePassFile" || rootGroupElement() == null) throw CorruptDatabaseException("Database XML lacks a root group")
            touch()
        } catch (e: Throwable) {
            comp.fill(0)
            composite = null; header = null; inner = null; doc = null; vault?.destroy(); vault = null
            throw e
        }
    }

    /** Re-opens a locked database. Unsaved changes were discarded when it locked. */
    fun unlock(password: CharArray? = null, keyFile: Path? = null) = mutex.withLock {
        if (doc != null) return@withLock
        load(password, keyFile)
    }

    // --------------------------------------------------------------------- locking

    /** Zeroes the key material and drops the decrypted model. Unsaved changes are discarded. */
    fun lock() {
        var discarded = false
        mutex.withLock {
            if (doc == null) return
            discarded = dirty
            composite?.fill(0); composite = null
            vault?.destroy(); vault = null
            header?.let { h -> h.masterSeed.fill(0); h.protectedStreamKey?.fill(0); h.streamStartBytes?.fill(0) }
            inner?.streamKey?.fill(0)
            header = null; inner = null; doc = null; dirty = false; snapshotted.clear()
        }
        onLock?.invoke(discarded)
    }

    override fun close() { idleTask?.cancel(false); lock() }

    private fun touch() { lastAccess = System.nanoTime() }

    private fun rescheduleIdle() {
        idleTask?.cancel(false)
        val ms = idleLockMillis
        if (ms <= 0) { idleTask = null; return }
        val period = maxOf(20L, ms / 4)
        idleTask = scheduler.scheduleWithFixedDelay({
            if (!isLockedNoWait() && (System.nanoTime() - lastAccess) / 1_000_000 >= ms) lock()
        }, period, period, TimeUnit.MILLISECONDS)
    }

    private fun isLockedNoWait(): Boolean = doc == null

    private fun requireOpen(): Triple<KdbxHeader, Document, SessionVault> {
        val d = doc ?: throw DatabaseLockedException()
        touch()
        return Triple(header!!, d, vault!!)
    }

    // -------------------------------------------------------------------- browsing

    private fun rootGroupElement(): Element? = Xml.child(Xml.child(doc?.documentElement, "Root"), "Group")

    private fun groupName(g: Element) = Xml.child(g, "Name")?.textContent ?: ""

    fun root(): Group = mutex.withLock { requireOpen(); Group(rootGroupElement()!!, null) }

    /** Entries matching `Group/Sub/Title` (root group name optional; `\/` escapes a slash). Usually 0 or 1 result. */
    fun findEntries(entryPath: String): List<Entry> = mutex.withLock {
        requireOpen()
        val segs = splitPath(entryPath)
        if (segs.isEmpty()) return@withLock emptyList()
        val root = rootGroupElement()!!
        var found = resolve(root, segs)
        if (found.isEmpty() && segs.size > 1 && groupName(root).equals(segs[0], ignoreCase = true)) found = resolve(root, segs.drop(1))
        found.map { Entry(it) }
    }

    fun findEntry(entryPath: String): Entry? = findEntries(entryPath).firstOrNull()

    fun findEntryByUuid(uuid: UUID): Entry? = mutex.withLock {
        val (_, d, _) = requireOpen()
        val all = d.getElementsByTagName("Entry")
        for (i in 0 until all.length) {
            val e = all.item(i) as Element
            if (isHistory(e)) continue
            if (decodeUuid(Xml.child(e, "UUID")?.textContent ?: "") == uuid) return@withLock Entry(e)
        }
        null
    }

    fun allEntries(): List<Entry> = mutex.withLock {
        val (_, d, _) = requireOpen()
        val all = d.getElementsByTagName("Entry")
        (0 until all.length).map { all.item(it) as Element }.filter { !isHistory(it) }.map { Entry(it) }
    }

    private fun isHistory(e: Element) = (e.parentNode as? Element)?.tagName == "History"

    private fun splitPath(p: String): List<String> {
        val out = ArrayList<String>(); val sb = StringBuilder(); var i = 0
        while (i < p.length) {
            val c = p[i]
            if (c == '\\' && i + 1 < p.length) { sb.append(p[i + 1]); i += 2; continue }
            if (c == '/') { if (sb.isNotEmpty()) out += sb.toString(); sb.setLength(0) } else sb.append(c)
            i++
        }
        if (sb.isNotEmpty()) out += sb.toString()
        return out
    }

    private fun resolve(start: Element, segs: List<String>): List<Element> {
        if (segs.size == 1) {
            val entries = Xml.children(start, "Entry")
            val exact = entries.filter { entryTitle(it) == segs[0] }
            return exact.ifEmpty { entries.filter { entryTitle(it).equals(segs[0], ignoreCase = true) } }
        }
        val groups = Xml.children(start, "Group")
        val matches = groups.filter { groupName(it) == segs[0] }.ifEmpty { groups.filter { groupName(it).equals(segs[0], ignoreCase = true) } }
        return matches.flatMap { resolve(it, segs.drop(1)) }
    }

    private fun entryTitle(entry: Element): String = fieldElement(entry, "Title")?.let { Xml.child(it, "Value")?.textContent } ?: ""

    private fun fieldElement(entry: Element, name: String): Element? =
        Xml.children(entry, "String").firstOrNull { Xml.child(it, "Key")?.textContent == name }

    // -------------------------------------------------------------------- mutation

    fun createGroup(parent: Group, name: String): Group = mutex.withLock {
        val (h, d, _) = requireOpen()
        val el = d.createElement("Group")
        el.appendChild(text(d, "UUID", newUuid())); el.appendChild(text(d, "Name", name)); el.appendChild(text(d, "Notes", ""))
        el.appendChild(text(d, "IconID", "48")); el.appendChild(text(d, "IsExpanded", "True"))
        parent.el.appendChild(el)
        dirty = true
        Group(el, parent.el).also { stamp(el, h) }
    }

    fun createEntry(
        group: Group, title: String, userName: String = "", password: CharArray? = null, url: String = "", notes: String = "",
    ): Entry = mutex.withLock {
        val (h, d, v) = requireOpen()
        val el = d.createElement("Entry")
        el.appendChild(text(d, "UUID", newUuid())); el.appendChild(text(d, "IconID", "0"))
        val times = d.createElement("Times")
        val now = timeString(Instant.now(), h.isV4)
        listOf("CreationTime", "LastModificationTime", "LastAccessTime", "ExpiryTime", "LocationChanged").forEach { times.appendChild(text(d, it, now)) }
        times.appendChild(text(d, "Expires", "False")); times.appendChild(text(d, "UsageCount", "0"))
        el.appendChild(times)
        fun str(key: String, value: String, prot: Boolean = false) {
            val s = d.createElement("String"); s.appendChild(text(d, "Key", key))
            val ve = d.createElement("Value")
            if (prot) { ve.setAttribute("Protected", "True"); ve.textContent = v.seal(value.toByteArray(Charsets.UTF_8)) } else ve.textContent = value
            s.appendChild(ve); el.appendChild(s)
        }
        str("Title", title); str("UserName", userName)
        val pw = password?.let { String(it) } ?: ""
        str("Password", pw, prot = true)
        str("URL", url); str("Notes", notes)
        val at = d.createElement("AutoType"); at.appendChild(text(d, "Enabled", "True")); at.appendChild(text(d, "DataTransferObfuscation", "0")); el.appendChild(at)
        el.appendChild(d.createElement("History"))
        group.el.appendChild(el)
        dirty = true
        snapshotted[el] = true // a brand-new entry has no previous state worth keeping in history
        Entry(el)
    }

    fun deleteEntry(entry: Entry) = mutex.withLock {
        val (h, d, _) = requireOpen()
        entry.el.parentNode?.removeChild(entry.el)
        recordDeleted(d, h, Xml.child(entry.el, "UUID")?.textContent)
        dirty = true
    }

    fun deleteGroup(group: Group) = mutex.withLock {
        val (h, d, _) = requireOpen()
        require(group.el !== rootGroupElement()) { "Cannot delete the root group" }
        group.el.parentNode?.removeChild(group.el)
        recordDeleted(d, h, Xml.child(group.el, "UUID")?.textContent)
        dirty = true
    }

    private fun recordDeleted(d: Document, h: KdbxHeader, uuid: String?) {
        if (uuid == null) return
        val root = d.documentElement.let { Xml.child(it, "Root") } ?: return
        val container = Xml.child(root, "DeletedObjects") ?: d.createElement("DeletedObjects").also { root.appendChild(it) }
        val o = d.createElement("DeletedObject")
        o.appendChild(text(d, "UUID", uuid)); o.appendChild(text(d, "DeletionTime", timeString(Instant.now(), h.isV4)))
        container.appendChild(o)
    }

    private fun text(d: Document, name: String, value: String): Element = d.createElement(name).also { it.textContent = value }

    private fun stamp(el: Element, h: KdbxHeader) {
        val times = Xml.child(el, "Times") ?: return
        Xml.child(times, "LastModificationTime")?.textContent = timeString(Instant.now(), h.isV4)
    }

    // ----------------------------------------------------------------------- save

    /** Atomically writes the database. Throws [ExternalModificationException] if the file changed since opening/last save. */
    fun save(force: Boolean = false) = mutex.withLock { requireOpen(); saveLocked(force) }

    private fun saveLocked(force: Boolean) {
        val (h, d, v) = requireOpen()
        val current = if (Files.exists(path)) Files.readAllBytes(path) else null
        if (!force && current != null && !MessageDigest.isEqual(Crypto.sha256(current), openedHash)) throw ExternalModificationException()
        val expected = contentDigest(d, v)
        val comp = composite!!
        val bytes = KdbxFormat.encrypt(h, inner, comp, rnd) { ctx -> serializeForWrite(d, v, h, ctx) }
        // Verify before replacing anything on disk: decrypt what we are about to write and compare content.
        val dec = KdbxFormat.decrypt(bytes, comp)
        val verifyDoc = Xml.parse(dec.xml)
        decodeProtected(verifyDoc, InnerStream(dec.innerStreamId, dec.innerStreamKey), v)
        if (contentDigest(verifyDoc, v) != expected) throw CorruptDatabaseException("Verification of the new file failed; the existing database was not changed")

        val dir = path.toAbsolutePath().parent ?: Path.of(".")
        val tmp = Files.createTempFile(dir, ".${path.fileName}.", ".tmp")
        try {
            java.nio.channels.FileChannel.open(tmp, StandardOpenOption.WRITE).use { ch ->
                ch.write(java.nio.ByteBuffer.wrap(bytes))
                ch.force(true)
            }
            if (current != null) {
                runCatching { Files.setPosixFilePermissions(tmp, Files.getPosixFilePermissions(path)) }
                Files.write(path.resolveSibling(path.fileName.toString() + ".bak"), current)
            }
            try {
                Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(tmp)
        }
        openedHash = Crypto.sha256(bytes)
        dirty = false
        snapshotted.clear()
    }

    private fun serializeForWrite(d: Document, v: SessionVault, h: KdbxHeader, ctx: WriteContext): ByteArray {
        val clone = d.cloneNode(true) as Document
        if (!h.isV4) {
            val meta = Xml.child(clone.documentElement, "Meta")
            if (meta != null) {
                val hh = Xml.child(meta, "HeaderHash") ?: clone.createElement("HeaderHash").also { meta.insertBefore(it, meta.firstChild) }
                hh.textContent = Base64.getEncoder().encodeToString(ctx.headerHash)
            }
        }
        val stream = ctx.newInnerStream()
        for (el in Xml.protectedElements(clone)) {
            val plain = v.open(el.textContent)
            el.textContent = Base64.getEncoder().encodeToString(stream.xor(plain))
            plain.fill(0)
        }
        return Xml.serialize(clone)
    }

    /** Replaces inner-stream ciphertext of every protected element with session-sealed text, in document order. */
    private fun decodeProtected(document: Document, stream: InnerStream, v: SessionVault) {
        for (el in Xml.protectedElements(document)) {
            val raw = try { Base64.getMimeDecoder().decode(el.textContent.trim()) } catch (e: IllegalArgumentException) { throw CorruptDatabaseException("Protected value is not valid base64") }
            val plain = stream.xor(raw)
            el.textContent = v.seal(plain)
            plain.fill(0)
        }
    }

    private fun contentDigest(document: Document, v: SessionVault): String {
        val md = MessageDigest.getInstance("SHA-256")
        fun add(s: String) { md.update(s.toByteArray(Charsets.UTF_8)); md.update(0) }
        val all = document.getElementsByTagName("Entry")
        for (i in 0 until all.length) {
            val e = all.item(i) as Element
            add("E:" + (Xml.child(e, "UUID")?.textContent ?: "") + (if (isHistory(e)) ":h" else ""))
            for (s in Xml.children(e, "String")) {
                val ve = Xml.child(s, "Value")
                add(Xml.child(s, "Key")?.textContent ?: "")
                if (ve != null && Xml.isProtected(ve)) { val p = v.open(ve.textContent); md.update(p); p.fill(0); md.update(0) }
                else add(ve?.textContent ?: "")
            }
        }
        val groups = document.getElementsByTagName("Group")
        for (i in 0 until groups.length) add("G:" + groupName(groups.item(i) as Element))
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    // ------------------------------------------------------------------ test access

    internal fun rawDocumentForTests(): Document = mutex.withLock { requireOpen().second }
    internal fun compositeKeyForTests(): ByteArray? = composite
    internal fun innerHeaderForTests(): InnerHeader? = inner
    internal fun headerForTests(): KdbxHeader? = header
    internal fun markDirtyForTests() { dirty = true }

    // ------------------------------------------------------------------- handles

    inner class Group internal constructor(internal val el: Element, private val parentEl: Element?) {
        val name: String get() = mutex.withLock { requireOpen(); groupName(el) }
        val uuid: UUID? get() = mutex.withLock { requireOpen(); decodeUuid(Xml.child(el, "UUID")?.textContent ?: "") }
        val isRoot: Boolean get() = parentEl == null
        val groups: List<Group> get() = mutex.withLock { requireOpen(); Xml.children(el, "Group").map { Group(it, el) } }
        val entries: List<Entry> get() = mutex.withLock { requireOpen(); Xml.children(el, "Entry").map { Entry(it) } }
    }

    inner class Entry internal constructor(internal val el: Element) {
        val uuid: UUID? get() = mutex.withLock { requireOpen(); decodeUuid(Xml.child(el, "UUID")?.textContent ?: "") }
        val title: String get() = mutex.withLock { requireOpen(); entryTitle(el) }

        /** Path relative to the root group, e.g. `Web/Github`; slashes in names are escaped with a backslash. */
        val path: String get() = mutex.withLock {
            requireOpen()
            val names = ArrayList<String>()
            var p = el.parentNode as? Element
            while (p != null && p.tagName == "Group" && p !== rootGroupElement()) { names += groupName(p); p = p.parentNode as? Element }
            (names.asReversed() + entryTitle(el)).joinToString("/") { it.replace("\\", "\\\\").replace("/", "\\/") }
        }

        val fieldNames: List<String> get() = mutex.withLock {
            requireOpen(); Xml.children(el, "String").mapNotNull { Xml.child(it, "Key")?.textContent }
        }

        val attachmentNames: List<String> get() = mutex.withLock {
            requireOpen(); Xml.children(el, "Binary").mapNotNull { Xml.child(it, "Key")?.textContent }
        }

        val historyCount: Int get() = mutex.withLock { requireOpen(); Xml.children(Xml.child(el, "History"), "Entry").size }

        fun hasField(name: String): Boolean = mutex.withLock { requireOpen(); fieldElement(el, name) != null }

        fun isProtected(name: String): Boolean = mutex.withLock {
            requireOpen(); fieldElement(el, name)?.let { Xml.child(it, "Value") }?.let { Xml.isProtected(it) } ?: false
        }

        /** Value as a String (cannot be zeroized), or null when the field does not exist. */
        fun field(name: String): String? = fieldChars(name)?.let { String(it) }

        /** Value as a char array the caller should zero after use, or null when the field does not exist. */
        fun fieldChars(name: String): CharArray? = mutex.withLock {
            val (_, _, v) = requireOpen()
            val ve = fieldElement(el, name)?.let { Xml.child(it, "Value") } ?: return@withLock null
            if (!Xml.isProtected(ve)) return@withLock ve.textContent.toCharArray()
            val plain = v.open(ve.textContent)
            val cb = Charsets.UTF_8.decode(ByteBuffer.wrap(plain))
            val chars = CharArray(cb.remaining()); cb.get(chars)
            plain.fill(0); cb.array().fill('\u0000')
            chars
        }

        /**
         * Sets a field, creating it if needed. [protect] null keeps the existing protection (Password defaults to protected).
         * The previous state is kept in the entry's history (once per save cycle), as KeePass does.
         */
        fun set(name: String, value: CharArray, protect: Boolean? = null) = mutex.withLock {
            val (h, d, v) = requireOpen()
            snapshotForHistory(d, h)
            var s = fieldElement(el, name)
            if (s == null) {
                s = d.createElement("String")
                s.appendChild(text(d, "Key", name)); s.appendChild(d.createElement("Value"))
                val last = Xml.children(el, "String").lastOrNull()
                if (last != null) el.insertBefore(s, last.nextSibling) else el.appendChild(s)
            }
            val ve = Xml.child(s, "Value")!!
            val prot = protect ?: if (ve.hasAttribute("Protected")) Xml.isProtected(ve) else name == "Password"
            if (prot) {
                val bb = Charsets.UTF_8.encode(CharBuffer.wrap(value)); val bytes = ByteArray(bb.remaining()); bb.get(bytes)
                ve.setAttribute("Protected", "True"); ve.textContent = v.seal(bytes); bytes.fill(0)
            } else {
                ve.removeAttribute("Protected"); ve.textContent = String(value)
            }
            stamp(el, h)
            dirty = true
        }

        fun set(name: String, value: String, protect: Boolean? = null) = set(name, value.toCharArray(), protect)

        /** Removes a custom field. The five standard fields are cleared instead of removed. */
        fun remove(name: String) = mutex.withLock {
            val (h, d, _) = requireOpen()
            val s = fieldElement(el, name) ?: return@withLock
            snapshotForHistory(d, h)
            if (name in STANDARD_FIELDS) { Xml.child(s, "Value")?.let { it.textContent = ""; it.removeAttribute("Protected") } }
            else el.removeChild(s)
            stamp(el, h)
            dirty = true
        }

        private fun snapshotForHistory(d: Document, h: KdbxHeader) {
            if (snapshotted.put(el, true) != null) return // already snapshotted in this save cycle
            val copy = el.cloneNode(true) as Element
            Xml.child(copy, "History")?.let { copy.removeChild(it) }
            val history = Xml.child(el, "History") ?: d.createElement("History").also { el.appendChild(it) }
            history.appendChild(copy)
        }
    }
}
