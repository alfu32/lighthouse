package lh.storage

import lh.model.Request
import lh.model.TlsConfig
import lh.model.TlsPolicy
import lh.tls.AddedCertificate
import lh.tls.TlsExplained
import lh.tls.TlsFiles
import lh.tls.TlsLayer
import lh.tls.TlsLayers
import lh.tls.TlsUserConfig
import lh.tls.TrustedCertificate
import java.nio.file.Path

/**
 * TLS trust layers of a request (FR-TLS-02), outer to inner: app settings, collection, folders, request. The request layer folds in
 * the per-protocol shorthands: `http.options.verifyTls`, `http.options.tls`, gRPC `insecureSkipVerify` / `caCertFile` and raw TLS
 * `net.tls.verify` / `caCertPem`. Callers may append further layers (command line overrides) before resolving.
 */
object TlsInheritance {
    fun layers(root: Path?, config: CollectionConfig?, folders: List<Pair<String, FolderMeta>>, request: Request?, app: TlsLayer? = TlsUserConfig.layer()): List<TlsLayer> = buildList {
        app?.let { add(it) }
        config?.tls?.let { add(TlsLayer(it, root, "collection")) }
        for ((path, meta) in folders) meta.tls?.let { add(TlsLayer(it, root, "folder $path")) }
        request?.let(::requestLayer)?.let { add(TlsLayer(it, root, "request")) }
    }

    fun layers(collection: LoadedCollection, requestPath: String, request: Request? = (collection.find(requestPath) as? RequestItem)?.request, app: TlsLayer? = TlsUserConfig.layer()): List<TlsLayer> =
        layers(collection.root, collection.config, collection.folderChain(requestPath).map { it.path to it.meta }, request, app)

    fun policy(collection: LoadedCollection, requestPath: String, request: Request? = (collection.find(requestPath) as? RequestItem)?.request, extra: List<TlsLayer> = emptyList(), app: TlsLayer? = TlsUserConfig.layer()): TlsPolicy =
        TlsLayers.resolve(layers(collection, requestPath, request, app) + extra)

    fun explain(collection: LoadedCollection, requestPath: String, request: Request? = (collection.find(requestPath) as? RequestItem)?.request, extra: List<TlsLayer> = emptyList(), app: TlsLayer? = TlsUserConfig.layer()): TlsExplained =
        TlsLayers.explain(layers(collection, requestPath, request, app) + extra)

    /** The request's own TLS layer, or null when it sets nothing. */
    fun requestLayer(r: Request): TlsConfig? {
        var verify: Boolean? = null
        var store: Boolean? = null
        val certs = mutableListOf<String>()
        r.tls?.let { t -> verify = t.verify; store = t.useSystemStore; certs += t.trustedCerts }
        r.http?.options?.let { o ->
            o.tls?.let { t -> verify = t.verify; store = t.useSystemStore; certs += t.trustedCerts }
            if (o.verifyTls != null && verify == null) verify = o.verifyTls
        }
        r.soap?.options?.let { o -> // SOAP is sent by the HTTP engine: same per-request options
            o.tls?.let { t -> verify = t.verify ?: verify; store = t.useSystemStore ?: store; certs += t.trustedCerts }
            if (o.verifyTls != null && verify == null) verify = o.verifyTls
        }
        r.grpc?.let { g ->
            if (g.insecureSkipVerify) verify = false
            g.caCertFile?.takeIf { it.isNotBlank() }?.let { certs += it }
        }
        r.net?.let { n ->
            if (!n.tls.verify) verify = false
            certs += n.tls.caCertPem.filter { it.isNotBlank() }
        }
        r.session?.let { n -> // negotiation sessions carry the same tls block as raw net requests
            if (!n.tls.verify) verify = false
            certs += n.tls.caCertPem.filter { it.isNotBlank() }
        }
        val c = TlsConfig(verify, store, certs)
        return if (c.isEmpty()) null else c
    }
}

/** Where a trusted certificate or a TLS setting is stored. */
sealed interface TlsTarget {
    /** `~/.lighthouse/tls.yaml`: every collection of this user. */
    data object App : TlsTarget
    /** `lighthouse.yaml` of the collection at [root]; certificates are stored in `<root>/certs/` (public data, safe to commit). */
    data class Collection(val root: Path) : TlsTarget
    /** `_folder.yaml` of [folderPath] in the collection at [root]; certificates are stored in `<root>/certs/`. */
    data class Folder(val root: Path, val folderPath: String) : TlsTarget
}

/**
 * Reads and edits the trust list of any target. [add] is the convenience function behind "Trust this certificate" and `lh tls trust`:
 * it stores the certificate as a PEM file and lists it, idempotently.
 */
class TlsTrustStore(private val repo: CollectionRepository = CollectionRepository()) {
    fun config(target: TlsTarget): TlsConfig = when (target) {
        TlsTarget.App -> TlsUserConfig.load()
        is TlsTarget.Collection -> repo.load(target.root).config.tls ?: TlsConfig()
        is TlsTarget.Folder -> repo.loadFolderMeta(target.root, target.folderPath).tls ?: TlsConfig()
    }

