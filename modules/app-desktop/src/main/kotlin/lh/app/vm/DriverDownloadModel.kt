package lh.app.vm

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import lh.sql.CatalogEntry
import lh.sql.DownloadControl
import lh.sql.DriverDownloadException
import lh.sql.DriverDownloads
import lh.sql.DriverFailure
import lh.sql.DriverHttp
import lh.sql.InstallResult
import lh.sql.SqlDrivers
import java.nio.file.Path

/** Where the app's [DriverDownloads] comes from. Tests replace [factory] to point at a fake repository; nothing else ever does. */
object DriverDownloadsProvider {
    @Volatile var factory: () -> DriverDownloads = { DriverDownloads(AppDirs.home, DriverHttp.client(DriverHttp.appTrust())) }
    fun get(): DriverDownloads = factory()
}

/** Keeps the loaded drivers and the settings (`driverJars`) in step with what is installed. */
interface DriverRegistry {
    /** Loads [jar] through [SqlDrivers] and remembers it in the settings. Throws when the JAR cannot be loaded. */
    fun register(jar: Path)
    fun unregister(jar: Path)
}

class SettingsDriverRegistry(private val controller: AppController) : DriverRegistry {
    override fun register(jar: Path) {
        SqlDrivers.addUserJar(jar)
        controller.updateSettings { s -> if (jar.toString() in s.driverJars) s else s.copy(driverJars = s.driverJars + jar.toString()) }
    }
    override fun unregister(jar: Path) {
        runCatching { SqlDrivers.removeUserJar(jar) }
        controller.updateSettings { s -> s.copy(driverJars = s.driverJars - jar.toString()) }
    }
}

/** What the confirmation / progress dialog shows. */
sealed interface DriverDl {
    data object Idle : DriverDl
    /** Waiting for the user's [Download] click: nothing has been requested yet. */
    data class Confirming(val entry: CatalogEntry, val urls: List<String>) : DriverDl
    data class Downloading(val entry: CatalogEntry, val fileName: String, val done: Long, val total: Long) : DriverDl
    data class Added(val entry: CatalogEntry, val jar: Path, val alreadyInstalled: Boolean) : DriverDl
    data class Failed(val entry: CatalogEntry, val message: String) : DriverDl
}

/**
 * The state machine behind "Download driver…" (no Swing): Idle -> Confirming -> Downloading -> Added, or Failed, or back to Idle on cancel. A
 * download only starts in [confirm], which only the Download button calls; [open] just shows the facts. Runs the transfer on its own thread.
 */
class DriverDownloadModel(
    private val downloads: DriverDownloads,
    private val registry: DriverRegistry,
    private val async: (() -> Unit) -> Unit = { job -> Thread(job, "lh-driver-download").apply { isDaemon = true }.start() },
) {
    private val _state = MutableStateFlow<DriverDl>(DriverDl.Idle)
    val state: StateFlow<DriverDl> = _state.asStateFlow()
    private var control: DownloadControl? = null

    fun open(entry: CatalogEntry): Boolean {
        if (!entry.downloadable || _state.value is DriverDl.Downloading) return false
        _state.value = DriverDl.Confirming(entry, downloads.urlsOf(entry)); return true
    }

    /** The Download button. */
    fun confirm() {
        val s = _state.value
        val entry = when (s) { is DriverDl.Confirming -> s.entry; is DriverDl.Failed -> s.entry; else -> return }
        val ctl = DownloadControl().also { control = it }
        _state.value = DriverDl.Downloading(entry, entry.main?.fileName.orEmpty(), 0, entry.main?.sizeBytes ?: 0)
        async {
            val next: DriverDl = try {
                val res = downloads.install(entry, ctl) { p -> if (!ctl.cancelled) _state.value = DriverDl.Downloading(entry, p.fileName, p.done, p.total) }
                try { registry.register(res.main); DriverDl.Added(entry, res.main, res is InstallResult.AlreadyInstalled) }
                catch (e: Exception) { DriverDl.Failed(entry, "the driver was downloaded but cannot be loaded: ${e.message?.lineSequence()?.firstOrNull().orEmpty()}") }
            } catch (e: DriverDownloadException) {
                if (e.failure == DriverFailure.CANCELLED) DriverDl.Idle else DriverDl.Failed(entry, e.message.orEmpty())
            } catch (e: Exception) { DriverDl.Failed(entry, "the download failed: ${e.message ?: e.javaClass.simpleName} — nothing was installed") }
            control = null
            _state.value = next
        }
    }

    /** Cancel while confirming = leave; while downloading = stop the transfer (the temp file is deleted, nothing is installed). */
    fun cancel() {
        when (_state.value) {
            is DriverDl.Downloading -> control?.cancel()
            else -> _state.value = DriverDl.Idle
        }
    }

    fun dismiss() { if (_state.value !is DriverDl.Downloading) _state.value = DriverDl.Idle }

    /** Removes a downloaded driver: closes its loader, deletes the files, drops the settings entry. Returns an error text or null. */
    fun remove(entry: CatalogEntry): String? = try {
        downloads.mainFile(entry)?.let(registry::unregister)
        downloads.uninstall(entry); null
    } catch (e: DriverDownloadException) { e.message }
}
