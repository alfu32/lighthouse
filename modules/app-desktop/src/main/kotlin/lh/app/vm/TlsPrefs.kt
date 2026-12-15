package lh.app.vm

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import lh.exec.CertInfo
import lh.exec.TlsFailure
import lh.model.HttpOptions
import lh.model.TlsConfig
import java.nio.file.Path

/** The three choices a layer below the app offers for certificate checking. */
enum class TlsMode(val verify: Boolean?) {
    /** Use what the layer above says. */
    INHERIT(null),
    /** Check certificates against the trust store plus my certificates. */
    VERIFY(true),
    /** Allow everything: no certificate checks. */
    ALLOW_ALL(false);

    companion object { fun of(verify: Boolean?): TlsMode = entries.first { it.verify == verify } }
}

/** Immutable edits of one layer's [TlsConfig] (what the settings tab and the request control do to a draft). */
object TlsEdits {
    fun mode(c: TlsConfig?): TlsMode = TlsMode.of(c?.verify)
    fun withMode(c: TlsConfig?, mode: TlsMode): TlsConfig = (c ?: TlsConfig()).copy(verify = mode.verify)
    fun withSystemStore(c: TlsConfig?, value: TriState): TlsConfig = (c ?: TlsConfig()).copy(useSystemStore = value.toBoolean())
    fun withCert(c: TlsConfig?, ref: String): TlsConfig {
        val cur = c ?: TlsConfig()
        return if (ref in cur.trustedCerts) cur else cur.copy(trustedCerts = cur.trustedCerts + ref)
    }
    fun withoutCert(c: TlsConfig?, ref: String): TlsConfig = (c ?: TlsConfig()).let { it.copy(trustedCerts = it.trustedCerts - ref) }

    /** A request's own layer: `tls.verify`, with the older `verifyTls` shorthand read as the same thing. */
    fun requestLayer(o: HttpOptions?): TlsConfig? {
        if (o == null) return null
        val c = o.tls
        return if (c?.verify == null && o.verifyTls != null) (c ?: TlsConfig()).copy(verify = o.verifyTls) else c
    }

    /** The request's own TLS layer wherever its protocol keeps it: `http.options` (HTTP), `soap.options` (SOAP), `tls` (every other protocol). */
    fun ownLayer(r: lh.model.Request): TlsConfig? = when (r.protocol) {
        "http" -> requestLayer(r.http?.options)
        "soap" -> requestLayer(r.soap?.options)
        else -> r.tls
    }

    /** [r] with its own certificate-checking choice set to [mode] (in the place [ownLayer] reads). */
    fun withOwnMode(r: lh.model.Request, mode: TlsMode): lh.model.Request = when (r.protocol) {
        "http" -> r.http?.let { h -> r.copy(http = h.copy(options = withRequestMode(h.options, mode))) } ?: r
        "soap" -> r.soap?.let { s -> r.copy(soap = s.copy(options = withRequestMode(s.options, mode))) } ?: r
        else -> r.copy(tls = withMode(r.tls, mode).takeUnless { it.isEmpty() })
    }

    /** Writes [mode] into a request's options; the shorthand is cleared so there is one source of truth. */
    fun withRequestMode(o: HttpOptions, mode: TlsMode): HttpOptions {
        val layer = (o.tls ?: TlsConfig()).copy(verify = mode.verify)
        return o.copy(verifyTls = null, tls = layer.takeUnless { it.isEmpty() })
    }
}

/**
 * Reading and changing the certificate list of a layer: the one place that knows how a file becomes a list entry (PEM copy in the
 * target's certificate folder, relative reference inside a collection, absolute path in the app config).
 */
class TlsCertLists(val backend: TlsBackend) {
    data class AddResult(val added: List<String>, val errors: List<String>) {
        val ok: Boolean get() = errors.isEmpty() && added.isNotEmpty()
    }

    fun config(target: TlsTarget): TlsConfig = if (target is TlsTarget.App) backend.appConfig() else backend.scopeConfig(target)

    fun save(target: TlsTarget, config: TlsConfig) {
        if (target is TlsTarget.App) backend.saveAppConfig(config) else backend.saveScopeConfig(target, config)
    }

    /** The reference stored for [file]: relative to the layer's base directory when it has one (portable, committable), else absolute. */
    fun refFor(target: TlsTarget, file: Path): String {
        val base = backend.baseDir(target) ?: return file.toAbsolutePath().normalize().toString()
        return runCatching { base.toAbsolutePath().normalize().relativize(file.toAbsolutePath().normalize()).toString().replace('\\', '/') }
            .getOrElse { file.toString() }
    }

