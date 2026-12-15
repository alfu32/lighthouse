package lh.app.vm

import lh.exec.CertInfo
import lh.exec.TlsFailureReason
import lh.model.TlsConfig
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * TLS trust as the user sees it (FR-TLS). The model is deliberately small, two choices only:
 *
 *  A. **Allow everything**: `verify = false`, no certificate checks at all.
 *  B. **Trust store + my certificates**: the Java trust store (optionally merged with the operating system store, default on)
 *     plus a LIST OF CERTIFICATES that lives in the app config, in a collection, a folder or a request. Layers accumulate from the
 *     outside in. A certificate can be added from a file or, after a request failed on trust, from the failure card.
 *
 * Entry semantics (core-tls): a listed certificate with the same SHA-256 as the LEAF the server presents is accepted as is
 * (even self-signed, expired or for another host name: the user added exactly that certificate; a changed certificate fails
 * again). A listed CA that issued the presented chain goes through standard path validation, host name included.
 *
 * Everything in this file is plain Kotlin (no Swing, no I/O) so every state transition is unit-testable.
 */
enum class TriState {
    INHERIT, YES, NO;

    fun toBoolean(): Boolean? = when (this) { INHERIT -> null; YES -> true; NO -> false }

    companion object {
        fun of(value: Boolean?): TriState = when (value) { null -> INHERIT; true -> YES; false -> NO }
    }
}

/** Where a TLS setting comes from, outermost first. */
enum class TlsLayer(val label: String) {
    DEFAULT("default"), APP("app preferences"), COLLECTION("collection"), FOLDER("folder"), REQUEST("request")
}

/** A layer plus the name that tells folders apart (`orders/admin`). */
data class TlsOrigin(val layer: TlsLayer, val name: String = "") {
    fun label(): String = if (name.isBlank() || layer == TlsLayer.COLLECTION) layer.label else "${layer.label} $name"
}

/** Where a certificate is added or removed. */
sealed interface TlsTarget {
    /** `~/.lighthouse/tls.yaml`: applies to every collection of this user. */
    data object App : TlsTarget
    /** `lighthouse.yaml` of the collection; the certificate is a public file under `<collection>/certs/` and may be committed. */
    data class Collection(val root: Path) : TlsTarget
    data class Folder(val root: Path, val path: String) : TlsTarget
}

/** One entry of a trusted-certificate list, resolved for display ([info] null when the file cannot be read: [problem] says why). */
data class TrustedCert(val ref: String, val info: CertInfo?, val problem: String? = null)

/**
 * The seam to the TLS core (module `core-tls`). The desktop talks to nothing else, so the screens are testable with a fake and the
 * real implementation is one small adapter. All calls are quick local file operations.
 */
interface TlsBackend {
    /** The app-level layer (`~/.lighthouse/tls.yaml`), read fresh each call. */
    fun appConfig(): TlsConfig
    fun saveAppConfig(config: TlsConfig)

    /** Layer stored in a collection (`lighthouse.yaml`) or folder (`_folder.yaml`); empty config when none is set. */
    fun scopeConfig(target: TlsTarget): TlsConfig
    fun saveScopeConfig(target: TlsTarget, config: TlsConfig)

    /** Folder that holds the certificate files of [target] (`~/.lighthouse/certs`, `<collection>/certs`). */
    fun certDir(target: TlsTarget): Path

    /** Directory relative references of [target]'s list resolve against; null for the app layer (it lists absolute paths). */
    fun baseDir(target: TlsTarget): Path?

    /** Resolves the entries of a list (relative references against [base]) for display. */
    fun describe(refs: List<String>, base: Path?): List<TrustedCert>

    /**
     * Normalises a certificate file (PEM, DER/CRT/CER, PKCS#12, ...) into one PEM file per certificate inside [destDir] and returns
     * their paths. Throws [IllegalArgumentException] with a readable message when the file holds no certificate.
     */
    fun importFile(file: Path, destDir: Path): List<Path>

    /**
     * Convenience for a failed request: writes [cert] (a chain entry of the failure) as a PEM file and adds it to the list of
     * [target], atomically. Returns the reference that was added.
     */
    fun addCertificate(cert: CertInfo, target: TlsTarget): String

    /** Removes the entry [ref] from the list of [target]; the PEM file is deleted when it lives in the target's own certificate folder. */
    fun removeCertificate(ref: String, target: TlsTarget)

    /**
     * After a layer was saved without [refs]: deletes the certificate files among them that live in [target]'s own certificate
     * folder and that no other list of the collection (collection, folders) still refers to. Other files are never touched.
     */
    fun deleteUnreferenced(refs: List<String>, target: TlsTarget) {}
}

