package lh.app.vm

import lh.exec.CertInfo
import lh.exec.TlsFailure
import lh.model.TlsConfig
import lh.storage.CollectionRepository
import lh.storage.TlsTrustStore
import lh.tls.CertFiles
import lh.tls.TlsErrors
import lh.tls.TlsFiles
import lh.tls.TlsUserConfig
import java.nio.file.Path
import lh.storage.TlsTarget as StoreTarget

/**
 * The real [TlsBackend]: a thin adapter over module `core-tls` (app-level settings, certificate files) and the storage module's
 * [TlsTrustStore] (collection and folder lists). No trust logic lives here.
 */
class CoreTlsBackend(repo: CollectionRepository = CollectionRepository()) : TlsBackend {
    private val store = TlsTrustStore(repo)

    private fun TlsTarget.toStore(): StoreTarget = when (this) {
        TlsTarget.App -> StoreTarget.App
        is TlsTarget.Collection -> StoreTarget.Collection(root)
        is TlsTarget.Folder -> StoreTarget.Folder(root, path)
    }

    override fun appConfig(): TlsConfig = TlsUserConfig.load()
    override fun saveAppConfig(config: TlsConfig) = TlsUserConfig.save(config)

    override fun scopeConfig(target: TlsTarget): TlsConfig = store.config(target.toStore())
    override fun saveScopeConfig(target: TlsTarget, config: TlsConfig) = store.saveConfig(target.toStore(), config)

    override fun certDir(target: TlsTarget): Path = when (target) {
        TlsTarget.App -> TlsUserConfig.certsDir()
        is TlsTarget.Collection -> target.root.resolve(TlsTrustStore.CERTS_DIR)
        is TlsTarget.Folder -> target.root.resolve(TlsTrustStore.CERTS_DIR)
    }

    override fun baseDir(target: TlsTarget): Path? = store.baseDir(target.toStore())

    override fun describe(refs: List<String>, base: Path?): List<TrustedCert> =
        TlsFiles.describe(refs, base).map { TrustedCert(it.listedAs, it.info, it.error) }

    override fun importFile(file: Path, destDir: Path): List<Path> = CertFiles.loadFile(file).map { TlsFiles.storePem(it, destDir) }.distinct()

    override fun addCertificate(cert: CertInfo, target: TlsTarget): String = store.add(cert.pem, target.toStore()).listedAs

    override fun removeCertificate(ref: String, target: TlsTarget) {
        val t = target.toStore()
        // a single-certificate entry goes by fingerprint (its stored file is cleaned up); bundles, folders and unreadable entries by path
        val only = TlsFiles.describe(listOf(ref), store.baseDir(t)).singleOrNull()?.info
        if (only == null || store.remove(only.sha256, t) == 0) store.removeEntry(ref, t)
    }
}

/** Finds the structured certificate failure inside whatever a failed call threw. */
object TlsFailureLookup {
    fun find(t: Throwable?): TlsFailure? {
        var c = t
        var depth = 0
        while (c != null && depth++ < 12) {
            (c as? lh.auth.OAuthException)?.tlsFailure?.let { return it }
            c = c.cause?.takeIf { it !== c }
        }
        return t?.let { runCatching { TlsErrors.failureOf(it) }.getOrNull() }
    }
}