    /**
     * Imports [files] into the certificate folder of [target] and returns the references to list, WITHOUT saving the layer (the
     * settings tab keeps them in its draft). A directory is listed as is. Files that cannot be read are reported, not fatal.
     */
    fun importOnly(target: TlsTarget, files: List<Path>, existing: List<String> = emptyList()): AddResult {
        val added = ArrayList<String>(); val errors = ArrayList<String>()
        for (f in files) {
            try {
                val pems = if (java.nio.file.Files.isDirectory(f)) listOf(f) else backend.importFile(f, backend.certDir(target))
                for (pem in pems) { val ref = refFor(target, pem); if (ref !in existing && ref !in added) added += ref }
            } catch (e: Exception) {
                errors += "${f.fileName}: ${e.message ?: e.javaClass.simpleName}"
            }
        }
        return AddResult(added, errors)
    }

    /**
     * Checks [files] and returns the references to list for them WITHOUT copying anything (the absolute path of each file): the
     * settings tab keeps them in its draft and [materialize] imports them when the tab is saved, so an unsaved or reverted
     * edit leaves no file behind in `certs/`.
     */
    fun stage(target: TlsTarget, files: List<Path>, existing: List<String> = emptyList()): AddResult {
        val added = ArrayList<String>(); val errors = ArrayList<String>()
        for (f in files) {
            val abs = f.toAbsolutePath().normalize()
            val ref = abs.toString()
            val problem = if (java.nio.file.Files.isDirectory(abs)) null
                else backend.describe(listOf(ref), null).firstNotNullOfOrNull { it.problem ?: if (it.info == null) "no certificate found" else null }
            if (problem != null) { errors += "${f.fileName}: $problem"; continue }
            if (ref !in existing && ref !in added) added += ref
        }
        return AddResult(added, errors)
    }

    /** Imports the files staged by [stage] into [target]'s certificate folder: each staged reference maps to the references to list instead. */
    fun materialize(target: TlsTarget, staged: Collection<String>): Map<String, List<String>> = staged.associateWith { ref ->
        val file = Path.of(ref)
        val pems = if (java.nio.file.Files.isDirectory(file)) listOf(file) else backend.importFile(file, backend.certDir(target))
        pems.map { refFor(target, it) }
    }

    /** Imports [files] and adds them to the list of [target], saving the layer. */
    fun addFiles(target: TlsTarget, files: List<Path>): AddResult {
        val config = config(target)
        val r = importOnly(target, files, config.trustedCerts)
        if (r.added.isNotEmpty()) save(target, config.copy(trustedCerts = config.trustedCerts + r.added))
        return r
    }

    fun remove(target: TlsTarget, ref: String) { backend.removeCertificate(ref, target) }

    fun describe(target: TlsTarget): List<TrustedCert> = backend.describe(config(target).trustedCerts, backend.baseDir(target))
}

/**
 * Preferences > Security (app level). The two options of the model: allow everything, or verify against the trust store plus the
 * user's certificates, with the OS store as a sub-option (default on). Every change is saved at once ([onChanged] lets the app react).
 */
class SecurityPrefsModel(private val backend: TlsBackend, private val onChanged: () -> Unit = {}) {
    data class State(
        val allowEverything: Boolean,
        val useSystemStore: Boolean,
        val certs: List<TrustedCert>,
        val message: String? = null,
    )

    private val lists = TlsCertLists(backend)
    private val _state = MutableStateFlow(read())
    val state: StateFlow<State> = _state

    private fun read(message: String? = null): State {
        val c = backend.appConfig()
        return State(c.verify == false, c.useSystemStore ?: true, backend.describe(c.trustedCerts, backend.baseDir(TlsTarget.App)), message)
    }

    fun reload() { _state.value = read() }

    private fun change(edit: (TlsConfig) -> TlsConfig, message: String? = null) {
        backend.saveAppConfig(edit(backend.appConfig()))
        _state.value = read(message)
        onChanged()
    }

    /** Turns "allow everything" on or off. Turning it on asks [confirm] first (once per switch); returns false when declined. */
    fun setAllowEverything(on: Boolean, confirm: () -> Boolean = { true }): Boolean {
        if (on && !confirm()) return false
        change({ it.copy(verify = if (on) false else null) })
        return true
    }

