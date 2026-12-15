package lh.tls

import lh.exec.CertInfo
import lh.model.LhYaml
import lh.model.TlsConfig
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.cert.X509Certificate

/** Result of storing a certificate: the PEM [file], the path as listed in the configuration, and whether it was already trusted there. */
data class AddedCertificate(val file: Path, val listedAs: String, val sha256: String, val alreadyPresent: Boolean)

/** One certificate of a trust list: where it is listed ([listedAs], [file]) and what it is. [error] is set when the entry cannot be read. */
data class TrustedCertificate(val listedAs: String, val file: Path, val info: CertInfo?, val error: String? = null)

/**
 * The user's own (app-level) TLS settings, `~/.lighthouse/tls.yaml`: the outermost layer, applying to every collection.
 * Location: `-Dlh.tls.config` / `LH_TLS_CONFIG`, else `tls.yaml` in `-Dlh.home` / `LH_HOME` / `~/.lighthouse`.
 * Certificates added through [addCertificate] are stored next to it in `certs/` and listed with relative paths.
 */
object TlsUserConfig {
    fun home(env: Map<String, String> = System.getenv()): Path =
        (System.getProperty("lh.home")?.takeIf { it.isNotBlank() } ?: env["LH_HOME"]?.takeIf { it.isNotBlank() })?.let(Path::of)
            ?: Path.of(System.getProperty("user.home"), ".lighthouse")

    fun path(env: Map<String, String> = System.getenv()): Path =
        (System.getProperty("lh.tls.config")?.takeIf { it.isNotBlank() } ?: env["LH_TLS_CONFIG"]?.takeIf { it.isNotBlank() })?.let(Path::of)
            ?: home(env).resolve("tls.yaml")

    fun certsDir(file: Path = path()): Path = (file.toAbsolutePath().parent ?: Path.of(".")).resolve("certs")

    /** Reads the file; a missing file is an empty configuration. A malformed file throws IllegalArgumentException naming it. */
    fun load(file: Path = path()): TlsConfig {
        if (!Files.isRegularFile(file)) return TlsConfig()
        val text = Files.readString(file)
        if (text.isBlank()) return TlsConfig()
        return try { LhYaml.decode(TlsConfig.serializer(), text) } catch (e: Exception) {
            throw IllegalArgumentException("Cannot read TLS settings $file: ${e.message?.lineSequence()?.firstOrNull()}", e)
        }
    }

    fun save(config: TlsConfig, file: Path = path()) {
        val text = HEADER + LhYaml.encode(TlsConfig.serializer(), config) + "\n"
        TlsFiles.writeAtomically(file, text)
    }

    fun layer(file: Path = path()): TlsLayer = TlsLayer(load(file), file.toAbsolutePath().parent, "app settings")

    fun certificates(file: Path = path()): List<TrustedCertificate> = TlsFiles.describe(load(file).trustedCerts, file.toAbsolutePath().parent)

    /** Stores [pem] (first certificate) under `certs/` and lists it. Idempotent per certificate. */
    fun addCertificate(pem: String, file: Path = path()): AddedCertificate {
        val cert = TlsFiles.singleCertificate(pem)
        val base = file.toAbsolutePath().parent
        val cfg = load(file)
        TlsFiles.findListed(cert, cfg.trustedCerts, base)?.let { return it }
        val stored = TlsFiles.storePem(cert, certsDir(file))
        val listed = "certs/" + stored.fileName.toString()
        save(cfg.copy(trustedCerts = cfg.trustedCerts + listed), file)
        return AddedCertificate(stored, listed, CertUtil.sha256(cert), false)
    }

    /** Unlists every entry that consists of exactly the certificate with [sha256]; files under `certs/` are deleted. Returns the number removed. */
    fun removeCertificate(sha256: String, file: Path = path()): Int {
        val cfg = load(file)
        val base = file.toAbsolutePath().parent
        val (drop, keep) = TlsFiles.partitionBySha(cfg.trustedCerts, base, sha256)
        if (drop.isEmpty()) return 0
        save(cfg.copy(trustedCerts = keep), file)
        TlsFiles.deleteOwned(drop, base, certsDir(file))
        return drop.size
    }

