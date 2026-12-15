package lh.app.vm

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import lh.exec.TlsFailure
import lh.model.TlsConfig
import java.nio.file.Path

/**
 * What the desktop knows about TLS trust: the layers that apply to a request or a scope, and a change counter the status badge and
 * the editors observe. All persistence goes through [backend] (the adapter over module `core-tls`).
 */
class TlsService(val backend: TlsBackend, private val workspace: WorkspaceModel) {
    private val _version = MutableStateFlow(0L)
    /** Bumped whenever a TLS setting was changed through this service (badge, effective lines and lists re-read). */
    val version: StateFlow<Long> = _version

    val lists = TlsCertLists(backend)

    fun changed() { _version.update { it + 1 } }

    /**
     * The user's app-level settings as the outermost layer of every run (`RunOptions.tlsApp`): without it Preferences > Security
     * and "For this app" certificates would not reach the engines. Null when the settings file cannot be read.
     */
    fun appLayer(): lh.tls.TlsLayer? = runCatching { lh.tls.TlsUserConfig.layer() }.getOrNull()

    /** Policy of calls made on behalf of a collection but of no particular request (OAuth token and discovery): app + collection layers. */
    fun collectionPolicy(root: Path?): lh.model.TlsPolicy {
        val config = root?.let(workspace::collection)?.loaded?.config
        return lh.tls.TlsLayers.resolve(lh.storage.TlsInheritance.layers(root, config, emptyList(), null, appLayer()))
    }

    /**
     * The full policy of [tab]'s request: app + collection + folders + the request's own layer, as a run resolves it. Token and
     * discovery calls made for the request ("Get token") use it, so a certificate trusted for the request or its folder counts.
     */
    fun requestPolicy(tab: RequestTabModel): lh.model.TlsPolicy {
        val root = tab.collectionRoot
        val oc = root?.let(workspace::collection)
        val path = tab.path
        val folders = if (oc != null && path != null) oc.loaded.folderChain(path).map { it.path to it.meta } else emptyList()
        return lh.tls.TlsLayers.resolve(lh.storage.TlsInheritance.layers(root, oc?.loaded?.config, folders, tab.draft, appLayer()))
    }

    fun appConfig(): TlsConfig = runCatching { backend.appConfig() }.getOrDefault(TlsConfig())

    /** The policy that applies to [tab]'s draft, with the layer that decided each part. */
    fun effective(tab: RequestTabModel): EffectiveTls {
        val oc = tab.collectionRoot?.let(workspace::collection)
        val path = tab.path
        val folders = if (oc != null && path != null) oc.loaded.folderChain(path).map { it.path to it.meta.tls } else emptyList()
        return TlsLayering.effective(appConfig(), oc?.loaded?.config?.tls, folders, lh.storage.TlsInheritance.requestLayer(tab.draft))
    }

    /**
     * The policy at a collection ([folderPath] empty) or folder, with [draft] standing in for that scope's own saved layer, so the
     * settings tab shows the effect of unsaved edits.
     */
    fun effectiveScope(root: Path, folderPath: String, draft: TlsConfig?): EffectiveTls {
        val oc = workspace.collection(root)
        if (folderPath.isEmpty()) return TlsLayering.effective(appConfig(), draft)
        // folderChain wants a request path: a pseudo child of the folder gives the chain down to the folder itself
        val chain = oc?.loaded?.folderChain("$folderPath/_").orEmpty()
        val folders = chain.map { it.path to (if (it.path == folderPath) draft else it.meta.tls) }
            .let { if (it.none { f -> f.first == folderPath }) it + (folderPath to draft) else it }
        return TlsLayering.effective(appConfig(), oc?.loaded?.config?.tls, folders)
    }

    fun target(root: Path, folderPath: String): TlsTarget = if (folderPath.isEmpty()) TlsTarget.Collection(root) else TlsTarget.Folder(root, folderPath)

    /** Turns certificate checks off for a whole collection and reloads it. */
    fun allowEverythingForCollection(root: Path) {
        val t = TlsTarget.Collection(root)
        backend.saveScopeConfig(t, backend.scopeConfig(t).copy(verify = false))
        workspace.reload(root)
        changed()
    }

    fun allowEverythingForApp() {
        backend.saveAppConfig(backend.appConfig().copy(verify = false))
        changed()
    }

    /** The trust failure hidden in an exception chain (OAuth token calls report failures as exceptions), or null. */
    fun failureOf(t: Throwable?): TlsFailure? = TlsFailureLookup.find(t)

    /** Card model for a failed request of [tab]; `resend` re-sends through [send]. */
    fun failureCard(failure: TlsFailure, tab: RequestTabModel?, collectionRoot: Path? = tab?.collectionRoot, send: () -> Unit): TlsFailureCardModel =
        TlsFailureCardModel(failure, NotifyingBackend(backend, ::onBackendChange), collectionRoot, object : TlsFailureCardModel.Actions {
            override fun allowEverythingForRequest() {
                tab?.update { r -> TlsEdits.withOwnMode(r, TlsMode.ALLOW_ALL) }
                changed()
            }
            override fun allowEverythingForCollection(root: Path) = this@TlsService.allowEverythingForCollection(root)
            override fun allowEverythingForApp() = this@TlsService.allowEverythingForApp()
            override fun resend() = send()
        })

    private fun onBackendChange(target: TlsTarget?) {
        when (target) {
            is TlsTarget.Collection -> workspace.reload(target.root)
            is TlsTarget.Folder -> workspace.reload(target.root)
            else -> Unit
        }
        changed()
    }
}

/** Forwards to [delegate] and reports every write, so open collections reload and the badge refreshes. */
private class NotifyingBackend(private val delegate: TlsBackend, private val onWrite: (TlsTarget?) -> Unit) : TlsBackend by delegate {
    override fun saveAppConfig(config: TlsConfig) { delegate.saveAppConfig(config); onWrite(TlsTarget.App) }
    override fun saveScopeConfig(target: TlsTarget, config: TlsConfig) { delegate.saveScopeConfig(target, config); onWrite(target) }
    override fun addCertificate(cert: lh.exec.CertInfo, target: TlsTarget): String = delegate.addCertificate(cert, target).also { onWrite(target) }
    override fun removeCertificate(ref: String, target: TlsTarget) { delegate.removeCertificate(ref, target); onWrite(target) }
}