    fun setUseSystemStore(on: Boolean) = change({ it.copy(useSystemStore = if (on) null else false) })

    /** Adds certificate files to the app-level list. Returns how many entries were added; problems land in [State.message]. */
    fun addFiles(files: List<Path>): Int {
        val r = lists.addFiles(TlsTarget.App, files)
        _state.value = read(r.errors.takeIf { it.isNotEmpty() }?.joinToString("\n") { "Could not add $it" })
        if (r.added.isNotEmpty()) onChanged()
        return r.added.size
    }

    fun remove(ref: String) {
        lists.remove(TlsTarget.App, ref)
        _state.value = read()
        onChanged()
    }
}

/**
 * The card shown instead of a raw error when a request failed on certificate trust. It explains in plain words, shows the chain and
 * offers: add this certificate (or its issuing CA) to the app list or the collection list, add a certificate file, or allow
 * everything for the request / the collection / the app. Every action reports what it changed; [Actions.resend] re-sends afterwards.
 */
class TlsFailureCardModel(
    val failure: TlsFailure,
    private val backend: TlsBackend,
    /** Root of the request's collection; null for a request that has not been saved into one. */
    val collectionRoot: Path?,
    private val actions: Actions,
) {
    interface Actions {
        fun allowEverythingForRequest()
        fun allowEverythingForCollection(root: Path)
        fun allowEverythingForApp()
        fun resend()
    }

    enum class Which { LEAF, ISSUER }

    data class Result(val ok: Boolean, val message: String)

    private val lists = TlsCertLists(backend)

    val reasonText: String = TlsWords.reason(failure.reason)
    val leaf: CertInfo? get() = failure.leaf

    /**
     * The certificate of the presented chain just above the leaf (the issuing CA), offered when trusting it can fix the failure:
     * not for an expired, mismatched or self-signed leaf, where only the leaf itself (accepted exactly as presented) helps.
     */
    val issuer: CertInfo? = if (TlsWords.needsLeaf(failure.reason)) null else failure.chain.drop(1).lastOrNull()

    /** Where a certificate can be added: always the app list, plus the collection when the request belongs to one. */
    val targets: List<TlsTarget> = listOfNotNull(TlsTarget.App, collectionRoot?.let { TlsTarget.Collection(it) })

    fun targetLabel(t: TlsTarget): String = when (t) {
        TlsTarget.App -> "For this app (all collections)"
        is TlsTarget.Collection -> "For this collection (saved with it; teammates get it too)"
        is TlsTarget.Folder -> "Folder ${t.path}"
    }

    fun cert(which: Which): CertInfo? = if (which == Which.LEAF) leaf else issuer

    /** Adds the chosen chain entry to [target], then re-sends. */
    fun trust(which: Which, target: TlsTarget, resend: Boolean = true): Result {
        val c = cert(which) ?: return Result(false, "That certificate was not part of the server's answer.")
        return try {
            backend.addCertificate(c, target)
            if (resend) actions.resend()
            Result(true, "Trusted ${c.subject} (${if (target is TlsTarget.App) "for all collections" else "for this collection"}).")
        } catch (e: Exception) {
            Result(false, "Could not add the certificate: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** Adds a certificate file the user picked (the CA bundle of their company, say) and re-sends. */
    fun addFile(file: Path, target: TlsTarget, resend: Boolean = true): Result {
        val r = lists.addFiles(target, listOf(file))
        if (!r.ok) return Result(false, r.errors.firstOrNull()?.let { "Could not add $it" } ?: "That file held no new certificate.")
        if (resend) actions.resend()
        return Result(true, "Added ${r.added.size} certificate${if (r.added.size == 1) "" else "s"}.")
    }

    enum class Scope { REQUEST, COLLECTION, APP }

    fun allowEverything(scope: Scope, resend: Boolean = true): Result {
        when (scope) {
            Scope.REQUEST -> actions.allowEverythingForRequest()
            Scope.COLLECTION -> actions.allowEverythingForCollection(collectionRoot ?: return Result(false, "This request is not in a collection."))
            Scope.APP -> actions.allowEverythingForApp()
        }
        if (resend) actions.resend()
        return Result(true, "Certificate checks are off for " + when (scope) { Scope.REQUEST -> "this request."; Scope.COLLECTION -> "this collection."; Scope.APP -> "everything." })
    }
}