/** The outcome of layering: what actually applies, and which layer decided it. */
data class EffectiveTls(
    val verify: Boolean,
    val verifyFrom: TlsOrigin,
    val useSystemStore: Boolean,
    val systemStoreFrom: TlsOrigin,
    /** Extra certificates in order (outermost first) with the layer that added each. */
    val certs: List<Pair<String, TlsOrigin>>,
) {
    /** True when no certificate is checked: the badge and the lock indicator key off this. */
    val insecure: Boolean get() = !verify

    /** One line for the editors: `Effective: verify certificates · OS store on · 2 extra certificates — from collection`. */
    fun describe(): String {
        val from = verifyFrom.takeIf { it.layer != TlsLayer.DEFAULT }?.let { " — from ${it.label()}" }.orEmpty()
        if (!verify) return "Effective: allow everything, certificates are not checked$from"
        val store = "OS store ${if (useSystemStore) "on" else "off"}"
        val n = certs.size
        val extra = if (n == 0) "no extra certificates" else "$n extra certificate${if (n == 1) "" else "s"}"
        return "Effective: verify certificates · $store · $extra$from"
    }
}

object TlsLayering {
    /**
     * Resolves layers, outermost to innermost: app config, collection, folders (outer to inner), request. `verify` and
     * `useSystemStore` take the innermost value that is set; certificate lists accumulate (duplicates by reference removed).
     */
    fun effective(
        app: TlsConfig? = null,
        collection: TlsConfig? = null,
        folders: List<Pair<String, TlsConfig?>> = emptyList(),
        request: TlsConfig? = null,
    ): EffectiveTls {
        val layers = buildList {
            add(TlsOrigin(TlsLayer.APP) to app)
            add(TlsOrigin(TlsLayer.COLLECTION) to collection)
            folders.forEach { (name, c) -> add(TlsOrigin(TlsLayer.FOLDER, name) to c) }
            add(TlsOrigin(TlsLayer.REQUEST) to request)
        }
        var verify = true; var verifyFrom = TlsOrigin(TlsLayer.DEFAULT)
        var store = true; var storeFrom = TlsOrigin(TlsLayer.DEFAULT)
        val certs = LinkedHashMap<String, TlsOrigin>()
        for ((origin, c) in layers) {
            if (c == null) continue
            c.verify?.let { verify = it; verifyFrom = origin }
            c.useSystemStore?.let { store = it; storeFrom = origin }
            c.trustedCerts.forEach { certs.putIfAbsent(it, origin) }
        }
        return EffectiveTls(verify, verifyFrom, store, storeFrom, certs.map { it.key to it.value })
    }
}

/** Plain-words texts for certificate problems (what happened and what it means), shared by the failure card and the CLI-like summaries. */
object TlsWords {
    fun reason(reason: TlsFailureReason): String = when (reason) {
        TlsFailureReason.UNKNOWN_ISSUER -> "The server's certificate was issued by an authority this computer does not trust."
        TlsFailureReason.SELF_SIGNED -> "The server uses a self-signed certificate that is not in your list of trusted certificates."
        TlsFailureReason.EXPIRED -> "The server's certificate has expired."
        TlsFailureReason.NOT_YET_VALID -> "The server's certificate is not valid yet. Check this computer's clock."
        TlsFailureReason.HOSTNAME_MISMATCH -> "The server's certificate was not issued for this host name."
        TlsFailureReason.REVOKED -> "The server's certificate has been revoked."
        TlsFailureReason.OTHER -> "The server's certificate could not be verified."
    }

    /** Reasons for which trusting the issuing CA cannot help: the leaf itself has to be added (it is then accepted exactly as is). */
    fun needsLeaf(reason: TlsFailureReason): Boolean = when (reason) {
        TlsFailureReason.EXPIRED, TlsFailureReason.NOT_YET_VALID, TlsFailureReason.HOSTNAME_MISMATCH,
        TlsFailureReason.SELF_SIGNED, TlsFailureReason.REVOKED -> true
        TlsFailureReason.UNKNOWN_ISSUER, TlsFailureReason.OTHER -> false
    }

    private val day = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC)
    fun date(i: Instant): String = day.format(i)

    /** `CN=example.com · valid 2025-01-01 to 2026-01-01 · SHA-256 AB:CD…` for lists. */
    fun summary(c: CertInfo): String = "${c.subject} · valid ${date(c.notBefore)} to ${date(c.notAfter)} · SHA-256 ${c.sha256.take(23)}…"
}