    /** Saves [config] for [target]; an empty configuration removes the `tls` section. Other settings of the file are kept. */
    fun saveConfig(target: TlsTarget, config: TlsConfig) {
        val value = config.takeUnless { it.isEmpty() }
        when (target) {
            TlsTarget.App -> TlsUserConfig.save(config)
            is TlsTarget.Collection -> repo.saveConfig(target.root, repo.load(target.root).config.copy(tls = value))
            is TlsTarget.Folder -> repo.saveFolderMeta(target.root, target.folderPath, repo.loadFolderMeta(target.root, target.folderPath).copy(tls = value))
        }
    }

    fun baseDir(target: TlsTarget): Path? = when (target) {
        TlsTarget.App -> TlsUserConfig.path().toAbsolutePath().parent
        is TlsTarget.Collection -> target.root
        is TlsTarget.Folder -> target.root
    }

    fun list(target: TlsTarget): List<TrustedCertificate> = TlsFiles.describe(config(target).trustedCerts, baseDir(target))

    /** Trusts the first certificate of [pem] in [target]. */
    fun add(pem: String, target: TlsTarget): AddedCertificate {
        if (target == TlsTarget.App) return TlsUserConfig.addCertificate(pem)
        val root = baseDir(target)!!
        val cert = TlsFiles.singleCertificate(pem)
        val cfg = config(target)
        TlsFiles.findListed(cert, cfg.trustedCerts, root)?.let { return it }
        val stored = TlsFiles.storePem(cert, root.resolve(CERTS_DIR))
        val listed = CERTS_DIR + "/" + stored.fileName.toString()
        saveConfig(target, cfg.copy(trustedCerts = cfg.trustedCerts + listed))
        return AddedCertificate(stored, listed, lh.tls.CertUtil.sha256(cert), false)
    }

    /** Adds an existing certificate file (or directory) by reference, without copying. Collection targets store a relative path when the file is inside the collection. */
    fun addPath(path: Path, target: TlsTarget): String {
        lh.tls.CertFiles.loadEntry(path) // validates; throws with a clear message
        val base = baseDir(target)?.toAbsolutePath()?.normalize()
        val abs = path.toAbsolutePath().normalize()
        val listed = if (base != null && abs.startsWith(base)) base.relativize(abs).joinToString("/") { it.toString() } else abs.toString()
        val cfg = config(target)
        if (cfg.trustedCerts.none { TlsLayers.absolute(it, base) == abs.toString() }) saveConfig(target, cfg.copy(trustedCerts = cfg.trustedCerts + listed))
        return listed
    }

    /** Removes the entries that are exactly the certificate with [sha256] (a prefix of at least 8 hex digits is enough). Returns how many. */
    fun remove(sha256: String, target: TlsTarget): Int {
        if (target == TlsTarget.App) return TlsUserConfig.removeCertificate(sha256)
        val root = baseDir(target)!!
        val cfg = config(target)
        val (drop, keep) = TlsFiles.partitionBySha(cfg.trustedCerts, root, sha256)
        if (drop.isEmpty()) return 0
        saveConfig(target, cfg.copy(trustedCerts = keep))
        // the file may still be listed by another level of the same collection: only delete when nothing references it any more
        val stillUsed = referenced(root)
        TlsFiles.deleteOwned(drop.filter { TlsLayers.absolute(it, root) !in stillUsed }, root, root.resolve(CERTS_DIR))
        return drop.size
    }

    /** Removes a list entry by its listed path (for entries that are bundles or unreadable). */
    fun removeEntry(listedAs: String, target: TlsTarget): Boolean {
        val cfg = config(target)
        if (listedAs !in cfg.trustedCerts) return false
        saveConfig(target, cfg.copy(trustedCerts = cfg.trustedCerts - listedAs))
        return true
    }

    /** Deletes the files of [refs] that sit in the target's own `certs/` folder and are listed by no collection or folder level any more. */
    fun deleteUnreferenced(refs: List<String>, target: TlsTarget) {
        val root = baseDir(target) ?: return
        if (target == TlsTarget.App) return
        val still = referenced(root)
        TlsFiles.deleteOwned(refs.filter { TlsLayers.absolute(it, root) !in still }, root, root.resolve(CERTS_DIR))
    }

    private fun referenced(root: Path): Set<String> {
        val c = runCatching { repo.load(root) }.getOrNull() ?: return emptySet()
        val out = HashSet<String>()
        c.config.tls?.trustedCerts?.forEach { out += TlsLayers.absolute(it, root) }
        fun walk(items: List<Item>) { for (i in items) if (i is FolderItem) { i.meta.tls?.trustedCerts?.forEach { out += TlsLayers.absolute(it, root) }; walk(i.children) } }
        walk(c.items)
        return out
    }

    companion object { const val CERTS_DIR = "certs" }
}