    private const val HEADER = "# Lighthouse TLS settings for this user (all collections). See docs/tls.md.\n"
}

/** File helpers shared by the app-level list and the collection/folder lists (module storage). */
object TlsFiles {
    fun singleCertificate(pem: String): X509Certificate =
        CertUtil.parsePem(pem).firstOrNull() ?: throw IllegalArgumentException("No PEM certificate found in the given text")

    /** Writes [cert] as `<cn>-<sha8>.pem` into [dir] (created if needed); an existing identical file is reused. */
    fun storePem(cert: X509Certificate, dir: Path): Path {
        Files.createDirectories(dir)
        val target = dir.resolve(CertUtil.fileStem(cert) + ".pem")
        val pem = CertUtil.toPem(cert)
        if (!Files.isRegularFile(target) || Files.readString(target) != pem) writeAtomically(target, pem)
        return target
    }

    /** The existing list entry that already makes [cert] trusted (a file containing it), if any. */
    fun findListed(cert: X509Certificate, listed: List<String>, baseDir: Path?): AddedCertificate? {
        val fp = CertUtil.sha256(cert)
        for (entry in listed) {
            val p = Path.of(TlsLayers.absolute(entry, baseDir))
            val certs = runCatching { CertFiles.loadEntry(p) }.getOrDefault(emptyList())
            if (certs.any { CertUtil.sha256(it) == fp }) return AddedCertificate(p, entry, fp, true)
        }
        return null
    }

    /** Splits [listed] into (entries that are exactly the one certificate [sha256], the rest). Bundles with several certificates are kept. */
    fun partitionBySha(listed: List<String>, baseDir: Path?, sha256: String): Pair<List<String>, List<String>> {
        val want = CertUtil.normalizeFingerprint(sha256)
        return listed.partition { entry ->
            val certs = runCatching { CertFiles.loadEntry(Path.of(TlsLayers.absolute(entry, baseDir))) }.getOrDefault(emptyList())
            certs.size == 1 && CertUtil.normalizeFingerprint(CertUtil.sha256(certs[0])).startsWith(want) && want.length >= 8
        }
    }

    /** Deletes the files of [entries] that live inside [ownedDir] (certificates Lighthouse stored itself); other files are left alone. */
    fun deleteOwned(entries: List<String>, baseDir: Path?, ownedDir: Path) {
        val owned = ownedDir.toAbsolutePath().normalize()
        for (e in entries) {
            val p = Path.of(TlsLayers.absolute(e, baseDir))
            if (p.startsWith(owned)) runCatching { Files.deleteIfExists(p) }
        }
    }

    fun describe(listed: List<String>, baseDir: Path?): List<TrustedCertificate> = listed.flatMap { entry ->
        val p = Path.of(TlsLayers.absolute(entry, baseDir))
        try {
            CertFiles.loadEntry(p).map { TrustedCertificate(entry, p, CertUtil.info(it)) }
        } catch (e: Exception) {
            listOf(TrustedCertificate(entry, p, null, e.message ?: e.javaClass.simpleName))
        }
    }

    fun writeAtomically(file: Path, text: String) {
        val dir = file.toAbsolutePath().parent
        Files.createDirectories(dir)
        val tmp = Files.createTempFile(dir, ".lh-", ".tmp")
        try {
            Files.writeString(tmp, text)
            var last: Exception? = null
            repeat(5) { attempt ->
                try {
                    try { Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
                    catch (_: AtomicMoveNotSupportedException) { Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING) }
                    return
                } catch (e: java.io.IOException) { last = e; Thread.sleep(20L * (attempt + 1)) }
            }
            throw last ?: java.io.IOException("could not write $file")
        } finally {
            runCatching { Files.deleteIfExists(tmp) }
        }
    }
}
